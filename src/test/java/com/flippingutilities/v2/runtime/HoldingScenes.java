package com.flippingutilities.v2.runtime;

import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.v2.model.Pool;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static com.flippingutilities.v2.runtime.ItemScenes.DAY;
import static com.flippingutilities.v2.runtime.ItemScenes.HOUR;
import static com.flippingutilities.v2.runtime.ItemScenes.MIN;
import static com.flippingutilities.v2.runtime.ItemScenes.NOVITAS;
import static com.flippingutilities.v2.runtime.ItemScenes.PAK_HEM;

/** Stock for the renders and tests of Holdings and the search, in a real ledger ({@link ItemScenes}). */
public final class HoldingScenes
{
	public static final int RAPIER = 22324, AGS = 11802, WHIP = 4151, NATURE = 561, CLAWS = 13652, BOW = 20997, PAGE = 20718,
		RELIC = 28777, SCALES = 12934, BOND = 13190, BCP = 11832, TASSETS = 11834, BLOWPIPE = 12924, BREW = 6685, VISAGE = 11286;

	private HoldingScenes()
	{
	}

	/** Somebody with a full bank tab: all three groups, one of each oddity, and a second account. */
	public static ItemScenes usual() throws Exception
	{
		ItemScenes s = ItemScenes.bare();
		s.item(RAPIER, "Ghrazi rapier", 8, 4, HOUR, 27_300_000, 27_860_000, 3 * MIN);
		s.item(AGS, "Armadyl godsword", 8, 2, HOUR, 14_580_000, 15_210_000, 2 * MIN);
		s.item(WHIP, "Abyssal whip", 70, 0, 0, 1_700_000, 1_752_000, MIN);
		s.item(NATURE, "Nature rune", 18_000, 9_600, HOUR, 112, 121, MIN);
		s.item(CLAWS, "Dragon claws", 8, 0, 0, 63_100_000, 64_400_000, 5 * MIN);
		s.item(BOW, "Twisted bow", 8, 0, 0, 1_470_000_000L, 1_502_000_000L, 4 * MIN);
		s.item(PAGE, "Burnt page", 30_000, 0, 0, 0, 0, 0);
		s.item(RELIC, "Trailblazer reloaded relic hunter (t1) armour set", 5, 0, 0, 9_100_000, 9_640_000, 3 * HOUR);
		s.item(SCALES, "Zulrah's scales", 30_000, 0, 0, 158, 163, MIN);
		s.item(BOND, "Old school bond", 100, 0, 0, 9_300_000, 9_410_000, MIN);
		s.item(BCP, "Bandos chestplate", 8, 0, 0, 18_900_000, 19_420_000, 6 * MIN);
		s.item(TASSETS, "Bandos tassets", 8, 0, 0, 21_000_000, 21_300_000, 6 * MIN);
		s.item(BLOWPIPE, "Toxic blowpipe (empty)", 8, 0, 0, 1_020_000, 1_061_000, 8 * MIN);
		s.item(BREW, "Saradomin brew(4)", 2_000, 0, 0, 11_020, 11_390, 2 * MIN);
		s.item(VISAGE, "Draconic visage", 8, 0, 0, 2_610_000, 2_770_000, 12 * MIN);

		s.trade(NOVITAS, RAPIER, true, 2, 2, 26_050_000, 2 * DAY + 3 * HOUR);
		s.trade(NOVITAS, RAPIER, true, 2, 2, 26_190_000, DAY + 2 * HOUR);
		s.trade(NOVITAS, AGS, true, 3, 3, 14_650_000, HOUR + 46 * MIN);
		s.trade(NOVITAS, AGS, false, 1, 1, 15_160_000, 47 * MIN);
		s.trade(NOVITAS, WHIP, true, 10, 10, 1_800_000, 2 * DAY + 5 * HOUR);
		s.trade(NOVITAS, WHIP, false, 10, 4, 1_741_000, 5 * HOUR);
		s.trade(NOVITAS, NATURE, true, 9_600, 9_600, 114, 32 * MIN);
		s.trade(NOVITAS, CLAWS, true, 1, 1, 62_800_000, 9 * HOUR);
		s.trade(NOVITAS, PAGE, true, 500, 500, 4_200, 9 * DAY);
		s.trade(NOVITAS, RELIC, true, 1, 1, 9_020_000, 12 * DAY);
		s.trade(NOVITAS, BLOWPIPE, true, 3, 3, 1_190_000, 41 * DAY);
		s.unknown(NOVITAS, VISAGE, 2, 50 * DAY);
		for (int i = 0; i < 9; i++)
		{
			s.trade(NOVITAS, BREW, true, 200, 200, 10_800 + i * 37, (i + 2) * DAY);
		}
		s.pool(NOVITAS, SCALES, s.trade(NOVITAS, SCALES, true, 400_000, 400_000, 148, 61 * DAY), 400_000, Pool.MERCH);
		s.pool(NOVITAS, BOND, s.trade(NOVITAS, BOND, true, 5, 5, 8_900_000, 94 * DAY), 5, Pool.MERCH);
		s.pool(NOVITAS, BCP, s.trade(NOVITAS, BCP, true, 3, 3, 17_600_000, 20 * DAY), 3, Pool.MERCH);
		s.pool(NOVITAS, BOW, s.trade(NOVITAS, BOW, true, 1, 1, 1_402_000_000, 210 * DAY), 1, Pool.PERSONAL);
		s.pool(NOVITAS, TASSETS, s.trade(NOVITAS, TASSETS, true, 1, 1, 24_100_000, 180 * DAY), 1, Pool.PERSONAL);

		s.trade(PAK_HEM, WHIP, true, 2, 2, 1_760_000, 2 * DAY);
		s.trade(PAK_HEM, RAPIER, true, 1, 1, 27_000_000, 5 * HOUR);
		s.pool(PAK_HEM, SCALES, s.trade(PAK_HEM, SCALES, true, 60_000, 60_000, 151, 12 * DAY), 60_000, Pool.MERCH);
		return s;
	}

	/** Hundreds of items, billions in all. */
	public static ItemScenes busy(int items) throws Exception
	{
		ItemScenes s = ItemScenes.bare();
		List<ItemRef> catalog = catalog();
		for (int i = 0; i < items; i++)
		{
			ItemRef r = catalog.get(i * catalog.size() / items);
			long price = 90 + (long) Math.pow(10, 2 + i * 37 % 61 / 10.0) * (1 + i % 7);
			s.item(r.getId(), r.getName(), 100, 0, 0, price - price / 40, price, (i * 13 % 50) * MIN);
			long qty = Math.max(1, 40_000_000 / price);
			String id = s.trade(NOVITAS, r.getId(), true, qty, qty, price - price / 25 + (i * 53 % 9) * price / 90, (i * 7 % 60) * DAY + HOUR);
			if (i % 6 == 0)
			{
				s.pool(NOVITAS, r.getId(), id, qty, i % 12 == 0 ? Pool.MERCH : Pool.PERSONAL);
			}
		}
		return s;
	}

	/** A slice of the real items, as the tests of the search use it. */
	public static List<ItemRef> catalog()
	{
		List<ItemRef> out = new ArrayList<>();
		try (Reader in = new InputStreamReader(HoldingScenes.class.getResourceAsStream("/itemview/search-catalog.json"), StandardCharsets.UTF_8))
		{
			for (JsonElement e : new Gson().fromJson(in, JsonArray.class))
			{
				out.add(new ItemRef(e.getAsJsonArray().get(0).getAsInt(), e.getAsJsonArray().get(1).getAsString(), null, 0));
			}
		}
		catch (java.io.IOException e)
		{
			throw new AssertionError(e);
		}
		return out;
	}
}
