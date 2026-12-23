package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.GeImportSource;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The GE history screen's source over a running ledger: the tab's entries are marked tracked by a multiset match
 * against the account's trades, the ticked untracked ones are written once (source "import"), and importing again, or
 * the same tab opened again, adds nothing.
 */
public class GeHistoryImporterTest extends MultiClientFixture
{
	/** Prices no fuzzed trade has, so the tab starts untracked. */
	private static final List<GeHistoryImporter.Entry> TAB = Arrays.asList(
		new GeHistoryImporter.Entry(4151, true, 1, 1_500_001),
		new GeHistoryImporter.Entry(4151, true, 1, 1_500_001),
		new GeHistoryImporter.Entry(560, false, 100, 201));

	private static long imported(Client c, String hash)
	{
		return c.rt.recentTrades(hash, 0).join().stream().filter(t -> V2Runtime.SOURCE_IMPORT.equals(t.getSource())).count();
	}

	@Test
	public void untrackedEntriesAreWrittenOnceAndThenShowAsTracked() throws Exception
	{
		String name = seed(331, 5, "9331");
		Client c = client();
		awaitUpgraded(c, name);
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> "Item " + id, now::get);
		assertNull("nothing before the tab is opened", importer.tab());

		importer.captured("9331", name, TAB);
		GeImportSource.Snapshot s = importer.tab();
		assertNull(s.getUnavailable());
		assertEquals(name, s.getAccountName());
		assertEquals(3, s.untracked());
		assertEquals("Item 4151", s.getRows().get(0).getItemName());

		// one of the two whips ticked, and the runes
		ActionResult r = importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 2)));
		assertTrue(r.getMessage(), r.isOk());
		assertEquals(2, imported(c, "9331"));
		c.rt.read(() -> null).join();
		List<Boolean> tracked = importer.tab().getRows().stream().map(GeImportSource.Row::isTracked).collect(Collectors.toList());
		assertEquals("the first copy of the whip is the tracked one", Arrays.asList(true, false, true), tracked);

		// a double click: nothing twice
		assertFalse(importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 2))).isOk());
		assertEquals(2, imported(c, "9331"));

		// the same history opened again (new ids): the tracked ones still match by content, only the second whip is left
		importer.captured("9331", name, TAB);
		GeImportSource.Snapshot again = importer.tab();
		assertEquals(1, again.untracked());
		assertNotEquals("each opening is its own tab", s.getTabId(), again.getTabId());
		assertFalse("the old snapshot's indexes aren't applied to the new tab",
			importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 1, 2))).isOk());
		assertEquals(2, imported(c, "9331"));
		assertTrue(importer.importRows(again.getTabId(), new HashSet<>(Arrays.asList(0, 1, 2))).isOk());
		assertEquals(3, imported(c, "9331"));
		c.rt.read(() -> null).join();
		assertEquals(0, importer.tab().untracked());
	}

	@Test
	public void anAccountNotRecordedHereCantImport() throws Exception
	{
		Client c = client();
		c.rt.ready().join();
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> null, now::get);
		importer.captured("nobody", "Nobody", TAB);
		GeImportSource.Snapshot s = importer.tab();
		assertNotNull(s.getUnavailable());
		assertEquals("Item 560", s.getRows().get(2).getItemName());
		assertFalse(importer.importRows(s.getTabId(), Collections.singleton(0)).isOk());

		GeHistoryImporter off = new GeHistoryImporter(() -> null, id -> null, now::get);
		off.captured("9331", "Somebody", TAB);
		assertNotNull(off.tab().getUnavailable());
		assertFalse(off.importRows(off.tab().getTabId(), Collections.singleton(0)).isOk());
	}

	private static final int ITEM = 30_001;

	private static TradeRecord done(String id, int item, boolean buy, long qty, long price, long at)
	{
		return TradeRecord.builder().id(id).itemId(item).buy(buy).slot(1).offerPrice(price).totalQty(qty).filledQty(qty)
			.spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
	}

	private static TradeRecord find(Client c, String hash, java.util.function.Predicate<TradeRecord> p)
	{
		return c.rt.recentTrades(hash, 0).join().stream().filter(p).findFirst().orElse(null);
	}

	/** Bought on mobile, sold with the plugin on: the buy gets a time before the sale it paid for, so the flip counts. */
	@Test
	public void anImportedBuyFundsTheSaleAboveItInTheTab() throws Exception
	{
		String hash = "9341";
		String name = seed(341, 0, hash);
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(hash, name, now.get());
		long before = now.addAndGet(60_000);
		c.rt.observe(hash, done("older", 4151, true, 1, 1_500_001, before), before, before, Quality.LIVE);
		long sold = now.addAndGet(3_600_000);
		c.rt.observe(hash, done("sale", ITEM, false, 10, 200, sold), sold, sold, Quality.LIVE);
		c.rt.read(() -> null).join();
		long profit = c.rt.engine().totals(before, now.get() + 1, Collections.singleton(hash)).join().getTotal().getProfit();
		assertEquals("no buy yet", 0, profit);

		now.addAndGet(3_600_000);
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> null, now::get);
		importer.captured(hash, name, Arrays.asList(new GeHistoryImporter.Entry(560, true, 5, 7),
			new GeHistoryImporter.Entry(ITEM, false, 10, 200), new GeHistoryImporter.Entry(ITEM, true, 10, 150),
			new GeHistoryImporter.Entry(4151, true, 1, 1_500_001)));
		GeImportSource.Snapshot s = importer.tab();
		assertEquals(2, s.untracked());
		assertTrue(importer.importRows(s.getTabId(), new HashSet<>(Arrays.asList(0, 2))).isOk());
		c.rt.read(() -> null).join();
		TradeRecord buy = find(c, hash, t -> t.getItemId() == ITEM && t.isBuy());
		assertTrue("between its neighbours", buy.getUpdatedAt() < sold && buy.getUpdatedAt() >= before);
		assertEquals("no earlier than the entry below it", before, buy.getCreatedAt());
		assertTrue("the newest: just before the tab was read", find(c, hash, t -> t.getItemId() == 560).getUpdatedAt() > sold);
		profit = c.rt.engine().totals(before, now.get() + 1, Collections.singleton(hash)).join().getTotal().getProfit();
		assertTrue("10 bought at 150, sold at 200: " + profit, profit > 400 && profit <= 500);
	}

	/**
	 * An order 2.0 saw 4 units of ended and was collected while logged out: closed with those 4. Its entry in the tab
	 * completes that trade; it isn't a second one, and the 4 units count once.
	 */
	@Test
	public void theEntryOfAnOrderThatEndedUnseenCompletesIt() throws Exception
	{
		String hash = "9342";
		String name = seed(342, 0, hash);
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(hash, name, now.get());
		long at = now.addAndGet(60_000);
		c.rt.observe(hash, TradeRecord.builder().id("half").itemId(ITEM).buy(true).slot(2).offerPrice(100L).totalQty(10).filledQty(4)
			.spent(400).state(TradeState.ACTIVE).createdAt(at).updatedAt(at).source("plugin").build(), at, at, Quality.LIVE);
		c.rt.onLogout(hash);
		c.rt.read(() -> null).join();
		now.addAndGet(3_600_000);
		c.rt.onLogin(hash, name, now.get());
		// the GE shows something else in slot 2: the order ended elsewhere
		c.rt.onLoginSlots(hash, Collections.singletonList(new com.flippingutilities.v2.storage.fills.SlotSnapshot(2, 560, true, 5, 0, 0,
			false, false)), now.get());
		c.rt.read(() -> null).join();
		assertEquals(4, find(c, hash, t -> t.getId().equals("half")).getFilledQty());

		now.addAndGet(60_000);
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> null, now::get);
		importer.captured(hash, name, Collections.singletonList(new GeHistoryImporter.Entry(ITEM, true, 10, 99)));
		assertTrue(importer.importRows(importer.tab().getTabId(), Collections.singleton(0)).isOk());
		c.rt.read(() -> null).join();
		TradeRecord t = find(c, hash, x -> x.getItemId() == ITEM);
		assertEquals("half", t.getId());
		assertEquals(10, t.getFilledQty());
		assertEquals(990, t.getSpent());
		assertEquals(TradeState.COMPLETE, t.getState());
		assertNull("it isn't unseen any more", t.getExtra());
		assertEquals("no second trade", 0, imported(c, hash));
		assertEquals(Long.valueOf(10), filled(c.rt, hash).get("half"));
		assertEquals(10, c.rt.snapshot().position(hash, ITEM).getHeldQty());
		assertEquals("tracked now", 0, importer.tab().untracked());
		assertFalse("once", importer.importRows(importer.tab().getTabId(), Collections.singleton(0)).isOk());
	}

	/** Taxed sales show a total: the exact proceeds are kept, not a rounded price times the quantity. */
	@Test
	public void theExactTotalOfAnEntryIsKept() throws Exception
	{
		String hash = "9343";
		String name = seed(343, 0, hash);
		Client c = client();
		awaitUpgraded(c, name);
		GeHistoryImporter importer = new GeHistoryImporter(() -> c.rt, id -> null, now::get);
		importer.captured(hash, name, Collections.singletonList(new GeHistoryImporter.Entry(ITEM, false, 3, 33, 100)));
		assertTrue(importer.importRows(importer.tab().getTabId(), Collections.singleton(0)).isOk());
		assertEquals(100, find(c, hash, t -> t.getItemId() == ITEM).getSpent());
		assertEquals("and it shows as tracked", 0, importer.tab().untracked());
	}
}
