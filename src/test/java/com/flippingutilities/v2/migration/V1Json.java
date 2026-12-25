package com.flippingutilities.v2.migration;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.LinkedHashMap;
import java.util.Map;

/** Builds small 1.x account files (trades and recipe flips) for migration tests. */
public final class V1Json
{
	public static final long DAY = 86_400_000L;
	/** 2020-09-13: before the GE tax, so v1's and 2.0's tax rules agree and profits compare exactly. */
	public static final long T0 = 1_600_000_000_000L;

	private final Map<Integer, JsonArray> offers = new LinkedHashMap<>();
	private final JsonArray groups = new JsonArray();
	private int slot;

	/** A completed buy or sell of {@code qty} at {@code price} each, placed an hour before {@code at}. */
	public V1Json offer(String uuid, int item, boolean buy, int qty, long price, long at)
	{
		return offer(uuid, item, buy, qty, price, at, slot++ % 8, 1);
	}

	/** A GE-history import (slot -1, tick -1) of a completed order. */
	V1Json geImport(String uuid, int item, boolean buy, int qty, long price, long at)
	{
		return offer(uuid, item, buy, qty, price, at, -1, -1);
	}

	private V1Json offer(String uuid, int item, boolean buy, int qty, long price, long at, int s, int tick)
	{
		JsonObject o = new JsonObject();
		o.addProperty("uuid", uuid);
		o.addProperty("b", buy);
		o.addProperty("id", item);
		o.addProperty("cQIT", qty);
		o.addProperty("p", price);
		o.addProperty("t", at);
		o.addProperty("s", s);
		o.addProperty("st", buy ? "BOUGHT" : "SOLD");
		o.addProperty("tAA", tick);
		o.addProperty("tSFO", 10);
		o.addProperty("tQIT", qty);
		o.addProperty("tradeStartedAt", at - 3_600_000L);
		offers.computeIfAbsent(item, k -> new JsonArray()).add(o);
		return this;
	}

	/** One recipe flip: {@code inputs} and {@code outputs} as item → (offer uuid → units consumed). */
	public V1Json recipeFlip(String key, long at, long coinCost, Map<Integer, Map<String, Integer>> inputs,
		Map<Integer, Map<String, Integer>> outputs)
	{
		JsonObject f = new JsonObject();
		f.addProperty("timeOfCreation", at);
		f.add("inputs", side(inputs));
		f.add("outputs", side(outputs));
		f.addProperty("coinCost", coinCost);
		JsonObject g = null;
		for (int i = 0; i < groups.size(); i++)
		{
			if (key.equals(groups.get(i).getAsJsonObject().get("recipeKey").getAsString()))
			{
				g = groups.get(i).getAsJsonObject();
			}
		}
		if (g == null)
		{
			g = new JsonObject();
			g.addProperty("recipeKey", key);
			g.add("recipeFlips", new JsonArray());
			groups.add(g);
		}
		g.getAsJsonArray("recipeFlips").add(f);
		return this;
	}

	private static JsonObject side(Map<Integer, Map<String, Integer>> side)
	{
		JsonObject s = new JsonObject();
		for (Map.Entry<Integer, Map<String, Integer>> e : side.entrySet())
		{
			JsonObject byOffer = new JsonObject();
			for (Map.Entry<String, Integer> po : e.getValue().entrySet())
			{
				JsonObject p = new JsonObject();
				p.addProperty("offerUuid", po.getKey());
				p.addProperty("amountConsumed", po.getValue());
				byOffer.add(po.getKey(), p);
			}
			s.add(Integer.toString(e.getKey()), byOffer);
		}
		return s;
	}

	public String json()
	{
		JsonObject file = new JsonObject();
		JsonArray trades = new JsonArray();
		for (Map.Entry<Integer, JsonArray> e : offers.entrySet())
		{
			JsonObject item = new JsonObject();
			item.addProperty("id", e.getKey());
			item.addProperty("name", "Item " + e.getKey());
			item.addProperty("tGL", 100);
			JsonObject h = new JsonObject();
			h.add("sO", e.getValue());
			item.add("h", h);
			trades.add(item);
		}
		file.add("trades", trades);
		file.add("recipeFlipGroups", groups);
		return file.toString();
	}

	public static Map<Integer, Map<String, Integer>> parts(Object... itemUuidUnits)
	{
		Map<Integer, Map<String, Integer>> out = new LinkedHashMap<>();
		for (int i = 0; i < itemUuidUnits.length; i += 3)
		{
			out.computeIfAbsent((Integer) itemUuidUnits[i], k -> new LinkedHashMap<>())
				.put((String) itemUuidUnits[i + 1], (Integer) itemUuidUnits[i + 2]);
		}
		return out;
	}
}
