package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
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
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * One account's live storage while 2.0 runs it (ledger thread only): the W1 fill coalescer, the v1 dual-write, and
 * the account store writing through the engine ({@link AccountStore.Appender}), so whatever the coalescer, the v1
 * re-import or the login reconciliation journals is matched at once.
 * <p>
 * An account whose writer lease another client holds is read-only here: nothing is observed or written.
 */
@Slf4j
final class AccountRuntime
{
	static final String SECTION = "runtime";
	static final String LAST_LOGOUT = "lastLogoutAt";

	final String hash;
	final AccountStore store;
	final boolean writer;
	final FillCoalescer coalescer;
	final V1Sync v1;
	/** Display name of the linked v1 file ({@code <rsn>.json} without the extension), or null. Ledger thread. */
	String v1Name;
	private final Filepath gameRoot;
	private long lastV1Write;

	AccountRuntime(String hash, AccountStore store, Filepath gameRoot, Gson gson) throws IOException
	{
		this.hash = hash;
		this.store = store;
		this.gameRoot = gameRoot;
		this.writer = store.holdsLease() || store.tryAcquireLease();
		this.coalescer = writer ? new FillCoalescer(store) : null;
		this.v1 = new V1Sync(store, gameRoot, gson);
		String file = v1.fileName();
		this.v1Name = file == null ? null : file.substring(0, file.length() - ".json".length());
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
		if (v1.isActive())
		{
			r = v1.checkForExternalChanges();
		}
		else if (v1.fileName() != null && changedSinceConfirm())
		{
			log.info("{} changed after the upgrade was confirmed (1.x ran on it): importing what is new", v1.fileName());
			r = v1.importNow();
		}
		coalescer.recover();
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
		return writer ? coalescer.observe(continued(t), atMin, atMax, q) : java.util.Collections.emptyList();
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
			if (a.getId().equals(t.getId()))
			{
				return t;
			}
			if (a.getState() == com.flippingutilities.v2.model.TradeState.ACTIVE && !a.isDeleted()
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
			return java.util.Collections.emptyList();
		}
		long lastLogout = lastLogoutAt();
		return coalescer.reconcileLogin(slots, lastLogout > 0 ? lastLogout : loginAt, loginAt);
	}

	long lastLogoutAt()
	{
		JsonObject s = store.state().section(SECTION);
		return s.has(LAST_LOGOUT) ? s.get(LAST_LOGOUT).getAsLong() : 0;
	}

	/** Logout or shutdown: every buffered fill, then the v1 file. */
	void logout(long now, Runnable beforeV1Write) throws IOException
	{
		if (!writer)
		{
			return;
		}
		coalescer.flushAll();
		store.state().section(SECTION).addProperty(LAST_LOGOUT, now);
		store.saveState();
		writeV1(now, beforeV1Write, true);
	}

	void flushDue(long now) throws IOException
	{
		if (writer)
		{
			coalescer.flushDue(now);
		}
	}

	/** Dual-write (debounced like 1.x saves: every {@link V2Runtime#V1_WRITE_MS}, or forced at logout). */
	boolean writeV1(long now, Runnable beforeV1Write, boolean force) throws IOException
	{
		if (!writer || !v1.isActive() || (!force && now - lastV1Write < V2Runtime.V1_WRITE_MS))
		{
			return false;
		}
		lastV1Write = now;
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

	void close()
	{
		detach();
		if (writer)
		{
			store.releaseLease();
		}
	}
}
