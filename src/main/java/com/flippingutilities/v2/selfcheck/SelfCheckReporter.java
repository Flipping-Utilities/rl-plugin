package com.flippingutilities.v2.selfcheck;

import com.flippingutilities.utilities.HttpHeaders;
import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.settings.BuildInfo;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import lombok.extern.slf4j.Slf4j;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Sends the anonymous self-check report (W10) to {@code {siteUrl}/api/plugin/v1/selfcheck}:
 * <ul>
 *     <li>only while the "Self-check report" setting allows it ({@link SelfCheckMode}: on by default only in beta
 *     builds);</li>
 *     <li>at most once a day, plus right away (batched over {@link #CORRUPTION_DELAY_SECONDS}, at most once an hour)
 *     when the store reports a corruption event ({@link #onCorruption()});</li>
 *     <li>a failed report is dropped, never retried (the site's rule); storage counts stay pending until one is
 *     accepted, so a corruption is never lost.</li>
 * </ul>
 * Scheduled on the given executor (never the client thread or the EDT); the POST itself is enqueued on OkHttp, so the
 * executor (RuneLite's shared scheduler) never waits on the network.
 */
@Slf4j
public class SelfCheckReporter
{
	public static final String PATH = "/api/plugin/v1/selfcheck";
	static final long DAY_MS = TimeUnit.DAYS.toMillis(1);
	static final long CORRUPTION_GAP_MS = TimeUnit.HOURS.toMillis(1);
	static final long CORRUPTION_DELAY_SECONDS = 30;
	private static final long TICK_MINUTES = 15;
	private static final long FIRST_TICK_MINUTES = 10;
	private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

	/** What the reporter needs from the plugin. */
	public interface Host
	{
		/** The "Self-check report" setting. */
		SelfCheckMode mode();

		String siteUrl();

		/** "osrs" or "osrs-hc" (the history in use), or null. */
		String game();

		/** How many accounts the install tracks (never their names). */
		int accountCount();

		/** RuneLite client version, or null. */
		String runeliteVersion();
	}

	private final Host host;
	private final OkHttpClient http;
	private final ScheduledExecutorService executor;
	private final SelfCheckMetrics metrics;
	private volatile StorageCounters storage;
	private final SelfCheckState state;
	private final BuildInfo build;
	private final LongSupplier now;
	private ScheduledFuture<?> ticks;
	private volatile boolean corruptionPending;
	/** A report is on its way (enqueued): the next waits for its answer. */
	private final AtomicBoolean sending = new AtomicBoolean();

	public SelfCheckReporter(Host host, OkHttpClient http, ScheduledExecutorService executor, SelfCheckMetrics metrics,
		StorageCounters storage, SelfCheckState state, BuildInfo build, LongSupplier now)
	{
		this.host = host;
		this.http = http;
		this.executor = executor;
		this.metrics = metrics;
		this.storage = storage == null ? StorageCounters.NONE : storage;
		this.state = state;
		this.build = build;
		this.now = now;
	}

	/** W1 plugs its store's counters in here once the journal store is open. */
	public void setStorage(StorageCounters storage)
	{
		this.storage = storage == null ? StorageCounters.NONE : storage;
	}

	public synchronized void start()
	{
		if (ticks == null)
		{
			ticks = executor.scheduleWithFixedDelay(this::safeTick, FIRST_TICK_MINUTES, TICK_MINUTES, TimeUnit.MINUTES);
		}
	}

	public synchronized void stop()
	{
		if (ticks != null)
		{
			ticks.cancel(false);
			ticks = null;
		}
	}

	public boolean enabled()
	{
		SelfCheckMode mode = host.mode();
		return (mode == null ? SelfCheckMode.BETA_ONLY : mode).enabled(build);
	}

	/** A storage corruption event: send soon (batched), at most once an hour. Callable from any thread. */
	public void onCorruption()
	{
		if (corruptionPending)
		{
			return;
		}
		corruptionPending = true;
		executor.schedule(Safely.safely("sending a self-check", () -> {
			corruptionPending = false;
			if (enabled() && now.getAsLong() - state.lastCorruptionSentAt() >= CORRUPTION_GAP_MS)
			{
				send(true);
			}
		}), CORRUPTION_DELAY_SECONDS, TimeUnit.SECONDS);
	}

	private void safeTick()
	{
		try
		{
			tick();
		}
		catch (Throwable e)
		{
			log.warn("self-check tick failed", e);
		}
	}

	/**
	 * The periodic check: sends when enabled and a day has passed since the last report. Completes with whether a
	 * report was accepted (false at once when none was due).
	 */
	CompletableFuture<Boolean> tick()
	{
		if (!enabled())
		{
			// keep periods short while off, so turning it on doesn't send weeks-old counts
			metrics.drain();
			return CompletableFuture.completedFuture(false);
		}
		if (now.getAsLong() - state.lastSentAt() >= DAY_MS)
		{
			return send(false);
		}
		return CompletableFuture.completedFuture(false);
	}

	/** Builds the report for the period since the last one (drains the metrics). */
	JsonObject buildReport(StorageCounters.Snapshot totals)
	{
		SelfCheckReport.Inputs in = new SelfCheckReport.Inputs();
		in.installId = state.installId();
		in.pluginVersion = build.version();
		in.channel = build.channel().wire();
		in.game = host.game();
		in.runeliteVersion = host.runeliteVersion();
		in.javaVersion = System.getProperty("java.version");
		in.osName = System.getProperty("os.name");
		try
		{
			in.uptimeSeconds = ManagementFactory.getRuntimeMXBean().getUptime() / 1000;
		}
		catch (RuntimeException | LinkageError e)
		{
			in.uptimeSeconds = -1;
		}
		in.accountCount = host.accountCount();
		in.period = metrics.drain();
		Runtime rt = Runtime.getRuntime();
		in.heapUsedBytes = rt.totalMemory() - rt.freeMemory();
		in.heapMaxBytes = rt.maxMemory();
		StorageCounters.Snapshot reported = state.reportedStorage();
		in.storageDelta = new StorageCounters.Snapshot(
			Math.max(0, totals.corruptLines - reported.corruptLines),
			Math.max(0, totals.repairedTails - reported.repairedTails),
			Math.max(0, totals.failedLoads - reported.failedLoads),
			totals.journalBytes);
		return SelfCheckReport.build(in);
	}

	/**
	 * Builds and posts one report. Completes with true if the site accepted it. The POST is enqueued (OkHttp's
	 * threads): the scheduler this runs on is RuneLite's, shared by every plugin, and must never wait on the network.
	 */
	CompletableFuture<Boolean> send(boolean corruption)
	{
		CompletableFuture<Boolean> result = new CompletableFuture<>();
		if (!sending.compareAndSet(false, true))
		{
			// the previous report is still on its way: this one would carry the same period
			result.complete(false);
			return result;
		}
		StorageCounters.Snapshot totals;
		try
		{
			totals = storage.snapshot();
		}
		catch (RuntimeException e)
		{
			totals = StorageCounters.NONE.snapshot();
		}
		long at = now.getAsLong();
		StorageCounters.Snapshot sent = totals;
		try
		{
			JsonObject report = buildReport(totals);
			byte[] body = report.toString().getBytes(StandardCharsets.UTF_8);
			if (body.length > SelfCheckReport.MAX_BYTES)
			{
				done(at, corruption, sent, false, result);
				return result;
			}
			Request request = new Request.Builder()
				.url(trimSlash(host.siteUrl()) + PATH)
				.header(HttpHeaders.USER_AGENT_HEADER, HttpHeaders.userAgent())
				.post(RequestBody.create(JSON, body))
				.build();
			http.newCall(request).enqueue(new Callback()
			{
				@Override
				public void onFailure(Call call, IOException e)
				{
					log.debug("self-check report failed: {}", e.toString());
					done(at, corruption, sent, false, result);
				}

				@Override
				public void onResponse(Call call, Response response)
				{
					boolean accepted;
					try (Response r = response)
					{
						accepted = r.isSuccessful();
						if (!accepted)
						{
							log.debug("self-check report not accepted: {}", r.code());
						}
					}
					done(at, corruption, sent, accepted, result);
				}
			});
		}
		catch (RuntimeException e)
		{
			log.debug("self-check report failed: {}", e.toString());
			done(at, corruption, sent, false, result);
		}
		return result;
	}

	private void done(long at, boolean corruption, StorageCounters.Snapshot totals, boolean accepted,
		CompletableFuture<Boolean> result)
	{
		try
		{
			// sent or dropped, the next one waits a day; storage counts only move on once a report got through
			state.markSent(at, corruption, accepted ? totals : state.reportedStorage());
			try
			{
				state.save();
			}
			catch (IOException e)
			{
				log.debug("couldn't save the self-check state", e);
			}
		}
		finally
		{
			sending.set(false);
			result.complete(accepted);
		}
	}

	private static String trimSlash(String url)
	{
		String u = url == null ? "" : url.trim();
		while (u.endsWith("/"))
		{
			u = u.substring(0, u.length() - 1);
		}
		return u;
	}
}
