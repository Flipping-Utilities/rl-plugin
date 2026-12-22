package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.ChipResolver;
import com.flippingutilities.v2.ingame.HudRenderer;
import com.flippingutilities.v2.ingame.OfferContext;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.live.GeEvent;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.LedgerLiveProvider;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.TrackedSlot;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import com.flippingutilities.v2.ui.model.WatchRow;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The Trade tab of an upgraded account, wired as the plugin does (GE tracker, runtime, live provider, sidebar source):
 * its 1.x file is frozen, so everything it shows comes from what 2.0 recorded, after a restart too. The account's
 * display name never equals its hash here, so a source that mixes the two up shows nothing.
 */
public class TradeTabTest extends MultiClientFixture
{
	static final String HASH = "9101";
	/** Items 1.x never had in this file. */
	static final int WHIP = 30_001, RUNE = 30_002, OLD = 30_003;
	static final long HOUR = 3_600_000L;
	static final AccountScope SCOPE = AccountScope.of(HASH);

	@Before
	public void noon()
	{
		// well within one day and month
		now.set(Instant.parse("2026-12-16T12:00:00Z").toEpochMilli());
	}

	/** One client's live surfaces, wired as V2Integration, LiveLoop and SidebarV2 do. */
	final class Surfaces implements LedgerSidebarSource.Host
	{
		final Client c;
		final LedgerLiveProvider live = new LedgerLiveProvider(Runnable::run, now::get);
		final LedgerSidebarSource source;
		final AtomicInteger ids = new AtomicInteger();
		GeOfferTracker tracker;
		int tick = 100;

		Surfaces(Client c)
		{
			this.c = c;
			live.setLimits(c.rt::recentBuys, id -> 70);
			live.setLedger(c.rt::snapshot);
			live.setOldSales(c.rt::oldSales);
			source = new LedgerSidebarSource(() -> c.rt, this, live, new AccountDirectory(() -> c.rt), id -> "Name " + id);
		}

		void login(String name)
		{
			c.rt.onLogin(HASH, name, now.get());
			tracker = new GeOfferTracker(HASH, c.rt.loadSession(HASH).join(), now::get, () -> c.n + "-t" + ids.incrementAndGet());
			push();
		}

		void event(int slot, int item, GrandExchangeOfferState state, long filled, long total, long price)
		{
			GeOfferTracker.Result r = tracker.observe(new GeEvent(slot, item, state, filled, total, price, filled * price, ++tick), false);
			if (r != null && r.getTrade() != null)
			{
				c.rt.observe(HASH, r.getTrade(), r.getAtMin(), r.getAtMax(), r.getQuality());
			}
			push();
		}

		/** As LiveLoop.trackerChanged and the runtime listener do. */
		void push()
		{
			c.rt.read(() -> null).join();
			live.setAccount(tracker.account(), tracker.sessionStart(), () -> tracker.sessionMs(now.get()));
			List<SnapshotBuilder.SlotInput> slots = new ArrayList<>();
			for (TrackedSlot t : tracker.slots())
			{
				slots.add(t == null ? null : SnapshotBuilder.SlotInput.builder().index(t.getIndex()).itemId(t.getItemId())
					.itemName("Name " + t.getItemId()).buy(t.isBuy()).phase(t.isActive() ? SlotView.Phase.ACTIVE : SlotView.Phase.DONE)
					.listedPrice(t.getListedPrice()).filledQty(t.getFilledQty()).totalQty(t.getTotalQty()).spent(t.getSpent())
					.lastActivityAt(t.getLastActivityAt()).tradeId(t.getId()).build());
			}
			live.updateSlots(slots);
			live.ledgerChanged();
		}

		TradeSnapshot trade(AccountScope scope)
		{
			return source.trade(scope, now.get());
		}

		WatchRow row(AccountScope scope, int item)
		{
			return trade(scope).getWatchlist().stream().filter(r -> r.getItemId() == item).findFirst().orElse(null);
		}

		long today()
		{
			return trade(SCOPE).getSession().getToday();
		}

		@Override
		public int buyLimit(int itemId)
		{
			return itemId == OLD ? 0 : 70;
		}

		@Override
		public Long hiddenBefore(String accountId)
		{
			return null;
		}

		@Override
		public ZoneId zone()
		{
			return ZoneOffset.UTC;
		}

		@Override
		public boolean whatsNewSeen()
		{
			return true;
		}
	}

	/** 1.x keeps a session until "Reset session", and so does 2.0: months later its profit still counts every sale. */
	@Test
	public void aSessionOlderThanTheHotWindowCountsItsOldSales() throws Exception
	{
		String name = seed(390, 0, HASH);
		Client c = client();
		awaitUpgraded(c, name);
		trade(c, "b0", RUNE, true, 10, 1_000);
		trade(c, "s0", RUNE, false, 10, 7_000); // the same month, before the session
		Surfaces s = new Surfaces(c);
		s.login(name);
		c.rt.saveSession(HASH, s.tracker.takeState());
		trade(c, "b1", RUNE, true, 10, 1_000);
		trade(c, "s1", RUNE, false, 10, 2_000);
		long soldAt = trade(c, "s1x", WHIP, false, 1, 5_000); // no buy: not counted
		s.push();
		s.c.rt.read(() -> null).join();
		int flips = s.live.current().getSession().getFlips();
		assertTrue("the session of the 1.x file goes on: " + flips, flips >= 1);
		long first = s.live.current().getSession().getProfit();
		assertTrue(first > 0);
		assertSession(s, first, flips, 1);
		quit(c);

		now.addAndGet(100L * 86_400_000);
		Client d = client();
		Surfaces later = new Surfaces(d);
		later.login(name);
		assertSession(later, first, flips, LedgerEngine.SOME);
		trade(d, "b2", RUNE, true, 10, 1_000);
		trade(d, "s2", RUNE, false, 10, 2_000);
		long both = later.source.profit(SCOPE, Period.of(Period.Kind.SESSION), now.get()).getProfit();
		assertTrue(both > first);
		assertSession(later, both, flips + 1, LedgerEngine.SOME);

		// another computer's sale of back then arrives: the old month changes under the session
		TradeRecord late = TradeRecord.builder().id("s1y").account(HASH).itemId(WHIP).buy(false).slot(2).offerPrice(5_000L).totalQty(1)
			.filledQty(1).spent(5_000).state(TradeState.COMPLETE).createdAt(soldAt).updatedAt(soldAt).source("plugin").build();
		FillRecord fill = FillRecord.builder().tradeId("s1y").seq(0).account(HASH).itemId(WHIP).buy(false).qty(1).spent(5_000)
			.atMin(soldAt).atMax(soldAt).quality(Quality.LIVE).build();
		d.rt.engine().append(HASH, Arrays.asList(late, fill)).join();
		assertSession(later, both, flips + 1, LedgerEngine.SOME);
		// and one with its buy: the profit follows
		TradeRecord buy = late.toBuilder().id("b1z").itemId(OLD).buy(true).spent(1_000).offerPrice(1_000L).build();
		TradeRecord sell = late.toBuilder().id("s1z").itemId(OLD).build();
		d.rt.engine().append(HASH, Arrays.asList(buy, fill.toBuilder().tradeId("b1z").itemId(OLD).buy(true).spent(1_000).build(), sell,
			fill.toBuilder().tradeId("s1z").itemId(OLD).build())).join();
		assertSession(later, both + 3_900, flips + 2, LedgerEngine.SOME);

		// a new session counts its own sales one by one
		now.addAndGet(HOUR);
		later.tracker.resetSession(now.get());
		assertSession(later, 0, 0, 0);
		trade(d, "s3", WHIP, false, 1, 5_000);
		assertSession(later, 0, 0, 1);
		close(d);
		Client e = client();
		awaitUpgraded(e, name);
		Surfaces again = new Surfaces(e);
		again.login(name);
		again.live.setAccount(HASH, now.get() - HOUR / 2, () -> 0);
		again.c.rt.read(() -> null).join();
		assertEquals("after a restart too", 1, again.trade(SCOPE).getSession().getMissingBuys());
	}

	private void assertSession(Surfaces s, long profit, int flips, int missing)
	{
		s.push();
		s.c.rt.read(() -> null).join(); // the old part was asked for on the ledger's thread
		com.flippingutilities.v2.live.SessionTotals t = s.live.current().getSession();
		assertEquals("strip and HUD", profit, t.getProfit());
		assertEquals("flips", flips, t.getFlips());
		assertEquals("missing buys", missing, s.trade(SCOPE).getSession().getMissingBuys());
		assertEquals("the Profit tab's Session", profit, s.source.profit(SCOPE, Period.of(Period.Kind.SESSION), now.get()).getProfit());
	}

	Client start(String name) throws Exception
	{
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(HASH, name, now.get());
		c.rt.read(() -> null).join();
		return c;
	}

	void quit(Client c)
	{
		c.rt.onLogout(HASH);
		c.rt.read(() -> null).join();
		close(c);
	}

	long trade(Client c, String id, int item, boolean buy, long qty, long price)
	{
		long at = now.addAndGet(60_000);
		TradeRecord t = TradeRecord.builder().id(id).itemId(item).buy(buy).slot(1).offerPrice(price).totalQty(qty).filledQty(qty)
			.spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
		c.rt.observe(HASH, t, at, at, Quality.LIVE);
		c.rt.read(() -> null).join();
		return at;
	}

	// ------------------------------------------------------------------ the logged-in account's own view

	@Test
	public void theLoggedInAccountsSlotsAndHoldingsShowInItsOwnScope() throws Exception
	{
		String name = seed(311, 0, HASH);
		assertFalse(name.equals(HASH));
		Client c = client();
		awaitUpgraded(c, name);
		Surfaces s = new Surfaces(c);
		s.login(name);
		now.addAndGet(HOUR);
		s.event(0, WHIP, GrandExchangeOfferState.BUYING, 0, 5, 1_000);
		s.event(0, WHIP, GrandExchangeOfferState.BOUGHT, 5, 5, 1_000);
		now.addAndGet(HOUR);
		s.event(0, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0);
		s.event(0, WHIP, GrandExchangeOfferState.SELLING, 0, 2, 1_500);
		s.event(0, WHIP, GrandExchangeOfferState.SOLD, 2, 2, 1_500);
		s.event(0, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0);
		s.event(1, RUNE, GrandExchangeOfferState.BUYING, 0, 10, 200);
		settle();
		s.push();

		for (AccountScope scope : new AccountScope[]{SCOPE, AccountScope.ALL})
		{
			TradeSnapshot t = s.trade(scope);
			assertTrue("live", t.isLive());
			assertEquals(1, t.activeSlots());
			assertEquals(RUNE, t.getSlots().get(1).getItemId());
			WatchRow whip = s.row(scope, WHIP);
			assertEquals(3, whip.getHeld());
			assertEquals(Integer.valueOf(5), whip.getLimitUsed());
			assertEquals(3, s.source.item(scope, WHIP, new ItemQuery(Period.ALL, null, 1), now.get()).getHeld());

			long session = s.source.profit(scope, Period.of(Period.Kind.SESSION), now.get()).getProfit();
			assertTrue("2 whips flipped: " + session, session > 900);
			assertEquals("the strip and the Session period agree", session, t.getSession().getSessionProfit());
			assertEquals(s.live.current().getSession().getProfit(), session);
			assertNotNull("gp/h", t.getSession().getGpPerHour());
			assertEquals(t.getSession().getGpPerHour(), s.source.profit(scope, Period.of(Period.Kind.SESSION), now.get()).getGpPerHour());
		}
		TradeSnapshot other = s.trade(AccountScope.of("222"));
		assertFalse("another account", other.isLive());
		assertEquals(0, other.activeSlots());
	}

	/** A renamed account keeps its id, so its view stays live; only its name changes. */
	@Test
	public void aRenamedAccountStaysLive() throws Exception
	{
		String name = seed(312, 0, HASH);
		Client c = client();
		awaitUpgraded(c, name);
		Surfaces s = new Surfaces(c);
		s.login(name);
		s.event(1, RUNE, GrandExchangeOfferState.BUYING, 0, 10, 200);
		assertTrue(c.rt.renamed(HASH, name, "New Name").join());
		s.event(1, RUNE, GrandExchangeOfferState.BUYING, 4, 10, 200);
		assertTrue(s.trade(SCOPE).isLive());
		assertEquals(1, s.trade(SCOPE).activeSlots());
		List<AccountRef> accounts = s.source.accounts();
		assertEquals(1, accounts.size());
		assertEquals(HASH, accounts.get(0).getId());
		assertEquals("New Name", accounts.get(0).getDisplayName());
		assertTrue(accounts.get(0).isLoggedIn());
	}

	/** The offer chips, the slot overlay and the session HUD read the same snapshot, by the account's id. */
	@Test
	public void theInGameSurfacesShowTheLoggedInAccount() throws Exception
	{
		String name = seed(313, 0, HASH);
		Client c = client();
		awaitUpgraded(c, name);
		Surfaces s = new Surfaces(c);
		s.login(name);
		now.addAndGet(HOUR);
		s.event(0, WHIP, GrandExchangeOfferState.BUYING, 0, 5, 1_000);
		s.event(0, WHIP, GrandExchangeOfferState.BOUGHT, 5, 5, 1_000);
		s.event(0, 0, GrandExchangeOfferState.EMPTY, 0, 0, 0);
		now.addAndGet(HOUR);
		s.event(0, WHIP, GrandExchangeOfferState.SELLING, 0, 3, 1_500);
		s.event(0, WHIP, GrandExchangeOfferState.SELLING, 2, 3, 1_500);
		// a partial fill is journaled within the hour, or at logout: as after a relog
		c.rt.saveSession(HASH, s.tracker.takeState());
		c.rt.onLogout(HASH);
		c.rt.read(() -> null).join();
		settle();
		s.login(name);
		LiveSnapshot snap = s.live.current();

		OfferContext setup = OfferContext.builder().itemId(WHIP).itemName("Whip").buy(false).geLimit(70).nowMs(now.get()).slot(3).build();
		ChipResolver.Settings settings = ChipResolver.Settings.builder().build();
		assertEquals("held chip", 3, ChipResolver.value(snap, setup, settings, Option.HELD, "+0", true));
		assertEquals("last buy chip", 1_000, ChipResolver.value(snap, setup, settings, Option.LAST_BUY, "+0", false));
		assertEquals("last sell chip", 1_500, ChipResolver.value(snap, setup, settings, Option.LAST_SELL, "+0", false));
		assertEquals("limit chip", 65, ChipResolver.value(snap, setup, settings, Option.REMAINING_LIMIT, "+0", true));
		assertTrue("break-even chip", ChipResolver.value(snap, setup, settings, Option.BREAK_EVEN, "+0", false) > 1_000);

		SlotView slot = snap.slot(0);
		assertEquals(WHIP, slot.getItemId());
		assertEquals(2, slot.getFilledQty());
		assertNotNull("the slot overlay's profit needs the account's lots and sales", slot.getProfitIfFilled());

		assertEquals(1, HudRenderer.counts(snap, now.get(), HOUR).values().stream().mapToInt(Integer::intValue).sum());
		assertTrue("the HUD's session profit: " + snap.getSession().getProfit(), snap.getSession().getProfit() > 900);
	}

	// ------------------------------------------------------------------ after a restart

	@Test
	public void theDaysTradesAreThereAfterARestart() throws Exception
	{
		String name = seed(301, 10, HASH);
		Client first = start(name);
		trade(first, "whip-b", WHIP, true, 10, 1_000);
		long soldAt = trade(first, "whip-s", WHIP, false, 10, 1_500);
		// a sale without a buy: no flip, but it traded
		trade(first, "rune-s", RUNE, false, 5, 200);
		quit(first);

		now.addAndGet(HOUR);
		Client again = start(name);
		Surfaces s = new Surfaces(again);
		long profit = s.source.profit(SCOPE, Period.TODAY, now.get()).getProfit();
		assertTrue("10 whips bought at 1,000 and sold at 1,500: " + profit, profit > 4_000);
		assertEquals("Today as on the Profit tab", profit, s.today());
		List<WatchRow> list = s.trade(SCOPE).getWatchlist();
		assertEquals("newest first", RUNE, list.get(0).getItemId());
		WatchRow whip = list.get(1);
		assertEquals(WHIP, whip.getItemId());
		assertEquals("Name " + WHIP, whip.getItemName());
		assertEquals(Long.valueOf(profit), whip.getLastFlipProfit());
		assertEquals(Long.valueOf(soldAt), whip.getLastFlipAt());
		assertNull("not a flip", s.row(SCOPE, RUNE).getLastFlipProfit());

		// and it goes on from there
		trade(again, "whip-b2", WHIP, true, 1, 1_000);
		trade(again, "whip-s2", WHIP, false, 1, 900);
		assertEquals(s.source.profit(SCOPE, Period.TODAY, now.get()).getProfit(), s.today());
		assertTrue("the loss counts", s.today() < profit);
		assertTrue(s.row(SCOPE, WHIP).getLastFlipProfit() < 0);

		now.addAndGet(24 * HOUR);
		assertEquals("a new day", 0, s.today());
	}

	/** The engine keeps two months in memory: an item last flipped before still shows its last flip and its place. */
	@Test
	public void anItemNotTradedForMonthsKeepsItsLastFlip() throws Exception
	{
		String name = seed(302, 0, HASH);
		Client first = start(name);
		trade(first, "old-b", OLD, true, 10, 1_000);
		long soldAt = trade(first, "old-s", OLD, false, 10, 1_500);
		quit(first);

		now.addAndGet(90 * 24 * HOUR);
		Client again = start(name);
		trade(again, "whip-b", WHIP, true, 1, 1_000);
		Surfaces s = new Surfaces(again);
		assertEquals("after what traded since", WHIP, s.trade(SCOPE).getWatchlist().get(0).getItemId());
		assertEquals("nothing of it bought lately: its limit still shows", Integer.valueOf(70), s.row(SCOPE, WHIP).getLimit());
		assertNull("not known", s.row(SCOPE, OLD).getLimit());
		WatchRow old = s.row(SCOPE, OLD);
		assertNotNull("listed", old);
		assertEquals(Long.valueOf(soldAt), old.getLastFlipAt());
		assertTrue(old.getLastFlipProfit() > 4_000);
	}

	/** Another client's trades, followed from its journal lines. */
	@Test
	public void aFollowerShowsThemToo() throws Exception
	{
		String name = seed(303, 10, HASH);
		Client writer = start(name);
		Client follower = client();
		trade(writer, "whip-b", WHIP, true, 10, 1_000);
		trade(writer, "whip-s", WHIP, false, 10, 1_500);
		settle();
		Surfaces s = new Surfaces(follower);
		assertEquals(s.source.profit(SCOPE, Period.TODAY, now.get()).getProfit(), s.today());
		assertTrue(s.today() > 4_000);
		assertEquals(WHIP, s.trade(SCOPE).getWatchlist().get(0).getItemId());
	}

	/** A session older than the hot window: its first month counts too, where only the month of a sale is known. */
	@Test
	public void aSaleWithoutABuyInAnOldSessionsFirstMonthIsNoticed() throws Exception
	{
		String name = seed(395, 0, HASH);
		Client c = client();
		awaitUpgraded(c, name);
		Surfaces s = new Surfaces(c);
		s.login(name);
		s.tracker.resetSession(now.get());
		long start = now.get();
		c.rt.saveSession(HASH, s.tracker.takeState());
		trade(c, "s1x", WHIP, false, 1, 5_000);
		assertEquals(1, c.rt.engine().salesMissingBuys(HASH, start).join().intValue());
		quit(c);
		now.addAndGet(100L * 86_400_000);
		Client d = client();
		d.rt.read(() -> null).join();
		assertEquals(com.flippingutilities.v2.ledger.LedgerEngine.SOME, d.rt.engine().salesMissingBuys(HASH, start).join().intValue());
		assertEquals("a session started since", 0, d.rt.engine().salesMissingBuys(HASH, now.get()).join().intValue());
	}
}
