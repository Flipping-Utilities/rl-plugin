package com.flippingutilities.v2.sync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Sync v2 client: keeps the local ledger and the site in step, with any number of PCs on one site account.
 *
 * <p>Each {@link #tick} (every few seconds from the sync thread; the work itself only runs every
 * {@link #SYNC_INTERVAL_MS} unless {@link #requestSync()} asks for it sooner, or a lease is due):</p>
 * <ol>
 *   <li>{@code hello} once per session: protocol check; on {@code resync} (the site lost data) the cursor goes back to
 *   0 and every local record is queued again.</li>
 *   <li>Push facts and choices (no lease needed): the account record registers the account, which the lease needs.</li>
 *   <li>Leases: the accounts logged in on this PC, and those with work only a writer can do
 *   ({@link SyncLedger#needsWriter}: results computed offline), if this PC plays them ({@link SyncLedger#playedHere}).
 *   An account this PC never played (its history came from the site or other devices) is never leased nor has derived
 *   lines pushed from here, whatever the ledger says waits: its writer, or the site, writes its results (counted in
 *   the status). Held ones are renewed every {@code renewMs}; one no longer needed is released.</li>
 *   <li>Pull until {@code hasMore} is false and apply what other devices wrote. Records of accounts this PC can't take
 *   yet (not upgraded here) are held: pulled again from where they started once it can.</li>
 *   <li><b>Pull before match</b>: an account whose lease this PC holds becomes a writer once the cursor has reached the
 *   lease's {@code acquiredRev}; the ledger then derives what waited, and the round pushes the derived lines.</li>
 * </ol>
 * <b>Local mode</b>: with sync off (signed out) or the site unreachable for {@link #LOCAL_AFTER_MS}, this PC writes the
 * results of every account it plays on its own, as without sync (one only pulled here stays a follower). Back online, the accounts follow again until their leases are
 * settled; derived lines another device's lease refuses are dropped, the holder's results replace them.
 *
 * <p>Network and server failures back off exponentially (5 s → 5 min, or {@code Retry-After}); nothing is lost
 * meanwhile because the outbox is the ledger's journal.</p>
 */
@Slf4j
public class SyncV2Engine
{
	public static final long SYNC_INTERVAL_MS = 30_000;
	static final long MIN_BACKOFF_MS = 5_000;
	static final long MAX_BACKOFF_MS = 300_000;
	/** Offline this long (or since start without a sync): local mode. One lease TTL: another PC may take over by then. */
	public static final long LOCAL_AFTER_MS = 120_000;
	/** Bounds one tick's work so a huge first upload doesn't hog the sync thread. */
	static final int MAX_PAGES_PER_TICK = 100;

	private final SyncTransport transport;
	private final SyncLedger ledger;
	private final SyncV2Host host;
	private final LongSupplier clock;
	private final Random jitter;

	private SyncWire.Hello hello;
	private String game;
	/** Per account: the last lease answer and this client's view of it. */
	private final Map<String, LeaseState> leases = new TreeMap<>();
	private long cursor = -1;
	private Map<String, Long> held;
	private long nextSyncAt;
	private int failures;
	private long backoffUntil;
	/** Every account written here without leases (sync off, or offline for long). */
	private boolean local;
	/** Last time a round got through (or the session started). */
	private long lastOkAt = -1;
	/** The last round failed for the network (the stop then doesn't wait on HTTP timeouts). */
	private boolean lastFailureOffline;
	private long lastFailureAt;
	/** Accounts whose lease the site refused as another user's, until when they are left alone. */
	private final Map<String, Long> foreignUntil = new TreeMap<>();
	/** Foreign accounts this PC writes itself (nothing of them is synced). */
	private final Set<String> foreignWriters = new TreeSet<>();
	/** Accounts refused a lease or a push this session: never played on this PC (logged once each, status). */
	private final Set<String> notPlayed = new TreeSet<>();
	/** Local mode: accounts logged in here that write (one logged in meanwhile writes from then on). */
	private final Set<String> localPlayers = new TreeSet<>();
	/** Pages a stop pushes at most (it blocks the stop thread). */
	static final int STOP_PAGES = 4;
	/** What a stop's lease releases may wait in all (each is one HTTP call; the rest are left to expire). */
	static final long STOP_RELEASE_NANOS = 5_000_000_000L;
	/** The site's push page size from the last hello (a stop after a failed round has no hello). */
	private int maxPushRecords = 1000;
	/** The last round found an incompatible site: nothing is sent to it until a hello says otherwise. */
	private boolean incompatible;
	static final long FOREIGN_RECHECK_MS = 3_600_000;
	private SyncV2Status status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();
	/** Requests and records of the session (tests, the debug panel). */
	private long requests;
	private long pushedTotal;
	private long pulledTotal;

	private static final class LeaseState
	{
		SyncWire.Lease lease;
		long checkedAt;
		boolean dirty;
		boolean writer;
	}

	public SyncV2Engine(SyncTransport transport, SyncLedger ledger, SyncV2Host host, LongSupplier clock)
	{
		this(transport, ledger, host, clock, new Random());
	}

	SyncV2Engine(SyncTransport transport, SyncLedger ledger, SyncV2Host host, LongSupplier clock, Random jitter)
	{
		this.transport = new Counting(transport);
		this.ledger = ledger;
		this.host = host;
		this.clock = clock;
		this.jitter = jitter;
	}

	/** Sync on the next tick (new local work, login), unless backing off. */
	public synchronized void requestSync()
	{
		nextSyncAt = 0;
	}

	/** Tests: retry now instead of waiting for the backoff. */
	public synchronized void clearBackoff()
	{
		backoffUntil = 0;
	}

	public synchronized SyncV2Status status()
	{
		return status;
	}

	/**
	 * Whether this client writes the automatic results of {@code account} (lease held and pulled, or local mode and this
	 * PC plays it).
	 */
	public synchronized boolean isWriter(String account)
	{
		LeaseState s = leases.get(account);
		return (local && mayWrite(account, host.accounts())) || foreignWriters.contains(account) || (s != null && s.writer);
	}

	/** Whether this PC plays {@code account} (logged in here, or offers recorded here): only then is it leased or pushed. */
	private boolean mayWrite(String account, Set<String> players)
	{
		return players.contains(account) || ledger.playedHere(account);
	}

	/** The guard: an account this PC never played asked for a lease or a push. Logged once a session, counted. */
	private void refuseNotPlayed(String account, String what)
	{
		if (notPlayed.add(account))
		{
			log.warn("sync v2: {} wanted for {}, but this PC never played it (no login, no offer here): not leased nor"
				+ " written here, its writer or the site writes its results", what, account);
		}
	}

	public synchronized boolean isLocal()
	{
		return local;
	}

	/** HTTP calls, pushed and pulled records of this engine (tests, debug). */
	public synchronized long[] counters()
	{
		return new long[]{requests, pushedTotal, pulledTotal};
	}

	/** Runs one sync round if one is due. Returns the latest status. */
	public synchronized SyncV2Status tick()
	{
		long now = clock.getAsLong();
		if (lastOkAt < 0)
		{
			lastOkAt = now;
		}
		if (host.standby())
		{
			resetSession();
			return status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).detail("another client syncs").build();
		}
		if (!host.enabled())
		{
			resetSession();
			goLocal(true);
			followLocalPlayers();
			return status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).notPlayedHere(notPlayed.size()).build();
		}
		if (now < backoffUntil)
		{
			if (!local && now - lastOkAt >= LOCAL_AFTER_MS)
			{
				goLocal(true);
			}
			followLocalPlayers();
			return status;
		}
		if (now < nextSyncAt && !leaseDue(now) && !accountsChanged())
		{
			return status;
		}
		Counts counts = new Counts();
		try
		{
			syncRound(now, counts);
			incompatible = false;
			failures = 0;
			lastOkAt = now;
			lastFailureOffline = false;
			if (nextSyncAt <= now)
			{
				nextSyncAt = now + SYNC_INTERVAL_MS;
			}
			boolean anyWriter = false, anyAccount = false;
			for (String a : host.accounts())
			{
				anyAccount = true;
				anyWriter |= isWriter(a);
			}
			SyncV2Status.State state = !anyAccount ? SyncV2Status.State.SYNCED
				: anyWriter ? SyncV2Status.State.WRITER : SyncV2Status.State.FOLLOWER;
			status = SyncV2Status.builder().state(state).cursor(cursor).pushed(counts.pushed).pulled(counts.pulled)
				.rejected(counts.rejected).nextAttemptAt(nextSyncAt).refusedForGood(ledger.refusedForGood())
				.orphanVoids(ledger.orphanVoids()).notPlayedHere(notPlayed.size()).accounts(accountStates(now)).build();
		}
		catch (Incompatible e)
		{
			incompatible = true;
			backoffUntil = now + 3_600_000;
			goLocal(true);
			status = SyncV2Status.builder().state(SyncV2Status.State.INCOMPATIBLE).detail(e.getMessage())
				.cursor(cursor).nextAttemptAt(backoffUntil).build();
		}
		catch (SyncException e)
		{
			if (e.isUnauthorized())
			{
				backoffUntil = now + 60_000;
				hello = null;
				if (now - lastOkAt >= LOCAL_AFTER_MS)
				{
					goLocal(true);
				}
				status = SyncV2Status.builder().state(SyncV2Status.State.UNAUTHORIZED).detail(e.getMessage())
					.cursor(cursor).nextAttemptAt(backoffUntil).build();
			}
			else
			{
				failed(now, e.getRetryAfterSeconds() * 1000, e.isRetryable() ? e.getMessage() : "site refused: " + e.getMessage(),
					counts, !e.isRetryable());
			}
		}
		catch (IOException e)
		{
			failed(now, 0, "offline: " + e.getMessage(), counts, false);
			lastFailureOffline = true;
			lastFailureAt = now;
		}
		catch (RuntimeException e)
		{
			// a bug or a damaged line: back off like a failure instead of trying the same page every tick (m2)
			log.warn("sync v2 round failed", e);
			failed(now, 0, "error: " + e, counts, false);
		}
		followLocalPlayers();
		return status;
	}

	/** Local mode: an account logged in here writes, like one with offers recorded here (the ledger sees those). */
	private void followLocalPlayers()
	{
		if (!local)
		{
			return;
		}
		for (String a : host.accounts())
		{
			if (localPlayers.add(a))
			{
				ledger.setWriter(a, true);
			}
		}
	}

	/** Per account: how it syncs here (status). */
	private Map<String, SyncV2Status.AccountState> accountStates(long now)
	{
		Map<String, SyncV2Status.AccountState> out = new TreeMap<>();
		Set<String> all = new TreeSet<>(host.accounts());
		all.addAll(leases.keySet());
		Set<String> foreign = foreign();
		all.addAll(foreign);
		Set<String> merging = ledger.unreconciled();
		Set<String> stopped = ledger.repairsStopped();
		all.addAll(stopped);
		for (String a : all)
		{
			LeaseState s = leases.get(a);
			out.put(a, foreign.contains(a) ? SyncV2Status.AccountState.OTHER_USER
				: stopped.contains(a) ? SyncV2Status.AccountState.REPAIRS_STOPPED
				: merging.contains(a) ? SyncV2Status.AccountState.MERGING
				: isWriter(a) ? SyncV2Status.AccountState.WRITER
				: held != null && held.containsKey(a) ? SyncV2Status.AccountState.CATCHING_UP
				: s != null && s.lease == null ? SyncV2Status.AccountState.REGISTERING
				: SyncV2Status.AccountState.FOLLOWER);
		}
		return out;
	}

	/** Accounts another osrs.cloud user has on the site (lease or account record refused): never leased here. */
	private Set<String> foreign()
	{
		Set<String> out = new TreeSet<>(ledger.foreignAccounts());
		long now = clock.getAsLong();
		foreignUntil.entrySet().removeIf(e -> e.getValue() <= now);
		out.addAll(foreignUntil.keySet());
		return out;
	}

	/**
	 * Logout of every account or shutdown: a last push, then every lease is released so another PC can take over at
	 * once. Blocking, best effort: call it before the ledger closes.
	 */
	public synchronized void logout()
	{
		if (!host.enabled() || game == null || cursor < 0 || host.standby() || incompatible)
		{
			// an incompatible site isn't written to (m-new-5)
			resetSession();
			return;
		}
		if (lastFailureOffline && clock.getAsLong() - lastFailureAt < 60_000)
		{
			// offline a moment ago: a push and a release would only wait for timeouts; the lease expires on its own
			log.debug("sync v2: offline, the last push waits for the next start");
			resetSession();
			return;
		}
		// after a failed round too (m1): its session state is still valid, only the hello is redone
		boolean offline = false;
		try
		{
			pushPhase(null, new Counts(), STOP_PAGES);
			pushPhase(writerAccounts(), new Counts(), STOP_PAGES);
		}
		catch (IOException e)
		{
			offline = true;
			log.debug("sync v2: last push failed: {}", e.getMessage());
		}
		catch (SyncException | RuntimeException e)
		{
			log.debug("sync v2: last push failed: {}", e.getMessage());
		}
		// the releases share one bounded wait: offline, each would wait for its own timeout (m-new-5)
		long until = System.nanoTime() + STOP_RELEASE_NANOS;
		for (String a : new ArrayList<>(leases.keySet()))
		{
			if (offline || System.nanoTime() > until)
			{
				// left to expire (one lease TTL)
				setWriter(a, leases.remove(a), false);
				continue;
			}
			offline = !release(a);
		}
		resetSession();
	}

	// ------------------------------------------------------------------ one round

	private void syncRound(long now, Counts counts) throws IOException, SyncException, Incompatible
	{
		String g = host.game();
		if (!g.equals(game))
		{
			resetSession();
			game = g;
		}
		if (cursor < 0)
		{
			cursor = host.loadCursor(game);
			held = new TreeMap<>(host.loadHeld(game));
		}
		if (hello == null)
		{
			SyncWire.Hello h = transport.hello(cursor);
			if (h.getProtocol() != SyncWire.PROTOCOL)
			{
				throw new Incompatible("site protocol " + h.getProtocol() + ", plugin speaks " + SyncWire.PROTOCOL);
			}
			if (h.isResync())
			{
				log.info("sync v2: the site has less than this client saw (cursor {} > {}), sending everything again",
					cursor, h.getCursor());
				saveCursor(0);
				held.clear();
				host.saveHeld(game, held);
				ledger.resendAll();
			}
			hello = h;
			if (h.getMaxPushRecords() > 0)
			{
				maxPushRecords = h.getMaxPushRecords();
			}
		}
		// back online: the accounts follow until their leases say who writes
		goLocal(false);

		// facts and choices first: an acct record registers the account, which the lease needs
		pushPhase(null, counts);

		Set<String> wanted = new TreeSet<>();
		for (String a : host.accounts())
		{
			// an account this PC can't write now (read-only here, being upgraded) would hold the lease and write nothing
			if (ledger.canApply(a))
			{
				wanted.add(a);
			}
		}
		Set<String> players = host.accounts();
		Set<String> notMine = new TreeSet<>();
		for (String a : ledger.needsWriter())
		{
			// the guard: work the ledger says waits for a writer, on an account this PC never played (only pulled here),
			// is its writer's or the site's (beta: a PC that never logged in leased a site-only account and pushed 50k
			// transactions for it)
			if (wanted.contains(a) || mayWrite(a, players))
			{
				wanted.add(a);
				notPlayed.remove(a); // played here since (logged in, or an offer recorded)
			}
			else
			{
				refuseNotPlayed(a, "a lease");
				notMine.add(a);
			}
		}
		// another osrs.cloud user's account: never leased here, the other accounts sync on (M1). Nothing of it is
		// synced, so this PC writes its results itself, as without sync.
		Set<String> foreign = foreign();
		wanted.removeAll(foreign);
		for (String a : foreign)
		{
			if (foreignWriters.add(a) && !local)
			{
				ledger.setWriter(a, true);
			}
		}
		for (String a : new ArrayList<>(foreignWriters))
		{
			// one whose hourly lease check is due stays written here until the site answers otherwise (m-new-6: it went
			// from writer to follower and back every hour)
			if (!foreign.contains(a) && !wanted.contains(a))
			{
				foreignWriters.remove(a);
				if (!local)
				{
					ledger.setWriter(a, false);
				}
			}
		}
		for (String a : new ArrayList<>(leases.keySet()))
		{
			if (!wanted.contains(a))
			{
				release(a);
			}
		}
		for (String a : wanted)
		{
			LeaseState s = leases.get(a);
			if (s == null || s.lease == null || !s.lease.isHeld() || s.dirty || now - s.checkedAt >= renewMs())
			{
				refreshLease(a, now);
			}
		}

		boolean complete = pullAll(counts);
		catchUpHeld(counts);
		ledger.pullDone();
		if (complete && ledger.pulledAll())
		{
			nextSyncAt = 0; // accounts reconciled with the site's history: their lines go next
		}

		Set<String> unreconciled = ledger.unreconciled();
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			LeaseState s = e.getValue();
			if (held.containsKey(e.getKey()) || unreconciled.contains(e.getKey()))
			{
				// its pulled records wait to be applied (M3), or its own 1.x upgrade waits to be merged with the site's
				// history (N2): no writer before
				setWriter(e.getKey(), s, false);
			}
			else if (!s.writer && s.lease != null && s.lease.isHeld() && cursor >= s.lease.getAcquiredRev())
			{
				s.writer = true;
				ledger.setWriter(e.getKey(), true);
			}
		}
		pushPhase(writerAccounts(), counts);
		Set<String> repairs = ledger.takeRepairs();
		if (!repairs.isEmpty())
		{
			// derived lines the site refused: pull those accounts' history again, then they are recalculated (M4)
			for (String a : repairs)
			{
				held.merge(a, 0L, Math::min);
				LeaseState s = leases.get(a);
				if (s != null)
				{
					setWriter(a, s, false);
				}
			}
			host.saveHeld(game, held);
			nextSyncAt = 0;
		}
		if (complete)
		{
			// another device writes these: what was derived here (offline, or before the lease moved) and never reached
			// the site goes no further. Only after a complete pull: a line the site has came back with it (B1).
			for (Map.Entry<String, LeaseState> e : leases.entrySet())
			{
				LeaseState s = e.getValue();
				if (s.lease != null && s.lease.isHeldByOther() && !held.containsKey(e.getKey())
					&& !unreconciled.contains(e.getKey()))
				{
					ledger.dropDerived(e.getKey());
				}
			}
			// nor what an older plugin derived of an account this PC never played (it took that for its own work)
			for (String a : notMine)
			{
				if (!held.containsKey(a) && !unreconciled.contains(a) && !foreignWriters.contains(a))
				{
					ledger.dropDerived(a);
				}
			}
		}
	}

	/** Accounts whose derived lines go up: lease held and pulled, and played on this PC (the guard, see the class). */
	private Set<String> writerAccounts()
	{
		Set<String> out = new TreeSet<>();
		Set<String> players = null;
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			if (e.getValue().writer)
			{
				if (players == null)
				{
					players = host.accounts();
				}
				if (mayWrite(e.getKey(), players))
				{
					out.add(e.getKey());
				}
				else
				{
					refuseNotPlayed(e.getKey(), "a push");
				}
			}
		}
		return out;
	}

	private boolean leaseDue(long now)
	{
		for (LeaseState s : leases.values())
		{
			if (s.dirty || (s.lease != null && s.lease.isHeld() && now - s.checkedAt >= renewMs()))
			{
				return true;
			}
		}
		return false;
	}

	private boolean accountsChanged()
	{
		for (String a : host.accounts())
		{
			LeaseState s = leases.get(a);
			if (s == null)
			{
				return true;
			}
		}
		return false;
	}

	private void refreshLease(String account, long now) throws IOException, SyncException
	{
		LeaseState s = leases.computeIfAbsent(account, k -> new LeaseState());
		SyncWire.Lease l;
		try
		{
			l = transport.lease(game, account, host.deviceId(), false);
		}
		catch (SyncException e)
		{
			if ("ACCOUNT_OWNED_BY_OTHER_USER".equals(e.getCode()))
			{
				// another osrs.cloud user synced this account: left alone here (checked again in an hour); the other
				// accounts sync on (M1)
				log.warn("sync v2: account {} belongs to another osrs.cloud user; it isn't synced here", account);
				foreignUntil.put(account, now + FOREIGN_RECHECK_MS);
				setWriter(account, s, false);
				leases.remove(account);
				return;
			}
			if (!"ACCOUNT_NOT_REGISTERED".equals(e.getCode()))
			{
				throw e;
			}
			// the ledger has not pushed the account record yet: follower until it has
			log.debug("sync v2: {} is not registered on the site yet", account);
			setWriter(account, s, false);
			s.lease = null;
			s.checkedAt = now;
			return;
		}
		s.checkedAt = now;
		s.dirty = false;
		if (foreignWriters.remove(account) && !local)
		{
			// the site lets this user have it now: synced like any other account
			ledger.setWriter(account, false);
		}
		boolean changedHands = s.lease == null || !s.lease.isHeld() || s.lease.getEpoch() != l.getEpoch();
		if (!l.isHeld() || changedHands)
		{
			// follower, or a fresh acquisition: no automatic work until we have pulled to the takeover
			setWriter(account, s, false);
		}
		if (l.isHeld() && changedHands)
		{
			log.debug("sync v2: lease of {} acquired (epoch {}, pull to {})", account, l.getEpoch(), l.getAcquiredRev());
		}
		s.lease = l;
	}

	/** Releases a lease; false when the site couldn't be reached. */
	private boolean release(String account)
	{
		LeaseState s = leases.remove(account);
		if (s == null)
		{
			return true;
		}
		setWriter(account, s, false);
		if (s.lease != null && s.lease.isHeld())
		{
			try
			{
				transport.lease(game, account, host.deviceId(), true);
			}
			catch (IOException e)
			{
				log.debug("sync v2: releasing the lease of {} failed: {}", account, e.getMessage());
				return false;
			}
			catch (SyncException e)
			{
				log.debug("sync v2: releasing the lease of {} failed: {}", account, e.getMessage());
			}
		}
		return true;
	}

	private void setWriter(String account, LeaseState s, boolean value)
	{
		if (s.writer != value)
		{
			s.writer = value;
			if (!local)
			{
				ledger.setWriter(account, value);
			}
		}
	}

	private void goLocal(boolean on)
	{
		if (local == on)
		{
			return;
		}
		local = on;
		log.info(on ? "sync v2: local mode, this PC writes the results of the accounts it plays until it syncs again"
			: "sync v2: back online, accounts follow until their leases are settled");
		localPlayers.clear();
		if (on)
		{
			localPlayers.addAll(host.accounts());
		}
		ledger.setWriterAll(on);
		foreignWriters.clear(); // set again by the next round
		if (!on)
		{
			for (Map.Entry<String, LeaseState> e : leases.entrySet())
			{
				e.getValue().writer = false;
				e.getValue().dirty = true;
			}
		}
	}

	private void pushPhase(Set<String> derivedOf, Counts counts) throws IOException, SyncException
	{
		pushPhase(derivedOf, counts, MAX_PAGES_PER_TICK);
	}

	private void pushPhase(Set<String> derivedOf, Counts counts, int maxPages) throws IOException, SyncException
	{
		if (derivedOf != null && derivedOf.isEmpty())
		{
			return;
		}
		int chunk = Math.max(1, Math.min(hello == null ? maxPushRecords : hello.getMaxPushRecords(), 5000));
		Set<Long> seen = new HashSet<>();
		for (int page = 0; page < maxPages; page++)
		{
			List<SyncLedger.Outgoing> batch = ledger.pending(chunk, derivedOf);
			if (batch.isEmpty())
			{
				return;
			}
			boolean progress = false;
			for (SyncLedger.Outgoing o : batch)
			{
				progress |= seen.add(o.getToken());
			}
			if (!progress)
			{
				// lines answered by a retryable rejection come back at once: the next round sends them again
				return;
			}
			SyncWire.PushResponse response;
			try
			{
				response = transport.push(game, host.deviceId(), Math.max(cursor, 0), batch);
				if (response.getResults().size() != batch.size())
				{
					throw new IOException("push answered " + response.getResults().size() + " results for " + batch.size() + " records");
				}
			}
			catch (IOException | SyncException | RuntimeException e)
			{
				// not answered: the lines go again with the next push (an answer lost after the site applied them is
				// answered "unchanged" then)
				ledger.unsent(batch);
				throw e;
			}
			List<SyncResult> results = response.getResults();
			Set<String> leaseTrouble = new TreeSet<>();
			for (int i = 0; i < batch.size(); i++)
			{
				SyncResult r = results.get(i);
				if (r.isLeaseProblem())
				{
					leaseTrouble.add(batch.get(i).getAccount());
				}
				else if (!r.isAccepted())
				{
					counts.rejected++;
					log.warn("sync v2: {} {} rejected: {}", r.getKind(), r.getId(), r.getReason());
				}
				else
				{
					counts.pushed++;
				}
			}
			ledger.acknowledged(batch, results);
			pushedTotal += batch.size();
			for (String a : leaseTrouble)
			{
				// computed on a stale view of who writes: stop writing, check the lease again
				LeaseState s = leases.get(a);
				log.info("sync v2: derived lines of {} refused (lease moved or not pulled far enough); checking the lease", a);
				if (s != null)
				{
					setWriter(a, s, false);
					s.dirty = true;
				}
				nextSyncAt = 0;
			}
		}
		nextSyncAt = 0; // more to push: come back right away
	}

	/** Pulls the pages there are, up to {@link #MAX_PAGES_PER_TICK}: true when it reached the site's latest rev. */
	private boolean pullAll(Counts counts) throws IOException, SyncException
	{
		int limit = pullLimit();
		for (int page = 0; page < MAX_PAGES_PER_TICK; page++)
		{
			long since = cursor;
			SyncWire.PullPage p = transport.pull(game, since, limit);
			if (!p.getRecords().isEmpty())
			{
				Set<String> skipped = ledger.applyRemote(p.getRecords(), null);
				counts.pulled += p.getRecords().size();
				pulledTotal += p.getRecords().size();
				boolean changed = false;
				for (String a : skipped)
				{
					if (!held.containsKey(a))
					{
						held.put(a, since);
						changed = true;
					}
				}
				if (changed)
				{
					host.saveHeld(game, held);
				}
			}
			if (p.getCursor() > cursor)
			{
				saveCursor(p.getCursor());
			}
			if (!p.isHasMore())
			{
				return true;
			}
		}
		// more to pull: come back right away
		nextSyncAt = 0;
		return false;
	}

	/** Records held for accounts this PC can take now (just upgraded here): pulled again from where they started. */
	private void catchUpHeld(Counts counts) throws IOException, SyncException
	{
		if (held.isEmpty())
		{
			return;
		}
		Set<String> ready = new TreeSet<>();
		long from = Long.MAX_VALUE;
		for (Map.Entry<String, Long> e : held.entrySet())
		{
			if (ledger.canApply(e.getKey()))
			{
				ready.add(e.getKey());
				from = Math.min(from, e.getValue());
			}
		}
		if (ready.isEmpty())
		{
			return;
		}
		log.info("sync v2: pulling the history of {} again from rev {}", ready, from);
		int limit = pullLimit();
		long at = from;
		while (at < cursor)
		{
			SyncWire.PullPage p = transport.pull(game, at, limit);
			if (!p.getRecords().isEmpty())
			{
				ledger.applyRemote(p.getRecords(), ready);
				counts.pulled += p.getRecords().size();
				pulledTotal += p.getRecords().size();
			}
			if (p.getCursor() <= at || !p.isHasMore())
			{
				break;
			}
			at = p.getCursor();
		}
		for (String a : ready)
		{
			held.remove(a);
		}
		host.saveHeld(game, held);
	}

	private int pullLimit()
	{
		return Math.max(1, Math.min(hello == null ? 1000 : hello.getMaxPull(), 5000));
	}

	// ------------------------------------------------------------------ helpers

	private void failed(long now, long retryAfterMs, String detail, Counts counts, boolean permanent)
	{
		failures++;
		long backoff = permanent ? MAX_BACKOFF_MS
			: Math.min(MAX_BACKOFF_MS, MIN_BACKOFF_MS << Math.min(failures - 1, 10));
		backoff = Math.max(backoff, retryAfterMs);
		backoff += (long) (jitter.nextDouble() * backoff * 0.2);
		backoffUntil = now + backoff;
		// a session needs a fresh hello and lease answers after a failure
		hello = null;
		if (!local && now - lastOkAt >= LOCAL_AFTER_MS)
		{
			goLocal(true);
		}
		log.debug("sync v2: {} (retry in {} ms)", detail, backoff);
		status = SyncV2Status.builder().state(SyncV2Status.State.OFFLINE).detail(detail).cursor(cursor)
			.pushed(counts.pushed).pulled(counts.pulled).rejected(counts.rejected).nextAttemptAt(backoffUntil).build();
	}

	private void resetSession()
	{
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			if (e.getValue().writer && !local)
			{
				ledger.setWriter(e.getKey(), false);
			}
		}
		if (!local)
		{
			for (String a : foreignWriters)
			{
				ledger.setWriter(a, false);
			}
		}
		foreignWriters.clear();
		leases.clear();
		hello = null;
		cursor = -1;
		nextSyncAt = 0;
	}

	private void saveCursor(long value)
	{
		cursor = value;
		host.saveCursor(game, value);
	}

	private long renewMs()
	{
		return hello == null || hello.getLeaseRenewMs() <= 0 ? 30_000 : hello.getLeaseRenewMs();
	}

	private static final class Counts
	{
		int pushed;
		int pulled;
		int rejected;
	}

	private static final class Incompatible extends Exception
	{
		Incompatible(String message)
		{
			super(message);
		}
	}

	/** Counts the HTTP calls. */
	private final class Counting implements SyncTransport
	{
		private final SyncTransport inner;

		Counting(SyncTransport inner)
		{
			this.inner = inner;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			requests++;
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
			throws IOException, SyncException
		{
			requests++;
			return inner.lease(game, accountId, deviceId, release);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			requests++;
			return inner.push(game, deviceId, since, records);
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			requests++;
			return inner.pull(game, since, limit);
		}
	}
}
