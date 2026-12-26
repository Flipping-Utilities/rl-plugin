package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.OldStock;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.components.FlatButton;
import java.awt.Component;
import java.awt.Container;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

/** The window that shows a past next to 1.x: what it counts to in each way, what counts now, and nothing ticked or changed unasked. */
public class MigrationWizardTest
{
	static final String FILE = "Big.json";

	static final class Model implements MigrationWizard.Model
	{
		final Map<String, MigrationStatus> statuses = new LinkedHashMap<>();
		String appliedFile;
		MigrationMode appliedMode;
		Map<Integer, MigrationBuild.CarryIn> appliedCarry;
		OldStock.Answer appliedOldStock;
		String kept;
		long version = 1;

		@Override
		public Map<String, MigrationStatus> statuses()
		{
			return statuses;
		}

		@Override
		public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn)
		{
			appliedFile = file;
			appliedMode = mode;
			appliedCarry = carryIn;
		}

		@Override
		public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, OldStock.Answer oldStock)
		{
			apply(file, mode, carryIn);
			appliedOldStock = oldStock;
		}

		@Override
		public void retry(String file)
		{
		}

		@Override
		public void keep(String file)
		{
			kept = file;
		}

		@Override
		public long version()
		{
			return version;
		}
	}

	static MigrationStatus wizard(long v1, long v2)
	{
		return wizard(MigrationMode.RECALC, v1, v2);
	}

	/** An upgraded account ({@code now}: how its past counts) whose figures are compared. */
	static MigrationStatus review(MigrationMode now, MigrationPreview p)
	{
		return MigrationStatus.migrated("987", "Big", FILE, false, now, p.getV1AllTime(), p.getV2AllTime(), true, true, 0).review(p);
	}

	static MigrationStatus wizard(MigrationMode now, long v1, long v2)
	{
		MigrationPreview p = new MigrationPreview(0, 12_345, v1, v2,
			Arrays.asList(new MigrationPreview.Row("All time", v1, v2), new MigrationPreview.Row("Last 90 days", 10, 12),
				new MigrationPreview.Row("Last 30 days", 5, 6), new MigrationPreview.Row("Flips", 900, 880)),
			Collections.singletonList(new MigrationPreview.ItemChange(4151, 1_000_000, 400_000)), 0, 3, 1,
			Arrays.asList(new MigrationPreview.Unsold(4151, 2, 3_000_000, System.currentTimeMillis() - 400L * 86_400_000L), new MigrationPreview.Unsold(11802, 1, 9_000_000, System.currentTimeMillis() - 95L * 86_400_000L)),
			"sha", null);
		return review(now, p);
	}

	static String all(List<String> texts)
	{
		return String.join("\n", texts);
	}

	/** The footer's Apply can be pressed. */
	private static boolean canApply(MigrationWizard w)
	{
		return button(w, "Apply").isEnabled();
	}

	private static FlatButton button(Container c, String text)
	{
		for (Component k : c.getComponents())
		{
			FlatButton b = k instanceof FlatButton ? (text.equals(((FlatButton) k).getText()) ? (FlatButton) k : null) : k instanceof Container ? button((Container) k, text) : null;
			if (b != null)
			{
				return b;
			}
		}
		return null;
	}

	@Test
	public void showsWhatEachWayCountsToAndWhichOneCountsNow()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> id == 4151 ? "Abyssal whip" : null);
		w.open(FILE);
		String t = all(w.texts());
		assertTrue(t, t.contains("The 2.0 way   now\n+1.40B") && t.contains("As 1.x showed it\n+1.00B") && t.contains("Start at zero\n0"));
		for (String s : Arrays.asList("All time", "Last 90 days", "Last 30 days", "Flips", "Biggest differences", "Abyssal whip"))
		{
			assertTrue(s + " in " + t, t.contains(s));
		}
		assertFalse("nothing to apply: it counts like this now", canApply(w));

		w.choose(MigrationMode.HYBRID);
		assertTrue(canApply(w));
		w.applyNow();
		assertEquals(MigrationMode.HYBRID, m.appliedMode);
		assertTrue("nothing is taken into stock unasked", m.appliedCarry.isEmpty());
	}

	/** Calculated again, late trades still aren't in order where other PCs have them: the window says so, and what does it. */
	@Test
	public void lateTradesNameWhatPutsThemInOrder()
	{
		for (int n : new int[]{0, 1, 3})
		{
			Model m = new Model();
			m.statuses.put(FILE, review(MigrationMode.RECALC, wizard(1_000_000_000L, 1_400_000_000L).getPreview().withLateTrades(n)));
			MigrationWizard w = new MigrationWizard(m, id -> null);
			w.open(FILE);
			String t = all(w.texts());
			assertEquals(t, n > 0, t.contains("\"Late trades: recalculate?\" in Profit, To review"));
			assertEquals(t, n == 1, t.contains("1 trade came days late, and older sales aren't matched with it."));
			assertEquals(t, n == 3, t.contains("3 trades came days late, and older sales aren't matched with them."));
		}
	}

	/** The upgrade kept what 1.x showed: the window says that is how it counts, it doesn't argue for something else. */
	@Test
	public void aKeptPastIsShownAsTheOneThatCounts()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(MigrationMode.HYBRID, 1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String t = all(w.texts());
		assertTrue(t, t.contains("As 1.x showed it   now"));
		assertTrue(t, t.contains("Which of these do you still have?"));
		assertFalse(canApply(w));
		w.tick(11802, Pool.MERCH);
		assertTrue("a ticked item is something to apply", canApply(w));
		assertTrue(all(w.texts()), all(w.texts()).contains("1 item, 9.00M"));
		w.applyNow();
		assertEquals(Collections.singleton(11802), m.appliedCarry.keySet());
		assertEquals(1, m.appliedCarry.get(11802).qty);
	}

	@Test
	public void leavingItAsItIsChangesNothing()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.choose(MigrationMode.FRESH);
		button(w, "Leave it as it is").doClick();
		assertEquals(FILE, m.kept);
		assertNull(m.appliedMode);
	}

	@Test
	public void aLongCarryInListShowsAPageAtATimeAndCountsEveryTick()
	{
		List<MigrationPreview.Unsold> unsold = new java.util.ArrayList<>();
		for (int i = 0; i < 75; i++)
		{
			unsold.add(new MigrationPreview.Unsold(1000 + i, 1, 1_000_000, 0));
		}
		MigrationStatus base = wizard(1_000_000_000L, 1_050_000_000L);
		MigrationPreview p0 = base.getPreview();
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), p0.getOrders(), p0.getV1AllTime(), p0.getV2AllTime(),
			p0.getPeriods(), p0.getBiggest(), p0.getMoreItems(), p0.getMissingBuyQty(), p0.getMissingBuyItems(), unsold, "sha", null);
		Model m = new Model();
		m.statuses.put(FILE, review(MigrationMode.RECALC, p));
		MigrationWizard w = new MigrationWizard(m, id -> "Item " + id);
		w.open(FILE);
		w.choose(MigrationMode.HYBRID);
		String page1 = all(w.texts());
		assertFalse(page1, page1.contains("Item 1070"));
		m.statuses.put(FILE, review(MigrationMode.HYBRID, p.withHeld(java.util.Collections.singletonMap(1070, Pool.FLIP))));
		w.open(FILE);
		assertTrue("what was ticked before is on the first page: " + all(w.texts()), all(w.texts()).contains("Item 1070"));
		m.statuses.put(FILE, review(MigrationMode.RECALC, p));
		w.open(FILE);
		w.choose(MigrationMode.HYBRID);
		assertTrue(page1, page1.contains("Item 1019"));
		assertFalse("one page at a time: " + page1, page1.contains("Item 1020"));
		assertTrue(page1, page1.contains("[Show 20 more (55 older left)]"));
		w.tick(1000, Pool.FLIP);
		w.showMore();
		w.showMore();
		w.showMore();
		w.tick(1074, Pool.FLIP);
		String all = all(w.texts());
		assertFalse("everything shown: " + all, all.contains("more ("));
		assertTrue(all, all.contains("2 items"));
		w.applyNow();
		assertEquals(new java.util.HashSet<>(Arrays.asList(1000, 1074)), m.appliedCarry.keySet());
	}

	/** osrs.cloud has the history: another way would be undone by the next pull, so none is offered. The old stock can still be answered. */
	@Test
	public void aSyncedPastCantBeCountedAnotherWay()
	{
		for (MigrationMode now : MigrationMode.values())
		{
			Model m = new Model();
			m.statuses.put(FILE, wizard(now, 1_000_000_000L, 1_400_000_000L).withOnSite(true));
			MigrationWizard w = new MigrationWizard(m, id -> null);
			w.open(FILE);
			String t = all(w.texts());
			assertTrue(t, t.contains(MigrationWizard.FIXED));
			assertEquals(t, now == MigrationMode.RECALC, t.contains(MigrationWizard.GONE));
			assertEquals(t, now == MigrationMode.RECALC, t.contains("The 2.0 way"));
			assertEquals(t, now == MigrationMode.HYBRID, t.contains("As 1.x showed it"));
			assertEquals(t, now == MigrationMode.FRESH, t.contains("Start at zero"));
			boolean asks = now != MigrationMode.RECALC;
			assertEquals("a past counted again knows what is left: " + t, asks, t.contains("Which of these do you still have?"));
			if (asks)
			{
				assertFalse(canApply(w));
			}
			else
			{
				assertNull(button(w, "Apply"));
			}
			button(w, asks ? "Leave it as it is" : "Close").doClick();
			assertEquals(FILE, m.kept);
			assertNull(m.appliedMode);
		}
		for (boolean goesUp : new boolean[]{true, false})
		{
			Model m = new Model();
			m.statuses.put(FILE, wizard(MigrationMode.HYBRID, 1_000_000_000L, 1_400_000_000L).withGoesUp(goesUp));
			MigrationWizard w = new MigrationWizard(m, id -> null);
			w.open(FILE);
			String t = all(w.texts());
			assertEquals(t, goesUp, t.contains("You can change it until osrs.cloud has this account."));
			assertEquals(t, !goesUp, t.contains("you can change it again later"));
		}
		Model m = new Model();
		MigrationPreview p = new MigrationPreview(0, 12_345, 1_000, 2_000, Collections.singletonList(new MigrationPreview.Row("All time", 1_000, 2_000)),
			Collections.emptyList(), 0, 0, 0, Collections.emptyList(), "sha", new OldStock.Summary(3, 50, 300));
		m.statuses.put(FILE, review(MigrationMode.RECALC, p).withOnSite(true));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.answerOldStock(OldStock.Answer.CLOSE);
		assertTrue(canApply(w));
		w.applyNow();
		assertEquals(MigrationMode.RECALC, m.appliedMode);
		assertEquals(OldStock.Answer.CLOSE, m.appliedOldStock);
	}

	/** What the player still has can be said and changed at any time, also when osrs.cloud has the account. */
	@Test
	public void whatIsStillThereCanBeChangedLater()
	{
		for (boolean synced : new boolean[]{false, true})
		{
			for (MigrationMode now : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.FRESH})
			{
				Model m = new Model();
				MigrationStatus s = wizard(now, 1_000_000_000L, 1_400_000_000L);
				m.statuses.put(FILE, s.review(s.getPreview().withHeld(java.util.Collections.singletonMap(4151, Pool.MERCH))).withOnSite(synced));
				MigrationWizard w = new MigrationWizard(m, id -> null);
				w.open(FILE);
				assertTrue("ticked as it was", all(w.texts()).contains("1 item, "));
				assertFalse("nothing changed", canApply(w));
				w.tick(4151, Pool.FLIP);
				assertTrue("put somewhere else", canApply(w));
				w.tick(4151, Pool.MERCH);
				assertFalse("as it was", canApply(w));
				w.tick(11802, Pool.FLIP);
				w.applyNow();
				assertEquals(now, m.appliedMode);
				assertEquals("only what was changed", Collections.singleton(11802), m.appliedCarry.keySet());

				w.open(FILE);
				w.tick(4151, Pool.FLIP);
				w.applyNow();
				assertEquals(Collections.singleton(4151), m.appliedCarry.keySet());
				assertEquals(Pool.FLIP, m.appliedCarry.get(4151).pool);

				w.open(FILE);
				w.tick(4151, null);
				assertTrue("not there any more", canApply(w));
				w.applyNow();
				assertEquals(Collections.singletonMap(4151, MigrationBuild.CarryIn.NONE), m.appliedCarry);
			}
		}
	}

	@Test
	public void oldStockIsOneOptionalAnswerThatMovesThePreview()
	{
		MigrationPreview p0 = wizard(1_000_000_000L, 1_400_000_000L).getPreview();
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), p0.getOrders(), p0.getV1AllTime(), p0.getV2AllTime(),
			p0.getPeriods(), p0.getBiggest(), p0.getMoreItems(), p0.getMissingBuyQty(), p0.getMissingBuyItems(), p0.getUnsold(),
			"sha", new OldStock.Summary(1_062, 50_000, 300_000_000L));
		Model m = new Model();
		m.statuses.put(FILE, review(MigrationMode.RECALC, p));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String later = all(w.texts());
		assertTrue(later, later.contains("Bought over a year ago, never sold"));
		assertTrue(later, later.contains("1,062 items"));
		assertTrue("decide later by default: " + later, later.contains("They wait in Profit, To review."));
		assertTrue(later, later.contains(UiFormat.gp(1_400_000_000L)));

		w.answerOldStock(OldStock.Answer.USED);
		String used = all(w.texts());
		assertTrue("used up is a loss in all time: " + used, used.contains(UiFormat.gp(1_100_000_000L)));
		assertFalse("dated when bought, not today: recent periods don't move: " + used, used.contains(UiFormat.gp(12 - 300_000_000L)));
		assertTrue(used, used.contains("Counted as a loss of " + UiFormat.gp(300_000_000L) + " at each item's last trade."));
		w.answerOldStock(OldStock.Answer.KEEP);
		String keep = all(w.texts());
		assertTrue(keep, keep.contains(UiFormat.gp(1_400_000_000L)));
		w.applyNow();
		assertEquals(MigrationMode.RECALC, m.appliedMode);
		assertEquals(OldStock.Answer.KEEP, m.appliedOldStock);

		// keep the past: the past isn't recalculated, the ticks cover old buys instead
		w.open(FILE);
		w.choose(MigrationMode.HYBRID);
		assertFalse(all(w.texts()).contains("Bought over a year ago"));
		w.applyNow();
		assertEquals(OldStock.Answer.LATER, m.appliedOldStock);
	}

	/**
	 * Old stock that cost more than the recalculated all time: "Used up" isn't offered (a one-line reason instead, and a
	 * used-up answer falls back to decide later); "Sold or used elsewhere" closes them with no profit change; recipe
	 * parts left to Unresolved are counted.
	 */
	@Test
	public void usedUpIsNotOfferedWhenTheLossIsOutOfScale()
	{
		MigrationPreview p0 = wizard(1_000_000_000L, 1_400_000_000L).getPreview();
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), p0.getOrders(), p0.getV1AllTime(), p0.getV2AllTime(),
			p0.getPeriods(), p0.getBiggest(), p0.getMoreItems(), p0.getMissingBuyQty(), p0.getMissingBuyItems(), p0.getUnsold(),
			"sha", new OldStock.Summary(1_062, 50_000, 9_000_000_000L, new long[0], new long[0], 3, 120, 40_000_000L,
				java.util.Collections.emptyMap()));
		Model m = new Model();
		m.statuses.put(FILE, review(MigrationMode.RECALC, p));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String later = all(w.texts());
		// one quiet line, the reason folded under "Why?"
		assertTrue(later, later.contains("Used up (not offered)") && later.contains("Why?"));
		assertFalse(later, later.contains("\"Used up\" isn't offered"));
		w.openUsedUpWhy();
		assertTrue(all(w.texts()), all(w.texts()).contains("\"Used up\" isn't offered: they cost " + UiFormat.gp(9_000_000_000L)));
		assertTrue(later, later.contains("120 recipe parts (3 items, cost " + UiFormat.gp(40_000_000L) + ")"));

		w.answerOldStock(OldStock.Answer.USED);
		String used = all(w.texts());
		assertTrue("not offered: decide later instead: " + used, used.contains("They wait in Profit, To review."));
		assertTrue(used, used.contains(UiFormat.gp(1_400_000_000L)));

		w.answerOldStock(OldStock.Answer.CLOSE);
		String close = all(w.texts());
		assertTrue(close, close.contains("No change to your profit"));
		assertTrue("no profit change: " + close, close.contains(UiFormat.gp(1_400_000_000L)));
		w.applyNow();
		assertEquals(OldStock.Answer.CLOSE, m.appliedOldStock);
	}

	@Test
	public void countingNothingStillAsksWhatIsLeft()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.choose(MigrationMode.FRESH);
		assertTrue(all(w.texts()), all(w.texts()).contains("Which of these do you still have?"));
	}

	@Test
	public void failureShowsRetryAndCopyDetails()
	{
		Model m = new Model();
		m.statuses.put(FILE, MigrationStatus.queued("987", "Big", FILE).failed("Unexpected end of file", "trace"));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String t = all(w.texts());
		assertTrue(t, t.contains("Big's 1.x file didn't load"));
		assertTrue(t, t.contains("The file is still there, unchanged."));
		assertTrue(t, t.contains("Try again") && t.contains("Copy details"));
	}
}
