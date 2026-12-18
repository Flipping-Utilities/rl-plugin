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
 *   ({@link SyncLedger#needsWriter}: a choice made here on an account played elsewhere, results computed offline).
 *   Held ones are renewed every {@code renewMs}; one no longer needed is released.</li>
 *   <li>Pull until {@code hasMore} is false and apply what other devices wrote. Records of accounts this PC can't take
 *   yet (not upgraded here) are held: pulled again from where they started once it can.</li>
 *   <li><b>Pull before match</b>: an account whose lease this PC holds becomes a writer once the cursor has reached the
 *   lease's {@code acquiredRev}; the ledger then derives what waited, and the round pushes the derived lines.</li>
 * </ol>
 * <b>Local mode</b>: with sync off (signed out) or the site unreachable for {@link #LOCAL_AFTER_MS}, this PC writes every
 * account's results on its own, as without sync. Back online, the accounts follow again until their leases are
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

	/** Whether this client writes the automatic results of {@code account} (lease held and pulled, or local mode). */
	public synchronized boolean isWriter(String account)
	{
		LeaseState s = leases.get(account);
		return local || (s != null && s.writer);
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
			return status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();
		}
		if (now < backoffUntil)
		{
			if (!local && now - lastOkAt >= LOCAL_AFTER_MS)
			{
				goLocal(true);
			}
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
			failures = 0;
			lastOkAt = now;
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
				.rejected(counts.rejected).nextAttemptAt(nextSyncAt).build();
		}
		catch (Incompatible e)
		{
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
		}
		return status;
	}

	/**
	 * Logout of every account or shutdown: a last push, then every lease is released so another PC can take over at
	 * once. Blocking, best effort: call it before the ledger closes.
	 */
	public synchronized void logout()
	{
		if (!host.enabled() || hello == null)
		{
			resetSession();
			return;
		}
		try
		{
			pushPhase(null, new Counts());
			pushPhase(writerAccounts(), new Counts());
		}
		catch (IOException | SyncException | RuntimeException e)
		{
			log.debug("sync v2: last push failed: {}", e.getMessage());
		}
		for (String a : new ArrayList<>(leases.keySet()))
		{
			release(a);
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
		}
		// back online: the accounts follow until their leases say who writes
		goLocal(false);

		// facts and choices first: an acct record registers the account, which the lease needs
		pushPhase(null, counts);

		Set<String> wanted = new TreeSet<>(host.accounts());
		wanted.addAll(ledger.needsWriter());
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

		pullAll(counts);
		catchUpHeld(counts);
		ledger.pullDone();

		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			LeaseState s = e.getValue();
			if (!s.writer && s.lease != null && s.lease.isHeld() && cursor >= s.lease.getAcquiredRev())
			{
				s.writer = true;
				ledger.setWriter(e.getKey(), true);
			}
		}
		pushPhase(writerAccounts(), counts);
		// another device writes these: what was derived here (offline, or before the lease moved) never goes up
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			LeaseState s = e.getValue();
			if (s.lease != null && s.lease.isHeldByOther())
			{
				ledger.dropDerived(e.getKey());
			}
		}
	}

	private Set<String> writerAccounts()
	{
		Set<String> out = new TreeSet<>();
		for (Map.Entry<String, LeaseState> e : leases.entrySet())
		{
			if (e.getValue().writer)
			{
				out.add(e.getKey());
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

	private void release(String account)
	{
		LeaseState s = leases.remove(account);
		if (s == null)
		{
			return;
		}
		setWriter(account, s, false);
		if (s.lease != null && s.lease.isHeld())
		{
			try
			{
				transport.lease(game, account, host.deviceId(), true);
			}
			catch (IOException | SyncException e)
			{
				log.debug("sync v2: releasing the lease of {} failed: {}", account, e.getMessage());
			}
		}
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
		log.info(on ? "sync v2: local mode, this PC writes every account's results until it syncs again"
			: "sync v2: back online, accounts follow until their leases are settled");
		ledger.setWriterAll(on);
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
		if (derivedOf != null && derivedOf.isEmpty())
		{
			return;
		}
		int chunk = Math.max(1, Math.min(hello == null ? 1000 : hello.getMaxPushRecords(), 5000));
		Set<Long> seen = new HashSet<>();
		for (int page = 0; page < MAX_PAGES_PER_TICK; page++)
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

	private void pullAll(Counts counts) throws IOException, SyncException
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
				return;
			}
		}
		// more to pull: come back right away
		nextSyncAt = 0;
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
