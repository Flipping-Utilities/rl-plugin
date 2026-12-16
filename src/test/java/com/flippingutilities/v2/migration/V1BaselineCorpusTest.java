package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * The "v1" number of migration previews equals what the released 1.x header showed for "All" on the real files.
 * Expected values were produced by running the released plugin's own code (7cf3c31, the Plugin Hub pin) on the same
 * files: docs/v2/w3-migration.md §1.
 */
public class V1BaselineCorpusTest
{
	static final Map<String, long[]> RELEASED = new HashMap<>();

	static
	{
		// all time, items, recipe flips
		RELEASED.put("Novitas", new long[]{25_542_626_410L, 20_534_306_316L, 5_008_320_094L});
		RELEASED.put("TakinaInoue", new long[]{1_621_772_465L, 200_859_748L, 1_420_912_717L});
		RELEASED.put("Pak hem", new long[]{0, 0, 0});
		RELEASED.put("A big flip", new long[]{594_710_597L, 515_023_089L, 79_687_508L});
	}

	@Test
	public void headerOfTheReleasedPlugin() throws Exception
	{
		MigrationCorpus.assumePresent();
		for (String name : MigrationCorpus.ACCOUNTS)
		{
			Path root = MigrationCorpus.rootWith(name);
			AccountData data = V1Baseline.load(MigrationCorpus.fp(root.resolve(name + ".json")), RuneLiteAPI.GSON);
			V1Baseline.Result r = V1Baseline.compute(data);
			long[] want = RELEASED.get(name);
			assertEquals(name + " all time", want[0], r.getAllTime());
			assertEquals(name + " items", want[1], r.getItemsProfit());
			assertEquals(name + " recipes", want[2], r.getRecipeProfit());
			long slices = r.getSlices().stream().mapToLong(V1Baseline.Slice::profit).sum();
			assertEquals(name + " slices add up to the item part", r.getItemsProfit(), slices);
			System.out.printf("v1 baseline %-12s orders %,d all time %,d (%d slices, %d recipe flips)%n", name,
				r.getOrders(), r.getAllTime(), r.getSlices().size(), r.getRecipes().size());
		}
	}
}
