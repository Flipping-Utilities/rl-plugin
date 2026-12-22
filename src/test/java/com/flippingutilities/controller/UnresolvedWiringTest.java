package com.flippingutilities.controller;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.ingame.MissingBuyHint;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.utilities.WikiRequest;
import com.flippingutilities.utilities.WikiRequestWrapper;
import com.google.gson.Gson;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * W4 over the running ledger: the detectors start once 2.0's ledger is open, their suggestions reach the sidebar
 * through the delegating sources, and they stop (no suggestions, no chat hint) when 2.0 stops. Skipped without the
 * corpus.
 */
public class UnresolvedWiringTest
{
	static final String HASH = "123456789";
	private ScheduledExecutorService scheduler;
	private V2Runtime rt;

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

	static Path corpus()
	{
		String p = System.getProperty("v2.corpus", System.getenv("V2_CORPUS"));
		return (p != null ? Paths.get(p) : Paths.get("corpus-not-set")).toAbsolutePath().normalize();
	}

	@SuppressWarnings("unchecked")
	static <T> T nothing(Class<T> type)
	{
		return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> null);
	}

	@Test
	public void suggestionsFollowTheRuntime() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus().resolve("Pak hem.json")));
		Path root = Files.createTempDirectory("w3-unresolved-");
		Files.copy(corpus().resolve("Pak hem.json"), root.resolve("Pak hem.json"), StandardCopyOption.COPY_ATTRIBUTES);
		scheduler = Executors.newSingleThreadScheduledExecutor();

		AtomicReference<MissingBuyHint> hint = new AtomicReference<>();
		AtomicLong seen = new AtomicLong();
		UnresolvedWiring w = new UnresolvedWiring(new UnresolvedWiring.Deps()
		{
			@Override
			public RecipeCatalog catalog()
			{
				return null;
			}

			@Override
			public void missingBuyHint(MissingBuyHint h)
			{
				hint.set(h);
			}

			@Override
			public Integer limit(int itemId)
			{
				return null;
			}

			@Override
			public long lastSeen()
			{
				return seen.get();
			}

			@Override
			public void saveLastSeen(long at)
			{
				seen.set(at);
			}
		}, id -> "Item " + id, id -> HASH.equals(id) ? "Pak hem" : id, s -> 0L, s -> null);
		w.ledger(nothing(LedgerSource.class));
		w.actions(nothing(SidebarActions.class));
		UnresolvedSource source = w.source();
		assertEquals("nothing before 2.0 runs", 0, source.unresolved(AccountScope.of(HASH)).getOlderCount());

		rt = new V2Runtime(new V2Runtime.Host()
		{
			final SelfCheckMetrics metrics = new SelfCheckMetrics();

			@Override
			public Gson gson()
			{
				return RuneLiteAPI.GSON;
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
			}

			@Override
			public void giveBack(String displayName, boolean reload)
			{
			}

			@Override
			public void beforeV1Write(String displayName)
			{
			}

			@Override
			public void v1Fields(String displayName, AccountData target)
			{
			}

			@Override
			public SelfCheckMetrics metrics()
			{
				return metrics;
			}
		}, scheduler, StoreOptions.builder().fsync(false).build());
		w.runtimeChanged(rt);
		rt.start().join();
		rt.onLogin(HASH, "Pak hem", System.currentTimeMillis());
		long end = System.currentTimeMillis() + 180_000;
		UnresolvedSnapshot snap = null;
		while (System.currentTimeMillis() < end)
		{
			MigrationStatus st = rt.statuses().get("Pak hem.json");
			snap = source.unresolved(AccountScope.of(HASH));
			if (st != null && st.isUpgraded() && !snap.isScanning() && snap.getOlderCount() + snap.getRows().size() > 0)
			{
				break;
			}
			Thread.sleep(100);
		}
		assertNotNull(snap);
		System.out.println("[unresolved] rows " + snap.getRows().size() + " older " + snap.getOlderCount() + " kinds "
			+ snap.getRows().stream().map(r -> r.getKind() + "").distinct().collect(java.util.stream.Collectors.toList()));
		assertTrue("the upgraded account's history gets suggestions: " + snap, snap.getOlderCount() + snap.getRows().size() > 0);
		// everything a conversion brings in is from before 2.0: Unresolved › Older than 2.0, not the inbox
		assertEquals("nothing in the inbox right after the upgrade: " + snap.getRows(), 0, snap.getRows().size());
		assertTrue("the version moves with the detectors", w.version() != 0);
		assertNotNull("the [Flip] chat hint is hooked", hint.get());

		w.runtimeChanged(null);
		assertNull("the chat hint is cleared when 2.0 stops", hint.get());
		assertEquals(0, source.unresolved(AccountScope.of(HASH)).getOlderCount());
		assertEquals(0, w.version());
	}

	/** The service reads the latest wiki prices (instant-buy, else instant-sell), not none. */
	@Test
	public void pricesAreTheLatestWikiPrices()
	{
		WikiRequest request = new WikiRequest();
		Map<Integer, WikiItemMargins> data = new HashMap<>();
		data.put(1, margins(120L, 100L));
		data.put(2, margins(null, 90L));
		data.put(3, margins(0L, null));
		request.setData(data);
		WikiRequestWrapper wiki = new WikiRequestWrapper(request, null);
		assertEquals(Long.valueOf(120), UnresolvedWiring.latestPrice(wiki, 1));
		assertEquals(Long.valueOf(90), UnresolvedWiring.latestPrice(wiki, 2));
		assertNull(UnresolvedWiring.latestPrice(wiki, 3));
		assertNull(UnresolvedWiring.latestPrice(wiki, 4));
		assertNull("before the first wiki fetch", UnresolvedWiring.latestPrice(null, 1));
		assertNull(UnresolvedWiring.latestPrice(new WikiRequestWrapper(new WikiRequest(), null), 1));

		UnresolvedWiring.Deps deps = nothing(UnresolvedWiring.Deps.class);
		UnresolvedWiring.Deps priced = (UnresolvedWiring.Deps) Proxy.newProxyInstance(UnresolvedWiring.Deps.class.getClassLoader(),
			new Class<?>[]{UnresolvedWiring.Deps.class}, (p, m, a) -> m.getName().equals("latestPrice") ? UnresolvedWiring.latestPrice(wiki, (int) a[0]) : null);
		assertNull(UnresolvedWiring.options(deps, id -> null, a -> a).build().getPrices().unitValue(1, 0));
		assertEquals(Long.valueOf(120), UnresolvedWiring.options(priced, id -> null, a -> a).build().getPrices().unitValue(1, 0));
	}

	private static WikiItemMargins margins(Long high, Long low)
	{
		WikiItemMargins m = new WikiItemMargins();
		m.setHigh(high);
		m.setLow(low);
		return m;
	}
}
