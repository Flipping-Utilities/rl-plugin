package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.OlderGroup;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.RuleSummary;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedChoice;
import com.flippingutilities.v2.ui.model.UnresolvedDetail;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/** The W5 seams over the service: list, detail, exact previews, actions with undo, backlog, inline fix, chat hint. */
public class UnresolvedSidebarTest
{
	private static UnresolvedSidebar sidebar(UnresolvedKit k)
	{
		return new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC)
			.clock(k.clock::get).accountNames(a -> a.equals(A) ? "Main" : "Alt").build());
	}

	/** Torva repair (sure recipe) + a Kept bow sold (likely), both live; the kit's listener keeps the view current. */
	private static UnresolvedKit twoSales()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 26378, 1, 300_000_000L, T);
		k.buy(A, 26394, 2, 10_000_000L, T + H);
		k.sell(A, 26384, 1, 380_000_000L, T + D);
		String bow = k.buy(A, 20997, 1, 1_402_000_000L, T);
		k.move(A, 20997, bow, 1, Pool.PERSONAL, T + H);
		k.sell(A, 20997, 1, 1_480_000_000L, T + 2 * D);
		k.service.start();
		return k;
	}

	@Test
	public void listShowsRowsWithGuessesAndWhatIsNotCounted()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		UnresolvedSnapshot u = s.unresolved(AccountScope.ALL);
		assertEquals(2, u.getRows().size());
		assertEquals(380_000_000L + 1_480_000_000L, u.getNotCounted());
		assertEquals(1, u.sureCount());
		assertEquals("recipes", u.getSureWhat());
		assertEquals(2, u.getNewCount());
		assertEquals(0, u.getOlderCount());
		assertFalse(u.isScanning());
		// kind order: missing buy first, then made from parts
		assertEquals(UnresolvedKind.MISSING_BUY, u.getRows().get(0).getKind());
		assertEquals(Confidence.LIKELY, u.getRows().get(0).getConfidence());
		assertEquals("sold 1.48B", u.getRows().get(0).getHeadline());
		assertEquals(Long.valueOf(1_480_000_000L - 5_000_000L - 1_402_000_000L), u.getRows().get(0).getGuessEffect());
		s.markSeen(AccountScope.ALL);
		assertEquals(0, s.unresolved(AccountScope.ALL).getNewCount());
		assertEquals(0, s.unresolved(AccountScope.of(UnresolvedKit.B)).getRows().size());
	}

	@Test
	public void detailAndPreviewAreEngineExact()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		String key = s.unresolved(AccountScope.ALL).getRows().get(0).getKey();
		UnresolvedDetail d = s.detail(AccountScope.ALL, key);
		assertEquals(1, d.getIndex());
		assertEquals(2, d.getTotal());
		assertTrue(d.getSaleLine(), d.getSaleLine().endsWith("Main"));
		UnresolvedChoice rec = d.getChoices().stream().filter(UnresolvedChoice::isRecommended).findFirst().orElse(null);
		assertNotNull(rec);
		assertEquals("kept", rec.getId());
		assertTrue(d.getChoices().stream().anyMatch(c -> c.isNeedsInput() && c.getId().equals("cost")));
		ChangePreview p = s.preview(AccountScope.ALL, key, "kept", Period.ALL, k.clock.get());
		assertEquals("All-time profit", p.getLines().get(0).getLabel());
		assertEquals(com.flippingutilities.v2.ui.UiFormat.gp(0), p.getLines().get(0).getBefore());
		assertEquals(com.flippingutilities.v2.ui.UiFormat.gp(73_000_000L), p.getLines().get(0).getAfter());
		assertEquals("Unresolved", p.getLines().get(1).getLabel());
		assertEquals("2", p.getLines().get(1).getBefore());
		assertEquals("1", p.getLines().get(1).getAfter());
		ChangePreview leave = s.preview(AccountScope.ALL, key, "leave", Period.ALL, k.clock.get());
		assertEquals("unchanged", leave.getLines().get(0).getAfter());
		RuleSummary r = s.rule(AccountScope.ALL, key, "kept");
		assertNotNull(r);
		assertFalse(r.isDismiss());
		assertNull(s.detail(AccountScope.of(UnresolvedKit.B), key));
	}

	@Test
	public void acceptGuessAndDismissComeWithUndo()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		SidebarActions a = s.actions(null);
		assertTrue(a.supports(SidebarActions.Kind.RESOLVE));
		assertFalse(a.supports(SidebarActions.Kind.MOVE));
		String bow = s.unresolved(AccountScope.ALL).getRows().get(0).getKey();
		ActionResult r = a.acceptGuess(AccountScope.ALL, bow);
		assertTrue(r.getMessage(), r.isOk());
		assertTrue(r.getMessage(), r.getMessage().startsWith("Used Kept"));
		assertEquals("Used Kept Twisted bow" + com.flippingutilities.v2.ui.UiFormat.DOT + "profit "
			+ com.flippingutilities.v2.ui.UiFormat.signedGp(73_000_000L), r.getMessage());
		assertEquals(1, s.unresolved(AccountScope.ALL).getRows().size());
		assertEquals(1, s.unresolved(AccountScope.ALL).getResolvedThisMonth());
		r.getUndo().run();
		assertEquals(2, s.unresolved(AccountScope.ALL).getRows().size());
		ActionResult x = a.dismiss(AccountScope.ALL, bow);
		assertTrue(x.isOk());
		assertEquals(1, s.unresolved(AccountScope.ALL).getRows().size());
		assertEquals("Left unresolved", s.resolved(AccountScope.ALL).get(0).getWhat());
		ActionResult undo = a.undoResolved(AccountScope.ALL, bow);
		assertTrue(undo.getMessage(), undo.isOk());
		assertEquals(2, s.unresolved(AccountScope.ALL).getRows().size());
		assertFalse(a.acceptGuess(AccountScope.ALL, "missing-buy:1:nope").isOk());
	}

	@Test
	public void acceptAllSureTakesOnlyTheRecipe()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		ActionResult r = s.actions(null).acceptAllSure(AccountScope.ALL);
		assertTrue(r.getMessage(), r.isOk());
		assertTrue(r.getMessage(), r.getMessage().startsWith("Accepted 1 sure guess"));
		UnresolvedSnapshot u = s.unresolved(AccountScope.ALL);
		assertEquals(1, u.getRows().size());
		assertEquals(UnresolvedKind.MISSING_BUY, u.getRows().get(0).getKind());
		r.getUndo().run();
		assertEquals(2, s.unresolved(AccountScope.ALL).getRows().size());
	}

	@Test
	public void olderThan2IsGroupedByKindAndAgeAndAnsweredInBulk()
	{
		UnresolvedKit k = new UnresolvedKit();
		// three pre-2.0 missing buys of nature runes, 400 days old, and one recent pre-2.0 one (both items were bought
		// once before, so they are not "produced")
		for (int item : new int[]{561, 554})
		{
			k.trade(A, item, true, 10, 90, T - 10 * D, true);
			k.trade(A, item, false, 10, 95, T - 9 * D, true);
		}
		for (int i = 0; i < 3; i++)
		{
			k.trade(A, 561, false, 1000, 100, T + i * H, true);
		}
		k.trade(A, 554, false, 1000, 5, T + 380 * D, true);
		k.clock.set(T + 400 * D);
		k.prices.put(561, 120L);
		k.service.start();
		UnresolvedSidebar s = sidebar(k);
		assertEquals(0, s.unresolved(AccountScope.ALL).getRows().size());
		assertEquals(4, s.unresolved(AccountScope.ALL).getOlderCount());
		OlderSnapshot o = s.older(AccountScope.ALL);
		assertEquals(4, o.getCount());
		assertEquals(2, o.getGroups().size());
		OlderGroup old = o.getGroups().stream().filter(g -> g.getAge().equals("Over 1 year")).findFirst().orElse(null);
		assertNotNull(old);
		assertEquals(3, old.getCount());
		assertEquals(UnresolvedKind.MISSING_BUY, old.getKind());
		assertTrue(old.getAnswers().stream().anyMatch(x -> x.getId().equals("leave")));
		ActionResult r = s.actions(null).answerOlder(AccountScope.ALL, old.getKey(), "leave");
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(1, s.older(AccountScope.ALL).getCount());
		r.getUndo().run();
		assertEquals(4, s.older(AccountScope.ALL).getCount());
	}

	@Test
	public void historyRowOfAMissingBuyGetsAnInlineFixAndTheTileCounts()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		long saleAt = T + 2 * D;
		LedgerSource base = new LedgerSource()
		{
			@Override
			public List<AccountRef> accounts()
			{
				return Collections.emptyList();
			}

			@Override
			public long sessionStartMs(AccountScope scope)
			{
				return 0;
			}

			@Override
			public ProfitSnapshot profit(AccountScope scope, Period period, long nowMs)
			{
				return ProfitSnapshot.builder().build();
			}

			@Override
			public HoldingsSnapshot holdings(AccountScope scope, long nowMs)
			{
				return null;
			}

			@Override
			public ItemPageSnapshot item(AccountScope scope, int itemId, ItemQuery query, long nowMs)
			{
				return ItemPageSnapshot.builder().itemId(itemId).groups(Collections.singletonList(HistoryGroup.builder().key("D").count(1).open(true)
					.entries(Collections.singletonList(HistoryEntry.builder().key("h1").kind(HistoryKind.MISSING_BUY).atMs(saleAt).qtyText("1 sold")
						.accountName("Main").build())).build())).build();
			}

			@Override
			public List<SearchHit> searchMine(AccountScope scope, String query, int max)
			{
				return Collections.emptyList();
			}
		};
		LedgerSource l = s.ledger(base);
		ItemPageSnapshot p = l.item(AccountScope.ALL, 20997, null, k.clock.get());
		assertNotNull(p.entries().get(0).getFix());
		assertEquals("Use guess", p.entries().get(0).getFix().getAcceptLabel());
		assertTrue(p.entries().get(0).getFix().getPrompt().contains("{Kept}"));
		ProfitSnapshot t = l.profit(AccountScope.ALL, Period.ALL, k.clock.get());
		assertTrue(t.isShowUnresolved());
		assertEquals(2, t.getUnresolvedCount());
		assertEquals(1_860_000_000L, t.getUnresolvedNotCounted());
		assertTrue(t.isUnresolvedNew());
	}

	@Test
	public void chatHintNamesTheGuess()
	{
		UnresolvedKit k = twoSales();
		UnresolvedSidebar s = sidebar(k);
		String sale = k.service.view().getSuggestions().stream().filter(x -> x.getDetector().equals(Det.MISSING_BUY)).findFirst()
			.get().getRecord().getAnchors().get(0);
		SaleResult r = new SaleResult(A, 20997, sale, 0, 0, 0, 0, 0, 1, 1_480_000_000L, null, T + 2 * D, true);
		String hint = s.missingBuyHint().hint(r);
		assertNotNull(hint);
		assertTrue(hint, hint.startsWith("guess: "));
		assertTrue(hint, hint.contains("Kept"));
		assertFalse(hint, hint.contains("{"));
		assertTrue(com.flippingutilities.v2.ingame.FlipChatFormatter.flipText("Twisted bow", r, 0, hint)
			.endsWith("missing buy, " + hint + ", fix it in the sidebar"));
	}

	/** Pre-2.0 stock held over a year: 12 items at {@code unit} each, and one legacy flip making {@code flipProfit}. */
	private static UnresolvedKit oldStock(long unit, long flipProfit)
	{
		UnresolvedKit k = new UnresolvedKit();
		for (int i = 0; i < 12; i++)
		{
			k.trade(A, 2000 + i, true, 1, unit, T + i * H, true);
		}
		k.trade(A, 4151, true, 1, 1_000_000L, T + D, true);
		k.trade(A, 4151, false, 1, 1_000_000L + flipProfit, T + 2 * D, true);
		k.clock.set(T + 400 * D);
		k.service.start();
		return k;
	}

	private static OlderGroup longHeld(UnresolvedSidebar s)
	{
		return s.older(AccountScope.ALL).getGroups().stream().filter(g -> g.getKind() == UnresolvedKind.LONG_HELD)
			.findFirst().orElse(null);
	}

	/**
	 * Old stock that cost more than the account ever made: "Used up" and "count as a loss" aren't offered (in the group
	 * or on a row, and refused if asked), a one-line reason says why, and "Sold or used elsewhere" closes them with no
	 * profit change.
	 */
	@Test
	public void aLossLargerThanAllTimeIsNotOfferedAndSoldElsewhereCloses()
	{
		UnresolvedKit k = oldStock(1_000_000_000L, 50_000_000L);
		UnresolvedSidebar s = sidebar(k);
		OlderGroup g = longHeld(s);
		assertNotNull(g);
		assertEquals(12, g.getCount());
		assertTrue(g.getAnswers().stream().noneMatch(a -> Det.LOSS_ANSWERS.contains(a.getId())));
		assertTrue(g.getAnswers().stream().anyMatch(a -> a.getId().equals(Det.OUTSIDE)));
		assertNotNull(g.getNote());
		assertTrue(g.getNote(), g.getNote().startsWith("Used up isn't offered"));
		ActionResult refused = s.actions(null).answerOlder(AccountScope.ALL, g.getKey(), "used");
		assertFalse(refused.isOk());
		String key = s.olderGroup(AccountScope.ALL, g.getKey()).get(0).getKey();
		UnresolvedDetail d = s.detail(AccountScope.ALL, key);
		assertTrue(d.getChoices().stream().noneMatch(c -> Det.LOSS_ANSWERS.contains(c.getId())));
		assertTrue(d.getChoices().stream().anyMatch(c -> c.getId().equals(Det.OUTSIDE)));
		assertFalse(s.actions(null).applyChoice(AccountScope.ALL, key, "used", null, false).isOk());

		long before = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
		ActionResult r = s.actions(null).answerOlder(AccountScope.ALL, g.getKey(), Det.OUTSIDE);
		assertTrue(r.getMessage(), r.isOk());
		assertEquals("closed, no profit change", before, k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit());
		assertNull("nothing long-held left", longHeld(s));
		r.getUndo().run();
		assertEquals(12, longHeld(s).getCount());
	}

	/** A loss within what the account made stays on offer. */
	@Test
	public void aLossWithinAllTimeIsOffered()
	{
		UnresolvedKit k = oldStock(1_000_000L, 500_000_000L);
		UnresolvedSidebar s = sidebar(k);
		OlderGroup g = longHeld(s);
		assertNotNull(g);
		assertNull(g.getNote());
		assertTrue(g.getAnswers().stream().anyMatch(a -> a.getId().equals("used")));
		assertTrue(g.getAnswers().stream().anyMatch(a -> a.getId().equals(Det.OUTSIDE)));
	}
}
