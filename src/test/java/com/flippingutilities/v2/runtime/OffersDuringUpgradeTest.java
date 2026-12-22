package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WP1: offers seen while an account isn't open (its upgrade or rebuild runs, or another client upgrades it) wait in
 * {@code accounts/.pending/<hash>/<client id>.json} and are recorded exactly once when it opens, even when a file is
 * folded twice (a crash between recording and deleting). {@code .pending} is never an account.
 */
public class OffersDuringUpgradeTest extends MultiClientFixture
{
	static final String A = "9001";

	/** One GE snapshot of an order placed at a fixed time (an order keeps its start across its snapshots). */
	static TradeRecord partial(String id, long total, long filled, long at)
	{
		return TradeRecord.builder().id(id).account(null).itemId(1333).buy(true).slot(1).offerPrice(9_000L).totalQty(total)
			.filledQty(filled).spent(filled * 9_000).state(filled == total ? TradeState.COMPLETE : TradeState.ACTIVE)
			.createdAt(STARTED.getOrDefault(id, at - 1000)).updatedAt(at).source("plugin").build();
	}

	static final java.util.Map<String, Long> STARTED = new java.util.concurrent.ConcurrentHashMap<>();

	@org.junit.Before
	public void orders()
	{
		STARTED.put("u1", 1_797_000_005_000L);
		STARTED.put("f1", 1_797_000_005_000L);
		STARTED.put("before", 1_797_000_005_000L);
		STARTED.put("during", 1_797_000_015_000L);
	}

	Path pendingDir(String hash)
	{
		return root.resolve("accounts").resolve(PreAccountStore.DIR).resolve(hash);
	}

	long pendingFiles(String hash)
	{
		Path d = pendingDir(hash);
		if (!Files.isDirectory(d))
		{
			return 0;
		}
		try (Stream<Path> s = Files.list(d))
		{
			return s.count();
		}
		catch (java.io.IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	@Test
	public void offersDuringTheFirstUpgradeAreRecordedOnceItOpens() throws Exception
	{
		String name = seed(201, 10, A);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		Client w = clientWith(r -> r.holdMigrationForTest(gate));
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, partial("u1", 10, 2, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(10_000);
		w.rt.observe(A, partial("u1", 10, 10, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.read(() -> null).join();
		assertFalse(w.rt.upgraded(A));
		assertEquals("kept in .pending while it converts", 1, pendingFiles(A));
		assertFalse("never an account", w.rt.read(() -> w.rt.profile().accounts().contains(PreAccountStore.DIR)).join());
		// a crash between recording and deleting leaves a copy behind, which is folded again
		Path own = Files.list(pendingDir(A)).findFirst().get();
		Files.copy(own, pendingDir(A).resolve("crashed-client.folding-x-1-0.json"));

		gate.complete(null);
		awaitUpgraded(w, name);
		await("recorded", () ->
		{
			settle();
			return Long.valueOf(10).equals(filled(w.rt, A).get("u1"));
		});
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertEquals("once, though folded twice", Long.valueOf(10), filled(w.rt, A).get("u1"));
		assertEquals("folded and deleted", 0, pendingFiles(A));

		close(w);
		Client again = client();
		settle();
		assertEquals("once after a restart", Long.valueOf(10), filled(again.rt, A).get("u1"));
	}

	/**
	 * The login slots wait with the offers, in event order: an order placed after they were read isn't closed by them
	 * (cancelled, unobserved) when the account opens, and its next snapshots aren't recorded a second time.
	 */
	@Test
	public void anOrderPlacedAfterTheLoginSlotsDuringTheUpgradeIsRecordedOnce() throws Exception
	{
		STARTED.put("late", 1_797_000_020_000L);
		String name = seed(204, 10, A);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		Client w = clientWith(r -> r.holdMigrationForTest(gate));
		w.rt.onLogin(A, name, now.get());
		java.util.List<com.flippingutilities.v2.storage.fills.SlotSnapshot> slots = new java.util.ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			// slot 5 holds an older offer 2.0 never saw (the GE is loaded); slot 1 is empty
			slots.add(i == 5 ? new com.flippingutilities.v2.storage.fills.SlotSnapshot(5, 4151, false, 1, 0, 0, false, false)
				: new com.flippingutilities.v2.storage.fills.SlotSnapshot(i, 0, false, 0, 0, 0, false, false));
		}
		w.rt.onLoginSlots(A, slots, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, partial("late", 10, 3, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.read(() -> null).join();
		assertFalse(w.rt.upgraded(A));

		gate.complete(null);
		awaitUpgraded(w, name);
		// recorded (still open: its fills wait in the coalescer) and the .pending file deleted
		await("folded", () ->
		{
			settle();
			return pendingFiles(A) == 0;
		});
		now.addAndGet(10_000);
		w.rt.observe(A, partial("late", 10, 7, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(10_000);
		w.rt.observe(A, partial("late", 10, 10, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertEquals("the order's 10 units, once", Long.valueOf(10), filled(w.rt, A).get("late"));
	}

	/**
	 * Snapshots another client left waiting for the player lease in the account's folder ({@code pending-<client>.json})
	 * aren't set aside with the folder by a rebuild: the rebuilt account records them.
	 */
	@Test
	public void offersWaitingForThePlayerLeaseSurviveARebuild() throws Exception
	{
		STARTED.put("ghost", 1_797_000_005_000L);
		String name = seed(205, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		com.google.gson.JsonObject o = new com.google.gson.JsonObject();
		o.add("t", com.flippingutilities.v2.model.RecordCodec.toJson(partial("ghost", 5, 5, now.get())));
		o.addProperty("a0", now.get());
		o.addProperty("a1", now.get());
		o.addProperty("q", Quality.LIVE.wire());
		com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
		arr.add(o);
		com.google.gson.JsonObject file = new com.google.gson.JsonObject();
		file.addProperty("v", 1);
		file.add("snapshots", arr);
		Files.write(root.resolve("accounts").resolve(A).resolve(AccountRuntime.PENDING_PREFIX + "gone-client.json"),
			file.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));

		assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
		w.rt.onLogin(A, name, now.get());
		await("recorded", () ->
		{
			settle();
			return Long.valueOf(5).equals(filled(w.rt, A).get("ghost"));
		});
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("ghost"));
		assertEquals("folded and deleted", 0, pendingFiles(A));
	}

	@Test
	public void aFollowersOffersWhileTheWriterUpgradesAreRecordedOnce() throws Exception
	{
		String name = seed(202, 10, A);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		Client w = clientWith(r -> r.holdMigrationForTest(gate));
		Client f = client();
		assertFalse(f.rt.isWriter());
		f.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		f.rt.observe(A, partial("f1", 6, 6, now.get()), now.get(), now.get(), Quality.LIVE);
		f.rt.read(() -> null).join();
		assertEquals(1, pendingFiles(A));

		gate.complete(null);
		awaitUpgraded(w, name);
		await("recorded", () ->
		{
			settle();
			return filled(w.rt, A).get("f1") != null;
		});
		f.rt.onLogout(A);
		f.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(6), filled(w.rt, A).get("f1"));
		assertEquals(view(w.rt), view(f.rt));
	}

	@Test
	public void offersDuringARebuildAreRecordedOnceItReopens() throws Exception
	{
		String name = seed(203, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, partial("before", 4, 4, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.read(() -> null).join();
		settle();

		CompletableFuture<Void> gate = new CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.HYBRID, null, null);
		await("set aside", () -> w.rt.read(() -> w.rt.accountRuntime(A) == null).join());
		now.addAndGet(10_000);
		w.rt.observe(A, partial("during", 8, 3, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(10_000);
		w.rt.observe(A, partial("during", 8, 8, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.read(() -> null).join();
		assertEquals(1, pendingFiles(A));

		gate.complete(null);
		assertTrue(rebuilt.join());
		await("recorded", () ->
		{
			settle();
			return Long.valueOf(8).equals(filled(w.rt, A).get("during"));
		});
		assertEquals("carried over", Long.valueOf(4), filled(w.rt, A).get("before"));
		assertEquals(MigrationStatus.State.CONFIRMED, w.rt.statusOf(A).getState());
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(8), filled(w.rt, A).get("during"));
		assertEquals(0, pendingFiles(A));
	}
}
