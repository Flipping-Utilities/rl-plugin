package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The Profit tab's figures over a ledger small enough to work out by hand (each expected number says how). The player is in
 * Toronto and it is Friday 11 December 2026, 09:40 there: midnight, the week and the year begin five hours after UTC's.
 */
public class ProfitFiguresTest extends MultiClientFixture
{
	private static final String A = "9801", B = "9802";
	private static final AccountScope MAIN = AccountScope.of(A), ALT = AccountScope.of(B), BOTH = AccountScope.ALL;
	private static final ZoneId ZONE = ZoneId.of("America/Toronto");
	/** Items the seeded 1.x files don't have. */
	private static final int PLATE = 30_001, BOW = 30_002, ARROW = 30_003, HILT = 30_004, BLADE = 30_005, SWORD = 30_006,
		LOST = 30_007, BOND = 30_008, GEM = 30_009, RUNE = 30_010;

	/** Partly sold: 4 of 10 at 110,000 (tax 2,200 each) that cost 100,000: 4 x 7,800. */
	private static final long PLATE_PROFIT = 31_200, PLATE_TAX = 8_800;
	/** Bought at 23:50, sold at 00:10: 10.5M - 210K tax - 10M. */
	private static final long BOW_PROFIT = 290_000, BOW_TAX = 210_000;
	/** A loss: 100 x (900 - 18 tax - 1,000). */
	private static final long ARROW_PROFIT = -11_800, ARROW_TAX = 1_800;
	/** A recipe: 3.5M - 70K tax - (2M + 1M of parts). */
	private static final long SWORD_PROFIT = 430_000, SWORD_TAX = 70_000;
	private static final long TODAY = BOW_PROFIT + ARROW_PROFIT + SWORD_PROFIT;
	/** The alt: 120,000 - 2,400 tax - 100,000. */
	private static final long ALT_PROFIT = 17_600;

	private final Map<String, Long> hidden = new HashMap<>();
	private Client c;
	private LedgerSidebarSource s;

	private static long at(int month, int day, int hour, int minute)
	{
		return LocalDateTime.of(2026, month, day, hour, minute).atZone(ZONE).toInstant().toEpochMilli();
	}

	private LedgerSidebarSource source(Client c)
	{
		return new LedgerSidebarSource(() -> c.rt, new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return hidden.get(accountId);
			}

			@Override
			public void setHiddenBefore(String accountId, Long ms)
			{
				hidden.put(accountId, ms);
			}

			@Override
			public ZoneId zone()
			{
				return ZONE;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}
		}, LedgerSidebarSource.NO_LIVE, new AccountDirectory(() -> c.rt), id -> "Item " + id);
	}

	/** An offer, recorded in one part per {@code fills}, an hour apart. */
	private void trade(String account, String id, int item, boolean buy, long each, long at, long... fills)
	{
		List<LedgerRecord> lines = new ArrayList<>();
		long total = LongStream.of(fills).sum();
		long qty = 0;
		for (int i = 0; i < fills.length; i++)
		{
			long t = at + i * 3_600_000L;
			qty += fills[i];
			lines.add(TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).slot(0).offerPrice(each).totalQty(total)
				.filledQty(qty).spent(qty * each).state(qty == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(at - 1000)
				.updatedAt(t).source("plugin").build());
			lines.add(FillRecord.builder().tradeId(id).seq(i).account(account).itemId(item).buy(buy).qty(fills[i])
				.spent(fills[i] * each).atMin(t).atMax(t).quality(Quality.LIVE).build());
		}
		c.rt.engine().append(account, lines).join();
	}

	/** Two accounts that come from 1.x with nothing in this week, and the trades worked out above. */
	private void begin() throws Exception
	{
		String a = seed(801, 0, A), b = seed(802, 0, B);
		c = client();
		awaitUpgraded(c, a);
		awaitUpgraded(c, b);
		s = source(c);
		trade(A, "p1", PLATE, true, 100_000, at(12, 10, 10, 0), 10);
		// one offer over three hours: three parts, one flip
		trade(A, "p2", PLATE, false, 110_000, at(12, 10, 11, 0), 1, 2, 1);
		trade(A, "b1", BOW, true, 10_000_000, at(12, 10, 23, 50), 1);
		trade(A, "b2", BOW, false, 10_500_000, at(12, 11, 0, 10), 1);
		trade(A, "a1", ARROW, true, 1_000, at(12, 11, 1, 0), 100);
		trade(A, "a2", ARROW, false, 900, at(12, 11, 2, 0), 100);
		trade(A, "h", HILT, true, 2_000_000, at(12, 11, 3, 0), 1);
		trade(A, "l", BLADE, true, 1_000_000, at(12, 11, 3, 1), 1);
		trade(A, "sw", SWORD, false, 3_500_000, at(12, 11, 4, 0), 1);
		RecipeNode tree = RecipeNode.builder().itemId(SWORD).qty(1L).child(RecipeNode.builder().itemId(HILT).qty(1L).build())
			.child(RecipeNode.builder().itemId(BLADE).qty(1L).build()).build();
		c.rt.engine().apply(A, DecisionRecord.builder().id("made").account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE)
			.ref("f:sw:0").from(0L).to(1L).pinned(true).madeAt(now.get()).origin(Origin.USER).tree(tree).build(), SWORD).join();
		trade(A, "m", LOST, false, 5_000_000, at(12, 11, 5, 0), 1);
		trade(B, "x1", PLATE, true, 100_000, at(12, 11, 6, 0), 1);
		trade(B, "x2", PLATE, false, 120_000, at(12, 11, 7, 0), 1);
	}

	private ProfitSnapshot of(AccountScope scope, Period period)
	{
		ProfitSnapshot p = s.profit(scope, period, now.get());
		assertEquals("the bars add up", p.getProfit(), p.getBars().stream().mapToLong(ProfitBar::total).sum());
		assertEquals("the rows add up", p.getProfit(), rows(p).mapToLong(ProfitRow::getProfit).sum());
		assertEquals("their flips too", p.getFlips(), rows(p).mapToInt(ProfitRow::getFlips).sum());
		assertEquals("their tax too", p.getTax(), rows(p).mapToLong(ProfitRow::getTax).sum());
		for (int item : rows(p).mapToInt(ProfitRow::getItemId).distinct().toArray())
		{
			assertEquals("the page of item " + item + " says the same", rows(p).filter(r -> r.getItemId() == item).mapToLong(ProfitRow::getProfit).sum(),
				(long) s.item(scope, item, ItemQuery.all(period), now.get()).getMade());
		}
		return p;
	}

	private static Stream<ProfitRow> rows(ProfitSnapshot p)
	{
		return Stream.concat(p.getItems().stream(), p.getRecipes().stream());
	}

	private static ProfitRow row(List<ProfitRow> rows, int item)
	{
		return rows.stream().filter(r -> r.getItemId() == item).findFirst().orElse(null);
	}

	@Test
	public void todayByHand() throws Exception
	{
		begin();
		ProfitSnapshot p = of(MAIN, Period.TODAY);
		assertEquals("the bow bought before midnight counts when it sold", TODAY, p.getProfit());
		assertEquals("bow, arrows, sword", 3, p.getFlips());
		assertEquals(BOW_TAX + ARROW_TAX + SWORD_TAX, p.getTax());
		assertEquals("over 10M + 100K + 3M", TODAY / 13_100_000d, p.getRoi(), 1e-12);
		assertEquals("the sale without a buy", 1, p.getNotCounted());
		assertNull(row(p.getItems(), LOST));
		assertNull("only a session knows the hours played", p.getGpPerHour());

		assertEquals(2, p.getItems().size());
		assertEquals(ARROW_PROFIT, row(p.getItems(), ARROW).getProfit());
		assertEquals(100, row(p.getItems(), ARROW).getQty());
		assertEquals(-0.118, row(p.getItems(), ARROW).getRoi(), 1e-12);
		assertEquals(at(12, 11, 2, 0), row(p.getItems(), ARROW).getLastAt());
		assertEquals(1, p.getRecipes().size());
		ProfitRow sword = p.getRecipes().get(0);
		assertEquals(SWORD, sword.getItemId());
		assertTrue(sword.isRecipe());
		assertEquals(SWORD_PROFIT, sword.getProfit());
		assertEquals(1, sword.getQty());
		assertEquals(SWORD_TAX, sword.getTax());

		// the whole day by the hour, what is to come empty
		assertEquals(24, p.getBars().size());
		assertEquals(LocalDate.of(2026, 12, 11).atStartOfDay(), p.getBars().get(0).getStart());
		assertEquals(BOW_PROFIT, p.getBars().get(0).getFlips());
		assertEquals(ARROW_PROFIT, p.getBars().get(2).getFlips());
		assertEquals(SWORD_PROFIT, p.getBars().get(4).getRecipes());
		assertEquals(0, p.getBars().get(4).getFlips());
		assertFalse("09:00, now", p.getBars().get(9).isFuture());
		assertTrue(p.getBars().get(10).isFuture());
	}

	@Test
	public void partlySoldStockCountsWhatWasSold() throws Exception
	{
		begin();
		ProfitSnapshot week = of(MAIN, Period.THIS_WEEK);
		assertEquals(PLATE_PROFIT + TODAY, week.getProfit());
		ProfitRow plate = row(week.getItems(), PLATE);
		assertEquals("4 of 10", PLATE_PROFIT, plate.getProfit());
		assertEquals("one offer, though it took hours", 1, plate.getFlips());
		assertEquals(4, plate.getQty());
		assertEquals(PLATE_TAX, plate.getTax());
		assertEquals(0.078, plate.getRoi(), 1e-12);
		assertEquals(4, week.getFlips());
		assertEquals("6 at 100,000", 600_000, week.getHoldingAtCost());
		assertEquals("Monday to Sunday", 7, week.getBars().size());
		assertEquals(LocalDate.of(2026, 12, 7).atStartOfDay(), week.getBars().get(0).getStart());
		assertEquals(PLATE_PROFIT, week.getBars().get(3).getFlips());
		assertTrue(week.getBars().get(5).isFuture());
	}

	@Test
	public void twoAccounts() throws Exception
	{
		begin();
		assertEquals(ALT_PROFIT, of(ALT, Period.TODAY).getProfit());
		ProfitSnapshot p = of(BOTH, Period.THIS_WEEK);
		assertEquals(PLATE_PROFIT + TODAY + ALT_PROFIT, p.getProfit());
		assertEquals(5, p.getFlips());
		assertNull("both traded it", row(p.getItems(), PLATE).getAccountName());
		assertEquals(2, row(p.getItems(), PLATE).getFlips());
		assertEquals("one did", s.accounts().stream().filter(x -> x.getId().equals(A)).findFirst().get().getDisplayName(),
			row(p.getItems(), BOW).getAccountName());
		assertNull("no need to say whose", row(of(MAIN, Period.TODAY).getItems(), BOW).getAccountName());
	}

	@Test
	public void aDeletedTradeIsNowhere() throws Exception
	{
		begin();
		ProfitSnapshot before = of(MAIN, Period.TODAY);
		String row = s.item(MAIN, BOW, ItemQuery.all(Period.ALL), now.get()).entries().stream()
			.filter(e -> e.getKind() == HistoryKind.FLIP).findFirst().get().getKey();
		String sale = s.tradesOf(MAIN, BOW, row).stream().filter(x -> x.getText().startsWith("Sold")).findFirst().get().getKey();
		ActionResult r = s.takeBack(BOW, sale);
		assertTrue(r.getMessage(), r.isOk());
		ProfitSnapshot p = of(MAIN, Period.TODAY);
		assertEquals(TODAY - BOW_PROFIT, p.getProfit());
		assertEquals(2, p.getFlips());
		assertEquals(ARROW_TAX + SWORD_TAX, p.getTax());
		assertNull(row(p.getItems(), BOW));
		assertEquals("the bow is held again", 10_600_000, p.getHoldingAtCost());
		r.getUndo().run();
		assertEquals(before, of(MAIN, Period.TODAY));
	}

	/** 1.x had these ("Past hour", "-36h"). It is 09:40. */
	@Test
	public void theLastHours() throws Exception
	{
		begin();
		assertEquals("since 08:40", 0, of(BOTH, Period.lastHours(1)).getProfit());
		assertTrue(of(BOTH, Period.lastHours(1)).getBars().isEmpty());
		assertEquals("since 05:40: the alt at 07:00", ALT_PROFIT, of(BOTH, Period.lastHours(4)).getProfit());
		assertEquals("since 21:40", TODAY, of(MAIN, Period.parse("-12h")).getProfit());
		// since 21:40 two evenings ago
		assertEquals(PLATE_PROFIT + TODAY, of(MAIN, Period.parse("36h")).getProfit());
		assertEquals("a quarter of an hour each", 17, of(BOTH, Period.lastHours(4)).getBars().size());
		assertEquals("an hour each", 37, of(MAIN, Period.lastHours(36)).getBars().size());
	}

	/** The year begins at the player's midnight, though that month is no longer in memory. */
	@Test
	public void theYearBeginsAtMidnightHere() throws Exception
	{
		begin();
		// 31 December, 23:35 and 1 January, 00:20 (both on 1 January in UTC): 2M - 40K tax - 1M; 1.5M - 30K tax - 1M
		trade(A, "g1", GEM, true, 1_000_000, at(1, 1, 0, 0) - 3_600_000L, 1);
		trade(A, "g2", GEM, false, 2_000_000, at(1, 1, 0, 0) - 25 * 60_000L, 1);
		trade(A, "g3", GEM, true, 1_000_000, at(1, 1, 0, 10), 1);
		trade(A, "g4", GEM, false, 1_500_000, at(1, 1, 0, 20), 1);
		ProfitSnapshot year = of(MAIN, Period.of(Period.Kind.THIS_YEAR));
		assertEquals(470_000 + PLATE_PROFIT + TODAY, year.getProfit());
		assertEquals(12, year.getBars().size());
		assertEquals(470_000, year.getBars().get(0).getFlips());
		assertEquals("December isn't over", LocalDate.of(2026, 12, 1).atStartOfDay(), year.getBars().get(11).getStart());
		assertEquals("asked again, the old month kept", year, of(MAIN, Period.of(Period.Kind.THIS_YEAR)));
		LocalDate eve = LocalDate.of(2025, 12, 31);
		assertEquals(960_000, of(MAIN, Period.custom(eve, eve)).getProfit());

		// and an old month that changes is read again
		trade(A, "g5", BOND, true, 100, at(1, 1, 1, 0), 1);
		trade(A, "g6", BOND, false, 1_100, at(1, 1, 2, 0), 1);
		assertEquals("1,100 - 22 tax - 100", 978, of(MAIN, Period.of(Period.Kind.THIS_YEAR)).getProfit() - year.getProfit());
	}

	/** Old sales can be in memory without the transactions that pay for them: one missing buy doesn't make those missing too. */
	@Test
	public void onlySalesWithoutABuyAreNotCounted() throws Exception
	{
		begin();
		trade(A, "o1", GEM, true, 1_000, at(3, 1, 10, 0), 5);
		trade(A, "o2", GEM, false, 1_200, at(3, 2, 10, 0), 2, 3);
		// one part in the last old month, the others in the first recent one (midnight UTC is 20:00 here)
		trade(A, "o3", GEM, true, 1_000, at(10, 31, 10, 0), 4);
		trade(A, "o4", GEM, false, 1_200, at(10, 31, 18, 30), 1, 1, 1, 1);
		trade(A, "o5", GEM, false, 1_300, at(12, 11, 9, 0), 2);
		assertEquals("5M, and the last of these", 2, of(MAIN, Period.of(Period.Kind.THIS_YEAR)).getNotCounted());
		assertEquals(2, of(MAIN, Period.ALL).getNotCounted());
		assertEquals(1, of(MAIN, Period.lastHours(1)).getNotCounted());
	}

	/** A sale from Investments, and what it is made of. */
	@Test
	public void investmentsAndWhatIsHeld() throws Exception
	{
		begin();
		trade(A, "i1", BOND, true, 8_000_000, at(12, 9, 5, 0), 2);
		c.rt.engine().apply(A, DecisionRecord.builder().id("invest").account(A).type(DecisionType.EDIT).op(DecisionOp.MOVE).pool(Pool.MERCH)
			.ref("f:i1:0").from(0L).to(2L).pinned(true).madeAt(at(12, 11, 7, 0)).origin(Origin.USER).build(), BOND).join();
		// Investments are only sold from when the player says so
		c.rt.engine().append(A, Arrays.asList(PolicyRecord.builder().id("next").account(A).itemId(BOND).type(PolicyType.MERCH_NEXT)
			.count(1L).since(at(12, 11, 7, 30)).applyTo(ApplyTo.FUTURE).modifiedAt(now.get()).build())).join();
		trade(A, "i2", BOND, false, 9_000_000, at(12, 11, 8, 0), 1);
		ProfitSnapshot p = of(MAIN, Period.TODAY);
		long made = 9_000_000 - 180_000 - 8_000_000;
		assertEquals("9M - 180K tax - 8M", made, row(p.getItems(), BOND).getProfit());
		assertEquals(TODAY + made, p.getProfit());
		assertEquals(made, p.getBars().get(8).getInvestments());
		assertEquals(0, p.getBars().get(8).getFlips());
		assertEquals("what the Holdings page adds up", s.holdings(MAIN, now.get()).atCost(), p.getHoldingAtCost());
	}

	@Test
	public void hiddenHistoryIsHiddenInAllAccountsToo() throws Exception
	{
		begin();
		assertTrue(s.hideHistoryBefore(MAIN, LocalDate.of(2026, 12, 11)).isOk());
		assertEquals(TODAY, of(MAIN, Period.ALL).getProfit());
		ProfitSnapshot both = of(BOTH, Period.ALL);
		assertEquals("the main's from today, the alt's whole", TODAY + of(ALT, Period.ALL).getProfit(), both.getProfit());
		assertTrue(both.isHiddenDiffers());
		assertTrue(s.hideHistoryBefore(BOTH, LocalDate.of(2026, 12, 11)).isOk());
		both = of(BOTH, Period.ALL);
		assertEquals(TODAY + ALT_PROFIT, both.getProfit());
		assertFalse(both.isHiddenDiffers());
		assertEquals(Long.valueOf(at(12, 11, 0, 0)), both.getHiddenBeforeMs());
	}

	/** 5 x (1,200 - 24 tax - 1,000) in March, a recipe in May, an investment in July, and one sale from October into November. */
	private static final long MARCH = 880, MAY = SWORD_PROFIT, JULY = 9_000_000 - 180_000 - 8_000_000, OCTOBER = 4 * 176;

	private void oldMonths()
	{
		trade(A, "r1", RUNE, true, 1_000, at(3, 10, 10, 0), 5);
		trade(A, "r2", RUNE, false, 1_200, at(3, 12, 10, 0), 2, 3);
		trade(A, "h2", HILT, true, 2_000_000, at(5, 10, 3, 0), 1);
		trade(A, "l2", BLADE, true, 1_000_000, at(5, 10, 3, 1), 1);
		trade(A, "sw2", SWORD, false, 3_500_000, at(5, 10, 4, 0), 1);
		RecipeNode tree = RecipeNode.builder().itemId(SWORD).qty(1L).child(RecipeNode.builder().itemId(HILT).qty(1L).build())
			.child(RecipeNode.builder().itemId(BLADE).qty(1L).build()).build();
		c.rt.engine().apply(A, DecisionRecord.builder().id("made2").account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE)
			.ref("f:sw2:0").from(0L).to(1L).pinned(true).madeAt(at(5, 10, 5, 0)).origin(Origin.USER).tree(tree).build(), SWORD).join();
		trade(A, "i1", BOND, true, 8_000_000, at(7, 5, 5, 0), 2);
		c.rt.engine().apply(A, DecisionRecord.builder().id("invest").account(A).type(DecisionType.EDIT).op(DecisionOp.MOVE).pool(Pool.MERCH)
			.ref("f:i1:0").from(0L).to(2L).pinned(true).madeAt(at(7, 5, 7, 0)).origin(Origin.USER).build(), BOND).join();
		c.rt.engine().append(A, Arrays.asList(PolicyRecord.builder().id("next").account(A).itemId(BOND).type(PolicyType.MERCH_NEXT)
			.count(1L).since(at(7, 6, 0, 0)).applyTo(ApplyTo.FUTURE).modifiedAt(at(7, 6, 0, 0)).build())).join();
		trade(A, "i2", BOND, false, 9_000_000, at(7, 7, 8, 0), 1);
		// two parts in the last old month, two in the first recent one (midnight UTC is 20:00 here), all on 31 October
		trade(A, "o3", GEM, true, 1_000, at(10, 31, 10, 0), 4);
		trade(A, "o4", GEM, false, 1_200, at(10, 31, 18, 30), 1, 1, 1, 1);
		trade(B, "y1", RUNE, true, 10_000, at(3, 11, 10, 0), 1);
		trade(B, "y2", RUNE, false, 12_000, at(3, 11, 11, 0), 1);
	}

	/** {@link #of}, and again from what is kept. */
	private ProfitSnapshot twice(AccountScope scope, Period period)
	{
		ProfitSnapshot p = of(scope, period);
		assertEquals("asked again", p, of(scope, period));
		return p;
	}

	private static ProfitBar bar(ProfitSnapshot p, int month)
	{
		return p.getBars().stream().filter(b -> b.getStart().equals(LocalDate.of(2026, month, 1).atStartOfDay())).findFirst().get();
	}

	/** What is kept of old months has no items for the bars: every figure stays the same, in the list too. */
	@Test
	public void oldMonthsByHand() throws Exception
	{
		begin();
		oldMonths();
		long december = PLATE_PROFIT + TODAY;
		Period thisYear = Period.of(Period.Kind.THIS_YEAR);
		ProfitSnapshot year = twice(MAIN, thisYear);
		assertEquals(MARCH + MAY + JULY + OCTOBER + december, year.getProfit());
		assertEquals("rune, sword, bond, gem; plate, bow, arrows, sword", 8, year.getFlips());
		assertEquals(MARCH, bar(year, 3).getFlips());
		assertEquals(MAY, bar(year, 5).getRecipes());
		assertEquals(0, bar(year, 5).getFlips());
		assertEquals(JULY, bar(year, 7).getInvestments());
		assertEquals(0, bar(year, 7).getFlips());
		assertEquals(OCTOBER, bar(year, 10).getFlips());
		assertEquals(december, bar(year, 12).total());
		assertEquals(MARCH, row(year.getItems(), RUNE).getProfit());
		assertEquals("one offer in two months", 1, row(year.getItems(), GEM).getFlips());
		assertEquals(2 * SWORD_PROFIT, row(year.getRecipes(), SWORD).getProfit());

		assertEquals(december, twice(MAIN, Period.of(Period.Kind.THIS_MONTH)).getProfit());
		ProfitSnapshot range = twice(MAIN, Period.custom(LocalDate.of(2026, 3, 11), LocalDate.of(2026, 7, 31)));
		assertEquals(MARCH + MAY + JULY, range.getProfit());
		assertEquals(3, range.getFlips());

		ProfitSnapshot both = twice(BOTH, thisYear);
		assertEquals("12,000 - 240 tax - 10,000", 1_760 + ALT_PROFIT, both.getProfit() - year.getProfit());
		assertEquals(MARCH + 1_760, bar(both, 3).getFlips());
		assertNull("both traded it", row(both.getItems(), RUNE).getAccountName());

		ProfitSnapshot all = twice(MAIN, Period.ALL);
		assertEquals("in years, the 1.x trades are from 2020 on", ProfitBar.Unit.YEARS, all.getBars().get(0).getUnit());
		ProfitBar thatYear = bar(all, 1);
		assertEquals(year.getProfit(), thatYear.total());
		assertEquals(MAY + SWORD_PROFIT, thatYear.getRecipes());
		assertEquals(JULY, thatYear.getInvestments());
		twice(BOTH, Period.ALL);

		// an old trade is taken back, and put back
		String sold = s.item(MAIN, RUNE, ItemQuery.all(Period.ALL), now.get()).entries().stream()
			.filter(e -> e.getKind() == HistoryKind.FLIP).findFirst().get().getKey();
		String sale = s.tradesOf(MAIN, RUNE, sold).stream().filter(x -> x.getText().startsWith("Sold")).findFirst().get().getKey();
		ActionResult r = s.takeBack(RUNE, sale);
		assertTrue(r.getMessage(), r.isOk());
		ProfitSnapshot without = twice(MAIN, thisYear);
		assertEquals(year.getProfit() - MARCH, without.getProfit());
		assertEquals(0, bar(without, 3).total());
		assertNull(row(without.getItems(), RUNE));
		r.getUndo().run();
		assertEquals(year, twice(MAIN, thisYear));
		assertEquals(all, twice(MAIN, Period.ALL));

		// one account from April on, the other whole
		assertTrue(s.hideHistoryBefore(MAIN, LocalDate.of(2026, 4, 1)).isOk());
		assertEquals(year.getProfit() - MARCH, twice(MAIN, Period.ALL).getProfit());
		assertEquals(year.getProfit() - MARCH + of(ALT, Period.ALL).getProfit(), twice(BOTH, Period.ALL).getProfit());
	}

	/** A chart of years has some thousand items in every bar, which nobody reads: they stayed in memory for the session. */
	@Test
	public void barsAreKeptWithoutTheirItems() throws Exception
	{
		begin();
		oldMonths();
		OldTotals kept = new OldTotals();
		Map<Long, Set<String>> main = Collections.singletonMap(0L, Collections.singleton(A));
		// midnight UTC: months of the index
		TimeSpan march = new TimeSpan(Instant.parse("2026-03-01T00:00:00Z").toEpochMilli(), Instant.parse("2026-04-01T00:00:00Z").toEpochMilli());
		PeriodTotals whole = c.rt.engine().totals(Collections.singletonList(march), main.get(0L)).join().get(0);
		assertEquals(Collections.singleton(RUNE), whole.getByItem().keySet());
		for (int i = 0; i < 2; i++)
		{
			PeriodTotals bar = kept.since(c.rt.engine(), Collections.singletonList(march), 0, main).get(0);
			assertTrue(bar.getByItem().isEmpty());
			assertTrue(bar.getKindsByItem().isEmpty());
			assertTrue(bar.getAccountsByItem().isEmpty());
			assertTrue(bar.getLastByItem().isEmpty());
			assertEquals(whole.getTotal(), bar.getTotal());
			assertEquals(whole.getByKind(), bar.getByKind());
			assertEquals(whole.getInvestments(), bar.getInvestments());
			// the same span as a period's own: that one has its items, whichever was asked first
			PeriodTotals period = kept.since(c.rt.engine(), Collections.singletonList(march), 1, main).get(0);
			assertEquals(whole.getByItem(), period.getByItem());
			assertEquals(whole.getKindsByItem(), period.getKindsByItem());
			List<PeriodTotals> two = kept.since(c.rt.engine(), Arrays.asList(march, march), 1, main);
			assertEquals(whole.getByItem(), two.get(0).getByItem());
			assertTrue(two.get(1).getByItem().isEmpty());
		}
	}

	@Test
	public void noTradesYetAndNotReadYet() throws Exception
	{
		begin();
		ProfitSnapshot unknown = s.profit(AccountScope.of("nobody"), Period.TODAY, now.get());
		assertFalse("an account 2.0 has no history of isn't an empty one", unknown.isReady());
		assertFalse(unknown.isHasHistory());
		String fresh = "9803";
		c.rt.engine().load(fresh).join();
		ProfitReport r = new ProfitReport(c.rt, new OldTotals(), new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			@Override
			public ZoneId zone()
			{
				return ZONE;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}
		}, AccountScope.of(fresh), Collections.singleton(fresh));
		for (Period p : Arrays.asList(Period.SESSION, Period.TODAY, Period.ALL))
		{
			ProfitSnapshot none = r.of(p, now.get(), now.get() - 1000, com.flippingutilities.v2.live.LiveSnapshot.EMPTY,
				com.flippingutilities.v2.ui.model.HoldingsSnapshot.of(new java.util.ArrayList<>()), new HashMap<>(), id -> "Item " + id);
			assertTrue(none.isReady());
			assertFalse("another account's trades aren't this one's", none.isHasHistory());
			assertTrue(none.getBars().isEmpty());
			assertNull(none.getRoi());
		}
	}
}
