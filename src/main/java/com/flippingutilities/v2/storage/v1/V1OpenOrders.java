package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Orders that were open when 1.x saved a file for the last time, and that 2.0 went on with before it knew of the file: they are one
 * order each, though 2.0 gave them ids of its own. Counted as two, their first units would be there twice.
 */
public final class V1OpenOrders
{
	private V1OpenOrders()
	{
	}

	/** The last order of each slot, by slot, where it was open still. */
	private static Map<Integer, V1Offer> of(V1Source file) throws IOException
	{
		Map<Integer, V1Offer> last = new HashMap<>();
		try (InputStream in = file.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				for (V1Offer o : offers)
				{
					if (o.slot < 0 || o.slot > 7 || o.time == null || V1Converter.problem(o) != null)
					{
						continue;
					}
					o.itemId = itemId;
					V1Offer l = last.get(o.slot);
					if (l == null || o.time > l.time || o.time.equals(l.time) && o.filled > l.filled)
					{
						last.put(o.slot, o);
					}
				}
			});
		}
		last.values().removeIf(o -> !o.isActive());
		return last;
	}

	/**
	 * Which of 2.0's trades is one of them. One with the very start 1.x noted is: the player copied the file to the new name, and 1.x
	 * went on in the copy, which 2.0 read since. Else the first one 2.0 saw in the slot after 1.x's last look, when nobody saw it start
	 * and it can be that order further along ({@link SameOrder}).
	 *
	 * @param facts all 2.0 has of the account, in order
	 * @return id in the file -> 2.0's
	 */
	public static Map<String, String> continued(V1Source file, Iterable<LedgerRecord> facts) throws IOException
	{
		Map<String, String> out = new HashMap<>();
		Map<Integer, V1Offer> open = of(file);
		if (open.isEmpty())
		{
			return out;
		}
		Map<String, TradeRecord> trades = new LinkedHashMap<>();
		Map<String, FillRecord> firstFill = new HashMap<>();
		for (LedgerRecord r : facts)
		{
			if (r instanceof TradeRecord)
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				firstFill.merge(f.getTradeId(), f, (a, b) -> b.getAtMax() < a.getAtMax() ? b : a);
			}
		}
		open.forEach((slot, o) ->
		{
			String id = V1Mapping.tradeId(o, o.itemId);
			if (trades.containsKey(id))
			{
				return;
			}
			TradeRecord same = null, next = null;
			for (TradeRecord t : trades.values())
			{
				if (t.getSlot() == null || !t.getSlot().equals(slot))
				{
					continue;
				}
				if (startOf(o) != null && startOf(o) == t.getCreatedAt() && (SameOrder.fits(V1Sync.seen(o), SameOrder.of(t))
					|| SameOrder.fits(SameOrder.of(t), V1Sync.seen(o))))
				{
					same = t;
				}
				if (t.getCreatedAt() > o.time && (next == null || t.getCreatedAt() < next.getCreatedAt()))
				{
					next = t;
				}
			}
			TradeRecord it = same != null ? same : next != null && goesOn(o, next, firstFill.get(next.getId())) ? next : null;
			if (it != null)
			{
				out.put(id, it.getId());
			}
		});
		return out;
	}

	/** 2.0 first saw the trade when it was running, and it can be the order further along. */
	private static boolean goesOn(V1Offer o, TradeRecord t, FillRecord first)
	{
		return first != null && !t.isDeleted() && first.getAtMax() <= t.getCreatedAt() && first.getQty() >= o.filled
			&& SameOrder.fits(V1Sync.seen(o), SameOrder.of(t));
	}

	/** When the order started, as far as 1.x noted it: the same in each of its snapshots, though 1.x gives each an id of its own. */
	private static Long startOf(V1Offer o)
	{
		return o.tradeStartedAt != null ? o.tradeStartedAt : o.firstSeenAt;
	}

	/** An order open in the one file is in the other one too, as it was or further along. */
	static boolean share(V1Source open, V1Source file) throws IOException
	{
		Map<Integer, V1Offer> last = of(open);
		boolean[] any = {false};
		if (!last.isEmpty())
		{
			try (InputStream in = file.open())
			{
				V1Reader.read(in, (itemId, name, by, offers) ->
				{
					for (V1Offer o : offers)
					{
						V1Offer l = last.get(o.slot);
						any[0] |= l != null && l.itemId == itemId && l.buy == o.buy && startOf(l) != null && startOf(l).equals(startOf(o));
					}
				});
			}
		}
		return any[0];
	}
}
