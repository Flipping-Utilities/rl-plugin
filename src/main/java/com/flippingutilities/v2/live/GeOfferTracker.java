package com.flippingutilities.v2.live;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;
import net.runelite.api.GrandExchangeOfferState;

/**
 * The 2.0 GE pipeline for one logged-in account: screens the game's offer events, gives each GE order its trade id,
 * and keeps what the live surfaces need per slot (last activity), the buy-limit windows and the session. It replaces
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
 * price, fills never going back). A finished order is never continued: the next order in its slot gets a new id even with the same
 * item, quantity and price (1.x gave it the old one, which merged two orders). The slots and their ids are restored
 * from {@code session.json} after a restart; the fill coalescer's continuation of the active trade in a slot is the
 * backstop when they aren't (a lost file, another client's order).
 * <p>
 * <b>Offline</b>: events before the login completes, or at its tick, happened while logged out at an unknown time:
 * {@link Quality#OFFLINE}, no slot activity time, the runtime dates the fills from the last logout. An order first seen
 * already finished at login is only tracked: it may be journaled already (the game repeats uncollected orders), as 1.x
 * did.
 * <p>
 * Pure and single-threaded (the client thread): no client calls, no IO. Clock and ids are injected for tests.
 */
public final class GeOfferTracker
{
	/** GE buy limits reset 4 hours after the first buy of a window. */
	public static final long LIMIT_WINDOW_MS = 4 * 3600_000L;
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
	}

	private final String account;
	private final LongSupplier clock;
	private final Supplier<String> ids;
	private final TrackedSlot[] slots = new TrackedSlot[8];
	/** The order an empty event (or the login read) last cleared from each slot, until the slot's next order. */
	private final TrackedSlot[] cleared = new TrackedSlot[8];
	private final Map<Integer, LimitWindow> limits = new HashMap<>();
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
			slots[i] = t == null ? null : t.toBuilder().index(i).tick(-1).startTick(-1).build();
		}
		long now = clock.getAsLong();
		for (Map.Entry<Integer, LimitWindow> e : s.getLimits().entrySet())
		{
			if (e.getValue().getResetAt() > now)
			{
				limits.put(e.getKey(), e.getValue());
			}
		}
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
		int i = e.getSlot();
		if (i < 0 || i >= 8)
		{
			return null;
		}
		long now = clock.getAsLong();
		TrackedSlot t = slots[i];
		if (e.isEmpty())
		{
			// at login the game sends every slot empty before the real offers: only a later empty is a collect
			if (beforeLogin || t == null)
			{
				return null;
			}
			cleared[i] = t;
			slots[i] = null;
			dirty = true;
			return new Result(null, null, 0, 0, null, false);
		}
		TrackedSlot gone = cleared[i];
		cleared[i] = null;
		if (t == null && gone != null && (gone.sameAs(e) || gone.continuedBy(e)))
		{
			// the slot was cleared by an empty the game sends around a world hop (or a login read too early), not by a
			// collect: the order sent again is the same one (a new order would start with nothing filled)
			t = gone;
			slots[i] = gone;
			dirty = true;
			if (gone.sameAs(e))
			{
				slots[i] = gone.toBuilder().tick(e.getTick()).build();
				return new Result(null, null, 0, 0, slots[i], false);
			}
		}
		if (t != null && t.sameAs(e))
		{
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
		boolean continues = t != null && t.continuedBy(e);
		long prevFilled = continues ? t.getFilledQty() : 0;
		TrackedSlot.TrackedSlotBuilder b = TrackedSlot.builder().index(i).itemId(e.getItemId()).buy(e.isBuy())
			.totalQty(e.getTotalQty()).listedPrice(e.getListedPrice()).filledQty(e.getFilledQty()).spent(e.getSpent())
			.state(e.getState()).tick(e.getTick());
		Integer ticks;
		int startTick;
		if (continues)
		{
			b.id(t.getId()).createdAt(t.getCreatedAt()).firstSeenAt(t.getFirstSeenAt());
			ticks = t.getTicksToFirstFill();
			startTick = t.getStartTick();
		}
		else
		{
			// a start seen live is when the order was placed; otherwise the order was placed while nobody watched
			b.id(ids.get()).createdAt(e.isStart() && !beforeLogin ? now : null).firstSeenAt(now);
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

		boolean record = e.getFilledQty() > 0 && (continues || !beforeLogin || !e.isFinished());
		if (!record)
		{
			return new Result(null, null, 0, 0, next, false);
		}
		if (next.isBuy() && e.getFilledQty() > prevFilled)
		{
			addToLimit(next.getItemId(), e.getFilledQty() - prevFilled, now);
		}
		TradeRecord trade = TradeRecord.builder()
			.id(next.getId())
			.account(account)
			.itemId(next.getItemId())
			.buy(next.isBuy())
			.slot(i)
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
		boolean completed = !beforeLogin && (e.getState() == GrandExchangeOfferState.BOUGHT || e.getState() == GrandExchangeOfferState.SOLD);
		return new Result(trade, beforeLogin ? Quality.OFFLINE : Quality.LIVE, beforeLogin ? 0 : now, now, next, completed);
	}

	static TradeState tradeState(GrandExchangeOfferState s)
	{
		if (GeEvent.isActive(s))
		{
			return TradeState.ACTIVE;
		}
		return GeEvent.isCancelled(s) ? TradeState.CANCELLED : TradeState.COMPLETE;
	}

	// ------------------------------------------------------------------ limits

	/** 1.x's rule: a window starts with the first buy after the previous one ended, and lasts 4 hours. */
	private void addToLimit(int itemId, long units, long now)
	{
		LimitWindow w = limits.get(itemId);
		if (w == null || now >= w.getResetAt())
		{
			w = new LimitWindow(units, now + LIMIT_WINDOW_MS);
		}
		else
		{
			w = new LimitWindow(w.getUsed() + units, w.getResetAt());
		}
		limits.put(itemId, w);
	}

	/** Windows still running at {@code nowMs}, by item. */
	public Map<Integer, LimitWindow> limits(long nowMs)
	{
		Map<Integer, LimitWindow> out = new TreeMap<>();
		for (Map.Entry<Integer, LimitWindow> e : limits.entrySet())
		{
			if (e.getValue().getResetAt() > nowMs)
			{
				out.put(e.getKey(), e.getValue());
			}
		}
		return Collections.unmodifiableMap(out);
	}

	// ------------------------------------------------------------------ slots

	public TrackedSlot slot(int i)
	{
		return i >= 0 && i < 8 ? slots[i] : null;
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
	 * The upgrade's v1 limits and session, arriving after this tracker started (the account was upgraded at this
	 * login). Applied once, like {@link SessionState#seededFrom}: the tracker's own limit windows win, and the v1
	 * session is taken only while this tracker's session is the one it started itself.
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
		long now = clock.getAsLong();
		for (Map.Entry<Integer, LimitWindow> e : v1.getLimits().entrySet())
		{
			if (e.getValue().getResetAt() > now)
			{
				limits.putIfAbsent(e.getKey(), e.getValue());
			}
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
		dirty = false;
		return state(clock.getAsLong());
	}

	public SessionState state(long nowMs)
	{
		List<TrackedSlot> s = new ArrayList<>(8);
		Collections.addAll(s, slots);
		return SessionState.builder()
			.slots(Collections.unmodifiableList(s))
			.limits(limits(nowMs))
			.sessionStart(sessionStart)
			.sessionMs(sessionMs(nowMs))
			.seeded(seeded)
			.savedAt(nowMs)
			.build();
	}
}
