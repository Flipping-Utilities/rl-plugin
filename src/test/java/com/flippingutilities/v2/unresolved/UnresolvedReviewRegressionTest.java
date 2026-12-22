package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for the Unresolved findings of the v2.0 correctness review (scratch/v2-poc/REVIEW-V2-CODE.md: B5, B6,
 * M19-M21, M25, M26). Each started as the reviewer's probe (ReviewUnresolvedUnitTest).
 */
public class UnresolvedReviewRegressionTest
{
	static final int FANG = 12922, BLOWPIPE = 12924;

	static PeriodTotals.Row totals(UnresolvedKit k)
	{
		return k.engine.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join().getTotal();
	}

	/** Everything the views read from the ledger, as text: positions with every open lot, all-time totals, unresolved. */
	static String state(UnresolvedKit k)
	{
		LedgerSnapshot snap = k.engine.snapshot();
		StringBuilder sb = new StringBuilder();
		snap.getPositions().forEach((acct, items) -> items.forEach((item, p) -> {
			sb.append(acct).append('#').append(item).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal());
			p.getOpenLots().forEach(u -> sb.append(' ').append(u.ref).append('[').append(u.from).append(',').append(u.to).append(')')
				.append(u.pool).append('=').append(u.value()));
			sb.append('\n');
		}));
		snap.getUnresolved().forEach((acct, u) -> sb.append(acct).append(" unresolved ").append(Arrays.toString(u)).append('\n'));
		sb.append(totals(k));
		return sb.toString();
	}

	// ------------------------------------------------------------------ B5, M19

	/** M19: inputs that don't cover the batch (one was flipped): the recipe's cost is unknown, so it is never sure. */
	@Test
	public void unknownCostIsNeverSure()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, FANG, 2, 1_000_000L, T);
		k.sell(A, FANG, 1, 1_100_000L, T + 2 * H);
		k.sell(A, BLOWPIPE, 2, 3_000_000L, T + 5 * H);
		k.scan();
		assertNotNull("the recipe is guessed", recipeRow(k, BLOWPIPE));
		assertTrue(k.service.sure(AccountScope.ALL, true).isEmpty());
		for (Suggestion s : k.service.view().getSuggestions())
		{
			assertNotEquals(s.getKey(), Confidence.SURE, s.getConfidence());
		}
	}

	/** B5: a recipe that takes the input a later flip used is checked by the engine and demoted, with the reason. */
	@Test
	public void recipeTakingALaterFlipsInputIsNotSure()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, FANG, 1, 1_000_000L, T);
		k.sell(A, BLOWPIPE, 1, 3_000_000L, T + 5 * H);
		k.sell(A, FANG, 1, 1_100_000L, T + 10 * H);
		k.scan();
		Suggestion s = recipeRow(k, BLOWPIPE);
		assertNotNull(s);
		assertEquals(Confidence.LIKELY, s.getConfidence());
		assertTrue(s.getWhatWeSaw(), s.getWhatWeSaw().contains("Not sure"));
		assertTrue(k.service.sure(AccountScope.ALL, true).isEmpty());
		// the row shows the engine's preview, not the estimate
		Preview pv = k.service.preview(s.getKey(), s.getGuessChoice(), null);
		assertEquals(Long.valueOf(pv.getProfitDelta()), s.guess().getProfitDelta());
	}

	/** B5: a sure guess's effect is the engine preview of applying it. */
	@Test
	public void sureGuessShowsThePreview()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 6687, 8, 6_000L, T);
		k.sell(A, 6685, 3, 9_000L, T + H);
		k.scan();
		List<Suggestion> sure = k.service.sure(AccountScope.ALL, true);
		assertEquals(1, sure.size());
		Suggestion s = sure.get(0);
		Preview pv = k.service.preview(s.getKey(), s.getGuessChoice(), null);
		assertEquals(Long.valueOf(pv.getProfitDelta()), s.guess().getProfitDelta());
	}

	/**
	 * B5, M20: two sure guesses share one bar. Checked as a batch, only the first is applied (the second needs a look),
	 * and the profit moves by exactly the batch preview. After the dagger is accepted, an incremental pass rescans the
	 * sword (a product of the bar) and it is no longer sure.
	 */
	@Test
	public void sharedInputIsCheckedAsABatch()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 2361, 1, 2_000L, T);
		String dagger = k.sell(A, 1211, 1, 3_000L, T + 5 * H);
		String sword = k.sell(A, 1287, 1, 4_000L, T + 6 * H);
		k.scan();
		List<Suggestion> sure = k.service.sure(AccountScope.ALL, true);
		assertEquals("each alone is sure", 2, sure.size());
		UnresolvedService.SureBatch b = k.service.checkSure(sure);
		assertEquals(1, b.getAccepted().size());
		assertEquals("recipe:1211:" + dagger, b.getAccepted().get(0).getKey());
		assertEquals(1, b.getNeedsLook().size());
		long missing = totals(k).getMissingQty();
		long profit = totals(k).getProfit();
		UnresolvedService.Applied a = k.service.acceptSure(b, "sure");
		assertEquals(1, a.getSuggestions());
		assertEquals(b.getProfitDelta(), a.getProfitDelta());
		assertEquals(b.getProfitDelta(), totals(k).getProfit() - profit);
		assertEquals("one sale paired, none unpaired", missing - 1, totals(k).getMissingQty());
		// the sword's guess no longer stands once the bar is used (incremental pass, M20)
		k.service.incremental(k.engine.snapshot());
		Suggestion sw = k.service.view().get("recipe:1287:" + sword);
		assertTrue(sw == null || sw.getConfidence() != Confidence.SURE);
		assertTrue(k.service.sure(AccountScope.ALL, true).isEmpty());
	}

	/** B5: on the decants of two potions the batch check keeps both (they don't interact) and the totals agree. */
	@Test
	public void independentSureGuessesAddUp()
	{
		UnresolvedKit k = twoPotions();
		List<Suggestion> sure = k.service.sure(AccountScope.ALL, true);
		assertEquals(2, sure.size());
		long sum = sure.stream().mapToLong(s -> s.guess().getProfitDelta()).sum();
		UnresolvedService.SureBatch b = k.service.checkSure(sure);
		assertEquals(2, b.getAccepted().size());
		assertEquals(sum, b.getProfitDelta());
		long profit = totals(k).getProfit();
		long missing = totals(k).getMissingQty();
		UnresolvedService.Applied a = k.service.acceptSure(b, "sure");
		assertEquals(b.getProfitDelta(), totals(k).getProfit() - profit);
		assertEquals(b.getProfitDelta(), a.getProfitDelta());
		assertTrue(totals(k).getMissingQty() < missing);
	}

	static UnresolvedKit twoPotions()
	{
		return twoPotions(new UnresolvedKit());
	}

	static UnresolvedKit twoPotions(UnresolvedKit k)
	{
		k.buy(A, 6687, 8, 6_000L, T);
		k.sell(A, 6685, 3, 9_000L, T + H);
		k.buy(A, 139, 8, 7_000L, T + D);
		k.sell(A, 2434, 3, 10_000L, T + D + H);
		k.scan();
		return k;
	}

	static Suggestion recipeRow(UnresolvedKit k, int item)
	{
		for (Suggestion s : k.service.view().getSuggestions())
		{
			if (s.getItemId() == item && (Det.RECIPE.equals(s.getDetector()) || Det.DECANT.equals(s.getDetector())))
			{
				return s;
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ B6

	/** B6: undo of a bulk answer restores every position, lot, total and unresolved figure exactly. */
	@Test
	public void undoRestoresTheSnapshotExactly()
	{
		UnresolvedKit k = twoPotions();
		String before = state(k);
		UnresolvedService.Applied a = k.service.acceptSure(k.service.checkSure(k.service.sure(AccountScope.ALL, true)), "sure");
		assertEquals(2, a.getSuggestions());
		assertNotEquals(before, state(k));
		k.service.undo(a);
		assertEquals(before, state(k));
		// and the rows are back
		assertEquals(2, k.service.sure(AccountScope.ALL, true).size());
	}

	/** B6: an undo that fails half way puts back what it had undone: the answer stays exactly as it was. */
	@Test
	public void failedUndoChangesNothing()
	{
		FailingStore store = new FailingStore();
		UnresolvedKit k = twoPotions(new UnresolvedKit(store));
		UnresolvedService.Applied a = k.service.acceptSure(k.service.checkSure(k.service.sure(AccountScope.ALL, true)), "sure");
		assertEquals("two engine batches", 2, a.getBatches().size());
		String applied = state(k);
		store.failAfter.set(1); // the first revert batch is written, the second fails (once)
		try
		{
			k.service.undo(a);
			fail("the undo fails");
		}
		catch (UnresolvedService.AnswerException expected)
		{
			assertTrue(expected.getMessage(), expected.getMessage().contains("Nothing was changed"));
		}
		assertEquals(applied, state(k));
		// once the store works again the same undo goes through
		k.service.undo(a);
		assertEquals(2, k.service.sure(AccountScope.ALL, true).size());
	}

	/** A store whose append fails once, after {@code failAfter} more batches (-1: never). */
	static final class FailingStore extends InMemoryLedgerStore
	{
		final AtomicInteger failAfter = new AtomicInteger(-1);

		@Override
		public synchronized List<StoredRecord> append(String account, List<StoredRecord> batch)
		{
			if (failAfter.get() == 0)
			{
				failAfter.set(-1);
				throw new IllegalStateException("disk busy");
			}
			if (failAfter.get() > 0)
			{
				failAfter.decrementAndGet();
			}
			return super.append(account, batch);
		}
	}

	// ------------------------------------------------------------------ M21, M26

	/**
	 * M26: a bulk answer whose guess the ledger refuses reports it and leaves its row in the view; M21: "Use each
	 * guess" doesn't apply recipe guesses the engine check didn't confirm.
	 */
	@Test
	public void bulkReportsWhatWasWritten()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 2361, 1, 2_000L, T);
		String dagger = k.sell(A, 1211, 1, 3_000L, T + 5 * H);
		String sword = k.sell(A, 1287, 1, 4_000L, T + 6 * H);
		k.scan();
		List<Suggestion> both = new ArrayList<>(k.service.sure(AccountScope.ALL, true));
		assertEquals(2, both.size());
		// a plain bulk is checked too (N5): the sword's recipe can't be funded once the dagger's is in, so it is left out
		UnresolvedService.Applied a = k.service.bulk(both, Suggestion::getGuessChoice, "bulk");
		assertEquals(2, a.getAsked());
		assertEquals(1, a.getSuggestions());
		assertEquals(1, a.getNeedsLook());
		assertEquals(0, a.getFailed());
		assertNull("the dagger's row is gone", k.service.view().get("recipe:1211:" + dagger));
		assertNotNull("the sword's row stays", k.service.view().get("recipe:1287:" + sword));
	}

	// ------------------------------------------------------------------ re-review N5, m1

	/** Bar bought, dagger and sword sold (both made from that one bar); {@code legacy}: all before 2.0. */
	private static UnresolvedKit sharedBar(boolean legacy)
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, 2361, true, 1, 2_000L, T, legacy);
		k.trade(A, 1211, false, 1, 3_000L, T + 5 * H, legacy);
		k.trade(A, 1287, false, 1, 4_000L, T + 6 * H, legacy);
		return k;
	}

	/**
	 * N5: every bulk is check-then-apply. A plain bulk of answers that change each other writes only what its check kept:
	 * profit moves by exactly the previewed amount, no sale loses its buy, no unknown profit appears, and undo is exact.
	 */
	@Test
	public void bulkWritesExactlyWhatItsCheckPreviewed()
	{
		UnresolvedKit k = sharedBar(false);
		k.scan();
		List<Suggestion> both = new ArrayList<>(k.service.sure(AccountScope.ALL, true));
		assertEquals(2, both.size());
		String before = state(k);
		PeriodTotals.Row t0 = totals(k);
		UnresolvedService.Applied a = k.service.bulk(both, Suggestion::getGuessChoice, "bulk");
		PeriodTotals.Row t1 = totals(k);
		assertEquals(1, a.getSuggestions());
		assertEquals("written = previewed", a.getPreviewed(), a.getProfitDelta());
		assertEquals("the ledger moved by the preview", a.getPreviewed(), t1.getProfit() - t0.getProfit());
		assertTrue("no new missing buy", t1.getMissingQty() < t0.getMissingQty());
		assertTrue("no new unknown profit", t1.getUnknownCount() <= t0.getUnknownCount());
		k.service.undo(a);
		assertEquals(before, state(k));
	}

	/**
	 * N5: "Use each guess" of a backlog group never applies recipe or decant guesses: they go through "Use each sure
	 * guess", whose label is the batch check (1 of 2 here) and whose click writes exactly that.
	 */
	@Test
	public void useEachGuessLeavesRecipesToTheCheckedButton()
	{
		UnresolvedKit k = sharedBar(true);
		k.clock.set(T + 2 * D);
		k.scan();
		UnresolvedSidebar s = new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder()
			.zone(java.time.ZoneOffset.UTC).clock(k.clock::get).build());
		com.flippingutilities.v2.ui.model.OlderGroup g = s.older(AccountScope.ALL).getGroups().stream()
			.filter(x -> x.getKind() == com.flippingutilities.v2.ui.model.UnresolvedKind.MADE_FROM_PARTS).findFirst().orElse(null);
		assertNotNull(g);
		assertTrue(g.getAnswers().stream().noneMatch(x -> x.getId().equals(UnresolvedSidebar.GUESS)));
		com.flippingutilities.v2.ui.model.OlderGroup.Answer sure = g.getAnswers().stream()
			.filter(x -> x.getId().equals(UnresolvedSidebar.SURE)).findFirst().orElse(null);
		assertNotNull(g.getAnswers().toString(), sure);
		assertTrue(sure.getLabel(), sure.getLabel().contains("(1 of 2)"));
		assertEquals("the group's sure count is what the click writes", 1, g.getSure());
		PeriodTotals.Row t0 = totals(k);
		com.flippingutilities.v2.ui.model.ActionResult r = s.actions(null).answerOlder(AccountScope.ALL, g.getKey(), UnresolvedSidebar.SURE);
		assertTrue(r.getMessage(), r.isOk());
		long moved = totals(k).getProfit() - t0.getProfit();
		assertTrue(sure.getEffect() + " vs " + moved, sure.getEffect().contains(com.flippingutilities.v2.ui.UiFormat.signedGp(moved)));
	}

	/** m1: "Accept N sure guesses" shows the batch check's count and profit, never the count of sure rows. */
	@Test
	public void sureButtonShowsTheBatchCheck()
	{
		UnresolvedKit k = sharedBar(false);
		k.scan();
		assertEquals("each row alone is sure", 2, k.service.sure(AccountScope.ALL, true).size());
		UnresolvedSidebar s = new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder()
			.zone(java.time.ZoneOffset.UTC).clock(k.clock::get).build());
		com.flippingutilities.v2.ui.model.UnresolvedSnapshot u = s.unresolved(AccountScope.ALL);
		assertEquals(1, u.sureCount());
		assertEquals(1, u.getSureNeedsLook());
		assertEquals(0, u.getSureChecking());
		PeriodTotals.Row t0 = totals(k);
		com.flippingutilities.v2.ui.model.ActionResult r = s.actions(null).acceptAllSure(AccountScope.ALL);
		assertTrue(r.getMessage(), r.isOk());
		assertEquals("the button's profit is what was written", (long) u.getSureProfit(), totals(k).getProfit() - t0.getProfit());
	}

	@Test
	public void useEachGuessSkipsUncheckedRecipes()
	{
		Suggestion likelyRecipe = Suggestion.builder()
			.record(com.flippingutilities.v2.model.SuggestionRecord.builder().key("recipe:1:t").detector(Det.RECIPE).account(A)
				.itemId(1).confidence(Confidence.LIKELY).build())
			.guessChoice(Det.RECIPE).choice(Choice.builder().id(Det.RECIPE).label("x").build()).build();
		assertFalse(UnresolvedSidebar.bulkGuess(likelyRecipe));
		// N5: sure ones too (they have their own checked button)
		Suggestion sureRecipe = likelyRecipe.toBuilder().record(likelyRecipe.getRecord().toBuilder().confidence(Confidence.SURE).build()).build();
		assertFalse(UnresolvedSidebar.bulkGuess(sureRecipe));
		Suggestion kept = likelyRecipe.toBuilder().record(likelyRecipe.getRecord().toBuilder().detector(Det.MISSING_BUY).build()).build();
		assertTrue(UnresolvedSidebar.bulkGuess(kept));
		Suggestion broken = likelyRecipe.toBuilder().record(likelyRecipe.getRecord().toBuilder().detector(Det.BROKEN).build()).build();
		assertFalse(UnresolvedSidebar.bulkGuess(broken));
	}

	// ------------------------------------------------------------------ M25

	/**
	 * M25: "Remove the extra order" shows its real profit change, is only a maybe when a sale used the order, and the
	 * removed order isn't flagged again.
	 */
	@Test
	public void removedDuplicateIsNotAskedAgain()
	{
		UnresolvedKit k = new UnresolvedKit();
		// two identical buys (a double import), one sale of one unit: the second copy was not used
		k.trade(A, 4151, true, 1, 2_000_000L, T, false);
		k.trade(A, 4151, true, 1, 2_000_000L, T, false);
		k.sell(A, 4151, 1, 2_500_000L, T + D);
		k.scan();
		Suggestion s = row(k, Det.BROKEN);
		assertNotNull(s);
		Preview pv = k.service.preview(s.getKey(), s.getGuessChoice(), null);
		assertEquals(Long.valueOf(pv.getProfitDelta()), s.guess().getProfitDelta());
		k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
		k.scan();
		assertNull("not raised again", row(k, Det.BROKEN));
	}

	@Test
	public void duplicateUsedByASaleIsOnlyAMaybe()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, 4151, true, 1, 2_000_000L, T, false);
		k.trade(A, 4151, true, 1, 2_000_000L, T, false);
		k.sell(A, 4151, 2, 2_500_000L, T + D);
		k.scan();
		Suggestion s = row(k, Det.BROKEN);
		assertNotNull(s);
		assertEquals(Confidence.MAYBE, s.getConfidence());
		assertTrue(s.getWhatWeSaw(), s.getWhatWeSaw().contains("used this order"));
	}

	static Suggestion row(UnresolvedKit k, String detector)
	{
		for (Suggestion s : k.service.view().getSuggestions())
		{
			if (detector.equals(s.getDetector()))
			{
				return s;
			}
		}
		return null;
	}
}
