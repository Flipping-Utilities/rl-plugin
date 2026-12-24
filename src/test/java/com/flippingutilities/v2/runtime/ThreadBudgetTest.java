package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.ui.MigrationWizardProbe;
import com.google.gson.Gson;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import javax.swing.SwingUtilities;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Assume;
import org.junit.Test;

import static org.junit.Assert.assertTrue;

/**
 * W3 acceptance, threads: with the largest corpus history (Novitas, ~179k orders) previewing, converting, opening and
 * taking offers, every call the client thread makes into 2.0 and every setup-window step on the EDT stays under 16 ms
 * (one frame). The heavy work runs on the ledger and migration threads; these calls only copy and queue. Skipped
 * without the corpus.
 */
@Category(SlowTests.class)
public class ThreadBudgetTest
{
	static final long FRAME_NS = 16_000_000L;
	static final String HASH = "31337";
	private ScheduledExecutorService scheduler;
	private V2Runtime rt;
	private final long started = System.currentTimeMillis() - 1000;
	private final Map<String, Long> worst = new LinkedHashMap<>();
	private final Map<String, Integer> calls = new LinkedHashMap<>();
	/** Sidebar worker calls: not on a frame budget, held to {@link #WORKER_NS}. */
	private final Map<String, Long> worker = new LinkedHashMap<>();
	static final long WORKER_NS = 1_000_000_000L;

	@After
	public void tearDown()
	{
		if (rt != null)
		{
			rt.close();
		}
		if (scheduler != null)
		{
			scheduler.shutdownNow();
		}
	}

	private <T> T time(String what, Callable<T> c) throws Exception
	{
		long t0 = System.nanoTime();
		T v = c.call();
		long ns = System.nanoTime() - t0;
		worst.merge(what, ns, Math::max);
		calls.merge(what, 1, Integer::sum);
		return v;
	}

	/** Eight orders, each seen eleven times: a new one every time leaves the ledger thread thousands to end, on a busy PC for hours. */
	private void clientThreadCalls(int round) throws Exception
	{
		time("client: observe", () ->
		{
			long at = System.currentTimeMillis();
			int order = round / 88;
			long filled = round / 8 % 11;
			rt.observe(HASH, TradeRecord.builder().id("w3-budget-" + order + "-" + round % 8).account(HASH).itemId(1333).buy(order % 2 == 0)
				.slot(round % 8).offerPrice(15_000L).totalQty(10).filledQty(filled).spent(filled * 15_000L)
				.state(TradeState.ACTIVE).createdAt(started + order).updatedAt(at).source("plugin").build(), at, at, Quality.LIVE);
			return null;
		});
		time("client: upgraded + statusOf + version", () -> rt.upgraded(HASH) && rt.statusOf("Novitas") != null && rt.version() >= 0);
		time("ui: statuses copy", () -> new LinkedHashMap<>(rt.statuses()));
		time("ui: ledger snapshot", rt::snapshot);
	}

	@Test
	public void novitasStaysOffTheClientThreadAndTheEdt() throws Exception
	{
		Path corpus = V2RuntimeTest.corpus();
		Assume.assumeTrue("corpus not found", Files.isRegularFile(corpus.resolve("Novitas.json")));
		Path root = Files.createTempDirectory("w3-budget-");
		Files.copy(corpus.resolve("Novitas.json"), root.resolve("Novitas.json"), StandardCopyOption.COPY_ATTRIBUTES);
		scheduler = Executors.newSingleThreadScheduledExecutor();
		rt = new V2Runtime(new V2Runtime.Host()
		{
			final SelfCheckMetrics metrics = new SelfCheckMetrics();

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
			public SelfCheckMetrics metrics()
			{
				return metrics;
			}
		}, scheduler, StoreOptions.builder().fsync(false).build());
		time("client: start", () -> rt.start());

		// WP1: the dry run of a 179k-order history runs while the client keeps calling in, then the file (no account id)
		// waits for its login, upgraded in the recommended mode without asking
		int round = 0;
		while (!state(MigrationStatus.State.WAITING) && !state(MigrationStatus.State.FAILED))
		{
			clientThreadCalls(round++);
			Thread.sleep(20);
		}
		MigrationStatus s = rt.statuses().get("Novitas.json");
		assertTrue("Novitas waits for its login: " + s.getState() + " " + s.getError(), s.getState() == MigrationStatus.State.WAITING);
		time("client: login", () ->
		{
			rt.onLogin(HASH, "Novitas", System.currentTimeMillis());
			return null;
		});
		// conversion and the engine's load of the account (offers wait in .pending meanwhile)
		while (!rt.upgraded(HASH))
		{
			clientThreadCalls(round++);
			Thread.sleep(20);
		}

		// "Review…": the numbers are recomputed from the frozen file while the account records
		rt.review(HASH).join();
		while (!state(MigrationStatus.State.REVIEW) || rt.statuses().get("Novitas.json").getPreview() == null)
		{
			clientThreadCalls(round++);
			Thread.sleep(20);
		}
		s = rt.statuses().get("Novitas.json");

		// the setup window on the EDT, every step with Novitas' numbers and its carry-in list
		MigrationWizardProbe wizard = SwingCall.get(() -> new MigrationWizardProbe(rt));
		int unsold = s.getPreview().getUnsold().size();
		// the first Swing layout in this JVM loads fonts, look-and-feel and classes the running client loaded at startup
		// (the sidebar is built before any setup window), so it is reported apart and not held to a frame
		long t0 = System.nanoTime();
		SwingUtilities.invokeAndWait(() ->
		{
			wizard.open("Novitas.json");
			wizard.layout();
		});
		long coldNs = System.nanoTime() - t0;
		edt("edt: setup window open + layout", () ->
		{
			wizard.open("Novitas.json");
			wizard.layout();
		});
		edt("edt: choose keep past", () -> wizard.choose(MigrationMode.HYBRID));
		edt("edt: preview step", wizard::preview);
		// first checkboxes and chips in this JVM (their look-and-feel classes load): reported apart, like the first layout
		long t1 = System.nanoTime();
		SwingUtilities.invokeAndWait(() ->
		{
			wizard.carry();
			wizard.layout();
		});
		long coldCarryNs = System.nanoTime() - t1;
		edt("edt: preview step", wizard::preview);
		edt("edt: carry-in step (" + unsold + " items) + layout", () ->
		{
			wizard.carry();
			wizard.layout();
		});
		edt("edt: tick one", wizard::tickFirst);
		edt("edt: show more + layout", () ->
		{
			wizard.showMore();
			wizard.layout();
		});
		edt("edt: poll", wizard::poll);

		// Apply rebuilds the account in that mode (offers wait in .pending meanwhile)
		time("ui: apply", () ->
		{
			rt.apply("Novitas.json", MigrationMode.HYBRID, Collections.<Integer, MigrationBuild.CarryIn>emptyMap());
			return null;
		});
		while (!state(MigrationStatus.State.CONFIRMED))
		{
			if (state(MigrationStatus.State.FAILED))
			{
				throw new AssertionError("rebuild failed: " + rt.statuses().get("Novitas.json").getError());
			}
			clientThreadCalls(round++);
			edt("edt: poll", wizard::poll);
			Thread.sleep(20);
		}
		List<SlotSnapshot> slots = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			slots.add(new SlotSnapshot(i, 0, false, 0, 0, 0, false, false));
		}
		time("client: login slots", () ->
		{
			rt.onLoginSlots(HASH, slots, System.currentTimeMillis());
			return null;
		});
		for (int i = 0; i < 300; i++)
		{
			clientThreadCalls(round++);
		}

		// the sidebar worker (not a frame budget, but the Profit tab must fill in well under a second)
		com.flippingutilities.v2.ui.model.LedgerSource none = (com.flippingutilities.v2.ui.model.LedgerSource) java.lang.reflect.Proxy
			.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{com.flippingutilities.v2.ui.model.LedgerSource.class},
				(p, m, a) -> m.getName().equals("accounts") ? Collections.emptyList() : m.getName().equals("sessionStartMs") ? (Object) 0L : null);
		LedgerSidebarSource sidebar = new LedgerSidebarSource(rt, new LedgerSidebarSource.Host()
		{
			public com.flippingutilities.v2.ui.model.LedgerSource v1Ledger()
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

			public java.time.ZoneId zone()
			{
				return java.time.ZoneId.systemDefault();
			}

			public boolean whatsNewSeen()
			{
				return true;
			}
		}, id -> "Item " + id);
		// the 300 rounds above queued their observes on the ledger thread; time the queries, not that queue
		rt.read(() -> null).join();
		for (com.flippingutilities.v2.ui.model.Period p : java.util.Arrays.asList(com.flippingutilities.v2.ui.model.Period.ALL,
			com.flippingutilities.v2.ui.model.Period.of(com.flippingutilities.v2.ui.model.Period.Kind.THIS_YEAR),
			com.flippingutilities.v2.ui.model.Period.of(com.flippingutilities.v2.ui.model.Period.Kind.LAST_30D),
			com.flippingutilities.v2.ui.model.Period.of(com.flippingutilities.v2.ui.model.Period.Kind.THIS_WEEK)))
		{
			long w0 = System.nanoTime();
			sidebar.profit(com.flippingutilities.v2.ui.model.AccountScope.of(HASH), p, System.currentTimeMillis());
			worker.put("worker: profit " + p.getKind(), System.nanoTime() - w0);
		}
		time("client: logout", () ->
		{
			rt.onLogout(HASH);
			return null;
		});
		rt.read(() -> null).join();

		StringBuilder report = new StringBuilder();
		boolean ok = true;
		for (Map.Entry<String, Long> e : worst.entrySet())
		{
			boolean under = e.getValue() < FRAME_NS;
			ok &= under;
			report.append(String.format("  %-52s worst %7.2f ms over %,6d calls%s%n", e.getKey(), e.getValue() / 1e6,
				calls.get(e.getKey()), under ? "" : "  <-- a frame or more"));
		}
		for (Map.Entry<String, Long> e : worker.entrySet())
		{
			boolean under = e.getValue() < WORKER_NS;
			ok &= under;
			report.append(String.format("  %-52s %7.2f ms (worker, under 1 s)%s%n", e.getKey(), e.getValue() / 1e6, under ? "" : "  <-- too slow"));
		}
		report.append(String.format("  %-52s %7.2f ms (not held to a frame)%n", "edt: first Swing layout in a cold JVM", coldNs / 1e6));
		report.append(String.format("  %-52s %7.2f ms (not held to a frame)%n", "edt: first carry-in step in a cold JVM", coldCarryNs / 1e6));
		System.out.println("[threads] Novitas\n" + report);
		assertTrue("a client-thread or EDT call took a frame or more:\n" + report, ok);
	}

	private boolean state(MigrationStatus.State st)
	{
		MigrationStatus s = rt.statuses().get("Novitas.json");
		return s != null && s.getState() == st;
	}

	private void edt(String what, Runnable r) throws Exception
	{
		SwingUtilities.invokeAndWait(() ->
		{
			try
			{
				time(what, () ->
				{
					r.run();
					return null;
				});
			}
			catch (Exception e)
			{
				throw new RuntimeException(e);
			}
		});
	}

	/** Builds a Swing object on the EDT. */
	static final class SwingCall
	{
		static <T> T get(Callable<T> c) throws Exception
		{
			Object[] out = new Object[1];
			SwingUtilities.invokeAndWait(() ->
			{
				try
				{
					out[0] = c.call();
				}
				catch (Exception e)
				{
					throw new RuntimeException(e);
				}
			});
			@SuppressWarnings("unchecked")
			T t = (T) out[0];
			return t;
		}
	}
}
