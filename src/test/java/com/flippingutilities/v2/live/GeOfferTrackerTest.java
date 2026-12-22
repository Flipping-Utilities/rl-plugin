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

	static SessionState roundTrip(SessionState s)
	{
		JsonObject o = new JsonParser().parse(s.toJson().toString()).getAsJsonObject();
		return SessionState.read(o);
	}
}
