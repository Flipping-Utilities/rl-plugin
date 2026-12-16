package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * One account's live storage while 2.0 runs it (ledger thread only): the W1 fill coalescer, the v1 dual-write, and
 * the account store writing through the engine ({@link AccountStore.Appender}), so whatever the coalescer, the v1
 * re-import or the login reconciliation journals is matched at once.
 * <p>
 * <b>Writer or follower.</b> One client per account holds its writer lease (storage.md "Several clients"). Here,
 * {@link #writer} says whether this client holds it now: it can change both ways during a session
 * ({@link #promote}, {@link #demote}). A follower observes nothing and writes nothing; the runtime then leaves the
 * v1 file with 1.x, which keeps saving this client's trades, and the writer re-imports them (review B1).
 */
@Slf4j
final class AccountRuntime
{
	static final String SECTION = "runtime";
	static final String LAST_LOGOUT = "lastLogoutAt";
	/** Last minute this client saw the account logged in (a lower bound for offline fills after a hard exit). */
	static final String LAST_SEEN = "lastSeenAt";
	/** Consecutive failed writes after which the account falls back to 1.x (review M5). */
	static final int MAX_WRITE_FAILURES = 3;

	final String hash;
	final AccountStore store;
	/** This client holds the writer lease. Ledger thread. */
	boolean writer;
	/** The fill coalescer (writer only; null on a follower). */
	FillCoalescer coalescer;
	final V1Sync v1;
	/** Display name of the linked v1 file ({@code <rsn>.json} without the extension), or null. Ledger thread. */
	String v1Name;
	/** 1.x stopped saving this account's v1 file for this client ({@code Host.handOver}). */
	boolean handedOver;
	/** Writes that failed in a row, the last error, and when the account fell back to 1.x because of them. */
	int writeFailures;
	String lastWriteError;
	long degradedAt;
	/** Writes failed since the start of the session (self-check). */
	long writeFailuresTotal;
	/** A finished trade since the last v1 write: write it at the next tick, not in five minutes (review M9). */
	boolean v1Due;
	private final Filepath gameRoot;
	private long lastV1Write;

	AccountRuntime(String hash, AccountStore store, Filepath gameRoot, Gson gson) throws IOException
	{
		this.hash = hash;
		this.store = store;
		this.gameRoot = gameRoot;
		this.writer = store.holdsLease() || store.tryAcquireLease();
		this.coalescer = writer ? new FillCoalescer(store) : null;
		store.setFollowing(!writer);
		this.v1 = new V1Sync(store, gameRoot, gson);
		String file = v1.fileName();
		this.v1Name = file == null ? null : file.substring(0, file.length() - ".json".length());
	}

	/**
	 * Takes the writer lease when nobody holds it any more (the other client closed, or let it go). The store reads
	 * what the previous holder wrote; the caller then hands the v1 file over and catches up. Returns true when this
	 * client writes the account now.
	 */
	boolean promote() throws IOException
	{
		if (writer)
		{
			return true;
		}
		if (!store.tryAcquireLease())
		{
			return false;
		}
		writer = true;
		store.setFollowing(false);
		coalescer = new FillCoalescer(store);
		String file = v1.fileName();
		v1Name = file == null ? null : file.substring(0, file.length() - ".json".length());
		return true;
	}

	/**
	 * Lets the lease go (another client wants the account, or writes keep failing): buffered fills and the v1 file
	 * are written if possible, then this client follows. The caller gives the v1 file back to 1.x.
	 */
	void demote(long now, Runnable beforeV1Write)
	{
		if (!writer)
		{
			return;
		}
		try
		{
			logout(now, beforeV1Write);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't save everything before letting it go; 1.x keeps its copy", hash, e);
		}
		detach();
		coalescer = null;
		writer = false;
		store.setFollowing(true);
		store.releaseLease();
	}

	/**
	 * Start of a session: 1.x changes to the v1 file first (a rollback or the classic sidebar; also after
	 * confirmation, when the file moved since 2.0 stopped writing it), then the fills buffered before a crash.
	 * Runs before the engine writes through this store, so the engine's open replays what this journals.
	 */
	ConversionReport catchUp() throws IOException
	{
		if (!writer)
		{
			return null;
		}
		ConversionReport r = null;
		try
		{
			if (v1.isActive())
			{
				r = v1.checkForExternalChanges();
			}
			else if (v1.fileName() != null && changedSinceConfirm())
			{
				log.info("{} changed after the upgrade was confirmed (1.x ran on it): importing what is new", v1.fileName());
				r = v1.importNow();
			}
		}
		finally
		{
			// buffered fills are recovered even when the v1 file can't be read
			coalescer.recover();
		}
		return r;
	}

	private boolean changedSinceConfirm()
	{
		JsonObject s = store.state().v1();
		Filepath f = gameRoot.joinSegment(v1.fileName());
		try
		{
			return s != null && s.has("size") && s.has("mtime") && f.exists()
				&& (f.size() != s.get("size").getAsLong() || f.getLastModifiedTime().toMillis() != s.get("mtime").getAsLong());
		}
		catch (IOException e)
		{
			return false;
		}
	}

	/** From now on facts written to the store go through the engine (matched as they arrive). */
	void attach(LedgerEngine engine)
	{
		if (!writer)
		{
			return;
		}
		store.setAppender(records ->
		{
			List<StoredRecord> lines = engine.append(hash, records).join();
			List<JournalEntry> out = new ArrayList<>(lines.size());
			for (StoredRecord s : lines)
			{
				out.add(new JournalEntry(JournalLines.monthOf(s.getPosition()), s.getPosition(), s.getArrivedAt(),
					s.getItems(), s.getRecord(), false));
			}
			return out;
		});
	}

	void detach()
	{
		store.setAppender(null);
	}

	List<LedgerRecord> observe(TradeRecord t, long atMin, long atMax, Quality q) throws IOException
	{
		if (!writer)
		{
			return Collections.emptyList();
		}
		List<LedgerRecord> out = coalescer.observe(continued(t), atMin, atMax, q);
		if (t.getState() != TradeState.ACTIVE)
		{
			v1Due = true;
		}
		return out;
	}

	/**
	 * 1.x gives a snapshot the id of the earlier snapshot of its order only when its loaded history holds that
	 * snapshot. After a restart it may not (the v1 file isn't written once confirmed, and only every few minutes
	 * before), and a new id for an order already open here would count its fills twice. A snapshot with an unknown id
	 * that matches the order active in its slot (same item, side and size, never less filled) continues that order.
	 */
	TradeRecord continued(TradeRecord t)
	{
		if (t.getSlot() == null)
		{
			return t;
		}
		TradeRecord match = null;
		for (TradeRecord a : coalescer.activeTrades())
		{
			if (a == null)
			{
				continue;
			}
			if (a.getId().equals(t.getId()) || a.getId().startsWith(t.getId() + FillCoalescer.ALIAS_SEPARATOR))
			{
				return t; // known id (or a new order minted from it): the coalescer decides
			}
			if (a.getState() == TradeState.ACTIVE && !a.isDeleted()
				&& t.getSlot().equals(a.getSlot()) && a.getItemId() == t.getItemId() && a.isBuy() == t.isBuy()
				&& a.getTotalQty() == t.getTotalQty() && a.getFilledQty() <= t.getFilledQty() && a.getSpent() <= t.getSpent())
			{
				match = a;
			}
		}
		if (match == null)
		{
			return t;
		}
		log.info("snapshot {} continues the open trade {} in slot {}", t.getId(), match.getId(), t.getSlot());
		return t.toBuilder().id(match.getId()).createdAt(Math.min(match.getCreatedAt(), t.getCreatedAt())).build();
	}

	List<LedgerRecord> reconcileLogin(List<SlotSnapshot> slots, long loginAt) throws IOException
	{
		if (!writer)
		{
			return Collections.emptyList();
		}
		long since = offlineSince();
		return coalescer.reconcileLogin(slots, since > 0 ? since : loginAt, loginAt);
	}

	long lastLogoutAt()
	{
		JsonObject s = store.state().section(SECTION);
		return s.has(LAST_LOGOUT) ? s.get(LAST_LOGOUT).getAsLong() : 0;
	}

	/**
	 * Since when fills seen at login happened while nobody watched: the last logout, or the last minute this client
	 * saw the account logged in when it exited without one (closed with the X, crash). 0 = unknown.
	 */
	long offlineSince()
	{
		JsonObject s = store.state().section(SECTION);
		long seen = s.has(LAST_SEEN) ? s.get(LAST_SEEN).getAsLong() : 0;
		return Math.max(lastLogoutAt(), seen);
	}

	/** Minute tick while logged in: remembers that the account was watched until now (account.json, writer only). */
	void heartbeat(long now) throws IOException
	{
		if (!writer)
		{
			return;
		}
		store.state().section(SECTION).addProperty(LAST_SEEN, now);
		store.saveState();
	}

	/** Logout or shutdown: every buffered fill, then the v1 file. */
	void logout(long now, Runnable beforeV1Write) throws IOException
	{
		if (!writer)
		{
			return;
		}
		IOException fills = null;
		try
		{
			coalescer.flushAll();
		}
		catch (IOException e)
		{
			fills = e; // the v1 file is still written below (it carries what the journal has)
		}
		store.state().section(SECTION).addProperty(LAST_LOGOUT, now);
		store.saveState();
		writeV1(now, beforeV1Write, true);
		if (fills != null)
		{
			throw fills;
		}
	}

	void flushDue(long now) throws IOException
	{
		if (writer)
		{
			coalescer.flushDue(now);
		}
	}

	/**
	 * Dual-write (debounced like 1.x saves: every {@link V2Runtime#V1_WRITE_MS}; at the next tick after a trade
	 * finished; forced at logout and shutdown).
	 */
	boolean writeV1(long now, Runnable beforeV1Write, boolean force) throws IOException
	{
		if (!writer || !v1.isActive())
		{
			return false;
		}
		if (!force && !v1Due && now - lastV1Write < V2Runtime.V1_WRITE_MS)
		{
			return false;
		}
		lastV1Write = now;
		v1Due = false;
		if (beforeV1Write != null)
		{
			beforeV1Write.run();
		}
		return v1.flush();
	}

	void sealDue() throws IOException
	{
		if (writer)
		{
			store.sealDue();
		}
	}

	boolean confirmed()
	{
		return store.state().isMigrationConfirmed();
	}

	/** A write succeeded: the failure streak ends. */
	void writeOk()
	{
		writeFailures = 0;
		lastWriteError = null;
	}

	/** A write failed. Returns true when the streak reached {@link #MAX_WRITE_FAILURES}. */
	boolean writeFailed(Throwable e)
	{
		writeFailures++;
		writeFailuresTotal++;
		Throwable c = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
		lastWriteError = c.getMessage() == null ? c.getClass().getSimpleName() : c.getMessage();
		return writeFailures >= MAX_WRITE_FAILURES;
	}

	void close()
	{
		detach();
		if (writer)
		{
			store.releaseLease();
		}
	}
}
