package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.BuyWindow.Buy;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What one account bought lately, per item: the facts behind its GE buy limits (ledger thread; {@link #view} is
 * immutable, for any thread). Fed by the journal (read once when the account logs in, then every line written or followed)
 * and by the fill coalescer, whose fills reach the journal up to an hour later.
 * <p>
 * Both describe the same units, so both are kept under the fill's identity (trade id and seq): the coalescer announces
 * units under the seq their fill record will get, and that record then adds nothing. The announced units stay, because
 * they carry the time of each fill and the record only the range.
 */
final class RecentBuys
{
	/**
	 * How far back buys are kept. The running window needs 4 hours, but where it started depends on the window before it,
	 * and so on back to the last 4 hours without a buy: two days almost always hold such a pause.
	 */
	static final long KEEP_MS = 48 * 3_600_000L;
	/** Fills of one order this close together are kept as one buy (an order can fill in hundreds of steps). */
	private static final long MERGE_MS = 60_000L;

	/** item → fill reference → its units, oldest first. */
	private final Map<Integer, Map<String, List<Buy>>> byItem = new HashMap<>();
	private Map<Integer, List<Buy>> view = Collections.emptyMap();
	/** Trades that are a copy of another one ({@link TradeRecord#copyOf}): that one has their units. */
	private final Set<String> copies = new HashSet<>();
	/** Fill lines on their way to the journal, by reference: item and when they left. */
	private final Map<String, long[]> handedOn = new HashMap<>();

	/** Item → its buys. */
	Map<Integer, List<Buy>> view()
	{
		return view;
	}

	/** Units the coalescer just saw; {@code seq}: the fill record that will hold them. */
	void observed(String tradeId, int seq, int itemId, long qty, long from, long to, Quality quality, long now)
	{
		List<Buy> units = byItem.computeIfAbsent(itemId, k -> new LinkedHashMap<>())
			.computeIfAbsent(Refs.fill(tradeId, seq), k -> new ArrayList<>());
		boolean seen = quality == Quality.LIVE;
		Buy last = units.isEmpty() ? null : units.get(units.size() - 1);
		if (last != null && seen && last.isSeen() && to >= last.getTo() && to - last.getFrom() < MERGE_MS)
		{
			units.set(units.size() - 1, new Buy(last.getQty() + qty, last.getFrom(), to, true));
		}
		else
		{
			units.add(new Buy(qty, from, to, seen));
		}
		publish(itemId, now);
	}

	/** The fill's line leaves the coalescer; {@link #journaled} follows, at once when this client writes the journal. */
	void handedOn(FillRecord f, long now)
	{
		if (f.isBuy())
		{
			handedOn.put(f.ref(), new long[]{f.getItemId(), now});
		}
	}

	/** Item → when a fill of it left that the journal doesn't have yet. */
	Map<Integer, Long> handedOn()
	{
		Map<Integer, Long> out = new HashMap<>();
		handedOn.values().forEach(v -> out.merge((int) v[0], v[1], Math::max));
		return out;
	}

	/** A fill line of the account's journal (seeing it again changes nothing). */
	void journaled(FillRecord f, long now)
	{
		handedOn.remove(f.ref());
		if (!f.isBuy() || f.getAtMax() < now - KEEP_MS || copies.contains(f.getTradeId()))
		{
			return;
		}
		Map<String, List<Buy>> fills = byItem.computeIfAbsent(f.getItemId(), k -> new LinkedHashMap<>());
		List<Buy> units = fills.get(f.ref());
		if (units != null && units.stream().mapToLong(Buy::getQty).sum() == f.getQty())
		{
			return;
		}
		fills.put(f.ref(), new ArrayList<>(Collections.singletonList(
			new Buy(f.getQty(), f.getAtMin(), f.getAtMax(), f.getQuality() == Quality.LIVE))));
		publish(f.getItemId(), now);
	}

	/** A trade line of the account's journal: the units of an order that two PCs recorded count once. */
	void trade(TradeRecord t, long now)
	{
		if (!t.isBuy() || !(t.copyOf() != null ? copies.add(t.getId()) : copies.remove(t.getId())) || !byItem.containsKey(t.getItemId()))
		{
			return;
		}
		if (byItem.get(t.getItemId()).keySet().removeIf(ref -> copies.contains(Refs.id(ref))))
		{
			publish(t.getItemId(), now);
		}
	}

	private void publish(int itemId, long now)
	{
		Map<String, List<Buy>> fills = byItem.get(itemId);
		fills.values().removeIf(units -> units.get(units.size() - 1).getTo() < now - KEEP_MS);
		List<Buy> buys = new ArrayList<>();
		fills.values().forEach(buys::addAll);
		Map<Integer, List<Buy>> next = new HashMap<>(view);
		next.put(itemId, Collections.unmodifiableList(buys));
		view = Collections.unmodifiableMap(next);
	}
}
