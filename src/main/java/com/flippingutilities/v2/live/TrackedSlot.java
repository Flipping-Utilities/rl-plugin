package com.flippingutilities.v2.live;

import lombok.Builder;
import lombok.Value;
import net.runelite.api.GrandExchangeOfferState;

/**
 * The GE order {@link GeOfferTracker} knows in one slot: its trade id and what it last showed. Persisted in the
 * account's {@code session.json} ({@link SessionState}) so ids survive a restart. Immutable.
 */
@Value
@Builder(toBuilder = true)
public class TrackedSlot
{
	int index;
	/** Trade id the order is journaled under. */
	String id;
	int itemId;
	boolean buy;
	long totalQty;
	/** Listed price per unit. */
	long listedPrice;
	/** When the order was placed, or null when it was placed while nobody watched (another client, mobile). */
	Long createdAt;
	/** When the tracker first saw the order (its creation time when {@link #createdAt} is unknown). */
	long firstSeenAt;
	long filledQty;
	long spent;
	GrandExchangeOfferState state;
	/** Epoch ms of the order's last fill or change seen live, or null when it changed while logged out. */
	Long lastActivityAt;
	/** Ticks from the order's start to its first fill, when both were seen live. */
	Integer ticksToFirstFill;
	/** Tick of the last event (this session only: ticks restart with the client). */
	@Builder.Default
	transient int tick = -1;
	/** Tick the order's start was seen at, this session; -1 when not seen. */
	@Builder.Default
	transient int startTick = -1;

	/** Bought, sold or cancelled: the order is over (waiting to be collected). */
	public boolean isDone()
	{
		return !GeEvent.isActive(state);
	}

	public boolean isActive()
	{
		return GeEvent.isActive(state);
	}

	/** The time the order counts as created: when placed if seen, else when first seen. */
	public long createdOrSeenAt()
	{
		return createdAt != null ? createdAt : firstSeenAt;
	}

	/** The game sent this slot again unchanged (every event comes twice; login and world hops repeat every slot). */
	boolean sameAs(GeEvent e)
	{
		return e.getItemId() == itemId && e.getState() == state && e.getFilledQty() == filledQty
			&& e.getTotalQty() == totalQty && e.getSpent() == spent && e.getListedPrice() == listedPrice;
	}

	/**
	 * The order was listed at {@code price} as far as is known (0 or less: unknown). An order cancelled and listed again
	 * at another price (on mobile, while logged out) is another order, even with the same item and size.
	 */
	public boolean samePrice(long price)
	{
		return listedPrice <= 0 || price <= 0 || listedPrice == price;
	}

	/**
	 * The event is a later snapshot of this order: same item, side, size and listed price (when both are known), fills
	 * never going back. A finished order is never continued (a new order in the slot must not inherit its id), except the
	 * game's update right after a cancel that raced a fill (a buying/selling event with the cancelled order's facts, within
	 * two ticks).
	 */
	boolean continuedBy(GeEvent e)
	{
		if (e.isEmpty() || e.getItemId() != itemId || e.isBuy() != buy || e.getTotalQty() != totalQty
			|| !samePrice(e.getListedPrice()) || e.getFilledQty() < filledQty || e.getSpent() < spent)
		{
			return false;
		}
		if (!isDone())
		{
			return true;
		}
		return GeEvent.isCancelled(state) && e.isActive() && e.getListedPrice() == listedPrice && tick >= 0
			&& e.getTick() - tick >= 0 && e.getTick() - tick <= 2;
	}
}
