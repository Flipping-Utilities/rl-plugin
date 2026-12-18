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
}
