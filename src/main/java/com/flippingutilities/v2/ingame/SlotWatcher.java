package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SlotView;
import lombok.Value;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns snapshots into the moments worth a chat line or notification: a slot going idle, a slot getting outbid, a GE
 * limit resetting. Each fires once per offer (an offer is its slot + item + side + price, so modifying it re-arms),
 * and nothing fires for what was already true the first time an offer is seen, so logging in doesn't flood the chat.
 * Called on the client thread about once a second; 8 slots plus the bought items, no allocation when quiet.
 */
public class SlotWatcher
{
	public enum Kind
	{
		IDLE, OUTBID, LIMIT_RESET
	}

	@Value
	public static class Event
	{
		Kind kind;
		/** The slot for IDLE / OUTBID, null for LIMIT_RESET. */
		SlotView slot;
		int itemId;
		String itemName;
		/** Units available again for LIMIT_RESET. */
		int available;
	}

	private static final class Seen
	{
		final String offerKey;
		SlotView.State state;

		Seen(String offerKey, SlotView.State state)
		{
			this.offerKey = offerKey;
			this.state = state;
		}
	}

	private final Seen[] seen = new Seen[8];
	/** itemId -> reset time of limits in use, to announce each reset once. */
	private final Map<Integer, LimitInfo> pendingResets = new HashMap<>();

	public void reset()
	{
		java.util.Arrays.fill(seen, null);
		pendingResets.clear();
	}

	public List<Event> update(LiveSnapshot snap, long nowMs, long idleMs)
	{
		List<Event> out = null;
		for (int i = 0; i < 8 && i < snap.getSlots().size(); i++)
		{
			SlotView v = snap.slot(i);
			if (v.getPhase() == SlotView.Phase.EMPTY)
			{
				seen[i] = null;
				continue;
			}
			String key = v.getItemId() + ":" + v.isBuy() + ":" + v.getListedPrice();
			SlotView.State state = v.state(nowMs, idleMs);
			Seen s = seen[i];
			if (s == null || !s.offerKey.equals(key))
			{
				seen[i] = new Seen(key, state);
				continue;
			}
			if (state != s.state)
			{
				if (state == SlotView.State.IDLE || state == SlotView.State.OUTBID)
				{
					out = add(out, new Event(state == SlotView.State.IDLE ? Kind.IDLE : Kind.OUTBID, v, v.getItemId(), v.getItemName(), 0));
				}
				s.state = state;
			}
		}

		for (LimitInfo limit : snap.getLimits().values())
		{
			if (limit.getResetAt() != null && limit.getUsed() > 0 && limit.getResetAt() > nowMs)
			{
				pendingResets.put(limit.getItemId(), limit);
			}
		}
		if (!pendingResets.isEmpty())
		{
			java.util.Iterator<Map.Entry<Integer, LimitInfo>> it = pendingResets.entrySet().iterator();
			while (it.hasNext())
			{
				Map.Entry<Integer, LimitInfo> e = it.next();
				if (e.getValue().getResetAt() <= nowMs)
				{
					it.remove();
					int itemId = e.getKey();
					Position p = snap.position(itemId);
					int available = Math.max(0, e.getValue().getLimit());
					out = add(out, new Event(Kind.LIMIT_RESET, null, itemId, p == null ? String.valueOf(itemId) : p.getItemName(), available));
				}
			}
		}
		return out == null ? java.util.Collections.emptyList() : out;
	}

	private static List<Event> add(List<Event> out, Event e)
	{
		if (out == null)
		{
			out = new ArrayList<>(2);
		}
		out.add(e);
		return out;
	}
}
