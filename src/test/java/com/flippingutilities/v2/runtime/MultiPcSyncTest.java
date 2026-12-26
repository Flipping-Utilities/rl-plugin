package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.fixtures.V1FuzzGenerator;
import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.export.CsvExporter;
import com.flippingutilities.v2.sync.DeviceIdentity;
import com.flippingutilities.v2.sync.FakeSyncServer;
import com.flippingutilities.v2.sync.HttpSyncTransport;
import com.flippingutilities.v2.sync.SyncException;
import com.flippingutilities.v2.sync.SyncLedger;
import com.flippingutilities.v2.sync.SyncResult;
import com.flippingutilities.v2.sync.SyncTransport;
import com.flippingutilities.v2.sync.SyncV2Engine;
import com.flippingutilities.v2.sync.SyncV2Host;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.sync.SyncWire;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.unresolved.Guesses;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import com.google.gson.Gson;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Sync v2 end to end: several PCs, each the real plugin runtime ({@link V2Runtime}, {@link com.flippingutilities.v2.ledger.LedgerEngine},
 * journals) in its own profile folder with {@link LedgerSync} and {@link SyncV2Engine} over it, GE offers simulated, no
 * game client. Every scenario ends with every PC and the site holding the same ledger: the same live transactions and
 * voids, the same fills, the same positions and totals, the site summary's profit equal to the PCs', no
 * {@code OVER_ALLOCATED} (or other refusal than a lease one) and nothing left waiting.
 *
 * <p>The site is {@link FakeSyncServer} by default (CI). With {@code SYNC_V2_TEST_URL} set, every scenario also runs
 * against the real site handler and a disposable Postgres: prices.osrs.cloud {@code scripts/sync-v2-test-server.ts}
 * (test auth {@code Bearer user:<id>}, test clock at {@code POST /__test/advance}). Scenarios over the real 1.x files
 * (scratch/v2-poc/data) are skipped without them; the brand-new-PC scenario pulls Novitas against the real site and
 * TakinaInoue against the fake one.</p>
 */
@Category(SlowTests.class)
@RunWith(Parameterized.class)
public class MultiPcSyncTest
{
	static final Gson GSON = RuneLiteAPI.GSON;
	private static final String NL = "\n";
	private static final String REAL_URL = System.getenv("SYNC_V2_TEST_URL");
	/** After this long a lease nobody renewed has run out. */
	private static final long LEASE_OVER_MS = FakeSyncServer.TTL_MS + 5_000;
	private static final Set<String> LEASE_CODES = new HashSet<>(Arrays.asList(SyncResult.LEASE_NOT_HELD, SyncResult.PULL_REQUIRED));

	@Parameterized.Parameters(name = "{0}")
	public static Collection<Object[]> sites()
	{
		return Arrays.asList(new Object[]{"fake"}, new Object[]{"real"});
	}

	private final String kind;
	private Site site;
	private String user;
	private ScheduledExecutorService scheduler;
	private final List<Pc> pcs = new ArrayList<>();
	private final List<String> refusals = Collections.synchronizedList(new ArrayList<>());
	/** Ids of the results any PC tried to send. */
	private final Set<String> resultsSent = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final List<String> leaseRefusals = Collections.synchronizedList(new ArrayList<>());
	private final Random random = new Random(42);
	/** The random 1.x files are always the same ones on the fake site. With another number here they are others, in every test. */
	private long histories = Long.getLong("v2.histories", 0);
	/** Account ids are global on the site: each run uses its own. */
	private String run = String.valueOf(100_000_000 + new Random().nextInt(800_000_000));

	public MultiPcSyncTest(String kind)
	{
		this.kind = kind;
	}

	@Before
	public void setUp() throws IOException
	{
		if ("real".equals(kind))
		{
			Assume.assumeTrue("SYNC_V2_TEST_URL not set", REAL_URL != null && !REAL_URL.isEmpty());
			site = new Real(REAL_URL);
		}
		else
		{
			site = new Fake();
		}
		user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
		scheduler = Executors.newScheduledThreadPool(2);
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
	}

	// ------------------------------------------------------------------ switched off and on at any moment

	/** Lines of {@code account} in every push from now on. */
	private List<String> sentOf(Pc p, String account)
	{
		List<String> out = Collections.synchronizedList(new ArrayList<>());
		p.net.beforeEachPush = records ->
		{
			for (SyncLedger.Outgoing o : records)
			{
				if (o.getAccount().equals(account) || account.equals(LedgerSync.accountOf(o.getRecord())))
				{
					out.add(o.getRecord().kind());
				}
			}
		};
		return out;
	}

	private String many(List<String> kinds)
	{
		Map<String, Integer> n = new TreeMap<>();
		synchronized (kinds)
		{
			kinds.forEach(k -> n.merge(k, 1, Integer::sum));
		}
		return n.toString();
	}

	private Pc synced(String x, boolean login) throws Exception
	{
		Pc a = pc("A");
		String name = a.seedFuzz(9000 + Long.parseLong(x.substring(x.length() - 3)), 20, x);
		a.start();
		a.awaitUpgraded(name);
		if (login)
		{
			a.login(x, name);
		}
		settle();
		a.flip(x, 4151, 2, 1_500_000, 1_550_000);
		settle();
		check("synced");
		return a;
	}

	/** Played and synced. Switched off, a trade, RuneLite closed before the next tick (5 s). */
	@Test
	public void switchedOffThenClosed() throws Exception
	{
		String x = h("8101");
		Pc a = synced(x, true);
		int there = siteState().fills.size();
		a.rt.keepHere(x, true).join();
		List<String> sent = sentOf(a, x);
		a.flip(x, 561, 100, 120, 130);
		a.rt.syncNow().join();
		a.stop();
		assertEquals("sent after it was switched off: " + many(sent), there, siteState().fills.size());
		assertEquals("[]", sent.toString());
	}

	/** The site answers 5xx, the engine waits up to 5 min; switched off then, traded, RuneLite closed when the site is back. */
	@Test
	public void switchedOffWhileTheSiteIsDownThenClosed() throws Exception
	{
		String x = h("8102");
		Pc a = synced(x, true);
		int there = siteState().fills.size();
		a.net.onPush = r ->
		{
			throw new IOException("reset");
		};
		a.offer(x, 562, true, 100, 120);
		a.rt.syncNow().join();
		for (int i = 0; i < 12; i++)
		{
			a.engine.requestSync();
			a.engine.tick();
			site.advance(20_000);
		}
		a.net.onPush = null;
		a.rt.keepHere(x, true).join();
		for (int i = 0; i < 3; i++)
		{
			a.engine.tick();
		}
		List<String> sent = sentOf(a, x);
		a.flip(x, 561, 100, 120, 130);
		a.rt.syncNow().join();
		site.advance(61_000);
		a.stop();
		assertEquals("sent after it was switched off: " + many(sent), there, siteState().fills.size());
	}

	/** A stored account goes up in pieces; switched off, closed before the next tick. */
	@Test
	public void switchedOffHalfwayUpThenClosed() throws Exception
	{
		Pc a = pc("A");
		String x = h("8103"), big = h("8104");
		a.seedEmpty("Played", x);
		String name = a.seedFuzz(9103, 6_000, big);
		a.start();
		a.awaitUpgraded("Played");
		a.awaitUpgraded(name);
		a.login(x, "Played");
		for (int i = 0; i < 3; i++)
		{
			site.advance(5_000);
			a.engine.tick();
		}
		int there = siteState(ids(x)).fills.size();
		a.rt.keepHere(big, true).join();
		List<String> sent = sentOf(a, big);
		a.stop();
		assertEquals("sent after it was switched off: " + many(sent), there, siteState(ids(x)).fills.size());
	}

	/** Sign out of osrs.cloud right after the switch. */
	@Test
	public void switchedOffThenSignedOut() throws Exception
	{
		String x = h("8105");
		Pc a = synced(x, true);
		int there = siteState().fills.size();
		a.rt.keepHere(x, true).join();
		List<String> sent = sentOf(a, x);
		a.flip(x, 561, 100, 120, 130);
		a.rt.syncNow().join();
		a.engine.logout();
		a.signedIn = false;
		assertEquals("sent after it was switched off: " + many(sent), there, siteState().fills.size());
	}

	/** Switched off in the middle of a round with many pages (a played account with a large history). */
	@Test
	public void switchedOffInTheMiddleOfARound() throws Exception
	{
		Pc a = pc("A");
		String x = h("8106");
		String name = a.seedFuzz(9106, 6_000, x);
		a.start();
		a.awaitUpgraded(name);
		a.login(x, name);
		int[] after = new int[2];
		boolean[] off = new boolean[1];
		a.net.beforeEachPush = records ->
		{
			if (off[0])
			{
				after[0]++;
				after[1] += records.size();
			}
			else if (records.size() > 100)
			{
				off[0] = true;
				a.rt.keepHere(x, true);
			}
		};
		int inRound = 0;
		for (int i = 0; i < 5; i++)
		{
			boolean was = off[0];
			a.tick();
			a.rt.read(() -> null).join();
			inRound = off[0] && !was ? after[1] : inRound;
		}
		settle();
		assertTrue(off[0]);
		System.out.println("[e2e] lines sent after the switch: in the round that ran " + inRound + ", in all " + after[1] + " in " + after[0] + " pushes");
		assertTrue("lines sent after the switch " + after[1], after[0] <= 1);
	}

	/** Two accounts stay here. Bought on one, sold on the synced one; the first is switched on again, the other stays off. */
	@Test
	public void oneOfTwoIsSwitchedOnAgain() throws Exception
	{
		twoOff(true);
	}

	/** The same with one account off. */
	@Test
	public void theOnlyOneOffIsSwitchedOnAgain() throws Exception
	{
		twoOff(false);
	}

	/** The sale whose result waits for an account that is off is deleted meanwhile: its result never goes, and nothing waits for it. */
	@Test
	public void aWaitingSaleIsDeleted() throws Exception
	{
		for (boolean back : new boolean[]{false, true})
		{
			String what = back ? "brought back" : "deleted";
			Pc a = pc("A");
			String main = h("8201"), alt = h("8202");
			a.start();
			a.login(alt, "Alt");
			awaitTrue("opened", () -> a.rt.upgraded(alt));
			a.logout(alt);
			a.rt.keepHere(alt, true).join();
			linkedSale(a, main, alt);
			assertTrue(what, a.engine.status().getLinkedWaiting() > 0);
			TradeRecord sale = a.trades(main).stream().filter(t -> t.getItemId() == 4151 && !t.isBuy()).findFirst().get();
			DecisionRecord del = decision(main, DecisionOp.DELETE_TRADE).tradeId(sale.getId()).build();
			a.rt.engine().apply(main, del, 4151).join();
			settle();
			if (back)
			{
				site.advance(1_000);
				a.rt.engine().apply(main, del.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), 4151).join();
				settle();
			}
			a.rt.keepHere(alt, false).join();
			rounds(4, LEASE_OVER_MS);
			assertEquals(what, 0, a.engine.status().getLinkedWaiting());
			assertEquals(what, a.localState(ids(main, alt)).liveJson, siteState().liveJson);
			assertEquals(what, back ? 2 : 1, siteState().live.values().stream().filter(x -> x.getType() == TxKind.FLIP).count());
			Pc b = pc("B");
			b.start();
			settle();
			// (not the voids: that of a result that never went stays here)
			assertEquals(what, siteState().liveJson, b.localState(ids(main, alt)).liveJson);
			assertEquals(what, a.view(ids(main, alt)), b.view(ids(main, alt)));
			anotherUser();
		}
	}

	private void twoOff(boolean second) throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String main = h("8201"), alt = h("8202"), other = h("8203");
		String o = a.seedFuzz(9203, 20, other);
		a.start();
		b.start();
		a.awaitUpgraded(o);
		if (second)
		{
			a.rt.keepHere(other, true).join();
		}
		a.rt.keepHere(alt, true).join();
		long here = linkedSale(a, main, alt);
		waitLong();
		assertEquals("only the other flip", 1, siteState(ids(other)).live.size());
		assertTrue(a.engine.status().getLinkedWaiting() > 0);
		a.rt.keepHere(alt, false).join();
		waitLong();
		State s = siteState(ids(other));
		System.out.println("[e2e] second off " + second + ": live " + s.live.size() + " profit " + s.profit + " here " + here + " waiting " + a.engine.status().getLinkedWaiting());
		assertEquals("the sale's result went", here, s.profit);
		assertEquals(0, a.engine.status().getLinkedWaiting());
		assertEquals("nothing refused", Collections.emptyList(), new ArrayList<>(refusals));
	}

	private void waitLong() throws Exception
	{
		for (int i = 0; i < 30; i++)
		{
			settle();
			site.advance(600_000);
		}
		settle();
	}

	/** Bought on alt, linked, sold on main; another flip on main. The profit here. */
	private long linkedSale(Pc a, String main, String alt) throws Exception
	{
		a.login(alt, "Alt");
		awaitTrue("opened", () -> a.rt.upgraded(alt));
		a.offer(alt, 4151, true, 5, 1_500_000);
		String lot = a.rt.snapshot().position(alt, 4151).getOpenLots().get(0).ref;
		a.logout(alt);
		a.login(main, "Main");
		awaitTrue("opened", () -> a.rt.upgraded(main));
		settle();
		a.rt.engine().apply(alt, Guesses.transfer(alt, main, 4151, lot, 0, 3, site.now()).toBuilder().id(UUID.randomUUID().toString())
			.type(DecisionType.EDIT).origin(Origin.USER).build(), 4151).join();
		site.advance(1_000);
		a.offer(main, 4151, false, 3, 1_600_000);
		a.flip(main, 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		return a.rt.engine().totals(0, Long.MAX_VALUE, ids(main)).join().getTotal().getProfit();
	}

	/**
	 * Random play on two PCs with two accounts, switches pressed at any moment, killed, offline, ticks in between. While an account is off on
	 * a PC, no round of that PC sends or asks anything of it; in the end everything is on and everyone has the same, nothing lost.
	 */
	@Test
	public void switchesAtAnyMoment() throws Exception
	{
		String[] range = System.getProperty("v2.switchSeeds", "1-6").split("-");
		boolean say = Boolean.getBoolean("v2.switchSay");
		String keep = run;
		int bad = 0;
		for (int seed = Integer.parseInt(range[0]); seed <= Integer.parseInt(range[1]); seed++)
		{
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			refusals.clear();
			leaseRefusals.clear();
			site = "real".equals(kind) ? new Real(REAL_URL) : new Fake();
			user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
			run = String.valueOf(Long.parseLong(keep) + seed);
			StringBuilder log = new StringBuilder();
			try
			{
				randomSwitches(seed, log);
			}
			catch (Throwable e)
			{
				bad++;
				String m = String.valueOf(e);
				System.out.println("[e2e] seed " + seed + " BAD: " + m.substring(0, Math.min(m.length(), 1500)) + (say ? NL + log : ""));
			}
		}
		System.out.println("[e2e] seeds bad: " + bad);
		assertEquals(0, bad);
	}

	private void randomSwitches(int seed, StringBuilder log) throws Exception
	{
		Random r = new Random(seed);
		Pc a = pc("A"), b = pc("B");
		String x = h("8301"), y = h("8302");
		String[] ids = {x, y};
		String[] names = {a.seedFuzz(9300 + seed, 15, x), a.seedFuzz(9700 + seed, 15, y)};
		boolean both = r.nextBoolean();
		if (both)
		{
			Files.copy(a.root.resolve(names[1] + ".json"), b.root.resolve(names[1] + ".json"));
		}
		a.waitsForOthers = b.waitsForOthers = r.nextBoolean();
		a.start();
		b.start();
		a.awaitUpgraded(names[0]);
		a.awaitUpgraded(names[1]);
		if (both)
		{
			b.awaitUpgraded(names[1]);
		}
		int before = a.localState(new TreeSet<>(Arrays.asList(ids))).fills.size();
		int traded = 0;
		Pc[] of = {a, b};
		Map<Pc, Set<String>> off = new java.util.HashMap<>();
		Map<Pc, String> in = new java.util.HashMap<>();
		List<String> wrong = Collections.synchronizedList(new ArrayList<>());
		for (Pc p : of)
		{
			off.put(p, new TreeSet<>());
			p.net.beforeEachPush = records ->
			{
				for (SyncLedger.Outgoing o : records)
				{
					String acc = LedgerSync.accountOf(o.getRecord());
					if (off.get(p).contains(o.getAccount()) || (acc != null && off.get(p).contains(acc)))
					{
						wrong.add(p + " sent " + o.getRecord().kind() + " of " + o.getAccount());
					}
				}
			};
		}
		int steps = 40 + r.nextInt(40);
		for (int i = 0; i < steps; i++)
		{
			Pc p = of[r.nextInt(2)];
			int w = r.nextInt(2);
			switch (r.nextInt(12))
			{
				case 0:
				case 1:
				case 2:
					if (in.get(p) == null)
					{
						for (Pc q : of)
						{
							if (ids[w].equals(in.get(q)))
							{
								q.logout(ids[w]);
								in.remove(q);
							}
						}
						p.login(ids[w], names[w]);
						in.put(p, ids[w]);
						log.append(p).append(" login ").append(w).append(NL);
					}
					else
					{
						p.flip(in.get(p), 4151 + r.nextInt(3) * 100, 1 + r.nextInt(5), 1000 + r.nextInt(50), 1100 + r.nextInt(50));
						traded += 2;
						log.append(p).append(" flip ").append(in.get(p).equals(x) ? 0 : 1).append(NL);
					}
					break;
				case 3:
				case 4:
				case 5:
				{
					boolean out = !off.get(p).contains(ids[w]);
					if (out)
					{
						off.get(p).add(ids[w]);
						p.net.leaseAsks.remove(ids[w]);
					}
					else
					{
						off.get(p).remove(ids[w]);
					}
					p.rt.keepHere(ids[w], out).join();
					log.append(p).append(out ? " off " : " on ").append(w).append(NL);
					if (r.nextInt(4) == 0)
					{
						p.rt.keepHere(ids[w], !out).join();
						p.rt.keepHere(ids[w], out).join();
						log.append("  twice more").append(NL);
					}
					break;
				}
				case 6:
				case 7:
				case 8:
					p.tick();
					log.append(p).append(" tick").append(NL);
					break;
				case 9:
					if (in.get(p) != null)
					{
						p.logout(in.remove(p));
						log.append(p).append(" logout").append(NL);
					}
					break;
				case 10:
					if (r.nextInt(3) == 0)
					{
						if (r.nextBoolean())
						{
							p.crash();
							log.append(p).append(" killed").append(NL);
						}
						else
						{
							p.stop();
							log.append(p).append(" closed").append(NL);
						}
						in.remove(p);
						p.restart();
					}
					else
					{
						p.net.offline = !p.net.offline;
						log.append(p).append(" offline ").append(p.net.offline).append(NL);
					}
					break;
				default:
					site.advance(r.nextInt(4) == 0 ? LEASE_OVER_MS : 20_000);
					log.append("later").append(NL);
			}
			assertEquals("step " + i, "[]", wrong.toString());
			for (Pc q : of)
			{
				for (String o : off.get(q))
				{
					assertFalse("step " + i + ": " + q + " asked for the lease of an account that is off", q.net.leaseAsks.contains(o));
				}
			}
		}
		// nobody waits for a pull for ever
		for (Pc p : of)
		{
			p.net.offline = false;
		}
		settle();
		assertEquals("[]", wrong.toString());
		for (Pc p : of)
		{
			for (int w = 0; w < 2; w++)
			{
				boolean isOff = off.get(p).contains(ids[w]);
				assertEquals(p + " " + w, isOff, p.rt.leftOut().contains(ids[w]));
				off.get(p).remove(ids[w]);
				if (isOff)
				{
					p.rt.keepHere(ids[w], false).join();
				}
			}
			if (in.get(p) != null)
			{
				p.logout(in.remove(p));
			}
		}
		for (int i = 0; i < 6; i++)
		{
			settle();
			site.advance(LEASE_OVER_MS);
		}
		settle();
		countsMayDiffer = true;
		check("seed " + seed);
		assertEquals("every trade is there", before + traded, siteState().fills.size());
	}

	/** Lines about {@code account} (by the journal, or by the account a line names) that p pushed, and its pushes. */
	private int[] linesAbout(Pc p, String account, StringBuilder what)
	{
		int[] n = new int[2];
		p.net.beforeEachPush = records ->
		{
			n[1]++;
			for (SyncLedger.Outgoing o : records)
			{
				if (o.getAccount().equals(account) || account.equals(LedgerSync.accountOf(o.getRecord())))
				{
					n[0]++;
					if (what.length() < 400)
					{
						what.append(o.getRecord().kind()).append(o.getAccount().equals(account) ? " " : " (in Main's journal) ");
					}
				}
			}
		};
		return n;
	}

	private void agree(String what, StringBuilder bad)
	{
		refusals.clear();
		try
		{
			check(what);
		}
		catch (Exception | AssertionError e)
		{
			String m = String.valueOf(e.getMessage());
			bad.append(what).append(" ").append(m, 0, Math.min(700, m.length())).append("; ");
		}
	}

	/**
	 * Both accounts are synced. Signed out, or the site is away: bought on Main, moved to Alt, sold on Alt. Alt is switched off. Then sync is back.
	 */
	@Test
	public void linkedWithoutSyncThenSwitchedOff() throws Exception
	{
		int id = 8_400;
		StringBuilder bad = new StringBuilder();
		for (int n = 0; n < 8; n++)
		{
			boolean offline = (n & 1) != 0, fromAlt = (n & 2) != 0, restart = (n & 4) != 0;
			String what = (offline ? "offline" : "signed out") + (fromAlt ? ", bought on Alt (off), sold on Main" : ", bought on Main, sold on Alt (off)") + (restart ? ", restart" : "");
			linkedPcs(id += 10, true);
			other.stop();
			if (offline)
			{
				one.net.offline = true;
				for (int i = 0; i < 10; i++)
				{
					one.tick();
					site.advance(60_000);
				}
			}
			else
			{
				one.stop();
				one.signedIn = false;
				one.restart();
				awaitTrue("opened", () -> one.rt.upgraded(main) && one.rt.upgraded(alt));
			}
			String from = fromAlt ? alt : main, to = fromAlt ? main : alt;
			one.login(from, "Name " + from);
			one.offer(from, WHIP, true, 5, 900);
			String buy = one.lastTrade;
			site.advance(10_000);
			long before = site.now() - 1;
			one.logout(from);
			one.login(to, "Name " + to);
			one.offer(to, WHIP, false, 2, 1_000);
			one.rt.engine().apply(from, moved(from, "f:" + buy + ":0", 2, to, before), WHIP).join();
			if (offline)
			{
				one.tick();
			}
			one.logout(to);
			one.rt.keepHere(alt, true).join();
			if (restart)
			{
				one.stop();
				one.restart();
				awaitTrue("opened", () -> one.rt.upgraded(main) && one.rt.upgraded(alt));
			}
			StringBuilder lines = new StringBuilder();
			int[] sent = linesAbout(one, alt, lines);
			one.signedIn = true;
			one.net.offline = false;
			one.login(main, "Name " + main);
			int trouble = leaseRefusals.size();
			site.advance(600_000);
			for (int i = 0; i < 40; i++)
			{
				if (i == 20)
				{
					one.flip(main, 560, 7, 100, 110);
				}
				one.rt.syncNow().join();
				one.engine.tick();
				one.rt.read(() -> null).join();
				site.advance(5_000);
			}
			System.out.println("[e2e] " + what + ": pushes in 200 s " + sent[1] + ", lines of the off account " + sent[0] + " " + lines + "; lease refusals "
				+ (leaseRefusals.size() - trouble) + "; other refusals " + refusals + "; site main " + siteResults(main) + " alt " + siteResults(alt)
				+ "; waiting " + one.engine.status().getLinkedWaiting());
			if (sent[0] > 0 || sent[1] > 10)
			{
				bad.append(what).append(": ").append(sent[0]).append(" lines of Alt in ").append(sent[1]).append(" pushes; ");
			}
			// on again
			one.net.beforeEachPush = r -> {};
			one.rt.keepHere(alt, false).join();
			other.restart();
			rounds(6, LEASE_OVER_MS);
			String m = siteResults(main), l = siteResults(alt);
			System.out.println("[e2e]   on again: main " + m + " alt " + l + " refusals " + refusals);
			if (!(fromAlt ? "FLIP 160, FLIP 56/" : "FLIP 56/FLIP 160").equals(m + "/" + l))
			{
				bad.append(what).append(", on again: main ").append(m).append(" alt ").append(l).append("; ");
			}
			agree(what, bad);
			startOver();
		}
		assertEquals("", bad.toString());
	}

	/** Everything on and synced, then Alt is switched off; linked trades both ways with sync on; Alt stays off, comes back, or is deleted here. */
	@Test
	public void linkedBothWaysWhileSwitchedOff() throws Exception
	{
		int id = 8_600;
		StringBuilder bad = new StringBuilder();
		for (int n = 0; n < 6; n++)
		{
			boolean fromAlt = n >= 3;
			String end = new String[]{"on again", "stays off", "deleted here"}[n % 3];
			String what = (fromAlt ? "bought on Alt (off), sold on Main" : "bought on Main, sold on Alt (off)") + ", " + end;
			linkedPcs(id += 10, true);
			other.stop();
			one.rt.keepHere(alt, true).join();
			StringBuilder lines = new StringBuilder();
			settle();
			int[] sent = linesAbout(one, alt, lines);
			String from = fromAlt ? alt : main, to = fromAlt ? main : alt;
			one.login(from, "Name " + from);
			one.offer(from, WHIP, true, 5, 900);
			String buy = one.lastTrade;
			settle();
			site.advance(10_000);
			long before = site.now() - 1;
			one.logout(from);
			one.login(to, "Name " + to);
			one.offer(to, WHIP, false, 2, 1_000);
			String sale = one.lastTrade;
			settle();
			one.rt.engine().apply(from, moved(from, "f:" + buy + ":0", 2, to, before), WHIP).join();
			rounds(6, 20_000);
			int p0 = sent[1];
			rounds(6, 20_000);
			System.out.println("[e2e] " + what + ": lines of the off account " + sent[0] + " " + lines + ", pushes at rest " + (sent[1] - p0) + ", site main " + siteResults(main)
				+ " alt " + siteResults(alt) + ", waiting " + one.engine.status().getLinkedWaiting() + ", refusals " + refusals);
			if (sent[0] > 0 || sent[1] - p0 > 2)
			{
				bad.append(what).append(": ").append(sent[0]).append(" lines of Alt, ").append(sent[1] - p0).append(" pushes at rest; ");
			}
			if (fromAlt && !siteState().fills.containsKey(sale))
			{
				bad.append(what).append(": the sale isn't there; ");
			}
			refusals.clear();
			if (end.equals("on again"))
			{
				one.rt.keepHere(alt, false).join();
			}
			else if (end.equals("deleted here"))
			{
				one.logout(to);
				one.rt.deleteAccount(alt, false).join();
			}
			one.net.beforeEachPush = r -> {};
			rounds(6, LEASE_OVER_MS);
			rounds(10, 600_000);
			int p1 = one.net.routes.getOrDefault("push", 0);
			rounds(6, 600_000);
			String m = siteResults(main), l = siteResults(alt);
			long hereM = one.rt.engine().totals(0, Long.MAX_VALUE, ids(main)).join().getTotal().getProfit();
			System.out.println("[e2e]   " + end + ": main " + m + " alt " + l + ", here main " + hereM + ", waiting " + one.engine.status().getLinkedWaiting()
				+ ", pushes at rest " + (one.net.routes.getOrDefault("push", 0) - p1) + ", rejected waiting " + one.ledger.rejectedWaiting() + ", refused for good "
				+ one.ledger.refusedForGood() + ", refusals " + refusals);
			if (end.equals("on again"))
			{
				if (!"FLIP 160".equals(fromAlt ? m : l))
				{
					bad.append(what).append(": main ").append(m).append(" alt ").append(l).append("; ");
				}
				other.restart();
				rounds(4, LEASE_OVER_MS);
				agree(what, bad);
			}
			startOver();
		}
		assertEquals("", bad.toString());
	}


	/** Units by trade that the site has of this account. */
	private Map<String, Long> on(String x) throws Exception
	{
		Map<String, Long> out = new TreeMap<>(siteState().fills);
		siteState(ids(x)).fills.forEach((t, n) -> out.computeIfPresent(t, (k, v) -> v - n == 0 ? null : v - n));
		return out;
	}

	/** Three accounts move items between them, are switched off and on, and RuneLite closes in between: with all on, nothing stays behind. */
	@Test
	public void threeLinkedSwitchedAtAnyMoment() throws Exception
	{
		String[] seeds = System.getProperty("v2.threeSeeds", "7-8").split("-");
		StringBuilder all = new StringBuilder();
		for (int seed = Integer.parseInt(seeds[0]); seed <= Integer.parseInt(seeds[1]); seed++)
		{
			anotherUser();
			Random r = new Random(seed * 41L);
			StringBuilder did = new StringBuilder(), bad = new StringBuilder();
			String[] ids = {h("8301"), h("8302"), h("8303")};
			Pc a = pc("A");
			a.start();
			for (String x : ids)
			{
				a.login(x, "Name " + x);
				awaitTrue("opened", () -> a.rt.upgraded(x));
				a.offer(x, 4151, true, 20, 900 + 10 * Arrays.asList(ids).indexOf(x));
				a.logout(x);
				settle();
			}
			Set<String> off = java.util.concurrent.ConcurrentHashMap.newKeySet();
			int[] wrong = {0};
			a.net.beforeEachPush = l -> l.forEach(o ->
			{
				String of = LedgerSync.accountOf(o.getRecord());
				if (off.contains(o.getAccount()) || of != null && off.contains(of))
				{
					wrong[0]++;
				}
			});
			int moves = 0, waited = 0;
			try
			{
				for (int step = 0; step < 45; step++)
				{
					String x = ids[r.nextInt(3)], y = ids[r.nextInt(3)];
					switch (r.nextInt(9))
					{
						case 0:
						case 1:
							boolean to = !off.contains(x);
							a.rt.keepHere(x, to).join();
							if (to)
							{
								off.add(x);
							}
							else
							{
								off.remove(x);
							}
							did.append(to ? " off" : " on").append(Arrays.asList(ids).indexOf(x));
							if (r.nextInt(3) > 0)
							{
								break; // (and something else before the next tick)
							}
							if (r.nextBoolean())
							{
								a.stop();
								a.restart();
								awaitTrue("again", () -> Arrays.stream(ids).allMatch(a.rt::upgraded));
								did.append(" closed");
							}
							break;
						case 2:
						case 3:
						case 4:
							com.flippingutilities.v2.ledger.LedgerPosition p = a.rt.snapshot().position(x, 4151);
							if (!x.equals(y) && p != null && !p.getOpenLots().isEmpty())
							{
								com.flippingutilities.v2.ledger.Ledger.OpenUnits lot = p.getOpenLots().get(0);
								long q = Math.min(1 + r.nextInt(3), lot.to - lot.from);
								a.rt.engine().apply(x, Guesses.transfer(x, y, 4151, lot.ref, lot.from, lot.from + q, site.now()).toBuilder()
									.id(UUID.randomUUID().toString()).type(DecisionType.EDIT).origin(Origin.USER).build(), 4151).join();
								moves++;
								did.append(" move").append(Arrays.asList(ids).indexOf(x)).append(Arrays.asList(ids).indexOf(y)).append('x').append(q);
							}
							break;
						case 5:
						case 6:
							boolean buy = r.nextInt(3) == 0;
							a.login(x, "Name " + x);
							if (r.nextBoolean())
							{
								a.tick();
							}
							a.offer(x, 4151, buy, 1 + r.nextInt(4), buy ? 950 : 1_000 + r.nextInt(50));
							a.logout(x);
							did.append(buy ? " buy" : " sell").append(Arrays.asList(ids).indexOf(x));
							break;
						case 7:
							a.net.offline = !a.net.offline;
							did.append(a.net.offline ? " offline" : " online");
							break;
						default:
							boolean down = a.net.offline;
							a.net.offline = false;
							for (int i = 0; i < 4; i++)
							{
								settle();
								site.advance(LEASE_OVER_MS);
							}
							settle();
							did.append(" settled");
							waited = Math.max(waited, a.engine.status().getLinkedWaiting());
							for (String z : ids)
							{
								if (!off.contains(z))
								{
									Map<String, Long> here = a.localState(ids(z)).fills, there = on(z);
									if (!here.equals(there))
									{
										bad.append(" HELD BACK ").append(Arrays.asList(ids).indexOf(z)).append(": ").append(here.size() - there.size()).append(" of ").append(here.size()).append(" after").append(did);
									}
								}
							}
							a.net.offline = down;
					}
					site.advance(1_000 + r.nextInt(20_000));
					if (r.nextInt(3) == 0)
					{
						a.tick();
					}
				}
				a.net.offline = false;
				for (String x : ids)
				{
					a.rt.keepHere(x, false).join();
				}
				off.clear();
				waitLong();
				int still = a.engine.status().getLinkedWaiting();
				Pc b = pc("B");
				b.start();
				waitLong();
				String va = a.view(ids(ids)), vb = b.view(ids(ids));
				if (!va.equals(vb))
				{
					bad.append(" THE NEW PC DIFFERS").append(NL).append(va).append(NL).append(vb);
				}
				if (still > 0 || a.ledger.rejectedWaiting() > 0 || a.ledger.refusedForGood() > 0 || !a.engine.status().getSending().isEmpty())
				{
					bad.append(" WAITING ").append(still).append(' ').append(a.ledger.rejectedWaiting()).append(' ').append(a.ledger.refusedForGood());
				}
				if (!refusals.isEmpty())
				{
					bad.append(" REFUSED ").append(refusals.size()).append(' ').append(refusals.get(0), 0, Math.min(200, refusals.get(0).length()));
				}
				synchronized (refusals)
				{
					refusals.clear();
				}
				check("all on");
			}
			catch (Exception | AssertionError e)
			{
				java.io.StringWriter w = new java.io.StringWriter();
				e.printStackTrace(new java.io.PrintWriter(w));
				bad.append(" BROKE ").append(w.toString(), 0, Math.min(900, w.toString().length()));
			}
			if (bad.length() > 0 || wrong[0] > 0)
			{
				all.append(NL).append(seed).append(": lines of an account that was off ").append(wrong[0]).append(bad).append(NL).append(did);
			}
		}
		assertEquals("", all.toString());
	}

	/** Three accounts that gave each other items while all were off come back in any order, each one last once. */
	@Test
	public void threeLinkedComeBackInAnyOrder() throws Exception
	{
		for (int n = 0; n < 12; n++)
		{
			boolean restart = (n & 1) != 0, inAPush = (n & 2) != 0;
			int last = n / 4;
			String what = last + " last" + (inAPush ? ", during a push" : "") + (restart ? ", restarted" : "");
			anotherUser();
			String[] ids = {h("8301"), h("8302"), h("8303")};
			Pc a = pc("A");
			a.start();
			for (String x : ids)
			{
				a.login(x, "Name " + x);
				awaitTrue("opened", () -> a.rt.upgraded(x));
				a.offer(x, 4151, true, 20, 900);
				a.logout(x);
				settle();
			}
			site.advance(LEASE_OVER_MS);
			settle();
			for (String x : ids)
			{
				a.rt.keepHere(x, true).join();
			}
			settle();
			for (int i = 0; i < 6; i++)
			{
				// the last lot: from the second turn on that is one another account gave
				String x = ids[i % 3], y = ids[(i + 1) % 3];
				List<com.flippingutilities.v2.ledger.Ledger.OpenUnits> lots = a.rt.snapshot().position(x, 4151).getOpenLots();
				com.flippingutilities.v2.ledger.Ledger.OpenUnits lot = lots.get(lots.size() - 1);
				a.rt.engine().apply(x, Guesses.transfer(x, y, 4151, lot.ref, lot.from, lot.from + 1, site.now()).toBuilder()
					.id(UUID.randomUUID().toString()).type(DecisionType.EDIT).origin(Origin.USER).build(), 4151).join();
				site.advance(10_000);
			}
			for (String x : ids)
			{
				a.login(x, "Name " + x);
				a.offer(x, 4151, false, 2, 1_000);
				a.logout(x);
			}
			settle();
			for (int i = 1; i < 3; i++)
			{
				a.rt.keepHere(ids[(last + i) % 3], false).join();
				if (restart)
				{
					a.stop();
					a.restart();
					awaitTrue("again", () -> Arrays.stream(ids).allMatch(a.rt::upgraded));
				}
				if (i == 1)
				{
					settle();
				}
			}
			if (inAPush)
			{
				boolean[] done = {false};
				a.net.beforeEachPush = l ->
				{
					if (!done[0])
					{
						done[0] = true;
						a.rt.keepHere(ids[last], false).join();
					}
				};
				settle();
				assertTrue(what, done[0]);
			}
			else
			{
				settle();
				a.rt.keepHere(ids[last], false).join();
			}
			boolean[] synced = {false};
			for (int i = 0; i < 40; i++)
			{
				a.tick();
				a.rt.read(() -> null).join();
				SyncV2Status s = a.engine.status();
				synced[0] = s.getSending().isEmpty();
				site.advance(5_000);
			}
			assertTrue(what + ": synced within 200 s", synced[0]);
			assertEquals(what, 0, a.engine.status().getLinkedWaiting());
			assertEquals(what, a.localState(ids(ids)).liveJson, siteState().liveJson);
			Pc b = pc("B");
			b.start();
			settle();
			check(what);
		}
	}

	/** The 1.x file with n items 1.x never had before, at the front as 1.x puts them, one bought and sold each. */
	private byte[] grown(byte[] file, int n)
	{
		JsonObject o = new JsonParser().parse(new String(file, StandardCharsets.UTF_8)).getAsJsonObject();
		com.google.gson.JsonArray was = o.getAsJsonArray("trades"), now = new com.google.gson.JsonArray();
		for (int i = 0; i < n; i++)
		{
			JsonObject item = new JsonParser().parse(was.get(0).toString()).getAsJsonObject();
			int id = 28_000 + i;
			item.addProperty("id", id);
			item.addProperty("name", "New " + i);
			JsonObject h = item.getAsJsonObject("h");
			com.google.gson.JsonArray offers = new com.google.gson.JsonArray();
			for (int k = 0; k < 2; k++)
			{
				JsonObject of = new JsonParser().parse(h.getAsJsonArray("sO").get(0).toString()).getAsJsonObject();
				of.addProperty("uuid", UUID.randomUUID().toString());
				of.addProperty("b", k == 0);
				of.addProperty("id", id);
				of.addProperty("cQIT", 10);
				of.addProperty("tQIT", 10);
				of.addProperty("p", 1_000 + 100 * k);
				of.addProperty("t", 1_796_000_000_000L + i * 60_000L + k * 600_000L);
				of.addProperty("st", k == 0 ? "BOUGHT" : "SOLD");
				offers.add(of);
			}
			h.add("sO", offers);
			now.add(item);
		}
		now.addAll(was);
		o.add("trades", now);
		return o.toString().getBytes(StandardCharsets.UTF_8);
	}

	/** B's copy of the claimed file isn't A's: 1.x put new items in front of it since, or the first ones are deleted on A. */
	@Test
	public void anotherCopyOfAClaimedFile() throws Exception
	{
		for (int n = 0; n < 6; n++)
		{
			int more = n / 2 == 0 ? 0 : n / 2 == 1 ? 6 : 40;
			boolean before = (n & 1) != 0;
			String what = more + " new items" + (before ? ", claimed before" : "");
			Pc a = withAnOldName(215, true);
			String z = h("9813"), name = oldFile.replace(".json", "");
			byte[] onB = more == 0 ? oldBytes : grown(oldBytes, more);
			Pc b = pc("B");
			b.waitsForOthers = true;
			b.characters.put(V2Runtime.nameKey(name), ids(z));
			if (!before)
			{
				Files.write(b.root.resolve(oldFile), onB);
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
			}
			claimsWrongly(a);
			if (more == 0)
			{
				// the first items of the file, which 1.x changed last
				com.google.gson.JsonArray items = new JsonParser().parse(new String(oldBytes, StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("trades");
				Set<Integer> first = new HashSet<>();
				for (int i = 0; i < items.size() / 2; i++)
				{
					first.add(items.get(i).getAsJsonObject().get("id").getAsInt());
				}
				for (TradeRecord t : a.trades(wrong))
				{
					if (first.contains(t.getItemId()) && fromFile.containsKey(t.getId()))
					{
						a.rt.engine().apply(wrong, decision(wrong, DecisionOp.DELETE_TRADE).tradeId(t.getId()).build(), t.getItemId()).join();
					}
				}
				settle();
			}
			if (before)
			{
				b.start();
				settle();
				Files.write(b.root.resolve(oldFile), onB);
				b.rt.scanFilesForTest().join();
				readsTheFiles(b);
			}
			else
			{
				b.net.offline = false;
			}
			days(2);
			assertEquals(what, ids(wrong, right), siteState().accounts);
			assertTrue(what, before ? !b.rt.ledgerStore().accounts().contains(z) : b.rt.leftOut().contains(z));
			synchronized (refusals)
			{
				assertEquals(what, Collections.emptyList(), refusals);
			}
			anotherUser();
		}
	}

	/**
	 * Alt.json was made by copying Main.json, and Alt plays: once the player switches it on, its own trades and results go up, and those of
	 * the file, which are Main's, aren't sent. With nothing of its own it stays off.
	 */
	@Test
	public void anAccountWithACopyOfAnothersFile() throws Exception
	{
		for (int n : new int[]{0, 2, 3})
		{
			boolean mainLarge = (n & 1) != 0, login = (n & 2) != 0;
			String what = (mainLarge ? "large" : "small") + (login ? ", logged in at once" : "");
			String m = h("7101"), z = h("7102");
			Pc a = pc("A");
			a.waitsForOthers = true;
			String name = a.seedFuzz(7_100 + n, mainLarge ? 1_500 : 40, m);
			String alt = n % 2 == 0 ? "Aaa Alt" : "Zzz Alt";
			JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(a.root.resolve(name + ".json")), StandardCharsets.UTF_8)).getAsJsonObject();
			o.remove("accountId");
			Files.write(a.root.resolve(alt + ".json"), o.toString().getBytes(StandardCharsets.UTF_8));
			a.characters.put(V2Runtime.nameKey(alt), ids(z));
			a.start();
			if (login)
			{
				a.login(z, alt);
			}
			readsTheFiles(a);
			settle();
			days(1);
			if (!login && a.rt.upgraded(z))
			{
				assertTrue(what, a.rt.leftOut().contains(z));
				a.rt.keepHere(z, false).join();
				rounds(6, 60_000);
				assertTrue(what + ": nothing of its own", a.rt.leftOut().contains(z));
				assertEquals(what, ids(m), siteState().accounts);
			}
			a.login(z, alt);
			awaitTrue("opened", () -> a.rt.upgraded(z));
			a.flip(z, LOGS, 2, 900, 950); // (an item the file never has)
			String t = a.lastTrade;
			settle();
			boolean off = a.rt.leftOut().contains(z);
			if (off)
			{
				assertEquals(what + ": the delete warns", -1, unsent(a, z));
				a.rt.keepHere(z, false).join();
			}
			rounds(6, 60_000);
			assertFalse(what, a.rt.leftOut().contains(z));
			assertTrue(what + ": its own trade is there", siteState().fills.containsKey(t));
			assertTrue(what + ": and its result", siteResults(z).contains("FLIP"));
			int refused = refusals.size();
			assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
			a.stop();
			a.restart();
			a.login(z, alt);
			a.flip(z, LOGS, 3, 900, 950);
			String next = a.lastTrade;
			rounds(30, 60_000);
			assertTrue(what, siteState().fills.containsKey(next));
			assertFalse(what, a.rt.leftOut().contains(z));
			assertEquals(what + ": and none of the file's results", 2, siteResults(z).split(", ").length);
			System.out.println("[e2e] a copied file, " + what + ": off " + off + ", refusals " + refused + ", " + refusals.size() + " after 30 min more, "
				+ a.engine.status());
			assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(what, 0, unsent(a, z));
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			anotherUser();
			refusals.clear();
		}
	}

	/** Alt.json, a copy of Main.json (its last items) without the account id. */
	private static void copiedFile(Pc a, String name, String alt, String z, int items) throws IOException
	{
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(a.root.resolve(name + ".json")), StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		com.google.gson.JsonArray all = o.getAsJsonArray("trades"), some = new com.google.gson.JsonArray();
		for (int i = Math.max(0, all.size() - items); i < all.size(); i++)
		{
			some.add(all.get(i));
		}
		o.add("trades", some);
		Files.write(a.root.resolve(alt + ".json"), o.toString().getBytes(StandardCharsets.UTF_8));
		a.characters.put(V2Runtime.nameKey(alt), ids(z));
	}

	private static long profitOf(Pc p, String x)
	{
		return p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit();
	}

	/** What the site has as x's: other is the user's other account. */
	private int fillsOf(String x, String other) throws IOException
	{
		return siteState(Collections.singleton(other)).fills.size();
	}

	/** Main has all of its trades on the site and Alt only what it traded itself, nothing was refused, and a new PC shows the same of Main. */
	private void eachHasItsOwn(String what, Pc a, String m, String z, int own) throws Exception
	{
		assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
		assertEquals(what + ": Alt's", own, fillsOf(z, m));
		assertEquals(what + ": Main's", a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
		assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
		assertEquals(what, 0, unsent(a, z));
		assertEquals(what, 0, unsent(a, m));
		Pc b = pc("New");
		b.start();
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		assertEquals(what + ": Main on a new PC", profitOf(a, m), profitOf(b, m));
		assertEquals(what + ": Alt's own result only", "FLIP 62", siteResults(z));
	}

	private static int liveFills(Pc p, String x) throws IOException
	{
		com.flippingutilities.v2.storage.AccountStore store = p.rt.accountRuntime(x).store;
		Set<Long> dead = p.rt.ledgerStore().dead(x);
		Set<String> trades = new HashSet<>();
		for (java.time.YearMonth month : store.months())
		{
			store.scanMonth(month, en ->
			{
				if (en.getRecord() instanceof FillRecord && !dead.contains(en.getPosition()))
				{
					trades.add(((FillRecord) en.getRecord()).getTradeId());
				}
			});
		}
		return trades.size();
	}

	/** Alt has a copy of Main's file and is switched on while Main is off. Main's trades stay Main's, whenever that one is switched on. */
	@Test
	public void aCopiedFileWhileTheOtherIsOff() throws Exception
	{
		for (int n = 0; n < 4; n++)
		{
			boolean swap = (n & 1) != 0, mainFirst = (n & 2) != 0;
			String what = (swap ? "Main has the larger id" : "Main has the smaller id") + (mainFirst ? ", on before Alt" : ", on after Alt");
			String m = h(swap ? "7122" : "7121"), z = h(swap ? "7121" : "7122");
			Pc a = pc("A");
			a.waitsForOthers = true;
			String name = a.seedFuzz(7_120 + n, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			a.net.offline = true;
			a.start();
			a.rt.keepHere(m, true).join();
			readsTheFiles(a);
			a.login(z, "Aaa Alt");
			awaitTrue("opened", () -> a.rt.upgraded(z) && a.rt.upgraded(m));
			a.flip(z, LOGS, 2, 900, 950);
			settle();
			a.net.offline = false;
			if (mainFirst)
			{
				a.rt.keepHere(m, false).join();
			}
			for (int i = 0; i < 20; i++)
			{
				a.tick();
				a.rt.read(() -> null).join();
				site.advance(5_000);
				if (a.rt.leftOut().contains(z))
				{
					a.rt.keepHere(z, false).join();
				}
			}
			rounds(6, 60_000);
			assertFalse(what, a.rt.leftOut().contains(z));
			assertEquals(what + ": Alt's", 2, fillsOf(z, m));
			if (!mainFirst)
			{
				assertEquals(what + ": nothing of Main goes while it is off", 0, fillsOf(m, z));
				if (swap)
				{
					a.stop();
					a.restart();
					awaitTrue("again", () -> a.rt.upgraded(z) && a.rt.upgraded(m));
				}
				a.rt.keepHere(m, false).join();
			}
			rounds(6, 60_000);
			site.advance(LEASE_OVER_MS);
			settle();
			eachHasItsOwn(what, a, m, z, 2);
			anotherUser();
		}
	}

	/** Alt has a copy of some of Main's file and plays before Main went up, or was upgraded. */
	@Test
	public void aCopiedFileBeforeTheOtherWentUp() throws Exception
	{
		for (int n = 0; n < 6; n++)
		{
			boolean swap = (n & 1) != 0, upgrading = n >= 2, named = n < 4;
			String what = (swap ? "Main has the larger id" : "Main has the smaller id") + (upgrading ? ", still being upgraded" : ", waits to go up")
				+ (named ? "" : ", no file has an id");
			String m = h(swap ? "7132" : "7131"), z = h(swap ? "7131" : "7132");
			Pc a = pc("A");
			String name = a.seedFuzz(7_130 + n, upgrading ? 3_000 : 1_500, m);
			copiedFile(a, name, "Aaa Alt", z, 2);
			if (!named)
			{
				forgetId(a, name);
			}
			a.net.offline = !upgrading;
			if (upgrading)
			{
				a.start();
				if (!named)
				{
					a.login(m, name); // (tells whose the file is)
					a.logout(m);
				}
				a.login(z, "Aaa Alt");
			}
			else
			{
				a.start();
				a.awaitUpgraded(name);
				a.login(z, "Aaa Alt");
			}
			awaitTrue("opened", () -> a.rt.upgraded(z));
			boolean before = !a.rt.upgraded(m);
			a.flip(z, LOGS, 2, 900, 950);
			int early = 0;
			for (int i = 0; i < 200 && (i < 6 || !a.rt.upgraded(m)); i++)
			{
				a.tick();
				a.rt.read(() -> null).join();
				early = Math.max(early, a.rt.upgraded(m) ? 0 : fillsOf(z, m));
				site.advance(200);
				if (a.rt.leftOut().contains(z))
				{
					a.rt.keepHere(z, false).join();
				}
			}
			a.net.offline = false;
			awaitTrue("upgraded", () -> a.rt.upgraded(m));
			for (int i = 0; i < 20; i++)
			{
				a.tick();
				a.rt.read(() -> null).join();
				site.advance(5_000);
				if (a.rt.leftOut().contains(z))
				{
					a.rt.keepHere(z, false).join();
				}
			}
			waitLong();
			System.out.println("[e2e] a copy before the other, " + what + ": Alt opened first " + before + ", had " + early + " fills there before Main was upgraded");
			eachHasItsOwn(what, a, m, z, 2);
			anotherUser();
		}
	}

	/** The same file under two names, and nothing tells whose it is: neither sends it, and the page says so. Once one is deleted, the other does. */
	@Test
	public void twoWithTheSameFile() throws Exception
	{
		// (Alt's file is upgraded by its name before anyone logs in; or not yet)
		for (int n = 0; n < 8; n++)
		{
			boolean off = (n & 2) != 0, first = n >= 4;
			String m = h((n & 1) == 0 ? "7141" : "7142"), z = h((n & 1) == 0 ? "7142" : "7141");
			Pc a = pc("A");
			String name = a.seedFuzz(7_140, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			forgetId(a, name);
			a.net.offline = true;
			a.start();
			if (first)
			{
				a.awaitUpgraded("Aaa Alt");
			}
			a.login(m, name);
			awaitTrue("opened", () -> a.rt.upgraded(m));
			site.advanceQuietly(2_000); // (after the upgrade, not in the same second)
			a.flip(m, LOGS, 2, 900, 950);
			a.logout(m);
			a.login(z, "Aaa Alt");
			awaitTrue("opened", () -> a.rt.upgraded(z));
			site.advanceQuietly(2_000);
			a.flip(z, LOGS, 2, 900, 950);
			a.logout(z);
			a.net.offline = false;
			settle();
			rounds(6, 60_000);
			assertFalse(a.rt.leftOut().contains(m) || a.rt.leftOut().contains(z));
			assertEquals(2, fillsOf(m, z));
			assertEquals(2, fillsOf(z, m));
			Map<String, SyncV2Status.Shared> both = new TreeMap<>();
			both.put(m, new SyncV2Status.Shared(z, SyncV2Status.Shared.Why.ASK));
			both.put(z, new SyncV2Status.Shared(m, SyncV2Status.Shared.Why.ASK));
			assertEquals(both, a.engine.status().getShares());
			assertEquals(Collections.emptySet(), a.engine.status().getSending());
			a.stop();
			a.restart();
			awaitTrue("again", () -> a.rt.upgraded(z) && a.rt.upgraded(m));
			rounds(3, 60_000);
			assertEquals(both, a.engine.status().getShares());
			assertEquals(4, siteState().fills.size());
			if (off)
			{
				a.rt.keepHere(z, true).join();
			}
			else
			{
				a.rt.deleteAccount(z, false).join();
			}
			rounds(6, 60_000);
			if (off)
			{
				a.rt.keepHere(z, false).join();
				rounds(6, 60_000);
				assertEquals("Alt's own stay there", 2, fillsOf(z, m));
			}
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(off ? "{Alt=SYNCED Main}" : "{}", shares(a, m, z));
			assertEquals(Collections.emptySet(), a.engine.status().getSending());
			assertEquals(a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
			Pc b = pc("New");
			b.start();
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(profitOf(a, m), profitOf(b, m));
			anotherUser();
		}
	}

	/**
	 * Alt's file is a copy of Main's, and its own by its name only: it goes off by itself. A login under that name says that it is Alt's, so
	 * it goes on again. What the player switched off stays off.
	 */
	@Test
	public void offByItselfUntilItLogsIn() throws Exception
	{
		for (String how : new String[]{"logs in", "logs in while its past is counted anew", "the player switched it off", "logs in under another name"})
		{
			boolean player = how.startsWith("the player"), off = player || how.endsWith("another name");
			String m = h("7221"), z = h("7222");
			Pc a = pc("A");
			a.waitsForOthers = true;
			String name = a.seedFuzz(7_220, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			a.net.offline = true;
			a.start();
			a.awaitUpgraded("Aaa Alt");
			a.awaitUpgraded(name);
			a.net.offline = false;
			settle();
			assertTrue(a.rt.leftOut().contains(z));
			if (player)
			{
				a.rt.keepHere(z, false).join();
				a.rt.keepHere(z, true).join();
			}
			if (how.contains("while"))
			{
				a.rt.beforeRebuildDoneForTest = x ->
				{
					a.rt.onLogin(z, "Aaa Alt", site.now());
					a.rt.read(() -> null).join();
				};
				assertTrue(a.rt.rebuild(z, MigrationMode.RECALC, null, null).join());
				a.rt.beforeRebuildDoneForTest = null;
				assertFalse(a.rt.leftOut().contains(z));
				assertFalse(a.rt.read(() -> a.rt.accountRuntime(z).store.state().section("migration").has("byName")).join());
			}
			else
			{
				a.stop();
				a.restart();
				a.login(z, off && !player ? "Renamed" : "Aaa Alt");
			}
			awaitTrue("opened", () -> a.rt.upgraded(z));
			a.flip(z, LOGS, 2, 900, 950);
			rounds(6, 60_000);
			if (off && !player)
			{
				a.logout(z); // (the file has that name now)
				a.login(z, "Renamed");
				rounds(6, 60_000);
			}
			assertEquals(how, off, a.rt.leftOut().contains(z));
			assertEquals(off ? 0 : 2, fillsOf(z, m));
			assertEquals(a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
			assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(Collections.emptySet(), a.engine.status().getSending());
			a.logout(z);
			a.stop();
			a.restart();
			settle();
			assertEquals("after a restart", off, a.rt.leftOut().contains(z));
			anotherUser();
		}
	}

	/**
	 * After a rename the player copied the file to the new name: the old one waits for a login, and holds nothing back once 1.x went on under
	 * the new name. When both files are the same, it could be another character's too: the player is asked, and "Renamed?" answers it.
	 */
	@Test
	public void aFileCopiedAfterARename() throws Exception
	{
		for (String how : new String[]{"went on", "added", "gone"})
		{
			String x = h("7161");
			Pc a = pc("A");
			String name = a.seedFuzz(7_160, 40, x);
			copiedFile(a, name, "New name", x, 1_000);
			forgetId(a, name);
			boolean asked = !how.equals("went on");
			if (!asked)
			{
				goesOn(a, "New name", 2);
			}
			a.start();
			a.login(x, "New name");
			awaitTrue("opened", () -> a.rt.upgraded(x));
			a.awaitWaiting(name);
			a.flip(x, LOGS, 2, 900, 950);
			rounds(6, 60_000);
			assertEquals(how, asked ? "{" + x + "=FILE " + name + ".json}" : "{}", shares(a, "-", "-"));
			assertEquals(Collections.emptySet(), a.engine.status().getSending());
			if (asked)
			{
				assertEquals("only what it traded itself", 2, siteState().fills.size());
				if (how.equals("added"))
				{
					a.rt.claim(name + ".json", x).join();
				}
				else
				{
					Files.delete(a.root.resolve(name + ".json"));
				}
				rounds(6, 60_000);
			}
			assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(ids(x), siteState().accounts);
			assertEquals(how, a.rt.read(() -> liveFills(a, x)).join().intValue(), siteState().fills.size());
			assertEquals(Collections.emptySet(), a.engine.status().getSending());
			assertEquals(how, "{}", shares(a, "-", "-"));
			anotherUser();
		}
	}

	/** 1.x went on with the file: n items more, first seen under its name. */
	private static void goesOn(Pc a, String name, int n) throws IOException
	{
		Path file = a.root.resolve(name + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
		com.google.gson.JsonArray all = new com.google.gson.JsonArray();
		JsonObject like = null;
		for (com.google.gson.JsonElement t : o.getAsJsonArray("trades"))
		{
			like = like == null && t.getAsJsonObject().getAsJsonObject("h").getAsJsonArray("sO").size() > 0 ? t.getAsJsonObject() : like;
		}
		for (int i = 0; i < n; i++)
		{
			JsonObject item = new JsonParser().parse(like.toString()).getAsJsonObject();
			int id = 28_100 + i + (name.hashCode() & 0xff) * 10;
			com.google.gson.JsonArray offers = new com.google.gson.JsonArray();
			for (boolean buy : new boolean[]{true, false})
			{
				JsonObject of = new JsonParser().parse(like.getAsJsonObject("h").getAsJsonArray("sO").get(0).toString()).getAsJsonObject();
				of.addProperty("uuid", UUID.randomUUID().toString());
				of.addProperty("b", buy);
				of.addProperty("id", id);
				of.addProperty("cQIT", 10);
				of.addProperty("tQIT", 10);
				of.addProperty("p", buy ? 1_000 : 1_100);
				of.addProperty("st", buy ? "BOUGHT" : "SOLD");
				offers.add(of);
			}
			item.addProperty("id", id);
			item.addProperty("name", "More " + i);
			item.addProperty("fB", name);
			item.getAsJsonObject("h").add("sO", offers);
			all.add(item);
		}
		all.addAll(o.getAsJsonArray("trades"));
		o.add("trades", all);
		Files.write(file, o.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** What the osrs.cloud page says of shared trades. */
	private static String shares(Pc a, String m, String z)
	{
		Map<String, String> out = new TreeMap<>();
		a.engine.status().getShares().forEach((x, s) -> out.put(x.equals(m) ? "Main" : x.equals(z) ? "Alt" : x,
			s.getWhy() + " " + (s.getWith().equals(m) ? "Main" : s.getWith().equals(z) ? "Alt" : s.getWith())));
		return out.toString();
	}

	/** x logs in, trades and logs out. */
	private static void loginAndTrade(Pc a, String x, String name) throws Exception
	{
		a.login(x, name);
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, LOGS, 2, 900, 950);
		a.logout(x);
	}

	/**
	 * Alt.json was made by copying Main.json, and 1.x went on with it. That it has more trades doesn't make Main's trades Alt's: neither
	 * sends them until the player says whose they are, and everything else of both goes up.
	 */
	@Test
	public void theCopyWentOn() throws Exception
	{
		for (int n = 0; n < 8; n++)
		{
			boolean swap = (n & 1) != 0, ids = (n & 2) != 0, both = (n & 4) != 0;
			String what = (swap ? "Main has the larger id" : "Main has the smaller id") + (ids ? ", both files name their account" : ", no file has an id")
				+ (both ? ", 1.x went on with both" : ", 1.x went on with the copy");
			String m = h(swap ? "7182" : "7181"), z = h(swap ? "7181" : "7182");
			Pc a = pc("A");
			String name = a.seedFuzz(7_180, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			goesOn(a, "Aaa Alt", 30);
			if (both)
			{
				goesOn(a, name, 2);
			}
			if (ids)
			{
				Path f = a.root.resolve("Aaa Alt.json");
				JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
				o.addProperty("accountId", z);
				Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
			}
			else
			{
				forgetId(a, name);
			}
			a.net.offline = true;
			a.start();
			loginAndTrade(a, m, name);
			loginAndTrade(a, z, "Aaa Alt");
			a.net.offline = false;
			rounds(8, 60_000);
			assertEquals(what, "{Alt=ASK Main, Main=ASK Alt}", shares(a, m, z));
			assertEquals(what, both ? 2 + 4 : 2, fillsOf(m, z));
			assertEquals(what, 2 + 60, fillsOf(z, m));
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			a.rt.keepHere(z, true).join();
			rounds(6, 60_000);
			a.rt.keepHere(z, false).join();
			rounds(6, 60_000);
			assertEquals(what, "{Alt=SYNCED Main}", shares(a, m, z));
			assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(what, a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
			assertEquals(what, 2 + 60, fillsOf(z, m));
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			anotherUser();
		}
	}

	/** Nobody knows yet whose Main.json is, and Alt logs in with the copy: its row asks, and Main gets its trades when it logs in. */
	@Test
	public void theOriginalWaitsForItsLogin() throws Exception
	{
		for (int n = 0; n < 8; n++)
		{
			boolean known = (n & 1) != 0;
			int more = n / 2;
			String what = (known ? "RuneLite knows Main" : "RuneLite doesn't know Main") + (more == 0 ? ", the same file" : more == 1 ? ", Main went on" : more == 2 ? ", both went on" : ", Alt went on");
			String m = h("7191"), z = h("7192");
			Pc a = pc("A");
			String name = a.seedFuzz(7_190, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			forgetId(a, name);
			if (more == 1 || more == 2)
			{
				goesOn(a, name, 2);
			}
			if (more > 1)
			{
				goesOn(a, "Aaa Alt", 3);
			}
			a.start();
			loginAndTrade(a, z, "Aaa Alt");
			if (known)
			{
				a.characters.put(V2Runtime.nameKey(name), ids(m));
			}
			rounds(6, 60_000);
			if (more == 3 && !known)
			{
				// as after a rename, when the player copied the file to the new name: nothing may be held back
				assertEquals(what, "{}", shares(a, m, z));
				int its = a.rt.read(() -> liveFills(a, z)).join();
				assertEquals(what, its, fillsOf(z, m));
				loginAndTrade(a, m, name);
				rounds(6, 60_000);
				assertEquals(what, "{Main=SYNCED Alt}", shares(a, m, z));
				assertEquals(what, 2, fillsOf(m, z));
				a.login(m, name);
				a.flip(m, LOGS, 2, 900, 950);
				a.logout(m);
				rounds(6, 60_000);
				assertEquals(what, "{Main=SYNCED Alt}", shares(a, m, z));
				assertEquals(what, 4, fillsOf(m, z));
				assertEquals(what, its, fillsOf(z, m));
				assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
				assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
				anotherUser();
				continue;
			}
			assertEquals(what, "{Alt=FILE " + name + ".json}", shares(a, m, z));
			assertEquals(what, more > 1 ? 8 : 2, siteState().fills.size());
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			loginAndTrade(a, m, name);
			rounds(6, 60_000);
			if (more != 1)
			{
				assertEquals(what, "{Alt=ASK Main, Main=ASK Alt}", shares(a, m, z));
				a.rt.keepHere(z, true).join();
				rounds(6, 60_000);
				a.rt.keepHere(z, false).join();
				rounds(6, 60_000);
			}
			assertEquals(what, "{Alt=SYNCED Main}", shares(a, m, z));
			assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(what, a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
			assertEquals(what, more > 1 ? 8 : 2, fillsOf(z, m));
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			anotherUser();
		}
	}

	/** The original's upgrade failed, or its folder can't be opened: the copy's shared trades wait for it, and its row says so. */
	@Test
	public void theOriginalCantBeRead() throws Exception
	{
		for (boolean named : new boolean[]{true, false})
		{
			String what = named ? "Main's file names it" : "no file has an id";
			String m = h("7201"), z = h("7202");
			Pc a = pc("A");
			String name = a.seedFuzz(7_200, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			Path file = a.root.resolve(name + ".json");
			if (!named)
			{
				forgetId(a, name);
			}
			byte[] whole = Files.readAllBytes(file);
			String cut = new String(whole, StandardCharsets.UTF_8);
			Files.write(file, (cut.substring(0, cut.length() * 9 / 10) + ",,," + (named ? "\"accountId\":\"" + m + "\"}" : "")).getBytes(StandardCharsets.UTF_8));
			a.start();
			if (!named)
			{
				a.login(m, name);
				a.logout(m);
			}
			awaitTrue("failed", () -> a.rt.statuses().get(name + ".json") != null
				&& a.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.FAILED && a.rt.statuses().get(name + ".json").getAccountHash() != null);
			loginAndTrade(a, z, "Aaa Alt");
			rounds(6, 60_000);
			assertEquals(what, "{Alt=" + (named ? "FAILED" : "FAILED_ASK") + " Main}", shares(a, m, z));
			int its = fillsOf(z, m);
			assertTrue(what + ": " + its, its < 2 + 0.2 * a.rt.read(() -> liveFills(a, z)).join());
			assertEquals(what, Collections.emptySet(), a.engine.status().getSending());
			Files.write(file, whole);
			site.advance(120_000);
			a.rt.retry(name + ".json");
			awaitTrue("upgraded", () -> a.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.MIGRATED);
			rounds(6, 60_000);
			if (named)
			{
				assertEquals(what, a.rt.read(() -> liveFills(a, m)).join() - its + 2, fillsOf(m, z));
				// a recalculation that can't put the folder in its place, also at the next start
				try (com.flippingutilities.v2.storage.DirFaults f = com.flippingutilities.v2.storage.DirFaults.refuse((from, to) -> to.equals(m)))
				{
					try
					{
						a.rt.rebuild(m, MigrationMode.RECALC, null, null).join();
						fail("the folder was put in its place");
					}
					catch (java.util.concurrent.CompletionException e)
					{
						assertEquals(V2Runtime.AWAY, e.getCause().getMessage());
					}
					a.stop();
					a.restart();
					awaitTrue("again", () -> a.rt.upgraded(z));
					rounds(3, 60_000);
					assertEquals("{Alt=CLOSED Main}", shares(a, m, z));
				}
			}
			else
			{
				assertEquals(what, "{Alt=ASK Main, Main=ASK Alt}", shares(a, m, z));
			}
			assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
			anotherUser();
		}
	}

	private static void startWithBoth(Pc p, String m, String name, String z) throws Exception
	{
		p.net.offline = true;
		p.start();
		loginAndTrade(p, m, name);
		loginAndTrade(p, z, "Aaa Alt");
		p.net.offline = false;
	}

	/** Two PCs have both files, and nothing tells whose the trades are. What the player says on one of them counts on the other too. */
	@Test
	public void theAnswerCountsOnTheOtherPc() throws Exception
	{
		for (String how : new String[]{"both ask", "and it restarts", "it comes later", "it comes later and restarts"})
		{
			boolean later = how.contains("later"), restart = how.endsWith("restarts");
			String m = h("7311"), z = h("7312");
			Pc a = pc("A"), b = pc("B");
			String name = a.seedFuzz(7_310, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			forgetId(a, name);
			for (String f : new String[]{name, "Aaa Alt"})
			{
				Files.write(b.root.resolve(f + ".json"), Files.readAllBytes(a.root.resolve(f + ".json")));
			}
			for (Pc p : later ? new Pc[]{a} : new Pc[]{a, b})
			{
				startWithBoth(p, m, name, z);
			}
			rounds(6, LEASE_OVER_MS);
			assertEquals(how, "{Alt=ASK Main, Main=ASK Alt}", shares(a, m, z));
			assertTrue(how, later || shares(b, m, z).equals("{Alt=ASK Main, Main=ASK Alt}"));
			a.rt.keepHere(z, true).join();
			rounds(6, LEASE_OVER_MS);
			if (later)
			{
				startWithBoth(b, m, name, z);
				rounds(6, LEASE_OVER_MS);
			}
			if (restart)
			{
				b.stop();
				b.restart();
				awaitTrue("opened", () -> b.rt.upgraded(m) && b.rt.upgraded(z));
				rounds(6, LEASE_OVER_MS);
			}
			assertEquals(how, "{Alt=SYNCED Main}", shares(b, m, z));
			a.rt.keepHere(z, false).join();
			rounds(6, LEASE_OVER_MS);
			assertEquals(how, "{Alt=SYNCED Main}", shares(a, m, z));
			assertEquals(how, "{Alt=SYNCED Main}", shares(b, m, z));
			assertEquals(how, new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(how, a.rt.read(() -> liveFills(a, m)).join().intValue(), fillsOf(m, z));
			assertEquals(4, fillsOf(z, m));
			assertEquals(a.rt.read(() -> liveFills(a, m)).join(), b.rt.read(() -> liveFills(b, m)).join());
			anotherUser();
		}
	}

	/** An item in front of a 1.x file: these offers of it. */
	private static void withItem(Pc p, String name, int item, String... offers) throws IOException
	{
		Path file = p.root.resolve(name + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
		com.google.gson.JsonArray all = new com.google.gson.JsonArray();
		all.add(new JsonParser().parse(("{'id':" + item + ",'name':'Item " + item + "','fB':'" + name + "','tGL':100,'h':{'sO':[" + String.join(",", offers) + "]}}")
			.replace('\'', '"')));
		all.addAll(o.getAsJsonArray("trades"));
		o.add("trades", all);
		Files.write(file, o.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** x sells four units that were bought in 1.x: the sale and its result are on the site as x's, whichever PC it plays on. */
	private void sellsOldStock(String what, Pc p, String x, String name, int item) throws Exception
	{
		long was = profitOf(p, x);
		p.login(x, name);
		p.offer(x, item, false, 4, 1_500);
		p.logout(x);
		long now = profitOf(p, x);
		assertTrue(what + ": " + was + " " + now, now > was);
		rounds(5, LEASE_OVER_MS);
		Set<String> others = new TreeSet<>(siteState().accounts);
		others.remove(x);
		assertEquals(what + ": the site's profit", now, siteState(others).profit);
		assertEquals(what, new ArrayList<>(), new ArrayList<>(refusals));
	}

	/**
	 * The player says on one PC that the trades are Main's, and on another one, without a connection, that they are Alt's. The site keeps
	 * what it got first. The other PC takes that for the answer: it asks nothing, also after a restart, and Main's later results go up.
	 */
	@Test
	public void anotherAnswerOnTheOtherPc() throws Exception
	{
		for (String how : new String[]{"on at once", "on again before the connection", "it restarts"})
		{
			String m = h("7313"), z = h("7314");
			int held = 28_610;
			Pc a = pc("A"), b = pc("B");
			String name = a.seedFuzz(7_313, 40, m);
			withItem(a, name, held, offerOf(UUID.randomUUID().toString(), held, true, 10, 10, 1_000, a.now() - 7L * 86_400_000, 1));
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			forgetId(a, name);
			for (String f : new String[]{name, "Aaa Alt"})
			{
				Files.write(b.root.resolve(f + ".json"), Files.readAllBytes(a.root.resolve(f + ".json")));
			}
			startWithBoth(a, m, name, z);
			startWithBoth(b, m, name, z);
			rounds(6, LEASE_OVER_MS);
			assertEquals(how, "{Alt=ASK Main, Main=ASK Alt}", shares(b, m, z));
			b.net.offline = true;
			a.rt.keepHere(z, true).join();
			b.rt.keepHere(m, true).join();
			b.tick();
			if (how.contains("before"))
			{
				b.rt.keepHere(m, false).join();
				b.tick();
			}
			for (int i = 0; i < 6; i++)
			{
				settle(a);
				site.advance(60_000);
			}
			b.net.offline = false;
			rounds(6, LEASE_OVER_MS);
			a.rt.keepHere(z, false).join();
			b.rt.keepHere(m, false).join();
			rounds(6, LEASE_OVER_MS);
			refusals.clear(); // (the site keeps what it has: B sent the trades as Alt's)
			if (how.contains("restarts"))
			{
				b.stop();
				b.restart();
				awaitTrue("opened", () -> b.rt.upgraded(m) && b.rt.upgraded(z));
				rounds(6, LEASE_OVER_MS);
			}
			for (Pc p : new Pc[]{a, b})
			{
				assertEquals(how + " " + p, "{Alt=SYNCED Main}", shares(p, m, z));
				assertEquals(how + " " + p, Collections.emptySet(), p.engine.status().getSending());
				assertEquals(how + " " + p, p.rt.read(() -> liveFills(p, m)).join().intValue(), fillsOf(m, z));
			}
			sellsOldStock(how, b, m, name, held);
			assertEquals(how, "{Alt=SYNCED Main}", shares(b, m, z));
			assertEquals(how, profitOf(a, m), profitOf(b, m));
			anotherUser();
		}
	}

	/** One of the parts of the file, on a PC of its own, where it names the account: the site has that part as the account's. */
	private void aPartOnTheSite(Pc from, String file, int part, int of, String hash) throws Exception
	{
		Pc p = pc("Part" + part);
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(from.root.resolve(file + ".json")), StandardCharsets.UTF_8)).getAsJsonObject();
		com.google.gson.JsonArray all = o.getAsJsonArray("trades"), some = new com.google.gson.JsonArray();
		for (int i = part; i < all.size(); i += of)
		{
			some.add(all.get(i));
		}
		o.add("trades", some);
		o.addProperty("accountId", hash);
		Files.write(p.root.resolve(file + ".json"), o.toString().getBytes(StandardCharsets.UTF_8));
		p.start();
		p.awaitUpgraded(file);
		settle(p);
		site.advance(60_000);
		settle(p);
		p.stop();
	}

	/**
	 * The site has a part of the trades as Main's and a part as Alt's. Those stay so, the player is asked for the rest, and one answer on
	 * one PC ends the question on both. That a trade came in as Alt's doesn't make the rest Alt's.
	 */
	@Test
	public void theSiteHasAPartOfBoth() throws Exception
	{
		for (String how : new String[]{"both ask", "the other one comes later", "the other one was told before"})
		{
			String m = h("7315"), z = h("7316");
			Pc a = pc("A"), b = pc("B");
			String name = a.seedFuzz(7_315, 40, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			forgetId(a, name);
			for (String f : new String[]{name, "Aaa Alt"})
			{
				Files.write(b.root.resolve(f + ".json"), Files.readAllBytes(a.root.resolve(f + ".json")));
			}
			boolean before = how.contains("before"), later = how.contains("later");
			if (before)
			{
				// the player said on B that they are Main's, and none of them is on the site yet: that stays true of the rest
				startWithBoth(b, m, name, z);
				rounds(3, LEASE_OVER_MS);
				assertEquals(how, "{Alt=ASK Main, Main=ASK Alt}", shares(b, m, z));
				b.net.failPushes = true;
				for (boolean off : new boolean[]{true, false})
				{
					b.rt.keepHere(z, off).join();
					settle(b);
					site.advance(LEASE_OVER_MS);
				}
				assertEquals(how, "{\"" + z + "\":\"false\"}", noted(b, m));
				b.net.failPushes = false;
				b.net.offline = true;
			}
			aPartOnTheSite(a, name, 0, 3, m);
			aPartOnTheSite(a, "Aaa Alt", 1, 3, z);
			site.advance(LEASE_OVER_MS);
			int its = fillsOf(z, m);
			assertTrue(how + " " + its, its > 0 && fillsOf(m, z) > 0);
			startWithBoth(a, m, name, z);
			if (!later && !before)
			{
				startWithBoth(b, m, name, z);
			}
			b.net.offline = before;
			rounds(6, LEASE_OVER_MS);
			if (!before)
			{
				assertEquals(how, "{Alt=ASK Main, Main=ASK Alt}", shares(a, m, z));
				a.rt.keepHere(z, true).join();
				rounds(6, LEASE_OVER_MS);
			}
			if (later)
			{
				startWithBoth(b, m, name, z);
			}
			b.net.offline = false;
			rounds(6, LEASE_OVER_MS);
			a.rt.keepHere(z, false).join();
			rounds(6, LEASE_OVER_MS);
			b.stop();
			b.restart();
			awaitTrue("opened", () -> b.rt.upgraded(m) && b.rt.upgraded(z));
			rounds(6, LEASE_OVER_MS);
			for (Pc p : new Pc[]{a, b})
			{
				System.out.println("[e2e] " + how + " " + p + ": Main's " + noted(p, m) + " Alt's " + noted(p, z) + ", there " + fillsOf(m, z) + " " + fillsOf(z, m) + ", was " + its);
				assertEquals(how + " " + p, "{Alt=SYNCED Main, Main=SYNCED Alt}", shares(p, m, z));
				assertEquals(how + " " + p, Collections.emptySet(), p.engine.status().getSending());
			}
			assertEquals(how + ": Alt has what it had, and what it did since", its + (before ? 2 : 4), fillsOf(z, m));
			assertEquals(how, new ArrayList<>(), new ArrayList<>(refusals));
			assertEquals(how, a.rt.read(() -> liveFills(a, m) + liveFills(a, z)).join() - sharedFills(a, m, z), fillsOf(m, z) + fillsOf(z, m));
			anotherUser();
		}
	}

	/** What a PC noted of the accounts that have trades of x too. */
	private static String noted(Pc p, String x)
	{
		return p.rt.read(() -> String.valueOf(p.rt.accountRuntime(x).store.state().section("sync").get("sharedWith"))).join();
	}

	/** Fills of trades that both have. */
	private static int sharedFills(Pc p, String m, String z)
	{
		Set<String> both = new TreeSet<>(p.localState(ids(m)).fills.keySet());
		both.retainAll(p.localState(ids(z)).fills.keySet());
		return both.size();
	}

	/**
	 * Main's upgrade failed, and Alt, whose file was a copy, has a result of 1.x that names no trades: whether it is one of Main's isn't
	 * known until Main's file is mended. It waits until then, without anything else waiting for it, and goes up by itself.
	 */
	@Test
	public void aResultWithoutTradesWaitsForTheFailedFile() throws Exception
	{
		for (String how : new String[]{"Main's file names it", "no file has an id", "a restart before it is mended", "a restart after it is mended"})
		{
			boolean named = how.contains("names it");
			String m = h("7317"), z = h("7318");
			Pc a = pc("A");
			String name = a.seedFuzz(7_317, 30, m);
			copiedFile(a, name, "Aaa Alt", z, 1_000);
			// 1.x has the order twice: with its figures, one of the results names no trades
			String buy = offerOf(UUID.randomUUID().toString(), 28_620, true, 10, 10, 1_000, 1_700_000_100_000L, 1);
			String sale = offerOf(UUID.randomUUID().toString(), 28_620, false, 10, 10, 1_222, 1_700_000_200_000L, 2);
			withItem(a, "Aaa Alt", 28_620, buy, buy, sale, sale);
			goesOn(a, "Aaa Alt", 2);
			goesOn(a, name, 2);
			Path file = a.root.resolve(name + ".json");
			if (!named)
			{
				forgetId(a, name);
			}
			byte[] whole = Files.readAllBytes(file);
			String cut = new String(whole, StandardCharsets.UTF_8);
			Files.write(file, (cut.substring(0, cut.length() * 9 / 10) + ",,," + (named ? "\"accountId\":\"" + m + "\"}" : "")).getBytes(StandardCharsets.UTF_8));
			a.net.offline = true;
			a.start();
			if (!named)
			{
				a.login(m, name);
				a.logout(m);
			}
			awaitTrue("failed", () -> a.rt.statuses().get(name + ".json") != null
				&& a.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.FAILED && a.rt.statuses().get(name + ".json").getAccountHash() != null);
			loginAndTrade(a, z, "Aaa Alt");
			assertTrue(a.rt.rebuild(z, MigrationMode.HYBRID, null, null).join() || a.rt.statusOf(z).getMode() == MigrationMode.HYBRID);
			assertEquals(how + ": here", 1, withoutTrades(a.localState(ids(z)), 10_000));
			a.net.offline = false;
			rounds(6, 60_000);
			assertEquals(how + ": it waits", 0, withoutTrades(siteState(ids(m)), 10_000));
			assertEquals(how + ": nothing else does", Collections.emptySet(), a.engine.status().getSending());
			assertTrue(how, fillsOf(z, m) >= 2);
			if (how.contains("before"))
			{
				a.stop();
				a.restart();
				awaitTrue("again", () -> a.rt.upgraded(z));
				rounds(3, 60_000);
				assertEquals(how + ": it still waits", 0, withoutTrades(siteState(ids(m)), 10_000));
			}
			Files.write(file, whole);
			site.advance(120_000);
			a.rt.retry(name + ".json");
			awaitTrue("upgraded", () -> a.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.MIGRATED);
			if (how.contains("after"))
			{
				a.stop();
				a.restart();
				awaitTrue("again", () -> a.rt.upgraded(z) && a.rt.upgraded(m));
			}
			rounds(6, 60_000);
			assertEquals(how + ": it went up by itself", 1, withoutTrades(siteState(ids(m)), 10_000));
			assertEquals(how, new ArrayList<>(), new ArrayList<>(refusals));
			anotherUser();
		}
	}

	/** Live results of this cost that name no trades. */
	private static int withoutTrades(State s, long cost)
	{
		return (int) s.live.values().stream().filter(x -> x.getCost() == cost && x.getInputs().isEmpty() && x.getOutputs().isEmpty()).count();
	}

	/** Three files, and one names its account: that one sends the trades, and the copies' rows don't ask for anything. */
	@Test
	public void twoCopies() throws Exception
	{
		String m = h("7211"), y = h("7212"), z = h("7213");
		Pc a = pc("A");
		String name = a.seedFuzz(7_210, 40, m);
		copiedFile(a, name, "Aaa Alt", y, 1_000);
		copiedFile(a, name, "Bbb Alt", z, 1_000);
		a.net.offline = true;
		a.start();
		loginAndTrade(a, m, name);
		loginAndTrade(a, y, "Aaa Alt");
		loginAndTrade(a, z, "Bbb Alt");
		a.net.offline = false;
		a.tick();
		a.rt.read(() -> null).join();
		assertFalse(shares(a, m, z), shares(a, m, z).contains("ASK"));
		rounds(8, 60_000);
		assertEquals(sorted("{Alt=SYNCED Main, " + y + "=SYNCED Main}"),
			sorted(shares(a, m, z)));
		assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
		assertEquals(a.rt.read(() -> liveFills(a, m)).join() + 4, siteState().fills.size());
	}

	private static String sorted(String shares)
	{
		return new TreeSet<>(Arrays.asList(shares.substring(1, shares.length() - 1).split(", "))).toString().replace('[', '{').replace(']', '}');
	}

	/** The one whose file is known by its name only goes off by itself. The player says it is that one's: the other off, this one on. */
	@Test
	public void thePlayerSaysWhoseTheFileIs() throws Exception
	{
		String x = h("7171"), y = h("7172");
		Pc a = pc("A");
		a.waitsForOthers = true;
		String name = a.seedFuzz(7_170, 40, x);
		copiedFile(a, name, "Aaa Copy", y, 1_000);
		forgetId(a, name);
		a.net.offline = true;
		a.start();
		a.awaitUpgraded("Aaa Copy");
		a.login(x, name);
		awaitTrue("opened", () -> a.rt.upgraded(x) && a.rt.upgraded(y));
		a.logout(x);
		a.net.offline = false;
		rounds(6, 60_000);
		assertTrue(a.rt.leftOut().contains(y));
		assertEquals("that is no answer", "{Main=ASK_OFF Alt}", shares(a, x, y));
		assertEquals(0, siteState().fills.size());
		a.rt.keepHere(x, true).join();
		settle();
		assertEquals(0, siteState().fills.size());
		a.rt.keepHere(y, false).join();
		rounds(6, 60_000);
		assertFalse(a.rt.leftOut().contains(y));
		assertEquals(a.rt.read(() -> liveFills(a, y)).join().intValue(), fillsOf(y, x));
		a.rt.keepHere(x, false).join();
		rounds(6, 60_000);
		assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
		assertEquals(0, fillsOf(x, y));
		assertEquals(Collections.emptySet(), a.engine.status().getSending());
	}

	/** An earlier version sent the copy first: the site has the trades as Alt's. That stays so, and Main's are not sent again and again. */
	@Test
	public void theSiteHasThemOfTheCopy() throws Exception
	{
		String m = h("7151"), z = h("7152");
		Pc a = pc("A");
		String name = a.seedFuzz(7_150, 40, m);
		copiedFile(a, name, "Aaa Alt", z, 3);
		Path main = a.root.resolve(name + ".json");
		byte[] was = Files.readAllBytes(main);
		Files.delete(main);
		a.start();
		a.login(z, "Aaa Alt");
		awaitTrue("opened", () -> a.rt.upgraded(z));
		a.flip(z, LOGS, 2, 900, 950);
		settle();
		int its = fillsOf(z, m);
		assertTrue(String.valueOf(its), its > 2);
		a.logout(z);
		Files.write(main, was);
		a.stop();
		a.restart();
		a.login(m, name);
		awaitTrue("opened", () -> a.rt.upgraded(m));
		a.flip(m, LOGS, 2, 900, 950);
		rounds(6, 60_000);
		assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
		assertEquals(its, fillsOf(z, m));
		assertEquals(a.rt.read(() -> liveFills(a, m)).join() - (its - 2), fillsOf(m, z));
		assertEquals(Collections.emptySet(), a.engine.status().getSending());
		assertEquals("{Main=SYNCED Alt}", shares(a, m, z));
		// deleted on this computer only: they are still Alt's there
		a.rt.deleteAccount(z, false).join();
		rounds(6, 60_000);
		assertEquals(new ArrayList<>(), new ArrayList<>(refusals));
		assertEquals(its, fillsOf(z, m));
	}

	private static int unsent(Pc p, String account)
	{
		return p.rt.read(() -> LedgerSync.unsentTrades(p.rt.accountRuntime(account))).join();
	}

	/** A synced character is renamed to a name that is switched off: that says nothing about the character. */
	@Test
	public void aSyncedAccountTakesASwitchedOffName() throws Exception
	{
		Pc a = pc("A");
		String was = h("7301"), is = h("7302");
		a.seedEmpty("Known", is);
		a.start();
		a.login(is, "Known");
		awaitTrue("opened", () -> a.rt.upgraded(is));
		settle();
		a.flip(is, WHIP, 2, 900, 950);
		settle();
		assertEquals(ids(is), siteState().accounts);
		a.logout(is);
		a.stop();
		a.seedFuzz(361, 3_000, h("7303"));
		String name = a.seedFuzz(419, 4_000, was);
		forgetId(a, name);
		a.characters.put(V2Runtime.nameKey(name), ids(was));
		a.restart();
		awaitTrue("known", () -> a.rt.statuses().get(name + ".json") != null && was.equals(a.rt.statuses().get(name + ".json").getAccountHash()));
		a.rt.keepHere(was, true).join();
		a.login(is, name);
		readsTheFiles(a);
		a.flip(is, WHIP, 2, 900, 950);
		rounds(6, 60_000);
		assertFalse(a.rt.leftOut().contains(is));
		assertTrue(siteState().fills.containsKey(a.lastTrade));
	}

	// ================================================================== scenarios

	/**
	 * A PC that starts signed out records as without sync (no follow mode: it writes its own results), while another PC
	 * writes the same account through sync. Then the user signs in on the first one: it goes local, follows from then on,
	 * uploads its facts, and the other PC keeps the lease. Every PC and the site end equal; the late PC's own results
	 * give way to the writer's (dropped, never pushed).
	 */
	@Test
	public void signedOutAtStartThenSignsIn() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(61, 30, h("6001"));
		b.seedEmpty(x, h("6001"));
		a.signedIn = false;
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		b.login(h("6001"), x);
		settle();
		assertTrue(b.engine.isWriter(h("6001")));

		// A plays signed out: nothing is sent, its ledger writes its results as without sync
		a.login(h("6001"), x);
		for (int round = 0; round < 3; round++)
		{
			a.flip(h("6001"), 4151, 2, 1_500_000 + round * 1000, 1_550_000 + round * 1000);
			b.flip(h("6001"), 561, 500, 120 + round, 131 + round);
			settle();
		}
		assertFalse("signed out: no follow mode", a.rt.engine().isSyncFollow());
		assertEquals("signed out: no request", 0, a.engine.counters()[0]);
		assertTrue("A journals its own results", a.localState(Collections.singleton(h("6001"))).live.size() > 0);

		// signs in: follow mode from now on, its facts go up, B (the lease holder) writes the results
		a.signedIn = true;
		settle();
		assertTrue(a.rt.engine().isSyncFollow());
		assertFalse("never two writers", a.engine.isWriter(h("6001")) && b.engine.isWriter(h("6001")));
		check("signed in after the start");

		// and plays on as a follower; then B leaves and A takes over
		a.flip(h("6001"), 4151, 1, 1_490_000, 1_530_000);
		settle();
		check("a trade on A after the sign-in");
		b.logout(h("6001"));
		b.stop();
		site.advance(130_000);
		settle();
		assertTrue("A writes once B released the lease", a.engine.isWriter(h("6001")));
		a.flip(h("6001"), 561, 100, 125, 133);
		settle();
		check("A writes");
	}

	/**
	 * A PC still on a build with sync v1 (2.0 betas only: no Plugin Hub release had it) pushes a trade over
	 * {@code /api/sync/v1/push}. The site stores it in the trades table the v2 pull reads, in the same rev sequence, with
	 * its v1 uuid as id: a 2.0 PC pulls it and holds the same facts. It comes without a fill (the site makes legacy fills
	 * only for site-only accounts), so on an account a 2.0 client writes it adds no transaction: the site, the writer and
	 * every other PC agree on that. Fake site only: the test server serves /api/sync/v2 alone.
	 */
	@Test
	public void aTradePushedBy1xReachesA2xPcThroughTheV2Pull() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(71, 20, h("7101"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		a.login(h("7101"), x);
		settle();
		check("uploaded");

		String id = UUID.randomUUID().toString();
		long at = site.now();
		TradeRecord v1 = TradeRecord.builder().id(id).account(h("7101")).itemId(4151).buy(true).slot(5).offerPrice(1_500_000L)
			.totalQty(2).filledQty(2).spent(3_000_000).state(TradeState.COMPLETE).createdAt(at - 60_000).updatedAt(at)
			.source("plugin").build();
		Assume.assumeTrue("this site can't take a sync v1 push (the test server serves /api/sync/v2 only)",
			site.v1Push(user, v1));
		settle();
		for (Pc p : Arrays.asList(a, b))
		{
			TradeRecord pulled = p.trade(h("7101"), id);
			assertTrue(p + " holds the trade 1.x pushed", pulled != null);
			assertEquals(p + ": the same facts", v1.getFilledQty(), pulled.getFilledQty());
			assertEquals(v1.getSpent(), pulled.getSpent());
			assertEquals(v1.getState(), pulled.getState());
			assertEquals(v1.getUpdatedAt(), pulled.getUpdatedAt());
			assertFalse(p + ": no fill came with it", p.localState(Collections.singleton(h("7101"))).fills.containsKey(id));
		}
		check("after the 1.x push");
	}

	/** A new player, or a new account: 1.x never saved a file for it. It syncs like any other, from its first offer on. */
	@Test
	public void anAccountThat1xNeverSaved() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		a.start();
		b.start();
		String x = h("1003");
		a.login(x, "Brand New");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		settle();
		a.flip(x, 4151, 2, 1_500_000, 1_560_000);
		settle();
		site.advance(LEASE_OVER_MS); // the account was unknown to the site when the lease was asked for
		settle();
		check("played");
		assertTrue("A writes it", a.engine.isWriter(x));
		State s = siteState();
		assertEquals(Collections.singleton(x), s.accounts);
		assertEquals("the buy and the sale", 2, s.fills.size());
		assertEquals("one flip", 1, s.live.size());
		assertEquals(Collections.singletonList("Brand New"), names(x));
		assertEquals(names(x), b.names(x));
		// it goes on after a restart, and there is one account record still
		a.logout(x);
		a.stop();
		a.restart();
		a.login(x, "Brand New");
		a.flip(x, 561, 100, 120, 130);
		settle();
		check("after a restart");
		assertEquals(4, siteState().fills.size());
		assertEquals("sent once", 1, a.net.accountRecords.get());
		// renamed
		a.logout(x);
		a.login(x, "Other Name");
		settle();
		stops(a, b);
		assertEquals(Arrays.asList("Brand New", "Other Name"), names(x));
		for (Pc p : pcs)
		{
			assertEquals(names(x), p.names(x));
		}
		assertEquals("sent once more", 2, a.net.accountRecords.get() + b.net.accountRecords.get());
	}

	/** Months of rounds, a login on both, and a restart: nothing is sent or written again. */
	private void stops(Pc... of) throws Exception
	{
		int sent = Arrays.stream(of).mapToInt(Pc::recordsTaken).sum();
		for (int i = 0; i < 5; i++)
		{
			site.advance(24 * 3_600_000L);
			for (Pc p : of)
			{
				p.rt.tickNow().join();
			}
			settle();
		}
		assertEquals("no account record is sent again", sent, Arrays.stream(of).mapToInt(Pc::recordsTaken).sum());
	}

	/** The account's names on the site. */
	private List<String> names(String account) throws Exception
	{
		List<String> out = new ArrayList<>();
		for (SyncWire.Remote r : site.transport(user).pull("osrs", 0, 10_000).getRecords())
		{
			if (r.getRecord() instanceof AccountRecord && ((AccountRecord) r.getRecord()).getId().equals(account))
			{
				((AccountRecord) r.getRecord()).getNames().forEach(n -> out.add(n.getName()));
			}
		}
		return out;
	}

	/** Played on two PCs before either signed in: one account, one name, every trade; also when both send their record at once. */
	@Test
	public void anAccountThat1xNeverSavedOnTwoPcs() throws Exception
	{
		for (boolean atOnce : new boolean[]{false, true})
		{
			Pc a = pc("A");
			Pc b = pc("B");
			String x = h(atOnce ? "1005" : "1004");
			for (Pc p : Arrays.asList(a, b))
			{
				p.signedIn = false;
				p.start();
				p.login(x, "Brand New");
				awaitTrue("opened", () -> p.rt.upgraded(x));
				p.flip(x, p == a ? 4151 : 561, 2, 1_500, 1_560);
				p.logout(x);
				site.advance(60_000);
			}
			settle();
			assertEquals("signed out: nothing is there", Collections.emptyList(), names(x));
			a.signedIn = true;
			b.signedIn = true;
			if (atOnce)
			{
				// B asked, and got nothing, just before A's record came
				b.net.beforePush = a::tick;
			}
			b.tick();
			settle();
			a.login(x, "Brand New");
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check("both signed in");
			assertEquals(4, siteState().fills.size());
			assertEquals(Collections.singletonList("Brand New"), names(x));
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(names(x), p.names(x));
			}
			assertTrue("at most once each", a.net.accountRecords.get() <= 1 && b.net.accountRecords.get() <= 1);
			stops(a, b);
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user += "-2";
		}
	}

	/** The site has the account already, renamed on the other PC: this PC's record, made later, takes nothing from it. */
	@Test
	public void anotherPcKnowsMoreOfTheAccount() throws Exception
	{
		for (int how = 0; how < 3; how++)
		{
			boolean from1x = how == 0;
			boolean atOnce = how == 2;
			Pc a = pc("A");
			Pc b = pc("B");
			String x = h("100" + (6 + how));
			String first = from1x ? a.seedFuzz(63, 20, x) : "First Name";
			b.signedIn = false;
			a.start();
			b.start();
			if (from1x)
			{
				a.awaitUpgraded(first);
			}
			a.login(x, first);
			awaitTrue("opened", () -> a.rt.upgraded(x));
			a.flip(x, 4151, 2, 1_500, 1_560);
			site.advance(60_000);
			a.logout(x);
			a.login(x, "Second Name");
			a.flip(x, 4151, 2, 1_500, 1_560);
			site.advance(60_000);
			b.login(x, "Second Name");
			awaitTrue("opened", () -> b.rt.upgraded(x));
			b.flip(x, 561, 2, 1_500, 1_560);
			site.advance(60_000);
			if (!atOnce)
			{
				settle();
				assertEquals(Arrays.asList(first, "Second Name"), names(x));
			}
			else
			{
				b.net.beforePush = a::tick;
			}
			b.signedIn = true;
			b.tick();
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check("B signed in");
			for (int round = 0; round < 2; round++)
			{
				assertEquals("round " + round, Arrays.asList(first, "Second Name"), names(x));
				for (Pc p : Arrays.asList(a, b))
				{
					assertEquals(p + ", round " + round, names(x), p.names(x));
				}
				stops(a, b);
				b.logout(x);
				b.stop();
				b.restart();
				b.login(x, "Second Name");
				settle();
			}
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user += "-2";
		}
	}

	/**
	 * What this PC recorded while another one had the lease, and closed before that ran out: its results go up after the next login,
	 * also when the engine saved its state in between.
	 */
	@Test
	public void closedBeforeTheLeaseWasFree() throws Exception
	{
		String x = h("1331");
		Pc a = pc("A");
		Pc b = pc("B");
		String name = a.seedFuzz(2_351, 30, x);
		a.start();
		a.awaitUpgraded(name);
		settle();
		b.start();
		settle();
		b.login(x, name);
		b.flip(x, 4151, 1, 1_500, 1_560);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("B writes");
		b.net.offline = true; // that computer was switched off: it gave nothing back
		b.stop();
		a.login(x, name);
		for (int i = 0; i < 3; i++)
		{
			a.flip(x, 4151, 1, 1_500, 1_560);
			settle(a);
		}
		a.logout(x);
		a.rt.tickNow().join(); // the engine's state is saved every few minutes
		assertEquals(Collections.singleton(x), a.rt.engine().waitingForWriter());
		a.stop();
		site.advance(LEASE_OVER_MS);
		a.restart();
		settle(a);
		site.advance(LEASE_OVER_MS);
		settle(a);
		check("closed and opened, without a login");
	}

	/**
	 * An account the player removed on osrs.cloud, and allowed again hours or days later: nothing but its record is sent meanwhile, now and
	 * then, and everything it has goes up once the site takes that.
	 */
	@Test
	public void aRemovedAccountIsAllowedAgain() throws Exception
	{
		String suffix = folderSuffix;
		for (String what : new String[]{"never sent", "sent before", "only pulled before"})
		{
			for (int hours : new int[]{1, 12, 60})
			{
				for (boolean restart : new boolean[]{false, true})
				{
					folderSuffix = String.valueOf(folderRun++);
					String when = what + ", removed for " + hours + " h" + (restart ? ", then restarted" : "");
					String x = h(NEW_FOLDER);
					String kept = "7" + x;
					Pc a = pc("A");
					String name = null;
					if (what.equals("only pulled before"))
					{
						Pc b = pc("B");
						b.start();
						b.login(x, "Gone " + x);
						awaitTrue("opened", () -> b.rt.upgraded(x));
						b.flip(x, 4151, 2, 1_500, 1_560);
						settle();
						site.advance(LEASE_OVER_MS);
						settle();
						b.logout(x);
						settle();
						b.stop();
						name = "Gone " + x;
					}
					else
					{
						name = a.seedFuzz(2_350 + folderRun, 30, x);
					}
					if (what.equals("never sent"))
					{
						a.net.removed.add(x);
					}
					a.start();
					a.login(x, name);
					awaitTrue("opened", () -> a.rt.upgraded(x));
					settle();
					a.net.removed.add(x);
					for (int i = 0; i < hours; i++)
					{
						if (i < 20)
						{
							a.flip(x, 4151, 1, 1_500, 1_560);
						}
						settle();
						site.advance(3_600_000);
						settle();
					}
					assertEquals(when, com.flippingutilities.v2.sync.SyncV2Status.AccountState.REMOVED, a.engine.status().getAccounts().get(x));
					assertEquals(when, 0, a.engine.status().getRefusedForGood());
					int tries = a.net.refusedRecords.get();
					assertTrue(when + ": " + tries + " tries", tries >= 1 && tries <= 2 + hours / 24);
					assertTrue(when + ": pushes refused " + a.net.refusedPushes, a.net.refusedPushes.get() <= tries + 2);
					if (hours == 12)
					{
						a.logout(x);
						a.login(kept, "Kept " + kept); // another one syncs on
						awaitTrue("opened", () -> a.rt.upgraded(kept));
						a.flip(kept, 561, 3, 200, 210);
						settle();
						assertTrue(when, siteState().accounts.contains(kept));
						a.logout(kept);
						a.login(x, name);
						settle();
					}
					if (hours == 60)
					{
						a.stop();
						a.restart(); // while it is removed still
						a.login(x, name);
						settle();
						assertEquals(when, com.flippingutilities.v2.sync.SyncV2Status.AccountState.REMOVED, a.engine.status().getAccounts().get(x));
						assertEquals("asked again at the start", tries + 1, a.net.refusedRecords.get());
					}

					a.net.removed.remove(x);
					if (restart)
					{
						a.stop();
						a.restart();
						a.login(x, name);
						settle();
						site.advance(LEASE_OVER_MS);
						settle();
					}
					for (int i = 0; i < (restart ? 0 : 25); i++)
					{
						site.advance(3_600_000);
						settle();
					}
					assertEquals(when, com.flippingutilities.v2.sync.SyncV2Status.AccountState.WRITER, a.engine.status().getAccounts().get(x));
					check(when);
					assertEquals(when, 0, a.engine.status().getRefusedForGood());
					a.flip(x, 4151, 1, 1_500, 1_560);
					settle();
					check(when + ", played on");
					sameOnANewPc(when + ", a new PC", a, x);
					startOver();
				}
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * Played and synced here, then deleted from the site's database by hand: no PC puts it back by itself, whatever happens to it here,
	 * and the other accounts sync on.
	 */
	@Test
	public void anAccountDeletedOnTheSiteByHand() throws Exception
	{
		Assume.assumeTrue("the test server can't delete", isFake());
		Pc a = pc("A");
		String gone = h("3175"), kept = h("3176");
		String name = a.seedFuzz(375, 30, gone), other = a.seedFuzz(376, 30, kept);
		a.start();
		a.awaitUpgraded(name);
		a.awaitUpgraded(other);
		a.login(gone, name);
		a.flip(gone, 561, 100, 120, 130);
		settle();
		Pc b = pc("B");
		b.start();
		settle();
		check("both are there");
		fake().delete(user, gone);
		assertEquals(Set.of(kept), siteState().accounts);
		for (int i = 0; i < 4; i++)
		{
			a.flip(gone, 561, 100, 120, 130);
			settle();
			site.advance(24 * 3_600_000L);
		}
		assertEquals("played on", Set.of(kept), siteState().accounts);
		a.logout(gone);
		a.login(gone, name + "2");
		settle();
		assertEquals("renamed", Set.of(kept), siteState().accounts);
		a.stop();
		a.restart();
		settle();
		site.advance(24 * 3_600_000L);
		a.login(gone, name + "2");
		a.flip(gone, 561, 100, 120, 130);
		settle();
		assertEquals("restarted", Set.of(kept), siteState().accounts);
		a.logout(gone);
		a.login(kept, other);
		a.flip(kept, 561, 100, 120, 130);
		String last = a.lastTrade;
		settle();
		assertTrue("the other one syncs on", siteState().fills.containsKey(last));
		assertEquals(Set.of(kept), siteState().accounts);
		assertEquals(com.flippingutilities.v2.sync.SyncV2Status.AccountState.VANISHED, a.engine.status().getAccounts().get(gone));
		a.engine.sendAgain(gone);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		assertEquals(Set.of(gone, kept), siteState().accounts);
		refusals.clear(); // the first push after it was deleted
		check("sent again");
		sameOnANewPc("a new PC", a, gone);
		// a rebuild, with its pull from the start, doesn't put it back either
		fake().delete(user, gone);
		a.logout(kept);
		a.login(gone, name + "2");
		a.flip(gone, 561, 100, 120, 130);
		settle();
		assertTrue(a.rt.rebuild(gone, MigrationMode.RECALC, null, null).join());
		settle();
		site.advance(24 * 3_600_000L);
		settle();
		assertEquals("rebuilt", Set.of(kept), siteState().accounts);
		// the first this PC does after it was deleted is to send a new record of the account
		for (String first : new String[]{"renamed", "rebuilt"})
		{
			a.engine.sendAgain(gone);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(Set.of(gone, kept), siteState().accounts);
			a.logout(gone);
			settle();
			fake().delete(user, gone);
			if (first.equals("rebuilt"))
			{
				assertTrue(a.rt.rebuild(gone, MigrationMode.RECALC, null, null).join());
			}
			a.login(gone, name + "3");
			settle();
			a.flip(gone, 561, 100, 120, 130);
			settle();
			assertEquals("first " + first, Set.of(kept), siteState().accounts);
		}
	}

	/** Pressed offline, or right before the client closes: it goes up at the next start. Also by a PC that has the account from the site only. */
	@Test
	public void sendAgainIsKeptOverARestart() throws Exception
	{
		Assume.assumeTrue("the test server can't delete", isFake());
		int id = 3_180;
		for (boolean pulled : new boolean[]{false, true})
		{
			for (boolean offline : new boolean[]{true, false})
			{
				String what = (pulled ? "from the site, " : "its own, ") + (offline ? "offline" : "closed at once");
				String x = h(String.valueOf(id++));
				Pc a = pc("A"), b = pc("B");
				String name = a.seedFuzz(id, 20, x);
				a.start();
				b.start();
				a.awaitUpgraded(name);
				a.login(x, name);
				a.flip(x, 561, 100, 120, 130);
				settle();
				a.logout(x);
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				Pc p = pulled ? b : a;
				(pulled ? a : b).stop();
				fake().delete(user, x);
				p.login(x, name);
				p.flip(x, 561, 100, 120, 130);
				settle();
				assertEquals(what, com.flippingutilities.v2.sync.SyncV2Status.AccountState.VANISHED, p.engine.status().getAccounts().get(x));
				p.net.offline = offline;
				p.engine.sendAgain(x);
				if (offline)
				{
					p.tick();
				}
				p.stop();
				p.net.offline = false;
				p.restart();
				settle();
				assertEquals(what, Set.of(x), siteState().accounts);
				site.advance(LEASE_OVER_MS);
				settle();
				if (!pulled)
				{
					refusals.clear();
					check(what);
				}
				p.stop();
				p.restart();
				long pushed = p.engine.counters()[1];
				settle();
				assertEquals(what + ": not once more", pushed, p.engine.counters()[1]);
				startOver();
			}
		}
	}

	/** A result of Alt in Main's journal, made while signed out, and Alt is gone on the site: it waits for Alt, and Main syncs on. */
	@Test
	public void anotherAccountsResultWaitsForThatAccount() throws Exception
	{
		int id = 3_500;
		for (boolean deleted : new boolean[]{false, true})
		{
			if (deleted && !isFake())
			{
				continue; // the test server can't delete
			}
			String what = deleted ? "deleted by hand" : "removed";
			linkedPcs(id += 10, true);
			other.stop();
			one.stop();
			one.signedIn = false;
			one.restart();
			awaitTrue("opened", () -> one.rt.upgraded(main) && one.rt.upgraded(alt));
			one.login(main, "Name " + main);
			one.offer(main, WHIP, true, 5, 900);
			String buy = one.lastTrade;
			site.advance(10_000);
			long before = site.now() - 1;
			one.logout(main);
			one.login(alt, "Name " + alt);
			one.offer(alt, WHIP, false, 2, 1_000);
			one.rt.engine().apply(main, moved(main, "f:" + buy + ":0", 2, alt, before), WHIP).join();
			one.logout(alt);
			one.stop();
			if (deleted)
			{
				fake().delete(user, alt);
			}
			else
			{
				one.net.removed.add(alt);
			}
			one.signedIn = true;
			one.restart();
			one.login(main, "Name " + main);
			int pushes = one.net.routes.getOrDefault("push", 0);
			rounds(60, 20_000);
			assertTrue(what + ": comes to rest", one.net.routes.getOrDefault("push", 0) - pushes < 10);
			one.flip(main, 561, 10, 100, 110);
			String last = one.lastTrade;
			rounds(4, 20_000);
			assertTrue(what + ": Main syncs on", siteState().fills.containsKey(last));
			assertEquals(what, com.flippingutilities.v2.sync.SyncV2Status.AccountState.WRITER, one.engine.status().getAccounts().get(main));
			assertEquals(what, "", siteResults(alt));
			one.net.removed.remove(alt);
			one.engine.sendAgain(alt);
			rounds(6, 20_000);
			assertEquals(what, "FLIP 160", siteResults(alt));
			refusals.clear();
			if (!deleted) // (what the other PC recorded of Alt only that one can send again)
			{
				linkedAgree(what);
			}
			startOver();
		}
	}

	/**
	 * The same, and Main was played on the other PC since, and may be still: then this PC no longer writes the journal Alt's result is in.
	 * Once the site has Alt again, the result is there soon, or never when the move was taken back meanwhile.
	 */
	@Test
	public void anotherAccountsResultWhileMainIsPlayedElsewhere() throws Exception
	{
		int id = 3_540;
		StringBuilder bad = new StringBuilder();
		for (int n = 0; n < 4; n++)
		{
			boolean undone = n % 2 == 1, still = n < 2;
			String what = (undone ? "taken back" : "moved") + (still ? "" : ", nobody plays Main now");
			linkedPcs(id += 10, true);
			other.stop();
			one.stop();
			one.signedIn = false;
			one.restart();
			awaitTrue("opened", () -> one.rt.upgraded(main) && one.rt.upgraded(alt));
			one.login(main, "Name " + main);
			one.offer(main, WHIP, true, 5, 900);
			String buy = one.lastTrade;
			site.advance(10_000);
			long before = site.now() - 1;
			one.logout(main);
			one.login(alt, "Name " + alt);
			one.offer(alt, WHIP, false, 2, 1_000);
			DecisionRecord move = moved(main, "f:" + buy + ":0", 2, alt, before);
			one.rt.engine().apply(main, move, WHIP).join();
			one.logout(alt);
			one.stop();
			one.net.removed.add(alt);
			other.net.removed.add(alt);
			one.signedIn = true;
			one.restart();
			one.login(main, "Name " + main);
			rounds(3, 20_000);
			if (undone)
			{
				one.rt.engine().apply(main, move.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), WHIP).join();
				settle();
			}
			one.logout(main);
			settle();
			site.advance(LEASE_OVER_MS);
			other.restart();
			other.login(main, "Name " + main);
			other.offer(main, WHIP, true, 1, 905);
			rounds(3, LEASE_OVER_MS);
			if (!still)
			{
				other.logout(main);
				settle();
				other.stop();
				rounds(2, LEASE_OVER_MS);
			}
			one.net.removed.remove(alt);
			other.net.removed.remove(alt);
			one.engine.sendAgain(alt);
			rounds(6, 20_000);
			rounds(4, LEASE_OVER_MS);
			String there = undone ? "" : "FLIP 160";
			if (!there.equals(siteResults(alt)))
			{
				bad.append(what).append(": ").append(siteResults(alt)).append("; ");
				startOver();
				continue;
			}
			one.stop();
			other.stop();
			one.restart();
			other.restart();
			rounds(4, LEASE_OVER_MS);
			if (!there.equals(siteResults(alt)))
			{
				bad.append(what).append(", both restarted: ").append(siteResults(alt)).append("; ");
			}
			else
			{
				refusals.clear();
				linkedAgree(what);
			}
			startOver();
		}
		assertEquals("", bad.toString());
	}

	/**
	 * Units moved to Alt, which is then removed on the site and deleted on this PC: nothing here hears when the site takes Alt again. Main's
	 * line about it is tried once a day and at a start, and goes up once the site has Alt.
	 */
	@Test
	public void theOtherAccountIsRemovedAndNotOnThisPc() throws Exception
	{
		linkedPcs(3_600, true);
		one.login(main, "Name " + main);
		one.offer(main, WHIP, true, 5, 900);
		String buy = one.lastTrade;
		site.advance(10_000);
		long before = site.now() - 1;
		one.logout(main);
		one.login(alt, "Name " + alt);
		one.offer(alt, WHIP, false, 2, 1_000);
		one.logout(alt);
		rounds(4, 20_000);
		other.stop();
		one.stop();
		one.signedIn = false;
		one.restart();
		awaitTrue("opened", () -> one.rt.upgraded(main) && one.rt.upgraded(alt));
		one.rt.engine().apply(main, moved(main, "f:" + buy + ":0", 2, alt, before), WHIP).join();
		one.rt.deleteAccount(alt, false).join();
		one.stop();
		one.net.removed.add(alt);
		other.net.removed.add(alt);
		one.signedIn = true;
		for (int start = 0; start < 2; start++)
		{
			one.restart();
			one.login(main, "Name " + main);
			int pushes = one.net.routes.getOrDefault("push", 0);
			for (int i = 0; i < 240; i++)
			{
				one.tick();
				one.rt.read(() -> null).join();
				site.advance(5_000);
			}
			assertTrue("start " + start + ": " + (one.net.routes.getOrDefault("push", 0) - pushes) + " pushes in 20 minutes",
				one.net.routes.getOrDefault("push", 0) - pushes < 10);
			one.flip(main, 561, 10, 100, 110);
			String last = one.lastTrade;
			rounds(4, 20_000);
			assertTrue("Main syncs on", siteState().fills.containsKey(last));
			one.logout(main);
			settle();
			if (start == 0)
			{
				one.stop();
			}
		}
		int pushes = one.net.routes.getOrDefault("push", 0);
		rounds(100, 30 * 60_000);
		assertTrue("once a day", one.net.routes.getOrDefault("push", 0) - pushes <= 4);
		assertEquals("", siteResults(alt));
		one.net.removed.remove(alt);
		other.net.removed.remove(alt);
		rounds(60, 30 * 60_000);
		// the moved units are there, so the PC that has Alt makes the result of them
		other.restart();
		other.login(alt, "Name " + alt);
		rounds(6, 20_000);
		assertEquals("FLIP 160", siteResults(alt));
	}

	/** The only sale is deleted offline, and the account rebuilt: it has no result left that says so, yet the site has to hear of it without a login. */
	@Test
	public void theLastSaleIsDeletedOfflineAndTheAccountRebuilt() throws Exception
	{
		String suffix = folderSuffix;
		for (boolean second : new boolean[]{false, true})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER);
			Pc a = pc("A");
			a.seedEmpty("Last", x);
			a.start();
			a.awaitUpgraded("Last");
			a.login(x, "Last");
			a.flip(x, 1333, 10, 9_000, 9_700);
			String sold = a.lastTrade;
			a.logout(x);
			settle();
			if (second)
			{
				pc("B").start();
				settle();
			}
			site.advance(LEASE_OVER_MS);
			settle();
			check("sold");
			assertEquals(1, siteState().live.size());
			a.net.offline = true;
			site.advance(60_000);
			a.rt.engine().apply(x, decision(x, DecisionOp.DELETE_TRADE).tradeId(sold).build(), 1333).join();
			assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			settle();
			site.advance(LEASE_OVER_MS);
			a.net.offline = false;
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(Collections.emptyMap(), siteState().liveJson);
			check("deleted");
			sameOnANewPc("a new PC", a, x);
			assertEquals(Collections.emptySet(), a.rt.engine().waitingForWriter());
			anotherUser();
		}
		folderSuffix = suffix;
	}

	/**
	 * The site lost its data, which isn't a delete: everything goes up again. Also when the session that heard of it sent nothing, and for
	 * an account that wasn't open then.
	 */
	@Test
	public void theSiteLostItsData() throws Exception
	{
		Assume.assumeTrue("the test server can't forget", isFake());
		String suffix = folderSuffix;
		for (String how : new String[]{"at once", "the first session sends nothing", "one account isn't open"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), y = h("8" + NEW_FOLDER + folderSuffix);
			Pc a = pc("A");
			String name = a.seedFuzz(2_400 + folderRun, 25, x), other = a.seedFuzz(2_450 + folderRun, 25, y);
			a.start();
			a.awaitUpgraded(name);
			a.awaitUpgraded(other);
			a.login(x, name);
			a.flip(x, 4151, 1, 1_500, 1_560);
			settle();
			check(how);
			a.stop();
			fake().forget(user);
			a.net.failPushes = how.contains("sends nothing");
			a.restart();
			settle();
			if (how.contains("sends nothing"))
			{
				assertEquals(Set.of(), siteState().accounts);
				a.stop();
				a.net.failPushes = false;
				a.restart();
				settle();
			}
			if (how.contains("isn't open"))
			{
				// as if it had been away (a rebuild, a restore) while the others were put back: it still says that the site has it
				fake().delete(user, y);
				a.rt.read(() -> a.rt.accountRuntime(y).store.state().section(LedgerSync.SECTION)).join().addProperty(LedgerSync.REGISTERED, true);
				a.logout(x);
				a.login(y, other);
				a.flip(y, 4151, 1, 1_500, 1_560);
				settle();
				a.logout(y);
				refusals.clear(); // the first push heard of it
			}
			a.login(x, name);
			a.flip(x, 4151, 1, 1_500, 1_560);
			for (int i = 0; i < 3; i++)
			{
				settle();
				site.advance(3_600_000);
			}
			assertEquals(how, Set.of(x, y), siteState().accounts);
			check(how + ", all of it is back");
			startOver();
		}
		folderSuffix = suffix;
	}

	/** "Send again": nothing waits for the daily try, and of an account the site has already nothing counts twice. */
	@Test
	public void everythingIsSentAgain() throws Exception
	{
		String x = h("1341");
		Pc a = pc("A");
		String name = a.seedFuzz(2_352, 30, x);
		a.net.removed.add(x);
		a.start();
		a.login(x, name);
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		settle();
		site.advance(3 * 3_600_000);
		settle();
		a.engine.sendAgain(x);
		settle();
		assertEquals("still removed", com.flippingutilities.v2.sync.SyncV2Status.AccountState.REMOVED, a.engine.status().getAccounts().get(x));
		assertEquals(2, a.net.refusedRecords.get());
		a.net.removed.remove(x);
		settle();
		assertEquals("the site isn't asked again before a day is over", 0, siteState().fills.size());
		a.engine.sendAgain(x);
		settle();
		check("allowed again");
		assertTrue(siteState().fills.size() > 20);
		for (int i = 0; i < 2; i++)
		{
			a.flip(x, 4151, 2, 1_500, 1_560);
			a.engine.sendAgain(x);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check("sent once more " + i);
		}
		sameOnANewPc("a new PC", a, x);
	}

	/** Its record doesn't bring an account back: not one the site removed, and not on a PC where it was deleted. */
	@Test
	public void aDeletedAccountStaysDeleted() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("1009");
		String y = h("1010");
		a.start();
		b.start();
		b.net.removed.add(y);
		for (String hash : Arrays.asList(x, y))
		{
			b.login(hash, "Name " + hash);
			awaitTrue("opened", () -> b.rt.upgraded(hash));
			b.flip(hash, 4151, 2, 1_500, 1_560);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			b.logout(hash);
		}
		for (int i = 0; i < 30; i++)
		{
			site.advance(3_600_000);
			settle();
		}
		assertEquals("only the other one is there", Collections.singleton(x), siteState().accounts);
		int sent = b.net.accountRecords.get();
		assertTrue(sent + " tries in 30 hours, one of them of the other account", sent <= 3);
		stops(b);
		// deleted on A, and played on here
		a.rt.deleteAccount(x, false).join();
		b.login(x, "Name " + x);
		b.flip(x, 561, 2, 1_500, 1_560);
		settle();
		a.rt.tickNow().join();
		settle();
		assertEquals(4, b.localState(Collections.singleton(x)).fills.size());
		notHere(a, x);
		stops(a, b);
		a.stop();
		a.restart();
		settle();
		notHere(a, x);
	}

	/** The same for one with a history from 1.x, whose file stays. */
	@Test
	public void aDeletedAccountFrom1xStaysDeleted() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("1218");
		String name = a.seedFuzz(75, 20, x);
		b.seedEmpty(name, x);
		a.start();
		b.start();
		a.awaitUpgraded(name);
		b.awaitUpgraded(name);
		a.login(x, name);
		settle();
		a.logout(x);
		settle();
		a.rt.deleteAccount(x, false).join();
		b.login(x, name);
		b.flip(x, 561, 2, 1_500, 1_560);
		settle();
		notHere(a, x);
		a.stop();
		a.restart();
		settle();
		notHere(a, x);
		assertTrue(Files.exists(a.root.resolve(name + ".json")));
	}

	/** B plays the account that A has too: new trades in two months, and a sale both know is deleted. */
	private String linesWaitFor(Pc a, Pc b, String id) throws Exception
	{
		String x = h(id);
		a.start();
		b.start();
		a.login(x, "One");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		a.flip(x, 554, 100, 5, 6);
		settle();
		a.logout(x);
		settle();
		site.advance(LEASE_OVER_MS);
		b.login(x, "One");
		alone(b);
		b.flip(x, 561, 2, 1_500, 1_560);
		// a void names a result only: what A knows of that is all there is to find its account by
		TradeRecord sale = b.rt.recentTrades(x, 0).join().stream().filter(t -> t.getItemId() == 554 && !t.isBuy()).findFirst().get();
		b.rt.engine().append(x, Collections.singletonList(sale.toBuilder().deleted(true).modifiedAt(site.now()).build())).join();
		alone(b);
		site.advance(20L * 24 * 3_600_000L); // the next month
		b.flip(x, 562, 2, 1_500, 1_560);
		alone(b);
		return x;
	}

	private void alone(Pc p)
	{
		for (int i = 0; i < 6; i++)
		{
			p.tick();
		}
	}

	private void anotherUser() throws Exception
	{
		for (Pc p : pcs)
		{
			p.dispose();
		}
		pcs.clear();
		user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
		run = String.valueOf(100_000_000 + new Random().nextInt(800_000_000));
	}

	private void sameOnANewPc(String when, Pc a, String x) throws Exception
	{
		Pc c = pc("new");
		c.start();
		settle(c);
		assertEquals(when, "", lineDiff(c.view(Collections.singleton(x)), a.view(Collections.singleton(x))));
	}

	/** Like RuneLite's exit: 2.0 closes while a page of the site's lines is on its way in. They come at the next start, all of them. */
	@Test
	public void closedWhileLinesArrive() throws Exception
	{
		int n = 0;
		for (String when : new String[]{"before the look", "before the journal"})
		{
			for (String what : new String[]{"it was played elsewhere", "the first pull", "its folder is new"})
			{
				String msg = what + ", closed " + when;
				Pc a = pc("A");
				Pc b = pc("B");
				String x;
				int[] page = {0};
				if (what.equals("the first pull"))
				{
					Pc other = pc("C");
					x = linesWaitFor(other, b, String.valueOf(1260 + n++));
					other.stop();
					a.net.pageLimit = 8;
					a.start();
					page[0] = -1;
				}
				else
				{
					x = linesWaitFor(a, b, String.valueOf(1260 + n++));
				}
				if (what.equals("its folder is new"))
				{
					Path file = a.root.resolve("b.jsonl");
					a.rt.backupTo(x, Filepath.Unchecked.getRooted(file)).join();
					a.rt.restoreFrom(x, Filepath.Unchecked.getRooted(file)).join();
					a.net.pageLimit = 8;
					page[0] = -1;
				}
				Thread[] closer = {null};
				Runnable close = () ->
				{
					if (closer[0] != null || ++page[0] < 1)
					{
						return;
					}
					// the ledger thread is busy for a moment: the close waits behind that, and the page behind the close
					a.rt.read(() ->
					{
						Thread.sleep(600);
						return null;
					});
					closer[0] = new Thread(() -> a.rt.close(20_000), "exit hook");
					closer[0].start();
					try
					{
						Thread.sleep(250);
					}
					catch (InterruptedException e)
					{
						throw new IllegalStateException(e);
					}
				};
				if (when.equals("before the look"))
				{
					a.net.afterPull = close;
				}
				else
				{
					a.ledger.beforeJournalForTest = close;
				}
				try
				{
					a.tick();
				}
				catch (RuntimeException e)
				{
					// 2.0 is closed: the harness's own look at the end of a tick fails
				}
				assertTrue(msg, closer[0] != null);
				closer[0].join();
				a.down = true;
				a.net.afterPull = null;
				a.net.pageLimit = Integer.MAX_VALUE;
				a.restart();
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				check(msg);
				sameOnANewPc(msg, a, x);
				anotherUser();
			}
		}
	}

	/** The disk fails once while lines are written, before any, after the first month's or after all: the next round has them all, once. */
	@Test
	public void aWriteFailsWhileLinesArrive() throws Exception
	{
		int n = 0;
		for (String when : new String[]{"nothing is written", "one month is written", "all of it is written"})
		{
			Pc a = pc("A");
			Pc b = pc("B");
			String x = linesWaitFor(a, b, String.valueOf(1270 + n++));
			int[] failed = {0};
			Runnable write = () ->
			{
				if (++failed[0] == 1)
				{
					throw new IllegalStateException("disk full (test)");
				}
			};
			if (when.equals("nothing is written"))
			{
				a.ledger.beforeJournalForTest = write;
			}
			else
			{
				a.rt.ledgerStore().onJournaled((hash, lines) ->
				{
					// one write per month they arrived in (the real site has its own clock: there all of them are one)
					if (failed[0] == 0 && (!when.equals("all of it is written")
						|| lines.stream().anyMatch(s -> s.getItems().length > 0 && s.getItems()[0] == 562)))
					{
						write.run();
					}
					a.rt.noteBuys(hash, lines);
				});
			}
			a.tick();
			assertEquals(when, 1, failed[0]);
			settle();
			check(when);
			sameOnANewPc(when, a, x); // without a restart: also what it has in memory
			a.login(x, "One");
			a.flip(x, 562, 1, 1_500, 1_560);
			settle();
			check(when + ", played on");
			anotherUser();
		}
	}

	/** Nothing of the account is on this PC but what was put aside, and nothing shows it. */
	private void notHere(Pc p, String account)
	{
		p.rt.read(() -> null).join();
		assertFalse(p.rt.upgraded(account));
		assertFalse("no folder is made for it", Files.exists(p.root.resolve("accounts").resolve(account)));
		assertFalse(p.rt.read(p.rt::upgradedAccounts).join().contains(account));
	}

	/**
	 * Deleted while its lines arrive from another PC: before they are looked at, or before they are journaled. It stays deleted, and
	 * is whole again when it is brought back, or logs in here.
	 */
	@Test
	public void deletedWhileItsLinesArrive() throws Exception
	{
		int n = 0;
		for (String when : new String[]{"before the look", "before the journal", "while a push is answered"})
		{
			for (boolean login : new boolean[]{false, true})
			{
				String what = when + (login ? ", then a login" : ", then brought back");
				Pc a = pc("A");
				Pc b = pc("B");
				String x = h(String.valueOf(1220 + n++));
				a.start();
				b.start();
				a.login(x, "One");
				awaitTrue("opened", () -> a.rt.upgraded(x));
				a.flip(x, 4151, 2, 1_500, 1_560);
				settle();
				a.logout(x);
				settle();
				b.login(x, "One");
				b.flip(x, 561, 2, 1_500, 1_560);
				String[] key = {null};
				Runnable delete = () ->
				{
					if (key[0] == null)
					{
						key[0] = a.rt.deleteAccount(x, false).join();
					}
				};
				if (when.equals("before the look"))
				{
					a.net.afterPull = delete;
				}
				else if (when.equals("before the journal"))
				{
					a.ledger.beforeJournalForTest = delete;
				}
				else
				{
					a.login(x, "One");
					a.offer(x, 554, true, 5, 100);
					a.logout(x);
					a.net.afterPush = delete;
				}
				settle();
				assertTrue(what, key[0] != null);
				a.net.afterPull = null;
				a.net.afterPush = null;
				a.ledger.beforeJournalForTest = null;
				notHere(a, x);
				b.flip(x, 561, 2, 1_500, 1_560);
				settle();
				stops(a, b);
				notHere(a, x);
				a.stop();
				a.restart();
				settle();
				notHere(a, x);
				if (login)
				{
					a.login(x, "One");
					awaitTrue("opened", () -> a.rt.upgraded(x));
				}
				else
				{
					a.rt.bringBack(key[0]).join();
				}
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				check(what);
				assertTrue(what, a.rt.upgraded(x));
				assertEquals(what, siteState().fills, a.localState(Collections.singleton(x)).fills);
				assertEquals(what, Collections.singletonList("One"), names(x));
				for (Pc p : pcs)
				{
					p.dispose();
				}
				pcs.clear();
				user += "-2";
			}
		}
	}

	/** An earlier build of 2.0 made the account without a record: it gets one at the start, with the name it had then. */
	@Test
	public void anAccountAnEarlierBuildMade() throws Exception
	{
		Pc a = pc("A");
		String x = h("1011");
		a.signedIn = false;
		a.start();
		a.login(x, "Beta Name");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		a.logout(x);
		a.stop();
		int removed = 0;
		try (java.util.stream.Stream<Path> files = Files.walk(a.root.resolve("accounts").resolve(x)))
		{
			for (Path f : files.filter(p -> p.toString().endsWith(".jsonl")).collect(java.util.stream.Collectors.toList()))
			{
				List<String> lines = Files.readAllLines(f);
				List<String> kept = new ArrayList<>(lines);
				kept.removeIf(l -> l.contains("\"k\":\"acct\""));
				removed += lines.size() - kept.size();
				Files.write(f, (String.join("\n", kept) + "\n").getBytes(StandardCharsets.UTF_8));
			}
		}
		assertEquals(1, removed);
		site.advance(24 * 3_600_000L);
		a.signedIn = true;
		a.restart();
		settle();
		assertEquals(Collections.singletonList("Beta Name"), names(x));
		assertEquals("its trades are up, without a login", 2, siteState().fills.size());
		stops(a);
		a.stop();
		a.restart();
		settle();
		assertEquals(1, a.net.accountRecords.get());
		assertEquals(Collections.singletonList("Beta Name"), a.names(x));
	}

	/** A new PC has nothing of its own: the accounts sync brings are shown once they are there, not first after a restart. */
	@Test
	public void aNewPcShowsTheHistoryAtOnce() throws Exception
	{
		String account = h("9701");
		Pc a = pc("A");
		String x = a.seedFuzz(97, 20, account);
		a.start();
		a.awaitUpgraded(x);
		a.login(account, x);
		settle();
		a.flip(account, 2434, 20, 8_300, 8_650);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		Pc b = pc("B");
		b.start();
		settle();
		check("pulled");
		shows("pulled", b, account, x);
		a.logout(account);
		settle();
		b.login(account, x);
		settle();
		b.flip(account, 2434, 10, 8_300, 8_650);
		settle();
		check("played there");
		shows("played there", b, account, x);
		b.stop();
		b.restart();
		settle();
		shows("restarted", b, account, x);
	}

	private void shows(String when, Pc p, String account, String name) throws Exception
	{
		AccountDirectory names = new AccountDirectory(() -> p.rt);
		com.flippingutilities.v2.ui.model.DataSource data = new LedgerDataSource(() -> p.rt, names, i -> null);
		long end = System.currentTimeMillis() + 5_000; // the names are read when they are asked for
		while (!name.equals(names.displayName(account)) && System.currentTimeMillis() < end)
		{
			Thread.sleep(20);
		}
		assertEquals(when, name, names.displayName(account));
		assertTrue(when + ": its history is shown", p.rt.upgraded(account));
		assertEquals(when, Collections.singletonList(name), data.data(com.flippingutilities.v2.ui.model.AccountScope.ALL).getRecorded().stream()
			.map(com.flippingutilities.v2.ui.model.AccountRef::getDisplayName).collect(java.util.stream.Collectors.toList()));
	}

	// ------------------------------------------------------------------ names

	/** Account lines in this PC's journal of the account that it wrote itself. */
	private static int recordsWritten(Pc p, String account)
	{
		return p.rt.read(() ->
		{
			int[] n = {0};
			p.rt.profile().account(account).loadAll(en ->
			{
				if (en.getRecord() instanceof AccountRecord && !en.isRemote())
				{
					n[0]++;
				}
			});
			return n[0];
		}).join();
	}

	/** The login records of other clients are looked at every 2 s: three times that. */
	private void looksAtLogins(Pc... of) throws Exception
	{
		long until = System.currentTimeMillis() + 6_500;
		while (System.currentTimeMillis() < until)
		{
			Thread.sleep(500);
			settle(of);
		}
	}

	private static String shown(Pc p, String account)
	{
		return p.rt.read(p.rt::names).join().get(account);
	}

	/** Its login record stays, with the old name: it doesn't come back in the client that starts next, whatever it does. */
	@Test
	public void aCrashedClientsLoginNamesNothing() throws Exception
	{
		for (boolean from1x : new boolean[]{false, true})
		{
			Pc a = pc("A");
			String x = h(from1x ? "1202" : "1201");
			String old = from1x ? a.seedFuzz(71, 10, x) : "Old Name";
			a.start();
			if (from1x)
			{
				a.awaitUpgraded(old);
			}
			a.login(x, old);
			awaitTrue("opened", () -> a.rt.upgraded(x));
			a.flip(x, 4151, 2, 1_500, 1_560);
			settle();
			a.crash();
			site.advance(60_000);
			a.restart();
			a.login(x, "New Name");
			settle();
			int lines = recordsWritten(a, x);
			int sent = a.net.accountRecords.get();
			looksAtLogins(a);
			assertEquals(Arrays.asList(old, "New Name"), a.names(x));
			assertEquals(a.names(x), names(x));
			assertEquals(lines, recordsWritten(a, x));
			assertEquals(sent, a.net.accountRecords.get());
			// and in one that only shows the login screen
			a.logout(x);
			a.stop();
			a.restart();
			looksAtLogins(a);
			assertEquals(Arrays.asList(old, "New Name"), a.names(x));
			assertEquals(sent, a.net.accountRecords.get());
		}
	}

	/** Renamed on the other PC meanwhile: the crashed client's login doesn't take the new name back there. */
	@Test
	public void aCrashedClientsLoginAndARenameElsewhere() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("1203");
		a.start();
		b.start();
		a.login(x, "Old Name");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		settle();
		a.crash();
		site.advance(LEASE_OVER_MS);
		b.login(x, "New Name");
		b.flip(x, 561, 2, 1_500, 1_560);
		settle(b);
		assertEquals(Arrays.asList("Old Name", "New Name"), names(x));
		a.restart(); // nobody logs in here
		looksAtLogins(a, b);
		assertEquals(Arrays.asList("Old Name", "New Name"), names(x));
		assertEquals(names(x), a.names(x));
		assertEquals("New Name", shown(a, x));
	}

	/** Two clients of one profile that run, one of them with a login from before the rename: each login counts once, at its time. */
	@Test
	public void twoClientsSeeDifferentNames() throws Exception
	{
		Pc a = pc("A");
		String x = h("1204");
		a.start();
		Pc c = pcOn(a);
		c.start();
		assertFalse(c.rt.isWriter());
		c.login(x, "Old Name");
		awaitTrue("the writer saw the login", () -> a.names(x).size() == 1);
		c.offer(x, 4151, true, 2, 1_500);
		site.advance(60_000);
		a.login(x, "New Name"); // c's connection is gone, and it doesn't know
		looksAtLogins(a, c);
		assertEquals(Arrays.asList("Old Name", "New Name"), a.names(x));
		assertEquals(2, recordsWritten(a, x));
		// renamed back, seen by the client that doesn't write
		a.logout(x);
		site.advance(60_000);
		c.logout(x);
		c.login(x, "Old Name");
		looksAtLogins(a, c);
		assertEquals(Arrays.asList("Old Name", "New Name", "Old Name"), a.names(x));
		assertEquals(3, recordsWritten(a, x));
		// and once more, seen by the writer, while c stands there
		site.advance(60_000);
		a.login(x, "New Name");
		looksAtLogins(a, c);
		site.advance(24 * 3_600_000L);
		a.rt.tickNow().join();
		assertEquals(Arrays.asList("Old Name", "New Name", "Old Name", "New Name"), a.names(x));
		assertEquals(4, recordsWritten(a, x));
		assertEquals(a.names(x), names(x));
	}

	/** The name comes later than the first look at the account's record: it goes up in the same session. Then a second client renames. */
	@Test
	public void theNameComesLater() throws Exception
	{
		Pc a = pc("A");
		String x = h("1205");
		a.start();
		a.login(x, null);
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		a.rt.tickNow().join();
		settle();
		assertEquals(0, recordsWritten(a, x));
		assertEquals(Collections.emptyList(), names(x));
		site.advance(60_000);
		a.logout(x);
		a.login(x, "One");
		settle();
		assertEquals(Collections.singletonList("One"), names(x));
		assertEquals("its earlier trades are up", 2, siteState().fills.size());
		a.logout(x);
		site.advance(60_000);
		Pc c = pcOn(a);
		c.start();
		c.login(x, "Two");
		awaitTrue("the writer saw the login", () -> a.names(x).size() == 2);
		c.flip(x, 561, 2, 1_500, 1_560);
		looksAtLogins(a, c);
		a.rt.tickNow().join();
		assertEquals(2, recordsWritten(a, x));
		assertEquals(Arrays.asList("One", "Two"), names(x));
		assertEquals(2, a.net.accountRecords.get());
		c.logout(x);
	}

	/** The writer stops before it knew the name; the client that takes over does, and sends the account at once. */
	@Test
	public void aTakeoverNamesTheAccount() throws Exception
	{
		Pc a = pc("A");
		String x = h("1206");
		a.start();
		a.login(x, null);
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		settle();
		Pc c = pcOn(a);
		c.start();
		settle();
		a.crash();
		c.login(x, "One");
		c.rt.tickNow().join();
		awaitTrue("c writes", c.rt::isWriter);
		site.advance(LEASE_OVER_MS);
		settle();
		assertEquals(Collections.singletonList("One"), names(x));
		assertEquals("its earlier trades are up", 2, siteState().fills.size());
		assertEquals(1, c.net.accountRecords.get());
	}

	/** What each PC calls the account: the name its record has now, wherever that came from. */
	@Test
	public void theNameShownFollowsTheRecord() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		Pc c = pc("C");
		String x = h("1207");
		a.start();
		b.start();
		c.start();
		a.login(x, "One");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		b.login(x, "One"); // before anything was pulled there
		awaitTrue("opened", () -> b.rt.upgraded(x));
		b.logout(x);
		settle();
		assertEquals("One", shown(c, x));
		a.logout(x);
		site.advance(60_000);
		a.login(x, "Two");
		settle();
		for (Pc p : pcs)
		{
			assertEquals(p + "", "Two", shown(p, x));
			assertEquals(p + "", "Two", p.rt.statusOf(x).getDisplayName());
		}
		b.stop();
		b.restart();
		assertEquals("after a restart", "Two", shown(b, x));
	}

	/** Killed right after the name was journaled, before the account's state was: the state follows. */
	@Test
	public void aCrashAfterTheRecord() throws Exception
	{
		Pc a = pc("A");
		String x = h("1208");
		a.start();
		a.login(x, "One");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		a.logout(x);
		Path state = a.root.resolve("accounts").resolve(x).resolve("account.json");
		JsonObject was = new JsonParser().parse(new String(Files.readAllBytes(state), StandardCharsets.UTF_8)).getAsJsonObject();
		site.advance(60_000);
		a.login(x, "Two");
		a.logout(x);
		a.crash();
		JsonObject now = new JsonParser().parse(new String(Files.readAllBytes(state), StandardCharsets.UTF_8)).getAsJsonObject();
		assertFalse(was.get("acct").equals(now.get("acct")));
		now.add("acct", was.get("acct"));
		Files.write(state, now.toString().getBytes(StandardCharsets.UTF_8));
		a.restart();
		assertEquals("Two", shown(a, x));
		a.login(x, "Two");
		settle();
		assertEquals(2, recordsWritten(a, x));
		assertEquals(Arrays.asList("One", "Two"), names(x));
	}

	/** The first PC to sign in has the old name only, and the other one renamed the account: both names stay, in their order. */
	@Test
	public void theOldNameArrivesLate() throws Exception
	{
		for (boolean atOnce : new boolean[]{false, true})
		{
			Pc a = pc("A");
			Pc b = pc("B");
			String x = h(atOnce ? "1210" : "1209");
			b.signedIn = false;
			a.start();
			b.start();
			for (Pc p : Arrays.asList(a, b))
			{
				p.login(x, "First Name");
				awaitTrue("opened", () -> p.rt.upgraded(x));
				p.flip(x, p == a ? 4151 : 561, 2, 1_500, 1_560);
				p.logout(x);
				site.advance(60_000);
			}
			a.login(x, "Second Name");
			if (!atOnce)
			{
				settle();
			}
			else
			{
				b.net.beforePush = a::tick;
			}
			b.signedIn = true;
			b.tick();
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check("B signed in");
			assertEquals(Arrays.asList("First Name", "Second Name"), names(x));
			assertEquals(names(x), b.names(x));
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user += "-2";
		}
	}

	/** Deleted here and brought back, then renamed before the next round: no name twice, none lost. */
	@Test
	public void broughtBackAndRenamed() throws Exception
	{
		Pc a = pc("A");
		String x = h("1211");
		a.start();
		a.login(x, "One");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		settle();
		a.logout(x);
		String key = a.rt.deleteAccount(x, false).join();
		a.rt.bringBack(key).join();
		site.advance(60_000);
		a.login(x, "Two");
		settle();
		stops(a);
		check("back");
		assertEquals(Arrays.asList("One", "Two"), names(x));
		assertEquals(2, recordsWritten(a, x));
	}

	/**
	 * Renamed twice, each time seen by one PC while neither synced: the later record counts, so the name in between isn't among the
	 * earlier ones (a known limit). Every PC and the site agree, and nothing goes back and forth.
	 */
	@Test
	public void renamedTwiceApart() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("1212");
		a.start();
		b.start();
		a.login(x, "One");
		awaitTrue("opened", () -> a.rt.upgraded(x));
		a.flip(x, 4151, 2, 1_500, 1_560);
		settle();
		a.logout(x);
		b.signedIn = false;
		site.advance(60_000);
		a.login(x, "Two");
		settle();
		a.logout(x);
		site.advance(60_000);
		a.signedIn = false;
		b.login(x, "Three");
		b.flip(x, 561, 2, 1_500, 1_560);
		b.logout(x);
		a.signedIn = true;
		b.signedIn = true;
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		stops(a, b);
		assertEquals("Three", names(x).get(names(x).size() - 1));
		assertEquals(names(x), a.names(x));
		assertEquals(names(x), b.names(x));
		assertEquals("Three", shown(a, x));
	}

	/** Two PCs, each playing its own account at the same time: each writes its account and follows the other's. */
	@Test
	public void twoPcsDifferentAccountsAtOnce() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(11, 30, h("1001"));
		String y = b.seedFuzz(12, 30, h("1002"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(y);
		a.login(h("1001"), x);
		b.login(h("1002"), y);
		settle();
		check("upgraded and uploaded");
		assertTrue(a.engine.isWriter(h("1001")) && !a.engine.isWriter(h("1002")));
		assertTrue(b.engine.isWriter(h("1002")) && !b.engine.isWriter(h("1001")));

		for (int round = 0; round < 6; round++)
		{
			a.flip(h("1001"), 4151 + round % 2, 5, 1_500_000 + round * 1000, 1_560_000 + round * 1000);
			b.flip(h("1002"), 561, 1000, 120 + round, 130 + round);
			a.tick();
			b.tick();
			site.advance(5_000);
		}
		settle();
		check("both played at once");
	}

	/**
	 * Both PCs logged into the same account (lease contention): one holds the lease and writes the results, the other's
	 * offers go up as facts and come back as the writer's results.
	 */
	@Test
	public void twoPcsSameAccountLeaseContention() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(21, 30, h("2001"));
		b.seedEmpty(x, h("2001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("2001"), x);
		b.login(h("2001"), x);
		settle();
		check("both logged in");
		assertTrue("exactly one writer", a.engine.isWriter(h("2001")) ^ b.engine.isWriter(h("2001")));

		for (int round = 0; round < 8; round++)
		{
			Pc p = round % 2 == 0 ? a : b;
			Pc q = p == a ? b : a;
			// a buy here, its sale on the other PC
			long[] buy = p.offer(h("2001"), 4151, true, 4, 1_500_000 + round * 500);
			q.tick();
			p.tick();
			q.offer(h("2001"), 4151, false, 4, 1_540_000 + round * 500);
			q.tick();
			p.tick();
			assertFalse("never two writers", a.engine.isWriter(h("2001")) && b.engine.isWriter(h("2001")));
			site.advance(10_000);
			assertTrue(buy[0] > 0);
		}
		settle();
		check("contended");
	}

	/** The account is played on one PC, then the other, back and forth: the lease follows the player. */
	@Test
	public void switchingBackAndForth() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(31, 30, h("3001"));
		b.seedEmpty(x, h("3001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		for (int turn = 0; turn < 4; turn++)
		{
			Pc p = turn % 2 == 0 ? a : b;
			Pc q = p == a ? b : a;
			p.login(h("3001"), x);
			settle();
			assertTrue("turn " + turn + ": the player writes", p.engine.isWriter(h("3001")));
			assertFalse(q.engine.isWriter(h("3001")));
			p.flip(h("3001"), 12934, 100, 140 + turn, 150 + turn);
			p.offer(h("3001"), 2434, true, 50, 8_400 + turn * 10);
			p.tick();
			p.logout(h("3001"));
			settle();
			check("after turn " + turn);
			site.advance(60_000);
		}
	}

	/**
	 * The lease holder crashes with work it never pushed; the other PC takes over once the lease expires, then the
	 * crashed PC comes back: nothing lost, nothing counted twice.
	 */
	@Test
	public void crashOfTheLeaseHolderAndTakeover() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(41, 30, h("4001"));
		b.seedEmpty(x, h("4001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("4001"), x);
		b.login(h("4001"), x);
		settle();
		assertTrue(a.engine.isWriter(h("4001")));
		a.flip(h("4001"), 4151, 3, 1_500_000, 1_550_000);
		a.tick();
		// unpushed: a buy and its sale, and a sale of older stock
		a.flip(h("4001"), 12934, 200, 140, 152);
		a.offer(h("4001"), 2434, false, 10, 8_700);
		a.crash();
		b.offer(h("4001"), 12934, true, 300, 139);
		b.tick();
		assertFalse("the lease isn't expired yet", b.engine.isWriter(h("4001")));
		site.advance(LEASE_OVER_MS);
		settle();
		assertTrue("B took over", b.engine.isWriter(h("4001")));
		b.offer(h("4001"), 12934, false, 300, 150);
		settle();
		check("after the takeover");

		a.restart();
		a.login(h("4001"), x);
		settle();
		check("the crashed PC is back");
		assertFalse(a.engine.isWriter(h("4001")) && b.engine.isWriter(h("4001")));
	}

	/**
	 * A PC offline for a long time: it goes local (it writes its account itself), then reconnects. While the other PC
	 * held the lease, what it derived offline is dropped and its offers are matched by the writer; once nobody else
	 * holds it, it takes the lease and uploads what it derived.
	 */
	@Test
	public void offlineForLongThenReconnect() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(51, 30, h("5001"));
		b.seedEmpty(x, h("5001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("5001"), x);
		b.login(h("5001"), x);
		settle();
		// the lease stays with A; B goes offline and trades for 20 minutes
		b.net.offline = true;
		for (int i = 0; i < 4; i++)
		{
			b.flip(h("5001"), 4151, 2, 1_500_000 + i * 100, 1_530_000 + i * 100);
			a.flip(h("5001"), 561, 500, 118 + i, 125 + i);
			a.tick();
			b.tick();
			site.advance(5 * 60_000);
		}
		b.tick();
		assertTrue("offline long: local mode", b.engine.isLocal());
		b.net.offline = false;
		settle();
		check("B back while A held the lease");

		// now A stops playing it; B goes offline again and trades alone
		a.logout(h("5001"));
		settle();
		b.net.offline = true;
		for (int i = 0; i < 3; i++)
		{
			b.flip(h("5001"), 12934, 150, 141 + i, 149 + i);
			b.tick();
			site.advance(5 * 60_000);
		}
		b.offer(h("5001"), 2434, true, 40, 8_350);
		b.tick();
		assertTrue(b.engine.isLocal());
		b.net.offline = false;
		settle();
		assertTrue("B writes it now", b.engine.isWriter(h("5001")));
		check("B back alone");
	}

	/**
	 * B's sale goes up while A holds the lease, so the site refuses its result and B leaves it to A. A gives the lease back before it
	 * pulls the sale, and leaves the result to whoever made the sale. The site gets it once, whoever is still there: B asks for the
	 * lease, and otherwise the next PC that plays the account writes it. It never got it before.
	 */
	@Test
	public void aResultRefusedWhileTheLeaseIsGivenBack() throws Exception
	{
		int n = 45_100;
		for (String then : new String[]{"both stay", "A goes on playing", "B closes, A plays", "B closes, a new PC plays", "B is back a week later",
			"B is killed, back a week later", "A deletes the sale", "A deletes the sale, B closes, A plays", "A sells it again elsewhere"})
		{
			Pc a = pc("A" + n), b = pc("B" + n);
			String x = h(String.valueOf(n)), name = "GivenBack" + n++;
			a.seedEmpty(name, x);
			b.seedEmpty(name, x);
			a.start();
			b.start();
			a.awaitUpgraded(name);
			b.awaitUpgraded(name);
			for (Pc p : new Pc[]{a, b})
			{
				p.login(x, name);
				p.flip(x, 561, 100, 118, 125);
				settle();
				p.logout(x);
				settle();
			}
			check(then + ": both played it");

			b.login(x, name);
			b.tick();
			b.tick();
			assertTrue(then + ": B writes", b.engine.isWriter(x));
			b.net.offline = true;
			b.flip(x, 4151, 3, 1_500_000, 1_560_000);
			String sale = b.lastTrade;
			b.logout(x);
			site.advance(FakeSyncServer.TTL_MS + 60_000); // (its lease runs out)
			a.login(x, name);
			a.tick();
			a.flip(x, 561, 50, 119, 126); // (B only drops a result once it has seen what A wrote)
			a.tick();
			assertTrue(then + ": A writes", a.engine.isWriter(x));
			long dropped = b.ledger.dropped();
			b.net.offline = false;
			for (int i = 0; i < 6 && b.ledger.dropped() == dropped; i++)
			{
				b.tick();
			}
			assertTrue(then + ": B left the result to A", b.ledger.dropped() > dropped);
			assertEquals(then + ": the site has the sale", (Long) 3L, siteState().fills.get(sale));
			assertEquals(then, 0, results(sale, false));
			if (then.equals("A goes on playing"))
			{
				b.net.routes.clear();
				for (int i = 0; i < 360; i++)
				{
					if (i == 120)
					{
						// at its own pace B asks until A saw the sale and B saw the result
						assertTrue(then + ": " + b.net.routes, b.net.routes.getOrDefault("lease", 0) <= 5);
						b.net.routes.clear();
					}
					a.engine.tick();
					b.engine.tick();
					site.advance(5_000);
				}
				assertEquals(then + ": B stops asking " + b.net.routes, 0, (int) b.net.routes.getOrDefault("lease", 0));
				assertTrue(then + ": A keeps the lease", a.engine.isWriter(x));
			}
			else
			{
				a.logout(x);
				a.tick();
				a.tick();
				assertFalse(then + ": A gave the lease back", a.engine.isWriter(x));
				assertEquals(then + ": and leaves it to B", 0, results(sale, false));
			}
			if (then.contains("B closes"))
			{
				b.net.offline = then.contains("new PC"); // also without its last push
				b.stop();
			}
			else if (then.contains("B is"))
			{
				b.net.offline = true;
				if (then.contains("killed"))
				{
					b.crash();
				}
				else
				{
					b.stop();
				}
				rounds(4, 70_000);
				site.advance(7L * 86_400_000L);
				rounds(4, 70_000);
				assertEquals(then + ": nobody plays it, so nobody writes it", 0, results(sale, false));
				b.net.offline = false;
				b.restart();
			}
			boolean gone = then.contains("deletes");
			if (gone)
			{
				a.rt.engine().apply(x, decision(x, DecisionOp.DELETE_TRADE).tradeId(sale).build(), 4151).join();
			}
			if (then.contains("elsewhere"))
			{
				a.login(x, name);
				a.flip(x, 4151, 3, 1_400_000, 1_570_000);
				a.logout(x);
			}
			if (then.contains("A plays") || then.contains("new PC"))
			{
				Pc c = a;
				if (then.contains("new PC"))
				{
					a.stop();
					c = pc("C" + n);
					c.start();
					settle();
				}
				c.login(x, name);
				settle();
				c.logout(x);
			}
			rounds(4, 70_000);
			check(then);
			assertEquals(then + ": the sale's results on the site", gone ? 0 : 1, results(sale, false));
			assertTrue(then + ": written once", results(sale, true) <= 1);
			for (Pc p : new Pc[]{a, b})
			{
				assertTrue(then + ": nothing waits on " + p, p.down || p.ledger.needsWriter().isEmpty());
			}
			sameOnANewPc(then, pcs.stream().filter(p -> !p.down).findFirst().get(), x);
			startOver();
		}
	}

	/** The results the site has of a sale, also the voided ones if asked. */
	private int results(String sale, boolean voided) throws Exception
	{
		Map<String, TransactionRecord> all = new TreeMap<>();
		for (SyncWire.Remote r : site.transport(user).pull("osrs", 0, 10_000).getRecords())
		{
			if (r.getRecord() instanceof TransactionRecord)
			{
				all.put(((TransactionRecord) r.getRecord()).getId(), (TransactionRecord) r.getRecord());
			}
		}
		return (int) (voided ? all : siteState().live).values().stream()
			.filter(t -> t.getOutputs().stream().anyMatch(l -> l.getRef().equals("f:" + sale + ":0") || l.getRef().equals("f:" + sale + ":1"))).count();
	}

	/**
	 * A fresh PC that never played an account only follows it, whatever happens: sync unreachable for long (local mode),
	 * a pull of the history another PC left on the site without its results (the site matcher's, or a writer that never
	 * got to push them), a restart, local mode again, a reconnect. It never asks for that account's lease and never pushes
	 * a derived line of it. The account it did play offline still writes and uploads its results (beta: a PC that never
	 * logged in took the lease of a site-only account and pushed 50k transactions for it).
	 */
	@Test
	public void aPcNeverLeasesAnAccountItNeverPlayed() throws Exception
	{
		Pc a = pc("A");
		String x = a.seedFuzz(171, 30, h("17001"));
		a.start();
		a.awaitUpgraded(x);
		// A pushes the account's facts, then its results never make it (the site holds facts only: what this PC derives
		// from them is "missing" there, like a site-only account the site matcher derives otherwise)
		a.net.failDerivedPushes = true;
		a.login(h("17001"), x);
		for (int i = 0; i < 10 && siteState().fills.isEmpty(); i++)
		{
			a.tick();
		}
		a.crash();
		assertFalse("the site has the facts", siteState().fills.isEmpty());
		assertTrue("and none of the results", siteState().live.isEmpty());
		site.advance(LEASE_OVER_MS); // A's lease expired: nobody holds it

		// a fresh PC, the site unreachable for long: local mode. It plays an account of its own meanwhile.
		Pc c = pc("C");
		c.seedEmpty("Mine", h("17002"));
		c.net.offline = true;
		c.start();
		c.awaitUpgraded("Mine");
		c.tick();
		site.advance(LEASE_OVER_MS);
		c.tick();
		assertTrue("offline long: local mode", c.engine.isLocal());
		c.login(h("17002"), "Mine");
		c.flip(h("17002"), 4151, 2, 1_500_000, 1_530_000);
		c.tick();
		c.logout(h("17002"));

		// back online: it pulls A's history, and uploads what it played offline
		c.net.offline = false;
		settle(c);
		assertTrue("C has A's account", c.rt.ledgerStore().accounts().contains(h("17001")));
		assertFalse("C follows A's account", c.engine.isWriter(h("17001")));
		assertTrue("C's own account was leased", c.net.leaseAsks.contains(h("17002")));
		assertTrue("C's own results went up", c.net.derivedPushed.contains(h("17002")));
		assertFalse("no lease asked for A's account after the pull", c.net.leaseAsks.contains(h("17001")));
		assertFalse("nothing derived of A's account pushed after the pull", c.net.derivedPushed.contains(h("17001")));

		// the site unreachable for long again: local mode, the pulled history waiting for its writer
		c.net.offline = true;
		c.tick();
		site.advance(LEASE_OVER_MS);
		c.tick();
		assertTrue(c.engine.isLocal());
		assertFalse("local mode doesn't write an account this PC never played", c.rt.engine().writes(h("17001")));
		assertTrue("it writes the one it played", c.rt.engine().writes(h("17002")));
		c.offer(h("17002"), 561, true, 100, 120);
		c.offer(h("17002"), 561, false, 100, 130);
		c.tick();

		// reconnect, then a restart (the pulled history reopened): still no lease and no push for A's account; what C
		// played offline goes up
		int ownBefore = c.net.derivedPushedCount(h("17002"));
		c.net.offline = false;
		settle(c);
		c.stop();
		c.restart();
		settle(c);
		assertFalse("never a lease of A's account: " + c.net.leaseAsks, c.net.leaseAsks.contains(h("17001")));
		assertFalse("never a derived line of A's account pushed", c.net.derivedPushed.contains(h("17001")));
		assertTrue("C's offline flip went up", c.net.derivedPushedCount(h("17002")) > ownBefore);
		assertTrue("C writes its own account after the reconnect", c.ledger.playedHere(h("17002")));
		assertFalse(c.ledger.playedHere(h("17001")));
		assertEquals("lease refusals " + leaseRefusals, Collections.emptyList(), new ArrayList<>(leaseRefusals));
	}

	/**
	 * A brand-new PC pulls the whole history of a large account (Novitas against the real site, TakinaInoue against
	 * the fake one): time, requests and peak memory are reported.
	 */
	@Test
	public void brandNewPcPullsTheFullHistory() throws Exception
	{
		String name = System.getenv("SYNC_V2_PULL_CORPUS") != null ? System.getenv("SYNC_V2_PULL_CORPUS")
			: "real".equals(kind) ? "Novitas" : "TakinaInoue";
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve(name + ".json")));
		Pc a = pc("A");
		a.copyCorpus(name);
		a.start();
		// WP1: upgraded without asking in the recommended mode; the file waits for its account's login
		a.awaitWaiting(name);
		a.login(h("6001"), name);
		a.awaitUpgraded(name);
		HoldProbe upHold = new HoldProbe(a);
		long t0 = System.nanoTime();
		settle();
		long upload = (System.nanoTime() - t0) / 1_000_000;
		upHold.close();
		long[] up = a.engine.counters();

		Pc c = pc("C");
		c.start();
		System.gc();
		long base = heapUsed();
		resetPeaks();
		HoldProbe downHold = new HoldProbe(c);
		t0 = System.nanoTime();
		settle(c);
		long pull = (System.nanoTime() - t0) / 1_000_000;
		downHold.close();
		long peak = heapPeak();
		long[] down = c.engine.counters();
		System.out.printf("[e2e %s] %s: upload %d ms (%d requests, %d records pushed); new PC pull %d ms, %d requests,"
				+ " %d records, heap peak %d MB (%d MB over the baseline, whole JVM)%n", kind, name, upload, up[0], up[1], pull,
			down[0], down[2], peak >> 20, (peak - base) >> 20);
		System.out.printf("[e2e %s] %s: the site takes %s for a push, %s for a pull%n", kind, name, times(a.net.pushMs), times(c.net.pullMs));
		System.out.printf("[e2e %s] %s: what a trade waits for the ledger thread: upload %s; pull %s%n", kind, name, upHold, downHold);
		settle();
		check("the new PC has the history");
	}

	private static String times(List<Long> ms)
	{
		List<Long> x = new ArrayList<>(ms);
		Collections.sort(x);
		return x.isEmpty() ? "nothing" : x.get(x.size() / 2) + " ms (longest " + x.get(x.size() - 1) + " of " + x.size() + ")";
	}

	/** A large account restored, then deleted and opened again: each pulls the whole history once. Time, requests and memory. */
	@Test
	public void aLargeHistoryIsPulledAgain() throws Exception
	{
		String name = System.getenv("SYNC_V2_PULL_CORPUS") != null ? System.getenv("SYNC_V2_PULL_CORPUS") : "TakinaInoue";
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve(name + ".json")));
		Pc a = pc("A");
		a.waitsForOthers = true;
		a.copyCorpus(name, String.format("%08x", random.nextInt()));
		a.start();
		a.awaitWaiting(name);
		a.login(h("6201"), name);
		a.awaitUpgraded(name);
		settle();
		Files.deleteIfExists(a.root.resolve(name + ".json")); // a restore imports it again: not what is measured here
		Filepath file = Filepath.Unchecked.getRooted(a.root).joinSegment("mine.jsonl");
		a.rt.backupTo(h("6201"), file).join();
		a.flip(h("6201"), 12934, 100, 140, 150);
		settle();
		check("uploaded");
		int pages = (int) (siteLines(a) / 5000) + 1;
		for (String what : new String[]{"restored", "deleted, opened again"})
		{
			System.gc();
			long base = heapUsed();
			resetPeaks();
			long[] before = a.engine.counters();
			HoldProbe hold = new HoldProbe(a);
			long t0 = System.nanoTime();
			if (what.equals("restored"))
			{
				a.rt.restoreFrom(h("6201"), file).join();
			}
			else
			{
				a.logout(h("6201"));
				a.rt.deleteAccount(h("6201"), true).join();
				a.login(h("6201"), name);
			}
			long folder = (System.nanoTime() - t0) / 1_000_000;
			t0 = System.nanoTime();
			a.tick();
			long round = (System.nanoTime() - t0) / 1_000_000;
			settle();
			long all = (System.nanoTime() - t0) / 1_000_000;
			hold.close();
			long[] after = a.engine.counters();
			System.out.printf("[e2e %s] %s %s: folder %d ms, first round %d ms, in step after %d ms; %d requests, %d records, %d pushed,"
					+ " heap peak %d MB over the baseline; a trade waits: %s%n", kind, name, what, folder, round, all, after[0] - before[0],
				after[2] - before[2], after[1] - before[1], (heapPeak() - base) >> 20, hold);
			check(what);
			assertTrue("once: " + (after[2] - before[2]) + " records", after[2] - before[2] < siteLines(a) + 1000);
			assertTrue("requests " + (after[0] - before[0]), after[0] - before[0] < pages + 40);
		}
	}

	/** Lines the site has of the user's. */
	private long siteLines(Pc a) throws Exception
	{
		long n = 0;
		for (long at = 0; ; )
		{
			SyncWire.PullPage p = a.net.inner.pull("osrs", at, 5000);
			n += p.getRecords().size();
			at = p.getCursor();
			if (!p.isHasMore())
			{
				return n;
			}
		}
	}

	/**
	 * First upload from a 1.x user who kept 1.x's numbers (hybrid upgrade: results before the cutover are frozen v1
	 * results), then another PC whose 1.x file is empty, and a brand-new one: all show the same numbers.
	 */
	@Test
	public void firstUploadFromA1xUserWithFrozenResults() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve("TakinaInoue.json")));
		Pc a = pc("A");
		a.copyCorpus("TakinaInoue");
		// a sale 1.x pairs with a later, cheaper buy: a large gap, so the upgrade keeps the past (WP1, V2RuntimeTest)
		RuntimeFixture.addV1Offer(a.root.resolve("TakinaInoue.json"), run + "-gap-s", 0, false, 1000, 1_000_000, 1_500_000_000_000L);
		RuntimeFixture.addV1Offer(a.root.resolve("TakinaInoue.json"), run + "-gap-b", 0, true, 1000, 500_000, 1_500_000_100_000L);
		a.start();
		MigrationStatus s = a.await("TakinaInoue.json", st -> st.getState() == MigrationStatus.State.WAITING);
		assertEquals("the recommended mode for a large gap", MigrationMode.HYBRID, s.getMode());
		a.login(h("7001"), "TakinaInoue");
		s = a.awaitUpgraded("TakinaInoue");
		assertEquals(MigrationMode.HYBRID, s.getMode());
		long v1 = s.getV1AllTime();
		assertEquals(v1, s.getV2AllTime());

		// B upgrades its empty 1.x file later: its account record is newer and has no cutover
		site.advance(60_000);
		Pc b = pc("B");
		b.seedEmpty("TakinaInoue", h("7001"));
		b.start();
		b.awaitUpgraded("TakinaInoue");
		settle();
		Pc c = pc("C");
		c.start();
		settle();
		check("uploaded with its frozen results");
		long legacy = siteState().live.values().stream().filter(t -> t.getMethod() == Method.LEGACY).count();
		assertTrue("frozen v1 results on the site: " + legacy, legacy > 0);
		for (Pc p : Arrays.asList(a, b, c))
		{
			assertEquals(p + " shows 1.x's all-time profit", v1,
				p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(h("7001"))).join().getTotal().getProfit());
		}
		// and the freeze holds on the PC whose 1.x file was empty
		b.login(h("7001"), "TakinaInoue");
		b.flip(h("7001"), 4151, 1, 1_400_000, 1_450_000);
		settle();
		check("after a trade on B");
	}

	/** Choices made on one PC (deletes, an Unresolved answer, undo) reach the other, whichever PC writes. */
	@Test
	public void userChoicesReachTheOtherPc() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(81, 20, h("8001"));
		b.seedEmpty(x, h("8001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("8001"), x);
		settle();
		assertTrue(a.engine.isWriter(h("8001")));
		String buy = a.offer(h("8001"), 4151, true, 10, 1_500_000)[1] == 0 ? null : a.lastTrade;
		a.offer(h("8001"), 4151, false, 4, 1_560_000);
		String sale = a.lastTrade;
		a.offer(h("8001"), 12934, true, 500, 140);
		settle();
		check("trades in");

		// B (not the writer) deletes the sale: the writer voids its flip and matches again
		DecisionRecord del = decision(h("8001"), DecisionOp.DELETE_TRADE).tradeId(sale).build();
		b.rt.engine().apply(h("8001"), del, 4151).join();
		settle();
		check("B deleted a sale");
		assertTrue(siteState().live.values().stream().noneMatch(t -> t.getOutputs().stream().anyMatch(l -> l.getRef().contains(sale))));

		// A undoes it
		site.advance(1_000);
		a.rt.engine().apply(h("8001"), del.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), 4151).join();
		settle();
		check("A undid it");

		// the same from the item page of B, and brought back later on A
		TradeEdits onB = new TradeEdits(() -> b.rt, () -> java.time.ZoneOffset.UTC);
		com.flippingutilities.v2.ui.model.TradeChoice pulled = null;
		for (TransactionRecord t : b.rt.engine().itemHistory(h("8001"), 4151).join().getTransactions())
		{
			for (com.flippingutilities.v2.ui.model.TradeChoice c : onB.choices(Collections.singleton(h("8001")), 4151, t.getId()))
			{
				pulled = c.getKey().endsWith(sale) ? c : pulled;
			}
		}
		assertTrue("B can delete A's trade", pulled != null && onB.preview(4151, pulled.getKey()) != null);
		assertTrue(onB.apply(4151, pulled.getKey()).isOk());
		settle();
		check("B deleted it from the item page");
		assertTrue(siteState().live.values().stream().noneMatch(t -> t.getOutputs().stream().anyMatch(l -> l.getRef().contains(sale))));
		TradeEdits onA = new TradeEdits(() -> a.rt, () -> java.time.ZoneOffset.UTC);
		assertTrue(onA.bringBack(4151, TradeEdits.DELETED + h("8001") + ":" + sale).isOk());
		settle();
		check("A brought it back");
		assertTrue(siteState().live.values().stream().anyMatch(t -> t.getOutputs().stream().anyMatch(l -> l.getRef().contains(sale))));

		// B answers Unresolved: the 500 bought are kept (moved to personal)
		Ledger.OpenUnits lot = null;
		LedgerPosition p = b.rt.snapshot().position(h("8001"), 12934);
		if (p != null)
		{
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				lot = u;
			}
		}
		assertTrue("B sees the open lot", lot != null);
		DecisionRecord move = Guesses.move(h("8001"), 12934, lot.ref, lot.from, lot.to, Pool.PERSONAL, site.now()).toBuilder()
			.id(UUID.randomUUID().toString()).type(DecisionType.EDIT).origin(Origin.USER).build();
		b.rt.engine().apply(h("8001"), move, 12934).join();
		settle();
		check("B moved units to personal");

		// A deletes the buy; then B logs in and plays (the lease moves to B)
		a.rt.engine().apply(h("8001"), decision(h("8001"), DecisionOp.DELETE_TRADE).tradeId(buy).build(), 4151).join();
		a.logout(h("8001"));
		settle();
		b.login(h("8001"), x);
		b.flip(h("8001"), 561, 1000, 119, 127);
		settle();
		check("A deleted a buy, B plays");
	}

	// ------------------------------------------------------------------ accounts that don't log in, or stay here

	/** The file as an older 1.x wrote it: it doesn't say whose it is. */
	private static void forgetId(Pc p, String name) throws IOException
	{
		Path f = p.root.resolve(name + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static Set<String> ids(String... of)
	{
		return new TreeSet<>(Arrays.asList(of));
	}

	/** As the osrs.cloud page lists them: "name=on", "name=off", "name=?" for a file whose account isn't known. */
	private static Set<String> listed(Pc p)
	{
		Set<String> out = new TreeSet<>();
		p.rt.synced().forEach(s -> out.add(s.getName() + "=" + (s.getHash() == null ? "?" : s.isLeftOut() ? "off" : "on")));
		return out;
	}

	/**
	 * Nobody logs in: the files whose account is known go up whole, results included, by the id in the file or by the one character
	 * RuneLite knows by its name. The others are listed, and nothing of them is sent, however long it takes.
	 */
	@Test
	public void storedAccountsAreSyncedWithoutALogin() throws Exception
	{
		Pc a = pc("A");
		String x = h("3101"), y = h("3102");
		String withId = a.seedFuzz(310, 30, x);
		String byName = a.seedFuzz(311, 30, y);
		String unknown = a.seedFuzz(312, 30, h("3103"));
		String twice = a.seedFuzz(313, 30, h("3104"));
		for (String n : Arrays.asList(byName, unknown, twice))
		{
			forgetId(a, n);
		}
		a.characters.put(V2Runtime.nameKey(byName), ids(y));
		a.characters.put(V2Runtime.nameKey(twice), ids(h("3104"), h("3105")));
		a.start();
		a.awaitUpgraded(withId);
		a.awaitUpgraded(byName);
		a.awaitWaiting(unknown);
		a.awaitWaiting(twice);
		assertEquals("before anything is sent", new TreeSet<>(Arrays.asList(withId + "=on", byName + "=on", unknown + "=?", twice + "=?")), listed(a));
		settle();
		for (int i = 0; i < 10; i++)
		{
			site.advance(3_600_000);
			settle();
		}
		check("nobody logged in");
		plugins();
		assertEquals(ids(x, y), siteState().accounts);
		assertTrue("with its results", siteState().live.size() > 10);

		// the other PC has them too, and the character with two ids logs in at last
		Pc b = pc("B");
		b.start();
		settle();
		check("a new PC");
		a.login(h("3104"), twice);
		a.awaitUpgraded(twice);
		a.flip(h("3104"), 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("one logged in");
		assertEquals(ids(x, y, h("3104")), siteState().accounts);
		// RuneLite got to know the last one meanwhile
		a.characters.put(V2Runtime.nameKey(unknown), ids(h("3103")));
		a.rt.forgetCharactersForTest();
		a.rt.scanFilesForTest().join();
		a.awaitUpgraded(unknown);
		settle();
		check("RuneLite knows it now");
		assertEquals(4, siteState().accounts.size());
	}

	/** The site leaves the matching of every account to the plugin. */
	private void plugins()
	{
		if (isFake())
		{
			assertEquals(Collections.emptySet(), fake().neverLeased(user));
		}
	}

	/** Two PCs have the same old file: one knows the character, the other sees it log in only later. */
	@Test
	public void onlyOnePcKnowsWhoseAFileIs() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("3111");
		String name = a.seedFuzz(315, 40, x);
		b.seedFuzz(315, 40, x);
		forgetId(a, name);
		forgetId(b, name);
		a.characters.put(V2Runtime.nameKey(name), ids(x));
		a.start();
		b.start();
		a.awaitUpgraded(name);
		b.awaitWaiting(name);
		settle();
		State first = siteState();
		assertEquals(ids(x), first.accounts);
		// B shows what came from the site, and its file waits: it isn't counted twice
		assertEquals(first.fills, b.localState(ids(x)).fills);
		b.login(x, name);
		awaitTrue("its file is in", () -> b.rt.statuses().get(name + ".json") != null && b.rt.statuses().get(name + ".json").isUpgraded());
		b.flip(x, 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("B's file joined");
		assertEquals("the same history once", first.fills.size() + 2, siteState().fills.size());
	}

	/** Kept on this computer before the sign-in: nothing of it leaves, it is matched here, and its login waits for nobody. */
	@Test
	public void anAccountThatStaysOnThisComputer() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("3121"), y = h("3122");
		String sent = a.seedFuzz(321, 30, x);
		String kept = a.seedFuzz(322, 30, y);
		a.signedIn = false;
		a.waitsForOthers = true;
		a.start();
		b.start();
		a.awaitUpgraded(sent);
		a.awaitUpgraded(kept);
		a.rt.keepHere(y, true).join();
		assertEquals(new TreeSet<>(Arrays.asList(sent + "=on", kept + "=off")), listed(a));
		a.signedIn = true;
		settle();
		assertEquals(ids(x), siteState().accounts);
		a.login(y, kept);
		assertFalse("its login waits for no pull", a.rt.holdsOffers(y));
		a.flip(y, 4151, 2, 1_500_000, 1_550_000);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		assertEquals("nothing of it is sent", ids(x), siteState().accounts);
		assertFalse("nor asked for", a.net.leaseAsks.contains(y));
		assertFalse(a.net.derivedPushed.contains(y));
		assertEquals(com.flippingutilities.v2.sync.SyncV2Status.AccountState.LEFT_OUT, a.engine.status().getAccounts().get(y));
		long flips = a.rt.engine().totals(0, Long.MAX_VALUE, ids(y)).join().getTotal().getCount();
		assertTrue("matched here", a.engine.isWriter(y) && flips > 0);

		// the choice holds after a restart, and this isn't B's choice: B plays it, A takes nothing of that
		a.logout(y);
		a.stop();
		a.restart();
		settle();
		b.login(y, kept);
		awaitTrue("opened", () -> b.rt.upgraded(y));
		b.flip(y, 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		assertEquals(ids(x, y), siteState().accounts);
		assertEquals(2, siteState(ids(x)).fills.size());
		assertEquals("A shows what it had", flips, a.rt.engine().totals(0, Long.MAX_VALUE, ids(y)).join().getTotal().getCount());

		// synced after all: both histories, on both
		a.rt.keepHere(y, false).join();
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		b.logout(y);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("switched on again");
		assertTrue(siteState(ids(x)).fills.size() > 30);
	}

	/** Switched off while it is played and synced, with trades on both PCs meanwhile, and a crash. Then on again. */
	@Test
	public void switchedOffAndOnWhileItIsPlayed() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("3131");
		String name = a.seedFuzz(331, 30, x);
		a.start();
		b.start();
		a.awaitUpgraded(name);
		a.login(x, name);
		settle();
		a.flip(x, 4151, 2, 1_500_000, 1_550_000);
		settle();
		check("synced");
		assertTrue(a.engine.isWriter(x));
		int there = siteState().fills.size();

		a.rt.keepHere(x, true).join();
		a.flip(x, 561, 100, 120, 130);
		settle();
		assertEquals("from the next trade on", there, siteState().fills.size());
		b.login(x, name);
		settle();
		assertTrue("A gave the lease back", b.engine.isWriter(x));
		b.flip(x, 562, 100, 120, 130);
		settle();
		a.flip(x, 563, 100, 120, 130);
		settle();
		assertEquals(there + 2, siteState().fills.size());
		a.crash();
		a.restart();
		a.login(x, name);
		settle();
		assertEquals(there + 2, siteState().fills.size());
		assertEquals("A doesn't have B's", 0, a.trades(x).stream().filter(t -> t.getItemId() == 562).count());

		a.rt.keepHere(x, false).join();
		settle();
		a.flip(x, 564, 100, 120, 130);
		settle();
		b.logout(x);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		a.flip(x, 565, 100, 120, 130);
		settle();
		check("on again");
		assertEquals("all of them", there + 10, siteState().fills.size());
	}

	/** An item bought on an account that stays here, sold on one that is synced: the sale's result waits for the other account. */
	@Test
	public void aSaleOfAnItemBoughtOnAnAccountThatStaysHere() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String main = h("3141"), alt = h("3142");
		a.start();
		b.start();
		a.rt.keepHere(alt, true).join();
		a.login(alt, "Alt");
		awaitTrue("opened", () -> a.rt.upgraded(alt));
		a.offer(alt, 4151, true, 5, 1_500_000);
		String lot = a.rt.snapshot().position(alt, 4151).getOpenLots().get(0).ref;
		a.logout(alt);
		a.login(main, "Main");
		awaitTrue("opened", () -> a.rt.upgraded(main));
		settle();
		a.rt.engine().apply(alt, Guesses.transfer(alt, main, 4151, lot, 0, 3, site.now()).toBuilder().id(UUID.randomUUID().toString())
			.type(DecisionType.EDIT).origin(Origin.USER).build(), 4151).join();
		site.advance(1_000);
		a.offer(main, 4151, false, 3, 1_600_000);
		a.flip(main, 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		for (int i = 0; i < 30; i++)
		{
			site.advance(600_000);
			settle();
		}
		long here = a.rt.engine().totals(0, Long.MAX_VALUE, ids(main)).join().getTotal().getProfit();
		assertTrue("the sale has its cost here: " + here, here > 100_000 && here < 400_000);
		assertEquals(ids(main), siteState().accounts);
		assertEquals("its trades are there", 3, siteState().fills.size());
		assertEquals("only the other flip", 1, siteState().live.size());
		assertEquals("not refused over and over", Collections.emptyList(), new ArrayList<>(refusals));
		assertTrue("and the page says so", a.engine.status().getLinkedWaiting() > 0);
		assertEquals(0, a.ledger.rejectedWaiting());

		// kept through a restart, then both are synced
		a.logout(main);
		a.stop();
		a.restart();
		settle();
		assertEquals(1, siteState().live.size());
		a.rt.keepHere(alt, false).join();
		for (int i = 0; i < 6; i++)
		{
			settle();
			site.advance(LEASE_OVER_MS);
		}
		settle();
		check("both are synced");
		assertEquals(ids(main, alt), siteState().accounts);
		assertEquals("nothing waits", 0, a.engine.status().getLinkedWaiting());
		assertEquals(here, siteState(ids(alt)).profit);
		assertEquals(here, b.rt.engine().totals(0, Long.MAX_VALUE, ids(main)).join().getTotal().getProfit());
	}

	/** Large histories go up behind the account that is played, a piece per round, and go on after a crash. */
	@Test
	public void largeStoredHistoriesDontHoldUpAPlayedOne() throws Exception
	{
		Pc a = pc("A");
		String x = h("3151"), big = h("3152"), big2 = h("3153");
		a.seedEmpty("Played", x);
		String first = a.seedFuzz(351, 2_500, big);
		String second = a.seedFuzz(352, 1_500, big2);
		a.start();
		a.awaitUpgraded("Played");
		a.awaitUpgraded(first);
		a.awaitUpgraded(second);
		a.login(x, "Played");
		int[] lines = new int[2];
		List<String> late = new ArrayList<>();
		a.net.beforeEachPush = records ->
		{
			for (SyncLedger.Outgoing o : records)
			{
				if (!o.getAccount().equals(x))
				{
					lines[0]++;
				}
				else if (lines[0] > lines[1] && o.getRecord().kind().equals("fill"))
				{
					late.add(o.getRecord().kind() + " after " + (lines[0] - lines[1]) + " of the others");
				}
			}
		};
		int rounds = 0;
		while (rounds < 200)
		{
			rounds++;
			int before = lines[0];
			lines[1] = before;
			if (rounds % 3 == 0)
			{
				a.flip(x, 4151, 1, 1_500_000 + rounds, 1_550_000 + rounds);
				a.rt.syncNow().join(); // journaled, as the fast tick does
				a.engine.recorded();
				site.advance(5_000);
				a.engine.tick();
				State s = siteState();
				String last = a.lastTrade;
				assertTrue("round " + rounds + ": the trade is there at once", rounds < 3 || s.fills.containsKey(last));
			}
			else
			{
				site.advance(5_000);
				a.engine.tick();
			}
			assertTrue("round " + rounds + ": " + (lines[0] - before) + " lines", lines[0] - before <= LedgerSync.LANE);
			if (rounds == 3)
			{
				a.crash();
				a.restart();
				a.login(x, "Played");
			}
			if (rounds > 5 && lines[0] == before)
			{
				break;
			}
		}
		assertTrue("goes on by itself: " + rounds, rounds > 5 && rounds < 60);
		assertEquals("the played account's trades go first", Collections.emptyList(), late);
		settle();
		check("all of it is there");
		plugins();
		assertEquals(ids(x, big, big2), siteState().accounts);
	}

	/**
	 * Copies of real files, all of them at once: another character logs in and trades while the largest is upgraded, RuneLite is
	 * killed in the middle of the upload, and a new PC gets everything. (Novitas too with a large heap or the real site.)
	 */
	@Test
	public void realFilesOfEveryAccount() throws Exception
	{
		List<String> names = new ArrayList<>(Arrays.asList("TakinaInoue", "A big flip", "Pak hem"));
		if (Runtime.getRuntime().maxMemory() > 6L << 30)
		{
			names.add(0, "Novitas");
		}
		Pc a = pc("A");
		String ids = UUID.randomUUID().toString().substring(0, 8); // (random starts the same in every test)
		Map<String, String> of = new java.util.LinkedHashMap<>();
		for (String n : names)
		{
			Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve(n + ".json")));
			a.copyCorpus(n, ids);
			forgetId(a, n);
			of.put(n, h(String.valueOf(3180 + of.size())));
			a.characters.put(V2Runtime.nameKey(n), ids(of.get(n)));
		}
		String largest = names.get(0), played = "TakinaInoue", x = of.get(played);
		a.start();
		awaitTrue("the largest is upgraded", () -> a.rt.statuses().get(largest + ".json").getState() == MigrationStatus.State.RUNNING);
		long t0 = System.nanoTime();
		a.login(x, played);
		a.flip(x, 561, 100, 120, 130);
		String recorded = a.lastTrade;
		while (!a.rt.statuses().get(played + ".json").isUpgraded())
		{
			Thread.sleep(2);
		}
		boolean first = !a.rt.statuses().get("Pak hem.json").isUpgraded();
		long own = (System.nanoTime() - t0) / 1_000_000;
		for (String n : names)
		{
			a.awaitUpgraded(n);
		}
		long all = (System.nanoTime() - t0) / 1_000_000;
		assertTrue("what was traded meanwhile is there", a.localState(ids(x)).fills.containsKey(recorded));
		assertTrue("the played one's file went before those that waited", first || largest.equals(played));

		t0 = System.nanoTime();
		for (int i = 0; i < 4; i++)
		{
			site.advance(5_000);
			a.engine.tick();
		}
		State half = siteState();
		assertTrue("the played one is there", half.fills.containsKey(recorded));
		assertTrue("not all of it yet", largest.equals(played) || half.fills.size() < a.localState(new TreeSet<>(of.values())).fills.size());
		a.crash();
		a.restart();
		HoldProbe hold = new HoldProbe(a);
		int rounds = 0, before = -1;
		for (; rounds < 400 && before != a.engine.counters()[1]; rounds++)
		{
			before = (int) a.engine.counters()[1];
			site.advance(5_000);
			a.engine.tick();
		}
		settle();
		hold.close();
		System.out.printf("[e2e %s] %s: the played one upgraded after %d ms, all after %d ms; uploaded in %d rounds of 5 s, %d ms;"
			+ " what a trade waits: %s%n", kind, names, own, all, rounds, (System.nanoTime() - t0) / 1_000_000, hold);
		check("every file is up");
		plugins();
		assertEquals(new TreeSet<>(of.values()), siteState().accounts);
		Pc b = pc("B");
		b.start();
		settle();
		check("a new PC has them");
		// played there: that PC writes the account from now on
		a.logout(x);
		b.login(x, played);
		b.flip(x, 561, 100, 120, 130);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("and goes on");
	}

	/**
	 * Twelve files at once, one of them of 180,000 offers where the heap allows it (-PtestHeap=7g), signed in from the start and RuneLite killed
	 * in the middle. The account that plays is up before the others, what it records goes up with the next round, and no round asks the site
	 * more than it allows.
	 */
	@Test
	public void twelveFilesAtOnce() throws Exception
	{
		String large = Runtime.getRuntime().maxMemory() > 6L << 30 ? "Novitas" : "TakinaInoue";
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve(large + ".json")));
		Pc a = pc("A");
		a.copyCorpus(large, UUID.randomUUID().toString().substring(0, 8));
		forgetId(a, large);
		a.characters.put(V2Runtime.nameKey(large), ids(h("3400")));
		Set<String> all = ids(h("3400"));
		List<String> names = new ArrayList<>(Arrays.asList(large));
		for (int i = 1; i < 12; i++)
		{
			String hash = h(String.valueOf(3400 + i));
			String n = a.seedFuzz(3400 + i, i % 4 == 0 ? 5_000 : 40 * i, hash);
			if (i % 2 == 0)
			{
				forgetId(a, n);
				a.characters.put(V2Runtime.nameKey(n), ids(hash));
			}
			names.add(n);
			all.add(hash);
		}
		String played = names.get(7), x = h("3407");
		Set<String> sent = java.util.concurrent.ConcurrentHashMap.newKeySet(); // (the whole site is read once, at the end)
		a.net.beforeEachPush = records -> records.stream().filter(o -> o.getRecord() instanceof FillRecord)
			.forEach(o -> sent.add(((FillRecord) o.getRecord()).getTradeId()));
		System.gc();
		long base = heapUsed();
		resetPeaks();
		long t0 = System.nanoTime();
		a.start();
		a.login(x, played);
		HoldProbe hold = new HoldProbe(a);
		long opened = -1, up = -1, others = 0, late = 0, most = 0, asked = 0, rounds = 0;
		Map<String, Long> waiting = new java.util.LinkedHashMap<>(); // a recorded trade, and the round it was recorded after
		boolean crashed = false;
		String mostIn = "";
		for (long quiet = 0; quiet < 6; rounds++)
		{
			assertTrue("still going after " + rounds + " rounds", rounds < 3_000);
			long[] before = a.engine.counters();
			String routesBefore = a.net.routes.toString();
			site.advance(5_000);
			a.engine.tick();
			long[] after = a.engine.counters();
			if (after[0] - before[0] > most)
			{
				most = after[0] - before[0];
				mostIn = "round " + rounds + (crashed ? " after the restart " : " ") + routesBefore + " to " + a.net.routes;
			}
			asked += after[0] - before[0];
			boolean upgraded = names.stream().allMatch(n -> a.rt.statuses().get(n + ".json") != null && a.rt.statuses().get(n + ".json").isUpgraded());
			quiet = upgraded && after[1] == before[1] ? quiet + 1 : 0;
			if (opened < 0 && a.rt.upgraded(x))
			{
				opened = (System.nanoTime() - t0) / 1_000_000;
			}
			if (opened >= 0 && up < 0 && sent.containsAll(counted(a.rt, x).keySet()))
			{
				up = rounds;
				others = sent.size() - counted(a.rt, x).size();
			}
			for (String t : new ArrayList<>(waiting.keySet()))
			{
				if (sent.contains(t))
				{
					late = Math.max(late, rounds - waiting.remove(t));
				}
			}
			if (up >= 0 && !upgraded | rounds % 20 == 0 && rounds < 400)
			{
				a.offer(x, LOGS, rounds % 2 == 0, 5, 100);
				a.engine.recorded();
				waiting.put(a.lastTrade, rounds);
			}
			if (!crashed && upgraded && sent.size() > 3_000)
			{
				assertTrue("in the middle", quiet == 0);
				hold.close();
				a.crash();
				a.restart();
				a.login(x, played);
				hold = new HoldProbe(a);
				crashed = true;
			}
			if (!upgraded)
			{
				Thread.sleep(200);
			}
		}
		hold.close();
		System.out.printf("[e2e %s] 12 files, the largest %s: the played one opened after %d ms and is up after round %d (with %d trades of others); %d rounds in %d ms, %d requests, at most %d"
				+ " in one (%s); heap peak %d MB over the baseline; a recorded trade was up after %d rounds at most; a trade waits: %s%n", kind, large, opened, up, others, rounds,
			(System.nanoTime() - t0) / 1_000_000, asked, most, mostIn, (heapPeak() - base) >> 20, late, hold);
		assertTrue(crashed);
		assertEquals("recorded trades that never went up", Collections.emptyMap(), waiting);
		assertTrue("a trade waited " + late + " rounds", late <= 4); // (they are gathered for 15 s)
		assertTrue(most + " requests in a round", most <= 60); // the site takes 120 at once, and 2 a second for good
		assertTrue(asked + " requests in " + rounds + " rounds", asked < 10 * rounds);
		site.advance(LEASE_OVER_MS);
		settle();
		check("all are up");
		assertEquals(all, siteState().accounts);
		assertEquals(ids(), isFake() ? fake().neverLeased(user) : ids());
		brandNew();
		check("a new PC");
	}

	/**
	 * Renamed in 1.x: a file under each name, the new one without an account id. It joins the account at the login and never becomes one of its
	 * own: not after a restart, not when 1.x saves it again, and not for whatever RuneLite's list says of the name.
	 */
	@Test
	public void aRenamedAccountsFilesAreOneAccount() throws Exception
	{
		for (String listed : new String[]{"nobody", "itself", "another character"})
		{
			Pc a = pc("A");
			a.waitsForOthers = true;
			String x = h("3501");
			String old = a.seedFuzz(501, 200, x), now = a.seedFuzz(502, 60, x);
			forgetId(a, now);
			a.start();
			a.awaitUpgraded(old);
			int before = counted(a.rt, x).size();
			a.login(x, now);
			awaitTrue(listed + ": joined", () -> counted(a.rt, x).size() > before + 20);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			Map<String, Long> has = counted(a.rt, x);
			if (!listed.equals("nobody"))
			{
				a.characters.put(V2Runtime.nameKey(now), ids(listed.equals("itself") ? x : h("3502")));
			}
			for (String when : new String[]{"restarted", "saved again"})
			{
				String what = listed + ", " + when;
				a.stop();
				if (when.equals("saved again"))
				{
					RuntimeFixture.addV1Offer(a.root.resolve(now + ".json"), UUID.randomUUID().toString(), 0, true, 10, 1_000, site.now() - 60_000);
				}
				a.restart();
				readsTheFiles(a);
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				assertEquals(what, ids(x), siteState().accounts);
				assertEquals(what, ids(x), new TreeSet<>(a.rt.ledgerStore().accounts()));
				assertEquals(what, Collections.emptyList(), a.rt.claimable());
				assertEquals(what, 1, listed(a).size());
				check(what);
				a.login(x, now);
				settle();
				Map<String, Long> then = counted(a.rt, x);
				assertEquals(what, has.size() + (when.equals("saved again") ? 1 : 0), then.size());
				assertTrue(what, then.entrySet().containsAll(has.entrySet()));
				assertEquals(what, ids(x), siteState().accounts);
				check(what + ", logged in");
				a.logout(x);
			}
			anotherUser();
		}
	}

	/** RuneLite's list is old: another character has the name now, and logs in. Whatever the upgrade was doing. */
	@Test
	public void aLoginShowsThatRuneLitesListWasOld() throws Exception
	{
		for (String when : new String[]{"waits its turn", "runs", "is done"})
		{
			anotherUser();
			Pc a = pc("A");
			String was = h("3161"), is = h("3162");
			a.seedFuzz(361, 3_000, h("3163")); // the one before it in the queue
			String name = a.seedFuzz(362, 1_000, was);
			forgetId(a, name);
			a.characters.put(V2Runtime.nameKey(name), ids(was));
			a.signedIn = !when.equals("is done");
			a.start();
			String file = name + ".json";
			if (when.equals("runs"))
			{
				awaitTrue(when, () -> a.rt.statuses().get(file).getState() == MigrationStatus.State.RUNNING);
			}
			else if (when.equals("is done"))
			{
				a.awaitUpgraded(name);
			}
			a.login(is, name);
			if (when.equals("is done"))
			{
				// it stays the history of the one RuneLite knew, but isn't sent unless the player says so
				awaitTrue("opened", () -> a.rt.upgraded(is));
				assertTrue(a.rt.leftOut().contains(was));
				a.signedIn = true;
				settle();
				assertFalse(siteState().accounts.contains(was));
				continue;
			}
			awaitTrue(when + ": is the other one's", () -> a.rt.statuses().get(file) != null && a.rt.statuses().get(file).isUpgraded()
				&& is.equals(a.rt.statuses().get(file).getAccountHash()));
			a.flip(is, 4151, 2, 1_500_000, 1_550_000);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertFalse(when, siteState().accounts.contains(was));
			assertFalse(when, a.rt.ledgerStore().accounts().contains(was));
			assertTrue(when, siteState().accounts.contains(is) && siteState().fills.size() > 500);
			assertEquals(when, new ArrayList<>(), new ArrayList<>(refusals));
		}
	}

	/** What is left of accounts the site has no more: pulled once, never sent from here, whatever is asked. */
	@Test
	public void foldersOfAccountsRemovedFromTheSiteStayHere() throws Exception
	{
		Pc b = pc("B");
		String x = h("3171"), y = h("3172"), mine = h("3173");
		String one = b.seedFuzz(371, 20, x), two = b.seedFuzz(372, 20, y);
		b.start();
		b.awaitUpgraded(one);
		b.awaitUpgraded(two);
		settle();
		Pc a = pc("A");
		String own = a.seedFuzz(373, 20, mine);
		a.start();
		a.awaitUpgraded(own);
		settle();
		assertTrue(a.rt.ledgerStore().accounts().containsAll(ids(x, y)));
		assertEquals("they aren't this computer's to send", ids(own + "=on"), listed(a));
		b.stop();
		pcs.remove(b);
		Assume.assumeTrue("the test server can't forget", isFake());
		fake().forget(user); // it has nothing any more, and asks for everything again
		Set<String> sent = new TreeSet<>();
		a.net.beforeEachPush = records -> records.forEach(o -> sent.add(o.getAccount()));
		a.tick();
		a.rt.keepHere(x, true).join();
		settle();
		a.rt.keepHere(x, false).join();
		for (int i = 0; i < 5; i++)
		{
			site.advance(24 * 3_600_000L);
			a.rt.tickNow().join();
			settle();
		}
		a.stop();
		a.restart();
		settle();
		assertEquals(ids(mine), sent);
		assertEquals(ids(mine), siteState().accounts);
	}

	/**
	 * Deleted from the site's database by hand, an account nobody logs in to included: the switch that keeps it here, and off again, doesn't
	 * bring it back. "Send again" does, whole, and not before the switch is on.
	 */
	@Test
	public void theSwitchOfAnAccountThatIsGoneFromTheSite() throws Exception
	{
		Assume.assumeTrue("the test server can't delete", isFake());
		String suffix = folderSuffix;
		for (boolean loggedIn : new boolean[]{true, false})
		{
			String when = loggedIn ? "played" : "never logged in";
			folderSuffix = String.valueOf(folderRun++);
			Pc a = pc("A");
			String gone = h("3195"), kept = h("3196");
			String name = a.seedFuzz(395, 30, gone), other = a.seedFuzz(396, 30, kept);
			a.start();
			a.awaitUpgraded(name);
			a.awaitUpgraded(other);
			a.login(loggedIn ? gone : kept, loggedIn ? name : other);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check(when);
			assertEquals(when, ids(gone, kept), siteState().accounts);
			fake().delete(user, gone);
			a.rt.keepHere(gone, true).join();
			settle();
			assertEquals(when, com.flippingutilities.v2.sync.SyncV2Status.AccountState.LEFT_OUT, a.engine.status().getAccounts().getOrDefault(gone, com.flippingutilities.v2.sync.SyncV2Status.AccountState.LEFT_OUT));
			a.engine.sendAgain(gone);
			settle();
			assertEquals(when + ", sent again while it is off", ids(kept), siteState().accounts);
			a.rt.keepHere(gone, false).join();
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(when + ", on", ids(gone, kept), siteState().accounts);
			refusals.clear();
			check(when + ", on");
			sameOnANewPc(when + ", a new PC", a, gone);

			fake().delete(user, gone);
			if (loggedIn)
			{
				a.flip(gone, 561, 100, 120, 130);
			}
			settle();
			site.advance(24 * 3_600_000L);
			a.stop();
			a.restart();
			settle();
			a.rt.keepHere(gone, true).join();
			settle();
			a.rt.keepHere(gone, false).join();
			settle();
			site.advance(24 * 3_600_000L);
			settle();
			assertEquals(when + ", off and on", ids(kept), siteState().accounts);
			a.engine.sendAgain(gone);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(when + ", sent again", ids(gone, kept), siteState().accounts);
			assertEquals(when + ", the site leaves it to the plugin", ids(), fake().neverLeased(user));
			refusals.clear();
			check(when + ", sent again");
			anotherUser();
		}
		folderSuffix = suffix;
	}

	/**
	 * A copy of a real profile (-Dv2.profile=dir) that pulled accounts which were deleted on the site since: only the ones it played go up,
	 * also when the site asks for everything again. The profile's own files without a known account are listed.
	 */
	@Test
	public void aRealProfileWithAccountsDeletedOnTheSite() throws Exception
	{
		Path from = Paths.get(System.getProperty("v2.profile", "profile-not-set"));
		Assume.assumeTrue("no profile given", Files.isDirectory(from.resolve("accounts")));
		Set<String> played = new TreeSet<>(Arrays.asList(System.getProperty("v2.profile.played", "").split(",")));
		for (boolean again : new boolean[]{false, true})
		{
			anotherUser();
			Pc a = pc("A");
			try (java.util.stream.Stream<Path> files = Files.walk(from))
			{
				for (Path f : files.filter(Files::isRegularFile).filter(f -> !f.toString().endsWith(".lock")).collect(java.util.stream.Collectors.toList()))
				{
					Path to = a.root.resolve(from.relativize(f).toString());
					Files.createDirectories(to.getParent());
					Files.copy(f, to);
				}
			}
			a.cursor = again ? 1L << 50 : 0;
			Set<String> sent = new TreeSet<>();
			a.net.beforeEachPush = records -> records.forEach(o -> sent.add(o.getAccount()));
			a.start();
			Set<String> folders = new TreeSet<>(a.rt.ledgerStore().accounts());
			assertTrue("it has them: " + folders, folders.size() > played.size());
			for (int i = 0; i < 6; i++)
			{
				settle();
				site.advance(24 * 3_600_000L);
			}
			System.out.println("[profile] folders " + folders.size() + ", listed " + listed(a) + ", sent " + sent.size());
			assertEquals("the rest was on the site already", again ? played : new TreeSet<>(), sent);
			// switched off and on, and a restart: still only those
			for (String x : folders)
			{
				a.rt.keepHere(x, true).join();
			}
			settle();
			for (String x : folders)
			{
				a.rt.keepHere(x, false).join();
			}
			settle();
			a.stop();
			a.restart();
			String x = played.iterator().next();
			a.login(x, a.rt.synced().stream().filter(s -> x.equals(s.getHash())).findFirst().get().getName());
			a.flip(x, 561, 100, 120, 130);
			settle();
			if (!again)
			{
				assertEquals("the site doesn't have it any more, so it waits for the player", new TreeSet<>(), sent);
				a.engine.sendAgain(x);
				settle();
			}
			assertEquals(played, sent);
			assertTrue(played.containsAll(siteState().accounts));
			assertEquals("nothing deleted here", folders, new TreeSet<>(a.rt.ledgerStore().accounts()));
			a.stop();
		}
	}

	/**
	 * A trade somebody deleted with a 1.x client of the betas, or in the site's trade editor: its own record says so. Brought back on the
	 * item page here it counts on the site too, for the other PC and for that client; undone it is deleted again.
	 */
	@Test
	public void aTradeDeletedOnTheSiteIsBroughtBack() throws Exception
	{
		for (String how : new String[]{"the writer", "the other PC", "rebuilt since", "deleted here too", "by a PC whose clock is ahead",
			"left out there, deleted here too"})
		{
			String x = h("81" + folderRun++);
			Pc a = pc("A");
			Pc b = pc("B");
			String name = a.seedFuzz(8_200 + folderRun, 20, x);
			b.seedEmpty(name, x);
			a.start();
			b.start();
			a.awaitUpgraded(name);
			b.awaitUpgraded(name);
			a.login(x, name);
			settle();
			a.offer(x, 20997, true, 10, 1_500_000);
			String buy = a.lastTrade;
			a.offer(x, 20997, false, 4, 1_560_000);
			String sale = a.lastTrade;
			settle();
			check(how);
			Set<String> flips = flipsWith(buy);
			assertEquals(how, 1, flips.size());

			TradeRecord known = a.trade(x, buy);
			site.advance(1_000);
			boolean leftOut = how.startsWith("left out");
			TradeRecord deleted = known.toBuilder().deleted(!leftOut).excluded(leftOut)
				.modifiedAt(site.now() + (how.contains("ahead") ? 60_000 : 0)).build();
			Assume.assumeTrue("this test server has no sync v1", site.v1Push(user, deleted));
			settle();
			check(how + ", deleted");
			assertEquals(!leftOut, a.trade(x, buy).isDeleted());
			assertEquals(leftOut, a.trade(x, buy).isExcluded());
			assertEquals(how, Collections.emptySet(), flipsWith(buy));

			Pc on = how.equals("the other PC") ? b : a;
			TradeEdits edits = new TradeEdits(() -> on.rt, () -> java.time.ZoneOffset.UTC);
			if (how.equals("rebuilt since"))
			{
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				settle();
				check(how);
			}
			if (how.endsWith("deleted here too"))
			{
				b.rt.engine().apply(x, decision(x, DecisionOp.DELETE_TRADE).tradeId(buy).build(), 20997).join();
				settle();
				check(how);
			}
			site.advance(1_000);
			com.flippingutilities.v2.ui.model.ActionResult back = edits.bringBack(20997, TradeEdits.DELETED + x + ":" + buy);
			assertTrue(back.getMessage(), back.isOk());
			settle();
			check(how + ", brought back");
			assertEquals(how, 1, flipsWith(buy).size());
			assertFalse(how, b.trade(x, buy).isDeleted() || b.trade(x, buy).isExcluded());
			sameOnANewPc(how, a, x);

			// the client that deleted it sends its old copy once more, with what it knows of the offer
			site.v1Push(user, deleted);
			settle();
			check(how + ", the old delete again");
			assertEquals(how, 1, flipsWith(buy).size());

			site.advance(1_000);
			back.getUndo().run();
			settle();
			check(how + ", undone");
			assertEquals(how, Collections.emptySet(), flipsWith(buy));
			assertEquals(leftOut, b.trade(x, buy).isExcluded());
			assertTrue(on.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			settle();
			check(how + ", undone and rebuilt");
			assertEquals(how, Collections.emptySet(), flipsWith(buy));
			assertTrue("the sale still counts", siteState().fills.containsKey(sale));
			startOver();
		}
	}

	/** The site's results in force that use units of a trade. */
	private Set<String> flipsWith(String trade) throws Exception
	{
		Set<String> out = new HashSet<>();
		siteState().live.forEach((id, t) ->
		{
			if (java.util.stream.Stream.concat(t.getInputs().stream(), t.getOutputs().stream())
				.anyMatch(l -> l.getRef().contains(trade)))
			{
				out.add(id);
			}
		});
		return out;
	}

	/** A stop or restart in the middle of a push: the site applied it but the answer was lost. */
	@Test
	public void restartOrStopMidPush() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(91, 30, h("9001"));
		b.seedEmpty(x, h("9001"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9001"), x);
		settle();
		a.flip(h("9001"), 4151, 2, 1_500_000, 1_560_000);
		a.flip(h("9001"), 12934, 100, 140, 149);
		// the next push reaches the site, its answer doesn't; then the PC crashes
		a.net.loseNextPushAnswer = true;
		a.tick();
		a.crash();
		a.restart();
		a.login(h("9001"), x);
		settle();
		check("restarted after a lost push answer");

		// a stop while offline: the last push and the release fail, the lease stays until it expires, then B takes over
		a.flip(h("9001"), 2434, 30, 8_400, 8_600);
		a.net.offline = true;
		a.stop();
		b.login(h("9001"), x);
		b.tick();
		assertFalse(b.engine.isWriter(h("9001")));
		site.advance(LEASE_OVER_MS);
		settle();
		assertTrue(b.engine.isWriter(h("9001")));
		a.net.offline = false;
		a.restart();
		settle();
		check("A came back after a failed last push");

		// a stop whose last push fails but whose release goes through: B writes at once, A's offers go up at its restart
		a.login(h("9001"), x);
		a.offer(h("9001"), 2434, true, 20, 8_300);
		a.net.failPushes = true;
		a.stop();
		a.net.failPushes = false;
		b.offer(h("9001"), 2434, false, 20, 8_650);
		settle();
		assertTrue(b.engine.isWriter(h("9001")));
		a.restart();
		settle();
		check("A came back after its last push failed");

		// a clean stop: the last push and the release go through, B takes over at once
		b.flip(h("9001"), 561, 700, 118, 126);
		b.stop();
		a.login(h("9001"), x);
		settle();
		assertTrue("released at stop: A writes at once", a.engine.isWriter(h("9001")));
		b.restart();
		settle();
		check("clean stop");
	}


	/**
	 * B1: A's derived push reaches the site but its answer is lost, and A stays offline long enough for B to take the
	 * lease. Back online, A's pull brings its own transaction back: that acknowledges it, so A never drops it as an unsent
	 * line, and when A writes again it never re-derives (and double-claims) those units.
	 */
	@Test
	public void lostDerivedAnswerThenTheLeaseMoves() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(95, 30, h("9501"));
		b.seedEmpty(x, h("9501"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9501"), x);
		settle();
		check("start");
		assertTrue(a.engine.isWriter(h("9501")));
		a.flip(h("9501"), 4151, 2, 1_500_000, 1_560_000);
		a.net.loseDerivedAnswer = true;
		a.tick();
		assertTrue("answer was lost", a.net.offline);
		b.login(h("9501"), x);
		site.advance(LEASE_OVER_MS);
		settle(b);
		assertTrue("B took over", b.engine.isWriter(h("9501")));
		a.net.offline = false;
		settle();
		check("A back after its derived answer was lost");
		assertTrue("the pull acknowledged A's own lines", a.ledger.acknowledgedByPull() > 0);
		assertEquals("nothing of A dropped", 0, a.ledger.dropped());
		// B leaves, A writes again
		b.logout(h("9501"));
		settle();
		a.flip(h("9501"), 4151, 1, 1_500_100, 1_560_100);
		settle();
		check("A writes again");
	}

	/**
	 * B1's amplifier: a resync (the site has less than this PC saw) queues every line again. The derived lines this PC
	 * had accepted before must not be dropped while another PC holds the lease.
	 */
	@Test
	public void resyncWhileAnotherPcWrites() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(97, 30, h("9701"));
		b.seedEmpty(x, h("9701"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9701"), x);
		settle();
		a.flip(h("9701"), 4151, 3, 1_500_000, 1_550_000);
		a.flip(h("9701"), 12934, 100, 140, 149);
		settle();
		check("A wrote");
		a.logout(h("9701"));
		settle();
		b.login(h("9701"), x);
		settle();
		assertTrue(b.engine.isWriter(h("9701")));
		// A restarts with a cursor past the site's: the site answers resync
		a.stop();
		a.cursor = 1L << 50; // past the site's, still a JS safe integer like any site cursor
		a.restart();
		settle();
		check("after A's resync");
		assertEquals("nothing of A dropped", 0, a.ledger.dropped());
		b.flip(h("9701"), 4151, 1, 1_500_100, 1_560_100);
		b.logout(h("9701"));
		settle();
		a.login(h("9701"), x);
		a.flip(h("9701"), 12934, 50, 141, 150);
		settle();
		check("A writes again after its resync");
	}

	/**
	 * A backup restored while the account syncs: the site adds the newer offers again, as the question on the page says. The undo
	 * changes nothing any more.
	 */
	@Test
	public void aRestoredBackupMeetsTheSite() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(53, 30, h("9801"));
		b.seedEmpty(x, h("9801"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9801"), x);
		a.flip(h("9801"), 4151, 3, 1_500_000, 1_550_000);
		settle();
		net.runelite.client.util.Filepath file = net.runelite.client.util.Filepath.Unchecked.getRooted(a.root).joinSegment("mine.jsonl");
		a.rt.backupTo(h("9801"), file).join();
		long was = profit(a);
		a.flip(h("9801"), 12934, 100, 140, 170);
		settle();
		long newer = profit(a);
		assertTrue(newer > was);

		net.runelite.client.util.Filepath before = a.rt.restoreFrom(h("9801"), file).join().before;
		settle();
		assertEquals("the newer offers are back", newer, profit(a));
		assertEquals(newer, profit(b));
		check("restored");

		site.advance(5_000); // folders set aside are named by the time
		a.rt.restoreFrom(h("9801"), before).join();
		settle();
		assertEquals(newer, profit(a));
		a.flip(h("9801"), 4151, 1, 1_500_100, 1_560_100);
		settle();
		check("after the undo");
	}

	private long profit(Pc p)
	{
		return p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(h("9801"))).join().getTotal().getProfit();
	}

	/**
	 * B2: the plugin folder copied to another PC (the usual way to bring a 1.x history along): the same install id on two
	 * machines. Each machine has its own lease identity, so only one of them writes the account.
	 */
	@Test
	public void pluginFolderCopiedToAnotherPc() throws Exception
	{
		sharedInstall = "copied-" + UUID.randomUUID();
		Pc a;
		Pc b;
		try
		{
			a = pc("A");
			b = pc("B");
		}
		finally
		{
			sharedInstall = null;
		}
		assertFalse("one lease identity per machine", a.device.equals(b.device));
		assertEquals("stable on one machine", a.device, DeviceIdentity.of(a.install, a.machine));
		String x = a.seedFuzz(96, 30, h("9601"));
		b.seedEmpty(x, h("9601"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9601"), x);
		b.login(h("9601"), x);
		settle();
		assertFalse("never two writers", a.engine.isWriter(h("9601")) && b.engine.isWriter(h("9601")));
		// A buys and sells, B sells older stock of the same item before seeing A's fills
		a.flip(h("9601"), 12934, 200, 140, 152);
		b.offer(h("9601"), 12934, false, 150, 151);
		a.tick();
		b.tick();
		assertFalse("never two writers", a.engine.isWriter(h("9601")) && b.engine.isWriter(h("9601")));
		settle();
		check("copied plugin folder");
	}

	/**
	 * M1: one of the PC's accounts was synced first by another osrs.cloud user (a second site login, a shared account):
	 * the site refuses it. That account isn't synced from here (this PC writes its results itself, nothing piles up);
	 * every other account syncs as usual.
	 */
	@Test
	public void anAccountOfAnotherSiteUser() throws Exception
	{
		String other = user + "-other";
		Pc o = pc("O", other);
		String x = o.seedFuzz(98, 20, h("9801"));
		o.start();
		o.awaitUpgraded(x);
		o.login(h("9801"), x);
		settle(o);
		o.stop();

		Pc a = pc("A");
		Pc b = pc("B");
		a.seedFuzz(98, 20, h("9801"));
		String y = a.seedFuzz(99, 20, h("9901"));
		b.seedEmpty(y, h("9901"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		a.awaitUpgraded(y);
		b.awaitUpgraded(y);
		a.login(h("9801"), x);
		settle();
		a.flip(h("9801"), 4151, 2, 1_500_000, 1_550_000);
		settle();
		assertEquals(com.flippingutilities.v2.sync.SyncV2Status.AccountState.OTHER_USER,
			a.engine.status().getAccounts().get(h("9801")));
		assertTrue("A writes it itself", a.engine.isWriter(h("9801")));
		assertTrue("its trades are matched here", a.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(h("9801")))
			.join().getTotal().getCount() > 0);
		a.logout(h("9801"));
		a.login(h("9901"), y);
		a.flip(h("9901"), 561, 1000, 119, 127);
		b.offer(h("9901"), 12934, true, 100, 140);
		for (int i = 0; i < 5; i++)
		{
			site.advance(60_000);
			settle();
		}
		assertTrue(a.engine.isWriter(h("9901")));
		List<String> owned = new ArrayList<>();
		synchronized (refusals)
		{
			refusals.removeIf(r -> r.contains("ACCOUNT_OWNED_BY_OTHER_USER") && owned.add(r));
		}
		assertTrue("only its account record went, and not every round: " + owned, owned.size() <= 2
			&& owned.stream().allMatch(r -> r.contains("\"k\":\"acct\"")));
		check("the other accounts synced");
	}

	/**
	 * M2: a 1.x user who played the account on two PCs (the folder was copied once, then both went on): each PC's 1.x
	 * history holds the shared offers and its own. Both upgrade, then both sync: the facts merge by trade identity (a
	 * shared offer is one trade), nothing is counted twice, nothing of either PC is lost.
	 */
	@Test
	public void both1xHistoriesOfOneAccount() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(71, 25, h("7101"));
		Files.copy(a.root.resolve(x + ".json"), b.root.resolve(x + ".json"));
		divergedOffers(a, b, x);
		a.start();
		a.awaitUpgraded(x);
		a.login(h("7101"), x);
		settle();
		b.start();
		b.awaitUpgraded(x);
		settle();
		check("both 1.x histories merged");
		assertTrue("A's own offer is there", siteState().fills.containsKey(run + "-m2-a-sale"));
		assertTrue("B's own offer is there", siteState().fills.containsKey(run + "-m2-b-sale"));
		b.login(h("7101"), x);
		b.flip(h("7101"), 4151, 1, 1_400_000, 1_450_000);
		settle();
		check("after a trade on B");
	}

	/**
	 * A 1.x history with recipes on two PCs. In 2.0 the player takes one of them back, says of another sale that it was made from nothing
	 * the plugin knows, and answers a third with another recipe. Then the other PC upgrades its copy: what 1.x said is older than what the
	 * player says since. Also when a PC's file names no account, so that the login claims it, and when a PC makes its folder again from it.
	 */
	@Test
	public void aSecondUpgradeLeavesWhatThePlayerChoseSince() throws Exception
	{
		int account = 0;
		for (String what : new String[]{"", "claimed on A", "claimed on B", "claimed on both", "made again on A", "made again on B"})
		{
			String ids = run + what.replace(" ", "");
			String hash = h("7102" + account++);
			Pc a = pc("A");
			Pc b = pc("B");
			String x = "Two Recipes";
			long t = com.flippingutilities.v2.migration.V1Json.T0, day = com.flippingutilities.v2.migration.V1Json.DAY;
			com.flippingutilities.v2.migration.V1Json f = new com.flippingutilities.v2.migration.V1Json()
				.offer(ids + "-herbs", 257, true, 20, 1_000, t).offer(ids + "-vials", 227, true, 20, 10, t);
			for (int i = 1; i <= 3; i++)
			{
				f.offer(ids + "-pots" + i, 99, false, 3 + i, 1_500 + i, t + i * day)
					.recipeFlip("227:1,257:1|99:1", t + i * day, 0, com.flippingutilities.v2.migration.V1Json.parts(257, ids + "-herbs", 3 + i, 227, ids + "-vials", 3 + i),
						com.flippingutilities.v2.migration.V1Json.parts(99, ids + "-pots" + i, 3 + i));
			}
			for (Pc p : Arrays.asList(a, b))
			{
				JsonObject file = new JsonParser().parse(f.json()).getAsJsonObject();
				if (!what.equals("claimed on " + p) && !what.equals("claimed on both"))
				{
					file.addProperty("accountId", hash);
				}
				file.addProperty("lastModifiedAt", 1_700_000_000_000L);
				Files.write(p.root.resolve(x + ".json"), file.toString().getBytes(StandardCharsets.UTF_8));
			}
			upgrades(a, hash, x, what);
			settle();
			List<DecisionRecord> from1x = new ArrayList<>();
			a.rt.read(() ->
			{
				a.rt.ledgerStore().loadAll(hash, l ->
				{
					if (l.getRecord() instanceof DecisionRecord && ((DecisionRecord) l.getRecord()).getOp() == DecisionOp.RECIPE)
					{
						from1x.add((DecisionRecord) l.getRecord());
					}
				});
				return null;
			}).join();
			assertEquals(what + ", recipes of 1.x", 3, from1x.size());
			site.advance(60_000);
			DecisionRecord undone = from1x.get(0), other = from1x.get(1), third = from1x.get(2);
			a.rt.engine().apply(hash, undone.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()).join();
			a.rt.engine().apply(hash, decision(hash, DecisionOp.PRODUCED).producedMode(com.flippingutilities.v2.model.ProducedMode.ZERO).ref(other.getRef()).from(other.getFrom()).to(other.getTo()).build()).join();
			a.rt.engine().apply(hash, com.flippingutilities.v2.ledger.RecipeCatalog.decision(UUID.randomUUID().toString(), hash,
				new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", 99, 1,
					Collections.singletonList(new com.flippingutilities.v2.ledger.RecipeCatalog.Component(257, 1)), 0),
				third.getRef(), third.getFrom(), third.getTo(), site.now()).toBuilder().modifiedAt(site.now()).build()).join();
			settle();
			check(what + ", the player's choices");
			String before = calculated(a, hash);
			assertTrue(what + ", no vial is used: " + before, before.contains("227 holds 20 "));
			site.advance(24 * 3_600_000);
			if (what.equals("made again on A"))
			{
				assertTrue(a.rt.rebuild(hash, MigrationMode.RECALC, null, null).join());
				settle();
				check(what);
				assertEquals(what, before, calculated(a, hash));
			}
			upgrades(b, hash, x, what);
			settle();
			check(what + ", the other PC upgraded too");
			assertEquals(what, before, calculated(a, hash));
			assertEquals(what, before, calculated(b, hash));
			b.login(hash, x);
			settle();
			if (what.equals("made again on B"))
			{
				assertTrue(b.rt.rebuild(hash, MigrationMode.RECALC, null, null).join());
				settle();
				check(what);
			}
			b.rt.engine().reloadLater(hash, Collections.emptySet(), true).join();
			b.rt.engine().settleRemote().join();
			settle();
			check(what + ", calculated again there");
			assertEquals(what, before, calculated(b, hash));
			assertEquals(what, before, calculated(a, hash));
			startOver();
		}
	}

	/** Starts with this 1.x file, which waits for the login when it names no account. */
	private void upgrades(Pc p, String hash, String name, String what) throws Exception
	{
		p.start();
		if (what.equals("claimed on " + p) || what.equals("claimed on both"))
		{
			p.awaitWaiting(name);
			p.login(hash, name);
		}
		p.awaitUpgraded(name);
		p.login(hash, name);
	}

	/**
	 * M2 with frozen 1.x results on both PCs (hybrid upgrades of the same large history, then each PC's own sales of
	 * the same stock): the second PC's 1.x results that collide with the site's are moved onto free units of the same
	 * buys or dropped, never counted twice.
	 */
	@Test
	public void both1xHistoriesWithFrozenResults() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve("TakinaInoue.json")));
		Pc a = pc("A");
		Pc b = pc("B");
		// ids of this run: the first upload scenario uploads the same file under another site user
		String ids = String.format("%08x", run.hashCode());
		a.copyCorpus("TakinaInoue", ids);
		b.copyCorpus("TakinaInoue", ids);
		for (Pc p : Arrays.asList(a, b))
		{
			// a large gap with 1.x: the wizard asks, and the hybrid upgrade keeps 1.x's results
			RuntimeFixture.addV1Offer(p.root.resolve("TakinaInoue.json"), run + "-gap-s", 0, false, 1000, 1_000_000, 1_500_000_000_000L);
			RuntimeFixture.addV1Offer(p.root.resolve("TakinaInoue.json"), run + "-gap-b", 0, true, 1000, 500_000, 1_500_000_100_000L);
		}
		divergedOffers(a, b, "TakinaInoue");
		a.start();
		a.await("TakinaInoue.json", st -> st.getState() == MigrationStatus.State.WAITING
			&& st.getMode() == MigrationMode.HYBRID);
		a.login(h("7201"), "TakinaInoue");
		a.awaitUpgraded("TakinaInoue");
		settle();
		site.advance(60_000);
		b.start();
		b.await("TakinaInoue.json", st -> st.getState() == MigrationStatus.State.WAITING
			&& st.getMode() == MigrationMode.HYBRID);
		b.login(h("7201"), "TakinaInoue");
		b.awaitUpgraded("TakinaInoue");
		settle();
		check("both hybrid histories merged");
		State s = siteState();
		assertTrue(s.fills.containsKey(run + "-m2-a-sale") && s.fills.containsKey(run + "-m2-b-sale"));
		// the corpus item's 1.x results on A use all of its buys: B's result of its own sale stays for its numbers, on no lot
		assertTrue("B's 1.x result of its own sale counts: " + s.live.size(), s.live.values().stream()
			.anyMatch(t -> t.getClosedAt() == 1_796_992_000_000L && t.getMethod() == com.flippingutilities.v2.model.Method.LEGACY));
	}

	/**
	 * M2, the other order: a PC syncs the account first (its history comes from the site), then the 1.x file of that
	 * account appears there too. Its offers are merged in rather than left out.
	 */
	@Test
	public void a1xFileAfterTheAccountCameFromTheSite() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(73, 25, h("7301"));
		Path bFile = Files.createTempFile("m2-b-", ".json");
		Files.copy(a.root.resolve(x + ".json"), bFile, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		divergedOffers(a, bFile);
		a.start();
		a.awaitUpgraded(x);
		a.login(h("7301"), x);
		settle();
		b.start();
		settle();
		check("B has the account from the site");
		b.stop();
		Files.copy(bFile, b.root.resolve(x + ".json"));
		b.restart();
		b.awaitUpgraded(x);
		settle();
		check("B's 1.x file merged");
		assertTrue("B's own offer is there", siteState().fills.containsKey(run + "-m2-b-sale"));
	}

	// ================================================================== review 2 probes

	private static final int PROBE_ITEM = 21752;

	/** A 1.x offer of PROBE_ITEM (an item of its own, so its stock is only what the probe adds). */
	private static void addItemOffer(Path file, String uuid, boolean buy, int qty, int price, long at) throws IOException
	{
		addItemOffer(file, uuid, buy, qty, price, at, o -> { });
	}

	/** 1.x saw {@code filled} of {@code qty} units bought so far. */
	private static void addOpenOffer(Path file, String uuid, int slot, int filled, int qty, int price, long at) throws IOException
	{
		addItemOffer(file, uuid, true, filled, price, at, o ->
		{
			o.setSlot(slot);
			o.setTotalQuantityInTrade(qty);
			o.setState(net.runelite.api.GrandExchangeOfferState.BUYING);
		});
	}

	private static void addItemOffer(Path file, String uuid, boolean buy, int qty, int price, long at,
		java.util.function.Consumer<com.flippingutilities.model.OfferEvent> as) throws IOException
	{
		AccountData d = RuntimeFixture.GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), AccountData.class);
		com.flippingutilities.model.FlippingItem src = d.getTrades().get(0);
		com.flippingutilities.model.FlippingItem it = d.getTrades().stream().filter(i -> i.getItemId() == PROBE_ITEM).findFirst()
			.orElse(null);
		if (it == null)
		{
			it = new com.flippingutilities.model.FlippingItem(PROBE_ITEM, "Probe item", 100_000, src.getFlippedBy());
			d.getTrades().add(it);
		}
		com.flippingutilities.model.OfferEvent o = com.flippingutilities.model.In1x.copy(src.getHistory().getCompressedOfferEvents().get(0));
		o.setItemId(PROBE_ITEM);
		o.setUuid(uuid);
		o.setBuy(buy);
		o.setCurrentQuantityInTrade(qty);
		o.setTotalQuantityInTrade(qty);
		o.setPrice(price);
		o.setListedPrice(price);
		o.setTime(java.time.Instant.ofEpochMilli(at));
		o.setTradeStartedAt(java.time.Instant.ofEpochMilli(at - 60_000));
		o.setState(buy ? net.runelite.api.GrandExchangeOfferState.BOUGHT : net.runelite.api.GrandExchangeOfferState.SOLD);
		as.accept(o);
		it.getHistory().getCompressedOfferEvents().add(o);
		Files.write(file, RuntimeFixture.GSON.toJson(d).getBytes(StandardCharsets.UTF_8));
	}

	private void probeFiles(Pc a, Pc b) throws IOException
	{
		String ids = String.format("%08x", run.hashCode());
		a.copyCorpus("TakinaInoue", ids);
		b.copyCorpus("TakinaInoue", ids);
		for (Pc p : Arrays.asList(a, b))
		{
			Path f = p.root.resolve("TakinaInoue.json");
			RuntimeFixture.addV1Offer(f, run + "-gap-s", 0, false, 1000, 1_000_000, 1_500_000_000_000L);
			RuntimeFixture.addV1Offer(f, run + "-gap-b", 0, true, 1000, 500_000, 1_500_000_100_000L);
			addItemOffer(f, run + "-p-base", true, 10, 1_000, 1_796_990_000_000L);
		}
		addItemOffer(a.root.resolve("TakinaInoue.json"), run + "-p-a-sale", false, 3, 1_100, 1_796_991_000_000L);
		addItemOffer(b.root.resolve("TakinaInoue.json"), run + "-p-b-sale", false, 4, 1_200, 1_796_992_000_000L);
	}

	private boolean carryProbe;

	private void hybrid(Pc p) throws Exception
	{
		p.start();
		// WP1: a large gap upgrades in hybrid without asking; the file waits for its account's login
		p.await("TakinaInoue.json", st -> st.getState() == MigrationStatus.State.WAITING
			&& st.getMode() == MigrationMode.HYBRID);
		p.login(h("9911"), "TakinaInoue");
		p.awaitUpgraded("TakinaInoue");
		if (carryProbe)
		{
			// the review's carry-in: a rebuild in hybrid with the probe item carried in
			assertTrue(p.rt.rebuild(h("9911"), MigrationMode.HYBRID, Collections.singletonMap(PROBE_ITEM,
				new com.flippingutilities.v2.migration.MigrationBuild.CarryIn(10, null)), null).join());
			p.awaitUpgraded("TakinaInoue");
		}
	}

	private String probeTxns() throws Exception
	{
		StringBuilder out = new StringBuilder();
		for (TransactionRecord t : siteState().live.values())
		{
			boolean mine = false;
			for (List<com.flippingutilities.v2.model.Leg> legs : Arrays.asList(t.getInputs(), t.getOutputs()))
			{
				for (com.flippingutilities.v2.model.Leg l : legs)
				{
					mine |= l.getRef().contains("-p-");
				}
			}
			if (mine || t.getClosedAt() >= 1_796_990_000_000L)
			{
				out.append("\n  ").append(t.getId()).append(' ').append(t.getMethod()).append(" closed=").append(t.getClosedAt())
					.append(" in=").append(t.getInputs()).append(" out=").append(t.getOutputs()).append(" pf=").append(t.getProfit());
			}
		}
		return out.toString();
	}

	/**
	 * Review 2, N1 (a): A carried its open stock into 2.0 and sold some of it there; B's 1.x sale of the same buy is moved
	 * by B's reconcile. The units A's 2.0 sale holds aren't free: B's sale goes after them, and every unit counts once.
	 */
	@Test
	public void movedLegacyResultMeetsA2xSale() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve("TakinaInoue.json")));
		Pc a = pc("A");
		Pc b = pc("B");
		probeFiles(a, b);
		carryProbe = true;
		hybrid(a);
		settle();
		a.offer(h("9911"), PROBE_ITEM, false, 3, 1_300);
		settle();
		System.out.println("PROBE M2-a after A's 2.0 sale:" + probeTxns());
		site.advance(60_000);
		hybrid(b);
		settle();
		System.out.println("PROBE M2-a after B merged:" + probeTxns());
		synchronized (refusals)
		{
			System.out.println("PROBE M2-a refusals " + refusals);
		}
		boolean bSale = siteState().live.values().stream().anyMatch(t -> t.getClosedAt() == 1_796_992_000_000L);
		assertTrue("B's 1.x sale still counts", bSale);
		// a PC that only pulls replays the same: the freeze cutover of the site's account record applies from the start
		Pc c = pc("C");
		c.start();
		settle(c);
		check("M2-a");
	}

	/**
	 * Review 2, N1 (b): B reconciles against A's partial first upload; A then pushes its 1.x results, some the site has
	 * from B already (refused IMMUTABLE: the site's copy counts) and its own sale of units B's sale holds (refused
	 * OVER_ALLOCATED: kept for its numbers on no lot). Nothing is lost, nothing counts twice, both PCs agree.
	 */
	@Test
	public void reconcileAgainstAPartialFirstUpload() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve("TakinaInoue.json")));
		Pc a = pc("A");
		Pc b = pc("B");
		probeFiles(a, b);
		hybrid(a);
		a.net.pushBudget = 3;
		for (int i = 0; i < 6; i++)
		{
			a.tick();
		}
		System.out.println("PROBE M2-b A partial upload: fills " + siteState().fills.size() + " A's sale up: "
			+ siteState().fills.keySet().stream().anyMatch(k -> k.contains("-p-a-sale")));
		site.advance(60_000);
		hybrid(b);
		settle(b);
		System.out.println("PROBE M2-b after B:" + probeTxns());
		a.net.pushBudget = Integer.MAX_VALUE;
		settle();
		// (A's closing of the rest of that stock is refused too, and goes again once the sale that holds some of it is here)
		site.advance(60_000);
		settle();
		System.out.println("PROBE M2-b after A resumed:" + probeTxns());
		synchronized (refusals)
		{
			System.out.println("PROBE M2-b refusals " + refusals);
		}
		boolean aSale = siteState().live.values().stream().anyMatch(t -> t.getClosedAt() == 1_796_991_000_000L);
		boolean bSale = siteState().live.values().stream().anyMatch(t -> t.getClosedAt() == 1_796_992_000_000L);
		System.out.println("PROBE M2-b A's 1.x sale counts: " + aSale + ", B's: " + bSale);
		for (Pc p : Arrays.asList(a, b))
		{
			System.out.println("PROBE M2-b " + p + " all-time profit " + p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(h("9911"))).join().getTotal().getProfit());
		}
		assertTrue("A's 1.x sale counts", aSale);
		assertTrue("B's 1.x sale counts", bSale);
		synchronized (refusals)
		{
			// the only refusals: A's 1.x results the site holds already, or whose units another sale holds
			refusals.removeIf(r -> r.contains("\"m\":\"legacy\"") && (r.contains(" IMMUTABLE ") || r.contains(" OVER_ALLOCATED ")));
		}
		check("M2-b");
	}

	/** The same, and the disk fails right after the moved results were written: they are moved once, and none is lost. */
	@Test
	public void aWriteFailsWhileResultsMove() throws Exception
	{
		Assume.assumeTrue("corpus not found", Files.isRegularFile(RuntimeFixture.corpus().resolve("TakinaInoue.json")));
		Pc a = pc("A");
		Pc b = pc("B");
		probeFiles(a, b);
		carryProbe = true;
		hybrid(a);
		settle();
		a.offer(h("9911"), PROBE_ITEM, false, 3, 1_300);
		settle();
		site.advance(60_000);
		b.net.offline = true;
		hybrid(b);
		int[] failed = {0};
		b.rt.ledgerStore().onJournaled((hash, lines) ->
		{
			if (lines.stream().anyMatch(s -> s.getRecord() instanceof TransactionRecord && ((TransactionRecord) s.getRecord()).getId().endsWith(".m"))
				&& ++failed[0] == 1)
			{
				throw new IllegalStateException("disk full (test)");
			}
			b.rt.noteBuys(hash, lines);
		});
		b.net.offline = false;
		settle();
		site.advance(24 * 3_600_000L);
		settle();
		assertEquals("failed once, then moved", 2, failed[0]);
		assertTrue("B's 1.x sale still counts", siteState().live.values().stream().anyMatch(t -> t.getClosedAt() == 1_796_992_000_000L));
		Pc c = pc("C");
		c.start();
		settle(c);
		check("moved after a failed write");
	}

	/** Shared base stock on both PCs' 1.x files, then a sale of it on each (different offers). */
	private void divergedOffers(Pc a, Pc b, String name) throws IOException
	{
		divergedOffers(a, b.root.resolve(name + ".json"));
		Path af = a.root.resolve(name + ".json");
		RuntimeFixture.addV1Offer(af, run + "-m2-a-sale", 0, false, 3, 1_100, 1_796_991_000_000L);
	}

	private void divergedOffers(Pc a, Path bFile) throws IOException
	{
		Path af = a.root.resolve(a.root.toFile().list((d, n) -> n.endsWith(".json"))[0]);
		for (Path f : Arrays.asList(af, bFile))
		{
			RuntimeFixture.addV1Offer(f, run + "-m2-base-buy", 0, true, 10, 1_000, 1_796_990_000_000L);
		}
		RuntimeFixture.addV1Offer(bFile, run + "-m2-b-sale", 0, false, 4, 1_200, 1_796_992_000_000L);
	}

	// ------------------------------------------------------------------ a 1.x file under an old name

	private String wrong;
	private String right;
	private Map<String, Long> wrongHad;
	private Map<String, Long> rightHad;
	private Map<String, Long> fromFile;
	private String wrongView;

	/** The account it is given to has a 1.x file of its own. */
	private boolean ownFileToo;
	/** That file has a history, and was upgraded this way before the account synced; null: an empty one. */
	private MigrationMode ownFileAs;
	/** So has the other one. */
	private boolean otherFileToo;

	/** A PC with the 1.x file of a name nobody logs in under any more, and two accounts, one of which it is. */
	private Pc withAnOldName(long seed, boolean signedIn) throws Exception
	{
		wrong = h("9811");
		right = h("9812");
		Pc a = pc("A");
		a.waitsForOthers = true;
		a.signedIn = signedIn;
		oldName(a, seed);
		if (ownFileAs != null)
		{
			Files.move(a.root.resolve(a.seedFuzz(seed + 1, 25, wrong) + ".json"), a.root.resolve("Wrong.json"));
			a.signedIn = false;
		}
		else if (ownFileToo)
		{
			a.seedEmpty("Wrong", wrong);
		}
		if (otherFileToo)
		{
			a.seedEmpty("Right", right);
		}
		a.start();
		readsTheFile(a);
		if (ownFileAs != null)
		{
			a.awaitUpgraded("Wrong");
			assertTrue(a.rt.rebuild(wrong, ownFileAs, null, null).join());
			settle();
			a.signedIn = signedIn;
			later();
		}
		plays(a, wrong);
		a.flip(wrong, LOGS, 10, 100, 130);
		a.offer(wrong, LOGS, true, 5, 100);
		leaves(a, wrong);
		plays(a, right);
		a.flip(right, LOGS, 20, 100, 130);
		leaves(a, right);
		if (signedIn)
		{
			check("both played");
			assertEquals("their results are on the site", true, ownFileAs != null ? siteState().live.size() > 4 : siteState().live.size() == 2);
		}
		wrongHad = counted(a.rt, wrong);
		rightHad = counted(a.rt, right);
		wrongView = a.view(Collections.singleton(wrong));
		assertTrue(ownFileAs != null ? wrongHad.size() > 20 : wrongHad.size() == 3);
		return a;
	}

	/** Units of the trades that count, by trade. */
	private static Map<String, Long> counted(V2Runtime rt, String hash)
	{
		return rt.read(() ->
		{
			Map<String, Long> units = new TreeMap<>();
			Map<String, TradeRecord> trades = new TreeMap<>();
			Set<String> refs = new HashSet<>();
			if (rt.ledgerStore().accounts().contains(hash))
			{
				rt.ledgerStore().loadAll(hash, (StoredRecord r) ->
				{
					if (r.getRecord() instanceof TradeRecord)
					{
						trades.merge(((TradeRecord) r.getRecord()).getId(), (TradeRecord) r.getRecord(),
							(x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
					}
					else if (r.getRecord() instanceof FillRecord && refs.add(((FillRecord) r.getRecord()).ref()))
					{
						units.merge(((FillRecord) r.getRecord()).getTradeId(), ((FillRecord) r.getRecord()).getQty(), Long::sum);
					}
				});
			}
			trades.values().stream().filter(TradeRecord::isDeleted).forEach(t -> units.remove(t.getId()));
			return units;
		}).join();
	}

	private String oldFile;
	/** The id of a last purchase in the file, nothing of it sold; null: none. */
	private String heldInTheFile;
	/** The file has an offer open in every slot, with and without units so far. */
	private boolean openInTheFile;

	private void oldName(Pc p, long seed) throws Exception
	{
		oldFile = p.seedFuzz(seed, 25, right) + ".json";
		Path f = p.root.resolve(oldFile);
		if (heldInTheFile != null)
		{
			RuntimeFixture.addV1Offer(f, heldInTheFile, 0, true, 10, 1_000, 1_796_990_000_000L);
		}
		for (int slot = 0; openInTheFile && slot < 8; slot++)
		{
			addOpenOffer(f, run + "-open" + slot + "-" + seed, slot, slot % 3, 5, 1_000, 1_796_990_000_000L + slot);
		}
		if (fromBeforeIds)
		{
			beforeIds(p, oldFile.replace(".json", ""));
		}
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		if (fromBeforeIds)
		{
			o.getAsJsonArray("trades").forEach(t -> t.getAsJsonObject().getAsJsonObject("h").getAsJsonArray("sO")
				.forEach(e -> e.getAsJsonObject().remove("uuid")));
		}
		withoutIds = o.toString().getBytes(StandardCharsets.UTF_8);
		if (fromBeforeIds)
		{
			Files.write(f, withoutIds);
			giveIds(p, oldFile.replace(".json", ""));
			o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		}
		oldBytes = o.toString().getBytes(StandardCharsets.UTF_8);
		Files.write(f, oldBytes);
	}

	/** The file as 1.x left it. */
	private byte[] oldBytes;
	/** Its orders are from before 1.x gave them ids: each PC with a copy gave them other ones. */
	private boolean fromBeforeIds;
	private byte[] withoutIds;

	private void plays(Pc p, String hash) throws Exception
	{
		p.login(hash, hash.equals(wrong) ? "Wrong" : "Right");
		awaitTrue("opened", () -> p.rt.upgraded(hash));
		settle();
	}

	/** Not before the account's results are up: this PC writes them once the site knows it. */
	private void leaves(Pc p, String hash) throws Exception
	{
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		assertTrue(p + " writes " + hash + " " + p.engine.status() + p.net.routes + p.dumpItem(hash, LOGS)
			+ p.dump(Collections.singleton(hash), Collections.emptySet()), !p.signedIn || p.engine.isWriter(hash));
		p.logout(hash);
		settle();
	}

	private void readsTheFile(Pc p) throws Exception
	{
		awaitTrue("read", () -> p.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
	}

	private void readsTheFiles(Pc p) throws Exception
	{
		awaitTrue("read", () -> p.rt.statuses().values().stream().noneMatch(s -> s.getState() == MigrationStatus.State.QUEUED
			|| s.getState() == MigrationStatus.State.RUNNING));
	}

	private void claimsWrongly(Pc a) throws Exception
	{
		a.rt.claim(oldFile, wrong, "Wrong").join();
		settle();
		if (a.signedIn && pcs.stream().noneMatch(p -> p.net.offline))
		{
			check("claimed");
		}
		theFileCame(a, wrongHad);
		assertTrue(fromFile.size() > 20);
		assertEquals(fromFile.size() + wrongHad.size(), counted(a.rt, wrong).size());
		assertTrue(soldOfFile > 0 || ownFileAs == MigrationMode.HYBRID);
	}

	/** The account just took the file over: what it has besides {@code had} came with it. */
	private void theFileCame(Pc a, Map<String, Long> had) throws Exception
	{
		fromFile = counted(a.rt, wrong);
		fromFile.keySet().removeAll(had.keySet());
		soldOfFile = soldOfFile(a.localState(Collections.singleton(wrong)));
		Set<Integer> own = new TreeSet<>(), its = new TreeSet<>();
		a.rt.recentTrades(wrong, 0).join().forEach(t -> (fromFile.containsKey(t.getId()) ? its : own).add(t.getItemId()));
		its.removeAll(own);
		itemsOfFile = its;
	}

	/** The items of its trades that the account didn't trade itself. */
	private Set<Integer> itemsOfFile = Collections.emptySet();
	/** Units of the file's purchases that results have, as the claim left it. */
	private long soldOfFile;

	private long soldOfFile(State s)
	{
		return s.live.values().stream().filter(x -> x.getType() != TxKind.TRANSFER).flatMap(x -> x.getInputs().stream())
			.filter(x -> Refs.isFill(x.getRef()) && fromFile.containsKey(Refs.id(x.getRef()))).mapToLong(x -> x.getTo() - x.getFrom()).sum();
	}

	/** Every PC and the site have the file's trades once, under {@code owner} (null: under neither), and nothing else changed. */
	private void hasTheFile(String when, String owner) throws Exception
	{
		synchronized (refusals)
		{
			assertEquals(when, Collections.emptyList(), refusals);
		}
		Set<String> both = new TreeSet<>(Arrays.asList(wrong, right));
		State s = siteState();
		if (!ownFileToo && !pcs.get(0).net.offline)
		{
			assertEquals(when + ": sold units of the file", owner == null ? 0 : soldOfFile, soldOfFile(s));
		}
		String view = null;
		for (Pc p : pcs)
		{
			if (p.down || p.net.offline)
			{
				continue;
			}
			String who = when + ": " + p;
			assertEquals(who, plus(wrongHad, wrong.equals(owner)), counted(p.rt, wrong));
			assertEquals(who, plus(rightHad, right.equals(owner)), counted(p.rt, right));
			for (String hash : both)
			{
				assertEquals(who + ": what was given back isn't something the player deleted", 0, new TradeEdits(() -> p.rt, () -> java.time.ZoneOffset.UTC)
					.read(hash, 561).rows().stream().filter(r -> r.key.startsWith(TradeEdits.DELETED)).count());
			}
			State l = p.localState(both);
			assertEquals(who + " transactions" + NL + diff(s.liveJson, l.liveJson), s.liveJson, l.liveJson);
			assertEquals(who + NL + p.dumpItem(wrong, LOGS) + p.dumpItem(right, LOGS), s.profit,
				p.rt.engine().totals(0, Long.MAX_VALUE, both).join().getTotal().getProfit());
			view = view == null ? p.view(both) : view;
			assertEquals(who, "", lineDiff(view, p.view(both)));
			assertEquals(who, 0, p.ledger.rejectedWaiting() + p.ledger.refusedForGood());
			assertEquals(who, 0, repairs(p));
		}
	}

	private Map<String, Long> plus(Map<String, Long> had, boolean file)
	{
		Map<String, Long> out = new TreeMap<>(had);
		if (file)
		{
			out.putAll(fromFile);
		}
		return out;
	}

	/** It is this account's on that PC, and offered to nobody. */
	private void staysClaimed(String when, Pc p) throws Exception
	{
		assertEquals(when, oldFile, p.rt.takenOver(wrong).join().getFile());
		assertTrue(when, p.rt.claimable().isEmpty());
		assertEquals(when, plus(wrongHad, true), counted(p.rt, wrong));
		keepsAllForLater(when, p);
	}

	/** What a later version needs to move it: whose it was made and when, the file itself, and the account's folder from before. */
	private void keepsAllForLater(String when, Pc p) throws Exception
	{
		JsonObject c = p.rt.read(() -> p.rt.accountRuntime(wrong).store.state().claim().deepCopy()).join();
		assertEquals(when, oldFile, c.get("file").getAsString());
		assertTrue(when, c.get("at").getAsLong() > 0);
		// none where the account wasn't known before
		assertTrue(when, c.has("was") || p != pcs.get(0));
		Path before = c.has("was") ? p.root.resolve("accounts").resolve(c.get("was").getAsString()) : null;
		assertTrue(when + ": " + before, before == null || Files.isDirectory(before) && before.getFileName().toString().contains(".before-claim-"));
		com.flippingutilities.v2.storage.v1.V1Source now = com.flippingutilities.v2.storage.v1.V1Archive.source(
			Filepath.Unchecked.getRooted(p.root), wrong, p.rt.accountRuntime(wrong).v1.fileName());
		// the trades that came from the file are the ones it has: nothing else has to say so
		com.flippingutilities.v2.storage.v1.V1BackupFile.Content file = new com.flippingutilities.v2.storage.v1.V1BackupFile.Content(now);
		assertTrue(when, fromFile.keySet().stream().allMatch(file::has));
		assertTrue(when, wrongHad.keySet().stream().noneMatch(file::has));
		assertEquals(when, com.google.common.hash.Hashing.sha256().hashBytes(oldBytes).toString(), now.sha256());
	}

	/** No trade was ever deleted on the site. */
	private void nothingDeleted(String when) throws Exception
	{
		SyncWire.PullPage page;
		long at = 0;
		do
		{
			page = site.transport(user).pull("osrs", at, 10_000);
			at = page.getCursor();
			assertTrue(when, page.getRecords().stream().noneMatch(x -> x.getRecord() instanceof TradeRecord && ((TradeRecord) x.getRecord()).isDeleted()));
		}
		while (page.isHasMore());
	}

	/** How often this PC pulled one of them again from the start because the site refused its results. */
	private int repairs(Pc p)
	{
		return p.rt.read(() ->
		{
			int n = 0;
			for (String hash : new String[]{wrong, right})
			{
				AccountRuntime a = p.rt.accountRuntime(hash);
				JsonObject m = a == null ? null : a.store.state().section(LedgerSync.SECTION).getAsJsonObject(LedgerSync.MERGE);
				n += m == null || !m.has("repairs") ? 0 : m.get("repairs").getAsInt();
			}
			return n;
		}).join();
	}

	private void playsBoth(Pc p) throws Exception
	{
		for (String hash : new String[]{wrong, right})
		{
			plays(p, hash);
			Map<String, Long> had = hash.equals(wrong) ? wrongHad : rightHad;
			p.offer(hash, LOGS, true, 4, 100);
			had.put(p.lastTrade, 4L);
			p.offer(hash, LOGS, false, 4, 120);
			had.put(p.lastTrade, 4L);
			leaves(p, hash);
		}
	}

	private Pc brandNew() throws Exception
	{
		Pc c = pc("new");
		c.waitsForOthers = true;
		c.start();
		settle();
		return c;
	}

	/** Claimed before the first sync, without sync or with the line down: then the site and every PC have it once. */
	@Test
	public void aFileIsClaimedBeforeTheFirstSync() throws Exception
	{
		for (boolean signedOut : new boolean[]{true, false})
		{
			for (boolean own : new boolean[]{false, true})
			{
				ownFileToo = own;
				String what = (signedOut ? "signed out" : "offline") + (own ? ", with a file of its own" : "");
				Pc a = withAnOldName(181, !signedOut);
				a.net.offline = true;
				claimsWrongly(a);
				a.stop();
				a.restart();
				settle();
				staysClaimed(what, a);
				a.signedIn = true;
				a.net.offline = false;
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				hasTheFile(what, wrong);
				nothingDeleted(what);
				Pc b = brandNew();
				hasTheFile(what + ", a new PC", wrong);
				playsBoth(b);
				hasTheFile(what + ", played on", wrong);
				playsBoth(a);
				hasTheFile(what + ", played on", wrong);
				anotherUser();
			}
		}
	}

	/** Once the site has it, it stays: after a restart, a rebuild, a restore and days later, on every PC. */
	@Test
	public void aClaimedFileStays() throws Exception
	{
		Pc a = withAnOldName(191, true);
		claimsWrongly(a);
		staysClaimed("sent", a);
		hasTheFile("sent", wrong);
		a.stop();
		a.restart();
		settle();
		staysClaimed("after a restart", a);
		assertTrue(a.rt.rebuild(wrong, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
		settle();
		staysClaimed("rebuilt", a);
		hasTheFile("rebuilt", wrong);
		Path backup = a.root.resolve("since.jsonl");
		a.rt.backupTo(wrong, Filepath.Unchecked.getRooted(backup)).join();
		playsBoth(a);
		a.rt.restoreFrom(wrong, Filepath.Unchecked.getRooted(backup)).join();
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		staysClaimed("restored", a); // (what was played since came back from the site)
		hasTheFile("restored", wrong);
		a.signedIn = false;
		staysClaimed("signed out since", a);
		a.signedIn = true;
		days(2);
		staysClaimed("days later", a);
		hasTheFile("days later", wrong);
		nothingDeleted("days later");
		brandNew();
		hasTheFile("a new PC", wrong);
	}

	/**
	 * A step of the claim fails, or the client dies at it, while the accounts sync: every PC and the site have the old history or the whole
	 * new one, and the claim can be made afterwards. (Without sync: {@link ClaimStepsTest}.)
	 */
	@Test
	public void whateverFailsInAClaim() throws Exception
	{
		for (boolean own : new boolean[]{false, true})
		{
			ownFileToo = own;
			for (int n = 0; ; n++)
			{
				boolean dies = n % 2 == 1;
				Pc a = withAnOldName(211, true);
				Path[] left = {null};
				Steps s = dies ? Steps.copyAt(n, () -> left[0] = copy(a.root)) : Steps.fail(n, n % 4 == 0);
				a.net.offline = dies; // nothing of what the dead client didn't do gets there
				try (com.flippingutilities.v2.storage.DirFaults d = s.on())
				{
					a.rt.claim(oldFile, wrong, "Wrong").handle((v, x) -> null).join();
				}
				if (s.failed == null)
				{
					assertTrue("steps: " + n, n > 10);
					a.net.offline = false;
					anotherUser();
					break;
				}
				String what = (own ? "own file, " : "") + "step " + n + ", " + (dies ? "died before " : "failed: ") + s.failed;
				if (dies)
				{
					a.stop();
					com.google.common.io.MoreFiles.deleteDirectoryContents(a.root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					copy(left[0], a.root);
					a.net.offline = false;
					a.restart();
				}
				a.rt.tickNow().join();
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				boolean claimed = a.rt.takenOver(wrong).join() != null;
				fromFile = new TreeMap<>();
				if (claimed)
				{
					theFileCame(a, wrongHad);
					assertTrue(what, fromFile.size() > 20);
				}
				hasTheFile(what, claimed ? wrong : null);
				playsBoth(a);
				a.stop();
				a.restart();
				settle();
				hasTheFile(what + ", started again", claimed ? wrong : null);
				if (!claimed)
				{
					readsTheFile(a);
					Map<String, Long> had = wrongHad;
					a.rt.claim(oldFile, wrong, "Wrong").join();
					theFileCame(a, had);
				}
				assertTrue(a.rt.rebuild(wrong, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				staysClaimed(what, a);
				hasTheFile(what + ", claimed", wrong);
				brandNew();
				hasTheFile(what + ", a new PC", wrong);
				nothingDeleted(what);
				anotherUser();
			}
		}
	}

	/**
	 * The account was removed on the site (by the player, or its rows by hand) when it takes the file: the claim works here, the site gets
	 * nothing of it meanwhile, and all of it, with the file, once the account is allowed or sent again.
	 */
	@Test
	public void aFileIsClaimedByAnAccountRemovedOnTheSite() throws Exception
	{
		int seed = 231;
		for (boolean byHand : isFake() ? new boolean[]{false, true} : new boolean[]{false})
		{
			for (boolean own : new boolean[]{false, true})
			{
				// removed before the claim, or after it went up. (Not by hand then: what the claim's rebuild pulled counts as another PC's,
				// and "Send again" doesn't send that, as docs/v2/sync.md says)
				for (boolean before : byHand ? new boolean[]{true} : new boolean[]{true, false})
				{
					ownFileToo = own;
					String what = (byHand ? "deleted by hand" : "removed") + (before ? " before" : " after") + (own ? ", with a file of its own" : "");
					Pc a = withAnOldName(seed++, true);
					if (!before)
					{
						claimsWrongly(a);
					}
					if (byHand)
					{
						fake().delete(user, wrong);
					}
					else
					{
						a.net.removed.add(wrong);
					}
					if (before)
					{
						a.rt.claim(oldFile, wrong, "Wrong").join();
						theFileCame(a, wrongHad);
						assertTrue(what, fromFile.size() > 20);
					}
					plays(a, wrong);
					a.flip(wrong, WHIP, 2, 900, 950);
					a.logout(wrong);
					for (Map.Entry<String, Long> e : counted(a.rt, wrong).entrySet())
					{
						if (!fromFile.containsKey(e.getKey()))
						{
							wrongHad.put(e.getKey(), e.getValue());
						}
					}
					a.stop();
					a.restart();
					days(1);
					if (byHand)
					{
						assertEquals(what, Collections.singleton(right), siteState().accounts);
					}
					else if (before)
					{
						assertTrue(what, siteState().fills.keySet().stream().noneMatch(fromFile::containsKey));
					}
					staysClaimed(what, a);

					a.net.removed.remove(wrong);
					a.engine.sendAgain(wrong);
					settle();
					refusals.clear(); // the first push after the account was deleted by hand
					rounds(3, LEASE_OVER_MS);
					staysClaimed(what + ", sent again", a);
					hasTheFile(what + ", sent again", wrong);
					brandNew();
					playsBoth(a);
					hasTheFile(what + ", a new PC", wrong);
					nothingDeleted(what);
					anotherUser();
				}
			}
		}
	}

	private static Path copy(Path from)
	{
		try
		{
			Path to = Files.createTempDirectory("e2e-died-");
			copy(from, to);
			return to;
		}
		catch (IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Without the lock files: a dead client holds none. */
	private static void copy(Path from, Path to) throws IOException
	{
		try (java.util.stream.Stream<Path> all = Files.walk(from))
		{
			for (Path f : (Iterable<Path>) all::iterator)
			{
				Path t = to.resolve(from.relativize(f).toString());
				if (Files.isDirectory(f))
				{
					Files.createDirectories(t);
				}
				else if (!f.getFileName().toString().contains("lock"))
				{
					try
					{
						Files.copy(f, t, java.nio.file.StandardCopyOption.COPY_ATTRIBUTES);
					}
					catch (java.nio.file.NoSuchFileException e)
					{
						// a temporary file that went meanwhile
					}
				}
			}
		}
	}

	/**
	 * The claimed file has an open offer only, and 1.x saves it once more, further along. Another account then logs in under its name, here
	 * and on another PC: it gets nothing of it, and the order is on the site once.
	 */
	@Test
	public void aClaimedFileWithoutAFinishedOffer() throws Exception
	{
		for (boolean own : new boolean[]{false, true})
		{
			String what = own ? "with a file of its own" : "no file of its own";
			String other = h("9813");
			wrong = h("9811");
			Pc a = pc("A"), b = pc("B");
			a.waitsForOthers = b.waitsForOthers = true;
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, a.root, GSON);
			x.startEmpty("Old Name");
			V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, site.now() - 600_000);
			x.logout();
			if (own)
			{
				a.seedEmpty("Wrong", wrong);
			}
			a.start();
			b.start();
			a.slot = 1; // the order is in the first one
			awaitTrue("read", () -> !a.rt.claimable().isEmpty());
			plays(a, wrong);
			a.flip(wrong, LOGS, 10, 100, 130);
			leaves(a, wrong);
			a.rt.claim("Old Name.json", wrong, "Wrong").join();
			rounds(2, LEASE_OVER_MS);
			check(what + ", claimed");
			assertEquals(what, 20 + 40, units(a, wrong));

			x.login("Old Name");
			x.snapshot(o, 30, site.now());
			x.logout();
			a.rt.tickNow().join();
			a.rt.tickNow().join();
			for (Pc p : new Pc[]{a, b})
			{
				p.login(other, "Old Name");
				p.rt.tickNow().join();
				rounds(2, LEASE_OVER_MS);
				p.logout(other);
				rounds(2, LEASE_OVER_MS);
			}
			a.stop();
			a.restart();
			rounds(2, LEASE_OVER_MS);
			brandNew();
			check(what);
			assertTrue(what, a.rt.claimable().isEmpty());
			for (Pc p : pcs)
			{
				assertEquals(what + ": " + p, 20 + 70, units(p, wrong));
				assertEquals(what + ": " + p, 0, units(p, other));
			}
			nothingDeleted(what);
			anotherUser();
		}
	}

	/** Another account logs in under the file's name in the middle of the claim: it gets nothing of the file, on no PC and on the site. */
	@Test
	public void anotherAccountLogsInWhileAFileIsClaimed() throws Exception
	{
		int seed = 221;
		for (boolean own : new boolean[]{false, true})
		{
			ownFileToo = own;
			otherFileToo = true;
			String what = own ? "with a file of its own" : "no file of its own";
			Pc a = withAnOldName(seed++, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			b.start();
			String name = oldFile.substring(0, oldFile.length() - ".json".length());
			boolean[] in = {false};
			try (com.flippingutilities.v2.storage.DirFaults d = com.flippingutilities.v2.storage.DirFaults.refuse((from, to) ->
			{
				if (!in[0] && from.contains(".building") && to.equals(wrong))
				{
					in[0] = true;
					a.rt.onLogin(right, name, site.now());
					a.rt.tickNow().join();
				}
				return false;
			}))
			{
				claimsWrongly(a);
			}
			assertTrue(what, in[0]);
			a.rt.tickNow().join();
			a.offer(right, LOGS, true, 3, 100);
			rightHad.put(a.lastTrade, 3L);
			rounds(2, LEASE_OVER_MS);
			staysClaimed(what, a);
			hasTheFile(what, wrong);
			a.logout(right);
			b.login(right, name);
			b.offer(right, LOGS, false, 3, 120);
			rightHad.put(b.lastTrade, 3L);
			rounds(2, LEASE_OVER_MS);
			b.logout(right);
			a.stop();
			a.restart();
			rounds(2, LEASE_OVER_MS);
			brandNew();
			staysClaimed(what, a);
			hasTheFile(what + ", played on", wrong);
			nothingDeleted(what);
			anotherUser();
		}
	}

	/** Another PC gave the same file to the same account, and the site has it from there: before or after this one did. */
	@Test
	public void anotherPcSentTheFile() throws Exception
	{
		for (boolean before : new boolean[]{true, false})
		{
			String what = before ? "pulled before" : "pulled after";
			Pc a = withAnOldName(before ? 197 : 198, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			settle();
			readsTheFile(b);
			b.net.offline = !before;
			claimsWrongly(a);
			b.net.failPushes = true;
			if (!before)
			{
				b.rt.claim(oldFile, wrong, "Wrong").join();
				b.net.offline = false;
				b.tick();
			}
			else
			{
				settle();
				assertEquals(what, plus(wrongHad, true), counted(b.rt, wrong));
				b.net.offline = true;
				b.rt.claim(oldFile, wrong, "Wrong").join();
			}
			staysClaimed(what, b);
			b.net.offline = false;
			b.net.failPushes = false;
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			staysClaimed(what, a);
			staysClaimed(what, b);
			hasTheFile(what, wrong);
			nothingDeleted(what);
			anotherUser();
		}
	}

	/** The account gave it back on that PC: it is offered again, as it was. */
	private void isGivenBack(String when, Pc p) throws Exception
	{
		assertEquals(when, null, p.rt.takenOver(wrong).join());
		awaitTrue(when + ": offered", () -> p.rt.claimable().stream().anyMatch(c -> c.getFile().equals(oldFile)));
		assertEquals(when, Collections.singleton(wrong), p.rt.claimable().get(0).getNotOf());
		assertTrue(when, Arrays.equals(oldBytes, Files.readAllBytes(p.root.resolve(oldFile))));
	}

	private void later() throws Exception
	{
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
	}

	/** The claim is undone, before or after the site heard of it: nobody has the file's trades, then the right account does. */
	@Test
	public void aFileIsGivenBack() throws Exception
	{
		for (boolean own : new boolean[]{false, true})
		{
			for (String when : new String[]{"the site has it", "never sent", "undone offline", "undone signed out", "undone and claimed offline"})
			{
				ownFileToo = own;
				String what = when + (own ? ", own file" : "");
				Pc a = withAnOldName(221, true);
				Pc b = null;
				if (!when.equals("never sent"))
				{
					b = pc("B");
					b.waitsForOthers = true;
					b.start();
				}
				a.net.offline = when.equals("never sent");
				claimsWrongly(a);
				later();
				if (b != null)
				{
					hasTheFile(what, wrong);
				}
				a.net.offline |= when.contains("offline");
				a.signedIn = !when.contains("signed out");
				a.rt.unclaim(wrong).join();
				later();
				isGivenBack(what, a);
				if (when.endsWith("claimed offline"))
				{
					a.rt.claim(oldFile, right, "Right").join();
				}
				a.net.offline = false;
				a.signedIn = true;
				later();
				if (!when.endsWith("claimed offline"))
				{
					hasTheFile(what, null);
					isGivenBack(what, a);
					assertEquals(what, "", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
					playsBoth(a);
					if (b != null)
					{
						playsBoth(b);
					}
					a.stop();
					a.restart();
					later();
					hasTheFile(what + ", started again", null);
					isGivenBack(what + ", started again", a);
					a.rt.claim(oldFile, right, "Right").join();
					later();
				}
				hasTheFile(what + ", the right one", right);
				playsBoth(a);
				a.stop();
				a.restart();
				later();
				assertTrue(a.rt.rebuild(right, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
				later();
				hasTheFile(what + ", rebuilt", right);
				brandNew();
				hasTheFile(what + ", a new PC", right);
				check(what);
				anotherUser();
			}
		}
	}

	/**
	 * Offers were open in every slot when 1.x saved the file. The wrong account gave them back, and plays in those slots since: that doesn't
	 * end them as its own, before the right one has the file or after it, or while the right one gets it on another PC.
	 */
	@Test
	public void openOffersOfAFileThatIsGivenBack() throws Exception
	{
		openInTheFile = true;
		boolean own = false;
		for (String when : new String[]{"online", "played before", "away", "away since the undo"})
		{
			ownFileToo = own = !own;
			String what = when + (own ? ", own file" : "");
			Pc a = withAnOldName(221, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			readsTheFile(b);
			claimsWrongly(a);
			later();
			hasTheFile(what, wrong);
			a.net.offline = when.equals("away since the undo");
			a.rt.unclaim(wrong).join();
			later();
			if (a.net.offline)
			{
				inEverySlot(a);
				a.net.offline = false;
			}
			later();
			hasTheFile(what + ", given back", null);
			showsNothingOfTheFile(what, a);
			a.net.offline = when.equals("away");
			if (when.equals("played before"))
			{
				inEverySlot(a);
				hasTheFile(what, null);
			}
			Pc claims = when.startsWith("away") ? b : a;
			claims.rt.claim(oldFile, right, "Right").join();
			later();
			if (a.net.offline)
			{
				inEverySlot(a);
				a.net.offline = false;
				later();
			}
			hasTheFile(what + ", taken", right);
			showsNothingOfTheFile(what, a);
			inEverySlot(a);
			hasTheFile(what + ", the right one", right);
			inEverySlot(b);
			hasTheFile(what + ", played on the other PC", right);
			a.stop();
			a.restart();
			later();
			assertTrue(claims.rt.rebuild(right, MigrationMode.RECALC, null, null).join());
			later();
			assertEquals(own, a.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
			later();
			inEverySlot(a);
			hasTheFile(what + ", rebuilt", right);
			showsNothingOfTheFile(what, a);
			assertEquals(what, 1, a.rt.writeV1Copy(wrong).join().getWritten());
			String written = new String(Files.readAllBytes(a.root.resolve(a.rt.read(() -> a.rt.accountRuntime(wrong).v1.fileName()).join())),
				StandardCharsets.UTF_8);
			assertTrue(what, wrongHad.keySet().stream().allMatch(written::contains));
			assertTrue(what, fromFile.keySet().stream().noneMatch(written::contains));
			brandNew();
			hasTheFile(what + ", a new PC", right);
			check(what);
			anotherUser();
		}
	}

	/** What reads the wrong account's journal by itself doesn't have what was given back, though the site's older lines of it came after that. */
	private void showsNothingOfTheFile(String when, Pc p) throws Exception
	{
		for (CsvExporter.Kind kind : new CsvExporter.Kind[]{CsvExporter.Kind.TRADES, CsvExporter.Kind.FILLS})
		{
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			p.rt.exportCsv(wrong, kind, null, null, null, out).join();
			String csv = new String(out.toByteArray(), StandardCharsets.UTF_8);
			assertTrue(when, wrongHad.keySet().stream().allMatch(csv::contains));
			assertEquals(when + ": in the spreadsheet of " + kind, 0, fromFile.keySet().stream().filter(csv::contains).count());
		}
		assertEquals(when + ": known to the GE history", 0,
			p.rt.latestTrades(wrong, 100_000).join().stream().filter(t -> fromFile.containsKey(t.getId())).count());
		assertEquals(when + ": recent", 0,
			p.rt.recentTrades(wrong, 0).join().stream().filter(t -> !t.isDeleted() && fromFile.containsKey(t.getId())).count());
		for (int item : itemsOfFile)
		{
			assertNull(when + ": a last price of " + item + " in " + p.rt.snapshot().lastPrices(wrong, item) + NL + p.dumpItem(wrong, item),
				p.rt.lastPrices(wrong, item).join().lastBuyPrice());
		}
	}

	private void inEverySlot(Pc p) throws Exception
	{
		for (int i = 0; i < 4; i++)
		{
			playsBoth(p);
		}
	}

	/**
	 * A recipe flip of the file ended with its trade and came back with it, as a choice, which the player may have taken apart since. All of
	 * that goes with the file: whoever takes it over next has the flip as 1.x made it, the same account too.
	 */
	@Test
	public void aRecipeOf1xComesBackAndItsFileIsGivenBack() throws Exception
	{
		for (boolean synced : new boolean[]{true, false})
		{
			for (String since : new String[]{"back", "taken apart"})
			{
				String what = (synced ? "synced, " : "signed out, ") + since;
				wrong = h("9811");
				right = h("9812");
				Pc a = pc("A");
				a.waitsForOthers = true;
				a.signedIn = synced;
				oldNameWithARecipe(a);
				a.start();
				readsTheFile(a);
				for (String x : new String[]{wrong, right})
				{
					plays(a, x);
					a.flip(x, LOGS, 10, 100, 130);
					leaves(a, x);
				}
				long had = totalOf(a, wrong);
				long all = claimsAsIn1x(a, wrong, "Wrong");
				assertTrue(what, all > had);
				marked(a, wrong, "m1", true);
				later();
				back(a, wrong, "m1");
				later();
				assertEquals(what, all, totalOf(a, wrong));
				if (since.equals("taken apart"))
				{
					for (StoredRecord s : a.rt.engine().itemHistory(wrong, 4163).join().getFacts())
					{
						if (s.getRecord() instanceof DecisionRecord && ((DecisionRecord) s.getRecord()).isActive())
						{
							site.advance(60_000);
							a.rt.engine().append(wrong, Collections.singletonList(((DecisionRecord) s.getRecord()).toBuilder().revertedAt(site.now())
								.modifiedAt(site.now()).build())).join();
						}
					}
					later();
					assertEquals(what, had, totalOf(a, wrong));
				}
				a.rt.unclaim(wrong).join();
				later();
				assertEquals(what + ", given back", had, totalOf(a, wrong));
				assertEquals(what + ", taken over again", all, claimsAsIn1x(a, wrong, "Wrong"));
				if (synced)
				{
					check(what + ", taken over again");
				}
				a.rt.unclaim(wrong).join();
				later();
				assertEquals(what + ", the right one", all, claimsAsIn1x(a, right, "Right"));
				assertEquals(what, had, totalOf(a, wrong));
				if (synced)
				{
					check(what + ", the right one");
					brandNew();
					check(what + ", a new PC");
				}
				anotherUser();
			}
		}
	}

	/** The file came and went on one PC. The other one never heard of it, and the same account takes it over there. */
	@Test
	public void aRecipeOf1xInAFileThatWasGivenBackElsewhere() throws Exception
	{
		wrong = h("9811");
		right = h("9812");
		Pc a = pc("A"), b = pc("B");
		for (Pc p : Arrays.asList(a, b))
		{
			p.waitsForOthers = true;
			oldNameWithARecipe(p);
			p.start();
			readsTheFile(p);
		}
		plays(a, wrong);
		a.flip(wrong, LOGS, 10, 100, 130);
		leaves(a, wrong);
		later();
		long had = totalOf(a, wrong);
		b.net.offline = true;
		site.advance(60_000);
		a.rt.claim(oldFile, wrong, "Wrong").join();
		later();
		long all = totalOf(a, wrong);
		assertTrue(all > had);
		a.rt.unclaim(wrong).join();
		later();
		assertEquals(had, totalOf(a, wrong));
		site.advance(60_000);
		b.rt.claim(oldFile, wrong, "Wrong").join();
		later();
		b.net.offline = false;
		later();
		later();
		assertEquals("B", all, totalOf(b, wrong));
		assertEquals("A", all, totalOf(a, wrong));
		check("claimed again elsewhere");
		assertTrue(b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
		later();
		assertEquals("B rebuilt", all, totalOf(b, wrong));
		assertEquals("of the recipe, nothing is an answer of the player's", 0, b.rt.unclaimPreview(wrong).join().getChoices());
		check("rebuilt");
		brandNew();
		check("a new PC");
	}

	/** A 1.x file nobody logs in under any more: two of five units bought made something that was sold. */
	private void oldNameWithARecipe(Pc p) throws Exception
	{
		long day = 86_400_000L, t = 1_690_000_000_000L;
		file(p, "Old Name", "none", recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, t, 3),
			4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
		Path f = p.root.resolve("Old Name.json");
		Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\"accountId\":\"none\",", "").getBytes(StandardCharsets.UTF_8));
		oldFile = "Old Name.json";
	}

	/** Takes the file over and keeps 1.x's results. The account's profit then. */
	private long claimsAsIn1x(Pc p, String x, String name) throws Exception
	{
		site.advance(60_000);
		p.rt.claim(oldFile, x, name).join();
		later();
		assertTrue(p.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
		later();
		return totalOf(p, x);
	}

	/**
	 * The account's own 1.x file was upgraded one way or the other before it synced. Once the wrong file is taken out again, its figures
	 * and how it was upgraded are what they were, and both PCs, the site and a new PC have the same total.
	 */
	@Test
	public void theOwnFileCountsAsBeforeOnceTheOtherIsGivenBack() throws Exception
	{
		for (MigrationMode as : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			ownFileToo = true;
			ownFileAs = as;
			String what = "own file " + as;
			Pc a = withAnOldName(281, true);
			String upgraded = upgraded(a);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve("Wrong.json"), b.root.resolve("Wrong.json"));
			b.start();
			b.awaitUpgraded("Wrong");
			later();
			check(what);
			countsAs(what, as);
			claimsWrongly(a);
			later();
			hasTheFile(what, wrong);
			String claimed = a.view(Collections.singleton(wrong));
			a.rt.unclaim(wrong).join();
			later();
			hasTheFile(what + ", given back", null);
			check(what + ", given back");
			countsAs(what + ", given back", as);
			for (Pc p : pcs)
			{
				assertEquals(what + ", given back: " + p, "", lineDiff(wrongView, p.view(Collections.singleton(wrong))));
			}
			assertEquals(what, upgraded, upgraded(a));
			assertTrue(a.rt.rebuild(wrong, as, null, null).join());
			later();
			check(what + ", rebuilt");
			assertEquals(what + ", rebuilt", "", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
			assertEquals(what + ", rebuilt", upgraded, upgraded(a));
			claimsWrongly(a);
			later();
			check(what + ", claimed again");
			for (Pc p : pcs)
			{
				assertEquals(what + ", claimed again: " + p, "", lineDiff(claimed, p.view(Collections.singleton(wrong))));
			}
			assertTrue(a.rt.rebuild(wrong, as, null, null).join());
			later();
			check(what + ", claimed again, rebuilt");
			assertEquals(what + ", claimed again, rebuilt", "", lineDiff(claimed, a.view(Collections.singleton(wrong))));
			a.rt.unclaim(wrong).join();
			later();
			hasTheFile(what + ", given back again", null);
			countsAs(what + ", given back again", as);
			assertEquals(what + ", given back again", upgraded, upgraded(a));
			a.rt.claim(oldFile, right, "Right").join();
			later();
			hasTheFile(what + ", the right one", right);
			brandNew();
			hasTheFile(what + ", a new PC", right);
			check(what);
			countsAs(what + ", a new PC", as);
			anotherUser();
		}
		ownFileAs = null;
	}

	private void countsAs(String when, MigrationMode as)
	{
		for (Pc p : pcs)
		{
			// (one that never had the file has nothing to say here)
			assertTrue(when + ": " + p + " " + upgraded(p), upgraded(p).startsWith(as.name() + ",") || !Files.exists(p.root.resolve("Wrong.json")));
		}
	}

	private String upgraded(Pc p)
	{
		return p.rt.statuses().values().stream().filter(s -> wrong.equals(s.getAccountHash()))
			.map(s -> s.getMode() + ", 1.x " + s.getV1AllTime() + ", 2.0 " + s.getV2AllTime()).findFirst().orElse("none");
	}

	/**
	 * The wrong account is removed on the site when the file goes, so the site can't hear that it did. The right one syncs all the same, the
	 * file's trades once the wrong one is allowed there again.
	 */
	@Test
	public void theWrongAccountIsRemovedOnTheSite() throws Exception
	{
		for (MigrationMode as : new MigrationMode[]{null, MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			for (boolean before : new boolean[]{true, false})
			{
				ownFileToo = as != null;
				ownFileAs = as;
				String what = "removed " + (before ? "before" : "after") + " the undo, own file " + as;
				Pc a = withAnOldName(as == null ? 241 : 251, true);
				claimsWrongly(a);
				later();
				if (before)
				{
					a.net.removed.add(wrong);
					plays(a, wrong);
					a.offer(wrong, LOGS, true, 3, 100);
					leaves(a, wrong);
					wrongHad.put(a.lastTrade, 3L);
					later();
					assertEquals(what, com.flippingutilities.v2.sync.SyncV2Status.AccountState.REMOVED, a.engine.status().getAccounts().get(wrong));
					wrongView = null;
				}
				a.net.offline = !before;
				a.rt.unclaim(wrong).join();
				later();
				a.net.removed.add(wrong);
				a.net.offline = false;
				a.rt.claim(oldFile, right, "Right").join();
				later();
				plays(a, right);
				a.offer(right, LOGS, true, 4, 100);
				leaves(a, right);
				rightHad.put(a.lastTrade, 4L);
				later();
				assertTrue(what + ": it syncs what it trades", siteState().fills.keySet().stream().anyMatch(f -> f.startsWith(a.lastTrade)));
				a.stop();
				a.restart();
				days(1);
				assertEquals(what, plus(rightHad, true), counted(a.rt, right));
				a.net.removed.remove(wrong);
				days(2);
				synchronized (refusals)
				{
					refusals.clear(); // (the file's trades were the wrong one's there until now)
				}
				later();
				hasTheFile(what + ", allowed again", right);
				if (wrongView != null)
				{
					assertEquals(what, "", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
				}
				playsBoth(a);
				brandNew();
				hasTheFile(what + ", a new PC", right);
				anotherUser();
			}
		}
		ownFileAs = null;
		ownFileToo = false;
	}

	/** The wrong account is switched off here before the site heard of the undo: the right one syncs, the file's trades once that one is on again. */
	@Test
	public void theWrongAccountIsOffWhenTheFileGoes() throws Exception
	{
		Pc a = withAnOldName(291, true);
		claimsWrongly(a);
		later();
		a.net.offline = true;
		a.rt.unclaim(wrong).join();
		a.rt.keepHere(wrong, true).join();
		a.rt.claim(oldFile, right, "Right").join();
		a.net.offline = false;
		later();
		plays(a, right);
		a.offer(right, LOGS, true, 4, 100);
		leaves(a, right);
		rightHad.put(a.lastTrade, 4L);
		later();
		assertTrue("it syncs what it trades", siteState().fills.keySet().stream().anyMatch(f -> f.startsWith(a.lastTrade)));
		a.stop();
		a.restart();
		later();
		a.rt.keepHere(wrong, false).join();
		days(2);
		synchronized (refusals)
		{
			refusals.clear(); // (the file's trades were the wrong one's there until now)
		}
		later();
		hasTheFile("on again", right);
		playsBoth(a);
		brandNew();
		hasTheFile("a new PC", right);
	}

	/** The claim made the site count the wrong account's past as 1.x did. Undone while the account is removed there, that goes too. */
	@Test
	public void theWayAClaimCountedGoesFromARemovedAccount() throws Exception
	{
		ownFileToo = false;
		Pc a = withAnOldName(241, false);
		claimsWrongly(a);
		assertTrue(a.rt.rebuild(wrong, MigrationMode.HYBRID, null, null).join());
		a.signedIn = true;
		later();
		later();
		assertTrue(a.rt.engine().frozenBefore(wrong).join() > 0);
		a.net.removed.add(wrong);
		a.engine.sendAgain(wrong);
		later();
		assertEquals(com.flippingutilities.v2.sync.SyncV2Status.AccountState.REMOVED, a.engine.status().getAccounts().get(wrong));
		a.rt.unclaim(wrong).join();
		later();
		a.net.removed.remove(wrong);
		days(2);
		later();
		hasTheFile("allowed again", null);
		assertEquals("", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
		assertEquals(MigrationMode.RECALC, a.rt.statusOf(wrong) == null ? MigrationMode.RECALC : a.rt.statusOf(wrong).getMode());
		playsBoth(a);
		brandNew();
		hasTheFile("a new PC", null);
	}

	/** What the site has of the wrong account and the right one: the file's trades are one's only ({@code of}). */
	private void goUpAs(String what, String of) throws Exception
	{
		synchronized (refusals)
		{
			assertEquals(what, Collections.emptyList(), refusals);
		}
		assertEquals(what, plus(wrongHad, wrong.equals(of)).size(), fillsOf(wrong, right));
		assertEquals(what, plus(rightHad, right.equals(of)).size(), fillsOf(right, wrong));
	}

	/** The right account has the trades in a 1.x file of its own, a copy of the old name's from before that one was taken over. */
	private void rightHasACopy(Pc p, boolean byName) throws Exception
	{
		if (!p.down)
		{
			p.stop();
		}
		copiedFile(p, oldFile.replace(".json", ""), "Right", right, 1_000);
		if (!byName)
		{
			p.characters.clear();
		}
		p.restart();
		if (!byName)
		{
			p.login(right, "Right");
		}
		awaitTrue("upgraded", () -> p.rt.upgraded(right));
		if (!byName)
		{
			p.logout(right);
		}
	}

	/**
	 * A file that was given back waits for its login again, and it can be the one that the right account's is a copy of: the player is asked.
	 * The trades go up once it is gone.
	 */
	private void asksAboutTheOldFile(String what, Pc p) throws Exception
	{
		assertEquals(what, new com.flippingutilities.v2.sync.SyncV2Status.Shared(oldFile, com.flippingutilities.v2.sync.SyncV2Status.Shared.Why.FILE),
			p.engine.status().getShares().get(right));
		goUpAs(what + ", asked", null);
		Files.delete(p.root.resolve(oldFile));
		p.rt.scanFilesForTest().join();
		later();
		later();
	}

	/** An old name's file is the wrong account's. The right one has never been here. */
	private Pc onlyTheWrongOne(long seed, boolean signedIn) throws Exception
	{
		wrong = h("9811");
		right = h("9812");
		Pc a = pc("A");
		a.waitsForOthers = true;
		a.signedIn = signedIn;
		oldName(a, seed);
		a.start();
		readsTheFile(a);
		plays(a, wrong);
		a.flip(wrong, LOGS, 10, 100, 130);
		leaves(a, wrong);
		wrongHad = counted(a.rt, wrong);
		rightHad = new TreeMap<>();
		claimsWrongly(a);
		later();
		return a;
	}

	/** What the wrong account's journal still has of a file it gave back holds nothing of the right one back, whatever the site knows. */
	@Test
	public void whatIsLeftOfTheWrongOneHoldsNothingBack() throws Exception
	{
		for (String when : new String[]{"synced", "synced, off meanwhile", "never synced"})
		{
			for (boolean again : when.equals("synced") ? new boolean[]{false, true} : new boolean[]{true})
			{
				String what = when + (again ? ", started again" : "");
				boolean never = when.equals("never synced");
				Pc a = onlyTheWrongOne(281, !never);
				a.net.offline = when.endsWith("meanwhile");
				a.rt.unclaim(wrong).join();
				later();
				rightHasACopy(a, false);
				later();
				if (again)
				{
					a.stop();
					a.restart();
				}
				a.signedIn = true;
				a.net.offline = false;
				later();
				later();
				asksAboutTheOldFile(what, a);
				goUpAs(what, right);
				assertEquals(what, Collections.emptyMap(), a.engine.status().getShares());
				assertFalse(what, a.rt.leftOut().contains(right) || a.rt.leftOut().contains(wrong));
				playsBoth(a);
				brandNew();
				check(what);
				anotherUser();
			}
		}
	}

	/** The site had the trades as the wrong account's, so the right one's stayed here. They go up once the wrong one gave them back. */
	@Test
	public void theSitesWordForTheWrongOneEndsWithTheUndo() throws Exception
	{
		for (String when : new String[]{"by its login", "by its name"})
		{
			for (boolean again : new boolean[]{false, true})
			{
				String what = when + (again ? ", started again" : "");
				Pc a = onlyTheWrongOne(282, true);
				Pc b = pc("B"); // (undone on another PC than the one that has it)
				b.waitsForOthers = true;
				Files.write(b.root.resolve(oldFile), oldBytes);
				boolean byName = when.contains("name");
				b.net.offline = byName; // (upgraded before it hears of the claim)
				b.start();
				later();
				rightHasACopy(b, byName);
				later();
				b.net.offline = false;
				later();
				later();
				goUpAs(what + ", held back", wrong);
				if (again)
				{
					b.stop();
				}
				a.rt.unclaim(wrong).join();
				later();
				if (again)
				{
					b.restart();
				}
				later();
				later();
				asksAboutTheOldFile(what, b);
				goUpAs(what, right);
				assertEquals(what, Collections.emptyMap(), b.engine.status().getShares());
				assertFalse(what, b.rt.leftOut().contains(right));
				playsBoth(b);
				later();
				brandNew();
				check(what);
				anotherUser();
			}
		}
	}

	/** The right account gets it on another PC, before or after the site heard that the wrong one gave it back; and the wrong one again. */
	@Test
	public void aFileIsGivenBackAndTakenOnAnotherPc() throws Exception
	{
		for (String when : new String[]{"after", "before", "offline", "and back"})
		{
			ownFileToo = false;
			Pc a = withAnOldName(231, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			settle();
			readsTheFile(b);
			b.net.offline = when.equals("offline");
			claimsWrongly(a);
			later();
			if (when.equals("before"))
			{
				a.net.offline = true;
				a.rt.unclaim(wrong).join();
				later();
				String said = b.rt.claim(oldFile, right, "Right").handle((v, x) -> String.valueOf(x)).join();
				assertTrue(said, said.contains("Wrong already has every trade of "));
				assertEquals(plus(rightHad, false), counted(b.rt, right));
				a.net.offline = false;
				later();
				hasTheFile(when, null);
				b.rt.claim(oldFile, right, "Right").join();
			}
			else if (when.equals("offline"))
			{
				// it never heard that the wrong one had it
				b.rt.claim(oldFile, right, "Right").join();
				later();
				b.net.offline = false;
				later();
				goUpAs("the site has them under the wrong one still", wrong);
				a.rt.unclaim(wrong).join();
				later();
				later();
			}
			else
			{
				a.rt.unclaim(wrong).join();
				later();
				hasTheFile(when, null);
				b.rt.claim(oldFile, right, "Right").join();
			}
			later();
			hasTheFile(when + ", the right one", right);
			playsBoth(b);
			playsBoth(a);
			hasTheFile(when + ", played on", right);
			if (when.equals("and back"))
			{
				b.rt.unclaim(right).join();
				later();
				hasTheFile("nobody", null);
				a.rt.claim(oldFile, wrong, "Wrong").join();
				later();
				hasTheFile("the first one again", wrong);
				playsBoth(b);
			}
			brandNew();
			hasTheFile(when + ", a new PC", when.equals("and back") ? wrong : right);
			check(when);
			anotherUser();
		}
	}

	/** The file was claimed for the same account on both PCs, or on one of them only after the other gave it back. */
	@Test
	public void twoPcsHaveTheFileThatIsGivenBack() throws Exception
	{
		for (String how : new String[]{"rebuilt there", "given back there too", "claimed there after all"})
		{
			ownFileToo = false;
			Pc a = withAnOldName(271, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			settle();
			readsTheFile(b);
			claimsWrongly(a);
			later();
			boolean after = how.equals("claimed there after all");
			if (!after)
			{
				b.rt.claim(oldFile, wrong, "Wrong").join();
				later();
			}
			hasTheFile(how, wrong);
			a.rt.unclaim(wrong).join();
			later();
			hasTheFile(how + ", given back", null);
			isGivenBack(how, a);
			if (how.equals("rebuilt there"))
			{
				assertTrue(b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
				later();
				hasTheFile(how, null);
			}
			else if (!after)
			{
				b.rt.unclaim(wrong).join();
				later();
				hasTheFile(how, null);
				isGivenBack(how, b);
			}
			String owner = after ? wrong : right;
			(after ? b : a).rt.claim(oldFile, owner, after ? "Wrong" : "Right").join();
			later();
			hasTheFile(how + ", claimed again", owner);
			playsBoth(b);
			playsBoth(a);
			b.stop();
			b.restart();
			later();
			// (without a 1.x file there is nothing to rebuild it from)
			assertEquals(!how.equals("given back there too"), b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
			later();
			hasTheFile(how + ", played on", owner);
			brandNew();
			hasTheFile(how + ", a new PC", owner);
			check(how);
			anotherUser();
		}
	}

	/**
	 * Two PCs have copies of a file whose old orders got other ids on each. The second one took the site's ids for them when its account took the
	 * file over: they are the file's under both, when it is given back on either PC and whoever claims it next.
	 */
	@Test
	public void aFileWhoseOldOrdersTookTheSitesIdsIsGivenBack() throws Exception
	{
		fromBeforeIds = true;
		for (String what : new String[]{"there, claimed there", "there, claimed on the first, own file", "on the first, claimed there, own file",
			"on the first, by the same one there"})
		{
			boolean own = what.endsWith("own file");
			ownFileToo = own;
			Pc a = withAnOldName(291, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.write(b.root.resolve(oldFile), withoutIds);
			giveIds(b, oldFile.replace(".json", ""));
			b.start();
			settle();
			readsTheFile(b);
			claimsWrongly(a);
			later();
			b.rt.claim(oldFile, wrong, "Wrong").join();
			renamed(b);
			later();
			hasTheFile(what + ", claimed on both", wrong);
			Map<String, String> taken = b.rt.read(() -> b.rt.accountRuntime(wrong).v1.takenIds()).join();
			assertTrue(what, new HashSet<>(taken.values()).containsAll(fromFile.keySet()));
			if (own)
			{
				assertTrue(b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
				later();
				hasTheFile(what + ", rebuilt", wrong);
			}
			if (what.startsWith("there"))
			{
				// (it had them from the first one's claim before its own: they stay until that one is undone)
				assertEquals(what, 0, b.rt.unclaimPreview(wrong).join().getTrades());
				assertEquals(what, taken.size(), b.rt.unclaimPreview(wrong).join().getSentBefore());
				b.rt.unclaim(wrong).join();
				renamed(b);
				hasTheFile(what + ", given back there", wrong);
			}
			assertEquals(what, taken.size(), a.rt.unclaimPreview(wrong).join().getTrades());
			assertEquals(what, 0, a.rt.unclaimPreview(wrong).join().getSentBefore());
			a.rt.unclaim(wrong).join();
			renamed(a, b);
			hasTheFile(what + ", given back", null);
			for (Pc p : pcs)
			{
				// (without a file there is nothing to rebuild it from)
				assertEquals(what, own && p == a || p.rt.takenOver(wrong).join() != null, p.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
			}
			renamed(a, b);
			hasTheFile(what + ", rebuilt without it", null);
			String owner = what.contains("same") ? wrong : right;
			Pc next = what.contains("claimed there") || what.contains("same") ? b : a;
			if (next.rt.takenOver(wrong).join() != null)
			{
				next.rt.unclaim(wrong).join(); // (it was given back on the other one only)
				renamed(a, b);
				hasTheFile(what + ", given back on both", null);
			}
			next.rt.claim(oldFile, owner, owner.equals(wrong) ? "Wrong" : "Right").join();
			renamed(a, b);
			hasThoseOrders(what + ", claimed again", owner);
			playsBoth(a);
			playsBoth(b);
			assertTrue(next.rt.rebuild(owner, MigrationMode.RECALC, null, null).join());
			renamed(a, b);
			hasThoseOrders(what + ", played on", owner);
			brandNew();
			hasThoseOrders(what + ", a new PC", owner);
			anotherUser();
		}
	}

	/** Like {@link #hasTheFile}, whatever ids the orders have. */
	private void hasThoseOrders(String when, String owner) throws Exception
	{
		check(when);
		for (Pc p : pcs)
		{
			for (String hash : new String[]{wrong, right})
			{
				List<Long> units = new ArrayList<>(plus(hash.equals(wrong) ? wrongHad : rightHad, hash.equals(owner)).values());
				List<Long> has = new ArrayList<>(counted(p.rt, hash).values());
				Collections.sort(units);
				Collections.sort(has);
				assertEquals(when + ": " + p + (hash.equals(wrong) ? " wrong" : " right"), units, has);
			}
			assertEquals(when + ": " + p, 0, p.ledger.rejectedWaiting() + p.ledger.refusedForGood());
		}
	}

	/** Units of the file were moved to another account, which gets the file later: the move counts no more, on every PC. */
	@Test
	public void aMoveOfUnitsOfAFileThatIsGivenBack() throws Exception
	{
		for (boolean offline : new boolean[]{false, true})
		{
			ownFileToo = false;
			heldInTheFile = run + "-held";
			Pc a = withAnOldName(261, true);
			String held = heldInTheFile;
			heldInTheFile = null;
			Pc b = pc("B");
			b.waitsForOthers = true;
			b.start();
			claimsWrongly(a);
			later();
			String view = a.view(Collections.singleton(right));
			a.rt.engine().apply(wrong, DecisionRecord.builder().id(user + "-moved").account(wrong).type(DecisionType.EDIT).op(DecisionOp.TRANSFER)
				.ref("f:" + held + ":0").from(2L).to(5L).toAccount(right).madeAt(site.now()).origin(Origin.USER).build(),
				a.trades(wrong).stream().filter(t -> t.getId().equals(held)).findFirst().get().getItemId()).join();
			later();
			check("moved");
			assertFalse(view.equals(a.view(Collections.singleton(right))));
			assertEquals(1, a.rt.unclaimPreview(wrong).join().getChoices());
			a.net.offline = offline;
			a.rt.unclaim(wrong).join();
			later();
			assertEquals("", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
			assertEquals("", lineDiff(view, a.view(Collections.singleton(right))));
			a.rt.claim(oldFile, right, "Right").join();
			later();
			a.net.offline = false;
			later();
			hasTheFile("the right one", right);
			check("the right one");
			assertEquals("", lineDiff(wrongView, a.view(Collections.singleton(wrong))));
			brandNew();
			hasTheFile("a new PC", right);
			check("a new PC");
			anotherUser();
		}
	}

	/** An older site would delete the trades for good: it hears of it once it can give them to another account. */
	@Test
	public void theSiteCannotMoveTradesYet() throws Exception
	{
		Assume.assumeTrue("the real one can", isFake());
		Pc a = withAnOldName(241, true);
		claimsWrongly(a);
		later();
		fake().tradeMoves = false;
		a.stop();
		a.restart();
		later();
		a.rt.unclaim(wrong).join();
		later();
		isGivenBack("held back", a);
		nothingDeleted("held back");
		a.rt.claim(oldFile, right, "Right").join();
		playsBoth(a);
		days(2);
		nothingDeleted("held back");
		assertEquals(plus(wrongHad, false), counted(a.rt, wrong));
		assertEquals(plus(rightHad, true), counted(a.rt, right));
		a.stop();
		a.restart();
		later();
		nothingDeleted("held back");
		fake().tradeMoves = true;
		a.stop();
		a.restart();
		later();
		hasTheFile("sent", right);
		brandNew();
		hasTheFile("a new PC", right);
		check("sent");
	}

	/** A step of it fails, or the client dies at it, while the accounts sync. (Without sync: {@link UnclaimStepsTest}.) */
	@Test
	public void whateverFailsWhenAFileIsGivenBack() throws Exception
	{
		for (boolean own : new boolean[]{false, true})
		{
			ownFileToo = own;
			for (int n = 0; ; n++)
			{
				boolean dies = n % 2 == 1;
				Pc a = withAnOldName(251, true);
				claimsWrongly(a);
				later();
				Path[] left = {null};
				Steps s = dies ? Steps.copyAt(n, () -> left[0] = copy(a.root)) : Steps.fail(n, n % 4 == 0);
				a.net.offline = dies; // nothing of what the dead client didn't do gets there
				try (com.flippingutilities.v2.storage.DirFaults d = s.on())
				{
					a.rt.unclaim(wrong).handle((v, x) -> null).join();
				}
				if (s.failed == null)
				{
					assertTrue("steps: " + n, n > 10);
					a.net.offline = false;
					anotherUser();
					break;
				}
				String what = (own ? "own file, " : "") + "step " + n + ", " + (dies ? "died before " : "failed: ") + s.failed;
				if (dies)
				{
					a.stop();
					com.google.common.io.MoreFiles.deleteDirectoryContents(a.root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					copy(left[0], a.root);
					a.net.offline = false;
					a.restart();
				}
				a.rt.tickNow().join();
				later();
				boolean claimed = a.rt.takenOver(wrong).join() != null;
				hasTheFile(what, claimed ? wrong : null);
				playsBoth(a);
				a.stop();
				a.restart();
				later();
				hasTheFile(what + ", started again", claimed ? wrong : null);
				if (claimed)
				{
					a.rt.unclaim(wrong).join();
					later();
				}
				isGivenBack(what, a);
				hasTheFile(what + ", given back", null);
				a.rt.claim(oldFile, right, "Right").join();
				later();
				hasTheFile(what + ", the right one", right);
				brandNew();
				hasTheFile(what + ", a new PC", right);
				check(what);
				anotherUser();
			}
		}
	}

	/**
	 * On a second PC RuneLite's list has the file's old name, as the claiming account's or another character's: either way the file's trades
	 * go up once, as those of the account that claimed it, and there is no third account.
	 */
	@Test
	public void aClaimedFileIsNotAnAccountOfItsOwnElsewhere() throws Exception
	{
		for (String when : new String[]{"pulled before", "upgraded before", "at once"})
		{
			for (boolean same : new boolean[]{true, false})
			{
				String what = when + (same ? ", the same account's name" : ", another character's name");
				ownFileToo = !same;
				Pc a = withAnOldName(when.equals("pulled before") ? 205 : when.equals("at once") ? 206 : 207, true);
				Pc b = pc("B");
				b.waitsForOthers = true;
				String z = same ? wrong : h("9813");
				b.characters.put(V2Runtime.nameKey(oldFile.replace(".json", "")), ids(z));
				if (when.equals("pulled before"))
				{
					b.start();
					claimsWrongly(a);
					settle();
					assertEquals(what, plus(wrongHad, true), counted(b.rt, wrong));
					Files.write(b.root.resolve(oldFile), oldBytes);
					b.rt.scanFilesForTest().join();
					awaitTrue(what, () -> b.rt.statuses().get(oldFile) == null || b.rt.statuses().get(oldFile).getState() != MigrationStatus.State.QUEUED
						&& b.rt.statuses().get(oldFile).getState() != MigrationStatus.State.RUNNING);
				}
				else
				{
					Files.write(b.root.resolve(oldFile), oldBytes);
					b.net.offline = true;
					b.start();
					b.awaitUpgraded(oldFile.replace(".json", ""));
					claimsWrongly(a);
					b.net.offline = false;
				}
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				a.rt.scanFilesForTest().join();
				b.stop();
				b.restart();
				// where the claim was made, the list has someone for both names: the copies it keeps are no accounts either
				a.stop();
				try (java.util.stream.Stream<Path> kept = Files.list(a.root.resolve("accounts").resolve(".1x")))
				{
					assertEquals(what, ownFileToo, kept.anyMatch(f -> f.getFileName().toString().startsWith("own-" + wrong)));
				}
				a.characters.put(V2Runtime.nameKey(oldFile.replace(".json", "")), ids(h("9815")));
				a.characters.put(V2Runtime.nameKey("Wrong"), ids(h("9815")));
				a.restart();
				readsTheFiles(a);
				days(2);
				assertEquals(what, ids(wrong, right), siteState().accounts);
				assertEquals(what, ids(wrong, right), new TreeSet<>(a.rt.ledgerStore().accounts()));
				synchronized (refusals)
				{
					assertEquals(what, Collections.emptyList(), refusals);
				}
				staysClaimed(what, a);
				nothingDeleted(what);
				State s = siteState();
				for (Pc p : pcs)
				{
					assertEquals(what + ": " + p, plus(wrongHad, true), counted(p.rt, wrong));
					assertEquals(what + ": " + p, rightHad, counted(p.rt, right));
					assertEquals(what + ": " + p, s.profit, p.rt.engine().totals(0, Long.MAX_VALUE, ids(wrong, right)).join().getTotal().getProfit());
				}
				for (com.flippingutilities.v2.runtime.Claims.Claimable c : b.rt.claimable())
				{
					String no = b.rt.claim(c.getFile(), right, null).handle((v, x) -> x == null ? "" : x.getMessage()).join();
					assertTrue(what + ": " + no, no.contains(" already has every trade of "));
				}
				Map<String, Long> twice = same ? new TreeMap<>() : counted(b.rt, z);
				assertTrue(what + ": counted twice on B, and synced", twice.isEmpty() || b.rt.leftOut().contains(z));
				ownFileToo = false;
				anotherUser();
			}
		}
	}

	/**
	 * B has the claimed file for its name only, and lost or never had the usual upgrade's note of that: the account came from the site before
	 * the file, the player had its past counted another way, or restored a backup that doesn't know. The claim arrives later: nothing of the
	 * file goes up for the wrong account.
	 */
	@Test
	public void aClaimAfterTheFileWasTakenForItsName() throws Exception
	{
		for (String how : new String[]{"added to one from the site", "counted another way", "restored"})
		{
			Pc a = withAnOldName(215, true);
			boolean fromTheSite = how.equals("added to one from the site");
			String z = fromTheSite ? right : h("9813");
			String name = oldFile.replace(".json", "");
			Pc b = pc("B");
			b.waitsForOthers = true;
			b.characters.put(V2Runtime.nameKey(name), ids(z));
			if (fromTheSite)
			{
				b.start();
				settle();
				assertEquals(how, rightHad, counted(b.rt, right));
			}
			Files.write(b.root.resolve(oldFile), oldBytes);
			b.net.offline = true;
			if (fromTheSite)
			{
				b.rt.scanFilesForTest().join();
			}
			else
			{
				b.start();
			}
			b.awaitUpgraded(name);
			assertTrue(how, counted(b.rt, z).size() > 20);
			if (how.equals("counted another way"))
			{
				assertTrue(b.rt.rebuild(z, MigrationMode.RECALC, null, null).join());
			}
			else if (how.equals("restored"))
			{
				// of a PC where the character logged in: there the file is its own
				Pc c = pc("C");
				c.signedIn = false;
				Files.write(c.root.resolve(oldFile), oldBytes);
				c.start();
				c.login(z, name);
				awaitTrue(how, () -> c.rt.upgraded(z));
				Filepath mine = Filepath.Unchecked.getRooted(c.root).joinSegment("mine.jsonl");
				c.rt.backupTo(z, mine).join();
				c.dispose();
				pcs.remove(c);
				b.rt.restoreFrom(z, mine).join();
			}
			b.stop();
			b.restart();
			readsTheFiles(b);
			claimsWrongly(a);
			b.net.offline = false;
			days(2);
			assertEquals(how, ids(wrong, right), siteState().accounts);
			synchronized (refusals)
			{
				assertEquals(how, Collections.emptyList(), refusals);
			}
			staysClaimed(how, a);
			assertEquals(how, rightHad, counted(a.rt, right));
			assertTrue(how, b.rt.leftOut().contains(z));
			nothingDeleted(how);
			anotherUser();
		}
	}

	/** RuneLite can be killed right after the player pressed, while the ledger is busy. */
	@Test
	public void aSwitchIsWrittenBeforeTheLedgerHasTime() throws Exception
	{
		Pc a = pc("A");
		String x = h("4191");
		a.signedIn = false;
		String name = a.seedFuzz(419, 40, x);
		a.start();
		a.awaitUpgraded(name);
		java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CompletableFuture<?> busy = a.rt.engine().submit(() -> go.await(60, java.util.concurrent.TimeUnit.SECONDS));
		java.util.concurrent.CompletableFuture<Void> pressed = a.rt.keepHere(x, true);
		try
		{
			awaitTrue("killed now, it is off at the next start", () -> new LeftOut(a.rt.profile()).contains(x));
			assertFalse(pressed.isDone());
		}
		finally
		{
			go.countDown();
		}
		pressed.join();
		busy.join();
	}

	/** The player switches a name off, and a login shows that it is another character's: nothing of its file goes up for that one either. */
	@Test
	public void aNameThatWasSwitchedOffStaysOff() throws Exception
	{
		for (String when : new String[]{"its file is upgraded", "its file is an account", "its file waits for its login", "its file waits, and RuneLite restarts"})
		{
			anotherUser();
			Pc a = pc("A");
			String was = h("4181"), is = h("4182");
			boolean waits = when.contains("waits");
			List<String> names = new ArrayList<>();
			names.add(a.seedFuzz(419, when.endsWith("upgraded") ? 4_000 : 100, was));
			if (waits)
			{
				a.seedFuzz(361, 3_000, h("4183")); // the one before them in the queue
				names.add(a.seedFuzz(420, 100, was));
			}
			for (String n : names)
			{
				forgetId(a, n);
				a.characters.put(V2Runtime.nameKey(n), ids(was));
			}
			a.signedIn = false;
			a.start();
			String name = names.get(0);
			if (when.endsWith("upgraded"))
			{
				awaitTrue(when, () -> a.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.RUNNING);
			}
			else if (!waits)
			{
				a.awaitUpgraded(name);
			}
			a.rt.keepHere(was, true).join();
			if (waits)
			{
				readsTheFiles(a);
			}
			if (when.endsWith("restarts"))
			{
				a.stop();
				a.restart();
				readsTheFiles(a);
			}
			String at = !waits ? name : a.rt.statuses().values().stream().filter(s -> s.getAccountHash() == null)
				.map(MigrationStatus::getDisplayName).findFirst().get();
			a.login(is, at);
			awaitTrue("opened", () -> a.rt.upgraded(is));
			readsTheFiles(a);
			assertTrue(when, a.rt.leftOut().contains(was));
			boolean itsOwn = !when.endsWith("account");
			assertEquals(when, itsOwn, a.rt.leftOut().contains(is));
			a.signedIn = true;
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			assertEquals(when, waits ? ids(h("4183")) : itsOwn ? ids() : ids(is), siteState().accounts);
			if (itsOwn)
			{
				a.rt.keepHere(is, false).join();
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				assertTrue(when, siteState().accounts.contains(is) && !siteState().accounts.contains(was));
				assertTrue(when, counted(a.rt, is).size() > 20);
				assertTrue(when, siteState().fills.keySet().containsAll(counted(a.rt, is).keySet()));
			}
		}
	}

	/** RuneLite's list has one character for the names of two files: one is upgraded for it, and the other waits for its login. */
	@Test
	public void twoFilesOfOneNameOnTheList() throws Exception
	{
		Pc a = pc("A");
		String x = h("9816");
		String one = a.seedFuzz(216, 60, x), two = a.seedFuzz(217, 60, x);
		for (String n : new String[]{one, two})
		{
			forgetId(a, n);
			a.characters.put(V2Runtime.nameKey(n), ids(x));
		}
		a.start();
		readsTheFiles(a);
		settle();
		List<String> waits = new ArrayList<>();
		a.rt.statuses().values().stream().filter(s -> s.getAccountHash() == null).forEach(s -> waits.add(s.getDisplayName()));
		assertEquals(String.valueOf(a.rt.statuses()), 1, waits.size());
		int before = counted(a.rt, x).size();
		a.login(x, waits.get(0));
		awaitTrue("joined at the login", () -> counted(a.rt, x).size() > before + 20);
		settle();
		check("one account");
		assertEquals(ids(x), siteState().accounts);
	}

	/** The claiming account's own file waits behind a large one when the claim is made, or the other way round: it has both, once. */
	@Test
	public void aFileIsClaimedWhileOthersWait() throws Exception
	{
		for (boolean listed : new boolean[]{false, true})
		{
			for (String when : new String[]{"at once", "makes way"})
			{
				String what = when + (listed ? ", its name is known" : "");
				wrong = h("9811");
				right = h("9812");
				Pc a = pc("A");
				a.waitsForOthers = true;
				String large = a.seedFuzz(208, 3_000, right);
				oldName(a, 209);
				String own = a.seedFuzz(210, 1_500, wrong), played = a.seedFuzz(211, 20, h("9814"));
				if (listed)
				{
					forgetId(a, own);
					a.characters.put(V2Runtime.nameKey(own), ids(wrong));
				}
				a.start();
				if (when.equals("makes way"))
				{
					awaitTrue(what, () -> a.rt.statuses().values().stream().anyMatch(s -> s.getState() == MigrationStatus.State.RUNNING));
					a.login(h("9814"), played);
				}
				java.util.concurrent.CompletableFuture<Void> claim = a.rt.claim(oldFile, wrong, "Wrong");
				// (its own file is imported when the claim came first: then it has no status of its own)
				awaitTrue(what, () -> a.rt.statuses().values().stream().noneMatch(s -> s.getState() == MigrationStatus.State.QUEUED
					|| s.getState() == MigrationStatus.State.RUNNING) && Arrays.asList(large, own, played).stream().allMatch(n ->
					a.rt.statuses().get(n + ".json") == null || a.rt.statuses().get(n + ".json").isUpgraded()));
				String said = claim.handle((v, x) -> x == null ? null : x.toString()).join();
				if (said != null)
				{
					System.out.println("[e2e] " + what + ": " + said);
					a.rt.claim(oldFile, wrong, "Wrong").join();
				}
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				check(what);
				assertEquals(what, ids(wrong, right, h("9814")), siteState().accounts);
				assertEquals(what, oldFile, a.rt.takenOver(wrong).join().getFile());
				Map<String, Long> has = counted(a.rt, wrong);
				assertTrue(what + ": " + has.size(), has.size() > 1_000);
				a.stop();
				a.restart();
				settle();
				assertEquals(what, has, counted(a.rt, wrong));
				readsTheFiles(a);
				assertEquals(what, Collections.emptyList(), a.rt.claimable());
				check(what + ", restarted");
				// neither the file, nor what the claim keeps of it, is an account: not even when RuneLite's list has someone for the names
				try (java.util.stream.Stream<Path> kept = Files.list(a.root.resolve("accounts").resolve(".1x")))
				{
					assertTrue(what, kept.anyMatch(f -> f.getFileName().toString().startsWith("claimed-" + wrong)));
				}
				a.stop();
				a.characters.put(V2Runtime.nameKey(oldFile.replace(".json", "")), ids(h("9815")));
				a.characters.put(V2Runtime.nameKey(own), ids(h("9815")));
				a.restart();
				readsTheFiles(a);
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				assertEquals(what, ids(wrong, right, h("9814")), siteState().accounts);
				assertEquals(what, ids(wrong, right, h("9814")), new TreeSet<>(a.rt.ledgerStore().accounts()));
				assertEquals(what, has, counted(a.rt, wrong));
				check(what + ", named otherwise");
				brandNew();
				check(what + ", a new PC");
				nothingDeleted(what);
				anotherUser();
			}
		}
	}

	/**
	 * The claiming account is linked with one another PC plays: units it had before, and units of the file, were moved there. Claiming
	 * writes nothing of the other account's results that its own PC writes, and those stay right on the site.
	 */
	@Test
	public void aLinkedAccountTakesAFile() throws Exception
	{
		int seed = 211;
		for (String there : new String[]{"plays", "is off", "is offline"})
		{
			for (boolean own : new boolean[]{false, true})
			{
				ownFileToo = own;
				String what = "the other PC " + there + (own ? ", a file of its own" : "");
				String held = heldInTheFile = run + "-held" + seed;
				Pc a = withAnOldName(seed++, true);
				heldInTheFile = null;
				Pc b = pc("B");
				b.waitsForOthers = true;
				b.start();
				site.advance(LEASE_OVER_MS);
				plays(b, right);
				plays(a, wrong);
				a.offer(wrong, WHIP, true, 5, 900);
				String buy = a.lastTrade;
				wrongHad.put(buy, 5L);
				settle();
				site.advance(10_000);
				a.rt.engine().apply(wrong, moved(wrong, "f:" + buy + ":0", 2, right, site.now()), WHIP).join();
				settle();
				site.advance(10_000);
				b.offer(right, WHIP, false, 2, 1_010);
				rightHad.put(b.lastTrade, 2L);
				rounds(6, 20_000);
				String was = siteResults(right);
				assertTrue(what + ": " + was, was.contains("FLIP 180"));
				check(what + ", before");

				b.net.offline = there.equals("is offline");
				if (there.equals("is off"))
				{
					b.stop();
				}
				Map<String, Long> before = counted(a.rt, wrong);
				a.rt.claim(oldFile, wrong, "Wrong").join();
				rounds(6, 20_000);
				theFileCame(a, before);
				assertTrue(what, fromFile.size() > 20);
				assertEquals(what + ", claimed", was, siteResults(right));

				// units of the file go to the other account, too
				a.rt.engine().apply(wrong, moved(wrong, "f:" + held + ":0", 2, right, site.now()),
					a.trades(wrong).stream().filter(t -> t.getId().equals(held)).findFirst().get().getItemId()).join();
				rounds(4, 20_000);
				if (there.equals("is off"))
				{
					b.start();
				}
				b.net.offline = false;
				rounds(4, LEASE_OVER_MS);
				b.offer(right, WHIP, true, 1, 900);
				rightHad.put(b.lastTrade, 1L);
				rounds(6, 20_000);
				staysClaimed(what, a);
				hasTheFile(what, wrong);
				linkedAgree(what);
				assertEquals(what, was, siteResults(right));
				nothingDeleted(what);
				anotherUser();
			}
		}
	}

	// ================================================================== the check

	private static final class State
	{
		/** Live transactions by id (encoded), voided ids, fill units per trade. */
		final Map<String, TransactionRecord> live = new TreeMap<>();
		final Map<String, String> liveJson = new TreeMap<>();
		final Set<String> voided = new TreeSet<>();
		/** Every result there was, on a PC. */
		final Set<String> results = new HashSet<>();
		final Map<String, Long> fills = new TreeMap<>();
		final Set<String> accounts = new TreeSet<>();
		final List<String> duplicates = new ArrayList<>();
		long profit;
	}

	/**
	 * A sale that found its purchases in two steps is two results where that happened, and one or two where the account was calculated in
	 * one go: until the PC that writes calculates it again, another can count one result more or fewer. The units and profit are the same.
	 */
	private boolean countsMayDiffer;

	/** Every PC has what the site has, but for the accounts that were deleted there ({@link Pc#deletedHere}). */
	private void check(String when) throws Exception
	{
		synchronized (refusals)
		{
			assertTrue(when + ": refusals " + refusals.subList(0, Math.min(20, refusals.size())) + " (" + refusals.size() + ")",
				refusals.isEmpty());
		}
		State all = siteState();
		Long summary = site.summaryProfit(user);
		if (summary != null)
		{
			assertEquals(when + ": site summary = sum of the site's transactions", all.profit, (long) summary);
		}
		Set<String> everywhere = new TreeSet<>(all.accounts);
		pcs.forEach(p -> everywhere.removeAll(p.deletedHere));
		String first = null;
		Pc firstPc = null;
		for (Pc p : pcs)
		{
			if (p.down)
			{
				continue;
			}
			State s = p.deletedHere.isEmpty() ? all : siteState(p.deletedHere);
			State l = p.localState(s.accounts);
			assertTrue(when + ": " + p + " duplicate fills " + l.duplicates, l.duplicates.isEmpty());
			if (!s.fills.equals(l.fills))
			{
				Set<String> odd = new TreeSet<>();
				for (String t : union(s.fills.keySet(), l.fills.keySet()))
				{
					if (!java.util.Objects.equals(s.fills.get(t), l.fills.get(t)))
					{
						odd.add(t);
					}
				}
				fail(when + ": " + p + " fills differ from the site's\n" + diff(s.fills, l.fills) + NL + p.dump(s.accounts, odd));
			}
			if (!s.liveJson.equals(l.liveJson))
			{
				Set<String> odd = new TreeSet<>();
				for (String t : union(s.liveJson.keySet(), l.liveJson.keySet()))
				{
					if (!java.util.Objects.equals(s.liveJson.get(t), l.liveJson.get(t)))
					{
						odd.add(t);
					}
				}
				fail(when + ": " + p + " transactions differ from the site's" + NL + diff(s.liveJson, l.liveJson) + NL
					+ p.dump(s.accounts, odd) + NL + "lease refusals " + leaseRefusals);
			}
			// (1.x's recipe flip that ended before the first sync stays here for its legs, with its void: the site has neither)
			l.voided.removeIf(id -> !s.voided.contains(id) && (id.startsWith("lr-") || id.startsWith("lc-")) && !s.live.containsKey(id));
			Set<String> voided = new TreeSet<>(s.voided);
			if (p.gaveAFileBack())
			{
				voided.retainAll(union(l.results, l.voided)); // (1.x's results on its trades aren't taken in again: nothing to void)
			}
			assertEquals(when + ": " + p + " voids", voided, l.voided);
			SyncV2Status.State says = p.engine.status().getState();
			if (says == SyncV2Status.State.WRITER || says == SyncV2Status.State.FOLLOWER || says == SyncV2Status.State.SYNCED)
			{
				assertEquals(when + ": " + p + " is done, and says so", Collections.emptySet(), p.engine.status().getSending());
			}
			String v = p.view(everywhere);
			if (countsMayDiffer)
			{
				v = v.replaceAll("(count|notFlips)=[0-9]+", "");
			}
			if (first == null)
			{
				first = v;
				firstPc = p;
			}
			else
			{
				if (!first.equals(v))
				{
					fail(when + ": " + p + " shows other numbers than " + firstPc + NL + lineDiff(first, v) + NL
						+ firstPc.dump(s.accounts, Collections.emptySet()) + p.dump(s.accounts, Collections.emptySet()));
				}
			}
			long profit = p.rt.engine().totals(0, Long.MAX_VALUE, s.accounts).join().getTotal().getProfit();
			assertEquals(when + ": " + p + " all-time profit = the site's" + (s.profit == profit ? "" : s.accounts.stream().map(q -> p.dump(Collections.singleton(q), Collections.emptySet()) + java.util.Arrays.stream(System.getProperty("v2.dump", "560").split(",")).map(d -> p.dumpItem(q, Integer.parseInt(d))).collect(java.util.stream.Collectors.joining(NL))).collect(java.util.stream.Collectors.joining(NL))), s.profit, profit);
			assertEquals(when + ": " + p + " rejected and waiting", 0, p.ledger.rejectedWaiting());
		}
		synchronized (refusals)
		{
			assertTrue(when + ": refusals " + refusals, refusals.isEmpty());
		}
	}

	private static String lineDiff(String a, String b)
	{
		List<String> x = Arrays.asList(a.split(NL)), y = Arrays.asList(b.split(NL));
		StringBuilder out = new StringBuilder();
		int n = 0;
		for (String l : x)
		{
			if (!y.contains(l) && n++ < 15)
			{
				out.append("  - ").append(l, 0, Math.min(l.length(), 4000)).append(NL);
			}
		}
		for (String l : y)
		{
			if (!x.contains(l) && n++ < 30)
			{
				out.append("  + ").append(l, 0, Math.min(l.length(), 4000)).append(NL);
			}
		}
		return out.toString();
	}

	private static <V> String diff(Map<String, V> site, Map<String, V> pc)
	{
		StringBuilder b = new StringBuilder();
		int n = 0;
		for (String id : new TreeSet<>(union(site.keySet(), pc.keySet())))
		{
			V x = site.get(id), y = pc.get(id);
			if (!java.util.Objects.equals(x, y) && n++ < 10)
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

	/** Everything the site holds for the user, pulled by a fresh client. */
	private State siteState() throws IOException
	{
		return siteState(Collections.emptySet());
	}

	private State siteState(Set<String> without) throws IOException
	{
		SyncTransport t = site.transport(user);
		State s = new State();
		Set<String> othersTxns = new HashSet<>();
		Map<String, TransactionRecord> txns = new TreeMap<>();
		Map<String, FillRecord> fills = new TreeMap<>();
		Set<String> given = new HashSet<>();
		long cursor = 0;
		try
		{
			while (true)
			{
				SyncWire.PullPage page = t.pull("osrs", cursor, 10_000);
				for (SyncWire.Remote r : page.getRecords())
				{
					LedgerRecord rec = r.getRecord();
					if (!(rec instanceof VoidRecord) && without.contains(LedgerSync.accountOf(rec)))
					{
						if (rec instanceof TransactionRecord)
						{
							othersTxns.add(((TransactionRecord) rec).getId());
						}
						continue;
					}
					if (rec instanceof TransactionRecord)
					{
						txns.put(((TransactionRecord) rec).getId(), (TransactionRecord) rec);
					}
					else if (rec instanceof TradeRecord && ((TradeRecord) rec).isGivenBack())
					{
						given.add(((TradeRecord) rec).getId());
					}
					else if (rec instanceof VoidRecord)
					{
						s.voided.add(((VoidRecord) rec).getTransactionId());
					}
					else if (rec instanceof FillRecord)
					{
						fills.put(((FillRecord) rec).ref(), (FillRecord) rec);
					}
					else if (rec instanceof AccountRecord)
					{
						s.accounts.add(((AccountRecord) rec).getId());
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
		s.voided.removeAll(othersTxns); // a void doesn't name its account
		fills.values().removeIf(f -> given.contains(f.getTradeId()));
		fills.values().forEach(f -> s.fills.merge(f.getTradeId(), f.getQty(), Long::sum));
		txns.forEach((id, x) ->
		{
			if (!s.voided.contains(id))
			{
				s.live.put(id, x);
				s.liveJson.put(id, encode(x));
				s.profit += x.getProfit() == null ? 0 : x.getProfit();
			}
		});
		return s;
	}

	// ================================================================== switching PCs

	/** What the GE shows of an order: at a login it changed while logged out. */
	private void shows(Pc p, String hash, String id, long filled, boolean atLogin)
	{
		long at = site.now();
		TradeRecord t = TradeRecord.builder().id(id).account(hash).itemId(560).buy(true).slot(3).offerPrice(100L).totalQty(1000)
			.filledQty(filled).spent(filled * 100).state(filled == 1000 ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(at)
			.updatedAt(at).source("plugin").build();
		p.rt.observe(hash, t, atLogin ? 0 : at, at, atLogin ? Quality.OFFLINE : Quality.LIVE);
		p.rt.read(() -> null).join();
		site.advanceQuietly(1_000);
	}

	private static long units(Pc p, String hash)
	{
		return p.localState(Collections.singleton(hash)).fills.values().stream().mapToLong(Long::longValue).sum();
	}

	/**
	 * One order over five logins, each time on the other PC a few seconds after the last one logged out, before that one's lines
	 * came. Each PC's tracker gives it an id of its own. Its 1,000 units count once on both PCs and the site.
	 */
	@Test
	public void anOrderThatMovesBetweenPcsCountsOnce() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("6101");
		for (Pc p : new Pc[]{a, b})
		{
			p.waitsForOthers = true;
			p.seedEmpty("Mover", x);
			p.start();
			p.awaitUpgraded("Mover");
		}
		settle();
		long filled = 100;
		for (int i = 0; i < 5; i++)
		{
			Pc p = i % 2 == 0 ? a : b;
			p.login(x, "Mover");
			// the GE as the last PC left it, then 100 more here
			if (i > 0)
			{
				shows(p, x, "seen-" + i, filled, true);
			}
			filled += i > 0 ? 100 : 0;
			shows(p, x, "seen-" + i, filled, false);
			long before = units(p, x);
			p.tick(); // the login's own pull
			p.logout(x);
			assertEquals("nothing of it was recorded before the pull", i == 0 ? 0 : before, before);
			assertEquals("login " + i, filled, units(p, x));
			assertTrue("the logout asked for a round", p.pushed > 0);
			p.tick(); // up
			site.advance(5_000);
		}
		a.login(x, "Mover");
		shows(a, x, "seen-last", 1000, true);
		a.tick();
		a.logout(x);
		settle();
		for (Pc p : new Pc[]{a, b})
		{
			assertEquals(p + p.dumpItem(x, 560), 1000, units(p, x));
			assertEquals(p + " holds one trade", 1, p.localState(Collections.singleton(x)).fills.size());
		}
		assertEquals(a.view(Collections.singleton(x)), b.view(Collections.singleton(x)));
	}

	// ------------------------------------------------------------------ one order recorded on two PCs that didn't know of each other

	/** Two PCs with an account that has nothing yet. */
	private String twoWith(String n) throws Exception
	{
		String x = h(n);
		for (String name : new String[]{"A", "B"})
		{
			Pc p = pc(name);
			p.waitsForOthers = true;
			p.seedEmpty("Mover", x);
			p.start();
			p.awaitUpgraded("Mover");
		}
		settle();
		return x;
	}

	/** Its units that count, by trade. */
	private static Map<String, Long> counted(Pc p, String hash, int item)
	{
		return p.rt.read(() ->
		{
			Map<String, Long> fills = new TreeMap<>();
			Map<String, TradeRecord> trades = new TreeMap<>();
			Set<String> refs = new HashSet<>();
			Map<String, DecisionRecord> decisions = new TreeMap<>();
			p.rt.ledgerStore().loadItem(hash, item, (StoredRecord r) ->
			{
				if (r.getRecord() instanceof DecisionRecord)
				{
					decisions.merge(((DecisionRecord) r.getRecord()).getId(), (DecisionRecord) r.getRecord(), (a, b) -> Edits.changedAt(b) >= Edits.changedAt(a) ? b : a);
				}
				if (r.getRecord() instanceof FillRecord && refs.add(((FillRecord) r.getRecord()).ref()))
				{
					fills.merge(((FillRecord) r.getRecord()).getTradeId(), ((FillRecord) r.getRecord()).getQty(), Long::sum);
				}
				else if (r.getRecord() instanceof TradeRecord)
				{
					trades.put(((TradeRecord) r.getRecord()).getId(), (TradeRecord) r.getRecord());
				}
			});
			fills.keySet().removeIf(t -> trades.get(t).isDeleted());
			decisions.values().stream().filter(d -> d.isActive() && d.getOp() == DecisionOp.DELETE_TRADE).forEach(d -> fills.remove(d.getTradeId()));
			return fills;
		}).join();
	}

	/** What this PC asks about orders that were recorded twice, perhaps. */
	private List<com.flippingutilities.v2.unresolved.Suggestion> oneOrTwo(Pc p, String key, String answer)
	{
		try (UnresolvedService review = new UnresolvedService(p.rt.engine(), UnresolvedService.Options.builder().clock(site::now).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			if (key != null)
			{
				review.accept(key, answer, null, false, false);
				review.fullPass();
			}
			return review.view().getSuggestions().stream().filter(s -> s.getKey().startsWith("broken:")).collect(java.util.stream.Collectors.toList());
		}
	}

	/** The same question on every PC. */
	private List<com.flippingutilities.v2.unresolved.Suggestion> askedEverywhere(String what)
	{
		List<com.flippingutilities.v2.unresolved.Suggestion> first = oneOrTwo(pcs.get(0), null, null);
		for (Pc p : pcs)
		{
			List<String> its = keys(oneOrTwo(p, null, null));
			String of = its.equals(keys(first)) ? "" : (its.isEmpty() ? keys(first) : its).get(0).split(":")[2].split("-")[0];
			assertEquals(what + ", on " + p + (of.isEmpty() ? "" : p.dumpItem(of, 560) + NL + "the first" + pcs.get(0).dumpItem(of, 560)), keys(first), its);
		}
		return first;
	}

	private static List<String> keys(List<com.flippingutilities.v2.unresolved.Suggestion> l)
	{
		return l.stream().map(com.flippingutilities.v2.unresolved.Suggestion::getKey).sorted().collect(java.util.stream.Collectors.toList());
	}

	/** "Remove the extra order", or "Both orders are real". */
	private void answers(Pc p, com.flippingutilities.v2.unresolved.Suggestion s, boolean one) throws Exception
	{
		assertFalse(keys(oneOrTwo(p, s.getKey(), one ? com.flippingutilities.v2.unresolved.AnswerId.DELETE : com.flippingutilities.v2.unresolved.AnswerId.LEAVE))
			.contains(s.getKey()));
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
	}

	private static long bought(Pc p, String hash)
	{
		return counted(p, hash, 560).values().stream().mapToLong(Long::longValue).sum();
	}

	private static long withoutAPurchase(Pc p, String hash)
	{
		long[] missing = p.rt.engine().snapshot().getUnresolved().get(hash);
		return missing == null ? 0 : missing[0];
	}

	/**
	 * An order filled further before the second PC saw it, or it was placed again on a third client: nothing tells. It counts twice, and
	 * both PCs ask the same. Either answer, on either PC, ends the question on both, and holds after a restart, on a new PC, when the
	 * account is calculated again, and when the order goes on. No sale is left without its purchase.
	 */
	@Test
	public void oneOrderOrTwoIsAskedOnce() throws Exception
	{
		int n = 6740;
		for (boolean one : new boolean[]{true, false})
		{
			for (int who = 0; who < 2; who++)
			{
				String what = (one ? "one order" : "two orders") + ", said on " + (who == 0 ? "A" : "B") + ": ", x = twoWith(String.valueOf(n++));
				Pc a = pcs.get(0), b = pcs.get(1);
				if (who == 0)
				{
					b.login(x, "Mover"); // (else its first login ever: when the units came is known from then on only)
					settle();
					b.logout(x);
					settle();
					site.advance(LEASE_OVER_MS);
				}
				a.net.offline = true;
				a.login(x, "Mover");
				shows(a, x, x + "-a", 300, false);
				trades(a, x, 560, false, 100, 150, site.now());
				a.logout(x);
				a.tick();
				site.advance(60_000);
				b.login(x, "Mover");
				settle();
				shows(b, x, x + "-b", 400, true);
				trades(b, x, 560, false, 250, 150, site.now());
				b.logout(x);
				a.net.offline = false;
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				check(what + "synced");
				List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere(what);
				assertEquals(what, 1, asked.size());
				assertEquals(what + "the one whose units the other has", 300, asked.get(0).getQty());
				answers(pcs.get(who), asked.get(0), one);
				for (String since : new String[]{"answered", "restarted", "calculated again", "a new PC"})
				{
					if (since.equals("restarted"))
					{
						for (Pc p : new Pc[]{a, b})
						{
							p.stop();
							p.restart();
						}
					}
					else if (since.equals("calculated again"))
					{
						assertTrue(pcs.get(1 - who).rt.rebuild(x, MigrationMode.RECALC, null, null).join());
					}
					else if (since.equals("a new PC"))
					{
						brandNew();
					}
					settle();
					site.advance(LEASE_OVER_MS);
					settle();
					check(what + since);
					assertEquals(what + since, Collections.emptyList(), keys(askedEverywhere(what + since)));
					for (Pc p : pcs)
					{
						assertEquals(what + since + " on " + p, (one ? 400 : 700) + 350, bought(p, x));
						assertEquals(what + since + ", every sale has its purchase on " + p + p.dumpItem(x, 560), 0, withoutAPurchase(p, x));
					}
				}
				// the order goes on
				b.login(x, "Mover");
				settle();
				shows(b, x, x + "-b", 700, true);
				b.logout(x);
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				check(what + "it went on");
				assertEquals(what, Collections.emptyList(), keys(askedEverywhere(what)));
				assertEquals(what, (one ? 700 : 1000) + 350, bought(a, x));
				startOver();
			}
		}
	}

	/**
	 * How an order of 1,000 went on that was running in both PCs' 1.x files: so many units in A's, in B's ("later": B saw it after A); what the
	 * logins showed then until it was over; all its units; what counts until it is answered (0: more than that); then the logins after the
	 * answer, and all units then. "a300": A finds 300 (" x" at the end: cancelled), "a+500": it watches, "a-": its slot is empty there,
	 * "up": B upgrades, "next400": A places another one just like it.
	 */
	private static final String[][] RUNNING_IN_1X = {
		{"it ends on one PC, and the other one finds its end", "300", "300", "up a300 a+1000", "1000", "1300", "b1000", "1000"},
		{"it ends on one PC, and its slot is empty on the other one", "300", "300", "up a300 a+1000", "1000", "1300", "b-", "1000"},
		{"by turns", "300", "300", "up a300 a+500 b500 b+700 a700 a+1000", "1000", "0", "b-", "1000"},
		{"it ends before the other one's first sync, and that finds its end", "300", "300", "a300 a+1000 up", "1000", "1300", "b1000", "1000"},
		{"it ends before the other one's first sync", "300", "300", "a300 a+1000 up", "1000", "1300", "b-", "1000"},
		{"the other file is behind, and finds its end", "300", "200", "up a300 a+1000", "1000", "1200", "b1000", "1000"},
		{"the other file is behind", "300", "200", "a300 a+1000 up", "1000", "1200", "b-", "1000"},
		{"the PC with the older file goes on", "300", "200", "up b300 b+1000", "1000", "1200", "a-", "1000"},
		{"the other file saw it later, and finds its end", "300", "400", "a400 a+1000 up", "1000", "1400", "b1000", "1000"},
		{"the other file saw it later", "300", "400", "up a400 a+1000", "1000", "1300", "b-", "1000"},
		{"it is cancelled as it was", "300", "300", "up a300x", "300", "600", "b-", "300"},
		{"then the next one just like it", "300", "300", "up a300 a+1000 next400", "1400", "1700", "b400 b+1000", "2000"},
		{"the other file is weeks old, and it was placed again since", "300", "300", "up a300 a+1000", "1300", "1300", "", "1300"},
	};

	/**
	 * An order was running at the upgrade, and both PCs' 1.x files have it, each under an id of its own. 1.x keeps no listed price, so nothing
	 * tells it from another one just like it: it counts twice, is never joined by itself, and is asked about once it is over on one PC, the same
	 * on every PC. Either answer holds on every PC, on a new one and when the account is calculated again, either way.
	 * {@code -Dv2.running.only=} picks some by a part of their name; with that or {@code -Dv2.running.all=true} each runs with every way to
	 * upgrade and both answers.
	 */
	@Test
	@Category(SlowTests.class)
	public void anOrderRunningInBoth1xFilesIsAsked() throws Exception
	{
		String suffix = folderSuffix, only = System.getProperty("v2.running.only", "").replace('_', ' ');
		MigrationMode[][] ways = {{MigrationMode.HYBRID, MigrationMode.HYBRID}, {MigrationMode.RECALC, MigrationMode.RECALC}, {MigrationMode.HYBRID, MigrationMode.RECALC},
			{MigrationMode.RECALC, MigrationMode.HYBRID}};
		boolean all = Boolean.getBoolean("v2.running.all") || !only.isEmpty();
		List<String> wrong = new ArrayList<>();
		for (int i = 0; i < RUNNING_IN_1X.length; i++)
		{
			String[] how = RUNNING_IN_1X[i];
			boolean old = how[0].contains("weeks");
			for (int k = 0; k < 2 * ways.length; k++)
			{
				boolean one = k < ways.length;
				if (how[0].contains(only) && (all || k == (i % 4) + (old ? 4 : 0) || i % 4 == 0 && k == 4 + i / 4) && !(one && old))
				{
					try
					{
						runningInBoth(how, ways[k % 4], one, all);
					}
					catch (AssertionError e)
					{
						wrong.add(String.valueOf(e.getMessage()));
					}
					startOver();
				}
			}
		}
		folderSuffix = suffix;
		assertEquals(wrong.size() + " wrong:" + NL + String.join(NL, wrong), 0, wrong.size());
	}

	private void runningInBoth(String[] how, MigrationMode[] way, boolean one, boolean all) throws Exception
	{
		folderSuffix = String.valueOf(folderRun++);
		String x = h(NEW_FOLDER), name = "Running" + folderSuffix, what = how[0] + ", " + Arrays.toString(way) + (one ? ", one order" : ", two orders") + ": ";
		boolean old = how[0].contains("weeks");
		long day = 86_400_000L, t = site.now() - (old ? 30 : 1) * day;
		int[] in = {Integer.parseInt(how[1]), Integer.parseInt(how[2])};
		Pc a = pc("A"), b = pc("B");
		String had = offerOf(folderSuffix + "old", 561, true, 10, 10, 1_000, t - day, 1);
		file(a, name, x, "", 561, had, 560, offerOf(folderSuffix + "a", 560, true, in[0], 1000, 100, old ? site.now() - day : t + 60_000, 3));
		file(b, name, x, "", 561, had, 560, offerOf(folderSuffix + "b", 560, true, in[1], 1000, 100, how[0].contains("later") ? t + 600_000 : t, 3));
		upgradedAs(a, x, name, way[0]);
		rounds();
		boolean over = false;
		for (String step : how[3].split(" "))
		{
			if (step.equals("up"))
			{
				upgradedAs(b, x, name, way[1]);
				if (way[0] != way[1])
				{
					inTheSitesWay(b, x);
				}
				rounds();
			}
			else
			{
				step(step.startsWith("b") ? b : a, x, name, step);
				over |= step.endsWith("1000") || step.endsWith("x");
			}
			if (!over && b.rt != null)
			{
				assertEquals(what + "it runs still, " + step, Collections.emptyList(), keys(askedEverywhere(what)));
			}
		}
		check(what + "synced");
		long real = Long.parseLong(how[4]), twice = Long.parseLong(how[5]);
		for (Pc p : pcs)
		{
			assertTrue(what + "counts " + bought(p, x) + " on " + p + p.dumpItem(x, 560), twice == 0 ? bought(p, x) > real : bought(p, x) == twice);
		}
		twice = bought(a, x);
		assertEquals(what, twice, bought(b, x));
		long closed = one ? 0 : twice + 10 - held(a, x);
		List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere(what);
		assertEquals(what + keys(asked) + a.dumpItem(x, 560), 1, asked.size());
		answers(way[0] == way[1] ? a : b, asked.get(0), one);
		rounds();
		runningNow(what + "answered", x, one ? real : twice, way[0], in, closed);
		if (one && !how[6].isEmpty())
		{
			for (String step : how[6].split(" "))
			{
				step(step.startsWith("b") ? b : a, x, name, step);
			}
			real = Long.parseLong(how[7]);
			runningNow(what + "then " + how[6], x, real, way[0], in, closed);
		}
		for (Pc p : new Pc[]{a, b})
		{
			for (MigrationMode m : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				if (all || p == a == (m == way[0]))
				{
					assertTrue(what, p.rt.rebuild(x, m, null, null).join());
					rounds();
					runningNow(what + "calculated again on " + p + ", " + m, x, one ? real : twice, way[0], in, closed);
				}
			}
		}
		brandNew();
		rounds();
		runningNow(what + "a new PC", x, one ? real : twice, way[0], in, closed);
		long stock = held(a, x);
		a.login(x, name);
		trades(a, x, 560, false, 50, 150, site.now());
		a.logout(x);
		rounds();
		check(what + "a sale");
		for (Pc p : pcs)
		{
			assertEquals(what + p, stock < 50 ? 50 : 0, withoutAPurchase(p, x)); // (closed at the upgrade)
		}
	}

	/** One of the steps of {@link #RUNNING_IN_1X}. */
	private void step(Pc p, String x, String name, String step) throws Exception
	{
		boolean next = step.startsWith("next"), live = next || step.contains("+"), empty = step.endsWith("-");
		if (!live || next)
		{
			site.advance(3_600_000L);
		}
		p.login(x, name);
		settle();
		long at = site.now(), units = empty ? 0 : Long.parseLong(step.replaceAll("[^0-9]", ""));
		if (step.endsWith("x"))
		{
			TradeRecord t = TradeRecord.builder().id(x + "-" + p.name).account(x).itemId(560).buy(true).slot(3).offerPrice(100L).totalQty(1000).filledQty(units)
				.spent(units * 100).state(TradeState.CANCELLED).createdAt(at).updatedAt(at).source("plugin").build();
			p.rt.observe(x, t.toBuilder().state(TradeState.ACTIVE).build(), 0, at, Quality.OFFLINE);
			site.advanceQuietly(1_000);
			p.rt.observe(x, t.toBuilder().updatedAt(site.now()).build(), site.now(), site.now(), Quality.LIVE);
		}
		else if (!empty && !live && units == 1000)
		{
			TradeRecord t = TradeRecord.builder().id(x + "-" + p.name).account(x).itemId(560).buy(true).slot(3).offerPrice(100L).totalQty(1000).filledQty(units)
				.spent(units * 100).state(TradeState.COMPLETE).createdAt(at).updatedAt(at).source("plugin").build();
			p.rt.observe(x, new com.flippingutilities.v2.storage.fills.OfferSeen(t, 0, at, Quality.OFFLINE, com.flippingutilities.v2.storage.fills.OfferSeen.Start.OVER));
		}
		else if (!empty)
		{
			shows(p, x, x + (next ? "-next" : "-" + p.name + (step.contains("400") && p.name.equals("B") ? "-next" : "")), units, !live);
		}
		if (!live)
		{
			// (another slot has something: a GE that is all empty hasn't loaded)
			List<com.flippingutilities.v2.storage.fills.SlotSnapshot> slots = new ArrayList<>();
			for (int i = 0; i < 8; i++)
			{
				slots.add(i == 0 ? new com.flippingutilities.v2.storage.fills.SlotSnapshot(0, 565, true, 10, 0, 0, false, false, 50)
					: i == 3 && !empty ? new com.flippingutilities.v2.storage.fills.SlotSnapshot(3, 560, true, 1000, units, units * 100, units == 1000, false, 100)
					: com.flippingutilities.v2.storage.fills.SlotSnapshot.empty(i));
			}
			if (!step.endsWith("x"))
			{
				p.rt.onLoginSlots(x, slots, at);
			}
		}
		p.rt.read(() -> null).join();
		site.advanceQuietly(1_000);
		p.logout(x);
		rounds();
	}

	/** @param closed so many units weren't in stock when it was asked; "two orders" changes nothing. 0: it is one order */
	private void runningNow(String what, String x, long units, MigrationMode way, int[] in, long closed) throws Exception
	{
		check(what);
		assertEquals(what, Collections.emptyList(), keys(askedEverywhere(what)));
		long held = held(pcs.get(0), x) - (way == MigrationMode.RECALC ? 10 : 0);
		for (Pc p : pcs)
		{
			assertEquals(what + " on " + p + p.dumpItem(x, 560), units, bought(p, x));
			assertEquals(what + " on " + p, held, held(p, x) - (way == MigrationMode.RECALC ? 10 : 0));
			assertEquals(what + " on " + p, calculatedFresh(p, x), calculated(p, x));
		}
		if (way == MigrationMode.RECALC)
		{
			assertEquals(what + ", in stock", units, held);
		}
		else
		{
			// (what 1.x showed as bought at the upgrade stays closed)
			assertTrue(what + ", in stock " + held, closed == 0 ? held == units - in[0] || held == units - in[1] : held == units - closed + 10);
		}
	}

	/** The PC that has the deleted record goes on with the order before it hears of the answer: the units it has more count, once. */
	@Test
	public void theOrderGoesOnWhereTheAnswerIsntKnown() throws Exception
	{
		String x = twoWith("6750");
		Pc a = pcs.get(0), b = pcs.get(1);
		a.net.offline = true;
		a.login(x, "Mover");
		shows(a, x, x + "-a", 300, false);
		a.logout(x);
		a.tick();
		site.advance(60_000);
		b.login(x, "Mover");
		settle();
		shows(b, x, x + "-b", 400, true);
		b.logout(x);
		a.net.offline = false;
		settle();
		a.net.offline = true;
		answers(b, askedEverywhere("apart").get(0), true);
		a.rt.otherPcsMs = 1;
		a.login(x, "Mover");
		a.tick();
		shows(a, x, x + "-a", 500, true);
		shows(a, x, x + "-a", 900, false);
		trades(a, x, 560, false, 800, 150, site.now());
		a.logout(x);
		a.net.offline = false;
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("it went on");
		brandNew();
		check("a new PC");
		assertEquals(Collections.emptyList(), keys(askedEverywhere("it went on")));
		for (Pc p : pcs)
		{
			assertEquals(p + p.dumpItem(x, 560), Collections.singletonList(900L), counted(p, x, 560).values().stream().filter(q -> q != 800)
				.collect(java.util.stream.Collectors.toList()));
			assertEquals("the sale on " + p, 0, withoutAPurchase(p, x));
		}
	}

	/** The same purchase all day, now on one PC, now on the other, with both online: nothing is asked, and each order counts. */
	@Test
	public void theSamePurchaseAllDayAsksNothing() throws Exception
	{
		String x = twoWith("6751");
		long all = 0;
		for (int i = 0; i < 12; i++)
		{
			Pc p = pcs.get(i % 3 == 0 ? 0 : 1);
			p.login(x, "Mover");
			settle();
			String id = x + "-" + i;
			boolean found = i % 4 == 1; // (left running over night)
			shows(p, x, id, 400, false);
			if (found)
			{
				p.logout(x);
				settle();
				site.advance(LEASE_OVER_MS + 8 * 3_600_000L);
				p = pcs.get(i % 3 == 0 ? 1 : 0);
				p.login(x, "Mover");
				settle();
			}
			shows(p, x, found ? id + "-again" : id, 1000, found);
			all += 1000;
			p.logout(x);
			settle();
			site.advance(i % 2 == 0 ? 20_000 : LEASE_OVER_MS);
			settle();
			assertEquals("order " + i, Collections.emptyList(), keys(askedEverywhere("order " + i)));
			assertEquals("order " + i + pcs.get(0).dumpItem(x, 560), all, bought(pcs.get(0), x));
		}
		check("all day");
	}

	/** Collected on one PC, which notes that when it logs out: a whole order just like it at the next login elsewhere is the next one. */
	@Test
	public void theNextOneIsWholeAfterTheLastWasCollected() throws Exception
	{
		String x = twoWith("6752");
		Pc a = pcs.get(0), b = pcs.get(1);
		a.net.offline = true;
		a.rt.otherPcsMs = 1;
		a.login(x, "Mover");
		a.tick();
		a.rt.onLoginSlots(x, Collections.emptyList(), site.now());
		shows(a, x, x + "-a", 400, false);
		shows(a, x, x + "-a", 1000, false);
		a.logout(x);
		assertTrue(com.flippingutilities.v2.model.SameOrder.collectedAt(a.trade(x, x + "-a")) != null);
		site.advance(10 * 60_000);
		b.login(x, "Mover");
		settle(b);
		shows(b, x, x + "-b", 1000, true);
		b.logout(x);
		settle(b);
		a.net.offline = false;
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		check("both whole");
		assertEquals(Collections.emptyList(), keys(askedEverywhere("both whole")));
		assertEquals(2000, bought(b, x));
		assertEquals(com.flippingutilities.v2.model.SameOrder.collectedAt(a.trade(x, x + "-a")),
			com.flippingutilities.v2.model.SameOrder.collectedAt(b.trade(x, x + "-a")));

		// the site has the order already: a line that says only this is news to it
		a.login(x, "Mover");
		settle();
		a.rt.onLoginSlots(x, Collections.emptyList(), site.now());
		shows(a, x, x + "-c", 1000, false);
		settle();
		assertEquals(TradeState.COMPLETE, b.trade(x, x + "-c").getState());
		assertTrue(com.flippingutilities.v2.model.SameOrder.collectedAt(b.trade(x, x + "-c")) == null);
		a.logout(x);
		settle();
		assertTrue(com.flippingutilities.v2.model.SameOrder.collectedAt(b.trade(x, x + "-c")) != null);
		check("said later");
		assertEquals(3000, bought(b, x));
	}

	/**
	 * Both PCs know an open order. It ends on one of them, offline, and the same is placed again: the other PC, which can't know, takes that
	 * one for it. The site has the fills of the PC that came first under the id; the other one's are an order of their own.
	 */
	@Test
	public void theNextOrderIsTakenForOneBothKnow() throws Exception
	{
		int n = 6760;
		for (String how : new String[]{"the first one comes later", "the next one comes later", "the next one comes later, and goes on", "the first one comes later, and the next goes on"})
		{
			String x = twoWith(String.valueOf(n++));
			Pc a = pcs.get(0), b = pcs.get(1);
			a.login(x, "Mover");
			settle();
			shows(a, x, x + "-a", 90, false);
			a.logout(x);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			boolean firstLater = how.startsWith("the first");
			a.net.offline = true;
			b.net.offline = !firstLater;
			a.rt.otherPcsMs = 1;
			b.rt.otherPcsMs = b.net.offline ? 1 : V2Runtime.OTHER_PCS_MS;
			a.login(x, "Mover");
			a.tick();
			shows(a, x, x + "-a", 190, false);
			shows(a, x, x + "-a", 1000, false);
			decide560(a, x, x + "-a", 700, 800);
			a.logout(x);
			a.tick();
			site.advance(120_000);
			b.login(x, "Mover");
			settle(b);
			shows(b, x, x + "-b", 410, true);
			shows(b, x, x + "-b", 600, false);
			decide560(b, x, x + "-a", 500, 550);
			boolean on = how.endsWith("goes on");
			if (!on)
			{
				b.logout(x);
			}
			b.tick();
			Pc later = firstLater ? a : b;
			(firstLater ? b : a).net.offline = false;
			settle(firstLater ? b : a);
			later.net.offline = false;
			settle();
			if (on)
			{
				shows(b, x, x + "-b", 750, false);
				b.logout(x);
			}
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			check(how);
			brandNew();
			check(how + ", a new PC");
			for (Pc p : pcs)
			{
				assertEquals(how + ", " + p + p.dumpItem(x, 560), Arrays.asList(on ? 750L : 600L, 1000L), counted(p, x, 560).values().stream()
					.sorted().collect(java.util.stream.Collectors.toList()));
				assertEquals(how + ": both choices on " + p, 150, writtenOff(p, x));
			}
			assertEquals(how, Collections.emptyList(), keys(askedEverywhere(how)));
			startOver();
		}
	}

	/** Units {@code [from, to)} of the order in the slot are written off. */
	private void decide560(Pc p, String hash, String trade, long from, long to)
	{
		p.rt.read(() -> p.rt.accountRuntime(hash).player.coalescer.flushAll()).join();
		TreeMap<Integer, FillRecord> fills = new TreeMap<>();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadItem(hash, 560, (StoredRecord r) ->
			{
				if (r.getRecord() instanceof FillRecord && ((FillRecord) r.getRecord()).getTradeId().equals(trade))
				{
					fills.putIfAbsent(((FillRecord) r.getRecord()).getSeq(), (FillRecord) r.getRecord());
				}
			});
			return null;
		}).join();
		long at = 0;
		for (FillRecord f : fills.values())
		{
			long u = Math.max(from, at) - at, v = Math.min(to, at + f.getQty()) - at;
			if (u < v)
			{
				p.rt.engine().apply(hash, decision(hash, DecisionOp.WRITEOFF).ref(f.ref()).from(u).to(v)
					.writeoffMode(com.flippingutilities.v2.model.WriteoffMode.LOSS).build(), 560).join();
			}
			at += f.getQty();
		}
		site.advanceQuietly(1_000);
	}

	private static long writtenOff(Pc p, String hash)
	{
		return bought(p, hash) - p.rt.snapshot().getPositions().get(hash).get(560).getHeldQty();
	}

	/**
	 * An order is left running on one PC and goes on on the other, which can't know: offline, signed out, or the first one's lines
	 * haven't come. Each records it as its own. Once both are on the site it is one order, with every unit once.
	 */
	@Test
	public void anOrderTwoPcsRecordedApartCountsOnce() throws Exception
	{
		int n = 6110;
		for (String how : new String[]{"A is offline", "B is offline", "both are", "B is signed out", "back on A", "back and forth", "A's pushes fail"})
		{
			for (String filled : new String[]{"1000", "600", "600, some of it while nobody was logged in"})
			{
				int upTo = filled.equals("1000") ? 1000 : 600;
				boolean more = filled.contains("nobody");
				String what = how + ", up to " + filled, x = twoWith(String.valueOf(n++));
				Pc a = pcs.get(0), b = pcs.get(1);
				a.net.offline = !how.startsWith("B is") && !how.startsWith("A's");
				a.net.failPushes = how.startsWith("A's");
				b.net.offline = how.startsWith("B is off") || how.startsWith("both") || how.startsWith("back");
				if (how.contains("signed out"))
				{
					b.signedIn = false;
				}
				a.login(x, "Mover");
				shows(a, x, x + "-a", 100, false);
				shows(a, x, x + "-a", 300, false);
				a.logout(x);
				a.tick();
				site.advance(60_000);
				Pc last = b;
				b.login(x, "Mover");
				b.rt.otherPcsMs = 1;
				b.tick();
				shows(b, x, x + "-b", more ? 400 : 300, true);
				shows(b, x, x + "-b", 500, false);
				if (how.startsWith("back"))
				{
					b.logout(x);
					site.advance(60_000);
					a.login(x, "Mover");
					shows(a, x, x + "-a", more ? 550 : 500, true);
					last = a;
					if (how.endsWith("forth"))
					{
						a.logout(x);
						site.advance(60_000);
						b.login(x, "Mover");
						shows(b, x, x + "-b", more ? 550 : 500, true);
						last = b;
					}
				}
				shows(last, x, x + (last == a ? "-a" : "-b"), upTo, false);
				last.offer(x, 560, false, 500, 150);
				last.logout(x);
				for (Pc p : pcs)
				{
					p.net.offline = false;
					p.net.failPushes = false;
					p.signedIn = true;
				}
				site.advance(3_700_000);
				settle();
				List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere(what);
				if (!how.equals("back and forth") || !more) // (A left it at 550, and B found that)
				{
					assertEquals(what, more ? 1 : 0, asked.size());
				}
				if (!asked.isEmpty())
				{
					answers(b, asked.get(0), true);
				}
				for (Pc p : pcs)
				{
					Map<String, Long> units = without(counted(p, x, 560), last.lastTrade);
					assertEquals(what + " on " + p + p.dumpItem(x, 560), Collections.singletonList((long) upTo), new ArrayList<>(units.values()));
					assertTrue(what + ": the first record stays", !asked.isEmpty() || units.containsKey(x + "-a"));
				}
				// (A had a fill under a number that B, the first one online, had given meanwhile: refused once, then the site's stand)
				refusals.removeIf(r -> r.contains("FILLS_INCONSISTENT") && how.startsWith("back"));
				check(what);
				Pc c = brandNew();
				assertEquals(what, counted(a, x, 560), counted(c, x, 560));
				check(what + ", a new PC");
				startOver();
			}
		}
	}

	/**
	 * Two PCs went on with an order both knew, and the first one's fill arrives between the second one's pull and its push: the site
	 * refuses the second one's next number and takes the one after it. That one is the site's too then, and nobody sends it again.
	 */
	@Test
	public void aFillTheSiteTookAfterTheOneItRefused() throws Exception
	{
		String x = twoWith("6190");
		Pc a = pcs.get(0), b = pcs.get(1);
		a.login(x, "Mover");
		shows(a, x, x + "-a", 100, false);
		a.logout(x);
		settle();
		a.net.offline = true;
		b.net.offline = true;
		site.advance(LEASE_OVER_MS);
		a.login(x, "Mover");
		shows(a, x, x + "-a", 200, false);
		a.logout(x);
		a.tick();
		site.advance(60_000);
		b.rt.otherPcsMs = 1;
		b.login(x, "Mover");
		b.tick();
		shows(b, x, x + "-b", 250, true);
		site.advance(120_000);
		b.tick();
		shows(b, x, x + "-b", 400, false);
		b.logout(x);
		a.net.offline = false;
		b.net.offline = false;
		b.net.beforePush = a::tick;
		settle(b);
		assertEquals("refused once", 1, refusals.size());
		settle();
		site.advance(3_700_000);
		settle();
		for (Pc p : pcs)
		{
			assertEquals(p + NL + p.dumpItem(x, 560), Collections.singletonMap(x + "-a", 400L), counted(p, x, 560));
		}
		synchronized (refusals)
		{
			assertTrue(refusals.toString(), refusals.size() == 1 && refusals.get(0).contains("FILLS_INCONSISTENT"));
			refusals.clear();
		}
		check("both went on");
		Pc c = brandNew();
		assertEquals(counted(a, x, 560), counted(c, x, 560));
		check("a new PC");
	}

	/** The two become one while the second PC still plays the order, here or in another client: it goes on with the first one's record. */
	@Test
	public void anOrderTwoPcsRecordedGoesOnAsOne() throws Exception
	{
		int n = 6170;
		for (String how : new String[]{"in the same client", "in a second client", "in a second client that closes"})
		{
			String x = twoWith(String.valueOf(n++));
			Pc a = pcs.get(0), b = pcs.get(1), plays = b;
			if (!how.equals("in the same client"))
			{
				plays = pcOn(b);
				plays.start();
				assertFalse(plays.rt.isWriter());
			}
			a.net.offline = true;
			a.login(x, "Mover");
			shows(a, x, x + "-a", 300, false);
			a.logout(x);
			site.advance(60_000);
			plays.login(x, "Mover");
			settle();
			shows(plays, x, x + "-b", 300, true);
			shows(plays, x, x + "-b", 400, false);
			site.advance(20_000);
			settle();
			a.net.offline = false;
			settle();
			site.advance(20_000);
			settle();
			for (int i = 0; i < 100 && b.rt.read(() -> b.rt.engine().itemsWithCopies(x).size()).join() == 0; i++)
			{
				Thread.sleep(100);
				settle();
			}
			assertEquals(how, Collections.singletonMap(x + "-a", 400L), counted(b, x, 560));
			if (plays != b)
			{
				Thread.sleep(3_000); // (it reads what the writer journals every 2 s)
			}
			shows(plays, x, x + "-b", 600, false);
			plays.logout(x);
			settle();
			site.advance(60_000);
			plays.login(x, "Mover");
			settle();
			shows(plays, x, x + "-b", 700, true);
			shows(plays, x, x + "-b", 1000, false);
			plays.offer(x, 560, false, 500, 150);
			String sale = plays.lastTrade;
			if (how.endsWith("closes"))
			{
				plays.stop();
				pcs.remove(plays);
			}
			else
			{
				plays.logout(x);
			}
			settle();
			site.advance(3_700_000);
			settle();
			if (plays != b)
			{
				plays.dispose();
				pcs.remove(plays);
			}
			for (Pc p : pcs)
			{
				assertEquals(how + " on " + p + p.dumpItem(x, 560), Collections.singletonMap(x + "-a", 1000L), without(counted(p, x, 560), sale));
			}
			check(how);
			// (400, or what the login found when the rest wasn't written yet)
			assertTrue(how + ": nothing was recorded under the copy's id since", b.trade(x, x + "-b").getFilledQty() <= 400);
			startOver();
		}
	}

	/** Neither PC was online for months: the order is older than what is kept in memory. */
	@Test
	public void anOrderTwoPcsRecordedMonthsAgo() throws Exception
	{
		String x = twoWith("6180");
		Pc a = pcs.get(0), b = pcs.get(1);
		a.net.offline = true;
		b.net.offline = true;
		a.rt.otherPcsMs = 1;
		a.login(x, "Mover");
		a.tick();
		shows(a, x, x + "-a", 300, false);
		a.logout(x);
		assertEquals("recorded", 300, units(a, x));
		site.advance(60_000);
		b.rt.otherPcsMs = 1;
		b.login(x, "Mover");
		b.tick();
		shows(b, x, x + "-b", 300, true);
		shows(b, x, x + "-b", 1000, false);
		b.offer(x, 560, false, 500, 150);
		String sale = b.lastTrade;
		b.logout(x);
		site.advance(100L * 24 * 3_600_000);
		for (Pc p : new Pc[]{a, b})
		{
			p.stop();
			p.restart();
		}
		b.net.offline = false;
		settle(b);
		a.net.offline = false;
		settle();
		site.advance(3_700_000);
		settle();
		for (Pc p : pcs)
		{
			assertEquals(p + p.dumpItem(x, 560), Collections.singletonMap(x + "-a", 1000L), without(counted(p, x, 560), sale));
		}
		check("months later");
		brandNew();
		check("a new PC");
		// (the copy isn't looked at again at every start)
		b.stop();
		b.restart();
		b.login(x, "Mover");
		b.flip(x, 561, 10, 100, 110);
		b.logout(x);
		settle();
		check("played again");
	}

	private static Map<String, Long> without(Map<String, Long> m, String key)
	{
		m.remove(key);
		return m;
	}

	private static final int ORDER = 999;

	/** The slot of {@link #whatIsDoneWithACopyIsDoneWithTheOrder}, as {@code p} sees it: a purchase of {@link #THREE} or a sale of {@link #FOUR}. */
	private void sees(Pc p, String hash, String id, boolean sells, long filled, boolean atLogin)
	{
		long at = site.now();
		TradeRecord t = TradeRecord.builder().id(id).account(hash).itemId(sells ? FOUR : THREE).buy(!sells).slot(3).offerPrice(100L).totalQty(ORDER)
			.filledQty(filled).spent(filled * 100).state(filled == ORDER ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(at)
			.updatedAt(at).source("plugin").build();
		p.rt.observe(hash, t, atLogin ? 0 : at, at, atLogin ? Quality.OFFLINE : Quality.LIVE);
		p.rt.read(() -> null).join();
		p.rt.read(() -> p.rt.accountRuntime(hash).player.coalescer.flushAll()).join(); // (journaled after a few seconds, not at once)
		site.advanceQuietly(1_000);
	}

	/** Units {@code [from, to)} of the order in slot 3, as this PC has it: by fill. */
	private List<Object[]> units(Pc p, String hash, long from, long to)
	{
		Map<String, TradeRecord> trades = new java.util.LinkedHashMap<>();
		Map<String, FillRecord> fills = new TreeMap<>();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof TradeRecord)
				{
					trades.put(((TradeRecord) l.getRecord()).getId(), (TradeRecord) l.getRecord());
				}
				else if (l.getRecord() instanceof FillRecord)
				{
					fills.put(((FillRecord) l.getRecord()).ref(), (FillRecord) l.getRecord());
				}
			});
			return null;
		}).join();
		TradeRecord order = trades.values().stream().filter(t -> t.getTotalQty() == ORDER && !t.isDeleted()).findFirst()
			.orElseThrow(() -> new AssertionError("no order on " + p + NL + trades + NL + p.rt.holdsOffers(hash)));
		List<Object[]> out = new ArrayList<>();
		long at = 0;
		for (int seq = 0; fills.containsKey("f:" + order.getId() + ":" + seq); seq++)
		{
			long q = fills.get("f:" + order.getId() + ":" + seq).getQty(), a = Math.max(from, at) - at, b = Math.min(to, at + q) - at;
			if (a < b)
			{
				out.add(new Object[]{"f:" + order.getId() + ":" + seq, a, b, order.getId()});
			}
			at += q;
		}
		return out;
	}

	private List<DecisionRecord> decide(Pc p, String hash, long from, long to, java.util.function.Function<Object[], DecisionRecord> made)
	{
		List<DecisionRecord> out = new ArrayList<>();
		units(p, hash, from, to).forEach(u -> out.add(made.apply(u)));
		out.forEach(d -> p.rt.engine().apply(hash, d, THREE, FOUR).join());
		site.advanceQuietly(1_000);
		return out;
	}

	private DecisionRecord.DecisionRecordBuilder on(Object[] u, String hash, DecisionOp op)
	{
		return decision(hash, op).ref((String) u[0]).from((Long) u[1]).to((Long) u[2]);
	}

	private DecisionRecord decant(Object[] u, String hash)
	{
		return com.flippingutilities.v2.ledger.RecipeCatalog.decision(UUID.randomUUID().toString(), hash, new com.flippingutilities.v2.ledger.RecipeCatalog
			.Template("r", FOUR, 3, Collections.singletonList(new com.flippingutilities.v2.ledger.RecipeCatalog.Component(THREE, 4)), 0,
			Collections.singletonList(new com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct(229, 1, 5)), 1_000), (String) u[0], (Long) u[1], (Long) u[2],
			site.now()).toBuilder().modifiedAt(site.now()).build();
	}

	private void takeBack(Pc p, String hash, List<DecisionRecord> made)
	{
		List<DecisionRecord> out = new ArrayList<>();
		made.forEach(d -> out.add(d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()));
		out.forEach(d -> p.rt.engine().apply(hash, d, THREE, FOUR).join());
		site.advanceQuietly(1_000);
	}

	private void mark(Pc p, String hash, java.util.function.UnaryOperator<TradeRecord.TradeRecordBuilder> how)
	{
		TradeRecord t = p.trade(hash, (String) units(p, hash, 0, 1).get(0)[3]);
		p.rt.engine().append(hash, Collections.singletonList(how.apply(t.toBuilder().modifiedAt(site.now())).build())).join();
		site.advanceQuietly(1_000);
	}

	/**
	 * What is sold, made, written off, moved or said of an order on the PC that recorded it for the second time comes out as it does when
	 * that PC had the first one's lines all along: on every PC, on the site, on a new PC, and calculated from the start.
	 * {@code -Dv2.copies.only=} picks some by a part of their name. Each runs in one of the ways to have two copies, in turn; in all of
	 * them with that or with {@code -Dv2.copies.all=true}.
	 */
	@Test
	public void whatIsDoneWithACopyIsDoneWithTheOrder() throws Exception
	{
		String only = System.getProperty("v2.copies.only", "").replace('_', ' ');
		boolean all = Boolean.getBoolean("v2.copies.all") || !only.isEmpty();
		int n = 6400, turn = 0;
		for (String what : new String[]{"bought", "bought, sold", "bought, sold on both", "bought, written off", "bought, written off and taken back",
			"bought, for yourself", "bought, left out", "bought, moved", "bought, moved and sold there", "bought, said on both", "bought, said on both of the same units", "bought, written off on both, some of the same units", "bought, cancelled", "sold",
			"sold, made", "sold, made and taken back", "sold, made and the vials sold", "sold, bought nothing", "sold, left out"})
		{
			if (!what.contains(only) || what.contains("made") && schema() < 2)
			{
				continue;
			}
			String together = null;
			int way = 0;
			turn++;
			for (String how : new String[]{"together", "A is offline", "B comes first", "A comes first"})
			{
				// (one PC wouldn't take both)
				boolean twice = what.endsWith("the same units");
				if (twice ? way++ == 0 : way++ > 0 && !all && (way + turn) % 3 != 0)
				{
					continue;
				}
				String x = twoWith(String.valueOf(n++)), when = what + ", " + how, linked = h(String.valueOf(n++));
				one = pcs.get(0);
				other = pcs.get(1);
				Pc a = one, b = other;
				boolean sells = what.startsWith("sold"), moved = what.contains("moved");
				if (moved)
				{
					for (Pc p : new Pc[]{a, b})
					{
						p.login(linked, "Other");
						awaitTrue("opened", () -> p.rt.upgraded(linked));
						settle();
						p.logout(linked);
						settle();
						site.advance(LEASE_OVER_MS);
						settle();
					}
				}
				a.login(x, "Mover");
				settle();
				if (sells)
				{
					trades(a, x, FOUR, true, what.contains("nothing") ? 1 : 600, 50, site.now());
					trades(a, x, THREE, true, 900, 30, site.now());
					settle();
				}
				boolean apart = !how.equals("together");
				a.net.offline = apart;
				b.net.offline = apart && !how.startsWith("A is");
				sees(a, x, x + "-a", sells, 99, false);
				sees(a, x, x + "-a", sells, 300, false);
				if (what.contains("on both"))
				{
					if (what.contains("bought, sold"))
					{
						trades(a, x, THREE, false, 120, 140, site.now());
					}
					else
					{
						decide(a, x, twice ? 30 : 0, twice ? 120 : 60, u -> on(u, x, DecisionOp.WRITEOFF).writeoffMode(com.flippingutilities.v2.model.WriteoffMode.LOSS).build());
					}
				}
				a.logout(x);
				a.tick();
				site.advance(60_000);
				b.rt.otherPcsMs = b.net.offline ? 1 : V2Runtime.OTHER_PCS_MS;
				b.login(x, "Mover");
				b.tick();
				Thread.sleep(b.net.offline ? 50 : 0);
				String id = x + "-b";
				sees(b, x, id, sells, 300, true);
				sees(b, x, id, sells, 501, false);
				if (what.contains("bought, sold"))
				{
					trades(b, x, THREE, false, 330, 150, site.now());
				}
				if (what.contains("written off"))
				{
					List<DecisionRecord> d = decide(b, x, 60, 351, u -> on(u, x, DecisionOp.WRITEOFF).writeoffMode(com.flippingutilities.v2.model.WriteoffMode.LOSS)
						.reason("lost").build());
					if (what.contains("taken back"))
					{
						takeBack(b, x, d);
					}
				}
				if (what.contains("for yourself") || what.contains("said on both"))
				{
					decide(b, x, 60, 351, u -> on(u, x, DecisionOp.MOVE).pool(Pool.PERSONAL).build());
				}
				if (moved)
				{
					decide(b, x, 60, 351, u -> on(u, x, DecisionOp.TRANSFER).toAccount(linked).build());
				}
				if (what.contains("made"))
				{
					List<DecisionRecord> d = decide(b, x, 60, 351, u -> decant(u, x));
					if (what.contains("taken back"))
					{
						takeBack(b, x, d);
					}
					if (what.contains("vials"))
					{
						trades(b, x, 229, false, 80, 9, site.now());
					}
				}
				if (what.contains("bought nothing"))
				{
					decide(b, x, 60, 351, u -> on(u, x, DecisionOp.PRODUCED).producedMode(com.flippingutilities.v2.model.ProducedMode.ZERO).build());
				}
				if (what.contains("left out"))
				{
					mark(b, x, t -> t.excluded(true).note("not mine"));
				}
				if (what.contains("cancelled"))
				{
					long at = site.now();
					b.rt.observe(x, TradeRecord.builder().id(id).account(x).itemId(THREE).buy(true).slot(3).offerPrice(100L).totalQty(ORDER).filledQty(501)
						.spent(50_100).state(TradeState.CANCELLED).createdAt(at).updatedAt(at).source("plugin").build(), at, at, Quality.LIVE);
				}
				else
				{
					sees(b, x, id, sells, ORDER, false);
				}
				b.logout(x);
				b.tick();
				if (what.endsWith("sold there"))
				{
					b.login(linked, "Other");
					b.tick();
					trades(b, linked, THREE, false, 200, 170, site.now());
					b.logout(linked);
					b.tick();
				}
				site.advance(60_000);
				Pc first = how.startsWith("A comes") ? a : b;
				first.net.offline = false;
				settle(first);
				for (Pc p : new Pc[]{a, b})
				{
					p.net.offline = false;
				}
				if (moved)
				{
					sameOnBoth(when, x, linked);
				}
				else
				{
					allTheSame(when, x);
				}
				String came = (calculated(a, x) + (moved ? NL + calculated(a, linked) : "")).replace(x, "x");
				together = together == null ? came : together;
				assertEquals(when + NL + a.dumpItem(x, sells ? FOUR : THREE), together, came);
				for (Pc p : pcs)
				{
					assertEquals(when + ": the copies on " + p, apart ? 1 : 0, p.rt.read(() -> p.rt.engine().itemsWithCopies(x).size()).join().intValue());
					assertEquals(when + ": on " + p, Collections.singleton(what.contains("cancelled") ? 501L : (long) ORDER), new HashSet<>(
						counted(p, x, sells ? FOUR : THREE).entrySet().stream().filter(e -> e.getKey().equals(x + "-a")).map(Map.Entry::getValue)
							.collect(java.util.stream.Collectors.toList())));
					Map<Integer, List<com.flippingutilities.v2.live.BuyWindow.Buy>> buys = p.rt.recentBuys(x);
					if (!sells && buys != null)
					{
						assertEquals(when + ": bought for the limit on " + p, what.contains("cancelled") ? 501 : ORDER, buys.get(THREE).stream()
							.mapToLong(com.flippingutilities.v2.live.BuyWindow.Buy::getQty).sum());
					}
					assertTrue(when + ": not among the deleted trades", new TradeEdits(() -> p.rt, () -> java.time.ZoneOffset.UTC)
						.item(x, p.rt.engine().itemHistory(x, sells ? FOUR : THREE).join()).rows().stream().noneMatch(r -> r.toString().contains(x + "-b")));
				}
				if (apart)
				{
					assertTrue(when, first.rt.rebuild(x, how.startsWith("A is") ? MigrationMode.HYBRID : MigrationMode.RECALC, null, null).join());
					settle();
					site.advance(LEASE_OVER_MS);
					settle();
					if (moved)
					{
						sameOnBoth(when + ", rebuilt", x, linked);
					}
					else
					{
						allTheSame(when + ", rebuilt", x);
					}
					assertEquals(when + ", rebuilt" + NL + a.dumpItem(x, sells ? FOUR : THREE), together,
						(calculated(a, x) + (moved ? NL + calculated(a, linked) : "")).replace(x, "x"));
				}
				startOver();
			}
		}
	}

	/**
	 * Two PCs recorded one order apart on an account with a 1.x past, and then it is calculated again on one of them, or on both. The past
	 * keeps the way it counts, and the order stays one, with every unit once. {@code -Dv2.copies.all=true} has each in both orders.
	 */
	@Test
	public void anOrderTwoPcsRecordedThenCalculatedAgain() throws Exception
	{
		int n = 6700;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			for (String how : new String[]{"A, then B", "B, then A"})
			{
				if (!Boolean.getBoolean("v2.copies.all") && (mode == MigrationMode.HYBRID) != how.startsWith("A"))
				{
					continue;
				}
				againOnBoth(mode, how, n, n++);
			}
		}
	}

	/** The same with other 1.x files: results of 1.x's own on the other PC's orders came out of some of them. */
	@Test
	@Category(SlowTests.class)
	public void anOrderTwoPcsRecordedThenCalculatedAgainWithOtherFiles() throws Exception
	{
		org.junit.Assume.assumeTrue("those are others every time there", "fake".equals(kind));
		int n = 6710;
		for (long other : new long[]{452_660_662, 621_433_235, 385_509_771, 111_222_333})
		{
			histories = other;
			againOnBoth(MigrationMode.HYBRID, "A, then B", n++, 6700);
		}
	}

	private void againOnBoth(MigrationMode mode, String how, int n, int seed) throws Exception
	{
		String x = h(String.valueOf(n)), when = mode + ", again on " + how + ": ";
		Pc a = pc("A"), b = pc("B");
		a.waitsForOthers = true;
		b.waitsForOthers = true;
		String name = a.seedFuzz(seed, 60, x);
		b.seedEmpty(name, x);
		upgradedAs(a, x, name, mode);
		b.start();
		b.awaitUpgraded(name);
		settle();
		a.net.offline = true;
		b.net.offline = true;
		a.login(x, name);
		sees(a, x, x + "-a", false, 99, false);
		sees(a, x, x + "-a", false, 300, false);
		trades(a, x, THREE, false, 120, 140, site.now());
		a.logout(x);
		a.tick();
		site.advance(60_000);
		b.rt.otherPcsMs = 1;
		b.login(x, name);
		b.tick();
		sees(b, x, x + "-b", false, 300, true);
		trades(b, x, THREE, false, 330, 150, site.now());
		sees(b, x, x + "-b", false, ORDER, false);
		b.logout(x);
		b.tick();
		a.net.offline = false;
		b.net.offline = false;
		rounds();
		site.advance(LEASE_OVER_MS);
		settle();
		check(when + "synced");
		for (String pc : how.split(", then "))
		{
			Pc p = pc.equals("A") ? a : b;
			for (MigrationMode asked : new MigrationMode[]{mode, mode == MigrationMode.HYBRID ? MigrationMode.RECALC : MigrationMode.HYBRID})
			{
				String step = when + pc + " " + asked;
				Map<String, String> was = siteState().liveJson;
				String figures = calculated(a, x);
				assertEquals(step + ", before", figures, calculated(b, x));
				assertTrue(step, p.rt.rebuild(x, asked, null, null).join());
				rounds();
				site.advance(LEASE_OVER_MS);
				settle();
				check(step);
				assertEquals(step, "", mapDiff(was, siteState().liveJson));
				for (Pc q : new Pc[]{a, b})
				{
					assertEquals(step + ", " + q, figures, calculated(q, x));
					assertEquals(step + ", " + q, Long.valueOf(ORDER), counted(q, x, THREE).get(x + "-a"));
					assertFalse(step + ", " + q, counted(q, x, THREE).containsKey(x + "-b"));
					assertEquals(step + ", " + q, mode, q.rt.statusOf(x).getMode());
				}
			}
		}
		for (Pc p : new Pc[]{b, a})
		{
			p.login(x, name);
			settle();
			trades(p, x, THREE, false, 100, 160, site.now());
			p.logout(x);
			settle();
			site.advance(LEASE_OVER_MS);
			check(when + "played on " + p);
		}
		Pc c = brandNew();
		check(when + "a new PC");
		assertEquals(when + "a new PC", calculated(a, x), calculated(c, x));
		startOver();
	}

	/**
	 * Random play in the simulated game, through the real recorder, on PCs that are offline for some of their sessions: every order counts
	 * once, with all the units and gp a PC that knew it was shown. {@code -Dv2.apart.seeds=1,2} replays, {@code -Dv2.apart.from=1
	 * -Dv2.apart.count=100} plays a range and lists what failed.
	 */
	@Test
	public void randomOrdersOnPcsThatWereOffline() throws Exception
	{
		if (!(site instanceof Fake))
		{
			return; // (the game runs on the site's clock)
		}
		List<Long> seeds = new ArrayList<>();
		for (String s : System.getProperty("v2.apart.seeds", "1,2,3,4,5,6,1005,41010").split(","))
		{
			seeds.add(Long.parseLong(s.trim()));
		}
		long from = Long.getLong("v2.apart.from", -1);
		for (long i = 0; from >= 0 && i < Integer.getInteger("v2.apart.count", 50); i++)
		{
			if (i == 0)
			{
				seeds.clear();
			}
			seeds.add(from + i);
		}
		List<String> failed = new ArrayList<>();
		for (long seed : seeds)
		{
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				ordersApart(seed, story, false, false);
			}
			catch (Exception | AssertionError e)
			{
				if (from < 0)
				{
					throw new AssertionError(story + ": " + e.getMessage(), e);
				}
				failed.add("seed " + seed);
				System.out.println("APART FAILED " + story + ": " + e);
			}
			startOver();
		}
		if (from >= 0)
		{
			System.out.println("APART " + seeds.size() + " from " + from + ", " + apart + ", failed " + failed);
		}
		assertEquals(Collections.emptyList(), failed);
	}

	/**
	 * The same, with one purchase again and again, just alike, in two slots: no unit is lost, and one that counts twice is asked about.
	 * {@code -Dv2.alike.from=1 -Dv2.alike.count=100} plays a range and lists what failed: sometimes nothing tells that two records are of one
	 * order, or the other PC's order was the one just like it that was there before.
	 */
	@Test
	public void randomOrdersJustAlike() throws Exception
	{
		if (!(site instanceof Fake))
		{
			return;
		}
		long from = Long.getLong("v2.alike.from", 1);
		List<String> failed = new ArrayList<>();
		for (long seed = from; seed < from + Integer.getInteger("v2.alike.count", 6); seed++)
		{
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				ordersApart(seed, story, true, false);
			}
			catch (Exception | AssertionError e)
			{
				failed.add(story + ": " + e);
			}
			startOver();
		}
		System.out.println("ALIKE from " + from + ", " + apart + ", failed " + failed.size());
		assertEquals(String.join(NL, failed), 0, failed.size());
	}

	/**
	 * The same, with orders that were running when the PCs upgraded, and that several of their 1.x files have, each as it saw them last: every
	 * other seed with orders just alike. {@code -Dv2.running.from=1 -Dv2.running.count=100} plays a range and lists what failed.
	 */
	@Test
	@Category(SlowTests.class)
	public void randomOrdersRunningAtTheUpgrade() throws Exception
	{
		if (!(site instanceof Fake))
		{
			return;
		}
		long from = Long.getLong("v2.running.from", 1);
		List<String> failed = new ArrayList<>();
		for (long seed = from; seed < from + Integer.getInteger("v2.running.count", 6); seed++)
		{
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				ordersApart(seed, story, seed % 2 == 0, true);
			}
			catch (Exception | AssertionError e)
			{
				failed.add(story + ": " + e);
				System.out.println("RUNNING FAILED " + story + ": " + e);
			}
			startOver();
		}
		System.out.println("RUNNING from " + from + ", " + apart + ", failed " + failed.size());
		assertEquals(String.join(NL, failed), 0, failed.size());
	}

	/**
	 * Before the upgrade 1.x ran on every PC, and each file has the orders in the slots as it saw them last: some are behind, some lack one.
	 * An order can have ended since the last sight of it, and another one, just like it or not, is in its slot on the PCs that didn't see it.
	 * (One file that has its end, while it runs in another one: those stay two, sync.md.)
	 */
	private void upgradedWhileTheyRan(GameSim game, Random rnd, StringBuilder story, boolean alike, int price, Map<Pc, Map<GameSim.Order, Integer>> known,
		Map<GameSim.Order, Map<Integer, Long>> cost) throws Exception
	{
		Map<Pc, Map<Integer, List<String>>> files = new java.util.LinkedHashMap<>();
		pcs.forEach(p -> files.put(p, new TreeMap<>()));
		story.append("\n1.x:");
		for (int slot = 0; slot < (alike ? 2 : 3); slot++)
		{
			Set<Pc> not = new HashSet<>(); // (their files have the one before)
			for (int n = rnd.nextInt(3) == 0 ? 2 : 1; n > 0; n--)
			{
				// (sizes that no later order has: until it goes on, that is all there is to tell it by)
				GameSim.Order o = alike ? game.place(slot, 560, true, 100, 100)
					: game.place(slot, new int[]{LOGS, 560, 561}[rnd.nextInt(3)], rnd.nextInt(5) < 3, 600 + 100 * slot + n * 40 + rnd.nextInt(40), price - 6 + 2 * slot + n);
				Map<Pc, String> last = new java.util.LinkedHashMap<>();
				for (int looks = 1 + rnd.nextInt(3); looks > 0; looks--)
				{
					site.advanceQuietly(60_000 + rnd.nextInt(3_600_000));
					game.fill(slot, 1 + rnd.nextInt((o.total - o.filled) / 2), alike ? 100 : o.price - (o.buy ? 1 : -1) * rnd.nextInt(4));
					cost.computeIfAbsent(o, k -> new TreeMap<>()).put(o.filled, o.spent);
					for (Pc p : pcs)
					{
						if (!not.contains(p) && rnd.nextInt(3) > 0)
						{
							site.advanceQuietly(5_000);
							last.put(p, offerOf(UUID.randomUUID().toString(), o.item, o.buy, o.filled, o.total, o.spent / o.filled, site.now(), slot));
							known.get(p).put(o, o.filled);
						}
					}
				}
				last.forEach((p, line) ->
				{
					files.get(p).computeIfAbsent(o.item, k -> new ArrayList<>()).add(line);
					story.append(' ').append(p).append(' ').append(known.get(p).get(o)).append(" of ").append(o).append(';');
				});
				if (last.size() > 2 || !not.isEmpty() || n > 1)
				{
					maybeTwice.add(o);
				}
				not.addAll(last.keySet());
				if (n > 1)
				{
					game.fill(slot, rnd.nextInt(2) == 0 ? o.total : 1);
					site.advanceQuietly(60_000 + rnd.nextInt(3) * 7L * 24 * 3_600_000L);
					game.collect(slot);
				}
			}
		}
		site.advanceQuietly(3_600_000);
		for (Pc p : pcs)
		{
			MigrationMode mode = rnd.nextBoolean() ? MigrationMode.HYBRID : MigrationMode.RECALC;
			List<Object> offers = new ArrayList<>();
			files.get(p).forEach((item, lines) ->
			{
				offers.add(item);
				offers.add(String.join(",", lines));
			});
			file(p, "Mover", game.account, "", offers.toArray());
			p.waitsForOthers = true;
			p.net.offline = true;
			p.start();
			p.awaitUpgraded("Mover");
			if (p.rt.statusOf(game.account).getMode() != mode)
			{
				assertTrue(p.rt.rebuild(game.account, mode, null, null).join());
			}
			story.append(' ').append(p).append(' ').append(mode);
			if (rnd.nextInt(3) > 0)
			{
				p.net.offline = false;
				settle();
				story.append(" synced");
			}
		}
	}

	/**
	 * Orders of 1.x files that can count twice after all (sync.md, "What stays wrong"): nobody saw them end, so nothing asks; a login found
	 * them over and not collected yet, and finished the other PC's record of it as well; three files had one; or a file still had the order that
	 * was in the slot before, and what its PC made of that at its first login looks like another one in between.
	 */
	/**
	 * The orders that a PC found finished and had only another one's line of, with what it was shown. They count, unless a login on a slot
	 * that loaded late took them for over before (sync.md).
	 */
	private final Map<GameSim.Order, Integer> told = new java.util.IdentityHashMap<>();
	private final Set<GameSim.Order> maybeTwice = Collections.newSetFromMap(new java.util.IdentityHashMap<>());

	/** What the random play came to, over all seeds. */
	private final Map<String, Integer> apart = new TreeMap<>();
	private int apartRun = 6200;

	/**
	 * @param alike every order is for the same
	 * @param running some were there before the upgrade
	 */
	private void ordersApart(long seed, StringBuilder story, boolean alike, boolean running) throws Exception
	{
		Random rnd = new Random(seed), online = new Random(~seed);
		String x = running ? h(String.valueOf(apartRun++)) : twoWith(String.valueOf(apartRun++));
		if (running)
		{
			for (int i = 0; i < (seed % 3 == 0 ? 3 : 2); i++)
			{
				pc(String.valueOf((char) ('A' + i)));
			}
		}
		else if (seed % 3 == 0)
		{
			Pc c = pc("C");
			c.waitsForOthers = true;
			c.seedEmpty("Mover", x);
			c.start();
			c.awaitUpgraded("Mover");
			settle();
		}
		GameSim game = new GameSim(x, ((Fake) site).clock);
		// what each PC was shown of the orders it knew, and what each order had cost when
		Map<Pc, Map<GameSim.Order, Integer>> known = new java.util.HashMap<>();
		pcs.forEach(p -> known.put(p, new java.util.IdentityHashMap<>()));
		Map<GameSim.Order, Map<Integer, Long>> cost = new java.util.IdentityHashMap<>();
		// the orders whose lines each PC has, and the site: one that ran at a logout is recorded, also with nothing filled
		Map<Pc, Set<GameSim.Order>> has = new java.util.HashMap<>();
		pcs.forEach(p -> has.put(p, Collections.newSetFromMap(new java.util.IdentityHashMap<>())));
		Set<GameSim.Order> onSite = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		told.clear();
		java.util.function.Consumer<List<Pc>> synced = l ->
		{
			l.stream().filter(p -> !p.net.offline).forEach(p -> onSite.addAll(has.get(p)));
			l.stream().filter(p -> !p.net.offline).forEach(p -> has.get(p).addAll(onSite));
		};
		int[] items = alike ? new int[]{560} : new int[]{LOGS, 560, 561};
		int price = 100;
		maybeTwice.clear();
		if (running)
		{
			upgradedWhileTheyRan(game, rnd, story, alike, price, known, cost);
		}
		Set<GameSim.Order> of1x = Collections.newSetFromMap(new java.util.IdentityHashMap<>()), ended = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		of1x.addAll(game.orders);
		Map<Pc, GeRecorder> recorders = new java.util.HashMap<>();
		int[] plugins = {0};
		for (Pc p : pcs)
		{
			recorders.put(p, game.plugIn(RecordingFixture.over(() -> p.rt), p.name + ++plugins[0] + "-"));
		}
		int sessions = 6 + rnd.nextInt(6);
		for (int session = 0; session <= sessions + 1; session++)
		{
			// (then once more, with every PC's lines there: the next login looks at what is open, unless the GE is all empty, and its PC
			// writes the results)
			boolean last = session >= sessions;
			if (session > sessions)
			{
				pcs.forEach(q -> q.net.offline = false);
				settle();
				synced.accept(pcs);
				story.append(" all settled");
			}
			Pc p = pcs.get(rnd.nextInt(pcs.size()));
			p.net.offline = !last && rnd.nextInt(5) < 3;
			p.rt.otherPcsMs = p.net.offline ? 1 : V2Runtime.OTHER_PCS_MS;
			story.append("\n").append(p).append(p.net.offline ? " offline:" : ":");
			game.plugin = recorders.get(p);
			Runnable look = () ->
			{
				for (GameSim.Order o : game.slots)
				{
					if (o != null)
					{
						cost.computeIfAbsent(o, k -> new TreeMap<>()).put(o.filled, o.spent);
						if (!o.active() && known.get(p).containsKey(o))
						{
							ended.add(o);
						}
						if (o.active() || known.get(p).containsKey(o))
						{
							known.get(p).merge(o, o.filled, Math::max);
						}
					}
				}
			};
			game.login("Mover", rnd.nextBoolean(), rnd.nextBoolean());
			p.rt.read(() -> null).join();
			if (p.rt.holdsOffers(x))
			{
				synced.accept(Collections.singletonList(p)); // (it isn't backing off: the offers wait for the lines)
			}
			for (GameSim.Order o : game.slots)
			{
				if (o != null && !o.active() && has.get(p).contains(o))
				{
					told.merge(o, o.filled, Math::max);
				}
			}
			look.run();
			for (GameSim.Order o : game.slots)
			{
				if (of1x.contains(o) && !o.active())
				{
					maybeTwice.add(o);
				}
			}
			if (session == sessions)
			{
				for (int i = 0; running && i < 3; i++)
				{
					if (game.slots[i] != null && game.slots[i].active() && of1x.contains(game.slots[i]))
					{
						game.fill(i, game.slots[i].total); // (while it runs it counts twice)
						look.run();
					}
				}
				game.place(7, LOGS, true, 1_000, ++price);
				look.run();
				game.fill(7, 1, price);
				look.run();
			}
			rest(game, p);
			for (int step = rnd.nextInt(9); step > 0; step--)
			{
				int slot = rnd.nextInt(alike ? 2 : 3);
				GameSim.Order o = game.slots[slot];
				if (o == null)
				{
					if (alike)
					{
						game.place(slot, 560, true, 100, 100);
					}
					else
					{
						game.place(slot, items[rnd.nextInt(items.length)], rnd.nextInt(5) < 3, 10 + rnd.nextInt(500), ++price);
					}
				}
				else if (!o.active())
				{
					game.collect(slot);
				}
				else if (rnd.nextInt(6) == 0)
				{
					game.cancel(slot);
				}
				else
				{
					game.fill(slot, rnd.nextInt(3) == 0 ? o.total : 1 + rnd.nextInt(o.total), alike ? 100 : o.price - (o.buy ? 1 : -1) * rnd.nextInt(4));
				}
				look.run();
				if (p.net.offline && online.nextInt(8) == 0)
				{
					p.net.offline = false;
					settle();
					story.append(" online");
				}
				story.append(' ').append(slot).append('=').append(o == null ? game.slots[slot] : o);
				if (rnd.nextInt(3) == 0)
				{
					rest(game, p);
				}
				if (rnd.nextInt(8) == 0)
				{
					game.hop();
					story.append(" hop");
				}
				site.advanceQuietly(1 + rnd.nextInt(60_000));
			}
			rest(game, p);
			Arrays.stream(game.slots).filter(o -> o != null && o.active()).forEach(has.get(p)::add);
			game.logout();
			rest(game, p);
			synced.accept(Collections.singletonList(p));
			if (rnd.nextInt(6) == 0)
			{
				p.crash();
				p.restart();
				recorders.put(p, game.plugIn(RecordingFixture.over(() -> p.rt), p.name + ++plugins[0] + "-"));
				story.append(" crash");
			}
			if (last)
			{
				continue;
			}
			if (rnd.nextInt(3) == 0)
			{
				settle(); // (those that are offline stay behind)
				story.append(" settled");
			}
			site.advance(rnd.nextInt(4) == 0 ? LEASE_OVER_MS + rnd.nextInt(3_600_000) : 1 + rnd.nextInt(120_000));
			for (int i = 0; i < 3; i++)
			{
				if (game.slots[i] != null && game.slots[i].active() && rnd.nextInt(3) == 0)
				{
					game.fill(i, rnd.nextInt(3) == 0 ? game.slots[i].total : 1 + rnd.nextInt(game.slots[i].total));
					story.append(" (").append(i).append('=').append(game.slots[i]).append(')');
				}
			}
			if (rnd.nextInt(3) == 0)
			{
				pcs.forEach(q -> q.net.offline = false);
				settle();
				synced.accept(pcs);
				story.append(" all settled");
			}
		}
		pcs.forEach(q -> q.net.offline = false);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		of1x.stream().filter(o -> !ended.contains(o)).forEach(maybeTwice::add);
		if (alike)
		{
			everyUnit(x, known, true, running);
		}
		else
		{
			for (com.flippingutilities.v2.unresolved.Suggestion s : running ? Collections.<com.flippingutilities.v2.unresolved.Suggestion>emptyList() : askedEverywhere("in the end"))
			{
				answers(pcs.get(online.nextInt(pcs.size())), s, true);
				apart.merge("questions", 1, Integer::sum);
			}
			// (three PCs can have it: an answer can end another question, or bring one)
			for (int i = 0; running && i < 20; i++)
			{
				Pc asks = null;
				Set<List<String>> asked = new HashSet<>();
				for (Pc p : pcs)
				{
					List<String> its = keys(oneOrTwo(p, null, null));
					asked.add(its);
					asks = asks == null && !its.isEmpty() ? p : asks;
				}
				apart.merge(asked.size() == 1 ? "looks, all PCs asking the same" : "looks, not all PCs asking the same", 1, Integer::sum);
				if (asks == null)
				{
					break;
				}
				answers(asks, oneOrTwo(asks, null, null).get(0), true);
				apart.merge("questions", 1, Integer::sum);
			}
			assertEveryOrderOnce(x, game, known, cost, of1x);
		}
		synchronized (refusals)
		{
			// (a fill under a number that another PC had given meanwhile, and the results made from it: refused once, then as the site has it)
			for (String r : refusals)
			{
				apart.merge(r.replaceAll(".*?([A-Z]+_[A-Z_]+).*", "$1"), 1, Integer::sum);
			}
			refusals.clear();
		}
		check("in the end");
		assertTrue(pcs.get(online.nextInt(pcs.size())).rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		if (alike)
		{
			everyUnit(x, known, false, running);
			check("rebuilt");
			if (running)
			{
				brandNew();
				check("a new PC");
				everyUnit(x, known, false, running);
			}
			return;
		}
		assertEveryOrderOnce(x, game, known, cost, of1x);
		check("rebuilt");
		Pc c = brandNew();
		check("a new PC");
		assertEveryOrderOnce(x, game, known, cost, of1x);
		assertTrue(c.name, pcs.contains(c));
	}

	/** Orders just alike: what every PC counts, together, is what the PCs were shown. */
	private void everyUnit(String x, Map<Pc, Map<GameSim.Order, Integer>> known, boolean ask, boolean running) throws Exception
	{
		Map<GameSim.Order, Integer> shown = new java.util.IdentityHashMap<>();
		known.values().forEach(m -> m.forEach((o, q) -> shown.merge(o, o.item == 560 ? q : 0, Math::max)));
		long units = shown.values().stream().mapToLong(Integer::longValue).sum();
		told.forEach((o, q) -> shown.merge(o, o.item == 560 ? q : 0, Math::max));
		long most = shown.values().stream().mapToLong(Integer::longValue).sum();
		for (int i = 0; ask && i < 20; i++)
		{
			long counts = bought(pcs.get(0), x);
			assertTrue("lost " + (units - counts) + " of " + units + pcs.get(0).dumpItem(x, 560), counts >= units);
			List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere("just alike");
			if (asked.isEmpty())
			{
				break;
			}
			// (the player knows)
			answers(pcs.get(i % pcs.size()), asked.get(0), counts - asked.get(0).getQty() >= (counts > most ? units : most));
			apart.merge("questions", 1, Integer::sum);
		}
		for (Pc p : pcs)
		{
			long counts = bought(p, x);
			if (counts > units && !maybeTwice.isEmpty())
			{
				apart.merge("alike, with more units", 1, Integer::sum);
				continue;
			}
			if (counts < most && counts >= units)
			{
				apart.merge("alike, one taken for over", 1, Integer::sum);
				continue;
			}
			// (a PC that had another one's lines can have found the rest of it)
			assertTrue(p + " counts " + counts + " of " + most + p.dumpItem(x, 560), counts == most || running && counts > units
				&& counts <= shown.keySet().stream().filter(o -> o.item == 560).mapToLong(o -> o.filled).sum());
		}
	}

	/** Each has a price of its own; one of a 1.x file has none until it goes on, but a size that no other has. */
	private static boolean isOf(TradeRecord t, GameSim.Order o)
	{
		return t.getOfferPrice() != null ? t.getOfferPrice() == o.price : t.getItemId() == o.item && t.isBuy() == o.buy && t.getTotalQty() == o.total;
	}

	private void assertEveryOrderOnce(String x, GameSim game, Map<Pc, Map<GameSim.Order, Integer>> known, Map<GameSim.Order, Map<Integer, Long>> cost,
		Set<GameSim.Order> of1x)
	{
		for (Pc p : pcs)
		{
			Map<String, TradeRecord> trades = new java.util.LinkedHashMap<>();
			Map<String, FillRecord> fills = new java.util.LinkedHashMap<>();
			Map<String, DecisionRecord> answers = new java.util.HashMap<>();
			p.rt.read(() ->
			{
				p.rt.ledgerStore().loadAll(x, (StoredRecord r) ->
				{
					if (r.getRecord() instanceof TradeRecord)
					{
						trades.put(((TradeRecord) r.getRecord()).getId(), (TradeRecord) r.getRecord());
					}
					else if (r.getRecord() instanceof FillRecord)
					{
						fills.putIfAbsent(((FillRecord) r.getRecord()).ref(), (FillRecord) r.getRecord());
					}
					else if (r.getRecord() instanceof DecisionRecord && ((DecisionRecord) r.getRecord()).getOp() == DecisionOp.DELETE_TRADE)
					{
						answers.merge(((DecisionRecord) r.getRecord()).getId(), (DecisionRecord) r.getRecord(),
							(was, d) -> Edits.changedAt(d) >= Edits.changedAt(was) ? d : was);
					}
				});
				return null;
			}).join();
			// (every order has a price of its own: they are one. An answer is taken back when they were joined for good)
			Set<String> answered = new HashSet<>();
			answers.values().stream().filter(DecisionRecord::isActive).forEach(d -> answered.add(d.getTradeId()));
			for (GameSim.Order o : game.orders)
			{
				List<TradeRecord> of = new ArrayList<>();
				// (one with nothing filled is a note for the other PCs, and ends when a slot loads late)
				trades.values().stream().filter(t -> isOf(t, o) && t.getFilledQty() > 0 && !t.isDeleted() && !answered.contains(t.getId())).forEach(of::add);
				assertEquals(p + ": " + o + " still runs", Collections.emptyList(), trades.values().stream().filter(t -> isOf(t, o)
					&& t.getState() == TradeState.ACTIVE && !t.isDeleted() && !answered.contains(t.getId()) && !Arrays.asList(game.slots).contains(o))
					.collect(java.util.stream.Collectors.toList()));
				int saw = known.values().stream().mapToInt(k -> k.getOrDefault(o, 0)).max().getAsInt();
				boolean over = told.getOrDefault(o, 0) > saw && trades.values().stream().anyMatch(t -> isOf(t, o) && t.getFilledQty() == 0
					&& t.getState() != TradeState.ACTIVE);
				int least = over ? saw : Math.max(saw, told.getOrDefault(o, 0));
				String what = p + ": " + o + ", known " + least + ", recorded " + of;
				long qty = 0, spent = 0;
				for (FillRecord f : fills.values())
				{
					if (!of.isEmpty() && f.getTradeId().equals(of.get(0).getId()))
					{
						qty += f.getQty();
						spent += f.getSpent();
					}
				}
				if (of.size() > 1 && of1x.contains(o) && (maybeTwice.contains(o) || of.stream().noneMatch(com.flippingutilities.v2.model.SameOrder::ended)))
				{
					long most = of.stream().mapToLong(TradeRecord::getFilledQty).max().getAsLong();
					assertTrue(what, most >= least && most <= o.filled);
					apart.merge("twice", 1, Integer::sum);
					continue;
				}
				if (of.size() > 1)
				{
					StringBuilder b = new StringBuilder();
					for (Pc q : pcs)
					{
						b.append(q).append(q.engine.isWriter(x) ? " writes " : " doesn't write ").append(q.engine.status()).append(' ')
							.append(q.rt.read(() -> q.rt.profile().account(x).state().section("sync")).join()).append(NL);
					}
					fail(what + NL + b + p.dumpItem(x, o.item));
				}
				assertTrue(what + " with " + qty + (qty >= least && qty <= o.filled ? "" : p.dumpItem(x, o.item)), qty >= least && qty <= o.filled);
				long exact = qty == 0 ? 0 : cost.get(o).get((int) qty);
				// (1.x keeps an average, rounded down)
				assertTrue(what + " with " + qty + " for " + spent + ", not " + exact, spent == exact || of1x.contains(o) && spent < exact && spent > exact - qty);
				if (qty > 0)
				{
					assertEquals(what, qty, of.get(0).getFilledQty());
					assertEquals(what, spent, of.get(0).getSpent());
					assertFalse(what, of.get(0).getState() == TradeState.ACTIVE && !Arrays.asList(game.slots).contains(o));
				}
				if (p == pcs.get(0))
				{
					apart.merge("orders", 1, Integer::sum);
					apart.merge("taken for over", over && of.isEmpty() ? 1 : 0, Integer::sum);
					apart.merge("copies", (int) trades.values().stream().filter(t -> isOf(t, o) && t.copyOf() != null).count(), Integer::sum);
				}
			}
		}
	}

	/** Everything asked of the PC and of its client thread is done; a few seconds pass. */
	private void rest(GameSim game, Pc p) throws Exception
	{
		for (int i = 0; i < 3; i++)
		{
			p.tick();
			if (p.net.offline)
			{
				Thread.sleep(5); // (the wait for the other PCs' lines ends by itself)
			}
			p.rt.read(() -> null).join();
			game.pump();
			game.ticks(3);
		}
	}

	// ------------------------------------------------------------------ an order that filled while no PC had the account

	/** A game that the players of A and B take turns in; its clock is the site's. */
	private final class Turns
	{
		final String x;
		final Pc a, b;
		final AtomicLong clock = site instanceof Fake ? ((Fake) site).clock : new AtomicLong(site.now());
		final GameSim game;
		final Map<Pc, GeRecorder> plugins = new java.util.HashMap<>();
		Pc on;
		/** Orders of other items. */
		int others;

		Turns(String n) throws Exception
		{
			x = twoWith(n);
			a = pcs.get(0);
			b = pcs.get(1);
			clock.set(site.now());
			game = new GameSim(x, clock);
			plugIn(a, "a-");
			plugIn(b, "b-");
		}

		void plugIn(Pc p, String ids)
		{
			plugins.put(p, game.plugIn(RecordingFixture.over(() -> p.rt), ids, () -> p.skew));
		}

		void pass(long ms) throws Exception
		{
			long ahead = Math.max(0, clock.get() - site.now());
			site.advance(ahead + ms);
			clock.set(site.now());
		}

		void in(Pc p) throws Exception
		{
			in(p, true, false);
		}

		/** @param burstFirst the slots come before the login is complete; else one with nothing filled looks placed since */
		void in(Pc p, boolean burstFirst, boolean lateRepeat) throws Exception
		{
			on = p;
			p.rt.otherPcsMs = p.net.offline ? 1 : V2Runtime.OTHER_PCS_MS;
			game.plugin = plugins.get(p);
			game.login("Mover", burstFirst, lateRepeat);
			game.ticks(1);
		}

		void settled() throws Exception
		{
			pass(0);
			rest(game, on);
			pass(0);
			settle();
		}

		/** Logs out; the other one can have the lease a while later. */
		void out() throws Exception
		{
			settled();
			game.logout();
			settled();
			pass(LEASE_OVER_MS + 600_000);
		}

		/** A buy of 10 is placed on A, which logs out with nothing of it filled. */
		void placed(Pc p) throws Exception
		{
			in(p);
			game.place(0, 560, true, 10, 100);
			out();
		}

		/** Both PCs have these units, in so many orders that count, before and after a recalculation, and nobody asks anything. */
		void counts(String how, long units, int orders) throws Exception
		{
			for (Pc p : pcs)
			{
				p.net.offline = false;
			}
			settle();
			pass(LEASE_OVER_MS);
			settle();
			for (String when : new String[]{": ", ", recalculated: "})
			{
				for (Pc p : pcs)
				{
					assertEquals(how + when + p + p.dumpItem(x, 560), units, bought(p, x));
					assertEquals(how + when + p + p.dumpItem(x, 560), orders, counted(p, x, 560).size());
					shows(how + when + p, p, orders);
				}
				assertEquals(how, Collections.emptyList(), keys(askedEverywhere(how)));
				check(how + when);
				if (when.equals(": "))
				{
					assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
					settle();
					pass(LEASE_OVER_MS);
					settle();
				}
			}
		}

		/** An order with nothing filled is nowhere to be seen. */
		void shows(String what, Pc p, int orders) throws Exception
		{
			java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
			assertEquals(what + ": in the spreadsheet", orders + others, (int) p.rt.exportCsv(x, CsvExporter.Kind.TRADES, null, null, null, out).join());
			ItemPages pages = new ItemPages(() -> p.rt, () -> java.time.ZoneOffset.UTC, new TradeEdits(() -> p.rt, () -> java.time.ZoneOffset.UTC), i -> "Rune",
				i -> false);
			for (boolean offers : new boolean[]{true, false})
			{
				ItemPageSnapshot.ItemPageSnapshotBuilder b = ItemPageSnapshot.builder().itemId(560);
				pages.fill(b, Collections.singletonMap(x, "Mover"), 560, Collections.emptyMap(), ItemQuery.builder().period(Period.ALL).open(null).offers(offers).build(),
					Period.ALL.resolve(site.now(), java.time.ZoneOffset.UTC, 0, null), site.now());
				ItemPageSnapshot page = b.build();
				assertTrue(what + page, offers ? page.entries().size() == orders : orders > 0 || page.totalRows() == 0);
				assertEquals(what + page, orders == 0, page.getLastTradedAt() == null);
			}
			assertTrue(what, p.rt.latestTrades(x, 100).join().stream().allMatch(t -> t.getFilledQty() > 0));
		}

		/** The recorded orders with nothing filled, by state. */
		String unfilled(Pc p)
		{
			Map<String, String> out = new TreeMap<>();
			p.rt.read(() ->
			{
				p.rt.ledgerStore().loadAll(x, (StoredRecord r) ->
				{
					if (r.getRecord() instanceof TradeRecord)
					{
						TradeRecord t = (TradeRecord) r.getRecord();
						out.remove(t.getId());
						if (t.getFilledQty() == 0)
						{
							out.put(t.getId(), t.getState().wire().toLowerCase());
						}
					}
				});
				return null;
			}).join();
			return out.values().toString();
		}
	}

	/** A buy of 10 is placed on A and fills once nobody is logged in. What B sees of it first is that it is over. */
	@Test
	public void anOrderWithNothingFilledCountsWhereItIsCollected() throws Exception
	{
		int n = 6900;
		for (String then : new String[]{"at once", "later", "after a hop", "after a restart", "on A", "on A, which looks after B", "after A was closed while it played"})
		{
			Turns t = new Turns(String.valueOf(n++));
			if (then.startsWith("after A was closed"))
			{
				t.in(t.a);
				t.game.place(0, 560, true, 10, 100);
				t.settled();
				t.game.close();
				t.a.stop();
				t.pass(LEASE_OVER_MS + 600_000);
			}
			else
			{
				t.placed(t.a);
			}
			t.game.fill(0, 10);
			if (!then.equals("on A"))
			{
				t.in(t.b);
				if (then.equals("at once"))
				{
					t.game.collect(0);
				}
				t.settled();
				if (then.equals("after a hop"))
				{
					t.game.hop();
					t.settled();
				}
				if (then.equals("after a restart"))
				{
					t.game.close();
					t.b.crash();
					t.b.restart();
					t.plugIn(t.b, "b2-");
					t.in(t.b);
					t.settled();
				}
			}
			if (then.startsWith("on A"))
			{
				t.out();
				t.in(t.a);
			}
			if (t.game.slots[0] != null)
			{
				t.game.collect(0);
			}
			t.out();
			if (t.a.down)
			{
				t.a.restart();
				t.plugIn(t.a, "a2-");
			}
			// (and A looks once more)
			t.in(t.a);
			t.out();
			t.counts(then, 10, 1);
			assertEquals(then, "[]", t.unfilled(t.a));
			startOver();
		}
	}

	@Test
	public void anOrderWithNothingFilledGoesOnWhereItRuns() throws Exception
	{
		for (boolean knows : new boolean[]{true, false})
		{
			// B has A's line when it logs in; or it gets it when it has recorded the order itself, which is one then
			Turns t = new Turns(knows ? "6910" : "6911");
			t.b.net.offline = !knows;
			t.placed(t.a);
			t.game.fill(0, 2);
			t.in(t.b);
			t.settled();
			t.game.fill(0, 2);
			t.settled();
			t.b.net.offline = false;
			t.out();
			t.game.fill(0, 3);
			t.in(t.a);
			t.settled();
			t.game.fill(0, 3);
			t.out();
			t.in(t.b);
			t.game.collect(0);
			t.out();
			t.counts("B knew it: " + knows, 10, 1);
			assertFalse(t.unfilled(t.a), t.unfilled(t.a).contains("active"));
			startOver();
		}
	}

	/** A PC that was offline when it logged out sends its line when another one has recorded the order. */
	@Test
	public void aLineWithNothingFilledThatComesLate() throws Exception
	{
		Turns t = new Turns("6912");
		t.a.net.offline = true;
		t.placed(t.a);
		t.game.fill(0, 4);
		t.in(t.b);
		t.settled();
		t.a.net.offline = false;
		t.settled();
		t.game.fill(0, 3);
		t.out();
		t.in(t.a);
		t.settled();
		t.game.fill(0, 3);
		t.game.collect(0);
		t.out();
		t.in(t.b);
		t.out();
		t.counts("it came late", 10, 1);
		assertFalse(t.unfilled(t.a), t.unfilled(t.a).contains("active"));
	}

	/**
	 * The slot loads after the login, which takes the order for over then, and the site keeps an end. Who was shown the order while it ran
	 * goes on with it; who only finds it finished records nothing, as if nobody had told it. Never both.
	 */
	@Test
	public void anOrderWithNothingFilledWhoseSlotLoadsLate() throws Exception
	{
		int n = 7100;
		for (boolean lateRepeat : new boolean[]{true, false})
		{
			for (String offline : lateRepeat ? new String[]{"nobody", "A at its last login", "A from its second login", "B"} : new String[]{"nobody"})
			{
				for (String then : new String[]{"over when B looks, collected there", "over when B looks, then A", "over when A looks, then B", "4 on B, over when A looks", "7 on B, the rest on A",
					"4 on A, over when B looks", "all on A"})
				{
					if (lateRepeat && offline.equals("B") && then.startsWith("4 on B"))
					{
						continue; // (each PC records it by itself: one question, anOrderTwoPcsRecordedApartCountsOnce)
					}
					Turns t = new Turns(String.valueOf(n++));
					t.in(t.a);
					t.game.place(3, 561, true, 20, 100); // (an empty GE ends nothing)
					t.game.fill(3, 1);
					t.others = 1;
					t.game.place(0, 560, true, 10, 100);
					t.out();
					t.a.net.offline = offline.startsWith("A from");
					t.in(t.a, false, lateRepeat);
					t.out();
					Pc first = then.contains("A looks, then B") || then.contains("on A,") || then.equals("all on A") ? t.a : t.b, second = first == t.a ? t.b : t.a;
					int some = then.startsWith("4") ? 4 : then.startsWith("7") ? 7 : 10;
					t.b.net.offline = offline.equals("B");
					t.a.net.offline |= offline.startsWith("A") && first == t.a;
					if (then.equals("all on A"))
					{
						t.in(first);
						t.game.fill(0, some);
						t.game.collect(0);
					}
					else
					{
						t.game.fill(0, some);
						t.in(first);
					}
					if (then.contains("collected"))
					{
						t.settled();
						t.game.collect(0);
					}
					t.out();
					if (then.contains("over when A looks") && some < 10 || then.startsWith("4 on A"))
					{
						t.game.fill(0, 10);
					}
					t.a.net.offline = offline.startsWith("A");
					t.in(second);
					t.settled();
					if (some == 7)
					{
						t.game.fill(0, 3);
						t.settled();
					}
					if (t.game.slots[0] != null)
					{
						t.game.collect(0);
					}
					t.out();
					t.in(first);
					t.out();
					String how = "late (repeat " + lateRepeat + ") on A, offline: " + offline + ", " + then;
					// (the site has the end when B looks; what A saw while B didn't have its lines is only what A had seen)
					boolean over = lateRepeat && !offline.startsWith("A from");
					long units = over && then.endsWith("collected there") ? 0 : over && !offline.equals("nobody") && then.startsWith("4 on A") ? 4 : 10;
					t.counts(how, units, units > 0 ? 1 : 0);
					startOver();
				}
			}
		}
	}

	/**
	 * When an order with nothing filled ended can be a guess of the login that noticed, in the middle of the order that both PCs recorded
	 * since: it doesn't say that another one was in the slot in between.
	 */
	@Test
	public void theEndOfAnOrderWithNothingFilledIsNoOrderInBetween() throws Exception
	{
		int n = 6980;
		for (String offline : new String[]{"A", "A once Y is placed", "B while it plays", "A once B played"})
		{
			for (boolean mobile : new boolean[]{false, true})
			{
				Turns t = new Turns(String.valueOf(n++));
				t.a.net.offline = offline.equals("A");
				t.b.net.offline = offline.startsWith("B");
				t.in(t.a);
				t.game.place(0, 561, true, 5, 90);
				t.out();
				t.a.net.offline |= offline.contains("placed");
				if (!mobile)
				{
					t.in(t.b);
					t.settled();
				}
				t.game.cancel(0);
				t.game.collect(0);
				t.pass(60_000);
				t.game.place(0, 560, true, 10, 100);
				if (mobile)
				{
					t.pass(60_000);
					t.in(t.b);
				}
				t.settled();
				t.pass(60_000);
				t.game.fill(0, 4);
				t.out();
				t.a.net.offline = !offline.startsWith("B");
				t.in(t.a);
				t.settled();
				t.pass(60_000);
				t.game.fill(0, 3);
				t.settled();
				t.pass(60_000);
				t.out();
				t.counts("Y gone on " + (mobile ? "mobile" : "B") + ", offline: " + offline, 7, 1);
				startOver();
			}
		}
	}

	/**
	 * Two PCs have a line of the order, and logins on a slot that loaded late took it for over: only one of them goes on with it, the other
	 * one finds it recorded.
	 */
	@Test
	public void anOrderTakenForOverTwiceCountsOnce() throws Exception
	{
		int n = 7210;
		for (boolean twice : new boolean[]{false, true})
		{
			for (boolean unsent : new boolean[]{false, true})
			{
				for (boolean firstA : new boolean[]{true, false})
				{
					Turns t = new Turns(String.valueOf(n++));
					t.a.net.offline = unsent;
					t.in(t.a);
					t.game.place(3, 561, true, 20, 100); // (an empty GE ends nothing)
					t.game.fill(3, 1);
					t.others = 1;
					t.game.place(0, 560, true, 10, 100);
					t.out();
					for (int i = 0; i < (twice ? 2 : 1); i++)
					{
						t.in(t.a, false, true);
						t.out();
						t.in(t.b);
						t.out();
						t.a.net.offline = false;
						t.a.engine.clearBackoff();
						settle();
					}
					t.game.fill(0, 10);
					Pc first = firstA ? t.a : t.b, second = firstA ? t.b : t.a;
					t.in(first);
					t.out();
					t.in(second);
					t.out();
					t.in(first);
					t.game.collect(0);
					t.out();
					t.in(second);
					t.out();
					t.counts("twice " + twice + ", A's line comes later " + unsent + ", first " + first, 10, 1);
					startOver();
				}
			}
		}
	}

	/** An order was taken for over. The same placed again isn't recorded before its first fill then, and one in another slot is. */
	@Test
	public void anOrderTakenForOverIsNotTheNextOne() throws Exception
	{
		for (boolean sameSlot : new boolean[]{true, false})
		{
			Turns t = new Turns(sameSlot ? "7220" : "7221");
			t.in(t.a);
			t.game.place(3, 561, true, 20, 100); // (an empty GE ends nothing)
			t.game.fill(3, 1);
			t.others = 1;
			t.game.place(0, 560, true, 10, 100);
			t.out();
			t.in(t.a, false, true);
			t.out();
			assertEquals("[cancelled]", t.unfilled(t.b));
			t.in(t.b);
			t.game.cancel(0);
			t.game.collect(0);
			t.game.place(sameSlot ? 0 : 1, 560, true, 10, 100);
			t.out();
			assertEquals(sameSlot ? "[cancelled]" : "[active, cancelled]", t.unfilled(t.a).replace("[cancelled, active]", "[active, cancelled]"));
			if (sameSlot)
			{
				t.in(t.b);
				t.game.fill(0, 4);
				t.out();
			}
			t.game.fill(sameSlot ? 0 : 1, 10);
			t.in(t.a);
			t.game.collect(sameSlot ? 0 : 1);
			t.out();
			t.in(t.b);
			t.out();
			t.counts(sameSlot ? "placed again" : "in another slot", 10, 1);
			startOver();
		}
	}

	/**
	 * An order was taken for over, and one PC sees how it really ended. The site keeps the mark that its end was a guess, but the end came
	 * with units. Else the other PC's record of the order would look like another order, and nobody would ask.
	 */
	@Test
	public void anEndThatIsSeenIsNoGuessAnyMore() throws Exception
	{
		Turns t = new Turns("7200");
		t.in(t.a);
		t.game.place(3, 561, true, 20, 100); // (an empty GE ends nothing)
		t.game.fill(3, 1);
		t.others = 1;
		t.game.place(0, 560, true, 10, 100);
		t.out();
		t.in(t.a, false, true);
		t.out();
		assertEquals("[cancelled]", t.unfilled(t.b));
		t.b.net.offline = true;
		t.in(t.b);
		t.game.fill(0, 3);
		t.game.cancel(0);
		t.out();
		t.pass(7_200_000); // (more than two clocks can be apart)
		t.a.net.offline = true;
		t.in(t.a);
		t.settled();
		t.game.collect(0);
		t.out();
		t.a.net.offline = t.b.net.offline = false;
		settle();
		t.pass(LEASE_OVER_MS);
		settle();
		List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere("seen on both");
		assertEquals(t.b.dumpItem(t.x, 560), 1, asked.size());
		answers(t.a, asked.get(0), true);
		settle();
		for (Pc p : pcs)
		{
			assertEquals(p + p.dumpItem(t.x, 560), 3, bought(p, t.x));
		}
	}

	/** The client goes, or logs out, while the login still waits for the other PC's lines: what waits can be the end of the order. */
	@Test
	public void theClientGoesWhileTheLoginStillWaits() throws Exception
	{
		int n = 6990;
		for (boolean exit : new boolean[]{true, false})
		{
			for (int first : new int[]{10, 4})
			{
				Turns t = new Turns(String.valueOf(n++));
				t.placed(t.a);
				t.game.fill(0, first);
				t.a.net.offline = true;
				t.on = t.a;
				t.a.rt.otherPcsMs = 600_000;
				t.game.plugin = t.plugins.get(t.a);
				t.game.login("Mover", true, false);
				t.game.ticks(10);
				t.game.pump();
				t.a.rt.read(() -> null).join();
				t.game.ticks(3);
				if (exit)
				{
					t.game.close();
					t.a.stop();
				}
				else
				{
					t.game.logout();
					t.game.pump();
					t.a.rt.read(() -> null).join();
				}
				t.pass(LEASE_OVER_MS + 600_000);
				if (exit)
				{
					t.a.restart();
					t.plugIn(t.a, "a2-");
				}
				t.a.net.offline = false;
				settle();
				t.game.fill(0, 10 - first);
				t.in(t.a);
				t.game.collect(0);
				t.out();
				t.in(t.b);
				t.out();
				t.counts((exit ? "exit" : "logout") + " with " + first, 10, 1);
				startOver();
			}
		}
	}

	/** Both PCs write the end of the order, under its one id: A is offline when it shows it, and B did before. */
	@Test
	public void bothPcsRecordTheEnd() throws Exception
	{
		int n = 6974;
		for (boolean parts : new boolean[]{false, true})
		{
			for (boolean leftIt : new boolean[]{true, false})
			{
				Turns t = new Turns(String.valueOf(n++));
				t.placed(t.a);
				t.game.fill(0, parts ? 4 : 10);
				// (A doesn't get what B does until it is over)
				t.a.net.offline = true;
				t.in(t.b);
				t.settled();
				if (parts)
				{
					t.game.fill(0, 6);
				}
				t.out();
				t.in(t.a);
				t.settled();
				if (!leftIt)
				{
					t.game.collect(0);
				}
				t.out();
				t.a.net.offline = false;
				t.a.engine.clearBackoff();
				settle();
				t.in(t.a);
				t.out();
				t.in(t.b);
				t.out();
				String how = (parts ? "in two parts" : "at once") + (leftIt ? ", not collected" : "");
				t.counts(how, 10, 1);
				List<String> ends = pcs.stream().map(p -> fillsOf(p, t.x).toString()).distinct().collect(java.util.stream.Collectors.toList());
				assertEquals(how + ends, 1, ends.size());
				System.out.println("## " + how + ": " + ends);
				startOver();
			}
		}
	}

	/** Cancelled with nothing on mobile, and the same offer placed again there: nobody can tell, and it is one order with its units. */
	@Test
	public void theSameOfferPlacedAgainOnMobile() throws Exception
	{
		Turns t = new Turns("6978");
		t.placed(t.a);
		t.game.cancel(0);
		t.game.collect(0);
		t.game.place(0, 560, true, 10, 100);
		t.game.fill(0, 10);
		t.in(t.b);
		t.game.collect(0);
		t.out();
		t.in(t.a);
		t.out();
		t.counts("placed again on mobile", 10, 1);
		assertEquals("[]", t.unfilled(t.b));
	}

	/** The client closes: the order is told once, and a ledger that is busy doesn't hold up the exit. */
	@Test
	public void theLastPushDoesNotWaitForABusyLedger() throws Exception
	{
		Turns t = new Turns("6979");
		t.in(t.a);
		t.game.place(0, 560, true, 10, 100);
		t.settled();
		java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CompletableFuture<?> busy = t.a.rt.engine().submit(() -> go.await(60, java.util.concurrent.TimeUnit.SECONDS));
		long t0 = System.nanoTime();
		t.a.rt.beforeLastPush();
		long waited = (System.nanoTime() - t0) / 1_000_000;
		go.countDown();
		busy.join();
		assertTrue(waited + " ms", waited < 10_000);
		// asked again before the first line is journaled, and again when it is
		t.a.rt.read(() ->
		{
			t.a.rt.accountRuntime(t.x).player.unfilled(site.now());
			t.a.rt.accountRuntime(t.x).player.unfilled(site.now());
			return null;
		}).join();
		t.a.rt.beforeLastPush();
		t.game.close();
		t.a.stop();
		int[] lines = {0};
		t.a.restart();
		t.a.rt.read(() ->
		{
			t.a.rt.ledgerStore().loadAll(t.x, (StoredRecord r) -> lines[0] += r.getRecord() instanceof TradeRecord ? 1 : 0);
			return null;
		}).join();
		assertEquals(1, lines[0]);
	}

	/** "Compare with 1.x" and everything the review asks are the same with orders that have nothing filled, running and cancelled. */
	@Test
	public void ordersWithNothingFilledChangeNoComparison() throws Exception
	{
		Turns t = new Turns("6980");
		String x = h("6981");
		for (Pc p : pcs)
		{
			p.stop();
		}
		pcs.clear();
		Pc a = pc("A"), b = pc("B");
		String name = a.seedFuzz(77, 400, x);
		a.waitsForOthers = b.waitsForOthers = true;
		a.start();
		a.awaitUpgraded(name);
		settle();
		b.start();
		settle();
		GameSim game = new GameSim(x, t.clock);
		Map<Pc, GeRecorder> plugins = new java.util.HashMap<>();
		pcs.forEach(p -> plugins.put(p, game.plugIn(RecordingFixture.over(() -> p.rt), p.name + "-")));
		List<TradeRecord> traded = a.trades(x);
		List<String> before = null;
		for (int round = 0; round < 3; round++)
		{
			for (Pc p : pcs)
			{
				game.plugin = plugins.get(p);
				game.login(name, true, false);
				rest(game, p);
				if (round == 1 && p == a)
				{
					for (int i = 0; i < 6; i++)
					{
						TradeRecord o = traded.get(traded.size() * i / 6); // (the items of its history)
						game.place(i, o.getItemId(), i % 2 == 0, 10 + i, 100 + i);
					}
				}
				if (round == 1 && p == b)
				{
					for (int i = 0; i < 3; i++)
					{
						game.cancel(i);
						game.collect(i);
					}
				}
				rest(game, p);
				game.logout();
				rest(game, p);
				t.pass(LEASE_OVER_MS);
				settle();
			}
			if (round != 1)
			{
				List<String> now = new ArrayList<>();
				for (Pc p : pcs)
				{
					now.add(p + " asks " + everythingAsked(p));
				}
				MigrationPreview m = reviewed(a, x, name);
				now.add(m.getOrders() + " " + m.getV1AllTime() + " " + m.getV2AllTime() + " " + m.getPeriods() + m.getBiggest() + m.getMoreItems() + " "
					+ m.getMissingBuyQty() + " " + m.getMissingBuyItems() + m.getUnsold().size() + " " + m.getOldStock() + m.getLateTrades());
				before = before == null ? now : before;
				assertEquals(String.join(NL, before), String.join(NL, now));
				a.rt.cancelReview(x).join();
			}
		}
		assertEquals(6, a.rt.recentTrades(x, 0).join().stream().filter(o -> o.getFilledQty() == 0 && o.getId().startsWith("A-")).count());
		assertTrue(before.get(0), before.get(0).contains(":"));
		System.out.println("## " + before.get(2) + "; asked " + everythingAsked(a).size());
	}

	/** Every question of the review, with what it says. */
	private List<String> everythingAsked(Pc p)
	{
		try (UnresolvedService review = new UnresolvedService(p.rt.engine(), UnresolvedService.Options.builder().clock(site::now).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			return review.view().getSuggestions().stream().map(s -> s.getKey() + " " + s.getQty() + " " + s.getStake()).sorted().collect(java.util.stream.Collectors.toList());
		}
	}

	/** Cancelled with nothing filled, wherever, it is as if it had never been. */
	@Test
	public void anOrderCancelledWithNothingFilledShowsNowhere() throws Exception
	{
		int n = 6920;
		for (String how : new String[]{"while it runs", "on mobile, collected on B", "on mobile, collected there", "on A", "on B"})
		{
			Turns t = new Turns(String.valueOf(n++));
			t.placed(t.a);
			t.counts(how + ", before", 0, 0);
			assertEquals(how, "[active]", t.unfilled(t.b));
			if (how.equals("while it runs"))
			{
				startOver();
				continue;
			}
			if (how.startsWith("on mobile"))
			{
				t.game.cancel(0);
				if (how.endsWith("there"))
				{
					t.game.collect(0);
					t.game.place(3, 561, true, 5, 100); // (an empty GE ends nothing)
				}
			}
			t.in(how.equals("on A") ? t.a : t.b);
			t.settled();
			if (how.length() == 4)
			{
				t.game.cancel(0);
			}
			if (t.game.slots[0] != null)
			{
				t.game.collect(0);
			}
			t.out();
			t.counts(how, 0, 0);
			assertEquals(how, "[cancelled]", t.unfilled(t.a).replace("active, ", "").replace(", active", ""));
			startOver();
		}
	}

	/** The slot is used again before the order is looked at: its units are never another one's. */
	@Test
	public void theNextOrderInTheSlotIsAnotherOne() throws Exception
	{
		int n = 6930;
		for (String how : new String[]{"the same on B", "another price on mobile", "the same on B, nothing of it fills", "another price on B, seen on A"})
		{
			Turns t = new Turns(String.valueOf(n++));
			t.placed(t.a);
			t.game.fill(0, 10);
			int units = 10, orders = 1;
			if (how.startsWith("another price on mobile"))
			{
				// (nobody saw this one run, nor how the first one ended)
				t.game.collect(0);
				t.game.place(0, 560, true, 10, 90);
				t.game.fill(0, 10);
				t.in(t.b);
				t.game.collect(0);
				t.out();
				units = orders = 0;
			}
			else
			{
				t.in(t.b);
				t.game.collect(0);
				t.game.place(0, 560, true, 10, how.startsWith("another") ? 90 : 100);
				t.settled();
				orders = 2;
				if (how.contains("nothing"))
				{
					t.out();
					t.counts(how + ", yet", 10, 1);
					t.game.fill(0, 4);
					units = 14;
				}
				else
				{
					t.game.fill(0, 3);
					t.out();
					units = 13;
				}
			}
			t.in(t.a);
			t.out();
			t.counts(how, units, orders);
			startOver();
		}
	}

	/** With sync off for the account nobody else has to know of them: its journal is as it always was. */
	@Test
	public void ordersWithNothingFilledAreOnlyRecordedForOtherPcs() throws Exception
	{
		Turns t = new Turns("6940");
		t.a.rt.keepHere(t.x, true).join();
		t.placed(t.a);
		assertEquals("[]", t.unfilled(t.a));
		t.game.fill(0, 10);
		t.in(t.a);
		t.game.collect(0);
		t.out();
		assertEquals(10, bought(t.a, t.x));
		assertEquals("[]", t.unfilled(t.a));
	}

	/** Offers placed and cancelled again, with a logout each: two short lines each. */
	@Test
	public void manyOrdersCancelledWithNothingFilled() throws Exception
	{
		Turns t = new Turns("6950");
		int orders = 25;
		for (int i = 0; i < orders; i++)
		{
			t.in(i % 5 == 4 ? t.b : t.a);
			t.game.place(0, 560, true, 10, 100 + i % 3);
			t.out();
			t.in(t.a);
			t.game.cancel(0);
			t.game.collect(0);
			t.out();
		}
		t.counts("all cancelled", 0, 0);
		for (Pc p : pcs)
		{
			int[] lines = {0, 0};
			p.rt.read(() ->
			{
				p.rt.ledgerStore().loadAll(t.x, (StoredRecord r) ->
				{
					if (r.getRecord() instanceof TradeRecord)
					{
						lines[0]++;
						lines[1] += RecordCodec.encode(r.getRecord()).length();
					}
				});
				return null;
			}).join();
			System.out.println("## " + orders + " cancelled with nothing filled: " + lines[0] + " lines, " + lines[1] + " bytes on " + p);
			assertFalse(t.unfilled(p).contains("active"));
			assertTrue(lines[0] + " lines", lines[0] <= 2 * orders);
		}
	}

	// ------------------------------------------------------------------ an account whose folder is new here

	private static final String NEW_FOLDER = "9801";
	/** Set apart by run in the random test: account ids are global on the site. */
	private String folderSuffix = "";

	/** An item no generated 1.x history has: what is held of it is what the test traded. */
	private static final int LOGS = 1515;

	private Pc one;
	private Pc other;
	private String player;

	/** Two PCs with one account, as SyncV2Wiring has them: {@link #one} plays it. */
	private void onePlaysTwoHaveIt(long seed) throws Exception
	{
		one = pc("A");
		other = pc("B");
		one.waitsForOthers = true;
		other.waitsForOthers = true;
		player = one.seedFuzz(seed, 30, h(NEW_FOLDER));
		other.seedEmpty(player, h(NEW_FOLDER));
		one.start();
		other.start();
		one.awaitUpgraded(player);
		other.awaitUpgraded(player);
		one.login(h(NEW_FOLDER), player);
		settle();
	}

	private Filepath backup(Pc p) throws Exception
	{
		Filepath file = Filepath.Unchecked.getRooted(p.root).joinSegment("mine.jsonl");
		p.rt.backupTo(h(NEW_FOLDER), file).join();
		return file;
	}

	private long holds(Pc p, int item)
	{
		LedgerPosition q = p.rt.snapshot().position(h(NEW_FOLDER), item);
		return q == null ? 0 : q.getHeldQty();
	}

	private Long unitsOf(Pc p, String id)
	{
		return p.localState(Collections.singleton(h(NEW_FOLDER))).fills.get(id);
	}

	/** Days later, and after a restart, the two PCs and the site still say the same. */
	private void stays(String when) throws Exception
	{
		check(when);
		site.advance(24 * 3_600_000L);
		settle();
		check(when + ", a day later");
		one.stop();
		one.restart();
		one.login(h(NEW_FOLDER), player);
		settle();
		check(when + ", after a restart");
	}

	/** What was traded after the backup comes back from the site: a restore can't roll back what the site has. */
	@Test
	public void restoredThenTraded() throws Exception
	{
		onePlaysTwoHaveIt(53);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		settle();
		check("restored");
		assertEquals("sold after the backup", 0, holds(one, LOGS));
		for (int i = 0; i < 3; i++)
		{
			one.flip(h(NEW_FOLDER), LOGS, 100, 150, 160 + i);
			settle();
		}
		one.offer(h(NEW_FOLDER), LOGS, true, 50, 100);
		one.offer(h(NEW_FOLDER), LOGS, false, 50, 200);
		settle();
		stays("restored, then traded");
	}

	/** Bought after the backup, sold right after the restore, before a sync round: one flip, everywhere. */
	@Test
	public void restoredThenSoldWhatWasBoughtSince() throws Exception
	{
		onePlaysTwoHaveIt(59);
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		assertEquals(0, holds(one, LOGS));
		assertTrue("the flip", siteState().live.values().stream().anyMatch(t -> t.getProfit() != null && !t.getOutputs().isEmpty()
			&& t.getOutputs().get(0).getRef().startsWith("f:" + one.lastTrade)));
		stays("restored, then sold what was bought since");
	}

	/** An offer filling at the backup went on after it, and goes on after the restore: its units count once. */
	@Test
	public void restoredWithAnOpenOffer() throws Exception
	{
		onePlaysTwoHaveIt(61);
		String id = UUID.randomUUID().toString();
		shows(one, h(NEW_FOLDER), id, 100, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		shows(one, h(NEW_FOLDER), id, 100, true);
		Filepath file = backup(one);
		shows(one, h(NEW_FOLDER), id, 400, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		assertEquals(Long.valueOf(400), siteState().fills.get(id));
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		shows(one, h(NEW_FOLDER), id, 1000, false);
		settle();
		one.logout(h(NEW_FOLDER));
		settle();
		assertEquals(Long.valueOf(1000), siteState().fills.get(id));
		assertEquals(Long.valueOf(1000), unitsOf(one, id));
		one.login(h(NEW_FOLDER), player);
		stays("an open offer over a restore");
	}

	/** The pull takes longer than the wait: what was recorded meanwhile is put right with the site's lines. */
	@Test
	public void restoredAndTheWaitRanOut() throws Exception
	{
		onePlaysTwoHaveIt(70);
		String id = UUID.randomUUID().toString();
		shows(one, h(NEW_FOLDER), id, 100, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		shows(one, h(NEW_FOLDER), id, 400, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		one.rt.otherPcsMs = 1;
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		awaitTrue("the wait is over", () -> !one.rt.holdsOffers(h(NEW_FOLDER)));
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		shows(one, h(NEW_FOLDER), id, 700, false);
		one.rt.tickNow().join();
		assertTrue("no result before the pull: " + one.ledger.isWriter(h(NEW_FOLDER)), !one.rt.engine().writes(h(NEW_FOLDER)));
		settle();
		check("pulled");
		shows(one, h(NEW_FOLDER), id, 1000, false);
		settle();
		assertEquals(Long.valueOf(1000), siteState().fills.get(id));
		assertEquals(0, holds(one, LOGS));
		stays("the wait ran out");
	}

	/** An order in the GE, as the player's screen has it. */
	private static final class Offer
	{
		final String id = UUID.randomUUID().toString();
		int item;
		boolean buy;
		int slot;
		long total;
		long filled;
		long price;
		long placedAt;
	}

	private void shows(Pc p, Offer o, boolean atLogin)
	{
		long at = site.now();
		p.rt.observe(h(NEW_FOLDER), TradeRecord.builder().id(o.id).account(h(NEW_FOLDER)).itemId(o.item).buy(o.buy).slot(o.slot)
			.offerPrice(o.price).totalQty(o.total).filledQty(o.filled).spent(o.filled * o.price)
			.state(o.filled == o.total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(o.placedAt).updatedAt(at).source("plugin").build(),
			atLogin ? 0 : at, at, atLogin ? Quality.OFFLINE : Quality.LIVE);
		p.rt.read(() -> null).join();
		site.advanceQuietly(1_000);
	}

	/**
	 * Random play on two PCs with restores, deletes, crashes and lost connections in between, at any moment of an order. What the
	 * GE sold and bought is on both PCs and the site at the end, once. {@code -Dv2.folders.seeds=1,2} replays seeds,
	 * {@code -Dv2.folders.runs=} runs that many.
	 */
	@Test
	public void randomFoldersOnTwoPcs() throws Exception
	{
		String one = System.getProperty("v2.folders.seeds");
		List<Long> seeds = new ArrayList<>();
		for (int i = 1; one == null && i <= Integer.getInteger("v2.folders.runs", 8); i++)
		{
			seeds.add((long) i);
		}
		for (String x : one == null ? new String[0] : one.split(","))
		{
			seeds.add(Long.parseLong(x.trim()));
		}
		for (long seed : seeds)
		{
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				randomFolders(seed, story);
			}
			catch (Exception | AssertionError e)
			{
				throw new AssertionError(story + ": " + e.getMessage(), e);
			}
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
			folderRun++;
		}
	}

	private int folderRun;

	private void randomFolders(long seed, StringBuilder story) throws Exception
	{
		Random rnd = new Random(seed);
		String before = folderSuffix;
		folderSuffix = String.valueOf(folderRun);
		onePlaysTwoHaveIt(1000 + seed);
		Pc p = one;
		Map<String, Long> traded = new TreeMap<>();
		Offer[] ge = new Offer[8];
		Filepath[] backups = new Filepath[2];
		int[] items = {LOGS, 560, 561};
		for (int step = 0; step < 60; step++)
		{
			int op = rnd.nextInt(100);
			if (op < 45)
			{
				int slot = rnd.nextInt(8);
				Offer o = ge[slot];
				if (o == null)
				{
					o = new Offer();
					o.item = items[rnd.nextInt(items.length)];
					o.buy = rnd.nextInt(5) < 3;
					o.slot = slot;
					o.total = 10 + rnd.nextInt(500);
					o.price = 100 + rnd.nextInt(60);
					o.placedAt = site.now();
					ge[slot] = o;
				}
				o.filled = rnd.nextInt(3) == 0 ? o.total : Math.min(o.total, o.filled + 1 + rnd.nextInt((int) o.total));
				shows(p, o, false);
				story.append(" s").append(slot).append('=').append(o.filled).append('/').append(o.total);
				if (o.filled == o.total)
				{
					traded.put(o.id, o.total);
					ge[slot] = null;
				}
			}
			else if (op < 60)
			{
				p.tick();
				other(p).tick();
				story.append(" tick");
			}
			else if (op < 68)
			{
				p.net.offline = !p.net.offline;
				story.append(p.net.offline ? " offline" : " online");
			}
			else if (op < 73)
			{
				site.advance(rnd.nextInt(3) == 0 ? 3_700_000 : 40_000);
				p.rt.tickNow().join();
				story.append(" later");
			}
			else if (op < 78)
			{
				int i = p == one ? 0 : 1;
				backups[i] = backup(p);
				story.append(" backup");
			}
			else if (op < 83)
			{
				p.logout(h(NEW_FOLDER));
				login(p, ge);
				story.append(" relogin");
			}
			else if (op < 87)
			{
				p.crash();
				p.restart();
				login(p, ge);
				story.append(" crash");
			}
			else
			{
				// everything finished is on the site first: what only this PC has is lost with its folder, that is what it is for
				p.net.offline = false;
				settle();
				boolean cut = rnd.nextBoolean();
				if (cut)
				{
					p.net.offline = true;
					if (rnd.nextBoolean())
					{
						p.engine.requestSync();
						p.engine.tick(); // it knows
					}
				}
				site.advanceQuietly(1_000); // folders set aside are named by the time
				Filepath from = backups[p == one ? 0 : 1];
				p.rt.otherPcsMs = rnd.nextInt(3) == 0 ? 1 : V2Runtime.OTHER_PCS_MS;
				if (op < 93 && from != null)
				{
					p.rt.restoreFrom(h(NEW_FOLDER), from).join();
					story.append(cut ? " restore-offline" : " restore");
				}
				else if (op < 96)
				{
					p.logout(h(NEW_FOLDER));
					p.rt.deleteAccount(h(NEW_FOLDER), true).join();
					login(p, ge);
					story.append(cut ? " delete-offline" : " delete");
				}
				else
				{
					// the other PC goes on, with nothing left in the GE
					p.net.offline = false;
					finish(p, ge, traded);
					p.logout(h(NEW_FOLDER));
					settle();
					p = other(p);
					login(p, ge);
					story.append(" pc ").append(p.name);
				}
				if (rnd.nextInt(4) == 0)
				{
					p.crash();
					p.restart();
					login(p, ge);
					story.append(" crash");
				}
			}
		}
		one.net.offline = false;
		other.net.offline = false;
		settle();
		finish(p, ge, traded);
		p.logout(h(NEW_FOLDER));
		settle();
		site.advance(3_700_000);
		settle();
		Map<String, Long> fills = siteState().fills;
		for (Map.Entry<String, Long> e : traded.entrySet())
		{
			assertEquals("units of order " + e.getKey(), e.getValue(), fills.get(e.getKey()));
		}
		// refused once and no trouble: a result made from units the site had otherwise, and voided here (nobody has it at the
		// end); one made while a result voided here was still on the site. Neither may cost a repair, a pull of everything
		synchronized (refusals)
		{
			refusals.clear();
		}
		for (Pc x : pcs)
		{
			com.google.gson.JsonObject merge = x.rt.read(() -> x.rt.profile().account(h(NEW_FOLDER)).state().section("sync"))
				.join().getAsJsonObject("merge");
			assertFalse("repaired: " + x + " " + merge, merge != null && merge.has("repairs"));
		}
		check("in the end");
		folderSuffix = before;
	}

	private Pc other(Pc p)
	{
		return p == one ? other : one;
	}

	/** Logged in: the tracker shows every order as the GE has it. */
	private void login(Pc p, Offer[] ge)
	{
		p.login(h(NEW_FOLDER), player);
		for (Offer o : ge)
		{
			if (o != null)
			{
				shows(p, o, true);
			}
		}
	}

	private void finish(Pc p, Offer[] ge, Map<String, Long> traded)
	{
		for (int i = 0; i < ge.length; i++)
		{
			if (ge[i] != null)
			{
				ge[i].filled = ge[i].total;
				shows(p, ge[i], false);
				traded.put(ge[i].id, ge[i].total);
				ge[i] = null;
			}
		}
	}

	/** The site can't be reached: the restored account records at once, and what it recorded is put right after the pull. */
	@Test
	public void restoredOfflineThenPlayed() throws Exception
	{
		onePlaysTwoHaveIt(64);
		String id = UUID.randomUUID().toString();
		shows(one, h(NEW_FOLDER), id, 100, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		shows(one, h(NEW_FOLDER), id, 400, false);
		one.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		settle();
		check("up");
		one.net.offline = true;
		one.engine.requestSync();
		one.engine.tick();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		String sale = one.lastTrade;
		shows(one, h(NEW_FOLDER), id, 700, false);
		one.logout(h(NEW_FOLDER));
		assertEquals("recorded without waiting", Long.valueOf(100), unitsOf(one, sale));
		assertEquals("as far as this PC knows", Long.valueOf(700), unitsOf(one, id));
		site.advance(LEASE_OVER_MS);
		one.tick();
		assertTrue(one.engine.isLocal());
		one.login(h(NEW_FOLDER), player);
		shows(one, h(NEW_FOLDER), id, 1000, false);
		one.logout(h(NEW_FOLDER));
		one.crash();
		one.restart();
		one.net.offline = false;
		one.login(h(NEW_FOLDER), player);
		settle();
		assertEquals(Long.valueOf(1000), siteState().fills.get(id));
		assertEquals(0, holds(one, LOGS));
		stays("restored offline");
	}

	/** Backed up before its lines went up, restored after: they go up once. */
	@Test
	public void aBackupFromBeforeItsLinesWentUp() throws Exception
	{
		onePlaysTwoHaveIt(63);
		one.net.offline = true;
		String id = UUID.randomUUID().toString();
		shows(one, h(NEW_FOLDER), id, 100, false);
		Filepath file = backup(one);
		one.net.offline = false;
		settle();
		shows(one, h(NEW_FOLDER), id, 1000, false);
		settle();
		check("up");
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		settle();
		assertEquals("the site keeps the newer one", Long.valueOf(1000), siteState().fills.get(id));
		assertEquals(1000, other.trade(h(NEW_FOLDER), id).getFilledQty());
		stays("restored");
	}

	/** Restored on one PC while the other plays the same account, buys and sells of both on the same item. */
	@Test
	public void restoredWhileTheOtherPcPlays() throws Exception
	{
		onePlaysTwoHaveIt(65);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		Filepath file = backup(one);
		one.logout(h(NEW_FOLDER));
		settle();
		other.login(h(NEW_FOLDER), player);
		settle();
		other.offer(h(NEW_FOLDER), LOGS, false, 60, 170);
		other.tick();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		other.offer(h(NEW_FOLDER), LOGS, false, 40, 171);
		one.tick();
		other.flip(h(NEW_FOLDER), 561, 500, 120, 131);
		other.tick();
		one.tick();
		settle();
		check("restored while the other plays");
		other.logout(h(NEW_FOLDER));
		one.login(h(NEW_FOLDER), player);
		one.flip(h(NEW_FOLDER), LOGS, 30, 150, 160);
		settle();
		stays("then played here");
	}

	/** The PC stops dead right after the restore, before anything was pulled. */
	@Test
	public void crashBetweenTheRestoreAndThePull() throws Exception
	{
		onePlaysTwoHaveIt(66);
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		one.net.offline = true;
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.crash();
		one.net.offline = false;
		one.restart();
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		assertEquals(0, holds(one, LOGS));
		stays("crashed after the restore");
	}

	/** Deleted here, then logged in again: everything is back, and a sale of what was bought before is a flip. */
	@Test
	public void deletedThenPlayedAgain() throws Exception
	{
		onePlaysTwoHaveIt(57);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		settle();
		check("before the delete");
		one.rt.deleteAccount(h(NEW_FOLDER), true).join();
		settle();
		site.advance(130_000);
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		assertEquals(0, holds(one, LOGS));
		stays("deleted, then played again");
	}

	/** Deleted here while the other PC goes on: it stays deleted, and the next login here brings it back, whole. */
	@Test
	public void deletedWhileTheOtherPcPlays() throws Exception
	{
		onePlaysTwoHaveIt(56);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		settle();
		one.rt.deleteAccount(h(NEW_FOLDER), true).join();
		settle();
		other.login(h(NEW_FOLDER), player);
		other.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		notHere(one, h(NEW_FOLDER));
		other.logout(h(NEW_FOLDER));
		settle();
		one.login(h(NEW_FOLDER), player);
		settle();
		check("back with the other PC's lines");
		one.flip(h(NEW_FOLDER), LOGS, 10, 150, 160);
		settle();
		stays("then played here");
	}

	/** Deleted here and undone at once, or after the other PC traded: the site adds what came since. */
	@Test
	public void deletedThenBroughtBack() throws Exception
	{
		onePlaysTwoHaveIt(76);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		String key = one.rt.deleteAccount(h(NEW_FOLDER), true).join(); // before its last lines went up
		one.rt.bringBack(key).join();
		settle();
		assertEquals(100, holds(one, LOGS));
		check("undone at once");

		one.net.offline = true;
		key = one.rt.deleteAccount(h(NEW_FOLDER), true).join();
		other.login(h(NEW_FOLDER), player);
		other.offer(h(NEW_FOLDER), LOGS, false, 60, 170);
		other.logout(h(NEW_FOLDER));
		other.tick();
		one.rt.bringBack(key).join();
		one.login(h(NEW_FOLDER), player);
		one.net.offline = false;
		settle();
		assertEquals(40, holds(one, LOGS));
		one.offer(h(NEW_FOLDER), LOGS, false, 40, 170);
		settle();
		assertEquals(0, holds(one, LOGS));
		stays("brought back");
	}

	/** Deleted without its last lines sent, offline, played again: two PCs, one history. */
	@Test
	public void deletedOfflineThenPlayedAgain() throws Exception
	{
		onePlaysTwoHaveIt(67);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		settle();
		one.net.offline = true;
		one.engine.requestSync();
		one.engine.tick();
		one.rt.deleteAccount(h(NEW_FOLDER), true).join();
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		site.advance(LEASE_OVER_MS);
		one.tick();
		one.offer(h(NEW_FOLDER), LOGS, true, 20, 150);
		one.net.offline = false;
		settle();
		assertEquals(20, holds(one, LOGS));
		stays("deleted offline");
	}

	/** The other PC stops hard right after its pull: what it shows then has the older months too. */
	@Test
	public void crashRightAfterThePull() throws Exception
	{
		onePlaysTwoHaveIt(75);
		for (int i = 0; i < 2; i++)
		{
			other.crash();
			other.restart();
			assertEquals(one.view(Collections.singleton(h(NEW_FOLDER))), other.view(Collections.singleton(h(NEW_FOLDER))));
			one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
			settle();
		}
		stays("stopped after the pull");
	}

	/** A few lines at a time, over a line that keeps failing, with stops in between and a sale meanwhile: it ends, complete. */
	@Test
	public void aPullThatFailsForDays() throws Exception
	{
		onePlaysTwoHaveIt(71);
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.net.pageLimit = 3;
		int rounds = 0;
		Random r = new Random(5);
		boolean played = false;
		while (!one.held.isEmpty() || rounds == 0 || !LedgerSync.isWhole(one.rt.profile().account(h(NEW_FOLDER)).state()))
		{
			one.net.pullBudget = 1 + r.nextInt(6);
			one.tick();
			if (!played && rounds == 3)
			{
				one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
				played = true;
			}
			if (rounds % 4 == 3)
			{
				one.crash();
				one.restart();
				one.login(h(NEW_FOLDER), player);
			}
			site.advance(rounds % 5 == 0 ? 8 * 3_600_000L : 60_000);
			assertTrue("ends", ++rounds < 300);
		}
		one.net.pullBudget = Integer.MAX_VALUE;
		one.net.pageLimit = Integer.MAX_VALUE;
		settle();
		check("halfway for days");
		stays("halfway");
	}

	/** Sync off, restored and played on both PCs, on again after a restart. */
	@Test
	public void restoredWithSyncOffThenOnAgain() throws Exception
	{
		onePlaysTwoHaveIt(72);
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		settle();
		one.signedIn = false;
		settle();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.offer(h(NEW_FOLDER), LOGS, false, 60, 170);
		one.flip(h(NEW_FOLDER), 561, 500, 120, 131);
		other.login(h(NEW_FOLDER), player);
		other.offer(h(NEW_FOLDER), LOGS, false, 40, 160);
		days(3);
		one.stop();
		one.restart();
		one.login(h(NEW_FOLDER), player);
		one.flip(h(NEW_FOLDER), 561, 100, 120, 131);
		days(1);
		one.signedIn = true;
		settle();
		check("sync off, restored, on again");
		assertEquals(0, holds(one, LOGS));
		stays("sync off and on");
	}

	/** Both PCs trade the same item while the restored one still pulls. */
	@Test
	public void bothPlayWhileItPulls() throws Exception
	{
		onePlaysTwoHaveIt(73);
		other.login(h(NEW_FOLDER), player);
		settle();
		Filepath file = backup(one);
		one.offer(h(NEW_FOLDER), LOGS, true, 200, 140);
		other.offer(h(NEW_FOLDER), 561, true, 300, 120);
		settle();
		one.rt.restoreFrom(h(NEW_FOLDER), file).join();
		one.net.pageLimit = 2;
		for (int i = 0; i < 6; i++)
		{
			one.offer(h(NEW_FOLDER), LOGS, false, 20, 170 + i);
			other.offer(h(NEW_FOLDER), 561, false, 30, 130 + i);
			other.offer(h(NEW_FOLDER), LOGS, false, 10, 165 + i);
			one.tick();
			other.tick();
			site.advance(20_000);
		}
		one.net.pageLimit = Integer.MAX_VALUE;
		settle();
		days(3);
		refusals.clear();
		check("both play while it pulls");
		days(2);
		check("both play, two days later");
	}

	/** Two accounts restored and two deleted before the next round. One of those logs in at once, the other after the other PC played it. */
	@Test
	public void severalAccountsAtOnce() throws Exception
	{
		one = pc("A");
		other = pc("B");
		one.waitsForOthers = true;
		other.waitsForOthers = true;
		String[] ids = {"9811", "9812", "9813", "9814"};
		String[] names = new String[4];
		for (int i = 0; i < 4; i++)
		{
			names[i] = one.seedFuzz(80 + i, 15, h(ids[i]));
			other.seedEmpty(names[i], h(ids[i]));
		}
		one.start();
		other.start();
		for (String n : names)
		{
			one.awaitUpgraded(n);
			other.awaitUpgraded(n);
		}
		for (int i = 0; i < 4; i++)
		{
			one.login(h(ids[i]), names[i]);
			one.offer(h(ids[i]), LOGS, true, 100, 140);
			settle();
			one.logout(h(ids[i]));
		}
		List<String> hashes = new ArrayList<>();
		for (String i : ids)
		{
			hashes.add(h(i));
		}
		for (int i = 0; i < 2; i++)
		{
			one.rt.backupTo(h(ids[i]), Filepath.Unchecked.getRooted(one.root).joinSegment("b" + i + ".jsonl")).join();
		}
		for (int i = 0; i < 4; i++)
		{
			other.login(h(ids[i]), names[i]);
			other.offer(h(ids[i]), LOGS, false, 30, 150);
			other.logout(h(ids[i]));
		}
		settle();
		check("before");
		one.rt.restoreFrom(h(ids[0]), Filepath.Unchecked.getRooted(one.root).joinSegment("b0.jsonl")).join();
		one.rt.restoreFrom(h(ids[1]), Filepath.Unchecked.getRooted(one.root).joinSegment("b1.jsonl")).join();
		one.rt.deleteAccount(h(ids[2]), true).join();
		one.rt.deleteAccount(h(ids[3]), true).join();
		one.login(h(ids[3]), names[3]);
		one.offer(h(ids[3]), LOGS, false, 70, 170);
		settle();
		// the deleted one stays deleted while the other PC plays it, until it logs in here
		other.login(h(ids[2]), names[2]);
		other.offer(h(ids[2]), LOGS, false, 70, 175);
		settle();
		notHere(one, h(ids[2]));
		one.deletedHere.add(h(ids[2]));
		check("several at once");
		days(2);
		notHere(one, h(ids[2]));
		check("several at once, later");
		one.logout(h(ids[3]));
		one.login(h(ids[2]), names[2]);
		one.deletedHere.clear();
		settle();
		check("all four again");
		days(2);
		check("all four again, later");
	}

	/** Killed before, during and after the pull, and after a sale. */
	@Test
	public void killedAroundARestore() throws Exception
	{
		for (int at = 0; at < 4; at++)
		{
			folderSuffix = String.valueOf(at);
			onePlaysTwoHaveIt(76 + at * 100);
			Filepath file = backup(one);
			one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
			settle();
			one.rt.restoreFrom(h(NEW_FOLDER), file).join();
			if (at == 1)
			{
				one.net.pageLimit = 3;
				one.net.pullBudget = 7;
				one.tick();
			}
			else if (at == 2)
			{
				one.tick(); // pulled, nothing flushed yet
			}
			else if (at == 3)
			{
				one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
				one.tick();
			}
			one.crash();
			one.net.pullBudget = Integer.MAX_VALUE;
			one.net.pageLimit = Integer.MAX_VALUE;
			one.restart();
			one.login(h(NEW_FOLDER), player);
			settle();
			check("killed at " + at);
			if (at != 3)
			{
				one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
			}
			settle();
			assertEquals(0, holds(one, LOGS));
			days(1);
			check("killed at " + at + ", sold, a day later");
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
		}
	}

	/** Another PC's lines for a month before the last save of the numbers, then a crash: the next start has them. */
	@Test
	public void olderLinesThenACrash() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = a.seedFuzz(91, 30, h("9901"));
		b.seedEmpty(x, h("9901"));
		a.start();
		b.start();
		a.awaitUpgraded(x);
		b.awaitUpgraded(x);
		a.login(h("9901"), x);
		settle();
		a.net.offline = true;
		a.flip(h("9901"), 1515, 100, 140, 170);
		a.offer(h("9901"), 1515, true, 50, 150);
		a.logout(h("9901"));
		site.advance(40 * 24 * 3_600_000L);
		b.login(h("9901"), x);
		b.flip(h("9901"), 561, 100, 120, 131);
		b.tick();
		b.logout(h("9901"));
		b.rt.engine().flush().join();
		a.net.offline = false;
		a.tick();
		a.tick();
		b.tick();
		b.tick();
		String live = b.view(Collections.singleton(h("9901")));
		b.crash();
		b.restart();
		String after = b.view(Collections.singleton(h("9901")));
		assertEquals(live, after);
	}

	/**
	 * The new folder's swap is tried again, or fails and the old folder is put back, while a second client records into the
	 * short-lived folder in its place. Either way the account is pulled again, and what was recorded counts once, on both PCs.
	 */
	@Test
	public void aSwapTriedAgainOrUndoneIsPulledAgain() throws Exception
	{
		String before = folderSuffix;
		for (String what : new String[]{"restore", "failed restore", "rebuild", "failed rebuild"})
		{
			folderSuffix = String.valueOf(folderRun);
			String hash = h(NEW_FOLDER);
			onePlaysTwoHaveIt(110 + folderRun);
			one.offer(hash, LOGS, true, 100, 140);
			settle();
			Filepath file = backup(one);
			Offer o = new Offer();
			o.item = 560;
			o.buy = true;
			o.slot = 3;
			o.total = 100;
			o.price = 200;
			o.placedAt = site.now();
			o.filled = 40;
			shows(one, o, false);
			one.offer(hash, LOGS, false, 30, 170);
			one.logout(hash);
			settle();
			other.login(hash, player);
			other.offer(hash, LOGS, false, 20, 171);
			other.logout(hash);
			settle();
			check(what + ": before");
			site.advance(5_000);
			boolean fails = what.startsWith("failed");
			java.util.concurrent.atomic.AtomicInteger swaps = new java.util.concurrent.atomic.AtomicInteger();
			try (com.flippingutilities.v2.storage.DirFaults f = com.flippingutilities.v2.storage.DirFaults.refuse((from, to) ->
			{
				if (!from.startsWith(hash + ".building-") || !to.equals(hash))
				{
					return false;
				}
				if (swaps.incrementAndGet() == 1)
				{
					recordedInItsPlace(hash, o);
				}
				return fails;
			}))
			{
				if (what.endsWith("restore"))
				{
					one.rt.restoreFrom(hash, file).join();
				}
				else
				{
					one.rt.rebuild(hash, MigrationMode.RECALC, null, null).join();
				}
				assertFalse(what, fails);
			}
			catch (java.util.concurrent.CompletionException e)
			{
				assertTrue(what + ": " + e, fails);
			}
			assertTrue(what + ": tried again", swaps.get() > 1);
			assertFalse(what + ": not marked as complete", LedgerSync.isWhole(one.rt.profile().account(hash).state()));
			long pulled = one.engine.counters()[2];
			o.filled = 60;
			one.login(hash, player);
			shows(one, o, true);
			settle();
			assertTrue(what + ": all of it", one.engine.counters()[2] - pulled >= siteLines(one));
			assertEquals(what, 50, holds(one, LOGS));
			o.filled = 100;
			shows(one, o, false);
			settle();
			assertEquals(what, Long.valueOf(100), siteState().fills.get(o.id));
			assertEquals(what, Long.valueOf(100), unitsOf(one, o.id));
			stays(what);
			for (Pc p : pcs)
			{
				p.dispose();
			}
			pcs.clear();
			user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
			folderRun++;
		}
		folderSuffix = before;
	}

	/** A client that plays the account sees 60 of the order while a folder stands in the account's place. */
	private void recordedInItsPlace(String hash, Offer o)
	{
		try (com.flippingutilities.v2.storage.ProfileStore p = new com.flippingutilities.v2.storage.ProfileStore(
			Filepath.Unchecked.getRooted(one.root), com.flippingutilities.v2.storage.StoreOptions.builder().fsync(false).clock(site::now).build()))
		{
			com.flippingutilities.v2.storage.AccountStore a = p.account(hash);
			assertTrue(a.tryAcquirePlayer());
			com.flippingutilities.v2.storage.fills.FillCoalescer c = new com.flippingutilities.v2.storage.fills.FillCoalescer(
				new com.flippingutilities.v2.storage.fills.InboxFactLog(a, new com.flippingutilities.v2.storage.Inbox(a), null));
			c.recover();
			long at = site.now();
			c.observe(TradeRecord.builder().id(o.id).account(hash).itemId(o.item).buy(o.buy).slot(o.slot).offerPrice(o.price).totalQty(o.total)
				.filledQty(60L).spent(60 * o.price).state(TradeState.ACTIVE).createdAt(o.placedAt).updatedAt(at).source("plugin").build(), at, at,
				Quality.LIVE);
			c.flushAll();
			a.releasePlayer();
		}
		catch (IOException e)
		{
			throw new AssertionError(e);
		}
	}

	/** An old name's 1.x file with a recipe flip made two minutes after {@code at}. Its profit is 2 * (9,000 - 180 - 1,000). */
	private void laterRecipe(Pc p, long at) throws Exception
	{
		file(p, "Old Name", "none", recipeOf(at + 120_000, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, at, 3),
			4163, offerOf("m1", 4163, false, 2, 2, 9_000, at + 60_000, 4));
		Path f = p.root.resolve("Old Name.json");
		Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("'accountId':'none',".replace('\'', '"'), "").getBytes(StandardCharsets.UTF_8));
		oldFile = "Old Name.json";
	}

	/** The claimed file has a recipe flip 1.x made after the account's own upgrade: a choice here ({@code recipesOf1x}), which comes and goes with the file. */
	@Test
	public void aLaterRecipeGoesWithItsFile() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, made = 2 * (9_000 - 180 - 1_000);
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			folderSuffix = String.valueOf(folderRun++);
			String msg = "own file " + mode, x = h(NEW_FOLDER), name = "Mine" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			a.waitsForOthers = true;
			long t = site.now() - 3 * day;
			file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
			upgradedAs(a, x, name, mode);
			b.start();
			site.advance(day);
			laterRecipe(a, site.now());
			site.advance(180_000);
			a.rt.checkV1Soon();
			readsTheFile(a);
			rounds();
			long before = totalOf(a, x), stock = held(a, x);
			for (int i = 0; i < 2; i++)
			{
				a.rt.claim(oldFile, x, name).join();
				rounds();
				rounds();
				for (Pc p : pcs)
				{
					assertEquals(msg + ", claimed " + i + p, before + made, totalOf(p, x));
					assertEquals(msg + ", claimed " + i + p, stock + 3, held(p, x));
				}
				check(msg + ", claimed " + i);
				assertTrue(a.rt.rebuild(x, mode, null, null).join());
				rounds();
				assertEquals(msg + ", rebuilt " + i, before + made, totalOf(a, x));
				check(msg + ", rebuilt " + i);
				assertEquals("not an answer of the player's", 0, a.rt.unclaimPreview(x).join().getChoices());
				a.rt.unclaim(x).join();
				rounds();
				rounds();
				assertTrue(a.rt.rebuild(x, mode, null, null).join());
				rounds();
				for (Pc p : pcs)
				{
					assertEquals(msg + ", given back " + i + p, before, totalOf(p, x));
					assertEquals(msg + ", given back " + i + p, stock, held(p, x));
				}
				check(msg + ", given back " + i);
			}
			String y = h("981" + mode.ordinal());
			a.rt.claim(oldFile, y, "Right").join();
			rounds();
			rounds();
			assertEquals(msg, made, totalOf(a, y));
			assertEquals(msg, before, totalOf(a, x));
			check(msg + ", the right one");
			sameOnANewPc(msg + ", a new PC", a, y);
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * 1.x copied the history at a rename, so the account's own file and the one it gives back have the same trades. One of them that its own
	 * file lacks later, and that the player keeps, isn't one of the file given back: a rebuild has it. Nobody has logged in since the upgrade:
	 * the undo knows from the journal alone that 1.x's results count (the state gets the account's record at a login).
	 */
	@Test
	public void aTradeBothFilesHaveStaysTheAccounts() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h("982" + mode.ordinal()), name = "Renamed" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			a.waitsForOthers = true;
			long t = site.now() - 5 * day;
			String buy = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1), sale = offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
			String later = "," + offerOf("s2", 4151, false, 3, 3, 2_500, t + 2 * day, 2);
			file(a, name, x, "", 4151, buy + "," + sale);
			file(a, "Old Name", "none", "", 4151, buy + "," + sale + later);
			Path f = a.root.resolve("Old Name.json");
			Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\"accountId\":\"none\",", "").getBytes(StandardCharsets.UTF_8));
			oldFile = "Old Name.json";
			upgradedAs(a, x, name, mode);
			b.start();
			readsTheFile(a);
			rounds();
			long before = totalOf(a, x), stock = held(a, x);
			Map<String, Long> had = counted(a.rt, x);
			Long since = a.rt.engine().frozenBefore(x).join();
			assertEquals(mode == MigrationMode.HYBRID, since != null);
			a.rt.claim(oldFile, x, name).join();
			rounds();
			assertTrue(mode + "", totalOf(a, x) > before);
			a.rt.unclaim(x).join();
			rounds();
			rounds();
			assertEquals(mode + ", given back", had, counted(a.rt, x));
			for (Pc p : pcs)
			{
				Long now = p.rt.engine().frozenBefore(x).join();
				assertEquals(mode + ", given back" + p, since == null ? 0 : (long) since, now == null ? 0 : (long) now);
			}
			check(mode + ", given back");
			file(a, name, x, "", 4151, buy);
			site.advance(120_000);
			a.rt.checkV1Soon();
			awaitTrue("asks", () -> !a.rt.pendingDeletions(x).join().getTrades().isEmpty());
			a.rt.resolvePendingDeletions(x, Collections.emptySet()).join();
			for (int i = 0; i < 2; i++)
			{
				assertTrue(a.rt.rebuild(x, mode, null, null).join());
				rounds();
				rounds();
				for (Pc p : pcs)
				{
					assertEquals(mode + ", rebuilt " + i + p, had, counted(p.rt, x));
					assertEquals(mode + ", rebuilt " + i + p, before, totalOf(p, x));
					assertEquals(mode + ", rebuilt " + i + p, stock, held(p, x));
				}
				check(mode + ", rebuilt " + i);
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/** A second PC gave a file back before its first sync, and that one has the account calculated once more: the file stays out. */
	@Test
	public void calculatedOnceMoreWithoutTheFileGivenBack() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		folderSuffix = String.valueOf(folderRun++);
		String x = h(NEW_FOLDER), name = "Second" + folderSuffix;
		Pc a = pc("A"), b = pc("B");
		b.waitsForOthers = true;
		long t = site.now() - 5 * day;
		String both = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
		file(a, name, x, "", 4151, both);
		file(b, name, x, "", 4151, both + "," + offerOf("s2", 4151, false, 3, 3, 2_500, t + 2 * day, 2));
		laterRecipe(b, t + 3 * day);
		upgradedAs(a, x, name, MigrationMode.HYBRID);
		rounds();
		site.advance(day);
		b.net.offline = true;
		b.start();
		b.awaitUpgraded(name);
		if (b.rt.statusOf(x).getMode() != MigrationMode.RECALC)
		{
			assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		}
		readsTheFile(b);
		Map<String, Long> had = counted(b.rt, x);
		b.rt.claim(oldFile, x, name).join();
		settle();
		assertEquals(had.size() + 2, counted(b.rt, x).size());
		b.rt.unclaim(x).join();
		settle();
		java.util.concurrent.atomic.AtomicInteger rebuilds = new java.util.concurrent.atomic.AtomicInteger();
		b.rt.beforeRebuildDoneForTest = hash -> rebuilds.incrementAndGet();
		b.net.offline = false;
		settle();
		awaitTrue("calculated once more", () -> rebuilds.get() == 1);
		rounds();
		inTheSitesWay(b, x);
		rounds();
		rounds();
		long all = 4 * (2_000 - 40 - 1_000) + 3 * (2_500 - 50 - 1_000);
		for (Pc p : Arrays.asList(a, b))
		{
			assertEquals("" + p, all, totalOf(p, x));
			assertEquals("" + p, had, counted(p.rt, x));
			assertEquals("" + p, MigrationMode.HYBRID, p.rt.statusOf(x).getMode());
		}
		check("without the file");
		assertEquals(1, rebuilds.get());
		sameOnANewPc("a new PC", a, x);
		folderSuffix = suffix;
	}

	/** A backup from before the claim is restored before the site has heard that the file was given back: it hears it all the same. */
	@Test
	public void aFileIsGivenBackAndABackupRestored() throws Exception
	{
		for (String how : new String[]{"offline", "offline, own file", "known there"})
		{
			ownFileToo = how.endsWith("own file");
			Pc a = withAnOldName(281, true);
			claimsWrongly(a);
			later();
			a.net.offline = how.startsWith("offline");
			a.rt.unclaim(wrong).join();
			later();
			Filepath backup = a.rt.automaticBackups(wrong).stream().filter(b -> b.getReason().equals("before-claim")).findFirst().get().getFile();
			for (int i = 0; i < 2; i++)
			{
				a.rt.restoreFrom(wrong, backup).join();
				later();
				assertEquals(how, plus(wrongHad, false), counted(a.rt, wrong));
			}
			a.stop();
			a.restart();
			a.net.offline = false;
			later();
			later();
			hasTheFile(how + ", restored", null);
			a.rt.claim(oldFile, right, "Right").join();
			later();
			hasTheFile(how + ", the right one", right);
			brandNew();
			hasTheFile(how + ", a new PC", right);
			check(how);
			ownFileToo = false;
			anotherUser();
		}
	}

	/**
	 * One PC gives the file back, and another one that hasn't heard of it claims it for the same account later. That counts, as the last word;
	 * and it can be given back there, though the account had the trades there already when it was claimed.
	 */
	@Test
	public void aFileIsGivenBackHereAndClaimedThere() throws Exception
	{
		for (String how : new String[]{"the claim last", "the undo last", "rebuilt in between", "both give it back"})
		{
			ownFileToo = false;
			Pc a = withAnOldName(291, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			settle();
			readsTheFile(b);
			claimsWrongly(a);
			later();
			a.net.offline = b.net.offline = true;
			boolean undoLast = how.equals("the undo last");
			int all = a.rt.unclaimPreview(wrong).join().getTrades();
			assertTrue(all >= fromFile.size());
			if (!undoLast)
			{
				a.rt.unclaim(wrong).join();
				site.advance(60_000);
			}
			b.rt.claim(oldFile, wrong, "Wrong").join();
			if (undoLast)
			{
				site.advance(60_000);
				a.rt.unclaim(wrong).join();
			}
			if (how.startsWith("both"))
			{
				site.advance(60_000);
				b.rt.unclaim(wrong).join();
			}
			later();
			a.net.offline = b.net.offline = false;
			later();
			later();
			boolean has = !undoLast && !how.startsWith("both");
			hasTheFile(how, has ? wrong : null);
			if (how.startsWith("rebuilt"))
			{
				assertTrue(b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
				later();
				hasTheFile(how, wrong);
			}
			if (b.rt.takenOver(wrong).join() != null)
			{
				assertEquals(how, has ? all : 0, b.rt.unclaimPreview(wrong).join().getTrades());
				b.rt.unclaim(wrong).join();
				later();
				hasTheFile(how + ", given back there", null);
			}
			b.rt.claim(oldFile, right, "Right").join();
			later();
			hasTheFile(how + ", the right one", right);
			playsBoth(a);
			playsBoth(b);
			brandNew();
			hasTheFile(how + ", a new PC", right);
			check(how);
			anotherUser();
		}
	}

	/**
	 * The same account gets the file again on the other PC, and the one that gave it back only hears of it: it journals what is newer than that,
	 * and skips what is older. The other PC's clock doesn't matter once it knows of the undo: what it writes is later than that. When it
	 * doesn't, the clocks say what was last, and all agree.
	 */
	@Test
	public void theOtherPcTakesTheFileAgain() throws Exception
	{
		for (String how : new String[]{"here", "away", "away, the other clock behind", "away over both", "away over both, the other clock behind"})
		{
			ownFileToo = false;
			boolean unheard = how.startsWith("away over both"), behind = how.endsWith("behind");
			Pc a = withAnOldName(293, true);
			Pc b = pc("B");
			b.waitsForOthers = true;
			b.skew = behind ? -120_000 : 0;
			Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
			b.start();
			settle();
			readsTheFile(b);
			claimsWrongly(a);
			later();
			a.net.offline = unheard;
			a.rt.unclaim(wrong).join();
			if (unheard)
			{
				site.advance(60_000);
			}
			else
			{
				later();
				hasTheFile(how + ", given back", null);
			}
			a.net.offline = how.startsWith("away");
			b.rt.claim(oldFile, wrong, "Wrong").join();
			String noted = fromFile.keySet().stream().filter(id -> !b.trade(wrong, id).isExcluded()).findFirst().get();
			TradeRecord t = b.trade(wrong, noted);
			b.rt.engine().append(wrong, Collections.singletonList(t.toBuilder().account(wrong).note("for the raid")
				.modifiedAt(Math.max(b.now(), Edits.markedAt(t) + 1)).build())).join();
			later();
			a.net.offline = false;
			later();
			later();
			boolean has = !(unheard && behind);
			hasTheFile(how, has ? wrong : null);
			for (Pc p : has ? new Pc[]{a, b, brandNew()} : new Pc[0])
			{
				assertEquals(how + ": " + p, "for the raid", p.trade(wrong, noted).getNote());
				assertFalse(how + ": " + p, p.trade(wrong, noted).isDeleted());
			}
			if (has)
			{
				assertTrue(b.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
				later();
				hasTheFile(how + ", rebuilt", wrong);
				if (unheard)
				{
					// (the trade with the note stays: its last edit is from after the undo, so that PC never heard that it was given back)
					check(how);
					anotherUser();
					continue;
				}
				b.rt.unclaim(wrong).join();
				later();
				hasTheFile(how + ", given back there", null);
			}
			a.rt.claim(oldFile, right, "Right").join();
			later();
			hasTheFile(how + ", the right one", right);
			check(how);
			anotherUser();
		}
	}

	/**
	 * The site has one line a trade. The wrong account gives the file back, the right one gets it and gives it back too, and then the
	 * wrong one gets it on a PC that never heard of the first undo, as nothing on the site says it any more. The PC of that undo takes
	 * the trades back all the same, and keeps them when it is started again, pulls from the start or calculates the account.
	 */
	@Test
	public void theFirstOneTakesTheFileAgainAfterAnother() throws Exception
	{
		for (String how : new String[]{"a new PC", "a new PC, own file", "always there", "away", "away since the first claim",
			"away since the first claim, own file", "claimed while away", "claimed while away since the first claim",
			"away, without the right one", "calculated before it hears, own file"})
		{
			ownFileToo = how.endsWith("own file");
			Pc a = withAnOldName(381, true);
			Pc b = how.startsWith("a new PC") ? null : anotherWithTheFile(a);
			later();
			boolean since = how.contains("since the first claim");
			if (how.endsWith("without the right one"))
			{
				b.rt.keepHere(right, true).join();
			}
			if (how.contains("away") && !since)
			{
				b.net.offline = true;
			}
			claimsWrongly(a);
			later();
			if (since)
			{
				hasTheFile(how + ", claimed", wrong);
				b.net.offline = true;
			}
			a.rt.unclaim(wrong).join();
			later();
			a.rt.claim(oldFile, right, "Right").join();
			later();
			hasTheFile(how + ", the right one", right);
			a.rt.unclaim(right).join();
			later();
			hasTheFile(how + ", nobody", null);
			b = b == null ? anotherWithTheFile(a) : b;
			if (!how.startsWith("claimed while away"))
			{
				b.net.offline = false;
				later();
				later();
				hasTheFile(how + ", nobody, both there", null);
			}
			a.net.offline = how.startsWith("calculated");
			b.rt.claim(oldFile, wrong, "Wrong").join();
			b.net.offline = false;
			later();
			if (a.net.offline)
			{
				assertTrue(a.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
				later();
				a.net.offline = false;
			}
			later();
			hasTheFile(how + ", taken there", wrong);
			a.rt.keepHere(wrong, true).join();
			later();
			a.rt.keepHere(wrong, false).join();
			later();
			later();
			a.stop();
			a.restart();
			later();
			hasTheFile(how + ", from the start", wrong);
			assertEquals("only with a file of its own", ownFileToo, a.rt.rebuild(wrong, MigrationMode.RECALC, null, null).join());
			later();
			hasTheFile(how + ", calculated again", wrong);
			b.rt.keepHere(right, false).join();
			later();
			b.rt.unclaim(wrong).join();
			later();
			hasTheFile(how + ", given back there", null);
			a.rt.claim(oldFile, right, "Right").join();
			later();
			later();
			brandNew();
			hasTheFile(how + ", the right one again", right);
			check(how);
			anotherUser();
		}
	}

	private Pc anotherWithTheFile(Pc a) throws Exception
	{
		Pc b = pc("B");
		b.waitsForOthers = true;
		Files.copy(a.root.resolve(oldFile), b.root.resolve(oldFile));
		b.start();
		settle();
		readsTheFile(b);
		return b;
	}

	private void days(int n) throws Exception
	{
		for (int i = 0; i < n; i++)
		{
			site.advance(24 * 3_600_000L);
			settle();
		}
	}

	// ------------------------------------------------------------------ an account the site knows from 1.x

	private static final int SET = 12960, PIECE_1 = 1155, PIECE_2 = 1117, PIECE_3 = 1075;
	private static final String KNOWN = "9901";

	private boolean isFake()
	{
		return site instanceof Fake;
	}

	private FakeSyncServer fake()
	{
		return ((Fake) site).server;
	}

	/**
	 * An upgraded 1.x history of about 300 trades, with what the 1.x plugin had sent of it on the site: duplicates 1.x had saved
	 * twice (excluded here, not there), a hidden offer, a set taken apart and its pieces sold. Signed out so far.
	 */
	private Pc knownFrom1x() throws Exception
	{
		Pc a = pc("A");
		a.waitsForOthers = true;
		a.signedIn = false;
		player = a.seedFuzz(120, 150, h(KNOWN));
		a.start();
		a.awaitUpgraded(player);
		a.login(h(KNOWN), player);
		a.offer(h(KNOWN), SET, true, 1, 1_000_000);
		a.offer(h(KNOWN), PIECE_1, false, 1, 700_000);
		String sale = a.lastTrade;
		String id = UUID.randomUUID().toString();
		RecipeNode tree = RecipeNode.builder().itemId(PIECE_1).qty(1).child(RecipeNode.builder().itemId(SET).qty(1).build()).weight(700_000)
			.coProduct(new RecipeNode.CoProduct(PIECE_2, 1, "m:" + id + ".co0", 300_000))
			.coProduct(new RecipeNode.CoProduct(PIECE_3, 1, "m:" + id + ".co1", 100_000)).build();
		a.rt.engine().apply(h(KNOWN), decision(h(KNOWN), DecisionOp.RECIPE).id(id).ref("f:" + sale + ":0").from(0L).to(1L).tree(tree).build()).join();
		a.offer(h(KNOWN), PIECE_2, false, 1, 320_000);
		// a sale of the item with the most of them: the results of that item are made again before they ever went up
		Map<Integer, List<TradeRecord>> sales = new TreeMap<>();
		a.trades(h(KNOWN)).stream().filter(t -> !t.isExcluded() && !t.isBuy()).forEach(t -> sales.computeIfAbsent(t.getItemId(), k -> new ArrayList<>()).add(t));
		TradeRecord hidden = sales.values().stream().max(java.util.Comparator.comparingInt(List::size)).get().stream()
			.min(java.util.Comparator.comparingLong(TradeRecord::getCreatedAt)).get();
		a.rt.engine().append(h(KNOWN), Collections.singletonList(hidden.toBuilder().account(h(KNOWN)).excluded(true).build())).join();
		assertTrue("a duplicate 1.x saved", a.trades(h(KNOWN)).stream().filter(TradeRecord::isExcluded).count() > 1);
		Assume.assumeTrue("this site has no sync v1", site.v1Account(user, h(KNOWN), player, a.trades(h(KNOWN))));
		return a;
	}

	/** Every result by what it is made of, and everything the account shows. */
	private String numbers(Pc p)
	{
		return numbers(p, h(KNOWN));
	}

	private static String numbers(Pc p, String hash)
	{
		List<String> out = new ArrayList<>();
		for (TransactionRecord x : p.localState(Collections.singleton(hash)).live.values())
		{
			out.add(x.getType() + " " + x.getInputs() + " " + x.getOutputs() + " " + x.getMakes() + " " + x.getProfit());
		}
		Collections.sort(out);
		return String.join(NL, out) + NL + p.view(Collections.singleton(hash));
	}

	/** This PC's own results that were voided. */
	private long voided(Pc p)
	{
		long[] n = {0};
		p.rt.read(() ->
		{
			Set<String> own = new HashSet<>();
			p.rt.profile().account(h(KNOWN)).loadAll(e ->
			{
				if (e.getRecord() instanceof TransactionRecord && !e.isRemote())
				{
					own.add(((TransactionRecord) e.getRecord()).getId());
				}
			});
			p.rt.profile().account(h(KNOWN)).loadAll(e -> n[0] += e.getRecord() instanceof VoidRecord
				&& own.contains(((VoidRecord) e.getRecord()).getTransactionId()) ? 1 : 0);
			return null;
		}).join();
		return n[0];
	}

	private int schema() throws Exception
	{
		return site.transport(user).hello(null).getSchema();
	}

	/**
	 * The first sign-in changes nothing the player sees: profit, flips and held items are what they were, on this PC, and then on
	 * the site and on a new PC. No result is voided and made again, none is refused.
	 */
	@Test
	public void firstSignInOfAnAccountTheSiteKnowsFrom1x() throws Exception
	{
		Pc a = knownFrom1x();
		String before = numbers(a);
		long voided = voided(a);
		a.signedIn = true;
		settle();
		assertEquals("after the first sign-in", before, numbers(a));
		assertEquals("no result was made again", voided, voided(a));
		if (schema() < 2)
		{
			refusals.removeIf(q -> q.contains(" UNKNOWN_REF ") && q.contains(".co0")); // (the sale of a piece, sent once)
			assertTrue(refusals.toString(), refusals.isEmpty());
			return; // the site can't hold the set taken apart yet
		}
		check("signed in");
		site.advance(24 * 3_600_000L);
		settle();
		a.stop();
		a.restart();
		a.login(h(KNOWN), player);
		settle();
		Pc b = pc("B");
		b.start();
		settle();
		assertEquals("a day and a restart later", before, numbers(a));
		assertEquals("a new PC", before, numbers(b));
		check("a new PC");
	}

	/**
	 * A site that reads the older format doesn't get what it would cut or refuse: it counts here, without retries or repairs. Once the
	 * hello says the newer one it goes up, once. During a deploy a push can still reach the old version: then again.
	 */
	@Test
	public void recipesWithSeveralProductsWaitForTheSite() throws Exception
	{
		Assume.assumeTrue("sets the site's format", isFake());
		fake().schema = 1;
		Pc a = knownFrom1x();
		String before = numbers(a);
		a.signedIn = true;
		settle();
		for (int i = 0; i < 5; i++)
		{
			site.advance(3_600_000);
			settle();
		}
		assertEquals("counted here", before, numbers(a));
		assertEquals("asked about once: " + refusals, 1, refusals.size());
		assertTrue(refusals.toString(), refusals.get(0).contains(" UNKNOWN_REF ") && refusals.get(0).contains(".co0"));
		assertNull("no repair", a.rt.read(() -> a.rt.profile().account(h(KNOWN)).state().section("sync").get("repairs")).join());
		assertTrue("not on the site yet", siteState().live.values().stream().allMatch(x -> x.getMakes().isEmpty()));

		// the deploy: the hello comes from the new version, the pushes still reach the old one
		fake().saysSchema = 2;
		a.stop();
		a.restart();
		a.login(h(KNOWN), player);
		settle();
		assertEquals("still counted here", before, numbers(a));
		fake().schema = 2;
		fake().saysSchema = 0;
		refusals.clear();
		site.advance(3_600_000);
		settle();
		a.stop();
		a.restart();
		a.login(h(KNOWN), player);
		settle();
		check("the site reads them now");
		assertEquals(before, numbers(a));
		int pushed = a.pushed;
		site.advance(3_600_000);
		settle();
		a.stop();
		a.restart();
		settle();
		assertEquals("once", pushed, a.pushed);
		Pc b = pc("B");
		b.start();
		settle();
		assertEquals("a new PC", before, numbers(b));
	}

	/**
	 * An account a plugin before this one had synced: the site's bare trades are the last lines of its journal. What was hidden here
	 * stays so, on this PC, on the site after the next sync and on a new PC. (Results the site voided: {@link #damaged}.)
	 */
	@Test
	public void anAccountDamagedByAnOlderPluginHeals() throws Exception
	{
		Assume.assumeTrue("changes the site's data", isFake());
		Pc a = knownFrom1x();
		String before = numbers(a);
		a.signedIn = true;
		settle();
		check("in step");
		// what the older plugin took over: the pulled trades without their marks, as the site had them
		List<StoredRecord> bare = new ArrayList<>();
		for (TradeRecord t : a.trades(h(KNOWN)))
		{
			if (t.isExcluded())
			{
				fake().unmark(user, t.getId());
				bare.add(StoredRecord.of(site.now(), new int[]{t.getItemId()}, t.toBuilder().excluded(false).modifiedAt(null).build()));
			}
		}
		assertTrue(bare.size() > 1);
		a.signedIn = false;
		a.stop();
		a.restart();
		a.rt.engine().appendRemote(h(KNOWN), bare).join();
		a.rt.engine().settleRemote().join();
		a.stop();
		a.cursor = site.transport(user).hello(null).getCursor();
		a.signedIn = true;
		a.restart();
		a.login(h(KNOWN), player);
		settle();
		// (a trade's marks are those set last, whichever of its lines came last: nothing to see here, and the site gets them again)
		assertTrue("the marks set here stay", numbers(a).startsWith(before.substring(0, before.indexOf("== "))));
		check("in step again");
		a.stop();
		// the folder of an older plugin: never looked over
		Path state = a.root.resolve("accounts").resolve(h(KNOWN)).resolve("account.json");
		for (Path f : new Path[]{state, state.resolveSibling("account.json.bak")})
		{
			if (Files.exists(f))
			{
				JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
				o.getAsJsonObject("sync").remove("edits");
				o.getAsJsonObject("sync").remove("verified");
				Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
			}
		}
		a.restart();
		a.login(h(KNOWN), player);
		settle();
		check("healed");
		assertTrue("as before the damage", numbers(a).startsWith(before.substring(0, before.indexOf("== "))));
		Pc b = pc("B");
		b.start();
		settle();
		check("healed, on a new PC");
	}

	/** Voids the site makes name no item. The results they end stay ended when the account is calculated again. */
	@Test
	public void aVoidOfTheSiteHoldsInARecalculation() throws Exception
	{
		onePlaysTwoHaveIt(130);
		one.flip(h(NEW_FOLDER), LOGS, 100, 140, 150);
		one.logout(h(NEW_FOLDER));
		settle();
		// a trade deleted on the site: it voids what used it
		TradeRecord buy = one.trades(h(NEW_FOLDER)).stream().filter(t -> t.getItemId() == LOGS && t.isBuy()).findFirst().get();
		Pc third = pc("C");
		third.start();
		settle();
		third.login(h(NEW_FOLDER), player);
		third.rt.engine().append(h(NEW_FOLDER), Collections.singletonList(buy.toBuilder().account(h(NEW_FOLDER)).deleted(true)
			.modifiedAt(site.now()).build())).join();
		settle();
		check("deleted");
		for (Pc p : Arrays.asList(one, other, third))
		{
			String shown = p.view(Collections.singleton(h(NEW_FOLDER)));
			p.rt.engine().reloadLater(h(NEW_FOLDER), Collections.emptySet(), true).join();
			p.rt.engine().settleRemote().join();
			assertEquals(p + " calculated again", shown, p.view(Collections.singleton(h(NEW_FOLDER))));
		}
		settle();
		check("calculated again everywhere");
	}

	/** A site that wants a newer plugin (426): this one goes on alone, says so, and a newer one later sends all of it. */
	@Test
	public void aSiteThatWantsANewerPlugin() throws Exception
	{
		Assume.assumeTrue("sets what the site wants", isFake());
		onePlaysTwoHaveIt(131);
		one.waitsForOthers = false;
		one.flip(h(NEW_FOLDER), LOGS, 100, 140, 150);
		settle();
		fake().needsProtocol = 9;
		one.flip(h(NEW_FOLDER), LOGS, 50, 141, 151);
		one.engine.requestSync();
		one.engine.tick();
		assertEquals(SyncV2Status.State.INCOMPATIBLE, one.engine.status().getState());
		assertEquals(SyncV2Status.Reason.PLUGIN_TOO_OLD, one.engine.status().getReason());
		one.offer(h(NEW_FOLDER), LOGS, true, 30, 142);
		one.stop();
		one.restart();
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 20, 152);
		one.engine.tick();
		assertEquals("recorded and counted here", 10, holds(one, LOGS));
		assertEquals("three flips", 3, one.localState(Collections.singleton(h(NEW_FOLDER))).live.values().stream()
			.filter(x -> x.getOutputs().stream().anyMatch(l -> l.getRef().startsWith("f:")) && x.getProfit() != null
				&& (x.outputQty() == 100 || x.outputQty() == 50 || x.outputQty() == 20) && x.getClosedAt() > 1_790_000_000_000L).count());
		String here = one.view(Collections.singleton(h(NEW_FOLDER)));
		// the newer plugin
		fake().needsProtocol = 0;
		one.stop();
		one.restart();
		one.login(h(NEW_FOLDER), player);
		site.advance(3_700_000);
		settle();
		check("nothing is lost");
		assertEquals(here, one.view(Collections.singleton(h(NEW_FOLDER))));
	}

	/** One fill of {@code qty} at {@code at}, seen late when that is in the past. */
	private String trades(Pc p, String hash, int item, boolean buy, long qty, long each, long at)
	{
		String id = UUID.randomUUID().toString();
		p.rt.engine().append(hash, Arrays.asList(TradeRecord.builder().id(id).account(hash).itemId(item).buy(buy).slot(1).totalQty(qty).filledQty(qty)
				.spent(qty * each).state(TradeState.COMPLETE).createdAt(at - 500).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(0).account(hash).itemId(item).buy(buy).qty(qty).spent(qty * each).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		site.advanceQuietly(1_000);
		return id;
	}

	/** Takes {@code qty} sets apart for the sale {@code sale} of piece 1. */
	private DecisionRecord takeApart(Pc p, String hash, String sale, long qty)
	{
		String id = UUID.randomUUID().toString();
		DecisionRecord d = decision(hash, DecisionOp.RECIPE).id(id).ref("f:" + sale + ":0").from(0L).to(qty)
			.tree(RecipeNode.builder().itemId(PIECE_1).qty(qty).child(RecipeNode.builder().itemId(SET).qty(qty).build()).weight(700_000)
				.coProduct(new RecipeNode.CoProduct(PIECE_2, qty, "m:" + id + ".co0", 300_000))
				.coProduct(new RecipeNode.CoProduct(PIECE_3, qty, "m:" + id + ".co1", 100_000)).build()).build();
		p.rt.engine().apply(hash, d).join();
		site.advanceQuietly(1_000);
		return d;
	}

	/** Profit, flips and held items of an account, calculated from nothing but its trades, fills and choices as this PC has them. */
	private String calculatedFresh(Pc p, String hash) throws Exception
	{
		com.flippingutilities.v2.ledger.InMemoryLedgerStore store = new com.flippingutilities.v2.ledger.InMemoryLedgerStore();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				LedgerRecord q = l.getRecord();
				if (!LedgerSync.derived(q))
				{
					store.append(hash, Collections.singletonList(StoredRecord.of(l.getArrivedAt(), l.getItems(), q)));
				}
			});
			return null;
		}).join();
		com.flippingutilities.v2.ledger.LedgerEngine e = new com.flippingutilities.v2.ledger.LedgerEngine(store,
			com.flippingutilities.v2.ledger.LedgerEngine.Options.builder().inline(true).clock(site::now).build());
		e.open().join();
		StringBuilder b = new StringBuilder();
		new TreeMap<>(e.snapshot().getPositions().getOrDefault(hash, Collections.emptyMap())).values().forEach(q -> b.append(q.getItemId()).append(" holds ")
			.append(q.getHeldQty()).append(" for ").append(q.getCostTotal()).append(NL));
		b.append(shown(e.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal()));
		e.close();
		return b.toString();
	}

	private String calculated(Pc p, String hash)
	{
		StringBuilder b = new StringBuilder();
		new TreeMap<>(p.rt.snapshot().getPositions().getOrDefault(hash, Collections.emptyMap())).values().forEach(q -> b.append(q.getItemId()).append(" holds ")
			.append(q.getHeldQty()).append(" for ").append(q.getCostTotal()).append(NL));
		return b.append(shown(p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal())).toString();
	}

	/** A sale that found its purchases in two steps is two results and one flip. */
	private static String shown(PeriodTotals.Row t)
	{
		return t.flips() + " flips, " + t.getQty() + " units, profit " + t.getProfit() + ", cost " + t.getCost() + ", tax " + t.getTax() + ", missing "
			+ t.getMissingQty() + " for " + t.getMissingProceeds();
	}

	/** A set is taken apart and a piece sold. Then an earlier, cheaper purchase of the set turns up: the recipe is made again on the same lots. */
	@Test
	public void aSetBoughtEarlierTurnsUpAfterAPieceWasSold() throws Exception
	{
		onePlaysTwoHaveIt(132);
		String hash = h(NEW_FOLDER);
		long early = site.now() - 60_000;
		trades(one, hash, SET, true, 2, 1_000_000, site.now());
		takeApart(one, hash, trades(one, hash, PIECE_1, false, 1, 700_000, site.now()), 1);
		trades(one, hash, PIECE_2, false, 1, 320_000, site.now());
		settle();
		if (schema() < 2)
		{
			return; // stays on this PC until the site reads it (recipesWithSeveralProductsWaitForTheSite)
		}
		check("sold");
		trades(one, hash, SET, true, 1, 600_000, early);
		settle();
		check("cheaper than thought");
		for (Pc p : Arrays.asList(one, other))
		{
			assertEquals(p + " as calculated fresh", calculatedFresh(p, hash), calculated(p, hash));
		}
		long sales = siteState().live.values().stream().filter(x -> x.getInputs().stream().anyMatch(l -> l.getRef().startsWith("m:"))).count();
		assertEquals("the piece is still sold", 1, sales);
		stays("cheaper");
	}

	/** Histories whose PCs differed as long as the order of the lines decided: choices undone and made again, purchases that turn up late. */
	private static final List<Long> DIFFERED = Arrays.asList(53L, 74L, 94L, 118L, 138L, 146L, 163L, 182L);

	/**
	 * Sets taken apart, pieces sold, purchases that turn up late, choices undone and made again, on two PCs in turn, with rounds and
	 * lost connections in between. At the end both PCs, a new one and the site have what a fresh calculation gives.
	 * {@code -Dv2.recipes.seeds=1,2} replays seeds, {@code -Dv2.recipes.runs=} runs that many. From 1,000 on orders also sell in parts, from
	 * 2,000 on pieces are written off, purchases deleted, and one PC makes its history again.
	 */
	@Test
	public void randomRecipesOnTwoPcs() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		List<Long> seeds = new ArrayList<>();
		String given = System.getProperty("v2.recipes.seeds");
		for (int i = 1; given == null && i <= Integer.getInteger("v2.recipes.runs", 12); i++)
		{
			seeds.add((long) i);
		}
		if (given == null)
		{
			seeds.addAll(DIFFERED);
			seeds.addAll(Arrays.asList(1_001L, 1_002L, 1_003L, 2_001L, 2_002L, 2_003L, 2_004L, 2_005L));
		}
		for (String x : given == null ? new String[0] : given.split(","))
		{
			seeds.add(Long.parseLong(x.trim()));
		}
		String suffix = folderSuffix;
		for (long seed : seeds)
		{
			folderSuffix = String.valueOf(folderRun++);
			onePlaysTwoHaveIt(140 + folderRun);
			one.waitsForOthers = false;
			other.waitsForOthers = false;
			RecipePlay play = new RecipePlay();
			Random rnd = new Random(seed);
			try
			{
				for (int i = 0; i < 40; i++)
				{
					play.play(play.draw(seed, rnd));
				}
				play.end();
			}
			catch (Exception | AssertionError e)
			{
				throw new AssertionError("seed " + seed + ", " + String.join("; ", play.steps) + ": " + e.getMessage(), e);
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/** Another user with new PCs. */
	private void startOver() throws Exception
	{
		for (Pc p : pcs)
		{
			p.dispose();
		}
		pcs.clear();
		refusals.clear();
		user = "e2e-" + UUID.randomUUID().toString().substring(0, 8);
	}

	/** The lots recipes made that are there now, as this PC has them. */
	private static Map<String, String> lots(Pc p, String hash)
	{
		Map<String, String> out = new TreeMap<>();
		Map<String, StoredRecord> newest = new java.util.HashMap<>();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof MovementRecord && ((MovementRecord) l.getRecord()).getOrigin() == Origin.ENGINE)
				{
					MovementRecord m = (MovementRecord) l.getRecord();
					StoredRecord was = newest.putIfAbsent(m.getId(), l);
					if (was != null && !com.flippingutilities.v2.ledger.LedgerEngine.newerLot(was.getArrivedAt(), was.getPosition(), l.getArrivedAt(), l.getPosition()))
					{
						return;
					}
					newest.put(m.getId(), l);
					out.put(m.getId(), m.isDeleted() ? "" : HttpSyncTransport.encode(new SyncLedger.Outgoing(hash,
						m.toBuilder().account(hash).modifiedAt(null).build(), 0, 0, new int[0])).toString());
				}
			});
			return null;
		}).join();
		out.values().removeIf(String::isEmpty);
		return out;
	}

	/**
	 * A set is taken apart, and that recipe changes before any of it is on the site. The push arrives there, its answer gets lost, and
	 * the pull brings the last version of each lot only. The versions before it never go up alone: the site keeps what came last.
	 */
	@Test
	public void theLastVersionOfALotStandsAfterALostAnswer() throws Exception
	{
		if (schema() < 2)
		{
			return; // these recipes don't go up
		}
		String suffix = folderSuffix;
		for (String what : new String[]{"cheaper", "undone", "cheaper, then a restart", "undone, then a restart", "undone on the other PC"})
		{
			folderSuffix = String.valueOf(folderRun++);
			onePlaysTwoHaveIt(1_330 + folderRun);
			one.waitsForOthers = false;
			other.waitsForOthers = false;
			String hash = h(NEW_FOLDER);
			long early = site.now() - 60_000;
			one.net.offline = true;
			trades(one, hash, SET, true, 1, 1_000_000, site.now());
			DecisionRecord d = takeApart(one, hash, trades(one, hash, PIECE_1, false, 1, 700_000, site.now()), 1);
			assertEquals(what, 2, lots(one, hash).size());
			if (what.startsWith("cheaper"))
			{
				String was = lots(one, hash).toString();
				trades(one, hash, SET, true, 1, 600_000, early);
				org.junit.Assert.assertNotEquals(was, lots(one, hash).toString());
			}
			else if (!what.contains("other"))
			{
				one.rt.engine().apply(hash, d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()).join();
				assertEquals(what, Collections.emptyMap(), lots(one, hash));
			}
			site.advanceQuietly(60_000);
			one.net.offline = false;
			one.net.loseDerivedAnswer = true;
			for (int i = 0; i < 5 && !one.net.offline; i++)
			{
				one.tick();
				site.advanceQuietly(20_000);
			}
			assertTrue(what + ": the answer was lost", one.net.offline);
			one.net.loseDerivedAnswer = false;
			if (what.contains("restart"))
			{
				one.stop();
				one.restart();
				one.login(hash, player);
			}
			if (what.contains("other"))
			{
				one.logout(hash);
				site.advance(3_600_000);
				other.login(hash, player);
				settle(other);
				assertEquals(what, 2, lots(other, hash).size());
				other.rt.engine().apply(hash, d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()).join();
				settle(other);
				other.logout(hash);
				settle(other);
				one.login(hash, player);
			}
			one.net.offline = false;
			settle();
			site.advance(3_700_000);
			settle();
			check(what);
			Pc third = pc("C");
			third.start();
			settle();
			assertEquals(what, what.startsWith("cheaper") ? 2 : 0, lots(one, hash).size());
			for (Pc p : Arrays.asList(other, third))
			{
				assertEquals(what + ", the lots of " + p, lots(one, hash), lots(p, hash));
				assertEquals(what + ", " + p, calculated(one, hash), calculated(p, hash));
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * A recipe whose ingredient is made too, in a batch that leaves some over, is chosen on the PC that doesn't write the account. The
	 * one that does makes the result from the pulled choice, and sends what was left over before the result that names it.
	 */
	@Test
	public void aRecipeWithALeftoverChosenOnTheOtherPc() throws Exception
	{
		final int part = 1539, ore = 440;
		String suffix = folderSuffix;
		for (boolean away : new boolean[]{false, true})
		{
			String what = away ? "the writer was away" : "both there";
			folderSuffix = String.valueOf(folderRun++);
			onePlaysTwoHaveIt(1_340 + folderRun);
			String hash = h(NEW_FOLDER);
			trades(one, hash, SET, true, 1, 1_000, site.now());
			trades(one, hash, ore, true, 2, 30, site.now());
			String sale = trades(one, hash, PIECE_1, false, 1, 2_000, site.now());
			settle();
			assertTrue(what, one.engine.isWriter(hash) && !other.engine.isWriter(hash));
			one.net.offline = away;
			String id = UUID.randomUUID().toString();
			RecipeNode tree = RecipeNode.builder().itemId(PIECE_1).qty(1).child(RecipeNode.builder().itemId(SET).qty(1).build())
				.child(RecipeNode.builder().itemId(part).qty(1).produced(3).leftover("m:" + id + ".l")
					.child(RecipeNode.builder().itemId(ore).qty(2).build()).build()).build();
			other.rt.engine().apply(hash, decision(hash, DecisionOp.RECIPE).id(id).ref("f:" + sale + ":0").from(0L).to(1L).tree(tree).build()).join();
			settle(other);
			one.net.offline = false;
			settle();
			check(what);
			assertEquals(what, 1, lots(one, hash).size());
			assertEquals(what, lots(one, hash), lots(other, hash));
			trades(one, hash, part, false, 2, 50, site.now());
			settle();
			check(what + ", the rest sold");
			assertEquals(what, 1, siteState().live.values().stream().filter(x -> x.getInputs().stream().anyMatch(l -> l.getRef().equals("m:" + id + ".l"))).count());
			assertEquals(what, calculated(one, hash), calculated(other, hash));
			assertNull(what + ": no repair", one.rt.read(() -> one.rt.profile().account(hash).state().section("sync").get("repairs")).join());
			startOver();
		}
		folderSuffix = suffix;
	}

	/** An order for 4-dose potions made from 3-dose ones; every third one's recipe gives something else back too. */
	private final class RunningSale
	{
		final String id = UUID.randomUUID().toString();
		final long placed = site.now();
		final com.flippingutilities.v2.ledger.RecipeCatalog.Template recipe;
		/** Units of each part. */
		final List<Long> parts = new ArrayList<>();
		/** The choices made about each part. */
		final Map<Integer, List<String>> answers = new TreeMap<>();

		RunningSale(int number)
		{
			List<com.flippingutilities.v2.ledger.RecipeCatalog.Component> from = Collections.singletonList(
				new com.flippingutilities.v2.ledger.RecipeCatalog.Component(THREE, 4));
			recipe = number % 3 != 0 ? new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, from, 0)
				: new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, from, 7, Collections.singletonList(
					new com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct(229, 1, 5)), 1_000);
		}
	}

	/**
	 * The recipe histories, step by step. A step is text ("apart#3 2 650123", "piece2 1 120500 40%": 40% of the time so far ago), so a
	 * failed history can be played again, and shorter ones kept ({@link #recipeHistoriesThatFailed}).
	 */
	private final class RecipePlay
	{
		final String hash = h(NEW_FOLDER);
		final long start = site.now();
		/** The recipes chosen, by the number of their step. */
		final Map<Integer, DecisionRecord> made = new java.util.LinkedHashMap<>();
		final List<String> steps = new ArrayList<>();
		/** The PC being played on. */
		Pc p = one;
		private int recipes;
		/** Orders for 4-dose potions that sell in parts, by the number of their step. */
		final Map<Integer, RunningSale> running = new java.util.LinkedHashMap<>();
		private int sales;
		/** The purchases of sets. */
		final List<String> sets = new ArrayList<>();
		/** Pieces written off, by the number of their step. */
		final Map<Integer, String> writtenOff = new java.util.HashMap<>();
		private int offs;

		String draw(long seed, Random rnd)
		{
			return seed < 1_000 ? draw(rnd) : seed < 2_000 ? drawWithParts(rnd) : drawWithWriteOffs(rnd);
		}

		/** The same with pieces written off, purchases deleted, and one PC that makes its history again. */
		String drawWithWriteOffs(Random rnd)
		{
			int op = rnd.nextInt(100);
			if (op < 12 && recipes > 0)
			{
				return "off#" + ++offs + " " + (1 + rnd.nextInt(recipes)) + " " + rnd.nextInt(2);
			}
			if (op < 18 && offs > 0)
			{
				return "unoff#" + (1 + rnd.nextInt(offs));
			}
			if (op < 24)
			{
				return "delete#" + rnd.nextInt(8);
			}
			return op == 24 ? "rebuild" : rnd.nextInt(4) == 0 ? drawWithParts(rnd) : draw(rnd);
		}

		/** The same with orders that sell in parts, answers about them, and undoing such an answer for all parts or for one. */
		String drawWithParts(Random rnd)
		{
			int op = rnd.nextInt(100);
			String at = rnd.nextInt(3) == 0 ? " " + rnd.nextInt(100) + "%" : " now";
			int of = sales == 0 ? 0 : 1 + rnd.nextInt(sales);
			if (op < 12)
			{
				return "threes " + (5 + rnd.nextInt(60)) + " " + (6_000 + rnd.nextInt(99)) + at;
			}
			if (op < 17 || (op < 45 && sales == 0))
			{
				return "sold#" + ++sales + " " + (1 + rnd.nextInt(20));
			}
			if (op < 33)
			{
				return "sold#" + of + " " + (1 + rnd.nextInt(20));
			}
			if (op < 41)
			{
				return "answer#" + of;
			}
			if (op < 45)
			{
				return "unanswer#" + of + (rnd.nextBoolean() ? " all" : " " + rnd.nextInt(3));
			}
			if (op < 48)
			{
				return "fours " + (1 + rnd.nextInt(4)) + " " + (8_000 + rnd.nextInt(99)) + at;
			}
			return draw(rnd);
		}

		/** Draws a step that makes sense now. */
		String draw(Random rnd)
		{
			int op = rnd.nextInt(100);
			String at = rnd.nextInt(3) == 0 ? " " + rnd.nextInt(100) + "%" : " now";
			if (op < 25)
			{
				return "set " + (1 + rnd.nextInt(3)) + " " + (900_000 + rnd.nextInt(200_000)) + at;
			}
			if (op < 45)
			{
				return "apart#" + ++recipes + " " + (1 + rnd.nextInt(2)) + " " + (650_000 + rnd.nextInt(100_000));
			}
			if (op < 65)
			{
				return "piece" + (rnd.nextBoolean() ? 2 : 3) + " " + (1 + rnd.nextInt(2)) + " " + (100_000 + rnd.nextInt(300_000)) + at;
			}
			if (op < 75 && !made.isEmpty())
			{
				return "undo#" + new ArrayList<>(made.keySet()).get(rnd.nextInt(made.size()));
			}
			if (op < 88)
			{
				return "sync";
			}
			if (op < 91)
			{
				return "network";
			}
			if (op < 94)
			{
				return "lost " + (rnd.nextBoolean() ? "any" : "result") + (rnd.nextInt(3) == 0 ? " restart" : "");
			}
			return op < 97 ? "away" : "switch";
		}

		private DecisionRecord choice(Pc q, String id)
		{
			DecisionRecord[] out = {null};
			q.rt.read(() ->
			{
				q.rt.ledgerStore().loadAll(hash, l ->
				{
					if (l.getRecord() instanceof DecisionRecord && id.equals(((DecisionRecord) l.getRecord()).getId()))
					{
						DecisionRecord d = (DecisionRecord) l.getRecord();
						out[0] = out[0] == null || edited(d) >= edited(out[0]) ? d : out[0];
					}
				});
				return null;
			}).join();
			return out[0];
		}

		private long edited(DecisionRecord d)
		{
			return d.getModifiedAt() == null ? 0 : d.getModifiedAt();
		}

		/** The last version of a trade this PC has, or null. */
		private TradeRecord trade(String id)
		{
			TradeRecord[] out = {null};
			p.rt.read(() ->
			{
				p.rt.ledgerStore().loadItem(hash, SET, l ->
				{
					if (l.getRecord() instanceof TradeRecord && id.equals(((TradeRecord) l.getRecord()).getId()))
					{
						TradeRecord t = (TradeRecord) l.getRecord();
						out[0] = out[0] == null || (t.getModifiedAt() != null && (out[0].getModifiedAt() == null || t.getModifiedAt() >= out[0].getModifiedAt())) ? t : out[0];
					}
				});
				return null;
			}).join();
			return out[0];
		}

		/** How many parts of an order this PC has. */
		private int partsHere(RunningSale x)
		{
			Set<Integer> out = new HashSet<>();
			p.rt.read(() ->
			{
				p.rt.ledgerStore().loadItem(hash, FOUR, l ->
				{
					if (l.getRecord() instanceof FillRecord && ((FillRecord) l.getRecord()).getTradeId().equals(x.id))
					{
						out.add(((FillRecord) l.getRecord()).getSeq());
					}
				});
				return null;
			}).join();
			return out.size();
		}

		/** Another part of an order, unless this PC lacks the ones before it: it would record the order as its own there. */
		private void sold(RunningSale x, long qty)
		{
			int seq = x.parts.size();
			if (partsHere(x) != seq)
			{
				return;
			}
			long at = site.now();
			x.parts.add(qty);
			long filled = x.parts.stream().mapToLong(Long::longValue).sum();
			p.rt.engine().append(hash, Arrays.asList(TradeRecord.builder().id(x.id).account(hash).itemId(FOUR).buy(false).slot(1).totalQty(9_999)
					.filledQty(filled).spent(filled * 9_000).state(TradeState.ACTIVE).createdAt(x.placed).updatedAt(at).source("plugin").build(),
				FillRecord.builder().tradeId(x.id).seq(seq).account(hash).itemId(FOUR).buy(false).qty(qty).spent(qty * 9_000).atMin(at).atMax(at)
					.quality(Quality.LIVE).build())).join();
			site.advanceQuietly(1_000);
		}

		/** "Made from 3-dose ones" for the parts so far that no answer in force covers, one choice for each as the item page does. */
		private void answer(RunningSale x)
		{
			List<DecisionRecord> ds = new ArrayList<>();
			long at = site.now();
			for (int i = 0; i < partsHere(x); i++)
			{
				boolean has = false;
				for (String id : x.answers.getOrDefault(i, Collections.emptyList()))
				{
					DecisionRecord d = choice(p, id);
					has |= d != null && d.isActive();
				}
				if (!has)
				{
					ds.add(com.flippingutilities.v2.ledger.RecipeCatalog.decision(UUID.randomUUID().toString(), hash, x.recipe, "f:" + x.id + ":" + i, 0,
						x.parts.get(i), at));
				}
			}
			if (apply(ds))
			{
				ds.forEach(d -> x.answers.computeIfAbsent(com.flippingutilities.v2.model.Refs.seq(d.getRef()), k -> new ArrayList<>()).add(d.getId()));
			}
		}

		/** Undoes the last answers of an order (or of one part), or makes them again. */
		private void unanswer(RunningSale x, String part)
		{
			List<DecisionRecord> ds = new ArrayList<>();
			long at = site.now();
			Boolean undo = null;
			for (Map.Entry<Integer, List<String>> e : x.answers.entrySet())
			{
				DecisionRecord d = choice(p, e.getValue().get(e.getValue().size() - 1));
				if (d != null && (part.equals("all") || part.equals(String.valueOf(e.getKey()))) && (undo == null || undo == d.isActive()))
				{
					undo = d.isActive();
					ds.add(d.toBuilder().revertedAt(undo ? at : null).modifiedAt(at).build());
				}
			}
			apply(ds);
		}

		/** False: refused, all of it (nothing to make it from). */
		private boolean apply(List<DecisionRecord> ds)
		{
			if (ds.isEmpty())
			{
				return false;
			}
			boolean done = true;
			try
			{
				p.rt.engine().applyAll(hash, ds, FOUR).join();
			}
			catch (java.util.concurrent.CompletionException e)
			{
				done = false;
			}
			site.advanceQuietly(1_000);
			return done;
		}

		void play(String step) throws Exception
		{
			steps.add(step);
			String[] s = step.split(" ");
			String what = s[0].replaceAll("#.*", "");
			int recipe = s[0].contains("#") ? Integer.parseInt(s[0].substring(s[0].indexOf('#') + 1)) : 0;
			String last = s[s.length - 1];
			long at = last.endsWith("%") ? start + (site.now() - start) * Integer.parseInt(last.substring(0, last.length() - 1)) / 100 : site.now();
			switch (what)
			{
				case "set":
					sets.add(trades(p, hash, SET, true, Long.parseLong(s[1]), Long.parseLong(s[2]), at));
					break;
				case "off":
				{
					DecisionRecord d = made.get(Integer.parseInt(s[1]));
					String id = UUID.randomUUID().toString();
					if (d != null && apply(Collections.singletonList(decision(hash, DecisionOp.WRITEOFF).id(id).ref("m:" + d.getId() + ".co" + s[2])
						.from(0L).to(1L).writeoffMode(com.flippingutilities.v2.model.WriteoffMode.LOSS).build())))
					{
						writtenOff.put(recipe, id);
					}
					break;
				}
				case "unoff":
				{
					DecisionRecord d = writtenOff.containsKey(recipe) ? choice(p, writtenOff.get(recipe)) : null;
					if (d != null)
					{
						apply(Collections.singletonList(d.toBuilder().revertedAt(d.isActive() ? (Long) site.now() : null).modifiedAt(site.now()).build()));
					}
					break;
				}
				case "delete": // (or brought back)
				{
					TradeRecord t = recipe < sets.size() ? trade(sets.get(recipe)) : null;
					if (t != null)
					{
						p.rt.engine().append(hash, Collections.singletonList(t.toBuilder().deleted(!t.isDeleted()).modifiedAt(site.now()).build())).join();
						site.advanceQuietly(1_000);
					}
					break;
				}
				case "rebuild":
					try
					{
						assertTrue(p.rt.rebuild(hash, MigrationMode.RECALC, null, null).join());
					}
					catch (java.util.concurrent.CompletionException e)
					{
						// (made again already, and no round since: madeAgainBeforeItIsBack)
						assertEquals(V2Runtime.STILL_COMING, e.getCause().getMessage());
					}
					break;
				case "piece2":
				case "piece3":
					trades(p, hash, what.endsWith("2") ? PIECE_2 : PIECE_3, false, Long.parseLong(s[1]), Long.parseLong(s[2]), at);
					break;
				case "apart":
				{
					long qty = Long.parseLong(s[1]);
					String sale = trades(p, hash, PIECE_1, false, qty, Long.parseLong(s[2]), site.now());
					try
					{
						made.put(recipe, takeApart(p, hash, sale, qty));
					}
					catch (java.util.concurrent.CompletionException e)
					{
						// nothing to take apart yet
					}
					break;
				}
				case "undo": // (or made again)
				{
					// as this PC has it: a choice made on the other one while that was away can't be undone here
					DecisionRecord d = made.containsKey(recipe) ? choice(p, made.get(recipe).getId()) : null;
					if (d == null)
					{
						break;
					}
					long now = site.now();
					d = d.isActive() ? d.toBuilder().revertedAt(now).modifiedAt(now).build() : d.toBuilder().revertedAt(null).modifiedAt(now).build();
					made.put(recipe, d);
					try
					{
						p.rt.engine().apply(hash, d).join();
					}
					catch (java.util.concurrent.CompletionException e)
					{
						made.remove(recipe); // it can't be made again
					}
					site.advanceQuietly(1_000);
					break;
				}
				case "threes":
				case "fours":
					trades(p, hash, what.equals("threes") ? THREE : FOUR, what.equals("threes"), Long.parseLong(s[1]), Long.parseLong(s[2]), at);
					break;
				case "sold":
					sold(running.computeIfAbsent(recipe, RunningSale::new), Long.parseLong(s[1]));
					break;
				case "answer":
				case "unanswer":
					if (running.containsKey(recipe) && what.equals("answer"))
					{
						answer(running.get(recipe));
					}
					else if (running.containsKey(recipe))
					{
						unanswer(running.get(recipe), last);
					}
					break;
				case "sync":
					p.tick();
					other(p).tick();
					break;
				case "network":
					p.net.offline = !p.net.offline;
					break;
				case "lost":
					p.net.loseNextPushAnswer |= s[1].equals("any");
					p.net.loseDerivedAnswer |= s[1].equals("result");
					p.tick();
					if (last.equals("restart"))
					{
						p.stop();
						p.restart();
						p.login(hash, player);
					}
					break;
				case "away":
				{
					// its lease runs out while it is away, with what it hasn't sent
					p.net.offline = true;
					p.logout(hash);
					site.advance(3_600_000);
					Pc away = p;
					p = other(p);
					p.net.offline = false;
					p.login(hash, player);
					settle(p);
					away.net.offline = false;
					break;
				}
				case "switch":
					p.net.offline = false;
					p.logout(hash);
					settle();
					site.advance(1_000);
					p = other(p);
					p.login(hash, player);
					settle();
					break;
				default:
					throw new IllegalArgumentException(step);
			}
		}

		/** Every PC, and the site, have what a calculation from the trades, fills and choices alone gives. */
		void end() throws Exception
		{
			for (Pc q : Arrays.asList(one, other))
			{
				q.net.offline = false;
				q.net.loseNextPushAnswer = false;
				q.net.loseDerivedAnswer = false;
			}
			settle();
			site.advance(3_700_000);
			settle();
			refusals.clear();
			countsMayDiffer = true;
			check("in the end");
			countsMayDiffer = false;
			// each PC writes the account in turn and calculates all of it again: they agree at once, and nobody undoes the other's results
			Map<String, String> settled = null;
			for (int i = 0; i < 4; i++)
			{
				p.logout(hash);
				settle();
				site.advance(1_000);
				p = other(p);
				p.login(hash, player);
				settle();
				assertTrue(p + " writes", p.engine.isWriter(hash));
				p.rt.engine().reloadLater(hash, Collections.emptySet(), true).join();
				p.rt.engine().settleRemote().join();
				p.engine.requestSync();
				settle();
				if (settled == null)
				{
					settled = siteState().liveJson;
				}
				assertEquals("calculated again on " + p + ", turn " + i, settled, siteState().liveJson);
			}
			check("calculated again in turn");
			Pc third = pc("C");
			third.start();
			settle();
			// it gets the last version of a choice only
			assertEquals("a new PC", calculated(one, hash), calculated(third, hash));
			assertEquals("a new PC's lots", lots(one, hash), lots(third, hash));
			assertEquals("a new PC has the site's results", siteState().liveJson, third.localState(Collections.singleton(hash)).liveJson);
			for (Pc q : pcs)
			{
				assertEquals(q + " as calculated fresh", calculatedFresh(q, hash), calculated(q, hash));
				assertNull(q + " needed no repair", q.rt.read(() -> q.rt.profile().account(hash).state().section("sync").get("repairs")).join());
			}
		}
	}

	/** Whatever the sync does, an offer is in the account's record at once: during the first sign-in, a long pull, a repair. */
	@Test
	public void anOfferIsRecordedWhileItSyncs() throws Exception
	{
		Pc a = knownFrom1x();
		int[] offers = {0};
		a.waitsForOthers = false; // (a login's own offers may wait for the site: not what this is about)
		for (String what : new String[]{"the first sign-in", "a repair", "a pull of everything"})
		{
			java.util.concurrent.atomic.AtomicBoolean over = new java.util.concurrent.atomic.AtomicBoolean();
			long[] slowest = {0, 0};
			Throwable[] failed = {null};
			Thread plays = new Thread(() ->
			{
				// (not without end: a round goes on while there is something new to send)
				while (!over.get() && slowest[1] < 60)
				{
					try
					{
						long now = site.now(), t = System.nanoTime();
						long price = 100 + offers[0]++; // (each its own order: of equal ones it looks up every earlier one, which isn't what this is about)
						Object as = a.rt.observe(h(KNOWN), TradeRecord.builder().id(UUID.randomUUID().toString()).account(h(KNOWN)).itemId(LOGS).buy(true)
							.slot(6).offerPrice(price).totalQty(1).filledQty(1).spent(price).state(TradeState.COMPLETE).createdAt(now).updatedAt(now)
							.source("plugin").build(), now, now, Quality.LIVE).get(60, java.util.concurrent.TimeUnit.SECONDS);
						slowest[0] = Math.max(slowest[0], (System.nanoTime() - t) / 1_000_000);
						slowest[1]++;
						assertTrue("recorded, not set aside", as != null);
						Thread.sleep(50);
					}
					catch (Exception | AssertionError e)
					{
						failed[0] = e;
						return;
					}
				}
			});
			if (what.equals("a repair"))
			{
				a.held.put(h(KNOWN), 0L);
				a.stop();
				a.restart();
				a.login(h(KNOWN), player);
			}
			else if (what.equals("a pull of everything"))
			{
				a.cursor = 0;
				a.stop();
				a.restart();
				a.login(h(KNOWN), player);
			}
			plays.start();
			a.net.pullDelayMs = 100;
			a.net.pageLimit = 200;
			a.signedIn = true;
			for (int i = 0; i < 6; i++)
			{
				a.tick();
				site.advance(150_000);
			}
			over.set(true);
			plays.join();
			a.net.pullDelayMs = 0;
			a.net.pageLimit = Integer.MAX_VALUE;
			System.out.println("[e2e " + kind + "] " + what + ": " + slowest[1] + " offers, recorded after " + slowest[0] + " ms at most");
			if (failed[0] != null)
			{
				throw new AssertionError(what, failed[0]);
			}
			// (what this guards against took 4 to 40 s; other work on the same computer can take a second)
			assertTrue(what + ": " + slowest[0] + " ms", slowest[0] < 3_000);
			assertTrue(slowest[1] > 3);
		}
		settle();
		if (schema() >= 2)
		{
			check("played while it synced");
		}
	}

	/** Rebuilt from its 1.x file with sync on, the other PC having traded: what the site has comes back. */
	@Test
	public void rebuiltWithSyncOn() throws Exception
	{
		onePlaysTwoHaveIt(68);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		settle();
		other.login(h(NEW_FOLDER), player);
		settle();
		other.offer(h(NEW_FOLDER), LOGS, false, 60, 170);
		other.logout(h(NEW_FOLDER));
		settle();
		check("before the rebuild");
		assertTrue(one.rt.rebuild(h(NEW_FOLDER), MigrationMode.RECALC, null, null).get(5, java.util.concurrent.TimeUnit.MINUTES));
		settle();
		check("rebuilt");
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 40, 171);
		settle();
		stays("rebuilt, then played");
	}

	/** Upgraded "As 1.x showed it", then calculated again, started again, played on: nothing of the past is there twice, or gone. */
	/** The account keeps 1.x's results. A trade in one of them is deleted in 1.x: the site voids that result, and so it counts on no PC. */
	@Test
	public void aTradeOfAKeptResultIsDeletedIn1x() throws Exception
	{
		for (boolean purchase : new boolean[]{false, true})
		{
			String msg = purchase ? "a purchase" : "a sale";
			Pc a = pc("A");
			String x = h("80" + (30 + folderRun++));
			String name = a.seedFuzz(71, 100, x);
			giveIds(a, name);
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			Pc b = pc("B");
			b.start();
			a.login(x, name);
			a.flip(x, 561, 100, 119, 127);
			a.logout(x);
			settle();
			check(msg);
			TransactionRecord of = siteState().live.values().stream().filter(t -> t.getMethod() == Method.LEGACY && t.getType() == TxKind.FLIP
				&& !t.getOutputs().isEmpty() && !t.getInputs().isEmpty()).min(java.util.Comparator.comparing(TransactionRecord::getId)).get();
			String trade = Refs.id((purchase ? of.getInputs() : of.getOutputs()).get(0).getRef());

			HeldDeletionsTest.removeFromV1(a.root.resolve(name + ".json"), Collections.singleton(trade));
			a.rt.checkV1Soon();
			a.rt.syncNow().join();
			settle();
			assertEquals(msg, 1, a.rt.pendingDeletions(x).join().getTrades().size());
			assertArrayEquals(msg, new int[]{1, 0}, a.rt.resolvePendingDeletions(x, Collections.singleton(trade)).join());
			settle();
			countsLikeTheSite(msg + ", deleted", x);
			assertFalse(msg, siteState().live.containsKey(of.getId()));
			pc("new").start();
			settle();
			countsLikeTheSite(msg + ", a new PC", x);
			a.stop();
			a.restart();
			settle();
			countsLikeTheSite(msg + ", a start", x);
			assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
			settle();
			countsLikeTheSite(msg + ", rebuilt", x);
			anotherUser();
		}
	}

	private void countsLikeTheSite(String when, String x) throws Exception
	{
		check(when);
		long profit = siteState().profit;
		for (Pc p : pcs)
		{
			assertEquals(when + ": " + p, profit, p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit());
		}
	}

	@Test
	public void keptResultsStayAfterARebuild() throws Exception
	{
		for (int n = 0; n < 2; n++)
		{
			String msg = "history " + n + ": ";
			Pc a = pc("A");
			String x = h(String.valueOf(8010 + n));
			String name = a.seedFuzz(71 + n, 100, x);
			if (n % 2 == 0)
			{
				giveIds(a, name);
			}
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			a.login(x, name);
			a.flip(x, 561, 100, 119, 127);
			a.logout(x);
			settle();
			check(msg + "synced");
			Map<String, String> was = siteState().liveJson;
			long held = held(a, x);
			assertTrue(msg + "it has closed old stock", was.keySet().stream().anyMatch(id -> id.startsWith("lc-")));
			for (String how : new String[]{"HYBRID", "HYBRID", "a start", "RECALC", "HYBRID"})
			{
				site.advance(24L * 3_600_000L);
				if (how.equals("a start"))
				{
					a.stop();
					a.restart();
				}
				else
				{
					assertTrue(a.rt.rebuild(x, MigrationMode.valueOf(how), null, null).join());
				}
				settle();
				check(msg + how);
				assertEquals(msg + how, "", mapDiff(was, siteState().liveJson));
				assertEquals(msg + how + ", units held", held, held(a, x));
				assertEquals(msg + how, MigrationMode.HYBRID, a.rt.statusOf(x).getMode());
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				settle();
				check(msg + how + ", played");
				was = siteState().liveJson;
				held = held(a, x);
			}
			sameOnANewPc(msg + "a new PC", a, x);
			startOver();
		}
	}

	/** The one answer the window still takes for a synced account: it is the same after the next pull, and on another PC. */
	@Test
	public void oldStockAnsweredWithSyncOn() throws Exception
	{
		Pc a = pc("A");
		String x = h("8040");
		String name = a.seedFuzz(84, 150, x);
		neverSold(a, name, 12);
		upgradedAs(a, x, name, MigrationMode.RECALC);
		a.login(x, name);
		a.flip(x, 561, 10, 119, 127);
		a.logout(x);
		rounds();
		check("synced");
		long held = held(a, x);
		a.rt.review(x).join();
		a.await(name + ".json", s -> s.getPreview() != null);
		assertTrue("it has old stock", a.rt.statusOf(x).getPreview().getOldStock() != null);
		a.rt.apply(name + ".json", MigrationMode.HYBRID, null, com.flippingutilities.v2.migration.OldStock.Answer.CLOSE);
		a.await(name + ".json", s -> s.getState() == MigrationStatus.State.CONFIRMED);
		assertEquals("the way it counts stays", MigrationMode.RECALC, a.rt.statusOf(x).getMode());
		long left = held(a, x);
		assertTrue(held + " > " + left, left < held);
		rounds();
		check("answered");
		assertEquals("after the pull", left, held(a, x));
		sameOnANewPc("a new PC", a, x);
	}

	/** The window is open while the account goes up by itself: it can't be counted another way from then on, also by a press on the old window. */
	@Test
	public void theWindowIsOpenWhileTheAccountGoesUp() throws Exception
	{
		Pc a = pc("A");
		String x = h("8045");
		String name = a.seedFuzz(85, 150, x);
		a.net.offline = true;
		a.start();
		a.awaitUpgraded(name);
		a.rt.review(x).join();
		MigrationStatus open = a.await(name + ".json", s -> s.getPreview() != null);
		MigrationMode was = open.getMode();
		assertTrue(open.isGoesUp());
		assertFalse(open.isOnSite());
		a.rt.keepHere(x, true).join();
		assertFalse("kept here", a.rt.statusOf(x).isGoesUp());
		a.rt.keepHere(x, false).join();
		assertTrue(a.rt.statusOf(x).isGoesUp());
		a.net.offline = false;
		settle();
		assertTrue("it says so by itself", a.rt.statusOf(x).isOnSite() && a.rt.statusOf(x).getPreview() != null);
		assertFalse(a.rt.statusOf(x).isGoesUp());
		a.rt.apply(name + ".json", was == MigrationMode.RECALC ? MigrationMode.HYBRID : MigrationMode.RECALC, null,
			com.flippingutilities.v2.migration.OldStock.Answer.LATER);
		a.await(name + ".json", s -> s.isUpgraded() && s.getPreview() == null);
		rounds();
		assertEquals(was, a.rt.statusOf(x).getMode());
		check("the way it counts stays");
	}

	/** Items bought once, years ago, in the 1.x file. */
	private static void neverSold(Pc p, String name, int items) throws Exception
	{
		Path f = p.root.resolve(name + ".json");
		JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		for (int i = 0; i < items; i++)
		{
			String offer = "{\"uuid\":\"" + UUID.randomUUID() + "\",\"b\":true,\"id\":" + (20_000 + i) + ",\"cQIT\":3,\"tQIT\":3,\"p\":500,\"t\":"
				+ (1_600_000_000_000L + i) + ",\"s\":1,\"st\":\"BOUGHT\",\"tAA\":9,\"tSFO\":9}";
			file.getAsJsonArray("trades").add(new JsonParser().parse("{\"id\":" + (20_000 + i) + ",\"name\":\"Old " + i + "\",\"tGL\":100,\"h\":{\"sO\":[" + offer + "]}}"));
		}
		Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
	}

	private static long held(Pc p, String x)
	{
		return p.rt.snapshot().getPositions().getOrDefault(x, Collections.emptyMap()).values().stream().mapToLong(LedgerPosition::getHeldQty).sum();
	}

	/** Two PCs upgrade the same file, each in its own way: the first one's figures count on both, and both say so. */
	@Test
	public void twoPcsCountOnePastInTwoWays() throws Exception
	{
		int n = 0;
		for (MigrationMode first : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.FRESH})
		{
			for (MigrationMode second : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				String msg = first + ", then " + second + ": ";
				Pc a = pc("A"), b = pc("B");
				String x = h(String.valueOf(8020 + n));
				String name = a.seedFuzz(80 + n++, 60, x);
				Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
				upgradedAs(a, x, name, first);
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				rounds();
				Map<String, String> was = siteState().liveJson;
				long profit = siteState().profit;
				site.advance(3L * 24 * 3_600_000L);
				upgradedAs(b, x, name, second);
				inTheSitesWay(b, x);
				check(msg + "synced");
				assertEquals(msg + "results on the site", was.size(), siteState().liveJson.size());
				assertEquals(msg + "profit on the site", profit, siteState().profit);
				for (Pc p : Arrays.asList(a, b))
				{
					assertEquals(msg + p, first, p.rt.statusOf(x).getMode());
					// (else "To review" has the sales 1.x counted)
					assertEquals(msg + p, a.rt.engine().frozenBefore(x).join(), p.rt.engine().frozenBefore(x).join());
					p.rt.review(x).join();
					p.await(name + ".json", s -> s.getPreview() != null);
					assertTrue(msg + p + " can't count it another way", p.rt.statusOf(x).isOnSite());
				}
				b.login(x, name);
				b.flip(x, 561, 10, 119, 127);
				settle();
				check(msg + "played");
				startOver();
			}
		}
	}

	private static long totalOf(Pc p, String x)
	{
		return p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit();
	}

	/**
	 * 1.x saved a purchase into the file days after it was made, and 2.0 has a later sale since. It came too late to fund that, on every PC. A
	 * rebuild reads it from the file again, where it has its own time: this PC gave it to the sale then, the other one didn't, and the site had
	 * the results of whichever played last.
	 */
	@Test
	public void aLatePurchaseStaysLateAfterARebuild() throws Exception
	{
		for (boolean onSite : new boolean[]{true, false})
		{
			String when = onSite ? "the site has it: " : "never synced: ", x = h(onSite ? "8011" : "8012");
			Pc a = pc("A" + onSite), b = pc("B" + onSite);
			a.net.offline = !onSite;
			String name = withALatePurchase(a, onSite ? b : null, x, onSite ? 83 : 84);
			long before = allTime(a, x);
			MigrationPreview shown = reviewed(a, x, name);
			assertEquals(when + "the window says it stays late", onSite ? 1 : 0, shown.getLateTrades());
			assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			assertEquals(when + "the window showed what Apply gives", allTime(a, x), shown.getV2AllTime());
			// what no other PC has yet can go where it belongs
			assertEquals(when + "calculated again", before + (onSite ? 0 : LATE_GAINS), allTime(a, x));
			if (!onSite)
			{
				a.net.offline = false;
				b.seedEmpty(name, x);
				b.start();
				b.awaitUpgraded(name);
			}
			settle();
			check(when + "calculated again");
			for (Pc p : new Pc[]{b, a, b})
			{
				p.login(x, name);
				p.flip(x, PROBE_ITEM, 1, 1_000_000, 1_100_000);
				p.logout(x);
				settle();
				check(when + p + " played it");
			}
			assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			settle();
			check(when + "and once more");
			sameOnANewPc(when + "a new PC", a, x);
			a.stop();
			b.stop();
		}
	}

	/** "Late trades: recalculate?" is how such a purchase gets to its sale once the site has the account: pressed on one PC, it counts on all. */
	@Test
	public void lateTradesAreRecalculatedOnEveryPc() throws Exception
	{
		int n = 0;
		for (String how : new String[]{"both online, A calculated again before", "B offline", "B offline, and plays the item", "pressed on B",
			"pressed on B, which never played it"})
		{
			String x = h("803" + n);
			Pc a = pc("A" + n), b = pc("B" + n);
			String name = withALatePurchase(a, b, x, 85 + n++);
			if (how.contains("before"))
			{
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				settle();
			}
			if (how.equals("pressed on B"))
			{
				b.login(x, name);
				b.flip(x, 561, 10, 118, 125);
				b.logout(x);
				settle();
			}
			check(how + ": before");
			long before = allTime(a, x);
			assertFalse(how + ": before", oldSaleUsesTheLatePurchase());
			b.net.offline = how.contains("offline");
			if (how.contains("plays"))
			{
				b.login(x, name);
				b.flip(x, PROBE_ITEM, 1, 1_000_000, 1_100_000);
				b.logout(x);
				b.tick();
			}
			Pc on = how.contains("on B") ? b : a;
			recalculateLateTrades(how, on, x);
			assertEquals(how + ": here", before + LATE_GAINS, allTime(on, x));
			settle();
			b.net.offline = false;
			site.advance(FakeSyncServer.TTL_MS + 60_000);
			settle();
			if (how.contains("never played"))
			{
				// a PC writes no results of an account it never played: the one that plays it does, at its next login
				assertEquals(how + ": A counts it", before + LATE_GAINS, allTime(a, x));
				a.login(x, name);
				settle();
				a.logout(x);
				settle();
			}
			check(how);
			assertTrue(how, oldSaleUsesTheLatePurchase());
			if (how.contains("before"))
			{
				MigrationPreview shown = reviewed(a, x, name);
				assertEquals(how + ": the window has none waiting", 0, shown.getLateTrades());
				assertEquals(how + ": the window", allTime(a, x), shown.getV2AllTime());
			}
			long after = siteState().profit;
			for (Pc p : new Pc[]{a, b})
			{
				assertTrue(p.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				settle();
				check(how + ": calculated again on " + p);
				assertEquals(how + ": calculated again on " + p, after, siteState().profit);
			}
			for (Pc p : new Pc[]{b, a})
			{
				p.login(x, name);
				p.flip(x, PROBE_ITEM, 1, 1_000_000, 1_100_000);
				p.logout(x);
				settle();
				check(how + ": " + p + " played it");
			}
			assertTrue(how, oldSaleUsesTheLatePurchase());
			sameOnANewPc(how + ": a new PC", a, x);
			a.stop();
			b.stop();
		}
	}

	/**
	 * The account of {@link #withALatePurchase} takes over an old 1.x file. Its own late purchase stays as late as it was, on every PC, also
	 * when that file has it too. What only the file has wasn't known before, so it counts from its own time.
	 */
	@Test
	public void aLatePurchaseStaysLateInAClaim() throws Exception
	{
		int n = 0;
		for (boolean inBoth : new boolean[]{false, true})
		{
			String when = inBoth ? "the old file has it too: " : "", x = h("804" + n);
			Pc a = pc("A" + n), b = pc("B" + n);
			String old = a.seedFuzz(95 + n, 25, h("805" + n)) + ".json";
			Path f = a.root.resolve(old);
			JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
			o.remove("accountId");
			Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
			String cheaper = java.util.UUID.randomUUID().toString();
			long now = site.now(), day = 86_400_000L;
			addItemOffer(f, cheaper, true, 5, 1_200_000, now - 9 * day - day / 2);
			String name = withALatePurchase(a, b, x, 88 + n++);
			if (inBoth)
			{
				addItemOffer(f, latePurchase, true, 10, 1_500_000, latePurchaseAt);
			}
			assertFalse(when + "before", oldSaleUses(latePurchase));
			a.rt.claim(old, x, name).join();
			settle();
			for (String then : new String[]{"claimed", "calculated again", "calculated again on B"})
			{
				if (!then.equals("claimed"))
				{
					assertTrue((then.endsWith("B") ? b : a).rt.rebuild(x, MigrationMode.RECALC, null, null).join());
					settle();
				}
				check(when + then);
				assertTrue(when + then + ": what the file had counts from its own time", oldSaleUses(cheaper));
				assertFalse(when + then + ": its own purchase is as late as before", oldSaleUses(latePurchase));
			}
			sameOnANewPc(when + "a new PC", a, x);
			for (Pc p : new Pc[]{b, a})
			{
				p.login(x, name);
				p.flip(x, PROBE_ITEM, 1, 1_000_000, 1_000_000);
				p.logout(x);
				settle();
				check(when + p + " played it");
				assertFalse(when + p + " played it", oldSaleUses(latePurchase));
			}
			a.stop();
			b.stop();
		}
	}

	/** What the sale of {@link #withALatePurchase} makes more with the late purchase than with the dearer one after it. */
	private static final long LATE_GAINS = 5_000_000;

	private String latePurchase;
	private long latePurchaseAt;
	private String oldSale;

	private boolean oldSaleUsesTheLatePurchase() throws Exception
	{
		return oldSaleUses(latePurchase);
	}

	private boolean oldSaleUses(String purchase) throws Exception
	{
		return siteState().live.values().stream().anyMatch(t -> t.getOutputs().stream().anyMatch(l -> l.getRef().contains(oldSale))
			&& t.getInputs().stream().anyMatch(l -> l.getRef().contains(purchase)));
	}

	/** Ten bought at 1M, ten at 2M, twenty sold; then 1.x saves that ten were bought at 1.5M between those two. */
	private String withALatePurchase(Pc a, Pc b, String x, long seed) throws Exception
	{
		long day = 86_400_000L, now = site.now();
		String name = a.seedFuzz(seed, 20, x), late = java.util.UUID.randomUUID().toString();
		latePurchase = late;
		oldSale = java.util.UUID.randomUUID().toString();
		Path file = a.root.resolve(name + ".json");
		addItemOffer(file, java.util.UUID.randomUUID().toString(), true, 10, 1_000_000, now - 10 * day);
		addItemOffer(file, java.util.UUID.randomUUID().toString(), true, 10, 2_000_000, now - 8 * day);
		addItemOffer(file, oldSale, false, 20, 3_000_000, now - 7 * day);
		a.start();
		a.awaitUpgraded(name);
		assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		settle();
		latePurchaseAt = now - 9 * day;
		addItemOffer(file, late, true, 10, 1_500_000, latePurchaseAt);
		a.rt.checkV1Soon();
		for (int i = 0; i < 100 && a.trades(x).stream().noneMatch(t -> t.getId().equals(late)); i++)
		{
			Thread.sleep(50);
		}
		assertTrue("2.0 has the purchase", a.trades(x).stream().anyMatch(t -> t.getId().equals(late)));
		if (b != null)
		{
			b.seedEmpty(name, x);
			b.start();
			b.awaitUpgraded(name);
			settle();
			check("the purchase came");
		}
		return name;
	}

	/** What the window that calculates the past again shows before Apply. */
	private static MigrationPreview reviewed(Pc p, String x, String name) throws Exception
	{
		assertTrue(p.rt.review(x).join());
		for (int i = 0; i < 600; i++)
		{
			MigrationStatus s = p.rt.statuses().get(name + ".json");
			if (s != null && s.getState() == MigrationStatus.State.REVIEW)
			{
				return s.getPreview();
			}
			Thread.sleep(50);
		}
		throw new AssertionError("no review of " + name);
	}

	/** Answers the suggestion as the player does. */
	private void recalculateLateTrades(String how, Pc p, String x)
	{
		try (UnresolvedService review = new UnresolvedService(p.rt.engine(), UnresolvedService.Options.builder().clock(site::now).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			List<com.flippingutilities.v2.unresolved.Suggestion> late = new ArrayList<>();
			review.view().getSuggestions().stream().filter(s -> s.getKey().startsWith("rematch:" + PROBE_ITEM)).forEach(late::add);
			assertEquals(how + ": " + p + " asks about the late trades", 1, late.size());
			review.accept(late.get(0).getKey(), late.get(0).getGuessChoice(), null, false, false);
			review.fullPass();
			assertTrue(how + ": answered", review.view().getSuggestions().stream().noneMatch(s -> s.getKey().startsWith("rematch:" + PROBE_ITEM)));
		}
	}

	private static long allTime(Pc p, String x)
	{
		return p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit();
	}

	private static String offerOf(String id, int item, boolean buy, int filled, int total, long price, long at, int slot)
	{
		return "{'uuid':'" + id + "','b':" + buy + ",'id':" + item + ",'cQIT':" + filled + ",'tQIT':" + total + ",'p':" + price + ",'t':" + at + ",'s':" + slot
			+ ",'st':'" + (filled < total ? buy ? "BUYING" : "SELLING" : buy ? "BOUGHT" : "SOLD") + "','tAA':9,'tSFO':9}";
	}

	private static String recipeOf(long at, String bought, int item, String sold, int made)
	{
		return "{'timeOfCreation':" + at + ",'coinCost':0,'inputs':{'" + item + "':{'" + bought + "':{'offerUuid':'" + bought + "','amountConsumed':2}}},'outputs':{'"
			+ made + "':{'" + sold + "':{'offerUuid':'" + sold + "','amountConsumed':2}}}}";
	}

	/** @param offers each item's, in turn: its id, then its offers as one text */
	private static void file(Pc p, String name, String hash, String recipes, Object... offers) throws Exception
	{
		List<String> items = new ArrayList<>();
		for (int i = 0; i < offers.length; i += 2)
		{
			items.add("{'id':" + offers[i] + ",'name':'Item " + offers[i] + "','tGL':100,'h':{'sO':[" + offers[i + 1] + "]}}");
		}
		Files.write(p.root.resolve(name + ".json"), ("{'trades':[" + String.join(",", items) + "],'lastOffers':{},'recipeFlipGroups':["
			+ (recipes.isEmpty() ? "" : "{'recipeKey':'r','recipeFlips':[" + recipes + "]}") + "],'accountId':'" + hash + "','lastModifiedAt':1700000000000}")
			.replace('\'', '"').getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * An account that keeps 1.x's figures, and what a 1.x client did after the upgrade: 2.0 counts that itself, also when the account is
	 * calculated another way and back while sync is off. An order that was running at the upgrade keeps what 1.x showed of it then.
	 */
	@Test
	public void tradesOf1xAfterTheUpgradeCountOnce() throws Exception
	{
		String suffix = folderSuffix;
		long t = 1_690_000_000_000L;
		long day = 86_400_000L;
		String before = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + ",";
		for (boolean synced : new boolean[]{false, true})
		{
			for (String what : new String[]{"nothing", "a sale", "a purchase and its sale", "orders that were running", "a recipe"})
			{
				String msg = (synced ? "synced" : "never synced") + ", " + what;
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String name = "After" + folderSuffix;
				Pc a = pc("A");
				String recipe = recipeOf(t + 3 * day, "p1", 4161, "m1", 4163);
				String part = offerOf("p1", 4161, true, 2, 2, 1_000, t, 3);
				String made = offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4);
				file(a, name, x, recipe, 4151, before + offerOf("s1", 4151, false, 4, 6, 2_000, t + day, 1), 561, offerOf("b2", 561, true, 40, 100, 10, t, 2),
					4161, part, 4163, made);
				a.signedIn = synced;
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				long upgraded = totalOf(a, x);
				site.advance(3_600_000L);
				long now = site.now();
				boolean ran = what.startsWith("orders");
				boolean cooked = what.equals("a recipe");
				String more = what.startsWith("a purchase") ? "," + offerOf("b3", 4151, true, 3, 3, 1_500, now, 3) : "";
				more += ran ? "," + offerOf("b4", 4151, true, 3, 3, 1_500, now - 60_000, 5) : "";
				more += what.contains("sale") ? "," + offerOf("s3", 4151, false, 3, 3, 1_600, now + 60_000, 4) : "";
				file(a, name, x, cooked ? recipe + "," + recipeOf(now + 120_000, "p2", 4161, "m2", 4163) : recipe,
					4151, before + offerOf("s1", 4151, false, ran ? 6 : 4, 6, 2_000, ran ? now : t + day, 1) + more,
					561, offerOf("b2", 561, true, ran ? 100 : 40, 100, 10, ran ? now : t, 2) + (ran ? "," + offerOf("s2", 561, false, 50, 50, 20, now + 60_000, 3) : ""),
					4161, cooked ? part + "," + offerOf("p2", 4161, true, 2, 2, 1_100, now, 3) : part,
					4163, cooked ? made + "," + offerOf("m2", 4163, false, 2, 2, 9_500, now + 60_000, 4) : made);
				site.advance(180_000);
				a.rt.checkV1Soon();
				a.rt.syncNow().join();
				rounds();
				long was = totalOf(a, x);
				assertEquals(msg, upgraded + (what.startsWith("a purchase") ? 3 * (1_600 - 32 - 1_500) : ran ? 50 * 10 + 2 * (2_000 - 40 - 1_500)
					: cooked ? 2 * (9_500 - 190 - 1_100) : 0), was);
				long held = held(a, x);
				if (synced)
				{
					check(msg);
					a.stop();
					a.signedIn = false;
					a.restart();
				}
				int there = siteState().liveJson.size();
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					if (mode == MigrationMode.HYBRID)
					{
						assertEquals(msg, was, totalOf(a, x));
						assertEquals(msg, held, held(a, x));
					}
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + ", synced");
				assertEquals(msg, was, siteState().profit);
				assertTrue(msg, !synced || there == siteState().liveJson.size());
				sameOnANewPc(msg + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * A recipe flip the player makes in 1.x after the upgrade is one here too, whatever way the account counts, once 2.0 has read the file. It
	 * was a purchase and a sale without one, until the account was calculated again "The 2.0 way".
	 */
	@Test
	public void aRecipeMadeIn1xIsOneHere() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (boolean synced : new boolean[]{true, false})
		{
			for (MigrationMode mode : MigrationMode.values())
			{
				for (boolean ran : new boolean[]{false, true})
				{
					String msg = (synced ? "synced, " : "never synced, ") + mode + (ran ? ", one of its two units sold before the upgrade" : "");
					folderSuffix = String.valueOf(folderRun++);
					String x = h(NEW_FOLDER);
					String name = "Made" + folderSuffix;
					Pc a = pc("A");
					a.signedIn = synced;
					long t = site.now() - 3 * day;
					String others = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
					file(a, name, x, "", 4151, others, 4163, ran ? offerOf("m1", 4163, false, 1, 2, 9_000, t + day, 4) : "");
					upgradedAs(a, x, name, mode);
					rounds();
					long before = totalOf(a, x), stock = held(a, x);
					site.advance(day);
					long now = site.now();
					file(a, name, x, recipeOf(now + 120_000, "p1", 4161, "m1", 4163), 4151, others, 4161, offerOf("p1", 4161, true, 3, 3, 1_000, now, 3),
						4163, offerOf("m1", 4163, false, 2, 2, 9_000, now + 60_000, 4));
					site.advance(180_000);
					a.rt.checkV1Soon();
					// (what sold before the upgrade is 1.x's, which had no purchase for it)
					int made = ran && mode != MigrationMode.RECALC ? 1 : 2;
					long all = before + made * (9_000 - 180 - 1_000), held = stock + 3 - made;
					awaitTrue(msg, () -> totalOf(a, x) == all);
					a.rt.syncNow().join();
					rounds();
					assertEquals(msg, held, held(a, x));
					if (synced)
					{
						check(msg);
						assertEquals(msg, all, siteState().profit);
						a.stop();
						a.signedIn = false;
						a.restart();
					}
					for (MigrationMode other : new MigrationMode[]{mode, MigrationMode.HYBRID, MigrationMode.RECALC, mode})
					{
						assertTrue(a.rt.rebuild(x, other, null, null).join());
						if (other == mode)
						{
							assertEquals(msg + ", rebuilt", all, totalOf(a, x));
							assertEquals(msg + ", rebuilt", held, held(a, x));
						}
					}
					a.stop();
					a.signedIn = true;
					a.restart();
					rounds();
					rounds();
					check(msg + ", rebuilt");
					assertEquals(msg, all, siteState().profit);
					sameOnANewPc(msg + ", a new PC", a, x);
					Map<String, DecisionRecord> recipes = new TreeMap<>(); // (one for each part of the sale)
					a.rt.accountRuntime(x).store.loadAll(e ->
					{
						if (e.getRecord() instanceof DecisionRecord)
						{
							recipes.put(((DecisionRecord) e.getRecord()).getId(), (DecisionRecord) e.getRecord());
						}
					});
					site.advance(60_000);
					recipes.values().forEach(d -> a.rt.engine().apply(x, d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), 4163).join());
					assertEquals(msg + ", undone", before, totalOf(a, x));
					Path file = a.root.resolve(name + ".json");
					Files.write(file, new String(Files.readAllBytes(file), StandardCharsets.UTF_8).replace("\"r\"", "\"r2\"").getBytes(StandardCharsets.UTF_8));
					a.rt.checkV1Soon();
					rounds();
					assertEquals(msg + ", undone, and 1.x saved again", before, totalOf(a, x));
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					rounds();
					check(msg + ", undone and rebuilt");
					assertEquals(msg + ", undone and rebuilt", before, totalOf(a, x));
					startOver();
				}
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * A recipe flip made in 1.x after the upgrade, of items that aren't in stock here: the upgrade closed them, or the player deleted their purchase.
	 * The trades count as without it, nothing fails, and it counts once the items are there.
	 */
	@Test
	public void aRecipeOf1xWithoutItsItems() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (boolean synced : new boolean[]{true, false})
		{
			for (String how : new String[]{"closed by the upgrade", "their purchase deleted", "their purchase, saved by 1.x after the upgrade, deleted"})
			{
				boolean closed = how.startsWith("closed");
				String msg = (synced ? "synced, " : "never synced, ") + how;
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String name = "Without" + folderSuffix;
				Pc a = pc("A");
				a.signedIn = synced;
				long t = site.now() - 3 * day;
				String others = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
				String p1 = offerOf("p1", 4161, true, 2, 2, 1_000, closed ? t : t + 3 * day + (how.contains("saved") ? -60_000 : 3_600_000), 3);
				file(a, name, x, "", 4151, others, 4161, closed ? p1 : "");
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				long before = totalOf(a, x), stock = held(a, x);
				site.advance(day);
				if (!closed)
				{
					file(a, name, x, "", 4151, others, 4161, p1);
					a.rt.checkV1Soon();
					awaitTrue(msg, () -> held(a, x) == stock + 2);
					marked(a, x, "p1", true);
					rounds();
				}
				long now = site.now();
				String recipe = recipeOf(now + 120_000, "p1", 4161, "m1", 4163), m1 = offerOf("m1", 4163, false, 2, 2, 9_000, now + 60_000, 4);
				file(a, name, x, recipe, 4151, others, 4161, p1, 4163, m1);
				site.advance(180_000);
				a.rt.checkV1Soon();
				awaitTrue(msg, () -> a.trades(x).stream().anyMatch(o -> o.getItemId() == 4163));
				a.rt.syncNow().join();
				rounds();
				assertEquals(msg, before, totalOf(a, x));
				assertEquals(msg, stock, held(a, x));
				long all = before;
				if (!closed)
				{
					all += 2 * (9_000 - 180 - 1_000);
					marked(a, x, "p1", false);
					rounds();
					assertEquals(msg + ", there again", all, totalOf(a, x));
					assertEquals(msg + ", there again", stock, held(a, x));
				}
				a.stop();
				a.restart();
				rounds();
				assertEquals(msg + ", after a start", all, totalOf(a, x));
				for (int i = 0; i < 2; i++)
				{
					assertTrue(msg, a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
					rounds();
					assertEquals(msg + ", rebuilt", all, totalOf(a, x));
					assertEquals(msg + ", rebuilt", stock, held(a, x));
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg);
				assertEquals(msg, all, siteState().profit);
				sameOnANewPc(msg + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * The site counts an account as 1.x did, and a second PC upgraded "The 2.0 way" from a file that has a sale of its own. That sale was
	 * frozen on the site, and nobody had a result of it: this PC's upgrade makes none. It counts the same whatever way that PC picked, and
	 * what the player did there stays.
	 */
	@Test
	public void aSecondPcBringsItsOwnSales() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (MigrationMode second : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			for (String when : new String[]{"at once", "after a failure and a start", "logged in", "only what the site has"})
			{
				String msg = second + ", " + when;
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String name = "Second" + folderSuffix;
				boolean more = !when.startsWith("only");
				Pc a = pc("A"), b = pc("B");
				long t = site.now() - 5 * day;
				String both = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
				file(a, name, x, "", 4151, both);
				file(b, name, x, "", 4151, both + (more ? "," + offerOf("s2", 4151, false, 3, 3, 2_500, t + 2 * day, 2) : ""));
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				site.advance(day);
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
				if (b.rt.statusOf(x).getMode() != second)
				{
					assertTrue(b.rt.rebuild(x, second, null, null).join());
				}
				// what the player does there before it syncs: a flip, and a purchase that isn't counted
				b.login(x, name);
				b.flip(x, 561, 10, 119, 127);
				b.flip(x, 562, 10, 100, 100);
				if (!when.equals("logged in"))
				{
					b.logout(x);
				}
				TradeRecord hidden = b.trades(x).stream().filter(o -> o.getItemId() == 562 && !o.isBuy()).findFirst().get();
				b.rt.engine().append(x, Collections.singletonList(hidden.toBuilder().excluded(true).modifiedAt(site.now()).build())).join();
				boolean again = second == MigrationMode.RECALC && more;
				boolean fails = when.startsWith("after") && again;
				java.util.concurrent.atomic.AtomicInteger rebuilds = new java.util.concurrent.atomic.AtomicInteger();
				b.rt.beforeRebuildDoneForTest = hash ->
				{
					rebuilds.incrementAndGet();
					if (fails)
					{
						throw new IllegalStateException("for the test");
					}
				};
				b.net.offline = false;
				settle();
				if (again)
				{
					awaitTrue(msg, () -> rebuilds.get() == 1);
				}
				if (fails)
				{
					rounds();
					b.stop();
					b.restart();
				}
				rounds();
				inTheSitesWay(b, x);
				rounds();
				rounds();
				long all = 4 * (2_000 - 40 - 1_000) + (more ? 3 * (2_500 - 50 - 1_000) : 0) + 10 * (127 - 2 - 119);
				for (Pc p : Arrays.asList(a, b))
				{
					assertEquals(msg + p, all, totalOf(p, x));
					assertEquals(msg + p, 10, held(p, x)); // (what 1.x had left is asked for in "Old stock")
					assertEquals(msg + p, MigrationMode.HYBRID, p.rt.statusOf(x).getMode());
					assertTrue(msg + p, p.trade(x, hidden.getId()).isExcluded());
				}
				check(msg);
				assertEquals(msg, all, siteState().profit);
				assertTrue(msg + ", once: " + rebuilds, rebuilds.get() <= (again ? 1 : 0));
				sameOnANewPc(msg + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * The other way round: the first PC has a small 1.x file, an empty one or none, so the site has no figures of 1.x. The second one has the
	 * large history and kept 1.x's. They can't stay, and 1.x's recipe flips went with them: what was made of what counted nowhere.
	 */
	@Test
	public void theLargeHistoryComesToARecalculatedSite() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (String[] how : new String[][]{{"HYBRID", "a small file", "at once"}, {"HYBRID", "a small file with the recipe", "logged in"},
			{"HYBRID", "an empty file", "after a failure and a start"}, {"HYBRID", "no file", "at once"}, {"FRESH", "no file", "after a failure and a start"},
			{"FRESH", "a small file", "logged in"}, {"HYBRID", "the same sales without the recipe", "at once"}})
		{
			String msg = String.join(", ", how);
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Large" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			long t = site.now() - 9 * day;
			String shared = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1), recipe = recipeOf(t + 3 * day, "p1", 4161, "m1", 4163);
			String parts = offerOf("p1", 4161, true, 5, 5, 1_000, t, 3), made = offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4);
			boolean both = how[1].endsWith("recipe");
			if (both)
			{
				file(a, name, x, recipe, 4151, shared, 4161, parts, 4163, made);
			}
			else if (how[1].equals("a small file"))
			{
				file(a, name, x, "", 4151, shared);
			}
			else if (how[1].startsWith("the same sales"))
			{
				file(a, name, x, "", 4151, shared + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1), 4161, parts, 4163, made);
			}
			else if (how[1].equals("an empty file"))
			{
				a.seedEmpty(name, x);
			}
			a.start();
			if (!how[1].equals("no file"))
			{
				a.awaitUpgraded(name);
			}
			a.login(x, name);
			a.flip(x, 563, 10, 200, 210); // (recorded by 2.0, and older than the other PC's upgrade)
			a.logout(x);
			rounds();
			site.advance(day);
			file(b, name, x, recipe, 4151, shared + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1), 4161, parts, 4163, made);
			b.net.offline = true;
			b.start();
			b.awaitUpgraded(name);
			assertTrue(b.rt.rebuild(x, MigrationMode.valueOf(how[0]), null, null).join());
			// what the player does there before it syncs: a flip, and a sale that isn't counted
			b.login(x, name);
			b.flip(x, 561, 10, 119, 127);
			b.flip(x, 562, 10, 100, 100);
			if (!how[2].equals("logged in"))
			{
				b.logout(x);
			}
			TradeRecord hidden = b.trades(x).stream().filter(o -> o.getItemId() == 562 && !o.isBuy()).findFirst().get();
			b.rt.engine().append(x, Collections.singletonList(hidden.toBuilder().excluded(true).modifiedAt(site.now()).build())).join();
			boolean fails = how[2].startsWith("after");
			java.util.concurrent.atomic.AtomicInteger rebuilds = new java.util.concurrent.atomic.AtomicInteger();
			b.rt.beforeRebuildDoneForTest = hash ->
			{
				rebuilds.incrementAndGet();
				if (fails)
				{
					throw new IllegalStateException("for the test");
				}
			};
			b.net.offline = false;
			settle();
			awaitTrue(msg, () -> rebuilds.get() == 1);
			if (fails)
			{
				rounds();
				b.stop();
				b.restart();
			}
			long all = 4 * (2_000 - 40 - 1_000) + 2 * (9_000 - 180 - 1_000) + 10 * (127 - 2 - 119) + 10 * (210 - 4 - 200);
			for (String then : new String[]{"", ", kept 1.x's figures once more"})
			{
				if (!then.isEmpty())
				{
					assertEquals(msg + ", once", 1, rebuilds.get());
					sameOnANewPc(msg + ", a new PC", a, x);
					assertTrue(b.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
				}
				rounds();
				inTheSitesWay(b, x);
				rounds();
				rounds();
				for (Pc p : Arrays.asList(a, b))
				{
					assertEquals(msg + p + then, all, totalOf(p, x));
					assertEquals(msg + p + then, 6 + 3 + 10, held(p, x)); // (what the hidden sale would have sold too)
					assertEquals(msg + p + then, MigrationMode.RECALC, p.rt.read(() -> V2Runtime.modeOf(p.rt.accountRuntime(x))).join());
					assertTrue(msg + p + then, p.trade(x, hidden.getId()).isExcluded());
				}
				check(msg + then);
				assertEquals(msg + then, all, siteState().profit);
				assertEquals(msg + then, 1, b.rt.engine().itemHistory(x, 4163).join().getFacts().stream().filter(s -> s.getRecord() instanceof DecisionRecord
					&& ((DecisionRecord) s.getRecord()).getOp() == DecisionOp.RECIPE).count());
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/** Waits until an upgrade is calculated the site's way, if it has to be. */
	/**
	 * The second PC needs both: the site's ids for orders from before 1.x had any ({@link OldOrders}), and the site's way. The account is made
	 * again for each, one after the other, and the second time keeps what the first one did.
	 */
	@Test
	public void aSecondPcNeedsTheSitesIdsAndItsWay() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, old = 1_600_000_000_000L, t = site.now() - 9 * day;
		for (String how : new String[]{"HYBRID", "FRESH", "HYBRID, the first one fails", "HYBRID, the second one fails"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Both" + folderSuffix, recipe = recipeOf(t + 3 * day, "p1", 4161, "m1", 4163);
			Pc a = pc("A"), b = pc("B");
			for (Pc p : Arrays.asList(a, b))
			{
				String oldOnes = offerOf(p.name + "-b0", 2434, true, 10, 10, 2_000, old, 2) + "," + offerOf(p.name + "-s0", 2434, false, 10, 10, 2_500, old + day, 2);
				String shared = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1);
				if (p == a)
				{
					file(p, name, x, "", 2434, oldOnes, 4151, shared);
				}
				else
				{
					file(p, name, x, recipe, 2434, oldOnes, 4151, shared + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1), 4161,
						offerOf("p1", 4161, true, 5, 5, 1_000, t, 3), 4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
				}
			}
			upgradedAs(a, x, name, MigrationMode.RECALC);
			a.login(x, name);
			a.flip(x, 563, 10, 200, 210);
			a.logout(x);
			rounds();
			b.net.offline = true;
			b.start();
			b.awaitUpgraded(name);
			assertTrue(b.rt.rebuild(x, MigrationMode.valueOf(how.split(",")[0]), null, null).join());
			b.login(x, name);
			b.flip(x, 561, 10, 119, 127);
			b.logout(x);
			java.util.concurrent.atomic.AtomicInteger rebuilds = new java.util.concurrent.atomic.AtomicInteger();
			int fails = how.contains("first") ? 1 : how.contains("second") ? 2 : 0;
			b.rt.beforeRebuildDoneForTest = hash ->
			{
				if (rebuilds.incrementAndGet() == fails)
				{
					throw new IllegalStateException("for the test");
				}
			};
			b.net.offline = false;
			for (int i = 0; i < 3; i++)
			{
				renamed(b);
				rounds();
			}
			if (fails == 2)
			{
				b.stop();
				b.restart(); // (it is tried again at the next start)
			}
			rounds();
			inTheSitesWay(b, x);
			rounds();
			rounds();
			if (fails == 0)
			{
				assertEquals(how, 2, rebuilds.get());
			}
			// (no tax on the old ones)
			long all = 10 * (2_500 - 2_000) + 4 * (2_000 - 40 - 1_000) + 2 * (9_000 - 180 - 1_000) + 10 * (127 - 2 - 119) + 10 * (210 - 4 - 200);
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(how + p, all, totalOf(p, x));
				assertEquals(how + p, 6 + 3, held(p, x));
				assertTrue(how + p, p.trades(x).stream().noneMatch(o -> o.getId().equals("B-b0") || o.getId().equals("B-s0")));
			}
			check(how);
			assertEquals(how, all, siteState().profit);
			sameOnANewPc(how + ", a new PC", a, x);
			startOver();
		}
		folderSuffix = suffix;
	}

	/** What that doesn't find: this PC started at zero, and only its file says what a sale was made of. A rebuild "The 2.0 way" would bring it in. */
	@Test
	public void startedAtZeroWithARecipeFlipOnlyThisFileHas() throws Exception
	{
		long day = 86_400_000L, t = site.now() - 9 * day;
		String x = h("9951"), name = "Zero";
		Pc a = pc("A"), b = pc("B");
		String parts = offerOf("p1", 4161, true, 5, 5, 1_000, t, 3), made = offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4);
		file(a, name, x, "", 4161, parts, 4163, made);
		file(b, name, x, recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, parts, 4163, made);
		upgradedAs(a, x, name, MigrationMode.RECALC);
		rounds();
		upgradedAs(b, x, name, MigrationMode.FRESH);
		rounds();
		check("started at zero");
		assertEquals("no recipe flip", 5L, held(b, x));
		assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		rounds();
		rounds();
		check("the 2.0 way");
		for (Pc p : Arrays.asList(a, b))
		{
			assertEquals(p.toString(), 2 * (9_000 - 180 - 1_000), totalOf(p, x));
			assertEquals(p.toString(), 3L, held(p, x));
		}
	}

	private void inTheSitesWay(Pc p, String x) throws Exception
	{
		awaitTrue("in the site's way", () -> p.rt.read(() -> p.rt.accountRuntime(x) != null
			&& !p.rt.accountRuntime(x).store.state().section("migration").has(Migrator.SITE_WAY)).join());
		settle();
	}

	/**
	 * An order ran at the upgrade, ended in 1.x, and 1.x made a recipe flip with it. "The 2.0 way" counts every recipe flip of the file, so the
	 * rebuild needs all units of that order for it, not only those it had at the upgrade.
	 */
	@Test
	public void aRecipeOfAnOrderThatWasRunning() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (boolean synced : new boolean[]{false, true})
		{
			for (String what : new String[]{"the product", "the product, nothing sold,", "an ingredient", "one of two products"})
			{
				String msg = (synced ? "synced, " : "never synced, ") + what + " was running";
				boolean product = !what.equals("an ingredient"), two = what.startsWith("one");
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String name = "Ran" + folderSuffix;
				Pc a = pc("A");
				a.signedIn = synced;
				long t = site.now() - 3 * day;
				String others = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
				file(a, name, x, "", 4151, others, 4161, offerOf("p1", 4161, true, product ? 2 : 1, 2, 1_000, t, 3),
					4163, product ? offerOf("m1", 4163, false, what.contains("nothing") ? 0 : 1, 2, 9_000, t + day, 4) : "");
				upgradedAs(a, x, name, MigrationMode.RECALC);
				rounds();
				site.advance(day);
				long now = site.now();
				String recipe = recipeOf(now + 120_000, "p1", 4161, "m1", 4163);
				file(a, name, x, two ? recipe.replace("'outputs':{", "'outputs':{'4165':{'n1':{'offerUuid':'n1','amountConsumed':2}},") : recipe, 4151, others,
					4161, offerOf("p1", 4161, true, 2, 2, 1_000, product ? t : now, 3), 4163, offerOf("m1", 4163, false, 2, 2, 9_000, now + 60_000, 4),
					4165, two ? offerOf("n1", 4165, false, 2, 2, 500, now + 60_000, 5) : "");
				site.advance(180_000);
				a.rt.checkV1Soon();
				a.rt.syncNow().join();
				rounds();
				if (synced)
				{
					a.stop();
					a.signedIn = false;
					a.restart();
				}
				long all = 4 * (2_000 - 40 - 1_000) + 2 * (9_000 - 180 - 1_000) + (two ? 2 * (500 - 10) : 0);
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID, MigrationMode.RECALC})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					if (mode == MigrationMode.RECALC)
					{
						assertEquals(msg, all, totalOf(a, x));
						assertEquals(msg, 6, held(a, x));
					}
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + ", synced");
				assertEquals(msg, all, siteState().profit);
				assertEquals(msg, 6, held(a, x));
				sameOnANewPc(msg + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * 1.x takes an order that goes on out of its list and adds it at the end. A rebuild pairs as at the upgrade, or another sale (or a dearer
	 * purchase) got into 1.x's results.
	 */
	@Test
	public void anOrderThatWentOnKeepsItsPlace() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (boolean synced : new boolean[]{false, true})
		{
			for (boolean sale : new boolean[]{true, false})
			{
				String msg = (synced ? "synced, " : "never synced, ") + (sale ? "a sale" : "a purchase") + " was running";
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String name = "Place" + folderSuffix;
				Pc a = pc("A");
				a.signedIn = synced;
				long t = site.now();
				String b1 = offerOf("b1", 4151, true, 10, 10, 1_000, t - 1_000_000, 3);
				String[] rest = sale
					? new String[]{offerOf("s2", 4151, false, 3, 4, 2_000, t - 800_000, 2), offerOf("s3", 4151, false, 8, 8, 2_000, t - 700_000, 4)}
					: new String[]{offerOf("b2", 4151, true, 10, 10, 1_500, t - 800_000, 2), offerOf("s1", 4151, false, 10, 10, 2_000, t - 700_000, 4)};
				file(a, name, x, "", 4151, (sale ? b1 + "," + offerOf("s1", 4151, false, 6, 12, 2_000, t - 900_000, 1)
					: offerOf("b1", 4151, true, 10, 20, 1_000, t - 900_000, 1)) + "," + String.join(",", rest));
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				long all = 10 * (2_000 - 40 - 1_000);
				assertEquals(msg, all, totalOf(a, x));
				site.advance(day);
				long now = site.now();
				// (of the sales two were running, and the later one ended first)
				file(a, name, x, "", 4151, sale
					? b1 + "," + rest[1] + "," + offerOf("s2", 4151, false, 4, 4, 2_000, now, 2) + "," + offerOf("s1", 4151, false, 12, 12, 2_000, now + 60_000, 1)
					: rest[0] + "," + rest[1] + "," + offerOf("b1", 4151, true, 20, 20, 1_000, now, 1));
				site.advance(180_000);
				a.rt.checkV1Soon();
				a.rt.syncNow().join();
				rounds();
				long held = held(a, x);
				State there = siteState();
				if (synced)
				{
					check(msg);
					a.stop();
					a.signedIn = false;
					a.restart();
				}
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					if (mode == MigrationMode.HYBRID)
					{
						assertEquals(msg, all, totalOf(a, x));
						assertEquals(msg, held, held(a, x));
					}
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + ", synced");
				assertEquals(msg, all, siteState().profit);
				if (synced)
				{
					same(msg, there);
				}
				sameOnANewPc(msg + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * Removed on the site, the account is the player's to count again: the window offers every way, also after a start. Once the site takes
	 * it back, everything there is of the way chosen meanwhile.
	 */
	@Test
	public void removedOnTheSiteThenCountedAnotherWay() throws Exception
	{
		Assume.assumeTrue("the test server can't delete", isFake());
		String suffix = folderSuffix;
		int n = 0;
		for (MigrationMode first : MigrationMode.values())
		{
			for (MigrationMode then : MigrationMode.values())
			{
				String msg = first + ", then " + then;
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				Pc a = pc("A");
				String name = a.seedFuzz(72_000 + n++, 60, x);
				upgradedAs(a, x, name, first);
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				rounds();
				a.net.removed.add(x);
				fake().delete(user, x);
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				rounds();
				a.stop();
				a.restart();
				rounds();
				assertFalse(msg, a.rt.statusOf(x).isOnSite());
				assertTrue(a.rt.rebuild(x, then, null, null).join());
				rounds();
				assertEquals(msg, then, a.rt.statusOf(x).getMode());
				assertFalse(msg, a.rt.statusOf(x).isOnSite());
				long shown = totalOf(a, x);
				a.net.removed.remove(x);
				a.engine.sendAgain(x);
				rounds();
				refusals.clear();
				check(msg);
				assertEquals(msg, shown, siteState().profit);
				assertEquals(msg, then, a.rt.statusOf(x).getMode());
				sameOnANewPc(msg, a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * An account that keeps 1.x's figures takes over a file under its old name, with sales from before its upgrade and since: each sale of
	 * the two files counts once, also when the account is calculated another way and back. The player can have copied the file to the new
	 * name, and gone on in 1.x there.
	 */
	@Test
	public void aFileTakenOverAfterTheUpgradeCountsOnce() throws Exception
	{
		String suffix = folderSuffix;
		StringBuilder bad = new StringBuilder();
		for (boolean synced : new boolean[]{false, true})
		{
			for (String has : new String[]{"a file of its own", "a copy of the file", "no file of its own"})
			{
				boolean ownFile = !has.startsWith("no");
				boolean copied = has.startsWith("a copy");
				folderSuffix = String.valueOf(folderRun++);
				String msg = (synced ? "synced" : "never synced") + ", " + has + ": ";
				String x = h(NEW_FOLDER);
				String name = "New" + folderSuffix, before = "Old" + folderSuffix, id = folderSuffix + "-";
				Pc a = pc("A"), b = synced ? pc("B") : null;
				long day = 86_400_000L, t = site.now() - 100 * day;
				String shared = offerOf(id + "b2", 2434, true, 10, 10, 2_000, t, 2) + "," + offerOf(id + "s2", 2434, false, 10, 10, 2_500, t + day, 2);
				String cooked = offerOf(id + "p1", 4161, true, 2, 2, 1_000, t, 3), made = offerOf(id + "m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4);
				String recipe = recipeOf(t + 3 * day, id + "p1", 4161, id + "m1", 4163);
				for (Pc p : synced ? Arrays.asList(a, b) : Collections.singletonList(a))
				{
					if (copied)
					{
						file(p, name, x, recipe, 4151, offerOf(id + "b1", 4151, true, 12, 12, 1_000, t, 1) + "," + offerOf(id + "s1", 4151, false, 10, 10, 1_200, t + day, 1),
							2434, shared, 4161, cooked, 4163, made);
					}
					else if (ownFile)
					{
						file(p, name, x, "", 4151, offerOf(id + "b1", 4151, true, 12, 12, 1_000, t, 1) + "," + offerOf(id + "s1", 4151, false, 10, 10, 1_200, t + day, 1));
					}
					p.signedIn = synced;
					if (ownFile)
					{
						upgradedAs(p, x, name, MigrationMode.HYBRID);
					}
					else
					{
						p.start();
					}
					rounds();
				}
				a.login(x, name);
				awaitTrue("open", () -> a.rt.upgraded(x));
				a.offer(x, 561, true, 10, 100);
				a.offer(x, 561, false, 10, 120);
				a.logout(x);
				rounds();
				long own = totalOf(a, x);
				long inBoth = 10 * (2_500 - 50 - 2_000) + 2 * (9_000 - 180 - 1_000);
				assertEquals(msg, (ownFile ? 10 * (1_200 - 24 - 1_000) : 0) + (copied ? inBoth : 0) + 10 * (120 - 2 - 100), own);
				long since = site.now();
				site.advance(3 * day);
				// (and old stock of an item its own file has some of)
				file(a, before, x, recipe, 4151, offerOf(id + "b4", 4151, true, 3, 3, 1_100, t + 2 * day, 1), 4161, cooked, 4163, made, 2434, shared + ","
					+ offerOf(id + "b3", 2434, true, 10, 10, 3_000, since + day, 2) + "," + offerOf(id + "s3", 2434, false, 10, 10, 3_500, since + 2 * day, 2));
				Path f = a.root.resolve(before + ".json");
				Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace(",\"accountId\":\"" + x + "\"", "").getBytes(StandardCharsets.UTF_8));
				byte[] old = Files.readAllBytes(f);
				a.stop();
				a.restart();
				awaitTrue("offered", () -> a.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
				long all = own + (copied ? 0 : inBoth) + 10 * (3_500 - 70 - 3_000);
				a.rt.claim(before + ".json", x).join();
				rounds();
				assertTrue(msg, !ownFile || a.rt.statusOf(x).getMode() == MigrationMode.HYBRID);
				if (totalOf(a, x) != all)
				{
					bad.append(msg).append("claimed as ").append(a.rt.statusOf(x).getMode()).append(' ').append(totalOf(a, x)).append(" not ").append(all).append(NL);
				}
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					rounds();
					if (totalOf(a, x) != all || ownFile && mode == MigrationMode.HYBRID && held(a, x) != 0)
					{
						bad.append(msg).append("then ").append(mode).append(' ').append(totalOf(a, x)).append(" not ").append(all).append(", held ").append(held(a, x)).append(NL);
					}
				}
				if (synced)
				{
					check(msg);
					// (without a file of its own B has nothing to calculate it from: it pulls)
					assertTrue(msg, !ownFile || b.rt.statusOf(x).getMode() == a.rt.statusOf(x).getMode());
					assertEquals(msg, all, totalOf(b, x));
					// the other PC calculates the account again; then it takes over its copy of the old file as well
					Files.write(b.root.resolve(before + ".json"), old);
					b.stop();
					b.restart();
					rounds();
					State there = siteState();
					assertTrue(!ownFile || b.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
					rounds();
					rounds();
					same(msg + ", calculated again on B", there);
					awaitTrue("offered on B", () -> b.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
					b.rt.claim(before + ".json", x).join();
					rounds();
					rounds();
					assertEquals(msg + ", taken over on B too", all, totalOf(b, x));
					check(msg + ", taken over on B too");
					assertEquals(msg + ", taken over on B too", there.fills, siteState().fills);
					assertEquals(msg + ", taken over on B too", all, siteState().profit);
					if (ownFile)
					{
						same(msg + ", taken over on B too", there); // (calculated the 2.0 way they are the same with other ids)
					}
					if (siteState().profit != all)
					{
						bad.append(msg).append("the site ").append(siteState().profit).append(" not ").append(all).append(NL);
					}
					sameOnANewPc(msg, a, x);
				}
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * What 1.x showed at the upgrade stays when it changes an order of the file later: it dropped a running one as the next took its slot, sold
	 * the rest of a recipe's product for more, or saved more of an order with a time from before the upgrade. So does an order it dated later
	 * than the upgrade.
	 */
	@Test
	public void ordersThat1xChangedSinceKeepTheirResults() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		StringBuilder bad = new StringBuilder();
		for (boolean synced : new boolean[]{false, true})
		{
			for (String what : new String[]{"dropped", "dropped, the item too", "a recipe's product went on", "saved late", "the clock was ahead"})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = (synced ? "synced" : "never synced") + ", " + what + ": ";
				String x = h(NEW_FOLDER), name = "Since" + folderSuffix;
				Pc a = pc("A");
				a.signedIn = synced;
				long t = 1_690_000_000_000L, now = site.now(), later = now + day;
				String b1 = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1), s2 = offerOf("s2", 4151, false, 2, 2, 2_500, later + 60_000, 2);
				String p1 = offerOf("p1", 4161, true, 5, 5, 1_000, t, 3), recipe = "";
				Object[] before, after;
				if (what.startsWith("dropped"))
				{
					// (the item of the other one has nothing else)
					String c1 = offerOf("c1", 561, true, 40, 100, 10, now - 700_000, 5);
					before = new Object[]{4151, b1 + "," + offerOf("s1", 4151, false, 4, 8, 2_000, now - 600_000, 2), 561, c1};
					after = what.endsWith("too") ? new Object[]{4151, b1 + "," + s2} : new Object[]{4151, b1 + "," + s2, 561, c1};
				}
				else if (what.startsWith("a recipe"))
				{
					recipe = recipeOf(t + 3 * day, "p1", 4161, "m1", 4163);
					before = new Object[]{4161, p1, 4163, offerOf("m1", 4163, false, 3, 5, 9_000, t + 2 * day, 4)};
					after = new Object[]{4161, p1, 4163, offerOf("m1", 4163, false, 5, 5, 9_500, later, 4)};
				}
				else if (what.startsWith("the clock"))
				{
					before = new Object[]{4151, b1 + "," + offerOf("s1", 4151, false, 4, 4, 2_000, now + 5 * day, 2), 561, offerOf("c1", 561, true, 40, 40, 10, now + 5 * day, 5)};
					after = new Object[]{4151, before[1] + "," + offerOf("b2", 4151, true, 1, 1, 1_100, later, 2), 561, before[3]};
				}
				else
				{
					String s1 = offerOf("s1", 4151, false, 4, 4, 2_000, now - 600_000, 2);
					before = new Object[]{4151, offerOf("b1", 4151, true, 4, 8, 1_000, now - 900_000, 1) + "," + s1};
					after = new Object[]{4151, offerOf("b1", 4151, true, 8, 8, 1_000, now - 300_000, 1) + "," + s1 + "," + offerOf("s2", 4151, false, 4, 4, 2_100, now - 60_000, 2)};
				}
				file(a, name, x, recipe, before);
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				long shown = totalOf(a, x);
				site.advance(2 * day);
				file(a, name, x, recipe, after);
				a.rt.checkV1Soon();
				a.rt.syncNow().join();
				rounds();
				long all = totalOf(a, x), held = held(a, x);
				assertTrue(msg, shown > 0 && all >= shown);
				State there = siteState();
				if (synced)
				{
					check(msg);
					a.stop();
					a.signedIn = false;
					a.restart();
				}
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID, MigrationMode.HYBRID})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					if (mode == MigrationMode.HYBRID && (totalOf(a, x) != all || held(a, x) != held))
					{
						bad.append(msg).append(totalOf(a, x)).append(" not ").append(all).append(", held ").append(held(a, x)).append(" not ").append(held).append(NL);
					}
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + "synced");
				if (siteState().profit != all || synced && siteState().liveJson.size() != there.liveJson.size())
				{
					bad.append(msg).append("the site ").append(siteState().profit).append(" not ").append(all).append(NL);
				}
				sameOnANewPc(msg, a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * An order this PC only has from osrs.cloud, from before its own upgrade, isn't one its 1.x file lost: a rebuild makes no 1.x result of it.
	 * It did, paired in another order than the 1.x that had shown it (a sale listed before the purchase has no result there), and the site had
	 * one result too many. The other PC's file is empty here, has other orders of the item, or one of the same.
	 */
	@Test
	@Category(SlowTests.class)
	public void aRebuildMakesNo1xResultsOfAnotherPcsOrders() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		StringBuilder bad = new StringBuilder();
		for (String file : new String[]{"empty", "others", "one of them"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Theirs" + folderSuffix;
			long t = site.now() - 90 * day;
			Pc a = pc("A"), b = pc("B");
			String shared = offerOf("b0", 4151, true, 3, 3, 900, t - day, 3);
			file(a, name, x, "", 4151, offerOf("s1", 4151, false, 4, 4, 2_000, t + 2 * day, 1) + "," + offerOf("b1", 4151, true, 10, 10, 1_000, t + day, 2)
				+ (file.startsWith("one") ? "," + shared : "") + "," + offerOf("s2", 4151, false, 3, 3, 2_100, t + 3 * day, 1));
			if (file.equals("empty"))
			{
				b.seedEmpty(name, x);
			}
			else
			{
				file(b, name, x, "", 4151, (file.startsWith("one") ? shared + "," : "") + offerOf("b2", 4151, true, 6, 6, 1_500, t + day / 2, 4) + ","
					+ offerOf("s3", 4151, false, 5, 5, 2_300, t + 4 * day, 4));
			}
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			rounds();
			upgradedAs(b, x, name, MigrationMode.HYBRID);
			rounds();
			rounds();
			check(file);
			Map<String, String> was = siteState().liveJson;
			String figures = calculated(a, x);
			for (Pc p : new Pc[]{b, b, a, b})
			{
				assertTrue(p.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
				rounds();
				rounds();
				check(file + ", again on " + p);
				if (!was.equals(siteState().liveJson) || !figures.equals(calculated(a, x)) || !figures.equals(calculated(b, x)))
				{
					bad.append(file).append(", again on ").append(p).append(": ").append(figures).append(" and now ").append(calculated(p, x)).append(mapDiff(was,
						siteState().liveJson)).append(NL);
				}
			}
			startOver();
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * A trade deleted in 1.x after the upgrade takes 1.x's result of it along, on this PC like on the site. The PC kept the result once: it
	 * showed a sale's profit for good that was on no other PC. When its purchase goes, the sale is asked about in "To review" like any sale
	 * without one, or it would be missing without a word; the answer counts on every PC. What 1.x never had a purchase for isn't asked about.
	 */
	@Test
	public void aTradeDeletedIn1xTakesItsResultAlong() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		for (boolean synced : new boolean[]{false, true})
		{
			for (boolean sale : new boolean[]{true, false})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = (synced ? "synced" : "never synced") + ", a " + (sale ? "sale: " : "purchase: ");
				String x = h(NEW_FOLDER), name = "Del" + folderSuffix;
				Pc a = pc("A");
				a.signedIn = synced;
				long t = 1_690_000_000_000L;
				String b1 = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1), s1 = offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1);
				String rest = offerOf("s2", 4151, false, 6, 6, 2_500, t + 2 * day, 1);
				String more = offerOf("b3", 4155, true, 5, 5, 600, t, 1) + "," + offerOf("s3", 4155, false, 9, 9, 700, t + day, 1);
				file(a, name, x, "", 4151, b1 + "," + s1 + "," + rest, 4155, more);
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				long other = 5 * (700 - 7 - 600);
				long left = 6 * (2_500 - 25 - 1_000) + other;
				assertEquals(msg, 4 * (2_000 - 20 - 1_000) + left, totalOf(a, x));
				assertEquals(msg, "", asked(a, x, null));
				site.advance(2 * day);
				file(a, name, x, "", 4151, sale ? b1 + "," + rest : s1 + "," + rest, 4155, more);
				a.rt.checkV1Soon();
				awaitTrue(msg + "the player is asked", () -> a.rt.resolvePendingDeletions(x, true).join() == 1);
				a.rt.syncNow().join();
				rounds();
				long all = sale ? left : other;
				String asks = sale ? "" : "missing-buy:4151:s1 4, missing-buy:4151:s2 6, ";
				assertEquals(msg, all, totalOf(a, x));
				assertEquals(msg, asks, asked(a, x, null));
				assertEquals(msg, sale ? 4 : 0, held(a, x));
				if (synced)
				{
					check(msg);
				}
				a.stop();
				a.signedIn = false;
				a.restart();
				assertEquals(msg + "restarted", all, totalOf(a, x));
				for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
				{
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					assertEquals(msg + mode, all, totalOf(a, x));
					assertEquals(msg + mode, asks + (mode == MigrationMode.RECALC ? "missing-buy:4155:s3 4, " : ""), asked(a, x, null));
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + "synced");
				assertEquals(msg, all, siteState().profit);
				assertEquals(msg, all, totalOf(a, x));
				assertEquals(msg, asks, asked(a, x, null));
				sameOnANewPc(msg, a, x);
				if (!sale)
				{
					asked(a, x, "1100");
					rounds();
					long now = 4 * (2_000 - 20 - 1_100) + 6 * (2_500 - 25 - 1_100) + other;
					check(msg + "answered");
					assertEquals(msg + "answered", now, siteState().profit);
					assertEquals(msg + "answered", now, totalOf(a, x));
					assertEquals(msg + "answered", "", asked(a, x, null));
					a.stop();
					a.signedIn = false;
					a.restart();
					assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
					assertEquals(msg + "answered and rebuilt", now, totalOf(a, x));
					assertEquals(msg + "answered and rebuilt", "", asked(a, x, null));
					a.stop();
					a.signedIn = true;
					a.restart();
					rounds();
					rounds();
					check(msg + "answered and rebuilt");
					assertEquals(msg + "answered and rebuilt", now, siteState().profit);
					sameOnANewPc(msg + "answered", a, x);
				}
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * What "To review" asks about sales without a purchase.
	 *
	 * @param cost what the player answers that one cost, or null: nothing
	 */
	private String asked(Pc p, String x, String cost)
	{
		StringBuilder out = new StringBuilder();
		try (UnresolvedService review = new UnresolvedService(p.rt.engine(), UnresolvedService.Options.builder().clock(site::now).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			Map<String, Long> units = new TreeMap<>();
			review.view().getSuggestions().stream().filter(s -> s.getKey().startsWith("missing-buy")).forEach(s -> units.put(s.getKey(), s.getUncovered()));
			for (Map.Entry<String, Long> s : units.entrySet())
			{
				out.append(s.getKey()).append(' ').append(s.getValue()).append(", ");
				if (cost != null)
				{
					review.accept(s.getKey(), com.flippingutilities.v2.unresolved.AnswerId.COST, cost, false, false);
				}
			}
		}
		long[] none = p.rt.snapshot().getUnresolved().get(x);
		assertEquals("the totals and To review agree", out.length() == 0 || cost != null, none == null || none[0] == 0);
		return out.toString();
	}

	/**
	 * A trade from before the upgrade is deleted in 2.0 and brought back, where 1.x's figures were kept: its result ends, and the sale is
	 * matched again. Every PC and the site have the same, also one that only knows the site, once it plays the account itself.
	 */
	@Test
	public void aDeletedTradeOf1xIsBroughtBack() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		StringBuilder bad = new StringBuilder();
		for (boolean sale : new boolean[]{false, true})
		{
			for (String when : new String[]{"synced", "synced, removed in 1.x", "synced after it", "synced after a rebuild",
				"removed in 1.x, synced after a rebuild"})
			{
				{
					boolean synced = !when.contains("after"), in1x = when.contains("in 1.x");
					folderSuffix = String.valueOf(folderRun++);
					String msg = "a " + (sale ? "sale, " : "purchase, ") + when + ": ";
					try
					{
						String x = h(NEW_FOLDER), name = "Back" + folderSuffix;
						Pc a = pc("A");
						a.signedIn = synced;
						long t = 1_690_000_000_000L;
						String b1 = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1), s1 = offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1),
							s2 = offerOf("s2", 4151, false, 6, 6, 2_500, t + 2 * day, 1);
						if (in1x)
						{
							// (a sale 1.x had no purchase for: it would take the units of one the file lost)
							s2 += "," + offerOf("s3", 4151, false, 3, 3, 3_000, t + 3 * day, 1);
						}
						file(a, name, x, "", 4151, b1 + "," + s1 + "," + s2);
						upgradedAs(a, x, name, MigrationMode.HYBRID);
						rounds();
						long all = 4 * (2_000 - 20 - 1_000) + 6 * (2_500 - 25 - 1_000);
						assertEquals(msg, all, totalOf(a, x));
						String id = sale ? "s1" : "b1", third = in1x && !sale ? "missing-buy:4151:s3 3, " : "";
						if (in1x)
						{
							// (the file doesn't get it back: only 2.0 has it from here on)
							site.advance(day);
							file(a, name, x, "", 4151, (sale ? b1 : s1) + "," + s2);
							a.rt.checkV1Soon();
							awaitTrue(msg + "asked", () -> a.rt.resolvePendingDeletions(x, true).join() == 1);
							a.rt.syncNow().join();
						}
						else
						{
							marked(a, x, id, true);
						}
						rounds();
						assertEquals(msg + "deleted", sale ? all - 4 * 980 : 0, totalOf(a, x));
						assertEquals(msg + "deleted", sale ? "" : "missing-buy:4151:s1 4, missing-buy:4151:s2 6, " + third, asked(a, x, null));
						if (synced)
						{
							check(msg + "deleted");
							sameOnANewPc(msg + "deleted", a, x);
							rounds();
							check(msg + "deleted, a new PC");
						}
						marked(a, x, id, false);
						rounds();
						assertEquals(msg + "back", all, totalOf(a, x));
						assertEquals(msg + "back", third, asked(a, x, null));
						assertEquals(msg + "back", 0, held(a, x));
						if (when.equals("synced after it"))
						{
							a.stop();
							a.signedIn = true;
							a.restart();
							rounds();
							rounds();
						}
						if (!when.endsWith("rebuild"))
						{
							check(msg + "back");
							Pc c = pc("C");
							c.start();
							rounds();
							check(msg + "back, a new PC");
							a.logout(x);
							rounds();
							c.login(x, name);
							c.flip(x, 4151, 1, 1_000, 1_100);
							c.rt.engine().rebuild(x).join();
							rounds();
							check(msg + "back, played on the new PC");
							all += 1_100 - 22 - 1_000;
							assertEquals(msg + "back, played on the new PC", all, siteState().profit);
							c.logout(x);
							rounds();
						}
						for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
						{
							assertTrue(a.rt.rebuild(x, mode, null, null).join());
							rounds();
							assertEquals(msg + "back and rebuilt", all, totalOf(a, x));
							// (the site has the account as 1.x showed it: that counts again after the next pull, also what is asked about)
							assertEquals(msg + "back and rebuilt", in1x && !synced && mode == MigrationMode.RECALC ? "missing-buy:4151:s3 3, " : third, asked(a, x, null));
						}
						a.stop();
						a.signedIn = true;
						a.restart();
						rounds();
						rounds();
						check(msg + "back and rebuilt");
						assertEquals(msg + "back and rebuilt", all, siteState().profit);
						sameOnANewPc(msg + "back and rebuilt", a, x);
					}
					catch (AssertionError e)
					{
						bad.append(e.getMessage(), 0, Math.min(1_500, e.getMessage().length())).append(NL);
						refusals.clear();
					}
					startOver();
				}
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * A recipe flip of 1.x whose ingredient or product is deleted and brought back, twice, by two PCs in turn: it is there again as 1.x had
	 * it, once, on every PC and on the site, whatever the account is calculated as in between.
	 */
	@Test
	public void aRecipeOf1xIsBroughtBack() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		StringBuilder bad = new StringBuilder();
		for (String id : new String[]{"p1", "m1"})
		{
			for (boolean synced : new boolean[]{true, false})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = id + (synced ? ", synced: " : ", never synced: ");
				try
				{
					String x = h(NEW_FOLDER), name = "Again" + folderSuffix;
					Pc a = pc("A"), b = pc("B");
					a.signedIn = b.signedIn = synced;
					file(a, name, x, recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, t, 3),
						4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
					upgradedAs(a, x, name, MigrationMode.HYBRID);
					if (synced)
					{
						b.seedEmpty(name, x);
						b.start();
						b.awaitUpgraded(name);
					}
					rounds();
					long all = totalOf(a, x), held = held(a, x);
					assertTrue(msg + all, all > 0);
					if (synced)
					{
						check(msg + "before");
					}
					for (int i = 0; i < 3; i++)
					{
						Pc p = synced && i == 1 ? b : a;
						if (i == 2)
						{
							a.net.offline = true; // (both reach the site at once)
						}
						marked(p, x, id, true);
						if (i < 2)
						{
							rounds();
						}
						assertEquals(msg + "deleted", 0, totalOf(a, x));
						back(p, x, id);
						a.net.offline = false;
						rounds();
						rounds();
						assertEquals(msg + "back", all, totalOf(a, x));
						assertEquals(msg + "back", held, held(a, x));
						assertEquals(msg + "back", "", asked(a, x, null));
						if (synced)
						{
							assertEquals(msg + "back, PC B", all, totalOf(b, x));
							assertEquals(msg + "back, the site", all, siteState().profit);
							check(msg + "back");
							sameOnANewPc(msg + "back", a, x);
						}
					}
					for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
					{
						assertTrue(a.rt.rebuild(x, mode, null, null).join());
						rounds();
						rounds();
						if (mode == MigrationMode.HYBRID)
						{
							assertEquals(msg + "rebuilt", all, totalOf(a, x));
							assertEquals(msg + "rebuilt", synced ? all : 0, synced ? siteState().profit : 0);
						}
					}
				}
				catch (AssertionError e)
				{
					bad.append(msg).append(e.getMessage(), 0, Math.min(Integer.getInteger("chars", 1_500), e.getMessage().length())).append(NL);
					refusals.clear();
				}
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * An ingredient of a recipe flip of 1.x was bought with an order that ran on while the PC was upgraded, and that another PC recorded too:
	 * before that one, or after it. It is one order then, and the flip stays as 1.x had it, whichever record it was made with.
	 */
	@Test
	public void aRecipeOf1xWithAnOrderTwoPcsRecorded() throws Exception
	{
		String suffix = folderSuffix;
		long hour = 3_600_000L;
		StringBuilder bad = new StringBuilder();
		for (String named : new String[]{"the first record", "the copy", "the copy, and its sale was deleted before that",
			"the copy, as both PCs were told apart"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String msg = named + ": ";
			try
			{
				boolean first = named.endsWith("first record"), apart = named.endsWith("apart"), sale = named.contains("its sale");
				String x = h(NEW_FOLDER), name = "Twice" + folderSuffix;
				Pc a = pc("A"), b = pc("B");
				a.net.offline = b.net.offline = true;
				b.seedEmpty(name, x);
				b.start();
				b.awaitUpgraded(name);
				if (!first)
				{
					b.login(x, name);
					shows(b, x, x + "-b", 100, false);
					if (!apart) // (else a login finds more units than B had seen: the player is asked)
					{
						shows(b, x, x + "-b", 300, false);
					}
					b.logout(x);
					site.advance(hour);
				}
				long t = site.now();
				file(a, name, x, recipeOf(t + 2_000, x + "-a", 560, x + "-m", 4163), 560, offerOf(x + "-a", 560, true, 300, 1_000, 100, t, 3),
					4163, offerOf(x + "-m", 4163, false, 2, 2, 9_000, t + 1_000, 4));
				site.advance(hour);
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				a.net.offline = true;
				long all = totalOf(a, x);
				assertEquals(msg, 2 * (9_000 - 180) - 2 * 100, all);
				if (sale)
				{
					marked(a, x, x + "-m", true);
				}
				a.login(x, name);
				shows(a, x, x + "-a", 300, true);
				shows(a, x, x + "-a", first ? 500 : 1_000, false);
				a.logout(x);
				site.advance(hour);
				if (first)
				{
					b.login(x, name);
					shows(b, x, x + "-b", 500, true);
					shows(b, x, x + "-b", 1_000, false);
					b.logout(x);
				}
				a.net.offline = b.net.offline = false;
				rounds();
				rounds();
				List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere(msg);
				assertEquals(msg, apart ? 1 : 0, asked.size());
				if (apart)
				{
					a.net.offline = b.net.offline = true;
					answers(a, asked.get(0), true);
					answers(b, asked.get(0), true);
					a.net.offline = b.net.offline = false;
					rounds();
					rounds();
				}
				if (sale)
				{
					assertEquals(msg, 0, totalOf(a, x));
					back(a, x, x + "-m");
					rounds();
					rounds();
				}
				for (MigrationMode mode : new MigrationMode[]{null, MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
				{
					if (mode != null)
					{
						assertTrue(a.rt.rebuild(x, mode, null, null).join());
						rounds();
						rounds();
					}
					String when = msg + mode + ": ";
					for (Pc p : new Pc[]{a, b})
					{
						assertEquals(when + p + p.dumpItem(x, 560), Collections.singletonList(1_000L), new ArrayList<>(counted(p, x, 560).values()));
						// (1.x's stock counts as used up)
						assertEquals(when + p, 1_000 - 300, held(p, x));
						assertEquals(when + p, all, totalOf(p, x));
						assertEquals(when + p, "", asked(p, x, null));
					}
					assertEquals(when + "the site", all, siteState().profit);
					check(when);
					sameOnANewPc(when, a, x);
					pcs.get(2).stop();
					pcs.remove(2);
				}
				// (the record that counts, deleted and brought back)
				String order = x + (first ? "-a" : "-b");
				marked(b, x, order, true);
				rounds();
				assertEquals(msg + "deleted", 0, totalOf(a, x));
				back(b, x, order);
				rounds();
				rounds();
				for (Pc p : new Pc[]{a, b})
				{
					assertEquals(msg + "back on " + p, all, totalOf(p, x));
					assertEquals(msg + "back on " + p, "", asked(p, x, null));
					assertEquals(msg + "back on " + p, 1_000 - 300, held(p, x));
				}
				assertEquals(msg + "back on the site", all, siteState().profit);
				check(msg + "back");
			}
			catch (AssertionError e)
			{
				bad.append(msg).append(e.getMessage(), 0, Math.min(Integer.getInteger("chars", 1_500), e.getMessage().length())).append(NL);
				refusals.clear();
			}
			startOver();
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/** An upgrade that is answered before anything of it goes up. @param has so many of the item are still there */
	private void upgradedWith(Pc p, String x, String name, int has) throws Exception
	{
		p.net.offline = true;
		p.start();
		p.awaitUpgraded(name);
		assertTrue(p.rt.rebuild(x, MigrationMode.HYBRID, has == 0 ? null : Collections.singletonMap(560,
			new com.flippingutilities.v2.migration.MigrationBuild.CarryIn(has, null)), null).join());
	}

	/**
	 * Both PCs were upgraded, each with a 1.x file of its own, while one order ran: one's 1.x knew what became of two of the units, the other
	 * one's counts them as used up. The flip stays, and every other unit is closed once, but for those the player still had on one of them:
	 * these are open, and never those the flip was made of.
	 */
	@Test
	public void aRecipeOf1xAndTheOtherPcsOldStock() throws Exception
	{
		String suffix = folderSuffix;
		long hour = 3_600_000L;
		StringBuilder bad = new StringBuilder();
		for (int[] has : new int[][]{{0, 0}, {6, 6}, {0, 298}, {100, 0}})
		{
			for (boolean bFirst : new boolean[]{true, false})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = (bFirst ? "B" : "A") + " is on the site first, " + has[0] + " and " + has[1] + " are there: ";
				try
				{
					String x = h(NEW_FOLDER), name = "Both" + folderSuffix;
					Pc a = pc("A"), b = pc("B");
					long t = site.now();
					file(b, name, x, "", 560, offerOf(x + "-b", 560, true, 100, 1_000, 100, t, 3));
					site.advance(hour);
					upgradedWith(b, x, name, has[0]);
					b.login(x, name);
					shows(b, x, x + "-b", 300, true);
					b.logout(x);
					site.advance(hour);
					file(a, name, x, recipeOf(t + 602_000, x + "-a", 560, x + "-m", 4163), 560, offerOf(x + "-a", 560, true, 300, 1_000, 100, t + 600_000, 3),
						4163, offerOf(x + "-m", 4163, false, 2, 2, 9_000, t + 601_000, 4));
					upgradedWith(a, x, name, has[1]);
					long all = totalOf(a, x);
					assertEquals(msg, 2 * (9_000 - 180) - 2 * 100, all);
					a.login(x, name);
					shows(a, x, x + "-a", 300, true);
					shows(a, x, x + "-a", 1_000, false);
					a.logout(x);
					site.advance(hour);
					(bFirst ? b : a).net.offline = false;
					rounds();
					a.net.offline = b.net.offline = false;
					rounds();
					rounds();
					// (both have it from a 1.x file: the player says that it is one)
					List<com.flippingutilities.v2.unresolved.Suggestion> two = askedEverywhere(msg);
					assertEquals(msg + keys(two), 1, two.size());
					answers(bFirst ? a : b, two.get(0), true);
					rounds();
					// (the old stock of a PC that comes later, closed after the first one's upgrade, doesn't count: LedgerSync.reconcile. When it
					// does, its answer about the order comes after the other one's)
					long stock = has[1] == 298 ? 998 : has[0] == 100 ? (bFirst ? 998 : 798) : has[0] + (bFirst ? 900 : 700);
					for (MigrationMode mode : new MigrationMode[]{null, MigrationMode.HYBRID})
					{
						for (Pc p : new Pc[]{a, b})
						{
							String when = msg + mode + " on " + p + ": ";
							if (mode != null)
							{
								assertTrue(p.rt.rebuild(x, mode, null, null).join());
								rounds();
								rounds();
							}
							for (Pc q : new Pc[]{a, b})
							{
								assertEquals(when + q + q.dumpItem(x, 560), Collections.singletonList(1_000L), new ArrayList<>(counted(q, x, 560).values()));
								assertEquals(when + q, all, totalOf(q, x));
								assertEquals(when + q + q.dumpItem(x, 560), stock, held(q, x));
								assertEquals(when + q, "", asked(q, x, null));
							}
							assertEquals(when + "the site", all, siteState().profit);
							check(when);
						}
					}
					sameOnANewPc(msg, a, x);
					// (a PC can hear of the order one pull before it hears what the other one's 1.x closed of it)
					String order = x + (counted(a, x, 560).containsKey(x + "-a") ? "-a" : "-b");
					b.rt.engine().appendImported(x, Collections.singletonList(StoredRecord.of(site.now(), new int[]{560}, TransactionRecord.builder()
						.id("lc-late").account(x).type(TxKind.WRITEOFF).method(Method.LEGACY).writeoffMode(com.flippingutilities.v2.model.WriteoffMode.CLOSE)
						.reason("older-than-2.0").provenance("legacy@1").cost(200L).proceeds(0L).profit(0L).tax(0).openedAt(t).closedAt(t + 1).createdAt(t + 1)
						.input(com.flippingutilities.v2.model.Leg.of("f:" + order + ":0", 0, 2)).build()))).join();
					rounds();
					rounds();
					for (Pc q : new Pc[]{a, b})
					{
						assertEquals(msg + "a late closing, " + q + q.dumpItem(x, 560), all, totalOf(q, x));
						assertEquals(msg + "a late closing, " + q, stock, held(q, x));
					}
					refusals.clear(); // (it comes from the site otherwise)
					check(msg + "a late closing");
					// (what the flip was made of stays closed or used, whatever becomes of the flip's sale)
					marked(a, x, x + "-m", true);
					rounds();
					assertEquals(msg + "its sale is deleted", 0, totalOf(b, x));
					back(a, x, x + "-m");
					rounds();
					rounds();
					for (Pc q : new Pc[]{a, b})
					{
						assertEquals(msg + "back on " + q, all, totalOf(q, x));
						assertEquals(msg + "back on " + q, stock, held(q, x));
					}
					check(msg + "back");
				}
				catch (AssertionError e)
				{
					bad.append(msg).append(e.getMessage(), 0, Math.min(Integer.getInteger("chars", 1_500), e.getMessage().length())).append(NL);
					refusals.clear();
				}
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * One order, recorded twice. The player deletes the record with a few units on the PC that has it, and answers "one order" on the other one
	 * before that hears of it, or after: the order stays, once.
	 */
	@Test
	public void aRecordIsDeletedByHandAndTheOrderIsOne() throws Exception
	{
		String suffix = folderSuffix;
		long hour = 3_600_000L;
		StringBuilder bad = new StringBuilder();
		for (String how : new String[]{"online", "offline", "answered first"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String msg = how + ": ";
			try
			{
				String x = h(NEW_FOLDER), name = "Hand" + folderSuffix;
				Pc a = pc("A"), b = pc("B");
				a.net.offline = b.net.offline = true;
				b.seedEmpty(name, x);
				b.start();
				b.awaitUpgraded(name);
				b.login(x, name);
				shows(b, x, x + "-b", 10, false);
				b.logout(x);
				site.advance(hour);
				a.seedEmpty(name, x);
				a.start();
				a.awaitUpgraded(name);
				a.login(x, name);
				shows(a, x, x + "-a", 300, true);
				shows(a, x, x + "-a", 1_000, false);
				a.logout(x);
				site.advance(hour);
				a.net.offline = b.net.offline = false;
				rounds();
				rounds();
				List<com.flippingutilities.v2.unresolved.Suggestion> asked = askedEverywhere(msg);
				assertEquals(msg, 1, asked.size());
				a.net.offline = b.net.offline = !how.equals("online");
				if (how.equals("answered first"))
				{
					answers(a, asked.get(0), true);
					site.advance(60_000);
				}
				b.rt.engine().apply(x, decision(x, DecisionOp.DELETE_TRADE).tradeId(x + "-b").build(), 560).join();
				site.advance(60_000);
				if (!how.equals("answered first"))
				{
					answers(a, asked.get(0), true);
				}
				a.net.offline = b.net.offline = false;
				rounds();
				rounds();
				for (Pc p : new Pc[]{a, b})
				{
					assertEquals(msg + p + p.dumpItem(x, 560), Collections.singletonList(1_000L), new ArrayList<>(counted(p, x, 560).values()));
					assertEquals(msg + p, 1_000, held(p, x));
					assertEquals(msg + p, "", asked(p, x, null));
				}
				check(msg);
				sameOnANewPc(msg, a, x);
			}
			catch (AssertionError e)
			{
				bad.append(msg).append(e.getMessage(), 0, Math.min(Integer.getInteger("chars", 1_500), e.getMessage().length())).append(NL);
				refusals.clear();
			}
			startOver();
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * Two PCs upgraded the same file while they were signed out, and closed what was left of a purchase as old stock. One deletes the purchase,
	 * then both sync: no PC's closing is on the site. "Bring it back" on any of them closes it again on both.
	 */
	@Test
	public void oldStockIsClosedAgainOnBothPcs() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		for (String how : new String[]{"back on the second PC", "back on the first one", "the second one was upgraded first"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Closed" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			a.signedIn = b.signedIn = false;
			file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			boolean bFirst = how.endsWith("upgraded first");
			upgradedAs(bFirst ? b : a, x, name, MigrationMode.HYBRID);
			site.advance(60_000);
			upgradedAs(bFirst ? a : b, x, name, MigrationMode.HYBRID);
			rounds();
			long all = 4 * (2_000 - 20 - 1_000);
			assertEquals(how, all, totalOf(a, x));
			assertEquals(how, 0, held(a, x));
			marked(a, x, "b1", true);
			for (Pc p : Arrays.asList(a, b))
			{
				p.stop();
				p.signedIn = true;
				p.restart();
				rounds();
				rounds();
			}
			assertEquals(how, 0, totalOf(b, x));
			back(how.endsWith("first one") ? a : b, x, "b1");
			rounds();
			rounds();
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(how + ", " + p, all, totalOf(p, x));
				assertEquals(how + ", " + p, 0, held(p, x));
			}
			assertEquals(how, all, siteState().profit);
			check(how);
			sameOnANewPc(how, a, x);
			assertTrue(b.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
			rounds();
			rounds();
			assertEquals(how + ", rebuilt", 0, held(b, x));
			check(how + ", rebuilt");
			startOver();
		}
		folderSuffix = suffix;
	}

	/** What the player ticks in the upgrade's window after the account was synced: open again on the site and on the other PC. */
	@Test
	public void tickedAfterTheFirstSync() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		for (String who : System.getProperty("who", "who plays,the other PC,without sync").split(","))
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Ticked" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			boolean alone = who.equals("without sync");
			a.signedIn = b.signedIn = !alone;
			file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			rounds();
			List<Pc> all = alone ? Collections.singletonList(a) : Arrays.asList(a, b);
			if (!alone)
			{
				b.start();
				b.awaitUpgraded(name);
			}
			rounds();
			Pc answers = who.equals("the other PC") ? b : a;
			long profit = 4 * (2_000 - 20 - 1_000), each = 3_000 - 60 - 1_000;
			long held = 0, none = 0;
			String[] steps = {"sells 3", "ticks", "sells 2", "unticks", "sells 1", "ticks", "unticks"};
			for (String step : steps)
			{
				String msg = who + ": " + step + ", " + profit;
				if (step.startsWith("sells"))
				{
					int units = Integer.parseInt(step.substring(6));
					a.login(x, name);
					a.offer(x, 4151, false, units, 3_000);
					a.logout(x);
					long has = Math.min(units, held);
					held -= has;
					none += units - has;
					profit += has * each;
				}
				else
				{
					boolean ticks = step.equals("ticks");
					assertTrue(answers.rt.rebuild(x, MigrationMode.HYBRID, ticks
						? Collections.singletonMap(4151, new com.flippingutilities.v2.migration.MigrationBuild.CarryIn(6, Pool.FLIP))
						: Collections.singletonMap(4151, com.flippingutilities.v2.migration.MigrationBuild.CarryIn.NONE), null).join());
					if (ticks)
					{
						held = 6 - (profit - 4 * (2_000 - 20 - 1_000)) / each;
						long takes = Math.min(held, none);
						held -= takes;
						none -= takes;
						profit += takes * each;
					}
					else
					{
						held = 0;
					}
				}
				for (int i = 0; i < 3; i++)
				{
					rounds();
					rounds();
					for (Pc p : all)
					{
						String when = msg + ", " + p + (i == 0 ? "" : ", rebuilt") + NL;
						assertEquals(when + p.dumpItem(x, 4151), held, held(p, x));
						assertEquals(when + p.dumpItem(x, 4151), profit, totalOf(p, x));
						long[] missing = p.rt.snapshot().getUnresolved().get(x);
						assertEquals(when + "without a purchase", none, missing == null ? 0 : missing[0]);
					}
					if (!alone)
					{
						check(msg);
						sameOnANewPc(msg, a, x);
					}
					if (i < 2)
					{
						assertTrue(all.get(i % all.size()).rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
					}
				}
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * Two PCs upgraded the same file signed out, and only on one the player said to have the six units still that 1.x hadn't sold. They
	 * stay open on both, whichever synced first, and also when their purchase was deleted before that and is brought back.
	 */
	@Test
	public void whatOnePcStillHadStaysOpen() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		StringBuilder bad = new StringBuilder();
		for (String who : System.getProperty("who", "A,B,both").split(","))
		{
			for (String back : System.getProperty("back", "A,B,never deleted,never deleted; B synced first").split(","))
			{
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER), name = "Still" + folderSuffix, msg = who + " still had it, back on " + back;
				try
				{
					Pc a = pc("A"), b = pc("B");
					a.signedIn = b.signedIn = false;
					file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
					Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
					for (Pc p : Arrays.asList(a, b))
					{
						upgradedAs(p, x, name, MigrationMode.HYBRID);
						if (who.equals(p == a ? "A" : "B") || who.equals("both"))
						{
							assertTrue(p.rt.rebuild(x, MigrationMode.HYBRID, Collections.singletonMap(4151, new com.flippingutilities.v2.migration.MigrationBuild.CarryIn(6, Pool.FLIP)), null).join());
							assertEquals(6, held(p, x));
						}
						site.advance(60_000);
					}
					boolean deleted = !back.startsWith("never");
					if (deleted)
					{
						marked(a, x, "b1", true);
					}
					for (Pc p : back.endsWith("B synced first") ? Arrays.asList(b, a) : Arrays.asList(a, b))
					{
						p.stop();
						p.signedIn = true;
						p.restart();
						rounds();
						rounds();
					}
					if (deleted)
					{
						assertEquals(0, totalOf(b, x));
						back(back.equals("A") ? a : b, x, "b1");
						rounds();
						rounds();
					}
					// (when the site had it closed already, the account is calculated once more by itself)
					for (long until = System.nanoTime() + 20_000_000_000L; (held(a, x) != 6 || held(b, x) != 6) && System.nanoTime() < until; Thread.sleep(50))
					{
						site.advance(60_000);
						rounds();
					}
					long all = 4 * (2_000 - 20 - 1_000);
					for (int i = 0; i < 4; i++)
					{
						String when = i == 0 ? "" : ", rebuilt " + i;
						for (Pc p : Arrays.asList(a, b))
						{
							assertEquals(when + ", " + p + NL + p.dumpItem(x, 4151), 6, held(p, x));
							assertEquals(when + ", " + p, all, totalOf(p, x));
						}
						assertEquals(when, all, siteState().profit);
						check(msg + when);
						sameOnANewPc(msg + when, a, x);
						if (i < 3)
						{
							assertTrue((i == 1 ? b : a).rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
							rounds();
							rounds();
						}
					}
				}
				catch (AssertionError | Exception e)
				{
					bad.append(msg).append(": ").append(e).append(NL);
				}
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/** The wizard's answer about some items. @param has so many are still there; 0: not any more */
	private static void says(Pc p, String x, MigrationMode mode, int has, int... items)
	{
		Map<Integer, com.flippingutilities.v2.migration.MigrationBuild.CarryIn> answer = new TreeMap<>();
		for (int item : items)
		{
			answer.put(item, has == 0 ? com.flippingutilities.v2.migration.MigrationBuild.CarryIn.NONE
				: new com.flippingutilities.v2.migration.MigrationBuild.CarryIn(has, Pool.FLIP));
		}
		assertTrue(p.rt.rebuild(x, mode, answer, null).join());
	}

	/**
	 * What the player says on one PC to have still says nothing of the other items: the other PC's 1.x file can have some that this one's
	 * lacks, or the player answered there while the window was open here.
	 */
	@Test
	public void whatIsStillThereIsAnsweredByItem() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		for (boolean same : new boolean[]{false, true})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), name = "Items" + folderSuffix, msg = (same ? "equal files" : "a file without the whip") + ": ";
			Pc a = pc("A"), b = pc("B");
			String whip = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1),
				sword = offerOf("b2", 1333, true, 5, 5, 700, t, 2) + "," + offerOf("s2", 1333, false, 2, 2, 900, t + day, 2);
			file(a, name, x, "", 4151, whip, 1333, sword);
			if (same)
			{
				file(b, name, x, "", 4151, whip, 1333, sword);
			}
			else
			{
				file(b, name, x, "", 1333, sword);
			}
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			rounds();
			upgradedAs(b, x, name, MigrationMode.HYBRID);
			rounds();
			says(a, x, MigrationMode.HYBRID, 6, 4151);
			answeredIs(msg + "the whips on A", 6, x, a, b);
			says(b, x, MigrationMode.HYBRID, 0, 4151);
			answeredIs(msg + "no whips, said on B", 0, x, a, b);
			says(a, x, MigrationMode.HYBRID, 6, 4151);
			answeredIs(msg + "the whips on A again", 6, x, a, b);
			b.rt.review(x).join();
			b.await(name + ".json", s -> s.getPreview() != null);
			assertEquals("what the window has ticked", Collections.singletonMap(4151, Pool.FLIP), b.rt.statusOf(x).getPreview().getHeld());
			b.rt.cancelReview(x).join();
			says(b, x, MigrationMode.HYBRID, 3, 1333);
			answeredIs(msg + "the swords on B", 9, x, a, b);
			says(b, x, MigrationMode.HYBRID, 0, 1333);
			answeredIs(msg + "no swords any more", 6, x, a, b);
			says(a, x, MigrationMode.HYBRID, 3, 1333);
			answeredIs(msg + "the swords on A", 9, x, a, b);
			says(a, x, MigrationMode.HYBRID, 0, 4151, 1333);
			answeredIs(msg + "nothing any more", 0, x, a, b);
			startOver();
		}
		folderSuffix = suffix;
	}

	/** So much is in stock on every PC and by the site, also after each PC made the account again. */
	private void answeredIs(String msg, long held, String x, Pc... on) throws Exception
	{
		for (int i = 0; i <= on.length; i++)
		{
			rounds();
			rounds();
			for (Pc p : on)
			{
				assertEquals(msg + ", " + p + (i == 0 ? "" : ", rebuilt " + i) + NL + p.dumpItem(x, 4151) + p.dumpItem(x, 1333), held, held(p, x));
			}
			check(msg);
			if (i < on.length)
			{
				assertTrue(on[i].rt.rebuild(x, null, null, null).join());
			}
			else
			{
				sameOnANewPc(msg, on[0], x);
			}
		}
	}

	/**
	 * What is still there was said before anything of the account went up, so the site never had it closed, or afterwards. Taken back on
	 * either PC it is closed on both, also by the one whose upgrade was later than the one the site has.
	 */
	@Test
	public void notThereAnyMoreIsSaidOnEitherPc() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		StringBuilder bad = new StringBuilder();
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.FRESH})
		{
			for (String when : System.getProperty("when", mode == MigrationMode.HYBRID ? "A before the first sync,B before the first sync" : "A before the first sync,A").split(","))
			{
				for (boolean later : Boolean.getBoolean("both") ? new boolean[]{true, false} : new boolean[]{true})
				{
					folderSuffix = String.valueOf(folderRun++);
					String x = h(NEW_FOLDER), name = "Back" + folderSuffix, msg = mode + ", said on " + when + ", taken back on " + (later ? "B" : "A") + ": ";
					try
					{
						Pc a = pc("A"), b = pc("B");
						file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
						Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
						Pc says = when.startsWith("A") ? a : b;
						a.signedIn = b.signedIn = false;
						for (Pc p : Arrays.asList(a, b))
						{
							upgradedAs(p, x, name, mode);
							if (p == says && when.length() > 1)
							{
								says(p, x, mode, 6, 4151);
							}
							site.advance(60_000);
						}
						for (Pc p : Arrays.asList(a, b))
						{
							p.stop();
							p.signedIn = true;
							p.restart();
							rounds();
							rounds();
						}
						if (when.length() == 1)
						{
							says(says, x, mode, 6, 4151);
						}
						for (long until = System.nanoTime() + 20_000_000_000L; (held(a, x) != 6 || held(b, x) != 6) && System.nanoTime() < until; Thread.sleep(50))
						{
							site.advance(60_000);
							rounds();
						}
						answeredIs(msg + "there", 6, x, a, b);
						says(later ? b : a, x, mode, 0, 4151);
						answeredIs(msg + "not there", 0, x, a, b);
						says(later ? b : a, x, mode, 6, 4151);
						answeredIs(msg + "there again", 6, x, a, b);
						says(later ? a : b, x, mode, 0, 4151);
						answeredIs(msg + "not there again", 0, x, a, b);
					}
					catch (AssertionError e)
					{
						bad.append(msg).append(e.getMessage(), 0, Math.min(Integer.getInteger("chars", 300), e.getMessage().length())).append(NL);
						refusals.clear();
					}
					startOver();
				}
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * Both PCs said that six units are there before either had synced, and two are sold since: the one whose upgrade was later says that there
	 * are none any more. And a sale made without a connection, while the other PC says that the units are there: one of the two writes its result.
	 */
	@Test
	public void whatIsThereIsSaidOnBothPcs() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L, each = 2_000 - 20 - 1_000, live = 3_000 - 60 - 1_000;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.FRESH})
		{
			long before = mode == MigrationMode.HYBRID ? 4 * each : 0;
			for (String what : new String[]{"both said it before their first sync", "sold on A meanwhile", "sold on B meanwhile"})
			{
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER), name = "Both" + folderSuffix, msg = mode + ", " + what + ": ";
				Pc a = pc("A"), b = pc("B"), sells = what.contains("on B") ? b : a, says = sells == a ? b : a;
				file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
				Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
				boolean first = what.startsWith("both");
				a.signedIn = b.signedIn = !first;
				for (Pc p : Arrays.asList(a, b))
				{
					upgradedAs(p, x, name, mode);
					if (first)
					{
						says(p, x, mode, 6, 4151);
					}
					rounds();
					site.advance(60_000);
				}
				if (first)
				{
					for (Pc p : Arrays.asList(a, b))
					{
						p.stop();
						p.signedIn = true;
						p.restart();
						rounds();
						rounds();
					}
					answeredIs(msg + "there", 6, x, a, b);
				}
				else
				{
					sells.net.offline = true;
				}
				sells.login(x, name);
				sells.offer(x, 4151, false, 2, 3_000);
				sells.logout(x);
				if (!first)
				{
					site.advance(60_000);
					says(says, x, mode, 6, 4151);
					rounds();
					sells.net.offline = false;
				}
				site.advance(LEASE_OVER_MS);
				answeredIs(msg + "two sold", 4, x, a, b);
				assertEquals(msg + "two sold", before + 2 * live, siteState().profit);
				says(b, x, mode, 0, 4151);
				answeredIs(msg + "none there", 0, x, a, b);
				assertEquals(msg + "none there", before + 2 * live, siteState().profit);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * Six units are still there on both PCs. Two of them are used on one PC without a connection, and the player says on the other one that
	 * none are there, before or after that. Those two were there: what used them counts on every PC, and the other four are closed.
	 */
	@Test
	public void whatWasUsedWhileTheOtherPcClosedIt() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L, sold = 4 * (2_000 - 20 - 1_000);
		for (String what : new String[]{"sold", "sold afterwards", "lost", "in a recipe", "moved"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), z = h("8" + NEW_FOLDER + folderSuffix), name = "Used" + folderSuffix, msg = what + ": ";
			Pc a = pc("A"), b = pc("B");
			file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			rounds();
			upgradedAs(b, x, name, MigrationMode.HYBRID);
			rounds();
			if (what.equals("moved"))
			{
				a.login(z, "Other " + folderSuffix);
				awaitTrue("opened", () -> a.rt.upgraded(z));
				a.logout(z);
				rounds();
				b.login(z, "Other " + folderSuffix);
				awaitTrue("opened", () -> b.rt.upgraded(z));
				b.logout(z);
				rounds();
			}
			says(a, x, MigrationMode.HYBRID, 6, 4151);
			answeredIs(msg + "there", 6, x, a, b);
			a.net.offline = true;
			if (what.endsWith("afterwards"))
			{
				says(b, x, MigrationMode.HYBRID, 0, 4151);
				rounds();
			}
			long profit = sold;
			if (what.startsWith("sold"))
			{
				a.login(x, name);
				a.offer(x, 4151, false, 2, 3_000);
				a.logout(x);
				profit += 2 * (3_000 - 60 - 1_000);
			}
			else if (what.equals("in a recipe"))
			{
				a.login(x, name);
				a.offer(x, 4163, false, 1, 9_000);
				a.logout(x);
				a.rt.engine().apply(x, decision(x, DecisionOp.RECIPE).ref("f:" + a.lastTrade + ":0").from(0L).to(1L).ref("f:" + a.lastTrade + ":0")
					.refs(Collections.singletonList("f:b1:0")).tree(com.flippingutilities.v2.model.RecipeNode.builder().itemId(4163).qty(1).otherCost(0)
					.child(com.flippingutilities.v2.model.RecipeNode.builder().itemId(4151).qty(2).leg(0).build()).build()).build(), 4163, 4151).join();
				profit += 9_000 - 180 - 2_000;
			}
			else
			{
				DecisionRecord.DecisionRecordBuilder d = decision(x, what.equals("lost") ? DecisionOp.WRITEOFF : DecisionOp.TRANSFER).ref("f:b1:0").from(8L).to(10L);
				a.rt.engine().apply(x, (what.equals("lost") ? d.writeoffMode(com.flippingutilities.v2.model.WriteoffMode.LOSS).reason("gone")
					: d.toAccount(z).madeAt(site.now())).build(), 4151).join();
				profit -= what.equals("lost") ? 2_000 : 0;
			}
			assertEquals(msg + "used", 4, held(a, x));
			if (!what.endsWith("afterwards"))
			{
				site.advance(1_000);
				says(b, x, MigrationMode.HYBRID, 0, 4151);
				rounds();
			}
			a.net.offline = false;
			answeredIs(msg + "not there", 0, x, a, b);
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(msg + p + NL + p.dumpItem(x, 4151), profit, totalOf(p, x));
				assertEquals(msg + p, what.equals("moved") ? 2 : 0, held(p, z));
				long[] missing = p.rt.snapshot().getUnresolved().get(x);
				assertEquals(msg + p + " without a purchase", 0, missing == null ? 0 : missing[0]);
			}
			assertEquals(msg, profit, siteState().profit);
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * The player said what is left of the account's old stock, claimed a file for it, and said what is left of that one's. The undo takes the
	 * second answer with the file and leaves the first, on both PCs. What nobody answered stays closed, also for the right account.
	 */
	@Test
	public void whatIsStillThereWhenAFileIsGivenBack() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		for (boolean sameItem : new boolean[]{false, true})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER), y = h("8" + NEW_FOLDER + folderSuffix), name = "Own" + folderSuffix, msg = sameItem ? "the same item: " : "";
			int other = sameItem ? 4151 : 1333;
			Pc a = pc("A"), b = pc("B");
			file(a, "Old", x, "", other, offerOf("o1", other, true, 8, 8, 700, t + 2 * day, 1) + "," + offerOf("o2", other, false, 3, 3, 900, t + 3 * day, 2));
			Path old = a.root.resolve("Old.json");
			Files.write(old, new String(Files.readAllBytes(old), StandardCharsets.UTF_8).replaceAll("\"accountId\":\"[^\"]*\",", "").getBytes(StandardCharsets.UTF_8));
			file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1),
				561, offerOf("b2", 561, true, 9, 9, 100, t, 2));
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			upgradedAs(a, x, name, MigrationMode.HYBRID);
			rounds();
			upgradedAs(b, x, name, MigrationMode.HYBRID);
			rounds();
			says(a, x, MigrationMode.HYBRID, 6, 4151);
			answeredIs(msg + "its own", 6, x, a, b);
			long profit = totalOf(a, x);
			a.rt.claim("Old.json", x, name).join();
			answeredIs(msg + "claimed", 6, x, a, b);
			says(a, x, MigrationMode.HYBRID, sameItem ? 11 : 5, other);
			answeredIs(msg + "the file's too", 11, x, a, b);
			a.rt.unclaim(x).join();
			later();
			answeredIs(msg + "given back", 6, x, a, b);
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(msg + p, profit, totalOf(p, x));
				assertEquals(msg + p, Collections.singleton("b1"), StillHeld.notes(p.rt.read(() ->
				{
					List<LedgerRecord> all = new ArrayList<>();
					p.rt.profile().account(x).loadAll(e -> all.add(e.getRecord()));
					return all;
				}).join()).stream().map(d -> Refs.id(d.getRefs().get(0))).collect(java.util.stream.Collectors.toSet()));
			}
			a.rt.claim("Old.json", x, name).join();
			answeredIs(msg + "claimed again", 6, x, a, b);
			says(a, x, MigrationMode.HYBRID, sameItem ? 11 : 5, other);
			answeredIs(msg + "said again", 11, x, a, b);
			says(a, x, MigrationMode.HYBRID, 0, other);
			answeredIs(msg + "not there", sameItem ? 0 : 6, x, a, b);
			says(b, x, MigrationMode.HYBRID, 6, 4151);
			a.rt.unclaim(x).join();
			later();
			a.login(y, "Right");
			a.logout(y);
			a.rt.claim("Old.json", y, "Right").join();
			later();
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(msg + p, 3 * (900 - 9 - 700), totalOf(p, y));
			}
			check(msg);
			startOver();
		}
		folderSuffix = suffix;
	}

	/** The upgrade had closed six units of a purchase that is deleted now: a rebuild closes them again, and nothing of that goes up each time. */
	@Test
	public void aClosingThatEndedIsOnTheSiteOnce() throws Exception
	{
		long day = 86_400_000L, t = 1_690_000_000_000L;
		String x = h(NEW_FOLDER), name = "Once";
		Pc a = pc("A");
		file(a, name, x, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf("s1", 4151, false, 4, 4, 2_000, t + day, 1));
		upgradedAs(a, x, name, MigrationMode.HYBRID);
		rounds();
		long all = totalOf(a, x);
		marked(a, x, "b1", true);
		rounds();
		int results = siteState().live.size() + siteState().voided.size();
		for (int i = 1; i <= 3; i++)
		{
			assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
			rounds();
			rounds();
			check("rebuilt " + i);
			assertEquals("rebuilt " + i, results, siteState().live.size() + siteState().voided.size());
			assertEquals(0, totalOf(a, x));
		}
		back(a, x, "b1");
		for (int i = 1; i <= 2; i++)
		{
			rounds();
			rounds();
			check("back " + i);
			assertEquals(all, totalOf(a, x));
			assertEquals(all, siteState().profit);
			assertEquals(a.dumpItem(x, 4151), 0, held(a, x));
			sameOnANewPc("back " + i, a, x);
			assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
		}
	}

	/**
	 * The same, and the ingredient is sold in 2.0 while the recipe's sale is gone, or before that. The recipe takes its units back, and the
	 * later sale is asked about. On the site the other result is gone first: it refuses a recipe whose units are taken.
	 */
	@Test
	public void aRecipeOf1xIsBackAndItsIngredientWasSold() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		StringBuilder bad = new StringBuilder();
		for (String sold : new String[]{"before", "meanwhile", "one of two", "on the other PC", "on the other PC, offline"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String msg = sold + ": ";
			try
			{
				String x = h(NEW_FOLDER), name = "Sold" + folderSuffix;
				Pc a = pc("A"), b = pc("B");
				file(a, name, x, recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, t, 3),
					4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
				b.seedEmpty(name, x);
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				b.start();
				b.awaitUpgraded(name);
				rounds();
				long all = totalOf(a, x);
				Pc p = sold.startsWith("on") && !sold.startsWith("one") ? b : a;
				int units = sold.startsWith("one") ? 1 : 2;
				if (sold.equals("before"))
				{
					sold(p, x, name, units);
					rounds();
				}
				for (int i = 0; i < 2; i++)
				{
					marked(a, x, "m1", true);
					rounds();
					p.net.offline = sold.endsWith("offline");
					if (i == 0 && !sold.equals("before"))
					{
						sold(p, x, name, units);
						rounds();
					}
					back(a, x, "m1");
					rounds();
					p.net.offline = false;
					rounds();
					rounds();
					assertEquals(msg + "back", all, totalOf(a, x));
					assertEquals(msg + "back, PC B", all, totalOf(b, x));
					assertEquals(msg + "back, the site", all, siteState().profit);
					assertTrue(msg + asked(a, x, null), asked(a, x, null).endsWith(" " + units + ", ") && asked(a, x, null).startsWith("missing-buy:4161:"));
					check(msg + "back");
					sameOnANewPc(msg + "back", a, x);
				}
				synchronized (refusals)
				{
					assertTrue(msg + refusals, refusals.stream().noneMatch(r -> r.contains("OVER_ALLOCATED")));
				}
			}
			catch (AssertionError e)
			{
				bad.append(msg).append(e.getMessage(), 0, Math.min(1_500, e.getMessage().length())).append(NL);
				refusals.clear();
			}
			startOver();
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * The same around a rebuild and the first sync, where the 1.x result that ended is refused, wasn't sent, or is made once more. The
	 * purchase the upgrade closed along with it is closed again when it is back.
	 */
	@Test
	public void aRecipeOf1xIsBackAfterARebuildOrTheFirstSync() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L, t = 1_690_000_000_000L;
		StringBuilder bad = new StringBuilder();
		for (String when : new String[]{"sold and rebuilt", "the 2.0 way in between", "two PCs with one file", "two PCs, synced while it was gone",
			"deleted before the first sync"})
		{
			for (String id : new String[]{"m1", "p1"})
			{
				boolean two = when.startsWith("two"), synced = !two && !when.startsWith("deleted"), sells = when.startsWith("sold") && id.equals("m1");
				folderSuffix = String.valueOf(folderRun++);
				String msg = when + ", " + id + ": ";
				try
				{
					String x = h(NEW_FOLDER), name = "Around" + folderSuffix;
					Pc a = pc("A"), b = pc("B");
					a.signedIn = b.signedIn = synced;
					file(a, name, x, recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, t, 3),
						4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
					if (two)
					{
						Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
						upgradedAs(b, x, name, MigrationMode.HYBRID);
						site.advance(60_000); // (two PCs don't upgrade in the same millisecond)
					}
					upgradedAs(a, x, name, MigrationMode.HYBRID);
					if (synced)
					{
						b.seedEmpty(name, x);
						b.start();
						b.awaitUpgraded(name);
					}
					rounds();
					long all = totalOf(a, x), held = held(a, x);
					marked(a, x, id, true);
					rounds();
					if (sells)
					{
						sold(a, x, name, 2);
						rounds();
					}
					long gone = totalOf(a, x);
					assertEquals(msg + "deleted", sells ? 2 * (1_500 - 30 - 1_000) : 0, gone);
					if (when.startsWith("deleted"))
					{
						signsIn(a);
					}
					if (when.endsWith("gone"))
					{
						signsIn(a);
						signsIn(b); // (its own 1.x result has no void here, and isn't sent)
						assertEquals(msg + "PC B", 0, totalOf(b, x));
						assertEquals(msg + "the site", 0, siteState().profit);
						check(msg + "deleted");
					}
					if (synced)
					{
						assertTrue(a.rt.rebuild(x, sells ? MigrationMode.HYBRID : MigrationMode.RECALC, null, null).join());
						rounds();
						assertEquals(msg + "deleted and rebuilt", gone, totalOf(a, x));
						assertEquals(msg + "deleted and rebuilt, the site", gone, siteState().profit);
					}
					Pc p = synced || when.endsWith("gone") ? b : a;
					back(p, x, id).run();
					rounds();
					assertEquals(msg + "back, and undone", gone, totalOf(p, x));
					back(p, x, id);
					if (when.endsWith("file"))
					{
						signsIn(a);
						signsIn(b);
					}
					rounds();
					rounds();
					for (int i = 0; i < 2; i++)
					{
						String now = msg + (i == 0 ? "back" : "back and rebuilt");
						assertEquals(now, all, totalOf(a, x));
						assertEquals(now + ", stock", held, held(a, x));
						assertEquals(now + ", the site", all, siteState().profit);
						assertEquals(now, sells, asked(a, x, null).length() > 0);
						if (synced || two)
						{
							assertEquals(now + ", PC B", all, totalOf(b, x));
						}
						check(now);
						sameOnANewPc(now, a, x);
						assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
						rounds();
						rounds();
					}
					// "Not a recipe": it stays apart, though a rebuild finds it in the 1.x file
					List<LedgerRecord> apart = new ArrayList<>();
					for (com.flippingutilities.v2.ledger.StoredRecord s : a.rt.engine().itemHistory(x, 4163).join().getFacts())
					{
						if (s.getRecord() instanceof DecisionRecord && ((DecisionRecord) s.getRecord()).getOp() == DecisionOp.RECIPE
							&& ((DecisionRecord) s.getRecord()).getOrigin() == Origin.USER)
						{
							site.advance(60_000);
							apart.clear();
							apart.add(((DecisionRecord) s.getRecord()).toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build());
						}
					}
					a.rt.engine().append(x, apart).join();
					rounds();
					long left = totalOf(a, x);
					assertEquals(msg + "taken apart", sells ? 2 * (1_500 - 30 - 1_000) : 0, left);
					assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
					rounds();
					rounds();
					assertEquals(msg + "taken apart and rebuilt", left, totalOf(a, x));
					assertEquals(msg + "taken apart and rebuilt, the site", left, siteState().profit);
					check(msg + "taken apart");
					synchronized (refusals)
					{
						assertEquals(msg, Collections.emptyList(), new ArrayList<>(refusals));
					}
				}
				catch (AssertionError e)
				{
					bad.append(msg).append(e.getMessage(), 0, Math.min(1_500, e.getMessage().length())).append(NL);
					refusals.clear();
				}
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/** Part of the sale has a recipe choice the player made in "The 2.0 way": that one stays, and the flip that is back has the rest. */
	@Test
	public void aRecipeOf1xIsBackNextToThePlayersOwnChoice() throws Exception
	{
		long day = 86_400_000L, t = 1_690_000_000_000L;
		String x = h(NEW_FOLDER), name = "Own";
		Pc a = pc("A");
		a.signedIn = false;
		file(a, name, x, recipeOf(t + 3 * day, "p1", 4161, "m1", 4163), 4161, offerOf("p1", 4161, true, 5, 5, 1_000, t, 3),
			4163, offerOf("m1", 4163, false, 2, 2, 9_000, t + 2 * day, 4));
		upgradedAs(a, x, name, MigrationMode.HYBRID);
		long all = totalOf(a, x);
		assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		site.advance(60_000);
		a.rt.engine().append(x, Collections.singletonList(DecisionRecord.builder().id("mine").account(x).type(DecisionType.EDIT).op(DecisionOp.RECIPE)
			.ref("f:m1:0").from(0L).to(1L).refs(Collections.singletonList("f:p1:0")).tree(RecipeNode.builder().itemId(4163).qty(1).otherCost(500)
				.child(RecipeNode.builder().itemId(4161).qty(1).leg(0).build()).build()).pinned(true).madeAt(site.now()).modifiedAt(site.now())
			.origin(Origin.USER).build())).join();
		assertTrue(a.rt.rebuild(x, MigrationMode.HYBRID, null, null).join());
		rounds();
		assertEquals("1.x's figures", all, totalOf(a, x));
		marked(a, x, "m1", true);
		rounds();
		assertEquals("deleted", 0, totalOf(a, x));
		back(a, x, "m1");
		rounds();
		assertEquals("back", all - 500, totalOf(a, x));
		assertEquals("back", 0, held(a, x));
		signsIn(a);
		assertEquals("the site", all - 500, siteState().profit);
		check("back");
		sameOnANewPc("back", a, x);
	}

	private void signsIn(Pc p) throws Exception
	{
		p.stop();
		p.signedIn = true;
		p.restart();
		rounds();
		rounds();
	}

	private void sold(Pc p, String x, String name, int units) throws Exception
	{
		p.login(x, name);
		p.offer(x, 4161, false, units, 1_500);
		p.logout(x);
	}

	/** "Bring it back" in the item's history. */
	private Runnable back(Pc p, String x, String id) throws Exception
	{
		site.advance(60_000);
		int item = p.trades(x).stream().filter(o -> o.getId().equals(id)).findFirst().get().getItemId();
		com.flippingutilities.v2.ui.model.ActionResult r = new TradeEdits(() -> p.rt, () -> java.time.ZoneOffset.UTC).bringBack(item, TradeEdits.DELETED + x + ":" + id);
		assertTrue(String.valueOf(r.getMessage()), r.isOk());
		return r.getUndo();
	}

	/** Deletes a trade that has a result of 1.x, as 1.x and the site do, or takes the mark off, as the site's editor does. */
	private void marked(Pc p, String x, String id, boolean deleted) throws Exception
	{
		site.advance(60_000);
		TradeRecord t = p.trades(x).stream().filter(o -> o.getId().equals(id)).findFirst().get();
		p.rt.engine().append(x, Collections.singletonList(t.toBuilder().deleted(deleted).modifiedAt(site.now()).build())).join();
	}

	/**
	 * 1.x saved a purchase days after the upgrade that is older than it. 1.x's results from before the upgrade don't change by it, whatever
	 * the account is calculated as in between, and it stays in stock. A file taken over that has it too counted it, and still does.
	 */
	@Test
	public void aLatePurchaseLeaves1xResultsAlone() throws Exception
	{
		String suffix = folderSuffix;
		long day = 86_400_000L;
		StringBuilder bad = new StringBuilder();
		for (boolean synced : new boolean[]{false, true})
		{
			for (String old : new String[]{"", "takes over a file", "takes over a file that has it"})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = (synced ? "synced" : "never synced") + ", " + old + ": ";
				String x = h(NEW_FOLDER), name = "Late" + folderSuffix, before = "Old" + folderSuffix, id = folderSuffix + "-";
				Pc a = pc("A");
				a.signedIn = synced;
				long t = site.now() - 10 * day;
				String offers = offerOf(id + "b1", 4151, true, 10, 10, 1_000, t, 1) + "," + offerOf(id + "b2", 4151, true, 10, 10, 2_000, t + 2 * day, 1) + ","
					+ offerOf(id + "s1", 4151, false, 30, 30, 3_000, t + 3 * day, 1);
				String late = offerOf(id + "late", 4151, true, 10, 10, 1_500, t + day, 2);
				file(a, name, x, "", 4151, offers);
				upgradedAs(a, x, name, MigrationMode.HYBRID);
				rounds();
				site.advance(2 * day);
				file(a, name, x, "", 4151, offers + "," + late);
				a.rt.checkV1Soon();
				awaitTrue("the purchase came", () -> held(a, x) == 10);
				rounds();
				long all = 20 * (3_000 - 60) - 10 * 1_000 - 10 * 2_000;
				long held = 10;
				if (synced)
				{
					check(msg);
				}
				if (!old.isEmpty())
				{
					boolean has = old.endsWith("it");
					file(a, before, x, "", 4151, offerOf(id + "o1", 4151, true, 5, 5, 1_000, t - 10 * day, 1) + "," + (has ? late + "," : "")
						+ offerOf(id + "o2", 4151, false, 12, 12, 3_000, t + 3 * day, 1));
					Path f = a.root.resolve(before + ".json");
					Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace(",\"accountId\":\"" + x + "\"", "").getBytes(StandardCharsets.UTF_8));
					a.stop();
					a.restart();
					awaitTrue("offered", () -> a.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
					a.rt.claim(before + ".json", x).join();
					rounds();
					all += (has ? 12 : 5) * (3_000 - 60) - 5 * 1_000 - (has ? 7 * 1_500 : 0);
					held -= has ? 7 : 0;
				}
				for (MigrationMode mode : new MigrationMode[]{null, MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID, MigrationMode.HYBRID})
				{
					// (the site's way stands while the account is on it)
					if (mode != null && (!synced || mode == MigrationMode.HYBRID))
					{
						assertTrue(a.rt.rebuild(x, mode, null, null).join());
						rounds();
					}
					if (mode != MigrationMode.RECALC && (totalOf(a, x) != all || held(a, x) != held))
					{
						bad.append(msg).append(mode).append(' ').append(totalOf(a, x)).append(" not ").append(all).append(", held ").append(held(a, x)).append(" not ")
							.append(held).append(NL);
					}
				}
				a.stop();
				a.signedIn = true;
				a.restart();
				rounds();
				rounds();
				check(msg + "synced");
				if (siteState().profit != all)
				{
					bad.append(msg).append("the site ").append(siteState().profit).append(" not ").append(all).append(NL);
				}
				sameOnANewPc(msg, a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
		assertEquals("", bad.toString());
	}

	/**
	 * The first PC's file has purchases and no sale, so its upgrade has no 1.x result to send. The second PC's copy has a sale from before
	 * that upgrade: it counts when the account keeps 1.x's figures, and doesn't when it starts at zero.
	 */
	@Test
	public void aFirstPcWithoutASale() throws Exception
	{
		String suffix = folderSuffix;
		long t = 1_690_000_000_000L;
		for (MigrationMode first : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.FRESH})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER);
			String name = "Kept" + folderSuffix;
			Pc a = pc("A"), b = pc("B");
			String buy = offerOf("b1", 4151, true, 10, 10, 1_000, t, 1);
			file(a, name, x, "", 4151, buy);
			file(b, name, x, "", 4151, buy + "," + offerOf("s1", 4151, false, 10, 10, 2_000, t + 86_400_000L, 1));
			upgradedAs(a, x, name, first);
			rounds();
			site.advance(86_400_000L);
			upgradedAs(b, x, name, MigrationMode.HYBRID);
			rounds();
			check(first.toString());
			assertEquals(first.toString(), first == MigrationMode.HYBRID ? 10 * (2_000 - 20 - 1_000) : 0, siteState().profit);
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(first, p.rt.statusOf(x).getMode());
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/** With sync off the player may choose another way. The site's stands once sync is on again: its results stay, and no others come. */
	@Test
	public void anotherWayWhileSyncWasOff() throws Exception
	{
		String suffix = folderSuffix;
		int n = 0;
		for (MigrationMode first : MigrationMode.values())
		{
			for (MigrationMode then : MigrationMode.values())
			{
				String msg = first + ", then " + then;
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				Pc a = pc("A");
				String name = a.seedFuzz(71_000 + n++, 60, x);
				upgradedAs(a, x, name, first);
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				rounds();
				State was = siteState();
				a.stop();
				a.signedIn = false;
				a.restart();
				assertTrue(a.rt.rebuild(x, then, null, null).join());
				a.stop();
				a.signedIn = true;
				java.util.concurrent.atomic.AtomicInteger rebuilds = new java.util.concurrent.atomic.AtomicInteger();
				a.restart();
				a.rt.beforeRebuildDoneForTest = hash -> rebuilds.incrementAndGet();
				rounds();
				assertEquals(msg + ", calculated by itself", 0, rebuilds.get()); // (the site has every sale)
				same(msg, was);
				assertEquals(msg, was.profit, siteState().profit);
				assertEquals(msg, first, a.rt.statusOf(x).getMode());
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * A file from before offers had ids. A 1.x client gives them random ones when it loads it, and saves those: they are the same trades,
	 * when 2.0 reads the file and in a rebuild.
	 */
	@Test
	public void oneXGaveTheOffersIdsAfterTheUpgrade() throws Exception
	{
		int n = 0;
		// (the last history has offers twice under one id, and 1.x's results count both)
		long[] seeds = {98, 99, 326_107_356};
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			String msg = mode + ", history " + n + ": ";
			Pc a = pc("A");
			String x = h(String.valueOf(8030 + n));
			String name = a.seedFuzz(seeds[n++], 100, x);
			Path file = a.root.resolve(name + ".json");
			String of1x = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
			for (String later : V1ClientSim.RELEASED_UNKNOWN_OFFER_FIELDS)
			{
				of1x = of1x.replaceAll("\"" + later + "\":[^,}]*,?", "").replace(",}", "}"); // such a file never had them
			}
			Files.write(file, of1x.getBytes(StandardCharsets.UTF_8));
			upgradedAs(a, x, name, mode);
			a.login(x, name);
			a.flip(x, 561, 10, 119, 127);
			a.logout(x);
			rounds();
			check(msg + "synced");
			State was = siteState();
			assertTrue(msg + "without ids", was.fills.keySet().stream().anyMatch(id -> id.startsWith("v1-")));
			site.advance(3_600_000L);
			V1ClientSim old = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, a.root, GSON);
			old.login(name);
			old.logout();
			String saved = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
			assertFalse(msg + "1.x saved its own ids", saved.contains("\"v1-"));
			a.rt.checkV1Soon();
			a.rt.syncNow().join();
			settle();
			same(msg + "saved by 1.x", was);
			assertTrue(msg, a.rt.rebuild(x, mode, null, null).join());
			settle();
			same(msg + "rebuilt", was);
			a.login(x, name);
			a.flip(x, 561, 10, 119, 127);
			settle();
			check(msg + "played");
			sameOnANewPc(msg + "a new PC", a, x);
			startOver();
		}
	}

	/**
	 * An account takes over an old file after its own 1.x file got 2.0's trades, whose prices 1.x can't keep and whose parts it has at one
	 * time. They stay as 2.0 recorded them, after the claim and rebuilds, here, on the other PC and on the site, which takes each only once.
	 */
	@Test
	public void aClaimKeepsWhat2Recorded() throws Exception
	{
		int n = 0;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			for (boolean synced : new boolean[]{true, false})
			{
				String msg = mode + (synced ? ", synced: " : ", never synced: ");
				Pc a = pc("A"), b = pc("B");
				String x = h(String.valueOf(8_860 + n)), name = a.seedFuzz(700 + n++, 30, x), before = "Before" + n;
				a.signedIn = b.signedIn = synced;
				upgradedAs(a, x, name, mode);
				if (synced)
				{
					b.seedEmpty(name, x);
					b.start();
					b.awaitUpgraded(name);
				}
				a.login(x, name);
				a.uneven(x, 20997, true, 3, 0, 301);
				// a sale goes on after the purchase that its later units are of
				long at = site.now();
				TradeRecord sale = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(20997).buy(false).slot(7).offerPrice(125L).totalQty(8)
					.filledQty(3).spent(391).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
				a.rt.observe(x, sale, at, at, Quality.LIVE).join();
				site.advanceQuietly(60_000);
				a.uneven(x, 20997, true, 7, 2, 712);
				site.advanceQuietly(60_000);
				a.rt.observe(x, sale.toBuilder().filledQty(8).spent(1_043).state(TradeState.COMPLETE).updatedAt(site.now()).build(), site.now(), site.now(), Quality.LIVE).join();
				a.uneven(x, 20997, false, 2, 1, 263);
				a.logout(x);
				rounds();
				assertEquals(msg, 1, a.rt.writeV1Copy(x).join().getWritten());
				in1x(a, name, old ->
				{
				});
				a.rt.checkV1Soon();
				rounds();
				check(msg + "before");
				long all = totalOf(a, x) + 10 * (3_500 - 35 - 3_000), held = held(a, x), t = 1_690_000_000_000L;
				Map<String, String> fills = fillsOf(a, x);
				file(a, before, x, "", 2434, offerOf("old-b" + n, 2434, true, 10, 10, 3_000, t, 2) + "," + offerOf("old-s" + n, 2434, false, 10, 10, 3_500, t + 86_400_000L, 2));
				Path f = a.root.resolve(before + ".json");
				Files.write(f, new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace(",\"accountId\":\"" + x + "\"", "").getBytes(StandardCharsets.UTF_8));
				a.stop();
				a.restart();
				awaitTrue(msg + "offered", () -> a.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
				a.rt.claim(before + ".json", x).join();
				for (int i = 0; i < 3; i++)
				{
					rounds();
					String when = msg + (i == 0 ? "claimed" : "rebuilt");
					Map<String, String> now = fillsOf(a, x);
					now.keySet().removeIf(k -> k.contains("old-"));
					assertEquals(when, fills, now);
					assertEquals(when, Collections.emptyList(), new ArrayList<>(refusals));
					if (mode == MigrationMode.HYBRID) // (the 2.0 way can give the old file's purchases to the account's own sales)
					{
						assertEquals(when, held, held(a, x));
						assertEquals(when, all, totalOf(a, x));
					}
					if (synced)
					{
						check(when);
						assertEquals(when + ", the site", totalOf(a, x), siteState().profit);
						assertEquals(when + ", the other PC", totalOf(a, x), totalOf(b, x));
					}
					assertTrue(when, a.rt.rebuild(x, mode, null, null).join());
				}
				rounds();
				startOver();
			}
		}
	}

	/**
	 * A released 1.x saves an average price without its fraction. A rebuild after a session in it changes no price 2.0 knows exactly: of its own
	 * trades, which it wrote into the file or 1.x found finished in their GE slots, and of the file's from before the upgrade. The site refused
	 * the other price, and with it the results made of those trades, which went off every PC.
	 */
	@Test
	public void aRebuildKeepsThePrices1xDropped() throws Exception
	{
		int n = 0;
		for (String how : new String[]{"2.0 wrote them into the file", "2.0 wrote them, and 1.x didn't run", "1.x found them in the slots"})
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				for (String kind : how.endsWith("run") ? new String[]{"synced"} : new String[]{"synced", "synced, exact prices in the file", "never synced"})
				{
					String msg = how + ", " + mode + ", " + kind;
					boolean synced = !kind.startsWith("never");
					Pc a = pc("A"), b = pc("B");
					String x = h(String.valueOf(8060 + n));
					String name = a.seedFuzz(120 + n++, 60, x);
					Path file = a.root.resolve(name + ".json");
					if (!kind.contains("exact"))
					{
						String of1x = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
						for (String later : V1ClientSim.RELEASED_UNKNOWN_OFFER_FIELDS)
						{
							of1x = of1x.replaceAll("\"" + later + "\":[^,}]*,?", "").replace(",}", "}");
						}
						Files.write(file, of1x.getBytes(StandardCharsets.UTF_8));
						giveIds(a, name);
					}
					boolean found = how.startsWith("1.x");
					if (found)
					{
						// it notes what a slot holds at a login, and records what is another one at the next
						in1x(a, name, old ->
						{
							for (int slot = 0; slot < 4; slot++)
							{
								old.changed(slot, finished(TradeRecord.builder().itemId(1_000 + slot).buy(true).offerPrice(5L).totalQty(1).filledQty(1).spent(5).build()), site.now(), true);
							}
						});
						// (it drops whose file it is, which says here who upgrades it)
						JsonObject saved = new JsonParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
						saved.addProperty("accountId", x);
						Files.write(file, saved.toString().getBytes(StandardCharsets.UTF_8));
					}
					a.signedIn = synced;
					upgradedAs(a, x, name, mode);
					if (synced)
					{
						b.seedEmpty(name, x);
						b.start();
						b.awaitUpgraded(name);
					}
					long played = site.now();
					a.login(x, name);
					a.uneven(x, 561, true, 7, 0, 843);
					a.uneven(x, 561, false, 7, 0, 919);
					a.uneven(x, 4151, true, 9, 4, 9_005);
					a.uneven(x, 4151, false, 8, 5, 9_907);
					a.logout(x);
					rounds();
					check(msg);
					State was = synced ? siteState() : null;
					long profit = totalOf(a, x), held = held(a, x);
					Map<String, String> fills = fillsOf(a, x);
					site.advance(3_600_000L);
					if (found)
					{
						List<TradeRecord> own = a.trades(x).stream().filter(t -> t.getUpdatedAt() >= played).collect(java.util.stream.Collectors.toList());
						assertEquals(msg, 4, own.size());
						in1x(a, name, old -> own.forEach(t -> assertTrue(msg, old.changed(t.getSlot(), finished(t), site.now(), true))));
					}
					else
					{
						assertEquals(msg, 1, a.rt.writeV1Copy(x).join().getWritten());
						if (!how.endsWith("run"))
						{
							in1x(a, name, old ->
							{
							});
						}
					}
					a.rt.checkV1Soon();
					rounds();
					assertEquals(msg + ": they are the same trades", held, held(a, x));
					for (int i = 0; i < 2; i++)
					{
						site.advance(3_600_000L);
						assertTrue(msg, a.rt.rebuild(x, mode, null, null).join());
						rounds();
						assertEquals(msg, fills, fillsOf(a, x));
						assertEquals(msg, held, held(a, x));
						assertEquals(msg, profit, totalOf(a, x));
						assertEquals(msg, Collections.emptyList(), new ArrayList<>(refusals));
						if (synced)
						{
							check(msg + ", rebuilt");
							same(msg + ", rebuilt", was);
							assertEquals(msg + ", the other PC", profit, totalOf(b, x));
						}
					}
					if (synced)
					{
						sameOnANewPc(msg + ", a new PC", a, x);
					}
					startOver();
				}
			}
		}
	}

	/** A session of a released 1.x client on this PC. */
	private static void in1x(Pc p, String name, java.util.function.Consumer<V1ClientSim> session)
	{
		V1ClientSim old = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, p.root, GSON);
		old.login(name);
		session.accept(old);
		old.logout();
	}

	private static GameSim.Order finished(TradeRecord t)
	{
		GameSim.Order o = new GameSim.Order(t.getItemId(), t.isBuy(), (int) t.getTotalQty(), t.getOfferPrice().intValue());
		o.filled = (int) t.getFilledQty();
		o.spent = t.getSpent();
		o.state = t.isBuy() ? net.runelite.api.GrandExchangeOfferState.BOUGHT : net.runelite.api.GrandExchangeOfferState.SOLD;
		return o;
	}

	/** By order and number: units and gp. */
	private static Map<String, String> fillsOf(Pc p, String x)
	{
		return p.rt.read(() ->
		{
			Map<String, String> out = new TreeMap<>();
			Set<Long> dead = p.rt.ledgerStore().dead(x);
			p.rt.accountRuntime(x).store.loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && !dead.contains(e.getPosition()))
				{
					FillRecord f = (FillRecord) e.getRecord();
					out.put(f.ref(), f.getQty() + " for " + f.getSpent());
				}
			});
			return out;
		}).join();
	}

	/** A few minutes: whoever has results that wait gets the lease, and sends them. */
	private void rounds() throws Exception
	{
		for (int i = 0; i < 4; i++)
		{
			site.advance(70_000);
			settle();
		}
	}

	private void same(String when, State was) throws Exception
	{
		check(when);
		State is = siteState();
		assertEquals(when, was.fills, is.fills);
		assertEquals(when, "", mapDiff(was.liveJson, is.liveJson));
	}

	/** What 2.0 matched gets new ids when it is calculated again; 1.x's results keep theirs. */
	private static String content(Map<String, String> results)
	{
		return results.values().stream().map(r -> r.contains("\"m\":\"v2\"") ? r.replaceFirst("\"i\":\"[^\"]*\",", "") : r).sorted()
			.collect(java.util.stream.Collectors.joining(NL));
	}

	private static String mapDiff(Map<String, String> was, Map<String, String> is)
	{
		return lineDiff(content(was), content(is));
	}

	/** Upgraded without the site, in this way; then synced. */
	private void upgradedAs(Pc p, String x, String name, MigrationMode mode) throws Exception
	{
		p.net.offline = true;
		p.start();
		p.awaitUpgraded(name);
		if (p.rt.statusOf(x).getMode() != mode)
		{
			assertTrue(p.rt.rebuild(x, mode, null, null).join());
		}
		p.net.offline = false;
		settle();
	}

	/** An id for every offer of the file that has none. */
	private static void giveIds(Pc p, String name) throws Exception
	{
		Path f = p.root.resolve(name + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		o.getAsJsonArray("trades").forEach(t -> t.getAsJsonObject().getAsJsonObject("h").getAsJsonArray("sO").forEach(e ->
		{
			if (!e.getAsJsonObject().has("uuid"))
			{
				e.getAsJsonObject().addProperty("uuid", UUID.randomUUID().toString());
			}
		}));
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** Calculated again, here or by a second PC with the same file, a history gives the same results: nothing is sent, the site's stay. */
	@Test
	public void theSameResultsArentSentAgain() throws Exception
	{
		int n = 0;
		for (String how : new String[]{"a rebuild", "a second PC, later", "a second PC, upgraded offline"})
		{
			Pc a = pc("A"), b = pc("B");
			String x = h(String.valueOf(8050 + n));
			String name = a.seedFuzz(86 + n++, 100, x);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			if (how.endsWith("offline"))
			{
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
			}
			upgradedAs(a, x, name, MigrationMode.RECALC);
			a.login(x, name);
			a.flip(x, 561, 10, 119, 127);
			a.logout(x);
			rounds();
			State was = siteState();
			// several pages: the site's results come in before this PC's are compared with them
			a.net.pageLimit = 200;
			b.net.pageLimit = 200;
			long sent = a.engine.counters()[1] + (b.engine == null ? 0 : b.engine.counters()[1]);
			if (how.equals("a rebuild"))
			{
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			}
			else if (how.endsWith("offline"))
			{
				b.net.offline = false;
			}
			else
			{
				b.start();
				b.awaitUpgraded(name);
			}
			rounds();
			check(how);
			State is = siteState();
			assertEquals(how + ": the same results, by their ids", was.liveJson, is.liveJson);
			assertEquals(how + ": voided", was.voided, is.voided);
			sent = a.engine.counters()[1] + (b.engine == null ? 0 : b.engine.counters()[1]) - sent;
			assertTrue(how + ": sent " + sent + " lines", sent <= 20);
			sameOnANewPc(how + ": a new PC", a, x);
			startOver();
		}
	}

	/** A rebuild is how a player corrects results that came out wrong: what differs is replaced on the site, and only that. */
	@Test
	public void aRebuildCorrectsAWrongResultOnTheSite() throws Exception
	{
		Pc a = pc("A");
		String x = h("8060");
		String name = a.seedFuzz(89, 100, x);
		upgradedAs(a, x, name, MigrationMode.RECALC);
		a.login(x, name);
		a.flip(x, 561, 10, 119, 127);
		a.logout(x);
		rounds();
		check("synced");
		State right = siteState();
		TransactionRecord t = right.live.values().stream().filter(f -> f.getMethod() == Method.V2 && f.getType() == TxKind.FLIP
			&& f.getInputs().size() == 1 && f.getOutputs().size() == 1 && f.inputQty() > 1).findFirst().get();
		// as an older plugin could have counted it: only half of what was sold
		Leg in = half(t.getInputs().get(0)), out = half(t.getOutputs().get(0));
		Map<String, StoredRecord> fills = new TreeMap<>();
		a.rt.ledgerStore().loadAll(x, e ->
		{
			if (e.getRecord() instanceof FillRecord)
			{
				fills.put(((FillRecord) e.getRecord()).ref(), e);
			}
		});
		FillRecord bought = (FillRecord) fills.get(in.getRef()).getRecord(), sold = (FillRecord) fills.get(out.getRef()).getRecord();
		int[] item = fills.get(in.getRef()).getItems();
		long cost = Shares.of(bought.getSpent(), bought.getQty(), in), proceeds = Shares.of(sold.getSpent(), sold.getQty(), out);
		long tax = Shares.of(sold.tax(), sold.getQty(), out);
		TransactionRecord wrong = t.toBuilder().id(UUID.randomUUID().toString()).clearInputs().input(in).clearOutputs().output(out)
			.cost(cost).proceeds(proceeds).tax(tax).profit(proceeds - tax - cost).build();
		a.net.offline = true;
		site.advance(LEASE_OVER_MS);
		SyncTransport older = site.transport(user);
		assertTrue(older.lease("osrs", x, "older", false, true, false).isHeld());
		VoidRecord v = VoidRecord.builder().transactionId(t.getId()).at(site.now()).reason("repair").build();
		for (SyncResult r : older.push("osrs", "older", older.hello(null).getCursor(), null, Arrays.asList(
			new SyncLedger.Outgoing(x, v, 1, site.now(), item), new SyncLedger.Outgoing(x, wrong, 2, site.now(), item))).getResults())
		{
			assertTrue(r.code(), r.isAccepted());
		}
		older.lease("osrs", x, "older", true, false, false);
		assertTrue(siteState().live.containsKey(wrong.getId()));
		assertFalse(siteState().live.containsKey(t.getId()));
		assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		a.net.offline = false;
		rounds();
		check("rebuilt");
		State is = siteState();
		assertEquals("", mapDiff(right.liveJson, is.liveJson));
		assertEquals("only the wrong one was replaced", new TreeSet<>(Arrays.asList(t.getId(), wrong.getId())), is.voided);
		sameOnANewPc("a new PC", a, x);
	}

	private static Leg half(Leg l)
	{
		return Leg.of(l.getRef(), l.getFrom(), l.getFrom() + l.qty() / 2);
	}

	/** RuneLite closes in the middle of a second PC's first pull: what its own upgrade made still gives way to what the site has. */
	@Test
	public void closedDuringASecondPcsFirstPull() throws Exception
	{
		int n = 0;
		for (int pages : new int[]{1, 4})
		{
			String msg = "closed after " + pages + " pages: ";
			Pc a = pc("A"), b = pc("B");
			String x = h(String.valueOf(8064 + n));
			String name = a.seedFuzz(90 + n++, 100, x);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			upgradedAs(a, x, name, MigrationMode.RECALC);
			a.login(x, name);
			a.flip(x, 561, 10, 119, 127);
			a.logout(x);
			rounds();
			check(msg + "synced");
			State was = siteState();
			b.net.offline = true;
			b.start();
			b.awaitUpgraded(name);
			b.net.pageLimit = 20;
			b.net.pullBudget = pages;
			b.net.offline = false;
			b.tick();
			b.stop();
			b.restart();
			b.net.pageLimit = Integer.MAX_VALUE;
			b.net.pullBudget = Integer.MAX_VALUE;
			b.login(x, name);
			rounds();
			check(msg + "started again");
			assertEquals(msg + "the site's results", was.liveJson, siteState().liveJson);
			sameOnANewPc(msg + "a new PC", a, x);
			startOver();
		}
	}

	/**
	 * Two PCs with a copy of one file from before 1.x gave its orders ids: 1.x gave them random ones on each, or 2.0 read them without. The
	 * second PC finds its orders on the site and takes those ids; what its player had chosen goes along.
	 */
	@Test
	public void ordersFromBefore1xGaveThemIdsAreTheSameOnTwoPcs() throws Exception
	{
		int n = 0;
		for (String ids : new String[]{"none, 1.x's", "1.x's, none", "1.x's, 1.x's"})
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				String msg = ids + ", " + mode + ": ";
				Pc a = pc("A"), b = pc("B");
				String x = h(String.valueOf(8080 + n));
				String name = a.seedFuzz(120 + n++, 100, x);
				beforeIds(a, name);
				Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
				if (ids.startsWith("1.x's"))
				{
					giveIds(a, name);
				}
				if (ids.endsWith("1.x's"))
				{
					giveIds(b, name);
				}
				upgradedAs(a, x, name, mode);
				a.login(x, name);
				a.flip(x, 561, 10, 119, 127);
				a.logout(x);
				rounds();
				check(msg + "synced");
				State was = siteState();
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
				if (b.rt.statusOf(x).getMode() != mode)
				{
					assertTrue(b.rt.rebuild(x, mode, null, null).join());
				}
				// one of them deleted here before this PC knows the site's
				Set<String> there = was.fills.keySet();
				TradeRecord own = trades(b, x).values().stream().filter(t -> !there.contains(t.getId()) && t.getFilledQty() > 0 && !t.isExcluded())
					.findFirst().get();
				b.rt.engine().apply(x, decision(x, DecisionOp.DELETE_TRADE).tradeId(own.getId()).build(), own.getItemId()).join();
				b.net.offline = false;
				renamed(b);
				check(msg + "synced on both");
				assertEquals(msg + "orders on the site", "", lineDiff(lines(was.fills), lines(siteState().fills)));
				String gone = trades(a, x).values().stream().filter(t -> t.getUpdatedAt() == own.getUpdatedAt() && t.getItemId() == own.getItemId()
					&& t.isBuy() == own.isBuy()).findFirst().get().getId();
				assertTrue(msg + "deleted", siteState().live.values().stream().filter(t -> t.getMethod() == Method.V2).noneMatch(t -> java.util.stream.Stream
					.concat(t.getInputs().stream(), t.getOutputs().stream()).anyMatch(l -> l.getRef().startsWith("f:" + gone + ":"))));
				assertTrue(msg + "deleted on the first PC", decisions(a, x).stream().anyMatch(d -> d.getOp() == DecisionOp.DELETE_TRADE && gone.equals(d.getTradeId())));
				b.login(x, name);
				b.flip(x, 561, 10, 119, 127);
				b.logout(x);
				rounds();
				was = siteState();
				// the file has its own ids still: read again, rebuilt, saved by 1.x
				assertTrue(b.rt.rebuild(x, mode, null, null).join());
				rounds();
				same(msg + "rebuilt", was);
				sameOnANewPc(msg + "a new PC", a, x);
				startOver();
			}
		}
	}

	/** The file two years older: from before 1.x gave orders ids. */
	private static void beforeIds(Pc p, String name) throws IOException
	{
		Path f = p.root.resolve(name + ".json");
		java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?<=:)1[67][0-9]{8}([0-9]{3})?(?=[,}])").matcher(new String(Files.readAllBytes(f), StandardCharsets.UTF_8));
		StringBuffer to = new StringBuffer();
		while (m.find())
		{
			m.appendReplacement(to, String.valueOf(Long.parseLong(m.group()) - 730 * 24 * (m.group(1) == null ? 3_600L : 3_600_000L)));
		}
		Files.write(f, m.appendTail(to).toString().getBytes(StandardCharsets.UTF_8));
	}

	private static Map<String, TradeRecord> trades(Pc p, String x)
	{
		return p.rt.read(() ->
		{
			Map<String, TradeRecord> out = new TreeMap<>();
			p.rt.ledgerStore().loadAll(x, e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return out;
		}).join();
	}

	private static String lines(Map<String, ?> of)
	{
		return of.entrySet().stream().map(Object::toString).collect(java.util.stream.Collectors.joining(NL));
	}

	private static List<DecisionRecord> decisions(Pc p, String x)
	{
		return p.rt.read(() ->
		{
			List<DecisionRecord> out = new ArrayList<>();
			p.rt.ledgerStore().loadAll(x, e ->
			{
				if (e.getRecord() instanceof DecisionRecord)
				{
					out.add((DecisionRecord) e.getRecord());
				}
			});
			return out;
		}).join();
	}

	/** Until these PCs have made their accounts again with the site's ids, and synced. */
	private void renamed(Pc... on) throws Exception
	{
		for (int i = 0; i < 3; i++)
		{
			settle();
			for (Pc p : on)
			{
				long until = System.currentTimeMillis() + 60_000;
				while (p.rt.statuses().values().stream().anyMatch(s -> s.getState() == MigrationStatus.State.RUNNING))
				{
					assertTrue("still running", System.currentTimeMillis() < until);
					Thread.sleep(20);
				}
			}
			rounds();
		}
	}

	/** Both find nothing on the site and send the account at once, or one goes away halfway: one set of orders is left, whoever was first. */
	@Test
	public void twoPcsSendOldOrdersForTheFirstTimeAtOnce() throws Exception
	{
		int n = 0;
		for (String when : new String[]{"at once", "at once, one registered it before", "halfway", "halfway, back while the other sends"})
		{
			Pc a = pc("A"), b = pc("B");
			String x = h(String.valueOf(8090 + n));
			String name = a.seedFuzz(130 + n++, 100, x);
			beforeIds(a, name);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			giveIds(a, name);
			giveIds(b, name);
			for (Pc p : Arrays.asList(a, b))
			{
				p.net.offline = true;
				p.start();
				p.awaitUpgraded(name);
			}
			Map<String, Long> orders = new TreeMap<>();
			trades(a, x).values().stream().filter(t -> t.getFilledQty() > 0).forEach(t -> orders.put(t.getId(), t.getFilledQty()));
			a.net.offline = false;
			if (when.startsWith("at once"))
			{
				if (when.endsWith("before"))
				{
					// the site has the account and none of its orders: the record is the one the other PC has too
					a.net.onPush = q ->
					{
						if (q.stream().anyMatch(o -> !(o.getRecord() instanceof AccountRecord)))
						{
							a.net.offline = true;
							throw new IOException("cut (test)");
						}
					};
					for (int i = 0; i < 3 && !a.net.offline; i++)
					{
						a.tick();
					}
					a.net.onPush = null;
					assertTrue(a.net.offline);
					assertEquals("only the account", 0, siteState().fills.size());
					a.net.offline = false;
				}
				b.net.offline = false;
				a.net.beforePush = b::tick;
				a.tick();
				b.tick();
				a.tick();
			}
			else
			{
				a.net.cutPush = 60;
				for (int i = 0; i < 3; i++)
				{
					a.tick();
				}
				assertTrue(when, a.net.offline);
				int part = siteState().fills.size();
				assertTrue(when + ": " + part, part > 5 && part < orders.size());
				b.net.offline = false;
				if (when.endsWith("sends"))
				{
					b.tick();
					a.net.offline = false;
				}
				else
				{
					// the first will not come back soon: this one sends the rest by itself, about a minute after the last one came
					b.tick();
					int s = 0;
					for (; s < 300 && siteState().fills.size() < orders.size(); s += 5)
					{
						while (b.rt.statuses().values().stream().anyMatch(r -> r.getState() == MigrationStatus.State.RUNNING))
						{
							Thread.sleep(20);
						}
						site.advance(5_000);
						b.rt.syncNow().join();
						b.engine.tick();
						b.rt.read(() -> null).join();
					}
					assertTrue(when + ": sent after " + s + " s", s >= 30 && s <= 90);
				}
			}
			renamed(a, b);
			a.net.offline = false;
			renamed(a, b);
			check(when);
			Map<String, Long> is = siteState().fills;
			assertEquals(when + ": orders on the site", orders.size(), is.size());
			assertEquals(when + ": units", orders.values().stream().mapToLong(q -> q).sum(), is.values().stream().mapToLong(q -> q).sum());
			b.login(x, name);
			b.flip(x, 561, 10, 119, 127);
			rounds();
			check(when + ", played");
			sameOnANewPc(when + ": a new PC", a, x);
			startOver();
		}
	}

	/**
	 * 1.x removed an old order from the file of the second PC after its upgrade, before that PC saw that the site has the orders under other
	 * ids. The question about it isn't answered, or it stays: they take the site's ids all the same.
	 */
	@Test
	public void anOldOrderRemovedIn1xBeforeTheFirstPull() throws Exception
	{
		int n = 0;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			for (String answer : new String[]{"none", "keep", "delete"})
			{
				String msg = mode + ", " + answer + ": ", x = h(String.valueOf(8230 + n));
				Pc a = pc("A"), b = pc("B");
				String name = a.seedFuzz(160 + n++, 60, x);
				beforeIds(a, name);
				Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
				giveIds(a, name);
				giveIds(b, name);
				upgradedAs(a, x, name, mode);
				rounds();
				Map<String, Long> first = siteState().fills;
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
				if (b.rt.statusOf(x).getMode() != mode)
				{
					assertTrue(b.rt.rebuild(x, mode, null, null).join());
				}
				Set<String> same = trades(a, x).keySet();
				TradeRecord gone = b.trades(x).stream().filter(t -> !same.contains(t.getId()) && !t.isBuy() && t.getFilledQty() > 0 && t.getState() != TradeState.ACTIVE)
					.min(java.util.Comparator.comparingLong(TradeRecord::getUpdatedAt)).get();
				site.advance(86_400_000L);
				removeOffer(b.root.resolve(name + ".json"), gone.getId());
				b.rt.checkV1Soon();
				awaitTrue(msg + "asked", () -> removedIn1x(b, x) == 1);
				if (!answer.equals("none"))
				{
					b.rt.resolvePendingDeletions(x, answer.equals("delete")).join();
				}
				b.net.offline = false;
				renamed(b);
				check(msg + "synced");
				assertEquals(msg, "", lineDiff(lines(first), lines(siteState().fills)));
				assertEquals(msg + "asked still", answer.equals("none") ? 1 : 0, removedIn1x(b, x));
				assertEquals(msg + "twice in the journal", "", twiceInTheJournal(b, x));
				if (answer.equals("none"))
				{
					b.rt.resolvePendingDeletions(x, true).join();
					rounds();
					check(msg + "deleted later");
				}
				b.rt.checkV1Soon();
				renamed(b);
				assertEquals(msg + "asked again", 0, removedIn1x(b, x));
				TradeRecord is = null;
				for (TradeRecord t : b.trades(x))
				{
					is = t.getItemId() == gone.getItemId() && t.getUpdatedAt() == gone.getUpdatedAt() && t.getFilledQty() == gone.getFilledQty()
						&& t.isBuy() == gone.isBuy() && java.util.Objects.equals(t.getSlot(), gone.getSlot()) ? t : is;
				}
				assertTrue(msg, is != null);
				assertEquals(msg, !answer.equals("keep"), is.isDeleted());
				assertFalse(msg + "the site's id", gone.getId().equals(is.getId()));
				sameOnANewPc(msg + "a new PC", b, x);
				startOver();
			}
		}
	}

	private static int removedIn1x(Pc p, String x)
	{
		return p.rt.read(() -> p.rt.accountRuntime(x).v1.pendingDeletions().size()).join();
	}

	private static void removeOffer(Path f, String id) throws Exception
	{
		JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		for (com.google.gson.JsonElement item : file.getAsJsonArray("trades"))
		{
			com.google.gson.JsonArray offers = item.getAsJsonObject().getAsJsonObject("h").getAsJsonArray("sO");
			for (int i = offers.size() - 1; i >= 0; i--)
			{
				if (id.equals(offers.get(i).getAsJsonObject().get("uuid").getAsString()))
				{
					offers.remove(i);
				}
			}
		}
		Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** Fills that more than one line of the journal has. */
	private static String twiceInTheJournal(Pc p, String x)
	{
		return p.rt.read(() ->
		{
			Map<String, Integer> times = new TreeMap<>();
			Set<Long> dead = p.rt.ledgerStore().dead(x);
			p.rt.accountRuntime(x).store.loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && !dead.contains(e.getPosition()))
				{
					times.merge(((FillRecord) e.getRecord()).ref(), 1, Integer::sum);
				}
			});
			times.values().removeIf(t -> t < 2);
			return String.join(" ", times.keySet());
		}).join();
	}

	/** Two such orders are equal, and the first PC goes away when the site has only one of them, or it lacks another order. */
	@Test
	public void equalOldOrdersOfAnUploadThatStopped() throws Exception
	{
		for (int cut = 1; cut <= 5; cut++)
		{
			for (boolean back : new boolean[]{true, false})
			{
				String msg = "stopped after " + cut + (back ? ", back later: " : ", stays away: ");
				Pc a = pc("A"), b = pc("B");
				String x = h(String.valueOf(8110 + cut * 2 + (back ? 1 : 0))), name = "Equal" + cut + back;
				a.seedEmpty(name, x);
				Path f = a.root.resolve(name + ".json");
				JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
				String offer = "{\"b\":true,\"id\":20001,\"cQIT\":3,\"tQIT\":3,\"p\":500,\"t\":1600000000000,\"s\":1,\"st\":\"BOUGHT\",\"tAA\":9,\"tSFO\":9}";
				String other = offer.replace("1600000000000", "1600000100000");
				file.getAsJsonArray("trades").add(new JsonParser().parse("{\"id\":20001,\"name\":\"twice\",\"tGL\":100,\"h\":{\"sO\":[" + offer + "," + offer + "," + other + "]}}"));
				Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
				Files.copy(f, b.root.resolve(name + ".json"));
				giveIds(a, name);
				giveIds(b, name);
				for (Pc p : Arrays.asList(a, b))
				{
					p.net.offline = true;
					p.start();
					p.awaitUpgraded(name);
				}
				a.net.offline = false;
				a.net.cutPush = cut;
				for (int i = 0; i < 3; i++)
				{
					a.tick();
				}
				assertTrue(msg, a.net.offline);
				b.net.offline = false;
				b.tick();
				if (back)
				{
					renamed(b);
					a.net.offline = false;
				}
				else
				{
					renamed(b);
					site.advance(3_600_000);
					renamed(b);
					assertEquals(msg + "orders on the site", 3, siteState().fills.size());
					a.net.offline = false;
				}
				renamed(a, b);
				check(msg);
				assertEquals(msg + "orders on the site", 3, siteState().fills.size());
				sameOnANewPc(msg + "a new PC", a, x);
				startOver();
			}
		}
	}

	/**
	 * Main's old orders are on the site under other ids than this PC's file has, and Alt's file is a copy of that one. Once they have the
	 * site's ids they are still Main's: Alt doesn't send its copies of them, whichever of the two they would be without the site.
	 */
	@Test
	public void aCopiedFileWhoseOldOrdersTakeTheSitesIds() throws Exception
	{
		int n = 0;
		for (String whose : new String[]{"Main's", "Alt's", "nothing tells", "Main's, and it is off"})
		{
			String m = h("812" + n), z = h("813" + n), what = whose + ": ";
			Pc a = pc("A"), b = pc("B");
			String name = a.seedFuzz(150 + n++, 100, m);
			beforeIds(a, name);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			giveIds(a, name);
			giveIds(b, name);
			copiedFile(b, name, "Aaa Alt", z, 1_000);
			if (!whose.startsWith("Main's"))
			{
				forgetId(b, name);
			}
			if (whose.startsWith("Alt's"))
			{
				Path f = b.root.resolve("Aaa Alt.json");
				JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
				String offer = "{\"uuid\":\"" + UUID.randomUUID() + "\",\"b\":true,\"id\":20001,\"cQIT\":3,\"tQIT\":3,\"p\":500,\"t\":1600000000000,\"s\":1,\"st\":\"BOUGHT\",\"tAA\":9,\"tSFO\":9}";
				file.getAsJsonArray("trades").add(new JsonParser().parse("{\"id\":20001,\"name\":\"more\",\"tGL\":100,\"h\":{\"sO\":[" + offer + "]}}"));
				Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
			}
			upgradedAs(a, m, name, MigrationMode.RECALC);
			rounds();
			check(what + "synced");
			State was = siteState();
			b.net.offline = true;
			b.start();
			b.login(m, name); // (tells whose the file is)
			awaitTrue("opened", () -> b.rt.upgraded(m));
			b.logout(m);
			boolean off = whose.endsWith("off");
			if (off)
			{
				b.rt.keepHere(m, true).join();
			}
			b.login(z, "Aaa Alt");
			awaitTrue("opened", () -> b.rt.upgraded(z) && b.rt.upgraded(m));
			b.flip(z, LOGS, 2, 900, 950);
			b.logout(z);
			b.net.offline = false;
			for (int i = 0; i < 4; i++)
			{
				renamed(b);
				if (b.rt.leftOut().contains(z))
				{
					b.rt.keepHere(z, false).join();
				}
				if (off && i == 1)
				{
					b.rt.keepHere(m, false).join();
				}
			}
			site.advance(LEASE_OVER_MS);
			settle();
			// (Alt can try the later ones once: the site has them under the same ids, as Main's)
			assertTrue(what + refusals, refusals.stream().allMatch(r -> r.contains("\"ac\":\"" + z + "\"")));
			Set<String> more = new TreeSet<>(siteState().fills.keySet());
			more.removeAll(was.fills.keySet());
			assertEquals(what + "only Alt's own", whose.startsWith("Alt's") ? 3 : 2, more.size());
			assertEquals(what + "Main's", "", lineDiff(lines(was.fills), lines(siteState(Collections.singleton(z)).fills)));
			assertEquals(what, Collections.emptySet(), b.engine.status().getSending());
			assertFalse(what, b.ledger.waitsForOthers());
			for (String x : Arrays.asList(m, z))
			{
				assertFalse(what, b.rt.read(() -> b.rt.accountRuntime(x).store.state().section(LedgerSync.SECTION).has(LedgerSync.OLD_UNSENT)).join());
			}
			startOver();
		}
	}

	/**
	 * Main and Alt have equal files here, so Alt is switched off as the copy. But the site has those old orders as Alt's, from another PC. The
	 * player switches Main off, or deletes it, and Alt on, as the page says: Alt is compared then, and takes the ids they have there.
	 */
	@Test
	public void theCopySwitchedOffWasTheOneTheSiteHas() throws Exception
	{
		int n = 0;
		for (String main : new String[]{"off", "off before the first sync", "deleted"})
		{
			String m = h("814" + n), z = h("815" + n), what = main + ": ";
			Pc a = pc("A"), b = pc("B");
			String name = a.seedFuzz(170 + n++, 60, z);
			beforeIds(a, name);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			giveIds(a, name);
			giveIds(b, name);
			copiedFile(b, name, "Zzz Alt", z, 1_000);
			forgetId(b, name);
			upgradedAs(a, z, name, MigrationMode.RECALC);
			rounds();
			check(what + "synced");
			State was = siteState();
			b.net.offline = true;
			b.start();
			b.login(m, name);
			awaitTrue("opened", () -> b.rt.upgraded(m));
			b.logout(m);
			b.login(z, "Zzz Alt");
			awaitTrue("opened", () -> b.rt.upgraded(z));
			b.flip(z, LOGS, 2, 900, 950);
			b.logout(z);
			if (main.endsWith("sync"))
			{
				b.rt.keepHere(m, true).join();
			}
			b.net.offline = false;
			renamed(b);
			if (main.equals("deleted"))
			{
				b.rt.deleteAccount(m, false).join();
			}
			else
			{
				b.rt.keepHere(m, true).join();
			}
			for (int i = 0; i < 4; i++)
			{
				b.rt.keepHere(z, false).join();
				renamed(b);
			}
			site.advance(LEASE_OVER_MS);
			settle();
			State is = siteState();
			Set<String> more = new TreeSet<>(is.fills.keySet());
			more.removeAll(was.fills.keySet());
			assertEquals(what + "only what Alt did since", 2, more.size());
			is.fills.keySet().removeAll(more);
			assertEquals(what, "", lineDiff(lines(was.fills), lines(is.fills)));
			assertEquals(what + "none of it is Main's", Collections.emptyMap(), siteState(Collections.singleton(z)).fills);
			assertEquals(what, Collections.emptySet(), b.engine.status().getSending());
			assertEquals(what, totalOf(a, z), totalOf(b, z));
			assertEquals(what + "in stock", held(a, z), held(b, z));
			sameOnANewPc(what, a, z);
			startOver();
		}
	}

	/**
	 * Main and Alt have equal files, so both have the purchase six of are still there, under one id. Each shows them, and Alt keeps them when
	 * Main is deleted, as the page advises, and when Main is back. Also in a folder where an earlier version saved Alt's figures without them.
	 */
	@Test
	public void oneOfTwoWithTheSameFileIsDeleted() throws Exception
	{
		String suffix = folderSuffix;
		for (boolean synced : new boolean[]{false, true})
		{
			for (String saved : new String[]{"right", "wrong", "wrong, made again"})
			{
				folderSuffix = String.valueOf(folderRun++);
				String msg = (synced ? "with sync, " : "without sync, ") + saved + ": ";
				String m = h(NEW_FOLDER), z = h("8" + NEW_FOLDER + folderSuffix), name = "Twice" + folderSuffix, alt = "Zzz" + folderSuffix;
				Pc b = pc("B");
				b.signedIn = synced;
				long day = 86_400_000L;
				file(b, name, m, "", 4151, offerOf("b1", 4151, true, 10, 10, 1_000, site.now() - day * 3, 1) + ","
					+ offerOf("s1", 4151, false, 4, 4, 2_000, site.now() - day * 2, 1));
				copiedFile(b, name, alt, z, 1_000);
				b.start();
				for (String x : new String[]{m, z})
				{
					b.login(x, x.equals(m) ? name : alt);
					awaitTrue("opened", () -> b.rt.upgraded(x));
					b.logout(x);
				}
				assertEquals(msg + "Main's, both there", 6, held(b, m));
				assertEquals(msg + "Alt's, both there", 6, held(b, z));
				b.login(z, alt);
				b.flip(z, LOGS, 2, 900, 950);
				b.logout(z);
				assertEquals(msg + "Alt played", 6, held(b, z));
				long main = totalOf(b, m), all = totalOf(b, z);
				b.stop();
				if (!saved.equals("right"))
				{
					withoutStock(b, z, saved.equals("wrong") ? 6 : com.flippingutilities.v2.ledger.LedgerEngine.ENGINE_VERSION);
				}
				b.restart();
				if (saved.endsWith("again"))
				{
					assertEquals(msg + "as saved", 0, held(b, z));
					assertTrue(b.rt.rebuild(z, MigrationMode.RECALC, null, null).join());
				}
				assertEquals(msg + "Main's after a restart", 6, held(b, m));
				assertEquals(msg + "Alt's after a restart", 6, held(b, z));
				String key = b.rt.deleteAccount(m, false).join();
				assertEquals(msg + "Main deleted", 6, held(b, z));
				b.stop();
				b.restart();
				assertEquals(msg + "Main deleted, after a restart", 6, held(b, z));
				b.rt.bringBack(key).join();
				assertEquals(msg + "Main's, back", 6, held(b, m));
				assertEquals(msg + "Main back", 6, held(b, z));
				for (String x : new String[]{m, z})
				{
					assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
					assertEquals(msg + "Main's, made again", 6, held(b, m));
					assertEquals(msg + "made again", 6, held(b, z));
				}
				assertEquals(msg, main, totalOf(b, m));
				assertEquals(msg, all, totalOf(b, z));
				b.login(z, alt);
				b.offer(z, 4151, false, 6, 3_000);
				b.logout(z);
				assertEquals(msg + "sold", 0, held(b, z));
				assertEquals(msg + "Main's are still there", 6, held(b, m));
				b.rt.deleteAccount(m, false).join();
				if (synced)
				{
					rounds();
					check(msg + "synced");
					assertEquals(msg, Collections.singleton(z), siteState().accounts);
					assertEquals(msg, totalOf(b, z), siteState().profit);
					sameOnANewPc(msg, b, z);
				}
				assertEquals(msg + "nothing is missing", "", asked(b, z, null));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/** The saved figures of an account as the engine of this version left them for the second one of two with the same trades. */
	private static void withoutStock(Pc p, String x, int engine) throws IOException
	{
		Path f;
		try (java.util.stream.Stream<Path> all = Files.walk(p.root))
		{
			f = all.filter(q -> q.getFileName().toString().equals("lots.json.gz") && q.getParent().getFileName().toString().equals(x)).findFirst().get();
		}
		JsonObject o;
		try (java.io.Reader r = new java.io.InputStreamReader(new java.util.zip.GZIPInputStream(Files.newInputStream(f)), StandardCharsets.UTF_8))
		{
			o = new JsonParser().parse(r).getAsJsonObject();
		}
		assertTrue("saved with its stock", o.getAsJsonArray("lots").size() > 0);
		o.add("lots", new com.google.gson.JsonArray());
		o.addProperty("engine", engine);
		try (java.io.Writer w = new java.io.OutputStreamWriter(new java.util.zip.GZIPOutputStream(Files.newOutputStream(f)), StandardCharsets.UTF_8))
		{
			w.write(o.toString());
		}
	}

	/** The client dies while it makes the account again with the site's ids: the next start does. */
	@Test
	public void playedWhileOldOrdersGetTheSitesIds() throws Exception
	{
		Pc a = pc("A"), b = pc("B");
		String x = h("8094");
		String name = a.seedFuzz(134, 100, x);
		beforeIds(a, name);
		Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
		giveIds(b, name);
		upgradedAs(a, x, name, MigrationMode.RECALC);
		rounds();
		int before = siteState().fills.size();
		b.net.offline = true;
		b.start();
		b.awaitUpgraded(name);
		b.login(x, name);
		boolean[] played = {false};
		b.rt.beforeRebuildDoneForTest = hash ->
		{
			Thread player = new Thread(() ->
			{
				b.flip(x, 561, 10, 119, 127);
				played[0] = true;
			});
			player.start();
			try
			{
				player.join(2_000);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		};
		b.net.offline = false;
		b.tick();
		renamed(b);
		awaitTrue("played", () -> played[0]);
		settle();
		check("played meanwhile");
		assertEquals("one buy and one sale more", before + 2, siteState().fills.size());
		sameOnANewPc("a new PC", a, x);
	}

	@Test
	public void aCrashWhileOldOrdersGetTheSitesIds() throws Exception
	{
		Pc a = pc("A"), b = pc("B"), c = pc("C");
		String x = h("8095");
		String name = a.seedFuzz(135, 100, x);
		beforeIds(a, name);
		Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
		giveIds(b, name);
		upgradedAs(a, x, name, MigrationMode.RECALC);
		a.login(x, name);
		a.flip(x, 561, 10, 119, 127);
		a.logout(x);
		rounds();
		check("synced");
		State was = siteState();
		b.net.offline = true;
		b.start();
		b.awaitUpgraded(name);
		boolean[] copied = {false};
		b.rt.beforeRebuildDoneForTest = hash ->
		{
			// what the disk has at that moment
			try (java.util.stream.Stream<Path> files = Files.walk(b.root))
			{
				for (Path f : (Iterable<Path>) files::iterator)
				{
					Path to = c.root.resolve(b.root.relativize(f).toString());
					if (Files.isDirectory(f))
					{
						Files.createDirectories(to);
					}
					else if (!f.toString().endsWith(".lock"))
					{
						Files.copy(f, to, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
					}
				}
				copied[0] = true;
			}
			catch (IOException e)
			{
				throw new java.io.UncheckedIOException(e);
			}
		};
		b.net.offline = false;
		b.tick();
		renamed(b);
		assertTrue(copied[0]);
		check("the one that didn't die");
		assertEquals("", lineDiff(lines(was.fills), lines(siteState().fills)));
		b.stop();
		c.start();
		renamed(c);
		check("the one that did");
		assertEquals("", lineDiff(lines(was.fills), lines(siteState().fills)));
		sameOnANewPc("a new PC", a, x);
	}

	/**
	 * This PC's orders took the site's ids, then the site has them under this PC's first ones: it lost the account, and another PC with a copy
	 * of the same file sent it anew. They go back to those, once. A question the player had dismissed about one of them stays away.
	 */
	@Test
	public void oldOrdersGoBackToAnIdTheyHad() throws Exception
	{
		Assume.assumeTrue("the site loses the account", isFake());
		Pc a = pc("A"), b = pc("B"), c = pc("C");
		String x = h("8097"), name = a.seedFuzz(141, 60, x), bought = UUID.randomUUID().toString();
		addItemOffer(a.root.resolve(name + ".json"), bought, true, 5, 1_000_000, 1_600_000_000_000L + 730 * 86_400_000L);
		beforeIds(a, name);
		Files.write(a.root.resolve(name + ".json"), new String(Files.readAllBytes(a.root.resolve(name + ".json")), StandardCharsets.UTF_8)
			.replace("\"uuid\":\"" + bought + "\"", "\"was\":0").getBytes(StandardCharsets.UTF_8));
		Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
		giveIds(a, name);
		giveIds(b, name);
		Files.copy(b.root.resolve(name + ".json"), c.root.resolve(name + ".json"));
		upgradedAs(a, x, name, MigrationMode.RECALC);
		rounds();
		Map<String, Long> first = siteState().fills;
		b.net.offline = true;
		b.start();
		b.awaitUpgraded(name);
		if (b.rt.statusOf(x).getMode() != MigrationMode.RECALC)
		{
			assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		}
		String asks = probeQuestions(b);
		assertTrue(asks, asks.contains(":" + PROBE_ITEM + ":") && !asks.contains(" "));
		b.rt.engine().apply(x, decision(x, DecisionOp.NONE).type(DecisionType.DISMISS).key(asks).itemId(PROBE_ITEM).build(), PROBE_ITEM).join();
		assertEquals("", probeQuestions(b));
		Filepath before = Filepath.Unchecked.getRooted(b.root).joinSegment("before.jsonl");
		b.rt.backupTo(x, before).join();
		java.util.concurrent.atomic.AtomicInteger made = new java.util.concurrent.atomic.AtomicInteger();
		b.rt.beforeRebuildDoneForTest = hash -> made.incrementAndGet();
		b.net.offline = false;
		renamed(b);
		check("the first's ids");
		assertEquals("", lineDiff(lines(first), lines(siteState().fills)));
		assertEquals(1, made.get());
		assertEquals("dismissed before", "", probeQuestions(b));
		assertEquals("dismissed on the other PC too", "", probeQuestions(a));
		for (int i = 1; i <= 4; i++)
		{
			b.rt.restoreFrom(x, before).join();
			renamed(b);
			check("a backup with its own ids restored, " + i);
			assertEquals("restored " + i, "", lineDiff(lines(first), lines(siteState().fills)));
			assertEquals("dismissed, restored", "", probeQuestions(b));
		}
		made.set(0);

		b.net.offline = true;
		a.dispose();
		pcs.remove(a);
		fake().forget(user);
		upgradedAs(c, x, name, MigrationMode.RECALC);
		rounds();
		Map<String, Long> second = siteState().fills;
		assertFalse("the old ones have other ids", first.keySet().equals(second.keySet()));
		b.net.offline = false;
		renamed(b);
		check("its own ids again");
		assertEquals("", lineDiff(lines(second), lines(siteState().fills)));
		assertEquals("", probeQuestions(b));
		int then = made.get();
		assertTrue("made again " + then + " times", then <= 3);
		b.login(x, name);
		b.flip(x, 561, 10, 119, 127);
		b.logout(x);
		renamed(b);
		assertEquals("made again and again", then, made.get());
		check("played");
		sameOnANewPc("a new PC", b, x);
	}

	/** The key of what "To review" asks about {@link #PROBE_ITEM}. */
	private String probeQuestions(Pc p)
	{
		try (UnresolvedService review = new UnresolvedService(p.rt.engine(), UnresolvedService.Options.builder().clock(site::now).inline(true)
			.recipes(new RecipeIndex(() -> null)).build()))
		{
			review.start();
			review.fullPass();
			return review.view().getSuggestions().stream().filter(s -> s.getItemId() == PROBE_ITEM).map(s -> s.getKey()).sorted()
				.collect(java.util.stream.Collectors.joining(" "));
		}
	}

	/** 1.x's file got such an order after the upgrade, on the PC that synced first or on the other: it is one order all the same. */
	@Test
	public void anOldOrderThatCameLateIsTheSameToo() throws Exception
	{
		int n = 0;
		for (boolean firstPc : new boolean[]{true, false})
		{
			String msg = firstPc ? "late on the first PC: " : "late on the second PC: ";
			Pc a = pc("A"), b = pc("B");
			String x = h(String.valueOf(8098 + n)), name = a.seedFuzz(143 + n++, 40, x);
			beforeIds(a, name);
			giveIds(a, name);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			long at = 1_600_000_000_000L;
			Pc late = firstPc ? a : b, inTime = firstPc ? b : a;
			String lateId = UUID.randomUUID().toString();
			addItemOffer(inTime.root.resolve(name + ".json"), UUID.randomUUID().toString(), true, 10, 1_500_000, at);
			if (!firstPc)
			{
				upgradedAs(a, x, name, MigrationMode.RECALC);
			}
			late.net.offline = true;
			late.start();
			late.awaitUpgraded(name);
			assertTrue(late.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			addItemOffer(late.root.resolve(name + ".json"), lateId, true, 10, 1_500_000, at);
			late.rt.checkV1Soon();
			for (int i = 0; i < 200 && late.trades(x).stream().noneMatch(t -> t.getId().equals(lateId)); i++)
			{
				Thread.sleep(50);
			}
			assertTrue(msg + "imported", late.trades(x).stream().anyMatch(t -> t.getId().equals(lateId)));
			late.net.offline = false;
			rounds();
			if (firstPc)
			{
				upgradedAs(b, x, name, MigrationMode.RECALC);
			}
			renamed(late, inTime);
			check(msg + "synced on both");
			assertEquals(msg + "units", 10, a.rt.snapshot().position(x, PROBE_ITEM).getHeldQty());
			assertEquals(msg + "units", 10, b.rt.snapshot().position(x, PROBE_ITEM).getHeldQty());
			sameOnANewPc(msg + "a new PC", a, x);
			startOver();
		}
	}

	/** One that the other file has twice is one of those two. Not when it isn't certain: a time from when 1.x gave ids. */
	@Test
	public void onlyCertainOrdersGetTheSitesIds() throws Exception
	{
		Pc a = pc("A"), b = pc("B");
		String x = h("8096"), name = "Certain";
		a.seedEmpty(name, x);
		b.seedEmpty(name, x);
		long old = 1_600_000_000_000L, later = 1_700_000_000_000L;
		String[] of = {"one", "twice", "twice again", "later"};
		String[] here = new String[4], there = new String[4];
		for (Pc p : Arrays.asList(a, b))
		{
			Path f = p.root.resolve(name + ".json");
			JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
			for (int i = 0; i < of.length; i++)
			{
				if (p == b && i == 2)
				{
					continue;
				}
				String id = UUID.randomUUID().toString();
				(p == a ? here : there)[i] = id;
				int item = i == 2 ? 20_001 : 20_000 + i;
				String offer = "{\"uuid\":\"" + id + "\",\"b\":true,\"id\":" + item + ",\"cQIT\":3,\"tQIT\":3,\"p\":500,\"t\":" + (i == 3 ? later : old)
					+ ",\"s\":1,\"st\":\"BOUGHT\",\"tAA\":9,\"tSFO\":9}";
				JsonObject last = i == 2 ? file.getAsJsonArray("trades").get(1).getAsJsonObject() : null;
				if (last != null)
				{
					last.getAsJsonObject("h").getAsJsonArray("sO").add(new JsonParser().parse(offer));
					continue;
				}
				file.getAsJsonArray("trades").add(new JsonParser().parse("{\"id\":" + item + ",\"name\":\"" + of[i] + "\",\"tGL\":100,\"h\":{\"sO\":[" + offer + "]}}"));
			}
			Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
		}
		upgradedAs(a, x, name, MigrationMode.RECALC);
		rounds();
		check("the first");
		assertEquals(new TreeSet<>(Arrays.asList(here)), siteState().fills.keySet());
		upgradedAs(b, x, name, MigrationMode.RECALC);
		renamed(b);
		check("both");
		Set<String> all = new TreeSet<>(Arrays.asList(here));
		all.add(there[3]);
		assertEquals(all, siteState().fills.keySet());
	}

	/** Old trades deleted, one of them brought back, one kept: a rebuild changes nothing of that, here or on the site. */
	@Test
	public void choicesStayAfterARebuild() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("8002");
		String name = a.seedFuzz(82, 60, x);
		b.seedEmpty(name, x);
		a.start();
		b.start();
		a.awaitUpgraded(name);
		b.awaitUpgraded(name);
		a.login(x, name);
		settle();
		List<TradeRecord> old = new ArrayList<>();
		a.rt.read(() ->
		{
			a.rt.ledgerStore().loadAll(x, r ->
			{
				if (r.getRecord() instanceof TradeRecord && ((TradeRecord) r.getRecord()).getFilledQty() > 0 && !((TradeRecord) r.getRecord()).isDeleted())
				{
					old.add((TradeRecord) r.getRecord());
				}
			});
			return null;
		}).join();
		old.sort((u, v) -> Long.compare(u.getUpdatedAt(), v.getUpdatedAt()));
		for (int i = 0; i < 5; i++)
		{
			TradeRecord t = old.get(i);
			site.advance(1_000);
			a.rt.engine().apply(x, (i == 4 ? decision(x, DecisionOp.POOL_TRADE).pool(Pool.MERCH) : decision(x, DecisionOp.DELETE_TRADE)).tradeId(t.getId())
				.build(), t.getItemId()).join();
			if (i == 3)
			{
				site.advance(1_000);
				a.rt.engine().apply(x, decision(x, DecisionOp.INCLUDE_TRADE).tradeId(t.getId()).build(), t.getItemId()).join();
			}
		}
		settle();
		check("chosen");
		long profit = siteState().profit;
		site.advance(70L * 24 * 3_600_000L);
		a.stop();
		a.restart();
		settle();
		for (String how : new String[]{"rebuilt", "rebuilt again", "pulled in full"})
		{
			if (how.startsWith("rebuilt"))
			{
				assertTrue(a.rt.rebuild(x, a.rt.statusOf(x).getMode(), null, null).join());
			}
			else
			{
				Path file = a.root.resolve("b.jsonl");
				a.rt.backupTo(x, Filepath.Unchecked.getRooted(file)).join();
				a.rt.restoreFrom(x, Filepath.Unchecked.getRooted(file)).join();
			}
			assertEquals(how + ", before the site is asked", profit,
				a.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit());
			settle();
			check(how);
			assertEquals(how, profit, siteState().profit);
			for (int i = 0; i < 3; i++)
			{
				String gone = old.get(i).getId();
				assertTrue(how, siteState().live.values().stream().noneMatch(t -> java.util.stream.Stream.concat(t.getInputs().stream(), t.getOutputs().stream())
					.anyMatch(l -> l.getRef().startsWith("f:" + gone + ":"))));
			}
		}
		a.logout(x);
		settle();
		b.login(x, name);
		b.flip(x, 561, 100, 119, 127);
		settle();
		check("played on the other PC");
		sameOnANewPc("a new PC", a, x);
	}

	/**
	 * An order the 1.x file has a part of, and a dearer buy and the sale after it, all in 2.0.
	 *
	 * @param by1x units bought next in 1.x, after the upgrade, not in 2.0: the file has them too
	 */
	private Pc orderInParts(String hash, int by1x) throws Exception
	{
		Pc a = pc("A");
		player = "Parts " + hash;
		a.seedEmpty(player, hash);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.CLASSIC, a.root, GSON);
		x.login(player);
		V1ClientSim.Order buy = x.place(1333, true, 40, 9_000, 4, site.now() - 60_000);
		x.logout();
		partOf = buy.uuids.iterator().next();
		a.start();
		a.login(hash, player);
		a.awaitUpgraded(player);
		settle();
		for (int filled : new int[]{14, 40})
		{
			site.advance(2 * 3_600_000L);
			long at = site.now();
			if (by1x == 36 && filled == 40)
			{
				break;
			}
			if (by1x > 0 && filled == 14)
			{
				a.logout(hash);
				settle();
				x.login(player);
				x.snapshot(buy, by1x, at);
				x.logout();
				a.rt.checkV1Soon();
				a.rt.tickNow().join();
				settle();
				a.login(hash, player);
				settle();
				continue;
			}
			a.rt.observe(hash, TradeRecord.builder().id(partOf).account(hash).itemId(1333).buy(true).slot(buy.slot).offerPrice(9_000L).totalQty(40).filledQty(filled)
				.spent(filled * 9_000L).state(filled == 40 ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(buy.started.toEpochMilli()).updatedAt(at)
				.source("plugin").build(), at, at, Quality.LIVE).join();
			site.advance(60_000);
			a.rt.tickNow().join(); // recorded: a part of its own
			settle();
		}
		site.advance(60_000);
		a.offer(hash, 1333, true, 40, 20_000);
		site.advance(60_000);
		a.offer(hash, 1333, false, by1x > 0 ? 5 : 35, 9_500);
		a.logout(hash);
		settle();
		site.advance(3L * 24 * 3_600_000L);
		return a;
	}

	/** The order {@link #orderInParts} made. */
	private String partOf;

	/** A rebuild leaves the parts of such an order where they were: the same result here and on the site, whatever was chosen since. */
	@Test
	public void anOrderInPartsStaysAfterARebuild() throws Exception
	{
		String suffix = folderSuffix;
		for (String what : new String[]{"nothing", "match again", "pool", "deleted", "units of a part", "units of a part 1.x has too"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String x = h(NEW_FOLDER);
			Pc a = orderInParts(x, what.endsWith("too") ? 10 : 0);
			if (!what.equals("nothing"))
			{
				a.rt.engine().apply(x, what.equals("match again") ? decision(x, DecisionOp.REMATCH).itemId(1333).since(0L).build()
					: what.equals("pool") ? decision(x, DecisionOp.POOL_TRADE).tradeId(partOf).pool(Pool.MERCH).build()
					: what.equals("deleted") ? decision(x, DecisionOp.DELETE_TRADE).tradeId(partOf).build()
					: what.endsWith("part") ? decision(x, DecisionOp.MOVE).ref("f:" + partOf + ":2").from(23L).to(26L).pool(Pool.PERSONAL).build()
					: decision(x, DecisionOp.MOVE).ref("f:" + partOf + ":1").from(2L).to(5L).pool(Pool.PERSONAL).build(), 1333).join();
				settle();
			}
			String view = a.view(Collections.singleton(x));
			long profit = siteState().profit;
			for (int i = 0; i < 2; i++)
			{
				site.advance(3L * 24 * 3_600_000L);
				a.net.offline = i == 1;
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				assertEquals(what + ", before the site is asked", profit, a.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit());
				a.net.offline = false;
				settle();
				check(what);
				assertEquals(what, profit, siteState().profit);
				assertEquals(what, "", lineDiff(view, a.view(Collections.singleton(x))));
			}
			sameOnANewPc(what + ", a new PC", a, x);
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * An order the upgrade read a part of was filled further in 1.x, and ended there or in 2.0: the file has the first units as one fill,
	 * the site has them apart. Nothing of it counts twice after a rebuild.
	 */
	@Test
	public void anOrder1xFilledFurtherCountsOnce() throws Exception
	{
		String suffix = folderSuffix;
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			for (int add : new int[]{10, 36})
			{
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER);
				String what = mode + ", " + add + " more in 1.x";
				Pc a = orderInParts(x, add);
				check(what);
				for (int i = 0; i < 3; i++)
				{
					site.advance(3L * 24 * 3_600_000L);
					a.net.offline = i > 0;
					assertTrue(a.rt.rebuild(x, mode, null, null).join());
					if (i == 2)
					{
						assertTrue(a.rt.rebuild(x, mode, null, null).join()); // once more before the site is asked
						a.stop();
						a.restart();
					}
					a.net.offline = false;
					settle();
					site.advance(LEASE_OVER_MS);
					settle();
					check(what + ", rebuilt " + i);
					assertEquals(what, Long.valueOf(40), siteState().fills.get(partOf));
				}
				sameOnANewPc(what + ", a new PC", a, x);
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/** Two PCs delete trades and bring them back, one of them offline, and that one rebuilds; also trades of an order in parts. */
	@Test
	@Category(SlowTests.class)
	public void deletedOnTwoPcsAndRebuilt() throws Exception
	{
		String suffix = folderSuffix;
		for (int c = Integer.getInteger("v2.deleted.from", 0); c < 8; c++)
		{
			folderSuffix = String.valueOf(folderRun++);
			Random rnd = new Random(c);
			String x = h(NEW_FOLDER);
			String what = "case " + c;
			Pc a = orderInParts(x, 0);
			Pc b = pc("B");
			b.seedEmpty(player, x);
			b.start();
			b.awaitUpgraded(player);
			a.login(x, player);
			for (int i = 0; i < 12; i++)
			{
				site.advance(60_000);
				a.offer(x, 1333 + rnd.nextInt(3), rnd.nextBoolean(), 1 + rnd.nextInt(30), 9_000 + rnd.nextInt(1_000));
			}
			settle();
			Map<String, Integer> items = new LinkedHashMap<>();
			a.rt.read(() ->
			{
				a.rt.ledgerStore().loadAll(x, r ->
				{
					if (r.getRecord() instanceof TradeRecord && ((TradeRecord) r.getRecord()).getFilledQty() > 0)
					{
						items.put(((TradeRecord) r.getRecord()).getId(), ((TradeRecord) r.getRecord()).getItemId());
					}
				});
				return null;
			}).join();
			List<String> trades = new ArrayList<>(items.keySet()); // as they came in
			Map<String, Boolean> gone = new TreeMap<>();
			for (int i = 0; i < 30; i++)
			{
				if (i == 12)
				{
					site.advance(70L * 24 * 3_600_000L);
					b.stop();
					b.restart();
					settle();
					a.net.offline = c % 2 == 0;
				}
				site.advance(60_000 + rnd.nextInt(60_000));
				Pc p = rnd.nextBoolean() ? a : b;
				String t = rnd.nextInt(4) == 0 ? partOf : trades.get(rnd.nextInt(trades.size()));
				boolean delete = !gone.getOrDefault(t, false);
				p.rt.engine().apply(x, decision(x, delete ? DecisionOp.DELETE_TRADE : DecisionOp.INCLUDE_TRADE).tradeId(t).build(), items.get(t)).join();
				gone.put(t, delete);
				if (!a.net.offline)
				{
					settle();
				}
				else
				{
					b.tick();
				}
			}
			if (c % 4 >= 2)
			{
				boolean offline = a.net.offline;
				a.stop();
				a.restart();
				a.net.offline = offline;
			}
			for (int i = 0; i < 2; i++)
			{
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				a.net.offline = false;
				settle();
				site.advance(LEASE_OVER_MS); // the one of them that writes for the site
				settle();
				check(what + ", rebuilt " + i);
				for (Map.Entry<String, Boolean> g : gone.entrySet())
				{
					assertTrue(what + ": " + g.getKey(), !g.getValue() || siteState().live.values().stream().noneMatch(t -> java.util.stream.Stream
						.concat(t.getInputs().stream(), t.getOutputs().stream()).anyMatch(l -> l.getRef().startsWith("f:" + g.getKey() + ":"))));
				}
			}
			a.logout(x);
			settle();
			b.login(x, player);
			b.flip(x, 561, 100, 119, 127);
			settle();
			check(what + ", played on the other PC");
			sameOnANewPc(what + ", a new PC", a, x);
			startOver();
		}
		folderSuffix = suffix;
	}

	/** A recipe of the 1.x file, on two PCs that upgraded the same file: taken apart on one, it is apart on both, also after a rebuild. */
	@Test
	public void aRecipeOf1xTakenApartStaysApart() throws Exception
	{
		String x = h("8009");
		Pc a = pc("A");
		Pc b = pc("B");
		long t = site.now() - 100L * 24 * 3_600_000L;
		for (Pc p : new Pc[]{a, b})
		{
			ChoicesStayTest.makerFile(p.root, "Maker", x, true, t);
			p.start();
			p.awaitUpgraded("Maker");
			settle();
		}
		a.rt.rebuild(x, MigrationMode.RECALC, null, null).join();
		settle();
		b.rt.rebuild(x, MigrationMode.RECALC, null, null).join();
		settle();
		check("upgraded");
		long made = siteState().profit;
		site.advance(24 * 3_600_000L);
		TradeEdits edits = new TradeEdits(() -> a.rt, () -> java.time.ZoneOffset.UTC);
		com.flippingutilities.v2.ui.model.ActionResult apart = edits.apply(4163, x + ":r:" + ChoicesStayTest.recipeOf(a.rt, x, "made1"));
		assertTrue(apart.getMessage(), apart.isOk());
		settle();
		check("apart");
		long profit = siteState().profit;
		assertTrue(profit != made);
		for (Pc p : new Pc[]{a, b, a})
		{
			for (boolean offline : new boolean[]{false, true})
			{
				site.advance(24 * 3_600_000L);
				p.net.offline = offline;
				assertTrue(p.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				assertEquals("before the site is asked", profit, p.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(x)).join().getTotal().getProfit());
				p.net.offline = false;
				settle();
				check("rebuilt");
				assertEquals(profit, siteState().profit);
			}
		}
		sameOnANewPc("a new PC", a, x);
		apart.getUndo().run();
		settle();
		check("a recipe again");
		assertEquals(made, siteState().profit);
		assertTrue(b.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
		settle();
		check("rebuilt as one");
		assertEquals(made, siteState().profit);
	}

	/** Deleted with its 1.x file kept, which 1.x then saved again: the upgrade runs again, and the site's history joins it. */
	@Test
	public void deletedThenUpgradedAgain() throws Exception
	{
		onePlaysTwoHaveIt(69);
		one.offer(h(NEW_FOLDER), LOGS, true, 100, 140);
		one.logout(h(NEW_FOLDER));
		settle();
		one.rt.deleteAccount(h(NEW_FOLDER), false).join();
		settle();
		one.stop();
		Path v1 = one.root.resolve(player + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(v1), StandardCharsets.UTF_8)).getAsJsonObject();
		o.addProperty("lastStoredAt", site.now());
		Files.write(v1, o.toString().getBytes(StandardCharsets.UTF_8));
		one.restart();
		one.awaitUpgraded(player);
		one.login(h(NEW_FOLDER), player);
		one.offer(h(NEW_FOLDER), LOGS, false, 100, 170);
		settle();
		assertEquals(0, holds(one, LOGS));
		stays("upgraded again");
	}

	/** The site doesn't answer: the login's offers are recorded when the round gives up, and later logins don't wait at all. */
	@Test
	public void aFailedPullEndsTheWait() throws Exception
	{
		Pc a = pc("A");
		String x = h("6102");
		a.waitsForOthers = true;
		a.seedEmpty("Mover", x);
		a.start();
		a.awaitUpgraded("Mover");
		settle();
		a.net.offline = true;
		a.login(x, "Mover");
		shows(a, x, "seen-0", 300, false);
		a.rt.engine().flush().join();
		assertEquals("waits", 0, units(a, x));
		a.engine.tick();
		a.rt.read(() -> null).join();
		a.logout(x);
		assertEquals(300, units(a, x));
		assertNull("backing off: nothing to wait for", a.engine.nextPull());
		a.login(x, "Mover");
		shows(a, x, "seen-0", 400, false);
		a.logout(x);
		assertEquals(400, units(a, x));
	}

	/**
	 * A PC was killed between an order's line and its fill's: a fill that needs a recalculation is written after the order. The offer still
	 * waits in its file, or the GE shows it again: its units come then, once, whatever the site has of it.
	 */
	@Test
	public void killedBetweenAnOrderAndItsUnits() throws Exception
	{
		int n = 7700;
		for (boolean end : new boolean[]{false, true})
		{
			for (String how : new String[]{"never sent", "its line is on the site", "the other PC has its end", "the other PC has its end, recorded before the pull"})
			{
				if (how.contains("other PC") && !end)
				{
					continue; // (it knows an order that began here)
				}
				String when = (end ? "the end, " : "the first fill, ") + how, x = h(String.valueOf(n++));
				Pc a = pc("A"), b = pc("B");
				a.waitsForOthers = !how.endsWith("the pull");
				for (Pc p : pcs)
				{
					p.seedEmpty("Torn", x);
					p.start();
					p.awaitUpgraded("Torn");
				}
				settle();
				a.login(x, "Torn");
				settle();
				long at = site.now();
				TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L).totalQty(3)
					.filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
				if (end)
				{
					a.rt.observe(x, order, at, at, Quality.LIVE).join();
				}
				site.advanceQuietly(120_000);
				a.offer(x, 4151, false, 3, 1_000);
				settle();
				a.logout(x);
				settle();
				a.stop();
				TradeRecord torn = order.toBuilder().filledQty(3).spent(2_700).state(TradeState.COMPLETE).updatedAt(at + 60_000).build(),
					next = torn.toBuilder().id(UUID.randomUUID().toString()).slot(6).totalQty(1).filledQty(1).spent(900).build();
				Files.write(journalOf(a, x), (com.flippingutilities.v2.model.RecordCodec.encode(torn).replaceAll("}$", ",\"@a\":" + site.now() + "}") + NL)
					.getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
				if (how.startsWith("its line"))
				{
					a.restart();
					settle();
					a.stop();
				}
				else if (how.startsWith("the other PC"))
				{
					site.advance(LEASE_OVER_MS);
					b.login(x, "Torn");
					settle();
					long now = site.now();
					b.rt.observe(x, new com.flippingutilities.v2.storage.fills.OfferSeen(torn.toBuilder().id("seen-" + x).createdAt(now).updatedAt(now).build(), 0, now,
						Quality.OFFLINE, com.flippingutilities.v2.storage.fills.OfferSeen.Start.OVER)).join();
					site.advanceQuietly(1_000);
					b.logout(x);
					settle();
					assertEquals(when, 3L, (long) b.localState(Collections.singleton(x)).fills.get(order.getId()));
				}
				PreAccountStore left = new PreAccountStore(Filepath.Unchecked.getRooted(a.root.resolve("accounts")), "killed",
					StoreOptions.builder().fsync(false).clock(site::now).build());
				for (TradeRecord t : new TradeRecord[]{torn, next})
				{
					left.add(x, new com.flippingutilities.v2.storage.fills.OfferSeen(t, t.getUpdatedAt(), t.getUpdatedAt(), Quality.LIVE,
						com.flippingutilities.v2.storage.fills.OfferSeen.Start.PLACED));
				}
				site.advance(LEASE_OVER_MS);
				a.restart();
				a.login(x, "Torn");
				settle();
				a.logout(x);
				settle();
				synchronized (refusals)
				{
					// (an open order is brought up to date at the login, before the pull; what the site has of it stands)
					refusals.removeIf(r -> how.contains("other PC") && r.contains(" FILLS_INCONSISTENT ") && r.contains(order.getId()));
				}
				site.advance(LEASE_OVER_MS);
				settle();
				pc("C").start();
				settle();
				check(when);
				for (Pc p : pcs)
				{
					Map<String, Long> units = p.localState(Collections.singleton(x)).fills;
					assertEquals(when + ", on " + p + ": the order", Long.valueOf(3), units.get(order.getId()));
					assertEquals(when + ", on " + p + ": the one after it", Long.valueOf(1), units.get(next.getId()));
					assertEquals(when + ", on " + p + ": with the sale", 3, units.size());
					assertEquals(when + ", on " + p, calculatedFresh(p, x), calculated(p, x));
				}
				startOver();
			}
		}
	}

	/**
	 * This PC saw an order's end without the site, which has other fills of it. They come on several pages, and the game shows the finished
	 * offer again between two of them, for the last time. Its units count once then. So do those of an order whose fill was cut off by a kill.
	 */
	@Test
	public void anOfferIsShownBetweenThePagesOfItsFills() throws Exception
	{
		boolean all = Boolean.getBoolean("v2.pages.all");
		int n = 7750, turn = 0;
		for (String first : new String[]{"2 fills there", "3 fills there", "still open here", "its fill was cut off", "it goes on here", "it went on there and goes on here"})
		{
			turn++;
			for (String then : new String[]{"", ", cut off", ", cut off and closed", ", logged out"})
			{
				if (System.getProperty("v2.pages.only") != null ? !(first + then).equals(System.getProperty("v2.pages.only").replace('_', ' ')) : turn++ % 4 != 1 && !all)
				{
					continue; // (all of them take five minutes)
				}
				boolean more = true;
				for (int page = first.startsWith("it went") ? 2 : 1; more; page += all ? 1 : 2)
				{
					String when = first + ", shown at page " + page + then, x = h(String.valueOf(n++));
					Pc a = pc("A"), b = pc("B");
					for (Pc p : pcs)
					{
						p.seedEmpty("Torn", x);
						p.start();
						p.awaitUpgraded("Torn");
					}
					settle();
					a.login(x, "Torn");
					settle();
					long at = site.now();
					TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L).totalQty(9)
						.filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
					a.rt.observe(x, order, at, at, Quality.LIVE).join();
					a.logout(x);
					settle();
					site.advance(LEASE_OVER_MS);
					settle();
					a.net.offline = true;
					boolean since = first.startsWith("it went");
					if (since)
					{
						a.login(x, "Torn");
						a.rt.observe(x, order.toBuilder().filledQty(2).spent(1_800).updatedAt(site.now()).build(), 0, site.now(), Quality.OFFLINE).join();
						a.logout(x);
						settle(a);
						site.advance(60_000);
					}
					boolean cut = first.startsWith("its fill");
					boolean goesOn = first.endsWith("goes on here");
					int[] there = cut ? new int[0] : first.startsWith("2") ? new int[]{2, 9} : goesOn ? new int[]{2, 3, 4} : new int[]{2, 3, 9};
					b.login(x, "Torn");
					settle();
					for (int units : there)
					{
						site.advance(3_600_000);
						b.rt.observe(x, order.toBuilder().filledQty(units).spent(900 * units).updatedAt(site.now())
							.state(units == 9 ? TradeState.COMPLETE : TradeState.ACTIVE).build(), since && units == 2 ? 0 : site.now(), site.now(),
							since && units == 2 ? Quality.OFFLINE : Quality.LIVE).join(); // (A saw those two)
						settle(b);
					}
					for (int i = 0; cut && i < 3; i++)
					{
						b.offer(x, 560, true, 1, 5);
						settle(b);
					}
					b.logout(x);
					settle(b);
					site.advance(LEASE_OVER_MS);
					settle(b);

					int seen = first.startsWith("still") || goesOn ? 5 : 9;
					TradeRecord end = order.toBuilder().filledQty(seen).spent(900 * seen).state(seen == 9 ? TradeState.COMPLETE : TradeState.ACTIVE)
						.updatedAt(site.now()).build();
					if (cut)
					{
						a.stop();
						Files.write(journalOf(a, x), (com.flippingutilities.v2.model.RecordCodec.encode(end).replaceAll("}$", ",\"@a\":" + site.now() + "}") + NL)
							.getBytes(StandardCharsets.UTF_8), java.nio.file.StandardOpenOption.APPEND);
						a.restart();
					}
					a.rt.otherPcsMs = 1;
					a.login(x, "Torn");
					if (!cut && !since)
					{
						a.rt.observe(x, end, 0, site.now(), Quality.OFFLINE).join();
					}
					TradeRecord shown = !goesOn ? end : end.toBuilder().filledQty(9).spent(8_100).state(TradeState.COMPLETE).build();
					int[] pages = {0, 0};
					int stop = page;
					a.net.pageLimit = 1;
					a.net.afterPull = () ->
					{
						if (++pages[0] == stop)
						{
							boolean live = goesOn && !since;
							a.rt.observe(x, shown, live ? site.now() : 0, site.now(), live ? Quality.LIVE : Quality.OFFLINE);
							if (then.endsWith("logged out"))
							{
								a.logout(x);
							}
							a.net.offline = then.startsWith(", cut off");
						}
						pages[1] = Math.max(pages[1], a.localState(Collections.singleton(x)).fills.get(order.getId()).intValue());
					};
					a.net.offline = false;
					site.advance(600_000);
					settle(a);
					a.net.pageLimit = Integer.MAX_VALUE;
					more = pages[0] >= stop;
					if (then.endsWith("closed"))
					{
						a.stop();
						a.restart();
					}
					a.net.offline = false;
					site.advance(600_000);
					settle();
					a.net.afterPull = null;
					if (!then.endsWith("logged out"))
					{
						a.logout(x);
					}
					settle();
					assertTrue(when + ": " + pages[1] + " in between", pages[1] <= 9);
					refusals.clear();
					site.advance(LEASE_OVER_MS);
					settle();
					check(when);
					for (Pc p : pcs)
					{
						assertEquals(when + ", on " + p, Long.valueOf(goesOn && !more ? since ? 4 : 5 : 9), p.localState(Collections.singleton(x)).fills.get(order.getId()));
						assertEquals(when + ", on " + p, calculatedFresh(p, x), calculated(p, x));
					}
					startOver();
				}
			}
		}
	}

	/**
	 * The same order goes on here to its end just before the pull breaks off, and then something happens to this PC. What waited has a number
	 * the site gave to another fill by then.
	 */
	@Test
	public void thePullBreaksOffWhereTheOrderEnds() throws Exception
	{
		int n = 7820;
		for (String then : new String[]{"", "killed", "closed for days", "signed out for days", "never logged in again"})
		{
			for (int page = 1; page <= 3; page++)
			{
				String when = "page " + page + ", " + then, x = h(String.valueOf(n++));
				Pc a = pc("A"), b = pc("B");
				for (Pc p : pcs)
				{
					p.seedEmpty("Torn", x);
					p.start();
					p.awaitUpgraded("Torn");
					p.rt.otherPcsMs = 1;
				}
				settle();
				a.login(x, "Torn");
				settle();
				long at = site.now();
				TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L).totalQty(9)
					.filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
				a.rt.observe(x, order, at, at, Quality.LIVE).join();
				a.logout(x);
				settle();
				site.advance(LEASE_OVER_MS);
				settle();
				a.net.offline = true;
				b.login(x, "Torn");
				settle();
				for (int units = 2; units <= 4; units++)
				{
					site.advance(3_600_000);
					b.rt.observe(x, order.toBuilder().filledQty(units).spent(900 * units).updatedAt(site.now()).build(), site.now(), site.now(), Quality.LIVE).join();
					settle(b);
				}
				b.logout(x);
				settle(b);
				site.advance(LEASE_OVER_MS);
				settle(b);

				a.login(x, "Torn");
				a.rt.observe(x, order.toBuilder().filledQty(5).spent(4_500).updatedAt(site.now()).build(), 0, site.now(), Quality.OFFLINE).join();
				site.advanceQuietly(60_000);
				int[] pages = {0};
				int stop = page;
				a.net.pageLimit = 1;
				a.net.afterPull = () ->
				{
					if (++pages[0] == stop)
					{
						a.rt.observe(x, order.toBuilder().filledQty(9).spent(8_100).state(TradeState.COMPLETE).updatedAt(site.now()).build(), site.now(), site.now(),
							Quality.LIVE).join();
						a.net.offline = true;
					}
				};
				a.net.offline = false;
				site.advance(600_000);
				settle(a);
				assertTrue(when + ": " + pages[0], pages[0] >= stop);
				a.net.afterPull = null;
				String next = null;
				if (then.startsWith("signed out"))
				{
					a.engine.logout();
					a.signedIn = false;
					site.advanceQuietly(60_000);
					next = UUID.randomUUID().toString();
					a.rt.observe(x, order.toBuilder().id(next).createdAt(site.now()).filledQty(3).spent(2_700).updatedAt(site.now()).build(), site.now(), site.now(),
						Quality.LIVE).join();
				}
				if (then.equals("killed"))
				{
					a.crash();
					a.restart();
					a.login(x, "Torn");
				}
				else if (then.startsWith("never"))
				{
					a.logout(x);
					settle(a);
					a.stop();
					a.restart();
				}
				for (int day = 0; then.endsWith("days") && day < 3; day++)
				{
					a.stop();
					site.advance(24 * 3_600_000L);
					a.restart();
					a.login(x, "Torn");
					settle(a);
				}
				a.signedIn = true;
				a.net.offline = false;
				a.net.pageLimit = Integer.MAX_VALUE;
				for (int i = 0; i < 4; i++)
				{
					site.advance(LEASE_OVER_MS);
					settle();
					if (i == 1 && !then.startsWith("never"))
					{
						a.logout(x);
					}
				}
				refusals.clear();
				check(when);
				for (Pc p : pcs)
				{
					Map<String, Long> units = p.localState(Collections.singleton(x)).fills;
					assertEquals(when + ", on " + p, Long.valueOf(9), units.get(order.getId()));
					assertEquals(when + ", the next order, on " + p, next == null ? null : (Long) 3L, next == null ? null : units.get(next));
					assertEquals(when + ", on " + p, calculatedFresh(p, x), calculated(p, x));
				}
				startOver();
			}
		}
	}

	/**
	 * The order both PCs know ends on B, the same is placed again, and A takes that for the first. A's pull brings the end, and breaks off
	 * while the second one goes on. Its player logs out before the rest of it comes: what filled is the second order's all the same.
	 */
	@Test
	public void theNextOrderGoesOnWhereThePullBreaksOff() throws Exception
	{
		int n = 7860;
		for (int ended : new int[]{6, 9})
		{
			for (String then : new String[]{"stays", "killed", "logs out", "logs out and closes", "logs out, and in again later"})
			{
				for (int page = 1; page <= 4; page++)
				{
					if ((then.equals("stays") || then.endsWith("later")) && page != 2)
					{
						continue;
					}
					String when = "the first ended with " + ended + ", page " + page + ", " + then, x = h(String.valueOf(n++));
					Pc a = pc("A"), b = pc("B");
					for (Pc p : pcs)
					{
						p.seedEmpty("Torn", x);
						p.start();
						p.awaitUpgraded("Torn");
						p.rt.otherPcsMs = 1;
					}
					settle();
					a.login(x, "Torn");
					settle();
					long at = site.now();
					TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L)
						.totalQty(9).filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
					a.rt.observe(x, order, at, at, Quality.LIVE).join();
					a.logout(x);
					settle();
					site.advance(LEASE_OVER_MS);
					settle();

					a.net.offline = true;
					b.login(x, "Torn");
					settle();
					for (int units : new int[]{2, 3, 4, 5, ended})
					{
						site.advanceQuietly(3_600_000);
						b.rt.observe(x, upTo(order, units, units < 6 ? TradeState.ACTIVE : units == 9 ? TradeState.COMPLETE
							: TradeState.CANCELLED), site.now(), site.now(), Quality.LIVE).join();
						settle(b);
					}
					b.logout(x);
					settle(b);
					site.advance(LEASE_OVER_MS);
					settle(b);

					a.login(x, "Torn");
					site.advanceQuietly(3_600_000);
					a.rt.observe(x, upTo(order, 3, TradeState.ACTIVE), at + 1, site.now(), Quality.OFFLINE).join();
					site.advanceQuietly(3_600_000);
					a.rt.observe(x, upTo(order, 4, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
					settle(a);
					site.advanceQuietly(3_600_000);
					int[] pages = {0};
					int stop = page;
					a.net.pageLimit = 1;
					a.net.afterPull = () ->
					{
						if (++pages[0] == stop)
						{
							a.rt.observe(x, upTo(order, 7, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE);
							a.rt.read(() -> null).join();
							a.net.offline = true;
						}
					};
					a.net.offline = false;
					site.advance(600_000);
					settle(a);
					assertTrue(when + ": " + pages[0], pages[0] >= stop);
					a.net.afterPull = null;
					if (then.equals("killed"))
					{
						a.crash();
						a.restart();
						a.login(x, "Torn");
					}
					else if (then.startsWith("logs out"))
					{
						a.logout(x);
						settle(a);
						if (then.endsWith("closes"))
						{
							a.stop();
							a.restart();
						}
					}
					a.net.offline = false;
					a.net.pageLimit = Integer.MAX_VALUE;
					for (int i = 0; i < 4; i++)
					{
						site.advance(LEASE_OVER_MS);
						settle();
						if (i == 1)
						{
							if (then.endsWith("later"))
							{
								a.login(x, "Torn");
								a.rt.observe(x, upTo(order, 7, TradeState.ACTIVE), site.now(), site.now(), Quality.OFFLINE).join();
								settle();
							}
							a.logout(x);
						}
					}
					refusals.clear();
					check(when);
					for (Pc p : pcs)
					{
						Map<String, Long> units = new TreeMap<>(p.localState(Collections.singleton(x)).fills);
						assertEquals(when + ", the first on " + p + ": " + units, Long.valueOf(ended), units.remove(order.getId()));
						assertEquals(when + ", the second on " + p, Collections.singletonList(7L), new ArrayList<>(units.values()));
						assertEquals(when + ", on " + p, calculatedFresh(p, x), calculated(p, x));
					}
					startOver();
				}
			}
		}
	}

	private TradeRecord upTo(TradeRecord order, int units, TradeState state)
	{
		return order.toBuilder().filledQty(units).spent(order.getOfferPrice() * units).state(state).updatedAt(site.now()).build();
	}

	/**
	 * {@link #theNextOrderGoesOnWhereThePullBreaksOff} with two clients on the PC: one syncs and finds the two orders under one id, the other
	 * one plays the second of them. What that one records meanwhile comes through the inbox, under the first order's id and with numbers the
	 * site has other fills under ({@link LateUnits}).
	 */
	@Test
	public void anotherClientOfThisPcPlaysTheNextOrder() throws Exception
	{
		int n = 7890;
		for (String how : new String[]{"6, plays on", "9, plays on, no break", "9, logs out", "6, closes", "9, killed", "6, the one that syncs is killed",
			"one order, plays on", "one order, closes", "6, their numbers are taken meanwhile", "6, plays on, seen while it waits", "9, plays on, seen while it waits",
			"6, seen while it waits, completes just after", "9, seen while it waits, completes just after", "9, completes just after"})
		{
			String x = h(String.valueOf(n++));
			Pc a = pc("A"), b = pc("B");
			for (Pc p : pcs)
			{
				p.seedEmpty("Torn", x);
				p.start();
				p.awaitUpgraded("Torn");
				p.rt.otherPcsMs = 1;
			}
			settle();
			Pc plays = pcOn(a);
			plays.net.offline = true;
			plays.start();
			plays.rt.otherPcsMs = 1;
			assertFalse(plays.rt.isWriter());
			awaitTrue(how, () -> plays.rt.upgraded(x));
			a.login(x, "Torn");
			long at = site.now();
			TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L)
				.totalQty(9).filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
			a.rt.observe(x, order, at, at, Quality.LIVE).join();
			a.logout(x);
			settle(a, b);
			site.advance(LEASE_OVER_MS);
			settle(a, b);

			a.net.offline = true;
			b.login(x, "Torn");
			boolean one = how.startsWith("one order"), taken = how.contains("taken");
			int ended = one ? 5 : how.charAt(0) - '0';
			for (int units : one ? new int[]{2, 3, 4, 5} : new int[]{2, 3, 4, 5, ended})
			{
				site.advanceQuietly(3_600_000);
				b.rt.observe(x, upTo(order, units, units < 6 ? TradeState.ACTIVE : units == 9 ? TradeState.COMPLETE : TradeState.CANCELLED), site.now(),
					site.now(), Quality.LIVE).join();
				settle(b);
			}
			b.logout(x);
			settle(b);
			site.advance(LEASE_OVER_MS);
			settle(b);

			plays.login(x, "Torn");
			int last = one ? 6 : 3;
			if (!taken)
			{
				site.advanceQuietly(3_600_000);
				plays.rt.observe(x, upTo(order, last, TradeState.ACTIVE), at + 1, site.now(), Quality.OFFLINE).join();
				site.advanceQuietly(3_600_000);
				plays.rt.observe(x, upTo(order, ++last, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
				recordedBy(plays, a);
			}
			site.advanceQuietly(3_600_000);
			int[] pages = {0};
			int next = one ? 8 : 7;
			boolean goesOff = !how.endsWith("no break") && !taken, later = how.contains("while it waits");
			a.net.pageLimit = 1;
			a.net.afterPull = () ->
			{
				pages[0]++;
				if (taken && pages[0] == 1)
				{
					plays.rt.observe(x, upTo(order, 3, TradeState.ACTIVE), at + 1, site.now(), Quality.OFFLINE).join();
				}
				if (pages[0] == (taken ? 4 : 2))
				{
					if (!later)
					{
						plays.rt.observe(x, upTo(order, next, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
						recordedBy(plays, a);
					}
					a.net.offline = goesOff;
				}
			};
			a.net.offline = false;
			site.advance(600_000);
			settle(a);
			a.net.afterPull = null;
			if (goesOff)
			{
				assertTrue(how, a.rt.read(() -> LedgerSync.fillsComing(a.rt.accountRuntime(x).store.state(), order.getId())).join());
			}
			if (how.endsWith("logs out"))
			{
				plays.logout(x);
			}
			else if (how.endsWith("closes"))
			{
				plays.stop();
				pcs.remove(plays);
			}
			else if (how.endsWith("killed"))
			{
				Pc dies = how.contains("syncs") ? a : plays;
				dies.crash();
				if (dies == a)
				{
					awaitTrue(how, () -> plays.rt.isWriter());
				}
				dies.restart();
				awaitTrue(how, () -> dies.rt.upgraded(x));
				if (dies == plays)
				{
					plays.login(x, "Torn");
				}
			}
			boolean[] after = {false};
			if (later)
			{
				// (the first one ended with as many units or more, so this can look like the order that ended)
				site.advanceQuietly(3_600_000);
				plays.rt.observe(x, upTo(order, next, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
				recordedBy(plays, a);
			}
			if (how.endsWith("just after"))
			{
				// (before the client that plays has looked at the files again)
				a.ledger.settledForTest = () ->
				{
					after[0] = true;
					plays.rt.observe(x, upTo(order, 9, TradeState.COMPLETE), site.now(), site.now(), Quality.LIVE).join();
				};
			}
			for (Pc p : pcs)
			{
				p.net.offline = false;
				p.net.pageLimit = Integer.MAX_VALUE;
			}
			for (int i = 0; i < 3; i++)
			{
				site.advance(LEASE_OVER_MS);
				if (later || how.endsWith("just after"))
				{
					settle(a, b); // (the client that plays looks by its own timer, which can be long after this)
				}
				else
				{
					settle();
				}
			}
			int units = after[0] ? 9 : next;
			assertEquals(how, how.endsWith("just after"), after[0]);
			if (later || after[0])
			{
				// (nothing more is seen of it)
				plays.logout(x);
				recordedBy(plays, a);
			}
			else if (pcs.contains(plays) && !how.endsWith("logs out"))
			{
				units = 9;
				Quality seen = how.endsWith("killed") ? Quality.OFFLINE : Quality.LIVE;
				plays.rt.observe(x, upTo(order, 9, TradeState.COMPLETE), site.now(), site.now(), seen).join();
				recordedBy(plays, plays.rt.isWriter() ? plays : a);
				plays.logout(x);
			}
			rounds(4, LEASE_OVER_MS);
			refusals.clear();
			check(how);
			for (Pc p : pcs)
			{
				Map<String, Long> has = new TreeMap<>(p.localState(Collections.singleton(x)).fills);
				assertEquals(how + ", the first on " + p + ": " + has, Long.valueOf(one ? units : ended), has.remove(order.getId()));
				assertEquals(how + ", the second on " + p, one ? Collections.emptyList() : Collections.singletonList((long) units), new ArrayList<>(has.values()));
				assertEquals(how + ", on " + p, calculatedFresh(p, x), calculated(p, x));
			}
			startOver();
		}
	}

	/**
	 * The other client records units of an order while the site's fills of it are on their way, and takes over when the one that syncs closes or
	 * is killed: what came in has the numbers of its next fills.
	 */
	@Test
	public void theClientThatPlaysTakesOver() throws Exception
	{
		int n = 7_970;
		for (String how : new String[]{"closes", "is killed", "closes, and it logs out"})
		{
			String x = h(String.valueOf(n++));
			Pc a = pc("A"), b = pc("B");
			for (Pc p : pcs)
			{
				p.seedEmpty("Over", x);
				p.start();
				p.awaitUpgraded("Over");
				p.rt.otherPcsMs = 1;
			}
			settle();
			Pc plays = pcOn(a);
			plays.net.offline = true;
			plays.start();
			plays.rt.otherPcsMs = 1;
			awaitTrue(how, () -> plays.rt.upgraded(x));
			a.login(x, "Over");
			long at = site.now();
			TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L)
				.totalQty(9).filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
			a.rt.observe(x, order, at, at, Quality.LIVE).join();
			a.logout(x);
			settle(a, b);
			site.advance(LEASE_OVER_MS);
			settle(a, b);
			a.net.offline = true;
			b.login(x, "Over");
			for (int units = 2; units < 6; units++)
			{
				site.advanceQuietly(3_600_000);
				b.rt.observe(x, upTo(order, units, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
				settle(b);
			}
			b.logout(x);
			settle(b);
			site.advance(LEASE_OVER_MS);
			settle(b);

			plays.login(x, "Over");
			site.advanceQuietly(3_600_000);
			plays.rt.observe(x, upTo(order, 5, TradeState.ACTIVE), at + 1, site.now(), Quality.OFFLINE).join();
			recordedBy(plays, a);
			site.advanceQuietly(3_600_000);
			int[] pages = {0};
			a.net.afterPull = () ->
			{
				if (++pages[0] == 1)
				{
					plays.rt.observe(x, upTo(order, 7, TradeState.ACTIVE), site.now(), site.now(), Quality.LIVE).join();
					site.advanceQuietly(3_700_000);
					plays.rt.tickNow().join();
				}
			};
			a.net.offline = false;
			site.advanceQuietly(600_000);
			a.tick();
			a.net.afterPull = null;
			if (how.startsWith("closes"))
			{
				a.stop();
			}
			else
			{
				a.crash();
			}
			pcs.remove(a);
			awaitTrue(how, () -> plays.rt.isWriter());
			site.advanceQuietly(3_600_000);
			plays.rt.observe(x, upTo(order, 9, TradeState.COMPLETE), site.now(), site.now(), Quality.LIVE).join();
			recordedBy(plays, plays);
			if (how.endsWith("logs out"))
			{
				plays.logout(x);
			}
			plays.net.offline = false;
			for (int i = 0; i < 3; i++)
			{
				site.advance(LEASE_OVER_MS);
				settle();
			}
			rounds(4, LEASE_OVER_MS);
			refusals.clear();
			check(how);
			for (Pc p : pcs)
			{
				assertEquals(how + ", " + p, Collections.singletonMap(order.getId(), 9L), p.localState(Collections.singleton(x)).fills);
				assertEquals(how + ", " + p, calculatedFresh(p, x), calculated(p, x));
			}
			startOver();
		}
	}

	/**
	 * What {@link LateUnits} does with each batch of the other client, whenever it comes: before the site's fills are complete, after that, and
	 * when it comes under a number that another PC's fill took meanwhile. Each one can be read twice.
	 */
	@Test
	public void whatAnotherClientRecordedComesLate() throws Exception
	{
		Pc a = pc("A"), b = pc("B");
		String x = h("7889");
		for (Pc p : pcs)
		{
			p.seedEmpty("Late", x);
			p.start();
			p.awaitUpgraded("Late");
			p.rt.otherPcsMs = 1;
		}
		settle();
		a.login(x, "Late");
		long at = site.now();
		TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L)
			.totalQty(9).filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
		a.rt.observe(x, order, at, at, Quality.LIVE).join();
		a.logout(x);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
		a.net.offline = true;
		b.login(x, "Late");
		for (int units : new int[]{2, 3, 6})
		{
			site.advanceQuietly(3_600_000);
			b.rt.observe(x, upTo(order, units, units < 6 ? TradeState.ACTIVE : TradeState.CANCELLED), site.now(), site.now(), Quality.LIVE).join();
			settle(b);
		}
		b.logout(x);
		settle(b);
		site.advance(LEASE_OVER_MS);
		settle(b);
		a.net.offline = false;
		settle(a);
		assertEquals(Long.valueOf(6), a.localState(Collections.singleton(x)).fills.get(order.getId()));
		// the other client saw 4 units of the next order, under the first one's id, and didn't know of any of that
		site.advanceQuietly(3_600_000);
		FillRecord first = FillRecord.builder().tradeId(order.getId()).seq(1).account(x).itemId(4151).buy(true).qty(3).spent(2_700).atMin(at)
			.atMax(site.now()).quality(Quality.OFFLINE).build();
		List<LedgerRecord> four = Arrays.asList(upTo(order, 4, TradeState.ACTIVE), first);
		assertEquals("another fill has its number", Collections.emptyList(), late(a, x, four));
		assertEquals("read twice", Collections.emptyList(), late(a, x, four));
		site.advanceQuietly(3_600_000);
		List<LedgerRecord> five = Arrays.asList(upTo(order, 5, TradeState.ACTIVE), first.toBuilder().seq(2).qty(1).spent(900).atMin(site.now()).atMax(site.now())
			.quality(Quality.LIVE).build());
		assertEquals("until every fill is here", Collections.emptyList(), late(a, x, five));
		assertEquals("read twice", Collections.emptyList(), late(a, x, five));
		site.advance(600_000);
		settle(a);
		Map<String, Long> units = new TreeMap<>(a.localState(Collections.singleton(x)).fills);
		assertEquals(Long.valueOf(6), units.remove(order.getId()));
		assertEquals(Collections.singletonList(5L), new ArrayList<>(units.values()));
		// it wrote this before it knew
		String own = units.keySet().iterator().next();
		site.advanceQuietly(3_600_000);
		List<LedgerRecord> eight = Arrays.asList(upTo(order, 8, TradeState.ACTIVE), first.toBuilder().seq(3).qty(3).atMin(site.now()).atMax(site.now())
			.quality(Quality.LIVE).build());
		// (the player's client of this PC let the account go, so nothing says that more can come: as if it had not)
		a.rt.read(() ->
		{
			LateUnits.note(a.rt.accountRuntime(x).store.state(), order.getId(), own);
			return null;
		}).join();
		List<LedgerRecord> now = late(a, x, eight);
		assertEquals(own, ((TradeRecord) now.get(0)).getId());
		assertEquals(own + "#3", ((FillRecord) now.get(1)).getTradeId() + "#" + ((FillRecord) now.get(1)).getQty());
		assertEquals("read twice", Collections.emptyList(), late(a, x, eight));
		assertEquals("older ones", Collections.emptyList(), late(a, x, five));
		// it knows: from now on the first id is the first order's
		TradeRecord known = ((TradeRecord) now.get(0)).toBuilder().updatedAt(site.now() + 1).build();
		assertEquals(Collections.singletonList(known), late(a, x, Collections.singletonList(known)));
		assertNull(a.rt.read(() -> LateUnits.otherId(a.rt.accountRuntime(x).store.state(), order.getId())).join());
		site.advance(LEASE_OVER_MS);
		settle();
		rounds();
		refusals.clear();
		check("late");
		assertEquals(Long.valueOf(6), b.localState(Collections.singleton(x)).fills.get(order.getId()));
		assertEquals(Long.valueOf(8), b.localState(Collections.singleton(x)).fills.get(own));
		assertEquals(calculatedFresh(a, x), calculated(a, x));
	}

	/**
	 * One order that both PCs saw units of. The other client of this PC counted from the fills of it that made way for the site's, and writes
	 * what it saw beyond them just after they are settled: the order has as many units as its line says, whatever number the fill has.
	 */
	@Test
	public void whatAnotherClientCountedFromFillsThatMadeWay() throws Exception
	{
		int n = 7_990;
		// who plays first, what this PC saw, what the other one saw: the first of the second one is what its login found
		for (Object[] saw : new Object[][]{{"this one", new int[]{3, 4}, new int[]{4, 5}}, {"this one", new int[]{3, 4}, new int[]{5}},
			{"the other one", new int[]{4, 5}, new int[]{2, 3}}})
		{
			String how = saw[0] + " first, " + Arrays.toString((int[]) saw[1]) + " and " + Arrays.toString((int[]) saw[2]), x = h(String.valueOf(n++));
			Pc a = pc("A"), b = pc("B");
			for (Pc p : pcs)
			{
				p.seedEmpty("Late", x);
				p.start();
				p.awaitUpgraded("Late");
				p.rt.otherPcsMs = 1;
			}
			settle();
			a.login(x, "Late");
			long at = site.now();
			TradeRecord order = TradeRecord.builder().id(UUID.randomUUID().toString()).account(x).itemId(4151).buy(true).slot(5).offerPrice(900L)
				.totalQty(9).filledQty(1).spent(900).state(TradeState.ACTIVE).createdAt(at - 1_000).updatedAt(at).source("plugin").build();
			a.rt.observe(x, order, at, at, Quality.LIVE).join();
			a.logout(x);
			settle();
			site.advance(LEASE_OVER_MS);
			settle();
			a.net.offline = true;
			long had = 0, out = 0;
			for (Pc p : saw[0].equals("this one") ? new Pc[]{a, b} : new Pc[]{b, a})
			{
				p.login(x, "Late");
				boolean login = had > 0;
				for (int units : (int[]) saw[p == a ? 1 : 2])
				{
					site.advanceQuietly(3_700_000);
					p.rt.observe(x, upTo(order, units, TradeState.ACTIVE), login ? at + 1 : site.now(), site.now(), login ? Quality.OFFLINE : Quality.LIVE).join();
					site.advanceQuietly(3_700_000);
					p.rt.tickNow().join();
					had = Math.max(had, units);
					login = false;
				}
				p.logout(x);
				out = p == a ? site.now() : out;
				site.advance(LEASE_OVER_MS);
				settle(b);
			}
			site.advance(LEASE_OVER_MS);
			settle(b);
			a.net.offline = false;
			settle(a);
			assertEquals(how, Collections.singletonMap(order.getId(), had), a.localState(Collections.singleton(x)).fills);
			int[] mine = (int[]) saw[1];
			long more = 7 - mine[mine.length - 1];
			site.advanceQuietly(3_600_000);
			List<LedgerRecord> seven = Arrays.asList(upTo(order, 7, TradeState.ACTIVE), FillRecord.builder().tradeId(order.getId()).seq(3).account(x)
				.itemId(4151).buy(true).qty(more).spent(900 * more).atMin(out).atMax(site.now()).quality(Quality.OFFLINE).build());
			for (int i = 0; i < 2; i++)
			{
				late(a, x, seven); // (a batch can be read twice)
				site.advance(600_000);
				settle(a);
				assertEquals(how, Collections.singletonMap(order.getId(), 7L), a.localState(Collections.singleton(x)).fills);
			}
			site.advance(LEASE_OVER_MS);
			settle();
			rounds();
			refusals.clear();
			check(how);
			for (Pc p : Arrays.asList(a, b))
			{
				assertEquals(how + ", " + p, Collections.singletonMap(order.getId(), 7L), p.localState(Collections.singleton(x)).fills);
				assertEquals(how + ", " + p, calculatedFresh(p, x), calculated(p, x));
			}
			startOver();
		}
	}

	/** A batch of another client, as the inbox brings it: what is journaled of it now. */
	private List<LedgerRecord> late(Pc p, String x, List<LedgerRecord> batch) throws Exception
	{
		return p.rt.read(() ->
		{
			List<AccountStore.Append> in = new ArrayList<>();
			batch.forEach(r -> in.add(new AccountStore.Append(r, site.now(), null)));
			List<AccountStore.Append> now = LateUnits.judged(p.rt.accountRuntime(x), p.rt.ledgerStore().dead(x), in, false);
			List<LedgerRecord> out = now.stream().map(AccountStore.Append::getRecord).collect(java.util.stream.Collectors.toList());
			if (!out.isEmpty())
			{
				p.rt.engine().appendAt(x, out, now.stream().map(AccountStore.Append::getArrivedAt).collect(java.util.stream.Collectors.toList())).join();
			}
			return out;
		}).join();
	}

	/** The player's client records what it buffered, and the one that writes the journal reads it. */
	private void recordedBy(Pc plays, Pc writes)
	{
		site.advanceQuietly(20_000);
		plays.rt.tickNow().join();
		writes.rt.tickNow().join();
	}

	private static Path journalOf(Pc p, String account) throws IOException
	{
		try (java.util.stream.Stream<Path> s = Files.list(p.root.resolve("accounts").resolve(account)))
		{
			return s.filter(f -> f.getFileName().toString().matches("journal-.*[.]jsonl")).max(java.util.Comparator.naturalOrder()).get();
		}
	}

	// ================================================================== requests

	/**
	 * What one PC asks of the site in half an hour of play, by route: the plugin's own 5 s tick, and an offer that changes
	 * every so often. Printed as requests an hour.
	 */
	@Test
	public void requestsOfHalfAnHour() throws Exception
	{
		int n = 7100;
		for (long every : new long[]{-1, 0, 60_000, 15_000})
		{
			Pc a = pc("R" + n);
			String x = h(String.valueOf(n));
			a.seedEmpty("Counter" + n, x);
			n++;
			a.start();
			a.awaitUpgraded("Counter" + (n - 1));
			if (every >= 0)
			{
				a.login(x, "Counter" + (n - 1));
			}
			settle(a);
			a.engine.tick(); // (what settling still asked for)
			a.net.routes.clear();
			Life life = new Life(a, x);
			for (long t = 0; t < 30 * 60_000; t += 5_000)
			{
				if (every > 0 && t % every == 0)
				{
					life.next();
					a.engine.recorded();
				}
				a.engine.tick();
				site.advance(5_000);
			}
			String what = every < 0 ? "logged out" : every == 0 ? "idle" : "a change every " + every / 1000 + " s";
			Map<String, Integer> hour = new TreeMap<>();
			a.net.routes.forEach((r, c) -> hour.put(r, c * 2));
			int sum = hour.values().stream().mapToInt(i -> i).sum();
			System.out.println("[requests] " + kind + ", " + what + ": " + sum + " an hour " + hour);
			assertTrue(what + ": " + hour, sum <= (every < 0 ? 12 : every == 0 ? 26 : every == 60_000 ? 110 : 300));
			settle(a);
			assertEquals("everything is on the site", life.done, a.localState(Collections.singleton(x)).fills.size());
			a.stop();
		}
		check("counted");
	}

	/**
	 * Two PCs that sync at the plugin's own pace (nobody asks for a round): each trades an account of its own, then one
	 * crashes in the middle of a trade and the other goes on with its account. Nothing lost, nothing counted twice.
	 */
	@Test
	public void twoPcsAtTheirOwnPaceAndACrash() throws Exception
	{
		Pc a = pc("A");
		Pc b = pc("B");
		String x = h("7201"), y = h("7202");
		a.seedEmpty("PaceX", x);
		b.seedEmpty("PaceY", y);
		a.start();
		b.start();
		a.awaitUpgraded("PaceX");
		b.awaitUpgraded("PaceY");
		a.login(x, "PaceX");
		b.login(y, "PaceY");
		Life ax = new Life(a, x), by = new Life(b, y);
		for (int i = 0; i < 240; i++)
		{
			site.advance(5_000);
			if (random.nextInt(4) == 0)
			{
				ax.next();
				a.engine.recorded();
			}
			if (random.nextInt(4) == 0)
			{
				by.next();
				b.engine.recorded();
			}
			a.engine.tick();
			b.engine.tick();
		}
		assertTrue(a.engine.isWriter(x) && b.engine.isWriter(y));
		// each has the other's trades, at most a renewal late
		assertTrue(b.localState(Collections.singleton(x)).fills.size() >= ax.done - 10);
		ax.next();
		ax.next();
		a.crash();
		b.logout(y);
		b.login(x, "PaceX");
		Life bx = new Life(b, x);
		long at = site.now();
		long wrote = 0;
		for (int i = 0; i < 120; i++)
		{
			site.advance(5_000);
			if (i % 5 == 0)
			{
				bx.next();
				b.engine.recorded();
			}
			b.engine.tick();
			if (wrote == 0 && b.engine.isWriter(x))
			{
				wrote = site.now();
			}
		}
		assertTrue("B writes the account after " + (wrote - at) / 1000 + " s", wrote > 0 && wrote - at <= FakeSyncServer.TTL_MS + 10_000);
		settle();
		check("B alone");
		a.restart();
		a.login(x, "PaceX");
		for (int i = 0; i < 60; i++)
		{
			site.advance(5_000);
			a.engine.tick();
			b.engine.tick();
		}
		settle();
		check("A is back");
		assertTrue("every order once", b.localState(Collections.singleton(x)).duplicates.isEmpty());
		assertEquals(ax.done + bx.done, b.localState(Collections.singleton(x)).fills.size());
	}

	/** One offer after another: placed, partly filled, complete; a buy, then its sale. */
	private final class Life
	{
		private final Pc pc;
		private final String account;
		private TradeRecord now;
		private int step;
		/** Offers with a fill. */
		int done;

		Life(Pc pc, String account)
		{
			this.pc = pc;
			this.account = account;
		}

		void next()
		{
			long at = site.now();
			boolean buy = (step / 3) % 2 == 0;
			long price = buy ? 1_500_000 : 1_560_000;
			switch (step++ % 3)
			{
				case 0:
					now = TradeRecord.builder().id(UUID.randomUUID().toString()).account(account).itemId(4151).buy(buy).slot(buy ? 0 : 1)
						.offerPrice(price).totalQty(6).filledQty(0).spent(0L).state(TradeState.ACTIVE).createdAt(at).updatedAt(at)
						.source("plugin").build();
					break;
				case 1:
					done++;
					now = now.toBuilder().filledQty(2).spent(2 * price).updatedAt(at).build();
					break;
				default:
					now = now.toBuilder().filledQty(6).spent(6 * price).state(TradeState.COMPLETE).updatedAt(at).build();
			}
			pc.rt.observe(account, now, at, at, Quality.LIVE);
			pc.rt.syncNow().join();
			pc.rt.read(() -> null).join();
		}
	}

	// ================================================================== settling

	/** Every live PC syncs until a whole pass moves nothing. */
	private void settle() throws Exception
	{
		settle(pcs.stream().filter(p -> !p.down).toArray(Pc[]::new));
	}

	private void settle(Pc... only) throws Exception
	{
		int quiet = 0;
		for (int pass = 0; pass < 60; pass++)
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
		fail("sync didn't settle in 60 passes");
	}

	// ================================================================== PCs

	/**
	 * What a live trade would wait for a PC's ledger thread while it syncs: an empty ledger task every 20 ms, timed from
	 * submission to its end.
	 */
	private static final class HoldProbe implements AutoCloseable
	{
		private final java.util.concurrent.ScheduledExecutorService timer =
			java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
		private final List<Long> waits = java.util.Collections.synchronizedList(new ArrayList<>());

		HoldProbe(Pc p)
		{
			timer.scheduleWithFixedDelay(() ->
			{
				long s = System.nanoTime();
				p.rt.read(() -> null).join();
				waits.add((System.nanoTime() - s) / 1_000_000);
			}, 0, 20, java.util.concurrent.TimeUnit.MILLISECONDS);
		}

		@Override
		public void close() throws InterruptedException
		{
			timer.shutdown();
			timer.awaitTermination(1, java.util.concurrent.TimeUnit.MINUTES);
		}

		@Override
		public String toString()
		{
			List<Long> w = new ArrayList<>(waits);
			if (w.isEmpty())
			{
				return "no samples";
			}
			java.util.Collections.sort(w);
			long over = w.stream().filter(x -> x > 150).count();
			return String.format("worst %d ms, p99 %d ms, %d of %d over 150 ms", w.get(w.size() - 1),
				w.get(Math.min(w.size() - 1, (int) (w.size() * 0.99))), over, w.size());
		}
	}

	/** The plugin install id the next PCs share (a copied plugin folder), or null for their own. */
	static String sharedInstall;

	/** The profile folder the next PC shares, or null for its own. */
	private Path sharedRoot;

	/** A second client on that PC. */
	private Pc pcOn(Pc other) throws IOException
	{
		sharedRoot = other.root;
		try
		{
			return pc(other.name + "2");
		}
		finally
		{
			sharedRoot = null;
		}
	}

	private Pc pc(String name) throws IOException
	{
		return pc(name, user);
	}

	private Pc pc(String name, String siteUser) throws IOException
	{
		Pc p = new Pc(name, siteUser);
		pcs.add(p);
		return p;
	}

	final class Pc
	{
		/** Account records it sent, without those of an account the site refuses for being removed: that one is asked about daily. */
		int recordsTaken()
		{
			return net.accountRecords.get() - net.refusedRecords.get();
		}

		final String name;
		final Path root;
		/** The plugin install id (osrscloud.special) and this PC's machine fingerprint. */
		final String install;
		final String machine;
		/** The lease identity, as SyncV2Wiring derives it. */
		final String device;
		V2Runtime rt;
		LedgerSync ledger;
		SyncV2Engine engine;
		final Net net;
		long cursor;
		Map<String, Long> held = new TreeMap<>();
		boolean down = true;
		/** How far this PC's clock is ahead. */
		volatile long skew;
		/** A login's offers wait for the pull, as SyncV2Wiring has it (off: the other tests sync by hand). */
		boolean waitsForOthers;
		int pushed;
		/** Signed in to osrs.cloud with "Sync trades" on (SyncV2Wiring.enabled). Off at the start: no follow mode. */
		boolean signedIn = true;
		/** RuneLite's characters here: name to account hashes. */
		final Map<String, Set<String>> characters = new java.util.HashMap<>();
		/** Accounts the user deleted on this PC: it has nothing of them, whatever the others play. */
		final Set<String> deletedHere = new TreeSet<>();
		String lastTrade;
		private int slot;

		Pc(String name, String siteUser) throws IOException
		{
			this.name = name;
			this.root = sharedRoot != null ? sharedRoot : Files.createTempDirectory("e2e-pc-" + name + "-");
			this.install = sharedInstall != null ? sharedInstall : UUID.randomUUID().toString();
			this.machine = "machine-" + name + "-" + UUID.randomUUID().toString().substring(0, 8);
			this.device = DeviceIdentity.of(install, machine);
			this.net = new Net(site.transport(siteUser), this);
		}

		@Override
		public String toString()
		{
			return "PC " + name;
		}

		long now()
		{
			return site.now() + skew;
		}

		String seedFuzz(long seed, int trades, String hash) throws IOException
		{
			// trade ids are global on the site: each real run has its own
			long of = "real".equals(kind) ? Long.parseLong(run) : histories;
			V1FuzzGenerator.Result r = V1FuzzGenerator.generate(of == 0 ? seed : seed * 1_000_003L + of, trades);
			JsonObject file = new JsonParser().parse(r.json).getAsJsonObject();
			file.addProperty("accountId", hash);
			file.addProperty("lastModifiedAt", 1_700_000_000_000L + seed);
			Files.write(root.resolve(r.accountName + ".json"), file.toString().getBytes(StandardCharsets.UTF_8));
			return r.accountName;
		}

		/** The 1.x file of an account that never traded on this PC. */
		void seedEmpty(String displayName, String hash) throws IOException
		{
			JsonObject file = new JsonObject();
			file.add("trades", new com.google.gson.JsonArray());
			file.add("lastOffers", new JsonObject());
			file.add("recipeFlipGroups", new com.google.gson.JsonArray());
			file.addProperty("accountId", hash);
			file.addProperty("lastModifiedAt", 1_700_000_000_000L);
			Files.write(root.resolve(displayName + ".json"), file.toString().getBytes(StandardCharsets.UTF_8));
		}

		void copyCorpus(String name) throws IOException
		{
			Files.copy(RuntimeFixture.corpus().resolve(name + ".json"), root.resolve(name + ".json"));
		}

		/**
		 * A copy whose offers have ids of their own (the first 8 hex digits replaced): the same 1.x file uploaded by another
		 * site user in an earlier scenario on the same site would be refused (ID_OWNED_BY_OTHER_USER).
		 */
		void copyCorpus(String name, String idPrefix) throws IOException
		{
			String text = new String(Files.readAllBytes(RuntimeFixture.corpus().resolve(name + ".json")), StandardCharsets.UTF_8);
			text = text.replaceAll("(\"(?:offerUuid|uuid)\"\\s*:\\s*\")[0-9a-f]{8}", "$1" + idPrefix);
			Files.write(root.resolve(name + ".json"), text.getBytes(StandardCharsets.UTF_8));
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
				public SelfCheckMetrics metrics()
				{
					return metrics;
				}

				@Override
				public Map<String, Set<String>> characters()
				{
					return characters;
				}
			};
			rt = new V2Runtime(host, scheduler, StoreOptions.builder().fsync(false).clock(this::now).build());
			rt.folderOpWaitMs = 0; // (no other client on this PC has to leave a folder)
			if (signedIn)
			{
				// as V2Integration: follow mode from the start only when sync is on then
				rt.enableSyncFollow();
			}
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
					return signedIn;
				}

				@Override
				public boolean standby()
				{
					return !rt.isWriter();
				}

				@Override
				public Set<String> leftOut()
				{
					return rt.leftOut().refresh();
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
			}, this::now);
			if (waitsForOthers)
			{
				rt.setOtherPcs(new V2Runtime.OtherPcs()
				{
					@Override
					public java.util.concurrent.CompletableFuture<?> pull()
					{
						return engine.nextPull();
					}

					@Override
					public void push()
					{
						pushed++;
						engine.requestSync();
					}
				});
			}
			down = false;
		}

		/** One sync round now (what the 5 s tick does when work is waiting). */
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
			rt.onLogin(hash, displayName, site.now());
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
			rt.beforeLastPush();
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
					rt.close();
				}
				catch (RuntimeException e)
				{
					// next
				}
				down = true;
			}
		}

		/** A complete GE offer, observed live; returns {qty, spent}. */
		long[] offer(String hash, int item, boolean buy, long qty, long price)
		{
			long at = site.now();
			lastTrade = UUID.randomUUID().toString();
			// a partial fill first, then the rest: two fills
			long part = Math.max(1, qty / 2);
			TradeRecord t = TradeRecord.builder().id(lastTrade).account(hash).itemId(item).buy(buy).slot(slot).offerPrice(price)
				.totalQty(qty).filledQty(part).spent(part * price).state(part == qty ? TradeState.COMPLETE : TradeState.ACTIVE)
				.createdAt(at - 1000).updatedAt(at).source("plugin").build();
			rt.observe(hash, t, at, at, Quality.LIVE);
			if (part < qty)
			{
				site.advanceQuietly(1_000);
				long at2 = site.now();
				rt.observe(hash, t.toBuilder().filledQty(qty).spent(qty * price).state(TradeState.COMPLETE).updatedAt(at2).build(),
					at2, at2, Quality.LIVE);
			}
			slot = (slot + 1) % 8;
			rt.read(() -> null).join();
			site.advanceQuietly(1_000);
			return new long[]{qty, qty * price};
		}

		/** A complete GE offer for {@code spent} in all, its first {@code part} units seen by themselves. */
		void uneven(String hash, int item, boolean buy, long qty, long part, long spent)
		{
			long at = site.now();
			TradeRecord t = TradeRecord.builder().id(UUID.randomUUID().toString()).account(hash).itemId(item).buy(buy).slot(slot).offerPrice(spent / qty + (buy ? 1 : 0))
				.totalQty(qty).filledQty(qty).spent(spent).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).source("plugin").build();
			if (part > 0)
			{
				rt.observe(hash, t.toBuilder().filledQty(part).spent(spent * part / qty).state(TradeState.ACTIVE).build(), at, at, Quality.LIVE);
				site.advanceQuietly(1_000);
			}
			rt.observe(hash, t.toBuilder().updatedAt(site.now()).build(), site.now(), site.now(), Quality.LIVE);
			slot = (slot + 1) % 8;
			rt.read(() -> null).join();
			site.advanceQuietly(1_000);
		}

		void flip(String hash, int item, long qty, long buyPrice, long sellPrice)
		{
			offer(hash, item, true, qty, buyPrice);
			offer(hash, item, false, qty, sellPrice);
		}

		MigrationStatus await(String file, java.util.function.Predicate<MigrationStatus> p) throws InterruptedException
		{
			MigrationStatus[] out = new MigrationStatus[1];
			awaitTrue(file, () ->
			{
				MigrationStatus s = rt.statuses().get(file);
				if (s != null && s.getState() == MigrationStatus.State.FAILED)
				{
					throw new AssertionError("upgrade failed: " + s.getError() + "\n" + s.getDetails());
				}
				out[0] = s;
				return s != null && p.test(s);
			});
			return out[0];
		}

		MigrationStatus awaitUpgraded(String displayName) throws InterruptedException
		{
			MigrationStatus s = await(displayName + ".json", MigrationStatus::isUpgraded);
			rt.read(() -> null).join();
			return s;
		}

		void awaitWaiting(String displayName) throws InterruptedException
		{
			await(displayName + ".json", s -> s.getState() == MigrationStatus.State.WAITING);
		}

		/** What the journals hold for these accounts (dead lines left out). */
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
					// (fills of a trade it gave back stay in its journal: another account has the trade, and fills of the same name)
					Map<String, TradeRecord> trades = new java.util.HashMap<>();
					rt.ledgerStore().loadAll(a, (StoredRecord r) ->
					{
						if (r.getRecord() instanceof TradeRecord)
						{
							trades.merge(((TradeRecord) r.getRecord()).getId(), (TradeRecord) r.getRecord(),
								(x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
						}
					});
					rt.ledgerStore().loadAll(a, (StoredRecord r) ->
					{
						LedgerRecord rec = r.getRecord();
						if (rec instanceof FillRecord && trades.containsKey(((FillRecord) rec).getTradeId())
							&& trades.get(((FillRecord) rec).getTradeId()).isGivenBack())
						{
							return;
						}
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
				s.results.addAll(txns.keySet());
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

		boolean gaveAFileBack()
		{
			return rt.read(() -> rt.upgradedAccounts().stream().anyMatch(h -> rt.accountRuntime(h).store.state().gaveBack().size() > 0)).join();
		}

		List<TradeRecord> trades(String account)
		{
			return rt.read(() ->
			{
				Map<String, TradeRecord> out = new java.util.LinkedHashMap<>();
				rt.ledgerStore().loadAll(account, (StoredRecord r) ->
				{
					if (r.getRecord() instanceof TradeRecord && ((TradeRecord) r.getRecord()).getState() != TradeState.ACTIVE)
					{
						out.put(((TradeRecord) r.getRecord()).getId(), (TradeRecord) r.getRecord());
					}
				});
				return (List<TradeRecord>) new ArrayList<>(out.values());
			}).join();
		}

		/** The account's names as its record says. */
		List<String> names(String account)
		{
			AccountRecord r = rt.engine().account(account).join();
			List<String> out = new ArrayList<>();
			if (r != null)
			{
				r.getNames().forEach(n -> out.add(n.getName()));
			}
			return out;
		}

		/** The journal's trade record {@code id} of {@code account}, or null. */
		TradeRecord trade(String account, String id)
		{
			return rt.read(() ->
			{
				TradeRecord[] out = new TradeRecord[1];
				if (rt.ledgerStore().accounts().contains(account))
				{
					rt.ledgerStore().loadAll(account, (StoredRecord r) ->
					{
						if (r.getRecord() instanceof TradeRecord && id.equals(((TradeRecord) r.getRecord()).getId()))
						{
							out[0] = (TradeRecord) r.getRecord();
						}
					});
				}
				return out[0];
			}).join();
		}

		/** The journal lines of these trades (debugging a failed check). */
		String dump(Set<String> accounts, Set<String> trades)
		{
			return rt.read(() ->
			{
				StringBuilder b = new StringBuilder();
				for (String a : accounts)
				{
					if (!rt.ledgerStore().accounts().contains(a))
					{
						continue;
					}
					Set<Long> dead = rt.ledgerStore().dead(a);
					b.append(a).append(" state ").append(rt.profile().account(a).state().section("sync")).append(NL);
					rt.profile().account(a).loadAll(en ->
					{
						LedgerRecord r = en.getRecord();
						String t = r instanceof FillRecord ? ((FillRecord) r).getTradeId() : r instanceof TradeRecord ? ((TradeRecord) r).getId()
							: r instanceof TransactionRecord ? ((TransactionRecord) r).getId()
							: r instanceof VoidRecord ? ((VoidRecord) r).getTransactionId() : null;
						if ((t != null && trades.contains(t)) || r instanceof AccountRecord)
						{
							b.append("  ").append(Long.toHexString(en.getPosition())).append(" @").append(en.getArrivedAt())
								.append(en.isRemote() ? " remote" : "")
								.append(dead.contains(en.getPosition()) ? " dead" : "").append(' ')
								.append(com.flippingutilities.v2.model.RecordCodec.encode(r)).append(NL);
						}
					});
				}
				return b.toString();
			}).join();
		}

		/** Every journal line of one item (tests of a single item's history). */
		String dumpItem(String a, int item)
		{
			return rt.read(() ->
			{
				StringBuilder b = new StringBuilder();
				Set<Long> dead = rt.ledgerStore().dead(a);
				rt.profile().account(a).loadAll(en ->
				{
					for (int i : en.getItems())
					{
						if (i == item)
						{
							b.append("  ").append(Long.toHexString(en.getPosition())).append(" @").append(en.getArrivedAt())
								.append(en.isRemote() ? " remote" : "").append(dead.contains(en.getPosition()) ? " dead" : "")
								.append(' ').append(com.flippingutilities.v2.model.RecordCodec.encode(en.getRecord())).append(NL);
							return;
						}
					}
				});
				return b.toString();
			}).join();
		}

		/** Positions, holdings, unresolved, activity and totals per account; the hot window's transactions. */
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
			b.append("== all ").append(rt.engine().totals(0, Long.MAX_VALUE, accts).join()).append('\n');
			return b.toString();
		}
	}

	private static void awaitTrue(String what, BooleanSupplier p) throws InterruptedException
	{
		long end = System.currentTimeMillis() + 600_000;
		while (!p.getAsBoolean())
		{
			if (System.currentTimeMillis() > end)
			{
				throw new AssertionError("timed out: " + what);
			}
			Thread.sleep(20);
		}
	}

	/** The account id of this run for a scenario's account number. */
	private String h(String n)
	{
		return run + n + (n.equals(NEW_FOLDER) ? folderSuffix : "");
	}

	private DecisionRecord.DecisionRecordBuilder decision(String account, DecisionOp op)
	{
		long at = site.now();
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

	private interface PushHook
	{
		void push(List<SyncLedger.Outgoing> records) throws IOException;
	}

	/** A PC's network: can be cut, can lose a push's answer, records every refusal other than a lease one. */
	final class Net implements SyncTransport
	{
		private final SyncTransport inner;
		private final Pc pc;
		/** How long the site took for each push and pull. */
		final List<Long> pushMs = Collections.synchronizedList(new ArrayList<>());
		final List<Long> pullMs = Collections.synchronizedList(new ArrayList<>());
		volatile boolean offline;
		volatile boolean loseNextPushAnswer;
		volatile boolean failPushes;
		volatile boolean loseDerivedAnswer;
		volatile int pushBudget = Integer.MAX_VALUE;
		/** Lines a pull asks for at most, and pulls before the line goes down. */
		volatile int pageLimit = Integer.MAX_VALUE;
		volatile long pullDelayMs;
		volatile int pullBudget = Integer.MAX_VALUE;
		/** Pushes holding a derived line fail like the network (facts and choices go through). */
		volatile boolean failDerivedPushes;
		/** Of the next push with more lines than this the site gets so many; then the line is down, without an answer. 0: no such cut. */
		volatile int cutPush;
		/** Sees every push before it goes. */
		volatile java.util.function.Consumer<List<SyncLedger.Outgoing>> beforeEachPush = r -> {};
		/** Runs once, before the next push. */
		volatile Runnable beforePush;
		/** Runs before every push; what it throws, the push does. */
		volatile PushHook onPush;
		/** Run whenever the site's answer is here, and before anything of it is used. */
		volatile Runnable afterPull;
		volatile Runnable afterPush;
		/** Accounts the user removed on the site: it refuses everything of them (its {@code removed} feature). */
		final Set<String> removed = ConcurrentHashMap.newKeySet();
		/** Account records the site refused because of that, and pushes with a line it refused. */
		final java.util.concurrent.atomic.AtomicInteger refusedRecords = new java.util.concurrent.atomic.AtomicInteger();
		final java.util.concurrent.atomic.AtomicInteger refusedPushes = new java.util.concurrent.atomic.AtomicInteger();
		/** How many account records this PC sent. */
		final java.util.concurrent.atomic.AtomicInteger accountRecords = new java.util.concurrent.atomic.AtomicInteger();
		/** Accounts whose lease this PC asked for (not releases). */
		final Set<String> leaseAsks = ConcurrentHashMap.newKeySet();
		/** Accounts some derived line of which this PC pushed (transactions, voids, engine movements). */
		final Set<String> derivedPushed = ConcurrentHashMap.newKeySet();
		private final Map<String, Integer> derivedCounts = new ConcurrentHashMap<>();
		/** Calls by route. */
		final Map<String, Integer> routes = new ConcurrentHashMap<>();

		int derivedPushedCount(String account)
		{
			return derivedCounts.getOrDefault(account, 0);
		}

		Net(SyncTransport inner, Pc pc)
		{
			this.inner = inner;
			this.pc = pc;
		}

		private void check() throws IOException
		{
			if (offline)
			{
				throw new IOException("network down (test)");
			}
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			check();
			routes.merge("hello", 1, Integer::sum);
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle) throws IOException, SyncException
		{
			check();
			routes.merge(release ? "release" : "lease", 1, Integer::sum);
			if (!release)
			{
				leaseAsks.add(accountId);
			}
			if (removed.contains(accountId))
			{
				throw new SyncException(404, "ACCOUNT_NOT_REGISTERED", "This account isn't on osrs.cloud", 0, true);
			}
			return inner.lease(game, accountId, deviceId, release, playing, idle);
		}

		/** The account the site judges a line by: the one it names, not that of the journal it is in. */
		private String judged(SyncLedger.Outgoing o)
		{
			String of = LedgerSync.accountOf(o.getRecord());
			return of == null ? o.getAccount() : of;
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			check();
			beforeEachPush.accept(records);
			routes.merge("push", 1, Integer::sum);
			if (cutPush > 0 && records.size() > cutPush)
			{
				inner.push(game, deviceId, since, seen, records.subList(0, cutPush));
				cutPush = 0;
				offline = true;
				throw new IOException("cut (test)");
			}
			if (failPushes || pushBudget-- <= 0)
			{
				throw new IOException("push failed (test)");
			}
			for (SyncLedger.Outgoing o : records)
			{
				LedgerRecord rec = o.getRecord();
				if (rec instanceof TransactionRecord || rec instanceof VoidRecord
					|| (rec instanceof MovementRecord && ((MovementRecord) rec).getOrigin() == Origin.ENGINE))
				{
					if (failDerivedPushes)
					{
						throw new IOException("derived push failed (test)");
					}
					derivedPushed.add(o.getAccount());
					derivedCounts.merge(o.getAccount(), 1, Integer::sum);
				}
			}
			Runnable first = beforePush;
			beforePush = null;
			if (first != null)
			{
				first.run();
			}
			PushHook each = onPush;
			if (each != null)
			{
				each.push(records);
			}
			accountRecords.addAndGet((int) records.stream().filter(o -> o.getRecord() instanceof AccountRecord).count());
			if (records.stream().anyMatch(o -> removed.contains(judged(o))))
			{
				refusedPushes.incrementAndGet();
				List<SyncLedger.Outgoing> others = records.stream().filter(o -> !removed.contains(judged(o))).collect(java.util.stream.Collectors.toList());
				SyncWire.PushResponse taken = others.isEmpty() ? SyncWire.PushResponse.builder().build() : inner.push(game, deviceId, since, seen, others);
				List<SyncResult> results = new ArrayList<>();
				for (SyncLedger.Outgoing o : records)
				{
					boolean gone = removed.contains(judged(o));
					refusedRecords.addAndGet(gone && o.getRecord() instanceof AccountRecord ? 1 : 0);
					results.add(gone ? SyncResult.rejected(o.getRecord().kind(), SyncWire.idOf(o.getRecord()), "ACCOUNT_REMOVED", null)
						: taken.getResults().get(others.indexOf(o)));
				}
				return SyncWire.PushResponse.builder().results(results).sideVoids(taken.getSideVoids()).base(taken.getBase()).cursor(taken.getCursor()).build();
			}
			for (SyncLedger.Outgoing o : records)
			{
				if (o.getRecord() instanceof TransactionRecord)
				{
					resultsSent.add(((TransactionRecord) o.getRecord()).getId());
				}
			}
			long t0 = System.nanoTime();
			SyncWire.PushResponse r = inner.push(game, deviceId, since, seen, records);
			pushMs.add((System.nanoTime() - t0) / 1_000_000);
			for (int i = 0; i < r.getResults().size(); i++)
			{
				SyncResult x = r.getResults().get(i);
				if (!x.isAccepted() && LEASE_CODES.contains(x.code()))
				{
					leaseRefusals.add(pc + " " + x.code() + " " + HttpSyncTransport.encode(records.get(i)));
					if (records.get(i).getRecord() instanceof TransactionRecord)
					{
						resultsSent.remove(((TransactionRecord) records.get(i).getRecord()).getId()); // not there: its void can be unknown
					}
				}
				if (records.get(i).getRecord() instanceof VoidRecord && "UNKNOWN_TRANSACTION".equals(x.code())
					&& !resultsSent.contains(((VoidRecord) records.get(i).getRecord()).getTransactionId()))
				{
					continue; // of a result made and voided before it went up: asked in case an answer was lost
				}
				if (records.get(i).getRecord() instanceof TradeRecord && ((TradeRecord) records.get(i).getRecord()).isGivenBack())
				{
					continue; // said once more after a rebuild, and another account has the trade by now
				}
				if (!x.isAccepted() && !LEASE_CODES.contains(x.code()))
				{
					refusals.add(pc + " " + x.code() + " " + HttpSyncTransport.encode(records.get(i)));
				}
			}
			if (loseDerivedAnswer && records.stream().anyMatch(o -> LedgerSync.derived(o.getRecord())))
			{
				loseDerivedAnswer = false;
				offline = true;
				throw new IOException("derived answer lost (probe)");
			}
			if (loseNextPushAnswer)
			{
				loseNextPushAnswer = false;
				throw new IOException("answer lost (test)");
			}
			if (afterPush != null && !records.isEmpty())
			{
				afterPush.run();
			}
			return r;
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			check();
			routes.merge("pull", 1, Integer::sum);
			if (pullBudget != Integer.MAX_VALUE && pullBudget-- <= 0)
			{
				throw new IOException("the line went down (test)");
			}
			if (pullDelayMs > 0)
			{
				try
				{
					Thread.sleep(pullDelayMs);
				}
				catch (InterruptedException e)
				{
					throw new IOException(e);
				}
			}
			long t0 = System.nanoTime();
			SyncWire.PullPage page = inner.pull(game, since, Math.min(limit, pageLimit));
			pullMs.add((System.nanoTime() - t0) / 1_000_000);
			if (afterPull != null && !page.getRecords().isEmpty())
			{
				afterPull.run();
			}
			return page;
		}
	}

	// ================================================================== sites

	interface Site
	{
		SyncTransport transport(String user);

		long now();

		/** Moves the site's and the PCs' clocks. */
		void advance(long ms) throws IOException;

		/** Moves the PCs' clock only (a second between two offers): the site catches up at the next {@link #advance}. */
		void advanceQuietly(long ms);

		/** The site's all-time profit summary, or null when it has none (fake). */
		Long summaryProfit(String user) throws IOException;

		/** The account and its trades as the 1.x plugin sent them (sync v1), and the results the site makes of them. */
		default boolean v1Account(String user, String account, String name, List<TradeRecord> trades) throws IOException
		{
			return false;
		}

		/** Stores {@code t} as a sync v1 push would; false when this site can't. */
		default boolean v1Push(String user, TradeRecord t) throws IOException
		{
			return false;
		}
	}

	private static final class Fake implements Site
	{
		private final AtomicLong clock = new AtomicLong(1_797_000_000_000L);
		private final FakeSyncServer server = new FakeSyncServer(clock::get);

		@Override
		public SyncTransport transport(String user)
		{
			return server.transport(user);
		}

		@Override
		public long now()
		{
			return clock.get();
		}

		@Override
		public void advance(long ms)
		{
			clock.addAndGet(ms);
		}

		@Override
		public void advanceQuietly(long ms)
		{
			clock.addAndGet(ms);
		}

		@Override
		public Long summaryProfit(String user)
		{
			return server.activeTransactions(user).values().stream().mapToLong(x -> x.getProfit() == null ? 0 : x.getProfit()).sum();
		}

		@Override
		public boolean v1Account(String user, String account, String name, List<TradeRecord> trades)
		{
			server.v1Account(user, account, trades);
			return true;
		}

		@Override
		public boolean v1Push(String user, TradeRecord t)
		{
			server.v1Push(user, t);
			return true;
		}
	}

	/** The real site handler behind prices.osrs.cloud scripts/sync-v2-test-server.ts. */
	private static final class Real implements Site
	{
		private static final AtomicLong OFFSET = new AtomicLong();
		private final AtomicLong quiet = new AtomicLong();
		private final OkHttpClient http = new OkHttpClient.Builder().connectionPool(new okhttp3.ConnectionPool(0, 1, java.util.concurrent.TimeUnit.SECONDS))
			.readTimeout(5, java.util.concurrent.TimeUnit.MINUTES)
			.writeTimeout(5, java.util.concurrent.TimeUnit.MINUTES).build();
		private final String url;

		Real(String url) throws IOException
		{
			this.url = url;
			advance(0);
		}

		@Override
		public SyncTransport transport(String user)
		{
			return new HttpSyncTransport(http, () -> url, () -> "user:" + user);
		}

		@Override
		public long now()
		{
			return System.currentTimeMillis() + OFFSET.get() + quiet.get();
		}

		@Override
		public void advance(long ms) throws IOException
		{
			long q = quiet.getAndSet(0);
			Request request = new Request.Builder().url(url + "/__test/advance")
				.post(RequestBody.create(MediaType.parse("application/json"), "{\"ms\":" + (ms + q) + "}")).build();
			try (Response response = http.newCall(request).execute())
			{
				String body = response.body() == null ? "" : response.body().string();
				if (!response.isSuccessful())
				{
					throw new IOException("advance failed: " + response.code() + " " + body);
				}
				OFFSET.set(Long.parseLong(body.replaceAll("\\D", "")));
			}
		}

		@Override
		public void advanceQuietly(long ms)
		{
			quiet.addAndGet(ms);
		}

		@Override
		public boolean v1Account(String user, String account, String name, List<TradeRecord> trades) throws IOException
		{
			JsonObject a = new JsonObject();
			a.addProperty("accountId", account);
			a.addProperty("game", "osrs");
			a.addProperty("rsn", name);
			v1(user, "accounts", "PUT", a);
			for (int i = 0; i < trades.size(); i += 1_000)
			{
				com.google.gson.JsonArray list = new com.google.gson.JsonArray();
				for (TradeRecord t : trades.subList(i, Math.min(trades.size(), i + 1_000)))
				{
					list.add(v1Trade(t.toBuilder().account(account).build()));
				}
				v1Trades(user, list); // (ids that aren't uuids are refused: 1.x has some, and they stay off the site)
			}
			summaryProfit(user); // the site makes its results before a read
			return true;
		}

		private String v1Trades(String user, com.google.gson.JsonArray trades) throws IOException
		{
			JsonObject push = new JsonObject();
			push.addProperty("deviceId", "one-x");
			push.add("trades", trades);
			return v1(user, "push", "POST", push);
		}

		@Override
		public boolean v1Push(String user, TradeRecord t) throws IOException
		{
			JsonObject o = v1Trade(t);
			o.addProperty("slot", t.getSlot());
			o.addProperty("offerPrice", t.getOfferPrice());
			o.addProperty("note", t.getNote());
			o.addProperty("excluded", t.isExcluded());
			o.addProperty("deleted", t.isDeleted());
			o.addProperty("modifiedAt", t.getModifiedAt());
			com.google.gson.JsonArray one = new com.google.gson.JsonArray();
			one.add(o);
			String answer = v1Trades(user, one);
			assertFalse(answer, answer.contains("rejected"));
			return true;
		}

		private static JsonObject v1Trade(TradeRecord t)
		{
			JsonObject o = new JsonObject();
			o.addProperty("id", t.getId());
			o.addProperty("accountId", t.getAccount());
			o.addProperty("game", "osrs");
			o.addProperty("itemId", t.getItemId());
			o.addProperty("isBuy", t.isBuy());
			o.addProperty("totalQty", t.getTotalQty());
			o.addProperty("filledQty", t.getFilledQty());
			o.addProperty("spent", t.getSpent());
			o.addProperty("state", t.getState().name());
			o.addProperty("createdAt", t.getCreatedAt());
			o.addProperty("updatedAt", t.getUpdatedAt());
			return o;
		}

		private String v1(String user, String what, String method, JsonObject body) throws IOException
		{
			Request request = new Request.Builder().url(url + "/api/sync/v1/" + what).header("Authorization", "Bearer user:" + user)
				.method(method, RequestBody.create(MediaType.parse("application/json"), body.toString())).build();
			try (Response response = http.newCall(request).execute())
			{
				String text = response.body() == null ? "" : response.body().string();
				Assume.assumeTrue("this test server has no sync v1", response.code() != 404);
				if (!response.isSuccessful())
				{
					throw new IOException("v1 " + what + ": " + response.code() + " " + text);
				}
				return text;
			}
		}

		@Override
		public Long summaryProfit(String user) throws IOException
		{
			Request request = new Request.Builder().url(url + "/api/sync/v2/summary?game=osrs")
				.header("Authorization", "Bearer user:" + user).build();
			for (int attempt = 0; ; attempt++)
			{
				String body;
				try (Response response = http.newCall(request).execute())
				{
					body = response.body() == null ? "" : response.body().string();
					if (!response.isSuccessful())
					{
						throw new IOException("summary failed: " + response.code() + " " + body);
					}
				}
				catch (IOException e)
				{
					// a read-only check: once more on a fresh connection (a pooled one the test server had dropped, seen once
					// right after the large scenario)
					if (attempt > 0 || e.getMessage() == null || !e.getMessage().startsWith("unexpected end of stream"))
					{
						throw e;
					}
					http.connectionPool().evictAll();
					continue;
				}
				return Long.parseLong(new JsonParser().parse(body).getAsJsonObject().get("profit").getAsString());
			}
		}
	}

	private static final int THREE = 6687, FOUR = 6685;

	/** One more part of the running sale {@code id}. */
	private void soldPart(Pc p, String hash, String id, int seq, long qty, long filled, long placed, boolean last)
	{
		long at = site.now();
		p.rt.engine().append(hash, Arrays.asList(TradeRecord.builder().id(id).account(hash).itemId(FOUR).buy(false).slot(1).totalQty(last ? filled : 9_999)
				.filledQty(filled).spent(filled * 9_000).state(last ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(placed).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(seq).account(hash).itemId(FOUR).buy(false).qty(qty).spent(qty * 9_000).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		site.advanceQuietly(1_000);
	}

	/** A decant sold in parts, answered on either PC while it sells, the player changing PCs, with rounds and losses in between. */
	@Test
	public void recipesOfASaleInParts() throws Exception
	{
		String suffix = folderSuffix;
		for (int seed = 1; seed <= Integer.getInteger("v2.recipes.runs", 25); seed++)
		{
			Random rnd = new Random(seed);
			folderSuffix = String.valueOf(folderRun++);
			onePlaysTwoHaveIt(2_000 + folderRun);
			String hash = h(NEW_FOLDER);
			StringBuilder story = new StringBuilder("seed " + seed);
			try
			{
				boolean co = rnd.nextInt(3) == 0;
				com.flippingutilities.v2.ledger.RecipeCatalog.Template t = co
					? new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, Collections.singletonList(
						new com.flippingutilities.v2.ledger.RecipeCatalog.Component(THREE, 4)), 7, Collections.singletonList(
						new com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct(229, 1, 5)), 1_000)
					: new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, Collections.singletonList(
						new com.flippingutilities.v2.ledger.RecipeCatalog.Component(THREE, 4)), 0);
				trades(one, hash, THREE, true, 30 + rnd.nextInt(80), 6_000 + rnd.nextInt(99), site.now());
				trades(one, hash, THREE, true, 30 + rnd.nextInt(80), 6_000 + rnd.nextInt(99), site.now());
				String sale = UUID.randomUUID().toString();
				long placed = site.now();
				int parts = 3 + rnd.nextInt(4), answered = rnd.nextInt(parts);
				List<Long> sold = new ArrayList<>();
				List<DecisionRecord> ds = new ArrayList<>();
				long filled = 0;
				Pc p = one;
				for (int i = 0; i < parts; i++)
				{
					long q = 1 + rnd.nextInt(30);
					sold.add(q);
					filled += q;
					soldPart(p, hash, sale, i, q, filled, placed, i == parts - 1);
					story.append(" part").append(q);
					if (i == answered)
					{
						if (rnd.nextBoolean())
						{
							settle();
							story.append(" settled");
						}
						Pc by = rnd.nextBoolean() || co ? p : other(p);
						for (int k = 0; k <= i; k++)
						{
							if (by.rt.snapshot() != null && (by == p || units(by, hash) > 0))
							{
								ds.add(com.flippingutilities.v2.ledger.RecipeCatalog.decision(UUID.randomUUID().toString(), hash, t, "f:" + sale + ":" + k, 0,
									sold.get(k), site.now()).toBuilder().modifiedAt(site.now()).build());
							}
						}
						try
						{
							by.rt.engine().applyAll(hash, ds, FOUR).join();
							story.append(" answered-").append(by.name);
						}
						catch (java.util.concurrent.CompletionException e)
						{
							ds.clear();
							story.append(" not-answered");
						}
						site.advanceQuietly(1_000);
					}
					int op = rnd.nextInt(6);
					if (op == 0)
					{
						p.tick();
						other(p).tick();
						story.append(" tick");
					}
					else if (op == 1)
					{
						settle();
						story.append(" settle");
					}
					else if (op == 2)
					{
						p.net.loseDerivedAnswer = true;
						p.tick();
						story.append(" lost");
					}
					else if (op == 3)
					{
						p.net.offline = false;
						p.logout(hash);
						settle();
						site.advance(1_000);
						p = other(p);
						p.login(hash, player);
						settle();
						story.append(" pc-").append(p.name);
					}
					site.advanceQuietly(60_000 * rnd.nextInt(20));
				}
				for (Pc q : Arrays.asList(one, other))
				{
					q.net.offline = false;
					q.net.loseDerivedAnswer = false;
				}
				settle();
				site.advance(3_700_000);
				settle();
				check("in the end");
				if (!ds.isEmpty() && rnd.nextInt(3) == 0)
				{
					List<DecisionRecord> back = new ArrayList<>();
					ds.forEach(d -> back.add(d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()));
					p.rt.engine().applyAll(hash, back, FOUR).join();
					settle();
					check("undone");
					story.append(" undone");
				}
				// the leftover units sell
				trades(p, hash, FOUR, false, 2, 8_000, site.now());
				settle();
				check("the rest sold");
				for (Pc q : Arrays.asList(one, other))
				{
					assertEquals(q + " as calculated fresh", calculatedFresh(q, hash), calculated(q, hash));
				}
				assertEquals(lots(one, hash), lots(other, hash));
				assertNull("no repair", one.rt.read(() -> one.rt.profile().account(hash).state().section("sync").get("repairs")).join());
			}
			catch (Exception | AssertionError e)
			{
				throw new AssertionError(story + ": " + e.getMessage(), e);
			}
			startOver();
		}
		folderSuffix = suffix;
	}

	/** Four 3-dose potions make three 4-dose ones, and with {@code vials} an empty vial comes with it. */
	private DecisionRecord decanted(String hash, String sale, long qty, boolean vials)
	{
		List<com.flippingutilities.v2.ledger.RecipeCatalog.Component> from = Collections.singletonList(
			new com.flippingutilities.v2.ledger.RecipeCatalog.Component(THREE, 4));
		com.flippingutilities.v2.ledger.RecipeCatalog.Template t = vials ? new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, from, 0,
			Collections.singletonList(new com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct(229, 1, 5)), 1_000)
			: new com.flippingutilities.v2.ledger.RecipeCatalog.Template("r", FOUR, 3, from, 0);
		return com.flippingutilities.v2.ledger.RecipeCatalog.decision(UUID.randomUUID().toString(), hash, t, "f:" + sale + ":0", 0, qty, site.now())
			.toBuilder().modifiedAt(site.now()).build();
	}

	/**
	 * Every PC, a new one and the site have what the account's trades and choices give, nothing was refused for good, and calculating the
	 * account again on any of them changes nothing.
	 */
	private void allTheSame(String what, String hash) throws Exception
	{
		settle();
		site.advance(3_700_000);
		settle();
		check(what);
		Pc third = pc("C");
		third.start();
		settle();
		String fresh = calculatedFresh(one, hash);
		for (Pc p : Arrays.asList(one, other, third))
		{
			assertEquals(what + ", " + p, fresh, calculated(p, hash));
			assertEquals(what + ", the lots of " + p, lots(one, hash), lots(p, hash));
			assertNull(what + ", no repair on " + p, p.rt.read(() -> p.rt.profile().account(hash).state().section("sync").get("repairs")).join());
		}
		for (Pc p : Arrays.asList(one, other, third))
		{
			p.rt.engine().reloadLater(hash, Collections.emptySet(), true).join();
			p.rt.engine().settleRemote().join();
			assertEquals(what + ", calculated again on " + p, fresh, calculated(p, hash));
		}
		settle();
		check(what + ", calculated again");
	}

	/**
	 * A recipe chosen on one PC, whose lots go up later than the choice. The other PC, offline by then, has a purchase that makes them
	 * cheaper and calculates them itself. The first one's older version comes with the pull after that, and doesn't hold back the newer.
	 */
	@Test
	public void aLotCalculatedAgainBeforeTheOlderVersionComes() throws Exception
	{
		if (schema() < 2)
		{
			return; // the site can't hold these recipes yet
		}
		onePlaysTwoHaveIt(151);
		String hash = h(NEW_FOLDER);
		long early = site.now() - 60_000;
		trades(one, hash, THREE, true, 40, 6_000, site.now());
		String sale = trades(one, hash, FOUR, false, 30, 9_000, site.now());
		settle();
		one.net.failDerivedPushes = true;
		one.rt.engine().apply(hash, decanted(hash, sale, 30, true)).join();
		site.advanceQuietly(1_000);
		one.tick();
		one.tick(); // (the choices go alone after a push that failed)
		other.tick();
		assertEquals("the choice came", 1, choices(other, hash).size());
		other.net.offline = true;
		one.net.failDerivedPushes = false;
		settle(one);
		String older = lots(one, hash).toString();
		// the other PC, on its own now
		other.login(hash, player);
		trades(other, hash, THREE, true, 20, 3_000, early);
		site.advance(LEASE_OVER_MS);
		other.tick();
		site.advance(LEASE_OVER_MS);
		other.tick();
		assertEquals("this PC writes", 1, lots(other, hash).size());
		String newer = lots(other, hash).toString();
		org.junit.Assert.assertNotEquals(older, newer);
		one.logout(hash);
		settle(one);
		other.net.offline = false;
		allTheSame("the newer version stands", hash);
		assertEquals(newer, lots(one, hash).toString());
	}

	/** The recipes chosen on an account, as this PC has them. */
	private static Set<String> choices(Pc p, String hash)
	{
		Set<String> out = new HashSet<>();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof DecisionRecord && ((DecisionRecord) l.getRecord()).getOp() == DecisionOp.RECIPE
					&& ((DecisionRecord) l.getRecord()).isActive() && ((DecisionRecord) l.getRecord()).getOrigin() != Origin.MIGRATION)
				{
					out.add(((DecisionRecord) l.getRecord()).getId());
				}
			});
			return null;
		}).join();
		return out;
	}

	/**
	 * A sale is answered right after a start, before the site was asked anything, and the client closes again: its last push doesn't
	 * know yet what the site can read, and the results never had a writer. Both go up at the next start.
	 */
	@Test
	public void answeredBetweenAStartAndTheFirstRound() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		String suffix = folderSuffix;
		for (boolean several : new boolean[]{true, false})
		{
			for (boolean crash : new boolean[]{false, true})
			{
				String what = (several ? "several products" : "one product") + (crash ? ", crashed" : ", closed");
				folderSuffix = String.valueOf(folderRun++);
				onePlaysTwoHaveIt(1_520 + folderRun);
				String hash = h(NEW_FOLDER);
				trades(one, hash, THREE, true, 40, 6_000, site.now());
				String sale = trades(one, hash, FOUR, false, 30, 9_000, site.now());
				settle();
				one.stop();
				one.restart();
				one.login(hash, player);
				one.rt.engine().apply(hash, decanted(hash, sale, 30, several)).join();
				site.advanceQuietly(1_000);
				if (crash)
				{
					one.crash();
				}
				else
				{
					one.stop();
				}
				one.restart();
				one.login(hash, player);
				allTheSame(what, hash);
				assertEquals(what, choices(one, hash), choices(other, hash));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	// ================================================================== the last version of each record counts, and nothing else

	private static DecisionRecord delete(Pc p, String hash, String trade)
	{
		return DecisionRecord.builder().id(UUID.randomUUID().toString()).account(hash).type(DecisionType.EDIT).op(DecisionOp.DELETE_TRADE)
			.tradeId(trade).madeAt(p.now()).origin(Origin.USER).build();
	}

	/** Takes a choice back on this PC, or makes it again, as the sidebar does with the version it shows. */
	private void set(Pc p, String hash, String id, boolean active, int... item)
	{
		DecisionRecord[] last = {null};
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof DecisionRecord && id.equals(((DecisionRecord) l.getRecord()).getId())
					&& (last[0] == null || Edits.changedAt(l.getRecord()) >= Edits.changedAt(last[0])))
				{
					last[0] = (DecisionRecord) l.getRecord();
				}
			});
			return null;
		}).join();
		p.rt.engine().apply(hash, last[0].toBuilder().revertedAt(active ? null : p.now()).modifiedAt(p.now()).build(), item).join();
		site.advanceQuietly(1_000);
	}

	private void newAccount(int seed) throws Exception
	{
		folderSuffix = String.valueOf(folderRun++);
		onePlaysTwoHaveIt(seed + folderRun);
		one.waitsForOthers = false;
		other.waitsForOthers = false;
	}

	/**
	 * A purchase is deleted on one PC and brought back on the other, then the same again. What was said last counts on both, also from a PC
	 * whose clock is behind: an edit is always later than the version it replaces.
	 */
	@Test
	public void whatWasSaidLastCountsWhateverTheClocks() throws Exception
	{
		String suffix = folderSuffix;
		long min = 60_000, hour = 60 * min;
		for (long[] c : new long[][]{
			// one's clock, the other's clock, time between the edits
			{0, 0, min}, {10 * min, 0, min}, {10 * min, 0, 20 * min}, {24 * hour, 0, 3 * hour}, {0, -10 * min, min}, {0, 24 * hour, min}})
		{
			String what = "clocks " + c[0] / min + " and " + c[1] / min + ", " + c[2] / min + " min apart";
			newAccount(2_220);
			String hash = h(NEW_FOLDER);
			one.skew = c[0];
			other.skew = c[1];
			one.offer(hash, LOGS, true, 100, 140);
			settle();
			DecisionRecord d = delete(one, hash, one.lastTrade);
			one.rt.engine().apply(hash, d).join();
			settle();
			assertEquals(what + ": deleted", 0, holds(other, LOGS));
			boolean there = true;
			for (Pc p : Arrays.asList(other, one, other))
			{
				site.advance(c[2]);
				settle();
				set(p, hash, d.getId(), !there);
				assertEquals(what + ", there " + there + " on " + p, there ? 100 : 0, holds(p, LOGS));
				settle();
				assertEquals(what + ", there " + there + " on " + other(p), there ? 100 : 0, holds(other(p), LOGS));
				there = !there;
			}
			for (Pc p : Arrays.asList(one, other))
			{
				p.stop();
				p.restart();
				assertEquals(what + ", after a restart of " + p, 100, holds(p, LOGS));
			}
			site.advance(4 * hour);
			trades(one, hash, LOGS, false, 40, 150, site.now());
			allTheSame(what, hash);
			assertEquals(what, 60, holds(other, LOGS));
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * A PC whose clock is ahead deletes a purchase, the other one brings it back, and then the first one sends its whole history again: the
	 * version it replaced goes up once more, and stays replaced on the site as on both PCs.
	 */
	@Test
	public void aReplacedEditThatIsSentAgainStaysReplaced() throws Exception
	{
		String suffix = folderSuffix;
		long min = 60_000, hour = 60 * min;
		for (long ahead : new long[]{2 * hour, 24 * hour})
		{
			for (long later : new long[]{min, 90 * min, 3 * hour})
			{
				String what = "the clock " + ahead / hour + " h ahead, sent again " + later / min + " min later";
				newAccount(2_260);
				String hash = h(NEW_FOLDER);
				one.skew = ahead;
				one.offer(hash, LOGS, true, 100, 140);
				settle();
				DecisionRecord d = delete(one, hash, one.lastTrade);
				one.rt.engine().apply(hash, d).join();
				settle();
				assertEquals(what + ": deleted", 0, holds(other, LOGS));
				site.advance(min);
				settle();
				set(other, hash, d.getId(), false);
				settle();
				assertEquals(what + ": back", 100, holds(one, LOGS));
				site.advance(later);
				settle();
				one.stop();
				one.cursor = 1L << 50; // past the site's: it answers resync
				one.restart();
				settle();
				site.advance(4 * hour);
				allTheSame(what, hash);
				assertEquals(what, 100, holds(one, LOGS));
				assertEquals(what, 100, holds(other, LOGS));
				Pc third = pc("third");
				third.start();
				settle();
				assertEquals(what + ", on a PC that only knows the site", 100, holds(third, LOGS));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * The same choice edited on two PCs that don't hear of each other: the later edit counts on both, whichever of them is back first. With
	 * a clock that is behind the later edit is the one that says so, and both PCs still agree.
	 */
	@Test
	public void theSameChoiceEditedOnTwoPcsApart() throws Exception
	{
		String suffix = folderSuffix;
		for (long behind : new long[]{0, 600_000})
		{
			for (boolean oneIsBackFirst : new boolean[]{true, false})
			{
				String what = "the other's clock is " + behind / 60_000 + " min behind, " + (oneIsBackFirst ? "one" : "the other") + " is back first";
				newAccount(2_240);
				String hash = h(NEW_FOLDER);
				other.skew = -behind;
				one.offer(hash, LOGS, true, 100, 140);
				settle();
				DecisionRecord d = delete(one, hash, one.lastTrade);
				one.rt.engine().apply(hash, d).join();
				settle();
				site.advance(3_600_000);
				settle();
				one.net.offline = true;
				other.net.offline = true;
				set(one, hash, d.getId(), false);
				assertEquals(what, 100, holds(one, LOGS));
				site.advance(60_000);
				set(other, hash, d.getId(), false);
				set(other, hash, d.getId(), true);
				assertEquals(what, 0, holds(other, LOGS));
				Pc first = oneIsBackFirst ? one : other;
				first.net.offline = false;
				settle(first);
				other(first).net.offline = false;
				allTheSame(what, hash);
				assertEquals(what, behind == 0 ? 0 : 100, holds(one, LOGS));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * A PC whose clock is a day ahead edits something, and two others that saw it change it again, apart from each other: both date theirs
	 * right after it, at the same moment. The site keeps the one it gets first, and so does every PC, also the one that made the other. What
	 * that PC does after it, before or after it hears of the first one, counts as usual.
	 */
	@Test
	public void twoEditsOfTheSameMomentTheSitesCounts() throws Exception
	{
		String suffix = folderSuffix;
		for (String of : new String[]{"a deleted purchase", "an excluded purchase", "a purchase entered by hand"})
		{
			for (String then : new String[]{"nothing more", "edited again before it is back", "a sale before it is back", "edited again once it is back"})
			{
				for (boolean otherIsBackFirst : new boolean[]{true, false})
				{
					if (!of.startsWith("a deleted") && (otherIsBackFirst ? !then.startsWith("a sale") : !then.startsWith("nothing")))
					{
						continue; // (a few seconds each)
					}
					String what = of + ", " + then + ", " + (otherIsBackFirst ? "the other" : "the third") + " is back first";
					newAccount(2_320);
					String hash = h(NEW_FOLDER);
					Pc third = pc("D");
					third.start();
					third.waitsForOthers = false;
					one.skew = 24 * 3_600_000L;
					one.offer(hash, LOGS, true, 100, 140);
					settle();
					String id = one.lastTrade;
					if (of.startsWith("a deleted"))
					{
						DecisionRecord d = delete(one, hash, id);
						one.rt.engine().apply(hash, d).join();
						id = d.getId();
					}
					else if (of.startsWith("an excluded"))
					{
						mark(one, hash, id, true, null);
					}
					else
					{
						MovementRecord m = MovementRecord.builder().id(UUID.randomUUID().toString()).account(hash).itemId(LOGS).qty(10).value(1_000L)
							.type(com.flippingutilities.v2.model.MovementKind.OPENING).at(site.now() - 86_400_000L).origin(Origin.USER)
							.modifiedAt(one.now()).build();
						one.rt.engine().append(hash, Collections.singletonList(m)).join();
						id = m.getId();
					}
					settle();
					site.advance(60_000);
					settle();
					other.net.offline = true;
					third.net.offline = true;
					edit(other, hash, of, id, 1);
					edit(third, hash, of, id, 2);
					long byOther = holds(other, LOGS), byThird = holds(third, LOGS);
					org.junit.Assert.assertNotEquals(what, byOther, byThird);
					assertEquals(what + ": of the same moment", timeOf(other, hash, id), timeOf(third, hash, id));
					Pc first = otherIsBackFirst ? other : third, second = otherIsBackFirst ? third : other;
					long counts = otherIsBackFirst ? byOther : byThird;
					int sold = 0;
					if (then.startsWith("edited again before"))
					{
						edit(second, hash, of, id, 3);
						counts = holds(second, LOGS);
					}
					else if (then.startsWith("a sale") && holds(second, LOGS) > 5)
					{
						sold = 5;
						second.offer(hash, LOGS, false, sold, 200);
					}
					first.net.offline = false;
					settle(first);
					second.net.offline = false;
					settle();
					if (then.startsWith("edited again once"))
					{
						assertEquals(what + ": the first one counts", counts, holds(second, LOGS));
						edit(second, hash, of, id, 3);
						counts = holds(second, LOGS);
						settle();
					}
					counts = Math.max(0, counts - sold);
					for (Pc p : Arrays.asList(one, other, third))
					{
						assertEquals(what + ", " + p, counts, holds(p, LOGS));
					}
					allTheSame(what, hash);
					for (Pc p : pcs)
					{
						assertEquals(what + ", " + p, counts, holds(p, LOGS));
						assertEquals(what + ", " + p, timeOf(one, hash, id), timeOf(p, hash, id));
					}
					assertEquals(what + ", the third", calculated(one, hash), calculated(third, hash));
					int[] lines = {lines(other, hash), lines(third, hash)};
					site.advance(3_600_000);
					one.offer(hash, FOUR, true, 3, 100);
					settle();
					assertEquals(what + ": nothing is written again and again", lines[0] + 3, lines(other, hash), 1);
					assertEquals(what + ": nothing is written again and again", lines[1] + 3, lines(third, hash), 1);
					startOver();
				}
			}
		}
		folderSuffix = suffix;
	}

	/** The {@code n}th change of a record, as the sidebar makes it now. */
	private void edit(Pc p, String hash, String of, String id, int n) throws Exception
	{
		if (of.startsWith("a deleted"))
		{
			set(p, hash, id, n == 2);
		}
		else if (of.startsWith("an excluded"))
		{
			mark(p, hash, id, n == 2, "change " + n);
		}
		else
		{
			MovementRecord m = (MovementRecord) version(p, hash, id);
			p.rt.engine().append(hash, Collections.singletonList(m.toBuilder().qty(10 * (n + 1)).modifiedAt(p.now()).build())).join();
		}
		site.advanceQuietly(1_000);
	}

	private void mark(Pc p, String hash, String trade, boolean excluded, String note) throws Exception
	{
		p.rt.engine().append(hash, Collections.singletonList(p.trade(hash, trade).toBuilder().account(hash).excluded(excluded).note(note)
			.modifiedAt(p.now()).build())).join();
	}

	private static long timeOf(Pc p, String hash, String id)
	{
		LedgerRecord r = version(p, hash, id);
		return r instanceof TradeRecord ? Edits.markedAt((TradeRecord) r) : Edits.changedAt(r);
	}

	/** The last version of a trade, a choice or a purchase entered by hand that this PC has. */
	private static LedgerRecord version(Pc p, String hash, String id)
	{
		LedgerRecord[] last = {null};
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				LedgerRecord r = l.getRecord();
				if (r instanceof TradeRecord && id.equals(((TradeRecord) r).getId())
					&& (last[0] == null || Edits.markedAt((TradeRecord) r) >= Edits.markedAt((TradeRecord) last[0]))
					|| (r instanceof DecisionRecord && id.equals(((DecisionRecord) r).getId())
						|| r instanceof MovementRecord && id.equals(((MovementRecord) r).getId()))
						&& (last[0] == null || Edits.changedAt(r) >= Edits.changedAt(last[0])))
				{
					last[0] = r;
				}
			});
			return null;
		}).join();
		return last[0];
	}

	private static int lines(Pc p, String hash)
	{
		int[] n = {0};
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l -> n[0]++);
			return null;
		}).join();
		return n[0];
	}

	/** Every choice made in 2.0, with its last edit and the arrival its line carries: their order goes by those, and by nothing else. */
	private static Map<String, String> orderOfChoices(Pc p, String hash)
	{
		Map<String, StoredRecord> last = new TreeMap<>();
		p.rt.read(() ->
		{
			p.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof DecisionRecord && ((DecisionRecord) l.getRecord()).getOrigin() == Origin.USER)
				{
					last.merge(((DecisionRecord) l.getRecord()).getId(), l, (x, y) -> Edits.changedAt(y.getRecord()) > Edits.changedAt(x.getRecord()) ? y : x);
				}
			});
			return null;
		}).join();
		Map<String, String> out = new TreeMap<>();
		last.forEach((id, l) -> out.put(id, Edits.changedAt(l.getRecord()) + " " + ((DecisionRecord) l.getRecord()).getModifiedAt() + " @" + l.getArrivedAt()));
		return out;
	}

	/**
	 * Choices about the same units, whose order decides: edited later, never edited, and as an older version wrote them, without a time of
	 * edit. A restore and a folder made again from 1.x's file keep their times, so their order, also when nothing can be pulled.
	 */
	@Test
	public void theOrderOfChoicesStaysAfterARestoreAndARebuild() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		String suffix = folderSuffix;
		for (String how : new String[]{"restored", "made again"})
		{
			for (boolean offline : new boolean[]{true, false})
			{
				String what = how + (offline ? ", offline" : "");
				newAccount(2_300);
				String hash = h(NEW_FOLDER);
				trades(one, hash, SET, true, 9, 1_000_000, site.now());
				String[] sales = new String[4];
				String[] zero = new String[4], recipe = new String[4];
				for (int i = 0; i < 4; i++)
				{
					sales[i] = trades(one, hash, PIECE_1, false, 2, 700_000 + i, site.now());
				}
				for (int i = 0; i < 4; i++)
				{
					// (the last two sales: no time of edit)
					Long edited = i < 2 ? (Long) site.now() : null;
					DecisionRecord z = decision(hash, DecisionOp.PRODUCED).producedMode(com.flippingutilities.v2.model.ProducedMode.ZERO).ref("f:" + sales[i] + ":0")
						.from(0L).to(2L).modifiedAt(edited).build();
					zero[i] = z.getId();
					if (i == 3)
					{
						recipe[i] = takeApart(one, hash, sales[i], 1).getId();
						z = z.toBuilder().madeAt(site.now()).build();
					}
					one.rt.engine().apply(hash, z, PIECE_1).join();
					site.advanceQuietly(1_000);
					if (i < 3)
					{
						recipe[i] = takeApart(one, hash, sales[i], 1).getId();
					}
				}
				// the first sale: what was said first is said again
				set(one, hash, zero[0], true, PIECE_1);
				settle();
				check(what + ", chosen");
				Map<String, String> order = orderOfChoices(one, hash);
				assertEquals(what, 8, order.size());
				assertEquals(what + ", on the other PC", order, orderOfChoices(other, hash));
				String before = calculated(one, hash), numbers = numbers(one, hash);
				assertEquals(what, numbers, numbers(other, hash));
				site.advance(3 * 24 * 3_600_000L);
				settle();
				Path file = one.root.resolve("order.jsonl");
				one.rt.backupTo(hash, Filepath.Unchecked.getRooted(file)).join();
				one.net.offline = offline;
				if (how.equals("restored"))
				{
					one.rt.restoreFrom(hash, Filepath.Unchecked.getRooted(file)).join();
				}
				else
				{
					assertTrue(one.rt.rebuild(hash, one.rt.statusOf(hash).getMode(), null, null).join());
				}
				if (offline)
				{
					assertEquals(what + ", on its own", order, orderOfChoices(one, hash));
					// (it may not write the results now, and two results of one sale are one flip only once they are written)
					assertEquals(what + ", on its own", before.replaceAll("[0-9]+ flips", ""), calculated(one, hash).replaceAll("[0-9]+ flips", ""));
				}
				one.net.offline = false;
				settle();
				check(what);
				for (Pc p : Arrays.asList(one, other))
				{
					assertEquals(what + ", " + p, order, orderOfChoices(p, hash));
					assertEquals(what + ", " + p, before, calculated(p, hash));
					assertEquals(what + ", " + p, numbers, numbers(p, hash));
				}
				allTheSame(what, hash);
				assertEquals(what, before, calculated(one, hash));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/** A recipe is taken back, another chosen for the same sale, and the first made again: that one counts, as if it had been the only one. */
	@Test
	public void aRecipeMadeAgainAfterAnother() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		String suffix = folderSuffix;
		newAccount(2_260);
		String hash = h(NEW_FOLDER);
		trades(one, hash, SET, true, 2, 1_000_000, site.now());
		String sale = trades(one, hash, PIECE_1, false, 1, 700_000, site.now());
		DecisionRecord first = takeApart(one, hash, sale, 1);
		String only = calculated(one, hash);
		set(one, hash, first.getId(), false);
		String id = UUID.randomUUID().toString();
		one.rt.engine().apply(hash, decision(hash, DecisionOp.RECIPE).id(id).ref("f:" + sale + ":0").from(0L).to(1L)
			.tree(RecipeNode.builder().itemId(PIECE_1).qty(1).child(RecipeNode.builder().itemId(SET).qty(1).build()).weight(100_000)
				.coProduct(new RecipeNode.CoProduct(PIECE_2, 1, "m:" + id + ".co0", 300_000))
				.coProduct(new RecipeNode.CoProduct(PIECE_3, 1, "m:" + id + ".co1", 600_000)).build()).build()).join();
		site.advanceQuietly(1_000);
		org.junit.Assert.assertNotEquals("the other one counts", only, calculated(one, hash));
		set(one, hash, first.getId(), true);
		assertEquals("the first one again", only, calculated(one, hash));
		allTheSame("the first one again", hash);
		assertEquals(only, calculated(other, hash));
		folderSuffix = suffix;
	}

	/**
	 * A purchase that turns up days late is set aside: the older sale keeps the one it has. What is edited or taken back after that goes
	 * through several versions here, and another PC only ever sees the last one: they still agree.
	 */
	@Test
	public void editsAfterALatePurchase() throws Exception
	{
		String suffix = folderSuffix;
		for (String what : new String[]{"nothing", "the sale deleted and brought back", "a purchase entered by hand, then its cost changed",
			"the late purchase excluded and counted again"})
		{
			newAccount(2_280);
			String hash = h(NEW_FOLDER);
			long day = 86_400_000L, now = site.now();
			trades(one, hash, LOGS, true, 100, 150, now - 5 * day);
			String sale = trades(one, hash, LOGS, false, 100, 200, now - 4 * day);
			String late = what.startsWith("a purchase") ? null : trades(one, hash, LOGS, true, 100, 100, now - 6 * day);
			String before = calculated(one, hash);
			if (what.startsWith("the sale"))
			{
				DecisionRecord d = delete(one, hash, sale);
				one.rt.engine().apply(hash, d).join();
				site.advanceQuietly(1_000);
				set(one, hash, d.getId(), false);
			}
			else if (what.startsWith("the late"))
			{
				TradeRecord t = one.trade(hash, late).toBuilder().account(hash).build();
				for (boolean out : new boolean[]{true, false})
				{
					one.rt.engine().append(hash, Collections.singletonList(t.toBuilder().excluded(out).modifiedAt(site.now()).build())).join();
					site.advanceQuietly(1_000);
				}
			}
			else if (what.startsWith("a purchase"))
			{
				MovementRecord m = MovementRecord.builder().id(UUID.randomUUID().toString()).account(hash).itemId(LOGS).qty(100).value(12_000L)
					.type(com.flippingutilities.v2.model.MovementKind.OPENING).at(now - 6 * day).origin(Origin.USER).build();
				one.rt.engine().append(hash, Collections.singletonList(m)).join();
				site.advanceQuietly(1_000);
				one.rt.engine().append(hash, Collections.singletonList(m.toBuilder().value(10_000L).modifiedAt(site.now()).build())).join();
			}
			site.advanceQuietly(1_000);
			String here = calculated(one, hash);
			if (what.equals("nothing") || what.startsWith("the late"))
			{
				assertEquals(what, before, here);
			}
			allTheSame(what, hash);
			assertEquals(what + ": the sync changes nothing here", here, calculated(one, hash));
			startOver();
		}
		folderSuffix = suffix;
	}

	/** As a plugin from before the edits were looked over left the folder. */
	private static void withoutFlags(Pc p, String hash) throws IOException
	{
		Path state = p.root.resolve("accounts").resolve(hash).resolve("account.json");
		for (Path f : new Path[]{state, state.resolveSibling("account.json.bak")})
		{
			if (Files.exists(f))
			{
				JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
				o.getAsJsonObject("sync").remove("edits");
				o.getAsJsonObject("sync").remove("verified");
				Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
			}
		}
	}

	/**
	 * An item with a late purchase that is set aside, and a sale 1.x saved twice, one of them hidden. The site has it without that mark:
	 * neither the first sign-in nor the healing of a folder an older plugin damaged changes what the player saw.
	 */
	@Test
	public void aHiddenDuplicateAndALatePurchase() throws Exception
	{
		Assume.assumeTrue("damages the site's trades", isFake());
		String suffix = folderSuffix;
		for (String what : new String[]{"first sign-in", "damaged", "damaged by lines with the trade's own time"})
		{
			folderSuffix = String.valueOf(folderRun++);
			String hash = h(NEW_FOLDER);
			Pc a = pc("A");
			a.signedIn = false;
			player = a.seedFuzz(2_860 + folderRun, 40, hash);
			a.start();
			a.awaitUpgraded(player);
			a.login(hash, player);
			long day = 86_400_000L, now = site.now();
			trades(a, hash, LOGS, true, 100, 150, now - 5 * day);
			String twice = UUID.randomUUID().toString();
			TradeRecord dup = TradeRecord.builder().id(twice).account(hash).itemId(LOGS).buy(false).slot(1).totalQty(100).filledQty(100).spent(20_000)
				.state(TradeState.COMPLETE).createdAt(now - 4 * day - 2_000).updatedAt(now - 4 * day - 1_000).source("plugin").excluded(true).build();
			a.rt.engine().append(hash, Arrays.asList(dup, FillRecord.builder().tradeId(twice).seq(0).account(hash).itemId(LOGS).buy(false).qty(100).spent(20_000)
				.atMin(now - 4 * day - 1_000).atMax(now - 4 * day - 1_000).quality(Quality.LIVE).build())).join();
			site.advanceQuietly(1_000);
			trades(a, hash, LOGS, false, 100, 200, now - 4 * day);
			trades(a, hash, LOGS, true, 100, 100, now - 6 * day);
			String before = numbers(a, hash);
			if (what.startsWith("first"))
			{
				List<TradeRecord> sent = new ArrayList<>();
				a.trades(hash).forEach(t -> sent.add(t.getId().equals(twice) ? t.toBuilder().excluded(false).build() : t));
				site.v1Account(user, hash, player, sent);
				a.signedIn = true;
				settle();
			}
			else
			{
				a.signedIn = true;
				settle();
				assertEquals(what + ": in step", before, numbers(a, hash));
				a.signedIn = false;
				a.stop();
				a.restart();
				fake().unmark(user, twice);
				a.rt.engine().appendRemote(hash, Collections.singletonList(StoredRecord.of(what.contains("own time") ? dup.getUpdatedAt() : site.now(),
					new int[]{LOGS}, dup.toBuilder().excluded(false).build()))).join();
				a.rt.engine().settleRemote().join();
				a.stop();
				a.cursor = site.transport(user).hello(null).getCursor();
				withoutFlags(a, hash);
				a.signedIn = true;
				a.restart();
				a.login(hash, player);
				settle();
			}
			assertEquals(what, before, numbers(a, hash));
			a.stop();
			a.restart();
			a.login(hash, player);
			settle();
			assertEquals(what + ", after a restart", before, numbers(a, hash));
			a.rt.engine().reloadLater(hash, Collections.emptySet(), true).join();
			a.rt.engine().settleRemote().join();
			settle();
			assertEquals(what + ", calculated again", before, numbers(a, hash));
			check(what);
			startOver();
		}
		folderSuffix = suffix;
	}

	/** (what a killed client was doing can still end with its closed files) */
	private static void startAfterAKill(Pc p) throws Exception
	{
		for (int i = 0; ; i++)
		{
			try
			{
				p.restart();
				return;
			}
			catch (RuntimeException e)
			{
				if (i == 40)
				{
					throw e;
				}
				p.crash();
				Thread.sleep(500);
			}
		}
	}

	/** An upgraded account in step with the site, which then voided some of its results: this PC has those voids without their items. */
	private Pc damaged(String hash, long seed, int trades, String[] before) throws Exception
	{
		Pc a = pc("A");
		player = a.seedFuzz(seed, trades, hash);
		a.start();
		a.awaitUpgraded(player);
		a.login(hash, player);
		for (int i = 0; i < 20; i++)
		{
			a.flip(hash, LOGS, 10 + i, 140 + i, 150 + i);
		}
		settle();
		check("in step");
		before[0] = numbers(a, hash);
		a.stop();
		List<StoredRecord> voids = new ArrayList<>();
		fake().voidSome(user, hash, new Random(seed), 3).forEach(v -> voids.add(StoredRecord.of(site.now(), new int[0], v)));
		assertTrue("voided " + voids.size(), voids.size() > 10);
		a.signedIn = false;
		a.restart();
		a.rt.engine().appendRemote(hash, voids).join();
		a.rt.engine().settleRemote().join();
		a.stop();
		a.cursor = site.transport(user).hello(null).getCursor();
		withoutFlags(a, hash);
		a.signedIn = true;
		return a;
	}

	/** The client is killed again and again while it puts right what an older plugin left. In the end everything is as before. */
	@Test
	public void killedWhileItHeals() throws Exception
	{
		Assume.assumeTrue("the site voids results", isFake());
		String suffix = folderSuffix;
		for (int c = 0; c < 3; c++)
		{
			folderSuffix = String.valueOf(folderRun++);
			String hash = h(KNOWN) + folderSuffix;
			Random rnd = new Random(c);
			String[] before = {null};
			Pc a = damaged(hash, 2_330 + c, 600, before);
			for (int k = 0; k < 2 * c; k++)
			{
				startAfterAKill(a);
				a.login(hash, player);
				Thread t = new Thread(() ->
				{
					try
					{
						a.tick();
						a.tick();
					}
					catch (Exception | Error e)
					{
						// killed
					}
				});
				t.start();
				Thread.sleep(rnd.nextInt(300));
				a.crash();
				t.join(20_000);
				site.advance(600_000);
			}
			startAfterAKill(a);
			a.login(hash, player);
			settle();
			site.advance(3_600_000);
			settle();
			assertEquals("killed " + 2 * c + " times", before[0], numbers(a, hash));
			Pc b = pc("B");
			b.start();
			settle();
			assertEquals("killed " + 2 * c + " times, a new PC", before[0], numbers(b, hash));
			refusals.clear(); // (pushed twice around a kill)
			check("killed " + 2 * c + " times");
			startOver();
		}
		folderSuffix = suffix;
	}

	/** Nothing can be written the first time the client puts such a folder right (a full disk): it does so the next time. */
	@Test
	public void nothingCanBeWrittenWhileItHeals() throws Exception
	{
		Assume.assumeTrue("the site voids results", isFake());
		String suffix = folderSuffix;
		folderSuffix = String.valueOf(folderRun++);
		String hash = h(KNOWN) + folderSuffix;
		String[] before = {null};
		Pc a = damaged(hash, 2_620, 200, before);
		a.restart();
		java.lang.reflect.Field f = com.flippingutilities.v2.ledger.LedgerEngine.class.getDeclaredField("state");
		f.setAccessible(true);
		Object engine = f.get(a.rt.engine());
		java.lang.reflect.Field readOnly = engine.getClass().getDeclaredField("readOnly");
		java.lang.reflect.Field gate = engine.getClass().getDeclaredField("gate");
		readOnly.setAccessible(true);
		gate.setAccessible(true);
		Object was = gate.get(engine);
		gate.set(engine, null);
		readOnly.set(engine, true);
		try
		{
			a.tick();
		}
		catch (Exception | AssertionError e)
		{
			// the round failed
		}
		readOnly.set(engine, false);
		gate.set(engine, was);
		assertFalse("not done yet", a.rt.read(() -> a.rt.profile().account(hash).state().section("sync").has("edits")).join());
		site.advance(3_600_000);
		a.login(hash, player);
		settle();
		assertEquals("healed", before[0], numbers(a, hash));
		a.rt.engine().reloadLater(hash, Collections.singleton(LOGS), false).join();
		a.rt.engine().settleRemote().join();
		assertEquals("its item calculated again", before[0], numbers(a, hash));
		a.stop();
		a.restart();
		a.login(hash, player);
		settle();
		assertEquals("after a restart", before[0], numbers(a, hash));
		folderSuffix = suffix;
	}

	/**
	 * The site refuses a result, this PC drops it and is killed before it calculated the account again. The folder says what is left to do,
	 * so the next start does it.
	 */
	@Test
	public void killedAfterADroppedResult() throws Exception
	{
		Assume.assumeTrue("the site refuses a result", isFake());
		String suffix = folderSuffix;
		newAccount(2_600);
		String hash = h(NEW_FOLDER);
		one.flip(hash, LOGS, 100, 140, 150);
		settle();
		one.flip(hash, LOGS, 50, 141, 151);
		String before = numbers(one, hash);
		fake().refuseResults = 1;
		one.ledger.beforeReloadForTest = () ->
		{
			throw new IllegalStateException("killed");
		};
		for (int i = 0; i < 3 && fake().refuseResults > 0; i++)
		{
			try
			{
				one.tick();
			}
			catch (Exception | AssertionError e)
			{
				// killed
			}
		}
		assertEquals("refused", 0, fake().refuseResults);
		one.crash();
		one.restart();
		org.junit.Assert.assertNotEquals("the result is gone", before, numbers(one, hash));
		one.login(hash, player);
		settle();
		site.advance(3_600_000);
		settle();
		assertEquals(before, numbers(one, hash));
		refusals.clear();
		check("after the kill");
		folderSuffix = suffix;
	}

	/**
	 * The site refuses a result while this PC can't write: the account's state, which says that the result is dropped, or the line that is
	 * calculated instead. Once it can write again the account is whole, here and on the site.
	 */
	@Test
	public void refusedWhileNothingCanBeWritten() throws Exception
	{
		Assume.assumeTrue("the site refuses a result", isFake());
		String suffix = folderSuffix;
		for (String what : new String[]{"the state", "the journal"})
		{
			newAccount(2_620);
			String hash = h(NEW_FOLDER);
			one.flip(hash, LOGS, 100, 140, 150);
			settle();
			one.flip(hash, LOGS, 50, 141, 151);
			String before = numbers(one, hash);
			Path dir = one.root.resolve("accounts").resolve(hash), backup = dir.resolve("account.json.bak"), kept = dir.resolve("kept");
			List<Path> journals;
			try (java.util.stream.Stream<Path> files = Files.list(dir))
			{
				journals = files.filter(f -> f.toString().endsWith(".jsonl")).collect(java.util.stream.Collectors.toList());
			}
			fake().refuseResults = 1;
			java.util.concurrent.atomic.AtomicBoolean full = new java.util.concurrent.atomic.AtomicBoolean();
			one.net.afterPush = () ->
			{
				// from the moment the refusal is here
				if (fake().refuseResults > 0 || !full.compareAndSet(false, true))
				{
					return;
				}
				try
				{
					if (what.equals("the state"))
					{
						// (the backup is written first: a folder in its place stops the save)
						Files.move(backup, kept);
						Files.createDirectory(backup);
						Files.createFile(backup.resolve("x"));
					}
					else
					{
						journals.forEach(f -> assertTrue(f.toFile().setWritable(false)));
					}
				}
				catch (IOException e)
				{
					throw new java.io.UncheckedIOException(e);
				}
			};
			for (int i = 0, after = 0; i < 9 && after < 3; i++, after += full.get() ? 1 : 0)
			{
				try
				{
					one.tick();
				}
				catch (Exception | AssertionError e)
				{
					// the round failed
				}
				site.advance(120_000);
			}
			one.net.afterPush = null;
			assertTrue(what + ": refused", full.get());
			if (what.equals("the state"))
			{
				Files.delete(backup.resolve("x"));
				Files.delete(backup);
				Files.move(kept, backup);
			}
			else
			{
				journals.forEach(f -> assertTrue(f.toFile().setWritable(true)));
			}
			site.advance(3_600_000);
			settle();
			refusals.clear();
			assertEquals(what, before, numbers(one, hash));
			check(what);
			one.stop();
			one.restart();
			one.login(hash, player);
			settle();
			assertEquals(what + ", after a restart", before, numbers(one, hash));
			check(what + ", after a restart");
			startOver();
		}
		folderSuffix = suffix;
	}

	/** This PC lost the results it had pulled of an account, as if they never came. */
	private void withoutPulledResults(Pc p, String hash) throws Exception
	{
		p.rt.read(() ->
		{
			List<Long> gone = new ArrayList<>();
			p.rt.accountRuntime(hash).store.loadAll(e ->
			{
				if (e.isRemote() && e.getRecord() instanceof TransactionRecord)
				{
					gone.add(e.getPosition());
				}
			});
			assertFalse(gone.isEmpty());
			p.rt.ledgerStore().markDead(hash, gone);
			p.rt.engine().reloadLater(hash, Collections.emptySet(), true).join();
			return null;
		}).join();
		p.rt.engine().settleRemote().join();
		p.stop();
		p.restart();
	}

	/** Rebuilt here, or upgraded from a file while the site has the account: it writes and sends nothing before it is compared with the site's. */
	@Test
	public void nothingIsWrittenBeforeItIsCompared() throws Exception
	{
		int n = 8_450;
		for (String how : new String[]{"a rebuild", "a second PC, upgraded offline"})
		{
			Pc a = pc("A"), b = pc("B"), p = how.equals("a rebuild") ? a : b;
			String x = h(String.valueOf(n)), name = a.seedFuzz(n++, 100, x);
			Files.copy(a.root.resolve(name + ".json"), b.root.resolve(name + ".json"));
			if (p == b)
			{
				b.net.offline = true;
				b.start();
				b.awaitUpgraded(name);
			}
			upgradedAs(a, x, name, MigrationMode.RECALC);
			a.login(x, name);
			a.flip(x, 561, 10, 119, 127);
			a.logout(x);
			rounds();
			// (several pages: more than one round goes by)
			p.net.pageLimit = 200;
			List<String> early = Collections.synchronizedList(new ArrayList<>());
			java.util.concurrent.atomic.AtomicInteger looks = new java.util.concurrent.atomic.AtomicInteger();
			java.util.function.BooleanSupplier waits = () -> p.rt.read(() ->
			{
				AccountRuntime r = p.rt.accountRuntime(x);
				JsonObject s = r == null ? null : r.store.state().section(LedgerSync.SECTION);
				return s != null && !(s.has(LedgerSync.RECONCILED) && s.get(LedgerSync.RECONCILED).getAsBoolean());
			}).join();
			Runnable look = () ->
			{
				if (waits.getAsBoolean())
				{
					looks.incrementAndGet();
					if (!p.ledger.unreconciled().contains(x))
					{
						early.add("the engine isn't told that it waits");
					}
					if (p.rt.engine().writes(x) && !p.engine.isLocal()) // (offline it writes for itself)
					{
						early.add("writes");
					}
				}
			};
			p.net.afterPull = look;
			p.net.onPush = records ->
			{
				if (records.stream().anyMatch(o -> x.equals(o.getAccount())) && waits.getAsBoolean())
				{
					early.add("sends " + records.size());
				}
			};
			if (p == a)
			{
				assertTrue(a.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
			}
			b.net.offline = false;
			if (p == b)
			{
				b.login(x, name);
			}
			for (int i = 0; i < 10; i++)
			{
				p.tick();
				look.run(); // (between two rounds)
				site.advance(1_000);
			}
			rounds();
			assertTrue(how + ": it was looked at meanwhile", looks.get() > 0);
			assertEquals(how, Collections.emptyList(), early);
			check(how);
			startOver();
		}
	}

	private static int repaired(Pc p, String hash)
	{
		return p.rt.read(() ->
		{
			JsonObject m = p.rt.accountRuntime(hash).store.state().section(LedgerSync.SECTION).getAsJsonObject(LedgerSync.MERGE);
			return m == null || !m.has("repairs") ? 0 : m.get("repairs").getAsInt();
		}).join();
	}

	/**
	 * The site has a result that this PC doesn't, and refuses the one this PC makes of the same units. This PC pulls the account again from
	 * the start, and takes the site's.
	 */
	@Test
	public void aRefusedResultStartsARepair() throws Exception
	{
		String suffix = folderSuffix;
		newAccount(2_650);
		String x = h(NEW_FOLDER);
		one.flip(x, LOGS, 100, 140, 150);
		one.logout(x);
		settle();
		site.advance(LEASE_OVER_MS);
		Map<String, String> was = siteState().liveJson;
		withoutPulledResults(other, x);
		other.login(x, player);
		settle();
		for (int i = 0; i < 3; i++)
		{
			site.advance(3_600_000);
			settle();
		}
		synchronized (refusals)
		{
			// (and the voids of those it had made: the site never had them)
			assertTrue(refusals.toString(), refusals.stream().anyMatch(r -> r.contains(SyncResult.OVER_ALLOCATED))
				&& refusals.stream().allMatch(r -> r.contains(SyncResult.OVER_ALLOCATED) || r.contains("UNKNOWN_TRANSACTION")));
			refusals.clear();
		}
		assertEquals("once", 1, repaired(other, x));
		assertEquals("", mapDiff(was, siteState().liveJson));
		check("repaired");
		other.stop();
		other.restart();
		settle();
		check("repaired, after a restart");
		folderSuffix = suffix;
	}

	/** Repairs don't help against a site that refuses what this PC calculates whatever it does: they end, and the status says so. */
	@Test
	public void repairsThatDontHelpEnd() throws Exception
	{
		Assume.assumeTrue("the site refuses results", isFake());
		String suffix = folderSuffix;
		newAccount(2_660);
		String x = h(NEW_FOLDER);
		fake().refuseResults = Integer.MAX_VALUE;
		one.flip(x, LOGS, 100, 140, 150);
		String here = numbers(one, x);
		com.flippingutilities.v2.sync.SyncV2Status.AccountState stopped = com.flippingutilities.v2.sync.SyncV2Status.AccountState.REPAIRS_STOPPED;
		for (int i = 0; i < 30; i++)
		{
			settle();
			assertTrue("only then", one.engine.status().getAccounts().get(x) != stopped || repaired(one, x) == LedgerSync.REPAIR_MAX);
			site.advance(3_600_000);
		}
		assertEquals(stopped, one.engine.status().getAccounts().get(x));
		assertEquals(LedgerSync.REPAIR_MAX, repaired(one, x));
		assertEquals("it counts here", here, numbers(one, x));
		long pulled = one.engine.counters()[2];
		site.advance(24 * 3_600_000L);
		settle();
		assertEquals("nothing is pulled again", pulled, one.engine.counters()[2]);
		fake().refuseResults = 0;
		one.flip(x, LOGS, 10, 141, 152);
		settle();
		assertEquals("what comes after it goes up", 1, results(one.lastTrade, false));
		refusals.clear();
		folderSuffix = suffix;
	}

	/** An account that another osrs.cloud user has, on a PC where nobody plays it: it is shown as that, and nothing of it is asked for. */
	@Test
	public void anotherSiteUsersAccountThatIsntPlayed() throws Exception
	{
		Pc o = pc("O", user + "-other");
		String x = h("9811"), name = o.seedFuzz(97, 20, x);
		o.start();
		o.awaitUpgraded(name);
		o.login(x, name);
		settle(o);
		o.stop();
		Pc a = pc("A");
		a.seedFuzz(97, 20, x);
		a.start();
		a.awaitUpgraded(name);
		for (int i = 0; i < 3; i++)
		{
			settle();
			assertEquals(com.flippingutilities.v2.sync.SyncV2Status.AccountState.OTHER_USER, a.engine.status().getAccounts().get(x));
			site.advance(2 * 3_600_000L);
		}
		assertEquals("no lease", Collections.emptySet(), a.net.leaseAsks);
		assertEquals("no result", 0, a.net.derivedPushedCount(x));
		synchronized (refusals)
		{
			assertTrue(refusals.toString(), refusals.size() <= 4 && refusals.stream()
				.allMatch(r -> r.contains("ACCOUNT_OWNED_BY_OTHER_USER") && r.contains("\"k\":\"acct\"")));
			refusals.clear();
		}
	}

	/**
	 * An account this PC synced goes to another osrs.cloud user, and comes back while RuneLite stays open. It is shown as this user's with the
	 * first line the site takes, and all of it goes up then.
	 */
	@Test
	public void anAccountComesBackFromAnotherSiteUser() throws Exception
	{
		Assume.assumeTrue("the site gives it away", isFake());
		com.flippingutilities.v2.sync.SyncV2Status.AccountState theirs = com.flippingutilities.v2.sync.SyncV2Status.AccountState.OTHER_USER;
		String suffix = folderSuffix;
		newAccount(2_680);
		String x = h(NEW_FOLDER);
		one.flip(x, LOGS, 100, 140, 150);
		settle();
		fake().give(x, user + "-other");
		site.advance(LEASE_OVER_MS);
		settle(); // (its lease is refused first)
		assertEquals(theirs, one.engine.status().getAccounts().get(x));
		one.flip(x, LOGS, 10, 141, 152);
		String meanwhile = one.lastTrade;
		settle();
		assertEquals(theirs, one.engine.status().getAccounts().get(x));
		assertEquals(0, results(meanwhile, false));
		fake().give(x, user);
		one.flip(x, LOGS, 20, 142, 155);
		String then = one.lastTrade;
		one.tick();
		assertNotEquals("at once", theirs, one.engine.status().getAccounts().get(x));
		settle();
		assertEquals("its results go up again", 1, results(then, false));
		assertEquals("those from before, too", 1, results(meanwhile, false));
		refusals.removeIf(r -> r.contains("ACCOUNT_OWNED_BY_OTHER_USER"));
		check("back");
		// one answer that says both: the last line counts
		List<SyncLedger.Outgoing> sent = new ArrayList<>();
		for (StoredRecord v : one.rt.read(() -> one.rt.ledgerStore().append(x, Arrays.asList(
			StoredRecord.of(site.now(), new int[]{LOGS}, one.trades(x).get(0)), StoredRecord.of(site.now(), new int[]{LOGS}, one.trades(x).get(0))))).join())
		{
			sent.add(new SyncLedger.Outgoing(x, v.getRecord(), v.getPosition(), v.getArrivedAt(), v.getItems()));
		}
		SyncResult yes = SyncResult.ok("t", "x", 1), no = SyncResult.rejected("t", "x", "ACCOUNT_OWNED_BY_OTHER_USER", null);
		one.ledger.acknowledged(sent, Arrays.asList(yes, no));
		assertEquals(Collections.singleton(x), one.ledger.foreignAccounts());
		one.ledger.acknowledged(sent, Arrays.asList(no, yes));
		assertEquals(Collections.emptySet(), one.ledger.foreignAccounts());
		folderSuffix = suffix;
	}

	/** The site voids results this PC never got: nothing to take back here, and the status counts them. */
	@Test
	public void voidsOfResultsThatArentHereAreCounted() throws Exception
	{
		Assume.assumeTrue("the site voids results", isFake());
		String suffix = folderSuffix;
		newAccount(2_670);
		String x = h(NEW_FOLDER);
		one.flip(x, LOGS, 100, 140, 150);
		settle();
		assertEquals(0, other.engine.status().getOrphanVoids());
		withoutPulledResults(other, x);
		int voids = fake().voidSome(user, x, new Random(1), 1).size();
		assertTrue(voids > 0);
		other.tick();
		assertEquals(voids, other.engine.status().getOrphanVoids());
		one.tick();
		assertEquals(0, one.engine.status().getOrphanVoids());
		folderSuffix = suffix;
	}

	/**
	 * The site refused a result, so the account is pulled again from the start. Meanwhile another PC's fills of an order arrive that this PC
	 * recorded otherwise, and the line goes down after each page. The order counts once, with all of its units.
	 */
	@Test
	public void aRepairWhileAnOrderIsPutRight() throws Exception
	{
		Assume.assumeTrue("the site refuses a result", isFake());
		String x = twoWith("6195");
		Pc a = pcs.get(0), b = pcs.get(1);
		a.login(x, "Mover");
		shows(a, x, x + "-a", 100, false);
		a.logout(x);
		settle();
		a.net.offline = true;
		site.advance(LEASE_OVER_MS);
		a.login(x, "Mover");
		shows(a, x, x + "-a", 200, false);
		a.logout(x);
		a.tick();
		site.advance(60_000);
		b.rt.otherPcsMs = 1;
		b.login(x, "Mover");
		settle(b);
		assertTrue("B writes it", b.engine.isWriter(x));
		fake().refuseResults = 1;
		b.flip(x, 561, 10, 119, 127);
		String sale = b.lastTrade;
		b.net.afterPush = () -> b.net.pullBudget = fake().refuseResults == 0 ? 0 : b.net.pullBudget; // (the pull waits)
		for (int i = 0; i < 3; i++)
		{
			b.tick();
		}
		b.net.afterPush = null;
		assertEquals("refused, and to be pulled again", 1, repaired(b, x));
		shows(b, x, x + "-b", 250, true);
		site.advance(20_000);
		shows(b, x, x + "-b", 400, false);
		a.net.offline = false;
		a.tick();
		java.util.function.BooleanSupplier overtaken = () -> b.rt.read(() ->
			b.rt.accountRuntime(x).store.state().section(LedgerSync.SECTION).has(LedgerSync.OVERTAKEN)).join();
		b.net.pageLimit = 1;
		int rounds = 0;
		for (int i = 0; i < 40; i++)
		{
			b.net.pullBudget = 1; // (the line goes down after each page)
			b.tick();
			site.advance(1_000);
			rounds += overtaken.getAsBoolean() ? 1 : 0;
		}
		assertTrue("the pull goes on with an order to put right", rounds > 1);
		b.net.pullBudget = Integer.MAX_VALUE;
		b.net.pageLimit = Integer.MAX_VALUE;
		settle(b);
		assertFalse(overtaken.getAsBoolean());
		b.logout(x);
		settle();
		site.advance(3_700_000);
		settle();
		for (Pc p : pcs)
		{
			assertEquals(p + NL + p.dumpItem(x, 560), Collections.singletonMap(x + "-a", 400L), counted(p, x, 560));
		}
		assertEquals("the refused result", 1, results(sale, false));
		refusals.clear();
		check("repaired in between");
		Pc c = brandNew();
		assertEquals(counted(a, x, 560), counted(c, x, 560));
		check("a new PC");
	}

	/** The history is made again, and once more before it was back from the site: refused, and it says what to wait for. */
	@Test
	public void madeAgainBeforeItIsBack() throws Exception
	{
		String suffix = folderSuffix;
		newAccount(2_640);
		String hash = h(NEW_FOLDER);
		settle();
		// (the other PC's own 1.x file has nothing: all of it came from the site)
		String before = numbers(other, hash);
		other.net.offline = true;
		assertTrue(other.rt.rebuild(hash, MigrationMode.RECALC, null, null).join());
		try
		{
			other.rt.rebuild(hash, MigrationMode.RECALC, null, null).join();
			fail("the history isn't here");
		}
		catch (java.util.concurrent.CompletionException e)
		{
			assertEquals(V2Runtime.STILL_COMING, e.getCause().getMessage());
		}
		other.net.offline = false;
		settle();
		assertEquals(before, numbers(other, hash));
		assertTrue("now it can", other.rt.rebuild(hash, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(before, numbers(other, hash));
		check("made again twice");
		folderSuffix = suffix;
	}

	/** Deleted sales, and sales that were hidden and shown again, are no reason to calculate a healthy account again. */
	@Test
	public void aHealthyAccountIsNotCalculatedAgain() throws Exception
	{
		String suffix = folderSuffix;
		for (String what : new String[]{"a sale deleted", "a sale deleted and brought back", "a sale deleted, then counted again", "a sale hidden", "a sale hidden and shown again"})
		{
			newAccount(2_400);
			String hash = h(NEW_FOLDER);
			one.flip(hash, LOGS, 100, 140, 150);
			TradeRecord sale = one.trade(hash, one.lastTrade).toBuilder().account(hash).build();
			one.flip(hash, LOGS, 50, 141, 151);
			if (what.contains("deleted"))
			{
				DecisionRecord d = delete(one, hash, sale.getId());
				one.rt.engine().apply(hash, d).join();
				site.advanceQuietly(1_000);
				if (what.contains("back"))
				{
					set(one, hash, d.getId(), false);
				}
				else if (what.contains("counted"))
				{
					// ("The trade counts again" is a choice of its own)
					one.rt.engine().apply(hash, delete(one, hash, sale.getId()).toBuilder().op(DecisionOp.INCLUDE_TRADE).build()).join();
				}
			}
			else
			{
				one.rt.engine().append(hash, Collections.singletonList(sale.toBuilder().excluded(true).modifiedAt(site.now()).build())).join();
				site.advanceQuietly(1_000);
				if (what.contains("again"))
				{
					one.rt.engine().append(hash, Collections.singletonList(sale.toBuilder().excluded(false).modifiedAt(site.now()).build())).join();
				}
			}
			settle();
			one.stop();
			withoutFlags(one, hash);
			one.restart();
			one.login(hash, player);
			settle();
			assertEquals(what + ": the results add up", 1,
				one.rt.read(() -> one.rt.profile().account(hash).state().section("sync").get("verified").getAsInt()).join().intValue());
			check(what);
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * A sale was answered on a PC whose clock is ahead. Then another PC, or the same one with its clock put right, records something that
	 * changes the recipe's lot. The lot goes up with its result: the site has the sale at once and refuses nothing.
	 */
	@Test
	public void theLotGoesUpWithItsResultWhateverTheClocks() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		String suffix = folderSuffix;
		for (String then : new String[]{"a late purchase", "a purchase deleted", "a purchase left out", "a late purchase, one PC"})
		{
			for (long ahead : new long[]{600_000, 20_000})
			{
				String what = then + ", the clock " + ahead / 1_000 + " s ahead";
				folderSuffix = String.valueOf(folderRun++);
				onePlaysTwoHaveIt(2_700 + folderRun);
				String hash = h(NEW_FOLDER);
				long early = site.now() - 60_000;
				trades(one, hash, THREE, true, 40, 6_000, site.now());
				String cheap = trades(one, hash, THREE, true, 40, 4_000, early);
				String sale = trades(one, hash, FOUR, false, 30, 9_000, site.now());
				settle();
				Pc answers = then.endsWith("one PC") ? one : other;
				if (answers == other)
				{
					one.logout(hash);
					settle();
				}
				answers.skew = ahead;
				if (answers == other)
				{
					other.login(hash, player);
					settle();
				}
				answers.rt.engine().apply(hash, decanted(hash, sale, 30, true)).join();
				settle();
				if (answers == other)
				{
					other.logout(hash);
					settle();
					one.login(hash, player);
					settle();
				}
				one.skew = 0;
				if (then.startsWith("a late purchase"))
				{
					trades(one, hash, THREE, true, 20, 3_000, early - 60_000);
				}
				else
				{
					TradeRecord t = one.trade(hash, cheap).toBuilder().modifiedAt(site.now()).build();
					one.rt.engine().append(hash, Collections.singletonList(then.endsWith("deleted") ? t.toBuilder().deleted(true).build()
						: t.toBuilder().excluded(true).build())).join();
				}
				settle();
				assertEquals(what + ": " + refusals, 0, refusals.size());
				assertEquals(what + ": the site has the sale", 1, siteState().live.values().stream()
					.filter(x -> x.getOutputs().stream().anyMatch(l -> l.getRef().startsWith("f:" + sale))).count());
				allTheSame(what, hash);
				assertEquals(what + ": " + refusals, 0, refusals.size());
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/**
	 * A recipe of several products was chosen on a PC whose clock is ahead, and taken back or changed on another. The first one has its own
	 * line with a later arrival then, which doesn't mean that the site cut the recipe: nothing is put off, and nothing stays waiting.
	 */
	@Test
	public void aRecipeEditedWhereTheClockIsBehind() throws Exception
	{
		if (schema() < 2)
		{
			return;
		}
		String suffix = folderSuffix;
		for (boolean takenBack : new boolean[]{true, false})
		{
			String what = takenBack ? "taken back" : "changed";
			newAccount(2_360);
			String hash = h(NEW_FOLDER);
			trades(one, hash, THREE, true, 80, 6_000, site.now());
			String sale = trades(one, hash, FOUR, false, 30, 9_000, site.now());
			settle();
			one.logout(hash);
			settle();
			other.skew = 600_000;
			other.login(hash, player);
			settle();
			DecisionRecord d = decanted(hash, sale, takenBack ? 30 : 15, true);
			other.rt.engine().apply(hash, d).join();
			settle();
			other.logout(hash);
			settle();
			one.login(hash, player);
			settle();
			DecisionRecord whole = decanted(hash, sale, 30, true);
			RecipeNode.CoProduct vials = whole.getTree().getCoProducts().get(0);
			one.rt.engine().apply(hash, takenBack ? d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build()
				: whole.toBuilder().id(d.getId()).madeAt(d.getMadeAt()).tree(whole.getTree().toBuilder().clearCoProducts().coProduct(new RecipeNode.CoProduct(
					vials.getItemId(), vials.getQty(), d.getTree().getCoProducts().get(0).getLot(), vials.getWeight())).build()).build()).join();
			allTheSame(what, hash);
			assertEquals(what, takenBack ? 0 : 1, siteState().live.values().stream()
				.filter(x -> x.getOutputs().stream().anyMatch(l -> l.getRef().startsWith("f:" + sale))).count());
			startOver();
		}
		folderSuffix = suffix;
	}

	/**
	 * Two PCs that play two accounts moved some of the same units to the other account while both were offline, or one of them took its move
	 * back: every PC, a new one and a calculation from the start show the same for both accounts.
	 */
	@Test
	public void theSameUnitsMovedToAnotherAccountOnTwoPcs() throws Exception
	{
		for (int how = 0; how < 6; how++)
		{
			one = pc("A");
			other = pc("B");
			String main = h("" + (2_370 + 2 * how)), alt = h("" + (2_371 + 2 * how));
			one.start();
			other.start();
			for (String n : new String[]{main, alt})
			{
				for (Pc p : new Pc[]{one, other})
				{
					p.login(n, "Name " + n);
					awaitTrue("opened", () -> p.rt.upgraded(n));
					settle();
					p.logout(n);
					settle();
					site.advance(LEASE_OVER_MS);
					settle();
				}
			}
			String lot = trades(one, main, 4151, true, 6, 1_000, site.now()), late = trades(one, main, 4151, true, 6, 1_100, site.now());
			settle();
			for (Pc p : new Pc[]{one, other})
			{
				p.net.offline = true;
			}
			DecisionRecord.DecisionRecordBuilder move = DecisionRecord.builder().account(main).type(DecisionType.EDIT).op(DecisionOp.TRANSFER).ref("f:" + lot + ":0")
				.toAccount(alt).origin(Origin.USER);
			DecisionRecord first = move.id("z-first").from(0L).to(4L).madeAt(site.now()).build();
			one.rt.engine().apply(main, first, 4151).join();
			site.advance(1_000);
			DecisionRecord second = move.id("a-second").from(how % 2 == 0 ? 2L : 0L).to(6L).madeAt(site.now()).build();
			other.rt.engine().apply(main, second, 4151).join();
			site.advance(1_000);
			if (how / 2 == 1)
			{
				one.rt.engine().apply(main, first.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), 4151).join();
			}
			if (how / 2 == 2)
			{
				// more of the first one's units go another way
				other.rt.engine().apply(main, move.id("m-third").ref("f:" + late + ":0").from(1L).to(3L).madeAt(site.now()).build(), 4151).join();
			}
			for (Pc p : new Pc[]{one, other})
			{
				p.net.offline = false;
				site.advance(60_000);
				settle();
			}
			sameOnBoth("way " + how, main, alt);
			other.login(alt, "Name " + alt);
			settle();
			trades(other, alt, 4151, false, 5, 1_300, site.now());
			sameOnBoth("way " + how + ", sold there", main, alt);
			startOver();
		}
	}

	private void sameOnBoth(String what, String... accounts) throws Exception
	{
		settle();
		site.advance(3_700_000);
		settle();
		Pc third = pc("C");
		third.start();
		settle();
		for (int i = 0; i < 2; i++)
		{
			for (String a : accounts)
			{
				for (Pc p : Arrays.asList(other, third))
				{
					assertEquals(what + ", " + a + " on " + p + (i == 0 ? "" : ", calculated again"), calculated(one, a), calculated(p, a));
				}
			}
			for (Pc p : Arrays.asList(one, other, third))
			{
				p.rt.engine().rebuild(accounts[0]).join();
			}
			settle();
			check(what + (i == 0 ? "" : ", calculated again"));
		}
		third.stop();
		pcs.remove(third);
	}

	/**
	 * One PC makes the history again from its 1.x file, the other one doesn't, and changes a choice meanwhile. 1.x has a part of an order and 2.0
	 * the rest, or 1.x saved more of it after the upgrade: the parts, the choices about them and what follows are the same on both, on a
	 * new PC and in a calculation from the start. The choices of older versions have no time of edit.
	 */
	@Test
	public void onlyOnePcMakesTheHistoryAgain() throws Exception
	{
		String suffix = folderSuffix;
		for (int add : new int[]{0, 10, 36})
		{
			for (int how = 0; how < 4; how++)
			{
				folderSuffix = String.valueOf(folderRun++);
				String x = h(NEW_FOLDER), what = add + " more in 1.x, way " + how;
				one = orderInParts(x, add);
				other = pc("B");
				other.start();
				settle();
				other.login(x, player);
				settle();
				other.logout(x);
				settle();
				Long edited = how % 2 == 0 ? null : (Long) site.now();
				DecisionRecord first = decision(x, DecisionOp.MOVE).ref("f:" + partOf + (add == 0 ? ":2" : ":1")).from(add == 0 ? 22L : add == 10 ? 2L : 10L)
					.to(add == 0 ? 24L : add == 10 ? 4L : 13L).pool(Pool.PERSONAL).modifiedAt(edited).build();
				one.rt.engine().apply(x, first, 1333).join();
				site.advance(1_000);
				if (add != 36)
				{
					one.rt.engine().apply(x, decision(x, DecisionOp.MOVE).ref("f:" + partOf + ":2").from(24L).to(26L).pool(Pool.PERSONAL).modifiedAt(edited)
						.build(), 1333).join();
					site.advance(1_000);
				}
				String sold = trades(one, x, 1333, false, 6, 9_700, site.now());
				DecisionRecord made = decision(x, DecisionOp.PRODUCED).producedMode(com.flippingutilities.v2.model.ProducedMode.ZERO).ref("f:" + sold + ":0")
					.from(2L).to(5L).modifiedAt(edited).build();
				one.rt.engine().apply(x, made, 1333).join();
				site.advance(1_000);
				one.rt.engine().apply(x, decision(x, DecisionOp.POOL_TRADE).tradeId(partOf).pool(Pool.MERCH).build(), 1333).join();
				settle();
				check(what + ", chosen");
				site.advance(3L * 24 * 3_600_000L);
				if (how >= 2)
				{
					// (before the first PC makes it again: that one has this choice from the site later)
					other.net.offline = true;
					set(other, x, first.getId(), false, 1333);
					other.net.offline = false;
				}
				one.net.offline = how >= 2;
				assertTrue(one.rt.rebuild(x, MigrationMode.RECALC, null, null).join());
				if (how == 3)
				{
					set(one, x, made.getId(), false, 1333);
				}
				one.net.offline = false;
				settle();
				check(what);
				allTheSame(what, x);
				assertEquals(what, how == 3 ? 0 : 1, activeOf(made.getId(), x));
				assertEquals(what, how >= 2 ? 0 : 1, activeOf(first.getId(), x));
				startOver();
			}
		}
		folderSuffix = suffix;
	}

	/** Whether a choice counts in the last version the second PC has. */
	private int activeOf(String id, String hash)
	{
		LedgerRecord[] last = {null};
		other.rt.read(() ->
		{
			other.rt.ledgerStore().loadAll(hash, l ->
			{
				if (l.getRecord() instanceof DecisionRecord && id.equals(((DecisionRecord) l.getRecord()).getId()) && (last[0] == null || Edits.changedAt(l.getRecord()) >= Edits.changedAt(last[0])))
				{
					last[0] = l.getRecord();
				}
			});
			return null;
		}).join();
		return ((DecisionRecord) last[0]).isActive() ? 1 : 0;
	}

	/**
	 * After a rebuild the site doesn't know the results of the old folder, and refuses each of their voids: over a thousand in one answer.
	 * They are all dead at once, and the account's state is written once, not once each.
	 */
	@Test
	public void refusedVoidsAreSavedOnce() throws Exception
	{
		onePlaysTwoHaveIt(2_500);
		String hash = h(NEW_FOLDER);
		settle();
		List<StoredRecord> voids = new ArrayList<>();
		for (int i = 0; i < 1_200; i++)
		{
			voids.add(StoredRecord.of(site.now(), new int[]{LOGS}, VoidRecord.builder().transactionId("gone-" + i).at(site.now()).reason("test").build()));
		}
		List<SyncLedger.Outgoing> sent = new ArrayList<>();
		List<SyncResult> answers = new ArrayList<>();
		Set<Long> positions = new TreeSet<>();
		for (StoredRecord v : one.rt.read(() -> one.rt.ledgerStore().append(hash, voids)).join())
		{
			positions.add(v.getPosition());
			sent.add(new SyncLedger.Outgoing(hash, v.getRecord(), v.getPosition(), v.getArrivedAt(), v.getItems()));
			answers.add(SyncResult.rejected("v", "x", "UNKNOWN_TRANSACTION", null));
		}
		one.ledger.acknowledged(sent, answers);
		assertTrue(one.rt.read(() -> one.rt.ledgerStore().dead(hash)).join().containsAll(positions));
		assertTrue("saved", deadIn(one, hash, "account.json").containsAll(positions));
		assertTrue("the save before had none of them", Collections.disjoint(deadIn(one, hash, "account.json.bak"), positions));
		settle();
		check("after it");
		one.stop();
		one.restart();
		settle();
		check("after a restart");
	}

	private static Set<Long> deadIn(Pc p, String hash, String file) throws IOException
	{
		Set<Long> out = new TreeSet<>();
		try (java.util.stream.Stream<Path> all = Files.walk(p.root))
		{
			for (Path f : all.filter(x -> x.getFileName().toString().equals(file) && x.getParent().getFileName().toString().equals(hash))
				.collect(java.util.stream.Collectors.toList()))
			{
				com.google.gson.JsonObject o = new com.google.gson.Gson().fromJson(new String(Files.readAllBytes(f), java.nio.charset.StandardCharsets.UTF_8),
					com.google.gson.JsonObject.class);
				com.google.gson.JsonObject sync = o.getAsJsonObject("sync");
				com.google.gson.JsonArray dead = sync.has("dead") ? sync.getAsJsonArray("dead") : new com.google.gson.JsonArray();
				if (sync.has("deadFile")) // (more than a thousand: in a file of their own)
				{
					dead.addAll(new JsonParser().parse(new String(com.flippingutilities.v2.storage.AtomicFiles.gunzip(Files.readAllBytes(
						f.resolveSibling("dead-" + sync.get("deadFile").getAsInt() + ".json.gz"))), StandardCharsets.UTF_8)).getAsJsonObject().getAsJsonArray("dead"));
				}
				dead.forEach(x -> out.add(x.getAsLong()));
			}
		}
		return out;
	}

	// ================================================================== accounts linked by a transfer

	/** Main ({@link #main}) and Alt: units bought on one and sold on the other. */
	private static final int WHIP = 4151, RUNE = 561;

	private String main;
	private String alt;

	/** Two PCs. A played Main and B Alt, or each of them both, and nobody is logged in. */
	private void linkedPcs(int id, boolean eachBoth) throws Exception
	{
		one = pc("A");
		other = pc("B");
		main = h("" + id);
		alt = h("" + (id + 1));
		one.start();
		other.start();
		for (String n : new String[]{main, alt})
		{
			for (Pc p : new Pc[]{one, other})
			{
				if (eachBoth || (p == one) == n.equals(main))
				{
					played(p, n);
				}
			}
		}
	}

	/** Plays the account there for a moment: from then on that PC may write it. */
	private void played(Pc p, String n) throws Exception
	{
		p.login(n, "Name " + n);
		awaitTrue("opened", () -> p.rt.upgraded(n));
		p.offer(n, 560, true, 1, 100);
		settle();
		p.logout(n);
		settle();
		site.advance(LEASE_OVER_MS);
		settle();
	}

	private DecisionRecord moved(String from, String lot, long units, String to, long at)
	{
		return decision(from, DecisionOp.TRANSFER).ref(lot).from(0L).to(units).toAccount(to).madeAt(at).build();
	}

	/** The site's live results of an account: kind and profit. */
	private String siteResults(String account) throws Exception
	{
		List<String> out = new ArrayList<>();
		siteState().live.values().stream().filter(x -> account.equals(x.getAccount()) && x.getType() != TxKind.TRANSFER)
			.forEach(x -> out.add(x.getType() + " " + x.getProfit()));
		Collections.sort(out);
		return String.join(", ", out);
	}

	/** Rounds with the leases renewed in between, or running out. */
	private void rounds(int n, long ms) throws Exception
	{
		for (int i = 0; i < n; i++)
		{
			settle();
			site.advance(ms);
		}
		settle();
	}

	/** Every PC, a new one and the site agree, and nothing is sent again and again. */
	private void linkedAgree(String when) throws Exception
	{
		check(when);
		int refused = leaseRefusals.size();
		rounds(4, 20_000);
		assertEquals(when + ": sent again though another PC writes it", refused, leaseRefusals.size());
		Pc third = pc("C");
		third.start();
		rounds(1, 20_000);
		check(when + ", a new PC");
		third.stop();
		pcs.remove(third);
	}

	/**
	 * Main is played on one PC while Alt is played on the other, and units bought on Main are sold on Alt. Neither PC ever gets both
	 * leases, whether they renew theirs or log out and let them run out: each writes its account's results, and the site has both.
	 */
	@Test
	public void eachPcPlaysOneOfTwoLinkedAccounts() throws Exception
	{
		int id = 2_800;
		for (boolean eachBoth : new boolean[]{false, true})
		{
			for (boolean renewed : new boolean[]{true, false})
			{
				String what = (eachBoth ? "each PC played both" : "each PC played one") + (renewed ? ", leases renewed" : ", leases run out");
				linkedPcs(id += 10, eachBoth);
				one.login(main, "Name " + main);
				other.login(alt, "Name " + alt);
				one.offer(main, WHIP, true, 5, 900);
				String buy = one.lastTrade;
				settle();
				site.advance(10_000);
				one.rt.engine().apply(main, moved(main, "f:" + buy + ":0", 2, alt, site.now()), WHIP).join();
				settle();
				site.advance(10_000);
				one.offer(main, WHIP, false, 1, 1_000);
				other.offer(alt, WHIP, false, 2, 1_010);
				settle();
				if (!renewed)
				{
					one.logout(main);
					other.logout(alt);
				}
				rounds(6, renewed ? 20_000 : LEASE_OVER_MS);
				assertEquals(what, "FLIP 80", siteResults(main));
				assertEquals(what, "FLIP 180", siteResults(alt));
				linkedAgree(what);
				startOver();
			}
		}
	}

	/** "Bought on another account" chosen on Main's PC while Alt's is off: the site has Main's flip before Alt's PC is on again. */
	@Test
	public void theOtherAccountsPcIsOff() throws Exception
	{
		int id = 2_900;
		for (int m = 0; m < 16; m++)
		{
			boolean eachBoth = (m & 1) != 0, altSold = (m & 2) != 0, restart = (m & 4) != 0, local = (m & 8) != 0;
			String what = (eachBoth ? "each PC played both" : "each PC played one") + (altSold ? ", Alt sold the others" : "")
				+ (restart ? ", a restart" : "") + (local ? ", chosen offline" : "");
			linkedPcs(id += 10, eachBoth);
			one.login(main, "Name " + main);
			other.login(alt, "Name " + alt);
			other.offer(alt, WHIP, true, 5, 900);
			String buy = other.lastTrade;
			settle();
			site.advance(10_000);
			long before = site.now() - 1;
			if (altSold)
			{
				other.offer(alt, WHIP, false, 3, 950);
			}
			one.offer(main, WHIP, false, 2, 1_000);
			settle();
			other.logout(alt);
			settle();
			other.stop();
			site.advance(LEASE_OVER_MS);
			if (local)
			{
				one.net.offline = true;
				for (int i = 0; i < 40; i++)
				{
					one.tick();
					site.advance(600_000);
				}
			}
			DecisionRecord d = moved(alt, "f:" + buy + ":0", 2, main, before);
			one.rt.engine().apply(alt, altSold ? d.toBuilder().from(3L).to(5L).build() : d, WHIP).join();
			if (restart)
			{
				one.stop();
				one.restart();
				one.login(main, "Name " + main);
			}
			if (local)
			{
				one.tick();
				one.net.offline = false;
				site.advance(600_000);
			}
			rounds(6, 20_000);
			assertEquals(what + ", Alt's PC is off", "FLIP 160", siteResults(main));
			other.start();
			rounds(6, 20_000);
			other.login(alt, "Name " + alt);
			rounds(4, 20_000);
			assertEquals(what, "FLIP 160", siteResults(main));
			assertEquals(what, altSold ? "FLIP 93" : "", siteResults(alt));
			linkedAgree(what);
			startOver();
		}
	}

	/** Alt's PC never played Main. It takes a move to Main back while nobody plays Main: Main's PC sees to it that the site follows. */
	@Test
	public void aMoveTakenBackByThePcThatNeverPlayedMain() throws Exception
	{
		int id = 3_700;
		for (boolean restart : new boolean[]{false, true})
		{
			linkedPcs(id += 10, false);
			one.login(main, "Name " + main);
			other.login(alt, "Name " + alt);
			other.offer(alt, WHIP, true, 5, 900);
			String buy = other.lastTrade;
			settle();
			site.advance(10_000);
			long before = site.now() - 1;
			one.offer(main, WHIP, false, 2, 1_000);
			settle();
			DecisionRecord d = moved(alt, "f:" + buy + ":0", 2, main, before);
			one.rt.engine().apply(alt, d, WHIP).join();
			rounds(4, 20_000);
			assertEquals("FLIP 160", siteResults(main));
			one.logout(main);
			if (restart)
			{
				one.stop();
				one.restart();
			}
			rounds(2, LEASE_OVER_MS);
			other.rt.engine().apply(alt, d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), WHIP).join();
			rounds(4, 20_000);
			assertEquals(restart ? "after a restart" : "logged out", "", siteResults(main));
			linkedAgree("taken back");
			assertFalse("and lets go of it", one.engine.isWriter(main));
			startOver();
		}
	}

	/** Both PCs use the same units of Alt before either knows what the other did: the site and both PCs end with the same results. */
	@Test
	public void bothPcsUseTheSameUnits() throws Exception
	{
		int id = 3_100;
		for (int m = 0; m < 12; m++)
		{
			boolean eachBoth = (m & 1) != 0, altFirst = (m & 2) != 0;
			String what = new String[]{"Alt sells them too", "moved to Main twice", "Alt sells them too, then taken back"}[m / 4]
				+ (eachBoth ? ", each PC played both" : ", each PC played one") + (altFirst ? ", Alt's PC first" : ", Main's PC first");
			linkedPcs(id += 10, eachBoth);
			one.login(main, "Name " + main);
			other.login(alt, "Name " + alt);
			settle();
			other.offer(alt, WHIP, true, 5, 900);
			String lot = "f:" + other.lastTrade + ":0";
			settle();
			site.advance(10_000);
			long before = site.now() - 1;
			one.offer(main, WHIP, false, 4, 1_000);
			settle();
			DecisionRecord mine = moved(alt, lot, 2, main, before);
			one.rt.engine().apply(alt, mine, WHIP).join();
			site.advance(500);
			if (m / 4 == 1)
			{
				other.rt.engine().apply(alt, moved(alt, lot, 1, main, before), WHIP).join();
			}
			else
			{
				other.offer(alt, WHIP, false, 4, 950);
			}
			(altFirst ? other : one).tick();
			(altFirst ? one : other).tick();
			rounds(8, 20_000);
			check(what);
			if (m / 4 == 2)
			{
				one.rt.engine().apply(alt, mine.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), WHIP).join();
				rounds(8, 20_000);
			}
			linkedAgree(what);
			startOver();
		}
	}

	/**
	 * Alt takes a set apart and Main sells a piece of it, moved over. Then the recipe changes, on the PC of either account: the flip that
	 * the site had of Main goes or changes with it, though Main's PC writes that one and Alt's PC the lot it was made of.
	 */
	@Test
	public void aRecipeChangesAfterItsPieceWasMoved() throws Exception
	{
		if (schema() < 2)
		{
			return; // these recipes don't go up
		}
		int id = 3_300;
		for (String then : new String[]{"a cheaper set", "the cheaper set deleted", "taken back", "taken back and chosen again"})
		{
			for (boolean onMains : new boolean[]{false, true})
			{
				String what = then + (onMains ? ", on Main's PC" : ", on Alt's PC");
				linkedPcs(id += 10, false);
				one.login(main, "Name " + main);
				other.login(alt, "Name " + alt);
				settle();
				long early = site.now();
				site.advance(60_000);
				String cheap = then.contains("deleted") ? trades(other, alt, SET, true, 1, 600_000, early) : null;
				trades(other, alt, SET, true, 1, 1_000_000, site.now());
				DecisionRecord recipe = takeApart(other, alt, trades(other, alt, PIECE_1, false, 1, 700_000, site.now()), 1);
				String lot = "m:" + recipe.getId() + ".co0";
				settle();
				site.advance(10_000);
				one.rt.engine().apply(alt, moved(alt, lot, 1, main, site.now()), PIECE_2).join();
				settle();
				site.advance(10_000);
				trades(one, main, PIECE_2, false, 1, 400_000, site.now());
				rounds(4, 20_000);
				String was = siteResults(main);
				assertTrue(what + ": Main has a flip: " + was, was.startsWith("FLIP "));
				check(what + ", before");

				Pc p = onMains ? one : other;
				DecisionRecord undone = recipe.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build();
				if (then.equals("a cheaper set"))
				{
					trades(p, alt, SET, true, 1, 600_000, early);
				}
				else if (cheap != null)
				{
					p.rt.engine().append(alt, Collections.singletonList(
						p.trade(alt, cheap).toBuilder().deleted(true).modifiedAt(site.now()).build())).join();
				}
				else
				{
					p.rt.engine().apply(alt, undone).join();
				}
				rounds(4, 20_000);
				org.junit.Assert.assertNotEquals(what + ": Main's flip follows", was, siteResults(main));
				check(what);
				if (then.endsWith("again"))
				{
					site.advance(1_000);
					(onMains ? other : one).rt.engine().apply(alt, recipe.toBuilder().modifiedAt(site.now()).build()).join();
					rounds(4, 20_000);
				}
				linkedAgree(what);
				startOver();
			}
		}
	}

	/**
	 * Main's PC had sync off, so its journal of Alt has Main's flip, too. It turns sync on while the other PC plays Main or Alt: it sends
	 * nothing the site would refuse every round, and what it made goes up once it writes that account.
	 */
	@Test
	public void linkedWithSyncOffThenOn() throws Exception
	{
		int id = 3_400;
		for (String plays : new String[]{"nothing", "Main", "Alt"})
		{
			for (int m = 0; m < 4; m++)
			{
				boolean restart = (m & 1) != 0, changed = (m & 2) != 0;
				String what = "the other PC plays " + plays + (restart ? ", a restart" : "") + (changed ? ", chosen twice" : "");
				linkedPcs(id += 10, true);
				one.stop();
				one.signedIn = false;
				one.restart();
				one.login(alt, "Name " + alt);
				one.offer(alt, WHIP, true, 5, 900);
				String buy = one.lastTrade;
				site.advance(10_000);
				long before = site.now() - 1;
				one.logout(alt);
				one.login(main, "Name " + main);
				one.offer(main, WHIP, false, 2, 1_000);
				DecisionRecord d = moved(alt, "f:" + buy + ":0", 2, main, before);
				one.rt.engine().apply(alt, d, WHIP).join();
				if (changed)
				{
					site.advance(1_000);
					one.rt.engine().apply(alt, d.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), WHIP).join();
					site.advance(1_000);
					one.rt.engine().apply(alt, moved(alt, "f:" + buy + ":0", 2, main, before), WHIP).join();
				}
				String there = plays.equals("Main") ? main : alt;
				if (!plays.equals("nothing"))
				{
					one.logout(main);
					other.login(there, "Name " + there);
					settle();
				}
				one.signedIn = true;
				if (restart)
				{
					one.stop();
					one.restart();
				}
				rounds(6, 20_000);
				assertEquals(what, "FLIP 160", siteResults(main));
				check(what);
				int refused = leaseRefusals.size();
				rounds(4, 20_000);
				assertEquals(what + ": sent again though another PC writes it", refused, leaseRefusals.size());
				if (!plays.equals("nothing"))
				{
					other.logout(there);
					settle();
					other.stop();
					site.advance(LEASE_OVER_MS);
				}
				one.login(main, "Name " + main);
				one.offer(main, WHIP, true, 1, 910);
				one.offer(main, WHIP, false, 1, 1_000);
				rounds(4, 20_000);
				assertEquals(what, "FLIP 160, FLIP 70", siteResults(main));
				linkedAgree(what);
				startOver();
			}
		}
	}

	/** What Main's PC made offline stays there while the other PC writes Main, and goes up once this PC writes it. */
	@Test
	public void madeOfflineForAnAccountWrittenElsewhere() throws Exception
	{
		linkedPcs(3_500, true);
		one.login(alt, "Name " + alt);
		one.offer(alt, WHIP, true, 5, 900);
		String buy = one.lastTrade;
		settle();
		other.login(main, "Name " + main);
		site.advance(10_000);
		long before = site.now() - 1;
		other.offer(main, WHIP, false, 2, 1_000);
		settle();
		one.net.offline = true;
		other.net.offline = true;
		one.rt.engine().apply(alt, moved(alt, "f:" + buy + ":0", 2, main, before), WHIP).join();
		for (int i = 0; i < 40; i++)
		{
			one.tick(); // long enough to write its accounts alone
			site.advance(600_000);
		}
		other.stop();
		one.net.offline = false;
		site.advance(600_000);
		rounds(6, 20_000);
		assertEquals("the other PC is off, and its lease ran out", "FLIP 160", siteResults(main));
		other.net.offline = false;
		other.start();
		rounds(4, 20_000);
		linkedAgree("made offline");
	}

	/** Random play of two linked accounts on two PCs; -Dv2.linked.runs and -Dv2.linked.seed for more, or one of them again. */
	@Test
	public void randomPlayOfLinkedAccounts() throws Exception
	{
		Long given = Long.getLong("v2.linked.seed");
		long from = given != null ? given : Long.getLong("v2.linked.from", 1);
		int runs = given != null ? 1 : Integer.getInteger("v2.linked.runs", 6);
		for (long seed = from; seed < from + runs; seed++)
		{
			StringBuilder story = new StringBuilder("-Dv2.linked.seed=" + seed);
			try
			{
				randomLinked(new Random(seed), story, 5_000 + (int) (seed % 1_000) * 2, seed % 3 == 0);
			}
			catch (Exception | AssertionError e)
			{
				throw new AssertionError(story + NL + e.getMessage(), e);
			}
			startOver();
		}
	}

	/** @param apart Main stays on one PC and Alt on the other, and both play at once */
	private void randomLinked(Random rnd, StringBuilder story, int id, boolean apart) throws Exception
	{
		linkedPcs(id, !apart);
		Pc[] on = {one, other};
		String[] acc = {main, alt};
		String[] playing = {null, null};
		List<Object[]> buys = new ArrayList<>();
		List<DecisionRecord> moves = new ArrayList<>();
		Map<String, Integer> itemOf = new java.util.HashMap<>();
		story.append(apart ? ", each PC plays its own" : ", both PCs play both");
		for (int step = 0; step < 30; step++)
		{
			int k = rnd.nextInt(2);
			Pc p = on[k];
			int item = rnd.nextBoolean() ? WHIP : RUNE;
			int what = step < 4 ? 0 : rnd.nextInt(19);
			story.append(NL).append(step).append(' ').append(p).append(": ");
			if (what < 9)
			{
				int who = apart ? k : rnd.nextInt(2);
				if (acc[who].equals(playing[1 - k]))
				{
					on[1 - k].logout(acc[who]);
					playing[1 - k] = null;
				}
				if (!acc[who].equals(playing[k]))
				{
					if (playing[k] != null)
					{
						p.logout(playing[k]);
					}
					settle();
					site.advance(LEASE_OVER_MS);
					p.login(acc[who], "Name " + acc[who]);
					playing[k] = acc[who];
					settle();
				}
				boolean buy = rnd.nextInt(5) < 3;
				int n = 1 + rnd.nextInt(9);
				p.offer(acc[who], item, buy, n, buy ? 900 + rnd.nextInt(50) : 1_000 + rnd.nextInt(50));
				story.append(who == 0 ? "Main" : "Alt").append(buy ? " buys " : " sells ").append(n).append(" of ").append(item);
				if (buy)
				{
					buys.add(new Object[]{who, item, p.lastTrade, Math.max(1, n / 2), site.now()});
				}
			}
			else if (what < 13 && !buys.isEmpty())
			{
				Object[] b = buys.get(rnd.nextInt(buys.size()));
				int who = (Integer) b[0];
				int n = 1 + rnd.nextInt((Integer) b[3]);
				DecisionRecord m = moved(acc[who], "f:" + b[2] + ":0", n, acc[1 - who], Math.max((Long) b[4] + 1, site.now() - rnd.nextInt(20) * 60_000));
				story.append("moves ").append(n).append(" of ").append(b[1]).append(" from ").append(who == 0 ? "Main" : "Alt");
				if (chosen(p, m, (Integer) b[1], story))
				{
					moves.add(m);
					itemOf.put(m.getId(), (Integer) b[1]);
				}
			}
			else if (what < 15 && !moves.isEmpty())
			{
				DecisionRecord m = moves.remove(rnd.nextInt(moves.size()));
				story.append("takes a move back");
				site.advance(1_000);
				settle();
				chosen(p, m.toBuilder().revertedAt(site.now()).modifiedAt(site.now()).build(), itemOf.get(m.getId()), story);
			}
			else if (what == 15 || what == 16)
			{
				story.append(what == 15 ? "restarts" : "crashes");
				if (what == 16)
				{
					p.crash();
				}
				else
				{
					p.stop();
				}
				playing[k] = null;
				p.restart();
			}
			else if (what == 17)
			{
				story.append("is offline for a day");
				p.net.offline = true;
				for (int i = 0; i < 10; i++)
				{
					p.tick();
					on[1 - k].tick();
					site.advance(8_640_000);
				}
				p.net.offline = false;
			}
			else
			{
				int who = rnd.nextInt(2);
				story.append("calculates ").append(who == 0 ? "Main" : "Alt");
				p.rt.engine().rebuild(acc[who]).join();
			}
			site.advance(30_000);
			if (rnd.nextInt(3) == 0)
			{
				rounds(4, LEASE_OVER_MS);
				check("step " + step);
			}
		}
		rounds(4, LEASE_OVER_MS);
		linkedAgree("at the end");
		for (Pc p : on)
		{
			p.rt.engine().rebuild(main).join();
			p.rt.engine().rebuild(alt).join();
		}
		rounds(4, LEASE_OVER_MS);
		linkedAgree("calculated again");
	}

	/** Whether the ledger took it: it refuses units that aren't there any more. */
	private static boolean chosen(Pc p, DecisionRecord d, int item, StringBuilder story)
	{
		try
		{
			p.rt.engine().apply(d.getAccount(), d, item).join();
			return true;
		}
		catch (java.util.concurrent.CompletionException e)
		{
			story.append(" (refused)");
			return false;
		}
	}
}
