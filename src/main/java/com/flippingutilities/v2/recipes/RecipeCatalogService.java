package com.flippingutilities.v2.recipes;

import com.flippingutilities.utilities.HttpHeaders;
import com.google.gson.Gson;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

import java.io.FilterReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.Reader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Holds the recipe catalog in use.
 *
 * <ul>
 * <li>Start: none ({@link RecipeCatalog#empty}) until {@link #load} read the compiled-in one (resource {@value
 * #RESOURCE}), or the cached download when it is newer. The plugin calls it on its IO thread before 2.0 starts.</li>
 * <li>A newer catalog is downloaded from {@value #DEFAULT_URL} (the public Flipping-Utilities/osrs-datasets repository
 * on GitHub, no account or consent involved) at most every {@link #REFRESH_INTERVAL_MS} ms, with an ETag check, and
 * cached on disk ({@value #CACHE_FILE}, {@value #META_FILE}).</li>
 * <li>A remote or cached catalog is used only when it parses, validates, has a supported format and a version at least
 * the compiled-in one; any error keeps the current catalog.</li>
 * </ul>
 * Thread-safe: {@link #current()} is a volatile read; listeners run on the thread that swapped the catalog.
 * {@link #refresh} does its disk reads and parsing on {@code io} (by default OkHttp's dispatcher threads): it is called
 * from the client thread at start, and a cached download can be megabytes of JSON.
 */
@Slf4j
public class RecipeCatalogService
{
	public static final String DEFAULT_URL = "https://raw.githubusercontent.com/Flipping-Utilities/osrs-datasets/master/catalog.json";
	public static final String RESOURCE = "/com/flippingutilities/v2/recipes/catalog.json";
	public static final String CACHE_FILE = "recipe-catalog.special.json";
	public static final String META_FILE = "recipe-catalog.meta.special.json";
	public static final long REFRESH_INTERVAL_MS = 6 * 60 * 60 * 1000L;
	/** A remote catalog bigger than this is refused (the compiled-in one is ~0.5 MB). */
	static final long MAX_BYTES = 8L * 1024 * 1024;
	/**
	 * The compiled-in catalog of this jar, parsed once per class loader: a plugin restart (toggled off and on) doesn't
	 * parse it again. Catalogs are immutable once built.
	 */
	private static volatile RecipeCatalog sharedBundled;

	private final Gson gson;
	private final OkHttpClient http;
	private final Filepath dir;
	private final LongSupplier clock;
	private final String url;
	private final Executor io;
	private volatile RecipeCatalog bundled = RecipeCatalog.empty();
	private final List<Consumer<RecipeCatalog>> listeners = new CopyOnWriteArrayList<>();
	private volatile RecipeCatalog current = bundled;
	private volatile long lastAttemptAt;
	private volatile boolean inFlight;

	public RecipeCatalogService(Gson gson, OkHttpClient http, Filepath dir, LongSupplier clock, String url)
	{
		this(gson, http, dir, clock, url, http.dispatcher().executorService());
	}

	public RecipeCatalogService(Gson gson, OkHttpClient http, Filepath dir, LongSupplier clock, String url, Executor io)
	{
		this.gson = gson;
		this.http = http;
		this.dir = dir;
		this.clock = clock;
		this.url = url;
		this.io = io;
	}

	/**
	 * Reads the compiled-in catalog, or the cached download when it is newer; does nothing when it did already. Blocking
	 * (parsing takes a while, and the disk): never on the EDT or the client thread. Throws IllegalStateException when the
	 * jar's catalog is broken (a build error): recipes stay off.
	 */
	public void load()
	{
		synchronized (this)
		{
			if (bundled.size() > 0)
			{
				return;
			}
			bundled = sharedBundled(gson);
		}
		RecipeCatalog cached = readCache();
		swap(cached != null && cached.getVersion() >= bundled.getVersion() ? cached : bundled);
	}

	private static RecipeCatalog sharedBundled(Gson gson)
	{
		RecipeCatalog c = sharedBundled;
		if (c == null)
		{
			synchronized (RecipeCatalogService.class)
			{
				c = sharedBundled;
				if (c == null)
				{
					c = sharedBundled = loadBundled(gson);
				}
			}
		}
		return c;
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
			return RecipeCatalog.parse(gson, new InputStreamReader(in, StandardCharsets.UTF_8));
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
	 * Uses the cached download, then downloads a newer catalog when due (or {@code force}). Completes with true when
	 * the catalog in use changed. Never completes exceptionally. Returns at once: the work runs on {@code io}.
	 */
	public CompletableFuture<Boolean> refresh(boolean force)
	{
		CompletableFuture<Boolean> result = new CompletableFuture<>();
		try
		{
			io.execute(() ->
			{
				try
				{
					refreshNow(force, result);
				}
				catch (Throwable e)
				{
					log.warn("recipe catalog refresh failed", e);
					result.complete(false);
				}
			});
		}
		catch (RejectedExecutionException e)
		{
			// the client is shutting down
			result.complete(false);
		}
		return result;
	}

	private void refreshNow(boolean force, CompletableFuture<Boolean> result)
	{
		load();
		Meta meta;
		synchronized (this)
		{
			long now = clock.getAsLong();
			if (inFlight || (!force && now - lastAttemptAt < REFRESH_INTERVAL_MS))
			{
				result.complete(false);
				return;
			}
			meta = readMeta();
			long last = Math.max(lastAttemptAt, meta == null ? 0 : meta.fetchedAt);
			if (!force && now - last < REFRESH_INTERVAL_MS)
			{
				result.complete(false);
				return;
			}
			inFlight = true;
			lastAttemptAt = now;
		}
		try
		{
			download(meta, result);
		}
		catch (Throwable e)
		{
			inFlight = false; // nothing left: else no download would ever be tried again
			throw e;
		}
	}

	private void download(Meta meta, CompletableFuture<Boolean> result)
	{
		// OkHttp asks for gzip on its own: GitHub then answers with a weak ETag, which it honours in If-None-Match as long as
		// the request asks for gzip again (it always does)
		Request.Builder req = new Request.Builder().url(url).header("Accept", "application/json")
			.header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent());
		// a cache older than the compiled-in catalog (plugin update) is useless: download in full
		boolean haveCache = meta != null && meta.etag != null && meta.version >= bundled.getVersion()
			&& dir.joinSegment(CACHE_FILE).exists();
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
				catch (Throwable e)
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
			RecipeCatalog c = RecipeCatalog.parse(gson, limited(r));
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

	/** Fails when more than {@link #MAX_BYTES} characters are read. */
	private static Reader limited(Reader r)
	{
		return new FilterReader(r)
		{
			private long read;

			@Override
			public int read(char[] buf, int off, int len) throws IOException
			{
				int n = super.read(buf, off, len);
				read += Math.max(0, n);
				if (read > MAX_BYTES)
				{
					throw new IOException("recipe catalog too large");
				}
				return n;
			}
		};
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
