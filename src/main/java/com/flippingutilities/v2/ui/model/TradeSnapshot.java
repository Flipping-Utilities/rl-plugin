package com.flippingutilities.v2.ui.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.Value;

/** Everything the Trade tab shows, immutable. */
@Value
public class TradeSnapshot
{
	public static final TradeSnapshot EMPTY = new TradeSnapshot(SessionStrip.EMPTY, emptySlots(), Collections.emptyList(), false);

	SessionStrip session;
	/** Always 8 entries. */
	List<SlotRow> slots;
	List<WatchRow> watchlist;
	/** True when the slots are live (the scoped account is the logged-in one). */
	boolean live;

	public long activeSlots()
	{
		return slots.stream().filter(s -> !s.isEmpty()).count();
	}

	public static List<SlotRow> emptySlots()
	{
		List<SlotRow> out = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			out.add(SlotRow.empty(i));
		}
		return Collections.unmodifiableList(out);
	}
}
