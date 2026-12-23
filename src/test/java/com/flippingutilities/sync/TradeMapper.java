package com.flippingutilities.sync;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import net.runelite.api.GrandExchangeOfferState;

import java.time.Instant;

/** Turns the offers of a 1.x file into the {@link Trade}s of the reference flip calculator ({@code flips/}). */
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

	/** The contract state of a GE offer state ({@link V1Mapping#stateOf}). */
	public static String stateOf(GrandExchangeOfferState state)
	{
		return V1Mapping.stateOf(state).wire();
	}
}
