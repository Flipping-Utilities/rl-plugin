package com.flippingutilities.v2.migration;

import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlip;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.storage.JournalLines;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;
import lombok.Value;
import lombok.With;

/**
 * A recipe flip the upgrade read from the 1.x file, as the account's journal has it: a rebuild makes it again when 1.x has lost it since, as
 * 1.x forgets a recipe flip along with its trades.
 */
@Value
public class KeptRecipe
{
	/** When 1.x made it. Of "The 2.0 way" that isn't known any more: when its product was sold. */
	long time;
	long coins;
	/** Item -> order -> units. */
	Map<Integer, Map<String, Long>> sold;
	Map<Integer, Map<String, Long>> bought;
	/** The id of its result in "As 1.x showed it". */
	String result;
	/** What "The 2.0 way" made of it, as its journal had it; null: it wasn't counted that way. */
	StoredRecord choice;
	/** The flip the choice stands for, alone or with others (one per sale), or null: that isn't known. */
	@With
	KeptRecipe of;

	/** @param result null: it gets one made of what the flip is, the same after each rebuild */
	public KeptRecipe(String account, long time, long coins, Map<Integer, Map<String, Long>> sold, Map<Integer, Map<String, Long>> bought,
		String result, StoredRecord choice)
	{
		this(time, coins, sold, bought, result != null ? result : "lr-" + UUID.nameUUIDFromBytes((account + "|" + name(time, coins, sold, bought))
			.getBytes(StandardCharsets.UTF_8)), choice, null);
	}

	private KeptRecipe(long time, long coins, Map<Integer, Map<String, Long>> sold, Map<Integer, Map<String, Long>> bought, String result,
		StoredRecord choice, KeptRecipe of)
	{
		this.time = time;
		this.coins = coins;
		this.sold = sold;
		this.bought = bought;
		this.result = result;
		this.choice = choice;
		this.of = of;
	}

	/** Those of an account's journal that a rebuild asks the file for. */
	@Value
	public static class All
	{
		public static final All NONE = new All(Collections.emptyList(), Collections.emptyMap(), Collections.emptyMap(), false);

		/** In the order they were made. */
		List<KeptRecipe> recipes;
		/** Trades 1.x added twice from the GE history -> the one 2.0 counts, which a journal names instead. */
		Map<String, String> repeats;
		/** The units their orders filled. */
		Map<String, Long> filled;
		/** An earlier rebuild noted that the file had lost them: those the file has aren't among them. */
		boolean lost;
	}

	/** What tells it from the others, wherever it is among them. */
	String name()
	{
		return name(time, coins, sold, bought);
	}

	private static String name(long time, long coins, Map<Integer, Map<String, Long>> sold, Map<Integer, Map<String, Long>> bought)
	{
		return "kept|" + time + "|" + coins + "|" + sold + "|" + bought;
	}

	/** When 1.x made it, or its product was sold. */
	long madeAt()
	{
		return of != null ? of.time : time;
	}

	/** Of a product sold since the upgrade: a choice in every mode. */
	public boolean isSince(long cutover)
	{
		return choice != null && time >= cutover;
	}

	/** All units of its orders, by id. */
	public Map<String, Long> units()
	{
		Map<String, Long> out = new LinkedHashMap<>();
		Stream.of(sold, bought).flatMap(m -> m.values().stream()).forEach(m -> m.forEach((id, n) -> out.merge(id, n, Long::sum)));
		return out;
	}

	/** As 1.x had it. */
	RecipeFlip flip()
	{
		return new Flip(this);
	}

	/** Tells a recipe flip of the file from one that isn't in it. */
	static final class Flip extends RecipeFlip
	{
		final KeptRecipe of;

		private Flip(KeptRecipe of)
		{
			super(Instant.ofEpochMilli(of.time), partial(of.sold), partial(of.bought), of.coins);
			this.of = of;
		}

		private static Map<Integer, Map<String, PartialOffer>> partial(Map<Integer, Map<String, Long>> side)
		{
			Map<Integer, Map<String, PartialOffer>> out = new LinkedHashMap<>();
			side.forEach((item, orders) -> orders.forEach((id, n) ->
				out.computeIfAbsent(item, k -> new LinkedHashMap<>()).put(id, new PartialOffer(id, (int) Math.min(n, Integer.MAX_VALUE)))));
			return out;
		}

		@Override
		public boolean equals(Object o)
		{
			return this == o;
		}

		@Override
		public int hashCode()
		{
			return System.identityHashCode(this);
		}
	}

	public JsonObject toJson()
	{
		JsonObject o = new JsonObject();
		o.addProperty("t", time);
		o.addProperty("c", coins);
		o.add("s", toJson(sold));
		o.add("b", toJson(bought));
		o.addProperty("r", result);
		if (choice != null)
		{
			o.addProperty("d", JournalLines.encode(choice.getRecord(), choice.getArrivedAt(), choice.getItems()));
		}
		if (of != null)
		{
			o.add("of", of.toJson());
		}
		return o;
	}

	public static KeptRecipe fromJson(JsonObject o)
	{
		JournalLines.Decoded d = o.has("d") ? JournalLines.decode(o.get("d").getAsString(), 0) : null;
		return new KeptRecipe(null, o.get("t").getAsLong(), o.get("c").getAsLong(), sideOf(o.getAsJsonArray("s")), sideOf(o.getAsJsonArray("b")),
			o.get("r").getAsString(), d == null ? null : StoredRecord.of(d.arrivedAt, d.items, d.record))
			.withOf(o.has("of") ? fromJson(o.getAsJsonObject("of")) : null);
	}

	private static JsonArray toJson(Map<Integer, Map<String, Long>> side)
	{
		JsonArray out = new JsonArray();
		side.forEach((item, orders) -> orders.forEach((id, n) ->
		{
			JsonArray row = new JsonArray();
			row.add(item);
			row.add(id);
			row.add(n);
			out.add(row);
		}));
		return out;
	}

	private static Map<Integer, Map<String, Long>> sideOf(JsonArray rows)
	{
		Map<Integer, Map<String, Long>> out = new LinkedHashMap<>();
		for (JsonElement e : rows)
		{
			JsonArray row = e.getAsJsonArray();
			out.computeIfAbsent(row.get(0).getAsInt(), k -> new LinkedHashMap<>()).merge(row.get(1).getAsString(), row.get(2).getAsLong(), Long::sum);
		}
		return out;
	}
}
