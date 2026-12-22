package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.WatchRow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The order of the watchlist: the last traded first, or its highest volume or margin on top. A sort by numbers answers
 * "what do I buy next", so what can't be bought now goes to the end. It holds still while the numbers tick, until an
 * item comes or goes, the order is picked again or the table {@link #reset}s it: followed live, rows would shuffle under
 * the pointer.
 */
final class WatchOrder
{
	enum Sort
	{
		/** As the source has them. Ties stay in that order too. */
		RECENT(w -> null),
		VOLUME(WatchRow::getVolume24h),
		MARGIN(WatchRow::getMargin);

		private final Function<WatchRow, Long> number;

		Sort(Function<WatchRow, Long> number)
		{
			this.number = number;
		}
	}

	private Sort sorted;
	private final Map<Integer, Integer> places = new HashMap<>();

	/** Sort afresh next time (the player picked an order, or nobody points at the table). */
	void reset()
	{
		sorted = null;
	}

	List<WatchRow> apply(List<WatchRow> rows, Sort wanted, Predicate<WatchRow> last)
	{
		if (wanted == Sort.RECENT)
		{
			return rows;
		}
		List<WatchRow> out = new ArrayList<>(rows);
		if (wanted == sorted && rows.size() == places.size() && rows.stream().allMatch(r -> places.containsKey(r.getItemId())))
		{
			out.sort(Comparator.comparing(r -> places.get(r.getItemId())));
			return out;
		}
		out.sort(Comparator.comparing(last::test).thenComparing(wanted.number, Comparator.nullsLast(Comparator.reverseOrder())));
		sorted = wanted;
		places.clear();
		for (WatchRow r : out)
		{
			places.put(r.getItemId(), places.size());
		}
		return out;
	}
}
