package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.OldStock;
import com.flippingutilities.v2.model.Pool;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** W3 acceptance: the setup window discloses step by step, recommends by gap, and carries nothing in unless ticked. */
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
		public long version()
		{
			return version;
		}
	}

	static MigrationStatus wizard(long v1, long v2)
	{
		MigrationPreview p = new MigrationPreview(0, 12_345, v1, v2,
			Arrays.asList(new MigrationPreview.Row("All time", v1, v2), new MigrationPreview.Row("Last 90 days", 10, 12),
				new MigrationPreview.Row("Last 30 days", 5, 6), new MigrationPreview.Row("Flips", 900, 880)),
			Collections.singletonList(new MigrationPreview.ItemChange(4151, 1_000_000, 400_000)), 0, 3, 1,
			Arrays.asList(new MigrationPreview.Unsold(4151, 2, 3_000_000, System.currentTimeMillis() - 400L * 86_400_000L), new MigrationPreview.Unsold(11802, 1, 9_000_000, System.currentTimeMillis() - 95L * 86_400_000L)),
			"sha", null);
		return MigrationStatus.queued("987", "Big", FILE).wizard(p);
	}

	static String all(List<String> texts)
	{
		return String.join("\n", texts);
	}

	@Test
	public void aLargeGapRecommendsRecalculateInTwoSteps()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> id == 4151 ? "Abyssal whip" : null);
		w.open(FILE);
		String step1 = all(w.texts());
		assertTrue("always three steps, the third greyed when nothing carries in: " + step1, step1.contains("1 of 3"));
		assertTrue(step1, step1.contains("Still own? (not needed)"));
		assertTrue("the recommended choice comes first, chip on its title line: " + step1,
			step1.indexOf("Recalculate everything") < step1.indexOf("Keep past") && step1.contains("Recalculate everything\n[Recommended]"));
		assertFalse("the preview isn't shown before it is asked for", step1.contains("Biggest changes"));

		w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
		String step2 = all(w.texts());
		for (String period : Arrays.asList("All time", "Last 90 days", "Last 30 days", "Flips", "Biggest changes", "Abyssal whip"))
		{
			assertTrue(period, step2.contains(period));
		}
		assertTrue(step2, step2.contains("Apply"));
		w.applyNow();
		assertEquals(MigrationMode.RECALC, m.appliedMode);
		assertTrue(m.appliedCarry.isEmpty());
	}

	@Test
	public void keepingThePastAddsTheCarryInStepWithNothingTicked()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_050_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String step1 = all(w.texts());
		assertTrue("small gap: keep the past is recommended and has a carry-in step: " + step1, step1.contains("1 of 3"));
		assertTrue(step1, step1.contains("Keep past, new from now\n[Recommended]"));
		assertFalse(step1, step1.contains("not needed"));

		w.goTo(MigrationWizard.TEST_STEP_CARRY);
		String step3 = all(w.texts());
		assertTrue(step3, step3.contains("Still own?"));
		assertTrue("nothing ticked by default: " + step3, step3.contains("0 items"));
		assertTrue(step3, step3.contains("To review › Older than 2.0"));
		w.applyNow();
		assertEquals(MigrationMode.HYBRID, m.appliedMode);
		assertTrue("untouched items aren't carried in", m.appliedCarry.isEmpty());

		w.open(FILE);
		w.goTo(MigrationWizard.TEST_STEP_CARRY);
		w.tick(11802, Pool.MERCH);
		assertTrue(all(w.texts()).contains("1 item" + UiFormat.DOT));
		w.applyNow();
		assertEquals(Collections.singleton(11802), m.appliedCarry.keySet());
		assertEquals(1, m.appliedCarry.get(11802).qty);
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
		m.statuses.put(FILE, MigrationStatus.queued("987", "Big", FILE).wizard(p));
		MigrationWizard w = new MigrationWizard(m, id -> "Item " + id);
		w.open(FILE);
		w.goTo(MigrationWizard.TEST_STEP_CARRY);
		String page1 = all(w.texts());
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

	@Test
	public void oldStockIsOneOptionalAnswerThatMovesThePreview()
	{
		MigrationPreview p0 = wizard(1_000_000_000L, 1_400_000_000L).getPreview();
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), p0.getOrders(), p0.getV1AllTime(), p0.getV2AllTime(),
			p0.getPeriods(), p0.getBiggest(), p0.getMoreItems(), p0.getMissingBuyQty(), p0.getMissingBuyItems(), p0.getUnsold(),
			"sha", new OldStock.Summary(1_062, 50_000, 300_000_000L));
		Model m = new Model();
		m.statuses.put(FILE, MigrationStatus.queued("987", "Big", FILE).wizard(p));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
		String later = all(w.texts());
		assertTrue(later, later.contains("Bought over a year ago, never sold"));
		assertTrue(later, later.contains("1,062 items"));
		assertTrue("decide later by default: " + later, later.contains("They wait in To review › Older than 2.0."));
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

		// keep the past: the past isn't recalculated, the carry-in step covers old buys instead
		w.open(FILE);
		w.choose(MigrationMode.HYBRID);
		w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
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
		m.statuses.put(FILE, MigrationStatus.queued("987", "Big", FILE).wizard(p));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
		String later = all(w.texts());
		// one quiet line, the reason folded under "Why?"
		assertTrue(later, later.contains("Used up (not offered)") && later.contains("Why?"));
		assertFalse(later, later.contains("\"Used up\" isn't offered"));
		w.openUsedUpWhy();
		assertTrue(all(w.texts()), all(w.texts()).contains("\"Used up\" isn't offered: they cost " + UiFormat.gp(9_000_000_000L)));
		assertTrue(later, later.contains("120 recipe parts (3 items, cost " + UiFormat.gp(40_000_000L) + ")"));

		w.answerOldStock(OldStock.Answer.USED);
		String used = all(w.texts());
		assertTrue("not offered: decide later instead: " + used, used.contains("They wait in To review › Older than 2.0."));
		assertTrue(used, used.contains(UiFormat.gp(1_400_000_000L)));

		w.answerOldStock(OldStock.Answer.CLOSE);
		String close = all(w.texts());
		assertTrue(close, close.contains("Closed with no profit change"));
		assertTrue("no profit change: " + close, close.contains(UiFormat.gp(1_400_000_000L)));
		w.applyNow();
		assertEquals(OldStock.Answer.CLOSE, m.appliedOldStock);
	}

	@Test
	public void startFreshOffersTheCarryInToo()
	{
		Model m = new Model();
		m.statuses.put(FILE, wizard(1_000_000_000L, 1_400_000_000L));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		w.choose(MigrationMode.FRESH);
		assertTrue(all(w.texts()).contains("1 of 3"));
		w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
		assertTrue(all(w.texts()).contains("Profit starts at 0 today"));
	}

	@Test
	public void failureShowsRetryAndCopyDetails()
	{
		Model m = new Model();
		m.statuses.put(FILE, MigrationStatus.queued("987", "Big", FILE).failed("Unexpected end of file", "trace"));
		MigrationWizard w = new MigrationWizard(m, id -> null);
		w.open(FILE);
		String t = all(w.texts());
		assertTrue(t, t.contains("Couldn't finish"));
		assertTrue(t, t.contains("Nothing is lost: your 1.x file is kept"));
		assertTrue(t, t.contains("Retry") && t.contains("Copy details"));
	}
}
