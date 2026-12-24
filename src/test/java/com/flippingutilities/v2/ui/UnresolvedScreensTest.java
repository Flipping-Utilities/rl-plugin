package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.components.AnswerRow;
import com.flippingutilities.v2.ui.components.GroupLine;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.unresolved.UnresolvedDemo;
import com.flippingutilities.v2.unresolved.UnresolvedDemo.Scene;
import java.awt.Container;
import java.awt.event.KeyEvent;
import java.awt.event.KeyListener;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import javax.swing.SwingUtilities;
import org.junit.Test;

/** The pages of sales to review over a real ledger with the real detectors: what a press does, and what a refresh keeps. */
public class UnresolvedScreensTest
{
	private static final int BOW = 20997, BLOWPIPE = 12926, WHIP = 4151, SCYTHE = 22325;
	private static final int WIDTH = 230;

	private UnresolvedDemo demo;
	private SidebarController ctl;
	private SidebarPanel panel;
	/** While true reads wait in {@link #reads}, as on a slow ledger. */
	private boolean hold;
	private final Deque<Runnable> reads = new ArrayDeque<>();

	private interface Body
	{
		void run() throws Exception;
	}

	private void on(Scene scene, Body body) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		Throwable[] failed = new Throwable[1];
		SwingUtilities.invokeAndWait(() ->
		{
			try
			{
				long now = SidebarV2Preview.NOW;
				demo = UnresolvedDemo.build(now, SidebarV2Preview.ZONE, scene, null);
				SampleSidebarData data = SampleSidebarData.novitas(now, SidebarV2Preview.ZONE).whatsNew(false).migrationConfirmed(true);
				SidebarSources sources = SidebarSources.builder().live(data).ledger(demo.sidebar.ledger(data)).unresolved(demo.sidebar).migration(data)
					.actions(demo.sidebar.actions(data)).catalog(SidebarV2Preview.catalog()).version(() -> demo.sidebar.version())
					.clock(Clock.fixed(Instant.ofEpochMilli(now), SidebarV2Preview.ZONE)).build();
				ctl = new SidebarController(sources, new SidebarViewState(), null, Runnable::run, r ->
				{
					if (hold)
					{
						reads.add(r);
					}
					else
					{
						r.run();
					}
				}, Runnable::run);
				panel = new SidebarPanel(ctl, null);
				panel.setSize(242, 900);
				panel.refreshAll();
				panel.openUnresolved();
				body.run();
			}
			catch (Throwable t)
			{
				failed[0] = t;
			}
		});
		if (failed[0] != null)
		{
			throw new AssertionError(failed[0]);
		}
	}

	private void letReadsLand()
	{
		hold = false;
		while (!reads.isEmpty())
		{
			reads.poll().run();
		}
	}

	private UnresolvedScreen list()
	{
		return panel.screen(SidebarPanel.UNRESOLVED);
	}

	private UnresolvedDetailScreen detail()
	{
		return panel.screen(SidebarPanel.UNRESOLVED_DETAIL);
	}

	private UnresolvedGroupScreen group()
	{
		return panel.screen(SidebarPanel.UNRESOLVED_GROUP);
	}

	private List<UnresolvedRow> open()
	{
		return demo.sidebar.unresolved(AccountScope.ALL).getRows();
	}

	private String key(UnresolvedKind kind, int item)
	{
		return open().stream().filter(r -> r.getKind() == kind && r.getItemId() == item).findFirst().orElseThrow(AssertionError::new).getKey();
	}

	private ReviewRow row(UnresolvedKind kind, String name)
	{
		return list().rows(kind).stream().filter(r -> r.model().getName().equals(name)).findFirst().orElseThrow(AssertionError::new);
	}

	// ---- the list ----------------------------------------------------------------------------------------------

	@Test
	public void aYesTakesTheGuessAndLeavesTheOtherRowsAlone() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			ReviewRow bow = row(UnresolvedKind.MISSING_BUY, "Twisted bow");
			assertEquals("One you kept?", bow.ask(WIDTH));
			assertEquals("+73.0M", bow.model().getEffect());
			ReviewRow other = row(UnresolvedKind.MISSING_BUY, "Toxic blowpipe");
			int before = open().size();
			bow.button().doClick();
			assertTrue(open().stream().noneMatch(r -> r.getKind() == UnresolvedKind.MISSING_BUY && r.getItemId() == BOW));
			assertTrue(open().size() <= before);
			assertSame("a row that didn't change is not built again", other, row(UnresolvedKind.MISSING_BUY, "Toxic blowpipe"));
			assertEquals("still on the list", SidebarPanel.UNRESOLVED, panel.currentCard());
		});
	}

	@Test
	public void theSecondClickOfADoubleClickAnswersNothing() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			List<ReviewRow> made = list().rows(UnresolvedKind.MADE_FROM_PARTS);
			assertEquals(2, made.size());
			ReviewRow second = made.get(1);
			made.get(0).button().doClick();
			second.button().doClick();
			assertEquals(1, open().stream().filter(r -> r.getKind() == UnresolvedKind.MADE_FROM_PARTS).count());
		});
	}

	@Test
	public void theGuardLetsTheNextAnswerThroughAfterAMoment()
	{
		long[] now = {-5_000_000_000L};
		int[] runs = {0};
		ClickGuard g = new ClickGuard(() -> now[0]);
		g.run(() -> runs[0]++);
		now[0] += 200_000_000L;
		g.run(() -> runs[0]++);
		assertEquals(1, runs[0]);
		now[0] += 400_000_000L;
		g.run(() -> runs[0]++);
		assertEquals(2, runs[0]);
	}

	@Test
	public void aRowOpensItsQuestionAndOneWithoutAGuessHasNoButton() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			ReviewRow pipe = row(UnresolvedKind.MISSING_BUY, "Toxic blowpipe");
			assertNull(pipe.model().getButton());
			assertEquals("Where from?", pipe.ask(WIDTH));
			pipe.press();
			assertEquals(SidebarPanel.UNRESOLVED_DETAIL, panel.currentCard());
			assertEquals(key(UnresolvedKind.MISSING_BUY, BLOWPIPE), detail().shownKey());
			assertTrue(detail().answers().stream().noneMatch(AnswerRow::isSelected));
			assertFalse("nothing is picked for the player", detail().applyButton().isEnabled());
		});
	}

	@Test
	public void aLongKindShowsItsBiggestAndLeadsToTheRest() throws Exception
	{
		on(Scene.QUEUE, () ->
		{
			long n = demo.sidebar.unresolved(ctl.scope()).getRows().stream().filter(r -> r.getKind() == UnresolvedKind.MISSING_BUY).count();
			UnresolvedScreen.Group g = list().group(UnresolvedKind.MISSING_BUY);
			assertEquals(UnresolvedScreen.TOP, list().rows(UnresolvedKind.MISSING_BUY).size());
			assertEquals("Answer all " + n, g.heading.link());
			assertTrue(g.rest.getText(), g.rest.getText().startsWith("See " + (n - UnresolvedScreen.TOP) + " smaller, "));
			g.rest.doClick();
			assertEquals(SidebarPanel.UNRESOLVED_GROUP, panel.currentCard());
			assertEquals(n, group().group().getCount());
			panel.back();
			g.heading.press();
			assertEquals(SidebarPanel.UNRESOLVED_GROUP, panel.currentCard());
		});
	}

	@Test
	public void oneOfAKindHasNoAnswerAll() throws Exception
	{
		on(Scene.MIXED, () -> assertNull(list().group(UnresolvedKind.OTHER_ACCOUNT).heading.link()));
	}

	@Test
	public void theSureButtonIsForSeveralOnly() throws Exception
	{
		on(Scene.CLEAN, () ->
		{
			UnresolvedRow sure = UnresolvedRow.builder().key("a").kind(UnresolvedKind.MADE_FROM_PARTS).itemId(1).itemName("A").qty(1).headline("sold 1.00M")
				.guess("Made from B").guessEffect(5L).confidence(Confidence.SURE).gp(1_000_000).atMs(1).build();
			UnresolvedSnapshot one = UnresolvedSnapshot.builder().rows(Collections.singletonList(sure)).sureGuesses(1).sureProfit(5L).build();
			list().bind(one);
			assertFalse(list().sureButton().isVisible());
			list().bind(one.toBuilder().rows(Arrays.asList(sure, sure.toBuilder().key("b").build())).sureGuesses(2).sureWhat("recipes").sureProfit(55_000_000L).build());
			assertTrue(list().sureButton().isVisible());
			assertEquals("Yes to 2 sure recipes, +55.0M", list().sureButton().getText());
		});
	}

	@Test
	public void nothingIsSaidBeforeTheFirstReadAndEmptyIsSaidPlainly() throws Exception
	{
		on(Scene.CLEAN, () ->
		{
			assertEquals("Nothing to review", list().emptyText());
			list().bind(UnresolvedSnapshot.builder().scanning(true).build());
			assertEquals("Reading your history", list().emptyText());
			list().bind(UnresolvedSnapshot.builder().waiting(1).notCounted(3_600_000).build());
			assertEquals("Nothing to answer yet", list().emptyText());
			assertEquals("3.60M sold, not in profit yet", list().noteText());
			assertEquals("A sale you answered has sold more. You're asked about the rest when its order ends.", list().statusText());
			UnresolvedScreen fresh = new UnresolvedScreen(ctl, panel);
			assertTrue(fresh.isLoading());
			assertNull(fresh.emptyText());
			fresh.bind(UnresolvedSnapshot.EMPTY);
			assertFalse(fresh.isLoading());
		});
	}

	// ---- one question ------------------------------------------------------------------------------------------

	@Test
	public void theGuessIsPickedAndItsChangeShowsBeforeApply() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			hold = true;
			panel.openUnresolvedDetail(key(UnresolvedKind.MISSING_BUY, BOW));
			letReadsLand();
			UnresolvedDetailScreen d = detail();
			assertEquals("+73.0M", d.answers().get(0).effect());
			assertTrue(d.answers().get(0).isSelected());
			assertTrue(d.change().text(), d.change().isChange() && d.change().text().contains("+73.0M"));
			assertTrue(d.applyButton().isEnabled());
			hold = true;
			d.choose("leave");
			assertFalse("its change isn't on screen yet", d.applyButton().isEnabled());
			int before = open().size();
			d.applyButton().doClick();
			assertEquals(before, open().size());
			letReadsLand();
			assertTrue(d.applyButton().isEnabled());
		});
	}

	@Test
	public void aRefreshKeepsTheAnswerThePriceAndTheTick() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			panel.openUnresolvedDetail(key(UnresolvedKind.OTHER_ACCOUNT, WHIP));
			UnresolvedDetailScreen d = detail();
			d.choose("cost");
			assertFalse(d.applyButton().isEnabled());
			d.input().setText("cheap");
			assertFalse(d.applyButton().isEnabled());
			d.input().setText("1.71m");
			assertTrue(d.applyButton().isEnabled());
			List<AnswerRow> rows = new ArrayList<>(d.answers());
			String said = d.change().text();
			panel.refreshAll();
			assertEquals("1.71m", d.input().getText());
			assertEquals(rows, d.answers());
			assertEquals(said, d.change().text());
			assertTrue(d.applyButton().isEnabled());

			panel.openUnresolvedDetail(key(UnresolvedKind.LONG_HELD, SCYTHE));
			detail().tickAlways();
			panel.refreshAll();
			assertTrue(detail().isAlways());
		});
	}

	@Test
	public void applyGoesOnToTheNextQuestion() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			String bow = key(UnresolvedKind.MISSING_BUY, BOW);
			panel.openUnresolvedDetail(bow);
			String next = demo.sidebar.detail(ctl.scope(), bow).getNext();
			detail().applyButton().doClick();
			assertEquals(SidebarPanel.UNRESOLVED_DETAIL, panel.currentCard());
			assertEquals(next, detail().shownKey());
			assertTrue(detail().headerText(), detail().headerText().startsWith("Question 1 of "));
			panel.back();
			assertEquals("back is the list, not the question before", SidebarPanel.UNRESOLVED, panel.currentCard());
		});
	}

	@Test
	public void theArrowKeysGoThroughTheAnswers() throws Exception
	{
		on(Scene.MIXED, () ->
		{
			panel.openUnresolvedDetail(key(UnresolvedKind.MISSING_BUY, BOW));
			List<AnswerRow> rows = detail().answers();
			press(rows.get(0), KeyEvent.VK_DOWN);
			assertTrue(rows.get(1).isSelected());
			assertFalse(rows.get(0).isSelected());
			press(rows.get(1), KeyEvent.VK_UP);
			assertTrue(rows.get(0).isSelected());
			press(rows.get(0), KeyEvent.VK_UP);
			assertTrue("the first stays picked", rows.get(0).isSelected());
		});
	}

	private static void press(AnswerRow row, int code)
	{
		KeyEvent e = new KeyEvent(row, KeyEvent.KEY_PRESSED, 0, 0, code, KeyEvent.CHAR_UNDEFINED);
		for (KeyListener l : row.getKeyListeners())
		{
			l.keyPressed(e);
		}
	}

	// ---- many at once ------------------------------------------------------------------------------------------

	@Test
	public void theExactFigureTakesThePlaceOfTheEstimate() throws Exception
	{
		on(Scene.QUEUE, () ->
		{
			hold = true;
			panel.openUnresolvedGroup("MISSING_BUY|now");
			UnresolvedGroupScreen g = group();
			while (g.group() == null)
			{
				reads.poll().run();
			}
			AnswerRow yes = g.answer(UnresolvedSidebar.GUESS);
			assertTrue(yes.effect(), yes.effect().startsWith("about "));
			assertTrue("our guesses are picked beforehand", yes.isSelected());
			assertFalse("but what they do isn't on screen yet", g.applyButton().isEnabled());
			letReadsLand();
			assertTrue(g.applyButton().isEnabled());
			assertFalse(yes.effect(), yes.effect().startsWith("about "));
			assertTrue(g.change().text(), g.change().text().contains(yes.effect()));
		});
	}

	@Test
	public void theRestOfTheGroupShowsFiftyAtATime() throws Exception
	{
		on(Scene.QUEUE, () ->
		{
			panel.openUnresolvedGroup("MISSING_BUY|now");
			UnresolvedGroupScreen g = group();
			int n = g.group().getCount();
			assertTrue(n > UnresolvedGroupScreen.ROWS);
			assertEquals(UnresolvedGroupScreen.ROWS, g.rows().size());
			assertEquals("Show " + (n - UnresolvedGroupScreen.ROWS) + " more", g.moreButton().getText());
			ReviewRow first = g.rows().get(0);
			g.moreButton().doClick();
			assertEquals(n, g.rows().size());
			assertSame(first, g.rows().get(0));
			assertFalse(g.moreButton().isVisible());
			panel.refreshAll();
			assertEquals("a refresh doesn't fold them", n, g.rows().size());
		});
	}

	@Test
	public void olderGroupsAreKeyedAndOpenTheirPage() throws Exception
	{
		on(Scene.QUEUE, () ->
		{
			UnresolvedOlderScreen screen = new UnresolvedOlderScreen(ctl, panel);
			UnresolvedGroup g = UnresolvedGroup.builder().key("LONG_HELD|1").kind(UnresolvedKind.LONG_HELD).age("90 days to 1 year").count(3).atCost(1_000_000)
				.worthNow(2_000_000L).build();
			screen.bind(OlderSnapshot.builder().count(3).atCost(1_000_000).groups(Collections.singletonList(g)).build());
			Container rows = (Container) screen.body.getComponent(2);
			assertEquals("the kind, then the group", 2, rows.getComponentCount());
			GroupLine line = (GroupLine) rows.getComponent(1);
			assertEquals("cost 1.00M, worth 2.00M now", line.model().getWorth());
			UnresolvedGroup less = UnresolvedGroup.builder().key(g.getKey()).kind(g.getKind()).age(g.getAge()).count(2).atCost(900_000).build();
			screen.bind(OlderSnapshot.builder().count(2).atCost(900_000).groups(Collections.singletonList(less)).build());
			assertSame(line, rows.getComponent(1));
			assertEquals("2", line.model().getCount());
			line.press();
			assertEquals(SidebarPanel.UNRESOLVED_GROUP, panel.currentCard());
			assertEquals("LONG_HELD|1", group().group().getKey());
		});
	}

	// ---- given answers -----------------------------------------------------------------------------------------

	@Test
	public void anAnswerToManyUnfoldsAndOneOfThemIsUndone() throws Exception
	{
		on(Scene.QUEUE, () ->
		{
			demo.sidebar.actions(null).answerGroup(AccountScope.ALL, "LONG_HELD|1", "leave");
			panel.openUnresolvedResolved();
			UnresolvedResolvedScreen s = panel.screen(SidebarPanel.UNRESOLVED_RESOLVED);
			assertEquals(1, s.lines().size());
			ReviewRow all = (ReviewRow) s.lines().get(0);
			ResolvedRow answer = s.shown().get(0);
			int parts = answer.getParts().size();
			assertTrue(parts > 1);
			all.press();
			assertEquals(1 + parts, s.lines().size());
			assertSame(all, s.lines().get(0));
			panel.refreshAll();
			assertEquals("a refresh doesn't fold it", 1 + parts, s.lines().size());
			((ReviewRow) s.lines().get(1)).button().doClick();
			int left = s.shown().stream().mapToInt(r -> Math.max(1, r.getParts().size())).sum();
			assertEquals(parts - 1, left);
		});
	}

	// ---- words -------------------------------------------------------------------------------------------------

	private static UnresolvedRow.UnresolvedRowBuilder guess(UnresolvedKind kind, String guess, Long effect)
	{
		return UnresolvedRow.builder().key("k").kind(kind).itemId(1).itemName("Item").qty(1).headline("sold 1.00M").guess(guess).guessEffect(effect)
			.confidence(Confidence.LIKELY).atMs(0);
	}

	private static ReviewRow.Model words(UnresolvedRow r)
	{
		return UnresolvedWords.row(r, true, 3 * 3_600_000L);
	}

	@Test
	public void aGuessIsAskedShorterWhenThereIsLessRoom()
	{
		assertEquals(Arrays.asList("Decanted from Saradomin brew(3)?", "Decanted from (3)?", "Decanted?"),
			UnresolvedWords.asks(guess(UnresolvedKind.MADE_FROM_PARTS, "Decanted from Saradomin brew(3)", 1L).build()));
		assertEquals(Arrays.asList("3 of 5 bought on Pak hem?", "3 of 5 on Pak hem?", "On Pak hem?"),
			UnresolvedWords.asks(guess(UnresolvedKind.OTHER_ACCOUNT, "Bought on Pak hem", 1L).qty(5).guessNote("covers 3 of 5").build()));
	}

	/** No change and an unknown change are different things: only a change that is known can be taken from the list. */
	@Test
	public void anUnknownChangeIsNotCalledNone()
	{
		ReviewRow.Model same = words(guess(UnresolvedKind.LONG_HELD, "An investment", 0L).build());
		assertEquals("Move to Investments?", same.getAsks().get(0));
		assertTrue(same.getFull(), same.getFull().contains("Profit stays the same"));
		assertEquals("Yes", same.getButton());
		ReviewRow.Model unknown = words(guess(UnresolvedKind.MISTAKE, "Recalculate with the late trades", null).headline(null).build());
		assertEquals("3h ago", unknown.getEffect());
		assertNull(unknown.getButton());
		assertEquals("Late trades: recalculate?", unknown.getAsks().get(0));
		ReviewRow.Model checking = words(guess(UnresolvedKind.MISSING_BUY, "One you kept", 5L).checking(true).build());
		assertNull("not before the check", checking.getButton());
	}

	@Test
	public void theFullTextSaysWhoseItIsAndHowSureWeAre()
	{
		ReviewRow.Model m = words(guess(UnresolvedKind.MISSING_BUY, "One you kept", 5_000_000L).accountName("Pak hem").confidence(Confidence.MAYBE).build());
		assertEquals("Pak hem · 1.00M", m.getValue());
		assertEquals("Item, sold 1.00M on Pak hem. One you kept? Profit +5.00M (not sure)", m.getFull());
	}
}
