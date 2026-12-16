package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/**
 * Two plugin sync clients ("PCs") on one account against one site: interleaved sessions, an offline gap and a lease
 * takeover after a crash. Every scenario ends with both ledgers holding exactly the site's live transactions, every
 * sold unit funded, and no {@code OVER_ALLOCATED} (or any other rejection) on the way.
 *
 * <p>By default the site is {@link FakeSyncServer}. With {@code SYNC_V2_TEST_URL} set it is the real site handler and
 * Postgres, started by prices.osrs.cloud {@code scripts/sync-v2-test-server.ts} (bearer {@code user:<id>}, test clock
 * at {@code POST /__test/advance}).</p>
 */
public class TwoInstanceSyncTest
{
	/** Per test: the real site registers an account to one user only. */
	private final String ACCOUNT = Long.toUnsignedString(new java.util.Random().nextLong());
	private static final int WHIP = 4151;
	private static final long MIN = 60_000;

	private static final String REAL_URL = System.getenv("SYNC_V2_TEST_URL");

	private Site site;

	/** The site under test: its transports per user and its clock. */
	private interface Site
	{
		SyncTransport transport(String user);

		long now();

		void advance(long ms) throws IOException;
	}

	@Before
	public void setUp() throws IOException
	{
		site = REAL_URL == null || REAL_URL.isEmpty() ? new Fake() : new Real(REAL_URL);
	}

	// ------------------------------------------------------------------ scenarios

	@Test
	public void interleavedSessionsConverge() throws IOException
	{
		String user = newUser();
		Pc pc1 = new Pc("pc1", user);
		Pc pc2 = new Pc("pc2", user);

		pc1.login();
		assertState(SyncV2Status.State.WRITER, pc1.sync());
		long t = site.now();
		pc1.ledger.trade(ACCOUNT, id("b1"), true, WHIP, 100, 1_000_000, t, t + MIN);
		pc1.ledger.trade(ACCOUNT, id("s1"), false, WHIP, 40, 1_200_000, t + 2 * MIN, t + 3 * MIN);
		pc1.sync();
		pc1.logout();

		pc2.login();
		assertState(SyncV2Status.State.WRITER, pc2.sync());
		pc2.ledger.trade(ACCOUNT, id("s2"), false, WHIP, 30, 1_300_000, t + 4 * MIN, t + 5 * MIN);
		pc2.sync();
		pc2.logout();

		pc1.login();
		assertState(SyncV2Status.State.WRITER, pc1.sync());
		pc1.ledger.trade(ACCOUNT, id("b2"), true, WHIP, 50, 900_000, t + 6 * MIN, t + 7 * MIN);
		pc1.ledger.trade(ACCOUNT, id("s3"), false, WHIP, 60, 1_100_000, t + 8 * MIN, t + 9 * MIN);
		pc1.sync();
		pc1.logout();

		assertConverged(user, pc1, pc2);
		assertEquals(0, pc1.ledger.unfundedUnits(ACCOUNT));
		assertEquals(130, soldUnits(pc2.ledger.activeTransactions()));
	}

	@Test
	public void offlineGapDropsStaleResultsAndConverges() throws IOException
	{
		String user = newUser();
		Pc pc1 = new Pc("pc1", user);
		Pc pc2 = new Pc("pc2", user);

		pc1.login();
		pc1.sync();
		long t = site.now();
		pc1.ledger.trade(ACCOUNT, id("b1"), true, WHIP, 100, 1_000_000, t, t + MIN);
		pc1.sync();

		// pc1 loses the network, keeps playing and matching locally; its lease runs out
		pc1.net.offline = true;
		pc1.ledger.trade(ACCOUNT, id("s1"), false, WHIP, 50, 1_200_000, t + 2 * MIN, t + 3 * MIN);
		assertEquals(1, pc1.ledger.activeTransactions().size());
		assertState(SyncV2Status.State.OFFLINE, pc1.sync());
		site.advance(FakeSyncServer.TTL_MS + 1_000);
		pc1.engine.clearBackoff();
		pc1.sync();
		assertFalse("offline past its lease, pc1 stops writing", pc1.engine.isWriter());

		// meanwhile the account is played on pc2, which takes the lease over
		pc2.login();
		assertState(SyncV2Status.State.WRITER, pc2.sync());
		pc2.ledger.trade(ACCOUNT, id("s2"), false, WHIP, 30, 1_300_000, t + 4 * MIN, t + 5 * MIN);
		pc2.sync();

		// pc1 comes back: its facts go up, its offline flip is refused (lease) and dropped
		pc1.net.offline = false;
		pc1.engine.clearBackoff();
		assertState(SyncV2Status.State.FOLLOWER, pc1.sync());
		assertEquals(1, pc1.ledger.dropped);

		// the writer funds pc1's sale from what is left
		pc2.sync();
		pc1.sync();
		pc2.logout();
		assertConverged(user, pc1, pc2);
		assertEquals(0, pc2.ledger.unfundedUnits(ACCOUNT));
		assertEquals(80, soldUnits(pc1.ledger.activeTransactions()));
	}

	@Test
	public void leaseTakeoverAfterACrash() throws IOException
	{
		String user = newUser();
		Pc pc1 = new Pc("pc1", user);
		Pc pc2 = new Pc("pc2", user);

		pc1.login();
		pc1.sync();
		long t = site.now();
		pc1.ledger.trade(ACCOUNT, id("b1"), true, WHIP, 100, 1_000_000, t, t + MIN);
		pc1.ledger.trade(ACCOUNT, id("s1"), false, WHIP, 20, 1_200_000, t + 2 * MIN, t + 3 * MIN);
		pc1.sync();
		// pc1 crashes: no logout, no lease release

		pc2.login();
		assertState(SyncV2Status.State.FOLLOWER, pc2.sync());
		pc2.ledger.trade(ACCOUNT, id("s2"), false, WHIP, 30, 1_300_000, t + 4 * MIN, t + 5 * MIN);
		pc2.sync();
		assertEquals("a follower doesn't match", 30, pc2.ledger.unfundedUnits(ACCOUNT));

		site.advance(FakeSyncServer.TTL_MS + 1_000);
		assertState(SyncV2Status.State.WRITER, pc2.sync());
		assertEquals(0, pc2.ledger.unfundedUnits(ACCOUNT));

		// pc1 restarts logged out: it only pulls
		pc1.restartLoggedOut();
		pc1.sync();
		pc2.logout();
		assertConverged(user, pc1, pc2);
		assertEquals(50, soldUnits(pc1.ledger.activeTransactions()));
	}

	@Test
	public void writerHandoverIsImmediateAfterLogout() throws IOException
	{
		String user = newUser();
		Pc pc1 = new Pc("pc1", user);
		Pc pc2 = new Pc("pc2", user);
		pc1.login();
		pc1.sync();
		pc2.login();
		assertState(SyncV2Status.State.FOLLOWER, pc2.sync());
		pc1.logout();
		pc2.engine.requestSync();
		assertState(SyncV2Status.State.WRITER, pc2.sync());
	}

	// ------------------------------------------------------------------ harness

	private final List<SyncResult> allResults = new ArrayList<>();

	/** Trade ids are unique site-wide (the plugin uses UUIDs). */
	private final String idPrefix = UUID.randomUUID().toString().substring(0, 8);

	private String id(String name)
	{
		return idPrefix + "-" + name;
	}

	private String newUser()
	{
		return "w7-" + UUID.randomUUID().toString().substring(0, 8);
	}

	private final class Pc implements SyncV2Host
	{
		final String name;
		final MiniLedger ledger;
		final FakeSyncServer.Switchable net;
		SyncV2Engine engine;
		String account;
		final Map<String, Long> cursors = new HashMap<>();

		Pc(String name, String user)
		{
			this.name = name;
			this.ledger = new MiniLedger(name);
			this.net = new FakeSyncServer.Switchable(new Recording(site.transport(user)));
			this.engine = new SyncV2Engine(net, ledger, this, site::now);
		}

		void login()
		{
			account = ACCOUNT;
			ledger.login(ACCOUNT, "Alice", site.now());
			engine.requestSync();
		}

		void logout()
		{
			engine.logout();
			account = null;
		}

		/** A crash then a restart: a new engine over the same journal and cursor, nobody logged in. */
		void restartLoggedOut()
		{
			account = null;
			engine = new SyncV2Engine(net, ledger, this, site::now);
		}

		SyncV2Status sync()
		{
			engine.requestSync();
			return engine.tick();
		}

		@Override
		public String game()
		{
			return "osrs";
		}

		@Override
		public String account()
		{
			return account;
		}

		@Override
		public String deviceId()
		{
			return name;
		}

		@Override
		public boolean enabled()
		{
			return true;
		}

		@Override
		public long loadCursor(String game)
		{
			return cursors.getOrDefault(game, 0L);
		}

		@Override
		public void saveCursor(String game, long cursor)
		{
			cursors.put(game, cursor);
		}
	}

	/** Keeps every push result, to assert nothing was over-allocated or rejected. */
	private final class Recording implements SyncTransport
	{
		private final SyncTransport inner;

		Recording(SyncTransport inner)
		{
			this.inner = inner;
		}

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			return inner.hello(since);
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
			throws IOException, SyncException
		{
			return inner.lease(game, accountId, deviceId, release);
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			throws IOException, SyncException
		{
			SyncWire.PushResponse r = inner.push(game, deviceId, since, records);
			allResults.addAll(r.getResults());
			return r;
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException, SyncException
		{
			return inner.pull(game, since, limit);
		}
	}

	private void assertConverged(String user, Pc... pcs) throws IOException
	{
		for (int round = 0; round < 2; round++)
		{
			for (Pc pc : pcs)
			{
				pc.sync();
			}
		}
		for (SyncResult r : allResults)
		{
			assertNotEquals("over-allocated: " + r, SyncResult.OVER_ALLOCATED, r.code());
			assertTrue("unexpected rejection: " + r, r.isAccepted() || r.isLeaseProblem());
		}
		Map<String, String> server = serverTransactions(user);
		assertFalse(server.isEmpty());
		for (Pc pc : pcs)
		{
			assertEquals(pc.name + " rejections", Collections.emptyList(), pc.ledger.rejections);
			assertEquals(pc.name + " has the site's transactions", server, encoded(pc.ledger.activeTransactions()));
			assertEquals(pc.name + " outbox", 0, pc.ledger.pending(1).size());
		}
		// one owner per unit
		Set<String> units = new HashSet<>();
		for (TransactionRecord x : pcs[0].ledger.activeTransactions().values())
		{
			x.getInputs().forEach(l -> addUnits(units, l.getRef(), l.getFrom(), l.getTo()));
			x.getOutputs().forEach(l -> addUnits(units, l.getRef(), l.getFrom(), l.getTo()));
		}
	}

	private static void assertState(SyncV2Status.State expected, SyncV2Status status)
	{
		assertEquals(String.valueOf(status), expected, status.getState());
	}

	private static void addUnits(Set<String> units, String ref, long from, long to)
	{
		for (long u = from; u < to; u++)
		{
			assertTrue("unit used twice: " + ref + "#" + u, units.add(ref + "#" + u));
		}
	}

	private Map<String, String> serverTransactions(String user) throws IOException
	{
		SyncTransport t = site.transport(user);
		Map<String, TransactionRecord> txns = new TreeMap<>();
		Set<String> voided = new HashSet<>();
		long cursor = 0;
		try
		{
			while (true)
			{
				SyncWire.PullPage page = t.pull("osrs", cursor, 1000);
				for (LedgerRecord r : page.getRecords())
				{
					if (r instanceof TransactionRecord)
					{
						txns.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
					}
					else if (r instanceof VoidRecord)
					{
						voided.add(((VoidRecord) r).getTransactionId());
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
		voided.forEach(txns::remove);
		return encoded(txns);
	}

	private Map<String, String> encoded(Map<String, TransactionRecord> txns)
	{
		Map<String, String> out = new TreeMap<>();
		txns.forEach((id, x) -> out.put(id, HttpSyncTransport.encode(new SyncLedger.Outgoing(ACCOUNT, x, 0)).toString()));
		return out;
	}

	private static long soldUnits(Map<String, TransactionRecord> txns)
	{
		long n = 0;
		for (TransactionRecord x : txns.values())
		{
			for (com.flippingutilities.v2.model.Leg l : x.getOutputs())
			{
				n += l.qty();
			}
		}
		return n;
	}

	// ------------------------------------------------------------------ sites

	private static final class Fake implements Site
	{
		private final AtomicLong clock = new AtomicLong(1_767_225_600_000L);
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
	}

	/** The real site handler behind prices.osrs.cloud scripts/sync-v2-test-server.ts. */
	private static final class Real implements Site
	{
		private static final AtomicLong OFFSET = new AtomicLong();
		private final OkHttpClient http = new OkHttpClient();
		private final String url;

		Real(String url) throws IOException
		{
			this.url = url;
			// align with the server's (possibly advanced) clock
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
			return System.currentTimeMillis() + OFFSET.get();
		}

		@Override
		public void advance(long ms) throws IOException
		{
			Request request = new Request.Builder().url(url + "/__test/advance")
				.post(RequestBody.create(MediaType.parse("application/json"), "{\"ms\":" + ms + "}")).build();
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
	}
}
