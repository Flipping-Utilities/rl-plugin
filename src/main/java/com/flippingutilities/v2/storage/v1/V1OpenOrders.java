package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Orders that were open when 1.x saved a file for the last time, and that 2.0 went on with before it knew of the file: they are one
 * order each, though 2.0 gave them ids of its own. Counted as two, their first units would be there twice.
 */
public final class V1OpenOrders
{
	private V1OpenOrders()
	{
	}

	/**
	 * The last order of each slot, by slot, where it was open still.
	 *
	 * @param ids gets the id of every order in the file
	 * @param held only those the slot held still when 1.x looked last
	 */
	private static Map<Integer, V1Offer> of(V1Source file, Set<String> ids, boolean held) throws IOException
	{
		Map<Integer, V1Offer> last = new HashMap<>();
		V1Reader.Summary s;
		try (InputStream in = file.open())
		{
			s = V1Reader.read(in, (itemId, name, by, offers) ->
			{
				for (V1Offer o : offers)
				{
					ids.add(V1Mapping.tradeId(o, itemId));
					o.itemId = itemId;
					keepLast(last, o);
				}
			});
		}
		last.values().removeIf(o -> !o.isActive() || held && !s.stillThere(o));
		return last;
	}

	/** The last offer of each slot. */
	static void keepLast(Map<Integer, V1Offer> last, V1Offer o)
	{
		if (o.slot < 0 || o.slot > 7 || o.time == null || V1Converter.problem(o) != null)
		{
			return;
		}
		V1Offer l = last.get(o.slot);
		if (l == null || o.time > l.time || o.time.equals(l.time) && o.filled > l.filled)
		{
			last.put(o.slot, o);
		}
	}

	/**
	 * Which of 2.0's trades is one of them. One with the very start 1.x noted is: the player copied the file to the new name, and 1.x
	 * went on in the copy, which 2.0 read since. But one the file has itself is another order: 1.x gives an offer it first sees at a login
	 * the start of the one before it in the slot. Else the first one 2.0 saw in the slot after 1.x's last look, when nobody saw it start
	 * and it can be that order further along ({@link SameOrder}).
	 *
	 * @param facts all 2.0 has of the account, in order
	 * @param orderIds an order's id in 1.x -> 2.0's, where they differ
	 * @return id in the file -> 2.0's
	 */
	public static Map<String, String> continued(V1Source file, Iterable<LedgerRecord> facts, Map<String, String> orderIds) throws IOException
	{
		Map<String, String> out = new HashMap<>();
		Set<String> inFile = new HashSet<>();
		Map<Integer, V1Offer> open = of(file, inFile, true);
		inFile.addAll(inFile.stream().map(orderIds::get).filter(Objects::nonNull).collect(Collectors.toList()));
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
			if (trades.containsKey(id) || trades.containsKey(orderIds.getOrDefault(id, id)))
			{
				return; // known already: the account's own file had it too
			}
			TradeRecord same = null, next = null;
			for (TradeRecord t : trades.values())
			{
				if (t.getSlot() == null || !t.getSlot().equals(slot) || inFile.contains(t.getId()))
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
			FillRecord first = next == null || next.isDeleted() ? null : firstFill.get(next.getId());
			TradeRecord it = same != null ? same : first != null && goesOn(V1Sync.seen(o), SameOrder.of(next), next.getCreatedAt(),
				SameOrder.filledFrom(first), first.getQty()) ? next : null;
			if (it != null)
			{
				out.put(id, it.getId());
			}
		});
		return out;
	}

	/**
	 * The first trade 2.0 saw in the slot after 1.x's last look can be the order {@code then} further along: it was running when 2.0 first
	 * saw it, with as many units or more.
	 *
	 * @param from {@link SameOrder#filledFrom} of its first fill
	 */
	static boolean goesOn(SameOrder.Seen then, SameOrder.Seen now, long createdAt, long from, long firstQty)
	{
		return from <= createdAt && firstQty >= then.getFilled() && SameOrder.fits(then, now);
	}

	/** When the order started, as far as 1.x noted it: the same in each of its snapshots, though 1.x gives each an id of its own. */
	static Long startOf(V1Offer o)
	{
		return o.tradeStartedAt != null ? o.tradeStartedAt : o.firstSeenAt;
	}

	/**
	 * An order open in the one file is in the other one too, as it was or further along: by its id, or by the start 1.x noted. Without a
	 * start (it was running when 1.x first saw it) an order that only looks like it can be another player's, who has the name now. So then
	 * each open order has to be there, later and further along, and none with a start: 1.x saves all it had loaded, and an order never
	 * gets a start later.
	 */
	static boolean share(V1Source open, V1Source file) throws IOException
	{
		return share(of(open, new HashSet<>(), false), file);
	}

	/** @param last the open orders, by slot */
	static boolean share(Map<Integer, V1Offer> last, V1Source file) throws IOException
	{
		boolean[] any = {false};
		Set<Integer> alike = new HashSet<>();
		if (!last.isEmpty())
		{
			try (InputStream in = file.open())
			{
				V1Reader.read(in, (itemId, name, by, offers) ->
				{
					for (V1Offer o : offers)
					{
						V1Offer l = last.get(o.slot);
						if (l == null || l.itemId != itemId || l.buy != o.buy || o.time == null || V1Converter.problem(o) != null)
						{
							continue;
						}
						o.itemId = itemId;
						any[0] |= V1Mapping.tradeId(l, itemId).equals(V1Mapping.tradeId(o, itemId))
							|| startOf(l) != null && startOf(l).equals(startOf(o));
						if (startOf(l) == null && startOf(o) == null && o.time >= l.time && SameOrder.fits(V1Sync.seen(l), V1Sync.seen(o)))
						{
							alike.add(o.slot);
						}
					}
				});
			}
		}
		return any[0] || !last.isEmpty() && alike.containsAll(last.keySet());
	}
}
