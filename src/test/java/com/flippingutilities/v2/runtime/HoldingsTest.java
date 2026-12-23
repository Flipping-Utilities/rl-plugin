package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingSort;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static com.flippingutilities.v2.runtime.ItemScenes.DAY;
import static com.flippingutilities.v2.runtime.ItemScenes.HOUR;
import static com.flippingutilities.v2.runtime.ItemScenes.MIN;
import static com.flippingutilities.v2.runtime.ItemScenes.NOVITAS;
import static com.flippingutilities.v2.runtime.ItemScenes.NOW;
import static com.flippingutilities.v2.runtime.ItemScenes.PAK_HEM;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** What is held, over trades small enough to work out by hand, and its edits in the real ledger. Tax: 2%, rounded down, per unit. */
public class HoldingsTest
{
	private static final AccountScope ONE = AccountScope.of(NOVITAS), TWO = AccountScope.of(PAK_HEM);
	private static final int WHIP = 4151, BOW = 20997, PAGE = 20718, VISAGE = 11286, HILT = 11810, BLADE = 11798, AGS = 11802;

	private ItemScenes scenes;
	private LedgerSidebarSource source;

	@Before
	public void open() throws Exception
	{
		scenes = ItemScenes.bare();
		source = scenes.source();
	}

	@After
	public void close()
	{
		scenes.close();
	}

	private HoldingsSnapshot held(AccountScope scope)
	{
		return source.holdings(scope, NOW);
	}

	private HoldingRow row(int item, MoveTarget type)
	{
		return held(ONE).getRows().stream().filter(r -> r.getItemId() == item && r.getType() == type).findFirst().orElse(null);
	}

	private Long made()
	{
		return source.profit(ONE, Period.ALL, NOW).getProfit();
	}

	/** 3 bought at 100,000 and 2 at 110,000, the 2 oldest sold: 100,000 + 220,000 left. At 130,000 each brings 127,400 after tax. */
	@Test
	public void partlySoldFromTwoBuys()
	{
		scenes.item(WHIP, "Abyssal whip", 70, 0, 0, 125_000, 130_000, MIN);
		scenes.trade(NOVITAS, WHIP, true, 3, 3, 100_000, 3 * DAY);
		scenes.trade(NOVITAS, WHIP, true, 2, 2, 110_000, 2 * DAY);
		scenes.trade(NOVITAS, WHIP, false, 2, 2, 120_000, DAY);
		HoldingRow r = row(WHIP, MoveTarget.FLIP);
		assertEquals(3, r.getQty());
		assertEquals(Long.valueOf(320_000), r.getCostTotal());
		assertEquals(Long.valueOf(106_666), r.avgCost());
		assertEquals(Long.valueOf(130_000), r.getWikiSell());
		assertEquals(Long.valueOf(382_200), r.getWorthNow());
		assertEquals(Long.valueOf(62_200), r.gain());
		assertEquals(0.194, r.roi(), 0.001);
		assertEquals("one at that price covers 106,667 after tax", Long.valueOf(108_843), r.getBreakEven());
		assertEquals(Long.valueOf(NOW - MIN), r.getPriceAt());
		assertEquals("newest first, what is left of each", Arrays.asList("2 at 110000", "1 at 100000"),
			r.getBuys().stream().map(b -> b.getQty() + " at " + b.getUnitCost()).collect(Collectors.toList()));
		assertEquals(Long.valueOf(100_000), r.costOfOldest(1));
		assertEquals(Long.valueOf(210_000), r.costOfOldest(2));
		assertEquals(Long.valueOf(320_000), r.costOfOldest(3));
	}

	/** An unknown cost is in no total and never 0; without a price only the cost counts. */
	@Test
	public void whatIsNotKnownIsNotCounted()
	{
		scenes.item(VISAGE, "Draconic visage", 8, 0, 0, 2_600_000, 2_700_000, MIN);
		scenes.item(PAGE, "Burnt page", 30_000, 0, 0, 0, 0, 0);
		scenes.item(WHIP, "Abyssal whip", 70, 0, 0, 125_000, 130_000, MIN);
		scenes.unknown(NOVITAS, VISAGE, 2, 50 * DAY);
		scenes.trade(NOVITAS, PAGE, true, 500, 500, 4_200, 9 * DAY);
		scenes.trade(NOVITAS, WHIP, true, 1, 1, 100_000, DAY);
		HoldingRow v = row(VISAGE, MoveTarget.FLIP);
		assertNull(v.getCostTotal());
		assertNull(v.avgCost());
		assertNull(v.gain());
		assertNull(v.getBreakEven());
		assertEquals(Long.valueOf(2 * 2_646_000), v.getWorthNow());
		assertNull(row(PAGE, MoveTarget.FLIP).getWorthNow());
		HoldingsSnapshot s = held(ONE);
		assertEquals(2_100_000 + 100_000, s.atCost());
		assertEquals("only the whip", Long.valueOf(27_400), s.ifSoldNow());
		assertEquals("of what the whip cost", 0.274, s.roi(null), 0.0001);
		assertEquals(1, s.unknownCost(null));
		assertEquals(1, s.withoutPrice(null));
	}

	/** A bought and an unknown one of the same item: the cost of the two isn't known. */
	@Test
	public void oneUnknownCostMakesTheSumUnknown()
	{
		scenes.item(VISAGE, "Draconic visage", 8, 0, 0, 2_600_000, 2_700_000, MIN);
		scenes.unknown(NOVITAS, VISAGE, 1, 50 * DAY);
		scenes.trade(NOVITAS, VISAGE, true, 1, 1, 2_500_000, DAY);
		HoldingRow v = row(VISAGE, MoveTarget.FLIP);
		assertEquals(2, v.getQty());
		assertNull(v.getCostTotal());
		assertEquals(Arrays.asList(2_500_000L, null), v.getBuys().stream().map(HoldingBuy::getUnitCost).collect(Collectors.toList()));
	}

	/** Of two hilts and two blades one pair became a godsword that was sold: one of each is left, and no godsword. */
	@Test
	public void partsUsedInARecipeAreGone()
	{
		scenes.trade(NOVITAS, HILT, true, 2, 2, 13_800_000, 6 * DAY);
		scenes.trade(NOVITAS, BLADE, true, 2, 2, 610_000, 6 * DAY - HOUR);
		String sale = scenes.trade(NOVITAS, AGS, false, 1, 1, 15_190_000, 3 * DAY);
		scenes.decide(NOVITAS, AGS, d -> d.op(DecisionOp.RECIPE).ref("f:" + sale + ":0").from(0L).to(1L).pinned(true).tree(RecipeNode.builder()
			.itemId(AGS).qty(1L).child(RecipeNode.builder().itemId(HILT).qty(1L).build()).child(RecipeNode.builder().itemId(BLADE).qty(1L).build()).build()));
		assertEquals(1, row(HILT, MoveTarget.FLIP).getQty());
		assertEquals(Long.valueOf(13_800_000), row(HILT, MoveTarget.FLIP).getCostTotal());
		assertEquals(1, row(BLADE, MoveTarget.FLIP).getQty());
		assertNull(row(AGS, MoveTarget.FLIP));
	}

	/** Each account has its own rows; hiding old profit hides no stock. */
	@Test
	public void twoAccountsAndHiddenHistory()
	{
		scenes.item(WHIP, "Abyssal whip", 70, 0, 0, 125_000, 130_000, MIN);
		scenes.trade(NOVITAS, WHIP, true, 2, 2, 100_000, 3 * DAY);
		scenes.trade(PAK_HEM, WHIP, true, 1, 1, 120_000, 2 * DAY);
		HoldingsSnapshot all = held(AccountScope.ALL);
		assertEquals(Arrays.asList("Novitas 2", "Pak hem 1"),
			all.getRows().stream().map(r -> r.getAccountName() + " " + r.getQty()).sorted().collect(Collectors.toList()));
		assertEquals(320_000, all.atCost());
		assertEquals(200_000, held(ONE).atCost());
		assertEquals(120_000, held(TWO).atCost());
		scenes.hidden.put(NOVITAS, NOW - DAY);
		assertEquals(320_000, held(AccountScope.ALL).atCost());
	}

	/** The same stock reads the same everywhere it shows. */
	@Test
	public void everyPageSaysTheSame() throws Exception
	{
		scenes.close();
		scenes = HoldingScenes.usual();
		source = scenes.source();
		for (AccountScope scope : Arrays.asList(ONE, TWO, AccountScope.ALL))
		{
			HoldingsSnapshot s = held(scope);
			ProfitSnapshot p = source.profit(scope, Period.THIS_WEEK, NOW);
			assertEquals(s.atCost(), p.getHoldingAtCost());
			assertEquals(s.ifSoldNow(), p.getHoldingIfSold());
			List<WatchRow> watched = source.trade(scope, NOW).getWatchlist();
			int compared = 0;
			for (int item : s.getRows().stream().filter(r -> r.getType() == MoveTarget.FLIP).mapToInt(HoldingRow::getItemId).distinct().toArray())
			{
				List<HoldingRow> rows = s.getRows().stream().filter(r -> r.getItemId() == item && r.getType() == MoveTarget.FLIP).collect(Collectors.toList());
				String what = scenes.name(item) + " " + scope;
				long qty = rows.stream().mapToLong(HoldingRow::getQty).sum();
				boolean known = rows.stream().allMatch(r -> r.getCostTotal() != null);
				Long avg = known ? Long.valueOf(rows.stream().mapToLong(HoldingRow::getCostTotal).sum() / qty) : null;
				Long gain = known && rows.get(0).gain() != null ? Long.valueOf(rows.stream().mapToLong(HoldingRow::gain).sum()) : null;
				ItemPageSnapshot page = source.item(scope, item, ItemQuery.all(Period.ALL), NOW);
				assertEquals(what, qty, page.getHeld());
				assertEquals(what, avg, page.getAvgCost());
				assertEquals(what, gain, page.getIfSoldNow());
				for (WatchRow w : watched.stream().filter(w -> w.getItemId() == item).collect(Collectors.toList()))
				{
					compared++;
					assertEquals(what, qty, w.getHeld());
					assertEquals(what, avg, w.getAvgCost());
					assertEquals(what, gain, w.getIfSoldNow());
				}
			}
			assertTrue("the watchlist has some of them", compared > 0);
		}
	}

	/** 2 of 3 whips to keep, the oldest: they leave the totals, and undo brings them back. Nothing of it is profit. */
	@Test
	public void movingAndUndoing()
	{
		scenes.item(WHIP, "Abyssal whip", 70, 0, 0, 125_000, 130_000, MIN);
		scenes.trade(NOVITAS, WHIP, true, 1, 1, 100_000, 3 * DAY);
		scenes.trade(NOVITAS, WHIP, true, 2, 2, 110_000, 2 * DAY);
		HoldingsSnapshot before = held(ONE);
		ActionResult r = source.move(ONE, row(WHIP, MoveTarget.FLIP).getKey(), MoveTarget.KEPT, 2, false);
		assertTrue(r.getMessage(), r.isOk());
		assertEquals("Moved 2 to Kept", r.getMessage());
		assertEquals(Long.valueOf(210_000), row(WHIP, MoveTarget.KEPT).getCostTotal());
		assertEquals(Long.valueOf(110_000), row(WHIP, MoveTarget.FLIP).getCostTotal());
		assertEquals(110_000, held(ONE).atCost());
		assertEquals(Long.valueOf(0), made());
		// and on, from where it is now, a second later: of two moves at the same moment either could be the last
		scenes.now.addAndGet(1000);
		ActionResult on = source.move(ONE, row(WHIP, MoveTarget.KEPT).getKey(), MoveTarget.INVEST, 1, false);
		assertTrue(on.isOk());
		assertEquals(Long.valueOf(100_000), row(WHIP, MoveTarget.INVEST).getCostTotal());
		on.getUndo().run();
		assertEquals(2, row(WHIP, MoveTarget.KEPT).getQty());
		r.getUndo().run();
		assertEquals(before, held(ONE));
		assertFalse("they aren't there", source.move(ONE, NOVITAS + ":" + BOW + ":flip", MoveTarget.KEPT, 1, false).isOk());
	}

	/** The clock stands still here: what was chosen second comes second, whatever its id. */
	@Test
	public void choicesOfOneMillisecondKeepTheirOrder()
	{
		for (int i = 0; i < 12; i++)
		{
			int item = 5_000 + i;
			scenes.trade(NOVITAS, item, true, 2, 2, 100_000, 3 * DAY);
			assertTrue(source.move(ONE, row(item, MoveTarget.FLIP).getKey(), MoveTarget.KEPT, 2, false).isOk());
			ActionResult on = source.move(ONE, row(item, MoveTarget.KEPT).getKey(), MoveTarget.INVEST, 2, false);
			assertEquals("item " + i, 2, row(item, MoveTarget.INVEST).getQty());
			on.getUndo().run();
			assertEquals("undone, item " + i, 2, row(item, MoveTarget.KEPT).getQty());
		}
	}

	/** The PC's clock was set back between the two. */
	@Test
	public void aChoiceAfterTheClockWasSetBackIsStillLater()
	{
		String bought = scenes.trade(NOVITAS, WHIP, true, 2, 2, 100_000, 3 * DAY);
		assertTrue(source.move(ONE, row(WHIP, MoveTarget.FLIP).getKey(), MoveTarget.KEPT, 2, false).isOk());
		String lot = "f:" + bought + ":0";
		scenes.decide(NOVITAS, WHIP, d -> d.op(DecisionOp.MOVE).ref(lot).from(0L).to(2L).pool(com.flippingutilities.v2.model.Pool.MERCH)
			.madeAt(NOW - HOUR));
		assertEquals(2, row(WHIP, MoveTarget.INVEST).getQty());
	}

	/** "New buys too": the next buy goes there as well, until it is undone. */
	@Test
	public void newBuysFollow()
	{
		scenes.trade(NOVITAS, WHIP, true, 1, 1, 100_000, 3 * DAY);
		ActionResult r = source.move(ONE, row(WHIP, MoveTarget.FLIP).getKey(), MoveTarget.INVEST, 1, true);
		assertEquals("Moved 1 to Investments, new buys too", r.getMessage());
		scenes.trade(NOVITAS, WHIP, true, 4, 4, 105_000, -HOUR);
		assertEquals(5, row(WHIP, MoveTarget.INVEST).getQty());
		assertNull(row(WHIP, MoveTarget.FLIP));
		r.getUndo().run();
		assertEquals("all back to flips", 5, row(WHIP, MoveTarget.FLIP).getQty());
		assertNull(row(WHIP, MoveTarget.INVEST));
	}

	/** Gone as a loss costs what the oldest cost; gone without a profit change costs nothing. Both can be undone. */
	@Test
	public void markingAsGone()
	{
		scenes.trade(NOVITAS, WHIP, true, 1, 1, 100_000, 3 * DAY);
		scenes.trade(NOVITAS, WHIP, true, 2, 2, 110_000, 2 * DAY);
		HoldingRow r = row(WHIP, MoveTarget.FLIP);
		ActionResult lost = source.markGone(ONE, r.getKey(), 2, WriteoffMode.LOSS);
		assertTrue(lost.getMessage(), lost.isOk());
		assertEquals("as the button said", -r.costOfOldest(2), (long) made());
		assertEquals(-210_000, (long) made());
		assertEquals(1, row(WHIP, MoveTarget.FLIP).getQty());
		lost.getUndo().run();
		assertEquals(0, (long) made());
		assertEquals(r, row(WHIP, MoveTarget.FLIP));
		ActionResult closed = source.markGone(ONE, r.getKey(), 3, WriteoffMode.CLOSE);
		assertEquals(0, (long) made());
		assertNull(row(WHIP, MoveTarget.FLIP));
		closed.getUndo().run();
		assertEquals(r, row(WHIP, MoveTarget.FLIP));
	}

	/** An offer that filled in parts is one buy; what is kept isn't for sale, so it is in no total of everything. */
	@Test
	public void typesAndTheirTotals()
	{
		scenes.item(WHIP, "Abyssal whip", 70, 0, 0, 125_000, 130_000, MIN);
		scenes.item(BOW, "Twisted bow", 8, 0, 0, 1_470_000_000L, 1_500_000_000L, 9 * HOUR);
		scenes.trade(NOVITAS, WHIP, true, 2, 2, 100_000, 31 * DAY);
		scenes.pool(NOVITAS, BOW, scenes.trade(NOVITAS, BOW, true, 1, 1, 1_400_000_000L, 100 * DAY), 1, Pool.PERSONAL);
		HoldingsSnapshot s = held(ONE);
		assertEquals(200_000, s.atCost());
		assertEquals(1_400_000_000L, s.atCost(MoveTarget.KEPT));
		assertEquals("tax stops at 5M", Long.valueOf(95_000_000), s.ifSoldNow(MoveTarget.KEPT));
		assertTrue("forgotten?", row(WHIP, MoveTarget.FLIP).isStuck());
		assertTrue(row(BOW, MoveTarget.KEPT).isLongHeld());
		assertFalse("that is what it is for", row(BOW, MoveTarget.KEPT).isStuck());
		assertEquals(Arrays.asList(BOW, WHIP), s.getRows().stream().sorted(HoldingSort.BIGGEST.order).map(HoldingRow::getItemId).collect(Collectors.toList()));
		assertEquals(Arrays.asList(WHIP, BOW), s.getRows().stream().sorted(HoldingSort.LOSS.order).map(HoldingRow::getItemId).collect(Collectors.toList()));
	}

	/** Nothing held is an answer; an account that isn't upgraded yet has none. */
	@Test
	public void emptyIsNotUnknown()
	{
		assertTrue(held(ONE).isReady());
		assertEquals(Collections.emptyList(), held(ONE).getRows());
		assertFalse(source.holdings(AccountScope.of("1"), NOW).isReady());
	}

	/** What the search says of an item is what its page says. */
	@Test
	public void theSearchKnowsWhatWasMade()
	{
		scenes.trade(NOVITAS, WHIP, true, 3, 3, 100_000, 60 * DAY);
		scenes.trade(NOVITAS, WHIP, false, 1, 1, 120_000, 50 * DAY);
		scenes.trade(NOVITAS, WHIP, false, 1, 1, 130_000, DAY);
		assertEquals("[17600 + 27400]", Long.valueOf(45_000), source.traded(ONE).get(0).getProfit());
		assertEquals(1, source.traded(ONE).get(0).getHeld());
		assertEquals(source.item(ONE, WHIP, ItemQuery.all(Period.ALL), NOW).getMade(), source.traded(ONE).get(0).getProfit());
		scenes.hidden.put(NOVITAS, LocalDate.now(ItemScenes.ZONE).minusDays(10).atStartOfDay(ItemScenes.ZONE).toInstant().toEpochMilli());
		assertEquals("without what is hidden", Long.valueOf(27_400), source.traded(ONE).get(0).getProfit());
	}
}
