package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.components.ListHeading;
import com.flippingutilities.v2.ui.components.PressRow;
import com.flippingutilities.v2.ui.components.ProfitAnswer;
import com.flippingutilities.v2.ui.components.ProfitChart;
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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import javax.swing.Action;
import javax.swing.JComponent;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.KeyStroke;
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
		return ProfitBar.of(day.atStartOfDay(), ProfitBar.Unit.DAYS, 1, day.isAfter(TODAY), flips, recipes, 0);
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
		assertEquals("2 sales not counted", m.getMissing().get(0));
		assertTrue(m.isCanReview());
	}

	/** Drops and bonds were never bought: nothing waits for an answer, so it says why and leads nowhere. */
	@Test
	public void salesNobodyCanReviewSayWhy()
	{
		ProfitAnswer.Model m = answer(week().notCounted(14).build());
		assertEquals("14 sales not counted: sold without a buy", m.getMissing().get(0));
		assertEquals("14 sales not counted: no buy", m.getMissing().get(1));
		assertFalse(m.isCanReview());
		// more than the queue holds: a link would lead to a list of 2
		assertFalse(answer(week().notCounted(219).unresolvedCount(2).build()).isCanReview());
		assertEquals("Some sales not counted: sold without a buy", answer(week().notCounted(ProfitSnapshot.SOME).unresolvedCount(2).build()).getMissing().get(0));
		assertEquals("1 sale not counted", answer(week().notCounted(1).unresolvedCount(2).build()).getMissing().get(0));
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
		// bought, never sold
		assertEquals("Your 5.10M of stock counts here once sold.",
			answer(nothing.toBuilder().period(Period.THIS_WEEK).showHolding(true).holdingAtCost(5_100_000).build()).getCounts());
	}

	@Test
	public void periodsAreNamedInWords()
	{
		assertEquals("in the last 36 hours", when(Period.lastHours(36)));
		assertEquals("in the last 30 days", when(Period.LAST_30D));
		assertEquals("on Fri 11 Dec", when(days(2026, 12, 11, 2026, 12, 11)));
		assertEquals("in November", when(days(2026, 11, 1, 2026, 11, 30)));
		assertEquals("in February 2024", when(days(2024, 2, 1, 2024, 2, 29)));
		assertEquals("in 2025", when(days(2025, 1, 1, 2025, 12, 31)));
		assertEquals("15 Dec 2025 - 14 Jan 2026", when(days(2025, 12, 15, 2026, 1, 14)));
		assertEquals("this week", ProfitText.shortWhen(Period.THIS_WEEK, TODAY, ZONE));
		assertEquals("last 36 hours", ProfitText.shortWhen(Period.lastHours(36), TODAY, ZONE));
	}

	@Test
	public void partsOfADayAreNamedInWords()
	{
		Period hour = span("2026-12-15T14:00", "2026-12-15T15:00");
		assertEquals("14:00 - 15:00 today", when(hour));
		assertEquals("14:00", ProfitText.chip(hour, ZONE));
		assertEquals("23:00 - 00:00, Fri 11 Dec", when(span("2026-12-11T23:00", "2026-12-12T00:00")));
		Period evening = span("2026-11-20T18:00:41", "2026-11-21T00:00");
		assertEquals("from 18:00, Fri 20 Nov", when(evening));
		assertEquals("from 18:00", ProfitText.shortWhen(evening, TODAY, ZONE));
		assertEquals("20 Nov", ProfitText.chip(evening, ZONE));
		assertEquals("25 Aug 18:00 - 31 Aug", when(span("2026-08-25T18:00", "2026-09-01T00:00")));
	}

	private static String when(Period p)
	{
		return ProfitText.when(p, TODAY, ZONE);
	}

	private static Period days(int y, int m, int d, int y2, int m2, int d2)
	{
		return Period.custom(LocalDate.of(y, m, d), LocalDate.of(y2, m2, d2));
	}

	private static Period span(String from, String to)
	{
		return Period.span(ms(from), ms(to));
	}

	private static long ms(String at)
	{
		return LocalDateTime.parse(at).atZone(ZONE).toInstant().toEpochMilli();
	}

	@Test
	public void theHeadlineIsTrueWithHistoryHidden()
	{
		ProfitSnapshot all = week().period(Period.ALL).hiddenBeforeMs(ms("2026-12-01T00:00")).build();
		assertEquals("made since 1 Dec", answer(all).getPhrases().get(0));
		assertTrue(answer(all).isHidden());
		assertEquals("made 1 Dec - 10 Dec", answer(all.toBuilder().period(days(2026, 11, 20, 2026, 12, 10)).build()).getPhrases().get(0));
		// the accounts hide different days: there is no one day to name
		assertEquals("made all time, some hidden", answer(all.toBuilder().hiddenDiffers(true).build()).getPhrases().get(0));
		// this week begins after it
		assertFalse(answer(week().hiddenBeforeMs(ms("2026-12-01T00:00")).build()).isHidden());
		ProfitAnswer.Model gone = answer(ProfitSnapshot.builder().hasHistory(true).period(days(2026, 11, 1, 2026, 11, 30)).hiddenBeforeMs(ms("2026-12-01T00:00")).build());
		assertEquals("November is hidden", gone.getPhrases().get(0));
		assertTrue(gone.isHidden());
	}

	/** The session's start isn't in the snapshot: its chart tells whether the cut-off is in it. */
	@Test
	public void aSessionIsCutOnlyWhenItBeganBefore()
	{
		ProfitSnapshot s = week().period(Period.SESSION).gpPerHour(544_000L).hiddenBeforeMs(ms("2026-12-01T00:00")).build();
		assertFalse(answer(s).isHidden());
		assertEquals("+544K/h", answer(s).getRate());
		ProfitAnswer.Model cut = answer(s.toBuilder().hiddenBeforeMs(ms("2026-12-14T00:00")).build());
		assertTrue(cut.isHidden());
		assertEquals("a rate of more than is shown", "", cut.getRate());
	}

	// ---- the chart as a way into time -------------------------------------------------------------------------------

	@Test
	public void aBarOpensItsDayAndTheLinkGoesBack() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			tab.answer().chart().open(0);
			assertEquals(days(2026, 12, 14, 2026, 12, 14), tab.period());
			assertEquals("14 Dec", tab.periods().selectedLabel());
			assertEquals("the chosen period is kept, not the way into it", Period.THIS_WEEK, state.period());
			PressRow back = tab.answer().back();
			assertEquals("this week", back.accessibleText());
			back.press();
			assertEquals(Period.THIS_WEEK, tab.period());
			assertFalse(back.isVisible());

			// today's bar is "Today", not a date, and a day to come opens nothing
			tab.bind(week().build());
			tab.answer().chart().open(2);
			assertEquals(Period.THIS_WEEK, tab.period());
			tab.answer().chart().open(1);
			assertEquals(Period.TODAY, tab.period());
			// choosing a period leaves the way back behind
			tab.periods().pick(Period.Kind.ALL.name());
			assertFalse(back.isVisible());
		});
	}

	private static ProfitBar hour(int hour, long profit)
	{
		LocalDateTime at = TODAY.atTime(hour, 0);
		return new ProfitBar(at, ProfitBar.Unit.HOURS, 1, at, new Period.Range(ms(at.toString()), ms(at.plusHours(1).toString())), false, profit, 0, 0);
	}

	@Test
	public void anHourOpensAndEscapeGoesBackStepByStep() throws Exception
	{
		edt(() ->
		{
			assertFalse("nothing opened: Escape is the panel's", back().isEnabled());
			tab.bind(week().build());
			tab.answer().chart().open(1);
			tab.bind(week().period(Period.TODAY).bars(Arrays.asList(hour(13, 0), hour(14, -2_000_000), hour(15, 0))).build());
			tab.answer().chart().open(1);
			assertEquals(span("2026-12-15T14:00", "2026-12-15T15:00"), tab.period());
			assertEquals("14:00", tab.periods().selectedLabel());
			assertEquals("today", tab.answer().back().accessibleText());
			assertTrue(back().isEnabled());
			back().actionPerformed(null);
			assertEquals(Period.TODAY, tab.period());
			assertEquals("this week", tab.answer().back().accessibleText());
			back().actionPerformed(null);
			assertEquals(Period.THIS_WEEK, tab.period());
			assertFalse(back().isEnabled());
		});
	}

	private Action back()
	{
		Object name = tab.getInputMap(JComponent.WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).get(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0));
		return tab.getActionMap().get(name);
	}

	/** "30 days" begins in the evening of a day: its bar says so and opens as that evening. */
	@Test
	public void aCutBarOpensAsWhatItShows() throws Exception
	{
		edt(() ->
		{
			LocalDate first = LocalDate.of(2026, 11, 15);
			Period evening = span("2026-11-15T18:00", "2026-11-16T00:00");
			ProfitBar cut = new ProfitBar(first.atStartOfDay(), ProfitBar.Unit.DAYS, 1, first.atTime(18, 0), evening.getSpan(), false, 1_000_000, 0, 0);
			assertEquals("Sun 15 Nov from 18:00", ProfitChart.when(cut));
			tab.bind(week().period(Period.LAST_30D).bars(Arrays.asList(cut, day(first.plusDays(1), 2_000_000, 0))).build());
			tab.answer().chart().open(0);
			assertEquals(evening, tab.period());
			assertEquals("15 Nov", tab.periods().selectedLabel());

			// history hidden since a midnight: whole days again
			ProfitBar month = new ProfitBar(LocalDateTime.parse("2026-12-01T00:00"), ProfitBar.Unit.MONTHS, 1, LocalDateTime.parse("2026-12-10T00:00"), null, false, 1, 0, 0);
			assertEquals("December 2026 from 10 Dec", ProfitChart.when(month));
			tab.bind(week().bars(Arrays.asList(month, month)).build());
			tab.answer().chart().open(0);
			assertEquals(days(2026, 12, 10, 2026, 12, 31), tab.period());
		});
	}

	// ---- the keyboard -----------------------------------------------------------------------------------------------

	@Test
	public void theArrowKeysWalkTheBars() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			JComponent chart = tab.answer().chart();
			TradeTabRenders.focus(chart);
			assertEquals("Tue 15 Dec -2.00M, recipes +2.00M", spoken(chart));
			key(chart, KeyEvent.VK_RIGHT);
			assertEquals("not into the days to come", "Tue 15 Dec -2.00M, recipes +2.00M", spoken(chart));
			key(chart, KeyEvent.VK_LEFT);
			assertEquals("Mon 14 Dec +5.00M", spoken(chart));
			key(chart, KeyEvent.VK_ENTER);
			assertEquals(days(2026, 12, 14, 2026, 12, 14), tab.period());
			back().actionPerformed(null);
			tab.bind(week().build());
			assertEquals(Period.THIS_WEEK, tab.period());
		});
	}

	/** Back from an opened bar the arrow keys are on that bar again, not at the end. */
	@Test
	public void backReturnsToTheBar() throws Exception
	{
		edt(() ->
		{
			// read by the tab itself, so that going back reads the same bars
			JComponent chart = tab.answer().chart();
			TradeTabRenders.focus(chart);
			key(chart, KeyEvent.VK_HOME);
			String first = spoken(chart);
			key(chart, KeyEvent.VK_ENTER);
			assertFalse(tab.period().equals(Period.THIS_WEEK));
			back().actionPerformed(null);
			assertEquals(first, spoken(chart));
		});
	}

	@Test
	public void theArrowKeysWalkTheStrip() throws Exception
	{
		edt(() ->
		{
			JComponent strip = tab.periods();
			TradeTabRenders.focus(strip);
			key(strip, KeyEvent.VK_LEFT);
			assertEquals(Period.TODAY, state.period());
			key(strip, KeyEvent.VK_LEFT);
			assertEquals("nothing before it", Period.TODAY, state.period());
			key(strip, KeyEvent.VK_RIGHT);
			key(strip, KeyEvent.VK_RIGHT);
			key(strip, KeyEvent.VK_RIGHT);
			assertEquals(Period.ALL, state.period());
			// onto the menu: that opens with Enter only
			key(strip, KeyEvent.VK_RIGHT);
			assertEquals(Period.ALL, state.period());
			assertNull(tab.openedPeriodMenu());
			key(strip, KeyEvent.VK_ENTER);
			assertTrue(labels(tab.openedPeriodMenu()).contains("Session"));
		});
	}

	@Test
	public void theHeadingAndTheRowsWorkByKeyboard() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			ListHeading heading = tab.heading();
			assertTrue(heading.order().isFocusable());
			assertFalse("plain figures are no stop", heading.sum().isFocusable());
			key(heading.order(), KeyEvent.VK_ENTER);
			assertEquals(Arrays.asList("Biggest first", "Best first", "Worst first", "ROI", "Most flips", "Latest", "Recipes only"), labels(heading.lastMenu()));
			item(heading.lastMenu(), "Recipes only").doClick();
			assertTrue(state.isByRecipe());
			tab.bind(week().build());
			assertTrue(heading.sum().isFocusable());
			key(heading.sum(), KeyEvent.VK_ENTER);
			assertFalse(state.isByRecipe());

			tab.bind(week().build());
			PressRow row = tab.rows().get("i1");
			assertTrue(row.isFocusable());
			key(row, KeyEvent.VK_ENTER);
			assertEquals(SidebarPanel.ITEM, panel.currentCard());
		});
	}

	private static String spoken(Component c)
	{
		return c.getAccessibleContext().getAccessibleName();
	}

	private static List<String> labels(JPopupMenu menu)
	{
		return Arrays.stream(menu.getComponents()).filter(c -> c instanceof JMenuItem).map(c -> ((JMenuItem) c).getText()).collect(Collectors.toList());
	}

	private static JMenuItem item(JPopupMenu menu, String label)
	{
		return Arrays.stream(menu.getComponents()).filter(c -> c instanceof JMenuItem).map(c -> (JMenuItem) c).filter(i -> i.getText().equals(label))
			.findFirst().get();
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

			assertEquals("3 items, gains +7.00M, losses -4.00M", tab.heading().sum().accessibleText());

			sortBy(ProfitSort.LOSS.label);
			assertEquals(ProfitSort.LOSS, state.profitSort());
			tab.bind(week().build());
			assertEquals("Dragon claws", names().get(0));

			sortBy("Recipes only");
			tab.bind(week().build());
			assertEquals(Arrays.asList("Armadyl godsword"), names());
			assertEquals("the headline isn't about these rows alone", "Recipes only, +2.00M, show everything again", tab.heading().sum().accessibleText());
			tab.heading().sum().press();
			tab.bind(week().build());
			assertEquals(3, names().size());

			// without a loss there is no loss to name, and nothing to narrow the list to
			tab.bind(week().items(Arrays.asList(row("i2", "Abyssal whip", 5_000_000, false))).recipes(new ArrayList<>()).build());
			assertEquals("the gains would be the headline again", "1 item", tab.heading().sum().accessibleText());
			tab.heading().order().press();
			assertFalse(labels(tab.heading().lastMenu()).contains("Recipes only"));
		});
	}

	private void sortBy(String label)
	{
		tab.heading().order().press();
		item(tab.heading().lastMenu(), label).doClick();
	}

	/** Lines that come and go take their room from the chart: the list stays where it is. */
	@Test
	public void theCardKeepsItsHeight() throws Exception
	{
		edt(() ->
		{
			tab.bind(week().build());
			int plain = tab.answer().getPreferredSize().height;
			tab.bind(week().notCounted(2).unresolvedCount(2).build());
			assertEquals(plain, tab.answer().getPreferredSize().height);
			// hidden history is said in the first line: it takes nothing from the chart
			tab.answer().setSize(230, plain);
			tab.answer().doLayout();
			int chart = tab.answer().chart().getHeight();
			tab.bind(week().notCounted(2).unresolvedCount(2).hiddenBeforeMs(now).build());
			assertTrue(tab.answer().showAll().isVisible());
			assertEquals(chart, tab.answer().chart().getHeight());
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
			assertEquals("Holding 52.1M, +836K if sold", tab.stillOut().holding().accessibleText());
			assertEquals("2 to review, sold for 12.1M in all", tab.stillOut().review().accessibleText());
			// an answered sale that goes on: not to review yet, and not counted either
			tab.bind(week().showUnresolved(true).unresolvedWaiting(1).unresolvedNotCounted(3_600_000).build());
			assertEquals("0 to review, 3.60M not counted yet", tab.stillOut().review().accessibleText());
			tab.bind(week().showHolding(true).holdingAtCost(52_100_000).holdingIfSold(836_000L).showUnresolved(true).unresolvedCount(2)
				.unresolvedWaiting(1).unresolvedNotCounted(15_700_000).build());
			assertEquals("2 to review, 15.7M not counted yet", tab.stillOut().review().accessibleText());
			// a toast takes its place, as on the Trade tab
			panel.say("Done");
			assertFalse(tab.stillOut().isVisible());
			panel.toastView().hideToast();
			assertTrue(tab.stillOut().isVisible());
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
			assertTrue(labels.toString(), labels.containsAll(Arrays.asList("Session", "Last hour", "Last 12 hours", "Yesterday", "Last 7 days", "Last week", "This month",
				"This year", "Hours or days…", "Dates…", "Reset session", "Hide history before")));
		});
	}
}
