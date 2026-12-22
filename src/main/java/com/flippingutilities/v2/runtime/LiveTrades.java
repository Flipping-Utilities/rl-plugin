package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;

/**
 * The GE slots as the login reconciliation reads them ({@code FillCoalescer.reconcileLogin}). The GE events themselves
 * become trade snapshots in {@link com.flippingutilities.v2.live.GeOfferTracker}. Called on the client thread: only
 * copies values.
 */
public final class LiveTrades
{
	private LiveTrades()
	{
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
				finished, cancelled, g.getPrice()));
		}
		return out;
	}
}
