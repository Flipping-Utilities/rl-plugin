package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.google.gson.JsonObject;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The offers a 1.x client last saw in the GE slots and recorded nothing of: it records an offer with its next change only, so its
 * history has none that was placed with nothing filled, or that it found at a login. Its file has them apart ({@code
 * lastOffers}), as an upgrade and every import leave them in the account's {@code v1} section. When such an offer is over by the
 * next login in 2.0, this is all that says somebody saw it run.
 */
public final class V1LastOffers
{
	/** {@code {"<slot>": {item, buy, total, filled, spent, t}}} in the {@code v1} section. */
	public static final String KEY = "lastOffers";
	/** The 1.x file they are of, when that is one under another name of the account. */
	public static final String OF = "lastOffersOf";

	private V1LastOffers()
	{
	}

	/**
	 * An account can have files under several names. 1.x saves one also when the player only looks at it, so what counts is the one whose
	 * slots 1.x looked at last, whichever was saved last.
	 *
	 * @param of the file's name, "" for the linked one
	 * @param looked when 1.x saw its slots last
	 * @param lastLook the same of all files imported before
	 */
	static boolean isNewest(JsonObject v1, String of, long looked, long lastLook)
	{
		return of.equals(v1.has(OF) ? v1.get(OF).getAsString() : "") || looked >= Math.max(lastLook, newest(v1));
	}

	/** {@link #keep}, of this file. */
	static void keep(JsonObject v1, String of, Map<Integer, V1Offer> last, Predicate<String> recorded)
	{
		keep(v1, last, recorded);
		v1.remove(OF);
		if (!of.isEmpty())
		{
			v1.addProperty(OF, of);
		}
	}

	/**
	 * Keeps the open offers of a file's {@code lastOffers} that its history lacks.
	 *
	 * @param recorded whether the file's history has a trade id
	 */
	static void keep(JsonObject v1, Map<Integer, V1Offer> last, Predicate<String> recorded)
	{
		JsonObject out = new JsonObject();
		last.forEach((slot, o) ->
		{
			if (slot < 0 || slot > 7 || !o.isActive() || V1Converter.problem(o) != null || o.itemId == 0
				|| o.filled > 0 && (o.uuid == null || recorded.test(V1Mapping.tradeId(o, o.itemId))))
			{
				return;
			}
			JsonObject j = new JsonObject();
			j.addProperty("item", o.itemId);
			j.addProperty("buy", o.buy);
			j.addProperty("total", Math.max(o.total, o.filled));
			j.addProperty("filled", o.filled);
			j.addProperty("spent", o.spent());
			j.addProperty("t", o.time);
			out.add(String.valueOf(slot), j);
		});
		if (out.size() == 0)
		{
			v1.remove(KEY);
		}
		else
		{
			v1.add(KEY, out);
		}
	}

	/** When the last of a file's {@code lastOffers} was seen; 0: it has none. */
	static long newest(Map<Integer, V1Offer> last)
	{
		return last.values().stream().filter(o -> o.time != null).mapToLong(o -> o.time).max().orElse(0);
	}

	/** The same of what is kept. */
	static long newest(JsonObject v1)
	{
		return v1 == null || !v1.has(KEY) ? 0
			: v1.getAsJsonObject(KEY).entrySet().stream().mapToLong(e -> e.getValue().getAsJsonObject().get("t").getAsLong()).max().orElse(0);
	}

	/** Whether 1.x saw an offer in the slot that its history lacks. */
	public static boolean has(JsonObject v1, Integer slot)
	{
		return v1 != null && slot != null && v1.has(KEY) && v1.getAsJsonObject(KEY).has(String.valueOf(slot));
	}

	/**
	 * What a login shows in a slot, with what 1.x saw there: when it can be that offer further along, somebody saw it run, and with
	 * nothing filled, so any order that had fills by then is another one ({@link SameOrder}). Only where {@link #has} says so.
	 *
	 * @param watched until when 2.0 watched the account: what 1.x saw before that says nothing
	 * @param unknown nothing is recorded under the offer's id
	 */
	public static OfferSeen withStart(JsonObject v1, OfferSeen seen, long watched, boolean unknown)
	{
		TradeRecord t = seen.getTrade();
		JsonObject o = v1.getAsJsonObject(KEY).getAsJsonObject(String.valueOf(t.getSlot()));
		long at = o.get("t").getAsLong();
		long filled = o.get("filled").getAsLong();
		long spent = o.get("spent").getAsLong();
		SameOrder.Seen there = SameOrder.Seen.builder().slot(t.getSlot()).itemId(o.get("item").getAsInt()).buy(o.get("buy").getAsBoolean())
			.total(o.get("total").getAsLong()).filled(filled).spent(spent).spentMax(spent + Math.max(0, filled - 1)).build();
		if (at <= watched || at > seen.getAtMax() || seen.placedAt() != null && seen.placedAt() >= at || !SameOrder.fits(there, SameOrder.of(t)))
		{
			return seen;
		}
		if (filled > 0)
		{
			return seen.getStart() != OfferSeen.Start.OVER ? seen
				: new OfferSeen(t, seen.getAtMin(), seen.getAtMax(), seen.getQuality(), OfferSeen.Start.RUNNING, seen.getUnfilledAt());
		}
		TradeRecord from = unknown && seen.getStart() != OfferSeen.Start.PLACED ? t.toBuilder().createdAt(at).ticksToFirstFill(null).build() : t;
		return new OfferSeen(from, Math.max(at, seen.getAtMin()), seen.getAtMax(), seen.getQuality(), OfferSeen.Start.PLACED, at);
	}
}
