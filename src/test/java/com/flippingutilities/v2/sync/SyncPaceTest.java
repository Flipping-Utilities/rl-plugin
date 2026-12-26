package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * How often the sync client calls the site, and that the rules for two PCs hold at that pace: against the fake site, with
 * the plugin's own 5 s tick on a simulated clock.
 */
public class SyncPaceTest
{
	private static final long TICK = 5_000;
	private static final long MINUTE = 60_000;

	private final AtomicLong clock = new AtomicLong(1_767_225_600_000L);
	private final FakeSyncServer site = new FakeSyncServer(clock::get);
	private int seeds;
	private int flips;

	// ------------------------------------------------------------------ requests

	/** Nothing happens: one call a beat renews the lease and says there is nothing to pull; less often after 10 quiet minutes. */
	@Test
	public void anIdleAccountIsOneCallEveryFewMinutes()
	{
		Pc a = new Pc("a", "1");
		a.run(15 * MINUTE);
		a.calls.clear();
		a.run(60 * MINUTE);
		assertEquals("only the lease", Collections.singleton("lease"), a.calls.keySet());
		assertTrue(a.calls.toString(), a.count() >= 15 && a.count() <= 18);
		assertEquals("\"Synced ... ago\" counts from the last call, not from a round that made none", a.lastCall,
			a.engine.status().getSyncedAt());
		assertTrue(a.engine.isWriter("1"));
	}

	/** RuneLite open, nobody logged in: a look for the other PCs' trades now and then. */
	@Test
	public void nobodyLoggedInIsAPullEveryFewMinutes()
	{
		Pc a = new Pc("a");
		a.run(15 * MINUTE);
		a.calls.clear();
		a.run(60 * MINUTE);
		assertEquals(Collections.singleton("pull"), a.calls.keySet());
		assertTrue(a.calls.toString(), a.count() <= 9);
	}

	/** A sale: its trade, its fill and the flip made of it go up in one request, and nothing is pulled back. */
	@Test
	public void aTradeIsOneRequest()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.calls.clear();
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		assertEquals(Collections.singletonMap("push", 1), a.calls);
		assertEquals(1, site.activeTransactions("u").size());
		assertTrue(a.ledger.facts.isEmpty() && a.ledger.derived.isEmpty());
	}

	/** Recorded offers go up at once, then together every 15 s: not one request each. */
	@Test
	public void aBusyMinuteIsAFewPushes()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.calls.clear();
		for (int i = 0; i < 12; i++)
		{
			a.flip("1");
			a.engine.recorded();
			a.engine.tick();
			clock.addAndGet(TICK);
		}
		a.run(SyncV2Engine.PUSH_GAP_MS);
		assertEquals(12, site.activeTransactions("u").size());
		assertTrue(a.calls.toString(), a.calls.get("push") <= 5);
		assertFalse("our own lines aren't pulled back each time", a.calls.containsKey("pull"));
	}

	/** An account this PC can't sync (another user's, or one being upgraded) doesn't make every tick a round with a call. */
	@Test
	public void anAccountThatCantSyncDoesNotCallEveryTick()
	{
		Pc other = new Pc("other", "9");
		other.run(MINUTE); // the site has it as this user's
		Pc a = new Pc("a", "1", "9");
		a.net = site.transport("someone-else");
		Pc upgrading = new Pc("b", "2");
		upgrading.ledger.canApply.clear();
		for (Pc p : Arrays.asList(a, upgrading))
		{
			p.run(MINUTE);
			p.calls.clear();
			p.run(60 * MINUTE);
			assertTrue(p.calls.toString(), p.count() <= 60);
		}
	}

	/** The site sets the interval; the plugin keeps it within its bounds and well within the lease. */
	@Test
	public void theSiteSetsTheIntervalWithinBounds()
	{
		long day = 24 * 60 * MINUTE;
		// the interval and the lease it asks for (0: its own), the calls of an hour
		long[][] cases = {{60_000, 0, 55, 71}, {1, 0, 235, 245}, {day, 0, 14, 20}, {day, day, 6, 8}};
		for (int i = 0; i < cases.length; i++)
		{
			long[] c = cases[i];
			site.renewMs = c[0];
			site.ttlMs = c[1];
			Pc a = new Pc("a" + i, "s" + i);
			a.run(MINUTE);
			a.calls.clear();
			a.run(60 * MINUTE);
			assertTrue(i + ": " + a.calls, a.count() >= c[2] && a.count() <= c[3]);
			assertTrue("the lease never ran out", a.engine.isWriter("s" + i));
		}
	}

	/** A plugin that starts is in use: its first lease isn't the long one of a quiet PC, which a crash would hold on to. */
	@Test
	public void theFirstLeaseIsNotTheIdleOne()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.engine.logout();
		Pc again = new Pc("a", "1");
		again.ledger.facts.clear(); // nothing to send
		again.engine.tick();
		assertEquals(Collections.singletonList(false), again.idle);
		again.run(15 * MINUTE);
		assertTrue(again.idle.toString(), again.idle.get(again.idle.size() - 1));
	}

	/** A site from before {@code seen}: as before, a pull in every round and a lease every 30 s. */
	@Test
	public void anOlderSiteIsPulledEveryRound()
	{
		site.old = true;
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b", "2");
		run(5 * MINUTE, a, b);
		a.calls.clear();
		run(10 * MINUTE, a, b);
		assertTrue(a.calls.toString(), a.calls.get("pull") >= 18 && a.calls.get("lease") >= 18 && a.calls.get("pull") <= 25);
		b.flip("2");
		b.engine.recorded();
		run(MINUTE, a, b);
		assertEquals(1, site.activeTransactions("u").size());
		assertTrue("the other PC has it", a.ledger.applied.size() >= 4);
	}

	/** The hello came from a server the update hadn't reached yet: the next answer of a new one is enough to change pace. */
	@Test
	public void aSiteUpdatedMeanwhileIsNoticed()
	{
		site.old = true;
		Pc a = new Pc("a", "1");
		a.run(5 * MINUTE);
		site.old = false;
		a.run(MINUTE);
		a.calls.clear();
		a.run(10 * MINUTE);
		assertFalse(a.calls.toString(), a.calls.containsKey("pull") || a.count() > 6);
	}

	// ------------------------------------------------------------------ two PCs

	/** What another PC wrote is seen with the next renewal, without a pull that finds nothing in between. */
	@Test
	public void theOtherPcsTradesComeWithTheNextRenewal()
	{
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b", "2");
		run(2 * MINUTE, a, b);
		b.flip("2");
		b.engine.recorded();
		b.engine.tick();
		int before = a.ledger.applied.size();
		long at = clock.get();
		while (a.ledger.applied.size() == before)
		{
			run(TICK, a);
			assertTrue("within a renewal", clock.get() - at <= FakeSyncServer.RENEW_MS + TICK);
		}
	}

	/** The writer derives without another PC's trade: the site takes its facts, refuses the result, and the round pulls first. */
	@Test
	public void aResultMadeWithoutAnotherPcsTradesWaitsForThem()
	{
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b"); // follows
		run(MINUTE, a, b);
		b.ledger.facts.addAll(new Flip("1").facts);
		b.engine.requestSync();
		b.engine.tick();
		a.calls.clear();
		int before = a.ledger.applied.size();
		a.flip("1");
		a.engine.recorded();
		a.ledger.onPull = () -> assertEquals("the facts went up already", 0, a.ledger.facts.size());
		a.engine.tick();
		assertEquals("refused, pulled, sent again", new TreeMap<>(Map.of("push", 2, "pull", 1)), a.calls);
		assertTrue(a.ledger.applied.size() > before);
		assertEquals(1, site.activeTransactions("u").size());
		assertTrue("still the writer, without asking for the lease again", a.engine.isWriter("1"));
		assertEquals(Collections.singletonList("1 PULL_REQUIRED"), a.ledger.refused);
	}

	/** An offer recorded in the middle of a round that asked the site nothing: its result doesn't go up unchecked either. */
	@Test
	public void aResultMadeInAQuietRoundWaitsToo()
	{
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b"); // follows
		run(MINUTE, a, b);
		b.ledger.facts.addAll(new Flip("1").facts);
		b.engine.requestSync();
		b.engine.tick();
		boolean[] made = {false};
		a.ledger.midRound = () ->
		{
			if (!made[0])
			{
				made[0] = true;
				a.flip("1");
			}
		};
		a.calls.clear();
		while (!made[0])
		{
			a.run(TICK);
		}
		assertEquals("no call but the push", Collections.singletonMap("push", 1), a.calls);
		assertTrue("refused", site.activeTransactions("u").isEmpty());
		a.run(TICK);
		assertEquals("pulled at the next tick, then sent", 1, site.activeTransactions("u").size());
		assertTrue(a.engine.isWriter("1"));
	}

	/** The last push of a PC that stops: the same check. What is refused stays here; the trades are up. */
	@Test
	public void aStopSendsNoUncheckedResult()
	{
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b"); // follows
		run(MINUTE, a, b);
		b.ledger.facts.addAll(new Flip("1").facts);
		b.engine.requestSync();
		b.engine.tick();
		a.flip("1");
		a.engine.logout();
		assertTrue(a.ledger.facts.isEmpty());
		assertTrue(site.activeTransactions("u").isEmpty());
		assertEquals(1, a.ledger.derived.size());
		a.run(TICK); // started again
		assertEquals(1, site.activeTransactions("u").size());
	}

	/** The answer of a push is lost: the site has more than this PC knows of, so it pulls, and sends nothing twice. */
	@Test
	public void aLostAnswerIsPulled()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.loseAnswer = true;
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		assertEquals(SyncV2Status.State.OFFLINE, a.engine.status().getState());
		a.run(MINUTE);
		assertEquals(1, site.activeTransactions("u").size());
		assertTrue("its own lines came back", a.ledger.applied.contains("x"));
		assertTrue(a.ledger.derived.isEmpty());
		assertTrue(a.engine.isWriter("1"));
	}

	/** One PC crashes: the other writes within the lease's length, 3 minutes, 5 when nothing had changed for a while. */
	@Test
	public void aCrashLocksTheOtherPcOutForMinutesAtMost()
	{
		long[] quiet = {3 * MINUTE, 40 * MINUTE};
		long[] longest = {FakeSyncServer.TTL_MS, FakeSyncServer.IDLE_TTL_MS};
		for (int i = 0; i < 2; i++)
		{
			String account = "c" + i;
			Pc a = new Pc("a" + i, account);
			a.run(quiet[i]);
			assertTrue(a.engine.isWriter(account));
			// (a crashed: no tick from now on)
			Pc b = new Pc("b" + i, account);
			long at = clock.get();
			b.flip(account);
			b.engine.recorded();
			b.engine.tick();
			assertTrue("its trades go up at once", b.ledger.facts.isEmpty());
			assertFalse(b.engine.isWriter(account));
			int asked = 0;
			while (!b.engine.isWriter(account))
			{
				b.run(TICK);
				assertTrue("locked out for " + (clock.get() - at) / 1000 + " s", clock.get() - at <= longest[i] + 2 * TICK);
			}
			assertTrue("the result made meanwhile is up", b.ledger.derived.isEmpty());
			assertTrue("without asking all the time: " + b.calls, b.calls.get("lease") <= 8);

			// the crashed PC comes back while the other writes: it follows
			Pc back = new Pc("a" + i, account);
			back.run(MINUTE);
			assertFalse(back.engine.isWriter(account));
			assertTrue(b.engine.isWriter(account));
		}
	}

	/** The lease holder's network is gone for longer than its lease: whoever took over writes, and what it sends is refused. */
	@Test
	public void aWriterThatLostItsLeaseIsToldSo()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		clock.addAndGet(FakeSyncServer.TTL_MS); // asleep
		Pc b = new Pc("b", "1");
		b.engine.tick();
		b.engine.tick();
		assertTrue(b.engine.isWriter("1"));
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		assertFalse(a.engine.isWriter("1"));
		assertTrue("the facts are up", a.ledger.facts.isEmpty());
		assertTrue("not its result", site.activeTransactions("u").isEmpty());
	}

	// ------------------------------------------------------------------ waiting for the site

	/** Local mode counts from the first call that failed: one that fails after minutes without a call isn't an outage of minutes. */
	@Test
	public void oneFailedCallIsNotLocalMode()
	{
		Pc a = new Pc("a", "1");
		a.run(30 * MINUTE); // idle: calls are 4 minutes apart
		long first = 0;
		a.offline = true;
		while (!a.engine.isLocal())
		{
			a.run(TICK);
			if (first == 0 && a.engine.status().getState() == SyncV2Status.State.OFFLINE)
			{
				first = clock.get();
				assertFalse(a.engine.isLocal());
			}
			assertTrue(clock.get() < 1_767_225_600_000L + 60 * MINUTE);
		}
		assertTrue("a lease's length after the first failure", clock.get() - first >= FakeSyncServer.TTL_MS - 2 * TICK);
		a.offline = false;
		a.run(10 * MINUTE);
		assertFalse(a.engine.isLocal());
		assertTrue(a.engine.isWriter("1"));
	}

	/** A login waits for the other PCs' trades: the answer comes from a call made after it asked. */
	@Test
	public void aLoginGetsWhatIsOnTheSiteNow()
	{
		Pc a = new Pc("a", "1");
		Pc b = new Pc("b", "2");
		run(2 * MINUTE, a, b);
		b.flip("2");
		b.engine.recorded();
		b.engine.tick();
		int before = a.ledger.applied.size();
		CompletableFuture<Void> f = a.engine.nextPull();
		a.engine.tick();
		assertTrue(f.isDone());
		assertTrue("the trades of a moment ago", a.ledger.applied.size() >= before + 5);
		f = a.engine.nextPull();
		a.calls.clear();
		a.engine.tick();
		assertTrue(f.isDone());
		assertEquals("asked again, not answered from memory", 1, a.count());
	}

	/** Pull before match, at the slow pace: the round that takes a lease over pulls up to it, derives and pushes at once. */
	@Test
	public void aTakeoverPullsAndWritesInTheSameRound()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		a.engine.logout();
		Pc b = new Pc("b", "1");
		b.flip("1");
		b.engine.tick();
		assertTrue(b.engine.isWriter("1"));
		assertEquals(2, site.activeTransactions("u").size());
		assertTrue(b.ledger.applied.contains("x"));
	}

	/** Another game's rev on top (one rev sequence a user): the pull ends at the user's latest rev, so the writer isn't stuck. */
	@Test
	public void aLeaseTakenAtARevOfAnotherGame()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.engine.logout();
		site.bumpRev("u");
		Pc b = new Pc("b", "1");
		b.engine.tick();
		b.engine.tick();
		assertTrue(b.engine.isWriter("1"));
		b.calls.clear();
		b.run(2 * MINUTE);
		assertFalse("nothing to pull again and again: " + b.calls, b.calls.containsKey("pull"));
	}

	/** The site's database went back to a backup: seen at the next call, not at the plugin's next start. */
	@Test
	public void aSiteThatLostDataIsNoticedAtTheNextCall()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		site.forget("u");
		a.run(3 * MINUTE);
		assertEquals("everything queued again", 1, a.ledger.resends);
	}

	/** It lost a part, and the first call since is a push, which takes its rev past what this PC saw. */
	@Test
	public void aSiteThatLostAPartIsNoticedByAPush()
	{
		Pc a = new Pc("a", "1");
		a.run(MINUTE);
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		clock.addAndGet(SyncV2Engine.PUSH_GAP_MS);
		site.forget("u");
		for (int i = 0; i < 4; i++)
		{
			site.bumpRev("u"); // it was at 6
		}
		a.flip("1");
		a.engine.recorded();
		a.engine.tick();
		assertEquals(0, a.ledger.resends);
		a.run(10 * MINUTE);
		assertEquals("everything queued again, once", 1, a.ledger.resends);
	}

	// ------------------------------------------------------------------ a restart of the site

	/** 600 PCs, the site gone for a minute, then back: they don't come back in the same second. */
	@Test
	public void aRestartOfTheSiteIsSpread() throws Exception
	{
		int n = 600;
		long start = clock.get();
		boolean[] down = {false};
		TreeMap<Long, Integer> perSecond = new TreeMap<>();
		List<SyncV2Engine> engines = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			String account = "r" + i;
			SyncTransport inner = site.transport("user" + i);
			SyncTransport t = new Calls(inner, name ->
			{
				perSecond.merge((clock.get() - start) / 1000, 1, Integer::sum);
				if (down[0])
				{
					throw new IOException("502 (test)");
				}
			});
			Ledger ledger = new Ledger(account);
			Host host = new Host("pc" + i, account);
			engines.add(new SyncV2Engine(t, ledger, host, clock::get, new Random(i)));
		}
		long back = 0;
		for (long t = 0; t < 40 * MINUTE; t += 1000)
		{
			down[0] = t >= 20 * MINUTE && t < 21 * MINUTE;
			if (t == 21 * MINUTE)
			{
				back = (clock.get() - start) / 1000;
			}
			for (int i = 0; i < n; i++)
			{
				if ((t / 1000 + i) % 5 == 0) // each ticks every 5 s
				{
					engines.get(i).tick();
				}
			}
			clock.addAndGet(1000);
		}
		int calm = perSecond.subMap(15 * 60L, 20 * 60L).values().stream().mapToInt(i -> i).max().orElse(0);
		int peak = perSecond.tailMap(back).values().stream().mapToInt(i -> i).max().orElse(0);
		System.out.println("[restart] " + n + " PCs: at most " + calm + " calls a second before, " + peak + " after a minute of outage");
		assertTrue("peak " + peak, peak <= n / 20);
		for (int i = 0; i < n; i++)
		{
			assertTrue("PC " + i + " is back", engines.get(i).isWriter("r" + i));
		}
	}

	// ------------------------------------------------------------------ PCs

	private void run(long ms, Pc... pcs)
	{
		for (long t = 0; t < ms; t += TICK)
		{
			for (Pc p : pcs)
			{
				p.engine.tick();
			}
			clock.addAndGet(TICK);
		}
	}

	interface OnCall
	{
		void call(String route) throws IOException;
	}

	/** Tells of every call by route. */
	private static final class Calls implements SyncTransport
	{
		private final SyncTransport inner;
		private final OnCall on;

		Calls(SyncTransport inner, OnCall on)
		{
			this.inner = inner;
			this.on = on;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			on.call("hello");
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
			throws IOException, SyncException
		{
			on.call(release ? "release" : "lease");
			return inner.lease(game, accountId, deviceId, release, playing, idle);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			on.call("push");
			SyncWire.PushResponse r = inner.push(game, deviceId, since, seen, records);
			on.call("");
			return r;
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			on.call("pull");
			return inner.pull(game, since, limit);
		}
	}

	private final class Pc
	{
		final Ledger ledger;
		final SyncV2Engine engine;
		final Map<String, Integer> calls = new TreeMap<>();
		SyncTransport net = site.transport("u");
		boolean offline;
		long lastCall;
		/** What each lease call said about it. */
		final List<Boolean> idle = new ArrayList<>();
		/** The next push is applied, its answer lost. */
		boolean loseAnswer;

		Pc(String device, String... accounts)
		{
			ledger = new Ledger(accounts);
			SyncTransport late = new SyncTransport()
			{
				@Override
				public SyncWire.Hello hello(Long since) throws IOException, SyncException
				{
					return net.hello(since);
				}

				@Override
				public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
					throws IOException, SyncException
				{
					Pc.this.idle.add(idle);
					return net.lease(game, accountId, deviceId, release, playing, idle);
				}

				@Override
				public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
					throws IOException, SyncException
				{
					return net.push(game, deviceId, since, seen, records);
				}

				@Override
				public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
				{
					return net.pull(game, since, limit);
				}
			};
			engine = new SyncV2Engine(new Calls(late, route ->
			{
				if (route.isEmpty())
				{
					if (loseAnswer)
					{
						loseAnswer = false;
						throw new IOException("answer lost (test)");
					}
					return;
				}
				calls.merge(route, 1, Integer::sum);
				lastCall = clock.get();
				if (offline)
				{
					throw new IOException("network down (test)");
				}
			}), ledger, new Host(device, accounts), clock::get, new Random(++seeds));
		}

		void run(long ms)
		{
			SyncPaceTest.this.run(ms, this);
		}

		int count()
		{
			return calls.values().stream().mapToInt(i -> i).sum();
		}

		/** A buy and its sale, recorded here, and the flip this PC makes of them. */
		void flip(String account)
		{
			Flip f = new Flip(account);
			ledger.facts.addAll(f.facts);
			ledger.derived.add(f.result);
		}
	}

	private final class Flip
	{
		final List<SyncLedger.Outgoing> facts = new ArrayList<>();
		final SyncLedger.Outgoing result;

		Flip(String account)
		{
			int n = ++flips;
			long at = clock.get();
			FillRecord[] fills = new FillRecord[2];
			for (int i = 0; i < 2; i++)
			{
				String id = "t" + n + (i == 0 ? "b" : "s");
				long price = i == 0 ? 1000 : 1200;
				TradeRecord t = TradeRecord.builder().id(id).account(account).itemId(4151).buy(i == 0).totalQty(1).filledQty(1)
					.spent(price).state(TradeState.COMPLETE).createdAt(at).updatedAt(at).build();
				fills[i] = FillRecord.builder().tradeId(id).seq(0).account(account).itemId(4151).buy(i == 0).qty(1).spent(price)
					.atMin(at + i).atMax(at + i).quality(Quality.LIVE).build();
				facts.add(new SyncLedger.Outgoing(account, t, 10L * n + i));
				facts.add(new SyncLedger.Outgoing(account, fills[i], 10L * n + 2 + i));
			}
			TransactionRecord x = TransactionRecord.builder().id("x" + n).account(account).type(TxKind.FLIP).method(Method.V2)
				.inputs(Collections.singletonList(new Leg(fills[0].ref(), 0, 1)))
				.outputs(Collections.singletonList(new Leg(fills[1].ref(), 0, 1)))
				.cost(1000L).proceeds(1200L).tax(fills[1].tax()).profit(200 - fills[1].tax()).openedAt(at)
				.closedAt(fills[1].orderTime()).build();
			result = new SyncLedger.Outgoing(account, x, 10L * n + 4);
		}
	}

	private static final class Host implements SyncV2Host
	{
		private final String device;
		private final Set<String> accounts;
		private long cursor;
		private Map<String, Long> held = new TreeMap<>();

		Host(String device, String... accounts)
		{
			this.device = device;
			this.accounts = new TreeSet<>(Arrays.asList(accounts));
		}

		@Override
		public String game()
		{
			return "osrs";
		}

		@Override
		public Set<String> accounts()
		{
			return accounts;
		}

		@Override
		public String deviceId()
		{
			return device;
		}

		@Override
		public boolean enabled()
		{
			return true;
		}

		@Override
		public long loadCursor(String game)
		{
			return cursor;
		}

		@Override
		public void saveCursor(String game, long value)
		{
			cursor = value;
		}

		@Override
		public Map<String, Long> loadHeld(String game)
		{
			return held;
		}

		@Override
		public void saveHeld(String game, Map<String, Long> value)
		{
			held = new TreeMap<>(value);
		}
	}

	/** An outbox of facts and one of derived lines, as LedgerSync keeps them. */
	private static final class Ledger implements SyncLedger
	{
		final List<Outgoing> facts = new ArrayList<>();
		final List<Outgoing> derived = new ArrayList<>();
		private final Set<Long> flying = new HashSet<>();
		/** The kinds of what was pulled. */
		final List<String> applied = new ArrayList<>();
		final List<String> refused = new ArrayList<>();
		final Set<String> canApply;
		Runnable onPull = () -> { };
		/** Between a round's two pushes. */
		Runnable midRound = () -> { };
		int resends;

		@Override
		public void round(Set<String> leftOut)
		{
		}

		@Override
		public void leaveOut(Set<String> leftOut)
		{
		}

		@Override
		public Set<String> sending()
		{
			return Collections.emptySet();
		}

		@Override
		public java.util.Map<String, SyncV2Status.Shared> shares()
		{
			return Collections.emptyMap();
		}

		@Override
		public int linkedWaiting()
		{
			return 0;
		}

		@Override
		public boolean laneFull()
		{
			return false;
		}

		@Override
		public void leased(String account)
		{
		}

		@Override
		public void sentBehind(List<Outgoing> sent)
		{
		}

		@Override
		public boolean waitsForOthers()
		{
			return false;
		}

		@Override
		public void behind(boolean others)
		{
		}

		Ledger(String... accounts)
		{
			canApply = new TreeSet<>(Arrays.asList(accounts));
			long token = 1;
			for (String a : accounts)
			{
				facts.add(new Outgoing(a, AccountRecord.builder().id(a).names(Collections.emptyList()).build(), -token++));
			}
		}

		@Override
		public List<Outgoing> pending(int max, Set<String> derivedOf)
		{
			List<Outgoing> out = new ArrayList<>();
			for (Outgoing o : derivedOf == null ? facts : derived)
			{
				if (out.size() < max && (derivedOf == null || derivedOf.contains(o.getAccount())) && !flying.contains(o.getToken()))
				{
					out.add(o);
				}
			}
			out.forEach(o -> flying.add(o.getToken()));
			return out;
		}

		@Override
		public void acknowledged(List<Outgoing> sent, List<SyncResult> results)
		{
			unsent(sent);
			for (int i = 0; i < sent.size(); i++)
			{
				if (results.get(i).isAccepted())
				{
					facts.remove(sent.get(i));
					derived.remove(sent.get(i));
				}
				else
				{
					refused.add(sent.get(i).getAccount() + " " + results.get(i).code());
					if (!results.get(i).isLeaseProblem())
					{
						facts.remove(sent.get(i)); // LedgerSync tries again much later
					}
				}
			}
		}

		@Override
		public void unsent(List<Outgoing> sent)
		{
			sent.forEach(o -> flying.remove(o.getToken()));
		}

		@Override
		public Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only)
		{
			onPull.run();
			for (SyncWire.Remote r : records)
			{
				LedgerRecord rec = r.getRecord();
				applied.add(rec.kind());
				String id = SyncWire.idOf(rec);
				derived.removeIf(o -> SyncWire.idOf(o.getRecord()).equals(id));
			}
			return Collections.emptySet();
		}

		@Override
		public void pulling(boolean on)
		{
		}

		@Override
		public void pullDone()
		{
		}

		@Override
		public boolean playedHere(String account)
		{
			return true;
		}

		@Override
		public boolean canApply(String account)
		{
			return canApply.contains(account);
		}

		@Override
		public void setWriter(String account, boolean writer)
		{
		}

		@Override
		public void setWriterAll(boolean writer)
		{
		}

		@Override
		public Set<String> needsWriter()
		{
			midRound.run();
			return Collections.emptySet();
		}

		@Override
		public void dropDerived(String account)
		{
		}

		@Override
		public void resend(String account)
		{
		}

		@Override
		public boolean pulledAll()
		{
			return false;
		}

		@Override
		public Set<String> takeRepairs()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> foreignAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> removedAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public void removedThere(String account)
		{
		}

		@Override
		public Set<String> vanishedAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public void notRegistered(String account)
		{
		}

		@Override
		public int refusedForGood()
		{
			return 0;
		}

		@Override
		public Set<String> unreconciled()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> newFolders(Set<String> stillHeld)
		{
			return Collections.emptySet();
		}

		@Override
		public void pullsAgain(Set<String> accounts, boolean byCursor)
		{
		}

		@Override
		public void pullsEverything(boolean on)
		{
		}

		@Override
		public void pulledAgain(Set<String> accounts)
		{
		}

		@Override
		public void tradeMoves(boolean can)
		{
		}

		@Override
		public void siteSchema(int schema)
		{
		}

		@Override
		public boolean schemaInDoubt()
		{
			return false;
		}

		@Override
		public Set<String> repairsStopped()
		{
			return Collections.emptySet();
		}

		@Override
		public long orphanVoids()
		{
			return 0;
		}

		@Override
		public boolean follows()
		{
			return true;
		}

		@Override
		public void startFollowing()
		{
		}

		@Override
		public void sendAgain(String account)
		{
		}

		@Override
		public Set<String> toSendAgain()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> unconfirmed()
		{
			return Collections.emptySet();
		}

		@Override
		public void confirmed(String account)
		{
		}

		@Override
		public void resendAll()
		{
			resends++;
		}
	}
}
