package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.fixtures.V1FuzzGenerator;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WP1, the first start of 2.0 on a profile (docs/v2/w3-migration.md): every v1 file nobody claimed upgrades without
 * asking, the logged-in account's first; a file without an account id waits for that account's login; a failed
 * upgrade opens an empty history (state failed, the v1 file kept linked for a Retry); accounts an earlier beta upgraded
 * keep working (frozen at this start); the hardcore folder isn't touched (its own runtime upgrades it at the first
 * hardcore login); "Review…" rebuilds. The v1 files are never written (the fixture checks it after every test).
 */
public class FirstStartUpgradeTest extends MultiClientFixture
{
	/** A synthetic 1.x file without an account id (saved by the Plugin Hub release): returns its display name. */
	String seedWithoutId(long seed, int trades) throws Exception
	{
		V1FuzzGenerator.Result r = V1FuzzGenerator.generate(seed, trades);
		Path f = root.resolve(r.accountName + ".json");
		Files.write(f, r.json.getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
		return r.accountName;
	}

	static JsonObject migration(V2Runtime r, String hash)
	{
		return r.read(() -> r.accountRuntime(hash).store.state().section("migration").deepCopy()).join();
	}

	@Test
	public void everyFileUpgradesTheLoggedInAccountFirst() throws Exception
	{
		String a = seed(101, 10, "8001");
		String b = seed(102, 10, "8002");
		String c = seed(103, 10, "8003");
		CompletableFuture<Void> gate = new CompletableFuture<>();
		List<String> order = Collections.synchronizedList(new ArrayList<>());
		Client w = clientWith(r ->
		{
			r.holdMigrationForTest(gate);
			r.addListener(x -> x.statuses().forEach((f, s) ->
			{
				synchronized (order)
				{
					if (s.isUpgraded() && !order.contains(f))
					{
						order.add(f);
					}
				}
			}));
		});
		assertEquals("queued while the migration thread is busy", MigrationStatus.State.QUEUED, w.rt.statuses().get(a + ".json").getState());
		w.rt.onLogin("8003", c, now.get());
		w.rt.read(() -> null).join();
		gate.complete(null);
		awaitUpgraded(w, a);
		awaitUpgraded(w, b);
		awaitUpgraded(w, c);
		assertEquals("the logged-in account first: " + order, c + ".json", order.get(0));

		for (String h : new String[]{"8001", "8002", "8003"})
		{
			JsonObject m = migration(w.rt, h);
			assertEquals("frozen: older betas stop dual-writing", AccountState.MIGRATION_CONFIRMED, m.get("state").getAsString());
			assertTrue(m.has(V1Sync.FROZEN_AT));
			assertFalse("not reviewed by the user", m.has(V1Sync.CONFIRMED_AT));
			assertEquals(MigrationStatus.State.MIGRATED, w.rt.statusOf(h).getState());
		}

		// the logged-in account records at once
		now.addAndGet(10_000);
		w.rt.observe("8003", trade("live-1", true, 3, 27_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(3), filled(w.rt, "8003").get("live-1"));
	}

	/** A folder of a 2.0 test build whose closed months nothing reads any more: set aside, and upgraded from the 1.x file. */
	@Test
	public void aHistoryInTheTestBuildsFormatIsUpgradedAgain() throws Exception
	{
		String a = seed(131, 10, "8031");
		Path old = Files.createDirectories(root.resolve("accounts").resolve("8031"));
		Files.write(old.resolve("journal-2024-05.jsonl.gz"), new byte[]{31, -117, 8, 0});
		Files.write(old.resolve("account.json"), ("{\"v\":1,\"ac\":\"8031\",\"migration\":{\"state\":\"confirmed\"},\"v1\":{\"file\":\"" + a
			+ ".json\"}}").getBytes(StandardCharsets.UTF_8));
		Client w = client();
		awaitUpgraded(w, a);
		assertTrue(w.rt.upgraded("8031"));
		assertTrue("its 1.x trades are back", w.rt.read(() ->
		{
			long[] n = {0};
			w.rt.profile().account("8031").loadAll(e -> n[0]++);
			return n[0] > 10;
		}).join());
		try (java.util.stream.Stream<Path> dirs = Files.list(root.resolve("accounts")))
		{
			Path aside = dirs.filter(p -> p.getFileName().toString().startsWith("8031.old-format-")).findFirst().orElse(null);
			assertNotNull("kept", aside);
			assertTrue(Files.exists(aside.resolve("journal-2024-05.jsonl.gz")));
		}
	}

	@Test
	public void aFileWithoutAnAccountIdWaitsForItsLogin() throws Exception
	{
		String name = seedWithoutId(111, 10);
		Client w = client();
		await("waiting for its login", () ->
		{
			MigrationStatus s = w.rt.statuses().get(name + ".json");
			return s != null && s.getState() == MigrationStatus.State.WAITING;
		});
		assertFalse(w.rt.upgraded("8011"));
		assertTrue("no account folder before the login", w.rt.read(() -> w.rt.profile().accounts().isEmpty()).join());

		w.rt.onLogin("8011", name, now.get());
		awaitUpgraded(w, name);
		assertTrue(w.rt.upgraded("8011"));
		assertEquals(MigrationMode.RECALC, w.rt.statuses().get(name + ".json").getMode());
	}

	/** The numbers are ready before the login; a 1.x client saves the file in between: the file as it is then is upgraded. */
	@Test
	public void aFileSavedAgainBeforeItsLoginUpgradesAsItIsThen() throws Exception
	{
		String name = seedWithoutId(112, 10);
		Client w = client();
		await("waiting for its login", () ->
		{
			MigrationStatus s = w.rt.statuses().get(name + ".json");
			return s != null && s.getState() == MigrationStatus.State.WAITING;
		});
		long before = v1AllTime(w, name);
		Path file = root.resolve(name + ".json");
		RuntimeFixture.addV1Offer(file, "later-buy", 0, true, 7, 1_000, 1_796_000_000_000L);
		RuntimeFixture.addV1Offer(file, "later-sale", 0, false, 7, 9_000, 1_796_000_100_000L);
		v1MayChange(file);

		w.rt.onLogin("8012", name, now.get());
		awaitUpgraded(w, name);
		assertEquals(Long.valueOf(7), filled(w.rt, "8012").get("later-sale"));
		long v1 = v1AllTime(w, name);
		assertTrue("the test's sale changes it", v1 != before);
		assertEquals("1.x's own total is the new file's", v1, migration(w.rt, "8012").get("v1AllTime").getAsLong());
	}

	private static long v1AllTime(Client w, String name) throws Exception
	{
		return Migrator.baseline(w.rt.profile(), name + ".json", RuntimeFixture.GSON).getResult().getAllTime();
	}

	@Test
	public void aFailedUpgradeOpensAnEmptyHistoryAndRetryRebuildsIt() throws Exception
	{
		// a file 1.x cut short (a full disk): it records its account id, but doesn't parse
		String good = seed(121, 10, "8021");
		Path file = root.resolve(good + ".json");
		byte[] whole = Files.readAllBytes(file);
		String broken = "{\"trades\":[{\"id\":1333,\"h\":{\"sO\":[{\"uuid\":\"x\",,,]}}],\"accountId\":\"8021\"}";
		Files.write(file, broken.getBytes(StandardCharsets.UTF_8));
		v1MayChange(file);

		Client w = client();
		await("failed, open", () ->
		{
			MigrationStatus s = w.rt.statuses().get(good + ".json");
			return s != null && s.getState() == MigrationStatus.State.FAILED && s.isOpen();
		});
		JsonObject m = migration(w.rt, "8021");
		assertTrue("failed", m.get(V2Runtime.UPGRADE_FAILED).getAsBoolean());
		// frozen like any linked file: older betas stop writing a v1 file only when the state is confirmed
		assertEquals(AccountState.MIGRATION_CONFIRMED, m.get("state").getAsString());
		assertTrue(m.has(com.flippingutilities.v2.storage.v1.V1Sync.FROZEN_AT));
		assertEquals("the v1 link is kept for a Retry", good + ".json",
			w.rt.read(() -> w.rt.accountRuntime("8021").store.state().v1().get("file").getAsString()).join());

		// it records meanwhile
		w.rt.onLogin("8021", good, now.get());
		now.addAndGet(10_000);
		w.rt.observe("8021", trade("while-failed", true, 2, 18_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout("8021");
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(2), filled(w.rt, "8021").get("while-failed"));

		// the file is repaired (a 1.x client saved it again): Retry rebuilds the account from it, keeping that trade
		Files.write(file, whole);
		v1MayChange(file);
		int fileTrades = filled(w.rt, "8021").size();
		w.rt.retry(good + ".json");
		await("rebuilt", () ->
		{
			MigrationStatus s = w.rt.statuses().get(good + ".json");
			if (s != null && s.getState() == MigrationStatus.State.FAILED && !s.isOpen())
			{
				throw new AssertionError(s.getError());
			}
			return s != null && s.getState() == MigrationStatus.State.MIGRATED;
		});
		w.rt.read(() -> null).join();
		assertEquals(AccountState.MIGRATION_CONFIRMED, migration(w.rt, "8021").get("state").getAsString());
		assertFalse("no longer failed", migration(w.rt, "8021").has(V2Runtime.UPGRADE_FAILED));
		java.util.Map<String, Long> f = filled(w.rt, "8021");
		assertEquals("carried over", Long.valueOf(2), f.get("while-failed"));
		assertTrue("the file's trades are in: " + f.size(), f.size() > fileTrades);
	}

	@Test
	public void anAccountAnEarlierBetaUpgradedKeepsWorkingFrozen() throws Exception
	{
		String name = seed(131, 10, "8031");
		Client first = client();
		awaitUpgraded(first, name);
		close(first);
		// what an earlier beta left: upgraded, dual-writing (state converted, no freeze)
		Path state = root.resolve("accounts").resolve("8031").resolve("account.json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(state), StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject m = o.getAsJsonObject("migration");
		m.addProperty("state", "converted");
		m.remove(V1Sync.FROZEN_AT);
		Files.write(state, o.toString().getBytes(StandardCharsets.UTF_8));
		Files.deleteIfExists(root.resolve("accounts").resolve("8031").resolve("account.json.bak"));

		Client w = client();
		await("open", () -> w.rt.upgraded("8031"));
		JsonObject after = migration(w.rt, "8031");
		assertEquals("frozen at this start", AccountState.MIGRATION_CONFIRMED, after.get("state").getAsString());
		assertTrue(after.has(V1Sync.FROZEN_AT));
		w.rt.onLogin("8031", name, now.get());
		now.addAndGet(10_000);
		w.rt.observe("8031", trade("after-freeze", false, 4, 40_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout("8031");
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(4), filled(w.rt, "8031").get("after-freeze"));
		assertFalse(v1Offers(root.resolve(name + ".json")).contains("after-freeze"));
	}

	@Test
	public void theHardcoreFolderWaitsForItsOwnRuntime() throws Exception
	{
		Path hc = Files.createDirectories(root.resolve("hc"));
		V1FuzzGenerator.Result r = V1FuzzGenerator.generate(141, 8);
		Files.write(hc.resolve(r.accountName + ".json"), r.json.getBytes(StandardCharsets.UTF_8));
		String name = seed(142, 8, "8041");
		Client w = client();
		awaitUpgraded(w, name);
		assertNull(w.rt.statuses().get(r.accountName + ".json"));
		assertFalse("nothing written in the hardcore folder", Files.exists(hc.resolve("accounts")));
	}

	@Test
	public void reviewRebuildsInTheChosenModeAndConfirms() throws Exception
	{
		String name = seed(151, 12, "8051");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin("8051", name, now.get());
		now.addAndGet(10_000);
		w.rt.observe("8051", trade("before-review", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout("8051");
		w.rt.read(() -> null).join();
		settle();

		assertTrue(w.rt.review("8051").join());
		await("review numbers", () ->
		{
			MigrationStatus s = w.rt.statusOf("8051");
			return s != null && s.getState() == MigrationStatus.State.REVIEW && s.getPreview() != null;
		});
		assertTrue("the account stays open while reviewed", w.rt.statusOf("8051").isOpen());
		w.rt.apply(name + ".json", MigrationMode.HYBRID, Collections.emptyMap());
		await("rebuilt", () ->
		{
			MigrationStatus s = w.rt.statusOf("8051");
			return s != null && s.getState() == MigrationStatus.State.CONFIRMED;
		});
		JsonObject m = migration(w.rt, "8051");
		assertEquals("hybrid", m.get("mode").getAsString());
		assertTrue("a review confirms", m.has(V1Sync.CONFIRMED_AT));
		assertEquals(Long.valueOf(5), filled(w.rt, "8051").get("before-review"));
		assertNotNull(w.rt.read(() -> w.rt.accountRuntime("8051")).join());
	}
}
