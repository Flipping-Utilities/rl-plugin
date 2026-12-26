package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.TradeChoice;
import com.flippingutilities.v2.unresolved.AnswerId;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * "Delete this trade…" on the item page: what the row offers, that the preview says what happens, undo, bringing it back
 * later, for trades of any origin and from a client that isn't the writer.
 */
public class TradeEditsTest extends MultiClientFixture
{
	private static final String A = "9701", B = "9702";
	/** Items the seeded 1.x files don't have. */
	private static final int HELM = 30_001, PLATE = 30_002, SET = 30_003;
	private static final AccountScope SCOPE = AccountScope.of(A);

	private LedgerSidebarSource source(Client c)
	{
		Stars stars = new Stars(() -> c.rt, Runnable::run);
		stars.runtimeChanged();
		return new LedgerSidebarSource(() -> c.rt, new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			@Override
			public ZoneId zone()
			{
				return ZoneOffset.UTC;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}

			@Override
			public Set<Integer> starred(Set<String> accounts)
			{
				return stars.starred(accounts);
			}

			@Override
			public Runnable setStarred(Set<String> accounts, int itemId, String name, boolean starred)
			{
				return stars.set(accounts, itemId, name, starred);
			}

			@Override
			public String searchCode(Set<String> accounts, int itemId)
			{
				return stars.codeOf(accounts, itemId);
			}

			@Override
			public Runnable setSearchCode(Set<String> accounts, int itemId, String name, String code)
			{
				return stars.setCode(accounts, itemId, name, code);
			}
		}, LedgerSidebarSource.NO_LIVE, new AccountDirectory(() -> c.rt), id -> "Item " + id);
	}

	private void add(Client c, String account, String id, int item, boolean buy, long qty, long each)
	{
		long at = now.addAndGet(60_000);
		TradeRecord t = TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).slot(0).offerPrice(each).totalQty(qty)
			.filledQty(qty).spent(qty * each).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
		FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(qty).spent(qty * each)
			.atMin(at).atMax(at).quality(Quality.LIVE).build();
		c.rt.engine().append(account, Arrays.asList(t, f)).join();
	}

	private ItemPageSnapshot page(LedgerSidebarSource s, AccountScope scope, int item)
	{
		return s.item(scope, item, ItemQuery.all(Period.ALL), now.get());
	}

	private List<HistoryEntry> rows(LedgerSidebarSource s, int item, HistoryKind kind)
	{
		return page(s, SCOPE, item).entries().stream().filter(e -> e.getKind() == kind).collect(Collectors.toList());
	}

	private HistoryEntry only(LedgerSidebarSource s, int item, HistoryKind kind)
	{
		List<HistoryEntry> r = rows(s, item, kind);
		assertEquals(kind + " of " + page(s, SCOPE, item).entries(), 1, r.size());
		return r.get(0);
	}

	private static TradeChoice pick(Collection<TradeChoice> choices, String start)
	{
		return choices.stream().filter(x -> x.getText().startsWith(start)).findFirst()
			.orElseThrow(() -> new AssertionError(start + " in " + choices));
	}

	private static String after(ChangePreview p, String what)
	{
		return p.getLines().stream().filter(l -> l.getLabel().equals(what)).findFirst().map(ChangePreview.Line::getAfter).orElse(null);
	}

	private Client upgraded(long seed, int trades) throws Exception
	{
		String name = seed(seed, trades, A);
		Client c = client();
		awaitUpgraded(c, name);
		return c;
	}

	private static long held(Client c, String account, int item)
	{
		LedgerPosition p = c.rt.snapshot().position(account, item);
		return p == null ? 0 : p.getHeldQty();
	}

	@Test
	public void theWrongHalfOfAFlipIsPickedAndUndone() throws Exception
	{
		Client c = upgraded(701, 3);
		LedgerSidebarSource s = source(c);
		add(c, A, "b1", HELM, true, 10, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		String before = view(c.rt);
		HistoryEntry flip = only(s, HELM, HistoryKind.FLIP);
		assertTrue(flip.isEditable());
		List<TradeChoice> of = s.tradesOf(SCOPE, HELM, flip.getKey());
		assertEquals("the sale first: " + of, Arrays.asList("Sold 10 at 150", "Bought 10 at 100"),
			of.stream().map(TradeChoice::getText).collect(Collectors.toList()));

		String sale = pick(of, "Sold").getKey();
		ChangePreview p = s.previewTakeBack(HELM, sale);
		assertEquals(p.toString(), UiFormat.gp(0), after(p, "Profit, all time"));
		assertEquals(p.toString(), "10", after(p, "You hold"));
		assertEquals("only looked at", before, view(c.rt));

		ActionResult r = s.takeBack(HELM, sale);
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(10, held(c, A, HELM));
		assertTrue(rows(s, HELM, HistoryKind.FLIP).isEmpty());
		HistoryEntry deleted = only(s, HELM, HistoryKind.DELETED);
		assertFalse("once", deleted.isEditable());
		assertFalse("twice is refused", s.takeBack(HELM, sale).isOk());
		assertNull(s.previewTakeBack(HELM, sale));

		r.getUndo().run();
		assertEquals(totals(before), totals(view(c.rt)));
		assertTrue(rows(s, HELM, HistoryKind.DELETED).isEmpty());
	}

	/** Without its buy, the sale is still on the page: it can be the wrong one too. */
	@Test
	public void aSaleWithoutABuyIsListedAndCanGoToo() throws Exception
	{
		Client c = upgraded(702, 3);
		LedgerSidebarSource s = source(c);
		add(c, A, "b1", HELM, true, 6, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		assertEquals("the units no buy is known of", "4 sold", only(s, HELM, HistoryKind.MISSING_BUY).getQtyText());

		String buy = pick(s.tradesOf(SCOPE, HELM, only(s, HELM, HistoryKind.FLIP).getKey()), "Bought").getKey();
		ChangePreview p = s.previewTakeBack(HELM, buy);
		assertEquals(p.toString(), "+6", after(p, "Sold without a known buy"));
		assertEquals(p.toString(), "0", after(p, "You hold"));
		assertTrue(s.takeBack(HELM, buy).isOk());
		HistoryEntry sale = only(s, HELM, HistoryKind.MISSING_BUY);
		assertEquals("10 sold", sale.getQtyText());
		assertTrue(sale.isEditable());

		assertTrue(s.takeBack(HELM, s.tradesOf(SCOPE, HELM, sale.getKey()).get(0).getKey()).isOk());
		assertTrue(rows(s, HELM, HistoryKind.MISSING_BUY).isEmpty());
		assertEquals(2, rows(s, HELM, HistoryKind.DELETED).size());
	}

	@Test
	public void itIsBroughtBackAfterARestart() throws Exception
	{
		String name = seed(703, 3, A);
		Client c = client();
		awaitUpgraded(c, name);
		add(c, A, "b1", HELM, true, 10, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		String before = view(c.rt);
		LedgerSidebarSource s = source(c);
		HistoryEntry flip = only(s, HELM, HistoryKind.FLIP);
		assertTrue(s.takeBack(HELM, pick(s.tradesOf(SCOPE, HELM, flip.getKey()), "Bought").getKey()).isOk());
		close(c);

		now.addAndGet(40L * 86_400_000);
		Client d = client();
		awaitUpgraded(d, name);
		LedgerSidebarSource t = source(d);
		HistoryEntry deleted = only(t, HELM, HistoryKind.DELETED);
		ActionResult r = t.bringBack(HELM, deleted.getKey());
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(totals(before), totals(view(d.rt)));
		assertTrue(rows(t, HELM, HistoryKind.DELETED).isEmpty());
		assertTrue("and it can be deleted again", only(t, HELM, HistoryKind.FLIP).isEditable());

		r.getUndo().run();
		assertEquals("undone: deleted again", 1, rows(t, HELM, HistoryKind.DELETED).size());
	}

	/**
	 * The purchase of a sale is deleted, and the player says what the units cost instead. When the purchase comes back, its sale has it again,
	 * and what was entered goes: else it would be in stock for good. Not what was said of a sale that has no other purchase.
	 */
	@Test
	public void whatItCostGoesWhenItsPurchaseIsBack() throws Exception
	{
		String name = seed(706, 3, A);
		Client c = client();
		awaitUpgraded(c, name);
		add(c, A, "b1", HELM, true, 10, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		String before = view(c.rt);
		add(c, A, "s2", HELM, false, 3, 160);
		LedgerSidebarSource s = source(c);
		HistoryEntry flip = only(s, HELM, HistoryKind.FLIP);
		assertTrue(s.takeBack(HELM, pick(s.tradesOf(SCOPE, HELM, flip.getKey()), "Bought").getKey()).isOk());
		now.addAndGet(60_000);
		assertEquals(2, costs(c, "120"));
		assertEquals("[]", rows(s, HELM, HistoryKind.MISSING_BUY).toString());
		String answered = totals(view(c.rt));
		now.addAndGet(60_000);
		ActionResult r = s.bringBack(HELM, only(s, HELM, HistoryKind.DELETED).getKey());
		assertTrue(r.getMessage(), r.isOk());
		assertTrue(r.getMessage(), r.getMessage().contains("instead of the cost"));
		assertNull("none in stock", c.rt.snapshot().position(A, HELM));
		assertEquals("the other sale keeps its cost", "[]", rows(s, HELM, HistoryKind.MISSING_BUY).toString());
		assertEquals(10 * (150 - 3 - 100) + 3 * (160 - 3 - 120), c.rt.engine().itemHistory(A, HELM).join().getTransactions().stream()
			.mapToLong(x -> x.getProfit()).sum());

		r.getUndo().run();
		assertEquals("undone", answered, totals(view(c.rt)));
	}

	/** Answers every sale of the helm without a purchase. */
	private int costs(Client c, String cost)
	{
		try (UnresolvedService review = new UnresolvedService(c.rt.engine(), UnresolvedService.Options.builder().clock(now::get).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			List<String> keys = review.view().getSuggestions().stream().map(q -> q.getKey()).filter(k -> k.startsWith("missing-buy:" + HELM + ":"))
				.collect(Collectors.toList());
			keys.forEach(k -> review.accept(k, AnswerId.COST, cost, false, false));
			return keys.size();
		}
	}

	/** A trade 1.x added a second time from the GE history was never counted. Deleted too (a 1.x client with sync), it can't come back. */
	@Test
	public void aRepeatedTradeIsntOfferedAsDeleted() throws Exception
	{
		String name = seed(704, 3, A);
		Client c = client();
		awaitUpgraded(c, name);
		add(c, A, "b1", HELM, true, 10, 100);
		add(c, A, "b2", HELM, true, 10, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		for (String id : new String[]{"b1", "b2"})
		{
			TradeRecord t = trade(c, id);
			c.rt.engine().append(A, Collections.singletonList(t.toBuilder().deleted(true).excluded(id.equals("b2"))
				.extra(id.equals("b2") ? "{\"v1dup\":\"b1\"}" : null).modifiedAt(now.addAndGet(1_000)).build())).join();
		}
		LedgerSidebarSource s = source(c);
		HistoryEntry deleted = only(s, HELM, HistoryKind.DELETED);
		assertTrue(deleted.getKey(), deleted.getKey().endsWith(":b1"));
		assertFalse(s.bringBack(HELM, deleted.getKey().replace(":b1", ":b2")).isOk());
		assertTrue(s.bringBack(HELM, deleted.getKey()).isOk());
		assertTrue(rows(s, HELM, HistoryKind.DELETED).isEmpty());
		assertEquals(1, rows(s, HELM, HistoryKind.FLIP).size());
	}

	private TradeRecord trade(Client c, String id)
	{
		return new TradeEdits(() -> c.rt, () -> java.time.ZoneOffset.UTC).read(A, HELM).trade(id);
	}

	/** Without transaction ids: a flip made again is another one. */
	private static String totals(String view)
	{
		return Arrays.stream(view.split("\n")).filter(l -> !l.startsWith(" tx ") && !l.startsWith(" answers ")).collect(Collectors.joining("\n"));
	}

	/** Every trade of an imported 1.x history: the preview is what happens, and the undo puts everything back. */
	@Test
	public void tradesOfA1xFile() throws Exception
	{
		Client c = upgraded(704, 40);
		LedgerSidebarSource s = source(c);
		Set<Integer> items = new TreeSet<>(c.rt.snapshot().getActivity().get(A).keySet());
		int done = 0;
		for (int item : items)
		{
			ItemPageSnapshot page = page(s, SCOPE, item);
			for (HistoryEntry e : page.entries())
			{
				if (!e.isEditable())
				{
					continue;
				}
				for (TradeChoice x : s.tradesOf(SCOPE, item, e.getKey()))
				{
					String before = totals(view(c.rt));
					ChangePreview p = s.previewTakeBack(item, x.getKey());
					assertNotNull(x.toString(), p);
					ActionResult r = s.takeBack(item, x.getKey());
					assertTrue(r.getMessage(), r.isOk());
					assertEquals(x + " " + p, after(p, "You hold"), UiFormat.qty(held(c, A, item)));
					if (after(p, "Profit, all time") != null)
					{
						assertEquals(x + " " + p, after(p, "Profit, all time"), UiFormat.gp(profit(c, item)));
					}
					r.getUndo().run();
					assertEquals(x.toString(), before, totals(view(c.rt)));
					done++;
				}
			}
		}
		assertTrue(done + " trades", done > 20);
	}

	private static long profit(Client c, int item)
	{
		long out = 0;
		for (TransactionRecord x : c.rt.engine().itemHistory(A, item).join().getTransactions())
		{
			out += x.getProfit() == null ? 0 : x.getProfit();
		}
		return out;
	}

	@Test
	public void aClientThatIsntTheWriterDeletesAndBringsBack() throws Exception
	{
		String name = seed(705, 5, A);
		Client w = client();
		awaitUpgraded(w, name);
		add(w, A, "b1", HELM, true, 10, 100);
		add(w, A, "s1", HELM, false, 10, 150);
		Client f = client();
		settle();
		assertFalse(f.rt.isWriter());
		LedgerSidebarSource s = source(f);
		assertTrue(s.takeBack(HELM, pick(s.tradesOf(SCOPE, HELM, only(s, HELM, HistoryKind.FLIP).getKey()), "Sold").getKey()).isOk());
		settle();
		assertEquals(10, held(w, A, HELM));
		assertEquals(view(w.rt), view(f.rt));
		HistoryEntry there = only(source(w), HELM, HistoryKind.DELETED);
		assertTrue(source(w).bringBack(HELM, there.getKey()).isOk());
		settle();
		assertEquals(0, held(f, A, HELM));
		assertEquals(view(w.rt), view(f.rt));
	}

	@Test
	public void aRecipeIsUndoneFromItsRow() throws Exception
	{
		Client c = upgraded(706, 3);
		LedgerSidebarSource s = source(c);
		add(c, A, "h", HELM, true, 2, 100);
		add(c, A, "p", PLATE, true, 2, 200);
		add(c, A, "set", SET, false, 2, 500);
		RecipeNode tree = RecipeNode.builder().itemId(SET).qty(2L).child(RecipeNode.builder().itemId(HELM).qty(2L).build())
			.child(RecipeNode.builder().itemId(PLATE).qty(2L).build()).build();
		c.rt.engine().apply(A, DecisionRecord.builder().id("made").account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE)
			.ref("f:set:0").from(0L).to(2L).pinned(true).madeAt(now.get()).origin(Origin.USER).tree(tree).build(), SET).join();
		String before = view(c.rt);
		HistoryEntry row = only(s, SET, HistoryKind.RECIPE);
		List<TradeChoice> of = s.tradesOf(SCOPE, SET, row.getKey());
		assertEquals("the recipe, and this item's own trade: " + of, 2, of.size());
		String recipe = pick(of, "Not a recipe").getKey();
		ChangePreview p = s.previewTakeBack(SET, recipe);
		assertTrue(p.toString(), after(p, "Profit").startsWith("-"));
		ActionResult r = s.takeBack(SET, recipe);
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(2, held(c, A, HELM));
		assertEquals(2, held(c, A, PLATE));
		assertEquals("2 sold", only(s, SET, HistoryKind.MISSING_BUY).getQtyText());
		r.getUndo().run();
		assertEquals(totals(before), totals(view(c.rt)));

		// deleting what was sold takes the recipe with it, and gives the parts back
		row = only(s, SET, HistoryKind.RECIPE);
		assertTrue(s.takeBack(SET, pick(s.tradesOf(SCOPE, SET, row.getKey()), "Sold").getKey()).isOk());
		assertEquals(2, held(c, A, HELM));
		assertTrue(rows(s, SET, HistoryKind.RECIPE).isEmpty());
		assertTrue(s.bringBack(SET, only(s, SET, HistoryKind.DELETED).getKey()).isOk());
		assertEquals("the recipe comes back with it", totals(before), totals(view(c.rt)));
	}

	@Test
	public void resultsKeptAsIn1xSayWhyNot() throws Exception
	{
		String name = seed(707, 30, A);
		Client c = client();
		awaitUpgraded(c, name);
		assertTrue(c.rt.review(A).join());
		await("review numbers", () -> c.rt.statusOf(A).getState() == MigrationStatus.State.REVIEW && c.rt.statusOf(A).getPreview() != null);
		c.rt.apply(name + ".json", MigrationMode.HYBRID, Collections.emptyMap());
		await("rebuilt", () -> c.rt.statusOf(A).getState() == MigrationStatus.State.CONFIRMED);
		LedgerSidebarSource s = source(c);
		int locked = 0;
		for (int item : new TreeSet<>(c.rt.snapshot().getActivity().get(A).keySet()))
		{
			for (HistoryEntry e : page(s, SCOPE, item).entries())
			{
				if (e.getLocked() != null)
				{
					locked++;
					assertFalse(e.isEditable());
					assertTrue(s.tradesOf(SCOPE, item, e.getKey()).isEmpty());
				}
				assertFalse("1.x sales aren't asked about: " + e, e.getKind() == HistoryKind.MISSING_BUY);
			}
		}
		assertTrue(locked > 3);

		// what is traded from here on can be
		add(c, A, "b1", HELM, true, 10, 100);
		add(c, A, "s1", HELM, false, 10, 150);
		assertTrue(s.takeBack(HELM, pick(s.tradesOf(SCOPE, HELM, only(s, HELM, HistoryKind.FLIP).getKey()), "Sold").getKey()).isOk());
		assertEquals(10, held(c, A, HELM));
	}

	@Test
	public void withAllAccountsShownTheRowsOwnAccountIsChanged() throws Exception
	{
		String a = seed(708, 3, A);
		String b = seed(709, 3, B);
		Client c = client();
		awaitUpgraded(c, a);
		awaitUpgraded(c, b);
		LedgerSidebarSource s = source(c);
		for (String account : Arrays.asList(A, B))
		{
			add(c, account, "b-" + account, HELM, true, 10, 100);
			add(c, account, "s-" + account, HELM, false, 10, 150);
		}
		HistoryEntry ofB = page(s, AccountScope.ALL, HELM).entries().stream().filter(e -> b.equals(e.getAccountName())).findFirst().get();
		List<TradeChoice> of = s.tradesOf(AccountScope.ALL, HELM, ofB.getKey());
		assertEquals(2, of.size());
		assertTrue(s.takeBack(HELM, pick(of, "Sold").getKey()).isOk());
		assertEquals(0, held(c, A, HELM));
		assertEquals(10, held(c, B, HELM));
		List<HistoryEntry> deleted = new ArrayList<>(page(s, AccountScope.ALL, HELM).entries());
		deleted.removeIf(e -> e.getKind() != HistoryKind.DELETED);
		assertEquals("listed once", 1, deleted.size());
	}

	/** The page's star says what it is, and pressing it again takes it away, also with All accounts shown. */
	@Test
	public void theStarComesAndGoes() throws Exception
	{
		Client c = upgraded(711, 3);
		LedgerSidebarSource s = source(c);
		for (AccountScope scope : Arrays.asList(SCOPE, AccountScope.ALL))
		{
			assertFalse(page(s, scope, HELM).isStarred());
			assertTrue(s.setStarred(scope, HELM, "Helm", true).isOk());
			assertTrue(page(s, scope, HELM).isStarred());
			ActionResult off = s.setStarred(scope, HELM, "Helm", false);
			assertTrue(off.getMessage(), off.isOk());
			assertFalse(page(s, scope, HELM).isStarred());
			off.getUndo().run();
			assertTrue(page(s, scope, HELM).isStarred());
			assertTrue(s.setStarred(scope, HELM, "Helm", false).isOk());
		}
	}

	@Test
	public void theSearchCodeOfAStar() throws Exception
	{
		Client c = upgraded(710, 3);
		LedgerSidebarSource s = source(c);
		assertNull(s.searchCode(SCOPE, HELM));
		assertFalse("not starred", s.setSearchCode(SCOPE, HELM, "Helm", "h").isOk());
		assertTrue(s.setStarred(SCOPE, HELM, "Helm", true).isOk());
		assertEquals("1", s.searchCode(SCOPE, HELM));
		assertFalse(s.setSearchCode(SCOPE, HELM, "Helm", "  ").isOk());
		ActionResult r = s.setSearchCode(SCOPE, HELM, "Helm", " set 2 ");
		assertTrue(r.getMessage(), r.isOk());
		assertEquals("set 2", s.searchCode(SCOPE, HELM));
		assertEquals("another client has it too", "set 2", source(client()).searchCode(SCOPE, HELM));
		r.getUndo().run();
		assertEquals("1", s.searchCode(SCOPE, HELM));
	}
}
