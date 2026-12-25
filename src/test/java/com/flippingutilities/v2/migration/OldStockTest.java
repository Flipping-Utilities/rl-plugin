package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;
import static com.flippingutilities.v2.migration.V1Json.DAY;
import static com.flippingutilities.v2.migration.V1Json.T0;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Answers at upgrade time (W4): the wizard's one answer for items bought over a year ago never sold is written during
 * the upgrade's first derivation, exactly as the Unresolved sidebar's answer for each of them, and the account the
 * runtime then opens has no repair and no long-held row left for them.
 */
public class OldStockTest
{
	static final String HASH = "4343";
	static final long NOW = T0 + 800 * DAY;
	static final int OLD = 14;

	/** 14 items bought ~2 years before the upgrade and never sold, one bought 2 months before, one flipped. */
	static Path root() throws IOException
	{
		return root(OLD);
	}

	static Path root(int old) throws IOException
	{
		V1Json f = new V1Json();
		for (int i = 0; i < old; i++)
		{
			f.offer("o" + i, 1000 + i, true, 3, 10_000 + i, T0 + i * DAY);
		}
		f.offer("r0", 2000, true, 5, 7_000, NOW - 60 * DAY);
		f.offer("fb", 4151, true, 2, 1_000_000, T0 + 100 * DAY).offer("fs", 4151, false, 2, 1_100_000, T0 + 101 * DAY);
		Path root = Files.createTempDirectory("old-stock-");
		Files.write(root.resolve("Acc.json"), f.json().getBytes(StandardCharsets.UTF_8));
		return root;
	}

	static ProfileStore profile(Path root) throws IOException
	{
		return new ProfileStore(MigrationCorpus.fp(root), StoreOptions.builder().fsync(false).clock(() -> NOW).build());
	}

	static long oldCost()
	{
		long c = 0;
		for (int i = 0; i < OLD; i++)
		{
			c += 3L * (10_000 + i);
		}
		return c;
	}

	/** Upgrades with an answer; returns the recalculated all-time profit and checks what the engine opens. */
	static final long[] recent = new long[1];

	static long upgrade(OldStock.Answer a, int[] answered, int[] heldOld, int[] dismissals) throws IOException
	{
		return upgrade(root(), a, answered, heldOld, dismissals);
	}

	static long upgrade(Path root, OldStock.Answer a, int[] answered, int[] heldOld, int[] dismissals) throws IOException
	{
		try (ProfileStore p = profile(root))
		{
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), NOW,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false, null, true, a);
			answered[0] = p.account(HASH).state().section("migration").has(Migrator.OLD_STOCK_ITEMS)
				? p.account(HASH).state().section("migration").get(Migrator.OLD_STOCK_ITEMS).getAsInt() : -1;
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true)
				.clock(() -> NOW).build());
			e.open().join();
			try
			{
				assertEquals("the upgrade's derivation is adopted as is", 0, e.stats.repairs);
				Map<Integer, LedgerPosition> pos = e.snapshot().getPositions().get(HASH);
				heldOld[0] = 0;
				for (int i = 0; i < OLD; i++)
				{
					LedgerPosition lp = pos == null ? null : pos.get(1000 + i);
					heldOld[0] += lp == null ? 0 : (int) lp.getOpenLots().stream().mapToLong(u -> u.qty()).sum();
				}
				assertNotNull("the recent buy isn't part of the group", pos.get(2000));
				dismissals[0] = 0;
				p.account(HASH).loadAll(s -> dismissals[0] += s.getRecord() instanceof DecisionRecord
					&& ((DecisionRecord) s.getRecord()).getType() == DecisionType.DISMISS
					&& ((DecisionRecord) s.getRecord()).getOrigin() == Origin.MIGRATION ? 1 : 0);
				recent[0] = e.totals(NOW - 90 * DAY, NOW + 1, Collections.singleton(HASH)).join().getTotal().getProfit();
				return e.totals(0, Long.MAX_VALUE, Collections.singleton(HASH)).join().getTotal().getProfit();
			}
			finally
			{
				e.close();
			}
		}
	}

	/** 1.x counted a purchase twice (tracked, and imported from the GE history) and sold both at once: nothing of the good one is still there. */
	@Test
	public void aSaleOfAPurchaseThat1xHadTwice() throws Exception
	{
		Path root = Files.createTempDirectory("old-stock-");
		Files.write(root.resolve("Acc.json"), new V1Json().offer("good", 4151, true, 5, 1_000, T0).geImport("again", 4151, true, 5, 1_000, T0 + 60_000)
			.offer("broken", 4151, true, 5, 900, 0).offer("sold", 4151, false, 10, 1_500, T0 + DAY).json().getBytes(StandardCharsets.UTF_8));
		try (ProfileStore p = profile(root))
		{
			Migrator.Baseline base = Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON);
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.HYBRID, Collections.emptyMap(), NOW, RuneLiteAPI.GSON, base, false);
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true).clock(() -> NOW).build());
			e.open().join();
			try
			{
				LedgerPosition held = e.snapshot().getPositions().getOrDefault(HASH, Collections.emptyMap()).get(4151);
				assertEquals(0, held == null ? 0 : held.getOpenLots().stream().mapToLong(u -> u.qty()).sum());
				assertEquals(base.getResult().getAllTime(), e.totals(0, Long.MAX_VALUE, Collections.singleton(HASH)).join().getTotal().getProfit());
				assertEquals(5_000, base.getResult().getAllTime());
			}
			finally
			{
				e.close();
			}
		}
	}

	@Test
	public void usedUpKeepAndLaterAtUpgrade() throws Exception
	{
		int[] answered = new int[1];
		int[] held = new int[1];
		int[] dismissed = new int[1];
		long later = upgrade(OldStock.Answer.LATER, answered, held, dismissed);
		assertEquals("decide later writes nothing", -1, answered[0]);
		assertEquals(3 * OLD, held[0]);
		assertEquals(0, dismissed[0]);

		long laterRecent = recent[0];
		long used = upgrade(OldStock.Answer.USED, answered, held, dismissed);
		assertEquals("used up is dated when bought: the last 90 days don't move", laterRecent, recent[0]);
		assertEquals(OLD, answered[0]);
		assertEquals("used up closes every old lot", 0, held[0]);
		assertEquals("a loss of what they cost", later - oldCost(), used);

		long keep = upgrade(OldStock.Answer.KEEP, answered, held, dismissed);
		assertEquals(OLD, answered[0]);
		assertEquals("kept as stock: still held", 3 * OLD, held[0]);
		assertEquals("one dismissal per item, under the long-held row's key", OLD, dismissed[0]);
		assertEquals(later, keep);
	}

	/**
	 * The answer is made on each component as the derivation replays it, before the group's size is known: a group under
	 * {@link OldStock#MIN_ITEMS} items is taken back (nothing journaled, the components derived again without it).
	 */
	@Test
	public void aSmallGroupIsTakenBack() throws Exception
	{
		int[] answered = new int[1];
		int[] held = new int[1];
		int[] dismissed = new int[1];
		int old = OldStock.MIN_ITEMS - 1;
		for (OldStock.Answer a : new OldStock.Answer[]{OldStock.Answer.USED, OldStock.Answer.KEEP})
		{
			long later = upgrade(root(old), OldStock.Answer.LATER, answered, held, dismissed);
			long laterHeld = held[0];
			long profit = upgrade(root(old), a, answered, held, dismissed);
			assertEquals(a + ": nothing answered", 0, answered[0]);
			assertEquals(a + ": every old lot still held", laterHeld, held[0]);
			assertEquals(a + ": no dismissal journaled", 0, dismissed[0]);
			assertEquals(a + ": profit as decided later", later, profit);
		}
	}

	@Test
	public void theWizardRowCountsTheGroupAndSkipsSmallOnes() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), NOW,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false);
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true)
				.clock(() -> NOW).build());
			e.open().join();
			try
			{
				OldStock.Summary s = OldStock.summary(e.snapshot(), HASH, NOW);
				assertNotNull(s);
				assertEquals(OLD, s.getItems());
				assertEquals(3L * OLD, s.getQty());
				assertEquals(oldCost(), s.getCost());
				assertTrue(OLD >= OldStock.MIN_ITEMS);
				assertNull("a year earlier none is over a year old", OldStock.summary(e.snapshot(), HASH, NOW - 500 * DAY));
			}
			finally
			{
				e.close();
			}
		}
	}

	/** "Sold or used elsewhere": every old lot closed, no profit change. */
	@Test
	public void soldOrUsedElsewhereClosesWithNoProfitChange() throws Exception
	{
		int[] answered = new int[1];
		int[] held = new int[1];
		int[] dismissed = new int[1];
		long later = upgrade(OldStock.Answer.LATER, answered, held, dismissed);
		long laterRecent = recent[0];
		long close = upgrade(OldStock.Answer.CLOSE, answered, held, dismissed);
		assertEquals(OLD, answered[0]);
		assertEquals("every old lot closed", 0, held[0]);
		assertEquals("no profit change", later, close);
		assertEquals(laterRecent, recent[0]);
	}

	@Test
	public void aLossLargerThanAllTimeIsOutOfScale()
	{
		assertTrue(OldStock.lossOutOfScale(2_780_000_000_000L, 29_300_000_000L));
		assertTrue("more than an account that lost ever made", OldStock.lossOutOfScale(50_000_000L, -5_000_000L));
		assertTrue(!OldStock.lossOutOfScale(1_000_000_000L, 29_300_000_000L));
		assertTrue("small losses stay possible", !OldStock.lossOutOfScale(OldStock.LOSS_FLOOR, 0));
		OldStock.Summary s = new OldStock.Summary(12, 100, 3_000_000_000L);
		assertTrue(s.usedUpOutOfScale(1_000_000_000L));
		assertTrue(!s.usedUpOutOfScale(4_000_000_000L));
	}

	static final int SIGIL = 12827, BLESSED = 12831, ARCANE = 12825;

	/**
	 * Recipe parts of a product sold without a buy stay out of the group: an Arcane sigil bought two years ago, an Arcane
	 * spirit shield sold later with no buy. The wizard leaves the sigil to Unresolved (its recipe guess links it), and
	 * the answer at upgrade doesn't touch it.
	 */
	@Test
	public void recipePartsOfProductsSoldWithoutABuyStayOut() throws Exception
	{
		V1Json f = new V1Json();
		for (int i = 0; i < OLD; i++)
		{
			f.offer("o" + i, 1000 + i, true, 3, 10_000 + i, T0 + i * DAY);
		}
		f.offer("sig", SIGIL, true, 2, 30_000_000, T0 + 20 * DAY);
		f.offer("bss", BLESSED, true, 1, 1_000_000, T0 + 20 * DAY);
		f.offer("arc", ARCANE, false, 1, 40_000_000, T0 + 200 * DAY);
		Path root = Files.createTempDirectory("old-stock-parts-");
		Files.write(root.resolve("Acc.json"), f.json().getBytes(StandardCharsets.UTF_8));
		com.flippingutilities.v2.recipes.RecipeCatalog catalog = com.flippingutilities.v2.recipes.RecipeCatalogService.loadBundled(RuneLiteAPI.GSON);
		OldStock.Summary s;
		Path dry = Files.createTempDirectory("old-stock-parts-dry-");
		Files.copy(root.resolve("Acc.json"), dry.resolve("Acc.json"));
		try (ProfileStore p = profile(dry))
		{
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), NOW,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false);
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true).clock(() -> NOW).build());
			e.open().join();
			try
			{
				Map<Integer, Long> missing = new java.util.HashMap<>();
				e.totals(0, Long.MAX_VALUE, null).join().getByItem().forEach((item, r) -> {
					if (r.getMissingQty() > 0)
					{
						missing.put(item, r.getMissingQty());
					}
				});
				assertEquals(Long.valueOf(1), missing.get(ARCANE));
				Map<Integer, Long> reserved = OldStock.reserved(missing, catalog);
				assertEquals("one sigil per shield", Long.valueOf(1), reserved.get(SIGIL));
				assertEquals(Long.valueOf(1), reserved.get(BLESSED));
				s = OldStock.summary(e.snapshot(), HASH, NOW, reserved);
				assertNotNull(s);
				assertEquals("the old items and the sigil left after the one kept for the shield", OLD + 1, s.getItems());
				assertEquals(2, s.getPartsItems());
				assertEquals(2, s.getPartsQty());
				assertEquals(30_000_000L + 1_000_000L, s.getPartsCost());
			}
			finally
			{
				e.close();
			}
		}
		try (ProfileStore p = profile(root))
		{
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), NOW,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false, null, true,
				OldStock.Plan.of(OldStock.Answer.CLOSE, s));
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true).clock(() -> NOW).build());
			e.open().join();
			try
			{
				Map<Integer, LedgerPosition> pos = e.snapshot().getPositions().get(HASH);
				assertEquals("the sigil kept for the shield is still held", 1L, pos.get(SIGIL).getHeldQty());
				assertEquals("the blessed shield kept for it too", 1L, pos.get(BLESSED).getHeldQty());
				assertNull("the old items are closed", pos.get(1000));
			}
			finally
			{
				e.close();
			}
		}
	}
}
