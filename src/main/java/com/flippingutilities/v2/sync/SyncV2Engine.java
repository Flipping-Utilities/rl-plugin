package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.TransactionRecord;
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
 * <p>Each {@link #tick} (every few seconds from the sync thread) runs a round every {@link #SYNC_INTERVAL_MS}, sooner when
 * {@link #recorded()} or {@link #requestSync()} asks for it or a lease is due. A round looks at the local ledger; it calls the
 * site only for what there is to send, for a lease due, and to pull what somebody else wrote:</p>
 * <ol>
 *   <li>{@code hello} once per session: protocol check; on {@code resync} (the site lost data) the cursor goes back to
 *   0 and every local record is queued again.</li>
 *   <li>Push facts and choices (no lease needed): the account record registers the account, which the lease needs.</li>
 *   <li>Leases: the accounts logged in on this PC, and those with work only a writer can do
 *   ({@link SyncLedger#needsWriter}: results computed offline), if this PC plays them ({@link SyncLedger#playedHere}).
 *   An account this PC never played (its history came from the site or other devices) is never leased nor has derived
 *   lines pushed from here, whatever the ledger says waits: its writer, or the site, writes its results (counted in
 *   the status). Held ones are renewed as often as the site's lease answer says ({@code renewMs}); one no longer needed is
 *   released.</li>
 *   <li>Pull until {@code hasMore} is false and apply what other devices wrote, unless an answer of this round says there is
 *   nothing ({@link #known}). Records of accounts this PC can't take
 *   yet (not upgraded here) are held: pulled again from where they started once it can.</li>
 *   <li><b>Pull before match</b>: an account whose lease this PC holds becomes a writer once the cursor has reached the
 *   lease's {@code acquiredRev}; the ledger then derives what waited, and the round pushes the derived lines.</li>
 * </ol>
 * <b>Few requests</b>: every answer of the site names the user's latest rev. A client that has seen that rev has nothing to
 * pull, so a renewed lease is also the check for other devices' work, and an account that already writes sends its derived
 * lines together with the facts they come from. It says up to where it has seen everything ({@code seen}); the site refuses
 * the derived lines when another device wrote since ({@code PULL_REQUIRED}), and the round pulls before it sends them again.
 * An older site doesn't answer revs: every round pulls, facts and derived lines go separately.
 *
 * <b>Local mode</b>: with sync off (signed out) or the site unreachable for one lease TTL since the first call
 * that failed (the hello's {@code lease.ttlMs}, {@link #LOCAL_AFTER_MS} until a hello said), this PC writes the results of every account it plays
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
	/** A round looks at the ledger this often (choices journaled, refused lines due again); it calls the site only when it must. */
	public static final long SYNC_INTERVAL_MS = 30_000;
	/** Bounds of the interval the site asks for ({@code renewMs}) and of a lease's length. */
	static final long MIN_RENEW_MS = 15_000;
	static final long MAX_RENEW_MS = 600_000;
	static final long MIN_TTL_MS = 60_000;
	static final long MAX_TTL_MS = 900_000;
	/** No account logged in: the site is asked for news this many times less often than a lease is renewed. */
	static final int LOGGED_OUT_FACTOR = 4;
	/** Nothing sent and nothing new from elsewhere for this long: the site may let this PC come back later. */
	static final long IDLE_AFTER_MS = 600_000;
	/** Recorded offers go up at once, then at most this often: a busy minute is a few pushes. */
	static final long PUSH_GAP_MS = 15_000;
	/** What this PC pushed is pulled back at most this often (it only moves the cursor). */
	static final long ECHO_MS = 600_000;
	/** Another device holds the lease: asked again after this long, then after twice as long, up to the renewal interval. */
	static final long FOLLOWER_FIRST_MS = 15_000;
	static final long MIN_BACKOFF_MS = 5_000;
	static final long MAX_BACKOFF_MS = 300_000;
	/**
	 * Offline this long (or since start without a sync): local mode. One lease TTL: another PC may take over by then.
	 * The default until a hello gives the site's TTL.
	 */
	public static final long LOCAL_AFTER_MS = 120_000;
	static final long UNAUTHORIZED_RETRY_MS = 60_000;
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
	/**
	 * Every rev up to this one was pulled, or is this PC's own push ({@link #answered}). At or past {@link #cursor}: the
	 * cursor only moves with a pull, which is what a restart goes on from.
	 */
	private long known = -1;
	/** The user's latest rev as an answer of this round gave it, null when none did. */
	private Long latest;
	/** An answer named a rev this PC is past: the site lost data, everything goes up again after the next hello. */
	private boolean siteWentBack;
	/** An answer of this round doesn't fit the session's hello: another one, at the next tick. */
	private boolean helloAgain;
	/** The site changed or added something in answer to a push (merged, side voids): it comes with a pull. */
	private boolean pullAnyway;
	/** Last time the cursor was at {@link #known}. */
	private long echoAt;
	private long nextSyncAt;
	/** Ask the site for news at this time, if no other answer says there is none. */
	private long nextCheckAt;
	/** Last time a push or another device's records changed something ({@link #IDLE_AFTER_MS}). */
	private long changedAt;
	private long lastPushAt = Long.MIN_VALUE / 2;
	/** The accounts logged in here at the last round, null before the first. */
	private Set<String> lastAccounts;
	/** {@link SyncLedger#unreconciled} at the end of the last round that knew the site's latest rev. */
	private Set<String> stillUnreconciled = Collections.emptySet();
	/**
	 * A round that asks the site for news is wanted at the next tick: a login, "Sync now" ({@link #requestSync()}, without the
	 * lock), or a round that left pages or lost a lease. Rounds used to ask with {@code nextSyncAt = 0}, which the end of the
	 * same round overwrote with the 30 s interval.
	 */
	private final AtomicBoolean requested = new AtomicBoolean();
	/** Somebody asked for the round that runs. */
	private boolean asked;
	/** An offer was recorded ({@link #recorded()}). */
	private final AtomicBoolean recorded = new AtomicBoolean();
	/** The last round left work for the next tick. */
	private boolean again;
	private int failures;
	private long backoffUntil;
	/** Who waits for a pull that starts after they asked ({@link #nextPull}). */
	private final Queue<CompletableFuture<Void>> pullWaiters = new ConcurrentLinkedQueue<>();
	/** Of those, the ones this tick's round answers. */
	private final List<CompletableFuture<Void>> answered = new ArrayList<>();
	private long pulledAllAt;
	private long roundAt;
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
	/** Last time a round asked the site something and got through, 0 if none did in this session. */
	private long syncedAt;
	/** The first of the calls that failed since a round got through, 0 when the last one did. */
	private long failingSince;
	/** The last round failed for the network (the stop then doesn't wait on HTTP timeouts). */
	private boolean lastFailureOffline;
	private long lastFailureAt;
	/** Accounts whose lease the site refused as another user's, until when they are left alone. */
	private final Map<String, Long> foreignUntil = new TreeMap<>();
	/** Foreign accounts this PC writes itself (nothing of them is synced). */
	private final Set<String> foreignWriters = new TreeSet<>();
	/** Accounts the player keeps on this computer, as the last tick or page of a push saw them ({@link SyncV2Host#leftOut}). */
	private Set<String> leftOut = Collections.emptySet();
	/** {@link SyncLedger#sending} after the last round. */
	private Set<String> sending = Collections.emptySet();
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
		/** Asked for again at this time. */
		long nextAt;
		/** Answers in a row that another device holds it, or that the site doesn't know the account yet. */
		int refusals;
		/** What the last call said about the account being logged in here. */
		boolean playing;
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
	 * Sync on the next tick, unless backing off, and ask the site for news. Takes no lock and never waits: callable from the
	 * client thread while a round runs (the next tick then runs another).
	 */
	public void requestSync()
	{
		requested.set(true);
	}

	/**
	 * An offer was recorded: it goes up on the next tick, or {@link #PUSH_GAP_MS} after the last push. Takes no lock and never
	 * waits (client thread).
	 */
	public void recorded()
	{
		recorded.set(true);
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

	/** When the last round that didn't fail began (it may have had nothing to ask the site), 0 if none did in this session. */
	public synchronized long roundAt()
	{
		return roundAt;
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
	 * Everything this PC has of the account goes up once more, its account record first, at the next tick: for an account the player
	 * allowed on the site again ("Send again"). The site says of each line that it has it, or takes it, so nothing counts twice, and it
	 * may be asked at any time. Kept over a restart. Takes no lock and never waits.
	 */
	public void sendAgain(String account)
	{
		ledger.sendAgain(account);
		syncNow();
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
			goLocalAfterFailures(now);
			followLocalPlayers();
			return status;
		}
		String g = host.game();
		if (!g.equals(game))
		{
			resetSession();
			game = g;
		}
		Set<String> players = host.accounts();
		boolean accounts = !players.equals(lastAccounts);
		try
		{
			Set<String> out = host.leftOut();
			if (!out.equals(leftOut))
			{
				leftOut = new TreeSet<>(out);
				requested.set(true); // leases to give back, or a history to pull
			}
		}
		catch (RuntimeException e)
		{
			failed(now, 0, "which accounts to leave out isn't known: " + e, new Counts(), false, SyncV2Status.Reason.SITE_ERROR);
			return status;
		}
		// (who waits for a pull asks for one, also when this tick came between its question and its request)
		boolean news = !answered.isEmpty() || requested.get() || accounts || now >= nextCheckAt;
		if (now < nextSyncAt && !news && !again && !(recorded.get() && now - lastPushAt >= PUSH_GAP_MS) && !leaseDue(now, players))
		{
			return status;
		}
		// a request from now on asks for the next round (this one may already have passed the new work)
		asked = requested.getAndSet(false) || !answered.isEmpty();
		recorded.set(false);
		again = false;
		if (accounts || changedAt == 0)
		{
			lastAccounts = new TreeSet<>(players);
			changedAt = now;
		}
		Counts counts = new Counts();
		try
		{
			helloAgain = false;
			long before = requests;
			syncRound(now, news, counts);
			if (helloAgain || siteWentBack || ledger.schemaInDoubt())
			{
				hello = null;
				again = true;
			}
			roundAt = now;
			incompatible = false;
			failures = 0;
			failingSince = 0;
			if (requests > before)
			{
				syncedAt = now;
			}
			lastFailureOffline = false;
			if (nextSyncAt <= now)
			{
				nextSyncAt = now + SYNC_INTERVAL_MS;
			}
			Set<String> due = ledger.sending();
			again |= !due.isEmpty() && !due.equals(sending); // one round can make the next one's work (an account that is back lets others' go)
			sending = due;
			boolean anyWriter = false, anyAccount = false;
			for (String a : host.accounts())
			{
				anyAccount = true;
				anyWriter |= isWriter(a);
			}
			SyncV2Status.State state = !anyAccount ? SyncV2Status.State.SYNCED
				: anyWriter ? SyncV2Status.State.WRITER : SyncV2Status.State.FOLLOWER;
			publish(SyncV2Status.builder().state(state).cursor(cursor).pushed(counts.pushed).pulled(counts.pulled)
				.rejected(counts.rejected).nextAttemptAt(nextContactAt()).refusedForGood(ledger.refusedForGood())
				.linkedWaiting(ledger.linkedWaiting()).orphanVoids(ledger.orphanVoids()).notPlayedHere(notPlayed.size()).sending(sending).shares(ledger.shares())
				.accounts(accountStates(now)));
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
				backoffUntil = now + UNAUTHORIZED_RETRY_MS + (long) (jitter.nextDouble() * UNAUTHORIZED_RETRY_MS / 2);
				hello = null;
				if (failingSince == 0)
				{
					failingSince = now;
				}
				goLocalAfterFailures(now);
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
		Set<String> removed = ledger.removedAccounts();
		Set<String> vanished = ledger.vanishedAccounts();
		Set<String> foreignOnly = new TreeSet<>(foreign);
		foreignOnly.removeAll(removed);
		Set<String> merging = ledger.unreconciled();
		Set<String> stopped = ledger.repairsStopped();
		all.addAll(stopped);
		for (String a : all)
		{
			LeaseState s = leases.get(a);
			out.put(a, leftOut.contains(a) && !foreignOnly.contains(a) ? SyncV2Status.AccountState.LEFT_OUT
				: vanished.contains(a) ? SyncV2Status.AccountState.VANISHED
				: removed.contains(a) ? SyncV2Status.AccountState.REMOVED
				: foreign.contains(a) ? SyncV2Status.AccountState.OTHER_USER
				: stopped.contains(a) ? SyncV2Status.AccountState.REPAIRS_STOPPED
				: held != null && held.containsKey(a) ? SyncV2Status.AccountState.CATCHING_UP
				: merging.contains(a) ? SyncV2Status.AccountState.MERGING
				: isWriter(a) ? SyncV2Status.AccountState.WRITER
				: s != null && s.lease == null ? SyncV2Status.AccountState.REGISTERING
				: SyncV2Status.AccountState.FOLLOWER);
		}
		return out;
	}

	/** Accounts another osrs.cloud user has on the site (lease or account record refused), or that were removed there: never leased here. */
	private Set<String> foreign()
	{
		Set<String> out = new TreeSet<>(ledger.foreignAccounts());
		out.addAll(ledger.removedAccounts());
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
			if (together())
			{
				// (results the site refuses, made without what another device wrote since: they wait here for the next start)
				push(true, writerAccounts(), true, new Counts(), STOP_PAGES);
			}
			else
			{
				push(true, Collections.emptySet(), false, new Counts(), STOP_PAGES);
				push(false, writerAccounts(), false, new Counts(), STOP_PAGES);
			}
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
		repair(); // (at the next start)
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

	/**
	 * Facts and derived lines in one push: the site checks {@code seen}, and the last round got through (a derived line it can't
	 * take must not hold the facts back).
	 */
	private boolean together()
	{
		return hello != null && hello.isSeen() && failures == 0;
	}

	/** @param news ask the site for other devices' work, unless another answer of the round says there is none */
	private void syncRound(long now, boolean news, Counts counts) throws IOException, SyncException, Incompatible
	{
		latest = null;
		boolean back = hello == null;
		if (cursor < 0)
		{
			cursor = host.loadCursor(game);
			known = cursor;
			echoAt = now;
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
			SyncWire.Hello h = transport.hello(known);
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
			if (h.isResync() || siteWentBack)
			{
				log.info("sync v2: the site had less than this client saw (rev {}, now {}), sending everything again",
					known, h.getCursor());
				siteWentBack = false;
				ledger.resendAll(); // before the cursor: cut off in between, the next start is told again
				saveCursor(0);
				known = 0;
				held.clear();
				host.saveHeld(game, held);
				if (unreadable != null)
				{
					// the site's revs started over: the mark means nothing now, the pull from 0 reads everything again
					unreadable = null;
					host.saveUnreadable(game, null);
				}
			}
			hello = h;
			ledger.siteSchema(h.getSchema());
			if (h.isSeen() && h.getCursor() != null)
			{
				learned(h.getCursor());
				ledger.behind(latest > known);
			}
			if (h.getMaxPushRecords() > 0)
			{
				maxPushRecords = h.getMaxPushRecords();
			}
			if (h.getLeaseTtlMs() > 0)
			{
				// offline for one lease TTL: another PC may have taken over by then
				localAfterMs = clamp(h.getLeaseTtlMs(), MIN_TTL_MS, MAX_TTL_MS);
			}
		}
		for (String a : ledger.toSendAgain())
		{
			ledger.resend(a);
			foreignUntil.remove(a);
		}
		// back online: the accounts follow until their leases say who writes
		goLocal(false);
		ledger.round(leftOut);
		if (held.keySet().removeAll(leftOut))
		{
			host.saveHeld(game, held);
		}
		if (cursor == 0 && !fromTheStart)
		{
			fromTheStart = true;
			ledger.pullsEverything(true);
		}
		pullNewFoldersAgain();

		if (back && cursor > 0 && latest != null && latest > known)
		{
			// while this PC was away others wrote: an order it knew can have ended there, and what it saw since can be of the next one just
			// like it. The site keeps the units a trade once had, so that has to be known before anything goes up
			int before = counts.pulled;
			boolean all = pullAll(counts);
			changedAt = counts.pulled > before ? now : changedAt;
			ledger.pullDone();
			again |= all && held.isEmpty() && ledger.pulledAll();
		}

		// facts and choices first: an acct record registers the account, which the lease needs. The derived lines of accounts
		// that write already go along, on condition that nobody else wrote since this PC last pulled
		push(true, together() ? writerAccounts() : Collections.emptySet(), true, counts, MAX_PAGES_PER_TICK);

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
		// Nor is one the player keeps here.
		Set<String> foreign = foreign();
		for (String a : leftOut)
		{
			if (mayWrite(a, players))
			{
				foreign.add(a);
			}
		}
		wanted.removeAll(foreign);
		wanted.removeAll(leftOut);
		for (String a : new ArrayList<>(leases.keySet()))
		{
			if (!wanted.contains(a))
			{
				release(a);
			}
		}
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
		Set<String> unconfirmed = new TreeSet<>(ledger.unconfirmed());
		unconfirmed.removeAll(foreign);
		unconfirmed.removeAll(leftOut);
		for (String a : wanted)
		{
			leaveOutNow();
			if (leftOut.contains(a))
			{
				continue;
			}
			LeaseState s = leases.get(a);
			// (one the site didn't know may be registered by the push above; one another PC held may be free by now, and a round
			// that asks for news has a call to make anyway)
			if (s == null || leaseDue(s, now, players.contains(a)) || (s.lease == null && counts.pushed > 0)
				|| (news && s.lease != null && !s.lease.isHeld()) || unconfirmed.contains(a))
			{
				refreshLease(a, now);
			}
		}
		for (String a : unconfirmed)
		{
			if (!wanted.contains(a))
			{
				askWhetherItIsThere(a, now);
			}
			again = true; // its account record goes now, or it is gone there
		}

		Set<String> unreconciled = ledger.unreconciled();
		boolean ask = news || !hello.isSeen() || !unreconciled.equals(stillUnreconciled);
		boolean complete;
		if (mustPull(now, ask))
		{
			int before = counts.pulled;
			boolean elsewhere = latest == null || latest > known;
			ledger.behind(elsewhere);
			ledger.pulling(true);
			try
			{
				complete = pullAll(counts);
			}
			finally
			{
				ledger.pulling(false);
			}
			if (elsewhere && counts.pulled > before)
			{
				changedAt = now;
			}
			if (complete)
			{
				latest = known;
				pullAnyway = false;
			}
		}
		else
		{
			// an answer of this round says so, or nobody asked
			complete = latest != null;
		}
		if (complete && fromTheStart)
		{
			fromTheStart = false;
			ledger.pullsEverything(false);
		}
		pullNewFoldersAgain(); // those the pull created, for another PC's lines
		int behind = held.size();
		boolean caughtUp = catchUpHeld(counts);
		if (complete)
		{
			ledger.behind(false);
		}
		ledger.pullDone();
		if (complete && caughtUp)
		{
			pulledAllAt = now;
			nextCheckAt = nextCheck(now);
			answerPullWaiters();
		}
		else if (!caughtUp)
		{
			morePages = true; // who waits for the site's lines waits for all of them
		}
		if ((complete && ledger.pulledAll()) || held.size() < behind)
		{
			again = true; // these accounts have the site's history now: their lines may go
			if (!complete)
			{
				requested.set(true); // merged with it only in a round that knows the site's latest rev
			}
		}

		if (ledger.waitsForOthers())
		{
			nextCheckAt = Math.min(nextCheckAt, now + SYNC_INTERVAL_MS);
		}
		unreconciled = ledger.unreconciled();
		if (complete)
		{
			stillUnreconciled = unreconciled;
		}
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
			// (facts again: what was recorded since the first push, offers that waited for this pull; the site refuses a result
			// before its fills. A round that didn't reach the site's latest rev just now has the site check)
			if (together())
			{
				push(true, writers, !complete, counts, MAX_PAGES_PER_TICK);
			}
			else
			{
				push(true, Collections.emptySet(), false, counts, MAX_PAGES_PER_TICK);
				push(false, writers, false, counts, MAX_PAGES_PER_TICK);
			}
		}
		again |= ledger.laneFull();
		if (latest != null && latest > known)
		{
			requested.set(true); // somebody wrote during this round: pulled at the next tick
		}
		if (!ledger.newFolders(held.keySet()).isEmpty())
		{
			requested.set(true); // replaced, or created, during this round
		}
		again |= repair();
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

	/** Derived lines the site refused: those accounts' history is pulled again, then they are recalculated (M4). False: none. */
	private boolean repair()
	{
		Set<String> repairs = ledger.takeRepairs();
		for (String a : repairs)
		{
			held.merge(a, 0L, Math::min);
			LeaseState s = leases.get(a);
			if (s != null)
			{
				setWriter(a, s, false);
			}
		}
		if (!repairs.isEmpty())
		{
			host.saveHeld(game, held);
		}
		return !repairs.isEmpty();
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
			if (foreignWriters.remove(a) && !local)
			{
				ledger.setWriter(a, false);
			}
		}
		host.saveHeld(game, held);
		ledger.pullsAgain(fresh, byCursor);
	}

	/** The round must pull: see {@link #known} for what the answers of this round say. */
	private boolean mustPull(long now, boolean ask)
	{
		if (pullAnyway || (latest != null && latest > known) || (latest == null && ask))
		{
			return true;
		}
		if (cursor >= known)
		{
			echoAt = now;
		}
		else if (now - echoAt >= ECHO_MS)
		{
			return true;
		}
		for (LeaseState s : leases.values())
		{
			if (s.lease != null && s.lease.isHeld() && cursor < s.lease.getAcquiredRev())
			{
				return true; // pull before match, and the site wants to see this cursor with the derived lines
			}
		}
		return false;
	}

	private boolean leaseDue(long now, Set<String> players)
	{
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			if (leaseDue(e.getValue(), now, players.contains(e.getKey())))
			{
				return true;
			}
		}
		return false;
	}

	/** Also when the account logged in or out here: the site shows when its game was last open. */
	private static boolean leaseDue(LeaseState s, long now, boolean playing)
	{
		return s.dirty || now >= s.nextAt || s.playing != playing;
	}

	/** When the site is called next, if nothing happens until then (status). */
	private long nextContactAt()
	{
		long at = nextCheckAt;
		for (LeaseState s : leases.values())
		{
			at = Math.min(at, s.nextAt);
		}
		return at;
	}

	/** When the site is asked for news unless a lease answer, which brings them, comes first. */
	private long nextCheck(long now)
	{
		if (!hello.isSeen())
		{
			return now + SYNC_INTERVAL_MS;
		}
		long renew = clamp(hello.getLeaseRenewMs(), MIN_RENEW_MS, MAX_RENEW_MS);
		long at = now + spread(leases.isEmpty() && host.accounts().isEmpty() ? Math.min(MAX_RENEW_MS, renew * LOGGED_OUT_FACTOR) : renew);
		for (LeaseState s : leases.values())
		{
			if (s.lease != null)
			{
				at = Math.max(at, s.nextAt + MIN_RENEW_MS);
			}
		}
		return at;
	}

	/** Clients that started together don't stay together: 85 to 100 % of the interval. */
	private long spread(long ms)
	{
		return (long) (ms * (0.85 + 0.15 * jitter.nextDouble()));
	}

	private static long clamp(long v, long min, long max)
	{
		return Math.max(min, Math.min(max, v));
	}

	/** Giving back a lease this PC doesn't have changes nothing, and the answer says whether the site knows the account. */
	private void askWhetherItIsThere(String account, long now) throws IOException, SyncException
	{
		try
		{
			transport.lease(game, account, host.deviceId(), true, false, false);
			ledger.confirmed(account);
		}
		catch (SyncException e)
		{
			if ("ACCOUNT_OWNED_BY_OTHER_USER".equals(e.getCode()))
			{
				foreignUntil.put(account, now + FOREIGN_RECHECK_MS);
			}
			else if ("ACCOUNT_NOT_REGISTERED".equals(e.getCode()))
			{
				isNotThere(account, e);
			}
			else
			{
				throw e;
			}
		}
	}

	private void isNotThere(String account, SyncException e)
	{
		if (e.isRemoved())
		{
			ledger.removedThere(account);
		}
		else
		{
			ledger.notRegistered(account); // (records go up in this thread too: the answer is no older than the mark)
		}
	}

	private void refreshLease(String account, long now) throws IOException, SyncException
	{
		LeaseState s = leases.computeIfAbsent(account, k -> new LeaseState());
		s.playing = host.accounts().contains(account);
		SyncWire.Lease l;
		try
		{
			l = transport.lease(game, account, host.deviceId(), false, s.playing, now - changedAt >= IDLE_AFTER_MS);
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
			isNotThere(account, e);
			// the ledger has not pushed the account record yet: follower until it has
			log.debug("sync v2: {} is not registered on the site yet", account);
			setWriter(account, s, false);
			helloAgain |= s.lease != null; // it knew the account
			s.lease = null;
			s.dirty = false;
			s.nextAt = now + refusedMs(s);
			return;
		}
		ledger.confirmed(account);
		s.dirty = false;
		schedule(s, l, now);
		if (l.getRev() != null)
		{
			if (hello.isSeen())
			{
				learned(l.getRev());
			}
			else
			{
				helloAgain = true; // the site was updated since
			}
		}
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
		ledger.leased(account);
	}

	/** When the lease is asked for again: as the answer says, within this plugin's bounds, and well before it runs out. */
	private void schedule(LeaseState s, SyncWire.Lease l, long now)
	{
		long renew = l.getRenewMs() > 0 ? l.getRenewMs() : hello.getLeaseRenewMs();
		renew = clamp(renew, MIN_RENEW_MS, MAX_RENEW_MS);
		if (l.isHeld())
		{
			s.refusals = 0;
			long ttl = l.getTtlMs() > 0 ? l.getTtlMs() : hello.getLeaseTtlMs();
			s.nextAt = now + spread(ttl > 0 ? Math.max(MIN_RENEW_MS, Math.min(renew, ttl * 85 / 100)) : renew);
			return;
		}
		// soon at first (the other PC is often on its way out), then as often as a renewal; the moment it runs out in any case
		long wait = Math.min(renew, refusedMs(s));
		s.nextAt = now + (l.getExpiresInMs() > 0 ? Math.min(wait, l.getExpiresInMs() + 1000 + (long) (jitter.nextDouble() * 4000)) : wait);
	}

	private long refusedMs(LeaseState s)
	{
		return spread(Math.min(MAX_RENEW_MS, FOLLOWER_FIRST_MS << Math.min(s.refusals++, 6)));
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
				transport.lease(game, account, host.deviceId(), true, false, false);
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

	/** Local mode once the site is out of reach for a lease's length, from the first call that failed (calls are minutes apart). */
	private void goLocalAfterFailures(long now)
	{
		if (failingSince > 0 && now - failingSince >= localAfterMs)
		{
			goLocal(true);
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

	/**
	 * Sends what waits, up to {@code maxPages} pushes.
	 *
	 * @param facts     facts and choices of every account
	 * @param derivedOf the derived lines of these accounts
	 * @param guarded   the derived lines go on condition that nobody else wrote since this PC last pulled: the site refuses
	 *                  them otherwise, and the round pulls before it sends them again
	 */
	private void push(boolean facts, Set<String> derivedOf, boolean guarded, Counts counts, int maxPages)
		throws IOException, SyncException
	{
		if (!facts && derivedOf.isEmpty())
		{
			return;
		}
		int chunk = Math.max(1, Math.min(hello == null ? maxPushRecords : hello.getMaxPushRecords(), 5000));
		Set<Long> sent = new HashSet<>();
		for (int page = 0; page < maxPages; page++)
		{
			List<SyncLedger.Outgoing> batch;
			do
			{
				leaveOutNow();
				batch = batch(facts, derivedOf, chunk);
				if (batch.isEmpty())
				{
					return;
				}
			}
			while (leftOutSince(batch));
			boolean progress = false;
			for (SyncLedger.Outgoing o : batch)
			{
				progress |= sent.add(o.getToken());
			}
			if (!progress)
			{
				// lines answered by a retryable rejection come back at once: the next round sends them again
				ledger.unsent(batch);
				return;
			}
			long before = known;
			SyncWire.PushResponse answer;
			List<SyncResult> results;
			try
			{
				answer = transport.push(game, host.deviceId(), Math.max(cursor, 0),
					guarded && !derivedOf.isEmpty() ? Long.valueOf(before) : null, batch);
				results = matchResults(batch, answer.getResults());
			}
			catch (IOException | SyncException | RuntimeException e)
			{
				// not answered (or an answer that doesn't fit the batch): the lines go again with the next push (an
				// answer lost after the site applied them is answered "unchanged" then)
				ledger.unsent(batch);
				throw e;
			}
			boolean behind = pushed(answer);
			if (behind)
			{
				results = pullFirst(batch, results);
			}
			Set<String> leaseTrouble = new TreeSet<>();
			for (int i = 0; i < batch.size(); i++)
			{
				SyncResult r = results.get(i);
				if (r.isLeaseProblem())
				{
					if (!(guarded && behind && SyncResult.PULL_REQUIRED.equals(r.code())))
					{
						leaseTrouble.add(batch.get(i).getAccount());
					}
				}
				else if (!r.isAccepted())
				{
					counts.rejected++;
					log.warn("sync v2: {} {} rejected: {}", r.getKind(), r.getId(), r.getReason());
				}
				else
				{
					counts.pushed++;
					pullAnyway |= SyncResult.MERGED.equals(r.getStatus());
				}
			}
			if (behind)
			{
				ledger.sentBehind(batch);
			}
			Set<String> back = new TreeSet<>(ledger.foreignAccounts());
			ledger.acknowledged(batch, results);
			back.removeAll(ledger.foreignAccounts());
			foreignUntil.keySet().removeAll(back); // the site took something of it again: its lease is asked for now, not in an hour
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
			if (behind && guarded && !derivedOf.isEmpty())
			{
				return; // pull first
			}
		}
		again = true; // more to push: come back right away
	}

	/**
	 * The player can switch an account off at any time, also after the round began or without one (the last push): from then on nothing of
	 * it goes. One switched on again waits for the next round, which pulls it first.
	 */
	private void leaveOutNow()
	{
		Set<String> now = host.leftOut();
		if (leftOut.containsAll(now))
		{
			return;
		}
		leftOut = new TreeSet<>(leftOut);
		leftOut.addAll(now);
		ledger.leaveOut(leftOut);
		requested.set(true); // its lease to give back
	}

	/** The same after the lines were read, right before they go: then they are read again. */
	private boolean leftOutSince(List<SyncLedger.Outgoing> batch)
	{
		boolean since = true;
		try
		{
			since = !leftOut.containsAll(host.leftOut());
		}
		finally
		{
			if (since)
			{
				ledger.unsent(batch);
			}
		}
		return since;
	}

	/**
	 * Others wrote since this PC last pulled: units that a result of its shares with another one are perhaps only the units of what they
	 * wrote. (The site looks at the lease for automatic results only, so a sale the player matched gets this far from a computer that slept
	 * while another one played.) That comes with the pull, and what still differs then is refused again. Without this the account would
	 * be repaired, a pull of all of it.
	 */
	private static List<SyncResult> pullFirst(List<SyncLedger.Outgoing> batch, List<SyncResult> results)
	{
		List<SyncResult> out = new ArrayList<>(results);
		for (int i = 0; i < batch.size(); i++)
		{
			SyncResult r = results.get(i);
			LedgerRecord line = batch.get(i).getRecord();
			if (SyncResult.OVER_ALLOCATED.equals(r.code()) && line instanceof TransactionRecord && ((TransactionRecord) line).getMethod() != Method.LEGACY)
			{
				out.set(i, SyncResult.rejected(r.getKind(), r.getId(), SyncResult.PULL_REQUIRED, r.getConflicts()));
			}
		}
		return out;
	}

	/**
	 * Up to {@code chunk} lines (a few more at most). The facts are read again after the derived lines: one recorded in
	 * between goes along with what was derived from it.
	 */
	private List<SyncLedger.Outgoing> batch(boolean facts, Set<String> derivedOf, int chunk)
	{
		List<SyncLedger.Outgoing> out = new ArrayList<>(facts ? ledger.pending(chunk, null) : Collections.emptyList());
		if (derivedOf.isEmpty() || out.size() >= chunk)
		{
			return out;
		}
		try
		{
			List<SyncLedger.Outgoing> derived = ledger.pending(chunk - out.size(), derivedOf);
			if (facts && !derived.isEmpty())
			{
				out.addAll(ledger.pending(chunk, null));
			}
			out.addAll(derived);
			return out;
		}
		catch (RuntimeException e)
		{
			ledger.unsent(out);
			throw e;
		}
	}

	/** An answer named the user's latest rev. One from before what this PC saw: the site lost data. */
	private void learned(long rev)
	{
		latest = rev;
		siteWentBack |= rev < known;
	}

	/** What a push's answer says about the user's revs: true when somebody else wrote since this PC last pulled. */
	private boolean pushed(SyncWire.PushResponse answer)
	{
		long now = clock.getAsLong();
		lastPushAt = now;
		changedAt = now;
		pullAnyway |= answer.getSideVoids() > 0;
		if (hello == null || !hello.isSeen() || answer.getBase() == null || answer.getCursor() == null)
		{
			return false; // an older site: every round pulls
		}
		learned(answer.getCursor());
		siteWentBack |= answer.getBase() < known; // (this push may have moved its rev past what this PC saw)
		if (answer.getBase() > known)
		{
			return true;
		}
		known = Math.max(known, answer.getCursor());
		return false;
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
		ledger.pulling(true);
		try
		{
			for (int page = 0; page < MAX_PAGES_PER_TICK && !done; page++)
			{
				if (at >= known) // (past the cursor: what this PC pushed since it moved is missing in a new folder too)
				{
					done = true;
					break;
				}
				SyncWire.PullPage p = transport.pull(game, at, limit);
				markUnreadable(p, at);
				if (!p.getRecords().isEmpty())
				{
					Set<String> skipped = ledger.applyRemote(p.getRecords(), ready);
					for (String a : skipped)
					{
						// closed here since: it stays held, from this page on
						ready.remove(a);
						held.merge(a, at, Math::max);
						host.saveHeld(game, held);
					}
					if (ready.isEmpty())
					{
						return true;
					}
					counts.pulled += p.getRecords().size();
					pulledTotal += p.getRecords().size();
				}
				done = p.getCursor() <= at || !p.isHasMore();
				at = Math.max(at, p.getCursor());
			}
			done |= at >= known;
		}
		finally
		{
			ledger.pulling(false);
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
			again = true;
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
		if (failingSince == 0)
		{
			failingSince = now;
		}
		goLocalAfterFailures(now);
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
		known = -1;
		latest = null;
		pullAnyway = false;
		siteWentBack = false;
		roundAt = 0;
		changedAt = 0;
		stillUnreconciled = Collections.emptySet();
		lastAccounts = null;
		failingSince = 0;
		fromTheStart = false;
		nextSyncAt = 0;
		nextCheckAt = 0;
	}

	private void saveCursor(long value)
	{
		// (back: the site or this plugin starts over from there)
		known = value < cursor ? value : Math.max(known, value);
		cursor = value;
		host.saveCursor(game, value);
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
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
			throws IOException, SyncException
		{
			check();
			return inner.lease(game, accountId, deviceId, release, playing, idle);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			check();
			return inner.push(game, deviceId, since, seen, records);
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			check();
			return inner.pull(game, since, limit);
		}
	}
}
