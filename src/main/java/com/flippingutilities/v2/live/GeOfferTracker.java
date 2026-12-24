package com.flippingutilities.v2.live;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.RecordedAs;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;
import net.runelite.api.GrandExchangeOfferState;

/**
 * The 2.0 GE pipeline for one logged-in account: screens the game's offer events, gives each GE order its trade id,
 * and keeps what the live surfaces need per slot (last activity) and the session. It replaces
 * 1.x's {@code screenOfferEvent}, the {@code HistoryManager} id carry-over and its {@code lastOffers}/slot timers.
 * <p>
 * <b>Screening</b> (the game's quirks, README "Documenting RL events"): every event comes twice (duplicates are dropped);
 * at login the game first sends every slot empty, then the real offers, and repeats every slot at login and world hops
 * (the empties before login are dropped, the repeats are duplicates of what the slot shows); a completed offer sends a
 * buying/selling event with every unit filled before the bought/sold one (dropped); an empty slot after login is a
 * collect and clears the slot. The caller passes the empties of a world hop (the game isn't logged in then) as before
 * login; should one get through, the slot's order is remembered, and the order sent again into the slot takes it back
 * instead of being a new one (a finished uncollected order would be journaled twice). Seasonal worlds are the
 * caller's to skip.
 * <p>
 * <b>Ids</b>: an order gets a fresh id when it starts (the event with nothing filled; nothing is journaled at 0 fill)
 * or when the tracker first sees it, and keeps it while its snapshots continue it (same item, side, size and listed
 * price, fills never going back). Across a logout that is a guess: the journal can know that the order ended, and the runtime
 * gives the one that is there now its own id back ({@link #recordedAs}). A finished order is never continued: the next order in its slot gets a new id even with the same
 * item, quantity and price (1.x gave it the old one, which merged two orders). The slots and their ids are restored
 * from {@code session.json} after a restart; the fill coalescer's continuation of the active trade in a slot is the
 * backstop when they aren't (a lost file, another client's order).
 * <p>
 * <b>Offline</b>: events before the login completes, or at its tick, happened while logged out at an unknown time:
 * {@link Quality#OFFLINE}, no slot activity time, the runtime dates the fills from the last logout. An order first seen
 * already finished then is recorded only when it continues one ({@link OfferSeen.Start#OVER}): it may be journaled already (the game
 * repeats uncollected orders).
 * <p>
 * Pure and single-threaded (the client thread): no client calls, no IO. Clock and ids are injected for tests.
 */
public final class GeOfferTracker
{
	public static final String SOURCE = "plugin";

	/** What one event did. */
	@Value
	public static class Result
	{
		/** The snapshot to record (cumulative), or null when there is nothing to journal (no fill, or screened). */
		TradeRecord trade;
		Quality quality;
		/** Fill time range: 0 for offline (the runtime uses the last logout), else the event time. */
		long atMin;
		long atMax;
		/** The slot after the event (null: emptied). */
		TrackedSlot slot;
		/** A buy or sell completed while watched: announce it. */
		boolean completedLive;
		/** What was seen of the order's start. */
		OfferSeen.Start start;
		/** An order that was just seen starting, with nothing filled: what was in the slot before it is over. Else null. */
		OfferSeen placed;

		/** What to record, or null. */
		public OfferSeen seen()
		{
			return trade == null ? null : new OfferSeen(trade, atMin, atMax, quality, start, slot == null ? null : slot.getUnfilledAt());
		}

		private static Result nothing(TrackedSlot slot)
		{
			return new Result(null, null, 0, 0, slot, false, null, null);
		}
	}

	private final String account;
	private final LongSupplier clock;
	private final Supplier<String> ids;
	private final TrackedSlot[] slots = new TrackedSlot[8];
	/** The order an empty event (or the login read) last cleared from each slot, until the slot's next order. */
	private final TrackedSlot[] cleared = new TrackedSlot[8];
	private final long[] clearedAt = new long[8];
	private long sessionStart;
	private long sessionMs;
	/** Since when the session is counting time (an offer active while logged in), or null. */
	private Long countingSince;
	private boolean seeded;
	/** The session started with this tracker (none was restored): a late v1 seed may still bring the old one. */
	private boolean freshSession;
	/** Changed since the last {@link #takeState()}. */
	private boolean dirty;

	/**
	 * @param restored the account's {@code session.json} (or {@link SessionState#EMPTY})
	 */
	public GeOfferTracker(String account, SessionState restored, LongSupplier clock, Supplier<String> ids)
	{
		this.account = account;
		this.clock = clock;
		this.ids = ids;
		SessionState s = restored == null ? SessionState.EMPTY : restored;
		for (int i = 0; i < 8; i++)
		{
			TrackedSlot t = s.slot(i);
			slots[i] = t == null ? null : t.toBuilder().index(i).tick(-1).startTick(-1).restored(true).build();
		}
		long now = clock.getAsLong();
		sessionStart = s.getSessionStart() == null ? now : s.getSessionStart();
		sessionMs = s.getSessionStart() == null ? 0 : s.getSessionMs();
		seeded = s.isSeeded();
		freshSession = s.getSessionStart() == null;
		dirty = s.getSessionStart() == null;
	}

	public String account()
	{
		return account;
	}

	/**
	 * One GE event of this account (client thread).
	 *
	 * @param beforeLogin the event came before the login completed or at its tick: it happened while logged out
	 * @return what it did, or null when it was screened out
	 */
	public Result observe(GeEvent e, boolean beforeLogin)
	{
		return observe(e, beforeLogin, clock.getAsLong());
	}

	/** {@link #observe(GeEvent, boolean)} of an event that came at {@code now} (one that waited until it could be tracked). */
	public Result observe(GeEvent e, boolean beforeLogin, long now)
	{
		int i = e.getSlot();
		if (i < 0 || i >= 8)
		{
			return null;
		}
		TrackedSlot t = slots[i];
		if (e.isEmpty())
		{
			// at login the game sends every slot empty before the real offers: only a later empty is a collect
			if (beforeLogin || t == null)
			{
				return null;
			}
			cleared[i] = t;
			clearedAt[i] = now;
			slots[i] = null;
			dirty = true;
			return Result.nothing(null);
		}
		TrackedSlot gone = cleared[i];
		cleared[i] = null;
		if (t == null && gone != null && SameOrder.cameLate(clearedAt[i], now)
			&& (gone.sameAs(e) || (!gone.isDone() && gone.continuedBy(e, beforeLogin))))
		{
			// the slot was cleared by an empty the game sends around a world hop (or a login read too early), not by a
			// collect: the order sent again is the same one (a new order would start with nothing filled, or comes later)
			t = gone;
			slots[i] = gone;
			dirty = true;
			if (gone.sameAs(e) && !gone.isRestored())
			{
				slots[i] = gone.toBuilder().tick(e.getTick()).build();
				return Result.nothing(slots[i]);
			}
		}
		if (t != null && t.isRestored() && !beforeLogin && e.isStart())
		{
			// the login would have shown the slot's order: it was empty, and this one starts (the GE isn't read yet). It can look
			// just like the last session's, which had nothing filled either. (A GE that loads late shows that one here: with
			// nothing recorded of it, a new id costs nothing)
			t = null;
		}
		// the first look at the slot since the last session: whatever it shows happened while nobody watched
		beforeLogin |= t != null && t.isRestored();
		if (t != null && t.sameAs(e))
		{
			if (t.isRestored())
			{
				// nothing changed, if it is the same order: the journal can know better (it ended elsewhere, and the same
				// offer was placed again)
				TrackedSlot next = t.toBuilder().tick(e.getTick()).restored(false).unfilledAt(e.getFilledQty() == 0 ? Long.valueOf(now)
					: t.getUnfilledAt()).build();
				slots[i] = next;
				dirty = true;
				return next.getFilledQty() == 0 ? Result.nothing(next)
					: seen(next, true, now, next.isDone() ? OfferSeen.Start.OVER : startOf(next, OfferSeen.Start.RUNNING));
			}
			if (t.getTick() < 0 || e.getTick() > t.getTick())
			{
				slots[i] = t.toBuilder().tick(e.getTick()).build();
			}
			return null;
		}
		if (e.isRedundantBeforeCompletion())
		{
			return null;
		}
		boolean continues = t != null && t.continuedBy(e, beforeLogin);
		long prevFilled = continues ? t.getFilledQty() : 0;
		TrackedSlot.TrackedSlotBuilder b = TrackedSlot.builder().index(i).itemId(e.getItemId()).buy(e.isBuy())
			.totalQty(e.getTotalQty()).listedPrice(e.getListedPrice()).filledQty(e.getFilledQty()).spent(e.getSpent())
			.state(e.getState()).tick(e.getTick());
		Integer ticks;
		int startTick;
		if (continues)
		{
			b.id(t.getId()).createdAt(t.getCreatedAt()).firstSeenAt(t.getFirstSeenAt()).unfilledAt(t.getUnfilledAt());
			ticks = t.getTicksToFirstFill();
			startTick = t.getStartTick();
		}
		else
		{
			// a start seen live is when the order was placed. At a login it was placed shortly before; with nothing filled it is
			// as good as seen: no order known so far can be it (nothing is recorded before the first fill)
			b.id(ids.get()).createdAt(e.isStart() ? now : null).firstSeenAt(now);
			ticks = null;
			startTick = e.isStart() && !beforeLogin ? e.getTick() : -1;
		}
		if (ticks == null && prevFilled == 0 && e.getFilledQty() > 0 && !beforeLogin && startTick >= 0)
		{
			ticks = Math.max(0, e.getTick() - startTick);
		}
		b.ticksToFirstFill(ticks).startTick(startTick);
		// the slot's last fill or change, when it was seen happening
		b.lastActivityAt(beforeLogin ? null : Long.valueOf(now));
		TrackedSlot next = b.build();
		slots[i] = next;
		dirty = true;

		if (e.getFilledQty() == 0)
		{
			return continues || beforeLogin || !e.isStart() ? Result.nothing(next)
				: new Result(null, null, 0, 0, next, false, null, seen(next, false, now, OfferSeen.Start.PLACED).seen());
		}
		return seen(next, beforeLogin, now,
			startOf(next, continues || !beforeLogin || !e.isFinished() ? OfferSeen.Start.RUNNING : OfferSeen.Start.OVER));
	}

	private static OfferSeen.Start startOf(TrackedSlot t, OfferSeen.Start notPlaced)
	{
		return t.getCreatedAt() != null ? OfferSeen.Start.PLACED : notPlaced;
	}

	/** What the slot shows now, to record. */
	private Result seen(TrackedSlot next, boolean offline, long now, OfferSeen.Start start)
	{
		TradeRecord trade = TradeRecord.builder()
			.id(next.getId())
			.account(account)
			.itemId(next.getItemId())
			.buy(next.isBuy())
			.slot(next.getIndex())
			.offerPrice(next.getListedPrice() > 0 ? next.getListedPrice() : null)
			.totalQty(Math.max(next.getTotalQty(), next.getFilledQty()))
			.filledQty(next.getFilledQty())
			.spent(next.getSpent())
			.state(tradeState(next.getState()))
			.createdAt(Math.min(next.createdOrSeenAt(), now))
			.updatedAt(now)
			.ticksToFirstFill(next.getTicksToFirstFill())
			.source(SOURCE)
			.build();
		boolean completed = !offline
			&& (next.getState() == GrandExchangeOfferState.BOUGHT || next.getState() == GrandExchangeOfferState.SOLD);
		return new Result(trade, offline ? Quality.OFFLINE : Quality.LIVE, offline ? 0 : now, now, next, completed, start, null);
	}

	static TradeState tradeState(GrandExchangeOfferState s)
	{
		if (GeEvent.isActive(s))
		{
			return TradeState.ACTIVE;
		}
		return GeEvent.isCancelled(s) ? TradeState.CANCELLED : TradeState.COMPLETE;
	}

	// ------------------------------------------------------------------ slots

	public TrackedSlot slot(int i)
	{
		return i >= 0 && i < 8 ? slots[i] : null;
	}

	/**
	 * The order was recorded under another id (its first part was recorded elsewhere, or it isn't the order it was taken for):
	 * it has that id from now on.
	 */
	public boolean recordedAs(String id, RecordedAs as)
	{
		for (int i = 0; i < 8; i++)
		{
			if (slots[i] != null && slots[i].getId().equals(id))
			{
				TrackedSlot.TrackedSlotBuilder b = slots[i].toBuilder().id(as.getId());
				if (as.getAnotherSince() != null)
				{
					b.createdAt(null).unfilledAt(null).firstSeenAt(as.getAnotherSince()).ticksToFirstFill(null).startTick(-1);
				}
				slots[i] = b.build();
				dirty = true;
				return true;
			}
		}
		return false;
	}

	/** The 8 slots (null where no order is known). */
	public List<TrackedSlot> slots()
	{
		List<TrackedSlot> out = new ArrayList<>(8);
		Collections.addAll(out, slots);
		return Collections.unmodifiableList(out);
	}

	/**
	 * What the GE shows a few seconds after login ({@code emptyNow[i]}: slot {@code i} has no offer). A slot emptied
	 * while logged out (collected on mobile, another client) sends no event at login: its restored order is dropped
	 * here. It is remembered like a hop's empty: a GE read before it loaded (the offers come later) gives each order
	 * its id back when the game sends it.
	 *
	 * @return true when a slot was dropped
	 */
	public boolean loginSlots(boolean[] emptyNow)
	{
		if (emptyNow == null || emptyNow.length < 8)
		{
			return false;
		}
		boolean dropped = false;
		for (int i = 0; i < 8; i++)
		{
			if (emptyNow[i] && slots[i] != null)
			{
				cleared[i] = slots[i];
				clearedAt[i] = clock.getAsLong();
				slots[i] = null;
				dropped = true;
			}
		}
		if (dropped)
		{
			dirty = true;
			if (!anyActive() && countingSince != null)
			{
				tick(clock.getAsLong());
			}
		}
		return dropped;
	}

	private boolean anyActive()
	{
		for (TrackedSlot t : slots)
		{
			if (t != null && t.isActive())
			{
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ session

	public long sessionStart()
	{
		return sessionStart;
	}

	/** Time spent flipping in the session up to {@code nowMs} (counted while an offer is active and logged in). */
	public long sessionMs(long nowMs)
	{
		return sessionMs + (countingSince == null ? 0 : Math.max(0, nowMs - countingSince));
	}

	/** Every tick while logged in: counts session time while an offer is active (as 1.x did). */
	public void tick(long nowMs)
	{
		if (countingSince != null)
		{
			sessionMs += Math.max(0, nowMs - countingSince);
			countingSince = null;
		}
		if (anyActive())
		{
			countingSince = nowMs;
		}
	}

	/** Logout: the session stops counting. */
	public void stop(long nowMs)
	{
		tick(nowMs);
		countingSince = null;
		dirty = true;
	}

	/** "Reset session": a new session starts now. */
	public void resetSession(long nowMs)
	{
		sessionStart = nowMs;
		freshSession = false;
		sessionMs = 0;
		countingSince = anyActive() ? nowMs : null;
		dirty = true;
	}

	/** Undo of a reset: the session that was running before it (its start and the time it had counted). */
	public void restoreSession(long start, long counted, long nowMs)
	{
		sessionStart = start;
		freshSession = false;
		sessionMs = Math.max(0, counted);
		countingSince = anyActive() ? nowMs : null;
		dirty = true;
	}

	// ------------------------------------------------------------------ persistence

	public boolean isSeeded()
	{
		return seeded;
	}

	/**
	 * The v1 file's session, arriving after this tracker started (the account was upgraded at this login). Applied once,
	 * like {@link SessionState#seededFrom}, and only while this tracker's session is the one it started itself.
	 */
	public void seed(SessionState v1)
	{
		if (seeded)
		{
			return;
		}
		seeded = true;
		dirty = true;
		if (v1 == null)
		{
			return;
		}
		if (freshSession && v1.getSessionStart() != null && v1.getSessionStart() < sessionStart)
		{
			sessionStart = v1.getSessionStart();
			sessionMs += v1.getSessionMs();
			freshSession = false;
		}
	}

	public boolean isDirty()
	{
		return dirty;
	}

	/** What {@code session.json} keeps, as of now; clears the dirty mark. */
	public SessionState takeState()
	{
		return takeState(clock.getAsLong());
	}

	/** {@link #takeState()} of a tracker that watched until {@code at}: it is asked later, when the ledger thread gets to it. */
	public SessionState takeState(long at)
	{
		dirty = false;
		return state(at);
	}

	public SessionState state(long nowMs)
	{
		List<TrackedSlot> s = new ArrayList<>(8);
		for (TrackedSlot t : slots)
		{
			// watched until now: still nothing filled
			s.add(t != null && t.getFilledQty() == 0 && t.isActive() && !t.isRestored() ? t.toBuilder().unfilledAt(nowMs).build() : t);
		}
		return SessionState.builder()
			.slots(Collections.unmodifiableList(s))
			.sessionStart(sessionStart)
			.sessionMs(sessionMs(nowMs))
			.seeded(seeded)
			.savedAt(nowMs)
			.build();
	}
}
