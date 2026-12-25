package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.LongIntMap;
import com.google.gson.JsonObject;
import net.runelite.api.GrandExchangeOfferState;

/**
 * v1 offer → v2 trade and fill (records.md §4, §7 "legacy" quality). Shared by the converter and the re-import.
 *
 * <ul>
 * <li>id: the offer's uuid; a deterministic {@code v1-<hash>} when it has none or an unusable one, so converting
 * the same file twice gives the same ids;</li>
 * <li>spent: exact from {@code pE} when present; otherwise {@code p × qty}, flagged {@code est} (v1 stored a floored
 * average: the true spent is in {@code [sp, sp + qty − 1]} for buys and sells alike);</li>
 * <li>fill: one {@code legacy} fill of the filled quantity, {@code a0} = tradeStartedAt (else first seen, else the
 * update), {@code a1} = the last update; a buy lot is available from when it was placed;</li>
 * <li>flags in extra keys: {@code est} (estimated spent), {@code v1stuck} (an active order superseded in its slot,
 * closed as cancelled), {@code v1dup} (a GE-history import of an order already tracked, excluded).</li>
 * </ul>
 */
public final class V1Mapping
{
	public static final String EST = "est";
	public static final String STUCK = "v1stuck";
	public static final String DUP = "v1dup";

	private V1Mapping()
	{
	}

	/** Whether an imported trade repeats another one ({@link #DUP}): it doesn't count, unless its mark was taken away since. */
	public static boolean repeats(TradeRecord t)
	{
		return t.getExtra() != null && t.getExtra().contains("\"" + DUP + "\"");
	}

	/** The v2 trade id of an offer. */
	public static String tradeId(V1Offer o, int itemId)
	{
		if (o.uuid != null && Refs.isValidId(o.uuid))
		{
			return o.uuid;
		}
		return madeId(o, itemId, o.uuid);
	}

	/**
	 * The trade id of the offer when it was read from a file without ids. A 1.x client gives such an offer a random one at each load,
	 * and saves that: the same offer then has an id in the file, and is still this trade.
	 */
	public static String madeId(V1Offer o, int itemId)
	{
		return madeId(o, itemId, null);
	}

	private static String madeId(V1Offer o, int itemId, String uuid)
	{
		String content = itemId + "|" + o.buy + "|" + o.time + "|" + o.slot + "|" + o.filled + "|" + o.price + "|"
			+ o.total + "|" + o.state + "|" + o.tradeStartedAt + "|" + uuid;
		return "v1-" + Long.toHexString(LongIntMap.hash(content));
	}

	/** v2 state of a v1 offer state, or null for states that can't be converted (EMPTY, unknown). */
	public static TradeState state(String v1State)
	{
		if (v1State == null)
		{
			return null;
		}
		switch (v1State)
		{
			case "BOUGHT":
			case "SOLD":
				return TradeState.COMPLETE;
			case "CANCELLED_BUY":
			case "CANCELLED_SELL":
				return TradeState.CANCELLED;
			case "BUYING":
			case "SELLING":
				return TradeState.ACTIVE;
			default:
				return null;
		}
	}

	/** v2 state of a live GE offer state: complete and cancelled as such, anything else (null included) active. */
	public static TradeState stateOf(GrandExchangeOfferState state)
	{
		if (state == null)
		{
			return TradeState.ACTIVE;
		}
		switch (state)
		{
			case BOUGHT:
			case SOLD:
				return TradeState.COMPLETE;
			case CANCELLED_BUY:
			case CANCELLED_SELL:
				return TradeState.CANCELLED;
			default:
				return TradeState.ACTIVE;
		}
	}

	/** The GE offer state 1.x stores for a v2 trade state and side (the escape hatch writes it into v1 files). */
	public static GrandExchangeOfferState gameStateOf(TradeState state, boolean buy)
	{
		if (state == TradeState.COMPLETE)
		{
			return buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD;
		}
		if (state == TradeState.CANCELLED)
		{
			return buy ? GrandExchangeOfferState.CANCELLED_BUY : GrandExchangeOfferState.CANCELLED_SELL;
		}
		return buy ? GrandExchangeOfferState.BUYING : GrandExchangeOfferState.SELLING;
	}

	/**
	 * @param stuck close an active order as cancelled
	 * @param duplicateOf id of the tracked order this GE-history import duplicates (the trade is excluded), or null
	 */
	public static TradeRecord trade(V1Offer o, String id, int itemId, boolean stuck, String duplicateOf)
	{
		TradeState st = state(o.state);
		if (stuck && st == TradeState.ACTIVE)
		{
			st = TradeState.CANCELLED;
		}
		JsonObject extra = new JsonObject();
		if (o.spentIsEstimate())
		{
			extra.addProperty(EST, 1);
		}
		if (stuck)
		{
			extra.addProperty(STUCK, 1);
		}
		if (duplicateOf != null)
		{
			extra.addProperty(DUP, duplicateOf);
		}
		long t = o.time;
		return TradeRecord.builder()
			.id(id)
			.itemId(itemId)
			.buy(o.buy)
			.slot(o.slot >= 0 && o.slot < 8 ? o.slot : null)
			.totalQty(Math.max(o.total, o.filled))
			.filledQty(o.filled)
			.spent(o.spent())
			.state(st)
			.createdAt(o.createdAt())
			.updatedAt(t)
			.ticksToFirstFill(o.ticksToFirstFill())
			.source(o.source == null ? "plugin" : o.source)
			.note(o.note)
			.excluded(Boolean.TRUE.equals(o.excluded) || duplicateOf != null)
			.deleted(Boolean.TRUE.equals(o.deleted))
			.modifiedAt(o.modifiedAt)
			.extra(extra.size() == 0 ? null : extra.toString())
			.build();
	}

	/** The legacy fill of a converted offer, or null when nothing filled. */
	public static FillRecord fill(V1Offer o, String id, int itemId, int seq)
	{
		if (o.filled <= 0)
		{
			return null;
		}
		long a1 = o.time;
		long a0 = Math.min(o.createdAt(), a1);
		JsonObject extra = new JsonObject();
		if (o.spentIsEstimate())
		{
			extra.addProperty(EST, 1);
		}
		return FillRecord.builder()
			.tradeId(id)
			.seq(seq)
			.itemId(itemId)
			.buy(o.buy)
			.qty(o.filled)
			.spent(o.spent())
			.atMin(a0)
			.atMax(a1)
			.quality(Quality.LEGACY)
			.extra(extra.size() == 0 ? null : extra.toString())
			.build();
	}

	/** True when a record carries the estimated-spent flag. */
	public static boolean isEstimate(String extra)
	{
		return extra != null && extra.contains("\"" + EST + "\"");
	}
}
