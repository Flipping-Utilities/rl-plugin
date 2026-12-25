package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ingame.FlipChatFormatter;
import com.flippingutilities.v2.live.GeOfferTracker;
import com.flippingutilities.v2.live.LedgerLiveProvider;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.TrackedSlot;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * A sale whose buy is recorded late never says that no buy was found: the slot, the chat line, the item's page and the review
 * say the same, and are right by themselves once the buy is there. A sale that really has none says so at once.
 */
public class WaitingBuyTest extends RecordingFixture
{
	private static final int ITEM = 100;
	/** Enough at stake for the review to ask about. */
	private static final int BUY = 100_000, SELL = 140_000;
	private static final String MISSING = "[Flip] Sold 10 Whip for 1.40M, missing buy: fix it in the sidebar";

	private final List<CompletableFuture<Void>> pulls = new ArrayList<>();
	private final List<String> chat = Collections.synchronizedList(new ArrayList<>());
	private LedgerLiveProvider live;
	private UnresolvedService review;
	private ItemPages pages;
	private int told;

	@After
	public void stopReview()
	{
		if (review != null)
		{
			review.close();
		}
	}

	private void sync()
	{
		c.rt.setOtherPcs(new V2Runtime.OtherPcs()
		{
			@Override
			public CompletableFuture<?> pull()
			{
				CompletableFuture<Void> f = new CompletableFuture<>();
				pulls.add(f);
				return f;
			}

			@Override
			public void push()
			{
			}
		});
	}

	/** Everything that shows a sale, over the client's runtime, as the plugin wires it. */
	private void show(Client on)
	{
		live = new LedgerLiveProvider(Runnable::run, now::get);
		live.setLedger(on.rt::snapshot);
		live.setBuysOnTheWay(on.rt::buysOnTheWay);
		live.setAccount(A, now.get(), null);
		live.addListener(new LiveSnapshotProvider.Listener()
		{
			@Override
			public void onSalesFinished(LiveSnapshot s, List<SaleResult> sales)
			{
				sales.forEach(x -> chat.add(FlipChatFormatter.flipText("Whip", x, null)));
			}
		});
		review = new UnresolvedService(on.rt.engine(), UnresolvedService.Options.builder().clock(now::get)
			.recipes(new RecipeIndex(() -> null)).buyMayCome(on.rt::buyMayCome).build());
		review.start();
		pages = new ItemPages(() -> on.rt, () -> ZoneOffset.UTC, new TradeEdits(() -> on.rt, () -> ZoneOffset.UTC), i -> "Whip", i -> false);
	}

	/** As LiveLoop: the slots after each change, and the sales that finished. */
	private synchronized void look()
	{
		if (game.plugin.tracker() == null)
		{
			return;
		}
		List<SnapshotBuilder.SlotInput> slots = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			TrackedSlot t = game.plugin.tracker().slot(i);
			slots.add(t == null ? null : SnapshotBuilder.SlotInput.builder().index(i).itemId(t.getItemId()).itemName("Whip").buy(t.isBuy())
				.phase(t.isDone() ? SlotView.Phase.DONE : SlotView.Phase.ACTIVE).listedPrice(t.getListedPrice()).filledQty(t.getFilledQty())
				.totalQty(t.getTotalQty()).spent(t.getSpent()).lastActivityAt(t.getLastActivityAt()).tradeId(t.getId()).build());
		}
		live.updateSlots(slots);
		for (; told < game.shown.size(); told++)
		{
			GeOfferTracker.Result r = game.shown.get(told);
			TradeRecord t = r.getTrade();
			if (t != null && !t.isBuy() && t.getState() != TradeState.ACTIVE && t.getFilledQty() > 0)
			{
				live.saleFinished(A, t.getId(), t.getItemId(), t.getFilledQty(), t.getSpent(), t.getUpdatedAt());
			}
		}
	}

	private String slot(int i)
	{
		look();
		SlotView v = live.current().slot(i);
		return v.getProfitIfFilled() == null ? v.getProfitUnknownReason() : String.valueOf(v.getProfitIfFilled());
	}

	private Map<HistoryKind, Integer> page()
	{
		ItemPageSnapshot.ItemPageSnapshotBuilder b = ItemPageSnapshot.builder().itemId(ITEM);
		ItemQuery q = ItemQuery.all(Period.ALL);
		pages.fill(b, Collections.singletonMap(A, "x"), ITEM, Collections.emptyMap(), q, Period.ALL.resolve(now.get(), ZoneOffset.UTC, 0, null), now.get());
		return b.build().getKindCounts();
	}

	/** Sales of the item the review asks about, as its counts have them. */
	private long asked()
	{
		UnresolvedService.View v;
		do
		{
			v = review.view();
			pause();
		}
		while (!v.isComplete() || v != review.view()); // the detectors are done with the last snapshot
		return review.suggestions(AccountScope.of(A), true).stream().filter(s -> s.getItemId() == ITEM && s.getUncovered() > 0).count();
	}

	private static void pause()
	{
		try
		{
			Thread.sleep(200);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
	}

	/** "1 not counted" of the session line and the Profit tab. */
	private int notCounted()
	{
		return c.rt.salesMissingBuys(A, now.get() - 86_400_000, Long.MAX_VALUE).join();
	}

	private void assertWaits(String what, int slot)
	{
		assertEquals(what, SnapshotBuilder.ON_ITS_WAY, slot(slot));
		assertEquals(what, Collections.emptyList(), chat);
		assertEquals(what, 0, asked());
		assertEquals(what, 0, (int) page().getOrDefault(HistoryKind.MISSING_BUY, 0));
		assertEquals(what, 0, notCounted());
	}

	/** 10 bought at 100,000 and sold at 140,000 with 2,800 tax each. */
	private void assertMade(int slot) throws Exception
	{
		await("chat " + chat, () ->
		{
			look();
			return !chat.isEmpty();
		});
		assertEquals("372000", slot(slot));
		assertEquals(Collections.singletonList("[Flip] Sold 10 Whip, made +372,000 (ROI 37.2%)"), chat);
		assertEquals(0, asked());
		assertEquals(Collections.singleton(HistoryKind.FLIP), page().keySet());
	}

	private void assertMissing(int slot)
	{
		assertEquals(SnapshotBuilder.MISSING_BUY, slot(slot));
		assertEquals(Collections.singletonList(MISSING), chat);
		assertEquals(1, asked());
		assertEquals(1, (int) page().get(HistoryKind.MISSING_BUY));
		assertEquals(1, notCounted());
	}

	/** The item was traded here before: the review only asks about a sale of what was ever bought. */
	private void tradedBefore() throws Exception
	{
		game.place(5, ITEM, true, 1, BUY);
		game.fill(5, 1);
		game.collect(5);
		game.place(5, ITEM, false, 1, SELL);
		game.fill(5, 1);
		game.collect(5);
		rest();
		look();
		assertEquals(1, chat.size());
		chat.clear();
	}

	private void buyAndSell()
	{
		game.place(0, ITEM, true, 10, BUY);
		game.fill(0, 10);
		game.collect(0);
		game.place(1, ITEM, false, 10, SELL);
		look();
		game.fill(1, 10);
		look();
	}

	// ------------------------------------------------------------------ nothing on its way

	@Test
	public void aSaleWithoutABuySaysSoAtOnce() throws Exception
	{
		begin(501);
		show(c);
		login();
		tradedBefore();
		game.place(1, ITEM, false, 10, SELL);
		game.fill(1, 10);
		c.rt.read(() -> null).join();
		assertMissing(1);
	}

	// ------------------------------------------------------------------ units of a running buy

	/** 1 of 97 bought, collected and sold while the rest is still wanted (the play-test's item 72). */
	@Test
	public void unitsOfARunningBuyAreThereWhenTheyAreOffered() throws Exception
	{
		begin(502);
		show(c);
		login();
		game.place(0, ITEM, true, 97, BUY);
		game.fill(0, 4);
		game.fill(0, 6);
		rest();
		assertUnits("no line per fill", 0, ITEM);
		assertTrue("the offer setup: these 10 can be offered", c.rt.buysOnTheWay(A).ofNextSale(ITEM, 10));
		assertFalse("but not 11", c.rt.buysOnTheWay(A).ofNextSale(ITEM, 11));
		game.place(1, ITEM, false, 10, SELL);
		c.rt.read(() -> null).join();
		assertUnits("once it is offered", 10, ITEM);
		assertEquals("372000", slot(1));
		game.fill(0, 7); // more comes in while it sells
		game.fill(0, 7);
		game.fill(1, 10);
		c.rt.read(() -> null).join();
		assertEquals("a trade and a fill line for the buy, the same for the sale", 4, lines(ITEM));
		look();
		assertEquals(Collections.singletonList("[Flip] Sold 10 Whip, made +372,000 (ROI 37.2%)"), chat);
		assertEquals(0, asked());
		assertEquals(1, (int) page().get(HistoryKind.FLIP));
		assertEquals(0, (int) page().getOrDefault(HistoryKind.MISSING_BUY, 0));
		// the next order gets what came in since
		game.place(2, ITEM, false, 14, SELL);
		c.rt.read(() -> null).join();
		assertUnits("both sides", 34, ITEM);
		assertEquals(6, lines(ITEM));
	}

	/** A sale that goes on for hours is recorded once an hour: what it sold since isn't a sale without a buy. */
	@Test
	public void aLongSaleShowsItsResultBetweenItsLines() throws Exception
	{
		begin(503);
		show(c);
		login();
		game.place(0, ITEM, true, 10, BUY);
		game.fill(0, 10);
		game.collect(0);
		game.place(1, ITEM, false, 10, SELL);
		game.fill(1, 3);
		now.addAndGet(3_700_000);
		c.rt.syncNow().join();
		assertUnits("the first 3", 13, ITEM);
		game.fill(1, 2);
		c.rt.read(() -> null).join();
		assertUnits("not yet", 13, ITEM);
		assertEquals("372000", slot(1));
	}

	/** Logged out with both orders running; at the login the sale is in the slot before the buy's. */
	@Test
	public void aSellOrderFirstSeenAtALogin() throws Exception
	{
		begin(504);
		show(c);
		login();
		game.place(1, ITEM, true, 97, BUY);
		rest();
		logout();
		now.addAndGet(3_600_000);
		game.fill(1, 10);
		game.place(0, ITEM, false, 10, SELL);
		game.fill(0, 2);
		login();
		assertUnits("the buy is recorded, the running sale isn't yet", 10, ITEM);
		assertEquals("372000", slot(0));
		game.fill(0, 8);
		c.rt.read(() -> null).join();
		assertMade(0);
	}

	// ------------------------------------------------------------------ a sync round

	@Test
	public void aBuyAndItsSaleDuringASyncRound() throws Exception
	{
		begin(505);
		show(c);
		sync();
		login();
		game.place(0, ITEM, true, 97, BUY); // still running when its units are offered
		game.fill(0, 10);
		game.place(1, ITEM, false, 10, SELL);
		look();
		assertWaits("offered", 1);
		game.fill(1, 10);
		rest();
		assertWaits("sold", 1);
		now.addAndGet(LONG);
		live.refresh();
		assertWaits("a long pull doesn't lose the chat line", 1);
		pulls.get(0).complete(null);
		rest();
		assertMade(1);
	}

	private static final long LONG = 90_000;

	/** Bought on the other PC, whose line comes long after this one stopped holding its own offers back. */
	@Test
	public void aBuyThatComesFromTheOtherPcAfterTheSaleIsRecorded() throws Exception
	{
		begin(506);
		show(c);
		sync();
		c.rt.otherPcsMs = 1;
		c.rt.buyWaits.lookMs = 1;
		login();
		await("recorded without the other PC's lines", () -> !c.rt.holdsOffers(A));
		tradedBefore();
		game.place(1, ITEM, false, 10, SELL);
		game.fill(1, 10);
		rest();
		assertUnits("recorded", 12, ITEM);
		assertWaits("the pull goes on", 1);
		assertEquals(1, (int) page().get(HistoryKind.BUY_COMING));
		long at = now.get() - 600_000;
		c.rt.engine().append(A, Arrays.asList(TradeRecord.builder().id("pc-b").account(A).itemId(ITEM).buy(true).slot(3)
			.offerPrice((long) BUY).totalQty(10).filledQty(10).spent(10L * BUY).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at)
			.source("plugin").build(), FillRecord.builder().tradeId("pc-b").seq(0).account(A).itemId(ITEM).buy(true).qty(10)
			.spent(10L * BUY).atMin(at).atMax(at).quality(Quality.LIVE).build())).join();
		pulls.get(0).complete(null);
		assertMade(1);
	}

	/** The site never answers: the sale doesn't wait for good. */
	@Test
	public void aPullThatNeverEnds() throws Exception
	{
		begin(507);
		show(c);
		sync();
		c.rt.otherPcsMs = 1;
		c.rt.buyWaits.maxMs = 1_500;
		login();
		await("recorded without the other PC's lines", () -> !c.rt.holdsOffers(A));
		tradedBefore();
		game.place(1, ITEM, false, 10, SELL);
		game.fill(1, 10);
		c.rt.read(() -> null).join();
		assertWaits("the pull goes on", 1);
		await("given up", () -> !c.rt.buysOnTheWay(A).isAll());
		live.refresh();
		assertMissing(1);
	}

	/** A sale from before the login had its time. */
	@Test
	public void anOldSaleWithoutABuyDoesntChangeWithEveryLogin() throws Exception
	{
		begin(508);
		show(c);
		login();
		tradedBefore();
		game.place(1, ITEM, false, 10, SELL);
		game.fill(1, 10);
		game.collect(1);
		rest();
		assertEquals(1, asked());
		logout();
		now.addAndGet(3_600_000);
		sync();
		login();
		assertTrue(c.rt.buysOnTheWay(A).isAll());
		assertEquals(1, asked());
		assertEquals(1, (int) page().get(HistoryKind.MISSING_BUY));
	}

	// ------------------------------------------------------------------ the ledger thread, an upgrade, a rebuild

	@Test
	public void aBuyAndItsSaleWhileTheLedgerThreadIsBusy() throws Exception
	{
		begin(509);
		show(c);
		login();
		CountDownLatch done = busy(c);
		buyAndSell();
		assertEquals(SnapshotBuilder.ON_ITS_WAY, slot(1));
		assertEquals(Collections.emptyList(), chat);
		done.countDown();
		c.rt.read(() -> null).join();
		assertMade(1);
	}

	@Test
	public void aBuyAndItsSaleDuringTheFirstUpgrade() throws Exception
	{
		name = seed(510, 10, A);
		game = new GameSim(A, now);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		c = clientWith(r -> r.holdMigrationForTest(gate));
		plugIn(c);
		show(c);
		game.login(name, true);
		await("the tracker", () ->
		{
			game.pump();
			game.ticks(1);
			return game.plugin.tracker() != null;
		});
		buyAndSell();
		assertWaits("during the upgrade", 1);
		now.addAndGet(LONG);
		live.refresh();
		assertWaits("a long upgrade doesn't lose the chat line", 1);
		gate.complete(null);
		awaitUpgraded(c, name);
		rest();
		assertMade(1);
	}

	@Test
	public void aBuyAndItsSaleDuringARebuild() throws Exception
	{
		begin(511);
		show(c);
		login();
		CompletableFuture<Void> in = new CompletableFuture<>();
		CountDownLatch go = new CountDownLatch(1);
		c.rt.beforeRebuildDoneForTest = h ->
		{
			in.complete(null);
			try
			{
				go.await();
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		};
		CompletableFuture<Boolean> rebuilt = c.rt.rebuild(A, MigrationMode.RECALC, null, null);
		rebuilt.whenComplete((v, e) -> in.completeExceptionally(e == null ? new AssertionError("not rebuilt: " + v) : e));
		in.join();
		buyAndSell();
		assertEquals(SnapshotBuilder.ON_ITS_WAY, slot(1));
		assertEquals(Collections.emptyList(), chat);
		go.countDown();
		assertTrue(rebuilt.join());
		rest();
		assertMade(1);
	}

	/** Another client writes the journal: the lines are in the inbox until it comes by. */
	@Test
	public void aBuyInTheInbox() throws Exception
	{
		begin(512);
		Client second = client();
		show(second);
		plugIn(second);
		login();
		assertTrue(c.rt.isWriter());
		buyAndSell();
		second.rt.read(() -> null).join();
		assertWaits("not journaled yet", 1);
		settle();
		assertMade(1);
	}

	/** Trade and fill lines of an item. */
	private int lines(int item)
	{
		int[] n = {0};
		c.rt.read(() ->
		{
			c.rt.profile().account(A).loadItem(item, e ->
			{
				if (e.getRecord() instanceof FillRecord || e.getRecord() instanceof TradeRecord)
				{
					n[0]++;
				}
			});
			return null;
		}).join();
		return n[0];
	}
}
