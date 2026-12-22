package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.util.List;
import java.util.stream.Collectors;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/** The detectors and answers end to end on the real engine (in memory) and the bundled recipe catalog. */
public class UnresolvedServiceTest
{
	private static Suggestion only(UnresolvedKit k, String det)
	{
		List<Suggestion> l = k.service.view().getSuggestions().stream().filter(s -> s.getDetector().equals(det))
			.collect(Collectors.toList());
		assertEquals(det + " " + l, 1, l.size());
		return l.get(0);
	}

	@Test
	public void torvaRepairIsASureRecipeGuessThatFundsTheSale()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 26378, 1, 300_000_000L, T);
		k.buy(A, 26394, 2, 10_000_000L, T + H);
		String sale = k.sell(A, 26384, 1, 380_000_000L, T + D);
		k.scan();
		Suggestion s = only(k, Det.RECIPE);
		assertEquals("recipe:26384:" + sale, s.getKey());
		assertEquals(UnresolvedKind.MADE_FROM_PARTS, s.getKind());
		assertEquals(Confidence.SURE, s.getConfidence());
		assertEquals(Origin.LIVE, s.getRecord().getOrigin());
		assertTrue(s.getGroup(), s.getGroup().startsWith("Repairing Torva platebody"));
		long before = k.unresolvedValue(A);
		assertTrue(before > 0);
		// preview is exact and writes nothing
		Preview p = k.service.preview(s.getKey(), Det.RECIPE, null);
		assertEquals(-before, p.getUnresolvedValueDelta());
		long tax = 5_000_000L;
		assertEquals(380_000_000L - tax - 320_000_000L, p.getProfitDelta());
		assertEquals(before, k.unresolvedValue(A));
		// estimate on the row matches the engine
		assertEquals(Long.valueOf(p.getProfitDelta()), s.getRecord().getGp());
		UnresolvedService.Applied a = k.service.accept(s.getKey(), Det.RECIPE, null, false, false);
		assertEquals(0, k.unresolvedValue(A));
		k.scan();
		assertTrue(k.service.view().getSuggestions().isEmpty());
		assertEquals(1, k.service.resolvedThisMonth(AccountScope.ALL).size());
		assertEquals("Made from parts", k.service.resolvedThisMonth(AccountScope.ALL).get(0).getWhat());
		// the inputs are used up: no long-held flag for them later
		k.clock.set(T + 60 * D);
		k.scan();
		assertTrue(k.service.view().getSuggestions().isEmpty());
		k.service.undo(a);
		assertEquals(before, k.unresolvedValue(A));
		k.scan();
		assertNotNull(k.service.view().get(s.getKey()));
	}

	@Test
	public void recipeInputsAreNotFlaggedAsLongHeldBeforeTheGuessIsAccepted()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 26378, 1, 300_000_000L, T);
		k.buy(A, 26394, 2, 10_000_000L, T + H);
		k.sell(A, 26384, 1, 380_000_000L, T + D);
		k.clock.set(T + 90 * D);
		k.scan();
		assertEquals(1, k.service.view().getSuggestions().size());
		assertEquals(Det.RECIPE, k.service.view().getSuggestions().get(0).getDetector());
	}

	@Test
	public void keptCopyIsTheLikelyGuessForAMissingBuy()
	{
		UnresolvedKit k = new UnresolvedKit();
		String bow = k.buy(A, 20997, 1, 1_402_000_000L, T);
		k.move(A, 20997, bow, 1, Pool.PERSONAL, T + H);
		String sale = k.sell(A, 20997, 1, 1_480_000_000L, T + 210 * D);
		k.scan();
		Suggestion s = only(k, Det.MISSING_BUY);
		assertEquals("missing-buy:20997:" + sale, s.getKey());
		assertEquals("kept", s.getGuessChoice());
		assertEquals(Confidence.LIKELY, s.getConfidence());
		assertTrue(s.getWhatWeSaw(), s.getWhatWeSaw().contains("{Kept}"));
		Preview p = k.service.preview(s.getKey(), "kept", null);
		assertEquals(1_480_000_000L - 5_000_000L - 1_402_000_000L, p.getProfitDelta());
		k.service.accept(s.getKey(), "kept", null, false, false);
		assertEquals(0, k.unresolvedValue(A));
		LedgerPosition pos = k.engine.snapshot().position(A, 20997);
		assertTrue(pos == null || pos.getHeldQty() == 0);
	}

	@Test
	public void alwaysUseKeptBuildsAFutureOnlySellRule()
	{
		UnresolvedKit k = new UnresolvedKit();
		String bow = k.buy(A, 20997, 2, 1_400_000_000L, T);
		k.move(A, 20997, bow, 2, Pool.PERSONAL, T + H);
		k.sell(A, 20997, 1, 1_480_000_000L, T + 10 * D);
		k.scan();
		Suggestion s = only(k, Det.MISSING_BUY);
		UnresolvedService.RuleEffect e = k.service.ruleEffect(s.getKey(), "kept");
		assertNotNull(e);
		assertTrue(e.getText().contains("Kept"));
		k.service.accept(s.getKey(), "kept", null, true, false);
		// a later sale draws on Kept through the rule: no new missing buy
		k.sell(A, 20997, 1, 1_490_000_000L, T + 20 * D);
		assertEquals(0, k.unresolvedValue(A));
	}

	@Test
	public void crossAccountTransferFundsTheSellingAccount()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(B, 4151, 2, 1_700_000L, T);
		String sale = k.sell(A, 4151, 2, 1_800_000L, T + 2 * D);
		k.scan();
		Suggestion s = only(k, Det.CROSS_ACCOUNT);
		assertEquals(A, s.getAccount());
		assertEquals(UnresolvedKind.OTHER_ACCOUNT, s.getKind());
		assertEquals("cross-account:4151:" + sale, s.getKey());
		k.service.accept(s.getKey(), Det.CROSS_ACCOUNT, null, false, false);
		assertEquals(0, k.unresolvedValue(A));
		LedgerPosition pb = k.engine.snapshot().position(B, 4151);
		assertTrue(pb == null || pb.getHeldQty() == 0);
	}

	@Test
	public void enterWhatItCostAndUndo()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 11802, 1, 14_000_000L, T);
		k.sell(A, 11802, 1, 15_000_000L, T + H);
		String sale = k.sell(A, 11802, 1, 15_300_000L, T + D);
		k.scan();
		Suggestion s = only(k, Det.MISSING_BUY);
		assertTrue(s.getKey().endsWith(sale));
		assertNull(s.getGuessChoice());
		UnresolvedService.Applied a = k.service.accept(s.getKey(), AnswerId.COST, "14.2m", false, false);
		assertEquals(0, k.unresolvedValue(A));
		assertEquals(15_300_000L - 306_000L - 14_200_000L, a.getProfitDelta());
		k.scan();
		assertTrue(k.service.view().getSuggestions().isEmpty());
		assertEquals("Entered what it cost", k.service.resolvedThisMonth(AccountScope.of(A)).get(0).getWhat());
		k.service.undoResolved(k.service.resolvedThisMonth(AccountScope.of(A)).get(0));
		k.scan();
		assertNotNull(k.service.view().get(s.getKey()));
		assertTrue(k.unresolvedValue(A) > 0);
	}

	@Test
	public void dismissSurvivesRescansAndDismissRulesHideFutureOnes()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 11802, 1, 14_000_000L, T);
		k.sell(A, 11802, 1, 15_000_000L, T + H);
		k.sell(A, 11802, 1, 15_300_000L, T + D);
		k.scan();
		Suggestion s = only(k, Det.MISSING_BUY);
		k.service.accept(s.getKey(), AnswerId.LEAVE, null, true, false);
		k.scan();
		assertNull(k.service.view().get(s.getKey()));
		assertTrue(k.unresolvedValue(A) > 0); // left unresolved: still out of profit
		k.sell(A, 11802, 1, 15_100_000L, T + 2 * D);
		k.scan();
		assertTrue("rule hides later ones too", k.service.view().getSuggestions().isEmpty());
	}

	@Test
	public void longHeldLotsSuggestInvestmentsWhenBig()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 22325, 1, 1_100_000_000L, T);
		k.buy(A, 561, 100, 100L, T);
		k.clock.set(T + 40 * D);
		k.scan();
		List<Suggestion> l = k.service.view().getSuggestions();
		assertEquals(2, l.size());
		Suggestion scythe = l.get(0);
		assertEquals(Det.STALE, scythe.getDetector());
		assertEquals("invest", scythe.getGuessChoice());
		assertEquals("kept-pool", l.get(1).getGuessChoice());
		k.service.accept(scythe.getKey(), "invest", null, false, false);
		assertEquals(Long.valueOf(1), k.engine.snapshot().position(A, 22325).getByPool().get(Pool.MERCH));
	}

	@Test
	public void acceptAllSureAppliesDecantsAsOneUndo()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 6687, 8, 6_000L, T);
		k.sell(A, 6685, 3, 9_000L, T + H);
		k.buy(A, 6687, 8, 6_000L, T + 2 * D);
		k.sell(A, 6685, 3, 9_100L, T + 2 * D + H);
		k.scan();
		List<Suggestion> sure = k.service.sure(AccountScope.ALL, true);
		assertEquals(2, sure.size());
		assertTrue(sure.stream().allMatch(s -> s.getDetector().equals(Det.DECANT)));
		UnresolvedService.Applied a = k.service.bulk(sure, Suggestion::getGuessChoice, "sure");
		assertEquals(2, a.getSuggestions());
		assertEquals(0, k.unresolvedValue(A));
		k.service.undo(a);
		assertTrue(k.unresolvedValue(A) > 0);
	}

	@Test
	public void producedItemsNeverShowUp()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.sell(A, 554, 10_000, 5L, T);
		k.scan();
		assertTrue(k.service.view().getSuggestions().isEmpty());
	}

	@Test
	public void preTwoPointOhSalesGoToTheBacklog()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, 11802, true, 1, 14_000_000L, T, true);
		k.trade(A, 11802, false, 1, 15_000_000L, T + H, true);
		k.trade(A, 11802, false, 1, 15_000_000L, T + 2 * H, true);
		k.sell(A, 11802, 1, 15_000_000L, T + D);
		k.scan();
		assertEquals(1, k.service.suggestions(AccountScope.ALL, false).size());
		assertEquals(1, k.service.suggestions(AccountScope.ALL, true).size());
		assertEquals(1, k.service.newCount(AccountScope.ALL));
		k.service.markSeen();
		assertEquals(0, k.service.newCount(AccountScope.ALL));
	}

	@Test
	public void backlogSuggestionsKeepNoRecordsUntilAnswered()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, 26378, true, 1, 300_000_000L, T, true);
		k.trade(A, 26394, true, 2, 10_000_000L, T + H, true);
		k.trade(A, 26384, false, 1, 380_000_000L, T + D, true);
		k.scan();
		Suggestion s = only(k, Det.RECIPE);
		assertEquals(Origin.MIGRATION, s.getRecord().getOrigin());
		assertTrue(s.getChoices().stream().anyMatch(Choice::isDeferred));
		assertTrue(s.getChoices().stream().allMatch(c -> c.getRecords().isEmpty()));
		// an answer finds the records again
		long before = k.unresolvedValue(A);
		assertTrue(before > 0);
		Preview p = k.service.preview(s.getKey(), Det.RECIPE, null);
		assertEquals(-before, p.getUnresolvedValueDelta());
		k.service.accept(s.getKey(), Det.RECIPE, null, false, false);
		assertEquals(0, k.unresolvedValue(A));
	}

	@Test
	public void backlogLongHeldLotsKeepNoRecordsUntilAnswered()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, 22325, true, 1, 1_100_000_000L, T, true);
		k.clock.set(T + 40 * D);
		k.scan();
		Suggestion s = only(k, Det.STALE);
		assertEquals(Origin.MIGRATION, s.getRecord().getOrigin());
		assertTrue(s.getChoices().stream().anyMatch(Choice::isDeferred));
		assertTrue(s.getChoices().stream().allMatch(c -> c.getRecords().isEmpty()));
		k.service.accept(s.getKey(), "invest", null, false, false);
		assertEquals(Long.valueOf(1), k.engine.snapshot().position(A, 22325).getByPool().get(Pool.MERCH));
	}

	@Test
	public void reverseGuessForAMissingBuyRebuy()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 4151, 1, 1_600_000L, T - 400 * D);
		k.sell(A, 4151, 1, 1_700_000L, T - 399 * D);
		String sale = k.sell(A, 4151, 1, 1_800_000L, T);
		k.buy(A, 4151, 1, 1_650_000L, T + 9 * H);
		k.scan();
		Suggestion s = only(k, Det.MISSING_BUY);
		assertTrue(s.getKey().endsWith(sale));
		assertEquals(Det.REVERSE, s.getGuessChoice());
		Preview p = k.service.preview(s.getKey(), Det.REVERSE, null);
		assertEquals(1_800_000L - 36_000L - 1_650_000L, p.getProfitDelta());
		k.service.accept(s.getKey(), Det.REVERSE, null, false, false);
		assertEquals(0, k.unresolvedValue(A));
	}

	@Test
	public void parsesGpAmounts()
	{
		assertEquals(Long.valueOf(1_400_000_000L), UnresolvedService.parseGp("1.4b"));
		assertEquals(Long.valueOf(950_000_000L), UnresolvedService.parseGp("950m"));
		assertEquals(Long.valueOf(12_000L), UnresolvedService.parseGp("12,000"));
		assertNull(UnresolvedService.parseGp("abc"));
	}
}
