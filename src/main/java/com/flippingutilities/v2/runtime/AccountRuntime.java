package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.migration.LiveSeed;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.InboxFactLog;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.RecordedAs;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1LastOffers;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * One account in this client (ledger thread only). Two independent roles (docs/v2/multi-client.md):
 * <ul>
 * <li><b>Writer side</b>, while this client is the profile's writer ({@link V2Runtime}): the re-import of 1.x saves of
 * the frozen v1 file ({@link V1Sync}), journaling the account's inbox, sealing. The store writes through the engine
 * ({@link AccountStore.Appender}), so what the v1 re-import journals is matched at once.</li>
 * <li><b>Player side</b>, while the account is logged in here ({@link Player}): the fill coalescer, recording into the
 * account's inbox under the account's player lease, and {@code session.json} (last logout, last seen, and the live
 * tracker's slots, limit windows and session: {@link SessionState}).</li>
 * </ul>
 * 2.0 owns every account: no 1.x layer saves its v1 file, and 2.0 only writes it on request ({@link #writeV1Copy}).
 */
@Slf4j
final class AccountRuntime
{
	static final String SECTION = "runtime";
	static final String LAST_LOGOUT = "lastLogoutAt";
	/** Last minute this account was seen logged in (a lower bound for offline fills after a hard exit). */
	static final String LAST_SEEN = "lastSeenAt";
	/** Player-owned state of the account (last logout, last seen, the live tracker's), beside the writer-owned account.json. */
	static final String SESSION_FILE = "session.json";
	/**
	 * {@code session.json} key: ids the tracker gave to orders recorded under another id ({@code {"<its id>": "<trade
	 * id>"}}), the newest {@link #MAX_ALIASES}.
	 */
	static final String ALIASES = "aliases";
	static final int MAX_ALIASES = 64;
	/** Snapshots a client recorded while it waited for the player lease ({@code pending-<client>.json}). */
	static final String PENDING_PREFIX = "pending-";
	/** Consecutive failed writes after which the sidebar says so (the offers keep waiting and are retried). */
	static final int MAX_WRITE_FAILURES = 3;

	final String hash;
	final AccountStore store;
	final Inbox inbox;
	final V1Sync v1;
	/** Display name of the linked v1 file ({@code <rsn>.json} without the extension), or null. Ledger thread. */
	String v1Name;
	/** Writes that failed in a row and the last error. */
	int writeFailures;
	String lastWriteError;
	/** Writes failed since the start of the session (self-check). */
	long writeFailuresTotal;

	// ------------------------------------------------------------------ writer side

	/** Tests only: recording a snapshot it accepts fails, as a write the file system refuses. */
	static volatile java.util.function.Predicate<TradeRecord> failObserveForTest;

	/** A newer build wrote the account (read-only here): noticed once, when it opened that way or was stamped meanwhile. */
	boolean newerHandled;
	/** How far this client journaled the inbox (writer only; null = read inbox.ack first). */
	Inbox.Pos inboxPos;
	/** An inbox batch that failed with an IO error: retried, and counted once. */
	boolean inboxFailing;

	// ------------------------------------------------------------------ player side

	/** Non-null while the account is logged in here. */
	Player player;
	/**
	 * A 1.x file that doesn't say whose it is, and is this account's as its login says. What 1.x recorded is from before that login, so
	 * the import goes first and the player waits for it. Writer; null: none.
	 */
	String fileAtLogin;
	/** A 1.x file of this account couldn't be read yet, though a login brought it in. */
	java.util.function.BooleanSupplier fileWaits = () -> false;
	/** Other PCs get the account's lines: they are told of running orders with nothing filled too ({@link Player#stop}). */
	java.util.function.BooleanSupplier syncs = () -> false;
	/**
	 * {@code session.json} key: orders that were over when a login showed them first, seen while {@link #fileWaits}. Nobody knows of them;
	 * the file can, when 1.x had them open ({@link Player#overAgain}). The newest {@link #MAX_OVER}.
	 */
	private static final String OVER = "overAtLogin";
	private static final int MAX_OVER = 32;
	/** What the account bought lately (its GE limits), or null before its first login here. */
	RecentBuys recentBuys;
	/**
	 * The journal's trades by GE slot, whoever recorded them, finished ones too. The fill coalescer only knows those this
	 * profile's players recorded: a 1.x client on the profile, or another PC, can have recorded the first part of an order,
	 * its end, or the order that followed it in the slot.
	 */
	java.util.function.Supplier<List<TradeRecord>> slotTrades = Collections::emptyList;
	/** The items an item is made from. */
	java.util.function.IntFunction<List<Integer>> partsOf = item -> Collections.emptyList();
	/** Offers other clients, or an earlier session, left waiting may be recorded now ({@link Player#foldEarlier} later, else). */
	java.util.function.BooleanSupplier mayFold = () -> true;
	/** Offers seen while the account wasn't open in some client ({@code accounts/.pending}): folded by the player. */
	PreAccountStore preAccount;

	private final Filepath gameRoot;

	AccountRuntime(String hash, AccountStore store, Filepath gameRoot, Gson gson) throws IOException
	{
		this.hash = hash;
		this.store = store;
		this.gameRoot = gameRoot;
		this.inbox = new Inbox(store);
		this.v1 = new V1Sync(store, gameRoot, gson);
		this.v1.setUnfilled(this::unfilledSlots);
		this.v1.setPlacedAt(slot -> placedAt(session(), slot));
		relinkName();
	}

	/** {@code session.json}: {@code {"<slot>": <time>}}, when an offer was last placed in front of a client. */
	private static final String PLACED = "placed";

	private static long placedAt(JsonObject session, int slot)
	{
		JsonElement at = session.has(PLACED) ? session.getAsJsonObject(PLACED).get(String.valueOf(slot)) : null;
		return at == null ? 0 : at.getAsLong();
	}

	private List<TradeRecord> unfilledSlots()
	{
		List<TradeRecord> out = new ArrayList<>();
		for (com.flippingutilities.v2.live.TrackedSlot t : SessionState.read(session()).getSlots())
		{
			if (t != null && t.getFilledQty() == 0 && t.isActive())
			{
				out.add(TradeRecord.builder().id(t.getId()).account(hash).itemId(t.getItemId()).buy(t.isBuy()).slot(t.getIndex())
					.offerPrice(t.getListedPrice() > 0 ? t.getListedPrice() : null).totalQty(t.getTotalQty())
					.state(com.flippingutilities.v2.model.TradeState.ACTIVE).createdAt(t.getUnfilledAt() != null ? t.getUnfilledAt() : t.createdOrSeenAt())
					.updatedAt(t.createdOrSeenAt()).build());
			}
		}
		return out;
	}

	void relinkName()
	{
		String file = v1.fileName();
		this.v1Name = file == null ? null : file.substring(0, file.length() - ".json".length());
	}

	/** The account's display name: its v1 file's, else the account record's (an account 1.x never had). */
	String displayName()
	{
		if (v1Name != null)
		{
			return v1Name;
		}
		com.flippingutilities.v2.model.AccountRecord r = store.state().account();
		return r == null ? null : r.currentName();
	}

	// ================================================================== writer side

	/** This client writes the profile: take the account's writer lease (re-reads what the previous writer saved). */
	boolean takeWriterLease() throws IOException
	{
		boolean ok = store.holdsLease() || store.tryAcquireLease();
		store.setFollowing(!ok);
		inboxPos = null;
		inboxFailing = false;
		if (ok)
		{
			relinkName();
		}
		return ok;
	}

	/** This client stops writing the profile. */
	void dropWriterLease()
	{
		detach();
		store.setFollowing(true);
		store.releaseLease();
		inboxPos = null;
	}

	/**
	 * Start of writing (start, this client became the writer, every 2 s): what a 1.x client saved into the v1 file
	 * since 2.0 last read it is imported. Runs before the engine writes through this store, so the engine's open replays
	 * what this journals. Returns the import's report, or null when the file didn't change.
	 */
	ConversionReport catchUp() throws IOException
	{
		if (!store.holdsLease() || store.isReadOnly() || !v1.isLinked() || failed())
		{
			return null; // a failed upgrade's file is read again by its Retry (a rebuild), not imported line by line
		}
		return v1.checkForExternalChanges();
	}

	/** Facts wait to be journaled: in the inbox (half a line holds none), or still buffered by a player that crashed. */
	boolean factsWait()
	{
		try
		{
			return !inbox.read(inboxPos == null ? inbox.readAck() : inboxPos, 1).isEmpty()
				|| FillCoalescer.leftBuffered(new InboxFactLog(store, inbox, null));
		}
		catch (IOException e)
		{
			return true;
		}
	}

	/** When 1.x wrote the file that waits to be imported. */
	private long v1SavedAt(String file) throws IOException
	{
		return gameRoot.joinSegment(file).getLastModifiedTime().toMillis();
	}

	/** Offers another client (not {@code clientId}) left before 1.x saved this file: it can have gone on with those orders, or the next ones. */
	boolean leftBefore1xSaved(String clientId, String file) throws IOException
	{
		long until = v1SavedAt(file);
		if (preAccount != null && preAccount.othersWaiting(hash, until))
		{
			return true;
		}
		try (Stream<Filepath> files = Dirs.listing(store.directory()))
		{
			return files.anyMatch(f -> f.getFileName().startsWith(PENDING_PREFIX) && f.getFileName().endsWith(".json")
				&& !f.getFileName().equals(PENDING_PREFIX + clientId + ".json") && PreAccountStore.writtenBy(f, until));
		}
	}

	/** Sync is between the pages of a pull, or has yet to bring the other fills of this order. */
	java.util.function.Predicate<String> siteHasMore = trade -> false;
	/** Something asked that and was told so: it is looked at again when it is over. */
	volatile boolean fillsWait;
	/** Like that, and nothing says when it is over: the client that syncs saved the account all the time. Ledger thread. */
	boolean looksAgain;

	private final FillCoalescer.Synced synced = new FillCoalescer.Synced()
	{
		@Override
		public boolean fillsComing(String trade)
		{
			boolean more = siteHasMore.test(trade);
			fillsWait |= more;
			return more;
		}

		@Override
		public boolean madeWay(String trade)
		{
			boolean more = LedgerSync.fillsComing(store.state(), trade);
			fillsWait |= more;
			return more;
		}

		@Override
		public String otherOrder(String trade)
		{
			return LateUnits.otherId(store.state(), trade);
		}

		@Override
		public void keepsChanging()
		{
			fillsWait = true;
			looksAgain = true;
		}

		@Override
		public Object look()
		{
			store.refreshState();
			return store.state();
		}
	};

	/**
	 * Before a 1.x save is imported: fills still buffered go to the inbox, those of the player here, or of one that crashed.
	 * 1.x can have gone on with the same orders; without their first part in the journal they would count as new ones.
	 */
	void flushBuffered() throws IOException
	{
		if (player != null)
		{
			if (player.leased)
			{
				player.coalescer.flushAll();
			}
			return;
		}
		InboxFactLog log = new InboxFactLog(store, inbox, null);
		boolean buffered = FillCoalescer.leftBuffered(log);
		if ((buffered || inbox.endsTorn()) && store.tryAcquirePlayer())
		{
			try
			{
				inbox.forgetWriteSegment();
				inbox.repairEnd();
				if (buffered)
				{
					FillCoalescer left = new FillCoalescer(log);
					left.setSynced(synced);
					left.recover();
				}
			}
			finally
			{
				store.releasePlayer();
			}
		}
	}

	/**
	 * The order open here under this id is another one than the journal has there. Also when the player has logged out since: what it had
	 * seen of the order waits in its file.
	 *
	 * @return false: another client of this PC can still write under the first id ({@link LateUnits})
	 */
	boolean goesOnAs(String trade, TradeRecord as) throws IOException
	{
		if (player != null && player.leased)
		{
			player.coalescer.goesOnAs(trade, as);
			return true;
		}
		if (store.tryAcquirePlayer())
		{
			try
			{
				new FillCoalescer(new InboxFactLog(store, inbox, null)).leftGoesOnAs(trade, as);
				return inboxPos != null && !inbox.hasMore(inboxPos); // (else it wrote more before it let go)
			}
			finally
			{
				store.releasePlayer();
			}
		}
		return false;
	}

	/**
	 * The v1 file is as the writer last wrote or imported it: nothing 1.x saved waits for a re-import. A player waits
	 * for this before recording (a 1.x client of the profile saved offers of this account a moment ago), so the same
	 * offers can't reach the journal twice, once from the v1 file and once from the coalescer.
	 */
	boolean v1Settled()
	{
		if (v1.fileName() == null || failed())
		{
			return true;
		}
		JsonObject s = store.state().v1();
		Filepath f = gameRoot.joinSegment(v1.fileName());
		try
		{
			return s == null || !s.has("size") || !s.has("mtime") || !f.exists()
				|| (f.size() == s.get("size").getAsLong() && f.getLastModifiedTime().toMillis() == s.get("mtime").getAsLong());
		}
		catch (IOException e)
		{
			return true;
		}
	}

	/** From now on facts written to the store go through the engine (matched as they arrive). */
	void attach(LedgerEngine engine)
	{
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

	/** "Restore the 1.x file": it is written again from its compressed copy (writer, ledger thread). */
	void putV1Back() throws IOException
	{
		mayWriteV1();
		v1.putBack();
	}

	private void mayWriteV1() throws IOException
	{
		if (!store.holdsLease() || store.isReadOnly())
		{
			throw new IOException("another RuneLite client writes this account");
		}
	}

	/**
	 * The escape hatch: 2.0's trades into the v1 file, on request (writer, ledger thread), after it is put back when it is
	 * kept compressed. See {@link V1Sync#writeNow}.
	 */
	boolean writeV1Copy(boolean createIfMissing) throws IOException
	{
		mayWriteV1();
		if (v1.archived())
		{
			v1.putBack();
		}
		boolean wrote = v1.writeNow(createIfMissing);
		relinkName();
		return wrote;
	}

	/** Seals the months due for about {@code budgetNanos}; false when some are left for the next tick. */
	boolean sealDue(long budgetNanos) throws IOException
	{
		if (store.holdsLease() && !store.isReadOnly())
		{
			store.sealDue(budgetNanos);
			return store.dueForSeal().isEmpty();
		}
		return true;
	}

	/** The user confirmed the upgrade ("Looks right"). */
	boolean confirmed()
	{
		return v1.isConfirmedByUser();
	}

	/** The upgrade failed: the account records from an empty history; its v1 file waits for a Retry. */
	boolean failed()
	{
		if (V2Runtime.MIGRATION_FAILED.equals(store.state().migrationState()))
		{
			return true;
		}
		com.google.gson.JsonElement m = store.state().json().get("migration");
		return m != null && m.isJsonObject() && m.getAsJsonObject().has(V2Runtime.UPGRADE_FAILED)
			&& m.getAsJsonObject().get(V2Runtime.UPGRADE_FAILED).getAsBoolean();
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

	// ================================================================== player side

	/**
	 * The account logged in here. Recording needs the account's player lease: another client may still hold it for a
	 * moment (it logged out of the account and is saving, or is closing). Until then snapshots wait, in memory and in
	 * {@code pending-<client>.json} (so a crash or an exit meanwhile loses nothing: the next player folds them in).
	 */
	final class Player
	{
		final String clientId;
		final long loginAt;
		boolean leased;
		/**
		 * A moment under the player lease to record offers waiting in {@code .pending} while the account isn't logged
		 * in here: its stop isn't a logout (a last logout of now would shorten the next login's offline fill range).
		 */
		boolean foldOnly;
		FillCoalescer coalescer;
		/** Offers waiting for the lease. */
		final List<OfferSeen> queued = new ArrayList<>();
		/**
		 * Login slots waiting for the lease, when they were read, and how many of {@link #queued} came before: they are
		 * applied at that point, in event order. Applied after everything queued, they closed (cancelled, unobserved)
		 * offers placed or filled after they were read, and the next live snapshot recorded those again.
		 */
		List<SlotSnapshot> loginSlots;
		long loginSlotsAt;
		int loginSlotsIndex;
		/** The live tracker's latest state not written yet (no lease yet, or the last write failed), or null. */
		SessionState live;

		Player(String clientId, long loginAt)
		{
			this.clientId = clientId;
			this.loginAt = loginAt;
			adoptOwnPending();
		}

		/**
		 * Snapshots this client left waiting the last time it played the account (it logged out or switched before the
		 * lease was free) are still waiting: they come first. Without this, the next {@link #persistQueued} or
		 * {@link #deleteOwnPending} of this client dropped them ({@link #foldPending} only reads other clients' files).
		 */
		@SuppressWarnings("deprecation")
		private void adoptOwnPending()
		{
			Filepath f = store.directory().joinSegment(pendingName());
			if (!f.exists())
			{
				return;
			}
			try
			{
				JsonObject root = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8)).getAsJsonObject();
				queued.addAll(OfferSeen.fromJson(root.getAsJsonArray("snapshots")));
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("account {}: {} is unreadable; kept aside", hash, pendingName(), e);
				try
				{
					f.moveTo(store.directory().joinSegment(pendingName() + ".unreadable-" + store.options().now()));
				}
				catch (IOException x)
				{
					log.debug("couldn't set {} aside", pendingName(), x);
				}
			}
		}

		/**
		 * Takes the player lease if it is free (and the v1 file is settled): recovers buffered fills of the previous
		 * player (slots.json), folds snapshots other clients left waiting, then what waited here. True when recording.
		 */
		boolean tryLease(Runnable afterAppend, InboxFactLog.Direct direct) throws IOException
		{
			if (leased)
			{
				return true;
			}
			if (!v1Settled() && (!store.refreshState() || !v1Settled()))
			{
				return false; // the writer hasn't imported what 1.x saved yet
			}
			if (!store.tryAcquirePlayer())
			{
				return false;
			}
			begin(afterAppend, direct);
			try
			{
				coalescer.recover();
				if (mayFold.getAsBoolean())
				{
					foldPending();
					foldPreAccount();
				}
				List<OfferSeen> batch = new ArrayList<>(queued);
				for (int i = 0; ; i++)
				{
					if (loginSlots != null && (loginSlotsIndex <= 0 || i == batch.size()))
					{
						List<SlotSnapshot> s = loginSlots;
						loginSlots = null;
						reconcile(s, loginSlotsAt);
					}
					if (i == batch.size())
					{
						break;
					}
					observeLeased(batch.get(i), true);
					queued.remove(0);
					loginSlotsIndex--;
				}
				deleteOwnPending();
			}
			catch (IOException | RuntimeException e)
			{
				// what didn't make it stays in memory (and in the pending file) for the next try
				persistQueued();
				throw e;
			}
			try
			{
				writeLive(false);
			}
			catch (IOException | RuntimeException e)
			{
				log.debug("account {}: session.json not written yet (kept for the next save)", hash, e);
			}
			return true;
		}

		private void begin(Runnable afterAppend, InboxFactLog.Direct direct)
		{
			leased = true;
			inbox.forgetWriteSegment();
			coalescer = new FillCoalescer(new InboxFactLog(store, inbox, afterAppend, direct));
			coalescer.setPartsOf(partsOf);
			coalescer.setSynced(synced);
			coalescer.setListener(new FillCoalescer.FillListener()
			{
				@Override
				public void filled(TradeRecord t, int seq, long qty, long from, long to, Quality q)
				{
					if (recentBuys != null && t.isBuy())
					{
						recentBuys.observed(t.getId(), seq, t.getItemId(), qty, from, to, q, store.options().now());
					}
				}

				@Override
				public void handedOn(FillRecord f)
				{
					if (recentBuys != null)
					{
						recentBuys.handedOn(f, store.options().now());
					}
				}

				@Override
				public void goesOnAs(String id, String as) throws IOException
				{
					aliases().replaceAll((seen, trade) -> trade.equals(id) ? as : trade);
					replaced.replaceAll((seen, r) -> r.getId().equals(id) ? new RecordedAs(as, r.getAnotherSince()) : r);
					remember(id, as);
				}
			});
		}

		/**
		 * Before a 1.x save is imported: what other clients left waiting before it was written. Recorded under the lease, which goes
		 * again: later offers come after the import.
		 */
		void recordLeft(String v1File, Runnable afterAppend, InboxFactLog.Direct direct) throws IOException
		{
			if (leased || !store.tryAcquirePlayer())
			{
				return;
			}
			begin(afterAppend, direct);
			try
			{
				coalescer.recover();
				foldPending(v1SavedAt(v1File));
				foldPreAccount(v1SavedAt(v1File));
				coalescer.flushAll();
			}
			finally
			{
				store.releasePlayer();
				leased = false;
			}
		}

		/** The file that waited is in: the orders a login showed as over are judged again, now that it says what 1.x saw of them. */
		void overAgain(Runnable afterAppend) throws IOException
		{
			boolean mine = leased;
			List<OfferSeen> over = overAtLogin();
			if (over.isEmpty() || !mine && !store.tryAcquirePlayer())
			{
				return;
			}
			if (!mine)
			{
				begin(afterAppend, null);
			}
			try
			{
				if (!mine)
				{
					coalescer.recover();
				}
				for (OfferSeen o : over)
				{
					observeLeased(o, true);
				}
				coalescer.flushAll();
				writeSession(s -> s.remove(OVER), false); // (judged once more, they change nothing)
			}
			finally
			{
				if (!mine)
				{
					store.releasePlayer();
					leased = false;
				}
			}
		}

		void observe(OfferSeen offer) throws IOException
		{
			observe(offer, false);
		}

		private void observe(OfferSeen offer, boolean waited) throws IOException
		{
			if (!leased)
			{
				queued.add(offer);
				persistQueued();
				return;
			}
			if (queued.isEmpty())
			{
				try
				{
					observeLeased(offer, waited);
					return;
				}
				catch (IOException | RuntimeException e)
				{
					// not recorded: it waits (in memory and in the pending file) and is tried again, never dropped
					queued.add(offer);
					persistQueued();
					throw e;
				}
			}
			// earlier snapshots wait after a failure: this one goes after them, in order
			queued.add(offer);
			retryQueued();
		}

		/**
		 * Snapshots a failed write left waiting while this client holds the lease are recorded now, in order. What fails
		 * again keeps waiting. Ledger thread (each observe, and every fast tick).
		 */
		void retryQueued() throws IOException
		{
			if (!leased || queued.isEmpty())
			{
				return;
			}
			try
			{
				while (!queued.isEmpty())
				{
					observeLeased(queued.get(0), true);
					queued.remove(0);
				}
				deleteOwnPending();
			}
			catch (IOException | RuntimeException e)
			{
				persistQueued();
				throw e;
			}
		}

		/**
		 * Records an offer, as the order it is ({@link com.flippingutilities.v2.model.SameOrder}): the one of its id; else the one
		 * open in its slot if it can be that; else a new one, which means that whatever was open in the slot ended.
		 *
		 * @param waited it was seen a while ago: what is journaled can be from after it
		 */
		private void observeLeased(OfferSeen offer, boolean waited) throws IOException
		{
			try
			{
				recordLeased(offer, waited);
			}
			catch (Error e)
			{
				// not recorded, like a write that failed: whoever called keeps the offer and tries again
				throw new IllegalStateException("offer " + offer.getTrade().getId(), e);
			}
		}

		private List<TradeRecord> inSlots()
		{
			return FillCoalescer.withoutTakenForOver(slotTrades.get());
		}

		private void recordLeased(OfferSeen offer, boolean waited) throws IOException
		{
			java.util.function.Predicate<TradeRecord> fail = failObserveForTest;
			if (fail != null && fail.test(offer.getTrade()))
			{
				throw new IOException("injected write failure");
			}
			coalescer.sellSeen(offer.getTrade());
			if (offer.getTrade().getFilledQty() == 0 && offer.getStart() == OfferSeen.Start.PLACED)
			{
				// an order is journaled with its first fill. What it says already: the one before it in the slot is over. Told now,
				// or an import of what 1.x does with this one meanwhile would take it for that one
				coalescer.endOthers(offer.getTrade().getSlot(), null, slotTrades.get(), offer.getAtMax(), waited);
				notePlaced(offer.getTrade().getSlot(), offer.getTrade().getCreatedAt());
				return;
			}
			String seenAs = offer.getTrade().getId();
			if (offer.getQuality() == Quality.OFFLINE && V1LastOffers.has(store.state().v1(), offer.getTrade().getSlot()))
			{
				offer = V1LastOffers.withStart(store.state().v1(), offer, watchedBefore(offer),
					!coalescer.hasRecorded(offer.getTrade()));
			}
			// remembered: once that trade is finished nothing else tells that the two ids are one order, and its last
			// snapshot can come again (a restart before the tracker's state was saved, another client)
			offer = offer.withId(aliases().getOrDefault(seenAs, seenAs));
			RecordedAs other = replaced.get(offer.getTrade().getId());
			if (other != null && offer.getAtMax() >= other.getAnotherSince())
			{
				offer = offer.withId(other.getId());
				offer = new OfferSeen(offer.getTrade().toBuilder().createdAt(other.getAnotherSince()).ticksToFirstFill(null).build(),
					offer.getAtMin(), offer.getAtMax(), offer.getQuality(), OfferSeen.Start.RUNNING);
			}
			if (offer.getTrade().getSlot() != null && !coalescer.knows(offer, this::inSlots, waited))
			{
				offer = other(offer, seenAs, inSlots(), waited);
			}
			if (offer == null || (offer.getQuality() == Quality.OFFLINE && coalescer.unchanged(offer.getTrade())))
			{
				return; // over, and never seen running; or a login shows an order as it was left
			}
			// an offer that moved while logged out (first event at login) filled at some point since the account was
			// last watched (the last logout, or the last heartbeat after a hard exit)
			long since = watchedBefore(offer);
			long from = offer.getQuality() == Quality.OFFLINE && offer.getAtMin() <= 0 ? (since > 0 ? since : offer.getAtMax())
				: offer.getAtMin();
			coalescer.observe(offer.getTrade(), from, offer.getAtMax(), offer.getQuality(), waited);
		}

		/**
		 * An order its id doesn't tell: nothing is recorded under it, or that order had ended when this one was seen. Null: it is
		 * over, and nobody ever saw it run.
		 */
		private OfferSeen other(OfferSeen offer, String seenAs, List<TradeRecord> elsewhere, boolean waited) throws IOException
		{
			String was = offer.getTrade().getId();
			boolean ended = coalescer.hasRecorded(offer.getTrade());
			if (ended)
			{
				offer = offer.another(coalescer.lastSeen(offer.getTrade()));
			}
			int slot = offer.getTrade().getSlot();
			TradeRecord open = coalescer.openOrder(offer, elsewhere, waited);
			if (open == null && !ended)
			{
				open = coalescer.endedByLogin(offer, slotTrades.get());
			}
			if (open != null)
			{
				log.info("account {}: slot {} continues trade {} (seen as {})", hash, slot, open.getId(), was);
				offer = offer.withId(open.getId());
				if (ended)
				{
					replaced.put(was, new RecordedAs(open.getId(), open.getCreatedAt()));
				}
				else
				{
					remember(seenAs, open.getId());
				}
				coalescer.endOthers(slot, open.getId(), elsewhere, offer.getAtMax(), waited);
				return offer;
			}
			TradeRecord since = waited && !ended ? coalescer.recordedSince(offer, elsewhere) : null;
			if (since != null)
			{
				log.info("account {}: slot {}: trade {} is an earlier sight of {}", hash, slot, was, since.getId());
				remember(seenAs, since.getId());
				coalescer.seenAgain(since, offer);
				return null;
			}
			boolean past = !ended && FillCoalescer.isPast(offer, elsewhere, waited);
			if (past)
			{
				offer = offer.firstSeen();
			}
			TradeRecord finished = coalescer.finishedAlready(offer, elsewhere, waited);
			if (finished != null)
			{
				coalescer.seenAgain(finished, offer);
			}
			if (finished != null || offer.getStart() == OfferSeen.Start.OVER)
			{
				if (finished == null && fileWaits.getAsBoolean())
				{
					isOverAtLogin(watchedSince(offer).withId(seenAs));
				}
				coalescer.endOthers(slot, null, elsewhere, offer.getAtMax(), waited);
				return null;
			}
			if (ended)
			{
				offer = offer.withId(coalescer.anotherId(offer.getTrade()));
			}
			if (ended || past)
			{
				replaced.put(was, new RecordedAs(offer.getTrade().getId(), offer.getTrade().getCreatedAt()));
			}
			coalescer.endOthers(slot, offer.getTrade().getId(), elsewhere, offer.getAtMax(), waited);
			return offer;
		}

		/**
		 * The orders this client's tracker takes for ones that had ended while nobody watched, by those ones' ids, until it has
		 * their own ids. Not saved like {@link #aliases}: older sights of the ended order can still wait in a file.
		 */
		private final Map<String, RecordedAs> replaced = new HashMap<>();

		void loginSlots(List<SlotSnapshot> slots, long loginAt) throws IOException
		{
			geRead = true;
			if (!leased)
			{
				loginSlots = slots;
				loginSlotsAt = loginAt;
				loginSlotsIndex = queued.size();
				return;
			}
			reconcile(slots, loginAt);
		}

		private void reconcile(List<SlotSnapshot> slots, long loginAt) throws IOException
		{
			List<TradeRecord> elsewhere = inSlots();
			if (slots.stream().allMatch(SlotSnapshot::isEmpty)
				&& (!coalescer.activeTrades().isEmpty() || elsewhere.stream().anyMatch(t -> t.getState() == TradeState.ACTIVE)))
			{
				// an empty GE right after login is more likely not loaded yet than collected elsewhere: keep the active trades
				// open, whoever recorded them (the next order in their slot, or the next login, ends them)
				log.info("GE slots look empty at login with active trades; not closing them");
				return;
			}
			long since = offlineSince();
			coalescer.reconcileLogin(slots, elsewhere, since > 0 ? since : loginAt, loginAt);
		}

		/** The slots are what the GE shows: they were read since the login. */
		boolean geRead;

		/** Kept until the file is in, over a restart too. The next order in its slot isn't the one 1.x had open there. */
		private void isOverAtLogin(OfferSeen offer) throws IOException
		{
			List<OfferSeen> over = overAtLogin();
			// (the first login that shows it says it was over by then: at the next one it was so long before)
			if (over.stream().noneMatch(o -> o.getTrade().getId().equals(offer.getTrade().getId())))
			{
				over.add(offer);
				writeSession(s -> s.add(OVER, OfferSeen.toJson(over.subList(Math.max(0, over.size() - MAX_OVER), over.size()))), false);
			}
			notePlaced(offer.getTrade().getSlot(), offer.getAtMax());
		}

		private List<OfferSeen> overAtLogin()
		{
			JsonElement saved = session().get(OVER);
			try
			{
				return saved == null ? new ArrayList<>() : OfferSeen.fromJson(saved.getAsJsonArray());
			}
			catch (RuntimeException e)
			{
				log.debug("account {}: {} of session.json is unreadable", hash, OVER, e);
				return new ArrayList<>();
			}
		}

		private Map<String, String> aliases;

		private Map<String, String> aliases()
		{
			if (aliases == null)
			{
				aliases = new LinkedHashMap<>();
				JsonElement saved = session().get(ALIASES);
				if (saved != null && saved.isJsonObject())
				{
					saved.getAsJsonObject().entrySet().forEach(e -> aliases.put(e.getKey(), e.getValue().getAsString()));
				}
			}
			return aliases;
		}

		private void notePlaced(Integer slot, long at) throws IOException
		{
			if (slot != null && placedAt(session(), slot) < at)
			{
				writeSession(j ->
				{
					JsonObject placed = j.has(PLACED) ? j.getAsJsonObject(PLACED) : new JsonObject();
					placed.addProperty(String.valueOf(slot), at);
					j.add(PLACED, placed);
				}, false);
			}
		}

		/** Saved before the snapshot is recorded. */
		private void remember(String id, String trade) throws IOException
		{
			aliases().put(id, trade);
			while (aliases.size() > MAX_ALIASES)
			{
				aliases.remove(aliases.keySet().iterator().next());
			}
			writeSession(j ->
			{
				JsonObject o = new JsonObject();
				aliases.forEach(o::addProperty);
				j.add(ALIASES, o);
			}, false);
		}

		/**
		 * Offers that waited while the account was open here, in the order seen: everything journaled is from before them, but for what
		 * 1.x saved meanwhile. What can't be recorded now is queued like any offer.
		 */
		void record(PreAccountStore.Waiting w) throws IOException
		{
			Exception failed = null;
			long in1x = v1.fileName() == null ? 0 : v1.lastLook();
			try
			{
				coalescer.catchUp(); // the lines they waited for can be of orders this player has open
			}
			catch (IOException | RuntimeException e)
			{
				failed = e;
			}
			for (int i = 0; i <= w.snapshots.size(); i++)
			{
				try
				{
					if (w.slots != null && i == w.slotsIndex)
					{
						loginSlots(w.slots, w.slotsAt);
					}
					if (i < w.snapshots.size())
					{
						observe(w.snapshots.get(i), w.snapshots.get(i).getAtMax() < in1x);
					}
				}
				catch (IOException | RuntimeException e)
				{
					failed = failed == null ? e : failed;
				}
			}
			if (failed != null)
			{
				throw failed instanceof IOException ? (IOException) failed : new IOException(failed);
			}
		}

		/**
		 * When the account was last watched before a login showed the offer, 0: not known. One that waited says it itself
		 * ({@link #watchedSince}): there can have been a session since, and that one says nothing about what was known then.
		 */
		private long watchedBefore(OfferSeen o)
		{
			long since = offlineSince();
			return o.getAtMin() > 0 ? o.getAtMin() : since <= o.getAtMax() ? since : 0;
		}

		/** An offer that will wait: what moved while logged out did since the account was last watched, as of now. */
		OfferSeen watchedSince(OfferSeen o)
		{
			long since = o.getQuality() == Quality.OFFLINE && o.getAtMin() <= 0 ? offlineSince() : 0;
			return since <= 0 ? o : new OfferSeen(o.getTrade(), Math.min(since, o.getAtMax()), o.getAtMax(), o.getQuality(), o.getStart(),
				o.getUnfilledAt());
		}

		/** Every id of the tracker's that is recorded as something else in this session. */
		Map<String, RecordedAs> renamed()
		{
			Map<String, RecordedAs> out = new HashMap<>(replaced);
			aliases().keySet().forEach(id -> out.put(id, recordedAs(id)));
			return out;
		}

		/** What a snapshot of the tracker's is recorded as. */
		RecordedAs recordedAs(String id)
		{
			String known = leased ? aliases().getOrDefault(id, id) : id;
			return replaced.getOrDefault(known, new RecordedAs(known, null));
		}

		void flushDue(long now) throws IOException
		{
			if (leased)
			{
				coalescer.flushDue(now);
			}
		}

		/**
		 * The live tracker's state ({@link SessionState}) changed: written into {@code session.json} under the player
		 * lease, else kept here until the lease comes (written at once then, or with the logout time at {@link #stop}).
		 */
		void saveLive(SessionState s) throws IOException
		{
			live = s;
			if (leased)
			{
				writeLive(false);
			}
		}

		private void writeLive(boolean durable) throws IOException
		{
			SessionState s = live;
			if (s == null)
			{
				return;
			}
			writeSession(s::writeTo, durable);
			if (live == s)
			{
				live = null;
			}
		}

		/** Minute tick while logged in: remembers that the account was watched until now. */
		void heartbeat(long now) throws IOException
		{
			if (leased)
			{
				writeSession(LAST_SEEN, now, false);
			}
		}

		/**
		 * Logout, switch or shutdown: every buffered fill goes to the inbox, the logout time is saved, and the lease
		 * goes (the next client playing the account takes it). Snapshots that never got the lease stay in the pending
		 * file for the next player.
		 */
		void stop(long now) throws IOException
		{
			if (!leased)
			{
				persistQueued();
				return;
			}
			IOException failed = null;
			try
			{
				try
				{
					coalescer.flushAll();
				}
				catch (IOException e)
				{
					// slots.json keeps what didn't reach the inbox: the next player recovers it
					failed = e;
				}
				try
				{
					if (!foldOnly)
					{
						// the tracker's last state and the logout time in one write
						SessionState s = live;
						writeSession(j ->
						{
							if (s != null)
							{
								s.writeTo(j);
							}
							j.addProperty(LAST_LOGOUT, now);
						}, true);
						live = null;
					}
					else
					{
						writeLive(false);
					}
				}
				catch (IOException e)
				{
					if (failed == null)
					{
						failed = e;
					}
				}
				if (failed == null)
				{
					unfilled(now);
				}
			}
			finally
			{
				// always let the lease go (a store a newer build wrote refuses writes: the next player, there, folds
				// what is left)
				store.releasePlayer();
				leased = false;
			}
			if (failed != null)
			{
				throw failed;
			}
		}

		/**
		 * The orders that run with nothing filled are recorded too, once each: one can finish while the account is logged out, and be
		 * collected on another PC, which would only see an order that is over and nobody knows of. One that ended with nothing ends here.
		 */
		void unfilled(long now) throws IOException
		{
			if (!leased || !geRead || foldOnly || !syncs.getAsBoolean())
			{
				return;
			}
			Map<Integer, TradeRecord> running = new HashMap<>();
			unfilledSlots().forEach(t -> running.put(t.getSlot(), t));
			List<TradeRecord> elsewhere = slotTrades.get();
			for (int slot = 0; slot < 8; slot++)
			{
				TradeRecord t = running.get(slot);
				// (as the live tracker records it with its first fill: from when it was placed, seen until now)
				coalescer.unfilled(slot, t == null ? null : t.toBuilder().createdAt(Math.min(t.getUpdatedAt(), now)).updatedAt(now)
					.source(GeOfferTracker.SOURCE).build(), elsewhere, now);
			}
		}

		/** Process exit: like {@link #stop}, logged instead of thrown. */
		void close(long now)
		{
			try
			{
				stop(now);
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("account {}: couldn't save everything at exit; slots.json keeps it for the next session", hash, e);
			}
			store.releasePlayer();
			leased = false;
		}

		// ------------------------------------------------------------------ pending snapshots

		private String pendingName()
		{
			return PENDING_PREFIX + clientId + ".json";
		}

		/**
		 * Offers this client saw before the account opened here ({@link PreAccountStore#take}) come first; they are saved
		 * in this account's pending file before the pre-account copy goes, so a crash in between keeps them (recorded
		 * once anyway: the coalescer's identity rules).
		 */
		void adopt(PreAccountStore.Waiting w)
		{
			if (w == null)
			{
				return;
			}
			queued.addAll(0, w.snapshots);
			if (loginSlots != null)
			{
				loginSlotsIndex += w.snapshots.size();
			}
			else if (w.slots != null)
			{
				loginSlots = w.slots;
				loginSlotsAt = w.slotsAt;
				loginSlotsIndex = w.slotsIndex;
			}
			persistQueued();
		}

		/** What {@link #tryLease} left for later: the other PCs' lines it waited for are here. */
		void foldEarlier() throws IOException
		{
			coalescer.catchUp();
			foldPending();
			foldPreAccount();
		}

		/** Other clients' offers seen before the account opened there (they exited, or haven't opened it yet). */
		private void foldPreAccount() throws IOException
		{
			foldPreAccount(Long.MAX_VALUE);
		}

		private void foldPreAccount(long until) throws IOException
		{
			if (preAccount == null)
			{
				return;
			}
			for (PreAccountStore.Claimed c : preAccount.claimOthers(hash, until))
			{
				PreAccountStore.Waiting w = c.waiting;
				for (int i = 0; i <= w.snapshots.size(); i++)
				{
					if (w.slots != null && i == w.slotsIndex)
					{
						reconcile(w.slots, w.slotsAt);
					}
					if (i < w.snapshots.size())
					{
						observeLeased(w.snapshots.get(i), true);
					}
				}
				log.info("account {}: recorded {} offers another client saw before the account opened there", hash,
					c.waiting.snapshots.size());
				preAccount.done(hash, c);
			}
		}

		void persistQueued()
		{
			try
			{
				if (queued.isEmpty())
				{
					deleteOwnPending();
					return;
				}
				JsonObject root = new JsonObject();
				root.addProperty("v", 1);
				root.add("snapshots", OfferSeen.toJson(queued));
				AtomicFiles.write(store.directory(), pendingName(), root.toString().getBytes(StandardCharsets.UTF_8), false);
			}
			catch (IOException e)
			{
				log.warn("account {}: couldn't save the snapshots waiting for the player lease", hash, e);
			}
		}

		private void deleteOwnPending()
		{
			try
			{
				store.directory().joinSegment(pendingName()).deleteIfExists();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove {}", pendingName(), e);
			}
		}

		/** Snapshots other clients left waiting (they exited or crashed before getting the lease), oldest file first. */
		@SuppressWarnings("deprecation")
		private void foldPending() throws IOException
		{
			foldPending(Long.MAX_VALUE);
		}

		/** @param until only what was written by then */
		@SuppressWarnings("deprecation")
		private void foldPending(long until) throws IOException
		{
			List<Filepath> files = new ArrayList<>();
			try (Stream<Filepath> s = Dirs.listing(store.directory()))
			{
				Iterator<Filepath> it = s.iterator();
				while (it.hasNext())
				{
					Filepath f = it.next();
					String n = f.getFileName();
					if (n.startsWith(PENDING_PREFIX) && n.endsWith(".json") && !n.equals(pendingName())
						&& PreAccountStore.writtenBy(f, until))
					{
						files.add(f);
					}
				}
			}
			files.sort((x, y) ->
			{
				try
				{
					return Long.compare(x.getLastModifiedTime().toMillis(), y.getLastModifiedTime().toMillis());
				}
				catch (IOException e)
				{
					return 0;
				}
			});
			int n = 0;
			for (Filepath file : files)
			{
				// claimed before it is read: its owner may still be waiting and write it again meanwhile (a new
				// snapshot); deleting the file after reading it dropped that snapshot. What the owner writes after the
				// claim is a new file, folded later or recorded by the owner itself.
				String name = file.getFileName();
				Filepath f = store.directory().joinSegment(name.substring(0, name.length() - ".json".length())
					+ ".folding-" + clientId + "-" + store.options().now() + "-" + (n++) + ".json");
				try
				{
					file.moveTo(f, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
				}
				catch (IOException e)
				{
					log.debug("account {}: {} went meanwhile (its owner took it back)", hash, name, e);
					continue;
				}
				try
				{
					JsonObject root = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
						.getAsJsonObject();
					for (OfferSeen offer : OfferSeen.fromJson(root.getAsJsonArray("snapshots")))
					{
						observeLeased(offer, true);
					}
					log.info("account {}: recorded the snapshots {} left waiting", hash, name);
				}
				catch (RuntimeException e)
				{
					log.warn("account {}: {} is unreadable; kept aside", hash, f.getFileName(), e);
					f.moveTo(store.directory().joinSegment(f.getFileName() + ".unreadable-" + store.options().now()));
					continue;
				}
				f.deleteIfExists();
			}
		}
	}

	/** Starts playing here (login). Any client. */
	Player play(String clientId, long loginAt)
	{
		if (player == null)
		{
			player = new Player(clientId, loginAt);
		}
		return player;
	}

	// ------------------------------------------------------------------ session.json (player-owned)

	@SuppressWarnings("deprecation")
	private JsonObject session()
	{
		try
		{
			byte[] data = store.readFile(SESSION_FILE);
			if (data != null)
			{
				return new JsonParser().parse(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("session.json of {} unreadable", hash, e);
		}
		return new JsonObject();
	}

	private void writeSession(String key, long value, boolean durable) throws IOException
	{
		writeSession(s -> s.addProperty(key, value), durable);
	}

	/** Read, change, write back (tmp + rename): keys other writers of the file own are kept. Player lease only. */
	private void writeSession(java.util.function.Consumer<JsonObject> change, boolean durable) throws IOException
	{
		JsonObject s = session();
		change.accept(s);
		store.writePlayerFile(SESSION_FILE, s.toString().getBytes(StandardCharsets.UTF_8), durable);
	}

	/**
	 * The live tracker's state as {@code session.json} has it (or as the player holds it, not written yet), with the
	 * upgrade's seed applied once ({@link #liveSeed}). Ledger thread; reads without the lease (the file is replaced
	 * whole, never seen half written).
	 */
	SessionState liveSession()
	{
		SessionState s = player != null && player.live != null ? player.live : SessionState.read(session());
		return s.isSeeded() ? s : s.seededFrom(liveSeed());
	}

	/** The tracker's state as {@code session.json} holds it now (another client may have written it since). */
	SessionState fileSession()
	{
		return SessionState.read(session());
	}

	/** The v1 file's limits and session the upgrade wrote, or null (no v1 file, or upgraded before seeds). */
	SessionState liveSeed()
	{
		return LiveSeed.read(store.state().json());
	}

	private long sessionValue(String key)
	{
		JsonObject s = session();
		long v = s.has(key) ? s.get(key).getAsLong() : 0;
		// before session.json existed, the account state carried it
		JsonObject old = store.state().section(SECTION);
		return Math.max(v, old.has(key) ? old.get(key).getAsLong() : 0);
	}

	long lastLogoutAt()
	{
		return sessionValue(LAST_LOGOUT);
	}

	/**
	 * Since when fills seen at login happened while nobody watched: the last logout, or the last minute the account
	 * was seen logged in when its client exited without one (closed with the X, crash). 0 = unknown.
	 */
	long offlineSince()
	{
		return Math.max(lastLogoutAt(), sessionValue(LAST_SEEN));
	}

	void close()
	{
		detach();
		store.releaseLease();
		store.releasePlayer();
	}
}
