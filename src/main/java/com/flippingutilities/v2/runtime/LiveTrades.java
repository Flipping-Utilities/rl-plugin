package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;

/**
 * GE events → journal facts. The trade snapshot is cumulative (records.md §4.1): the fill coalescer turns snapshots
 * into coalesced fills. Called on the client thread: only copies values.
 */
public final class LiveTrades
{
	private LiveTrades()
	{
	}

	/** A 1.x offer snapshot (after the pipeline's screening, with its stable trade id) as a trade record. */
	public static TradeRecord toRecord(OfferEvent o, String accountHash)
	{
		String state = TradeMapper.stateOf(o.getState());
		TradeState st = state == null ? TradeState.ACTIVE : TradeState.fromWire(state);
		long filled = Math.max(0, o.getCurrentQuantityInTrade());
		int ticks = o.getTicksToFirstFill();
		return TradeRecord.builder()
			.id(o.getUuid())
			.account(accountHash)
			.itemId(o.getItemId())
			.buy(o.isBuy())
			.slot(o.getSlot() >= 0 && o.getSlot() < 8 ? o.getSlot() : null)
			.offerPrice(o.getListedPrice() > 0 ? o.getListedPrice() : null)
			.totalQty(Math.max(o.getTotalQuantityInTrade(), filled))
			.filledQty(filled)
			.spent(o.getExactSpent())
			.state(st)
			.createdAt(o.getCreatedAt().toEpochMilli())
			.updatedAt(o.getTime().toEpochMilli())
			.ticksToFirstFill(ticks == OfferEvent.UNKNOWN_TICKS || filled == 0 ? null : ticks)
			.source("plugin")
			.build();
	}

	public static boolean usable(OfferEvent o)
	{
		return o != null && o.getUuid() != null && Refs.isValidId(o.getUuid()) && o.getTime() != null && o.getItemId() > 0;
	}

	public static Quality quality(OfferEvent o)
	{
		return o.isBeforeLogin() ? Quality.OFFLINE : Quality.LIVE;
	}

	/** What the 8 GE slots show right now (the login snapshot of {@code FillCoalescer.reconcileLogin}). */
	public static List<SlotSnapshot> slots(GrandExchangeOffer[] offers)
	{
		List<SlotSnapshot> out = new ArrayList<>();
		if (offers == null)
		{
			return out;
		}
		for (int i = 0; i < offers.length; i++)
		{
			GrandExchangeOffer g = offers[i];
			if (g == null || g.getState() == GrandExchangeOfferState.EMPTY)
			{
				out.add(new SlotSnapshot(i, 0, false, 0, 0, 0, false, false));
				continue;
			}
			GrandExchangeOfferState s = g.getState();
			boolean buy = s == GrandExchangeOfferState.BUYING || s == GrandExchangeOfferState.BOUGHT
				|| s == GrandExchangeOfferState.CANCELLED_BUY;
			boolean finished = s != GrandExchangeOfferState.BUYING && s != GrandExchangeOfferState.SELLING;
			boolean cancelled = s == GrandExchangeOfferState.CANCELLED_BUY || s == GrandExchangeOfferState.CANCELLED_SELL;
			out.add(new SlotSnapshot(i, g.getItemId(), buy, g.getTotalQuantity(), g.getQuantitySold(), g.getSpent(),
				finished, cancelled));
		}
		return out;
	}
}
