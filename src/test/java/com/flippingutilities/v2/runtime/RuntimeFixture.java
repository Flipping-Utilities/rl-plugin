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

/** Fixture of the runtime tests over copies of the real files (skipped without the corpus). */
abstract class RuntimeFixture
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
