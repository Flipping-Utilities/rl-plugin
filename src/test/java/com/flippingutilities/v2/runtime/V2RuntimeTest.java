package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.google.gson.Gson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Predicate;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The runtime end to end on copies of the real files (skipped without the corpus): a small account upgrades without
 * the wizard; a large one with a large gap upgrades keeping its past (hybrid) and its review rebuilds it; live offers
 * reach the journal and never the frozen v1 file (only the escape hatch writes it); 2.0 → 1.x → 2.0 loses nothing; a
 * broken file fails without touching anything and Retry works once it is fixed.
 */
@Category(SlowTests.class)
public class V2RuntimeTest extends RuntimeFixture
{
	@Test
	public void smallAccountUpgradesWithoutTheWizard() throws Exception
	{
		seed("Pak hem");
		byte[] before = sha(root.resolve("Pak hem.json"));
		start();
		// the file doesn't record its account: numbers ready, conversion at login
		MigrationStatus s = await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		assertEquals(null, s.getPreview());
		rt.onLogin("123456789", "Pak hem", now);
		s = await("Pak hem.json", MigrationStatus::isUpgraded);
		assertEquals(MigrationStatus.State.MIGRATED, s.getState());
		assertTrue("silent path", s.isAuto());
		assertFalse("small", s.isLarge());
		assertEquals(MigrationMode.RECALC, s.getMode());
		assertTrue("converting reads the file only", MessageDigest.isEqual(before, sha(root.resolve("Pak hem.json"))));
		assertTrue(rt.upgraded("123456789"));
	}

	@Test
	public void largeGapUpgradesKeepingThePastAndItsReviewRebuildsIt() throws Exception
	{
		seed("TakinaInoue");
		// Takina alone recalculates within 0.4% of 1.x (docs/v2/recalc-gap.md): a sale 1.x pairs with a later, cheaper
		// buy makes the gap large (2.0 has no buy for it)
		addV1Offer(root.resolve("TakinaInoue.json"), "gap-s", 0, false, 1000, 1_000_000, 1_500_000_000_000L);
		addV1Offer(root.resolve("TakinaInoue.json"), "gap-b", 0, true, 1000, 500_000, 1_500_000_100_000L);
		byte[] before = sha(root.resolve("TakinaInoue.json"));
		start();
		// the account is learned at login; the mode is chosen already (a large gap: keep the past)
		MigrationStatus s = await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.WAITING);
		assertEquals(MigrationMode.HYBRID, s.getMode());
		rt.onLogin("987654321", "TakinaInoue", now);
		s = await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.MIGRATED);
		assertEquals(MigrationMode.HYBRID, s.getMode());
		assertTrue(s.isAuto());
		assertTrue(s.isLarge());
		long v1 = s.getV1AllTime();
		assertTrue("1.x counts the early sale: " + v1, v1 > 1_621_772_465L);
		assertEquals("hybrid keeps v1's number", v1, s.getV2AllTime());
		assertTrue(MessageDigest.isEqual(before, sha(root.resolve("TakinaInoue.json"))));

		// "Review…": the wizard's numbers from the frozen file; Apply rebuilds with one carried-in item
		assertTrue(rt.review("987654321").join());
		s = await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.REVIEW);
		assertNotNull(s.getPreview());
		assertTrue("gap over 10%: the wizard recommends recalculating", s.getPreview().recommendRecalc());
		assertEquals(4, s.getPreview().getPeriods().size());
		assertTrue("its stats stay on 2.0 meanwhile", rt.upgraded("987654321"));
		int item = s.getPreview().getUnsold().get(0).getItemId();
		rt.apply("TakinaInoue.json", MigrationMode.HYBRID,
			Collections.singletonMap(item, new MigrationBuild.CarryIn(s.getPreview().getUnsold().get(0).getQty(), null)));
		s = await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.CONFIRMED);
		assertEquals(MigrationMode.HYBRID, s.getMode());
		assertEquals("hybrid keeps v1's number", v1, s.getV2AllTime());
		assertFalse("chosen by the user", s.isAuto());
		assertTrue(MessageDigest.isEqual(before, sha(root.resolve("TakinaInoue.json"))));
	}

	/** A large account whose recalculation stays within 10% of 1.x upgrades silently, like a small one. */
	@Test
	public void largeAccountWithASmallGapRecalculatesSilently() throws Exception
	{
		seed("TakinaInoue");
		start();
		await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("987654321", "TakinaInoue", now);
		MigrationStatus s = await("TakinaInoue.json", MigrationStatus::isUpgraded);
		assertEquals(MigrationMode.RECALC, s.getMode());
		assertTrue(s.isLarge());
		assertTrue(s.isAuto());
		assertEquals(1_615_119_202L, s.getV2AllTime());
		// the upgrade kept its first derivation's state: the runtime's engine seeded the account from it
		assertEquals("derived a second time", 0, rt.engine().stats.rebuiltAccounts);
		assertEquals(0, rt.engine().stats.repairs);
	}

	/** WP1: the stop (logout, close) never writes the v1 file. */
	@Test
	public void theV1FileIsNeverWrittenAtStop() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("111", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		byte[] before = sha(root.resolve("Pak hem.json"));
		now += 60_000;
		rt.observe("111", trade("stop-buy-1", true, 10, 150_000, now), now, now, Quality.LIVE);
		rt.onLogout("111");
		rt.read(() -> null).join();
		rt.close();
		rt = null;
		assertTrue(MessageDigest.isEqual(before, sha(root.resolve("Pak hem.json"))));
	}

	@Test
	public void liveOffersReachTheJournalAndTheEscapeHatchAndSurviveARoundTrip() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("111", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		long v2Before = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("111")).join().getTotal().getProfit();

		// a flip of 10 Rune scimitars after the upgrade: buy at 15k, sell at 17k
		now += 60_000;
		rt.observe("111", trade("w3-buy-1", true, 10, 150_000, now), now, now, Quality.LIVE);
		now += 60_000;
		rt.observe("111", trade("w3-sell-1", false, 10, 170_000, now), now, now, Quality.LIVE);
		rt.onLogout("111");
		rt.read(() -> null).join();
		long v2After = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("111")).join().getTotal().getProfit();
		long tax = 10 * 340; // 2% GE tax of 17,000 each
		assertEquals("the new flip counts", v2Before + 20_000 - tax, v2After);

		// frozen: the v1 file doesn't have them until the escape hatch writes them
		AccountData v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Pak hem.json")), GSON);
		assertFalse(hasOffer(v1, "w3-buy-1") || hasOffer(v1, "w3-sell-1"));
		V2Runtime.V1CopyResult copy = rt.writeV1Copy("111").join();
		assertEquals(copy.getSkipped().toString(), 1, copy.getWritten());
		v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Pak hem.json")), GSON);
		assertTrue(hasOffer(v1, "w3-buy-1") && hasOffer(v1, "w3-sell-1"));

		// back to 1.x (an old client): it records one more trade in the file
		rt.close();
		rt = null;
		addV1Offer(root.resolve("Pak hem.json"), "w3-1x-buy", 1333, true, 5, 16_000, now + 120_000);

		// and 2.0 again: the 1.x trade is re-imported, nothing lost
		now += 300_000;
		start();
		long[] found = {0};
		rt.read(() ->
		{
			rt.profile().account("111").loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					String id = ((TradeRecord) e.getRecord()).getId();
					if (id.equals("w3-buy-1") || id.equals("w3-sell-1") || id.equals("w3-1x-buy"))
					{
						found[0]++;
					}
				}
			});
			return null;
		}).join();
		assertTrue("all three trades in the journal: " + found[0], found[0] >= 3);
		assertEquals(v2After, (long) rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("111")).join().getTotal().getProfit());
	}

	@Test
	public void aConfirmedAccountsFileIsLeftAsItIs() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("222", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		assertEquals(1, (int) rt.confirm("222").join());
		assertEquals(MigrationStatus.State.CONFIRMED, rt.statuses().get("Pak hem.json").getState());
		byte[] before = sha(root.resolve("Pak hem.json"));
		now += 60_000;
		rt.observe("222", trade("w3-after-confirm", true, 3, 9_000, now), now, now, Quality.LIVE);
		rt.onLogout("222");
		rt.read(() -> null).join();
		assertTrue("confirmed: the v1 file is left as it is", MessageDigest.isEqual(before, sha(root.resolve("Pak hem.json"))));
	}

	@Test
	public void brokenFileFailsWithoutTouchingAnythingAndRetryWorks() throws Exception
	{
		Files.write(root.resolve("Broken.json"), "{\"trades\": [ {\"id\": ".getBytes(StandardCharsets.UTF_8));
		byte[] before = sha(root.resolve("Broken.json"));
		start();
		MigrationStatus s = await("Broken.json", x -> x.getState() == MigrationStatus.State.FAILED);
		assertNotNull(s.getDetails());
		assertTrue(s.getDetails().contains("Broken.json"));
		assertTrue(MessageDigest.isEqual(before, sha(root.resolve("Broken.json"))));
		assertTrue(rt.profile().accounts().isEmpty());

		Files.copy(corpus().resolve("Pak hem.json"), root.resolve("Broken.json"), StandardCopyOption.REPLACE_EXISTING);
		rt.retry("Broken.json");
		await("Broken.json", x -> x.getState() == MigrationStatus.State.WAITING);
	}

	@Test
	public void anOpenOrderSeenUnderANewIdAfterARestartIsNotCountedTwice() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("333", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		now += 60_000;
		rt.observe("333", open("w3-open-a", 3, 100, 40, now), now, now, Quality.LIVE);
		rt.onLogout("333");
		rt.close();
		rt = null;

		// after a restart 1.x no longer holds the earlier snapshot (the file isn't written once confirmed): new id
		now += 60_000;
		start();
		rt.onLogin("333", "Pak hem", now);
		rt.observe("333", open("w3-open-b", 3, 100, 70, now), now, now, Quality.LIVE);
		rt.onLogout("333");
		long[] filled = {0, 0};
		rt.read(() ->
		{
			rt.profile().account("333").loadAll(e ->
			{
				if (e.getRecord() instanceof com.flippingutilities.v2.model.FillRecord)
				{
					com.flippingutilities.v2.model.FillRecord f = (com.flippingutilities.v2.model.FillRecord) e.getRecord();
					if (f.getTradeId().equals("w3-open-a"))
					{
						filled[0] += f.getQty();
					}
					if (f.getTradeId().equals("w3-open-b"))
					{
						filled[1] += f.getQty();
					}
				}
			});
			return null;
		}).join();
		assertEquals("the order's 70 units, once", 70, filled[0]);
		assertEquals("no second order", 0, filled[1]);
	}

	@Test
	public void aRenamedAccountTakesItsFileAlongAndKeepsTheSessionFields() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("444", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		byte[] before = sha(root.resolve("Pak hem.json"));
		assertTrue(rt.renamed("444", "Pak hem", "Pak hem 2").join());
		assertFalse(Files.exists(root.resolve("Pak hem.json")));
		assertTrue("moved byte for byte", MessageDigest.isEqual(before, sha(root.resolve("Pak hem 2.json"))));
		assertFalse("only the file it holds", rt.renamed("444", "Pak hem", "Other").join());

		now += 60_000;
		rt.observe("444", trade("w3-renamed-buy", true, 2, 30_000, now), now, now, Quality.LIVE);
		rt.onLogout("444");
		rt.read(() -> null).join();
		assertTrue("frozen", MessageDigest.isEqual(before, sha(root.resolve("Pak hem 2.json"))));
		assertEquals(1, rt.writeV1Copy("444").join().getWritten());
		AccountData v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Pak hem 2.json")), GSON);
		assertTrue("the escape hatch follows the new name", hasOffer(v1, "w3-renamed-buy"));
		assertEquals("1.x's session fields copied in", 4242, v1.getAccumulatedSessionTimeMillis());
		assertTrue(rt.upgraded("444"));
	}

	@Test
	public void theDataScreenFollowsTheUpgradeAndItsReview() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("555", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		com.flippingutilities.v2.data.DataModel v1 = (com.flippingutilities.v2.data.DataModel) java.lang.reflect.Proxy.newProxyInstance(
			getClass().getClassLoader(), new Class[]{com.flippingutilities.v2.data.DataModel.class}, (p, m, a) ->
			{
				if (m.getName().equals("deleteBlockedReason"))
				{
					return null;
				}
				throw new UnsupportedOperationException(m.getName());
			});
		List<String> opened = new java.util.ArrayList<>();
		LedgerDataModel model = new LedgerDataModel(v1, () -> rt, rt::review, opened::add);
		com.flippingutilities.v2.data.DataModel.Account acct = new com.flippingutilities.v2.data.DataModel.Account("555", "Pak hem",
			null, true);

		assertEquals(com.flippingutilities.v2.data.DataModel.Migration.State.WAITING_FOR_CONFIRMATION, model.migration(acct).state);
		assertTrue(model.migration(acct).canReview);
		assertEquals(com.flippingutilities.v2.data.DataModel.V1File.State.FROZEN, model.v1File(acct).state);
		assertNotNull("frozen at the upgrade", model.v1File(acct).stoppedAt);
		assertNotNull("an upgraded account isn't deleted from 1.x's side", model.deleteBlockedReason(acct));
		assertEquals(null, model.writeV1CopyUnavailableReason(acct));

		rt.confirm("555").join();
		assertEquals(com.flippingutilities.v2.data.DataModel.Migration.State.CONFIRMED, model.migration(acct).state);
		assertEquals(com.flippingutilities.v2.data.DataModel.V1File.State.FROZEN, model.v1File(acct).state);

		model.reviewUpgrade(acct);
		assertEquals(Collections.singletonList("555"), opened);
		assertTrue("still recorded by 2.0 during the review", rt.upgraded("555"));
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.REVIEW);
		assertEquals(com.flippingutilities.v2.data.DataModel.Migration.State.NEEDS_SETUP, model.migration(acct).state);
		rt.apply("Pak hem.json", MigrationMode.HYBRID, Collections.emptyMap());
		MigrationStatus s = await("Pak hem.json", x -> x.getState() == MigrationStatus.State.CONFIRMED
			&& x.getMode() == MigrationMode.HYBRID);
		assertTrue(s.isUpgraded());
		assertTrue("the old journal is in a backup", com.flippingutilities.v2.storage.export.RollingBackups
			.list(rt.profile(), "555").stream().anyMatch(f -> f.getFileName().startsWith("555-before-rebuild-")));
	}

	@Test
	public void syncOutboxAdvancesAndRemoteCopiesAreNotCountedTwice() throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("666", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		now += 60_000;
		rt.observe("666", trade("w3-sync-buy", true, 10, 150_000, now).toBuilder().account("666").build(), now, now, Quality.LIVE);
		rt.onLogout("666");
		rt.read(() -> null).join();
		LedgerSync sync = new LedgerSync(rt);

		// nothing of an upgrade goes up before a complete pull compared it with the site's history (here: none)
		assertTrue(sync.pending(100_000, null).isEmpty());
		assertTrue(sync.pulledAll());
		// then the account record alone, which registers the account
		List<com.flippingutilities.v2.sync.SyncLedger.Outgoing> acct = sync.pending(100_000, null);
		assertEquals(1, acct.size());
		assertTrue(acct.get(0).getRecord() instanceof com.flippingutilities.v2.model.AccountRecord);
		sync.acknowledged(acct, Collections.singletonList(com.flippingutilities.v2.sync.SyncResult.ok("acct", "x", 1)));

		List<com.flippingutilities.v2.sync.SyncLedger.Outgoing> first = new java.util.ArrayList<>(sync.pending(100_000, null));
		first.addAll(sync.pending(100_000, Collections.singleton("666")));
		assertFalse(first.isEmpty());
		assertTrue("the new fill is in the outbox", first.stream().anyMatch(o -> o.getRecord() instanceof com.flippingutilities.v2.model.FillRecord
			&& ((com.flippingutilities.v2.model.FillRecord) o.getRecord()).getTradeId().equals("w3-sync-buy")));
		assertTrue("in flight: not offered twice", sync.pending(100_000, null).isEmpty());
		List<com.flippingutilities.v2.sync.SyncResult> oks = new java.util.ArrayList<>();
		first.forEach(o -> oks.add(com.flippingutilities.v2.sync.SyncResult.ok(o.getRecord().kind(), "x", 1)));
		sync.acknowledged(first, oks);
		assertTrue("answered: the watermark moved past them", sync.pending(100_000, null).isEmpty());
		assertTrue(sync.pending(100_000, Collections.singleton("666")).isEmpty());

		// our own lines come back with the pull: nothing changes
		long before = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("666")).join().getTotal().getProfit();
		List<com.flippingutilities.v2.sync.SyncWire.Remote> echo = new java.util.ArrayList<>();
		first.forEach(o ->
		{
			// the wire carries the account of every line
			com.google.gson.JsonObject j = com.flippingutilities.v2.model.RecordCodec.toJson(o.getRecord());
			j.addProperty("ac", "666");
			echo.add(com.flippingutilities.v2.sync.SyncWire.Remote.of(com.flippingutilities.v2.model.RecordCodec.fromJson(j)));
		});
		sync.applyRemote(echo, null);
		sync.pullDone();
		assertEquals(echo.size(), sync.skipped());

		// another computer sold the 10: its trade and fill arrive, and only they are new
		now += 60_000;
		TradeRecord sell = trade("w3-sync-sell", false, 10, 170_000, now).toBuilder().account("666").build();
		com.flippingutilities.v2.model.FillRecord fill = com.flippingutilities.v2.model.FillRecord.builder().tradeId("w3-sync-sell").seq(0)
			.account("666").itemId(1333).buy(false).qty(10).spent(170_000).atMin(now).atMax(now).quality(Quality.LIVE).build();
		List<com.flippingutilities.v2.sync.SyncWire.Remote> page = java.util.Arrays.asList(
			com.flippingutilities.v2.sync.SyncWire.Remote.of(sell), com.flippingutilities.v2.sync.SyncWire.Remote.of(fill));
		sync.applyRemote(page, null);
		sync.applyRemote(page, null);
		sync.pullDone();
		long after = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("666")).join().getTotal().getProfit();
		assertEquals("one sale, counted once", before + 20_000 - 10 * 340, after);
		assertTrue("remote lines aren't pushed back", sync.pending(100_000, null).stream()
			.noneMatch(o -> o.getRecord() instanceof com.flippingutilities.v2.model.FillRecord
				&& ((com.flippingutilities.v2.model.FillRecord) o.getRecord()).getTradeId().equals("w3-sync-sell")));
	}
}
