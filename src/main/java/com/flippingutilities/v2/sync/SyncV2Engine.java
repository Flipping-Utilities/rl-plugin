package com.flippingutilities.v2.sync;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Sync v2 client: keeps the local ledger and the site in step, with two PCs on one account.
 *
 * <p>Each {@link #tick} (every few seconds from the sync thread; the work itself only runs every
 * {@link #SYNC_INTERVAL_MS} unless {@link #requestSync()} asks for it sooner):</p>
 * <ol>
 *   <li>{@code hello} once per session: protocol check; on {@code resync} (the site lost data) the cursor goes back to
 *   0 and every local record is queued again.</li>
 *   <li>Lease of the logged-in account, renewed every {@code renewMs}. Held: this client is the <b>writer</b> of
 *   automatic results. Held by another PC: <b>follower</b>, it pushes facts and user work and pulls the writer's
 *   transactions; it takes over once the other lease expires.</li>
 *   <li>Push the outbox, in chunks. Automatic records refused for lease reasons are dropped locally
 *   ({@link SyncLedger#dropAutomatic}); the writer's results come with the pull.</li>
 *   <li>Pull until {@code hasMore} is false and apply what other devices wrote.</li>
 *   <li><b>Pull before match</b>: a client that has just acquired (or taken over) the lease becomes the writer only once
 *   its cursor has reached the rev of the takeover; then the ledger matches, and its results are pushed right away.</li>
 * </ol>
 * Network and server failures back off exponentially (5 s → 5 min, or {@code Retry-After}); nothing is lost meanwhile
 * because the outbox is the ledger's journal. While offline, the writer stops writing automatic results once its lease
 * has expired by the local clock: another PC may have taken over.
 */
@Slf4j
public class SyncV2Engine
{
	public static final long SYNC_INTERVAL_MS = 30_000;
	static final long MIN_BACKOFF_MS = 5_000;
	static final long MAX_BACKOFF_MS = 300_000;
	/** Bounds one tick's work so a huge first upload doesn't hog the sync thread. */
	static final int MAX_PAGES_PER_TICK = 100;

	private final SyncTransport transport;
	private final SyncLedger ledger;
	private final SyncV2Host host;
	private final LongSupplier clock;
	private final Random jitter;

	private SyncWire.Hello hello;
	private String game;
	private String leaseAccount;
	private SyncWire.Lease lease;
	private long leaseCheckedAt;
	private boolean leaseDirty;
	private boolean writer;
	private long cursor = -1;
	private long nextSyncAt;
	private int failures;
	private long backoffUntil;
	private SyncV2Status status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();

	public SyncV2Engine(SyncTransport transport, SyncLedger ledger, SyncV2Host host, LongSupplier clock)
	{
		this(transport, ledger, host, clock, new Random());
	}

	SyncV2Engine(SyncTransport transport, SyncLedger ledger, SyncV2Host host, LongSupplier clock, Random jitter)
	{
		this.transport = transport;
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
	synchronized void clearBackoff()
	{
		backoffUntil = 0;
	}

	public synchronized SyncV2Status status()
	{
		return status;
	}

	public synchronized boolean isWriter()
	{
		return writer;
	}

	/** Runs one sync round if one is due. Returns the latest status. */
	public synchronized SyncV2Status tick()
	{
		long now = clock.getAsLong();
		if (!host.enabled())
		{
			resetSession();
			return status = SyncV2Status.builder().state(SyncV2Status.State.IDLE).build();
		}
		if (now < backoffUntil)
		{
			return status;
		}
		// a lease renewal can't wait for the next sync round
		boolean leaseDue = lease != null && lease.isHeld() && now - leaseCheckedAt >= renewMs();
		if (now < nextSyncAt && !leaseDue && !leaseDirty && !accountChanged())
		{
			return status;
		}
		Counts counts = new Counts();
		try
		{
			syncRound(now, counts);
			failures = 0;
			nextSyncAt = now + SYNC_INTERVAL_MS;
			String account = host.account();
			SyncV2Status.State state = account == null ? SyncV2Status.State.SYNCED
				: writer ? SyncV2Status.State.WRITER : SyncV2Status.State.FOLLOWER;
			status = SyncV2Status.builder().state(state).cursor(cursor).pushed(counts.pushed).pulled(counts.pulled)
				.rejected(counts.rejected).nextAttemptAt(nextSyncAt).build();
		}
		catch (Incompatible e)
		{
			backoffUntil = now + 3_600_000;
			status = SyncV2Status.builder().state(SyncV2Status.State.INCOMPATIBLE).detail(e.getMessage())
				.cursor(cursor).nextAttemptAt(backoffUntil).build();
		}
		catch (SyncException e)
		{
			if (e.isUnauthorized())
			{
				backoffUntil = now + 60_000;
				hello = null;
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
	 * Logout or shutdown: a last push, then the lease is released so another PC can take over at once. Best effort.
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
			pushAll(new Counts());
			if (leaseAccount != null && lease != null && lease.isHeld())
			{
				transport.lease(game, leaseAccount, host.deviceId(), true);
			}
		}
		catch (IOException | SyncException e)
		{
			log.debug("sync v2: logout push/release failed: {}", e.getMessage());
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
				ledger.resendAll();
			}
			hello = h;
		}

		// facts first: an acct record registers the account, which the lease needs
		pushAll(counts);
		String account = host.account();
		if (accountChanged())
		{
			releaseQuietly();
			leaseAccount = account;
			lease = null;
		}
		// a follower asks every round: the holder may have logged out (released) or expired
		if (account != null && (lease == null || !lease.isHeld() || leaseDirty || now - leaseCheckedAt >= renewMs()))
		{
			refreshLease(account, now);
		}

		pullAll(counts);
		if (maybeBecomeWriter())
		{
			// the engine matched what was waiting for a writer: send it now
			pushAll(counts);
		}
	}

	private void refreshLease(String account, long now) throws IOException, SyncException
	{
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
			// the ledger has not journaled the account record yet: follower until it has
			log.debug("sync v2: {} is not registered on the site yet", account);
			setWriter(account, false);
			lease = null;
			leaseCheckedAt = now;
			return;
		}
		leaseCheckedAt = now;
		leaseDirty = false;
		boolean changedHands = lease == null || !lease.isHeld() || lease.getEpoch() != l.getEpoch();
		if (!l.isHeld() || changedHands)
		{
			// follower, or a fresh acquisition: no automatic work until we have pulled to the takeover
			setWriter(account, false);
		}
		if (l.isHeld() && changedHands)
		{
			log.debug("sync v2: lease of {} acquired (epoch {}, pull to {})", account, l.getEpoch(), l.getAcquiredRev());
		}
		lease = l;
	}

	private boolean maybeBecomeWriter()
	{
		if (writer || leaseAccount == null || lease == null || !lease.isHeld() || cursor < lease.getAcquiredRev())
		{
			return false;
		}
		setWriter(leaseAccount, true);
		return true;
	}

	private void pushAll(Counts counts) throws IOException, SyncException
	{
		int chunk = Math.max(1, Math.min(hello == null ? 1000 : hello.getMaxPushRecords(), 5000));
		Set<Long> seen = new HashSet<>();
		for (int page = 0; page < MAX_PAGES_PER_TICK; page++)
		{
			List<SyncLedger.Outgoing> batch = ledger.pending(chunk);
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
				log.warn("sync v2: the ledger keeps returning the same outbox lines, stopping this round");
				return;
			}
			SyncWire.PushResponse response = transport.push(game, host.deviceId(), cursor, batch);
			List<SyncResult> results = response.getResults();
			if (results.size() != batch.size())
			{
				throw new IOException("push answered " + results.size() + " results for " + batch.size() + " records");
			}
			List<SyncLedger.Outgoing> answered = new ArrayList<>();
			List<SyncResult> answers = new ArrayList<>();
			Map<String, List<SyncLedger.Outgoing>> refused = new LinkedHashMap<>();
			for (int i = 0; i < batch.size(); i++)
			{
				SyncResult r = results.get(i);
				SyncLedger.Outgoing o = batch.get(i);
				if (r.isLeaseProblem())
				{
					refused.computeIfAbsent(o.getAccount(), k -> new ArrayList<>()).add(o);
					continue;
				}
				if (!r.isAccepted())
				{
					counts.rejected++;
					log.warn("sync v2: {} {} rejected: {}", r.getKind(), r.getId(), r.getReason());
				}
				answered.add(o);
				answers.add(r);
			}
			if (!answered.isEmpty())
			{
				ledger.acknowledged(answered, answers);
			}
			for (Map.Entry<String, List<SyncLedger.Outgoing>> e : refused.entrySet())
			{
				log.info("sync v2: {} automatic records for {} refused (lease moved): dropped, the writer's come with the pull",
					e.getValue().size(), e.getKey());
				if (e.getKey() != null && e.getKey().equals(leaseAccount))
				{
					setWriter(leaseAccount, false);
					leaseDirty = true;
				}
				ledger.dropAutomatic(e.getKey(), e.getValue());
			}
			counts.pushed += answered.size();
		}
	}

	private void pullAll(Counts counts) throws IOException, SyncException
	{
		int limit = Math.max(1, Math.min(hello == null ? 1000 : hello.getMaxPull(), 5000));
		for (int page = 0; page < MAX_PAGES_PER_TICK; page++)
		{
			SyncWire.PullPage p = transport.pull(game, cursor, limit);
			if (!p.getRecords().isEmpty())
			{
				ledger.applyRemote(p.getRecords());
				counts.pulled += p.getRecords().size();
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

	// ------------------------------------------------------------------ helpers

	private void failed(long now, long retryAfterMs, String detail, Counts counts, boolean permanent)
	{
		failures++;
		long backoff = permanent ? MAX_BACKOFF_MS
			: Math.min(MAX_BACKOFF_MS, MIN_BACKOFF_MS << Math.min(failures - 1, 10));
		backoff = Math.max(backoff, retryAfterMs);
		backoff += (long) (jitter.nextDouble() * backoff * 0.2);
		backoffUntil = now + backoff;
		// offline past the lease's end: another PC may have taken over, stop writing automatic results
		if (writer && lease != null && now >= lease.getExpiresAt())
		{
			setWriter(leaseAccount, false);
			lease = lease.toBuilder().held(false).build();
		}
		log.debug("sync v2: {} (retry in {} ms)", detail, backoff);
		status = SyncV2Status.builder().state(SyncV2Status.State.OFFLINE).detail(detail).cursor(cursor)
			.pushed(counts.pushed).pulled(counts.pulled).rejected(counts.rejected).nextAttemptAt(backoffUntil).build();
	}

	private boolean accountChanged()
	{
		String account = host.account();
		return account == null ? leaseAccount != null : !account.equals(leaseAccount);
	}

	private void setWriter(String account, boolean value)
	{
		if (account == null)
		{
			return;
		}
		if (writer != value || !account.equals(leaseAccount))
		{
			ledger.setWriter(account, value);
		}
		writer = value && account.equals(leaseAccount);
	}

	private void releaseQuietly()
	{
		if (leaseAccount == null)
		{
			return;
		}
		setWriter(leaseAccount, false);
		if (lease != null && lease.isHeld())
		{
			try
			{
				transport.lease(game, leaseAccount, host.deviceId(), true);
			}
			catch (IOException | SyncException e)
			{
				log.debug("sync v2: releasing the lease of {} failed: {}", leaseAccount, e.getMessage());
			}
		}
	}

	private void resetSession()
	{
		if (leaseAccount != null && writer)
		{
			ledger.setWriter(leaseAccount, false);
		}
		hello = null;
		leaseAccount = null;
		lease = null;
		writer = false;
		leaseDirty = false;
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
		return hello == null ? 30_000 : hello.getLeaseRenewMs();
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
}
