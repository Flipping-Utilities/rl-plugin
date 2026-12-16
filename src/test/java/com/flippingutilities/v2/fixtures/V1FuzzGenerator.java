package com.flippingutilities.v2.fixtures;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;

/**
 * Generates odd but realistic 1.x account files (the {@code <rsn>.json} files in {@code .runelite/flipping}) for the
 * W1 converter and W3 migration tests (W10). Deterministic per seed. Each file mixes the quirks real files have, and
 * {@link Result#injected} says how many of each went in, so a test can assert the converter found them:
 *
 * <ul>
 *     <li>{@link Quirk#MILLIS_TIME} / {@link Quirk#SECONDS_NANOS_TIME}: both {@code Instant} encodings (RuneLite's
 *     Gson writes epoch millis; older files have the reflective {@code {"seconds","nanos"}} objects). The
 *     {@code {"epochSecond","nano"}} form W1's reader also accepts is left out: the 1.x loader can't read it, so no
 *     file 1.x could open has it;</li>
 *     <li>{@link Quirk#MISSING_UUID}: offers saved before ids existed;</li>
 *     <li>{@link Quirk#DUPLICATE_UUID}: the same offer stored twice (same uuid, same content);</li>
 *     <li>{@link Quirk#DOUBLE_IMPORT}: a GE-history import of a trade already tracked (same item, side, qty and
 *     price, new uuid, slot -1, {@code tSFO} 10);</li>
 *     <li>{@link Quirk#DUPLICATE_SNAPSHOT}: two states of one trade (a partial BUYING then the BOUGHT) under one uuid;</li>
 *     <li>{@link Quirk#STUCK_ORDER}: a BUYING/SELLING offer months old that never completed or cancelled;</li>
 *     <li>{@link Quirk#OLD_FIELD_NAMES}: keys from 2020 builds ({@code qSLQ}, {@code vSQ}, {@code vFO} on offers;
 *     {@code mCBP}, {@code mCSP}, {@code mCBT}, {@code mCST}, {@code lBT}, {@code lST}, {@code lAT}, {@code sESI},
 *     {@code sEH} on items; {@code sH} slot history on the history manager);</li>
 *     <li>{@link Quirk#MISSING_TRADE_START}: completed buys without {@code tradeStartedAt};</li>
 *     <li>{@link Quirk#MISSING_FLIPPED_BY}: items without {@code fB};</li>
 *     <li>{@link Quirk#BEFORE_LOGIN}: offers that filled while logged out ({@code beforeLogin});</li>
 *     <li>{@link Quirk#FLOORED_PRICE}: multi-unit offers whose stored price is floored (no exact {@code pE}).</li>
 * </ul>
 *
 * No real names: items are a fixed list of ids, the account name is "fuzz-NNN".
 */
public final class V1FuzzGenerator
{
	public enum Quirk
	{
		MILLIS_TIME, SECONDS_NANOS_TIME, MISSING_UUID, DUPLICATE_UUID, DOUBLE_IMPORT,
		DUPLICATE_SNAPSHOT, STUCK_ORDER, OLD_FIELD_NAMES, MISSING_TRADE_START, MISSING_FLIPPED_BY, BEFORE_LOGIN,
		FLOORED_PRICE
	}

	public static final class Result
	{
		/** The account file content. */
		public final String json;
		public final String accountName;
		/** Offers written (including duplicates). */
		public final int offers;
		public final Map<Quirk, Integer> injected;

		Result(String json, String accountName, int offers, Map<Quirk, Integer> injected)
		{
			this.json = json;
			this.accountName = accountName;
			this.offers = offers;
			this.injected = injected;
		}

		public int count(Quirk q)
		{
			return injected.getOrDefault(q, 0);
		}
	}

	private static final int[][] ITEMS = {
		// id, GE limit, typical price
		{4151, 70, 1_500_000}, {11802, 8, 14_800_000}, {561, 18_000, 120}, {12934, 100, 140},
		{2434, 2_000, 8_500}, {13576, 8, 25_000_000}, {12002, 8, 1_200_000}, {995, 0, 1}
	};
	private static final long START = 1_600_000_000_000L; // Sep 2020
	private static final long DAY = 86_400_000L;

	private final Random random;
	private final Map<Quirk, Integer> injected = new EnumMap<>(Quirk.class);
	private int offerCount;

	private V1FuzzGenerator(long seed)
	{
		this.random = new Random(seed);
	}

	/** One account file with about {@code trades} trades (buy + sell pairs, plus the injected oddities). */
	public static Result generate(long seed, int trades)
	{
		return new V1FuzzGenerator(seed).build(trades);
	}

	private Result build(int trades)
	{
		String account = String.format("fuzz-%03d", random.nextInt(1000));
		JsonObject file = new JsonObject();
		if (random.nextBoolean())
		{
			file.addProperty("version", 1);
		}
		file.add("lastOffers", new JsonObject());
		JsonArray items = new JsonArray();
		int perItem = Math.max(1, trades / ITEMS.length);
		for (int[] item : ITEMS)
		{
			items.add(item(item, perItem, account));
		}
		file.add("trades", items);
		file.add("recipeFlipGroups", new JsonArray());
		file.addProperty("accumulatedSessionTimeMillis", random.nextInt(10_000_000));
		file.add("sessionStartTime", time(START + 900 * DAY));
		return new Result(file.toString(), account, offerCount, new EnumMap<>(injected));
	}

	private JsonObject item(int[] spec, int pairs, String account)
	{
		JsonObject item = new JsonObject();
		item.addProperty("id", spec[0]);
		item.addProperty("name", "Item " + spec[0]);
		item.addProperty("tGL", spec[1]);
		if (chance(0.2))
		{
			note(Quirk.MISSING_FLIPPED_BY);
		}
		else
		{
			item.addProperty("fB", account);
		}
		item.addProperty("vFPI", random.nextBoolean());
		item.addProperty("favorite", chance(0.1));
		item.addProperty("favoriteCode", "1");
		if (chance(0.3))
		{
			note(Quirk.OLD_FIELD_NAMES);
			item.addProperty("mCBP", spec[2]);
			item.addProperty("mCSP", spec[2] - 1);
			item.add("mCBT", time(START));
			item.add("mCST", time(START + 60_000));
			item.add("lBT", time(START + DAY));
			item.add("lST", time(START + DAY));
			item.add("lAT", time(START + 2 * DAY));
			item.addProperty("sESI", false);
			item.addProperty("sEH", false);
		}

		JsonObject history = new JsonObject();
		JsonArray offers = new JsonArray();
		long t = START + random.nextInt(600) * DAY;
		List<JsonObject> completed = new ArrayList<>();
		for (int i = 0; i < pairs; i++)
		{
			int qty = 1 + random.nextInt(Math.max(1, Math.min(spec[1] == 0 ? 1000 : spec[1], 50)));
			long buyPrice = Math.max(1, spec[2] + random.nextInt(Math.max(1, spec[2] / 20 + 1)) - spec[2] / 40);
			long sellPrice = Math.max(1, buyPrice + random.nextInt(Math.max(2, spec[2] / 30 + 2)) - spec[2] / 100);
			t += (1 + random.nextInt(48)) * 3_600_000L;
			JsonObject buy = offer(spec[0], true, qty, buyPrice, t, "BOUGHT");
			if (chance(0.15))
			{
				// a partial snapshot of the same trade, stored as well (one uuid, two states)
				note(Quirk.DUPLICATE_SNAPSHOT);
				JsonObject partial = buy.deepCopy();
				partial.addProperty("cQIT", Math.max(1, qty / 2));
				partial.addProperty("st", "BUYING");
				partial.add("t", time(t - 600_000));
				add(offers, partial);
			}
			add(offers, buy);
			completed.add(buy);
			t += (1 + random.nextInt(24)) * 3_600_000L;
			JsonObject sell = offer(spec[0], false, qty, sellPrice, t, chance(0.05) ? "CANCELLED_SELL" : "SOLD");
			add(offers, sell);
			completed.add(sell);
		}
		// duplicates of stored offers, GE-history double imports, stuck orders
		for (JsonObject o : completed)
		{
			if (chance(0.05))
			{
				note(Quirk.DUPLICATE_UUID);
				add(offers, o.deepCopy());
			}
			else if (chance(0.04))
			{
				note(Quirk.DOUBLE_IMPORT);
				JsonObject imported = o.deepCopy();
				imported.addProperty("uuid", uuid());
				imported.addProperty("s", -1);
				imported.addProperty("tAA", -1);
				imported.addProperty("tSFO", 10);
				imported.add("t", time(timeOf(o) + (1 + random.nextInt(72)) * 3_600_000L));
				imported.remove("tradeStartedAt");
				add(offers, imported);
			}
		}
		if (chance(0.4))
		{
			note(Quirk.STUCK_ORDER);
			boolean buy = random.nextBoolean();
			JsonObject stuck = offer(spec[0], buy, 1 + random.nextInt(5), spec[2], START + random.nextInt(200) * DAY,
				buy ? "BUYING" : "SELLING");
			stuck.addProperty("cQIT", 0);
			add(offers, stuck);
		}
		history.add("sO", offers);
		history.add("nGLR", time(t + 4 * 3_600_000L));
		history.addProperty("iBTLW", random.nextInt(Math.max(1, spec[1] + 1)));
		history.addProperty("pIB", random.nextInt(100));
		if (chance(0.2))
		{
			note(Quirk.OLD_FIELD_NAMES);
			history.add("sH", new JsonObject());
		}
		item.add("h", history);
		return item;
	}

	private JsonObject offer(int itemId, boolean buy, int qty, long price, long at, String state)
	{
		JsonObject o = new JsonObject();
		if (chance(0.1))
		{
			note(Quirk.MISSING_UUID);
		}
		else
		{
			o.addProperty("uuid", uuid());
		}
		o.addProperty("b", buy);
		o.addProperty("id", itemId);
		o.addProperty("cQIT", qty);
		o.addProperty("p", price);
		if (qty > 1 && !buy && chance(0.5))
		{
			// the exact average survives only when the plugin saw a total; otherwise the floored price is all there is
			o.addProperty("pE", price + random.nextInt(qty) / (double) qty);
		}
		else if (qty > 1)
		{
			note(Quirk.FLOORED_PRICE);
		}
		o.add("t", time(at));
		o.addProperty("s", random.nextInt(8));
		o.addProperty("st", state);
		o.addProperty("tAA", random.nextInt(100_000));
		o.addProperty("tSFO", 2 + random.nextInt(500));
		o.addProperty("tQIT", qty);
		if (buy && chance(0.3))
		{
			note(Quirk.MISSING_TRADE_START);
		}
		else
		{
			o.add("tradeStartedAt", time(at - random.nextInt(7_200_000)));
		}
		boolean offline = chance(0.08);
		if (offline)
		{
			note(Quirk.BEFORE_LOGIN);
		}
		o.addProperty("beforeLogin", offline);
		if (chance(0.1))
		{
			note(Quirk.OLD_FIELD_NAMES);
			o.addProperty("qSLQ", qty);
			o.addProperty("vSQ", true);
			o.addProperty("vFO", true);
		}
		return o;
	}

	private JsonElement time(long millis)
	{
		int pick = random.nextInt(10);
		if (pick < 6)
		{
			note(Quirk.MILLIS_TIME);
			return new com.google.gson.JsonPrimitive(millis);
		}
		JsonObject o = new JsonObject();
		note(Quirk.SECONDS_NANOS_TIME);
		o.addProperty("seconds", Math.floorDiv(millis, 1000));
		o.addProperty("nanos", (int) Math.floorMod(millis, 1000) * 1_000_000);
		return o;
	}

	private static long timeOf(JsonObject offer)
	{
		JsonElement t = offer.get("t");
		if (t.isJsonPrimitive())
		{
			return t.getAsLong();
		}
		JsonObject o = t.getAsJsonObject();
		return o.get("seconds").getAsLong() * 1000 + o.get("nanos").getAsLong() / 1_000_000;
	}

	private void add(JsonArray offers, JsonObject o)
	{
		offers.add(o);
		offerCount++;
	}

	private String uuid()
	{
		return new UUID(random.nextLong(), random.nextLong()).toString();
	}

	private boolean chance(double p)
	{
		return random.nextDouble() < p;
	}

	private void note(Quirk q)
	{
		injected.merge(q, 1, Integer::sum);
	}
}
