package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.FactLog;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.io.IOException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;
import static org.junit.Assert.assertFalse;

public class FillCoalescerTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static final long MIN = 60_000L;

	private final AtomicLong clock = new AtomicLong(T0);

	private static TradeRecord snap(String id, int slot, long filled, long spent, TradeState state, long at)
	{
		return TradeRecord.builder().id(id).itemId(500).buy(true).slot(slot).offerPrice(100L).totalQty(10)
			.filledQty(filled).spent(spent).state(state).createdAt(T0).updatedAt(at).source("plugin").build();
	}

	private AccountStore open(Filepath root) throws Exception
	{
		AccountStore s = AccountStore.open(root, ACC, options(clock));
		assertTrue(s.tryAcquireLease());
		return s;
	}

	private static List<LedgerRecord> journal(AccountStore s) throws Exception
	{
		List<LedgerRecord> out = new ArrayList<>();
		s.loadAll(e -> out.add(e.getRecord()));
		return out;
	}

	private static List<FillRecord> fills(AccountStore s) throws Exception
	{
		List<FillRecord> out = new ArrayList<>();
		for (LedgerRecord r : journal(s))
		{
			if (r instanceof FillRecord)
			{
				out.add((FillRecord) r);
			}
		}
		return out;
	}

	private static Map<String, TradeRecord> trades(AccountStore s) throws Exception
	{
		Map<String, TradeRecord> m = new HashMap<>();
		for (LedgerRecord r : journal(s))
		{
			if (r instanceof TradeRecord)
			{
				m.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
		}
		return m;
	}

	/** Fills tile every trade: Σq = f, Σsp = sp, seqs 0..n-1. */
	private static void assertTiles(AccountStore s) throws Exception
	{
		Map<String, long[]> sums = new HashMap<>();
		for (FillRecord f : fills(s))
		{
			long[] sum = sums.computeIfAbsent(f.getTradeId(), k -> new long[3]);
			assertEquals("seq order", sum[2], f.getSeq());
			sum[0] += f.getQty();
			sum[1] += f.getSpent();
			sum[2]++;
			assertTrue(f.getAtMin() <= f.getAtMax());
		}
		for (TradeRecord t : trades(s).values())
		{
			long[] sum = sums.getOrDefault(t.getId(), new long[3]);
			assertEquals(t.getFilledQty(), sum[0]);
			assertEquals(t.getSpent(), sum[1]);
		}
	}

	@Test
	public void partialFillsCoalesceIntoOneRecordOnCompletion() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.observe(snap("a", 1, 0, 0, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE).isEmpty());
			assertTrue(c.observe(snap("a", 1, 2, 200, TradeState.ACTIVE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE)
				.isEmpty());
			assertTrue(c.observe(snap("a", 1, 7, 699, TradeState.ACTIVE, T0 + 2 * MIN), T0 + 2 * MIN, T0 + 2 * MIN,
				Quality.LIVE).isEmpty());
			List<LedgerRecord> out = c.observe(snap("a", 1, 10, 998, TradeState.COMPLETE, T0 + 3 * MIN), T0 + 3 * MIN,
				T0 + 3 * MIN, Quality.LIVE);
			assertEquals(2, out.size());
			assertTrue(out.get(0) instanceof TradeRecord);
			FillRecord f = (FillRecord) out.get(1);
			assertEquals(10, f.getQty());
			assertEquals(998, f.getSpent());
			assertEquals(T0 + MIN, f.getAtMin());
			assertEquals(T0 + 3 * MIN, f.getAtMax());
			assertEquals(Quality.LIVE, f.getQuality());
			assertEquals("one trade line, one fill", 2, journal(s).size());
			assertTrue(c.activeTrades().isEmpty());
			assertTiles(s);
		}
	}

	private static final long SEC = 1000L;

	/** Fills one unit of "a" every {@code every} ms until {@code until}, with the tick of a running client, and counts the fill lines. */
	private int fillsOver(AccountStore s, FillCoalescer c, long from, long until, long every, int units) throws Exception
	{
		int before = fills(s).size();
		for (long t = from; t <= until; t += SEC)
		{
			clock.set(t);
			if ((t - from) % every == 0)
			{
				units++;
				c.observe(snap("a", 1, units, units * 100, TradeState.ACTIVE, t).toBuilder().totalQty(100_000).build(), t, t, Quality.LIVE);
			}
			c.flushDue(t);
		}
		return fills(s).size() - before;
	}

	@Test
	public void aFillIsRecordedWithinSeconds() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("a", 1, 4, 400, TradeState.ACTIVE, T0 + 6 * SEC), T0 + 6 * SEC, T0 + 6 * SEC, Quality.LIVE);
			assertTrue("it waits for the ones that follow", c.flushDue(T0 + 9 * SEC).isEmpty());
			List<LedgerRecord> out = c.flushDue(T0 + 10 * SEC);
			assertEquals(2, out.size());
			assertEquals(4, ((FillRecord) out.get(1)).getQty());
			assertTrue("nothing new", c.flushDue(T0 + 180 * MIN).isEmpty());
			// after a quiet while the next one doesn't wait either
			long later = T0 + 200 * MIN;
			c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, later), later, later, Quality.LIVE);
			assertTrue(c.flushDue(later + 9 * SEC).isEmpty());
			assertEquals(2, c.flushDue(later + 10 * SEC).size());
			c.observe(snap("a", 1, 10, 1000, TradeState.COMPLETE, T0 + 210 * MIN), T0 + 210 * MIN, T0 + 210 * MIN, Quality.LIVE);
			assertEquals(3, fills(s).size());
			assertEquals(5, fills(s).get(2).getQty());
			assertTiles(s);
		}
	}

	/** An order that fills all the time: 10 s, 1, 5 and 20 minutes after each other, then once an hour. */
	@Test
	public void theLinesOfALongOrderKeepTheirDistance() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			fillsOver(s, c, T0, T0 + 9 * 60 * MIN, 5 * SEC, 0);
			List<Long> at = new ArrayList<>();
			for (FillRecord f : fills(s))
			{
				at.add((f.getAtMax() - T0) / SEC);
			}
			assertEquals(Arrays.asList(10L, 70L, 370L, 1570L), at.subList(0, 4));
			assertEquals("four more than one an hour", 4 + 8, at.size());
			for (int i = 4; i < at.size(); i++)
			{
				assertEquals(3600, at.get(i) - at.get(i - 1));
			}
			assertTiles(s);
		}
		// seen again after a restart it doesn't start over
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			long now = T0 + 9 * 60 * MIN + 30 * SEC;
			clock.set(now);
			int recovered = c.recover().size() / 2;
			int units = (int) c.activeTrades().get(0).getFilledQty();
			assertTrue(fillsOver(s, c, now, now + 59 * MIN, 5 * SEC, units) <= 1 - recovered);
			assertTiles(s);
		}
	}

	/** The PC's clock was a day ahead when the first ones were recorded: the next one doesn't wait for that day. */
	@Test
	public void aClockSetBackHoldsNothingBack() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			long ahead = T0 + 24 * 60 * MIN;
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, ahead), ahead, ahead, Quality.LIVE);
			assertEquals(2, c.flushDue(ahead + 10 * SEC).size());
			c.observe(snap("a", 1, 4, 400, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			assertTrue(c.flushDue(T0 + 59 * SEC).isEmpty());
			assertEquals(2, c.flushDue(T0 + MIN).size());
			assertTiles(s);
		}
	}

	/** Who flips one item at one price has hundreds of equal orders in a slot: looking for the one an offer goes on with reads them once. */
	@Test
	public void manyEqualOrdersAreReadOnce() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FactLog real = FactLog.of(s);
			AtomicInteger reads = new AtomicInteger();
			FillCoalescer c = new FillCoalescer((FactLog) Proxy.newProxyInstance(FactLog.class.getClassLoader(), new Class<?>[]{FactLog.class}, (p, m, args) ->
			{
				reads.addAndGet(m.getName().equals("loadItem") ? 1 : 0);
				return m.invoke(real, args);
			}));
			List<TradeRecord> slots = new ArrayList<>();
			for (int i = 0; i < 500; i++)
			{
				slots.add(snap("e" + i, 1, 10, 1000, TradeState.COMPLETE, T0 + i * MIN));
			}
			long login = T0 + 500 * MIN;
			slots.add(snap("open", 1, 4, 400, TradeState.CANCELLED, login).toBuilder().extra("{\"" + FillCoalescer.UNOBSERVED + "\":1}").build());
			s.append(slots);
			OfferSeen seen = new OfferSeen(snap("new", 1, 6, 600, TradeState.ACTIVE, login + 5 * SEC), login, login + 5 * SEC, Quality.LIVE,
				OfferSeen.Start.RUNNING);
			assertEquals("open", c.endedByLogin(seen, slots).getId());
			assertTrue("the orders, when this one's first units came, and when the others' did: " + reads.get(), reads.get() <= 3);
		}
	}

	/** An order was taken for over with nothing filled, and went on under an id made from its own: its end shown again is that one's (seed 600070). */
	@Test
	public void theEndOfAnOrderThatWasTakenForOverIsRecordedOnce() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			TradeRecord over = snap("p1-1", 1, 0, 0, TradeState.CANCELLED, T0 + MIN).toBuilder().extra("{\"" + FillCoalescer.UNOBSERVED + "\":1}").build();
			TradeRecord done = snap("p1-1.x", 1, 10, 1000, TradeState.COMPLETE, T0 + 9 * MIN).toBuilder().createdAt(T0 + 5 * MIN).build();
			s.append(Arrays.asList(over, done, FillRecord.builder().tradeId("p1-1.x").seq(0).account(ACC).itemId(500).buy(true).qty(10).spent(1000)
				.atMin(T0 + 5 * MIN).atMax(T0 + 9 * MIN).quality(Quality.LIVE).build()));
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.observe(snap("p1-1", 1, 10, 1000, TradeState.COMPLETE, T0 + 20 * MIN), T0 + 9 * MIN, T0 + 20 * MIN, Quality.OFFLINE).isEmpty());
			assertTrue(c.hasRecorded(over));
		}
	}

	/** A full disk: the fills stay, are tried again once a minute, and that they wait is known until they are written. */
	@Test
	public void aRecordThatFailsIsTriedAgainAfterAMinute() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FactLog real = FactLog.of(s);
			AtomicInteger tries = new AtomicInteger();
			boolean[] full = {true};
			FillCoalescer c = new FillCoalescer((FactLog) Proxy.newProxyInstance(FactLog.class.getClassLoader(), new Class<?>[]{FactLog.class}, (p, m, args) ->
			{
				if (m.getName().equals("append") && tries.incrementAndGet() > 0 && full[0])
				{
					throw new IOException("disk full");
				}
				return m.invoke(real, args);
			}));
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			assertFalse(c.failing());
			for (long t = T0; t < T0 + 2 * MIN; t += SEC)
			{
				try
				{
					c.flushDue(t);
				}
				catch (IOException e)
				{
					assertEquals("disk full", e.getMessage());
				}
			}
			assertEquals("at 10 and 70 s", 2, tries.get());
			assertTrue(c.failing());
			full[0] = false;
			assertEquals(2, c.flushDue(T0 + 130 * SEC).size());
			assertFalse(c.failing());
			assertTiles(s);
		}
	}

	/** Fills in one go, however many: one trade line and one fill line, as before. */
	@Test
	public void anOrderThatFillsAtOnceIsOneLine() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			for (int i = 1; i <= 10; i++)
			{
				long t = T0 + (i - 1) * SEC;
				c.observe(snap("a", 1, i, i * 100, i == 10 ? TradeState.COMPLETE : TradeState.ACTIVE, t), t, t, Quality.LIVE);
				c.flushDue(t);
			}
			assertEquals(2, journal(s).size());
		}
	}

	/** Units of a running buy are offered: its line is written once for the order, then its fills go on as before. */
	@Test
	public void aSellOrderHasTheBuysOfItsItemRecordedOnce() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			TradeRecord sell = snap("s", 2, 0, 0, TradeState.ACTIVE, T0 + 2 * SEC).toBuilder().buy(false).build();
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.setPartsOf(item -> item == 502 ? Arrays.asList(500, 503) : Collections.<Integer>emptyList());
			c.sellSeen(sell.toBuilder().id("other").itemId(501).build());
			assertTrue("another item", fills(s).isEmpty());
			c.sellSeen(sell);
			assertEquals(3, fills(s).get(0).getQty());
			c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, T0 + 3 * SEC), T0 + 3 * SEC, T0 + 3 * SEC, Quality.LIVE);
			c.sellSeen(sell.toBuilder().filledQty(1).spent(120).build());
			assertEquals("once per order", 1, fills(s).size());
			c.sellSeen(sell.toBuilder().id("s2").build());
			assertEquals(2, fills(s).size());
			c.observe(snap("a", 1, 6, 600, TradeState.ACTIVE, T0 + 5 * SEC), T0 + 5 * SEC, T0 + 5 * SEC, Quality.LIVE);
			c.sellSeen(sell.toBuilder().id("set").itemId(502).build());
			assertEquals("one made from it", 3, fills(s).size());
			assertTiles(s);
		}
	}

	@Test
	public void logoutFlushesEverythingOnce() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("b", 2, 0, 0, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			assertEquals(3, c.flushAll().size()); // a: trade + fill, b: trade
			assertTrue(c.flushAll().isEmpty());
			assertEquals(2, c.activeTrades().size());
			assertTiles(s);
		}
	}

	@Test
	public void whatALoginFoundIsARecordOfItsOwn() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 3, 300, TradeState.ACTIVE, T0), T0 - 100 * MIN, T0, Quality.OFFLINE);
			List<LedgerRecord> out = c.observe(snap("a", 1, 4, 400, TradeState.COMPLETE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals("each with its trade line", 4, out.size());
			assertEquals("another PC can tell by it that it is the same order", 3, fills(s).get(0).getQty());
			assertEquals(Quality.LIVE, fills(s).get(1).getQuality());
			assertTiles(s);
			FillRecord f = fills(s).get(0);
			assertEquals(Quality.OFFLINE, f.getQuality());
			// the offline range starts no earlier than the order itself (created at T0; review M9)
			assertEquals(T0, f.getAtMin());
		}
	}

	@Test
	public void crashWithBufferedFillsRecoversThemFromSlotsJson() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 0, 0, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
			c.observe(snap("a", 1, 4, 400, TradeState.ACTIVE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			c.observe(snap("a", 1, 6, 590, TradeState.ACTIVE, T0 + 2 * MIN), T0 + 2 * MIN, T0 + 2 * MIN, Quality.LIVE);
			// crash: no flush
		}
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			List<LedgerRecord> out = c.recover();
			assertEquals(2, out.size());
			FillRecord f = (FillRecord) out.get(1);
			assertEquals(6, f.getQty());
			assertEquals(590, f.getSpent());
			assertEquals(T0 + MIN, f.getAtMin());
			assertEquals(T0 + 2 * MIN, f.getAtMax());
			assertEquals(1, s.health().get(StorageHealth.Event.FILLS_RECOVERED));
			assertEquals(1, c.activeTrades().size());
			assertTiles(s);
		}
	}

	@Test
	public void crashBetweenAppendAndSlotsJsonNeverDoubleCounts() throws Exception
	{
		Filepath root = tempRoot("fc");
		byte[] staleSlots;
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 4, 400, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			staleSlots = s.readFile(FillCoalescer.FILE);
			c.flushAll();
		}
		try (AccountStore s = open(root))
		{
			s.writeFile(FillCoalescer.FILE, staleSlots); // as if the process died right after the append
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.recover().isEmpty());
			assertEquals(1, fills(s).size());
			assertEquals(0, s.health().get(StorageHealth.Event.FILLS_RECOVERED));
			c.observe(snap("a", 1, 10, 1000, TradeState.COMPLETE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals(6, fills(s).get(1).getQty());
			assertTiles(s);
		}
	}

	/** Appends to the journal; the {@code dies}-th append gets only its first {@code lines} there, and the client is gone. */
	private static FactLog killedAt(AccountStore s, int dies, int lines)
	{
		FactLog real = FactLog.of(s);
		AtomicInteger appends = new AtomicInteger();
		return (FactLog) Proxy.newProxyInstance(FactLog.class.getClassLoader(), new Class<?>[]{FactLog.class}, (p, m, a) ->
		{
			if (m.getName().equals("append") && appends.incrementAndGet() == dies)
			{
				List<?> all = (List<?>) a[0];
				assertEquals("a trade's line and a fill's", 2, all.size());
				for (Object r : all.subList(0, lines))
				{
					real.append(Collections.singletonList((LedgerRecord) r));
				}
				appends.set(Integer.MAX_VALUE / 2);
			}
			if (appends.get() > dies)
			{
				throw new Error("killed"); // (and nothing more comes of what is still called)
			}
			try
			{
				return m.invoke(real, a);
			}
			catch (java.lang.reflect.InvocationTargetException e)
			{
				throw e.getCause();
			}
		});
	}

	/**
	 * A trade's line and its fill's are written one after the other when the fill needs a recalculation. Killed at each point of that, for
	 * an order's first fill, a later one and its end: each unit is there once at the next start, from slots.json, or by the offers that
	 * waited in a file, or by what the login shows.
	 */
	@Test
	public void killedBetweenATradesLineAndItsFill() throws Exception
	{
		TradeRecord first = snap("a", 1, 2, 200, TradeState.ACTIVE, T0 + MIN), more = snap("a", 1, 6, 590, TradeState.ACTIVE, T0 + 2 * MIN),
			end = snap("a", 1, 10, 990, TradeState.COMPLETE, T0 + 3 * MIN);
		for (int dies = 1; dies <= 3; dies++)
		{
			for (int lines = 0; lines <= 2; lines++)
			{
				for (String next : new String[]{"slots.json", "slots.json is older", "the offers waited", "the last offer waited", "the login shows it"})
				{
					String when = "append " + dies + " after " + lines + " lines, " + next;
					Filepath root = tempRoot("fc");
					TradeRecord[] offers = {first, more, end};
					byte[] before = null;
					try (AccountStore s = open(root))
					{
						FillCoalescer c = new FillCoalescer(killedAt(s, dies, lines));
						for (int i = 0; i < dies; i++)
						{
							before = s.readFile(FillCoalescer.FILE);
							TradeRecord t = offers[i];
							try
							{
								c.observe(t, t.getUpdatedAt(), t.getUpdatedAt(), Quality.LIVE);
								c.flushDue(t.getUpdatedAt() + 30 * MIN);
								assertTrue(when, i < dies - 1);
							}
							catch (IOException | Error e)
							{
								assertTrue(when, i == dies - 1 && (e.getMessage().equals("killed") || e.getCause().getMessage().equals("killed")));
							}
						}
						if (next.endsWith("older") && before != null)
						{
							s.writeFile(FillCoalescer.FILE, before);
						}
						else if (!next.startsWith("slots"))
						{
							s.writeFile(FillCoalescer.FILE, "{\"v\":1,\"trades\":[]}".getBytes(StandardCharsets.UTF_8));
						}
					}
					TradeRecord last = offers[dies - 1];
					try (AccountStore s = open(root))
					{
						FillCoalescer c = new FillCoalescer(s);
						c.recover();
						for (int i = next.contains("offers") ? 0 : dies - 1; i < dies && !next.equals("slots.json"); i++)
						{
							boolean login = next.endsWith("shows it");
							long at = login ? T0 + 60 * MIN : offers[i].getUpdatedAt();
							c.observe(login ? offers[i].toBuilder().updatedAt(at).build() : offers[i], login ? offers[i].getUpdatedAt() : at, at,
								login ? Quality.OFFLINE : Quality.LIVE, !login);
						}
						c.flushAll();
						assertTiles(s);
						assertEquals(when, Collections.singleton("a"), trades(s).keySet());
						assertEquals(when, last.getFilledQty(), fills(s).stream().mapToLong(FillRecord::getQty).sum());
						assertEquals(when, last.getState(), trades(s).get("a").getState());
						if (lines > 0)
						{
							FillRecord f = fills(s).get(fills(s).size() - 1);
							// (an order that is still open goes on from the login)
							assertTrue(when + ": when it was seen, " + f, f.getAtMin() <= last.getUpdatedAt() && (f.getAtMax() == last.getUpdatedAt()
								|| next.endsWith("shows it") && dies < 3));
							assertTrue(when + ": after the fill before it", dies == 1 || f.getAtMin() >= offers[dies - 2].getUpdatedAt());
						}
						int had = fills(s).size();
						c.observe(last, last.getUpdatedAt(), last.getUpdatedAt(), Quality.LIVE, true);
						c.flushAll();
						assertEquals(when + ": and once", had, fills(s).size());
					}
				}
			}
		}
	}

	/**
	 * An order lacks units, and the client that syncs brings them between two reads of the one that looks: they aren't recorded twice. Or its
	 * pull just starts then: they wait for its end.
	 */
	@Test
	public void theMissingFillsComeInTheMiddle() throws Exception
	{
		for (String how : new String[]{"they came", "they are coming", "they were coming, and are again"})
		{
			try (AccountStore s = open(tempRoot("fc")))
			{
				TradeRecord t = snap("a", 1, 10, 1_000, TradeState.COMPLETE, T0 + MIN);
				FillRecord six = FillRecord.builder().tradeId("a").seq(0).account(t.getAccount()).itemId(t.getItemId()).buy(t.isBuy()).qty(6).spent(600)
					.atMin(T0).atMax(T0).quality(Quality.LIVE).build();
				FillRecord four = six.toBuilder().seq(1).qty(4).spent(400).atMax(T0 + MIN).build();
				s.append(Arrays.asList(t, six));
				boolean[] coming = {how.startsWith("they were")};
				AtomicInteger asked = new AtomicInteger();
				FillCoalescer c = new FillCoalescer(s);
				c.recover();
				c.setSynced(new FillCoalescer.Synced()
				{
					@Override
					public boolean fillsComing(String id)
					{
						boolean now = coming[0];
						if (asked.incrementAndGet() == 1)
						{
							coming[0] = how.endsWith("coming"); // (from right after the answer on)
							if (how.equals("they came"))
							{
								appended(s, four);
							}
						}
						return now;
					}

					@Override
					public boolean madeWay(String id)
					{
						return coming[0];
					}
				});
				c.observe(t, T0 + MIN, T0 + MIN, Quality.LIVE, true);
				if (how.startsWith("they were"))
				{
					assertEquals(how, 1, fills(s).size());
					coming[0] = false;
					c.setSynced(new FillCoalescer.Synced()
					{
						@Override
						public boolean fillsComing(String id)
						{
							boolean now = coming[0];
							coming[0] = true;
							return now;
						}
					});
					c.catchUp();
				}
				if (!how.equals("they came"))
				{
					assertEquals(how, 1, fills(s).size());
					coming[0] = false;
					c.setSynced(new FillCoalescer.Synced()
					{
					});
					c.catchUp();
				}
				assertTiles(s);
				assertEquals(how, 2, fills(s).size());
				c.catchUp();
				c.flushAll();
				assertEquals(how + ", once", 2, fills(s).size());
			}
		}
	}

	/**
	 * The client that syncs found the order to be another one than the first with its id, and says so until this one writes under its own id.
	 * Killed right after that line, this one goes on under its own id: the note is gone by then.
	 */
	@Test
	public void killedAfterItsFirstLineUnderItsOwnId() throws Exception
	{
		Filepath root = tempRoot("fc");
		TradeRecord four = snap("a", 1, 4, 400, TradeState.ACTIVE, T0 + MIN), own = four.toBuilder().id("b").createdAt(T0 + 1).build();
		FillRecord fill = FillRecord.builder().tradeId("b").seq(0).account(four.getAccount()).itemId(four.getItemId()).buy(four.isBuy()).qty(4).spent(400)
			.atMin(T0 + MIN).atMax(T0 + MIN).quality(Quality.LIVE).build();
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(killedAt(s, 2, 2));
			c.observe(four, T0 + MIN, T0 + MIN, Quality.LIVE, true);
			c.flushAll();
			// the first one ended with 6
			s.append(Arrays.asList(snap("a", 1, 6, 600, TradeState.CANCELLED, T0 + MIN), fill.toBuilder().tradeId("a").seq(1).qty(2).spent(200).build(), own, fill));
			c.setSynced(new FillCoalescer.Synced()
			{
				@Override
				public String otherOrder(String id)
				{
					return id.equals("a") ? "b" : null;
				}
			});
			try
			{
				c.observe(snap("a", 1, 8, 800, TradeState.ACTIVE, T0 + 2 * MIN), T0 + 2 * MIN, T0 + 2 * MIN, Quality.LIVE, true);
				c.flushAll();
			}
			catch (IOException | Error e)
			{
				// (killed)
			}
			assertEquals(8, trades(s).get("b").getFilledQty());
		}
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			assertEquals(Collections.singletonList("b"), c.activeTrades().stream().map(TradeRecord::getId).collect(Collectors.toList()));
			c.observe(own.toBuilder().filledQty(9).spent(900).updatedAt(T0 + 3 * MIN).build(), T0 + 3 * MIN, T0 + 3 * MIN, Quality.LIVE, true);
			c.flushAll();
			Map<String, Long> units = fills(s).stream().collect(Collectors.groupingBy(FillRecord::getTradeId, java.util.TreeMap::new, Collectors.summingLong(FillRecord::getQty)));
			assertEquals("{a=6, b=9}", units.toString());
		}
	}

	/** The answers change at each look: nothing is recorded, and it is told, so that somebody looks again. */
	@Test
	public void theAnswersKeepChanging() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			TradeRecord t = snap("a", 1, 4, 400, TradeState.ACTIVE, T0 + MIN);
			FillCoalescer c = new FillCoalescer(s);
			c.observe(t, T0 + MIN, T0 + MIN, Quality.LIVE, true);
			c.flushAll();
			int had = fills(s).size();
			AtomicInteger told = new AtomicInteger();
			boolean[] still = {false};
			c.setSynced(new FillCoalescer.Synced()
			{
				@Override
				public Object look()
				{
					return still[0] ? this : new Object();
				}

				@Override
				public void keepsChanging()
				{
					told.incrementAndGet();
				}
			});
			c.journalChanges("a");
			c.observe(snap("a", 1, 7, 700, TradeState.ACTIVE, T0 + 30 * MIN), T0 + 30 * MIN, T0 + 30 * MIN, Quality.LIVE, true);
			c.flushAll();
			assertEquals(had, fills(s).size());
			assertTrue(told.get() > 0);
			still[0] = true;
			c.catchUp();
			c.flushAll();
			assertEquals(7, fills(s).stream().mapToLong(FillRecord::getQty).sum());
		}
	}

	private static void appended(AccountStore s, LedgerRecord r)
	{
		try
		{
			s.append(Collections.singletonList(r));
		}
		catch (IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Another PC's line of the order says more than the fills that came: those come from the site. */
	@Test
	public void theOtherPcsFillsAreOnTheirWay() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			TradeRecord t = snap("a", 1, 10, 990, TradeState.COMPLETE, T0 + MIN);
			s.appendBatch(Collections.singletonList(new AccountStore.Append(t, T0 + MIN, null, true)));
			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			c.observe(t, T0 + MIN, T0 + MIN, Quality.LIVE, true);
			assertTrue(fills(s).isEmpty());
		}
	}

	/** slots.json always had v 1; a newer one isn't trusted (the journal is), and is kept aside before it's replaced. */
	@Test
	public void aNewerSlotsJsonIsKeptAsideAndTheJournalRecovers() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 2, 200, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
		}
		byte[] newer = "{\"v\":2,\"slots\":{\"a\":{}}}".getBytes(StandardCharsets.UTF_8);
		try (AccountStore s = open(root))
		{
			s.writeFile(FillCoalescer.FILE, newer);
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.recover().isEmpty());
			assertEquals("a newer format isn't corruption", 0, s.health().get(StorageHealth.Event.STATE_UNREADABLE));
			assertArrayEquals(newer, s.readFile(FillCoalescer.FILE + ".newer"));
			assertEquals(Collections.singletonList("a"), Arrays.asList(c.activeTrades().get(0).getId()));
			assertTrue(new String(s.readFile(FillCoalescer.FILE), StandardCharsets.UTF_8).startsWith("{\"v\":1,"));
		}
	}

	@Test
	public void missingOrDamagedSlotsJsonRebuildsActiveTradesFromTheJournal() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 2, 200, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("b", 2, 10, 1000, TradeState.COMPLETE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
		}
		try (AccountStore s = open(root))
		{
			s.writeFile(FillCoalescer.FILE, "{not json".getBytes());
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.recover().isEmpty());
			assertEquals(1, s.health().get(StorageHealth.Event.STATE_UNREADABLE));
			assertEquals(Collections.singletonList("a"), Arrays.asList(c.activeTrades().get(0).getId()));
			c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			c.flushAll();
			assertEquals(3, fills(s).get(fills(s).size() - 1).getQty());
			assertTiles(s);
		}
	}

	@Test
	public void loginSnapshotRecoversOfflineFillsAndClosesVanishedTrades() throws Exception
	{
		Filepath root = tempRoot("fc");
		long logout = T0 + 10 * MIN;
		long login = T0 + 300 * MIN;
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("more", 1, 2, 200, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("done", 2, 0, 0, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("gone", 3, 1, 100, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("same", 4, 1, 100, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
		}
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			List<SlotSnapshot> slots = Arrays.asList(
				new SlotSnapshot(1, 500, true, 10, 6, 590, false, false),
				new SlotSnapshot(2, 500, true, 10, 3, 300, true, true),
				new SlotSnapshot(3, 999, false, 5, 0, 0, false, false),
				new SlotSnapshot(4, 500, true, 10, 1, 100, false, false));
			c.reconcileLogin(slots, logout, login);
			Map<String, TradeRecord> t = trades(s);
			assertEquals(6, t.get("more").getFilledQty());
			assertEquals(TradeState.ACTIVE, t.get("more").getState());
			assertEquals(TradeState.CANCELLED, t.get("done").getState());
			assertEquals(3, t.get("done").getFilledQty());
			assertEquals(TradeState.CANCELLED, t.get("gone").getState());
			assertTrue(t.get("gone").getExtra().contains(FillCoalescer.UNOBSERVED));
			assertEquals(TradeState.ACTIVE, t.get("same").getState());
			for (FillRecord f : fills(s))
			{
				if (f.getTradeId().equals("done"))
				{
					assertEquals(Quality.OFFLINE, f.getQuality());
					assertEquals(logout, f.getAtMin());
					assertEquals(login, f.getAtMax());
				}
			}
			c.flushAll();
			FillRecord more = fills(s).stream().filter(f -> f.getTradeId().equals("more") && f.getSeq() == 1)
				.findFirst().get();
			assertEquals(4, more.getQty());
			assertEquals(Quality.OFFLINE, more.getQuality());
			assertTiles(s);
		}
	}

	/**
	 * Review: logged out at 5 of 10 listed at 100; on mobile the order is cancelled and listed again at 110, which fills
	 * 6. The login snapshot shows another order (another price): the old trade closes with its 5 units, it doesn't grow
	 * into the new order's 6 (its own units would be lost).
	 */
	@Test
	public void loginSnapshotListedAtAnotherPriceIsAnotherOrder() throws Exception
	{
		Filepath root = tempRoot("fc");
		long logout = T0 + 10 * MIN;
		long login = T0 + 300 * MIN;
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("old", 1, 5, 500, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("kept", 2, 1, 100, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
		}
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			c.reconcileLogin(Arrays.asList(
				new SlotSnapshot(1, 500, true, 10, 6, 660, false, false, 110),
				// listed price unknown (kept by an earlier build): still the same order
				new SlotSnapshot(2, 500, true, 10, 3, 300, false, false)), logout, login);
			Map<String, TradeRecord> t = trades(s);
			assertEquals(TradeState.CANCELLED, t.get("old").getState());
			assertEquals(5, t.get("old").getFilledQty());
			assertTrue(t.get("old").getExtra().contains(FillCoalescer.UNOBSERVED));
			assertEquals(TradeState.ACTIVE, t.get("kept").getState());
			assertEquals(3, t.get("kept").getFilledQty());
			c.flushAll();
			assertTiles(s);
		}
	}

	@Test
	public void tradeFirstSeenAlreadyFilledCountsOnlyTheNewUnits() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.flushAll();
		}
		try (AccountStore s = open(root))
		{
			s.writeFile(FillCoalescer.FILE, "{\"v\":1,\"trades\":[]}".getBytes()); // the coalescer lost track of it
			FillCoalescer c = new FillCoalescer(s);
			c.recover();
			c.observe(snap("a", 1, 7, 700, TradeState.COMPLETE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals(2, fills(s).get(1).getQty());
			assertEquals(1, fills(s).get(1).getSeq());
			assertTiles(s);
		}
	}

	@Test
	public void recoveringUnchangedActiveTradesJournalsNothing() throws Exception
	{
		Filepath root = tempRoot("fc");
		try (AccountStore s = open(root))
		{
			// active trades already in the journal (a converted account), no slots.json
			s.append(Arrays.asList(snap("a", 1, 2, 200, TradeState.ACTIVE, T0),
				com.flippingutilities.v2.model.FillRecord.builder().tradeId("a").seq(0).itemId(500).buy(true).qty(2)
					.spent(200).atMin(T0).atMax(T0).quality(Quality.LEGACY).build(),
				snap("b", 2, 0, 0, TradeState.ACTIVE, T0)));
		}
		try (AccountStore s = open(root))
		{
			int before = journal(s).size();
			FillCoalescer c = new FillCoalescer(s);
			assertTrue(c.recover().isEmpty());
			assertEquals(2, c.activeTrades().size());
			assertTrue(c.flushAll().isEmpty());
			assertEquals(before, journal(s).size());
		}
	}

	/** 1.x rounds what an order cost, so what it recorded of a cheap item can be more than the order has cost with the next units. */
	@Test
	public void anEstimateAboveWhatTheOrderCostDoesNotStopItsNextFills() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc-estimate")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("t", 1, 4, 400, TradeState.ACTIVE, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			c.flushAll();
			// another PC's lines of the same order
			s.append(Arrays.asList(snap("t", 1, 7, 700, TradeState.ACTIVE, T0 + 2 * MIN), FillRecord.builder().tradeId("t").seq(1)
				.itemId(500).buy(true).qty(3).spent(500).atMin(T0 + MIN).atMax(T0 + 2 * MIN).quality(Quality.LEGACY).build()));
			c.catchUp();
			c.observe(snap("t", 1, 9, 880, TradeState.ACTIVE, T0 + 3 * MIN), T0 + 3 * MIN, T0 + 3 * MIN, Quality.LIVE);
			c.flushAll();
			c.observe(snap("t", 1, 10, 980, TradeState.COMPLETE, T0 + 4 * MIN), T0 + 4 * MIN, T0 + 4 * MIN, Quality.LIVE);
			assertEquals("every unit once", 10, fills(s).stream().mapToLong(FillRecord::getQty).sum());
			assertEquals("what is above 900 is known from there on", 980, fills(s).stream().mapToLong(FillRecord::getSpent).sum());
			assertEquals(TradeState.COMPLETE, trades(s).get("t").getState());
		}
	}

	/**
	 * A login shows an order nobody saw start, and it fills again seconds later. An earlier sight of the slot, that waited in a
	 * file, is of the same order. When the order was seen to start, it isn't.
	 */
	@Test
	public void aSightThatWaitedIsOfTheOrderTheNextLoginShowed() throws Exception
	{
		for (boolean running : new boolean[]{true, false})
		{
			try (AccountStore s = open(tempRoot("fc-waited")))
			{
				FillCoalescer c = new FillCoalescer(s);
				if (running)
				{
					c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, T0), T0 - MIN, T0, Quality.OFFLINE);
				}
				else
				{
					c.observe(snap("a", 1, 0, 0, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
				}
				c.observe(snap("a", 1, 8, 800, TradeState.ACTIVE, T0 + 3 * SEC), T0 + 3 * SEC, T0 + 3 * SEC, Quality.LIVE);
				c.flushAll();
				assertEquals("what the login found, and what filled since", running ? 2 : 1, fills(s).size());
				long before = T0 - MIN;
				OfferSeen seen = new OfferSeen(snap("b", 1, 3, 300, TradeState.ACTIVE, before).toBuilder().createdAt(before).build(), before, before,
					Quality.OFFLINE, OfferSeen.Start.RUNNING);
				TradeRecord of = c.recordedSince(seen, new ArrayList<>(trades(s).values()));
				assertEquals(running ? "a" : null, of == null ? null : of.getId());
			}
		}
	}

	/** A sight that waited has the end of an order. An order that ran on after that, or has more units, is the next one like it. */
	@Test
	public void anEndThatWaitedIsNotOfAnOrderThatWentOn() throws Exception
	{
		Object[][] cases = {
			// recorded at T0 + 1 min: units, state; the end from before that: units; the same order?
			{3L, TradeState.CANCELLED, 3L, true},
			{3L, TradeState.ACTIVE, 3L, false},
			{5L, TradeState.CANCELLED, 3L, false},
			{5L, TradeState.ACTIVE, 3L, false},
			{10L, TradeState.COMPLETE, 3L, false},
		};
		for (Object[] x : cases)
		{
			try (AccountStore s = open(tempRoot("fc-ended")))
			{
				FillCoalescer c = new FillCoalescer(s);
				long units = (long) x[0], ended = (long) x[2];
				c.observe(snap("a", 1, units, units * 100, (TradeState) x[1], T0 + MIN), T0, T0 + MIN, Quality.OFFLINE);
				c.flushAll();
				OfferSeen seen = new OfferSeen(snap("b", 1, ended, ended * 100, TradeState.CANCELLED, T0 + SEC), T0, T0 + SEC, Quality.LIVE,
					OfferSeen.Start.RUNNING);
				TradeRecord of = c.recordedSince(seen, new ArrayList<>(trades(s).values()));
				assertEquals(Arrays.toString(x), (boolean) x[3] ? "a" : null, of == null ? null : of.getId());
			}
		}
	}

	@Test
	public void fillsNeverGoBackwards() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			c.observe(snap("a", 1, 5, 500, TradeState.ACTIVE, T0), T0, T0, Quality.LIVE);
			c.observe(snap("a", 1, 3, 300, TradeState.CANCELLED, T0 + MIN), T0 + MIN, T0 + MIN, Quality.LIVE);
			assertEquals(5, trades(s).get("a").getFilledQty());
			assertTiles(s);
		}
	}

	/** Two PCs had recorded one order, and the first one's record of it had ended by the time this one found more in the slot. */
	@Test
	public void theFirstRecordHadEnded() throws Exception
	{
		for (boolean ended : new boolean[]{true, false})
		{
			try (AccountStore s = open(tempRoot("fc")))
			{
				FillCoalescer c = new FillCoalescer(s);
				c.observe(snap("mine", 1, 2, 200, TradeState.ACTIVE, T0), T0 - MIN, T0, Quality.OFFLINE);
				c.flushAll();
				c.observe(snap("mine", 1, 6, 600, TradeState.ACTIVE, T0 + 9 * MIN), T0 + MIN, T0 + 9 * MIN, Quality.OFFLINE);
				// the other PC's lines, and that mine is a copy
				s.append(Arrays.asList(snap("first", 1, 4, 400, ended ? TradeState.CANCELLED : TradeState.ACTIVE, T0 + 5 * MIN), FillRecord.builder()
					.tradeId("first").seq(0).itemId(500).buy(true).qty(4).spent(400).atMin(T0 - MIN).atMax(T0 + 5 * MIN).quality(Quality.LIVE).build(),
					snap("mine", 1, 2, 200, TradeState.ACTIVE, T0).toBuilder().deleted(true).sameAs("first").modifiedAt(1L).build()));
				c.catchUp();
				c.observe(snap(c.activeTrades().get(0).getId(), 1, 10, 1000, TradeState.COMPLETE, T0 + 10 * MIN), T0 + 10 * MIN, T0 + 10 * MIN,
					Quality.LIVE);
				Map<String, TradeRecord> t = trades(s);
				assertEquals(ended ? 4 : 10, t.get("first").getFilledQty());
				assertEquals(ended ? 3 : 2, t.size());
				if (ended)
				{
					TradeRecord next = t.values().stream().filter(x -> x.getId().startsWith("mine.")).findFirst().get();
					assertEquals("the next order just like it, whole", 10, next.getFilledQty());
				}
				assertTiles(s);
			}
		}
	}

	/** This PC placed an order that filled while it was offline, and saw it whole; another PC had recorded one in that slot since it was placed. */
	@Test
	public void theOrderSeenLastIsNotTheOneCreatedLast() throws Exception
	{
		try (AccountStore s = open(tempRoot("fc")))
		{
			FillCoalescer c = new FillCoalescer(s);
			s.append(Arrays.asList(snap("other", 1, 5, 500, TradeState.ACTIVE, T0 + 5 * MIN).toBuilder().createdAt(T0 + 5 * MIN).build(),
				FillRecord.builder().tradeId("other").seq(0).itemId(500).buy(true).qty(5).spent(500).atMin(T0 + 5 * MIN).atMax(T0 + 5 * MIN)
					.quality(Quality.OFFLINE).build()));
			c.observe(snap("mine", 1, 10, 1000, TradeState.COMPLETE, T0 + 9 * MIN), T0, T0 + 9 * MIN, Quality.OFFLINE);
			c.reconcileLogin(Collections.singletonList(new SlotSnapshot(1, 500, true, 10, 10, 1000, true, false)),
				new ArrayList<>(trades(s).values()), T0 + 10 * MIN, T0 + 20 * MIN);
			assertEquals("it didn't go on: the slot shows what this PC had seen", 5, trades(s).get("other").getFilledQty());
			assertNotEquals(TradeState.ACTIVE, trades(s).get("other").getState());
			assertTiles(s);
		}
	}

	/** The order goes on after a restart, seen under the id of the copy: it isn't one the player deleted, unless he deleted the first. */
	@Test
	public void whatACopyShowsIsOfTheFirst() throws Exception
	{
		for (boolean unwanted : new boolean[]{false, true})
		{
			try (AccountStore s = open(tempRoot("fc")))
			{
				s.append(Arrays.asList(snap("mine", 1, 2, 200, TradeState.ACTIVE, T0).toBuilder().deleted(true).sameAs("first").modifiedAt(1L).build(),
					FillRecord.builder().tradeId("mine").seq(0).itemId(500).buy(true).qty(2).spent(200).atMin(T0).atMax(T0).quality(Quality.OFFLINE).build(),
					snap("first", 1, 2, 200, TradeState.ACTIVE, T0 - MIN).toBuilder().deleted(unwanted).build(),
					FillRecord.builder().tradeId("first").seq(0).itemId(500).buy(true).qty(2).spent(200).atMin(T0 - MIN).atMax(T0 - MIN)
						.quality(Quality.LIVE).build()));
				FillCoalescer c = new FillCoalescer(s);
				OfferSeen seen = new OfferSeen(snap("mine", 1, 7, 700, TradeState.ACTIVE, T0 + MIN), T0, T0 + MIN, Quality.OFFLINE,
					OfferSeen.Start.RUNNING);
				List<TradeRecord> slots = new ArrayList<>(trades(s).values());
				assertEquals("what is known of it is enough only when it is deleted", unwanted, c.knows(seen, () -> slots, false));
				if (unwanted)
				{
					assertTrue(c.observe(seen.getTrade(), T0, T0 + MIN, Quality.OFFLINE).isEmpty());
				}
				else
				{
					assertEquals("first", c.openOrder(seen, slots, false).getId());
				}
			}
		}
	}
}
