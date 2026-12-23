package com.flippingutilities.controller;

import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SiteApiException;
import com.flippingutilities.osrscloud.SiteAuth;
import com.flippingutilities.osrscloud.SyncControl;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.concurrent.ScheduledFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;
import okhttp3.OkHttpClient;

/**
 * Sync v2 over the running ledger, on whenever "Sync trades" is on and the user is signed in to osrs.cloud
 * ({@link #enabled}); the site's {@code minClient} is the kill switch (an incompatible site leaves this PC in local mode).
 * {@link SyncV2Engine} ticks on the osrs.cloud thread, its token is the site JWT ({@link SiteAuth#getJwt}; dropped after
 * a 401 so the next tick exchanges it again), and the pull cursor lives next to the journals (device-specific, so not in
 * the RuneLite config, which a RuneLite account carries to other computers).
 *
 * <p>Off (signed out, or "Sync trades" off), the engine idles and the ledger writes every account itself. It is attached
 * to the {@link OsrsCloudSession} while it runs ({@link SyncControl}): the UI reads its status there, "Sync now" and a
 * sign-in sync at once, and a sign-out first pushes and releases the leases ({@link #signingOut}).</p>
 *
 * <p>Its HTTP client is the injected one with explicit timeouts ({@link #ROUND_CALL_TIMEOUT_S} a call), and a stop
 * client with short ones for the last push and the releases at stop ({@link #STOP_CALL_TIMEOUT_S}).</p>
 */
@Slf4j
final class SyncV2Wiring implements AutoCloseable, SyncControl, V2Runtime.OtherPcs
{
	/** When the last round that pulled everything began: for the clients of this PC that don't sync ({@link #pull}). */
	static final String PULLED_FILE = "sync-v2.pulled";
	/** One older than this: the client that syncs has stopped, or can't. */
	static final long PULLED_RECENTLY_MS = 3 * SyncV2Engine.SYNC_INTERVAL_MS;
	private static final long PULLED_LOOK_MS = 500;
	static final long TICK_MS = 5_000;
	static final String CURSOR_FILE = "sync-v2.json";
	static final long CONNECT_TIMEOUT_S = 15;
	/** A pull page or a push of up to 5,000 records, gzipped, on a slow line. */
	static final long READ_TIMEOUT_S = 60;
	static final long ROUND_CALL_TIMEOUT_S = 120;
	/** The stop thread waits for these (the client's exit waits for the stop). */
	static final long STOP_CONNECT_TIMEOUT_S = 3;
	static final long STOP_CALL_TIMEOUT_S = 8;

	private final OsrsCloudSession cloud;
	private final BooleanSupplier syncTrades;
	private final V2Runtime runtime;
	private final LedgerSync ledger;
	private final SyncV2Engine engine;
	private final HttpSyncTransport http;
	private final Filepath cursorFile;
	private final List<Consumer<SyncV2Status>> statusListeners = new CopyOnWriteArrayList<>();
	private volatile SyncV2Status lastStatus;
	private ScheduledFuture<?> task;

	/**
	 * @param base       the injected client (its pool and dispatcher are shared)
	 * @param syncTrades the "Sync trades" setting
	 * @param loggedIn   the account logged in to the game, or null
	 */
	SyncV2Wiring(OsrsCloudSession cloud, OkHttpClient base, Supplier<String> siteUrl, BooleanSupplier syncTrades,
		V2Runtime runtime, String game, Supplier<String> loggedIn)
	{
		this.cloud = cloud;
		this.syncTrades = syncTrades;
		this.runtime = runtime;
		this.ledger = new LedgerSync(runtime);
		this.cursorFile = runtime.profile().accountsDir().joinSegment(CURSOR_FILE);
		SiteAuth auth = cloud.getAuth();
		this.http = new HttpSyncTransport(roundClient(base), stopClient(base), siteUrl, () ->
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
		engine.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
	}

	/** The gate: "Sync trades" on and signed in to osrs.cloud. */
	static boolean enabled(OsrsCloudSession cloud, BooleanSupplier syncTrades)
	{
		return cloud != null && syncTrades.getAsBoolean() && cloud.isLoggedIn();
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
		cloud.attachSync(this);
		task = cloud.scheduleOnSyncThread(this::tick, TICK_MS);
		runtime.setOtherPcs(this);
	}

	private void tick()
	{
		try
		{
			published(engine.tick());
			long pulled = engine.pulledAllAt();
			if (pulled > 0 && pulled != markedPull)
			{
				markedPull = pulled;
				com.flippingutilities.v2.storage.AtomicFiles.write(runtime.profile().accountsDir(), PULLED_FILE,
					String.valueOf(pulled).getBytes(java.nio.charset.StandardCharsets.UTF_8), false);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("sync v2 tick failed", e);
		}
	}

	/** Sync thread. */
	private long markedPull;

	@Override
	public CompletableFuture<?> pull()
	{
		if (!enabled(cloud, syncTrades))
		{
			return null;
		}
		if (!runtime.isWriter())
		{
			return pullOfTheWriter();
		}
		CompletableFuture<Void> f = engine.nextPull();
		if (f != null)
		{
			cloud.scheduleOnSyncThread(this::tick, 0);
		}
		return f;
	}

	/**
	 * Another client of this PC syncs for all of them. It sees this login within its 2 s look at the logins and syncs at its next
	 * tick; its {@link #PULLED_FILE} says when it pulled.
	 */
	private CompletableFuture<?> pullOfTheWriter()
	{
		long asked = System.currentTimeMillis();
		if (asked - pulledAt() > PULLED_RECENTLY_MS)
		{
			return null;
		}
		CompletableFuture<Void> f = new CompletableFuture<>();
		ScheduledFuture<?> look = cloud.scheduleOnSyncThread(() ->
		{
			if (pulledAt() >= asked || System.currentTimeMillis() - asked > PULLED_RECENTLY_MS)
			{
				f.complete(null);
			}
		}, PULLED_LOOK_MS);
		if (look == null)
		{
			return null;
		}
		f.whenComplete((v, e) -> look.cancel(false));
		return f;
	}

	private long pulledAt()
	{
		try
		{
			Filepath f = runtime.profile().accountsDir().joinSegment(PULLED_FILE);
			return !f.exists() ? 0 : Long.parseLong(new String(com.flippingutilities.v2.storage.AtomicFiles.read(f),
				java.nio.charset.StandardCharsets.UTF_8).trim());
		}
		catch (IOException | RuntimeException e)
		{
			return 0;
		}
	}

	@Override
	public void push()
	{
		if (enabled(cloud, syncTrades) && runtime.isWriter())
		{
			engine.requestSync();
			cloud.scheduleOnSyncThread(this::tick, 0);
		}
	}

	/** New local work (an offer recorded) or a login: sync on the next tick. Never blocks (client thread). */
	void requestSync()
	{
		engine.requestSync();
	}

	/** The last round's status (never blocks; IDLE before the first round). */
	@Override
	public SyncV2Status status()
	{
		return engine.status();
	}

	@Override
	public void syncNow()
	{
		engine.syncNow();
	}

	/**
	 * The user signs out (osrs.cloud thread, between ticks): the last push and every lease released while the session is
	 * still valid. The next tick finds sync off and goes local.
	 */
	@Override
	public void signingOut()
	{
		engine.logout();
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
		cloud.notifyStatus();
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
		cloud.detachSync(this);
		runtime.setOtherPcs(null);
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
			return SyncV2Wiring.enabled(cloud, syncTrades);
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
