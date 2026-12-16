package com.flippingutilities.v2.data;

import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * The GE history tab's "add untracked trades" flow (W9 A6): which entries are already tracked, and writing the rest.
 * Seam for W1: {@link #recentTracked} reads the account's recent completed trades and {@link #add} writes imported
 * trades (origin "imported"); today both go through the 1.x history ({@code FlippingPlugin}).
 */
public interface GeHistoryImport
{
	/** The logged-in account's most recent completed trades, newest first, at most {@code limit}. */
	List<GeHistoryDedup.Key> recentTracked(int limit);

	/** Writes imported trades into the logged-in account's history. */
	void add(List<OfferEvent> offers);

	/** What a GE history entry or a stored trade shows: item, side, quantity filled and pre-tax price each. */
	static GeHistoryDedup.Key keyOf(OfferEvent o)
	{
		return new GeHistoryDedup.Key(o.getItemId(), o.isBuy(), o.getCurrentQuantityInTrade(), o.getPreTaxPrice());
	}

	/**
	 * Keys of the most recent finished trades (completed, or cancelled after a fill: the tab lists those too) across
	 * {@code items}, newest first.
	 */
	static List<GeHistoryDedup.Key> recentFinished(Collection<FlippingItem> items, int limit)
	{
		List<OfferEvent> finished = new ArrayList<>();
		for (FlippingItem item : items)
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (!o.isDeleted() && o.getCurrentQuantityInTrade() > 0 && (o.isComplete() || o.isCancelled()))
				{
					finished.add(o);
				}
			}
		}
		finished.sort(Comparator.comparing(OfferEvent::getTime, Comparator.nullsLast(Comparator.reverseOrder())));
		List<GeHistoryDedup.Key> keys = new ArrayList<>();
		for (int i = 0; i < Math.min(limit, finished.size()); i++)
		{
			keys.add(keyOf(finished.get(i)));
		}
		return keys;
	}
}
