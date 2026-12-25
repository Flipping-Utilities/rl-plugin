package com.flippingutilities.v2.storage.v1;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * What tells a 1.x file an account took in ({@code AccountState.IMPORTS}) from one another player has under the same name: some of the
 * orders it had then. The account's own trades can't always: a restore takes them out, and the released 1.x gives an open order another
 * id at each save.
 */
final class V1Marks
{
	private static final String FINISHED = "finished";
	private static final String OPEN = "open";
	/** Finished orders kept, the last ones. When all of them were removed in 1.x since, the account's trades are asked. */
	private static final int MANY = 20;

	private V1Marks()
	{
	}

	/** @param offers what the file has, each with its item */
	static JsonObject of(Collection<V1Offer> offers)
	{
		JsonArray finished = new JsonArray(), open = new JsonArray();
		offers.stream().filter(V1Marks::isFinished).sorted((a, b) -> Long.compare(b.time, a.time)).limit(MANY)
			.forEach(o -> finished.add(content(o, o.itemId)));
		Map<Integer, V1Offer> last = new HashMap<>();
		offers.forEach(o -> V1OpenOrders.keepLast(last, o));
		last.values().stream().filter(V1Offer::isActive).forEach(o -> open.add(toJson(o)));
		JsonObject marks = new JsonObject();
		marks.add(FINISHED, finished);
		marks.add(OPEN, open);
		return marks;
	}

	/** The file has one of these orders: as it was or, one that was open, further along. */
	static boolean in(JsonObject marks, V1Source file) throws IOException
	{
		Set<String> finished = new HashSet<>();
		marks.getAsJsonArray(FINISHED).forEach(e -> finished.add(e.getAsString()));
		boolean[] any = {false};
		try (InputStream in = file.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				for (V1Offer o : offers)
				{
					any[0] |= isFinished(o) && finished.contains(content(o, o.itemId == 0 ? itemId : o.itemId));
				}
			});
		}
		if (any[0])
		{
			return true;
		}
		Map<Integer, V1Offer> open = new HashMap<>();
		for (JsonElement e : marks.getAsJsonArray(OPEN))
		{
			V1Offer o = fromJson(e.getAsJsonObject());
			open.put(o.slot, o);
		}
		return V1OpenOrders.share(open, file);
	}

	private static boolean isFinished(V1Offer o)
	{
		return o.isComplete() && o.filled > 0 && o.time != null;
	}

	/** Not its id: versions from before ids gave one at each load. */
	private static String content(V1Offer o, int itemId)
	{
		return Long.toHexString(V1BackupFile.content(itemId, o.buy, o.time, o.filled, o.price));
	}

	private static JsonObject toJson(V1Offer o)
	{
		JsonObject j = new JsonObject();
		j.addProperty("id", V1Mapping.tradeId(o, o.itemId));
		j.addProperty("item", o.itemId);
		j.addProperty("slot", o.slot);
		j.addProperty("buy", o.buy);
		j.addProperty("total", o.total);
		j.addProperty("filled", o.filled);
		j.addProperty("price", o.price);
		j.addProperty("time", o.time);
		if (o.exactPrice != null)
		{
			j.addProperty("exact", o.exactPrice);
		}
		if (V1OpenOrders.startOf(o) != null)
		{
			j.addProperty("start", V1OpenOrders.startOf(o));
		}
		return j;
	}

	private static V1Offer fromJson(JsonObject j)
	{
		V1Offer o = new V1Offer();
		o.uuid = j.get("id").getAsString();
		o.itemId = j.get("item").getAsInt();
		o.slot = j.get("slot").getAsInt();
		o.buy = j.get("buy").getAsBoolean();
		o.total = j.get("total").getAsLong();
		o.filled = j.get("filled").getAsLong();
		o.price = j.get("price").getAsLong();
		o.time = j.get("time").getAsLong();
		o.exactPrice = j.has("exact") ? (Double) j.get("exact").getAsDouble() : null;
		o.tradeStartedAt = j.has("start") ? (Long) j.get("start").getAsLong() : null;
		return o;
	}
}
