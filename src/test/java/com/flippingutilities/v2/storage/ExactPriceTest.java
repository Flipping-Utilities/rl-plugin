package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.EstimatedFills;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** What 1.x estimated gets the price the GE shows, once, and nothing else changes ({@link EstimatedFills}). */
public class ExactPriceTest
{
	private static final long MIN = 60_000L;
	private static final String EST = "{\"est\":1}";

	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();
	private final AtomicLong clock = new AtomicLong(T0);
	private boolean buy = true;
	private AccountStore store;
	private FillCoalescer c;

	private interface Story
	{
		void play() throws Exception;
	}

	/** As a buy and as a sale. */
	private void both(Story story) throws Exception
	{
		for (boolean b : new boolean[]{true, false})
		{
			buy = b;
			try (AccountStore s = AccountStore.open(tempRoot("exact-" + b), ACC, options(clock)))
			{
				assertTrue(s.tryAcquireLease());
				store = s;
				c = new FillCoalescer(s);
				story.play();
			}
		}
	}

	private TradeRecord order(long filled, long spent, TradeState state, long at)
	{
		return TradeRecord.builder().id("t").itemId(500).buy(buy).slot(1).offerPrice(100L).totalQty(20).filledQty(filled).spent(spent)
			.state(state).createdAt(T0).updatedAt(T0 + at * MIN).source("plugin").build();
	}

	private FillRecord fill(int seq, long qty, long spent, long at, boolean estimate)
	{
		return FillRecord.builder().tradeId("t").seq(seq).itemId(500).buy(buy).qty(qty).spent(spent).atMin(T0 + (at - 1) * MIN).atMax(T0 + at * MIN)
			.quality(estimate ? Quality.LEGACY : Quality.LIVE).extra(estimate ? EST : null).build();
	}

	/** Another program's lines: the order as far as it saw it. */
	private void saw(long filled, long spent, long at, FillRecord... fills) throws Exception
	{
		List<LedgerRecord> lines = new ArrayList<>(Collections.singletonList(order(filled, spent, TradeState.ACTIVE, at)));
		lines.addAll(Arrays.asList(fills));
		store.append(lines);
		c.catchUp();
	}

	private void shows(long filled, long spent, TradeState state, long at) throws Exception
	{
		clock.set(T0 + at * MIN);
		c.observe(order(filled, spent, state, at), T0 + at * MIN, T0 + at * MIN, Quality.LIVE);
		c.flushAll();
	}

	private void shows(long filled, long spent, long at) throws Exception
	{
		shows(filled, spent, TradeState.ACTIVE, at);
	}

	/** By number; the exact one of two under a number. */
	private Map<Integer, FillRecord> fills() throws Exception
	{
		Map<Integer, FillRecord> out = new TreeMap<>();
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord)
			{
				FillRecord f = (FillRecord) e.getRecord(), first = out.get(f.getSeq());
				assertTrue("a second line of " + f + " that isn't its exact price", first == null || EstimatedFills.corrects(first, f));
				out.put(f.getSeq(), f);
			}
		});
		return out;
	}

	private int lines() throws Exception
	{
		int[] n = {0};
		store.loadAll(e -> n[0]++);
		return n[0];
	}

	private void assertPrices(String what, Object... unitsAndGp) throws Exception
	{
		List<Object> has = new ArrayList<>();
		for (FillRecord f : fills().values())
		{
			has.add(f.getQty());
			has.add(f.getSpent() + (EstimatedFills.isEstimate(f) ? "~" : ""));
		}
		List<Object> want = new ArrayList<>();
		for (int i = 0; i < unitsAndGp.length; i += 2)
		{
			want.add(((Number) unitsAndGp[i]).longValue());
			want.add(String.valueOf(unitsAndGp[i + 1]));
		}
		assertEquals(what, want, has);
	}

	@Test
	public void theGeShowsWhatTheseUnitsCost() throws Exception
	{
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(10, 497, 3);
			assertPrices("7 more", 10, 497);
			FillRecord f = fills().get(0);
			assertEquals("only the price", fill(0, 10, 497, 2, true).toBuilder().extra(null).build(), f.toBuilder().account(null).build());
			int n = lines();
			shows(10, 497, 4);
			assertPrices("once", 10, 497);
			shows(15, 750, TradeState.CANCELLED, 6);
			assertPrices("goes on", 10, 497, 5, 253);
			assertTrue(lines() > n);
		});
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(10, 485, TradeState.CANCELLED, 3);
			assertPrices("less", 10, 485);
		});
	}

	@Test
	public void theEstimateWasRight() throws Exception
	{
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(10, 490, 3);
			shows(12, 590, 4);
			assertPrices("as it was", 10, "490~", 2, 100);
		});
	}

	/** Rounding is less than 1 gp each, or 2 for an order imported in parts: this is another order's total. */
	@Test
	public void nothingInDoubt() throws Exception
	{
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(10, 510, 3);
			assertPrices("2 gp each more", 10, "490~");
			shows(10, 470, 4);
			assertPrices("2 gp each less", 10, "490~");
		});
	}

	/** The new units have a price of their own: the two add up to the total already. */
	@Test
	public void moreUnitsTakeTheRest() throws Exception
	{
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(14, 697, 3);
			assertPrices("4 for 207", 10, "490~", 4, 207);
			shows(14, 698, 4);
			assertPrices("and nothing is moved afterwards but the gp of a later look", 10, 491, 4, 207);
		});
	}

	/**
	 * The estimate was above what the whole order cost (review of #224): the new units don't get a cost of 0. This client had them in
	 * memory when the other program's lines came: seen only later, it isn't surely the same order.
	 */
	@Test
	public void theEstimateWasTooHigh() throws Exception
	{
		for (boolean goesOn : new boolean[]{false, true})
		{
			both(() ->
			{
				shows(4, 400, 1);
				c.observe(order(9, 880, TradeState.ACTIVE, 3), T0 + 3 * MIN, T0 + 3 * MIN, Quality.LIVE);
				saw(7, 900, 2, fill(1, 3, 500, 2, true));
				c.flushAll();
				assertPrices("480 for these and the 2 after them", 4, 400, 3, 288, 2, 192);
				shows(goesOn ? 10 : 9, goesOn ? 980 : 880, TradeState.CANCELLED, 4);
				assertPrices("goes on: " + goesOn, goesOn ? new Object[]{4, 400, 3, 288, 2, 192, 1, 100} : new Object[]{4, 400, 3, 288, 2, 192});
			});
		}
	}

	/** What the fills recorded live cost is a fact: when they alone cost more than the order, it isn't theirs. */
	@Test
	public void anExactFillIsNeverChanged() throws Exception
	{
		both(() ->
		{
			shows(4, 400, 1);
			saw(7, 700, 2, fill(1, 3, 300, 2, true));
			shows(7, 703, 3);
			assertPrices("only the estimate", 4, 400, 3, 303);
		});
	}

	@Test
	public void neverBelowZero() throws Exception
	{
		both(() ->
		{
			shows(4, 400, 1);
			c.observe(order(9, 405, TradeState.ACTIVE, 3), T0 + 3 * MIN, T0 + 3 * MIN, Quality.LIVE);
			saw(7, 406, 2, fill(1, 3, 6, 2, true));
			c.flushAll();
			assertPrices("5 gp for 5", 4, 400, 3, 3, 2, 2);
		});
		both(() ->
		{
			shows(4, 400, 1);
			c.observe(order(9, 401, TradeState.ACTIVE, 3), T0 + 3 * MIN, T0 + 3 * MIN, Quality.LIVE);
			saw(7, 900, 2, fill(1, 3, 1, 2, true).toBuilder().spent(500).build());
			c.flushAll();
			assertPrices("1 gp for 5", 4, 400, 3, 0, 2, 1);
		});
	}

	@Test
	public void severalEstimates() throws Exception
	{
		both(() ->
		{
			saw(5, 250, 2, fill(0, 5, 250, 2, true));
			saw(15, 1250, 3, fill(1, 10, 1000, 3, true));
			shows(15, 1262, 4);
			assertPrices("each its part", 5, 252, 10, 1010);
			shows(15, 1270, 5);
			assertPrices("once", 5, 252, 10, 1010);
		});
	}

	/** The end was estimated too, and it is still in its slot. */
	@Test
	public void theEndIsShownAgain() throws Exception
	{
		both(() ->
		{
			store.append(Arrays.asList(order(10, 490, TradeState.CANCELLED, 2), fill(0, 10, 490, 2, true)));
			c.catchUp();
			List<LedgerRecord> out = c.priceOfEnded(order(10, 490, TradeState.CANCELLED, 2), order(10, 496, TradeState.CANCELLED, 3));
			assertEquals("the order and its fill", 2, out.size());
			assertPrices("exact", 10, 496);
			assertTrue("once", c.priceOfEnded(order(10, 490, TradeState.CANCELLED, 2), order(10, 498, TradeState.CANCELLED, 4)).isEmpty());
			assertTrue("other units", c.priceOfEnded(order(10, 490, TradeState.CANCELLED, 2), order(11, 540, TradeState.CANCELLED, 4)).isEmpty());
		});
	}

	/** After a restart the first line under a number is still the estimate: the exact one counts. */
	@Test
	public void aRestartKeepsThePrice() throws Exception
	{
		both(() ->
		{
			saw(10, 490, 2, fill(0, 10, 490, 2, true));
			shows(10, 497, 3);
			int n = lines();
			c = new FillCoalescer(store);
			c.recover();
			shows(10, 497, 3);
			assertEquals("nothing new", n, lines());
			shows(12, 600, TradeState.CANCELLED, 4);
			assertPrices("the rest", 10, 497, 2, 103);
		});
	}

	/** What an older 2.0 wrote: units that came for less than the estimate got a cost of 0, and the site refused them. */
	@Test
	public void anOldOrderAboveItsTotal()
	{
		FillRecord live = fill(0, 4, 400, 1, false), estimate = fill(1, 3, 500, 2, true), free = fill(2, 2, 0, 3, false);
		TradeRecord order = order(9, 880, TradeState.CANCELLED, 3);
		List<FillRecord> right = EstimatedFills.tooHigh(Arrays.asList(live, estimate, free), order);
		assertEquals(1, right.size());
		assertEquals(480, right.get(0).getSpent());
		assertTrue(EstimatedFills.corrects(estimate, right.get(0)));
		assertFalse(EstimatedFills.isEstimate(right.get(0)));
		assertTrue("no estimate", EstimatedFills.tooHigh(Arrays.asList(live, fill(1, 3, 500, 2, false), free), order).isEmpty());
		assertTrue("nothing free", EstimatedFills.tooHigh(Arrays.asList(live, estimate, fill(2, 2, 5, 3, false)), order).isEmpty());
		assertTrue("the others alone are above", EstimatedFills.tooHigh(Arrays.asList(live, estimate, free), order(9, 390, TradeState.CANCELLED, 3)).isEmpty());
		assertTrue("fits", EstimatedFills.tooHigh(Arrays.asList(live, estimate, free), order(9, 900, TradeState.CANCELLED, 3)).isEmpty());
	}

	/** Which of two prices of one fill stands when the site's comes. */
	@Test
	public void whichPriceStands()
	{
		FillRecord estimate = fill(0, 10, 490, 2, true), exact = estimate.toBuilder().spent(497).extra(null).build();
		assertTrue(EstimatedFills.stands(exact.toBuilder().account("1").build(), estimate));
		assertFalse("never the estimate", EstimatedFills.stands(estimate, exact));
		assertTrue("the first on the site", EstimatedFills.stands(exact.toBuilder().spent(496).build(), exact));
		assertFalse("the same", EstimatedFills.stands(exact, exact));
		assertFalse("other units", EstimatedFills.stands(exact.toBuilder().qty(9).build(), estimate));
		assertFalse("recorded live", EstimatedFills.stands(exact, fill(0, 10, 490, 2, false)));
		FillRecord more = estimate.toBuilder().extra("{\"zz\":1,\"est\":1,\"a\":2}").build();
		assertTrue("keys in another order", EstimatedFills.corrects(more, exact.toBuilder().extra("{\"a\":2,\"zz\":1}").build()));
		assertFalse("other keys", EstimatedFills.corrects(more, exact));
	}
}
