package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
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
 * <b>Local mode</b>: with sync off (signed out) or the site unreachable for one lease TTL (the hello's
 * {@code lease.ttlMs}, {@link #LOCAL_AFTER_MS} until a hello said), this PC writes the results of every account it plays
 * on its own, as without sync (one only pulled here stays a follower). Back online, the accounts follow again until
 * their leases are settled; derived lines another device's lease refuses are dropped, the holder's results replace them.
 *
 * <p>Network and server failures back off exponentially (5 s → 5 min, or {@code Retry-After}); nothing is lost
 * meanwhile because the outbox is the ledger's journal.</p>
 *
 * <p>Threads: {@link #tick} and {@link #logout} run a round under the engine's lock, network calls included (the
 * session state, leases and writer flags move together with the ledger's). Nothing else waits for a round:
 * {@link #requestSync()} and {@link #status()} take no lock, and a stop ({@link #beginStop()}, then {@link #logout()})
 * makes the round in progress give up at its next call instead of waiting for it to finish.</p>
 */
@Slf4j
public class SyncV2Engine
{
	public static final long SYNC_INTERVAL_MS = 30_000;
	static final long MIN_BACKOFF_MS = 5_000;
	static final long MAX_BACKOFF_MS = 300_000;
	/**
	 * Offline this long (or since start without a sync): local mode. One lease TTL: another PC may take over by then.
	 * The default until a hello gives the site's TTL.
	 */
	public static final long LOCAL_AFTER_MS = 120_000;
	/** How long an incompatible site (protocol, plugin too old) is left alone: the plugin updates only at a restart. */
	static final long INCOMPATIBLE_RETRY_MS = 3_600_000;
	/** Bounds one tick's work so a huge first upload doesn't hog the sync thread. */
	static final int MAX_PAGES_PER_TICK = 100;
	/**
	 * The plugin's first-sync spread ({@link #spreadFirstSync}): an install that never synced, signed in when the plugin
	 * starts, waits a random part of this before its first round. At a release every signed-in user's first upload would
	 * otherwise start within minutes of the Plugin Hub update.
	 */
	public static final long FIRST_SYNC_SPREAD_MS = 10 * 60_000;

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
	/**
	 * A round is wanted at the next tick: new local work or a login ({@link #requestSync()}, without the lock), or a
	 * round that left work (more pages, lease trouble, repairs). Rounds used to ask with {@code nextSyncAt = 0}, which
	 * the end of the same round overwrote with the 30 s interval.
	 */
	private final AtomicBoolean requested = new AtomicBoolean();
	/** Somebody asked for the round that runs. */
	private boolean asked;
	private int failures;
	private long backoffUntil;
	/** Who waits for a pull that starts after they asked ({@link #nextPull}). */
	private final Queue<CompletableFuture<Void>> pullWaiters = new ConcurrentLinkedQueue<>();
	/** Of those, the ones this tick's round answers. */
	private final List<CompletableFuture<Void>> answered = new ArrayList<>();
	private long pulledAllAt;
	/** The last round stopped before the site's latest rev ({@link #MAX_PAGES_PER_TICK}). */
	private boolean morePages;
	/** The profile's pull started at rev 0 in this session and isn't at its end yet. */
	private boolean fromTheStart;
	/** No round runs before this (backoff), as of the last tick. */
	private volatile long noRoundBefore;
	/** Offline this long: local mode. The site's lease TTL once a hello said. */
	private volatile long localAfterMs = LOCAL_AFTER_MS;
	/** Every account written here without leases (sync off, or offline for long). */
	private volatile boolean local;
	/** The thread stopping the engine ({@link #beginStop()}): calls from any other thread give up. */
	private volatile Thread stopper;
	/** Where pulled records this version couldn't read start (saved with the cursor), or null. */
	private SyncV2Host.Unreadable unreadable;
	/** Last time a round got through (or the session started). */
	private long lastOkAt = -1;
	/** Last time a round got through, 0 if none did in this session. */
	private long syncedAt;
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
	/** See {@link #spreadFirstSync}; 0: the first round runs at once. */
	private volatile long firstSyncSpreadMs;
	/** When this session's first round may run: -1 not decided yet (decided at the first enabled tick), 0 at once. */
	private long firstSyncAt = -1;
	/** "Sync now" ({@link #syncNow}): the first sync's spread is skipped. */
	private volatile boolean skipSpread;
	static final long FOREIGN_RECHECK_MS = 3_600_000;
	private volatile SyncV2Status status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();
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

	/**
	 * Sync on the next tick (new local work, login), unless backing off. Takes no lock and never waits: callable from the
	 * client thread while a round runs (the next tick then runs another).
	 */
	public void requestSync()
	{
		requested.set(true);
	}

	/**
	 * Asks for a round at the next tick. Completes when that one has pulled everything the site has, or ended without (a
	 * failure isn't worth waiting for: the next try is seconds or minutes away). Null when no round will run now: sync is
	 * off, another client syncs, or the last round failed a moment ago. While an install's first sync is spread
	 * ({@link #spreadFirstSync}) the site is only asked whether it has anything ({@link #siteHasRecords}). Takes no lock and
	 * never waits.
	 */
	public CompletableFuture<Void> nextPull()
	{
		if (!host.enabled() || host.standby())
		{
			return null;
		}
		if (clock.getAsLong() < noRoundBefore)
		{
			requested.set(true);
			return null;
		}
		CompletableFuture<Void> f = new CompletableFuture<>();
		pullWaiters.add(f);
		requested.set(true);
		return f;
	}

	void unrequestForTest()
	{
		requested.set(false);
	}

	/** When the last round that pulled everything began, 0 if none did in this session. */
	public synchronized long pulledAllAt()
	{
		return pulledAllAt;
	}

	/** The round is over for those who wait for its pull. */
	private void answerPullWaiters()
	{
		answered.forEach(f -> f.complete(null));
		answered.clear();
	}

	/**
	 * The user asked for a sync ("Sync now", a sign-in): at the next tick, the first sync's spread included. Takes no lock
	 * and never waits.
	 */
	public void syncNow()
	{
		skipSpread = true;
		requested.set(true);
	}

	/**
	 * Spreads the first sync of an install: when the plugin starts signed in with sync on and this game was never synced
	 * here (cursor 0), the first round waits a random delay up to {@code maxMs}, in local mode meanwhile (every account
	 * played here writes its own results, as offline). Signed out at the start, a later sign-in syncs at once (the user's
	 * own act). A restart before the delay ran out draws again; once a round ran, the upload carries on round after round
	 * as usual. 0 (the default, tests): no spread.
	 */
	public void spreadFirstSync(long maxMs)
	{
		firstSyncSpreadMs = Math.max(0, maxMs);
	}

	/**
	 * The plugin stops: the round in progress (another thread) gives up at its next call, so {@link #logout()} doesn't
	 * wait for it. Call it on the thread that then calls {@link #logout()}; logout calls it too.
	 */
	public void beginStop()
	{
		stopper = Thread.currentThread();
	}

	/** Tests: retry now instead of waiting for the backoff. */
	public synchronized void clearBackoff()
	{
		backoffUntil = 0;
	}

	/** The last round's status. No lock: the UI may ask while a round runs. */
	public SyncV2Status status()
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

	public boolean isLocal()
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
		for (CompletableFuture<Void> f = pullWaiters.poll(); f != null; f = pullWaiters.poll())
		{
			answered.add(f);
		}
		try
		{
			morePages = false;
			return tickNow();
		}
		finally
		{
			noRoundBefore = backoffUntil;
			if (!morePages)
			{
				answerPullWaiters(); // else the next tick goes on pulling
			}
		}
	}

	/**
	 * One small request (its hello): the user has records on the site, so another PC synced before. At a release nearly every
	 * login of a new install asks this once, and nearly every answer is no.
	 */
	private boolean siteHasRecords()
	{
		try
		{
			return transport.hello(null).getCursor() > 0;
		}
		catch (IOException | SyncException | RuntimeException e)
		{
			log.debug("sync v2: couldn't ask the site before the first sync", e);
			return false;
		}
	}

	private SyncV2Status tickNow()
	{
		long now = clock.getAsLong();
		if (lastOkAt < 0)
		{
			lastOkAt = now;
		}
		if (host.standby())
		{
			resetSession();
			return publish(SyncV2Status.builder().state(SyncV2Status.State.IDLE).reason(SyncV2Status.Reason.OTHER_CLIENT)
				.detail("another client syncs"));
		}
		if (!host.enabled())
		{
			if (firstSyncAt < 0)
			{
				// signed out at the start: a sign-in later is the user's own act, it syncs at once
				firstSyncAt = 0;
			}
			resetSession();
			if (ledger.follows())
			{
				goLocal(true);
				followLocalPlayers();
			}
			// else: sync was off from the start, the ledger writes every account as without sync (nothing to switch)
			return publish(SyncV2Status.builder().state(SyncV2Status.State.IDLE).notPlayedHere(notPlayed.size()));
		}
		if (!ledger.follows())
		{
			// signed in after the start: every account wrote its own results until now. Local mode first (the accounts
			// played here keep writing), then follow mode: the round below makes them follow until their leases say who
			// writes, as when coming back online
			log.info("sync v2: signed in, the accounts follow their leases from now on");
			goLocal(true);
			ledger.startFollowing();
		}
		if (firstSyncAt < 0)
		{
			firstSyncAt = firstSyncSpreadMs > 0 && host.loadCursor(host.game()) == 0
				? now + (long) (jitter.nextDouble() * firstSyncSpreadMs) : 0;
			if (firstSyncAt > now)
			{
				log.info("sync v2: the first sync of this install starts in {} s (spread over the release)",
					(firstSyncAt - now) / 1000);
			}
		}
		if (now < firstSyncAt && !skipSpread && !answered.isEmpty() && siteHasRecords())
		{
			// an account logged in here, and another PC of this user synced before: the login waits for its lines
			log.info("sync v2: the site has records of another PC, the first sync of this install starts now");
			skipSpread = true;
		}
		if (now < firstSyncAt && !skipSpread)
		{
			goLocal(true);
			followLocalPlayers();
			return publish(SyncV2Status.builder().state(SyncV2Status.State.IDLE).reason(SyncV2Status.Reason.FIRST_SYNC_LATER)
				.detail("first sync in " + Math.max(1, (firstSyncAt - now + 59_999) / 60_000) + " min")
				.nextAttemptAt(firstSyncAt));
		}
		if (now < backoffUntil)
		{
			if (!local && now - lastOkAt >= localAfterMs)
			{
				goLocal(true);
			}
			followLocalPlayers();
			return status;
		}
		// (who waits for a pull asks for one, also when this tick came between its question and its request)
		if (now < nextSyncAt && answered.isEmpty() && !requested.get() && !leaseDue(now) && !accountsChanged())
		{
			return status;
		}
		// a request from now on asks for the next round (this one may already have passed the new work)
		asked = requested.getAndSet(false) || !answered.isEmpty();
		Counts counts = new Counts();
		try
		{
			syncRound(now, counts);
			incompatible = false;
			failures = 0;
			lastOkAt = now;
			syncedAt = now;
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
			publish(SyncV2Status.builder().state(state).cursor(cursor).pushed(counts.pushed).pulled(counts.pulled)
				.rejected(counts.rejected).nextAttemptAt(nextSyncAt).refusedForGood(ledger.refusedForGood())
				.orphanVoids(ledger.orphanVoids()).notPlayedHere(notPlayed.size()).accounts(accountStates(now)));
		}
		catch (Incompatible e)
		{
			incompatible(now, e.getMessage());
		}
		catch (SyncException e)
		{
			if (refusesThisVersion(e))
			{
				incompatible(now, "the site refused this plugin version, update the plugin (" + e.getMessage() + ")");
			}
			else if (e.isUnauthorized())
			{
				backoffUntil = now + 60_000;
				hello = null;
				if (now - lastOkAt >= localAfterMs)
				{
					goLocal(true);
				}
				publish(SyncV2Status.builder().state(SyncV2Status.State.UNAUTHORIZED).reason(SyncV2Status.Reason.SIGNED_OUT)
					.detail(e.getMessage()).cursor(cursor).nextAttemptAt(backoffUntil));
			}
			else
			{
				failed(now, e.getRetryAfterSeconds() * 1000, e.isRetryable() ? e.getMessage() : "site refused: " + e.getMessage(),
					counts, !e.isRetryable(), SyncV2Status.Reason.SITE_ERROR);
			}
		}
		catch (IOException e)
		{
			if (e instanceof Stopped || stopper != null)
			{
				// cut short by the stop (its own call gave up, or was cancelled): not a failure, the stop's last push
				// follows at once
				log.debug("sync v2: round cut short by the stop");
				hello = null;
				return status;
			}
			failed(now, 0, "offline: " + e.getMessage(), counts, false, SyncV2Status.Reason.NO_CONNECTION);
			lastFailureOffline = true;
			lastFailureAt = now;
		}
		catch (RuntimeException | Error e)
		{
			// a bug or a damaged line: back off like a failure instead of trying the same page every tick (m2)
			log.warn("sync v2 round failed", e);
			failed(now, 0, "error: " + e, counts, false, SyncV2Status.Reason.SITE_ERROR);
		}
		followLocalPlayers();
		return status;
	}

	/** The site can't be talked to by this plugin: local mode, nothing is sent for an hour (no retry storm). */
	private void incompatible(long now, String detail)
	{
		if (!incompatible)
		{
			log.warn("sync v2: {}", detail);
		}
		incompatible = true;
		hello = null;
		backoffUntil = now + INCOMPATIBLE_RETRY_MS;
		goLocal(true);
		publish(SyncV2Status.builder().state(SyncV2Status.State.INCOMPATIBLE).reason(SyncV2Status.Reason.PLUGIN_TOO_OLD).detail(detail)
			.cursor(cursor).nextAttemptAt(backoffUntil));
	}

	/** 426, or the codes a site uses to refuse an old plugin. */
	static boolean refusesThisVersion(SyncException e)
	{
		return e.getStatus() == 426 || "CLIENT_TOO_OLD".equals(e.getCode()) || "UPGRADE_REQUIRED".equals(e.getCode());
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
				: held != null && held.containsKey(a) ? SyncV2Status.AccountState.CATCHING_UP
				: merging.contains(a) ? SyncV2Status.AccountState.MERGING
				: isWriter(a) ? SyncV2Status.AccountState.WRITER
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
	 * once. Blocking, best effort: call it before the ledger closes. A round in progress on another thread gives up at
	 * its next call ({@link #beginStop()}) rather than finishing first.
	 */
	public void logout()
	{
		beginStop();
		try
		{
			synchronized (this)
			{
				logoutLocked();
			}
		}
		finally
		{
			stopper = null;
		}
	}

	private void logoutLocked()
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
		catch (SyncException | RuntimeException | Error e)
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
			unreadable = host.loadUnreadable(game);
			if (unreadable != null && !java.util.Objects.equals(unreadable.getVersion(), host.clientVersion()))
			{
				// another plugin version than the one that skipped them: pull them again (applying is idempotent)
				long from = Math.max(0, Math.min(unreadable.getRev(), cursor));
				log.info("sync v2: plugin {} skipped pulled records it couldn't read from rev {}; {} pulls them again",
					unreadable.getVersion(), unreadable.getRev(), host.clientVersion());
				unreadable = null;
				host.saveUnreadable(game, null);
				if (from < cursor)
				{
					saveCursor(from);
				}
			}
		}
		if (hello == null)
		{
			SyncWire.Hello h = transport.hello(cursor);
			if (!h.speaks(SyncWire.PROTOCOLS))
			{
				throw new Incompatible("the site speaks sync protocol "
					+ (h.getProtocols() == null || h.getProtocols().isEmpty() ? String.valueOf(h.getProtocol()) : h.getProtocols())
					+ ", this plugin " + SyncWire.PROTOCOLS + ": update the plugin");
			}
			if (SyncWire.tooOld(host.clientVersion(), h.getMinClient()))
			{
				throw new Incompatible("the site needs plugin " + h.getMinClient() + " or newer (this is "
					+ host.clientVersion() + "): update the plugin");
			}
			if (h.isResync())
			{
				log.info("sync v2: the site has less than this client saw (cursor {} > {}), sending everything again",
					cursor, h.getCursor());
				saveCursor(0);
				held.clear();
				host.saveHeld(game, held);
				if (unreadable != null)
				{
					// the site's revs started over: the mark means nothing now, the pull from 0 reads everything again
					unreadable = null;
					host.saveUnreadable(game, null);
				}
				ledger.resendAll();
			}
			hello = h;
			if (h.getMaxPushRecords() > 0)
			{
				maxPushRecords = h.getMaxPushRecords();
			}
			if (h.getLeaseTtlMs() > 0)
			{
				// offline for one lease TTL: another PC may have taken over by then
				localAfterMs = h.getLeaseTtlMs();
			}
		}
		// back online: the accounts follow until their leases say who writes
		goLocal(false);
		if (cursor == 0 && !fromTheStart)
		{
			fromTheStart = true;
			ledger.pullsEverything(true);
		}
		pullNewFoldersAgain();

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
		if (complete && fromTheStart)
		{
			fromTheStart = false;
			ledger.pullsEverything(false);
		}
		pullNewFoldersAgain(); // those the pull created, for another PC's lines
		int behind = held.size();
		boolean caughtUp = catchUpHeld(counts);
		ledger.pullDone();
		if (complete && caughtUp)
		{
			pulledAllAt = now;
			answerPullWaiters();
		}
		else
		{
			morePages = true; // who waits for the site's lines waits for all of them
		}
		if ((complete && ledger.pulledAll()) || held.size() < behind)
		{
			requested.set(true); // these accounts have the site's history now: their lines may go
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
		Set<String> writers = writerAccounts();
		if (!writers.isEmpty())
		{
			// what was recorded since the first push (offers that waited for this pull): the site refuses a result before its fills
			pushPhase(null, counts);
		}
		pushPhase(writers, counts);
		if (!ledger.newFolders(held.keySet()).isEmpty())
		{
			requested.set(true); // replaced, or created, during this round
		}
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
			requested.set(true);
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

	/**
	 * An account with a new folder here ({@link SyncLedger#newFolders}): its history from rev 0, as a repair does. It writes
	 * nothing before it has all of it.
	 */
	private void pullNewFoldersAgain()
	{
		Set<String> fresh = ledger.newFolders(held.keySet());
		if (fresh.isEmpty())
		{
			return;
		}
		boolean byCursor = cursor == 0;
		for (String a : fresh)
		{
			if (byCursor)
			{
				held.remove(a);
			}
			else
			{
				held.put(a, 0L);
			}
			LeaseState s = leases.get(a);
			if (s != null)
			{
				setWriter(a, s, false);
			}
			foreignWriters.remove(a);
		}
		host.saveHeld(game, held);
		ledger.pullsAgain(fresh, byCursor);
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
			l = transport.lease(game, account, host.deviceId(), false, host.accounts().contains(account));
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
				transport.lease(game, account, host.deviceId(), true, false);
			}
			catch (Stopped e)
			{
				// the round gave way to the stop, which releases it
				leases.put(account, s);
				return false;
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
			List<SyncResult> results;
			try
			{
				results = matchResults(batch, transport.push(game, host.deviceId(), Math.max(cursor, 0), batch).getResults());
			}
			catch (IOException | SyncException | RuntimeException e)
			{
				// not answered (or an answer that doesn't fit the batch): the lines go again with the next push (an
				// answer lost after the site applied them is answered "unchanged" then)
				ledger.unsent(batch);
				throw e;
			}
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
				requested.set(true);
			}
		}
		requested.set(true); // more to push: come back right away
	}

	/**
	 * The site's results aligned with the batch. The site answers in the order sent, each result with the record's kind
	 * and id ({@link SyncWire#idOf}); a result that names another record means the answer doesn't fit: matched by kind
	 * and id when every result has them, otherwise an {@link IOException} (the batch stays unsent, nothing is
	 * acknowledged for the wrong line). A result without a kind or id (an older site) is taken by position.
	 */
	static List<SyncResult> matchResults(List<SyncLedger.Outgoing> batch, List<SyncResult> results) throws IOException
	{
		if (results.size() != batch.size())
		{
			throw new IOException("push answered " + results.size() + " results for " + batch.size() + " records");
		}
		String[] ids = new String[batch.size()];
		boolean aligned = true;
		for (int i = 0; i < batch.size(); i++)
		{
			LedgerRecord rec = batch.get(i).getRecord();
			ids[i] = SyncWire.idOf(rec);
			SyncResult r = results.get(i);
			if (!(blank(r.getKind()) || r.getKind().equals(rec.kind())) || !(blank(r.getId()) || r.getId().equals(ids[i])))
			{
				aligned = false;
			}
		}
		if (aligned)
		{
			return results;
		}
		Map<String, java.util.ArrayDeque<SyncResult>> byKey = new java.util.HashMap<>();
		for (SyncResult r : results)
		{
			if (blank(r.getKind()) || blank(r.getId()))
			{
				throw new IOException("push answered results that don't match the records sent");
			}
			byKey.computeIfAbsent(r.getKind() + "|" + r.getId(), k -> new java.util.ArrayDeque<>()).add(r);
		}
		List<SyncResult> out = new ArrayList<>(batch.size());
		for (int i = 0; i < batch.size(); i++)
		{
			String kind = batch.get(i).getRecord().kind();
			java.util.ArrayDeque<SyncResult> q = byKey.get(kind + "|" + ids[i]);
			if (q == null || q.isEmpty())
			{
				throw new IOException("push answer has no result for " + kind + " " + ids[i]);
			}
			out.add(q.poll());
		}
		log.debug("sync v2: push results came in another order; matched by id");
		return out;
	}

	private static boolean blank(String s)
	{
		return s == null || s.isEmpty();
	}

	/** Pulls the pages there are, up to {@link #MAX_PAGES_PER_TICK}: true when it reached the site's latest rev. */
	private boolean pullAll(Counts counts) throws IOException, SyncException
	{
		int limit = pullLimit();
		for (int page = 0; page < MAX_PAGES_PER_TICK; page++)
		{
			long since = cursor;
			SyncWire.PullPage p = transport.pull(game, since, limit);
			markUnreadable(p, since);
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
		requested.set(true);
		morePages = true;
		return false;
	}

	/**
	 * A page had records this version can't read: the cursor moves on (the sync doesn't stall on them), and where they
	 * start is saved with this version, so the next plugin version pulls them again.
	 */
	private void markUnreadable(SyncWire.PullPage p, long since)
	{
		if (p.getUnreadable() <= 0 || (unreadable != null && unreadable.getRev() <= since))
		{
			return;
		}
		unreadable = new SyncV2Host.Unreadable(since, host.clientVersion());
		host.saveUnreadable(game, unreadable);
		log.warn("sync v2: {} pulled records from rev {} are of a newer plugin's format; they are pulled again after an"
			+ " update", p.getUnreadable(), since);
	}

	/**
	 * Records held for accounts this PC can take now (just upgraded here): pulled again from where they started, up to
	 * {@link #MAX_PAGES_PER_TICK} pages a round (a long history goes on in the next rounds; those accounts stay held, so
	 * they don't write before they caught up).
	 *
	 * @return false when some of them still miss pages
	 */
	private boolean catchUpHeld(Counts counts) throws IOException, SyncException
	{
		if (held.isEmpty())
		{
			return true;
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
			return true;
		}
		log.info("sync v2: pulling the history of {} again from rev {}", ready, from);
		int limit = pullLimit();
		long at = from;
		boolean done = false;
		try
		{
			for (int page = 0; page < MAX_PAGES_PER_TICK && !done; page++)
			{
				if (at >= cursor)
				{
					done = true;
					break;
				}
				SyncWire.PullPage p = transport.pull(game, at, limit);
				markUnreadable(p, at);
				if (!p.getRecords().isEmpty())
				{
					ledger.applyRemote(p.getRecords(), ready);
					counts.pulled += p.getRecords().size();
					pulledTotal += p.getRecords().size();
				}
				done = p.getCursor() <= at || !p.isHasMore();
				at = Math.max(at, p.getCursor());
			}
			done |= at >= cursor;
		}
		finally
		{
			if (!done)
			{
				// the page cap, or a failure: what was pulled up to here is applied, the rest goes on from there. A long history
				// over a bad line (or into the site's rate limit) would start over each time otherwise
				for (String a : ready)
				{
					held.merge(a, at, Math::max);
				}
				host.saveHeld(game, held);
			}
		}
		if (!done)
		{
			requested.set(true);
			return false;
		}
		ledger.pulledAgain(ready);
		held.keySet().removeAll(ready);
		host.saveHeld(game, held);
		return true;
	}

	private int pullLimit()
	{
		return Math.max(1, Math.min(hello == null ? 1000 : hello.getMaxPull(), 5000));
	}

	// ------------------------------------------------------------------ helpers

	private void failed(long now, long retryAfterMs, String detail, Counts counts, boolean permanent, SyncV2Status.Reason reason)
	{
		failures++;
		long backoff = com.flippingutilities.osrscloud.RetryBackoff.delayMs(MIN_BACKOFF_MS, MAX_BACKOFF_MS, failures, retryAfterMs,
			permanent, jitter.nextDouble());
		backoffUntil = now + backoff;
		// a session needs a fresh hello and lease answers after a failure
		hello = null;
		if (asked || (held != null && !held.isEmpty()))
		{
			requested.set(true); // still wanted, or an account misses lines: once the wait is over, not at the next idle round
		}
		if (!local && now - lastOkAt >= localAfterMs)
		{
			goLocal(true);
		}
		log.debug("sync v2: {} (retry in {} ms)", detail, backoff);
		publish(SyncV2Status.builder().state(SyncV2Status.State.OFFLINE).reason(reason).detail(detail).cursor(cursor)
			.pushed(counts.pushed).pulled(counts.pulled).rejected(counts.rejected).nextAttemptAt(backoffUntil));
	}

	private SyncV2Status publish(SyncV2Status.SyncV2StatusBuilder s)
	{
		return status = s.syncedAt(syncedAt).build();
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
		fromTheStart = false;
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

	/** A call of a round the stop interrupted ({@link #beginStop()}): no request was sent. */
	static final class Stopped extends IOException
	{
		Stopped()
		{
			super("sync v2 is stopping");
		}
	}

	/** Counts the HTTP calls; once a stop began, calls from any thread but the stopping one give up unsent. */
	private final class Counting implements SyncTransport
	{
		private final SyncTransport inner;

		Counting(SyncTransport inner)
		{
			this.inner = inner;
		}

		private void check() throws Stopped
		{
			Thread s = stopper;
			if (s != null && s != Thread.currentThread())
			{
				throw new Stopped();
			}
			requests++;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			check();
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing)
			throws IOException, SyncException
		{
			check();
			return inner.lease(game, accountId, deviceId, release, playing);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			check();
			return inner.push(game, deviceId, since, records);
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			check();
			return inner.pull(game, since, limit);
		}
	}
}
