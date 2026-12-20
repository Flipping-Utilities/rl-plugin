package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.sync.SiteApi;
import com.flippingutilities.sync.SiteApiException;
import com.flippingutilities.sync.SiteAuth;
import com.flippingutilities.sync.SiteSession;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.sync.DeviceIdentity;
import com.flippingutilities.v2.sync.HttpSyncTransport;
import com.flippingutilities.v2.sync.SyncException;
import com.flippingutilities.v2.sync.SyncLedger;
import com.flippingutilities.v2.sync.SyncResult;
import com.flippingutilities.v2.sync.SyncTransport;
import com.flippingutilities.v2.sync.SyncV2Engine;
import com.flippingutilities.v2.sync.SyncV2Host;
import com.flippingutilities.v2.sync.SyncWire;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Sync v2 against a real deployed site (beta.osrs.cloud) and a real site user, with the real plugin runtime: several
 * {@link V2Runtime}s, each in its own temp profile, over {@link HttpSyncTransport} with the plugin's own
 * {@link SiteAuth} token exchange. No game client. Skipped unless {@code SYNC_V2_BETA_URL} and
 * {@code SYNC_V2_BETA_SESSION_FILE} (a file holding a better-auth session token) are set; run it with
 * {@code ./gradlew betaSyncCheck}.
 *
 * <p>The site user may hold real accounts. This test writes only to accounts it creates (random 19-digit ids, rsn
 * {@code zz-synctest-<random>}): {@link Guard} refuses, before anything is sent, every lease and every push that names
 * another account, and the test fails on it.</p>
 *
 * <ol>
 *   <li>Write path: PC1 trades on T1 (flips, a partial sale, a delete and an undo), PC2 pulls; PC1 logs out, PC2 logs
 *   into T1 and trades; then PC1 on T1 and PC2 on T2 at once. Both PCs equal the site and the site's summary.</li>
 *   <li>A fresh PC pulls the user's whole history, read-only: time, requests, records, heap, ledger-thread waits; its
 *   totals of the test accounts equal the others'; the real accounts' totals beside the site summary (information).</li>
 *   <li>Crash takeover: PC2 dies holding T2's lease with unpushed offers, PC1 takes over after the lease TTL, PC2 comes
 *   back: nothing lost.</li>
 * </ol>
 *
 * <p>{@code SYNC_V2_BETA_CLEANUP=1} tombstones the test accounts' trades at the end (site bulk delete, per account).
 * {@code SYNC_V2_BETA_SKIP=takeover} skips scenario 3.</p>
 */
public class BetaSyncCheckTest
{
	static final Gson GSON = RuneLiteAPI.GSON;
	private static final String NL = "\n";
	private static final String URL = System.getenv("SYNC_V2_BETA_URL");
	private static final String SESSION_FILE = System.getenv("SYNC_V2_BETA_SESSION_FILE");
	private static final String UA = "Anyny0 - antony@osrs.cloud";
	private static final Set<String> LEASE_CODES = new HashSet<>(Arrays.asList(SyncResult.LEASE_NOT_HELD, SyncResult.PULL_REQUIRED));

	private OkHttpClient http;
	private Limiter limiter;
	private SiteAuth auth;
	private ScheduledExecutorService scheduler;
	private final List<Pc> pcs = new ArrayList<>();
	private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());
	private final List<String> leaseRefusals = Collections.synchronizedList(new ArrayList<>());
	/** Requests the guard stopped: any is a failure. */
	private final List<String> violations = Collections.synchronizedList(new ArrayList<>());
	private final List<String> report = new ArrayList<String>()
	{
		@Override
		public boolean add(String line)
		{
			System.out.println("[beta] " + line);
			return super.add(line);
		}
	};
	private final List<String> soft = new ArrayList<>();
	private final SecureRandom random = new SecureRandom();
	/** This run's accounts: id -> rsn. */
	private final Map<String, String> mine = new LinkedHashMap<>();
	private long startCursor;
	private String t1, t2;

	@Before
	public void setUp() throws Exception
	{
		Assume.assumeTrue("SYNC_V2_BETA_URL / SYNC_V2_BETA_SESSION_FILE not set",
			URL != null && !URL.isEmpty() && SESSION_FILE != null && !SESSION_FILE.isEmpty());
		String session = new String(Files.readAllBytes(Paths.get(SESSION_FILE)), StandardCharsets.UTF_8).trim();
		limiter = new Limiter(60, 1.5);
		http = new OkHttpClient.Builder().addInterceptor(limiter).readTimeout(3, TimeUnit.MINUTES)
			.writeTimeout(3, TimeUnit.MINUTES).build();
		SiteApi api = new SiteApi(http, GSON, () -> URL, () -> null);
		SiteSession s = new SiteSession();
		s.setSessionToken(session);
		auth = new SiteAuth(api, new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return s;
			}

			@Override
			public void save(SiteSession x)
			{
			}
		}, System::currentTimeMillis);
		scheduler = Executors.newScheduledThreadPool(2);
		t1 = newAccount();
		t2 = newAccount();
	}

	@After
	public void tearDown()
	{
		for (Pc pc : pcs)
		{
			pc.dispose();
		}
		if (scheduler != null)
		{
			scheduler.shutdownNow();
		}
		if (!mine.isEmpty())
		{
			System.out.println("[beta] test accounts: " + mine);
		}
		if (http != null && "1".equals(System.getenv("SYNC_V2_BETA_CLEANUP")))
		{
			for (String a : mine.keySet())
			{
				try
				{
					System.out.println("[beta] cleanup " + a + ": " + bulkDelete(a));
				}
				catch (Exception e)
				{
					System.out.println("[beta] cleanup " + a + " failed: " + e);
				}
			}
		}
		System.out.println("[beta] ---- summary");
		for (String r : report)
		{
			System.out.println("[beta] " + r);
		}
	}

	private String newAccount()
	{
		StringBuilder b = new StringBuilder().append(1 + random.nextInt(8));
		while (b.length() < 19)
		{
			b.append(random.nextInt(10));
		}
		String rsn = "zz-synctest-" + Long.toHexString(random.nextLong() & 0xffffffffL);
		mine.put(b.toString(), rsn);
		return b.toString();
	}

	private SyncTransport transport()
	{
		return new HttpSyncTransport(http, () -> URL, () ->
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
		});
	}

	// ================================================================== the run

	@Test
	public void betaEndToEnd() throws Exception
	{
		SyncWire.Hello hello = transport().hello(null);
		assertEquals(SyncWire.PROTOCOL, hello.getProtocol());
		SyncWire.Hello authed = transport().hello(0L);
		startCursor = authed.getCursor();
		report.add("site cursor at start " + startCursor + "; test accounts " + mine);

		// ---------------------------------------------------------------- 1. write path
		long t0 = System.nanoTime();
		Pc a = pc("PC1", mine.keySet());
		Pc b = pc("PC2", mine.keySet());
		// PCs that already followed the user: they start at the site's current cursor (the history is scenario 2's)
		a.cursor = startCursor;
		b.cursor = startCursor;
		a.seedEmpty(rsn(t1), t1);
		a.seedEmpty(rsn(t2), t2);
		b.seedEmpty(rsn(t1), t1);
		b.seedEmpty(rsn(t2), t2);
		a.start();
		b.start();
		a.awaitUpgraded(rsn(t1));
		a.awaitUpgraded(rsn(t2));
		b.awaitUpgraded(rsn(t1));
		b.awaitUpgraded(rsn(t2));

		a.login(t1, rsn(t1));
		settle();
		assertTrue("PC1 writes T1", a.engine.isWriter(t1));
		a.flip(t1, 4151, 3, 1_500_000, 1_560_000);
		a.flip(t1, 561, 1000, 120, 131);
		a.offer(t1, 12934, true, 100, 140);
		a.offer(t1, 12934, false, 40, 152); // a partial sale of the 100
		a.offer(t1, 2434, true, 20, 8_400);
		a.offer(t1, 2434, false, 20, 8_700);
		String undone = a.lastTrade;
		a.offer(t1, 1513, true, 500, 300);
		a.offer(t1, 1513, false, 500, 320);
		String deleted = a.lastTrade;
		a.tick();
		// a delete that stays (void), and a delete undone
		a.rt.engine().apply(t1, decision(t1, DecisionOp.DELETE_TRADE).tradeId(deleted).build(), 1513).join();
		DecisionRecord del = decision(t1, DecisionOp.DELETE_TRADE).tradeId(undone).build();
		a.rt.engine().apply(t1, del, 2434).join();
		a.tick();
		a.rt.engine().apply(t1, del.toBuilder().revertedAt(now()).modifiedAt(now()).build(), 2434).join();
		settle();
		check("1a: PC1 traded T1, PC2 pulled");
		State s1 = siteState();
		assertFalse("a void reached the site", s1.voided.isEmpty());
		report.add(String.format("1a PASS (%d ms): T1 %d live transactions, %d voids, %d trades with fills",
			ms(t0), s1.live.size(), s1.voided.size(), s1.fills.size()));

		long t1b = System.nanoTime();
		a.logout(t1);
		settle();
		b.login(t1, rsn(t1));
		settle();
		assertTrue("PC2 writes T1 after the handover", b.engine.isWriter(t1));
		assertFalse(a.engine.isWriter(t1));
		b.offer(t1, 12934, false, 60, 155); // the rest of PC1's buy
		b.flip(t1, 4151, 2, 1_510_000, 1_570_000);
		settle();
		check("1b: handover, PC2 traded T1");
		report.add(String.format("1b PASS (%d ms): handover by logout, PC2 wrote T1", ms(t1b)));

		long t1c = System.nanoTime();
		b.logout(t1);
		settle();
		a.login(t1, rsn(t1));
		b.login(t2, rsn(t2));
		settle();
		assertTrue(a.engine.isWriter(t1) && !a.engine.isWriter(t2));
		assertTrue(b.engine.isWriter(t2) && !b.engine.isWriter(t1));
		for (int round = 0; round < 4; round++)
		{
			a.flip(t1, 561, 500, 121 + round, 129 + round);
			b.flip(t2, 4151, 1, 1_500_000 + round * 1000, 1_555_000 + round * 1000);
			a.tick();
			b.tick();
		}
		b.offer(t2, 12934, true, 300, 141);
		b.offer(t2, 12934, false, 120, 150);
		settle();
		check("1c: PC1 on T1, PC2 on T2 at once");
		report.add(String.format("1c PASS (%d ms): two accounts at once", ms(t1c)));
		report.add(String.format("1 PASS total %d ms; requests PC1 %d, PC2 %d; lease refusals %d (expected kind)", ms(t0),
			a.engine.counters()[0], b.engine.counters()[0], leaseRefusals.size()));

		// ---------------------------------------------------------------- 2. read-only fresh PC
		Pc c = pc("PC3", Collections.emptySet());
		c.start();
		System.gc();
		long base = heapUsed();
		resetPeaks();
		long requests0 = limiter.count.get();
		Map<String, long[]> net0 = new TreeMap<>();
		limiter.byPath.forEach((k, v) -> net0.put(k, v.clone()));
		HoldProbe hold = new HoldProbe(c);
		long t2s = System.nanoTime();
		settle(c);
		long pull = ms(t2s);
		hold.close();
		long peak = heapPeak();
		long[] cc = c.engine.counters();
		report.add(String.format("2 fresh PC pull: %d ms, %d engine requests (%d HTTP incl. token), %d records pulled, "
				+ "heap peak %d MB (%d MB over the baseline, whole JVM), ledger thread waits: %s", pull, cc[0],
			limiter.count.get() - requests0, cc[2], peak >> 20, (peak - base) >> 20, hold));
		StringBuilder net = new StringBuilder();
		new TreeMap<>(limiter.byPath).forEach((k, v) ->
		{
			long[] b0 = net0.getOrDefault(k, new long[3]);
			if (v[0] > b0[0])
			{
				net.append(String.format(" %s: %d calls, %d ms to headers;", k, v[0] - b0[0], (v[1] - b0[1]) / 1_000_000));
			}
		});
		report.add("2 network during the pull:" + net + String.format(" PC3 pulls: %d, %d ms in the call (request, download, decode), "
			+ "%d ms between calls (applying pages)", c.net.pulls[0], c.net.pulls[1] / 1_000_000, c.net.pulls[2] / 1_000_000));
		settle();
		check("2: PC3 has the test accounts");
		Set<String> tests = new TreeSet<>(mine.keySet());
		String va = a.view(tests), vc = c.view(tests);
		assertEquals("PC3's test-account view = PC1's", va, vc);
		report.add("2 PASS: PC3 equals PC1/PC2 and the site on the test accounts; no lease, no push");
		realAccounts(c);

		// ---------------------------------------------------------------- 3. crash takeover
		if (!"takeover".equals(System.getenv("SYNC_V2_BETA_SKIP")))
		{
			// PC1 and PC2 were idle during the pull (their leases may have expired): both renew first
			awaitSite();
			settle(a, b);
			assertFalse("PC1 online", a.engine.isLocal());
			assertFalse("PC2 online", b.engine.isLocal());
			long t3 = System.nanoTime();
			assertTrue("PC2 holds T2", b.engine.isWriter(t2));
			b.flip(t2, 1513, 200, 301, 322);
			b.offer(t2, 2434, true, 10, 8_390);
			String unpushed = b.lastTrade;
			b.crash();
			a.logout(t1);
			a.login(t2, rsn(t2));
			a.tick();
			assertFalse("the lease isn't expired yet", a.engine.isWriter(t2));
			a.offer(t2, 2434, false, 10, 8_650);
			long until = System.currentTimeMillis() + SyncV2Engine.LOCAL_AFTER_MS + 10_000;
			while (System.currentTimeMillis() < until)
			{
				Thread.sleep(10_000);
				a.tick();
			}
			settle();
			assertTrue("PC1 took over T2", a.engine.isWriter(t2));
			check("3a: PC1 took over after the lease expired");
			long took = ms(t3);
			b.restart();
			settle();
			check("3b: the crashed PC is back");
			assertTrue("PC2's unpushed offer reached the site", siteState().fills.containsKey(unpushed));
			assertFalse(a.engine.isWriter(t2) && b.engine.isWriter(t2));
			report.add(String.format("3 PASS: takeover %d ms, PC2 back after %d ms; its unpushed offers on the site", took, ms(t3)));
		}

		for (Pc p : pcs)
		{
			if (!p.down)
			{
				p.stop();
			}
		}
		assertTrue("guard: " + violations, violations.isEmpty());
		assertTrue("soft failures: " + soft, soft.isEmpty());
	}

	/** Until an authenticated hello answers (the site can hold a user's calls for minutes, see realAccounts). */
	private void awaitSite() throws Exception
	{
		long end = System.currentTimeMillis() + 15 * 60_000;
		while (true)
		{
			try
			{
				transport().hello(0L);
				return;
			}
			catch (SyncException | IOException e)
			{
				report.add("site not answering: " + e.getMessage());
				if (System.currentTimeMillis() > end)
				{
					throw e;
				}
				Thread.sleep(30_000);
			}
		}
	}

	/** Information only: PC3's totals of the real accounts beside the site summary's. */
	private void realAccounts(Pc c) throws Exception
	{
		Set<String> real = c.rt.read(() -> new TreeSet<>(c.rt.ledgerStore().accounts())).join();
		real.removeAll(mine.keySet());
		Map<String, String> names = new TreeMap<>();
		Request list = new Request.Builder().url(URL + "/api/sync/v2/accounts?game=osrs").header("Authorization", "Bearer " + auth.getJwt()).build();
		try (Response response = http.newCall(list).execute())
		{
			for (com.google.gson.JsonElement e : new JsonParser().parse(response.body().string()).getAsJsonArray())
			{
				names.put(e.getAsJsonObject().get("accountId").getAsString(), e.getAsJsonObject().get("rsn").getAsString());
			}
		}
		for (String acct : real)
		{
			PeriodTotals.Row r = c.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(acct)).join().getTotal();
			// opt-in: the site's summary of a large site-only account ran past the edge timeout and held the user's other
			// sync calls for minutes (beta, 2026-12-19)
			JsonObject sum = "1".equals(System.getenv("SYNC_V2_BETA_REAL_SUMMARY")) ? summary(acct) : null;
			Map<String, Long> kinds = new TreeMap<>();
			c.rt.read(() ->
			{
				c.rt.ledgerStore().loadAll(acct, (StoredRecord x) -> kinds.merge(x.getRecord().getClass().getSimpleName(), 1L, Long::sum));
				return null;
			}).join();
			String label = names.getOrDefault(acct, "(unlisted)");
			report.add(String.format("2 %s %s: PC3 profit %d tax %d count %d unknown %d | site %s | records %s",
				label.startsWith("zz-synctest-") ? "earlier test run's account" : "real account", label, r.getProfit(), r.getTax(), r.getCount(), r.getUnknownCount(),
				sum == null ? "not asked" : sum.toString(), kinds));
		}
	}

	// ================================================================== the check

	private static final class State
	{
		final Map<String, TransactionRecord> live = new TreeMap<>();
		final Map<String, String> liveJson = new TreeMap<>();
		final Set<String> voided = new TreeSet<>();
		final Map<String, Long> fills = new TreeMap<>();
		final List<String> duplicates = new ArrayList<>();
		final Map<String, Long> profit = new TreeMap<>();
	}

	private void check(String when) throws Exception
	{
		synchronized (refusals)
		{
			assertTrue(when + ": refusals " + refusals.subList(0, Math.min(20, refusals.size())) + " (" + refusals.size() + ")",
				refusals.isEmpty());
		}
		assertTrue(when + ": guard " + violations, violations.isEmpty());
		Set<String> accts = new TreeSet<>(mine.keySet());
		State s = siteState();
		for (String acct : accts)
		{
			JsonObject sum = summary(acct);
			long mineProfit = s.profit.getOrDefault(acct, 0L);
			if (sum == null)
			{
				soft.add(when + ": summary of " + acct + " unavailable");
			}
			else
			{
				assertEquals(when + ": site summary of " + acct + " = sum of its transactions", mineProfit,
					Long.parseLong(sum.get("profit").getAsString()));
			}
		}
		String first = null;
		Pc firstPc = null;
		for (Pc p : pcs)
		{
			if (p.down)
			{
				continue;
			}
			State l = p.localState(accts);
			assertTrue(when + ": " + p + " duplicate fills " + l.duplicates, l.duplicates.isEmpty());
			assertEquals(when + ": " + p + " fills\n" + diff(s.fills, l.fills), s.fills, l.fills);
			if (!s.liveJson.equals(l.liveJson))
			{
				fail(when + ": " + p + " transactions differ from the site's" + NL + diff(s.liveJson, l.liveJson) + NL
					+ "lease refusals " + leaseRefusals.size());
			}
			assertEquals(when + ": " + p + " voids", s.voided, l.voided);
			String v = p.view(accts);
			if (first == null)
			{
				first = v;
				firstPc = p;
			}
			else if (!first.equals(v))
			{
				fail(when + ": " + p + " shows other numbers than " + firstPc + NL + first + NL + v);
			}
			for (String acct : accts)
			{
				long profit = p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(acct)).join().getTotal().getProfit();
				assertEquals(when + ": " + p + " " + acct + " all-time profit = the site's", (long) s.profit.getOrDefault(acct, 0L), profit);
			}
			assertEquals(when + ": " + p + " rejected and waiting", 0, p.ledger.rejectedWaiting());
		}
	}

	private static <V> String diff(Map<String, V> site, Map<String, V> pc)
	{
		StringBuilder b = new StringBuilder();
		int n = 0;
		for (String id : new TreeSet<>(union(site.keySet(), pc.keySet())))
		{
			V x = site.get(id), y = pc.get(id);
			if (!Objects.equals(x, y) && n++ < 10)
			{
				b.append("  site ").append(x).append("\n  pc   ").append(y).append('\n');
			}
		}
		return b.append("  (").append(n).append(" differ; site ").append(site.size()).append(", pc ").append(pc.size()).append(')')
			.toString();
	}

	private static Set<String> union(Set<String> a, Set<String> b)
	{
		Set<String> out = new HashSet<>(a);
		out.addAll(b);
		return out;
	}

	private static String encode(TransactionRecord x)
	{
		JsonObject j = HttpSyncTransport.encode(new SyncLedger.Outgoing(x.getAccount(), x, 0));
		j.remove("@a");
		j.remove("@i");
		return j.toString();
	}

	/** What the site holds for the test accounts: pulled from the run's start cursor by a fresh client. */
	private State siteState() throws IOException
	{
		SyncTransport t = transport();
		State s = new State();
		Map<String, TransactionRecord> txns = new TreeMap<>();
		Map<String, FillRecord> fills = new TreeMap<>();
		Set<String> voids = new TreeSet<>();
		long cursor = startCursor;
		try
		{
			while (true)
			{
				SyncWire.PullPage page = t.pull("osrs", cursor, 10_000);
				for (SyncWire.Remote r : page.getRecords())
				{
					LedgerRecord rec = r.getRecord();
					if (rec instanceof TransactionRecord && mine.containsKey(((TransactionRecord) rec).getAccount()))
					{
						txns.put(((TransactionRecord) rec).getId(), (TransactionRecord) rec);
					}
					else if (rec instanceof VoidRecord)
					{
						voids.add(((VoidRecord) rec).getTransactionId());
					}
					else if (rec instanceof FillRecord && mine.containsKey(((FillRecord) rec).getAccount()))
					{
						fills.put(((FillRecord) rec).ref(), (FillRecord) rec);
					}
				}
				cursor = page.getCursor();
				if (!page.isHasMore())
				{
					break;
				}
			}
		}
		catch (SyncException e)
		{
			throw new IOException(e);
		}
		fills.values().forEach(f -> s.fills.merge(f.getTradeId(), f.getQty(), Long::sum));
		for (String v : voids)
		{
			if (txns.containsKey(v))
			{
				s.voided.add(v);
			}
		}
		txns.forEach((id, x) ->
		{
			if (!s.voided.contains(id))
			{
				s.live.put(id, x);
				s.liveJson.put(id, encode(x));
				s.profit.merge(x.getAccount(), x.getProfit() == null ? 0 : x.getProfit(), Long::sum);
			}
		});
		return s;
	}

	/** {@code GET summary} of one account, or null when the site can't answer (5xx twice). */
	private JsonObject summary(String account) throws Exception
	{
		// a real account once only: a summary the site can't answer in time held the user's other calls for minutes
		for (int attempt = 0; attempt < (mine.containsKey(account) ? 2 : 1); attempt++)
		{
			Request request = new Request.Builder().url(URL + "/api/sync/v2/summary?game=osrs&accountId=" + account)
				.header("Authorization", "Bearer " + auth.getJwt()).build();
			try (Response response = http.newCall(request).execute())
			{
				String body = response.body() == null ? "" : response.body().string();
				if (response.isSuccessful())
				{
					return new JsonParser().parse(body).getAsJsonObject();
				}
				if (response.code() < 500)
				{
					throw new IOException("summary failed: " + response.code() + " " + body);
				}
				report.add("summary of " + (mine.containsKey(account) ? account : "a real account") + ": HTTP " + response.code());
			}
		}
		return null;
	}

	/** Site bulk delete (tombstones) of one test account's trades. Never called for another account. */
	private String bulkDelete(String account) throws Exception
	{
		if (account == null || !mine.containsKey(account))
		{
			throw new IllegalStateException("not a test account");
		}
		JsonObject body = new JsonObject();
		body.addProperty("game", "osrs");
		body.addProperty("accountId", account);
		body.addProperty("from", 0);
		body.addProperty("action", "delete");
		Request request = new Request.Builder().url(URL + "/api/sync/v1/bulk").header("Authorization", "Bearer " + auth.getJwt())
			.post(RequestBody.create(MediaType.parse("application/json"), body.toString())).build();
		try (Response response = http.newCall(request).execute())
		{
			return response.code() + " " + (response.body() == null ? "" : response.body().string());
		}
	}

	// ================================================================== settling

	private void settle() throws Exception
	{
		settle(pcs.stream().filter(p -> !p.down).toArray(Pc[]::new));
	}

	/** Every given PC syncs until a whole pass moves nothing. */
	private void settle(Pc... only) throws Exception
	{
		int quiet = 0;
		for (int pass = 0; pass < 200; pass++)
		{
			long moved = 0;
			for (Pc p : only)
			{
				long[] before = p.engine.counters();
				p.tick();
				long[] after = p.engine.counters();
				moved += after[1] - before[1] + after[2] - before[2];
			}
			if (moved == 0 && ++quiet >= 2)
			{
				return;
			}
			if (moved != 0)
			{
				quiet = 0;
			}
		}
		fail("sync didn't settle in 200 passes");
	}

	// ================================================================== PCs

	private static final class HoldProbe implements AutoCloseable
	{
		private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
		private final List<Long> waits = Collections.synchronizedList(new ArrayList<>());

		HoldProbe(Pc p)
		{
			timer.scheduleWithFixedDelay(() ->
			{
				long s = System.nanoTime();
				p.rt.read(() -> null).join();
				waits.add((System.nanoTime() - s) / 1_000_000);
			}, 0, 20, TimeUnit.MILLISECONDS);
		}

		@Override
		public void close() throws InterruptedException
		{
			timer.shutdown();
			timer.awaitTermination(1, TimeUnit.MINUTES);
		}

		@Override
		public String toString()
		{
			List<Long> w = new ArrayList<>(waits);
			if (w.isEmpty())
			{
				return "no samples";
			}
			Collections.sort(w);
			long over = w.stream().filter(x -> x > 150).count();
			return String.format("worst %d ms, p99 %d ms, %d of %d over 150 ms", w.get(w.size() - 1),
				w.get(Math.min(w.size() - 1, (int) (w.size() * 0.99))), over, w.size());
		}
	}

	private Pc pc(String name, Set<String> allowed) throws IOException
	{
		Pc p = new Pc(name, allowed);
		pcs.add(p);
		return p;
	}

	final class Pc
	{
		final String name;
		final Path root;
		final String device;
		final Guard net;
		V2Runtime rt;
		LedgerSync ledger;
		SyncV2Engine engine;
		long cursor;
		Map<String, Long> held = new TreeMap<>();
		boolean down = true;
		String lastTrade;
		private int slot;

		Pc(String name, Set<String> allowed) throws IOException
		{
			this.name = name;
			this.root = Files.createTempDirectory("beta-sync-" + name + "-");
			this.device = DeviceIdentity.of(UUID.randomUUID().toString(), "machine-" + name + "-" + UUID.randomUUID().toString().substring(0, 8));
			this.net = new Guard(transport(), this, allowed);
		}

		@Override
		public String toString()
		{
			return name;
		}

		/** The 1.x file of an account that never traded on this PC. */
		void seedEmpty(String displayName, String hash) throws IOException
		{
			JsonObject file = new JsonObject();
			file.add("trades", new JsonArray());
			file.add("lastOffers", new JsonObject());
			file.add("recipeFlipGroups", new JsonArray());
			file.addProperty("accountId", hash);
			file.addProperty("lastModifiedAt", System.currentTimeMillis() - 86_400_000L);
			Files.write(root.resolve(displayName + ".json"), file.toString().getBytes(StandardCharsets.UTF_8));
		}

		void start() throws IOException
		{
			V2Runtime.Host host = new V2Runtime.Host()
			{
				final SelfCheckMetrics metrics = new SelfCheckMetrics();

				@Override
				public Gson gson()
				{
					return GSON;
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
				public void v1Fields(String displayName, AccountData target)
				{
				}

				@Override
				public void pauseOffers()
				{
				}

				@Override
				public void resumeOffers()
				{
				}

				@Override
				public SelfCheckMetrics metrics()
				{
					return metrics;
				}
			};
			rt = new V2Runtime(host, scheduler, StoreOptions.builder().fsync(false).clock(BetaSyncCheckTest::now).build());
			rt.enableSyncFollow();
			rt.start().join();
			ledger = new LedgerSync(rt);
			engine = new SyncV2Engine(net, ledger, new SyncV2Host()
			{
				@Override
				public String game()
				{
					return "osrs";
				}

				@Override
				public Set<String> accounts()
				{
					return rt.read(rt::playedAccounts).join();
				}

				@Override
				public String deviceId()
				{
					return device;
				}

				@Override
				public boolean enabled()
				{
					return true;
				}

				@Override
				public boolean standby()
				{
					return !rt.isWriter();
				}

				@Override
				public long loadCursor(String game)
				{
					return cursor;
				}

				@Override
				public void saveCursor(String game, long c)
				{
					cursor = c;
				}

				@Override
				public Map<String, Long> loadHeld(String game)
				{
					return held;
				}

				@Override
				public void saveHeld(String game, Map<String, Long> h)
				{
					held = new TreeMap<>(h);
				}
			}, BetaSyncCheckTest::now);
			down = false;
		}

		void tick()
		{
			rt.syncNow().join();
			engine.requestSync();
			engine.clearBackoff();
			engine.tick();
			rt.read(() -> null).join();
		}

		void login(String hash, String displayName)
		{
			rt.onLogin(hash, displayName, now());
			rt.read(() -> null).join();
			engine.requestSync();
		}

		void logout(String hash)
		{
			rt.onLogout(hash);
			rt.read(() -> null).join();
			engine.requestSync();
		}

		/** Stop: the last push and the leases released (SyncV2Wiring.close), then the runtime. */
		void stop()
		{
			engine.logout();
			rt.close();
			down = true;
		}

		void crash()
		{
			rt.crashForTest();
			down = true;
		}

		void restart() throws IOException
		{
			start();
		}

		void dispose()
		{
			if (!down)
			{
				try
				{
					engine.logout();
				}
				catch (RuntimeException e)
				{
					// next
				}
				try
				{
					rt.close();
				}
				catch (RuntimeException e)
				{
					// next
				}
				down = true;
			}
		}

		/** A complete GE offer in two fills, observed live; returns {qty, spent}. */
		long[] offer(String hash, int item, boolean buy, long qty, long price) throws InterruptedException
		{
			long at = now();
			lastTrade = UUID.randomUUID().toString();
			long part = Math.max(1, qty / 2);
			TradeRecord t = TradeRecord.builder().id(lastTrade).account(hash).itemId(item).buy(buy).slot(slot).offerPrice(price)
				.totalQty(qty).filledQty(part).spent(part * price).state(part == qty ? TradeState.COMPLETE : TradeState.ACTIVE)
				.createdAt(at - 1000).updatedAt(at).source("plugin").build();
			rt.observe(hash, t, at, at, Quality.LIVE);
			if (part < qty)
			{
				long at2 = now();
				rt.observe(hash, t.toBuilder().filledQty(qty).spent(qty * price).state(TradeState.COMPLETE).updatedAt(at2).build(),
					at2, at2, Quality.LIVE);
			}
			slot = (slot + 1) % 8;
			rt.read(() -> null).join();
			return new long[]{qty, qty * price};
		}

		void flip(String hash, int item, long qty, long buyPrice, long sellPrice) throws InterruptedException
		{
			offer(hash, item, true, qty, buyPrice);
			offer(hash, item, false, qty, sellPrice);
		}

		void awaitUpgraded(String displayName) throws InterruptedException
		{
			String file = displayName + ".json";
			long end = System.currentTimeMillis() + 120_000;
			while (true)
			{
				MigrationStatus s = rt.statuses().get(file);
				if (s != null && s.getState() == MigrationStatus.State.FAILED)
				{
					throw new AssertionError("upgrade failed: " + s.getError());
				}
				if (s != null && s.isUpgraded())
				{
					break;
				}
				if (System.currentTimeMillis() > end)
				{
					throw new AssertionError("timed out upgrading " + file);
				}
				Thread.sleep(20);
			}
			rt.read(() -> null).join();
		}

		State localState(Set<String> accounts)
		{
			return rt.read(() ->
			{
				State s = new State();
				Map<String, TransactionRecord> txns = new TreeMap<>();
				Set<String> fillRefs = new HashSet<>();
				for (String a : accounts)
				{
					if (!rt.ledgerStore().accounts().contains(a))
					{
						continue;
					}
					rt.ledgerStore().loadAll(a, (StoredRecord r) ->
					{
						LedgerRecord rec = r.getRecord();
						if (rec instanceof TransactionRecord)
						{
							txns.put(((TransactionRecord) rec).getId(), (TransactionRecord) rec);
						}
						else if (rec instanceof VoidRecord)
						{
							s.voided.add(((VoidRecord) rec).getTransactionId());
						}
						else if (rec instanceof FillRecord)
						{
							FillRecord f = (FillRecord) rec;
							if (!fillRefs.add(f.ref()))
							{
								s.duplicates.add(f.ref());
							}
							else
							{
								s.fills.merge(f.getTradeId(), f.getQty(), Long::sum);
							}
						}
					});
				}
				s.voided.retainAll(txns.keySet());
				txns.forEach((id, x) ->
				{
					if (!s.voided.contains(id))
					{
						s.live.put(id, x);
						s.liveJson.put(id, encode(x));
					}
				});
				return s;
			}).join();
		}

		/** Positions, holdings, unresolved and totals per account. */
		String view(Set<String> accts)
		{
			LedgerSnapshot s = rt.snapshot();
			StringBuilder b = new StringBuilder();
			for (String a : accts)
			{
				b.append("== ").append(a).append('\n');
				Map<Integer, LedgerPosition> pos = new TreeMap<>(s.getPositions().getOrDefault(a, Collections.emptyMap()));
				for (LedgerPosition p : pos.values())
				{
					b.append(" pos ").append(p.getItemId()).append(' ').append(p.getHeldQty()).append(' ').append(p.getCostTotal())
						.append(' ').append(p.getUnknownCostQty()).append(' ').append(new TreeMap<>(p.getByPool())).append('\n');
				}
				s.getHoldings().getOrDefault(a, Collections.emptyMap()).entrySet().stream()
					.sorted(Comparator.comparing(e -> e.getKey().name()))
					.forEach(e -> b.append(" hold ").append(e.getKey()).append(' ').append(Arrays.toString(e.getValue())).append('\n'));
				long[] u = s.getUnresolved().get(a);
				b.append(" unresolved ").append(u == null ? "-" : Arrays.toString(u)).append('\n');
				b.append(" total ").append(rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(a)).join()).append('\n');
			}
			return b.toString();
		}
	}

	private String rsn(String account)
	{
		return mine.get(account);
	}

	private static final AtomicLong LAST = new AtomicLong();

	/** The wall clock, strictly increasing (two fills of an offer never share a millisecond). */
	static long now()
	{
		return LAST.updateAndGet(x -> Math.max(x + 1, System.currentTimeMillis()));
	}

	private static long ms(long nanoStart)
	{
		return (System.nanoTime() - nanoStart) / 1_000_000;
	}

	private DecisionRecord.DecisionRecordBuilder decision(String account, DecisionOp op)
	{
		long at = now();
		return DecisionRecord.builder().id(UUID.randomUUID().toString()).account(account).type(DecisionType.EDIT).op(op)
			.madeAt(at).modifiedAt(at).origin(Origin.USER);
	}

	// ================================================================== memory

	private static List<MemoryPoolMXBean> heapPools()
	{
		List<MemoryPoolMXBean> out = new ArrayList<>();
		for (MemoryPoolMXBean b : ManagementFactory.getMemoryPoolMXBeans())
		{
			if (b.getType() == MemoryType.HEAP)
			{
				out.add(b);
			}
		}
		return out;
	}

	private static long heapUsed()
	{
		return heapPools().stream().mapToLong(b -> b.getUsage().getUsed()).sum();
	}

	private static void resetPeaks()
	{
		heapPools().forEach(MemoryPoolMXBean::resetPeakUsage);
	}

	private static long heapPeak()
	{
		return heapPools().stream().mapToLong(b -> b.getPeakUsage().getUsed()).sum();
	}

	// ================================================================== network

	/** Every HTTP call: the community User-Agent, under the site's rate limit (a token bucket), 429s waited out. */
	static final class Limiter implements Interceptor
	{
		private final double capacity;
		private final double perSecond;
		private double tokens;
		private long last = System.nanoTime();
		final AtomicLong count = new AtomicLong();
		final AtomicLong tooMany = new AtomicLong();
		/** Wall time of the calls (sent to body read by OkHttp's caller excluded) and bytes, per endpoint. */
		final Map<String, long[]> byPath = new java.util.concurrent.ConcurrentHashMap<>();

		Limiter(double capacity, double perSecond)
		{
			this.capacity = capacity;
			this.perSecond = perSecond;
			this.tokens = capacity;
		}

		private void take() throws IOException
		{
			while (true)
			{
				long wait;
				synchronized (this)
				{
					long n = System.nanoTime();
					tokens = Math.min(capacity, tokens + (n - last) / 1e9 * perSecond);
					last = n;
					if (tokens >= 1)
					{
						tokens -= 1;
						return;
					}
					wait = (long) Math.ceil((1 - tokens) / perSecond * 1000);
				}
				try
				{
					Thread.sleep(Math.max(1, wait));
				}
				catch (InterruptedException e)
				{
					Thread.currentThread().interrupt();
					throw new IOException("interrupted");
				}
			}
		}

		@Override
		public Response intercept(Chain chain) throws IOException
		{
			Request request = chain.request().newBuilder().header("User-Agent", UA).build();
			for (int attempt = 0; ; attempt++)
			{
				take();
				count.incrementAndGet();
				long t0 = System.nanoTime();
				Response response = chain.proceed(request);
				String path = request.url().encodedPath();
				long[] acc = byPath.computeIfAbsent(path.substring(path.lastIndexOf('/') + 1), k -> new long[3]);
				synchronized (acc)
				{
					acc[0]++;
					acc[1] += System.nanoTime() - t0;
					acc[2] += response.body() == null ? 0 : Math.max(0, response.body().contentLength());
				}
				if (response.code() != 429 || attempt >= 5)
				{
					return response;
				}
				tooMany.incrementAndGet();
				String ra = response.header("Retry-After");
				response.close();
				long wait = 5_000;
				try
				{
					wait = ra == null ? wait : Long.parseLong(ra.trim()) * 1000;
				}
				catch (NumberFormatException ignored)
				{
					// default
				}
				try
				{
					Thread.sleep(wait);
				}
				catch (InterruptedException e)
				{
					Thread.currentThread().interrupt();
					throw new IOException("interrupted");
				}
			}
		}
	}

	/**
	 * A PC's network. Every lease and push naming an account outside {@code allowed} is stopped here, before anything is
	 * sent, and recorded as a violation (the test fails). A stopped lease answers "held by another device", so the PC
	 * keeps syncing (pulling) and the rest of the run can be measured. Records every refusal other than a lease one.
	 */
	final class Guard implements SyncTransport
	{
		private final SyncTransport inner;
		private final Pc pc;
		private final Set<String> allowed;

		Guard(SyncTransport inner, Pc pc, Set<String> allowed)
		{
			this.inner = inner;
			this.pc = pc;
			this.allowed = allowed;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release) throws IOException, SyncException
		{
			if (accountId == null || !allowed.contains(accountId))
			{
				violations.add(pc + " lease " + (release ? "release" : "acquire") + " of a non-test account");
				return SyncWire.Lease.builder().accountId(accountId).held(false).heldByOther(true).build();
			}
			return inner.lease(game, accountId, deviceId, release);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			for (SyncLedger.Outgoing o : records)
			{
				String acct = o.getAccount();
				if (acct == null && o.getRecord() instanceof AccountRecord)
				{
					acct = ((AccountRecord) o.getRecord()).getId();
				}
				if (acct == null || !allowed.contains(acct))
				{
					violations.add(pc + " push of " + o.getRecord().getClass().getSimpleName() + " for a non-test account ("
						+ records.size() + " records in the push)");
					throw new IOException("blocked by the test guard");
				}
			}
			SyncWire.PushResponse r = inner.push(game, deviceId, since, records);
			for (int i = 0; i < r.getResults().size(); i++)
			{
				SyncResult x = r.getResults().get(i);
				if (!x.isAccepted())
				{
					(LEASE_CODES.contains(x.code()) ? leaseRefusals : refusals).add(pc + " " + x.code() + " "
						+ HttpSyncTransport.encode(records.get(i)));
				}
			}
			return r;
		}

		/** Pull calls: count, ns inside (request, download, decode), ns between the end of one and the next (applying). */
		final long[] pulls = new long[3];
		private long lastPullEnd;

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			long t0 = System.nanoTime();
			if (lastPullEnd != 0)
			{
				pulls[2] += t0 - lastPullEnd;
			}
			try
			{
				return inner.pull(game, since, limit);
			}
			finally
			{
				lastPullEnd = System.nanoTime();
				pulls[0]++;
				pulls[1] += lastPullEnd - t0;
			}
		}
	}
}
