package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Offers;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Sales;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.SwapPreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The item page's figures over trades small enough to work out by hand ({@link ItemScenes}). The sales tax is 2% of the
 * price, rounded down, per unit.
 */
public class ItemPageTest
{
	private static final AccountScope ONE = AccountScope.of(ItemScenes.NOVITAS), TWO = AccountScope.of(ItemScenes.PAK_HEM);
	/** An item only this test trades. */
	private static final int PLANK = 30_100;

	private static ItemScenes scenes;
	private static LedgerSidebarSource source;

	@BeforeClass
	public static void open() throws Exception
	{
		scenes = ItemScenes.open();
		source = scenes.source();
	}

	@AfterClass
	public static void close()
	{
		scenes.close();
	}

	private static ItemPageSnapshot page(AccountScope scope, int item)
	{
		return source.item(scope, item, ItemQuery.all(Period.ALL), ItemScenes.NOW);
	}

	private static ItemPageSnapshot page(int item, Period period)
	{
		return source.item(ONE, item, ItemQuery.all(period), ItemScenes.NOW);
	}

	private static List<HistoryEntry> rows(ItemPageSnapshot s, HistoryKind kind)
	{
		return s.entries().stream().filter(e -> e.getKind() == kind).collect(Collectors.toList());
	}

	private static HistoryEntry only(ItemPageSnapshot s, HistoryKind kind)
	{
		List<HistoryEntry> r = rows(s, kind);
		assertEquals(kind + " of " + s.entries(), 1, r.size());
		return r.get(0);
	}

	private static long net(long price)
	{
		return price - price * 2 / 100;
	}

	/** 10 bought at 1.8M, 4 sold at 1.741M: 1,706,180 each after tax, so 93,820 lost on each; 6 left. */
	@Test
	public void partlySoldAtALoss()
	{
		ItemPageSnapshot s = page(ONE, ItemScenes.WHIP);
		assertEquals(new Sales(4, 7_200_000, 6_964_000, -375_280), s.getSales());
		assertEquals(Long.valueOf(-93_820), s.getSales().profitEach());
		assertEquals(-0.052, s.getSales().roi(), 0.001);
		assertEquals(Long.valueOf(-375_280), s.getMade());
		assertEquals(6, s.getHeld());
		assertEquals(Long.valueOf(1_800_000), s.getAvgCost());
		assertEquals("sold at 1.752M now", Long.valueOf(6 * (net(1_752_000) - 1_800_000)), s.getIfSoldNow());
		assertEquals(new Offers(1, 10, 18_000_000), s.getBought());
		assertEquals(new Offers(1, 4, 6_964_000), s.getSold());
		assertEquals("6 bought", only(s, HistoryKind.HOLDING).getQtyText());
		assertEquals(Integer.valueOf(0), s.getLimitUsed());
		assertEquals("3 bought 1h46 ago", Integer.valueOf(3), page(ONE, ItemScenes.AGS).getLimitUsed());
	}

	/** The other account sold 5 at 1.762M that cost 1.7M: 26,760 each. */
	@Test
	public void twoAccounts()
	{
		ItemPageSnapshot other = page(TWO, ItemScenes.WHIP);
		assertEquals(Long.valueOf(133_800), other.getMade());
		assertNull("the account playing isn't this one", other.getLimitUsed());
		assertEquals(Integer.valueOf(70), other.getLimit());

		ItemPageSnapshot all = page(AccountScope.ALL, ItemScenes.WHIP);
		assertEquals(Long.valueOf(133_800 - 375_280), all.getMade());
		assertEquals(new Sales(9, 15_700_000, 15_774_000, -241_480), all.getSales());
		assertEquals("Novitas", all.getLimitPlayer());
		assertEquals(Arrays.asList("Novitas", "Pak hem"),
			rows(all, HistoryKind.FLIP).stream().map(HistoryEntry::getAccountName).collect(Collectors.toList()));
	}

	/** 13.8M + 610K of parts, sold at 15.19M: 476,200. It counts for what was made, and the parts only say where they went. */
	@Test
	public void aRecipeCountsOnceOnThePageOfWhatItMade()
	{
		HistoryEntry made = only(page(ONE, ItemScenes.AGS), HistoryKind.RECIPE);
		assertEquals(Long.valueOf(476_200), made.getProfit());
		assertEquals("14.41M -> 15.19M", made.getDetail());
		for (int part : new int[]{ItemScenes.HILT, ItemScenes.BLADE})
		{
			ItemPageSnapshot s = page(ONE, part);
			assertNull(s.getMade());
			assertEquals(Sales.NONE, s.getSales());
			HistoryEntry used = only(s, HistoryKind.USED);
			assertNull(used.getProfit());
			assertEquals("1 used", used.getQtyText());
			assertEquals("for Armadyl godsword", used.getDetail());
		}
	}

	/** A godsword sold at 15.31M without a known buy, and a hilt and a blade of 14.41M that were there: 593,800 of profit. */
	@Test
	public void aSaleWithoutABuyCanBeMadeFromParts()
	{
		ItemPageSnapshot before = page(ONE, ItemScenes.AGS);
		HistoryEntry unknown = only(before, HistoryKind.MISSING_BUY);
		assertTrue(unknown.isMakeable());
		List<TradeChoice> recipes = source.recipesOf(ONE, ItemScenes.AGS, unknown.getKey());
		assertEquals(1, recipes.size());
		String recipe = recipes.get(0).getKey();
		ChangePreview p = source.previewMakeFrom(ItemScenes.AGS, recipe);
		assertEquals("unknown to 14.41M", line(p, "Cost each"));
		assertEquals("unknown to +593K", line(p, "Profit"));
		assertEquals("-1", line(p, "Sold without a known buy"));
		assertEquals("a preview changes nothing", before.getMade(), page(ONE, ItemScenes.AGS).getMade());

		ActionResult r = source.makeFrom(ItemScenes.AGS, recipe);
		assertTrue(r.getMessage(), r.isOk());
		ItemPageSnapshot after = page(ONE, ItemScenes.AGS);
		assertEquals(before.getMade() + 593_800, after.getMade().longValue());
		assertEquals(2, rows(after, HistoryKind.RECIPE).size());
		assertTrue(rows(after, HistoryKind.MISSING_BUY).isEmpty());
		assertEquals("both hilts are used", 0, page(ONE, ItemScenes.HILT).getHeld());

		r.getUndo().run();
		assertEquals(before.getMade(), page(ONE, ItemScenes.AGS).getMade());
		assertEquals(1, page(ONE, ItemScenes.HILT).getHeld());
	}

	@Test
	public void aDeletedTradeIsListedAndCountsNowhere()
	{
		ItemPageSnapshot s = page(ONE, ItemScenes.AGS);
		assertEquals("1 sold", only(s, HistoryKind.DELETED).getQtyText());
		assertTrue("not on the chart", s.getFills().stream().noneMatch(f -> f.getUnitPrice() == 15_050_000));
		ItemPageSnapshot offers = source.item(ONE, ItemScenes.AGS, ItemQuery.all(Period.ALL).toBuilder().offers(true).build(), ItemScenes.NOW);
		assertTrue("not in the offers", offers.entries().stream().noneMatch(e -> e.getDetail().equals("15.05M")));
		assertEquals(offers.getBought().getCount() + offers.getSold().getCount(), offers.entries().size());
	}

	/** What is kept isn't there to flip; the sale without a buy is asked about, not counted. */
	@Test
	public void keptAndUnknown()
	{
		ItemPageSnapshot s = page(ONE, ItemScenes.AGS);
		assertEquals(2, s.getHeld());
		assertEquals(Long.valueOf(14_650_000), s.getAvgCost());
		assertEquals(Long.valueOf(2 * (net(15_210_000) - 14_650_000)), s.getIfSoldNow());
		assertEquals(Long.valueOf(1), s.getHeldByType().get(MoveTarget.KEPT));
		HistoryEntry unknown = only(s, HistoryKind.MISSING_BUY);
		assertNull(unknown.getProfit());
		long flips = net(15_160_000) - 14_650_000 + net(14_900_000) - 14_980_000 + 2 * (net(15_200_000) - 14_420_000) + 476_200;
		for (int i = 0; i < 14; i++)
		{
			long price = 14_300_000 + (i * 37 % 11) * 40_000L;
			flips += (1 + i % 3) * (net(price + (i % 5 == 3 ? 90_000 : 520_000 + (i * 53 % 7) * 35_000L)) - price);
		}
		assertEquals(Long.valueOf(flips), s.getMade());
		assertEquals("the latest", new Sales(1, 14_650_000, 15_160_000, 206_800), s.getLastFlip());
	}

	@Test
	public void neverTradedAndNothingInThePeriod()
	{
		ItemPageSnapshot never = page(ONE, ItemScenes.TENTACLE);
		assertNull(never.getLastTradedAt());
		assertNull(never.getMade());
		assertTrue(never.getGroups().isEmpty());

		ItemPageSnapshot today = page(ItemScenes.PAGE, Period.TODAY);
		assertTrue(today.getGroups().isEmpty());
		assertEquals(Sales.NONE, today.getSales());
		assertEquals("sold 8 days ago", Long.valueOf(ItemScenes.NOW - 8 * ItemScenes.DAY), today.getLastTradedAt());
		assertEquals("the last flip is known whatever the period", Long.valueOf(500 * (net(4_390) - 4_200)), Long.valueOf(today.getLastFlip().getProfit()));
	}

	/** Item by item the same as the Profit tab, for every period, whoever is shown. */
	@Test
	public void theSameAsTheProfitTab()
	{
		for (AccountScope scope : Arrays.asList(ONE, TWO, AccountScope.ALL))
		{
			for (Period p : Arrays.asList(Period.ALL, Period.LAST_30D, Period.THIS_WEEK, Period.TODAY))
			{
				Map<Integer, Long> tab = new HashMap<>();
				ProfitSnapshot profit = source.profit(scope, p, ItemScenes.NOW);
				profit.getItems().forEach(r -> tab.merge(r.getItemId(), r.getProfit(), Long::sum));
				profit.getRecipes().forEach(r -> tab.merge(r.getItemId(), r.getProfit(), Long::sum));
				for (int item : new int[]{ItemScenes.AGS, ItemScenes.WHIP, ItemScenes.NATURE, ItemScenes.BOW, ItemScenes.HILT, ItemScenes.BLADE, ItemScenes.PAGE})
				{
					ItemPageSnapshot s = source.item(scope, item, ItemQuery.all(p), ItemScenes.NOW);
					assertEquals(scope + " " + p + " " + item, tab.getOrDefault(item, 0L), Long.valueOf(s.getMade() == null ? 0 : s.getMade()));
					long groups = s.getGroups().stream().mapToLong(g -> g.getProfit() == null ? 0 : g.getProfit()).sum();
					assertEquals("the parts of the list add up", s.getMade() == null ? 0 : s.getMade(), groups);
				}
			}
		}
	}

	/** 700 flips: a few rows are made, the totals are of everything, and the page asks again without reading it again. */
	@Test
	public void aLongHistoryIsReadOnce()
	{
		ItemQuery first = ItemQuery.builder().period(Period.ALL).build();
		ItemPageSnapshot s = source.item(ONE, ItemScenes.NATURE, first, ItemScenes.NOW);
		assertEquals(700, s.getKindCounts().get(HistoryKind.FLIP).intValue());
		assertTrue(s.entries().size() + " rows", s.entries().size() <= ItemQuery.GROUP_ROWS);
		assertEquals(701, s.getGroups().stream().mapToInt(HistoryGroup::getCount).sum());
		long profit = 0;
		for (int i = 0; i < 700; i++)
		{
			long price = 100 + (i * 7 % 23);
			profit += 9_000 * (net(price + 3 + i % 6) - price);
		}
		assertEquals(Long.valueOf(profit), s.getMade());
		long t = System.nanoTime();
		for (int i = 0; i < 50; i++)
		{
			source.item(ONE, ItemScenes.NATURE, first, ItemScenes.NOW);
		}
		long each = (System.nanoTime() - t) / 50 / 1_000_000;
		assertTrue(each + " ms a refresh", each < 100);

		HistoryGroup month = s.getGroups().get(s.getGroups().size() - 2);
		assertFalse(month.isOpen());
		HistoryGroup opened = source.item(ONE, ItemScenes.NATURE, first.toBuilder().open(Collections.singletonMap(month.getKey(), true)).build(),
			ItemScenes.NOW).getGroups().stream().filter(g -> g.getKey().equals(month.getKey())).findFirst().get();
		assertEquals(ItemQuery.GROUP_ROWS, opened.getEntries().size());
		assertEquals(month.getCount() - ItemQuery.GROUP_ROWS, opened.more());
		assertEquals("a total of all of it, shown or not", month.getProfit(), opened.getProfit());
	}

	private static String line(ChangePreview p, String what)
	{
		return p.getLines().stream().filter(l -> l.getLabel().equals(what)).findFirst()
			.map(l -> (l.getBefore() == null ? "" : l.getBefore() + " to ") + l.getAfter()).orElse(null);
	}

	/**
	 * 6 bought at 1M and sold at 1.1M, then 5 bought at 1.2M: against the later buy 5 of them lose 122,000 each, the sixth
	 * waits for a buy, and the 6 of before are yours to keep: that is what selling first means.
	 */
	@Test
	public void changingThePairingSaysWhatHappens()
	{
		String bought = scenes.trade(ItemScenes.NOVITAS, PLANK, true, 6, 6, 1_000_000, 5 * ItemScenes.HOUR);
		scenes.trade(ItemScenes.NOVITAS, PLANK, false, 6, 6, 1_100_000, 4 * ItemScenes.HOUR);
		scenes.trade(ItemScenes.NOVITAS, PLANK, true, 5, 5, 1_200_000, 3 * ItemScenes.HOUR);
		for (AccountScope scope : Arrays.asList(ONE, AccountScope.ALL))
		{
			ItemPageSnapshot before = page(scope, PLANK);
			assertEquals(bought, Long.valueOf(468_000), before.getMade());
			HistoryEntry sale = only(before, HistoryKind.FLIP);
			assertTrue(sale.isSwappable());

			SwapPreview p = source.previewSwap(scope, PLANK, sale.getKey());
			assertFalse(p.isReverseNow());
			assertTrue(p.getSaleText(), p.getSaleText().startsWith("6 sold at 1.100M"));
			assertEquals(new SwapPreview.Side("Bought before it, at 1.000M", 468_000L), p.getNow());
			assertEquals(new SwapPreview.Side("Bought after it, at 1.200M; 1 waits for your next buy", -610_000L), p.getThen());
			assertEquals(Collections.singletonList("The 6 you had bought at 1.000M move to {Kept}."), p.getEffects());

			ActionResult r = source.applySwap(scope, PLANK, sale.getKey());
			assertTrue(r.getMessage(), r.isOk());
			ItemPageSnapshot after = page(scope, PLANK);
			assertEquals(Long.valueOf(-610_000), after.getMade());
			assertEquals(0, after.getHeld());
			assertEquals(Long.valueOf(6), after.getHeldByType().get(MoveTarget.KEPT));
			List<HistoryEntry> reverse = rows(after, HistoryKind.REVERSE);
			assertEquals(reverse.toString(), 2, reverse.size());
			HistoryEntry waits = reverse.stream().filter(e -> e.getProfit() == null).findFirst().get();
			assertEquals("1 sold at 1.100M, waits for a buy", waits.getQtyText() + " at " + waits.getDetail() + ", " + waits.getSideText());
			SwapPreview back = source.previewSwap(scope, PLANK, reverse.stream().filter(e -> e.getProfit() != null).findFirst().get().getKey());
			assertTrue(back.isReverseNow());

			r.getUndo().run();
			assertEquals(before.getMade(), page(scope, PLANK).getMade());
			assertEquals(before.getHeld(), page(scope, PLANK).getHeld());
		}
	}

	/** The row is the same one after some of them sold: opened, it stays open. */
	@Test
	public void aHeldRowKeepsItsKeyWhileItSells()
	{
		int item = 2353;
		scenes.trade(ItemScenes.NOVITAS, item, true, 10, 10, 1_000, 5 * ItemScenes.HOUR);
		HistoryEntry before = only(page(ONE, item), HistoryKind.HOLDING);
		scenes.trade(ItemScenes.NOVITAS, item, false, 3, 3, 1_100, 4 * ItemScenes.HOUR);
		HistoryEntry after = only(page(ONE, item), HistoryKind.HOLDING);
		assertEquals("7 bought", after.getQtyText());
		assertEquals(before.getKey(), after.getKey());
		assertEquals(1, source.tradesOf(ONE, item, after.getKey()).size());
	}
}
