package com.flippingutilities.v2.fixtures;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.fixtures.V1FuzzGenerator.Quirk;
import com.google.gson.Gson;
import java.util.HashSet;
import java.util.Set;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class V1FuzzGeneratorTest
{
	private static final Gson GSON = RuneLiteAPI.GSON;

	@Test
	public void deterministicPerSeed()
	{
		assertEquals(V1FuzzGenerator.generate(7, 200).json, V1FuzzGenerator.generate(7, 200).json);
		assertTrue(!V1FuzzGenerator.generate(7, 200).json.equals(V1FuzzGenerator.generate(8, 200).json));
	}

	/** Over a handful of seeds every quirk shows up, so converter tests built on it cover them all. */
	@Test
	public void everyQuirkIsInjected()
	{
		Set<Quirk> seen = new HashSet<>();
		for (long seed = 0; seed < 5; seed++)
		{
			seen.addAll(V1FuzzGenerator.generate(seed, 400).injected.keySet());
		}
		assertEquals(new HashSet<>(java.util.Arrays.asList(Quirk.values())), seen);
	}

	/** The files are odd, not broken: the 1.x loader (the client's Gson) reads every one of them. */
	@Test
	public void filesLoadWithThe1xModel()
	{
		for (long seed = 0; seed < 20; seed++)
		{
			V1FuzzGenerator.Result r = V1FuzzGenerator.generate(seed, 120);
			AccountData data = GSON.fromJson(r.json, AccountData.class);
			int offers = 0;
			for (FlippingItem item : data.getTrades())
			{
				item.hydrate(item.getTotalGELimit());
				offers += item.getHistory().getCompressedOfferEvents().size();
			}
			assertEquals("seed " + seed, r.offers, offers);
			assertTrue(data.getTrades().size() > 0);
		}
	}
}
