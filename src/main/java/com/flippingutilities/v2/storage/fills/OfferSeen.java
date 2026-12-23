package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.List;
import lombok.Value;

/**
 * One sight of an offer on its way to the journal: the order so far (cumulative), when its new units were filled, and what
 * was seen of its start, which decides whether it can be an order recorded before under another id
 * ({@link com.flippingutilities.v2.model.SameOrder}). Kept as JSON while it can't be recorded yet.
 */
@Value
public class OfferSeen
{
	/** What was seen of the order's start. */
	public enum Start
	{
		/** It was seen being placed, when the trade says it was created: never an order known before that. */
		PLACED("p"),
		/** First seen running: the slot's open order if it fits, else a new one. */
		RUNNING(null),
		/**
		 * It was over when the login first showed it: the slot's open order if it fits. Else nobody ever saw it run, or it
		 * is recorded already (the game repeats offers until they are collected): not recorded, and no news.
		 */
		OVER("o");

		private final String wire;

		Start(String wire)
		{
			this.wire = wire;
		}

		static Start of(JsonElement e)
		{
			for (Start s : values())
			{
				if (e != null && e.getAsString().equals(s.wire))
				{
					return s;
				}
			}
			return RUNNING;
		}
	}

	TradeRecord trade;
	/** The new units were filled in this range; {@code atMin} 0: at some point since the account was last watched. */
	long atMin;
	long atMax;
	Quality quality;
	Start start;
	/** When the order was last seen with nothing filled, or null. */
	Long unfilledAt;

	public OfferSeen(TradeRecord trade, long atMin, long atMax, Quality quality, Start start)
	{
		this(trade, atMin, atMax, quality, start, null);
	}

	public OfferSeen(TradeRecord trade, long atMin, long atMax, Quality quality, Start start, Long unfilledAt)
	{
		this.trade = trade;
		this.atMin = atMin;
		this.atMax = atMax;
		this.quality = quality;
		this.start = start;
		this.unfilledAt = unfilledAt;
	}

	/**
	 * Every order recorded before this is another one: when it was last seen with nothing filled, or placed. Null when nobody
	 * saw either.
	 */
	public Long placedAt()
	{
		return unfilledAt != null ? unfilledAt : start == Start.PLACED ? (Long) trade.getCreatedAt() : null;
	}

	/** The same sight under another id. */
	public OfferSeen withId(String id)
	{
		return new OfferSeen(trade.toBuilder().id(id).build(), atMin, atMax, quality, start, unfilledAt);
	}

	/** The same sight of an order nobody saw before: the start the tracker knew of was another order's. */
	public OfferSeen firstSeen()
	{
		return new OfferSeen(trade.toBuilder().createdAt(atMax).ticksToFirstFill(null).build(), atMin, atMax, quality,
			quality == Quality.OFFLINE && trade.getState() != TradeState.ACTIVE ? Start.OVER : Start.RUNNING);
	}

	/**
	 * The same sight, where the order its id was given to ended at {@code end}. Seen with nothing filled after that, it is another
	 * one whose start is known; else nobody saw it before ({@link #firstSeen}).
	 */
	public OfferSeen another(long end)
	{
		return unfilledAt == null || unfilledAt <= end ? firstSeen()
			: new OfferSeen(trade.toBuilder().createdAt(unfilledAt).ticksToFirstFill(null).build(), atMin, atMax, quality, Start.PLACED, unfilledAt);
	}

	public static JsonArray toJson(List<OfferSeen> list)
	{
		JsonArray out = new JsonArray();
		for (OfferSeen s : list)
		{
			JsonObject o = new JsonObject();
			o.add("t", RecordCodec.toJson(s.trade));
			o.addProperty("a0", s.atMin);
			o.addProperty("a1", s.atMax);
			o.addProperty("q", s.quality.wire());
			if (s.start.wire != null)
			{
				o.addProperty("st", s.start.wire);
			}
			if (s.unfilledAt != null)
			{
				o.addProperty("z", s.unfilledAt);
			}
			out.add(o);
		}
		return out;
	}

	public static List<OfferSeen> fromJson(JsonArray list)
	{
		List<OfferSeen> out = new ArrayList<>();
		for (JsonElement e : list)
		{
			JsonObject o = e.getAsJsonObject();
			out.add(new OfferSeen((TradeRecord) RecordCodec.fromJson(o.getAsJsonObject("t")), o.get("a0").getAsLong(),
				o.get("a1").getAsLong(), Quality.fromWire(o.get("q").getAsString()), Start.of(o.get("st")),
				o.has("z") ? (Long) o.get("z").getAsLong() : null));
		}
		return out;
	}
}
