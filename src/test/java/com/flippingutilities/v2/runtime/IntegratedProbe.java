package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.unresolved.PassCache;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;

/**
 * Child-JVM probe of the integrated 2.0 path on one corpus file: {@link V2Runtime} start, setup (the wizard's choice
 * applied), login, login slots, the W4 detectors' first pass, the sidebar's Profit and item page. Prints PROBE lines:
 * retained heap after all that, the ledger-thread cost of new trades, item page and custom range timings. With
 * {@code histo}, also prints the top of the live class histogram (jcmd). Used by {@code IntegratedMemoryTest} and by
 * hand for docs/v2/perf-followup.md.
 */
public final class IntegratedProbe
{
	static final String HASH = "4242";

	public static void main(String[] args) throws Exception
	{
		Path corpus = Paths.get(args[0]);
		String name = args[1];
		MigrationMode mode = MigrationMode.valueOf(args[2]);
		List<String> flags = Arrays.asList(args).subList(3, args.length);
		Path root = Files.createTempDirectory("v2-integrated-");
		Files.copy(corpus.resolve(name + ".json"), root.resolve(name + ".json"), StandardCopyOption.COPY_ATTRIBUTES);
		String file = name + ".json";
		ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r ->
		{
			Thread t = new Thread(r, "probe-scheduler");
			t.setDaemon(true);
			return t;
		});
		SelfCheckMetrics metrics = new SelfCheckMetrics();
		V2Runtime rt = new V2Runtime(new V2Runtime.Host()
		{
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
			public SelfCheckMetrics metrics()
			{
				return metrics;
			}
		}, scheduler, StoreOptions.defaults());
		long t0 = System.currentTimeMillis();
		rt.start().join();
		// the 1.x baseline / dry run, then the setup window's choice
		while (!state(rt, file, MigrationStatus.State.WIZARD) && !state(rt, file, MigrationStatus.State.WAITING)
			&& !state(rt, file, MigrationStatus.State.FAILED) && !rt.upgraded(HASH))
		{
			Thread.sleep(50);
		}
		if (state(rt, file, MigrationStatus.State.FAILED))
		{
			throw new IllegalStateException("upgrade failed: " + rt.statuses().get(file).getError());
		}
		if (state(rt, file, MigrationStatus.State.WIZARD))
		{
			rt.apply(file, mode, Collections.<Integer, MigrationBuild.CarryIn>emptyMap());
		}
		while (!state(rt, file, MigrationStatus.State.WAITING) && !rt.upgraded(HASH))
		{
			Thread.sleep(50);
		}
		rt.onLogin(HASH, name, System.currentTimeMillis());
		while (!rt.upgraded(HASH))
		{
			if (state(rt, file, MigrationStatus.State.FAILED))
			{
				throw new IllegalStateException("upgrade failed: " + rt.statuses().get(file).getError());
			}
			Thread.sleep(50);
		}
		List<SlotSnapshot> slots = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			slots.add(new SlotSnapshot(i, 0, false, 0, 0, 0, false, false));
		}
		rt.onLoginSlots(HASH, slots, System.currentTimeMillis());
		rt.read(() -> null).join();
		long upgradeMs = System.currentTimeMillis() - t0;
		System.out.printf("PROBE stage: after upgrade + login %.1f MB%n", retainedMb());
		if (flags.contains("dropBaselines"))
		{
			java.lang.reflect.Field f = V2Runtime.class.getDeclaredField("baselines");
			f.setAccessible(true);
			((Map<?, ?>) f.get(rt)).clear();
			System.out.printf("PROBE stage: baselines dropped %.1f MB%n", retainedMb());
		}

		// W4, as UnresolvedWiring binds it (detector thread), first pass waited for
		LedgerEngine engine = rt.engine();
		// the pass cache in the account folders, as UnresolvedWiring binds it (noCache: without)
		PassCache.Store cache = flags.contains("noCache") ? null : PassCache.store(new JournalLedgerStore(rt.profile()), new PassCache.Files()
		{
			@Override
			public byte[] read(String account) throws java.io.IOException
			{
				return rt.profile().account(account).readFile(PassCache.FILE);
			}

			@Override
			public void write(String account, byte[] data) throws java.io.IOException
			{
				rt.profile().account(account).writeFile(PassCache.FILE, data, false);
			}
		}, () -> !engine.isReadOnly());
		RecipeIndex recipes = flags.contains("catalog") ? RecipeIndex.of(RecipeCatalogService.loadBundled(RuneLiteAPI.GSON))
			: new RecipeIndex(() -> null);
		UnresolvedService.Options w4 = UnresolvedService.Options.builder()
			.recipes(recipes).itemNames(id -> "Item " + id).accountNames(a -> a)
			.limits(id -> null).lastSeen(() -> 0L).saveLastSeen(at -> { }).passCache(cache).build();
		UnresolvedService service = new UnresolvedService(engine, w4);
		UnresolvedSidebar unresolved = new UnresolvedSidebar(service, engine, UnresolvedSidebar.Options.builder()
			.accountNames(a -> a).sessionStart(s -> 0L).hiddenBefore(s -> null).build());
		long w0 = System.currentTimeMillis();
		if (!flags.contains("noW4"))
		{
			service.start();
		}
		while (!flags.contains("noW4") && !service.view().isComplete())
		{
			Thread.sleep(50);
		}
		long w4Ms = System.currentTimeMillis() - w0;
		System.out.printf("PROBE stage: after the W4 first pass %.1f MB (%d suggestions)%n", retainedMb(), service.view().getSuggestions().size());
		System.out.println("PROBE w4 pass " + service.getPassStats());

		LedgerSidebarSource sidebar = sidebar(rt);
		LedgerSource ledger = unresolved.ledger(sidebar);
		AccountScope scope = AccountScope.of(HASH);
		long now = System.currentTimeMillis();
		ledger.profit(scope, Period.ALL, now);
		int top = topItem(rt);
		ledger.item(scope, top, new ItemQuery(Period.ALL, null, 1), now);
		rt.read(() -> null).join();

		Runtime jvm = Runtime.getRuntime();
		double retained = retainedMb();
		System.out.printf("PROBE %s %s upgrade %d ms, w4 first pass %d ms, retained after login %.1f MB, max heap %d MB%n",
			name, mode, upgradeMs, w4Ms, retained, jvm.maxMemory() / 1048576);
		if (flags.contains("layout"))
		{
			layout(rt);
		}
		if (flags.contains("histo"))
		{
			histogram(40);
		}
		if (flags.contains("sizes"))
		{
			sizes(rt);
		}
		// keep everything above reachable until here
		if (service.view() == null || ledger == null)
		{
			throw new IllegalStateException();
		}
		if (flags.contains("restart"))
		{
			// the next start's first pass: a new service over the same ledger reads what the first one kept
			UnresolvedService.View first = service.view();
			service.close();
			UnresolvedService again = new UnresolvedService(engine, w4);
			long r0 = System.currentTimeMillis();
			again.start();
			while (!again.view().isComplete())
			{
				Thread.sleep(20);
			}
			long restartMs = System.currentTimeMillis() - r0;
			boolean same = sameView(first, again.view());
			System.out.printf("PROBE restart: w4 first pass %d ms, same view %s, %s%n", restartMs, same, again.getPassStats());
			again.close();
		}

		if (flags.contains("timings"))
		{
			timings(rt, ledger, scope, top);
		}
		service.close();
		rt.close();
		scheduler.shutdownNow();
		try (java.util.stream.Stream<Path> w = Files.walk(root))
		{
			w.sorted(java.util.Comparator.reverseOrder()).forEach(f -> f.toFile().delete());
		}
	}

	/**
	 * What stays reachable: the heap in use right after a full GC, the smallest of several. The runtime's timers keep
	 * running (fast tick, sync, the detector), so a single reading also counts whatever they allocated between the GC
	 * and the reading; on a loaded machine that was up to a few MB. That noise only ever adds, so the minimum is the
	 * closest to the live set, and it never reads below it.
	 */
	static double retainedMb() throws InterruptedException
	{
		Runtime jvm = Runtime.getRuntime();
		long min = Long.MAX_VALUE;
		for (int i = 0; i < 6; i++)
		{
			System.gc();
			min = Math.min(min, jvm.totalMemory() - jvm.freeMemory());
			Thread.sleep(100);
		}
		return min / 1048576.0;
	}

	private static boolean state(V2Runtime rt, String file, MigrationStatus.State st)
	{
		MigrationStatus s = rt.statuses().get(file);
		return s != null && s.getState() == st;
	}

	/** Lines per month and kind (transactions split into legacy and derived), plain/sealed size. */
	static void layout(V2Runtime rt) throws Exception
	{
		rt.read(() ->
		{
			com.flippingutilities.v2.storage.AccountStore st = rt.profile().account(HASH);
			for (java.time.YearMonth m : st.months())
			{
				Map<String, Integer> kinds = new java.util.TreeMap<>();
				st.scanMonth(m, e ->
				{
					String k = e.getRecord().kind();
					if (e.getRecord() instanceof com.flippingutilities.v2.model.TransactionRecord)
					{
						com.flippingutilities.v2.model.TransactionRecord x = (com.flippingutilities.v2.model.TransactionRecord) e.getRecord();
						k = x.getMethod() == com.flippingutilities.v2.model.Method.LEGACY ? "x-legacy" : "x-" + x.getType().wire();
					}
					kinds.merge(k, 1, Integer::sum);
				});
				Filepath plain = st.directory().joinSegment(com.flippingutilities.v2.storage.Months.plainName(m));
				System.out.printf("LAYOUT %s %s plain %d B %s%n", m, st.isSealed(m) ? "sealed" : "      ", plain.exists() ? plain.size() : 0, kinds);
			}
			return null;
		}).join();
	}

	/** The item with the most journal lines (the slowest item page). */
	static int topItem(V2Runtime rt) throws Exception
	{
		return rt.read(() ->
		{
			Map<Integer, Integer> counts = new java.util.HashMap<>();
			rt.profile().account(HASH).loadAll(e ->
			{
				for (int it : e.getItems())
				{
					counts.merge(it, 1, Integer::sum);
				}
			});
			counts.remove(0);
			return counts.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();
		}).join();
	}

	static LedgerSidebarSource sidebar(V2Runtime rt)
	{
		LedgerSource none = (LedgerSource) java.lang.reflect.Proxy.newProxyInstance(IntegratedProbe.class.getClassLoader(),
			new Class<?>[]{LedgerSource.class}, (p, m, a) -> m.getName().equals("accounts") ? Collections.emptyList()
				: m.getName().equals("sessionStartMs") ? (Object) 0L : null);
		return new LedgerSidebarSource(rt, new LedgerSidebarSource.Host()
		{
			public LedgerSource v1Ledger()
			{
				return none;
			}

			public com.flippingutilities.v2.ui.model.SidebarActions v1Actions()
			{
				return null;
			}

			public com.flippingutilities.v2.live.LiveSnapshot live()
			{
				return com.flippingutilities.v2.live.LiveSnapshot.EMPTY;
			}

			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			public ZoneId zone()
			{
				return ZoneOffset.UTC;
			}

			public boolean whatsNewSeen()
			{
				return true;
			}
		}, id -> "Item " + id);
	}

	/** Ledger-thread cost of new trades, item page and custom range (medians and worst over a few runs). */
	static void timings(V2Runtime rt, LedgerSource ledger, AccountScope scope, int top) throws Exception
	{
		// new trades: placed (0 filled), a partial fill, completed: ledger thread round trip each (queue empty)
		int n = 40;
		long[] placed = new long[n], partial = new long[n], done = new long[n];
		for (int i = 0; i < n; i++)
		{
			long at = System.currentTimeMillis();
			TradeRecord.TradeRecordBuilder b = TradeRecord.builder().id("perf-" + i).account(HASH).itemId(1333 + (i % 5) * 2)
				.buy(i % 2 == 0).slot(i % 8).offerPrice(15_000L).totalQty(10).createdAt(at - 1000).source("plugin");
			placed[i] = observe(rt, b.filledQty(0).spent(0).state(TradeState.ACTIVE).updatedAt(at).build(), at);
			partial[i] = observe(rt, b.filledQty(4).spent(60_000).state(TradeState.ACTIVE).updatedAt(at + 1).build(), at + 1);
			done[i] = observe(rt, b.filledQty(10).spent(150_000).state(TradeState.COMPLETE).updatedAt(at + 2).build(), at + 2);
		}
		System.out.printf("PROBE ledger thread per trade event: placed %s, partial fill %s, completed %s%n", stats(placed),
			stats(partial), stats(done));
		rt.read(() ->
		{
			com.flippingutilities.v2.storage.AccountStore st = rt.profile().account(HASH);
			long[] months = new long[20], item = new long[20], write = new long[20];
			int[] lines = new int[1];
			for (int i = 0; i < 20; i++)
			{
				long s0 = System.nanoTime();
				st.months();
				months[i] = System.nanoTime() - s0;
				s0 = System.nanoTime();
				lines[0] = 0;
				st.loadItem(1333, e -> lines[0]++);
				item[i] = System.nanoTime() - s0;
				s0 = System.nanoTime();
				st.writeFile("probe.json", new byte[300]);
				write[i] = System.nanoTime() - s0;
			}
			System.out.printf("PROBE parts: months() %s; loadItem(1333, %d lines) %s; atomic 300 B write %s%n", stats(months), lines[0],
				stats(item), stats(write));
			return null;
		}).join();
		{
			long[] pub = new long[20];
			for (int i = 0; i < 20; i++)
			{
				long s0 = System.nanoTime();
				rt.engine().append(HASH, Collections.emptyList()).join(); // nothing to journal: the snapshot publish alone
				pub[i] = System.nanoTime() - s0;
			}
			System.out.printf("PROBE parts: engine snapshot publish %s%n", stats(pub));
		}

		long now = System.currentTimeMillis();
		int runs = 7;
		long[] item = new long[runs], item30 = new long[runs], custom = new long[runs], customOld = new long[runs];
		LocalDate today = LocalDate.now(ZoneOffset.UTC);
		for (int i = 0; i < runs; i++)
		{
			long s = System.nanoTime();
			ledger.item(scope, top, new ItemQuery(Period.ALL, null, 1), now);
			item[i] = System.nanoTime() - s;
			s = System.nanoTime();
			ledger.item(scope, top, new ItemQuery(Period.LAST_30D, null, 1), now);
			item30[i] = System.nanoTime() - s;
			s = System.nanoTime();
			// a custom range starting mid-month a year ago (partial month far outside the hot window)
			ledger.profit(scope, Period.custom(today.minusYears(1).withDayOfMonth(15), today.minusMonths(6).withDayOfMonth(10)), now);
			custom[i] = System.nanoTime() - s;
			s = System.nanoTime();
			ledger.profit(scope, Period.custom(LocalDate.of(2024, 3, 17), LocalDate.of(2024, 4, 9)), now);
			customOld[i] = System.nanoTime() - s;
		}
		System.out.printf("PROBE item page (item %d, all) %s; item page last 30 days %s; custom range 1y..6m ago %s; custom range 2024-03-17..2024-04-09 %s%n",
			top, stats(item), stats(item30), stats(custom), stats(customOld));
	}

	private static long observe(V2Runtime rt, TradeRecord t, long at) throws Exception
	{
		rt.read(() -> null).join();
		long[] took = new long[1];
		rt.observe(HASH, t, at, at, Quality.LIVE);
		// the observe is queued before this read: time it on the ledger thread itself
		rt.read(() -> null).join();
		took[0] = lastObserveNanos(rt);
		return took[0];
	}

	/** Set by {@link V2Runtime} after each observe (ns on the ledger thread). */
	private static long lastObserveNanos(V2Runtime rt)
	{
		return rt.lastObserveNanos();
	}

	private static String stats(long[] ns)
	{
		long[] s = ns.clone();
		Arrays.sort(s);
		return String.format("median %.1f ms, p90 %.1f ms, worst %.1f ms", s[s.length / 2] / 1e6, s[(int) (s.length * 0.9)] / 1e6,
			s[s.length - 1] / 1e6);
	}

	/** Rough sizes of the long-lived structures (reflection; for the perf notes). */
	static void sizes(V2Runtime rt) throws Exception
	{
		rt.read(() ->
		{
			try
			{
				Object st = rt.profile().account(HASH);
				Map<?, ?> sealed = (Map<?, ?>) field(st, "sealedIndex");
				long entries = 0, count = 0, cap = 0, blocks = 0;
				for (Object idx : sealed.values())
				{
					Map<?, ?> items = (Map<?, ?>) field(idx, "items");
					for (Object e : items.values())
					{
						entries++;
						count += (int) field(e, "count");
						Object o = field(e, "offsets");
						cap += o instanceof long[] ? ((long[]) o).length * 8L : 0;
						Object pk = fieldOrNull(e, "packed");
						cap += pk instanceof int[] ? ((int[]) pk).length * 4L : 0;
					}
					blocks += ((List<?>) field(idx, "blocks")).size();
					System.out.printf("SETTLE %s known=%s minClosed=%s voids=%s unread=%s%n", field(idx, "month"), field(idx, "settledKnown"),
						java.time.Instant.ofEpochMilli(Math.min((long) field(idx, "minClosedAt"), 4102444800000L)), field(idx, "voidLines"),
						field(idx, "unreadLines"));
				}
				System.out.printf("SIZES sealed indexes %d months, %d item entries, %d offsets, %d KB offset arrays, %d blocks%n",
					sealed.size(), entries, count, cap / 1024, blocks);
				Map<?, ?> plain = (Map<?, ?>) field(st, "plainIdx");
				System.out.printf("SIZES plain indexes %d%n", plain.size());
				Object engine = rt.engine();
				Object acc = field(engine, "index");
				if (acc != null)
				{
					System.out.printf("SIZES engine totals rows %d%n", ((Map<?, ?>) field(acc, "rows")).size());
				}
			}
			catch (ReflectiveOperationException e)
			{
				throw new IllegalStateException(e);
			}
			return null;
		}).join();
	}

	private static Object field(Object o, String name) throws ReflectiveOperationException
	{
		for (Class<?> c = o.getClass(); c != null; c = c.getSuperclass())
		{
			try
			{
				java.lang.reflect.Field f = c.getDeclaredField(name);
				f.setAccessible(true);
				return f.get(o);
			}
			catch (NoSuchFieldException e)
			{
				// up
			}
		}
		throw new NoSuchFieldException(name);
	}

	private static Object fieldOrNull(Object o, String name) throws ReflectiveOperationException
	{
		try
		{
			return field(o, name);
		}
		catch (NoSuchFieldException e)
		{
			return null;
		}
	}

	/** True when two views list the same suggestions with the same numbers, texts and answers. */
	static boolean sameView(UnresolvedService.View a, UnresolvedService.View b)
	{
		if (a.getSuggestions().size() != b.getSuggestions().size())
		{
			System.out.println("PROBE differs: " + a.getSuggestions().size() + " vs " + b.getSuggestions().size() + " suggestions");
			return false;
		}
		for (int i = 0; i < a.getSuggestions().size(); i++)
		{
			String x = describe(a.getSuggestions().get(i)), y = describe(b.getSuggestions().get(i));
			if (!x.equals(y))
			{
				System.out.println("PROBE differs at " + i + ":\n  " + x + "\n  " + y);
				return false;
			}
		}
		return true;
	}

	static String describe(com.flippingutilities.v2.unresolved.Suggestion s)
	{
		StringBuilder b = new StringBuilder(s.getKey()).append('|').append(s.getKind()).append('|').append(s.getItemName()).append('|')
			.append(s.getQty()).append('|').append(s.getUncovered()).append('|').append(s.getAtMs()).append('|').append(s.getStake())
			.append('|').append(s.getValueNow()).append('|').append(s.getGuessText()).append('|').append(s.getGuessResult()).append('|')
			.append(s.getGroup()).append('|').append(s.getGuessChoice()).append('|').append(s.getConfidence()).append('|')
			.append(s.isUnchecked()).append('|').append(s.isLive()).append('|').append(s.getAnchors());
		for (com.flippingutilities.v2.unresolved.Choice c : s.getChoices())
		{
			b.append('|').append(c.getId()).append(':').append(c.getProfitDelta()).append(':').append(c.getInput()).append(':')
				.append(c.isDeferred() || !c.getRecords().isEmpty());
		}
		return b.toString();
	}

	private static void histogram(int lines) throws Exception
	{
		String pid = ManagementFactory.getRuntimeMXBean().getName().split("@")[0];
		String jcmd = Paths.get(System.getProperty("java.home"), "bin", "jcmd").toString();
		Process p = new ProcessBuilder(jcmd, pid, "GC.class_histogram").redirectErrorStream(true).start();
		try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8)))
		{
			String line;
			int i = 0;
			while ((line = r.readLine()) != null && i++ < lines + 3)
			{
				System.out.println("HISTO " + line);
			}
		}
		p.waitFor();
	}
}
