package com.flippingutilities.sync;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import net.runelite.api.GrandExchangeOfferState;

import java.time.Instant;

/**
 * Converts between the plugin's {@link OfferEvent} (one per GE order thanks to stable ids) and {@link Trade}, the input
 * of the 1.x flip calculator ({@code flips/}). Sync v1 is gone; this and {@link Trade} go with the 1.x flip code.
 */
public final class TradeMapper
{
	/** ticksSinceFirstOffer of trades whose ticks aren't known (created on the site): never a margin check. */
	public static final int UNKNOWN_TICKS = Integer.MAX_VALUE;

	private TradeMapper()
	{
	}

	public static Trade toTrade(OfferEvent o, String accountId, String game)
	{
		Trade t = new Trade();
		t.setId(o.getUuid());
		t.setAccountId(accountId);
		t.setGame(game);
		t.setItemId(o.getItemId());
		t.setBuy(o.isBuy());
		t.setSlot(o.getSlot() >= 0 && o.getSlot() < 8 ? o.getSlot() : null);
		t.setOfferPrice(o.getListedPrice() > 0 ? o.getListedPrice() : null);
		t.setFilledQty(o.getCurrentQuantityInTrade());
		t.setTotalQty(Math.max(o.getTotalQuantityInTrade(), o.getCurrentQuantityInTrade()));
		t.setSpent(o.getExactSpent());
		t.setState(stateOf(o.getState()));
		t.setUpdatedAt(o.getTime().toEpochMilli());
		Instant createdAt = o.getCreatedAt();
		t.setCreatedAt(createdAt == null ? t.getUpdatedAt() : Math.min(createdAt.toEpochMilli(), t.getUpdatedAt()));
		int ticks = o.getTicksToFirstFill();
		t.setTicksToFirstFill(ticks == UNKNOWN_TICKS ? null : ticks);
		t.setSource(o.getSource() == null ? Trade.SOURCE_PLUGIN : o.getSource());
		t.setNote(o.getNote());
		t.setExcluded(o.isExcluded());
		t.setDeleted(o.isDeleted());
		t.setModifiedAt(o.getModifiedAt());
		t.setRev(o.getRev());
		return t;
	}

	public static OfferEvent toOfferEvent(Trade t, String madeBy)
	{
		int filled = (int) Math.min(Integer.MAX_VALUE, Math.max(0, t.getFilledQty()));
		int total = (int) Math.min(Integer.MAX_VALUE, Math.max(t.getTotalQty(), filled));
		long price = filled > 0 ? t.getSpent() / filled : (t.getOfferPrice() == null ? 0 : t.getOfferPrice());
		OfferEvent o = new OfferEvent(
			t.getId(),
			t.isBuy(),
			t.getItemId(),
			filled,
			price,
			Instant.ofEpochMilli(t.getUpdatedAt()),
			t.getSlot() == null ? -1 : t.getSlot(),
			gameStateOf(t.getState(), t.isBuy()),
			0,
			t.getTicksToFirstFill() == null ? UNKNOWN_TICKS : t.getTicksToFirstFill(),
			total,
			null,
			false,
			madeBy,
			null,
			t.getOfferPrice() == null ? 0 : t.getOfferPrice(),
			t.getSpent(),
			OfferEvent.exactAveragePrice(t.getSpent(), filled));
		if (t.getCreatedAt() != t.getUpdatedAt())
		{
			o.setFirstSeenAt(t.getCreatedAt());
		}
		applyUserFields(t, o);
		o.setSource(Trade.SOURCE_PLUGIN.equals(t.getSource()) ? null : t.getSource());
		o.setRev(t.getRev());
		return o;
	}

	public static void applyUserFields(Trade from, OfferEvent to)
	{
		to.setNote(from.getNote());
		to.setExcluded(from.isExcluded());
		to.setModifiedAt(from.getModifiedAt());
	}

	/**
	 * Copies a trade's fill facts onto an existing offer (keeping its tick bookkeeping and slot timer fields).
	 */
	public static void applyFillFacts(Trade from, OfferEvent to)
	{
		OfferEvent fresh = toOfferEvent(from, to.getMadeBy());
		to.setBuy(fresh.isBuy());
		to.setItemId(fresh.getItemId());
		to.setCurrentQuantityInTrade(fresh.getCurrentQuantityInTrade());
		to.setTotalQuantityInTrade(fresh.getTotalQuantityInTrade());
		to.setPrice(fresh.getPrice());
		to.setExactPreTaxPrice(fresh.getExactPreTaxPrice());
		to.setTime(fresh.getTime());
		to.setState(fresh.getState());
		if (from.getSlot() != null)
		{
			to.setSlot(from.getSlot());
		}
		if (to.getTradeStartedAt() == null)
		{
			to.setFirstSeenAt(fresh.getFirstSeenAt());
		}
		if (from.getTicksToFirstFill() != null && from.getTicksToFirstFill() != to.getTicksToFirstFill())
		{
			to.setTicksToFirstFillOverride(from.getTicksToFirstFill());
		}
	}

	/** The contract state of a GE offer state ({@link V1Mapping#stateOf}). */
	public static String stateOf(GrandExchangeOfferState state)
	{
		return V1Mapping.stateOf(state).wire();
	}

	public static GrandExchangeOfferState gameStateOf(String state, boolean buy)
	{
		return V1Mapping.gameStateOf(TradeState.fromWire(state), buy);
	}
}
