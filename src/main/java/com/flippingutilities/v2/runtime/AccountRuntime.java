package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.ledger.LedgerEngine;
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
import java.util.List;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * One upgraded account in this client (ledger thread only). Two independent roles (docs/v2/multi-client.md):
 * <ul>
 * <li><b>Writer side</b>, while this client is the profile's writer ({@link V2Runtime}): the v1 dual-write and
 * re-import ({@link V1Sync}), journaling the account's inbox, sealing. The store writes through the engine
 * ({@link AccountStore.Appender}), so what the v1 re-import journals is matched at once.</li>
 * <li><b>Player side</b>, while the account is logged in here ({@link Player}): the fill coalescer, recording into the
 * account's inbox under the account's player lease, and {@code session.json} (last logout, last seen).</li>
 * </ul>
 * Every client's 1.x stops saving an upgraded account's v1 file ({@link #handedOver}): the writer dual-writes it.
 */
@Slf4j
final class AccountRuntime
{
	static final String SECTION = "runtime";
	static final String LAST_LOGOUT = "lastLogoutAt";
	/** Last minute this account was seen logged in (a lower bound for offline fills after a hard exit). */
	static final String LAST_SEEN = "lastSeenAt";
	/** Player-owned state of the account (last logout, last seen), beside the writer-owned account.json. */
	static final String SESSION_FILE = "session.json";
	/** Snapshots a client recorded while it waited for the player lease ({@code pending-<client>.json}). */
	static final String PENDING_PREFIX = "pending-";
	/** Consecutive failed writes after which the account falls back to 1.x (review M5). */
	static final int MAX_WRITE_FAILURES = 3;

	final String hash;
	final AccountStore store;
	final Inbox inbox;
	final V1Sync v1;
	/** Display name of the linked v1 file ({@code <rsn>.json} without the extension), or null. Ledger thread. */
	String v1Name;
	/** This client's 1.x stopped saving the account's v1 file ({@code Host.handOver}). */
	boolean handedOver;
	/** Writes that failed in a row, the last error, and when the account fell back to 1.x because of them. */
	int writeFailures;
	String lastWriteError;
	long degradedAt;
	/** Writes failed since the start of the session (self-check). */
	long writeFailuresTotal;

	// ------------------------------------------------------------------ writer side

	/** A finished trade since the last v1 write: write it at the next tick, not in five minutes (review M9). */
	boolean v1Due;
	/** Tests only: recording a snapshot it accepts fails, as a write the file system refuses. */
	static volatile java.util.function.Predicate<TradeRecord> failObserveForTest;

	/** Inbox lines were journaled since the last v1 write: written as soon as the player lets the account go. */
	boolean v1AfterPlayer;
	/**
	 * The v1 file may lack journal lines a write had to skip (its 2.0 player left too long ago, see
	 * {@link #v1WriteSafe}): written at the next moment no 1.x client can be playing the account. True when the
	 * runtime opens (a writer before this one may have skipped one), and when this client takes the writer role while
	 * the file lacks journal lines (the previous writer let go or crashed before writing them); a write clears it.
	 */
	boolean v1Owed = true;
	/**
	 * A newer build wrote the account (read-only here) and this client gave it back to its 1.x: noticed once, when it
	 * opened that way or the newer client stamped it meanwhile.
	 */
	boolean newerHandled;
	/** How far this client journaled the inbox (writer only; null = read inbox.ack first). */
	Inbox.Pos inboxPos;
	/** An inbox batch that failed with an IO error: retried, and counted once. */
	boolean inboxFailing;
	private long lastV1Write;

	// ------------------------------------------------------------------ player side

	/** Non-null while the account is logged in here. */
	Player player;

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
	 * Start of writing (start, or this client became the writer): 1.x changes to the v1 file first (another client in
	 * Classic mode, an older plugin, or a rollback; also after confirmation, when the file moved since 2.0 stopped
	 * writing it). Runs before the engine writes through this store, so the engine's open replays what this journals.
	 */
	ConversionReport catchUp() throws IOException
	{
		if (!store.holdsLease() || store.isReadOnly())
		{
			return null;
		}
		if (v1.isActive())
		{
			return v1.checkForExternalChanges();
		}
		if (v1.fileName() != null && changedSinceConfirm())
		{
			log.info("{} changed after the upgrade was confirmed (1.x ran on it): importing what is new", v1.fileName());
			return v1.importNow();
		}
		return null;
	}

	boolean changedSinceConfirm()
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

	/**
	 * The v1 file is as the writer last wrote or imported it: nothing 1.x saved waits for a re-import. A player waits
	 * for this before recording (an account just upgraded while this client's 1.x still had unsaved offers of it), so
	 * the same offers can't reach the journal twice, once from the v1 file and once from the coalescer.
	 */
	boolean v1Settled()
	{
		if (v1.fileName() == null)
		{
			return true;
		}
		if (!v1.isActive())
		{
			// confirmed: 2.0 no longer writes it, but a Classic or 1.x client may still save it
			return !changedSinceConfirm();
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

	/**
	 * Dual-write (debounced like 1.x saves: every {@link V2Runtime#V1_WRITE_MS}; at the next tick after a trade
	 * finished; forced at logout and shutdown). Writer only.
	 */
	boolean writeV1(long now, Runnable beforeV1Write, boolean force) throws IOException
	{
		if (!store.holdsLease() || !v1.isActive() || store.isReadOnly())
		{
			return false;
		}
		if (!force && !v1Due && now - lastV1Write < V2Runtime.V1_WRITE_MS)
		{
			return false;
		}
		lastV1Write = now;
		v1Due = false;
		v1AfterPlayer = false;
		if (beforeV1Write != null)
		{
			beforeV1Write.run();
		}
		boolean wrote = v1.flush();
		v1Owed = false;
		return wrote;
	}

	/**
	 * True when writing the v1 file now can't make a 1.x client drop offers it hasn't saved (1.x reloads a file another
	 * client wrote and drops them): a 2.0 player holds the account (the game allows one session per account, so no
	 * 1.x client plays it), or its 2.0 player left at most {@link V2Runtime#V1_AFTER_PLAYER_MS} ago (no client can
	 * have logged it in and recorded an offer yet). Otherwise a 1.x client may be playing it: the write waits.
	 */
	boolean v1WriteSafe(long now)
	{
		return !store.playerFree() || now - offlineSince() <= V2Runtime.V1_AFTER_PLAYER_MS;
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
		FillCoalescer coalescer;
		/** Observations waiting for the lease: {TradeRecord, atMin, atMax, Quality}. */
		final List<Object[]> queued = new ArrayList<>();
		/** Login slots waiting for the lease, and when they were read. */
		List<SlotSnapshot> loginSlots;
		long loginSlotsAt;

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
			try
			{
				coalescer.recover();
				foldPending();
				for (Object[] q : new ArrayList<>(queued))
				{
					observeLeased((TradeRecord) q[0], (Long) q[1], (Long) q[2], (Quality) q[3]);
					queued.remove(q);
				}
				deleteOwnPending();
				if (loginSlots != null)
				{
					List<SlotSnapshot> s = loginSlots;
					loginSlots = null;
					reconcile(s, loginSlotsAt);
				}
			}
			catch (IOException | RuntimeException e)
			{
				// what didn't make it stays in memory (and in the pending file) for the next try
				persistQueued();
				throw e;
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
			long since = offlineSince();
			coalescer.reconcileLogin(slots, since > 0 ? since : loginAt, loginAt);
		}

		/**
		 * 1.x gives a snapshot the id of the earlier snapshot of its order only when its loaded history holds that
		 * snapshot. After a restart it may not (the v1 file isn't written once confirmed, and only every few minutes
		 * before), and a new id for an order already open here would count its fills twice. A snapshot with an unknown
		 * id that matches the order active in its slot (same item, side and size, never less filled) continues that
		 * order.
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

		void flushDue(long now) throws IOException
		{
			if (leased)
			{
				coalescer.flushDue(now);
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
				coalescer.flushAll();
			}
			catch (IOException e)
			{
				// slots.json keeps what didn't reach the inbox: the next player recovers it
				failed = e;
			}
			try
			{
				writeSession(LAST_LOGOUT, now, true);
			}
			catch (IOException e)
			{
				if (failed == null)
				{
					failed = e;
				}
			}
			store.releasePlayer();
			leased = false;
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

		private void persistQueued()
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
		JsonObject s = session();
		s.addProperty(key, value);
		store.writePlayerFile(SESSION_FILE, s.toString().getBytes(StandardCharsets.UTF_8), durable);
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
