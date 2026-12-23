package com.flippingutilities.v2.live;

import com.flippingutilities.v2.model.SameOrder;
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
	/**
	 * When the order was placed, or first seen with nothing filled; null when it had fills by then (another client, mobile).
	 */
	Long createdAt;
	/** When the order was last seen with nothing filled, or null: every order recorded in the slot before that is another. */
	Long unfilledAt;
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

	/** As the last session left it: the game hasn't shown the slot since. */
	@Builder.Default
	transient boolean restored = false;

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

	/** A fill can still show this many ticks after the cancel. */
	static final int RACE_TICKS = 5;

	/** {@code o} can be a later sight of this order: {@link SameOrder#fits}. */
	public boolean fits(GeEvent o)
	{
		return !o.isEmpty() && SameOrder.fits(seen(itemId, isBuy(), totalQty, filledQty, spent, listedPrice),
			seen(o.getItemId(), o.isBuy(), o.getTotalQty(), o.getFilledQty(), o.getSpent(), o.getListedPrice()));
	}

	private SameOrder.Seen seen(int item, boolean buy, long total, long filled, long cost, long price)
	{
		return SameOrder.Seen.builder().slot(index).itemId(item).buy(buy).total(total).filled(filled).spent(cost).spentMax(cost)
			.price(Math.max(0, price)).build();
	}

	/**
	 * The event is a later sight of this order, which was in the slot until now. A finished order isn't continued (the next
	 * order in the slot has an id of its own), except a cancelled one that shows again within {@link #RACE_TICKS}, running or
	 * further filled: its cancel raced a fill, and its slot was never emptied in between. One that changed while logged out can
	 * be another order.
	 */
	boolean continuedBy(GeEvent e, boolean whileLoggedOut)
	{
		if (!fits(e))
		{
			return false;
		}
		if (!isDone())
		{
			return true;
		}
		return GeEvent.isCancelled(state) && !whileLoggedOut && tick >= 0
			&& e.getTick() - tick >= 0 && e.getTick() - tick <= RACE_TICKS;
	}
}
