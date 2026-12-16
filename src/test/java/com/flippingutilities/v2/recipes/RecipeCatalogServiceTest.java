package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.privacy.OsrsCloudAccess;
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
import java.util.concurrent.atomic.AtomicBoolean;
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
	private static final String URL = "https://assets.example/recipes/catalog.json";

	private Path dir;
	private final AtomicBoolean loggedIn = new AtomicBoolean();
	private final AtomicBoolean allowed = new AtomicBoolean();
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
		return new RecipeCatalogService(GSON, http, Filepath.Unchecked.getRooted(dir),
			new OsrsCloudAccess(loggedIn::get, allowed::get), now::get, URL);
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
	public void noRequestWithoutLoginOrConsent() throws Exception
	{
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2"), "\"a\"");
		RecipeCatalogService s = service();
		assertFalse(await(s, true));
		assertTrue(requests.isEmpty());
		assertSame(s.bundled(), s.current());
	}

	@Test
	public void downloadsANewerCatalogWhenLoggedInAndCachesIt() throws Exception
	{
		loggedIn.set(true);
		server = r -> ok(catalog(bundledVersion + 1, "r:1>2"), "\"v-next\"");
		RecipeCatalogService s = service();
		List<RecipeCatalog> seen = new ArrayList<>();
		s.addListener(seen::add);
		assertTrue(await(s, false));
		assertEquals(bundledVersion + 1, s.current().getVersion());
		assertEquals(1, seen.size());
		assertTrue(Files.exists(dir.resolve(RecipeCatalogService.CACHE_FILE)));

		// throttled: no second request within the interval
		assertFalse(await(s, false));
		assertEquals(1, requests.size());

		// forced: conditional request, 304 keeps the cached catalog
		server = r -> status(304);
		assertFalse(await(s, true));
		assertEquals("\"v-next\"", requests.get(1).header("If-None-Match"));
		assertEquals(bundledVersion + 1, s.current().getVersion());

		// a new session starts from the cache without a request, and only while allowed
		RecipeCatalogService next = service();
		assertSame(next.bundled(), next.current());
		next.onAccessChanged();
		assertEquals(bundledVersion + 1, next.current().getVersion());
		loggedIn.set(false);
		next.onAccessChanged();
		assertSame(next.bundled(), next.current());
	}

	@Test
	public void consentWithoutLoginAlsoAllowsTheDownload() throws Exception
	{
		allowed.set(true);
		server = r -> ok(catalog(bundledVersion + 2, "r:1>2"), "\"b\"");
		RecipeCatalogService s = service();
		assertTrue(await(s, false));
		assertEquals(bundledVersion + 2, s.current().getVersion());
	}

	@Test
	public void keepsTheCompiledInCatalogOnAnyError() throws Exception
	{
		loggedIn.set(true);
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

	@Test
	public void neverDowngradesBelowTheCompiledInCatalog() throws Exception
	{
		loggedIn.set(true);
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
}
