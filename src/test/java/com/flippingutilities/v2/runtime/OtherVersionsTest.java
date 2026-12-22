package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 2.0 clients next to RuneLite clients that don't run 2.0 on the same profile (docs/v2/multi-client.md, "Other
 * plugin versions"): the Plugin Hub release and an earlier 2.0 beta in Classic mode save the v1 files themselves, whole,
 * from the copy they loaded. 2.0 never writes them (WP1: frozen at the upgrade); it imports what they save.
 */
public class OtherVersionsTest extends MultiClientFixture
{
	static final String A = "5001";

	/** Latest trade line of each id (deleted ones included). */
	static Map<String, TradeRecord> trades(V2Runtime r, String hash)
	{
		Map<String, TradeRecord> out = new HashMap<>();
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return out;
	}

	void importNow(Client w)
	{
		w.rt.checkV1Soon();
		w.rt.syncNow().join();
	}

	static boolean held(V2Runtime r)
	{
		return r.notices().stream().anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.DELETIONS_PENDING);
	}

	/** Units journaled for an order 1.x recorded, over every id its snapshots had. */
	static long units(Map<String, Long> filled, V1ClientSim.Order o)
	{
		long sum = 0;
		for (String id : o.uuids)
		{
			sum += filled.getOrDefault(id, 0L);
		}
		return sum;
	}

	/** Live trades (not deleted) among the ids of an order. */
	static int liveTrades(Map<String, TradeRecord> trades, V1ClientSim.Order o)
	{
		int n = 0;
		for (String id : o.uuids)
		{
			TradeRecord t = trades.get(id);
			if (t != null && !t.isDeleted())
			{
				n++;
			}
		}
		return n;
	}

	@Test
	public void anOrderTheReleaseSavesTwiceIsImportedOnce() throws Exception
	{
		String name = seed(31, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		V1ClientSim rel = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		rel.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = rel.place(1333, true, 10, 9_000, 4, now.get());
		rel.save();
		importNow(w);
		now.addAndGet(10_000);
		rel.snapshot(o, 6, now.get());
		rel.logout();
		importNow(w);
		w.rt.tickNow().join();
		importNow(w);

		assertEquals("two snapshots, two uuids", 2, o.uuids.size());
		assertEquals("the order's units, once", 10, units(filled(w.rt, A), o));
		assertEquals("one trade", 1, liveTrades(trades(w.rt, A), o));
		assertFalse("the replaced snapshot isn't a deletion", held(w.rt));
	}

	@Test
	public void aStaleClassicCopyHoldsNoDeletions() throws Exception
	{
		String name = seed(32, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client f = client();
		// the Classic client's copy never has the 2.0 follower's trade (the v1 file is frozen)
		V1ClientSim classic = new V1ClientSim("classic", V1ClientSim.Flavour.CLASSIC, root, GSON);
		f.rt.onLogin(A, name, now.get());
		settle();
		now.addAndGet(10_000);
		f.rt.observe(A, trade("x1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		f.rt.onLogout(A);
		f.rt.read(() -> null).join();
		settle();
		w.rt.tickNow().join();
		assertFalse("frozen: 2.0 doesn't write the v1 file", v1Offers(root.resolve(name + ".json")).contains("x1"));

		// its sidebar shows the account: 1.x saves the copy it loaded, which never had x1
		classic.view(name);
		classic.save();
		importNow(w);
		settle();
		assertFalse("a copy without 2.0's trades isn't a deletion", held(w.rt));
		w.rt.tickNow().join();
		assertFalse("still not written back", v1Offers(root.resolve(name + ".json")).contains("x1"));
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("x1"));
	}

	/** The trade an order's first snapshot started (the id 2.0 journals it under). */
	static TradeRecord tradeOf(Map<String, TradeRecord> trades, V1ClientSim.Order o)
	{
		return trades.get(o.uuids.iterator().next());
	}

	@Test
	public void anOrderReplacedInItsSlotIsClosedNotHeld() throws Exception
	{
		String name = seed(33, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		V1ClientSim rel = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		rel.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order a = rel.place(1333, true, 10, 9_000, 4, now.get());
		rel.save();
		importNow(w);
		// the order ends where this client doesn't see it (collected on mobile); the next buy of the item in its slot
		// makes the release drop its open snapshot from the file (HistoryManager.deletePreviousOffersForTrade)
		a.complete = true;
		now.addAndGet(10_000);
		V1ClientSim.Order b = rel.place(1333, true, 5, 9_100, 5, now.get());
		assertEquals("same slot", a.slot, b.slot);
		rel.save();
		importNow(w);

		assertFalse("not a deletion", held(w.rt));
		Map<String, TradeRecord> t = trades(w.rt, A);
		assertEquals("closed as cancelled", TradeState.CANCELLED, tradeOf(t, a).getState());
		assertFalse(tradeOf(t, a).isDeleted());
		assertEquals("its fills stay", 4, units(filled(w.rt, A), a));
		assertEquals(5, units(filled(w.rt, A), b));
		assertFalse("frozen: not written back", v1Offers(root.resolve(name + ".json")).contains(a.uuids.iterator().next()));
	}

	@Test
	public void aLikeOrderStartedLaterIsAnotherTrade() throws Exception
	{
		String name = seed(34, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		V1ClientSim rel = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		rel.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order a = rel.place(1333, true, 10, 9_000, 2, now.get());
		rel.save();
		importNow(w);
		a.complete = true; // ended elsewhere, as above
		now.addAndGet(10_000);
		// the same item, side and size in the same slot, more filled: only its start tells it from a continuation
		V1ClientSim.Order b = rel.place(1333, true, 10, 9_000, 7, now.get());
		assertEquals(a.slot, b.slot);
		rel.save();
		importNow(w);

		Map<String, Long> f = filled(w.rt, A);
		assertEquals("the first order keeps its own units", 2, units(f, a));
		assertEquals("the second is a trade of its own", 7, units(f, b));
		assertEquals(1, liveTrades(trades(w.rt, A), b));
		assertFalse(held(w.rt));
	}

	@Test
	public void aConfirmedAccountsClassicSaveIsImportedAtOnce() throws Exception
	{
		String name = seed(35, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		assertEquals(1, (int) w.rt.confirm(A).join());
		V1ClientSim classic = new V1ClientSim("classic", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = classic.place(1333, false, 6, 9_000, 6, now.get());
		classic.logout();
		importNow(w); // the writer's 2 s check, not a login or a restart

		assertEquals("2.0 shows what the Classic client recorded", 6, units(filled(w.rt, A), o));
	}

	@Test
	public void theFileIsNotWrittenWhenTheTwoPointOPlayerLeaves() throws Exception
	{
		String name = seed(36, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client f = client();
		f.rt.onLogin(A, name, now.get());
		settle();
		now.addAndGet(10_000);
		f.rt.observe(A, trade("y1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		settle();
		f.rt.onLogout(A);
		f.rt.read(() -> null).join();
		importNow(w);
		w.rt.tickNow().join();
		assertFalse("frozen (WP1): only the escape hatch writes it", v1Offers(root.resolve(name + ".json")).contains("y1"));
	}

	/**
	 * The writer learns late that the 2.0 player left (the switching client's ledger thread was busy, the writer's
	 * was): a 1.x client has logged the account in and recorded an offer meanwhile. A write then would have made that
	 * client reload the file and drop the offer (MixedClientsTest seed 95028, dual-write era). WP1: nothing is written,
	 * the 1.x save is imported.
	 */
	@Test
	public void aLateWriteAfterThePlayerLeftDoesntDropAOneXOffer() throws Exception
	{
		String name = seed(38, 8, A);
		String other = seed(39, 8, "5002");
		Client w = client();
		awaitUpgraded(w, name);
		awaitUpgraded(w, other);
		Client f = client();
		f.rt.onLogin(A, name, now.get());
		settle();
		now.addAndGet(10_000);
		f.rt.observe(A, trade("y1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		settle();

		// f switches to another account, but its ledger thread gets to it only after the writer's next check
		java.util.concurrent.CountDownLatch busy = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CompletableFuture<Object> stalled = f.rt.read(() ->
		{
			busy.await();
			return null;
		});
		f.rt.onLogin("5002", other, now.get());
		importNow(w);
		Path file = root.resolve(name + ".json");
		assertFalse("the player still holds it", v1Offers(file).contains("y1"));

		// seconds later a Classic client logs the account in and records an offer it hasn't saved yet
		now.addAndGet(3_000);
		V1ClientSim classic = new V1ClientSim("classic", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		V1ClientSim.Order o = classic.place(1333, false, 6, 9_000, 6, now.get());
		busy.countDown();
		stalled.join();
		f.rt.read(() -> null).join();
		now.addAndGet(1_000);
		importNow(w);
		classic.watch();
		assertEquals("1.x offers a 2.0 write made 1.x drop", 0, classic.droppedBy2);
		assertEquals(0, classic.droppedByReload);

		// the Classic client saves: the writer imports that and writes nothing back
		classic.logout();
		classic.watch();
		importNow(w);
		classic.watch();
		assertEquals(0, classic.droppedByReload);
		assertFalse("frozen: the 2.0 trade isn't written", v1Offers(file).contains("y1"));
		assertEquals("the 1.x order is journaled", 6, units(filled(w.rt, A), o));
		assertTrue("and stays in the file", v1Offers(file).containsAll(o.uuids));
		assertFalse(held(w.rt));
	}

	@Test
	public void aNewWriterDoesntWriteBackWhatWasImported() throws Exception
	{
		String name = seed(37, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client f = client();
		V1ClientSim rel = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		rel.login(name);
		now.addAndGet(10_000);
		rel.place(1333, true, 10, 9_000, 10, now.get());
		rel.logout();
		importNow(w);
		Path file = root.resolve(name + ".json");
		byte[] before = Files.readAllBytes(file);
		close(w);
		f.rt.syncNow().join();
		assertTrue(f.rt.isWriter());
		f.rt.checkV1Soon();
		f.rt.syncNow().join();
		f.rt.tickNow().join();
		assertTrue("the file 1.x saved stays as it is (a write makes every 1.x client reload)",
			Arrays.equals(before, Files.readAllBytes(file)));
	}
}
