package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.components.PressRow;
import com.flippingutilities.v2.ui.components.ProfitAnswer;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.ProfitSort;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.awt.Component;
import java.awt.event.KeyEvent;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import javax.swing.JMenuItem;
import javax.swing.SwingUtilities;
import org.junit.Before;
import org.junit.Test;

/** What the Profit tab says and does, over snapshots made here: the wording, the chart as a way to a day, and the list. */
public class ProfitTabTest
{
	private static final ZoneId ZONE = ZoneId.of("America/Toronto");
	/** Tuesday. */
	private static final LocalDate TODAY = LocalDate.of(2026, 12, 15);
	private final long now = Instant.parse("2026-12-15T19:30:00Z").toEpochMilli();
	private SidebarViewState state;
	private SidebarPanel panel;
	private ProfitTab tab;

	@Before
	public void setUp() throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		edt(() ->
		{
			SampleSidebarData data = SampleSidebarData.novitas(now, ZONE).whatsNew(false).migrationConfirmed(true);
			state = new SidebarViewState();
			SidebarSources sources = SidebarSources.builder().live(data).ledger(data).unresolved(data).migration(data)
				.actions(data).catalog(SidebarV2Preview.catalog()).version(data::version)
				.clock(Clock.fixed(Instant.ofEpochMilli(now), ZONE)).build();
			panel = new SidebarPanel(new SidebarController(sources, state, null, Runnable::run, Runnable::run), null);
			panel.setSize(242, 900);
			panel.refreshAll();
			panel.showTab(SidebarPanel.PROFIT);
			tab = panel.screen(SidebarPanel.PROFIT);
		});
	}

	private static void edt(Runnable r) throws Exception
	{
		SwingUtilities.invokeAndWait(r);
	}

	private static ProfitBar day(LocalDate day, long flips, long recipes)
	{
		return new ProfitBar(day.atStartOfDay(), ProfitBar.Unit.DAYS, 1, day.isAfter(TODAY), flips, recipes, 0);
	}

	private static ProfitSnapshot.ProfitSnapshotBuilder week()
	{
		LocalDate monday = LocalDate.of(2026, 12, 14);
		return ProfitSnapshot.builder().period(Period.THIS_WEEK).hasHistory(true).profit(3_000_000).flips(4).roi(0.012).tax(850_000)
			.bars(Arrays.asList(day(monday, 5_000_000, 0), day(TODAY, -4_000_000, 2_000_000), day(TODAY.plusDays(1), 0, 0)))
			.items(Arrays.asList(row("i1", "Dragon claws", -4_000_000, false), row("i2", "Abyssal whip", 5_000_000, false)))
			.recipes(Arrays.asList(row("r3", "Armadyl godsword", 2_000_000, true)));
	}

	private static ProfitRow row(String key, String name, long profit, boolean recipe)
	{
		return ProfitRow.builder().key(key).itemId(4151).name(name).profit(profit).flips(2).qty(3).recipe(recipe).roi(0.02).tax(10_000).build();
	}

	private ProfitAnswer.Model answer(ProfitSnapshot s)
	{
		return ProfitText.answer(s, null, now, ZONE);
	}

	private List<String> names()
	{
		return tab.rows().components().stream().map(l -> l.model().getName()).collect(Collectors.toList());
	}

	// ---- the answer -------------------------------------------------------------------------------------------------

	@Test
	public void theAnswerSaysHowMuchOverWhichTimeAndWhatIsNotInIt()
	{
		ProfitAnswer.Model m = answer(week().notCounted(2).unresolvedCount(2).build());
		assertEquals("+3.00M", m.getProfit());
		assertEquals("made this week", m.getPhrases().get(0));
		assertEquals("4 flips · ROI 1.2%", m.getCounts());
		assertEquals("after 850K tax", m.getTax());
		assertEquals("2 sales not counted", m.getMissing());
		assertTrue(m.isCanReview());
	}

	/** Drops and bonds were never bought: nothing waits for an answer, so it says why and leads nowhere. */
	@Test
	public void salesNobodyCanReviewSayWhy()
	{
		ProfitAnswer.Model m = answer(week().notCounted(14).build());
		assertEquals("14 sales not counted, no buy known", m.getMissing());
		assertFalse(m.isCanReview());
		// more than the queue holds: a link would lead to a list of 2
		assertFalse(answer(week().notCounted(219).unresolvedCount(2).build()).isCanReview());
		assertEquals("Some sales not counted, no buy known", answer(week().notCounted(ProfitSnapshot.SOME).unresolvedCount(2).build()).getMissing());
		assertEquals("1 sale not counted", answer(week().notCounted(1).unresolvedCount(2).build()).getMissing());
	}

	@Test
	public void aLossIsLostAndAnEmptyPeriodSaysSoOnce()
	{
		ProfitAnswer.Model loss = answer(week().profit(-250_000).build());
		assertEquals("-250K", loss.getProfit());
		assertEquals("lost this week", loss.getPhrases().get(0));
		assertEquals(Theme.LOSS, loss.getColor());

		ProfitSnapshot nothing = ProfitSnapshot.builder().period(Period.TODAY).hasHistory(true).build();
		assertNull(answer(nothing).getProfit());
		assertEquals("Nothing sold today", answer(nothing).getPhrases().get(0));
		assertEquals("", answer(nothing).getCounts());
		// a drop was sold: "nothing sold" would be wrong
		assertEquals("No known profit today", answer(nothing.toBuilder().notCounted(3).build()).getPhrases().get(0));
	}

	@Test
	public void periodsAreNamedInWords()
	{
		assertEquals("in the last 36 hours", ProfitText.when(Period.lastHours(36), TODAY));
		assertEquals("in the last 30 days", ProfitText.when(Period.LAST_30D, TODAY));
		assertEquals("on Fri 11 Dec", ProfitText.when(Period.custom(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 11)), TODAY));
		assertEquals("in November", ProfitText.when(Period.custom(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30)), TODAY));
		assertEquals("in February 2024", ProfitText.when(Period.custom(LocalDate.of(2024, 2, 1), LocalDate.of(2024, 2, 29)), TODAY));
		assertEquals("in 2025", ProfitText.when(Period.custom(LocalDate.of(2025, 1, 1), LocalDate.of(2025, 12, 31)), TODAY));
		assertEquals("15 Dec 2025 - 14 Jan 2026", ProfitText.when(Period.custom(LocalDate.of(2025, 12, 15), LocalDate.of(2026, 1, 14)), TODAY));
		assertEquals("this week", ProfitText.shortWhen(Period.THIS_WEEK, TODAY));
		assertEquals("last 36 hours", ProfitText.shortWhen(Period.lastHours(36), TODAY));
	}

	@Test
	public void hiddenHistoryIsSaidWhereItMatters()
	{
		long first = LocalDate.of(2026, 12, 1).atStartOfDay(ZONE).toInstant().toEpochMilli();
		ProfitSnapshot all = week().period(Period.ALL).hiddenBeforeMs(first).build();
		assertEquals("made since 1 Dec", answer(all).getPhrases().get(0));
		assertEquals("Older history is hidden", answer(all).getHidden());
		// the accounts hide different days: there is no one day to name
		ProfitAnswer.Model differs = answer(all.toBuilder().hiddenDiffers(true).build());
		assertEquals("made all time", differs.getPhrases().get(0));
		assertEquals("Some history is hidden", differs.getHidden());
		// this week begins after it
		assertEquals("", answer(week().hiddenBeforeMs(first).build()).getHidden());
	}

	// ---- the chart as a way to a day --------------------------------------------------------------------------------

	@Test
	public void aBarOpensItsDayAndTheLinkGoesBack() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			tab.answer().chart().open(0);
			assertEquals(Period.custom(LocalDate.of(2026, 12, 14), LocalDate.of(2026, 12, 14)), state.period());
			assertEquals("14 Dec", tab.periods().selectedLabel());
			PressRow back = tab.answer().back();
			assertEquals("this week", back.accessibleText());
			back.press();
			assertEquals(Period.THIS_WEEK, state.period());
			assertFalse(back.isVisible());

			// today's bar is "Today", not a date, and a day to come opens nothing
			tab.bind(week().build());
			tab.answer().chart().open(2);
			assertEquals(Period.THIS_WEEK, state.period());
			tab.answer().chart().open(1);
			assertEquals(Period.TODAY, state.period());
			// choosing a period leaves the way back behind
			tab.periods().pick(Period.Kind.ALL.name());
			assertFalse(back.isVisible());
		});
	}

	@Test
	public void theArrowKeysWalkTheBars() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			Component chart = tab.answer().chart();
			TradeTabRenders.focus(tab.answer().chart());
			assertEquals("Tue 15 Dec -2.00M, recipes +2.00M", chart.getAccessibleContext().getAccessibleName());
			key(chart, KeyEvent.VK_RIGHT);
			assertEquals("not into the days to come", "Tue 15 Dec -2.00M, recipes +2.00M", chart.getAccessibleContext().getAccessibleName());
			key(chart, KeyEvent.VK_LEFT);
			assertEquals("Mon 14 Dec +5.00M", chart.getAccessibleContext().getAccessibleName());
			key(chart, KeyEvent.VK_ENTER);
			assertEquals(Period.Kind.CUSTOM, state.period().getKind());
		});
	}

	private static void key(Component c, int code)
	{
		KeyEvent e = new KeyEvent(c, KeyEvent.KEY_PRESSED, 0, 0, code, KeyEvent.CHAR_UNDEFINED);
		Arrays.stream(c.getKeyListeners()).forEach(l -> l.keyPressed(e));
	}

	// ---- the list ---------------------------------------------------------------------------------------------------

	@Test
	public void itemsAndRecipesAreOneListAndTheBiggestLossIsNearTheTop() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			assertEquals(Arrays.asList("Abyssal whip", "Dragon claws", "Armadyl godsword"), names());
			assertEquals("recipe, 3 made", tab.rows().get("r3").model().getSold());
			assertEquals("2 flips", tab.rows().get("i1").model().getSold());
			assertEquals("Dragon claws, -4.00M, 2 flips, ROI 2.0%, after 10.0K tax", tab.rows().get("i1").accessibleText());

			tab.heading().order().pick(ProfitSort.LOSS.label);
			assertEquals(ProfitSort.LOSS, state.profitSort());
			tab.bind(week().build());
			assertEquals("Dragon claws", names().get(0));

			tab.heading().what().pick("Recipes only");
			tab.bind(week().build());
			assertEquals(Arrays.asList("Armadyl godsword"), names());
		});
	}

	/** Lines that come and go take their room from the chart: the list stays where it is. */
	@Test
	public void theCardKeepsItsHeight() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			int plain = tab.answer().getPreferredSize().height;
			tab.bind(week().notCounted(2).unresolvedCount(2).hiddenBeforeMs(now).build());
			assertEquals(plain, tab.answer().getPreferredSize().height);
			tab.bind(week().period(Period.LAST_30D).profit(-1).build());
			assertEquals(plain, tab.answer().getPreferredSize().height);
		});
	}

	// ---- what is still out, and states without figures ---------------------------------------------------------------

	@Test
	public void whatIsStillOutOpensItsPages() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().showHolding(true).holdingAtCost(52_100_000).holdingIfSold(836_000L).showUnresolved(true).unresolvedCount(2)
				.unresolvedNotCounted(12_100_000).build());
			assertEquals("Holding 52.1M, at cost, est +836K", tab.stillOut().holding().accessibleText());
			assertEquals("2 to review, 12.1M not counted", tab.stillOut().review().accessibleText());
			tab.stillOut().review().press();
			assertEquals(SidebarPanel.UNRESOLVED, panel.currentCard());
			panel.back();
			tab.stillOut().holding().press();
			assertEquals(SidebarPanel.HOLDINGS, panel.currentCard());
			panel.back();
			// all answered: the page with the answers stays in reach
			tab.bind(week().showUnresolved(true).build());
			assertFalse(tab.stillOut().holding().isVisible());
			assertEquals("0 to review", tab.stillOut().review().accessibleText());
			tab.bind(week().build());
			assertFalse(tab.stillOut().isVisible());
		});
	}

	@Test
	public void withoutFiguresThereIsNoZero() throws Exception
	{
		edt(() ->
		{
			tab.bind(ProfitSnapshot.builder().period(Period.THIS_WEEK).ready(false).build());
			assertFalse(tab.answer().isVisible());
			assertFalse(tab.periods().isVisible());
			tab.bind(ProfitSnapshot.builder().period(Period.THIS_WEEK).build());
			assertFalse(tab.answer().isVisible());
			tab.bind(week().build());
			assertTrue(tab.answer().isVisible());
			assertTrue(tab.periods().isVisible());
		});
	}

	@Test
	public void theMenuHasTheOtherPeriodsAndMarksTheChosenOne() throws Exception
	{
		edt(() ->
		{
			tab.setPeriod(Period.lastHours(4));
			assertEquals("4h", tab.periods().selectedLabel());
			List<String> labels = new ArrayList<>();
			String chosen = null;
			for (Component c : tab.periodMenu().getComponents())
			{
				if (c instanceof JMenuItem)
				{
					labels.add(((JMenuItem) c).getText());
					String name = c.getAccessibleContext().getAccessibleName();
					chosen = name != null && name.endsWith(", chosen") ? name : chosen;
				}
			}
			assertEquals("Last 4 hours, chosen", chosen);
			assertTrue(labels.toString(), labels.containsAll(Arrays.asList("Session", "Last hour", "Last 12 hours", "Last 7 days", "This month",
				"This year", "Hours or days…", "Dates…", "Reset session", "Hide history before")));
		});
	}
}
