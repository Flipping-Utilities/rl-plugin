package com.flippingutilities.v2.live;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Before;
import org.junit.Test;

import static net.runelite.api.GrandExchangeOfferState.BOUGHT;
import static net.runelite.api.GrandExchangeOfferState.BUYING;
import static net.runelite.api.GrandExchangeOfferState.CANCELLED_BUY;
import static net.runelite.api.GrandExchangeOfferState.EMPTY;
import static net.runelite.api.GrandExchangeOfferState.SELLING;
import static net.runelite.api.GrandExchangeOfferState.SOLD;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The 2.0 GE pipeline (screening, ids, slots, limits, session), pure: no client. */
public class GeOfferTrackerTest
{
	static final String ACC = "1234567";
	static final int WHIP = 4151;
	static final int AGS = 11802;
	static final long T0 = 1_766_000_000_000L;

	final AtomicLong now = new AtomicLong(T0);
	final AtomicInteger seq = new AtomicInteger();
	GeOfferTracker tracker;
	int tick;

	@Before
	public void setUp()
	{
		tracker = tracker(SessionState.EMPTY);
	}

	GeOfferTracker tracker(SessionState s)
	{
		return new GeOfferTracker(ACC, s, now::get, () -> "id" + seq.incrementAndGet());
	}

	static GeEvent ev(int slot, GrandExchangeOfferState st, int item, long filled, long total, long price, long spent, int tick)
	{
		return new GeEvent(slot, item, st, filled, total, price, spent, tick);
	}

	GeEvent buy(int slot, GrandExchangeOfferState st, long filled, long total, long price)
	{
		return ev(slot, st, WHIP, filled, total, price, filled * price, ++tick);
	}

	GeOfferTracker.Result live(GeEvent e)
	{
		now.addAndGet(1_000);
		return tracker.observe(e, false);
	}

	/** Every event comes twice: the copy is screened out. */
	GeOfferTracker.Result twice(GeEvent e)
	{
		GeOfferTracker.Result r = live(e);
		assertNull("the duplicate is dropped", tracker.observe(new GeEvent(e.getSlot(), e.getItemId(), e.getState(),
			e.getFilledQty(), e.getTotalQty(), e.getListedPrice(), e.getSpent(), e.getTick()), false));
		return r;
	}

	@Test
	public void duplicatesAreDropped()
	{
		GeOfferTracker.Result start = twice(buy(0, BUYING, 0, 10, 1_000));
		assertNotNull(start);
		assertNull("nothing is journaled at 0 fill", start.getTrade());
		GeOfferTracker.Result fill = twice(buy(0, BUYING, 4, 10, 1_000));
		assertEquals(4, fill.getTrade().getFilledQty());
		assertEquals(Quality.LIVE, fill.getQuality());
	}

	@Test
	public void theStartMintsAnIdThatTheOrderKeeps()
	{
		GeOfferTracker.Result start = live(buy(0, BUYING, 0, 10, 1_000));
		String id = start.getSlot().getId();
		long placed = now.get();
		int startTick = tick;
		live(buy(0, BUYING, 3, 10, 1_000));
		int firstFillTick = tick;
		TradeRecord done = live(buy(0, BOUGHT, 10, 10, 1_000)).getTrade();
		assertEquals(id, done.getId());
		assertEquals("created when placed", placed, done.getCreatedAt());
		assertEquals(TradeState.COMPLETE, done.getState());
		assertEquals(Integer.valueOf(firstFillTick - startTick), done.getTicksToFirstFill());
		assertEquals(ACC, done.getAccount());
		assertEquals(Integer.valueOf(0), done.getSlot());
		assertEquals(Long.valueOf(1_000), done.getOfferPrice());
	}

	@Test
	public void aFirstSeenOrderMintsAnIdCreatedWhenSeen()
	{
		GeOfferTracker.Result r = live(buy(2, BUYING, 5, 10, 1_000));
		assertNotNull("a first-seen order with fills is recorded", r.getTrade());
		assertNull("its start wasn't seen", r.getSlot().getCreatedAt());
		assertEquals(now.get(), r.getTrade().getCreatedAt());
		assertNull(r.getTrade().getTicksToFirstFill());
		assertEquals(r.getTrade().getId(), live(buy(2, BUYING, 7, 10, 1_000)).getTrade().getId());
	}

	@Test
	public void cancelAndRelistWithTheSameItemQuantityAndPriceIsANewOrder()
	{
		String first = live(buy(1, BUYING, 0, 10, 1_000)).getSlot().getId();
		live(buy(1, BUYING, 3, 10, 1_000));
		GeOfferTracker.Result cancel = live(buy(1, CANCELLED_BUY, 3, 10, 1_000));
		TradeRecord cancelled = cancel.getTrade();
		assertEquals(first, cancelled.getId());
		assertEquals(TradeState.CANCELLED, cancelled.getState());
		assertFalse("a cancel isn't announced", cancel.isCompletedLive());
		GeOfferTracker.Result collect = live(ev(1, EMPTY, 0, 0, 0, 0, 0, ++tick));
		assertNotNull(collect);
		assertNull(tracker.slot(1));
		String second = live(buy(1, BUYING, 0, 10, 1_000)).getSlot().getId();
		assertNotEquals("the re-listed order never inherits the finished order's id", first, second);
		assertEquals(second, live(buy(1, BUYING, 3, 10, 1_000)).getTrade().getId());
	}

	@Test
	public void aFinishedOrderIsNeverContinued()
	{
		// a cancelled order waiting to be collected, restored after a restart; at login the slot holds a new order of
		// the same item, size and price (collected and re-listed on mobile meanwhile) that filled further
		GeOfferTracker.Result r = live(buy(3, BUYING, 0, 10, 1_000));
		live(buy(3, BUYING, 3, 10, 1_000));
		live(buy(3, CANCELLED_BUY, 3, 10, 1_000));
		String old = r.getSlot().getId();
		SessionState saved = roundTrip(tracker.takeState());
		GeOfferTracker.Result next = tracker(saved).observe(buy(3, BUYING, 5, 10, 1_000), true);
		assertNotEquals(old, next.getSlot().getId());
		assertEquals(next.getSlot().getId(), next.getTrade().getId());
		GeOfferTracker.Result liveRelist = live(ev(3, BUYING, WHIP, 4, 10, 1_000, 4_000, tick += 10));
		assertNotEquals("live too (a collect missed)", old, liveRelist.getTrade().getId());
		GeOfferTracker.Result sold = tracker(saved).observe(ev(3, SELLING, WHIP, 2, 10, 1_200, 2_400, ++tick), true);
		assertNotEquals("another side is another order", old, sold.getSlot().getId());
	}

	@Test
	public void theLoginBurstIsOfflineAndItsEmptiesAreDropped()
	{
		live(buy(0, BUYING, 0, 10, 1_000));
		live(buy(0, BUYING, 2, 10, 1_000));
		String id = tracker.slot(0).getId();
		tracker.stop(now.get());
		tracker = tracker(roundTrip(tracker.takeState()));
		now.addAndGet(3_600_000);
		// the game sends every slot empty before the real offers
		for (int i = 0; i < 8; i++)
		{
			assertNull(tracker.observe(ev(i, EMPTY, 0, 0, 0, 0, 0, 1), true));
		}
		assertNotNull("the empties before login don't clear the restored slot", tracker.slot(0));
		GeOfferTracker.Result r = tracker.observe(buy(0, BUYING, 6, 10, 1_000), true);
		assertEquals(id, r.getTrade().getId());
		assertEquals(Quality.OFFLINE, r.getQuality());
		assertEquals("dated by the runtime from the last logout", 0, r.getAtMin());
		assertNull("unknown time: no slot activity", r.getSlot().getLastActivityAt());
		assertFalse(r.isCompletedLive());
		assertNull("the copy", tracker.observe(buy(0, BUYING, 6, 10, 1_000), true));
		// the client repeats every slot at a world hop: duplicates of what the slots show
		assertNull(tracker.observe(buy(0, BUYING, 6, 10, 1_000), false));
	}

	@Test
	public void anOrderFirstSeenFinishedAtLoginIsOnlyTracked()
	{
		GeOfferTracker.Result r = tracker.observe(ev(4, SOLD, AGS, 1, 1, 15_000_000, 15_000_000, 1), true);
		assertNotNull(r);
		assertNull("it may be journaled already", r.getTrade());
		assertTrue(tracker.slot(4).isDone());
		assertNull(tracker.observe(ev(4, SOLD, AGS, 1, 1, 15_000_000, 15_000_000, 2), false));
		GeOfferTracker.Result liveSale = live(ev(5, SOLD, AGS, 1, 1, 15_000_000, 15_000_000, ++tick));
		assertNotNull("one finishing live is recorded", liveSale.getTrade());
		assertTrue(liveSale.isCompletedLive());
	}

	@Test
	public void restoredIdsSurviveARestart()
	{
		live(ev(6, SELLING, AGS, 0, 3, 15_100_000, 0, ++tick));
		live(ev(6, SELLING, AGS, 1, 3, 15_100_000, 15_100_000, ++tick));
		String id = tracker.slot(6).getId();
		long createdAt = tracker.slot(6).getCreatedAt();
		SessionState saved = roundTrip(tracker.takeState());
		GeOfferTracker after = tracker(saved);
		assertEquals(id, after.slot(6).getId());
		assertNull("the restored copy is a duplicate", after.observe(ev(6, SELLING, AGS, 1, 3, 15_100_000, 15_100_000, 1), true));
		GeOfferTracker.Result r = after.observe(ev(6, SOLD, AGS, 3, 3, 15_100_000, 45_300_000, 2), false);
		assertEquals(id, r.getTrade().getId());
		assertEquals(createdAt, r.getTrade().getCreatedAt());
		assertTrue(r.isCompletedLive());
	}

	@Test
	public void aCollectClearsTheSlot()
	{
		live(buy(7, BUYING, 0, 1, 1_000));
		live(buy(7, BOUGHT, 1, 1, 1_000));
		assertTrue(tracker.slot(7).isDone());
		GeOfferTracker.Result r = live(ev(7, EMPTY, 0, 0, 0, 0, 0, ++tick));
		assertNotNull(r);
		assertNull(r.getSlot());
		assertNull(tracker.slot(7));
		assertNull("a second empty is nothing", live(ev(7, EMPTY, 0, 0, 0, 0, 0, ++tick)));
	}

	@Test
	public void theRedundantEventBeforeCompletionIsDropped()
	{
		live(buy(0, BUYING, 0, 5, 100));
		assertNull(live(buy(0, BUYING, 5, 5, 100)));
		GeOfferTracker.Result r = live(buy(0, BOUGHT, 5, 5, 100));
		assertEquals(TradeState.COMPLETE, r.getTrade().getState());
		assertTrue(r.isCompletedLive());
	}

	@Test
	public void limitsCountBuysInAFourHourWindow()
	{
		live(buy(0, BUYING, 0, 100, 10));
		live(buy(0, BUYING, 30, 100, 10));
		long windowStart = now.get();
		live(buy(0, BUYING, 70, 100, 10));
		live(ev(1, SELLING, WHIP, 5, 10, 12, 60, ++tick));
		Map<Integer, LimitWindow> l = tracker.limits(now.get());
		assertEquals(1, l.size());
		assertEquals(70, l.get(WHIP).getUsed());
		assertEquals(windowStart + GeOfferTracker.LIMIT_WINDOW_MS, l.get(WHIP).getResetAt());
		// offline fills count too (at login)
		GeOfferTracker.Result r = tracker.observe(buy(0, BUYING, 90, 100, 10), true);
		assertEquals(Quality.OFFLINE, r.getQuality());
		assertEquals(90, tracker.limits(now.get()).get(WHIP).getUsed());
		// a restart keeps the window, and it ends after 4 hours
		GeOfferTracker after = tracker(roundTrip(tracker.takeState()));
		assertEquals(90, after.limits(now.get()).get(WHIP).getUsed());
		assertTrue(after.limits(windowStart + GeOfferTracker.LIMIT_WINDOW_MS).isEmpty());
		// the next buy after the window starts a new one
		now.set(windowStart + GeOfferTracker.LIMIT_WINDOW_MS + 1);
		tracker.observe(buy(0, BOUGHT, 100, 100, 10), false);
		assertEquals(10, tracker.limits(now.get()).get(WHIP).getUsed());
		assertNull("expired windows aren't restored", tracker(SessionState.builder().limits(java.util.Collections.singletonMap(AGS,
			new LimitWindow(1, now.get() - 1))).build()).limits(0).get(AGS));
	}

	@Test
	public void sessionTimeCountsWhileAnOfferIsActive()
	{
		assertEquals("a session starts at the first login", T0, tracker.sessionStart());
		assertTrue("its start is saved", tracker.isDirty());
		tracker.tick(T0 + 10_000);
		assertEquals("nothing active: not flipping", 0, tracker.sessionMs(T0 + 20_000));
		now.set(T0 + 20_000);
		tracker.observe(buy(0, BUYING, 0, 10, 100), false);
		tracker.tick(T0 + 20_000);
		tracker.tick(T0 + 80_000);
		assertEquals(60_000, tracker.sessionMs(T0 + 80_000));
		assertEquals(70_000, tracker.sessionMs(T0 + 90_000));
		tracker.stop(T0 + 90_000);
		assertEquals(70_000, tracker.sessionMs(T0 + 500_000));
		SessionState saved = roundTrip(tracker.takeState());
		assertEquals(Long.valueOf(T0), saved.getSessionStart());
		assertEquals(70_000, saved.getSessionMs());
		now.set(T0 + 1_000_000);
		GeOfferTracker after = tracker(saved);
		assertEquals("the session goes on after a restart", T0, after.sessionStart());
		after.tick(T0 + 1_000_000);
		after.tick(T0 + 1_030_000);
		assertEquals("the restored slot is still active", 100_000, after.sessionMs(T0 + 1_030_000));
		after.resetSession(T0 + 1_030_000);
		assertEquals(T0 + 1_030_000, after.sessionStart());
		assertEquals(5_000, after.sessionMs(T0 + 1_035_000));

		// undo of the reset (sidebar): the previous start and the time it had counted come back, and it goes on
		after.takeState();
		after.restoreSession(T0, 100_000, T0 + 1_035_000);
		assertTrue(after.isDirty());
		assertEquals(T0, after.sessionStart());
		assertEquals(105_000, after.sessionMs(T0 + 1_040_000));
		assertEquals(Long.valueOf(T0), after.takeState().getSessionStart());
	}

	@Test
	public void aFillRacingACancelKeepsTheId()
	{
		String id = live(buy(0, BUYING, 0, 10, 100)).getSlot().getId();
		live(buy(0, CANCELLED_BUY, 2, 10, 100));
		GeOfferTracker.Result raced = live(ev(0, BUYING, WHIP, 3, 10, 100, 300, tick + 1));
		tick++;
		assertEquals(id, raced.getTrade().getId());
		assertEquals(id, live(buy(0, CANCELLED_BUY, 3, 10, 100)).getTrade().getId());
	}

	@Test
	public void sessionStateIgnoresWhatItCantRead()
	{
		JsonObject o = new JsonParser().parse("{\"lastLogoutAt\":5,\"slots\":[{\"id\":\"a\"},7,null],\"limits\":{\"x\":[1]},"
			+ "\"sessionStart\":\"soon\"}").getAsJsonObject();
		SessionState s = SessionState.read(o);
		assertNull(s.slot(0));
		assertTrue(s.getLimits().isEmpty());
		assertNull(s.getSessionStart());
		s.writeTo(o);
		assertEquals("the runtime's keys are kept", 5, o.get("lastLogoutAt").getAsLong());
	}

	@Test
	public void seedingFromTheV1FileHappensOnce()
	{
		SessionState v1 = SessionState.builder().sessionStart(T0 - 5_000).sessionMs(4_000)
			.limits(java.util.Collections.singletonMap(WHIP, new LimitWindow(5, T0 + 1_000))).build();
		SessionState seeded = SessionState.EMPTY.seededFrom(v1);
		assertTrue(seeded.isSeeded());
		assertEquals(Long.valueOf(T0 - 5_000), seeded.getSessionStart());
		assertEquals(5, seeded.getLimits().get(WHIP).getUsed());
		SessionState later = roundTrip(seeded.toBuilder().sessionStart(T0).limits(java.util.Collections.emptyMap()).build());
		assertEquals("seeded once", later, later.seededFrom(v1));
	}

	/** The account was upgraded at this login: the v1 seed comes after the tracker started. */
	@Test
	public void aLateSeedBringsTheV1LimitsAndSessionOnce()
	{
		live(buy(0, BUYING, 0, 10, 1_000));
		live(buy(0, BUYING, 3, 10, 1_000));
		assertFalse(tracker.isSeeded());
		SessionState v1 = SessionState.builder().sessionStart(T0 - 60_000).sessionMs(4_000)
			.limits(new java.util.TreeMap<>(java.util.Map.of(WHIP, new LimitWindow(50, now.get() + 1_000), AGS,
				new LimitWindow(2, now.get() + 1_000), 561, new LimitWindow(9, now.get() - 1)))).build();
		tracker.seed(v1);
		assertTrue(tracker.isSeeded());
		assertTrue(tracker.isDirty());
		assertEquals("its own window wins", 3, tracker.limits(now.get()).get(WHIP).getUsed());
		assertEquals(2, tracker.limits(now.get()).get(AGS).getUsed());
		assertNull("an expired window is dropped", tracker.limits(now.get()).get(561));
		assertEquals("the session this tracker started gives way to the v1 one", T0 - 60_000, tracker.sessionStart());
		assertTrue(tracker.sessionMs(now.get()) >= 4_000);

		tracker.seed(SessionState.builder().sessionStart(T0 - 999_000).build());
		assertEquals("once", T0 - 60_000, tracker.sessionStart());

		// a restored session (not one the tracker started) is kept
		GeOfferTracker restored = tracker(SessionState.builder().sessionStart(T0 - 1_000).build());
		restored.seed(v1);
		assertEquals(T0 - 1_000, restored.sessionStart());
		assertEquals(2, restored.limits(now.get()).get(AGS).getUsed());
	}

	/**
	 * Review: a world hop sends every slot empty while the game isn't logged in, then every slot again. The caller
	 * passes those empties as before login (dropped); should one get through as a collect, the order sent again takes
	 * its id back: a finished uncollected order is never journaled twice, an active one that filled meanwhile goes on.
	 */
	@Test
	public void aWorldHopNeverJournalsAnOrderTwice()
	{
		String bought = live(buy(0, BUYING, 0, 100, 10)).getSlot().getId();
		assertNotNull(live(buy(0, BOUGHT, 100, 100, 10)).getTrade());
		String active = live(ev(1, SELLING, AGS, 0, 3, 15_000_000, 0, ++tick)).getSlot().getId();
		live(ev(1, SELLING, AGS, 1, 3, 15_000_000, 15_000_000, ++tick));
		assertEquals(100, tracker.limits(now.get()).get(WHIP).getUsed());

		// the caller's screening: a hop's empties come as before login, and change nothing
		for (int i = 0; i < 8; i++)
		{
			assertNull(tracker.observe(ev(i, EMPTY, 0, 0, 0, 0, 0, ++tick), true));
		}
		assertNull("the order sent again is a repeat", live(buy(0, BOUGHT, 100, 100, 10)));
		assertEquals(bought, tracker.slot(0).getId());

		// the backstop: empties taken for collects, then the slots sent again
		for (int i = 0; i < 8; i++)
		{
			live(ev(i, EMPTY, 0, 0, 0, 0, 0, tick));
		}
		assertNull(tracker.slot(0));
		GeOfferTracker.Result again = live(buy(0, BOUGHT, 100, 100, 10));
		assertNull("not journaled again", again.getTrade());
		assertFalse("not announced again", again.isCompletedLive());
		assertEquals(bought, tracker.slot(0).getId());
		GeOfferTracker.Result more = live(ev(1, SELLING, AGS, 2, 3, 15_000_000, 30_000_000, ++tick));
		assertEquals("an active order that filled during the hop keeps its id", active, more.getTrade().getId());
		assertEquals(100, tracker.limits(now.get()).get(WHIP).getUsed());

		// a real collect, then a new identical order: a new id
		live(ev(0, EMPTY, 0, 0, 0, 0, 0, ++tick));
		String next = live(buy(0, BUYING, 0, 100, 10)).getSlot().getId();
		assertNotEquals(bought, next);
		assertEquals(next, live(buy(0, BOUGHT, 100, 100, 10)).getTrade().getId());
		assertEquals(200, tracker.limits(now.get()).get(WHIP).getUsed());
	}

	/**
	 * Review: an order cancelled while logged out and listed again at another price (same item and size, more filled)
	 * is another order: it doesn't take over the old id (the old order's units would be lost).
	 */
	@Test
	public void anOrderListedAgainAtAnotherPriceIsANewOrder()
	{
		String old = live(buy(2, BUYING, 0, 100, 10)).getSlot().getId();
		live(buy(2, BUYING, 50, 100, 10));
		tracker.stop(now.get());
		tracker = tracker(roundTrip(tracker.takeState()));
		GeOfferTracker.Result r = tracker.observe(ev(2, BUYING, WHIP, 60, 100, 11, 660, 1), true);
		assertNotEquals(old, r.getTrade().getId());
		assertEquals(60, r.getTrade().getFilledQty());
		assertEquals(Long.valueOf(11), r.getTrade().getOfferPrice());
		// an unknown price (a slot kept by an earlier build) still continues
		assertTrue(TrackedSlot.builder().itemId(WHIP).buy(true).totalQty(100).filledQty(50).spent(500)
			.state(BUYING).build().continuedBy(ev(2, BUYING, WHIP, 60, 100, 11, 660, 2)));
	}

	/**
	 * Review: a slot emptied while logged out (collected on mobile) sends no event at login. The login read drops its
	 * order, so the session stops counting; read before the GE loaded, the order gets its id back when it comes.
	 */
	@Test
	public void theLoginReadDropsSlotsEmptiedWhileLoggedOut()
	{
		String id0 = live(buy(0, BUYING, 0, 10, 100)).getSlot().getId();
		String id3 = live(ev(3, SELLING, AGS, 0, 1, 15_000_000, 0, ++tick)).getSlot().getId();
		tracker.stop(now.get());
		tracker = tracker(roundTrip(tracker.takeState()));
		now.addAndGet(3_600_000);
		long login = now.get();
		tracker.tick(login);
		boolean[] empty = new boolean[8];
		java.util.Arrays.fill(empty, true);
		empty[3] = false;
		assertTrue(tracker.loginSlots(empty));
		assertNull("collected elsewhere", tracker.slot(0));
		assertEquals(id3, tracker.slot(3).getId());
		assertFalse("nothing more to drop", tracker.loginSlots(empty));
		assertTrue(tracker.isDirty());

		// only the sell is active now; once it's gone too, the session stops counting
		empty[3] = true;
		tracker.tick(login + 10_000);
		assertTrue(tracker.loginSlots(empty));
		long counted = tracker.sessionMs(login + 10_000);
		tracker.tick(login + 60_000);
		assertEquals("no live offer: no session time", counted, tracker.sessionMs(login + 60_000));

		// the GE wasn't loaded yet: the order comes later and takes its id back
		GeOfferTracker.Result back = tracker.observe(ev(3, SELLING, AGS, 0, 1, 15_000_000, 0, ++tick), false);
		assertEquals(id3, back.getSlot().getId());
		assertNull(back.getTrade());
		assertNull(tracker.observe(buy(0, BUYING, 0, 10, 101), false).getTrade());
		assertNotEquals("another order in a slot emptied for real gets a new id", id0, tracker.slot(0).getId());
		assertFalse("no read, nothing dropped", tracker.loginSlots(null));
	}

	/** The tracker stamps each state it gives: the newer of two copies of an account's session wins. */
	@Test
	public void theNewerSessionCopyWins()
	{
		SessionState first = tracker.takeState();
		assertEquals(now.get(), first.getSavedAt());
		now.addAndGet(5_000);
		SessionState second = roundTrip(tracker.takeState());
		assertEquals(now.get(), second.getSavedAt());
		assertTrue(second == second.newerOf(first));
		assertTrue(second == first.newerOf(second));
		assertTrue("a tie keeps the one asked", first == first.newerOf(first.toBuilder().build()));
		assertTrue("an earlier build's file (no time) loses", second == SessionState.EMPTY.newerOf(second));
	}

	static SessionState roundTrip(SessionState s)
	{
		JsonObject o = new JsonParser().parse(s.toJson().toString()).getAsJsonObject();
		return SessionState.read(o);
	}
}
