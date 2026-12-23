package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.junit.Before;
import org.junit.Test;

/**
 * The shell and its screens on the sample data, with synchronous executors: navigation, search, the GE chip, state
 * retention across refreshes, undo toasts and the EDT budget.
 */
public class SidebarPanelTest
{
	private static final ZoneId ZONE = ZoneId.of("America/Toronto");
	private final long now = Instant.parse("2026-12-15T19:30:00Z").toEpochMilli();
	private SampleSidebarData data;
	private SidebarViewState state;
	private SidebarController ctl;
	private SidebarPanel panel;

	@Before
	public void setUp() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		SwingUtilities.invokeAndWait(() ->
		{
			data = SampleSidebarData.novitas(now, ZONE).whatsNew(false).migrationConfirmed(true);
			state = new SidebarViewState();
			SidebarSources sources = SidebarSources.builder().live(data).ledger(data).unresolved(data).migration(data)
				.actions(data).catalog(SidebarV2Preview.catalog()).version(data::version)
				.clock(Clock.fixed(Instant.ofEpochMilli(now), ZONE)).build();
			ctl = new SidebarController(sources, state, null, Runnable::run, Runnable::run);
			panel = new SidebarPanel(ctl, null);
			panel.setSize(242, 900);
			panel.refreshAll();
		});
	}

	private static void edt(Runnable r) throws Exception
	{
		SwingUtilities.invokeAndWait(r);
	}

	@Test
	public void drillInsStackAndBackUnwinds() throws Exception
	{
		edt(() ->
		{
			assertEquals(SidebarPanel.TRADE, panel.currentCard());
			panel.openItem(11802, "Armadyl godsword");
			panel.openSwap(11802, "Armadyl godsword", "ags-1");
			assertEquals(SidebarPanel.SWAP, panel.currentCard());
			assertEquals(2, panel.depth());
			panel.back();
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
			panel.back();
			assertEquals(SidebarPanel.TRADE, panel.currentCard());
			assertEquals(0, panel.depth());
		});
	}

	/** "Delete this trade…": the user picks which one, sees what changes, and finds it in the history to bring it back. */
	@Test
	public void aTradeIsDeletedAndBroughtBackFromTheItemPage() throws Exception
	{
		edt(() ->
		{
			panel.openItem(11802, "Armadyl godsword");
			ItemScreen item = panel.screen(SidebarPanel.ITEM);
			HistoryEntry flip = row("ags-1");
			item.choose("results");
			assertEquals(Arrays.asList("Change pairing…", "Delete a trade…"), texts(item.results().buttons(flip)));
			item.results().buttons(flip).get(1).doClick();
			assertEquals(SidebarPanel.TAKE_BACK, panel.currentCard());
			TakeBackScreen s = panel.screen(SidebarPanel.TAKE_BACK);
			assertFalse("nothing is picked for the user", s.canApply());
			s.choose("sale");
			assertTrue(s.canApply());
			s.apply();
			assertEquals("back on the item", SidebarPanel.ITEM, panel.currentCard());
			HistoryEntry deleted = row("x:ags-1");
			assertEquals(HistoryKind.DELETED, deleted.getKind());
			assertEquals(Arrays.asList("Bring it back"), texts(item.results().buttons(deleted)));
			item.results().buttons(deleted).get(0).doClick();
			assertEquals(HistoryKind.FLIP, row("ags-1").getKind());
			HistoryEntry kept = flip.toBuilder().swappable(false).editable(false).locked("Kept as 1.x had it").build();
			assertEquals(Collections.emptyList(), item.results().buttons(kept));
		});
	}

	private HistoryEntry row(String key)
	{
		return data.item(AccountScope.ALL, 11802, ItemQuery.all(Period.ALL), now).entries().stream()
			.filter(e -> e.getKey().equals(key)).findFirst().orElseThrow(() -> new AssertionError(key));
	}

	private static List<String> texts(List<com.flippingutilities.v2.ui.components.FlatButton> items)
	{
		return items.stream().map(com.flippingutilities.v2.ui.components.FlatButton::getText).collect(java.util.stream.Collectors.toList());
	}

	@Test
	public void openingTheSamePageTwiceDoesNotStackIt() throws Exception
	{
		edt(() ->
		{
			panel.openItem(4151, "Abyssal whip");
			panel.openItem(4151, "Abyssal whip");
			assertEquals(1, panel.depth());
		});
	}

	@Test
	public void tabIsRememberedAndShowingATabPopsDrillIns() throws Exception
	{
		edt(() ->
		{
			panel.showTab(SidebarPanel.PROFIT);
			assertEquals(SidebarViewState.TAB_PROFIT, state.getTab());
			panel.openHoldings();
			panel.showTab(SidebarPanel.PROFIT);
			assertEquals(SidebarPanel.PROFIT, panel.currentCard());
			assertEquals(0, panel.depth());
		});
	}

	@Test
	public void searchListsYourItemsFirstAndClearingRestoresThePage() throws Exception
	{
		edt(() ->
		{
			panel.openItem(11802, "Armadyl godsword");
			panel.searchField().setText("ab");
			assertEquals(SidebarPanel.SEARCH, panel.currentCard());
			SearchScreen search = panel.screen(SidebarPanel.SEARCH);
			List<SearchHit> hits = search.hits();
			assertTrue(hits.get(0).isMine());
			assertEquals("Abyssal whip", hits.get(0).getName());
			assertTrue(hits.stream().anyMatch(h -> !h.isMine()));
			assertEquals(1, hits.stream().filter(h -> h.getItemId() == 4151).count());
			panel.searchField().setText("");
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
			assertEquals(1, panel.depth());
		});
	}

	@Test
	public void enterOpensTheFirstHitAndClearsTheField() throws Exception
	{
		edt(() ->
		{
			panel.searchField().setText("bludg");
			SearchScreen search = panel.screen(SidebarPanel.SEARCH);
			assertTrue(search.openFirst());
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
			assertEquals("", panel.searchField().getText());
			ItemScreen item = panel.screen(SidebarPanel.ITEM);
			assertEquals(13263, item.itemId());
		});
	}

	@Test
	public void geChipTakesOverTheSearchAndClearingGoesBack() throws Exception
	{
		edt(() ->
		{
			panel.showTab(SidebarPanel.PROFIT);
			panel.focusGeItem(4151, "Abyssal whip");
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
			assertTrue(panel.geChip().isVisible());
			assertFalse(panel.searchField().isVisible());
			// another GE pick replaces the page instead of stacking deeper
			panel.focusGeItem(11802, "Armadyl godsword");
			assertEquals(1, panel.depth());
			panel.clearGeItem();
			assertEquals(SidebarPanel.PROFIT, panel.currentCard());
			assertFalse(panel.geChip().isVisible());
			assertTrue(panel.searchField().isVisible());
		});
	}

	@Test
	public void openHoldingsSurviveRefreshes() throws Exception
	{
		edt(() ->
		{
			panel.openHoldings();
			HoldingsScreen h = panel.screen(SidebarPanel.HOLDINGS);
			h.toggle("h-whip");
			Object line = h.line("h-whip");
			panel.refreshAll();
			panel.refreshAll();
			assertEquals("h-whip", h.openedKey());
			assertSame(line, h.line("h-whip"));
			assertTrue(h.line("h-whip").getParent().isAncestorOf(h.detail()));
		});
	}

	@Test
	public void keyedListReusesRowComponents()
	{
		JPanel container = new JPanel();
		KeyedList<String, String, JLabel> list = new KeyedList<>(container, s -> s, s -> new JLabel(), JLabel::setText);
		list.update(Arrays.asList("a", "b"));
		JLabel a = list.get("a");
		assertFalse(list.update(Arrays.asList("a", "b")));
		assertSame(a, list.get("a"));
		assertTrue(list.update(Arrays.asList("b", "a")));
		assertSame(a, list.get("a"));
		assertEquals(2, container.getComponentCount());
	}

	@Test
	public void editsShowAnUndoToastThatRevertsThem() throws Exception
	{
		edt(() ->
		{
			panel.openHoldings();
			ctl.act(() -> data.move(AccountScope.of(SampleSidebarData.NOVITAS), "h-ags", MoveTarget.KEPT, 2, false));
			assertTrue(panel.toastView().isVisible());
			assertTrue(panel.toastView().text(), panel.toastView().text().contains("Kept"));
			assertTrue(panel.toastView().undoButton().isVisible());
			assertEquals(MoveTarget.KEPT, typeOf(11802));
			panel.toastView().undoButton().doClick();
			assertEquals(MoveTarget.FLIP, typeOf(11802));
			assertEquals("Undone", panel.toastView().text());
		});
	}

	private MoveTarget typeOf(int itemId)
	{
		return data.holdings(AccountScope.of(SampleSidebarData.NOVITAS), now).getRows().stream()
			.filter(r -> r.getItemId() == itemId).findFirst().map(HoldingRow::getType).orElse(null);
	}

	@Test
	public void warmRefreshesStayUnderTheEdtBudget() throws Exception
	{
		for (String card : Arrays.asList(SidebarPanel.TRADE, SidebarPanel.PROFIT, SidebarPanel.HOLDINGS))
		{
			long[] best = {Long.MAX_VALUE};
			edt(() ->
			{
				if (SidebarPanel.HOLDINGS.equals(card))
				{
					panel.openHoldings();
				}
				else
				{
					panel.showTab(card);
				}
				for (int i = 0; i < 12; i++)
				{
					long t0 = System.nanoTime();
					panel.refreshAll();
					best[0] = Math.min(best[0], System.nanoTime() - t0);
				}
			});
			assertTrue(card + " refresh took " + best[0] / 1e6 + " ms", best[0] < SidebarController.EDT_BUDGET_NANOS);
		}
	}

	@Test
	public void accountsAreKeyedByIdWithAnAllAccountsChoice() throws Exception
	{
		edt(() ->
		{
			assertNotNull(ctl.scopedAccount());
			assertEquals(SampleSidebarData.NOVITAS, ctl.scope().getAccountId());
			assertTrue(panel.accountButton().options().contains("All accounts"));
			panel.accountButton().pick("All accounts");
			assertTrue(ctl.scope().isAll());
			assertTrue(state.isAllAccounts());
		});
	}

	@Test
	public void theStarOfTheItemPageIsATwoWayButton() throws Exception
	{
		edt(() ->
		{
			panel.openItem(4151, "Abyssal whip");
			ItemScreen item = panel.screen(SidebarPanel.ITEM);
			boolean was = data.starred(AccountScope.ALL, 4151);
			String before = item.star().accessibleText();
			item.star().press();
			assertEquals(!was, data.starred(AccountScope.ALL, 4151));
			assertFalse(before.equals(item.star().accessibleText()));
			item.star().press();
			assertEquals(was, data.starred(AccountScope.ALL, 4151));
			assertEquals(before, item.star().accessibleText());
		});
	}

	/** Nothing the player set up for one item applies to the next one. */
	@Test
	public void anotherItemStartsUnfiltered() throws Exception
	{
		edt(() ->
		{
			panel.openItem(11802, "Armadyl godsword");
			ItemScreen item = panel.screen(SidebarPanel.ITEM);
			item.choose("results");
			item.filter().pick("Kept (1)");
			assertEquals("Kept", item.filter().getText());
			panel.openItem(4151, "Abyssal whip");
			assertEquals("All results", item.filter().getText());
		});
	}

	/** A price tick or a new period keeps the item page's history components: hover and focus stay on them. */
	@Test
	public void itemHistoryIsUpdatedInPlace() throws Exception
	{
		edt(() ->
		{
			panel.openItem(11802, "Armadyl godsword");
			ItemScreen item = panel.screen(SidebarPanel.ITEM);
			item.choose("results");
			java.awt.Component[] before = item.results().getComponents();
			assertTrue(before.length > 1);
			panel.refreshAll();
			org.junit.Assert.assertArrayEquals(before, item.results().getComponents());
			state.setItemPeriod(com.flippingutilities.v2.ui.model.Period.Kind.ALL.name());
			item.refresh();
			org.junit.Assert.assertArrayEquals(before, item.results().getComponents());
		});
	}

	/** "All time" for a heavy flipper: the first 50 rows, then "Show more" adds 50 at a time. */
	@Test
	public void profitListShowsFiftyRowsThenMore() throws Exception
	{
		edt(() ->
		{
			panel.showTab(SidebarPanel.PROFIT);
			ProfitTab profit = panel.screen(SidebarPanel.PROFIT);
			List<com.flippingutilities.v2.ui.model.ProfitRow> items = new java.util.ArrayList<>();
			for (int i = 0; i < 120; i++)
			{
				items.add(com.flippingutilities.v2.ui.model.ProfitRow.builder().key("i" + i).itemId(1000 + i).name("Item " + i)
					.profit(i * 1000L).flips(1).build());
			}
			profit.bind(com.flippingutilities.v2.ui.model.ProfitSnapshot.builder()
				.period(com.flippingutilities.v2.ui.model.Period.ALL).hasHistory(true).items(items).build());
			assertEquals(ProfitTab.ROWS, profit.rows().size());
			// sorted by profit, highest first, before the cap
			assertTrue(profit.rows().get("i119") != null);
			assertTrue(profit.rows().get("i0") == null);
			assertTrue(profit.showMoreButton().isVisible());
			assertEquals("Show 50 more (70 left)", profit.showMoreButton().getText());
			profit.showMoreButton().doClick();
			profit.showMoreButton().doClick();
			assertEquals(120, profit.rows().size());
			assertFalse(profit.showMoreButton().isVisible());
		});
	}

	@Test
	public void resolvedRowsAreKeyedAndKeptAcrossRefreshes() throws Exception
	{
		edt(() ->
		{
			UnresolvedResolvedScreen screen = new UnresolvedResolvedScreen(ctl, panel);
			com.flippingutilities.v2.ui.model.ResolvedRow a = new com.flippingutilities.v2.ui.model.ResolvedRow("a", 4151, "Abyssal whip", "Made from parts", now, null, java.util.Collections.emptyList());
			com.flippingutilities.v2.ui.model.ResolvedRow b = new com.flippingutilities.v2.ui.model.ResolvedRow("b", 11802, "Armadyl godsword", "Used Kept stock", now, null, java.util.Collections.emptyList());
			screen.bind(Arrays.asList(a, b));
			java.awt.Container rows = (java.awt.Container) screen.body.getComponent(0);
			java.awt.Component first = rows.getComponent(0);
			screen.bind(Arrays.asList(a, b));
			screen.bind(Arrays.asList(a));
			assertSame(first, rows.getComponent(0));
			assertEquals(1, rows.getComponentCount());
		});
	}

	@Test
	public void olderGroupsAreKeyedAndKeepAnOpenedWhy() throws Exception
	{
		edt(() ->
		{
			UnresolvedOlderScreen screen = new UnresolvedOlderScreen(ctl, panel);
			com.flippingutilities.v2.ui.model.UnresolvedGroup g = com.flippingutilities.v2.ui.model.UnresolvedGroup.builder().key("MISSING_BUY|old")
				.kind(com.flippingutilities.v2.ui.model.UnresolvedKind.values()[0]).age("Over 1 year").count(3).atCost(1_000_000)
				.note("Why this group").build();
			screen.bind(com.flippingutilities.v2.ui.model.OlderSnapshot.builder().count(3).atCost(1_000_000).groups(Arrays.asList(g)).build());
			java.awt.Container groups = (java.awt.Container) screen.body.getComponent(2);
			assertEquals(2, groups.getComponentCount()); // the kind heading, then the group card
			java.awt.Container card = (java.awt.Container) groups.getComponent(1);
			com.flippingutilities.v2.ui.components.Disclosure why = null;
			for (java.awt.Component c : card.getComponents())
			{
				if (c instanceof com.flippingutilities.v2.ui.components.Disclosure)
				{
					why = (com.flippingutilities.v2.ui.components.Disclosure) c;
				}
			}
			assertNotNull(why);
			why.setOpen(true);
			screen.bind(com.flippingutilities.v2.ui.model.OlderSnapshot.builder().count(4).atCost(2_000_000)
				.groups(Arrays.asList(com.flippingutilities.v2.ui.model.UnresolvedGroup.builder().key("MISSING_BUY|old").kind(g.getKind())
					.age("Over 1 year").count(4).atCost(2_000_000).note("Why this group").build())).build());
			assertSame(card, groups.getComponent(1));
			assertTrue(why.isOpen());
		});
	}

	@Test
	public void portedScreensOpenFromAboutAndGoBack() throws Exception
	{
		edt(() ->
		{
			panel.openAbout();
			AboutScreen about = panel.screen(SidebarPanel.ABOUT);
			assertFalse("hidden without a source", button(about, "Offer setup hotkeys…").isVisible());

			ctl = new SidebarController(SidebarV2Preview.withSurfaces(ctl.sources()), state, null, Runnable::run, Runnable::run);
			panel = new SidebarPanel(ctl, null);
			panel.setSize(242, 900);
			panel.refreshAll();
			panel.openAbout();
			about = panel.screen(SidebarPanel.ABOUT);
			assertTrue(button(about, "Offer setup hotkeys…").isVisible());
			button(about, "Custom recipes…").doClick();
			assertEquals(SidebarPanel.CUSTOM_RECIPES, panel.currentCard());
			panel.back();
			button(about, "Offer setup hotkeys…").doClick();
			assertEquals(SidebarPanel.OFFER_SETUP, panel.currentCard());
			assertEquals(2, panel.depth());
			panel.back();
			panel.back();
			assertEquals(SidebarPanel.TRADE, panel.currentCard());

			panel.openGeImport();
			assertEquals(SidebarPanel.GE_IMPORT, panel.currentCard());
			assertEquals(1, panel.depth());
		});
	}

	private static com.flippingutilities.v2.ui.components.FlatButton button(java.awt.Container c, String text)
	{
		for (java.awt.Component k : c.getComponents())
		{
			if (k instanceof com.flippingutilities.v2.ui.components.FlatButton
				&& text.equals(((com.flippingutilities.v2.ui.components.FlatButton) k).getText()))
			{
				return (com.flippingutilities.v2.ui.components.FlatButton) k;
			}
			if (k instanceof java.awt.Container)
			{
				com.flippingutilities.v2.ui.components.FlatButton b = button((java.awt.Container) k, text);
				if (b != null)
				{
					return b;
				}
			}
		}
		return null;
	}
}
