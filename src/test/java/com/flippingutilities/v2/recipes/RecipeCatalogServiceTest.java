package com.flippingutilities.v2.recipes;

import com.flippingutilities.Logged;
import com.google.gson.Gson;
import net.runelite.client.util.Filepath;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class RecipeCatalogServiceTest
{
	private static final Gson GSON = new Gson();
	private static final String URL = "https://raw.example/osrs-datasets/master/catalog.json";

	private Path dir;
	private final AtomicLong now = new AtomicLong(1_000_000_000L);
	private final List<Request> requests = new ArrayList<>();
	private Function<Request, Response.Builder> server;
	private int bundledVersion;

	@Before
	public void setUp() throws IOException
	{
		dir = Files.createTempDirectory("recipes");
		bundledVersion = RecipeCatalogService.loadBundled(GSON).getVersion();
	}

	@After
	public void tearDown() throws IOException
	{
		try (Stream<Path> s = Files.walk(dir))
		{
			s.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
		}
	}

	private RecipeCatalogService service()
	{
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
			synchronized (requests)
			{
				requests.add(chain.request());
			}
			if (server == null)
			{
				throw new IOException("offline");
			}
			return server.apply(chain.request()).request(chain.request()).protocol(Protocol.HTTP_1_1).build();
		}).build();
		return new RecipeCatalogService(GSON, http, Filepath.Unchecked.getRooted(dir), now::get, URL);
	}

	private RecipeCatalogService loaded()
	{
		RecipeCatalogService s = service();
		s.load();
		return s;
	}

	private static String catalog(int version, String extraRecipeId)
	{
		return "{\"format\":1,\"game\":\"osrs\",\"version\":" + version + ",\"hash\":\"h" + version + "\",\"recipes\":["
			+ "{\"id\":\"" + extraRecipeId + "\",\"name\":\"Remote\",\"family\":\"make\",\"in\":[{\"id\":1,\"q\":1}],\"out\":[{\"id\":2,\"q\":1}]}]}";
	}

	private static Response.Builder ok(String body, String etag)
	{
		return new Response.Builder().code(200).message("OK").header("ETag", etag)
			.body(ResponseBody.create(MediaType.parse("application/json"), body));
	}

	private static Response.Builder status(int code)
	{
		return new Response.Builder().code(code).message("x").body(ResponseBody.create(null, ""));
	}

	private static boolean await(RecipeCatalogService s, boolean force) throws Exception
	{
		return s.refresh(force).get(5, TimeUnit.SECONDS);
	}

	@Test
	public void defaultUrlIsTheOsrsDatasetsCatalogOnGitHub()
	{
		assertEquals("https://raw.githubusercontent.com/Flipping-Utilities/osrs-datasets/master/catalog.json",
			RecipeCatalogService.DEFAULT_URL);
	}

	@Test
	public void downloadsANewerCatalogWithoutAnyLoginAndCachesIt() throws Exception
	{
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2"), "\"v-next\"");
		RecipeCatalogService s = loaded();
		List<RecipeCatalog> seen = new ArrayList<>();
		s.addListener(seen::add);
		assertTrue(await(s, false));
		assertEquals(bundledVersion + 1, s.current().getVersion());
		assertEquals(1, seen.size());
		assertEquals(com.flippingutilities.utilities.HttpHeaders.userAgent(), requests.get(0).header("User-Agent"));
		assertNull(requests.get(0).header("If-None-Match"));
		assertTrue(Files.exists(dir.resolve(RecipeCatalogService.CACHE_FILE)));

		// throttled: no second request within the interval
		assertFalse(await(s, false));
		assertEquals(1, requests.size());

		// forced: conditional request, 304 keeps the cached catalog
		server = r -> status(304);
		assertFalse(await(s, true));
		assertEquals("\"v-next\"", requests.get(1).header("If-None-Match"));
		assertEquals(bundledVersion + 1, s.current().getVersion());

		// a new session starts from the cache without a request
		RecipeCatalogService next = service();
		assertEquals("nothing is parsed before it is asked to", 0, next.current().size());
		next.load();
		assertEquals(bundledVersion + 1, next.current().getVersion());
		assertEquals(2, requests.size());

		// and its first refresh is throttled by the persisted fetch time
		assertFalse(await(next, false));
		assertEquals(2, requests.size());
		now.addAndGet(RecipeCatalogService.REFRESH_INTERVAL_MS);
		server = r -> status(304);
		assertFalse(await(next, false));
		assertEquals(3, requests.size());
		assertEquals(bundledVersion + 1, next.current().getVersion());
	}

	@Test
	public void aCacheOlderThanTheCompiledInCatalogIsDownloadedInFull() throws Exception
	{
		if (bundledVersion < 2)
		{
			return;
		}
		Files.write(dir.resolve(RecipeCatalogService.CACHE_FILE),
			catalog(bundledVersion - 1, "r:1>2").getBytes(StandardCharsets.UTF_8));
		Files.write(dir.resolve(RecipeCatalogService.META_FILE),
			("{\"etag\":\"\\\"old\\\"\",\"version\":" + (bundledVersion - 1) + ",\"fetchedAt\":0}").getBytes(StandardCharsets.UTF_8));
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2"), "\"new\"");
		RecipeCatalogService s = service();
		s.load();
		assertSame(s.bundled(), s.current());
		assertTrue(await(s, false));
		assertNull(requests.get(0).header("If-None-Match"));
		assertEquals(bundledVersion + 1, s.current().getVersion());
	}

	@Test
	public void keepsTheCompiledInCatalogOnAnyError() throws Exception
	{
		RecipeCatalogService s = service();
		server = r -> status(500);
		assertFalse(await(s, true));
		server = r -> ok("<html>gateway</html>", "\"x\"");
		assertFalse(await(s, true));
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2").replace("\"format\":1", "\"format\":99"), "\"x\"");
		assertFalse(await(s, true));
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2").replace("\"q\":1}],\"out\"", "\"q\":-1}],\"out\""), "\"x\"");
		assertFalse(await(s, true));
		server = null;
		assertFalse(await(s, true));
		assertSame(s.bundled(), s.current());
		assertFalse(Files.exists(dir.resolve(RecipeCatalogService.CACHE_FILE)));
	}

	/** refresh() is called from the client thread: reading and parsing the cached catalog happens on {@code io}. */
	@Test
	public void refreshReadsTheCacheOffTheCallingThread() throws Exception
	{
		Files.write(dir.resolve(RecipeCatalogService.CACHE_FILE),
			catalog(bundledVersion + 1, "r:1>2").getBytes(StandardCharsets.UTF_8));
		Files.write(dir.resolve(RecipeCatalogService.META_FILE),
			("{\"etag\":\"\\\"e\\\"\",\"version\":" + (bundledVersion + 1) + ",\"fetchedAt\":" + now.get() + "}")
				.getBytes(StandardCharsets.UTF_8));
		List<Runnable> io = new ArrayList<>();
		OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
			throw new IOException("no request expected");
		}).build();
		RecipeCatalogService s = new RecipeCatalogService(GSON, http, Filepath.Unchecked.getRooted(dir), now::get, URL,
			io::add);
		java.util.concurrent.CompletableFuture<Boolean> f = s.refresh(false);
		assertFalse("nothing ran on the caller", f.isDone());
		assertEquals("not even the compiled-in catalog", 0, s.current().size());
		assertEquals(1, io.size());
		io.get(0).run();
		assertFalse("throttled by the persisted fetch time: no download", f.get(5, TimeUnit.SECONDS));
		assertEquals(bundledVersion + 1, s.current().getVersion());
		assertSame("the compiled-in catalog is parsed once per class loader", s.bundled(), loaded().bundled());
	}

	@Test
	public void neverDowngradesBelowTheCompiledInCatalog() throws Exception
	{
		server = r -> ok(catalog(Math.max(1, bundledVersion - 1), "r:1>2"), "\"old\"");
		RecipeCatalogService s = service();
		if (bundledVersion > 1)
		{
			assertFalse(await(s, true));
			assertSame(s.bundled(), s.current());
		}
		// a corrupt cache file is ignored too
		Files.write(dir.resolve(RecipeCatalogService.CACHE_FILE), "{broken".getBytes(StandardCharsets.UTF_8));
		assertNull(s.readCache());
	}

	/** The wait for a refresh ends, and the next one is tried. */
	@Test
	public void anErrorInARefreshIsAFailedRefresh() throws Exception
	{
		boolean[] fail = {true};
		RecipeCatalogService s = new RecipeCatalogService(GSON, new OkHttpClient.Builder().addInterceptor(chain ->
			ok(catalog(bundledVersion + 1, "r"), "e").request(chain.request()).protocol(Protocol.HTTP_1_1).build()).build(),
			Filepath.Unchecked.getRooted(dir), () ->
			{
				if (fail[0])
				{
					throw new NoClassDefFoundError("catalog boom");
				}
				return now.get();
			}, URL);
		try (Logged log = new Logged())
		{
			assertEquals(false, await(s, true));
			assertEquals(1, log.count("catalog boom"));
		}
		fail[0] = false;
		assertEquals(true, await(s, true));
	}
}
