package com.flippingutilities.v2.live;

import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.utilities.WikiDataSource;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSyntaxException;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * Fetches the wiki's bulk 1h / 6h / 24h average endpoints, used to value holdings ("if sold now") and for the 24h
 * volume. These are one request each for every item, and the windows move slowly, so they are refreshed rarely:
 * 1h every 10 minutes, 6h every 30, 24h every hour, and only while {@code shouldFetch} holds (someone may look).
 */
@Slf4j
public class WikiAveragesFetcher
{
	public interface Sink
	{
		/** Any argument may be null when that window wasn't refreshed. */
		void onAverages(Map<Integer, MarketPrices.Window> avg1h, Map<Integer, MarketPrices.Window> avg6h,
						Map<Integer, MarketPrices.Window> avg24h);
	}

	private enum Window
	{
		H1("1h", 10 * 60_000L),
		H6("6h", 30 * 60_000L),
		H24("24h", 60 * 60_000L);

		final String path;
		final long refreshMs;

		Window(String path, long refreshMs)
		{
			this.path = path;
			this.refreshMs = refreshMs;
		}
	}

	private final OkHttpClient httpClient;
	private final Gson gson;
	private final ScheduledExecutorService scheduler;
	private final Supplier<WikiDataSource> source;
	private final BooleanSupplier shouldFetch;
	private final Sink sink;
	private final long[] lastFetch = new long[Window.values().length];
	private final boolean[] inFlight = new boolean[Window.values().length];
	private WikiDataSource lastSource;
	private ScheduledFuture<?> task;

	public WikiAveragesFetcher(OkHttpClient httpClient, Gson gson, ScheduledExecutorService scheduler,
							   Supplier<WikiDataSource> source, BooleanSupplier shouldFetch, Sink sink)
	{
		this.httpClient = httpClient;
		this.gson = gson;
		this.scheduler = scheduler;
		this.source = source;
		this.shouldFetch = shouldFetch;
		this.sink = sink;
	}

	public void start()
	{
		// staggered so the three requests never go out in the same second
		task = scheduler.scheduleWithFixedDelay(this::tick, 3, 5, TimeUnit.SECONDS);
	}

	public void stop()
	{
		if (task != null)
		{
			task.cancel(false);
			task = null;
		}
	}

	private synchronized void tick()
	{
		try
		{
			if (!shouldFetch.getAsBoolean())
			{
				return;
			}
			WikiDataSource src = source.get();
			if (src != lastSource)
			{
				// another market: everything is stale
				java.util.Arrays.fill(lastFetch, 0);
				lastSource = src;
			}
			long now = System.currentTimeMillis();
			for (Window w : Window.values())
			{
				if (!inFlight[w.ordinal()] && now - lastFetch[w.ordinal()] >= w.refreshMs)
				{
					try
					{
						fetch(src, w);
					}
					catch (Throwable e)
					{
						inFlight[w.ordinal()] = false; // it never left
						lastFetch[w.ordinal()] = now - w.refreshMs + 60_000; // retry in a minute
						throw e;
					}
					return; // at most one request per tick
				}
			}
		}
		catch (Throwable e)
		{
			log.warn("wiki averages tick failed", e);
		}
	}

	private void fetch(WikiDataSource src, Window w)
	{
		inFlight[w.ordinal()] = true;
		String url = src.getLatestUrl().replaceAll("/latest$", "/" + w.path);
		Request request = new Request.Builder().header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent()).url(url).build();
		httpClient.newCall(request).enqueue(new Callback()
		{
			@Override
			public void onFailure(Call call, IOException e)
			{
				done(w, null, System.currentTimeMillis() - w.refreshMs + 60_000); // retry in a minute
			}

			@Override
			public void onResponse(Call call, Response response)
			{
				Map<Integer, MarketPrices.Window> parsed = null;
				try (response)
				{
					if (response.isSuccessful() && response.body() != null)
					{
						parsed = parse(gson, response.body().string());
					}
				}
				catch (Throwable e)
				{
					log.debug("could not read wiki {} averages", w.path, e);
				}
				done(w, parsed, parsed == null ? System.currentTimeMillis() - w.refreshMs + 60_000 : System.currentTimeMillis());
			}
		});
	}

	private void done(Window w, Map<Integer, MarketPrices.Window> parsed, long fetchedAt)
	{
		synchronized (this)
		{
			inFlight[w.ordinal()] = false;
			lastFetch[w.ordinal()] = fetchedAt;
		}
		if (parsed == null)
		{
			return;
		}
		sink.onAverages(w == Window.H1 ? parsed : null, w == Window.H6 ? parsed : null, w == Window.H24 ? parsed : null);
	}

	/** Parses {"data":{"4151":{"avgHighPrice":..,"highPriceVolume":..,"avgLowPrice":..,"lowPriceVolume":..}}}. */
	public static Map<Integer, MarketPrices.Window> parse(Gson gson, String json)
	{
		JsonObject root;
		try
		{
			root = gson.fromJson(json, JsonObject.class);
		}
		catch (JsonSyntaxException e)
		{
			return null;
		}
		if (root == null || !root.has("data") || !root.get("data").isJsonObject())
		{
			return null;
		}
		JsonObject data = root.getAsJsonObject("data");
		Map<Integer, MarketPrices.Window> out = new HashMap<>(data.size() * 2);
		for (Map.Entry<String, JsonElement> e : data.entrySet())
		{
			int id;
			try
			{
				id = Integer.parseInt(e.getKey());
			}
			catch (NumberFormatException ex)
			{
				continue;
			}
			if (!e.getValue().isJsonObject())
			{
				continue;
			}
			JsonObject o = e.getValue().getAsJsonObject();
			out.put(id, new MarketPrices.Window(price(o, "avgHighPrice"), volume(o, "highPriceVolume"),
				price(o, "avgLowPrice"), volume(o, "lowPriceVolume")));
		}
		return Collections.unmodifiableMap(out);
	}

	private static Long price(JsonObject o, String key)
	{
		JsonElement e = o.get(key);
		if (e == null || e.isJsonNull())
		{
			return null;
		}
		try
		{
			double v = e.getAsDouble();
			return v > 0 ? Math.round(v) : null;
		}
		catch (RuntimeException ex)
		{
			return null;
		}
	}

	private static long volume(JsonObject o, String key)
	{
		JsonElement e = o.get(key);
		if (e == null || e.isJsonNull())
		{
			return 0;
		}
		try
		{
			return Math.max(0, e.getAsLong());
		}
		catch (RuntimeException ex)
		{
			return 0;
		}
	}
}
