package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.privacy.OsrsCloudAccess;
import com.google.gson.Gson;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Holds the recipe catalog in use.
 *
 * <ul>
 * <li>Default: the compiled-in catalog (resource {@value #RESOURCE}), for everyone. Nothing is downloaded.</li>
 * <li>When {@link OsrsCloudAccess} allows it (logged in to osrs.cloud, or "Allow osrs.cloud requests without login"
 * on), a newer catalog is downloaded from {@value #DEFAULT_URL} at most every {@link #REFRESH_INTERVAL_MS} ms, with
 * an ETag check, and cached on disk ({@value #CACHE_FILE}, {@value #META_FILE}). The cached copy is only used while
 * access is allowed.</li>
 * <li>A remote or cached catalog is used only when it parses, validates, has a supported format and a version at least
 * the compiled-in one; any error keeps the current catalog.</li>
 * </ul>
 * Thread-safe: {@link #current()} is a volatile read; listeners run on the thread that swapped the catalog.
 */
@Slf4j
public class RecipeCatalogService
{
	public static final String DEFAULT_URL = "https://assets.osrs.cloud/recipes/catalog.json";
	public static final String RESOURCE = "/com/flippingutilities/v2/recipes/catalog.json";
	public static final String CACHE_FILE = "recipe-catalog.special.json";
	public static final String META_FILE = "recipe-catalog.meta.special.json";
	public static final long REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L;
	/** A remote catalog bigger than this is refused (the compiled-in one is ~0.5 MB). */
	static final long MAX_BYTES = 8L * 1024 * 1024;

	private final Gson gson;
	private final OkHttpClient http;
	private final Filepath dir;
	private final OsrsCloudAccess access;
	private final LongSupplier clock;
	private final String url;
	private final RecipeCatalog bundled;
	private final List<Consumer<RecipeCatalog>> listeners = new CopyOnWriteArrayList<>();
	private volatile RecipeCatalog current;
	private volatile long lastAttemptAt;
	private volatile boolean inFlight;

	public RecipeCatalogService(Gson gson, OkHttpClient http, Filepath dir, OsrsCloudAccess access, LongSupplier clock, String url)
	{
		this.gson = gson;
		this.http = http;
		this.dir = dir;
		this.access = access;
		this.clock = clock;
		this.url = url;
		this.bundled = loadBundled(gson);
		this.current = bundled;
	}

	/** The compiled-in catalog. Throws IllegalStateException when the jar's catalog is broken (a build error, caught by tests). */
	public static RecipeCatalog loadBundled(Gson gson)
	{
		try (InputStream in = RecipeCatalogService.class.getResourceAsStream(RESOURCE))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing " + RESOURCE);
			}
			return RecipeCatalog.parse(gson, readAll(new InputStreamReader(in, StandardCharsets.UTF_8)));
		}
		catch (IOException | RecipeCatalog.CatalogException e)
		{
			throw new IllegalStateException("compiled-in recipe catalog is broken", e);
		}
	}

	public RecipeCatalog current()
	{
		return current;
	}

	public RecipeCatalog bundled()
	{
		return bundled;
	}

	public void addListener(Consumer<RecipeCatalog> listener)
	{
		listeners.add(listener);
	}

	/**
	 * Re-evaluates the source after a login/logout or a privacy setting change: switches to the cached remote copy when
	 * allowed (no request), back to the compiled-in catalog when not.
	 */
	public void onAccessChanged()
	{
		if (!access.isAllowed())
		{
			if (current != bundled)
			{
				log.debug("recipe catalog: back to the compiled-in catalog ({})", access.reason());
				swap(bundled);
			}
			return;
		}
		if (current != bundled)
		{
			return; // already on a downloaded catalog
		}
		RecipeCatalog cached = readCache();
		if (cached != null && isNewer(cached))
		{
			swap(cached);
		}
	}

	/**
	 * Downloads a newer catalog when allowed and due (or {@code force}). Completes with true when the catalog in use
	 * changed. Never completes exceptionally.
	 */
	public CompletableFuture<Boolean> refresh(boolean force)
	{
		onAccessChanged();
		if (!access.isAllowed())
		{
			return CompletableFuture.completedFuture(false);
		}
		long now = clock.getAsLong();
		if (inFlight || (!force && now - lastAttemptAt < REFRESH_INTERVAL_MS))
		{
			return CompletableFuture.completedFuture(false);
		}
		Meta meta = readMeta();
		long last = Math.max(lastAttemptAt, meta == null ? 0 : meta.fetchedAt);
		if (inFlight || (!force && now - last < REFRESH_INTERVAL_MS))
		{
			return CompletableFuture.completedFuture(false);
		}
		inFlight = true;
		lastAttemptAt = now;
		CompletableFuture<Boolean> result = new CompletableFuture<>();
		Request.Builder req = new Request.Builder().url(url).header("Accept", "application/json");
		boolean haveCache = meta != null && meta.etag != null && dir.joinSegment(CACHE_FILE).exists();
		if (haveCache)
		{
			req.header("If-None-Match", meta.etag);
		}
		http.newCall(req.build()).enqueue(new Callback()
		{
			@Override
			public void onFailure(Call call, IOException e)
			{
				log.debug("recipe catalog download failed: {}", e.toString());
				inFlight = false;
				result.complete(false);
			}

			@Override
			public void onResponse(Call call, Response response)
			{
				boolean changed = false;
				try (Response res = response)
				{
					changed = handle(res, meta);
				}
				catch (Exception e)
				{
					log.debug("recipe catalog download failed", e);
				}
				finally
				{
					inFlight = false;
					result.complete(changed);
				}
			}
		});
		return result;
	}

	private boolean handle(Response res, Meta oldMeta) throws IOException
	{
		long now = clock.getAsLong();
		if (res.code() == 304)
		{
			writeMeta(new Meta(oldMeta.etag, oldMeta.version, now));
			RecipeCatalog cached = readCache();
			return cached != null && isNewer(cached) && swap(cached);
		}
		if (!res.isSuccessful())
		{
			log.debug("recipe catalog download: HTTP {}", res.code());
			return false;
		}
		ResponseBody body = res.body();
		if (body == null || body.contentLength() > MAX_BYTES)
		{
			return false;
		}
		String json = readAll(body.charStream(), MAX_BYTES);
		RecipeCatalog remote;
		try
		{
			remote = RecipeCatalog.parse(gson, json);
		}
		catch (RecipeCatalog.CatalogException e)
		{
			log.warn("ignoring the downloaded recipe catalog: {}", e.getMessage());
			return false;
		}
		if (remote.getVersion() < bundled.getVersion() || remote.getVersion() < current.getVersion())
		{
			// never go back to an older catalog (review M23): only the bundled one or newer, and never below what's in use
			log.debug("ignoring downloaded recipe catalog v{}: older than v{} in use (compiled-in v{})", remote.getVersion(),
				current.getVersion(), bundled.getVersion());
			return false;
		}
		if (!remote.getProblems().isEmpty())
		{
			log.warn("downloaded recipe catalog v{}: {} invalid entries dropped, first: {}", remote.getVersion(),
				remote.getProblems().size(), remote.getProblems().get(0));
		}
		writeCache(json);
		writeMeta(new Meta(res.header("ETag"), remote.getVersion(), now));
		if (!access.isAllowed())
		{
			return false; // the user logged out or turned the setting off while downloading
		}
		return swap(remote);
	}

	private boolean isNewer(RecipeCatalog c)
	{
		return c.getVersion() >= bundled.getVersion() && c.getVersion() >= current.getVersion()
			&& (c.getVersion() != current.getVersion() || !java.util.Objects.equals(c.getHash(), current.getHash()));
	}

	private synchronized boolean swap(RecipeCatalog c)
	{
		if (c == current)
		{
			return false;
		}
		log.info("using recipe catalog v{} ({} recipes{})", c.getVersion(), c.size(), c == bundled ? ", compiled-in" : "");
		current = c;
		for (Consumer<RecipeCatalog> l : listeners)
		{
			try
			{
				l.accept(c);
			}
			catch (RuntimeException e)
			{
				log.warn("recipe catalog listener failed", e);
			}
		}
		return true;
	}

	RecipeCatalog readCache()
	{
		Filepath f = dir.joinSegment(CACHE_FILE);
		if (!f.exists())
		{
			return null;
		}
		try (Reader r = f.openReader())
		{
			RecipeCatalog c = RecipeCatalog.parse(gson, readAll(r, MAX_BYTES));
			return c.getVersion() >= bundled.getVersion() ? c : null;
		}
		catch (IOException | RecipeCatalog.CatalogException | RuntimeException e)
		{
			log.debug("ignoring the cached recipe catalog: {}", e.toString());
			return null;
		}
	}

	private Meta readMeta()
	{
		Filepath f = dir.joinSegment(META_FILE);
		if (!f.exists())
		{
			return null;
		}
		try (Reader r = f.openReader())
		{
			return gson.fromJson(r, Meta.class);
		}
		catch (IOException | RuntimeException e)
		{
			return null;
		}
	}

	private void writeCache(String json) throws IOException
	{
		writeAtomically(CACHE_FILE, json);
	}

	private void writeMeta(Meta meta) throws IOException
	{
		writeAtomically(META_FILE, gson.toJson(meta));
	}

	private void writeAtomically(String name, String content) throws IOException
	{
		dir.createDirectories();
		Filepath tmp = dir.joinSegment(name + ".tmp");
		tmp.write(content.getBytes(StandardCharsets.UTF_8));
		tmp.moveTo(dir.joinSegment(name), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
	}

	private static String readAll(Reader r) throws IOException
	{
		return readAll(r, Long.MAX_VALUE);
	}

	private static String readAll(Reader r, long maxChars) throws IOException
	{
		StringBuilder sb = new StringBuilder();
		char[] buf = new char[16384];
		int n;
		while ((n = r.read(buf)) > 0)
		{
			sb.append(buf, 0, n);
			if (sb.length() > maxChars)
			{
				throw new IOException("recipe catalog too large");
			}
		}
		return sb.toString();
	}

	static final class Meta
	{
		String etag;
		int version;
		long fetchedAt;

		Meta(String etag, int version, long fetchedAt)
		{
			this.etag = etag;
			this.version = version;
			this.fetchedAt = fetchedAt;
		}
	}
}
