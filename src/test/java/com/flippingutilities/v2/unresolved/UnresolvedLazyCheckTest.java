package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.OlderGroup;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.Test;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Pre-2.0 backlog guesses are engine-checked lazily: the scan leaves them "not checked yet" (likely, never sure), and
 * they are checked when a screen shows them (the Older screen, a detail, a preview), cached until the ledger changes
 * for their items. Live guesses are still checked by the scan.
 */
public class UnresolvedLazyCheckTest
{
	static final int BREW4 = 6685, BREW3 = 6687;

	private static UnresolvedSidebar sidebar(UnresolvedKit k)
	{
		return new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC)
			.clock(k.clock::get).build());
	}

	/** A pre-2.0 decant: (3) doses bought, (4) sold with no buy, both before 2.0. */
	private static UnresolvedKit backlogDecant()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.trade(A, BREW3, true, 8, 6_000L, T, true);
		k.trade(A, BREW4, false, 3, 9_000L, T + H, true);
		k.clock.set(T + 2 * D);
		return k;
	}

	private static Suggestion only(UnresolvedKit k)
	{
		List<Suggestion> all = k.service.view().getSuggestions();
		assertEquals(all.toString(), 1, all.size());
		return all.get(0);
	}

	@Test
	public void backlogGuessIsNotSureUntilChecked()
	{
		UnresolvedKit k = backlogDecant();
		k.scan();
		Suggestion s = only(k);
		assertFalse(s.isLive());
		assertTrue("the scan doesn't check backlog guesses", s.isUnchecked());
		assertEquals(Confidence.LIKELY, s.getConfidence());
		assertEquals(0, k.service.verifiedSure.get() + k.service.demotedSure.get());
		assertTrue(k.service.sure(AccountScope.ALL, false).isEmpty());
		assertEquals(1, k.service.uncheckedCount(AccountScope.ALL, false));
		assertEquals(0, k.service.uncheckedCount(AccountScope.ALL, true));
		assertTrue(sidebar(k).row(s).isChecking());

		// opening the backlog checks it (inline: right away; in the plugin, in the background in chunks)
		OlderSnapshot o = sidebar(k).older(AccountScope.ALL);
		assertEquals(0, o.getChecking());
		OlderGroup g = o.getGroups().get(0);
		assertEquals(1, g.getSure());
		assertEquals(0, g.getChecking());
		assertTrue(g.getAnswers().stream().anyMatch(a -> a.getId().equals(UnresolvedSidebar.SURE)));
		Suggestion c = only(k);
		assertFalse(c.isUnchecked());
		assertEquals(Confidence.SURE, c.getConfidence());
		assertEquals(1, k.service.sure(AccountScope.ALL, false).size());
		Preview pv = k.service.preview(c.getKey(), c.getGuessChoice(), null);
		assertEquals("the row shows the engine's preview", Long.valueOf(pv.getProfitDelta()), c.guess().getProfitDelta());
	}

	@Test
	public void olderGroupCountsOnlyCheckedGuessesWhileChecking()
	{
		UnresolvedKit k = backlogDecant();
		k.scan();
		// what a group looks like before its checks ran (the background checker hasn't reached it)
		UnresolvedSidebar s = sidebar(k);
		List<Suggestion> group = k.service.suggestions(AccountScope.ALL, false);
		assertEquals(1, group.size());
		assertEquals(0, k.service.sure(AccountScope.ALL, false).size());
		assertFalse(UnresolvedSidebar.bulkGuess(group.get(0)));
		// answering "Use each sure guess" now applies nothing: nothing is checked
		assertFalse(s.actions(null).answerOlder(AccountScope.ALL, UnresolvedSidebar.groupKey(group.get(0), k.clock.get()),
			UnresolvedSidebar.SURE).isOk());
	}

	@Test
	public void openingTheDetailChecksTheGuess()
	{
		UnresolvedKit k = backlogDecant();
		k.scan();
		String key = only(k).getKey();
		UnresolvedDetail d = sidebar(k).detail(AccountScope.ALL, key);
		assertNotNull(d);
		assertEquals(Confidence.SURE, d.getRow().getConfidence());
		assertFalse(d.getRow().isChecking());
		assertEquals("the view has it too", Confidence.SURE, k.service.view().get(key).getConfidence());
		assertEquals(1, k.service.verifiedSure.get());
		// cached: opening it again checks nothing
		sidebar(k).detail(AccountScope.ALL, key);
		sidebar(k).preview(AccountScope.ALL, key, k.service.view().get(key).getGuessChoice(), Period.ALL, k.clock.get());
		assertEquals(1, k.service.verifiedSure.get());
	}

	@Test
	public void checkIsCachedUntilTheLedgerChangesForItsItems()
	{
		UnresolvedKit k = backlogDecant();
		k.service.start();
		k.service.checkAll(AccountScope.ALL, false);
		assertEquals(1, k.service.verifiedSure.get());
		String key = only(k).getKey();
		assertEquals(Confidence.SURE, k.service.view().get(key).getConfidence());

		// another item trades: the check still holds
		k.buy(A, 4151, 1, 2_000_000L, T + 3 * D);
		assertEquals(Confidence.SURE, k.service.view().get(key).getConfidence());
		k.service.checkAll(AccountScope.ALL, false);
		assertEquals("nothing checked again", 1, k.service.verifiedSure.get());

		// an input of the guess trades: checked again before it is sure again
		k.buy(A, BREW3, 1, 6_000L, T + 4 * D);
		Suggestion s = k.service.view().get(key);
		assertTrue(s.isUnchecked());
		assertEquals(Confidence.LIKELY, s.getConfidence());
		k.service.checkAll(AccountScope.ALL, false);
		assertEquals(2, k.service.verifiedSure.get());
		assertEquals(Confidence.SURE, k.service.view().get(key).getConfidence());
	}

	@Test
	public void liveGuessesAreStillCheckedByTheScan()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, BREW3, 8, 6_000L, T);
		k.sell(A, BREW4, 3, 9_000L, T + H);
		k.scan();
		Suggestion s = only(k);
		assertTrue(s.isLive());
		assertFalse(s.isUnchecked());
		assertEquals(Confidence.SURE, s.getConfidence());
		assertEquals(1, k.service.verifiedSure.get());
		assertEquals(1, sidebar(k).unresolved(AccountScope.ALL).sureCount());
	}

	/** The preview's "Unresolved" row is computed: a set break that pays every piece's sale clears all four. */
	@Test
	public void unresolvedRowCountsEverySaleTheAnswerPays()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, RecipeReviewRegressionTest.DHAROK_SET, 1, 4_000_000L, T);
		k.sell(A, RecipeReviewRegressionTest.HELM, 1, 1_000_000L, T + D);
		k.sell(A, RecipeReviewRegressionTest.BODY, 1, 1_200_000L, T + D + H);
		k.sell(A, RecipeReviewRegressionTest.LEGS, 1, 1_100_000L, T + D + 2 * H);
		k.sell(A, RecipeReviewRegressionTest.AXE, 1, 900_000L, T + D + 3 * H);
		k.scan();
		Suggestion helm = k.service.suggestions(AccountScope.ALL, true).stream()
			.filter(s -> s.getItemId() == RecipeReviewRegressionTest.HELM).findFirst().orElse(null);
		assertNotNull(helm);
		ChangePreview p = sidebar(k).preview(AccountScope.ALL, helm.getKey(), helm.getGuessChoice(), Period.ALL, k.clock.get());
		ChangePreview.Line row = p.getLines().stream().filter(l -> l.getLabel().equals("Unresolved")).findFirst().orElse(null);
		assertNotNull(p.getLines().toString(), row);
		assertEquals("4", row.getBefore());
		assertEquals("every piece's sale is paired", "0", row.getAfter());
		// leaving it unresolved only hides this one
		ChangePreview leave = sidebar(k).preview(AccountScope.ALL, helm.getKey(), AnswerId.LEAVE, Period.ALL, k.clock.get());
		ChangePreview.Line l = leave.getLines().stream().filter(x -> x.getLabel().equals("Unresolved")).findFirst().orElse(null);
		assertEquals("3", l.getAfter());
	}
}
