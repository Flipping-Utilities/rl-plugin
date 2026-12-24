package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** A sell order is one flip however many parts it was recorded in, in months in memory and in months long over. */
public class SalesInPartsCountTest
{
	private static final String A = "1000000000000000001";
	private static final long H = 3_600_000L;
	private static final long DAY = 24 * H;

	private InMemoryLedgerStore store;
	private AtomicLong clock;
	private LedgerEngine e;
	private int trades;

	@Before
	public void setUp()
	{
		store = new InMemoryLedgerStore();
		clock = new AtomicLong(ms(2026, 1, 3));
		trades = 0;
		open();
	}

	private static long ms(int year, int month, int day)
	{
		return LocalDate.of(year, month, day).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
	}

	private void open()
	{
		if (e != null)
		{
			e.flush().join();
		}
		e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
	}

	/** An order that fills in parts. */
	private final class Order
	{
		final String id = "t" + ++trades;
		final int item;
		final boolean buy;
		final long placed = clock.get();
		long filled;
		int seq;

		Order(int item, boolean buy)
		{
			this.item = item;
			this.buy = buy;
		}

		Order fill(long at, long qty)
		{
			clock.set(Math.max(clock.get(), at));
			filled += qty;
			long each = buy ? 1000 : 1100;
			e.append(A, Arrays.<LedgerRecord>asList(
				TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(1_000_000).filledQty(filled).spent(filled * each)
					.state(TradeState.ACTIVE).createdAt(placed).updatedAt(at).build(),
				FillRecord.builder().tradeId(id).seq(seq++).account(A).itemId(item).buy(buy).qty(qty).spent(qty * each).atMin(at).atMax(at)
					.quality(Quality.LIVE).build())).join();
			return this;
		}
	}

	private long flips(long from, long to)
	{
		return e.totals(from, to, Collections.singleton(A)).join().getTotal().flips();
	}

	/** Every report is what the results in the journal say; the index is the one a rebuild makes. */
	private void check(String what) throws Exception
	{
		Map<String, TransactionRecord> xs = EngineKit.journaled(store);
		List<TimeSpan> spans = new ArrayList<>();
		for (int m = 1; m <= 9; m++)
		{
			spans.add(new TimeSpan(ms(2026, m, 1), ms(2026, m + 1, 1)));
			spans.add(new TimeSpan(ms(2026, m, 1), ms(2026, 11, 1)));
			spans.add(new TimeSpan(ms(2026, m, 16), ms(2026, 11, 1)));
			spans.add(new TimeSpan(ms(2026, m, 2), ms(2026, m + 1, 2)));
		}
		spans.add(new TimeSpan(0, Long.MAX_VALUE));
		long hot = e.snapshot().getHotStart();
		List<PeriodTotals> got = e.totals(spans, Collections.singleton(A)).join();
		for (int i = 0; i < spans.size(); i++)
		{
			TimeSpan s = spans.get(i);
			Map<Integer, Set<String>> sales = new TreeMap<>();
			for (TransactionRecord x : xs.values())
			{
				if (x.getProfit() != null && PeriodTotals.isSale(x.getType()) && x.getClosedAt() >= s.getFromMs() && x.getClosedAt() < s.getToMs())
				{
					sales.computeIfAbsent(itemOf(x), k -> new HashSet<>()).add(PeriodTotals.saleOf(x));
				}
			}
			String said = what + ", from " + s.getFromMs() + " to " + s.getToMs() + ", hot " + hot;
			assertFlips(said, sales, got.get(i));
			if (s.getFromMs() < hot && hot < s.getToMs())
			{
				// as the profit tab adds them up
				List<PeriodTotals> halves = e.totals(Arrays.asList(new TimeSpan(s.getFromMs(), hot), new TimeSpan(hot, s.getToMs())),
					Collections.singleton(A)).join();
				assertFlips(said + ", in two", sales, halves.get(0).plus(halves.get(1)));
			}
		}
		e.flush().join();
		LedgerEngine again = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
		again.open().join();
		assertEquals(what, rows(again), rows(e));
	}

	private static String rows(LedgerEngine e)
	{
		StringBuilder b = new StringBuilder();
		e.indexRows(A).forEach(r -> b.append(r).append('\n'));
		return b.toString();
	}

	private final Map<String, Integer> items = new HashMap<>();

	private int itemOf(TransactionRecord x)
	{
		return items.get(PeriodTotals.saleOf(x));
	}

	private static void assertFlips(String what, Map<Integer, Set<String>> sales, PeriodTotals t)
	{
		assertEquals(what, sales.values().stream().mapToLong(Set::size).sum(), t.getTotal().flips());
		Map<Integer, Long> want = new TreeMap<>();
		sales.forEach((item, s) -> want.put(item, (long) s.size()));
		Map<Integer, Long> got = new TreeMap<>();
		t.getByItem().forEach((item, r) ->
		{
			if (r.flips() != 0)
			{
				got.put(item, r.flips());
			}
		});
		assertEquals(what, want, got);
		assertEquals(what, t.getTotal().flips(), t.getByKind().values().stream().mapToLong(PeriodTotals.Row::flips).sum());
		assertEquals(what, t.getTotal().flips(), t.getByPool().values().stream().mapToLong(PeriodTotals.Row::flips).sum());
		assertEquals(what, t.getTotal().flips(), t.getByAccount().values().stream().mapToLong(PeriodTotals.Row::flips).sum());
	}

	private Order order(int item, boolean buy)
	{
		Order o = new Order(item, buy);
		items.put(o.id, item);
		return o;
	}

	@Test
	public void anOrderThatSellsAcrossTwoMonthsIsOneFlipInEach() throws Exception
	{
		order(100, true).fill(clock.get(), 1000);
		clock.set(ms(2026, 1, 31));
		Order sale = order(100, false);
		sale.fill(ms(2026, 2, 1) - 2 * H, 100).fill(ms(2026, 2, 1) - H, 100).fill(ms(2026, 2, 1) + H, 100).fill(ms(2026, 2, 1) + 2 * H, 100);
		check("in memory");
		clock.set(ms(2026, 6, 10));
		open();
		assertTrue("both months are over", e.snapshot().getHotStart() > ms(2026, 3, 1));
		assertEquals("january", 1, flips(ms(2026, 1, 1), ms(2026, 2, 1)));
		assertEquals("february", 1, flips(ms(2026, 2, 1), ms(2026, 3, 1)));
		assertEquals("both", 1, flips(ms(2026, 1, 1), ms(2026, 3, 1)));
		check("months later");
		// the offer stood there all the time
		sale.fill(ms(2026, 6, 11), 100).fill(ms(2026, 6, 12), 100);
		assertEquals("june", 1, flips(ms(2026, 6, 1), ms(2026, 7, 1)));
		assertEquals("all", 1, flips(0, Long.MAX_VALUE));
		check("it sold more");
		open();
		check("opened again");
	}

	/** What was kept of the old months has to know that a sale of theirs goes on. */
	@Test
	public void theOldMonthsAreReadAgainWhenASaleOfTheirsGoesOn() throws Exception
	{
		order(100, true).fill(clock.get(), 1000);
		Order sale = order(100, false).fill(ms(2026, 1, 20), 100);
		clock.set(ms(2026, 6, 10));
		open();
		OldSales was = e.oldSales(A, 0).join();
		assertEquals(1, was.getFlips());
		assertEquals(Collections.emptySet(), was.getGoingOn());
		assertEquals(was.getVersion(), (long) e.snapshot().getOldVersions().get(A));
		sale.fill(ms(2026, 6, 11), 100);
		assertTrue("another version", was.getVersion() != e.snapshot().getOldVersions().get(A));
		OldSales now = e.oldSales(A, 0).join();
		assertEquals(now.getVersion(), (long) e.snapshot().getOldVersions().get(A));
		assertEquals(Collections.singleton(sale.id), now.getGoingOn());
	}

	/** An index written before the months counted sales is made again. */
	@Test
	public void anIndexFromBeforeIsMadeAgain() throws Exception
	{
		order(100, true).fill(clock.get(), 1000);
		Order sale = order(100, false);
		for (int i = 0; i < 5; i++)
		{
			sale.fill(ms(2026, 1, 20) + i * H, 100);
		}
		e.flush().join();
		DerivedState d = store.loadDerived(A).get();
		List<DerivedState.MonthItemTotals> old = new ArrayList<>();
		d.getIndex().forEach(r -> old.add(r.toBuilder().parts(0).clearAcross().build()));
		store.saveDerived(A, d.toBuilder().engineVersion(1).clearIndex().index(old).build());
		clock.set(ms(2026, 6, 10));
		e = null;
		open();
		assertEquals(1, flips(0, Long.MAX_VALUE));
		check("made again");
	}

	/** Random orders over months, in parts, some without a purchase, with buys that are recorded late and clients started again. */
	@Test
	public void anyOrders() throws Exception
	{
		int cases = Integer.getInteger("v2.parts.cases", 40);
		for (int seed = 1; seed <= cases; seed++)
		{
			e = null;
			items.clear();
			setUp();
			Random rnd = new Random(seed);
			List<Order> running = new ArrayList<>();
			for (int step = 0; step < 120; step++)
			{
				clock.addAndGet(rnd.nextInt(8) == 0 ? rnd.nextInt(12) * DAY : 1 + rnd.nextInt((int) (6 * H)));
				if (clock.get() > ms(2026, 9, 20))
				{
					break;
				}
				if (running.size() < 5)
				{
					running.add(order(100 + rnd.nextInt(3), rnd.nextInt(5) < 3));
				}
				Order o = running.get(rnd.nextInt(running.size()));
				// (another PC's fills can come late)
				long at = rnd.nextInt(10) == 0 ? Math.max(o.placed, clock.get() - rnd.nextInt((int) (2 * DAY))) : clock.get();
				o.fill(at, 1 + rnd.nextInt(o.buy ? 300 : 120));
				if (rnd.nextInt(5) == 0)
				{
					running.remove(o);
				}
				if (rnd.nextInt(15) == 0)
				{
					open();
				}
				if (step % 30 == 29)
				{
					check("seed " + seed + ", step " + step);
				}
			}
			open();
			check("seed " + seed + ", in the end");
			clock.set(ms(2026, 12, 5));
			open();
			check("seed " + seed + ", when all is over");
		}
	}
}
