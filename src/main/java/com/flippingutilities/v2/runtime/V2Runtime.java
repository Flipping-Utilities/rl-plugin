package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPolicy;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * 2.0 running over one game root (the plugin folder, or its hardcore folder): the profile's journals, the ledger
 * engine on its own thread, one {@link AccountRuntime} per upgraded account, and the upgrade of every v1 file.
 * <p>
 * <b>Threads.</b> Every storage and engine call runs on the ledger thread ({@link LedgerEngine#submit}); conversions
 * and previews run on a separate migration thread (they only touch folders the engine doesn't know yet). Public
 * methods are safe from the client thread and the EDT: they copy their arguments and return at once.
 * <p>
 * <b>v1 files.</b> An upgraded account's v1 file is written by 2.0 alone ({@link Host#handOver}): dual-written until
 * the user confirms the upgrade, then left as it is. Classic mode or a failed upgrade give it back to 1.x.
 * <p>
 * <b>Upgrade</b> (all v1 files, one after the other, in the background): a file whose account id is known converts
 * at once; others wait for that account's login (the journal is keyed by the account hash). Small histories (under
 * {@link MigrationPolicy#ORDERS} orders) are recalculated silently; larger ones are recalculated on a throwaway copy
 * first: a v1/v2 gap under {@link MigrationPolicy#GAP} keeps the recalculation, a larger one opens the wizard and the
 * account stays on 1.x until the user applies a choice. Failures leave the account on 1.x ("Couldn't finish").
 */
@Slf4j
public final class V2Runtime implements AutoCloseable
{
	/** What the runtime needs from the plugin. */
	public interface Host
	{
		/** The client's injected Gson (plugins may not create their own). */
		Gson gson();

		/** "osrs" / "osrs-hc". */
		String game();

		Filepath gameRoot();

		/** 1.x saves what it holds for this account now, then stops writing its v1 file. Blocking. */
		void handOver(String displayName) throws IOException;

		/**
		 * 1.x writes the v1 file again. {@code reload}: 2.0 wrote the newest version (dual-write), so 1.x reads it
		 * back first; otherwise (a failed upgrade) 1.x's own copy is the newest and it saves it.
		 */
		void giveBack(String displayName, boolean reload);

		/** Before 2.0 rewrites a v1 file: the 1.x folder watcher must not reload it. */
		void beforeV1Write(String displayName);

		/**
		 * Before 2.0 writes an account's v1 file: copies what only the running 1.x keeps (slot timers, session time,
		 * osrs.cloud sync marks) into {@code target}. Ledger thread.
		 */
		default void v1Fields(String displayName, com.flippingutilities.model.AccountData target)
		{
		}

		/** 2.1 auto-switch: every account upgrades in hybrid mode without the wizard. Off in 2.0. */
		default boolean autoSwitch()
		{
			return false;
		}

		SelfCheckMetrics metrics();
	}

	public static final long FLUSH_TICK_MS = 60_000;
	public static final long V1_WRITE_MS = 5 * 60_000;
	public static final long SEAL_MS = 24 * 3600_000L;
	public static final long ENGINE_FLUSH_MS = 5 * 60_000;
	static final String PREVIEW_DIR = ".preview";
	/** Self-check names (W10): observe latency on the ledger thread, v1 baseline, conversion, upgrade outcome. */
	public static final String M_OBSERVE = "ledger.observe";
	public static final String M_BASELINE = "migration.baseline";
	public static final String M_CONVERT = "migration.convert";
	public static final String M_UPGRADED = "migration.upgraded";

	private final Host host;
	private final StoreOptions options;
	private final ScheduledExecutorService scheduler;
	private final ExecutorService migrationThread;
	private final ProfileStore profile;
	private final JournalLedgerStore store;
	private final LedgerEngine engine;
	/** Ledger thread only. */
	private final Map<String, AccountRuntime> accounts = new LinkedHashMap<>();
	/** Upgrade state per v1 file name (read by the UI from any thread). */
	private final Map<String, MigrationStatus> statuses = new ConcurrentHashMap<>();
	/** Offers of accounts whose conversion is running (replayed into the coalescer afterwards). Ledger thread. */
	private final Map<String, List<Object[]>> held = new HashMap<>();
	/** Accounts converting now (written by the migration thread, read by the ledger thread). */
	private final java.util.Set<String> converting = ConcurrentHashMap.newKeySet();
	/** Files without an account id, waiting for a login: display name (lower case) → file. */
	private final Map<String, String> waiting = new ConcurrentHashMap<>();
	private final Map<String, Migrator.Baseline> baselines = new ConcurrentHashMap<>();
	private final AtomicLong version = new AtomicLong();
	private final CompletableFuture<Void> ready = new CompletableFuture<>();
	private final List<Consumer<V2Runtime>> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	private volatile String loggedIn;
	private volatile boolean closed;
	private ScheduledFuture<?> tick;
	private long lastSeal;
	private long lastEngineFlush;

	public V2Runtime(Host host, ScheduledExecutorService scheduler, StoreOptions options) throws IOException
	{
		this.host = host;
		this.options = options;
		this.scheduler = scheduler;
		this.profile = new ProfileStore(host.gameRoot(), options);
		this.store = new JournalLedgerStore(profile);
		this.engine = new LedgerEngine(store, LedgerEngine.Options.builder().clock(options::now).build());
		this.migrationThread = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "flipping-migration");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
		engine.addListener(s -> changed());
	}

	// ================================================================== lifecycle

	/** Opens every upgraded account, then queues the upgrade of the other v1 files. Returns at once. */
	public CompletableFuture<Void> start()
	{
		engine.submit(() ->
		{
			long t0 = System.nanoTime();
			for (String hash : profile.accounts())
			{
				try
				{
					AccountRuntime a = open(hash);
					a.catchUp();
					accounts.put(hash, a);
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("couldn't open account {}: its journal stays as it is", hash, e);
					failedOpens.incrementAndGet();
				}
			}
			engine.open().join();
			for (AccountRuntime a : accounts.values())
			{
				a.attach(engine);
				if (a.v1Name != null)
				{
					host.handOver(a.v1Name);
				}
				publishUpgraded(a);
			}
			host.metrics().timing(SelfCheckMetrics.LEDGER_LOAD, (System.nanoTime() - t0) / 1_000_000);
			scanFiles();
			return null;
		}).whenComplete((v, e) ->
		{
			if (e != null)
			{
				log.warn("2.0 couldn't start; 1.x keeps running", e);
				ready.completeExceptionally(e);
			}
			else
			{
				ready.complete(null);
			}
			changed();
		});
		tick = scheduler.scheduleWithFixedDelay(this::tick, FLUSH_TICK_MS, FLUSH_TICK_MS, TimeUnit.MILLISECONDS);
		return ready;
	}

	private AccountRuntime open(String hash) throws IOException
	{
		AccountRuntime a = new AccountRuntime(hash, profile.account(hash), profile.gameRoot(), host.gson());
		a.v1.setOverlay(d -> host.v1Fields(a.v1Name, d));
		return a;
	}

	/** Ledger-thread time of the last observed offer (tests, benchmarks). */
	long lastObserveNanos()
	{
		return lastObserveNanos;
	}

	private volatile long lastObserveNanos;

	public CompletableFuture<Void> ready()
	{
		return ready;
	}

	/** Every v1 file not linked to an account yet is upgraded (or waits for its account's login). */
	private void scanFiles() throws IOException
	{
		for (V1Files.Candidate c : V1Files.scan(profile))
		{
			if (c.isClaimed() || statuses.containsKey(c.getFile()))
			{
				continue;
			}
			MigrationStatus s = MigrationStatus.queued(c.getAccountId(), c.getDisplayName(), c.getFile());
			statuses.put(c.getFile(), s);
			if (c.getAccountId() == null)
			{
				waiting.put(c.getDisplayName().toLowerCase(java.util.Locale.ROOT), c.getFile());
			}
			String file = c.getFile();
			migrationThread.execute(() -> upgrade(file, null));
		}
		changed();
	}

	/** Minute timer: buffered fills, the v1 dual-write (every 5 minutes), sealing (daily), the engine's state. */
	private void tick()
	{
		if (closed)
		{
			return;
		}
		engine.submit(() ->
		{
			long now = options.now();
			for (AccountRuntime a : accounts.values())
			{
				try
				{
					a.flushDue(now);
					long t0 = System.nanoTime();
					if (a.writeV1(now, () -> host.beforeV1Write(a.v1Name), false))
					{
						host.metrics().timing(SelfCheckMetrics.V1_SAVE, (System.nanoTime() - t0) / 1_000_000);
					}
					if (now - lastSeal >= SEAL_MS)
					{
						a.sealDue();
					}
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("periodic work for account {} failed", a.hash, e);
				}
			}
			if (now - lastSeal >= SEAL_MS)
			{
				lastSeal = now;
			}
			if (now - lastEngineFlush >= ENGINE_FLUSH_MS)
			{
				lastEngineFlush = now;
				engine.flush().join();
			}
			return null;
		});
	}

	/** Shutdown (or the classic switch): fills, v1 files and the engine's state are saved; 1.x gets its files back. */
	@Override
	public void close()
	{
		if (closed)
		{
			return;
		}
		closed = true;
		if (tick != null)
		{
			tick.cancel(false);
		}
		migrationThread.shutdownNow();
		try
		{
			engine.submit(() ->
			{
				long now = options.now();
				for (AccountRuntime a : accounts.values())
				{
					try
					{
						a.logout(now, () -> host.beforeV1Write(a.v1Name));
					}
					catch (IOException | RuntimeException e)
					{
						log.warn("saving account {} on shutdown failed", a.hash, e);
					}
				}
				engine.flush().join();
				for (AccountRuntime a : accounts.values())
				{
					a.close();
					if (a.v1Name != null)
					{
						host.giveBack(a.v1Name, true);
					}
				}
				accounts.clear();
				return null;
			}).get(2, TimeUnit.MINUTES);
		}
		catch (Exception e)
		{
			log.warn("2.0 shutdown didn't finish cleanly", e);
		}
		engine.close();
		profile.close();
	}

	// ================================================================== live events

	/** Login (client thread): the account's history is opened, or its waiting v1 file upgraded. */
	public void onLogin(String hash, String displayName, long loginAt)
	{
		if (hash == null)
		{
			return;
		}
		loggedIn = hash;
		String file = displayName == null ? null : waiting.remove(displayName.toLowerCase(java.util.Locale.ROOT));
		if (file != null)
		{
			String f = file;
			migrationThread.execute(() ->
			{
				Object[] choice = pendingChoices.remove(f);
				if (choice == null)
				{
					upgrade(f, new String[]{hash, displayName});
					return;
				}
				try
				{
					@SuppressWarnings("unchecked")
					Map<Integer, MigrationBuild.CarryIn> carry = (Map<Integer, MigrationBuild.CarryIn>) choice[1];
					publish(f, statuses.get(f).withIds(hash, displayName).running(0, 0, 0));
					convert(f, hash, displayName, (MigrationMode) choice[0], carry, baselines.computeIfAbsent(f, this::load), false);
				}
				catch (Throwable e)
				{
					fail(f, hash, displayName, e);
				}
			});
		}
		changed();
	}

	/** The GE slots a few ticks after login (client thread, copied): fills while logged out, offers that ended. */
	public void onLoginSlots(String hash, List<SlotSnapshot> slots, long loginAt)
	{
		engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				return null;
			}
			boolean allEmpty = slots.stream().allMatch(s -> s.getItemId() == 0);
			if (allEmpty && !a.coalescer.activeTrades().isEmpty())
			{
				// an empty GE right after login is more likely not loaded yet than collected elsewhere: keep the
				// active trades open (the next offer event or login settles them)
				log.info("GE slots look empty at login with {} active trades; not closing them", a.coalescer.activeTrades().size());
				return null;
			}
			a.reconcileLogin(slots, loginAt);
			return null;
		});
	}

	/**
	 * One GE offer snapshot of the logged-in account (client thread): copied, then observed on the ledger thread.
	 * Offers of accounts still on 1.x are ignored (1.x records them); offers arriving while the account converts are
	 * held and observed once it is done.
	 */
	public void observe(String hash, TradeRecord t, long atMin, long atMax, Quality quality)
	{
		if (hash == null || t == null)
		{
			return;
		}
		long t0 = System.nanoTime();
		engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				if (converting.contains(hash))
				{
					held.computeIfAbsent(hash, k -> new ArrayList<>()).add(new Object[]{t, atMin, atMax, quality});
				}
				return null;
			}
			// an offer that moved while logged out (first event at login) filled at some point since the last logout
			long from = quality == Quality.OFFLINE && atMin <= 0 ? (a.lastLogoutAt() > 0 ? a.lastLogoutAt() : atMax) : atMin;
			long s0 = System.nanoTime();
			a.observe(t, from, atMax, quality);
			lastObserveNanos = System.nanoTime() - s0;
			host.metrics().timing(M_OBSERVE, (System.nanoTime() - t0) / 1_000_000);
			return null;
		});
	}

	/**
	 * The account changed its name and 1.x moved its history to the new name (client thread). Its v1 file is moved
	 * with it, byte for byte, and the dual-write follows. Completes with false when 2.0 doesn't hold that file or the
	 * move failed (the file stays under the old name, linked as before).
	 */
	public CompletableFuture<Boolean> renamed(String hash, String oldName, String newName)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null || a.v1Name == null || !a.v1Name.equals(oldName))
			{
				return false;
			}
			String oldFile = oldName + ".json";
			String newFile = newName + ".json";
			Filepath from = profile.gameRoot().joinSegment(oldFile);
			Filepath to = profile.gameRoot().joinSegment(newFile);
			if (!from.exists() || to.exists())
			{
				log.warn("can't move {} to {}: keeping the old name", oldFile, newFile);
				return false;
			}
			host.beforeV1Write(newName);
			from.moveTo(to);
			a.v1.relink(newFile);
			a.v1Name = newName;
			MigrationStatus s = statuses.remove(oldFile);
			if (s != null)
			{
				statuses.put(newFile, s.withIds(hash, newName));
			}
			changed();
			return true;
		});
	}

	public void onLogout(String hash)
	{
		loggedIn = null;
		engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			if (a != null)
			{
				a.logout(options.now(), () -> host.beforeV1Write(a.v1Name));
			}
			engine.flush().join();
			return null;
		});
		changed();
	}

	// ================================================================== upgrade

	/**
	 * Upgrades one v1 file (migration thread). {@code login}: the account hash and name learned at login, for files
	 * that don't record their account id.
	 */
	private void upgrade(String file, String[] login)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || closed)
		{
			return;
		}
		String hash = login != null ? login[0] : s.getAccountHash();
		String name = login != null ? login[1] : s.getDisplayName();
		try
		{
			publish(file, s.running(0, 0, 0));
			Migrator.Baseline base = baselines.computeIfAbsent(file, f -> load(f));
			int orders = base.getResult().getOrders();
			publish(file, statuses.get(file).running(0, 0, orders));
			boolean small = MigrationPolicy.small(orders);
			if (host.autoSwitch() && !small)
			{
				if (hash == null)
				{
					waitForLogin(file, name);
					return;
				}
				convert(file, hash, name, MigrationMode.HYBRID, Collections.emptyMap(), base, true);
				return;
			}
			MigrationPreview preview = null;
			if (!small)
			{
				preview = preview(file, base);
				if (!MigrationPolicy.smallGap(preview.getV1AllTime(), preview.getV2AllTime()))
				{
					publish(file, statuses.get(file).wizard(preview).withIds(hash, name));
					return;
				}
			}
			if (hash == null)
			{
				// the numbers are ready; the journal needs the account hash, known at login
				waitForLogin(file, name);
				return;
			}
			convert(file, hash, name, MigrationMode.RECALC, Collections.emptyMap(), base, true);
		}
		catch (Throwable e)
		{
			fail(file, hash, name, e);
		}
	}

	private void waitForLogin(String file, String name)
	{
		waiting.put(name.toLowerCase(java.util.Locale.ROOT), file);
		publish(file, statuses.get(file).waiting());
	}

	private Migrator.Baseline load(String file)
	{
		try
		{
			long t0 = System.nanoTime();
			Migrator.Baseline b = Migrator.baseline(profile, file, host.gson());
			host.metrics().timing(M_BASELINE, (System.nanoTime() - t0) / 1_000_000);
			return b;
		}
		catch (IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Recalculates a copy of the file in a throwaway folder (migration thread): the wizard's numbers. */
	private MigrationPreview preview(String file, Migrator.Baseline base) throws IOException
	{
		Filepath dir = profile.accountsDir().joinSegment(PREVIEW_DIR);
		if (dir.exists())
		{
			dir.deleteRecursively();
		}
		String scratch = "p" + Integer.toUnsignedString(file.hashCode());
		try (ProfileStore p = new ProfileStore(profile.gameRoot(), dir, options.toBuilder().fsync(false).build()))
		{
			Migrator.migrate(p, file, scratch, scratch, host.game(), MigrationMode.RECALC, Collections.emptyMap(),
				options.now(), host.gson(), base, true, n -> publish(file, statuses.get(file).running(-1, n,
					base.getResult().getOrders())), false);
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true)
				.clock(options::now).build());
			try
			{
				e.open().join();
				long at = base.getComputedAt();
				PeriodTotals all = e.totals(0, Long.MAX_VALUE, null).join();
				PeriodTotals d90 = e.totals(at - 90 * Migrator.DAY_MS, at + 1, null).join();
				PeriodTotals d30 = e.totals(at - 30 * Migrator.DAY_MS, at + 1, null).join();
				return MigrationPreview.of(base, all, d90, d30);
			}
			finally
			{
				e.close();
			}
		}
		finally
		{
			try
			{
				dir.deleteRecursively();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove the preview folder", e);
			}
		}
	}

	/**
	 * The real conversion (migration thread): 1.x hands the file over, the journal is built in the chosen mode,
	 * then the engine takes the account in (ledger thread) and offers held meanwhile are observed.
	 */
	private void convert(String file, String hash, String name, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		Migrator.Baseline base, boolean auto) throws Exception
	{
		long orders = base.getResult().getOrders();
		converting.add(hash);
		boolean handedOver = false;
		try
		{
			host.handOver(name);
			handedOver = true;
			// 1.x just saved its newest data: the numbers must be computed on exactly that file
			Migrator.Baseline now = Migrator.baseline(profile, file, host.gson());
			if (!now.getSha().equals(base.getSha()))
			{
				base = now;
				baselines.put(file, now);
			}
			Migrator.Baseline b = base;
			long cutover = options.now();
			Migrator.Outcome o = Migrator.migrate(profile, file, hash, name, host.game(), mode, carry, cutover,
				host.gson(), b, auto, n -> publish(file, statuses.get(file).running(Math.min(0.9, 0.9 * n / Math.max(1, orders)),
					n, orders)));
			publish(file, statuses.get(file).running(0.95, orders, orders));
			onLedger(() ->
			{
				profile.closeAccount(hash);
				AccountRuntime a = open(hash);
				long t0 = System.nanoTime();
				engine.rebuild(hash).join();
				host.metrics().timing(SelfCheckMetrics.LEDGER_REPLAY, (System.nanoTime() - t0) / 1_000_000);
				long v2 = engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
				a.store.state().section("migration").addProperty(Migrator.V2_ALL_TIME, v2);
				a.store.state().section("migration").addProperty(Migrator.LARGE, !MigrationPolicy.small((int) orders));
				a.store.saveState();
				a.attach(engine);
				accounts.put(hash, a);
				converting.remove(hash);
				for (Object[] h : held.getOrDefault(hash, Collections.emptyList()))
				{
					a.observe((TradeRecord) h[0], (Long) h[1], (Long) h[2], (Quality) h[3]);
				}
				held.remove(hash);
				engine.flush().join();
				publishUpgraded(a);
				return null;
			});
			// the 1.x numbers (every item's slices and unsold parts: tens of MB for a large history) aren't needed once
			// the journal holds them; a Redo recomputes them from the file
			baselines.remove(file);
			host.metrics().timing(M_CONVERT, o.millis);
			host.metrics().invariant(M_UPGRADED, true);
			log.info("upgraded {} ({}) as {}: v1 {} in {} ms", file, hash, mode.wire(), b.getResult().getAllTime(), o.millis);
		}
		catch (Exception e)
		{
			converting.remove(hash);
			onLedger(() ->
			{
				held.remove(hash);
				return null;
			});
			if (handedOver)
			{
				// nothing of 2.0 is used for this account: 1.x keeps (and saves) what it holds
				host.giveBack(name, false);
			}
			throw e;
		}
	}

	private void fail(String file, String hash, String name, Throwable e)
	{
		log.warn("upgrade of {} failed; it stays on 1.x", file, e);
		StringWriter w = new StringWriter();
		w.append("Flipping Utilities ").append(options.getApp()).append(" upgrade of ").append(file).append('\n');
		e.printStackTrace(new PrintWriter(w));
		MigrationStatus s = statuses.get(file);
		String msg = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause().getMessage()
			: e.getMessage();
		publish(file, s.failed(msg == null ? e.getClass().getSimpleName() : msg, w.toString()).withIds(hash, name));
		host.metrics().invariant(M_UPGRADED, false);
	}

	/** "Retry" of the failed state (or the wizard after a cancelled apply). */
	public void retry(String file)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || s.getState() != MigrationStatus.State.FAILED)
		{
			return;
		}
		baselines.remove(file);
		publish(file, MigrationStatus.queued(s.getAccountHash(), s.getDisplayName(), file));
		migrationThread.execute(() -> upgrade(file, s.getAccountHash() == null ? null
			: new String[]{s.getAccountHash(), s.getDisplayName()}));
	}

	/**
	 * The wizard's Apply: converts in the chosen mode with the ticked carry-in. The account must be known (logged in
	 * once, or the file records its id); otherwise the choice is kept and applied at its login.
	 */
	public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || (s.getState() != MigrationStatus.State.WIZARD && s.getState() != MigrationStatus.State.FAILED))
		{
			return;
		}
		Map<Integer, MigrationBuild.CarryIn> c = carry == null ? Collections.emptyMap() : new HashMap<>(carry);
		String hash = s.getAccountHash();
		publish(file, s.chose(mode).running(0, 0, s.getPreview() == null ? 0 : s.getPreview().getOrders()));
		migrationThread.execute(() ->
		{
			try
			{
				if (hash == null)
				{
					pendingChoices.put(file, new Object[]{mode, c});
					waitForLogin(file, s.getDisplayName());
					return;
				}
				Migrator.Baseline base = baselines.computeIfAbsent(file, this::load);
				convert(file, hash, s.getDisplayName(), mode, c, base, false);
			}
			catch (Throwable e)
			{
				fail(file, hash, s.getDisplayName(), e);
			}
		});
	}

	private final Map<String, Object[]> pendingChoices = new ConcurrentHashMap<>();

	/** "Looks right": dual-write ends for the scoped account (null = every upgraded account). */
	public CompletableFuture<Integer> confirm(String hash)
	{
		return engine.submit(() ->
		{
			int n = 0;
			for (AccountRuntime a : accounts.values())
			{
				if ((hash == null || hash.equals(a.hash)) && a.writer && !a.confirmed())
				{
					// last dual-write first: the v1 file is left with everything up to now
					a.writeV1(options.now(), () -> host.beforeV1Write(a.v1Name), true);
					a.v1.confirm();
					publishUpgraded(a);
					n++;
				}
			}
			return n;
		});
	}

	/** "Keep the v1 file updated" (Data screen, before going back to 1.x): dual-write starts again. */
	public CompletableFuture<Boolean> keepV1Updated(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null || !a.writer || !a.confirmed())
			{
				return false;
			}
			JsonObject m = a.store.state().section("migration");
			m.addProperty("state", com.flippingutilities.v2.storage.AccountState.MIGRATION_CONVERTED);
			a.store.saveState();
			a.writeV1(options.now(), () -> host.beforeV1Write(a.v1Name), true);
			publishUpgraded(a);
			return true;
		});
	}

	/**
	 * "Redo setup" (Data screen): the account's journal is moved aside (never deleted), the v1 file (dual-written, so
	 * current; a confirmed account writes it once more first) gets the wizard again. Choices you made in 2.0 are
	 * carried over by the next apply.
	 */
	public CompletableFuture<Boolean> redo(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null || !a.writer || a.v1Name == null)
			{
				return false;
			}
			if (a.confirmed())
			{
				a.store.state().section("migration").addProperty("state",
					com.flippingutilities.v2.storage.AccountState.MIGRATION_CONVERTED);
				a.store.saveState();
			}
			a.logout(options.now(), () -> host.beforeV1Write(a.v1Name));
			List<LedgerRecord> choices = new ArrayList<>();
			a.store.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if ((r instanceof DecisionRecord && ((DecisionRecord) r).getOrigin() != Origin.MIGRATION)
					|| r instanceof PolicyRecord || r instanceof GroupRecord)
				{
					choices.add(r);
				}
			});
			String file = a.v1.fileName();
			a.close();
			accounts.remove(hash);
			engine.flush().join();
			profile.closeAccount(hash);
			Filepath dir = profile.accountsDir().joinSegment(hash);
			dir.moveTo(profile.accountsDir().joinSegment(hash + ".redo-" + options.now()));
			engine.rebuild(hash).join();
			carried.put(hash, choices);
			host.giveBack(a.v1Name, true);
			baselines.remove(file);
			statuses.put(file, MigrationStatus.queued(hash, a.v1Name, file));
			migrationThread.execute(() -> redoPreview(file, hash, a.v1Name));
			changed();
			return true;
		});
	}

	/** Choices made in 2.0 before a redo, re-applied after the next conversion (refused ones are skipped). */
	private final Map<String, List<LedgerRecord>> carried = new ConcurrentHashMap<>();

	private void redoPreview(String file, String hash, String name)
	{
		try
		{
			Migrator.Baseline base = baselines.computeIfAbsent(file, this::load);
			publish(file, statuses.get(file).wizard(preview(file, base)).withIds(hash, name));
		}
		catch (Throwable e)
		{
			fail(file, hash, name, e);
		}
	}

	private <T> T onLedger(Callable<T> c) throws Exception
	{
		try
		{
			return engine.submit(c).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			if (e.getCause() instanceof Exception)
			{
				throw (Exception) e.getCause();
			}
			throw e;
		}
	}

	// ================================================================== read side

	private void publishUpgraded(AccountRuntime a)
	{
		JsonObject m = a.store.state().section("migration");
		String file = a.v1.fileName();
		if (file == null)
		{
			return;
		}
		MigrationMode mode = m.has(Migrator.MODE) ? MigrationMode.fromWire(m.get(Migrator.MODE).getAsString()) : MigrationMode.RECALC;
		statuses.put(file, MigrationStatus.migrated(a.hash, a.v1Name, file, a.confirmed(), mode,
			m.has(Migrator.V1_ALL_TIME) ? m.get(Migrator.V1_ALL_TIME).getAsLong() : 0,
			m.has(Migrator.V2_ALL_TIME) ? m.get(Migrator.V2_ALL_TIME).getAsLong() : 0,
			m.has(Migrator.LARGE) && m.get(Migrator.LARGE).getAsBoolean(),
			m.has(Migrator.AUTO) && m.get(Migrator.AUTO).getAsBoolean(),
			m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong() : 0));
		List<LedgerRecord> choices = carried.remove(a.hash);
		if (choices != null && !choices.isEmpty())
		{
			int applied = 0;
			for (LedgerRecord r : choices)
			{
				try
				{
					engine.apply(a.hash, r).join();
					applied++;
				}
				catch (RuntimeException e)
				{
					log.debug("choice {} doesn't apply after the redo", r, e);
				}
			}
			log.info("redo of {}: {} of {} earlier choices carried over", a.hash, applied, choices.size());
		}
		changed();
	}

	private void publish(String file, MigrationStatus s)
	{
		if (s != null)
		{
			statuses.put(file, s);
			changed();
		}
	}

	private void changed()
	{
		version.incrementAndGet();
		for (Consumer<V2Runtime> l : listeners)
		{
			l.accept(this);
		}
	}

	public void addListener(Consumer<V2Runtime> l)
	{
		listeners.add(l);
	}

	/** Changes whenever the ledger or an upgrade moved (O(1), any thread). */
	public long version()
	{
		return version.get() * 31 + engine.snapshot().getGeneration();
	}

	public Map<String, MigrationStatus> statuses()
	{
		return Collections.unmodifiableMap(new LinkedHashMap<>(statuses));
	}

	/**
	 * The status of an account's upgrade, by hash, or by display name for a file that never recorded its account
	 * (the 1.x adapter keys those accounts by name); null when unknown.
	 */
	/**
	 * When 2.0 last wrote the account's v1 file and when the upgrade was confirmed (0 = never), for the Data screen.
	 * Null when the account isn't open here.
	 */
	public CompletableFuture<long[]> v1Times(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				return null;
			}
			JsonObject v1 = a.store.state().v1();
			JsonObject m = a.store.state().section("migration");
			long written = v1 != null && v1.has("writtenAt") ? v1.get("writtenAt").getAsLong() : 0;
			long confirmed = m.has("confirmedAt") ? m.get("confirmedAt").getAsLong() : 0;
			return new long[]{written, confirmed};
		});
	}

	/** Accounts that couldn't be opened at start (their journal is left as it is). */
	private final java.util.concurrent.atomic.AtomicLong failedOpens = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * W10's storage counters over every open account (any thread; waits briefly for the ledger thread, zeros if busy).
	 */
	public com.flippingutilities.v2.selfcheck.StorageCounters.Snapshot storageCounters()
	{
		try
		{
			return engine.submit(() ->
			{
				long corrupt = 0;
				long repaired = 0;
				long failed = failedOpens.get();
				java.util.List<com.flippingutilities.v2.storage.StorageHealth> all = new ArrayList<>();
				all.add(profile.profileHealth());
				for (AccountRuntime a : accounts.values())
				{
					all.add(a.store.health());
				}
				for (com.flippingutilities.v2.storage.StorageHealth h : all)
				{
					corrupt += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.MALFORMED_LINE)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.INVALID_RECORD)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.GZIP_DAMAGED);
					repaired += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.TORN_TAIL_REPAIRED);
					failed += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.STATE_UNREADABLE)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.LOTS_UNREADABLE);
				}
				return new com.flippingutilities.v2.selfcheck.StorageCounters.Snapshot(corrupt, repaired, failed, 0);
			}).get(2, TimeUnit.SECONDS);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			return com.flippingutilities.v2.selfcheck.StorageCounters.NONE.snapshot();
		}
		catch (Exception e)
		{
			return com.flippingutilities.v2.selfcheck.StorageCounters.NONE.snapshot();
		}
	}

	/** Accounts open here (ledger thread). */
	java.util.Set<String> upgradedAccounts()
	{
		return new java.util.LinkedHashSet<>(accounts.keySet());
	}

	/** An open account (ledger thread), or null. */
	AccountRuntime accountRuntime(String hash)
	{
		return accounts.get(hash);
	}

	/** The hash of an upgraded account known under this 1.x display name, or null (on 1.x, unknown). */
	public String upgradedHashOf(String displayName)
	{
		if (displayName == null)
		{
			return null;
		}
		for (MigrationStatus s : statuses.values())
		{
			if (s.isUpgraded() && s.getAccountHash() != null && displayName.equalsIgnoreCase(s.getDisplayName()))
			{
				return s.getAccountHash();
			}
		}
		return null;
	}

	public MigrationStatus statusOf(String id)
	{
		if (id == null)
		{
			return null;
		}
		MigrationStatus byName = null;
		for (MigrationStatus s : statuses.values())
		{
			if (id.equals(s.getAccountHash()))
			{
				return s;
			}
			if (s.getAccountHash() == null && id.equalsIgnoreCase(s.getDisplayName()))
			{
				byName = s;
			}
		}
		return byName;
	}

	/** True when the account's stats come from the ledger (upgraded). */
	public boolean upgraded(String hash)
	{
		MigrationStatus s = statusOf(hash);
		return s != null && s.isUpgraded();
	}

	public String loggedIn()
	{
		return loggedIn;
	}

	public LedgerEngine engine()
	{
		return engine;
	}

	public LedgerSnapshot snapshot()
	{
		return engine.snapshot();
	}

	public ProfileStore profile()
	{
		return profile;
	}

	public StoreOptions options()
	{
		return options;
	}

	public Host host()
	{
		return host;
	}

	/** Runs a read on the ledger thread (sidebar sources, Data screen). */
	public <T> CompletableFuture<T> read(Callable<T> c)
	{
		return engine.submit(c);
	}

	/** Display names of upgraded accounts by hash (ledger thread). */
	Map<String, String> names()
	{
		Map<String, String> out = new LinkedHashMap<>();
		for (AccountRuntime a : accounts.values())
		{
			out.put(a.hash, a.v1Name);
		}
		return out;
	}
}
