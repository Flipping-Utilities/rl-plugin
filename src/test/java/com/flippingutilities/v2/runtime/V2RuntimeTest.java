package com.flippingutilities.v2.runtime;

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
 * the wizard; a large one with a large gap gets the wizard and stays on 1.x until Apply; live offers reach the
 * journal and the v1 file; 2.0 → 1.x → 2.0 loses nothing; a broken file fails without touching anything and Retry
 * works once it is fixed.
 */
public class V2RuntimeTest
{
	static final Gson GSON = RuneLiteAPI.GSON;
	Path root;
	ScheduledExecutorService scheduler;
	V2Runtime rt;
	final List<String> calls = Collections.synchronizedList(new ArrayList<>());
	long now = 1_797_000_000_000L;

	static Path corpus()
	{
		String p = System.getProperty("v2.corpus", System.getenv("V2_CORPUS"));
		return (p != null ? Paths.get(p) : Paths.get("..", "..", "..", "scratch", "v2-poc", "data")).toAbsolutePath().normalize();
	}

	@Before
	public void setUp() throws IOException
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus().resolve("Pak hem.json")));
		root = Files.createTempDirectory("w3-runtime-");
		scheduler = Executors.newSingleThreadScheduledExecutor();
	}

	@After
	public void tearDown()
	{
		if (rt != null)
		{
			rt.close();
		}
		if (scheduler != null)
		{
			scheduler.shutdownNow();
		}
	}

	void seed(String... names) throws IOException
	{
		for (String n : names)
		{
			Files.copy(corpus().resolve(n + ".json"), root.resolve(n + ".json"), StandardCopyOption.COPY_ATTRIBUTES);
		}
	}

	V2Runtime start()
	{
		V2Runtime.Host host = new V2Runtime.Host()
		{
			final SelfCheckMetrics metrics = new SelfCheckMetrics();

			@Override
			public Gson gson()
			{
				return GSON;
			}

			@Override
			public String game()
			{
				return "osrs";
			}

			@Override
			public Filepath gameRoot()
			{
				return Filepath.Unchecked.getRooted(root);
			}

			@Override
			public void handOver(String displayName)
			{
				calls.add("handOver " + displayName);
			}

			@Override
			public void giveBack(String displayName, boolean reload)
			{
				calls.add("giveBack " + displayName + " " + reload);
			}

			@Override
			public void beforeV1Write(String displayName)
			{
				calls.add("write " + displayName);
			}

			@Override
			public void v1Fields(String displayName, AccountData target)
			{
				target.setAccumulatedSessionTimeMillis(4242);
			}

			@Override
			public SelfCheckMetrics metrics()
			{
				return metrics;
			}
		};
		try
		{
			rt = new V2Runtime(host, scheduler, StoreOptions.builder().fsync(false).clock(() -> now).build());
		}
		catch (IOException e)
		{
			throw new RuntimeException(e);
		}
		rt.start().join();
		return rt;
	}

	MigrationStatus await(String file, Predicate<MigrationStatus> p) throws InterruptedException
	{
		long end = System.currentTimeMillis() + 300_000;
		MigrationStatus s = null;
		while (System.currentTimeMillis() < end)
		{
			s = rt.statuses().get(file);
			if (s != null && p.test(s))
			{
				return s;
			}
			if (s != null && s.getState() == MigrationStatus.State.FAILED && !p.test(s))
			{
				throw new AssertionError("upgrade failed: " + s.getError() + "\n" + s.getDetails());
			}
			Thread.sleep(50);
		}
		throw new AssertionError("timed out; last status " + s);
	}

	static byte[] sha(Path p) throws Exception
	{
		return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p));
	}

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
		assertTrue(calls.contains("handOver Pak hem"));
		assertTrue("converting reads the file only", MessageDigest.isEqual(before, sha(root.resolve("Pak hem.json"))));
		assertTrue(rt.upgraded("123456789"));
	}

	@Test
	public void largeGapGetsTheWizardAndStaysOnV1UntilApply() throws Exception
	{
		seed("TakinaInoue");
		byte[] before = sha(root.resolve("TakinaInoue.json"));
		start();
		MigrationStatus s = await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.WIZARD);
		assertNotNull(s.getPreview());
		assertEquals(1_621_772_465L, s.getPreview().getV1AllTime());
		assertTrue("gap over 10%: recalculate recommended", s.getPreview().recommendRecalc());
		assertEquals(4, s.getPreview().getPeriods().size());
		assertFalse("nothing journaled before Apply", rt.upgraded(null));
		assertTrue(rt.profile().accounts().isEmpty());
		assertFalse("1.x keeps the file", calls.stream().anyMatch(c -> c.startsWith("handOver")));

		// Apply hybrid with one carried-in item; the account is learned at login
		int item = s.getPreview().getUnsold().get(0).getItemId();
		rt.apply("TakinaInoue.json", MigrationMode.HYBRID,
			Collections.singletonMap(item, new MigrationBuild.CarryIn(s.getPreview().getUnsold().get(0).getQty(), null)));
		await("TakinaInoue.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin("987654321", "TakinaInoue", now);
		s = await("TakinaInoue.json", MigrationStatus::isUpgraded);
		assertEquals(MigrationMode.HYBRID, s.getMode());
		assertEquals("hybrid keeps v1's number", 1_621_772_465L, s.getV2AllTime());
		assertFalse(s.isAuto());
		assertTrue(MessageDigest.isEqual(before, sha(root.resolve("TakinaInoue.json"))));
	}

	@Test
	public void liveOffersReachTheJournalAndTheV1FileAndSurviveARoundTrip() throws Exception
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

		// dual-write: the v1 file now holds both offers
		AccountData v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Pak hem.json")), GSON);
		assertTrue(hasOffer(v1, "w3-buy-1") && hasOffer(v1, "w3-sell-1"));
		assertTrue(calls.contains("write Pak hem"));

		// back to 1.x (classic): the file is given back to be reloaded, then 1.x records one more trade in it
		rt.close();
		rt = null;
		assertTrue(calls.contains("giveBack Pak hem true"));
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
	public void confirmEndsDualWrite() throws Exception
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
		AccountData v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Pak hem 2.json")), GSON);
		assertTrue("dual-write follows the new name", hasOffer(v1, "w3-renamed-buy"));
		assertEquals("1.x's session fields copied in", 4242, v1.getAccumulatedSessionTimeMillis());
		assertTrue(calls.contains("write Pak hem 2"));
		assertTrue(rt.upgraded("444"));
	}

	@Test
	public void theDataScreenFollowsTheUpgradeAndRedoGivesTheFileBack() throws Exception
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
		LedgerDataModel model = new LedgerDataModel(v1, () -> rt, rt::redo, opened::add);
		com.flippingutilities.v2.data.DataModel.Account acct = new com.flippingutilities.v2.data.DataModel.Account("555", "Pak hem",
			null, true);

		assertEquals(com.flippingutilities.v2.data.DataModel.Migration.State.WAITING_FOR_CONFIRMATION, model.migration(acct).state);
		assertTrue(model.migration(acct).canRedo);
		assertEquals(com.flippingutilities.v2.data.DataModel.V1File.State.DUAL_WRITE, model.v1File(acct).state);
		assertNotNull("an upgraded account isn't deleted from 1.x's side", model.deleteBlockedReason(acct));
		assertNotNull(model.keepV1UpdatedUnavailableReason(acct));

		rt.confirm("555").join();
		assertEquals(com.flippingutilities.v2.data.DataModel.V1File.State.STOPPED, model.v1File(acct).state);
		assertNotNull(model.v1File(acct).stoppedAt);
		assertEquals(null, model.keepV1UpdatedUnavailableReason(acct));
		model.keepV1Updated(acct);
		assertEquals(com.flippingutilities.v2.data.DataModel.V1File.State.DUAL_WRITE, model.v1File(acct).state);

		model.redoSetup(acct);
		assertEquals(Collections.singletonList("555"), opened);
		assertTrue("the file goes back to 1.x, reloaded", calls.contains("giveBack Pak hem true"));
		assertFalse(rt.upgraded("555"));
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WIZARD);
		assertEquals(com.flippingutilities.v2.data.DataModel.Migration.State.NEEDS_SETUP, model.migration(acct).state);
		assertTrue("the old journal is moved aside, never deleted", Files.list(root.resolve("accounts"))
			.anyMatch(p -> p.getFileName().toString().startsWith("555.redo-")));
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

		List<com.flippingutilities.v2.sync.SyncLedger.Outgoing> first = sync.pending(100_000);
		assertFalse(first.isEmpty());
		assertTrue("the new fill is in the outbox", first.stream().anyMatch(o -> o.getRecord() instanceof com.flippingutilities.v2.model.FillRecord
			&& ((com.flippingutilities.v2.model.FillRecord) o.getRecord()).getTradeId().equals("w3-sync-buy")));
		assertTrue("in flight: not offered twice", sync.pending(100_000).isEmpty());
		sync.acknowledged(first, Collections.emptyList());
		assertTrue("answered: the watermark moved past them", sync.pending(100_000).isEmpty());

		// our own lines come back with the pull: nothing changes
		long before = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("666")).join().getTotal().getProfit();
		List<com.flippingutilities.v2.model.LedgerRecord> echo = new java.util.ArrayList<>();
		first.forEach(o ->
		{
			// the wire carries the account of every line
			com.google.gson.JsonObject j = com.flippingutilities.v2.model.RecordCodec.toJson(o.getRecord());
			j.addProperty("ac", "666");
			echo.add(com.flippingutilities.v2.model.RecordCodec.fromJson(j));
		});
		sync.applyRemote(echo);
		assertEquals(echo.size(), sync.skipped());

		// another computer sold the 10: its trade and fill arrive, and only they are new
		now += 60_000;
		TradeRecord sell = trade("w3-sync-sell", false, 10, 170_000, now).toBuilder().account("666").build();
		com.flippingutilities.v2.model.FillRecord fill = com.flippingutilities.v2.model.FillRecord.builder().tradeId("w3-sync-sell").seq(0)
			.account("666").itemId(1333).buy(false).qty(10).spent(170_000).atMin(now).atMax(now).quality(Quality.LIVE).build();
		sync.applyRemote(java.util.Arrays.asList(sell, fill));
		sync.applyRemote(java.util.Arrays.asList(sell, fill));
		long after = rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton("666")).join().getTotal().getProfit();
		assertEquals("one sale, counted once", before + 20_000 - 10 * 340, after);
		assertTrue("remote lines aren't pushed back", sync.pending(100_000).stream()
			.noneMatch(o -> o.getRecord() instanceof com.flippingutilities.v2.model.FillRecord
				&& ((com.flippingutilities.v2.model.FillRecord) o.getRecord()).getTradeId().equals("w3-sync-sell")));
	}

	static TradeRecord open(String id, int slot, long total, long filled, long at)
	{
		return TradeRecord.builder().id(id).account(null).itemId(1333).buy(true).slot(slot).offerPrice(15_000L).totalQty(total)
			.filledQty(filled).spent(filled * 15_000).state(TradeState.ACTIVE).createdAt(at - 1000).updatedAt(at).source("plugin")
			.build();
	}

	static TradeRecord trade(String id, boolean buy, long qty, long spent, long at)
	{
		return TradeRecord.builder().id(id).account(null).itemId(1333).buy(buy).slot(0).offerPrice(spent / qty).totalQty(qty)
			.filledQty(qty).spent(spent).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
	}

	static boolean hasOffer(AccountData d, String uuid)
	{
		for (FlippingItem i : d.getTrades())
		{
			for (OfferEvent o : i.getHistory().getCompressedOfferEvents())
			{
				if (uuid.equals(o.getUuid()))
				{
					return true;
				}
			}
		}
		return false;
	}

	/** What 1.x does when it records an offer: adds it to the item's history and rewrites the file. */
	static void addV1Offer(Path file, String uuid, int itemId, boolean buy, int qty, int price, long at) throws IOException
	{
		AccountData d = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), AccountData.class);
		FlippingItem item = d.getTrades().get(0);
		OfferEvent o = item.getHistory().getCompressedOfferEvents().get(0).clone();
		o.setUuid(uuid);
		o.setBuy(buy);
		o.setCurrentQuantityInTrade(qty);
		o.setTotalQuantityInTrade(qty);
		o.setPrice(price);
		o.setListedPrice(price);
		o.setTime(java.time.Instant.ofEpochMilli(at));
		o.setTradeStartedAt(java.time.Instant.ofEpochMilli(at - 60_000));
		o.setState(buy ? net.runelite.api.GrandExchangeOfferState.BOUGHT : net.runelite.api.GrandExchangeOfferState.SOLD);
		item.getHistory().getCompressedOfferEvents().add(o);
		Files.write(file, GSON.toJson(d).getBytes(StandardCharsets.UTF_8));
	}
}
