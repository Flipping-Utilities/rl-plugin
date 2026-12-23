package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.v2.runtime.HoldingScenes;
import com.flippingutilities.v2.runtime.ItemScenes;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.ItemLine;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.model.SearchHit;
import java.awt.Component;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.SwingUtilities;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Holdings and the search as a player uses them, over the real ledger of {@link HoldingScenes}. */
public class HoldingsScreenTest
{
	private static final String RAPIER = ItemScenes.NOVITAS + ":" + HoldingScenes.RAPIER + ":";

	private ItemScenes scenes;
	private SidebarPanel panel;
	private HoldingsScreen page;

	@Before
	public void open() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		scenes = HoldingScenes.usual();
		edt(() ->
		{
			panel = HoldingsRenders.sidebar(scenes);
			panel.openHoldings();
			page = panel.screen(SidebarPanel.HOLDINGS);
		});
	}

	@After
	public void close()
	{
		scenes.close();
	}

	private static void edt(Runnable r) throws Exception
	{
		SwingUtilities.invokeAndWait(r);
	}

	private List<String> names()
	{
		return page.lines().stream().map(l -> l.model().getName()).collect(Collectors.toList());
	}

	private static String words(ItemLine l)
	{
		return l.model().getWords().stream().map(Seg::getText).collect(Collectors.joining());
	}

	private void answer(String text)
	{
		for (Component c : page.detail().answers())
		{
			if (((FlatButton) c).getText().equals(text))
			{
				((FlatButton) c).doClick();
				return;
			}
		}
		throw new AssertionError(text);
	}

	/** 399,3xx,xxx: 242.8M to flip and 156.5M invested; what is kept has its own total. */
	@Test
	public void eachPartHasItsTotals() throws Exception
	{
		edt(() ->
		{
			assertEquals(15, page.lines().size());
			assertEquals("Ghrazi rapier", names().get(0));
			assertEquals("4 for 104M, 2d", words(page.lines().get(0)));
			assertEquals("399.3M", page.total().model().getCost());
			page.parts().pick("INVEST");
			assertEquals(Arrays.asList("Zulrah's scales", "Bandos chestplate", "Old school bond"), names());
			assertEquals("156.5M", page.total().model().getCost());
			page.parts().pick("KEPT");
			assertEquals("1.426B", page.total().model().getCost());
			page.parts().pick("LONG");
			assertEquals(Arrays.asList("Draconic visage", "Toxic blowpipe (empty)", "Zulrah's scales", "Old school bond", "Twisted bow", "Bandos tassets"),
				names());
			panel.back();
			panel.openHoldings();
			assertEquals("opened again: everything", 15, page.lines().size());
		});
	}

	@Test
	public void movingFromTheRowAndUndoingIt() throws Exception
	{
		edt(() ->
		{
			page.toggle(RAPIER + "flip");
			page.detail().askMove();
			page.detail().quantity().setText("9");
			assertFalse("only 4 are there", page.detail().answers().get(0).isEnabled());
			page.detail().quantity().setText("1");
			answer("Kept");
			assertEquals("Moved 1 to Kept", panel.toastView().text());
			assertNull("its row closed", page.openedKey());
			assertEquals("3 for 78.4M, 2d", words(page.line(RAPIER + "flip")));
			assertEquals("the oldest one", "1 for 26.0M, 2d", words(page.line(RAPIER + "personal")));
			panel.toastView().undoButton().doClick();
			assertEquals("Undone", panel.toastView().text());
			assertNull(page.line(RAPIER + "personal"));
			assertEquals("4 for 104M, 2d", words(page.line(RAPIER + "flip")));
		});
	}

	/** The button says what the loss will be, and that is what the profit changes by. */
	@Test
	public void goneAsALoss() throws Exception
	{
		edt(() ->
		{
			page.toggle(RAPIER + "flip");
			page.detail().askGone();
			page.detail().quantity().setText("3");
			answer("Loss of 78.2M");
			assertTrue(panel.toastView().text(), panel.toastView().text().contains("-78.2M"));
			assertEquals("1 for 26.1M, 26h", words(page.line(RAPIER + "flip")));
			// nobody knows what these cost, so no loss is offered
			page.toggle(ItemScenes.NOVITAS + ":" + HoldingScenes.VISAGE + ":flip");
			page.detail().askGone();
			assertEquals(Collections.singletonList("No profit change"),
				page.detail().answers().stream().map(c -> ((FlatButton) c).getText()).collect(Collectors.toList()));
		});
	}

	/** Escape takes one step back at a time: the question, the row, the page. */
	@Test
	public void escapeClosesWhatOpenedLast() throws Exception
	{
		edt(() ->
		{
			page.toggle(RAPIER + "flip");
			page.detail().askMove();
			javax.swing.Action close = page.getActionMap().get("holding-close");
			close.actionPerformed(null);
			assertTrue(page.detail().answers().isEmpty());
			assertEquals(RAPIER + "flip", page.openedKey());
			close.actionPerformed(null);
			assertNull(page.openedKey());
			assertFalse("the panel's Escape goes back", close.isEnabled());
		});
	}

	/** What is typed stays when new prices come in. */
	@Test
	public void aRefreshKeepsTheQuestion() throws Exception
	{
		edt(() ->
		{
			page.toggle(RAPIER + "flip");
			page.detail().askMove();
			page.detail().quantity().setText("2");
			page.detail().future().setSelected(true);
			panel.refreshAll();
			assertEquals("2", page.detail().quantity().getText());
			assertTrue(page.detail().future().isSelected());
			assertEquals(2, page.detail().answers().size());
		});
	}

	/** The item page's holding line comes here, to its row. */
	@Test
	public void openedForAnItem() throws Exception
	{
		edt(() ->
		{
			panel.back();
			panel.openHolding(HoldingScenes.SCALES);
			assertEquals(ItemScenes.NOVITAS + ":" + HoldingScenes.SCALES + ":merch", page.openedKey());
		});
	}

	// ---- search

	private static Map<Integer, SearchHit> mine(SearchHit... hits)
	{
		Map<Integer, SearchHit> m = new LinkedHashMap<>();
		Arrays.stream(hits).forEach(h -> m.put(h.getItemId(), h));
		return m;
	}

	private static List<String> ranked(String q, Map<Integer, SearchHit> mine, String... found)
	{
		int[] id = {1};
		return SearchScreen.rank(q, Arrays.stream(found).map(n -> new ItemRef(id[0]++, n, null, 0)).collect(Collectors.toList()), mine).stream()
			.map(SearchHit::getName).collect(Collectors.toList());
	}

	/** Typed in full comes first, even before what was traded; then traded items it begins a word of, then the others. */
	@Test
	public void exactThenTradedThenTheRest()
	{
		Map<Integer, SearchHit> mine = mine(new SearchHit(3, "Dragon bolts", true, 0, 5L), new SearchHit(4, "Snapdragon", true, 0, 5L));
		assertEquals(Arrays.asList("Dragon bolts", "Dragon claws", "Dragon bones", "Green dragonhide", "Snapdragon"),
			ranked("dragon", mine, "Dragon claws", "Dragon bones", "Dragon bolts", "Snapdragon", "Green dragonhide").stream()
				.collect(Collectors.toList()));
		assertEquals(Arrays.asList("Rope", "Rope wall"), ranked("rope", mine(new SearchHit(2, "Rope wall", true, 1, null)), "Rope", "Rope wall"));
		// traded once, gone from the Grand Exchange's list
		assertEquals(Arrays.asList("Old thing"), ranked("old", mine(new SearchHit(99, "Old thing", true, 0, 5L))));
		assertEquals(Collections.emptyList(), ranked("old", new HashMap<>()));
	}

	@Test
	public void theKeyboardAloneOpensAnyHit() throws Exception
	{
		edt(() ->
		{
			panel.searchField().setText("dragon");
			SearchScreen s = panel.screen(SidebarPanel.SEARCH);
			assertEquals("held, so it is first", "Dragon claws", s.hits().get(0).getName());
			s.move(-1);
			assertEquals(0, s.chosen());
			s.move(1);
			s.move(1);
			int third = s.hits().get(2).getItemId();
			panel.refreshAll();
			assertEquals("newer figures don't move it", 2, s.chosen());
			assertTrue(s.openFirst());
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
			assertEquals(third, panel.<ItemScreen>screen(SidebarPanel.ITEM).itemId());
			panel.searchField().setText("dragon b");
			assertEquals("a new word starts at the top", 0, s.chosen());
			panel.searchField().setText("qqqqq");
			s.move(1);
			assertFalse(s.openFirst());
		});
	}
}
