package com.flippingutilities.v2.unresolved;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.NAMES;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.Test;

/**
 * What an answer shows before it is given is what the ledger does: on small ledgers worked out by hand, and for every
 * answer of every suggestion of them, with its undo from the toast and from the list of answers.
 */
public class UnresolvedFiguresTest
{
	private static final int WHIP = 4151;
	private static final int BOW = 20997;

	private static UnresolvedSidebar sidebar(UnresolvedKit k)
	{
		return new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC)
			.clock(k.clock::get).itemNames(i -> NAMES.getOrDefault(i, "Item " + i)).accountNames(a -> a.equals(A) ? "Main" : "Alt").build());
	}

	// ------------------------------------------------------------------ worked out by hand

	/** 100 whips sold for 1.8M each (2% tax: 1,764,000), 30 of them bought on Alt at 1.6M: 30 x 164,000 = 4.92M, 70 left. */
	@Test
	public void anAnswerForPartOfASaleLeavesTheRestOpen()
	{
		UnresolvedKit k = partOnAlt();
		UnresolvedSidebar s = sidebar(k);
		String key = only(s).getKey();
		String alt = AnswerId.ACCOUNT + ":" + B;
		UnresolvedChoice c = s.detail(AccountScope.ALL, key).getChoices().stream().filter(x -> x.getId().equals(alt)).findFirst().orElse(null);
		assertNotNull(c);
		assertEquals("Bought on Alt", c.getLabel());
		assertEquals(Long.valueOf(4_920_000), c.getProfit());
		assertEquals("covers 30 of 100", c.getNote());
		assertEquals("Profit today +4.92M, Still without a buy 70 of 100, Alt's Flip stock 30 -> 0",
			text(s.preview(AccountScope.ALL, key, alt, null)));
		assertTrue(s.actions(null).applyChoice(AccountScope.ALL, key, alt, null, false).isOk());
		assertEquals(640_000 + 4_920_000, profit(k, AccountScope.ALL));
		UnresolvedRow rest = only(s);
		assertEquals(70, rest.getQty());
		assertEquals(70 * 1_800_000L, s.unresolved(AccountScope.ALL).getNotCounted());
		// the rest, at a price each: 70 x (1,764,000 - 1,500,000) = 18.48M
		assertEquals("Profit today +18.4M", text(s.preview(AccountScope.ALL, rest.getKey(), AnswerId.COST, "1.5m")));
		assertTrue(s.actions(null).applyChoice(AccountScope.ALL, rest.getKey(), AnswerId.COST, "1.5m", false).isOk());
		assertEquals(640_000 + 4_920_000 + 18_480_000, profit(k, AccountScope.ALL));
		assertTrue(s.unresolved(AccountScope.ALL).getRows().isEmpty());
	}

	/** Alt bought 60 at 1.6M and 20 at 1.5M: the guess takes both lots, 80 x 1,764,000 - 126M = 15.12M. */
	@Test
	public void aGuessTakesEveryLotOfTheOtherAccount()
	{
		UnresolvedKit k = twoLotsOnAlt();
		UnresolvedSidebar s = sidebar(k);
		UnresolvedRow r = only(s);
		assertEquals(UnresolvedKind.OTHER_ACCOUNT, r.getKind());
		assertEquals(Long.valueOf(15_120_000), r.getGuessEffect());
		assertEquals("Profit today +15.1M, Still without a buy 20 of 100, Alt's Flip stock 80 -> 0",
			text(s.preview(AccountScope.ALL, r.getKey(), Det.CROSS_ACCOUNT, null)));
		ActionResult a = s.actions(null).acceptGuess(AccountScope.ALL, r.getKey());
		assertTrue(a.getMessage(), a.isOk());
		assertEquals(15_120_000, profit(k, AccountScope.ALL));
		assertEquals(20, only(s).getQty());
		a.getUndo().run();
		// an answer between two accounts, taken back, doesn't tie them: the same guess is offered again
		assertEquals(r, only(s));
	}

	/** An amount is the price of each one, and nothing is said before one is typed. */
	@Test
	public void whatItCostIsForEach()
	{
		UnresolvedKit k = keptPart();
		UnresolvedSidebar s = sidebar(k);
		String key = only(s).getKey();
		assertEquals(ChangePreview.NONE, s.preview(AccountScope.ALL, key, AnswerId.COST, ""));
		assertEquals(ChangePreview.NONE, s.preview(AccountScope.ALL, key, AnswerId.COST, "abc"));
		// 5 x (1,764,000 - 1,000,000)
		assertEquals("Profit today +3.82M", text(s.preview(AccountScope.ALL, key, AnswerId.COST, "1m")));
		assertNull("dearer than anything trades for", s.preview(AccountScope.ALL, key, AnswerId.COST, "9000b"));
		assertFalse(s.actions(null).applyChoice(AccountScope.ALL, key, AnswerId.COST, "9000b", false).isOk());
		assertTrue(s.actions(null).applyChoice(AccountScope.ALL, key, AnswerId.COST, "0", false).isOk());
		assertEquals(8_820_000, profit(k, AccountScope.ALL));
	}

	/** An old sale's cost is no late trade: answering it asks nothing new. The profit lands on the day of the sale. */
	@Test
	public void theCostOfAnOldSaleAsksNothingElse()
	{
		UnresolvedKit k = recipes();
		UnresolvedSidebar s = sidebar(k);
		String torva = s.unresolved(AccountScope.ALL).getRows().stream().filter(r -> r.getItemId() == 26384).findFirst().get().getKey();
		// 2 x (380M - 5M tax - 1M)
		assertEquals("Profit on Fri 2 Jan +748M", text(s.preview(AccountScope.ALL, torva, AnswerId.COST, "1m")));
		assertTrue(s.actions(null).applyChoice(AccountScope.ALL, torva, AnswerId.COST, "1m", false).isOk());
		assertEquals("Saradomin brew(4)", only(s).getItemName());
	}

	/** Left as it is stays so when another account's stock makes another detector ask about the same sale. */
	@Test
	public void aSaleLeftAloneIsNotAskedAboutAgain()
	{
		UnresolvedKit k = keptPart();
		UnresolvedSidebar s = sidebar(k);
		assertTrue(s.actions(null).dismiss(AccountScope.ALL, only(s).getKey()).isOk());
		k.buy(B, WHIP, 50, 1_600_000L, T + 2 * D - H);
		k.scan();
		assertEquals(Collections.emptyList(), s.unresolved(AccountScope.ALL).getRows());
		assertTrue(s.actions(null).undoResolved(AccountScope.ALL, s.resolved(AccountScope.ALL).get(0).getKey()).isOk());
		assertEquals(UnresolvedKind.OTHER_ACCOUNT, only(s).getKind());
	}

	/** "It was one I kept" leaves a sale before a cheaper buy: that isn't another question about the same sale. */
	@Test
	public void anAnsweredSaleIsNotAskedAboutAsBoughtBack()
	{
		UnresolvedKit k = new UnresolvedKit();
		String b = k.buy(A, BOW, 1, 1_400_000_000L, T);
		k.move(A, BOW, b, 1, Pool.PERSONAL, T + D);
		k.sell(A, BOW, 1, 1_480_000_000L, T + 200 * D);
		k.buy(A, BOW, 1, 1_455_000_000L, T + 200 * D + 8 * H);
		UnresolvedSidebar s = sidebar(at(k, T + 201 * D));
		UnresolvedRow q = only(s);
		assertEquals("One you kept", q.getGuess());
		ActionResult a = s.actions(null).acceptGuess(AccountScope.ALL, q.getKey());
		assertTrue(a.isOk());
		assertEquals(Collections.emptyList(), s.unresolved(AccountScope.ALL).getRows());
		a.getUndo().run();
		assertEquals(q, only(s));
	}

	/** An answer taken back from the list also turns off the rule made with it. */
	@Test
	public void takingAnAnswerBackTurnsItsRuleOff()
	{
		UnresolvedKit k = keptPart();
		UnresolvedSidebar s = sidebar(k);
		assertTrue(s.actions(null).applyChoice(AccountScope.ALL, only(s).getKey(), AnswerId.LEAVE, null, true).isOk());
		k.sell(A, WHIP, 9, 1_900_000L, T + 9 * D);
		k.scan();
		assertEquals("the rule hides the next sale", Collections.emptyList(), s.unresolved(AccountScope.ALL).getRows());
		assertEquals(1, s.resolved(AccountScope.ALL).size());
		assertTrue(s.actions(null).undoResolved(AccountScope.ALL, s.resolved(AccountScope.ALL).get(0).getKey()).isOk());
		assertEquals(2, s.unresolved(AccountScope.ALL).getRows().size());
	}

	/** Three items sold for 1.48B, each with one kept at 1B: one bulk answer, taken back one by one or all together. */
	@Test
	public void aBulkAnswerIsPreviewedAndTakenBack()
	{
		UnresolvedKit k = new UnresolvedKit();
		int[] items = {BOW, 22325, 11802};
		for (int i = 0; i < 3; i++)
		{
			String b = k.buy(A, items[i], 1, 1_000_000_000L, T + i * H);
			k.move(A, items[i], b, 1, Pool.PERSONAL, T + D);
			k.sell(A, items[i], 1, 1_480_000_000L, T + 2 * D + i * H);
		}
		k.clock.set(T + 3 * D);
		k.scan();
		UnresolvedSidebar s = sidebar(k);
		String group = "MISSING_BUY|now";
		UnresolvedGroup g = s.group(AccountScope.ALL, group);
		assertEquals(3, g.getRows().size());
		assertNull(g.getAge());
		assertEquals("Yes to each guess", g.getAnswers().get(0).getLabel());
		// each 1.48B - 5M tax - 1B = 475M; 1.425B, and figures are cut, not rounded up
		assertEquals("Answers all 3, Profit +1.42B", text(s.previewGroup(AccountScope.ALL, group, UnresolvedSidebar.GUESS)));
		assertEquals("Answers all 3, Profit stays the same", text(s.previewGroup(AccountScope.ALL, group, AnswerId.LEAVE)));
		assertTrue(s.actions(null).answerGroup(AccountScope.ALL, group, UnresolvedSidebar.GUESS).isOk());
		assertEquals(3 * 475_000_000L, profit(k, AccountScope.ALL));
		List<ResolvedRow> done = s.resolved(AccountScope.ALL);
		assertEquals(1, done.size());
		assertEquals("3 answers at once", done.get(0).getItemName());
		assertEquals(3, done.get(0).getParts().size());
		assertTrue(s.actions(null).undoResolved(AccountScope.ALL, done.get(0).getParts().get(0).getKey()).isOk());
		assertEquals(2 * 475_000_000L, profit(k, AccountScope.ALL));
		assertEquals(1, s.unresolved(AccountScope.ALL).getRows().size());
		ActionResult all = s.actions(null).undoResolved(AccountScope.ALL, s.resolved(AccountScope.ALL).get(0).getKey());
		assertEquals("Undone: 2 answers are back to review", all.getMessage());
		assertEquals(0, profit(k, AccountScope.ALL));
		assertEquals(3, s.unresolved(AccountScope.ALL).getRows().size());
		assertTrue(s.resolved(AccountScope.ALL).isEmpty());
		assertNull(s.group(AccountScope.ALL, "LONG_HELD|now"));
	}

	/** Two sales, one kept bow: a bulk answer says it can only answer one. */
	@Test
	public void aBulkAnswerSaysWhatItLeaves()
	{
		UnresolvedKit k = twoSalesOneKept();
		UnresolvedSidebar s = sidebar(k);
		String text = text(s.previewGroup(AccountScope.ALL, "MISSING_BUY|now", UnresolvedSidebar.GUESS));
		assertTrue(s.actions(null).answerGroup(AccountScope.ALL, "MISSING_BUY|now", UnresolvedSidebar.GUESS).isOk());
		assertEquals("Answers 1 of 2, Profit " + UiFormat.signedGp(profit(k, AccountScope.ALL)) + ", Still to answer 1", text);
		assertEquals(1, s.unresolved(AccountScope.ALL).getRows().size());
	}

	/** Two sales of kept items, one of more than was kept: both are answered, and what is left of the second stays open. */
	@Test
	public void aBulkAnswerSaysWhatItLeavesOpen()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.move(A, BOW, k.buy(A, BOW, 1, 1_000_000_000L, T), 1, Pool.PERSONAL, T + D);
		k.sell(A, BOW, 1, 1_480_000_000L, T + 2 * D);
		k.move(A, WHIP, k.buy(A, WHIP, 3, 1_000_000L, T), 3, Pool.PERSONAL, T + D);
		k.sell(A, WHIP, 5, 1_800_000L, T + 2 * D);
		UnresolvedSidebar s = sidebar(at(k, T + 3 * D));
		// 475M and 3 x (1,764,000 - 1,000,000)
		assertEquals("Answers 1 of 2, 1 in part, Profit +477M, Still to answer 1", text(s.previewGroup(AccountScope.ALL, "MISSING_BUY|now", UnresolvedSidebar.GUESS)));
		ActionResult a = s.actions(null).answerGroup(AccountScope.ALL, "MISSING_BUY|now", UnresolvedSidebar.GUESS);
		assertTrue(a.getMessage(), a.getMessage().startsWith("Answered 1 sale, 1 in part · profit +477M"));
		assertEquals(2, only(s).getQty());
	}

	/** Answers stay in the list for 30 days, over the end of a month. */
	@Test
	public void answersCanBeTakenBackForThirtyDays()
	{
		UnresolvedKit k = keptPart();
		UnresolvedSidebar s = sidebar(k);
		assertTrue(s.actions(null).acceptGuess(AccountScope.ALL, only(s).getKey()).isOk());
		k.clock.addAndGet(29 * D + 23 * H);
		assertEquals(1, s.resolved(AccountScope.ALL).size());
		k.clock.addAndGet(2 * H);
		assertEquals(0, s.resolved(AccountScope.ALL).size());
	}

	/** A sale counted with an old buy is already in profit: it isn't part of "not counted", and its row says when. */
	@Test
	public void aPairedSaleIsCounted()
	{
		UnresolvedKit k = reverse();
		UnresolvedSidebar s = sidebar(k);
		UnresolvedSnapshot u = s.unresolved(AccountScope.ALL);
		assertEquals(0, u.getNotCounted());
		UnresolvedRow r = only(s);
		assertEquals(UnresolvedKind.REVERSE, r.getKind());
		// 15.5M - 310K tax: 1.19M over the old 14M buy, 290K over the 14.9M one
		assertEquals(Long.valueOf(-900_000), r.getGuessEffect());
		assertEquals("sold 24h ago", r.getHeadline());
	}

	/** Previous and next follow the list. */
	@Test
	public void theDetailKnowsItsNeighbours()
	{
		UnresolvedKit k = recipes();
		UnresolvedSidebar s = sidebar(k);
		List<UnresolvedRow> rows = s.unresolved(AccountScope.ALL).getRows();
		UnresolvedDetail first = s.detail(AccountScope.ALL, rows.get(0).getKey());
		assertNull(first.getPrevious());
		assertEquals(rows.get(1).getKey(), first.getNext());
		UnresolvedDetail last = s.detail(AccountScope.ALL, rows.get(1).getKey());
		assertEquals(rows.get(0).getKey(), last.getPrevious());
		assertNull(last.getNext());
	}

	// ------------------------------------------------------------------ every answer of every suggestion

	@Test
	public void everyPreviewIsWhatTheLedgerDoes()
	{
		for (UnresolvedKit k : new UnresolvedKit[]{partOnAlt(), twoLotsOnAlt(), keptPart(), twoSalesOneKept(), recipes(), reverse(), held()})
		{
			UnresolvedSidebar s = sidebar(k);
			for (AccountScope scope : new AccountScope[]{AccountScope.ALL, AccountScope.of(A)})
			{
				for (UnresolvedRow r : s.unresolved(scope).getRows())
				{
					for (UnresolvedChoice c : s.detail(scope, r.getKey()).getChoices())
					{
						check(k, s, scope, r, c);
					}
				}
			}
		}
	}

	private static void check(UnresolvedKit k, UnresolvedSidebar s, AccountScope scope, UnresolvedRow r, UnresolvedChoice c)
	{
		String input = c.isNeedsInput() ? "1m" : null;
		String what = r.getItemName() + " " + c.getLabel() + " " + scope;
		ChangePreview p = s.preview(scope, r.getKey(), c.getId(), input);
		assertNotNull(what, p);
		Map<String, String> lines = new TreeMap<>();
		p.getLines().forEach(l -> lines.put(l.getLabel(), (l.getBefore() == null ? "" : l.getBefore() + " -> ") + l.getAfter()));
		String before = state(k, s, scope);
		long profit = profit(k, scope);
		int open = s.unresolved(scope).getRows().size();
		ActionResult a = s.actions(null).applyChoice(scope, r.getKey(), c.getId(), input, false);
		assertTrue(what + ": " + a.getMessage(), a.isOk());
		long delta = profit(k, scope) - profit;
		assertTrue(what, p.getLines().get(0).getLabel().startsWith("Profit"));
		assertEquals(what, delta == 0 ? "stays the same" : UiFormat.signedGp(delta), p.getLines().get(0).getAfter());
		if (c.getProfit() != null)
		{
			assertEquals(what + ", as listed", delta, (long) c.getProfit());
		}
		assertEquals(what + ", toast", delta != 0, a.getMessage().endsWith("profit " + UiFormat.signedGp(delta)));
		int others = lines.containsKey("Also answers") ? Integer.parseInt(lines.get("Also answers").split(" ")[0]) : 0;
		int opened = lines.containsKey("Sales losing their buy") ? Integer.parseInt(lines.get("Sales losing their buy")) : 0;
		assertEquals(what + " " + lines, open - (lines.containsKey("Still without a buy") ? 0 : 1) - others + opened,
			s.unresolved(scope).getRows().size());
		for (Pool pool : Pool.values())
		{
			String line = lines.get(pool.label());
			if (line != null)
			{
				assertEquals(what, line.substring(line.indexOf("-> ") + 3), UiFormat.qty(held(k, r.getAccountId(), r.getItemId(), pool)));
			}
		}
		a.getUndo().run();
		assertEquals(what + ", undone", before, state(k, s, scope));
		k.clock.addAndGet(1000);
		assertTrue(s.actions(null).applyChoice(scope, r.getKey(), c.getId(), input, false).isOk());
		assertTrue(s.actions(null).undoResolved(scope, r.getKey()).isOk());
		assertEquals(what + ", undone from the list", before, state(k, s, scope));
		k.clock.addAndGet(1000);
	}

	private static String state(UnresolvedKit k, UnresolvedSidebar s, AccountScope scope)
	{
		List<String> lots = new ArrayList<>();
		k.engine.snapshot().getPositions().forEach((a, m) -> m.forEach((i, p) -> p.getOpenLots().forEach(l ->
			lots.add(a + " " + i + " " + l.pool + " " + l.ref + " " + l.qty()))));
		Collections.sort(lots);
		UnresolvedSnapshot u = s.unresolved(scope);
		return profit(k, scope) + " " + u.getNotCounted() + " " + u.getRows().stream().map(r -> r.getKey() + r.getGuessEffect())
			.collect(Collectors.toList()) + lots;
	}

	private static long held(UnresolvedKit k, String account, int item, Pool pool)
	{
		LedgerPosition p = k.engine.snapshot().position(account, item);
		return p == null ? 0 : p.getOpenLots().stream().filter(l -> (l.pool == null ? Pool.FLIP : l.pool) == pool).mapToLong(l -> l.qty()).sum();
	}

	private static long profit(UnresolvedKit k, AccountScope scope)
	{
		return k.engine.totals(0, Long.MAX_VALUE, scope.isAll() ? null : Collections.singleton(scope.getAccountId())).join().getTotal().getProfit();
	}

	private static UnresolvedRow only(UnresolvedSidebar s)
	{
		List<UnresolvedRow> rows = s.unresolved(AccountScope.ALL).getRows();
		assertEquals(rows.toString(), 1, rows.size());
		return rows.get(0);
	}

	private static String text(ChangePreview p)
	{
		return p.getLines().stream().map(l -> l.getLabel() + " " + (l.getBefore() == null ? "" : l.getBefore() + " -> ") + l.getAfter())
			.collect(Collectors.joining(", "));
	}

	// ------------------------------------------------------------------ the ledgers

	private static UnresolvedKit at(UnresolvedKit k, long now)
	{
		k.clock.set(now);
		k.service.start();
		return k;
	}

	/** 10 whips flipped, then 100 sold: Alt holds 30 it bought 20 days before. */
	private static UnresolvedKit partOnAlt()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, WHIP, 10, 1_700_000L, T);
		k.sell(A, WHIP, 10, 1_800_000L, T + H);
		k.buy(B, WHIP, 30, 1_600_000L, T + 2 * H);
		k.sell(A, WHIP, 100, 1_800_000L, T + 20 * D);
		return at(k, T + 20 * D + 2 * H);
	}

	private static UnresolvedKit twoLotsOnAlt()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(B, WHIP, 60, 1_600_000L, T + 2 * H);
		k.buy(B, WHIP, 20, 1_500_000L, T + 3 * H);
		k.sell(A, WHIP, 100, 1_800_000L, T + 2 * D);
		return at(k, T + 2 * D + 2 * H);
	}

	/** 5 whips sold, 3 kept before, 5 bought back after. */
	private static UnresolvedKit keptPart()
	{
		UnresolvedKit k = new UnresolvedKit();
		String b = k.buy(A, WHIP, 3, 1_000_000L, T);
		k.move(A, WHIP, b, 3, Pool.PERSONAL, T + H);
		k.sell(A, WHIP, 5, 1_800_000L, T + 2 * D);
		k.buy(A, WHIP, 5, 1_700_000L, T + 2 * D + 3 * H);
		return at(k, T + 2 * D + 5 * H);
	}

	private static UnresolvedKit twoSalesOneKept()
	{
		UnresolvedKit k = new UnresolvedKit();
		String b = k.buy(A, BOW, 1, 1_000_000_000L, T);
		k.move(A, BOW, b, 1, Pool.PERSONAL, T + H);
		k.sell(A, BOW, 1, 1_480_000_000L, T + 2 * D);
		k.sell(A, BOW, 1, 1_490_000_000L, T + 2 * D + H);
		return at(k, T + 2 * D + 5 * H);
	}

	private static UnresolvedKit recipes()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 26378, 2, 300_000_000L, T);
		k.buy(A, 26394, 4, 10_000_000L, T + H);
		k.sell(A, 26384, 2, 380_000_000L, T + D);
		k.buy(A, 6687, 400, 6_000, T + D);
		k.sell(A, 6685, 300, 8_200, T + 2 * D);
		return at(k, T + 2 * D + 5 * H);
	}

	private static UnresolvedKit reverse()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, WHIP, 1, 14_000_000L, T);
		k.sell(A, WHIP, 1, 15_500_000L, T + 40 * D);
		k.buy(A, WHIP, 1, 14_900_000L, T + 40 * D + 9 * H);
		return at(k, T + 41 * D);
	}

	private static UnresolvedKit held()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 561, 20_000, 100, T);
		k.buy(A, 561, 5_000, 90, T + D);
		k.buy(A, 22325, 1, 1_500_000_000L, T);
		k.buy(A, WHIP, 1, 1_000_000L, T);
		k.sell(A, WHIP, 1, 2_000_000_000L, T + H);
		return at(k, T + 41 * D);
	}
}
