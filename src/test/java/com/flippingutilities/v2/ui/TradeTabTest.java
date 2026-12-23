package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.OfferRow;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.SessionBar;
import com.flippingutilities.v2.ui.model.SessionStrip;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.sample.TradeScenes;
import java.awt.Component;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import javax.swing.SwingUtilities;
import org.junit.Before;
import org.junit.Test;

/** The offers' groups and words, the watchlist's two parts and the session line. */
public class TradeTabTest
{
	private static final long NOW = SidebarV2Preview.NOW;
	private static final int AGS = 11802;

	private TradeScenes scene;
	private SidebarV2Preview.Fixture f;
	private TradeTab tab;

	@Before
	public void setUp() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		SwingUtilities.invokeAndWait(() ->
		{
			f = new SidebarV2Preview.Fixture();
			f.data = SampleSidebarData.novitas(NOW, SidebarV2Preview.ZONE).whatsNew(false).migrationConfirmed(true);
			open(TradeScenes.working(NOW));
		});
	}

	private void open(TradeScenes scene)
	{
		this.scene = scene;
		SidebarSources sources = SidebarSources.builder().live(scene).ledger(f.data).unresolved(f.data).migration(f.data)
			.actions(scene.actions(f.data)).catalog(SidebarV2Preview.catalog()).icons(SidebarV2Preview.icons()).version(f.data::version)
			.clock(Clock.fixed(Instant.ofEpochMilli(NOW), SidebarV2Preview.ZONE)).build();
		f.ctl = new SidebarController(sources, f.state, null, Runnable::run, Runnable::run);
		f.panel = new SidebarPanel(f.ctl, null);
		f.panel.refreshAll();
		tab = f.panel.screen(SidebarPanel.TRADE);
	}

	private static void edt(Runnable r) throws Exception
	{
		SwingUtilities.invokeAndWait(r);
	}

	/** "Needs a look 2 | 4 | 2 | Collect 2 | ..." : headers by text, offers by slot. */
	private String shown()
	{
		return tab.offers().shown().stream().map(c -> c instanceof GroupHeader ? ((GroupHeader) c).text()
			: String.valueOf(((OfferRow) c).model().getSlot())).collect(Collectors.joining(" | "));
	}

	private TradeSnapshot with(int index, SlotState state)
	{
		TradeSnapshot s = scene.trade(null, NOW);
		List<SlotRow> slots = new ArrayList<>(s.getSlots());
		slots.set(index, slots.get(index).toBuilder().state(state).outbidBy(5_000).build());
		return new TradeSnapshot(s.getSession(), slots, s.getWatchlist(), true);
	}

	@Test
	public void offersAreGroupedByWhatTheyNeed() throws Exception
	{
		edt(() -> assertEquals("Needs a look 2 | 4 | 2 | Collect 2 | 3 | 6 | Running 2, 2 free slots | 1 | 5", shown()));
	}

	@Test
	public void anOfferKeepsItsPlaceWhileThePointerIsOverTheList() throws Exception
	{
		edt(() ->
		{
			OfferRow ags = tab.offers().row(0);
			mouse(ags, MouseEvent.MOUSE_ENTERED, 5);
			tab.bind(with(0, SlotState.OUTBID), NOW);
			assertEquals("Needs a look 2 | 4 | 2 | Collect 2 | 3 | 6 | Running 2, 2 free slots | 1 | 5", shown());
			assertEquals("the words don't wait", "Undercut by 5,000", ags.model().getAlert());
			mouse(ags, MouseEvent.MOUSE_EXITED, -5);
			assertEquals("Needs a look 3 | 1 | 4 | 2 | Collect 2 | 3 | 6 | Running 1, 2 free slots | 5", shown());
			assertSame("moved, not replaced", ags, tab.offers().shown().get(1));
		});
	}

	@Test
	public void aCollectedOfferLeavesAtOnce() throws Exception
	{
		edt(() ->
		{
			mouse(tab.offers().row(0), MouseEvent.MOUSE_ENTERED, 5);
			tab.bind(with(2, SlotState.EMPTY), NOW);
			assertEquals("Needs a look 2 | 4 | 2 | Collect 1 | 6 | Running 2, 3 free slots | 1 | 5", shown());
			assertFalse(tab.offers().row(2).isVisible());
		});
	}

	private static void mouse(Component c, int id, int x)
	{
		MouseEvent e = new MouseEvent(c, id, 0, 0, x, x, 0, false);
		for (MouseListener l : c.getMouseListeners())
		{
			if (id == MouseEvent.MOUSE_ENTERED)
			{
				l.mouseEntered(e);
			}
			else
			{
				l.mouseExited(e);
			}
		}
	}

	@Test
	public void anOfferInWords()
	{
		SlotRow s = SlotRow.builder().index(3).state(SlotState.OUTBID).itemId(4151).itemName("Abyssal whip").filledQty(2).totalQty(5)
			.listedPrice(1_742_000).outbidBy(12_000).marketPrice(1_730_000L).profitIfFilled(335_000L).lastActivityAt(NOW - 47 * 60_000L).build();
		OfferText t = OfferText.of(s, NOW);
		assertEquals("Undercut by 12.0K", t.getState());
		assertEquals("Outbid by 12.0K", OfferText.of(s.toBuilder().buy(true).build(), NOW).getState());
		assertEquals("Sell 2/5 at 1.742M, wiki 1.730M", t.getFacts());
		assertEquals("last fill 47m", t.getAgo());
		assertEquals("47m ago", t.getAgoShort());
		assertEquals("just now", OfferText.of(s.toBuilder().lastActivityAt(NOW - 20_000).build(), NOW).getAgoShort());
		assertEquals("+335K", figure(t));
		assertEquals("no fill yet, so none is claimed", "placed 47m", OfferText.of(s.toBuilder().filledQty(0).build(), NOW).getAgo());

		OfferText idle = OfferText.of(s.toBuilder().state(SlotState.IDLE).outbidBy(0).build(), NOW);
		assertEquals("Idle 47m, not undercut", idle.getState());
		assertEquals("already said", "", idle.getAgo());

		OfferText sold = OfferText.of(s.toBuilder().state(SlotState.DONE).filledQty(5).build(), NOW);
		assertEquals("made +335K", figure(sold));
		assertEquals("est +335K", figure(OfferText.of(s.toBuilder().state(SlotState.DONE).buy(true).filledQty(5).build(), NOW)));

		assertEquals("2m ago", OfferText.of(s.toBuilder().state(SlotState.DONE).filledQty(5).lastActivityAt(NOW - 120_000).build(), NOW).getAgo());

		OfferText missing = OfferText.of(s.toBuilder().state(SlotState.DONE).filledQty(5).profitIfFilled(null).profitUnknownReason("missing buy").build(), NOW);
		assertEquals("Sold 5", missing.getFacts());
		assertEquals("missing buy", figure(missing));

		OfferText cancelled = OfferText.of(s.toBuilder().state(SlotState.DONE).buy(true).filledQty(2).build(), NOW);
		assertEquals("Bought 2 of 5, cancelled", cancelled.getFacts());
		OfferText nothing = OfferText.of(s.toBuilder().state(SlotState.DONE).buy(true).filledQty(0).profitIfFilled(null).build(), NOW);
		assertEquals("Cancelled, nothing bought", nothing.getFacts());
		assertEquals("", figure(nothing));

		OfferText unknownTime = OfferText.of(s.toBuilder().lastActivityAt(null).build(), NOW);
		assertTrue(unknownTime.getAgo().isEmpty());
	}

	@Test
	public void inRangeAndPastTheMarket()
	{
		SlotRow s = SlotRow.builder().index(3).state(SlotState.COMPETITIVE).buy(true).itemId(561).itemName("Nature rune").filledQty(8_400).totalQty(18_000)
			.listedPrice(118).marketPrice(112L).profitIfFilled(-162_000L).lastActivityAt(NOW - 60_000L).build();
		assertEquals("In range", OfferText.of(s, NOW).getState());
		assertEquals("Buy 8.4K/18K, in range", OfferText.of(s, NOW).getFacts());
		SlotRow past = s.toBuilder().state(SlotState.OVERCUT).build();
		assertEquals("Overcut: above both wiki prices", OfferText.of(past, NOW).getState());
		assertEquals("Overcut: below both wiki prices", OfferText.of(past.toBuilder().buy(false).build(), NOW).getState());
		assertEquals("Buy 8.4K/18K, overcut", OfferText.of(past, NOW).getFacts());
		SlotRow old = past.toBuilder().marketPriceAt(NOW - 41 * 60_000L).build();
		assertEquals("Overcut, wiki 41m old", OfferText.of(old, NOW).getState());
		assertEquals("Buy 8.4K/18K, wiki 41m old", OfferText.of(old, NOW).getFacts());
	}

	/** An old wiki price can't say that an offer is outbid by so much, or that it isn't. */
	@Test
	public void theVerdictIsOnlyAsFreshAsThePrice()
	{
		SlotRow s = SlotRow.builder().index(1).state(SlotState.IDLE).buy(true).itemId(20997).itemName("Twisted bow").totalQty(1)
			.listedPrice(1_476_000_000L).marketPrice(1_470_000_000L).marketPriceAt(NOW - 41 * 60_000L).lastActivityAt(NOW - 22 * 60_000L).build();
		assertEquals("Idle 22m, wiki 41m old", OfferText.of(s, NOW).getState());
		assertEquals("Outbid, wiki 41m old", OfferText.of(s.toBuilder().state(SlotState.OUTBID).outbidBy(5).build(), NOW).getState());
		assertEquals("Undercut, wiki 41m old", OfferText.of(s.toBuilder().buy(false).state(SlotState.OUTBID).outbidBy(5).build(), NOW).getState());
		assertEquals("Buy 0/1, wiki 41m old", OfferText.of(s.toBuilder().state(SlotState.COMPETITIVE).build(), NOW).getFacts());
		assertEquals("fresh enough", "Idle 22m, not outbid", OfferText.of(s.toBuilder().marketPriceAt(NOW - 29 * 60_000L).build(), NOW).getState());
		assertEquals("age unknown", "Idle 22m, not outbid", OfferText.of(s.toBuilder().marketPriceAt(null).build(), NOW).getState());
	}

	private static String figure(OfferText t)
	{
		return t.getFigure().stream().map(Seg::getText).collect(Collectors.joining());
	}

	@Test
	public void freeSlotsHaveTheirOwnHeadingOnlyWhileNothingRuns() throws Exception
	{
		edt(() ->
		{
			tab.bind(TradeScenes.allDone(NOW).trade(null, NOW), NOW);
			assertEquals("Collect 3 | 1 | 2 | 3 | Free slots 5", shown());
			assertEquals("Collect 3, frees 3 slots", ((GroupHeader) tab.offers().shown().get(0)).accessibleText());
		});
	}

	@Test
	public void allAccountsNamesTheOneWhoseOffersTheseAre() throws Exception
	{
		edt(() ->
		{
			f.panel.accountButton().pick("All accounts");
			assertTrue(shown(), shown().startsWith("Needs a look 2 on Novitas | "));
			assertEquals("Session on Novitas +1.62M, 3 flips in 2h59, +544K/h; today +9.82M, all accounts", tab.session().text());
		});
	}

	/** Prices tick all the time: a list sorted by them must not shuffle under the pointer. */
	@Test
	public void sortingByMarginKeepsStarredFirstAndHoldsStill() throws Exception
	{
		edt(() ->
		{
			tab.watch().pointed = () -> true;
			tab.watch().marginHeading().press();
			assertEquals(MARGIN_ORDER, watched());
			TradeSnapshot s = scene.trade(null, NOW);
			List<WatchRow> ticked = s.getWatchlist().stream()
				.map(w -> w.getItemId() == 561 ? w.toBuilder().margin(5_000_000_000L).build() : w).collect(Collectors.toList());
			tab.bind(new TradeSnapshot(s.getSession(), s.getSlots(), ticked, true), NOW);
			assertEquals(MARGIN_ORDER, watched());
			tab.watch().pointed = () -> false;
			tab.bind(new TradeSnapshot(s.getSession(), s.getSlots(), ticked, true), NOW);
			assertEquals("nobody aims: the order follows the prices", "Starred 2 | 22324 | 12926 | Recent 6 | 561 | 11802 | 12934 | 4151 | 20997 | 6685", watched());
			tab.watch().marginHeading().press();
			assertEquals("again: latest first", "Starred 2 | 22324 | 12926 | Recent 6 | 561 | 12934 | 11802 | 20997 | 4151 | 6685", watched());
		});
	}

	/** Highest margin first; then what can't be bought now: old prices (20997, 6685), and in Starred a limit that is hit. */
	private static final String MARGIN_ORDER = "Starred 2 | 22324 | 12926 | Recent 6 | 11802 | 12934 | 561 | 4151 | 20997 | 6685";

	/** "What do I buy next": the best margins of items that can't be bought now don't stand in the way. */
	@Test
	public void whatCannotBeBoughtNowIsSortedLast() throws Exception
	{
		edt(() ->
		{
			tab.bind(TradeScenes.busy(NOW).trade(null, NOW), NOW);
			tab.watch().marginHeading().press();
			assertTrue(watched(), watched().startsWith("Starred 7 | 22325 | 20997 | 11832 | 13190 | 6685 | 26378 | 2 | Recent 13 | 26233 |"));
		});
	}

	@Test
	public void anEstimateSaysWhatItRestsOn() throws Exception
	{
		edt(() ->
		{
			OfferRow.Model bow = tab.offers().row(1).model();
			String basis = "Estimate +21.0M if it fills and resells at wiki 1.502B, after tax";
			assertTrue(bow.getSpoken(), bow.getSpoken().contains(basis));
			assertTrue(bow.getTip(), bow.getTip().contains(basis));
			assertTrue(bow.getSpoken(), bow.getSpoken().startsWith("Twisted bow, Idle 22m, wiki 41m old, ") && bow.getSpoken().endsWith("GE slot 2"));
		});
	}

	@Test
	public void aToastStandsInTheSessionBarsPlace() throws Exception
	{
		edt(() ->
		{
			tab.watch().row(AGS).head.star().press();
			assertFalse(tab.session().isVisible());
			f.panel.toastView().hideToast();
			assertTrue(tab.session().isVisible());
		});
	}

	private String watched()
	{
		return Arrays.stream(tab.watch().getComponents()).map(c -> c instanceof GroupHeader ? ((GroupHeader) c).text()
			: String.valueOf(((WatchTable.Row) c).head.model().getItemId())).collect(Collectors.joining(" | "));
	}

	@Test
	public void theTabsStayBesideTheSearch() throws Exception
	{
		edt(() ->
		{
			assertTrue(f.panel.tabs().isVisible());
			f.panel.searchField().setText("ab");
			assertEquals(SidebarPanel.SEARCH, f.panel.currentCard());
			assertTrue(f.panel.tabs().isVisible());
			f.panel.tabs().choose(SidebarPanel.PROFIT);
			assertEquals("a press leaves the search", SidebarPanel.PROFIT, f.panel.currentCard());
		});
	}

	@Test
	public void salesLeftOutOfTheSessionAreALinkToThem() throws Exception
	{
		edt(() ->
		{
			tab.bind(TradeScenes.busy(NOW).trade(null, NOW), NOW);
			assertTrue(tab.session().missing().isVisible());
			tab.session().missing().press();
			assertEquals(SidebarPanel.UNRESOLVED, f.panel.currentCard());
		});
	}

	@Test
	public void starringMovesTheRowAndKeepsItsComponent() throws Exception
	{
		edt(() ->
		{
			WatchTable.Row row = tab.watch().row(AGS);
			assertFalse(row.head.model().isStarred());
			int before = tab.watch().getComponentZOrder(row);
			row.head.star().press();
			assertSame(row, tab.watch().row(AGS));
			assertTrue(row.head.model().isStarred());
			assertTrue("up into Starred", tab.watch().getComponentZOrder(row) < before);
			assertEquals("Starred 3", ((GroupHeader) tab.watch().getComponent(0)).text());
			f.panel.toastView().undoButton().doClick();
			assertFalse(tab.watch().row(AGS).head.model().isStarred());
		});
	}

	@Test
	public void aFoldedPartKeepsItsHeaderAndCount() throws Exception
	{
		edt(() ->
		{
			GroupHeader starred = (GroupHeader) tab.watch().getComponent(0);
			starred.press();
			assertNull(tab.watch().row(22324));
			assertNotNull(tab.watch().row(AGS));
			assertEquals("Starred 2, folded", starred.accessibleText());
			assertTrue(f.state.isStarredFolded());
			starred.press();
			assertNotNull(tab.watch().row(22324));
		});
	}

	@Test
	public void limitsShowWhatIsLeftOnlyForTheAccountThatPlays() throws Exception
	{
		edt(() ->
		{
			assertEquals("3 left", tab.watch().row(AGS).head.model().getLeft().getText());
			assertEquals("2h14", tab.watch().row(AGS).head.model().getReset());
			assertEquals("limit hit", tab.watch().row(12926).head.model().getLeft().getText());
			assertEquals("untouched", "limit 8", tab.watch().row(20997).head.model().getLeft().getText());
			assertEquals("9h old", tab.watch().row(6685).head.model().getAge());
			assertEquals("41m old", tab.watch().row(20997).head.model().getAge());
			assertEquals("", tab.watch().row(AGS).head.model().getAge());
			TradeSnapshot s = scene.trade(null, NOW);
			tab.bind(new TradeSnapshot(s.getSession(), TradeSnapshot.emptySlots(), s.getWatchlist(), false), NOW);
			assertEquals("the whole limit", "limit 8", tab.watch().row(AGS).head.model().getLeft().getText());
			assertNull(tab.watch().row(AGS).head.model().getReset());
			assertFalse(tab.offers().isVisible());
		});
	}

	@Test
	public void theSessionSaysWhereItsNumbersComeFrom()
	{
		assertEquals("Session +1.62M, 3 flips in 2h59, +544K/h; today +9.82M", session(new SessionStrip(1_625_320, 544_800L, 9_820_000, 0, 3, 0, 179 * 60_000L), true));
		assertEquals("Session -128M, 11 flips in 6h05, -21.1M/h, 2 not counted; today -112M",
			session(new SessionStrip(-128_400_000, -21_106_849L, -112_600_000, 0, 11, 2, 365 * 60_000L), true));
		assertTrue(session(new SessionStrip(5_000, null, 0, 0, 3, -1, 0), true).contains("some not counted"));
		assertEquals("Session 0, no sales in 12m; today 0", session(new SessionStrip(0, 0L, 0, 0, 0, 0, 12 * 60_000L), true));
		assertEquals("Session —, starts with your first offer; today —", session(new SessionStrip(0, null, 0, 0), true));
		assertEquals("Session —, logged out; today +9.82M", session(new SessionStrip(0, null, 9_820_000, 0), false));
	}

	private static String session(SessionStrip s, boolean live)
	{
		SessionBar line = new SessionBar();
		line.set(TradeTab.sessionModel(new TradeSnapshot(s, TradeSnapshot.emptySlots(), Collections.emptyList(), live), null), null);
		return line.text();
	}
}
