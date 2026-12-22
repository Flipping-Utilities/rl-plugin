package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.migration.LiveSeed;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.InboxFactLog;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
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
	/** What the account bought lately (its GE limits), or null before its first login here. */
	RecentBuys recentBuys;
	/**
	 * The journal's trades still open in a GE slot, whoever recorded them. The fill coalescer only knows those this
	 * profile's players recorded: a 1.x client on the profile, or another PC, can have recorded the first part of an order.
	 */
	java.util.function.Supplier<List<TradeRecord>> openTrades = Collections::emptyList;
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
		relinkName();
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

	/** The escape hatch: 2.0's trades into the v1 file, on request (writer, ledger thread). See {@link V1Sync#writeNow}. */
	boolean writeV1Copy(boolean createIfMissing) throws IOException
	{
		if (!store.holdsLease() || store.isReadOnly())
		{
			throw new IOException("another RuneLite client writes this account");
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
		/** Observations waiting for the lease: {TradeRecord, atMin, atMax, Quality}. */
		final List<Object[]> queued = new ArrayList<>();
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
				for (JsonElement e : root.getAsJsonArray("snapshots"))
				{
					JsonObject o = e.getAsJsonObject();
					queued.add(new Object[]{RecordCodec.fromJson(o.getAsJsonObject("t")), o.get("a0").getAsLong(),
						o.get("a1").getAsLong(), Quality.fromWire(o.get("q").getAsString())});
				}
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
			leased = true;
			inbox.forgetWriteSegment();
			coalescer = new FillCoalescer(new InboxFactLog(store, inbox, afterAppend, direct));
			coalescer.setListener((t, seq, qty, from, to, q) ->
			{
				if (recentBuys != null && t.isBuy())
				{
					recentBuys.observed(t.getId(), seq, t.getItemId(), qty, from, to, q, store.options().now());
				}
			});
			try
			{
				coalescer.recover();
				foldPending();
				foldPreAccount();
				List<Object[]> batch = new ArrayList<>(queued);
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
					Object[] q = batch.get(i);
					observeLeased((TradeRecord) q[0], (Long) q[1], (Long) q[2], (Quality) q[3]);
					queued.remove(q);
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

		void observe(TradeRecord t, long atMin, long atMax, Quality q) throws IOException
		{
			if (!leased)
			{
				queued.add(new Object[]{t, atMin, atMax, q});
				persistQueued();
				return;
			}
			if (queued.isEmpty())
			{
				try
				{
					observeLeased(t, atMin, atMax, q);
					return;
				}
				catch (IOException | RuntimeException e)
				{
					// not recorded: it waits (in memory and in the pending file) and is tried again, never dropped
					queued.add(new Object[]{t, atMin, atMax, q});
					persistQueued();
					throw e;
				}
			}
			// earlier snapshots wait after a failure: this one goes after them, in order
			queued.add(new Object[]{t, atMin, atMax, q});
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
				for (Object[] w : new ArrayList<>(queued))
				{
					observeLeased((TradeRecord) w[0], (Long) w[1], (Long) w[2], (Quality) w[3]);
					queued.remove(w);
				}
				deleteOwnPending();
			}
			catch (IOException | RuntimeException e)
			{
				persistQueued();
				throw e;
			}
		}

		private List<LedgerRecord> observeLeased(TradeRecord t, long atMin, long atMax, Quality q) throws IOException
		{
			java.util.function.Predicate<TradeRecord> fail = failObserveForTest;
			if (fail != null && fail.test(t))
			{
				throw new IOException("injected write failure");
			}
			// an offer that moved while logged out (first event at login) filled at some point since the account was
			// last watched (the last logout, or the last heartbeat after a hard exit)
			long since = offlineSince();
			long from = q == Quality.OFFLINE && atMin <= 0 ? (since > 0 ? since : atMax) : atMin;
			return coalescer.observe(continued(t), from, atMax, q);
		}

		void loginSlots(List<SlotSnapshot> slots, long loginAt) throws IOException
		{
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
			boolean allEmpty = slots.stream().allMatch(s -> s.getItemId() == 0);
			if (allEmpty && !coalescer.activeTrades().isEmpty())
			{
				// an empty GE right after login is more likely not loaded yet than collected elsewhere: keep the
				// active trades open (the next offer event or login settles them)
				log.info("GE slots look empty at login with {} active trades; not closing them", coalescer.activeTrades().size());
				return;
			}
			for (SlotSnapshot s : slots)
			{
				adoptOpen(s.getSlot(), s.getItemId(), s.isBuy(), s.getTotalQty(), s.getFilledQty(), s.getSpent(), s.getListedPrice());
			}
			long since = offlineSince();
			coalescer.reconcileLogin(slots, since > 0 ? since : loginAt, loginAt);
		}

		/**
		 * 1.x gives a snapshot the id of the earlier snapshot of its order only when its loaded history holds that
		 * snapshot. After a restart it may not (the v1 file isn't written once confirmed, and only every few minutes
		 * before), and a new id for an order already open here would count its fills twice. A snapshot with an unknown
		 * id that matches the order active in its slot (same item, side and size, never less filled, not listed at another
		 * price) continues that order.
		 */
		TradeRecord continued(TradeRecord t) throws IOException
		{
			if (t.getSlot() == null)
			{
				return t;
			}
			// remembered: once that trade is finished nothing else tells that the two ids are one order, and its last
			// snapshot can come again (a restart before the tracker's state was saved, another client)
			String known = aliases().get(t.getId());
			if (known != null)
			{
				return t.toBuilder().id(known).build();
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
					&& a.getTotalQty() == t.getTotalQty() && a.getFilledQty() <= t.getFilledQty() && a.getSpent() <= t.getSpent()
					&& samePrice(a, t.getOfferPrice()))
				{
					match = a;
				}
			}
			if (match == null)
			{
				match = adoptOpen(t.getSlot(), t.getItemId(), t.isBuy(), t.getTotalQty(), t.getFilledQty(), t.getSpent(), t.getOfferPrice());
			}
			if (match == null)
			{
				return t;
			}
			log.info("snapshot {} continues the open trade {} in slot {}", t.getId(), match.getId(), t.getSlot());
			remember(t.getId(), match.getId());
			return t.toBuilder().id(match.getId()).createdAt(Math.min(match.getCreatedAt(), t.getCreatedAt())).build();
		}

		/**
		 * The open trade someone else recorded that this slot continues (same item, side, size and price, never less
		 * filled), given to the coalescer; null when there is none, or the slot's order is known here already.
		 */
		private TradeRecord adoptOpen(int slot, int item, boolean buy, long total, long filled, long spent, Long price)
			throws IOException
		{
			for (TradeRecord a : coalescer.activeTrades())
			{
				if (a != null && a.getSlot() != null && a.getSlot() == slot && a.getItemId() == item && a.isBuy() == buy
					&& a.getTotalQty() == total && a.getFilledQty() <= filled)
				{
					return null;
				}
			}
			TradeRecord match = null;
			for (TradeRecord a : openTrades.get())
			{
				if (a.getSlot() == slot && a.getItemId() == item && a.isBuy() == buy && a.getTotalQty() == total
					&& a.getFilledQty() <= filled && a.getSpent() <= spent && samePrice(a, price)
					&& (match == null || a.getUpdatedAt() > match.getUpdatedAt()))
				{
					match = a;
				}
			}
			if (match != null)
			{
				log.info("account {}: slot {} continues trade {}, recorded elsewhere", hash, slot, match.getId());
				coalescer.adopt(match);
			}
			return match;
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

		/** The trade id a snapshot of the tracker's is recorded under. */
		String recordedAs(String id)
		{
			return leased ? aliases().getOrDefault(id, id) : id;
		}

		/**
		 * The open trade can be the order listed at {@code price}. Listed at another price, it was cancelled and listed again.
		 * 1.x doesn't keep the listed price: then what it paid tells, a buy never costs more than listed and a sale never
		 * brings less.
		 */
		private boolean samePrice(TradeRecord open, Long price)
		{
			Long listed = open.getOfferPrice();
			if (price == null || price <= 0)
			{
				return true;
			}
			if (listed != null && listed > 0)
			{
				return listed.longValue() == price.longValue();
			}
			long atPrice = price * open.getFilledQty();
			return open.isBuy() ? open.getSpent() <= atPrice : open.getSpent() + open.getFilledQty() > atPrice;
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

		/** Other clients' offers seen before the account opened there (they exited, or haven't opened it yet). */
		private void foldPreAccount() throws IOException
		{
			if (preAccount == null)
			{
				return;
			}
			for (PreAccountStore.Claimed c : preAccount.claimOthers(hash))
			{
				for (Object[] q : c.waiting.snapshots)
				{
					observeLeased((TradeRecord) q[0], (Long) q[1], (Long) q[2], (Quality) q[3]);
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
				JsonArray arr = new JsonArray();
				for (Object[] q : queued)
				{
					JsonObject o = new JsonObject();
					o.add("t", RecordCodec.toJson((TradeRecord) q[0]));
					o.addProperty("a0", (Long) q[1]);
					o.addProperty("a1", (Long) q[2]);
					o.addProperty("q", ((Quality) q[3]).wire());
					arr.add(o);
				}
				JsonObject root = new JsonObject();
				root.addProperty("v", 1);
				root.add("snapshots", arr);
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
			List<Filepath> files = new ArrayList<>();
			try (Stream<Filepath> s = Dirs.listing(store.directory()))
			{
				Iterator<Filepath> it = s.iterator();
				while (it.hasNext())
				{
					Filepath f = it.next();
					String n = f.getFileName();
					if (n.startsWith(PENDING_PREFIX) && n.endsWith(".json") && !n.equals(pendingName()))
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
					for (JsonElement e : root.getAsJsonArray("snapshots"))
					{
						JsonObject o = e.getAsJsonObject();
						observeLeased((TradeRecord) RecordCodec.fromJson(o.getAsJsonObject("t")), o.get("a0").getAsLong(),
							o.get("a1").getAsLong(), Quality.fromWire(o.get("q").getAsString()));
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
