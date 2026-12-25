package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.BuysOnTheWay;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import lombok.Value;

/**
 * What {@link BuysOnTheWay} is made from, besides the account's own state ({@link V2Runtime#buysOnTheWay}):
 * <ul>
 * <li>buys the client thread handed over that the ledger thread hasn't come to;</li>
 * <li>those recorded that the ledger doesn't have yet (another client writes the journal), and the running ones;</li>
 * <li>a login's pull that is still going after its offers stopped waiting for it.</li>
 * </ul>
 * Each ends by itself, whatever happens to the site, the writer or the disk: nobody waits for good. Any thread.
 */
final class BuyWaits
{
	/** A pull, or a line another client has to journal, that takes longer isn't waited for any more. */
	static final long MAX_MS = 120_000;
	/** The review's detectors look at what a pull brought before its sales can say "no buy found" again. */
	static final long LOOK_MS = 2_000;
	/** The offers a login shows can come a moment before the login does. */
	private static final long LOGIN_MARGIN_MS = 60_000;

	/** Tests: other limits. */
	volatile long maxMs = MAX_MS;
	volatile long lookMs = LOOK_MS;

	private final ScheduledExecutorService scheduler;
	private final Runnable changed;
	/** Buys with the ledger thread, by account and item. */
	private final Map<String, Integer> given = new ConcurrentHashMap<>();
	/** Those of {@link #given} that somebody was told about: told again when they are over. */
	private final Set<String> told = ConcurrentHashMap.newKeySet();
	private final Map<String, Recorded> recorded = new ConcurrentHashMap<>();
	/** Accounts with a pull going, each with that one's own mark. */
	private final Map<String, Object> pulls = new ConcurrentHashMap<>();
	private final Map<String, Long> logins = new ConcurrentHashMap<>();

	@Value
	private static class Recorded
	{
		/** Item → when its line was handed on. */
		Map<Integer, Long> handedOn;
		/** Item → units of a running buy not handed on yet. */
		Map<Integer, Long> running;
	}

	BuyWaits(ScheduledExecutorService scheduler, Runnable changed)
	{
		this.scheduler = scheduler;
		this.changed = changed;
	}

	/** A buy with units goes to the ledger thread; {@code done}: it was there. */
	void given(String hash, int itemId, CompletableFuture<?> done)
	{
		String key = hash + " " + itemId;
		given.merge(key, 1, Integer::sum);
		done.whenComplete((v, e) ->
		{
			if (given.computeIfPresent(key, (k, n) -> n == 1 ? null : (Integer) (n - 1)) == null && told.remove(key))
			{
				changed.run();
			}
		});
	}

	/**
	 * What of the account isn't in the ledger as of its last snapshot. Ledger thread, after an offer and after a snapshot, never
	 * between a line and its snapshot: a sale would be without a buy for that moment.
	 *
	 * @return whether that is news
	 */
	boolean recorded(String hash, Map<Integer, Long> handedOn, Map<Integer, Long> running)
	{
		Recorded now = handedOn.isEmpty() && running.isEmpty() ? null : new Recorded(handedOn, running);
		return !Objects.equals(now, now == null ? recorded.remove(hash) : recorded.put(hash, now));
	}

	void login(String hash, long at)
	{
		logins.put(hash, at);
	}

	/** Another PC's lines are asked for: sales since the login can get theirs until the pull is over. */
	void pulling(String hash, CompletableFuture<?> pull)
	{
		Object mark = new Object();
		pulls.put(hash, mark);
		pull.whenComplete((v, e) -> endLater(hash, mark, lookMs));
		endLater(hash, mark, maxMs);
	}

	private void endLater(String hash, Object mark, long ms)
	{
		Runnable end = () ->
		{
			if (pulls.remove(hash, mark))
			{
				changed.run();
			}
		};
		try
		{
			scheduler.schedule(end, ms, TimeUnit.MILLISECONDS);
		}
		catch (RuntimeException stopped)
		{
			end.run();
		}
	}

	/** @param all the account's state says that any buy can still come */
	BuysOnTheWay of(String hash, boolean all, long now)
	{
		Set<Integer> items = new HashSet<>();
		String prefix = hash + " ";
		for (String k : given.keySet())
		{
			if (k.startsWith(prefix))
			{
				told.add(k);
				if (given.containsKey(k)) // else it was over just before, and nobody would be told again
				{
					items.add(Integer.parseInt(k.substring(prefix.length())));
				}
			}
		}
		Recorded r = recorded.get(hash);
		if (r != null)
		{
			r.handedOn.forEach((item, at) ->
			{
				if (now - at < maxMs)
				{
					items.add(item);
				}
			});
		}
		boolean any = all || pulls.containsKey(hash);
		return !any && items.isEmpty() && r == null ? BuysOnTheWay.NONE
			: new BuysOnTheWay(any, items, r == null ? Collections.<Integer, Long>emptyMap() : r.running);
	}

	/** Sales from before the login had their time: they don't change with every login. */
	boolean sinceLogin(String hash, long saleAt)
	{
		Long at = logins.get(hash);
		return at != null && saleAt >= at - LOGIN_MARGIN_MS;
	}
}
