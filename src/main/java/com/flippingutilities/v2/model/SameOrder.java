package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * The one rule for "is this the same GE order?" (docs/v2/storage.md, "The same order?"). The GE has no order ids: two
 * sights of an offer in a slot are matched by what the GE guarantees. An order keeps its slot, item, side, size and
 * listed price; its fills and what they cost only grow; it ends once; and a slot holds one order at a time.
 * <ol>
 * <li>The same id is the same order: the tracker gives each order its own, and what continues an order recorded under
 * another id is remembered as such.</li>
 * <li>An order seen being placed is another one than any known before that ({@link #placedAfter}).</li>
 * <li>Any other is the slot's open order if it {@link #fits}, else a new one.</li>
 * <li>When a slot shows another order, or nothing, the order that was open there ended unseen.</li>
 * <li>A cancelled order that still grows, its slot never emptied, is the same order (a fill raced the cancel).</li>
 * </ol>
 * The tracker ({@code TrackedSlot.continuedBy}), the player ({@code FillCoalescer}, {@code AccountRuntime.Player}), the
 * login reconciliation and the 1.x import all ask {@link #fits}, so they can't disagree.
 */
public final class SameOrder
{
	/** An offer as somebody saw it last. */
	@Value
	@Builder
	public static class Seen
	{
		int slot;
		int itemId;
		boolean buy;
		long total;
		long filled;
		/** gp exchanged; the lowest it can be when only a rounded average is known. */
		long spent;
		/** The highest {@link #spent} can be: the same when it is exact. */
		long spentMax;
		/** Listed price each, 0 when not known (1.x doesn't keep it). */
		long price;
	}

	private SameOrder()
	{
	}

	/** {@code now} can be the order {@code before} was, further along: nothing the GE keeps changed or went back. */
	public static boolean fits(Seen before, Seen now)
	{
		return before.slot == now.slot && before.itemId == now.itemId && before.buy == now.buy && before.total == now.total
			&& now.filled >= before.filled && now.spentMax >= before.spent && samePrice(before, now);
	}

	/**
	 * Both can have been listed at one price. When only one is known, what the other paid tells: a buy never costs more
	 * than listed, a sale never brings less.
	 */
	private static boolean samePrice(Seen a, Seen b)
	{
		if (a.price > 0 && b.price > 0)
		{
			return a.price == b.price;
		}
		return a.price > 0 ? couldPay(b, a.price) : b.price <= 0 || couldPay(a, b.price);
	}

	private static boolean couldPay(Seen o, long price)
	{
		return o.buy ? o.spent <= price * o.filled : o.spentMax >= price * o.filled;
	}

	/**
	 * The start of the order was seen, at {@code placedAt} (null: it wasn't), after the other was known: two orders, however
	 * alike. One first seen later than that can still be it: in another client, which found it running.
	 */
	public static boolean placedAfter(Long placedAt, long otherCreatedAt)
	{
		return placedAt != null && placedAt > otherCreatedAt;
	}

	/** A recorded trade. One without a listed price came from 1.x, whose average price is rounded down. */
	public static Seen of(TradeRecord t)
	{
		boolean exact = t.getOfferPrice() != null && t.getOfferPrice() > 0;
		return Seen.builder().slot(t.getSlot() == null ? -1 : t.getSlot()).itemId(t.getItemId()).buy(t.isBuy())
			.total(t.getTotalQty()).filled(t.getFilledQty()).spent(t.getSpent())
			.spentMax(exact ? t.getSpent() : t.getSpent() + Math.max(0, t.getFilledQty() - 1))
			.price(exact ? t.getOfferPrice() : 0).build();
	}
}
