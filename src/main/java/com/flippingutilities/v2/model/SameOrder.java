package com.flippingutilities.v2.model;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import lombok.Builder;
import lombok.Value;

/**
 * The one rule for "is this the same GE order?" (docs/v2/storage.md, "The same order?"). The GE has no order ids: two
 * sights of an offer in a slot are matched by what the GE guarantees. An order keeps its slot, item, side, size and
 * listed price; its fills and what they cost only grow; it ends once; and a slot holds one order at a time.
 * <ol>
 * <li>The same id is the same order: the tracker gives each order its own, and what continues an order recorded under
 * another id is remembered as such. But an order ends once: when the journal says the id's order ended, a later sight under
 * that id shows its end again, or is another order that the tracker, which didn't watch, took for it
 * ({@link #underItsId}).</li>
 * <li>An order seen being placed, or with nothing filled, is another one than any that had fills before that
 * ({@link #placedAfter}).</li>
 * <li>Any other is the slot's open order if it {@link #fits}, else a new one.</li>
 * <li>When a slot shows another order, or nothing, the order that was open there ended unseen.</li>
 * <li>A cancelled order that still grows, its slot never emptied, is the same order (a fill raced the cancel).</li>
 * </ol>
 * The tracker ({@code TrackedSlot.continuedBy}), the player ({@code FillCoalescer}, {@code AccountRuntime.Player}), the
 * login reconciliation and the 1.x import all ask here, so they can't disagree.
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
	 * An order ends once: one that was {@code over} at {@code then} isn't that which somebody saw running later, or with more units,
	 * however well they {@link #fits fit}. The same was placed again.
	 *
	 * @param runs {@code now} is open, as somebody saw it at {@code at}
	 */
	public static boolean endsOnce(Seen before, boolean over, long then, Seen now, boolean runs, long at)
	{
		return !over || now.filled <= before.filled && !(runs && at > then);
	}

	/**
	 * Since when the first units of an order can be there, as its first fill says. When that isn't after the order's own time, nobody saw
	 * it start: it was running when it was first seen, at a login. What filled right after the login can be in one record with that (it
	 * always was until 2.0 kept them apart), so when the record ends says nothing.
	 */
	public static long filledFrom(FillRecord first)
	{
		return first.getQuality() == Quality.OFFLINE ? first.getAtMin() : first.getAtMax();
	}

	/**
	 * The order was seen with nothing filled, at {@code placedAt} (null: it wasn't), when the other had fills already: two orders,
	 * however alike. When the other was created says nothing: another client can have seen this one start earlier.
	 */
	public static boolean placedAfter(Long placedAt, long otherFilledAt)
	{
		return placedAt != null && placedAt > otherFilledAt;
	}

	/**
	 * From when on another record can't be this order. A login that didn't take the order in the slot for this one ended it with a guess,
	 * and recorded the other one: when this one's lines came between the login's offers and the look at the GE.
	 */
	public static long overAt(TradeRecord t)
	{
		return t.getState() == TradeState.ACTIVE ? Long.MAX_VALUE : guessed(t) ? t.getUpdatedAt() + LATE_MS + 1 : t.getUpdatedAt();
	}

	/** Nothing that is known of what the GE keeps of an order tells them apart. */
	public static boolean alike(TradeRecord a, TradeRecord b)
	{
		return a.getSlot() != null && a.getSlot() >= 0 && a.getSlot().equals(b.getSlot()) && a.getItemId() == b.getItemId() && a.isBuy() == b.isBuy()
			&& a.getTotalQty() == b.getTotalQty() && Math.max(lowestPrice(a), lowestPrice(b)) <= Math.min(highestPrice(a), highestPrice(b));
	}

	public static boolean hasPrice(TradeRecord t)
	{
		return t.getOfferPrice() != null && t.getOfferPrice() > 0;
	}

	/**
	 * What an order was listed at, at least. 1.x keeps no listed price, but a buy never costs more than that, and a sale never brings less
	 * ({@link #highestPrice}). One that was over in the 1.x file has no price at all here, so it is like no other: who buys the same all
	 * year has hundreds of them.
	 */
	public static long lowestPrice(TradeRecord t)
	{
		return hasPrice(t) ? t.getOfferPrice() : t.isBuy() && t.getFilledQty() > 0 ? (t.getSpent() + t.getFilledQty() - 1) / t.getFilledQty() : 1;
	}

	/** (1.x's average is rounded down: a sale can have brought almost 1 gp more for each.) */
	public static long highestPrice(TradeRecord t)
	{
		return hasPrice(t) ? t.getOfferPrice() : ended(t) ? 0 : t.isBuy() || t.getFilledQty() == 0 ? Long.MAX_VALUE
			: (t.getSpent() + t.getFilledQty() - 1) / t.getFilledQty();
	}

	/** Its end was seen: not guessed because the slot showed something else once. */
	public static boolean ended(TradeRecord t)
	{
		return t.getState() == TradeState.COMPLETE || t.getState() != TradeState.ACTIVE && !guessed(t);
	}

	/** Extra key on a trade that was closed because its slot showed something else. */
	public static final String UNOBSERVED = "unobs";

	/**
	 * Extra key on a trade whose end was seen: when its slot was without it. From then on an order just like it, whole at a login, is
	 * another one. It is noted at the logout, for the last order of a slot: the next one's record says it of all others.
	 */
	private static final String COLLECTED = "col";

	/** Null: not known. */
	public static Long collectedAt(TradeRecord t)
	{
		if (t.getExtra() == null || !t.getExtra().contains("\"" + COLLECTED + "\""))
		{
			return null;
		}
		JsonElement at = extra(t).get(COLLECTED);
		return at == null || !at.isJsonPrimitive() || !at.getAsJsonPrimitive().isNumber() ? null : (Long) at.getAsLong();
	}

	public static TradeRecord collected(TradeRecord t, long at)
	{
		JsonObject o = extra(t);
		o.addProperty(COLLECTED, at);
		return t.toBuilder().extra(o.toString()).build();
	}

	@SuppressWarnings("deprecation")
	private static JsonObject extra(TradeRecord t)
	{
		return t.getExtra() == null ? new JsonObject() : new JsonParser().parse(t.getExtra()).getAsJsonObject();
	}

	public static boolean guessed(TradeRecord t)
	{
		return t.getExtra() != null && t.getExtra().contains("\"" + UNOBSERVED + "\"");
	}

	/** What a sight under the id of a recorded order is. */
	public enum Is
	{
		/** That order, as it is now. */
		IT,
		/** Something already known of that order: an older sight, or its end shown again until it is collected. */
		KNOWN,
		/** Another order, first seen now. */
		ANOTHER
	}

	/** A fill can still show this long after the cancel it raced (5 ticks, with room for a slow client). */
	static final long RACE_MS = 10_000;

	/**
	 * How long after its slot looked empty at a login (or a hop) an order can still turn up in it. The offers of a login come
	 * together, a few ticks after it at the most, and the GE is read 3 seconds after it: a hop or a connection that hangs makes that
	 * seconds. Who logs out and in again because the GE looks empty needs most of a minute. The wait for the other PCs' lines takes
	 * none of it: an offer has the time it was seen. An offer that comes later and has units at its first event was placed since,
	 * and filled at once.
	 */
	static final long LATE_MS = 90_000;

	/** An offer seen at {@code at} can be the order whose slot looked empty at {@code emptyAt}: it only came late. */
	public static boolean cameLate(long emptyAt, long at)
	{
		return at >= emptyAt && at - emptyAt <= LATE_MS;
	}

	/**
	 * What {@code now} shows, under the id of {@code known}.
	 *
	 * @param guessed the end of {@code known} was a guess: its slot showed something else once
	 * @param at when it was seen
	 * @param later nothing in the journal is from after it: false for a sight that waited and is older than {@code known}
	 * @param watched the slot was watched when it changed (not the first look after a login)
	 */
	public static Is underItsId(TradeRecord known, boolean guessed, TradeRecord now, long at, boolean later, boolean watched)
	{
		Seen before = of(known);
		Seen shown = of(now);
		boolean further = fits(before, shown);
		if (!further && !fits(shown, before))
		{
			return Is.ANOTHER;
		}
		boolean raced = known.getState() == TradeState.CANCELLED && Math.abs(at - known.getUpdatedAt()) <= RACE_MS;
		if (!raced && !endsOnce(shown, now.getState() != TradeState.ACTIVE, at, before, !later && known.getState() == TradeState.ACTIVE, known.getUpdatedAt()))
		{
			return Is.ANOTHER;
		}
		boolean grew = further && shown.filled > before.filled;
		if (known.getState() == TradeState.ACTIVE && !known.isDeleted())
		{
			return Is.IT;
		}
		if (known.isDeleted())
		{
			// (deleted while it ran: what fills since is of that order, and stays deleted with it. Recorded, or bringing it back lacks that.
			// A copy isn't unwanted: the order goes on as the first)
			return !grew ? Is.KNOWN : known.getState() == TradeState.ACTIVE && known.copyOf() == null ? Is.IT : Is.ANOTHER;
		}
		if (guessed && further)
		{
			return Is.IT;
		}
		if (!later)
		{
			return grew ? Is.IT : Is.KNOWN;
		}
		if (raced && further && watched)
		{
			return Is.IT;
		}
		boolean endAgain = !watched && now.getState() != TradeState.ACTIVE && shown.filled == before.filled && collectedAt(known) == null;
		return endAgain ? Is.KNOWN : Is.ANOTHER;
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
