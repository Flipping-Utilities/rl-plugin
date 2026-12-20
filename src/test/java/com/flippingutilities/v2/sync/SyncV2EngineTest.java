package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The sync client's loop over stubs: protocol, backoff, local mode, held records, pull-before-match. */
public class SyncV2EngineTest
{
	private final AtomicLong clock = new AtomicLong(1_767_225_600_000L);

	private static final class Host implements SyncV2Host
	{
		long cursor;
		Set<String> accounts = new TreeSet<>();
		boolean enabled = true;
		Map<String, Long> held = new HashMap<>();

		@Override
		public String game()
		{
			return "osrs";
		}

		@Override
		public Set<String> accounts()
		{
			return accounts;
		}

		@Override
		public String deviceId()
		{
			return "pc";
		}

		@Override
		public boolean enabled()
		{
			return enabled;
		}

		@Override
		public long loadCursor(String game)
		{
			return cursor;
		}

		@Override
		public void saveCursor(String game, long value)
		{
			cursor = value;
		}

		@Override
		public Map<String, Long> loadHeld(String game)
		{
			return held;
		}

		@Override
		public void saveHeld(String game, Map<String, Long> value)
		{
			held = new HashMap<>(value);
		}
	}

	/** A ledger that records what the engine asks of it. */
	private static final class Ledger implements SyncLedger
	{
		final List<LedgerRecord> outbox = new ArrayList<>();
		final List<String> calls = new ArrayList<>();
		final Set<String> canApply = new TreeSet<>();
		final List<String> applied = new ArrayList<>();
		final Set<String> needs = new TreeSet<>();
		final Set<String> unreconciled = new TreeSet<>();
		/** Accounts this PC never played (only pulled here). */
		final Set<String> notPlayed = new TreeSet<>();
		int resends;

		@Override
		public boolean playedHere(String account)
		{
			return !notPlayed.contains(account);
		}

		@Override
		public Set<String> unreconciled()
		{
			return new TreeSet<>(unreconciled);
		}

		@Override
		public List<Outgoing> pending(int max, Set<String> derivedOf)
		{
			List<Outgoing> out = new ArrayList<>();
			if (derivedOf == null)
			{
				for (int i = 0; i < outbox.size() && out.size() < max; i++)
				{
					out.add(new Outgoing("1", outbox.get(i), i));
				}
			}
			return out;
		}

		@Override
		public void acknowledged(List<Outgoing> sent, List<SyncResult> results)
		{
			outbox.subList(0, sent.size()).clear();
		}

		@Override
		public Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only)
		{
			Set<String> held = new TreeSet<>();
			for (SyncWire.Remote r : records)
			{
				String a = ((TradeRecord) r.getRecord()).getAccount();
				if (only != null && !only.contains(a))
				{
					continue;
				}
				if (canApply.contains(a))
				{
					applied.add(((TradeRecord) r.getRecord()).getId());
				}
				else
				{
					held.add(a);
				}
			}
			return held;
		}

		@Override
		public void pullDone()
		{
		}

		@Override
		public boolean canApply(String account)
		{
			return canApply.contains(account);
		}

		@Override
		public void setWriter(String account, boolean writer)
		{
			calls.add("writer " + account + " " + writer);
		}

		@Override
		public void setWriterAll(boolean writer)
		{
			calls.add("all " + writer);
		}

		@Override
		public Set<String> needsWriter()
		{
			return needs;
		}

		@Override
		public void dropDerived(String account)
		{
			calls.add("drop " + account);
		}

		@Override
		public void resendAll()
		{
			resends++;
		}
	}

	/** A transport answering a fixed hello, a held lease and pages of trades, or failing. */
	private static class Stub implements SyncTransport
	{
		int protocol = 2;
		long serverCursor;
		long acquiredRev;
		boolean heldByOther;
		final Set<String> foreign = new TreeSet<>();
		int foreignAsks;
		IOException failure;
		/** Lease releases fail like the network is down. */
		boolean releaseOffline;
		int releases;
		int calls;
		final List<TradeRecord> remote = new ArrayList<>();

		@Override
		public SyncWire.Hello hello(Long since) throws IOException
		{
			calls++;
			if (failure != null)
			{
				throw failure;
			}
			return SyncWire.Hello.builder().protocol(protocol).maxPushRecords(100).maxPull(2).leaseRenewMs(30_000)
				.leaseTtlMs(120_000).cursor(serverCursor).resync(since != null && since > serverCursor).build();
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
			throws SyncException, IOException
		{
			calls++;
			if (release)
			{
				releases++;
				if (releaseOffline)
				{
					throw new IOException("connect timed out (test)");
				}
			}
			if (foreign.contains(accountId))
			{
				foreignAsks++;
				throw new SyncException(409, "ACCOUNT_OWNED_BY_OTHER_USER", "owned");
			}
			return SyncWire.Lease.builder().accountId(accountId).held(!heldByOther && !release).heldByOther(heldByOther)
				.epoch(1).expiresAt(Long.MAX_VALUE).acquiredRev(acquiredRev).build();
		}

		@Override
		public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
		{
			calls++;
			List<SyncResult> results = new ArrayList<>();
			for (SyncLedger.Outgoing o : records)
			{
				results.add(SyncResult.ok(o.getRecord().kind(), "?", ++serverCursor));
			}
			return SyncWire.PushResponse.builder().results(results).cursor(serverCursor).build();
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit)
		{
			calls++;
			List<SyncWire.Remote> page = new ArrayList<>();
			long cursor = since;
			for (int i = (int) since; i < remote.size() && page.size() < limit; i++)
			{
				page.add(SyncWire.Remote.of(remote.get(i)));
				cursor = i + 1;
			}
			return SyncWire.PullPage.builder().records(page).cursor(cursor).hasMore(cursor < remote.size()).build();
		}
	}

	private static TradeRecord trade(String id, String account)
	{
		return TradeRecord.builder().id(id).account(account).itemId(4151).buy(true).totalQty(1).filledQty(1).spent(100)
			.state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build();
	}

	@Test
	public void resyncResendsEverythingFromZero()
	{
		Host host = new Host();
		host.cursor = 500;
		Stub stub = new Stub();
		stub.serverCursor = 10;
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertEquals(0, host.cursor);
		assertEquals("everything queued again", 1, ledger.resends);
	}

	@Test
	public void refusesAnotherProtocol()
	{
		Stub stub = new Stub();
		stub.protocol = 3;
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		assertEquals(SyncV2Status.State.INCOMPATIBLE, engine.tick().getState());
		engine.requestSync();
		engine.tick();
		assertEquals("no retry before an hour", 1, stub.calls);
		assertTrue("an incompatible site: this PC writes on its own", ledger.calls.contains("all true"));
	}

	@Test
	public void backsOffExponentiallyWhileOfflineThenWritesLocally()
	{
		Stub stub = new Stub();
		stub.failure = new IOException("down");
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		long previous = 0;
		for (int i = 0; i < 8; i++)
		{
			SyncV2Status s = engine.tick();
			assertEquals(SyncV2Status.State.OFFLINE, s.getState());
			long wait = s.getNextAttemptAt() - clock.get();
			assertTrue("backoff grows: " + wait, wait >= previous || wait >= SyncV2Engine.MAX_BACKOFF_MS);
			assertTrue(wait <= SyncV2Engine.MAX_BACKOFF_MS * 1.2 + 1);
			previous = Math.min(wait, SyncV2Engine.MAX_BACKOFF_MS);
			engine.tick();
			assertEquals("no call while backing off", i + 1, stub.calls);
			clock.addAndGet(wait);
		}
		assertTrue("offline past a lease TTL: local mode", engine.isLocal());
		assertEquals(Collections.singletonList("all true"), ledger.calls);
		stub.failure = null;
		assertEquals(SyncV2Status.State.SYNCED, engine.tick().getState());
		assertFalse("back online: the accounts follow again", engine.isLocal());
		assertEquals("all false", ledger.calls.get(ledger.calls.size() - 1));
	}

	@Test
	public void signedOutWritesLocally()
	{
		Host host = new Host();
		host.enabled = false;
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(new Stub(), ledger, host, clock::get, new Random(1));
		assertEquals(SyncV2Status.State.IDLE, engine.tick().getState());
		assertTrue(engine.isLocal());
		assertEquals(Collections.singletonList("all true"), ledger.calls);
	}

	@Test
	public void writerOnlyOncePulledToTheTakeover()
	{
		Host host = new Host();
		host.accounts.add("1");
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		for (int i = 0; i < 5; i++)
		{
			stub.remote.add(trade("r" + i, "1"));
		}
		stub.acquiredRev = 5;
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertEquals("pulled every page before matching", 5, ledger.applied.size());
		assertEquals(Collections.singletonList("writer 1 true"), ledger.calls);
		assertTrue(engine.isWriter("1"));

		// held by another PC: a follower, whose derived lines are dropped
		Stub other = new Stub();
		other.heldByOther = true;
		Ledger follower = new Ledger();
		follower.canApply.add("1");
		SyncV2Engine e2 = new SyncV2Engine(other, follower, host, clock::get, new Random(1));
		e2.tick();
		assertFalse(e2.isWriter("1"));
		assertEquals(Collections.singletonList("drop 1"), follower.calls);
	}

	/**
	 * The guard: work the ledger says waits for a writer on an account this PC never played (its history only pulled
	 * here) asks for no lease, pushes nothing derived, and is counted; what an older plugin derived of it is dropped after
	 * a complete pull. Local mode doesn't make it a writer either; an account logged in here is one.
	 */
	@Test
	public void neverLeasesAnAccountThisPcNeverPlayed()
	{
		Host host = new Host();
		host.accounts.add("1");
		Stub stub = new Stub();
		List<String> asked = new ArrayList<>();
		SyncTransport recording = new SyncTransport()
		{
			@Override
			public SyncWire.Hello hello(Long since) throws IOException
			{
				return stub.hello(since);
			}

			@Override
			public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release)
				throws IOException, SyncException
			{
				if (!release)
				{
					asked.add(accountId);
				}
				return stub.lease(game, accountId, deviceId, release);
			}

			@Override
			public SyncWire.PushResponse push(String game, String deviceId, long since, List<SyncLedger.Outgoing> records)
			{
				return stub.push(game, deviceId, since, records);
			}

			@Override
			public SyncWire.PullPage pull(String game, long since, int limit)
			{
				return stub.pull(game, since, limit);
			}
		};
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		ledger.canApply.add("site");
		ledger.needs.add("site");
		ledger.notPlayed.add("site");
		SyncV2Engine engine = new SyncV2Engine(recording, ledger, host, clock::get, new Random(1));
		SyncV2Status s = null;
		for (int i = 0; i < 3; i++)
		{
			engine.requestSync();
			s = engine.tick();
			clock.addAndGet(60_000);
		}
		assertEquals("only the account logged in here is leased", Collections.singleton("1"), new TreeSet<>(asked));
		assertFalse(engine.isWriter("site"));
		assertFalse(ledger.calls.contains("writer site true"));
		assertTrue("what was derived of it here goes no further", ledger.calls.contains("drop site"));
		assertEquals("counted in the status", 1, s.getNotPlayedHere());

		// local mode: the account logged in here writes, the pulled one doesn't
		host.enabled = false;
		engine.tick();
		assertTrue(engine.isLocal());
		assertTrue(engine.isWriter("1"));
		assertFalse("local mode doesn't write an account this PC never played", engine.isWriter("site"));
	}

	/** M3: an account whose pulled records are held (not upgraded here yet) never becomes the writer. */
	@Test
	public void neverTheWriterWhileItsRecordsAreHeld()
	{
		Host host = new Host();
		Stub stub = new Stub();
		for (int i = 0; i < 3; i++)
		{
			stub.remote.add(trade("b" + i, "B"));
		}
		Ledger ledger = new Ledger();
		ledger.needs.add("B"); // its journal has derived lines waiting for a writer
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		for (int i = 0; i < 3; i++)
		{
			engine.requestSync();
			engine.tick();
			clock.addAndGet(60_000);
		}
		assertEquals(Collections.singletonMap("B", 0L), host.held);
		assertFalse("held: not the writer", engine.isWriter("B"));
		assertFalse(ledger.calls.contains("writer B true"));
		assertFalse("its derived lines aren't dropped either", ledger.calls.contains("drop B"));

		// upgraded here: its records come in, then it may write
		ledger.canApply.add("B");
		engine.requestSync();
		engine.tick();
		assertTrue(host.held.isEmpty());
		assertEquals(3, ledger.applied.size());
		assertTrue(engine.isWriter("B"));
	}

	/** M1: an account of another osrs.cloud user is left alone; the others sync on, and the status says which. */
	@Test
	public void anAccountOfAnotherUserDoesNotStopTheOthers()
	{
		Host host = new Host();
		host.accounts.add("mine");
		host.accounts.add("theirs");
		Stub stub = new Stub();
		stub.foreign.add("theirs");
		stub.remote.add(trade("m0", "mine"));
		Ledger ledger = new Ledger();
		ledger.canApply.add("mine");
		ledger.canApply.add("theirs");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		SyncV2Status s = engine.tick();
		assertEquals("synced, writing the own account", SyncV2Status.State.WRITER, s.getState());
		assertTrue(engine.isWriter("mine"));
		assertEquals(SyncV2Status.AccountState.WRITER, s.getAccounts().get("mine"));
		assertEquals(SyncV2Status.AccountState.OTHER_USER, s.getAccounts().get("theirs"));
		assertEquals(1, ledger.applied.size());
		assertEquals(1, stub.foreignAsks);
		engine.requestSync();
		engine.tick();
		assertEquals("its lease isn't asked again before an hour", 1, stub.foreignAsks);
		clock.addAndGet(SyncV2Engine.FOREIGN_RECHECK_MS + 1);
		engine.requestSync();
		engine.tick();
		assertEquals("then it is", 2, stub.foreignAsks);
	}

	/** N2: an account whose own 1.x upgrade waits to be merged with the site's history doesn't write before. */
	@Test
	public void noWriterBeforeAMergeIsReconciled()
	{
		Host host = new Host();
		host.accounts.add("1");
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		ledger.unreconciled.add("1");
		stub.heldByOther = true;
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		SyncV2Status s = engine.tick();
		assertFalse(engine.isWriter("1"));
		assertEquals(SyncV2Status.AccountState.MERGING, s.getAccounts().get("1"));
		assertFalse("its lines aren't dropped either", ledger.calls.contains("drop 1"));
		stub.heldByOther = false;
		engine.requestSync();
		clock.addAndGet(60_000);
		engine.tick();
		assertFalse("still merging: not the writer", engine.isWriter("1"));
		ledger.unreconciled.clear();
		engine.requestSync();
		engine.tick();
		assertTrue("merged: it writes", engine.isWriter("1"));
	}

	/** m-new-6: a foreign account stays written here across its hourly lease check (no writer flip). */
	@Test
	public void aForeignAccountIsNotFlippedEveryHour()
	{
		Host host = new Host();
		host.accounts.add("theirs");
		Stub stub = new Stub();
		stub.foreign.add("theirs");
		Ledger ledger = new Ledger();
		ledger.canApply.add("theirs");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		engine.requestSync();
		engine.tick();
		for (int i = 0; i < 3; i++)
		{
			clock.addAndGet(SyncV2Engine.FOREIGN_RECHECK_MS + 1);
			engine.requestSync();
			engine.tick();
		}
		assertEquals("asked again each hour", 4, stub.foreignAsks);
		assertEquals(Collections.singletonList("writer theirs true"), ledger.calls);
		assertTrue(engine.isWriter("theirs"));
	}

	/** m-new-5: a stop after an incompatible round sends nothing. */
	@Test
	public void stopAfterAnIncompatibleRoundSendsNothing()
	{
		Stub stub = new Stub();
		stub.protocol = 3;
		Ledger ledger = new Ledger();
		ledger.outbox.add(trade("t1", "1"));
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		engine.tick();
		int calls = stub.calls;
		engine.logout();
		assertEquals(calls, stub.calls);
		assertEquals("nothing pushed", 1, ledger.outbox.size());
	}

	/** m-new-5: a stop with the network gone tries one release, not one connect timeout per account. */
	@Test
	public void stopOfflineWaitsForOneReleaseOnly()
	{
		Host host = new Host();
		host.accounts.add("1");
		host.accounts.add("2");
		host.accounts.add("3");
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		ledger.canApply.addAll(host.accounts);
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertTrue(engine.isWriter("1") && engine.isWriter("3"));
		stub.releaseOffline = true;
		engine.logout();
		assertEquals(1, stub.releases);
		assertFalse("the writer flags are off anyway", engine.isWriter("2"));
	}

	@Test
	public void recordsOfAnAccountNotHereAreHeldAndPulledAgainLater()
	{
		Host host = new Host();
		Stub stub = new Stub();
		for (int i = 0; i < 3; i++)
		{
			stub.remote.add(trade("a" + i, "A"));
			stub.remote.add(trade("b" + i, "B"));
		}
		Ledger ledger = new Ledger();
		ledger.canApply.add("A");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertEquals(6, host.cursor);
		assertEquals(Collections.singletonMap("B", 0L), host.held);
		assertEquals(3, ledger.applied.size());

		// B is upgraded here: its records come again, only its own
		ledger.canApply.add("B");
		engine.requestSync();
		engine.tick();
		assertEquals(6, ledger.applied.size());
		assertTrue(ledger.applied.containsAll(java.util.Arrays.asList("b0", "b1", "b2")));
		assertTrue(host.held.isEmpty());
	}

	@Test
	public void encodesTheAccountAndJournalMetadata()
	{
		FillRecord f = FillRecord.builder().tradeId("t1").seq(0).itemId(4151).buy(true).qty(2).spent(9_007_199_254_740_993L)
			.atMin(1).atMax(1).quality(Quality.LIVE).build();
		JsonObject json = HttpSyncTransport.encode(new SyncLedger.Outgoing("42", f, 1, 77, new int[]{4151, 4152}));
		assertEquals("42", json.get("ac").getAsString());
		assertEquals("9007199254740993", json.get("sp").getAsString());
		assertEquals(77, json.get("@a").getAsLong());
		SyncWire.Remote back = HttpSyncTransport.decode(json);
		assertEquals(Long.valueOf(77), back.getArrivedAt());
		assertArrayEquals(new int[]{4151, 4152}, back.getItems());
		assertEquals(f.toBuilder().account("42").build(), back.getRecord());
		assertFalse("the decoded copy keeps the input intact", !json.has("@a"));

		TradeRecord t = TradeRecord.builder().id("t1").account("7").itemId(1).buy(true).totalQty(1).filledQty(1).spent(1)
			.state(TradeState.COMPLETE).createdAt(1).updatedAt(1).build();
		assertEquals("an explicit account wins", "7",
			HttpSyncTransport.encode(new SyncLedger.Outgoing("42", t, 1)).get("ac").getAsString());

		SyncException e = HttpSyncTransport.error(429, "{\"error\":{\"code\":\"RATE_LIMITED\",\"message\":\"slow\"}}", "12");
		assertEquals("RATE_LIMITED", e.getCode());
		assertEquals(12, e.getRetryAfterSeconds());
		assertTrue(e.isRetryable());
		SyncException html = HttpSyncTransport.error(502, "<html>bad gateway</html>", null);
		assertEquals("HTTP_502", html.getCode());
		assertTrue(html.isRetryable());
		assertFalse(HttpSyncTransport.error(400, "{}", null).isRetryable());
	}

	@Test
	public void gzipRoundTrips() throws IOException
	{
		byte[] text = new String(new char[20_000]).replace('\0', 'a').getBytes();
		byte[] gz = HttpSyncTransport.gzip(text);
		assertTrue(gz.length < text.length / 10);
		java.util.zip.GZIPInputStream in = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(gz));
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[4096];
		for (int n; (n = in.read(buf)) > 0; )
		{
			out.write(buf, 0, n);
		}
		assertEquals(text.length, out.size());
	}
}
