package com.flippingutilities.controller;

import com.flippingutilities.osrscloud.SiteApiException;
import com.flippingutilities.osrscloud.SiteAuth;
import com.flippingutilities.v2.runtime.LedgerSync;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.sync.HttpSyncTransport;
import com.flippingutilities.v2.sync.SyncException;
import com.flippingutilities.v2.sync.SyncTransport;
import com.flippingutilities.v2.sync.SyncV2Engine;
import com.flippingutilities.v2.sync.SyncV2Host;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.sync.SyncWire;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.concurrent.ScheduledFuture;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import okhttp3.OkHttpClient;

/**
 * W7 sync v2 over the running ledger (off unless the hidden "syncV2" setting is on): {@link SyncV2Engine} ticks on the
 * osrs.cloud sync thread, its token is the site JWT ({@link SiteAuth#getJwt}; dropped after a 401 so the next tick
 * exchanges it again), and the pull cursor lives next to the journals (device-specific, so not in the RuneLite config,
 * which a RuneLite account carries to other computers).
 *
 * <p>Its HTTP client is the injected one with explicit timeouts ({@link #ROUND_CALL_TIMEOUT_S} a call), and a stop
 * client with short ones for the last push and the releases at stop ({@link #STOP_CALL_TIMEOUT_S}). The status of the
 * last round ({@link #status()}, {@link #addStatusListener}) is for the Data / Privacy & sync screen.</p>
 */
@Slf4j
final class SyncV2Wiring implements AutoCloseable
{
	static final long TICK_MS = 5_000;
	static final String CURSOR_FILE = "sync-v2.json";
	static final long CONNECT_TIMEOUT_S = 15;
	/** A pull page or a push of up to 5,000 records, gzipped, on a slow line. */
	static final long READ_TIMEOUT_S = 60;
	static final long ROUND_CALL_TIMEOUT_S = 120;
	/** The stop thread waits for these (the client's exit waits for the stop). */
	static final long STOP_CONNECT_TIMEOUT_S = 3;
	static final long STOP_CALL_TIMEOUT_S = 8;

	private final FlippingPlugin plugin;
	private final V2Runtime runtime;
	private final LedgerSync ledger;
	private final SyncV2Engine engine;
	private final HttpSyncTransport http;
	private final Filepath cursorFile;
	private final List<Consumer<SyncV2Status>> statusListeners = new CopyOnWriteArrayList<>();
	private volatile SyncV2Status lastStatus;
	private ScheduledFuture<?> task;

	SyncV2Wiring(FlippingPlugin plugin, V2Runtime runtime, String game, java.util.function.Supplier<String> loggedIn)
	{
		this.plugin = plugin;
		this.runtime = runtime;
		this.ledger = new LedgerSync(runtime);
		this.cursorFile = runtime.profile().accountsDir().joinSegment(CURSOR_FILE);
		SiteAuth auth = plugin.getOsrsCloud().getAuth();
		OkHttpClient base = plugin.getHttpClient();
		this.http = new HttpSyncTransport(roundClient(base), stopClient(base),
			() -> com.flippingutilities.v2.settings.OsrsCloudHosts.site(plugin.getConfig().siteUrl()), () ->
		{
			try
			{
				return auth.getJwt();
			}
			catch (SiteAuth.NotLoggedInException e)
			{
				return null;
			}
			catch (SiteApiException e)
			{
				throw new IOException(e);
			}
		}, BuildInfo.get().version());
		this.engine = new SyncV2Engine(new InvalidatingTransport(http, auth), ledger, new Host(game, loggedIn, auth),
			System::currentTimeMillis);
	}

	/** The injected client (shared pool and dispatcher) with timeouts for a sync round: no call hangs the sync thread. */
	static OkHttpClient roundClient(OkHttpClient base)
	{
		return base.newBuilder()
			.connectTimeout(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
			.readTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
			.writeTimeout(READ_TIMEOUT_S, TimeUnit.SECONDS)
			.callTimeout(ROUND_CALL_TIMEOUT_S, TimeUnit.SECONDS)
			.build();
	}

	/** For the last push and the lease releases at stop: short, the client's exit waits for them. */
	static OkHttpClient stopClient(OkHttpClient base)
	{
		return base.newBuilder()
			.connectTimeout(STOP_CONNECT_TIMEOUT_S, TimeUnit.SECONDS)
			.readTimeout(STOP_CALL_TIMEOUT_S, TimeUnit.SECONDS)
			.writeTimeout(STOP_CALL_TIMEOUT_S, TimeUnit.SECONDS)
			.callTimeout(STOP_CALL_TIMEOUT_S, TimeUnit.SECONDS)
			.build();
	}

	void start()
	{
		task = plugin.getOsrsCloud().scheduleOnSyncThread(() ->
		{
			try
			{
				published(engine.tick());
			}
			catch (RuntimeException e)
			{
				log.warn("sync v2 tick failed", e);
			}
		}, TICK_MS);
	}

	/** New local work (an offer recorded) or a login: sync on the next tick. Never blocks (client thread). */
	void requestSync()
	{
		engine.requestSync();
	}

	/** The last round's status (never blocks; IDLE before the first round). */
	SyncV2Status status()
	{
		return engine.status();
	}

	/** Called on the sync thread with each new status (state, counts or accounts changed). */
	void addStatusListener(Consumer<SyncV2Status> listener)
	{
		statusListeners.add(listener);
	}

	private void published(SyncV2Status status)
	{
		if (status == null || status.equals(lastStatus))
		{
			return;
		}
		lastStatus = status;
		for (Consumer<SyncV2Status> l : statusListeners)
		{
			try
			{
				l.accept(status);
			}
			catch (RuntimeException e)
			{
				log.warn("sync v2 status listener failed", e);
			}
		}
	}

	LedgerSync ledger()
	{
		return ledger;
	}

	/**
	 * Stops ticking, then a last push and every lease released, on the calling thread (the stop thread): before the
	 * runtime closes, so the ledger can still answer (blocker 4: scheduling it on the sync thread raced the close, and
	 * the final push and the release were lost). A round in progress gives up (its call is cancelled) instead of being
	 * waited for; the last push and the releases use the stop client's short timeouts.
	 */
	@Override
	public void close()
	{
		if (task != null)
		{
			task.cancel(false);
		}
		try
		{
			engine.beginStop();
			http.beginStop();
			engine.logout();
		}
		catch (RuntimeException e)
		{
			log.debug("sync v2: last push at stop failed", e);
		}
	}

	private long loadCursor(String game)
	{
		try
		{
			if (!cursorFile.exists())
			{
				return 0;
			}
			JsonObject o = readCursorFile();
			return o.has(game) ? o.get(game).getAsLong() : 0;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("sync v2 cursor unreadable; pulling from the start (duplicates are skipped)", e);
			return 0;
		}
	}

	private JsonObject readCursorFile() throws IOException
	{
		if (!cursorFile.exists())
		{
			return new JsonObject();
		}
		try (java.io.BufferedReader r = cursorFile.openBufferedReader())
		{
			return new JsonParser().parse(r).getAsJsonObject();
		}
	}

	private java.util.Map<String, Long> loadHeld(String game)
	{
		java.util.Map<String, Long> out = new java.util.TreeMap<>();
		try
		{
			JsonObject o = readCursorFile();
			String key = "held:" + game;
			if (o.has(key) && o.get(key).isJsonObject())
			{
				o.getAsJsonObject(key).entrySet().forEach(e -> out.put(e.getKey(), e.getValue().getAsLong()));
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("sync v2 held cursors unreadable; held accounts are pulled from the start when they open", e);
		}
		return out;
	}

	private void saveHeld(String game, java.util.Map<String, Long> held)
	{
		write(o ->
		{
			JsonObject h = new JsonObject();
			held.forEach(h::addProperty);
			o.add("held:" + game, h);
		});
	}

	/** {@code "unreadable:<game>": {rev, version}} in the cursor file. */
	private SyncV2Host.Unreadable loadUnreadable(String game)
	{
		try
		{
			JsonObject o = readCursorFile();
			String key = "unreadable:" + game;
			if (o.has(key) && o.get(key).isJsonObject())
			{
				JsonObject m = o.getAsJsonObject(key);
				return new SyncV2Host.Unreadable(m.get("rev").getAsLong(),
					m.has("version") && !m.get("version").isJsonNull() ? m.get("version").getAsString() : null);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("sync v2 unreadable-records mark unreadable; it is dropped", e);
		}
		return null;
	}

	private void saveUnreadable(String game, SyncV2Host.Unreadable mark)
	{
		write(o ->
		{
			String key = "unreadable:" + game;
			if (mark == null)
			{
				o.remove(key);
				return;
			}
			JsonObject m = new JsonObject();
			m.addProperty("rev", mark.getRev());
			m.addProperty("version", mark.getVersion());
			o.add(key, m);
		});
	}

	private void saveCursor(String game, long cursor)
	{
		write(o -> o.addProperty(game, cursor));
	}

	private synchronized void write(java.util.function.Consumer<JsonObject> change)
	{
		try
		{
			JsonObject o;
			try
			{
				o = readCursorFile();
			}
			catch (IOException | RuntimeException e)
			{
				o = new JsonObject();
			}
			change.accept(o);
			com.flippingutilities.v2.storage.AtomicFiles.writeString(runtime.profile().accountsDir(), CURSOR_FILE, o.toString());
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't save the sync v2 cursor", e);
		}
	}

	private final class Host implements SyncV2Host
	{
		private final String game;
		private final java.util.function.Supplier<String> loggedIn;
		private final SiteAuth auth;

		Host(String game, java.util.function.Supplier<String> loggedIn, SiteAuth auth)
		{
			this.game = game;
			this.loggedIn = loggedIn;
			this.auth = auth;
		}

		@Override
		public String game()
		{
			return game;
		}

		@Override
		public java.util.Set<String> accounts()
		{
			return runtime.read(runtime::playedAccounts).join();
		}

		@Override
		public boolean standby()
		{
			// only the client that writes the profile syncs it (docs/v2/multi-client.md)
			return !runtime.isWriter();
		}

		@Override
		public String deviceId()
		{
			// bound to this machine: a copied plugin folder must not make two PCs one lease holder (review B2)
			return auth.getSession() == null ? null
				: com.flippingutilities.v2.sync.DeviceIdentity.of(auth.getSession().getDeviceId());
		}

		@Override
		public boolean enabled()
		{
			return com.flippingutilities.v2.sync.LatentFeatures.syncV2(plugin.getConfig().syncV2()) && plugin.getConfig().syncTrades()
				&& auth.isLoggedIn();
		}

		@Override
		public long loadCursor(String game)
		{
			return SyncV2Wiring.this.loadCursor(game);
		}

		@Override
		public void saveCursor(String game, long cursor)
		{
			SyncV2Wiring.this.saveCursor(game, cursor);
		}

		@Override
		public java.util.Map<String, Long> loadHeld(String game)
		{
			return SyncV2Wiring.this.loadHeld(game);
		}

		@Override
		public void saveHeld(String game, java.util.Map<String, Long> held)
		{
			SyncV2Wiring.this.saveHeld(game, held);
		}

		@Override
		public Unreadable loadUnreadable(String game)
		{
			return SyncV2Wiring.this.loadUnreadable(game);
		}

		@Override
		public void saveUnreadable(String game, Unreadable mark)
		{
			SyncV2Wiring.this.saveUnreadable(game, mark);
		}
	}

	/** Drops the JWT after a 401 so the next call exchanges a fresh one. */
	private static final class InvalidatingTransport implements SyncTransport
	{
		private final SyncTransport inner;
		private final SiteAuth auth;

		InvalidatingTransport(SyncTransport inner, SiteAuth auth)
		{
			this.inner = inner;
			this.auth = auth;
		}

		private SyncException seen(SyncException e)
		{
			if (e.getStatus() == 401)
			{
				auth.invalidateJwt();
			}
			return e;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			try
			{
				return inner.hello(since);
			}
			catch (SyncException e)
			{
				throw seen(e);
			}
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release) throws IOException, SyncException
		{
			try
			{
				return inner.lease(game, accountId, deviceId, release);
			}
			catch (SyncException e)
			{
				throw seen(e);
			}
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since,
			List<com.flippingutilities.v2.sync.SyncLedger.Outgoing> records) throws IOException, SyncException
		{
			try
			{
				return inner.push(game, deviceId, since, records);
			}
			catch (SyncException e)
			{
				throw seen(e);
			}
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			try
			{
				return inner.pull(game, since, limit);
			}
			catch (SyncException e)
			{
				throw seen(e);
			}
		}
	}
}
