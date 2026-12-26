package com.flippingutilities.v2.sync;

import com.flippingutilities.Logged;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
		String version = "2.0.0";
		SyncV2Host.Unreadable unreadable;

		@Override
		public String clientVersion()
		{
			return version;
		}

		@Override
		public Unreadable loadUnreadable(String game)
		{
			return unreadable;
		}

		@Override
		public void saveUnreadable(String game, Unreadable mark)
		{
			unreadable = mark;
		}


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
		final List<List<SyncResult>> acks = new ArrayList<>();
		int unsent;
		/** Accounts with something due after a round, and how often that was asked: once a round. */
		Set<String> due = Collections.emptySet();
		int rounds;
		/** Follow mode: off when sync was off at the start. */
		boolean following = true;
		/** Accounts whose folder is new, and those pulled again since ({@code true}: by the profile's own pull). */
		final Set<String> fresh = new TreeSet<>();
		final Map<String, Boolean> pulling = new HashMap<>();

		@Override
		public Set<String> newFolders(Set<String> stillHeld)
		{
			Set<String> out = new TreeSet<>(fresh);
			pulling.forEach((a, byCursor) ->
			{
				if (!byCursor && !stillHeld.contains(a))
				{
					out.add(a);
				}
			});
			return out;
		}

		@Override
		public void pullsAgain(Set<String> accounts, boolean byCursor)
		{
			fresh.removeAll(accounts);
			accounts.forEach(a -> pulling.put(a, byCursor));
		}

		@Override
		public void pulledAgain(Set<String> accounts)
		{
			pulling.keySet().removeAll(accounts);
			calls.add("whole " + accounts);
		}

		@Override
		public void round(Set<String> leftOut)
		{
		}

		@Override
		public void leaveOut(Set<String> leftOut)
		{
		}

		@Override
		public java.util.Map<String, SyncV2Status.Shared> shares()
		{
			return Collections.emptyMap();
		}

		@Override
		public int linkedWaiting()
		{
			return 0;
		}

		@Override
		public boolean laneFull()
		{
			return false;
		}

		@Override
		public void leased(String account)
		{
		}

		@Override
		public void sentBehind(List<Outgoing> sent)
		{
		}

		@Override
		public boolean waitsForOthers()
		{
			return false;
		}

		@Override
		public void behind(boolean others)
		{
		}

		@Override
		public Set<String> sending()
		{
			rounds++;
			return due;
		}

		@Override
		public boolean pulledAll()
		{
			return pulling.values().removeIf(byCursor -> byCursor);
		}

		@Override
		public boolean follows()
		{
			return following;
		}

		@Override
		public void startFollowing()
		{
			calls.add("follow");
			following = true;
		}

		@Override
		public boolean playedHere(String account)
		{
			return !notPlayed.contains(account);
		}

		@Override
		public Set<String> unreconciled()
		{
			Set<String> out = new TreeSet<>(unreconciled);
			out.addAll(fresh);
			out.addAll(pulling.keySet());
			return out;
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
			acks.add(new ArrayList<>(results));
			outbox.subList(0, sent.size()).clear();
		}

		@Override
		public void unsent(List<Outgoing> sent)
		{
			unsent += sent.size();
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
		public void pulling(boolean on)
		{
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
		public void resend(String account)
		{
		}

		@Override
		public Set<String> takeRepairs()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> foreignAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> removedAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public void removedThere(String account)
		{
		}

		@Override
		public Set<String> vanishedAccounts()
		{
			return Collections.emptySet();
		}

		@Override
		public void notRegistered(String account)
		{
		}

		@Override
		public int refusedForGood()
		{
			return 0;
		}

		@Override
		public void pullsEverything(boolean on)
		{
		}

		@Override
		public void tradeMoves(boolean can)
		{
		}

		@Override
		public void siteSchema(int schema)
		{
		}

		@Override
		public boolean schemaInDoubt()
		{
			return false;
		}

		@Override
		public Set<String> repairsStopped()
		{
			return Collections.emptySet();
		}

		@Override
		public long orphanVoids()
		{
			return 0;
		}

		@Override
		public void sendAgain(String account)
		{
		}

		@Override
		public Set<String> toSendAgain()
		{
			return Collections.emptySet();
		}

		@Override
		public Set<String> unconfirmed()
		{
			return Collections.emptySet();
		}

		@Override
		public void confirmed(String account)
		{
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
		List<Integer> protocols = Collections.emptyList();
		String minClient;
		long ttl = 120_000;
		SyncException helloError;
		long serverCursor;
		/** The hello says how far the site is. */
		boolean seen;
		long acquiredRev;
		boolean heldByOther;
		final Set<String> foreign = new TreeSet<>();
		int foreignAsks;
		IOException failure;
		/** Lease releases fail like the network is down. */
		boolean releaseOffline;
		int releases;
		int calls;
		int pulls;
		final List<TradeRecord> remote = new ArrayList<>();
		/** Pushes answer their results in reverse order (ids still right). */
		boolean reverseResults;
		/** Pushes answer a result naming another record. */
		boolean wrongIds;
		/** Pull pages starting at these cursors also had records this version couldn't read. */
		final Set<Long> unreadableAt = new TreeSet<>();
		/** Called at the start of every pull (a test can block a round there). */
		Runnable onPull = () -> { };

		@Override
		public SyncWire.Hello hello(Long since) throws IOException, SyncException
		{
			calls++;
			if (failure != null)
			{
				throw failure;
			}
			if (helloError != null)
			{
				throw helloError;
			}
			return SyncWire.Hello.builder().protocol(protocol).protocols(protocols).minClient(minClient).maxPushRecords(100)
				.maxPull(2).leaseRenewMs(30_000).leaseTtlMs(ttl).cursor(serverCursor).seen(seen)
				.resync(since != null && since > serverCursor).build();
		}

		@Override
		public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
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
		public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
		{
			calls++;
			List<SyncResult> results = new ArrayList<>();
			for (SyncLedger.Outgoing o : records)
			{
				results.add(SyncResult.ok(o.getRecord().kind(), wrongIds ? "someone-else" : SyncWire.idOf(o.getRecord()),
					++serverCursor));
			}
			if (reverseResults)
			{
				Collections.reverse(results);
			}
			return SyncWire.PushResponse.builder().results(results).build();
		}

		@Override
		public SyncWire.PullPage pull(String game, long since, int limit) throws IOException
		{
			calls++;
			pulls++;
			if (failure != null)
			{
				throw failure;
			}
			onPull.run();
			List<SyncWire.Remote> page = new ArrayList<>();
			long cursor = since;
			for (int i = (int) since; i < remote.size() && page.size() < limit; i++)
			{
				page.add(SyncWire.Remote.of(remote.get(i)));
				cursor = i + 1;
			}
			return SyncWire.PullPage.builder().records(page).cursor(cursor).hasMore(cursor < remote.size())
				.unreadable(unreadableAt.contains(since) ? 1 : 0).build();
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

	/**
	 * A result is refused for units another one has. When the answer says that others wrote since this PC pulled, that is what the pull
	 * brings; the repair, a pull of the whole account, is for a refusal without that.
	 */
	@Test
	public void unitsThatAreTakenWhenOthersWroteMeanPullFirst()
	{
		for (long others : new long[]{3, 0})
		{
			Host host = new Host();
			host.cursor = 10;
			Stub stub = new Stub()
			{
				@Override
				public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
				{
					List<SyncResult> results = new ArrayList<>();
					records.forEach(o -> results.add(SyncResult.rejected("x", SyncWire.idOf(o.getRecord()), SyncResult.OVER_ALLOCATED, null)));
					return SyncWire.PushResponse.builder().results(results).base(10 + others).cursor(10 + others).build();
				}
			};
			stub.serverCursor = 10;
			stub.seen = true;
			Ledger ledger = new Ledger();
			ledger.outbox.add(result("mine", Method.V2));
			ledger.outbox.add(result("from1x", Method.LEGACY));
			new SyncV2Engine(stub, ledger, host, clock::get, new Random(1)).tick();
			assertEquals(others > 0 ? SyncResult.PULL_REQUIRED : SyncResult.OVER_ALLOCATED, ledger.acks.get(0).get(0).code());
			assertEquals("1.x's results are looked at on their own", SyncResult.OVER_ALLOCATED, ledger.acks.get(0).get(1).code());
			assertEquals("pulled", others > 0, stub.pulls > 0);
		}
	}

	private static TransactionRecord result(String id, Method method)
	{
		return TransactionRecord.builder().id(id).account("1").type(TxKind.FLIP).method(method).build();
	}

	@Test
	public void whatARoundLeftGoesWithTheNextOne()
	{
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(new Stub(), ledger, new Host(), clock::get, new Random(1));
		ledger.due = Collections.singleton("1");
		assertEquals(ledger.due, engine.tick().getSending());
		assertEquals(1, ledger.rounds);
		assertEquals(ledger.due, engine.tick().getSending());
		assertEquals("a second round at once", 2, ledger.rounds);
		engine.tick();
		assertEquals("the same is left: no more before the usual time", 2, ledger.rounds);
		ledger.due = Collections.emptySet();
		clock.addAndGet(SyncV2Engine.SYNC_INTERVAL_MS + 1);
		assertEquals(Collections.emptySet(), engine.tick().getSending());
		assertEquals(3, ledger.rounds);
		engine.tick();
		assertEquals(3, ledger.rounds);
	}

	@Test
	public void refusesAnotherProtocol()
	{
		Stub stub = new Stub();
		stub.protocol = 4;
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
	public void signedOutFromTheStartLeavesTheLedgerAsWithoutSyncUntilASignIn()
	{
		Host host = new Host();
		host.enabled = false;
		Ledger ledger = new Ledger();
		ledger.following = false;
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		for (int i = 0; i < 3; i++)
		{
			assertEquals(SyncV2Status.State.IDLE, engine.tick().getState());
			clock.addAndGet(5_000);
		}
		assertTrue("nothing to switch: every account writes as without sync", ledger.calls.isEmpty());
		assertFalse(engine.isLocal());
		assertEquals(0, stub.calls);

		// signed in: local mode, follow mode from now on, then the round makes the accounts follow their leases. No spread:
		// a sign-in is the user's own act
		host.enabled = true;
		assertEquals(SyncV2Status.State.SYNCED, engine.tick().getState());
		assertEquals(java.util.Arrays.asList("all true", "follow", "all false"), ledger.calls);
		assertTrue(ledger.following);
		assertTrue(stub.calls > 0);

		// signed out again: local mode (the ledger follows now)
		host.enabled = false;
		engine.tick();
		assertTrue(engine.isLocal());
		assertEquals("all true", ledger.calls.get(ledger.calls.size() - 1));
	}

	@Test
	public void theFirstSyncOfAnInstallWaitsItsSpreadInLocalMode()
	{
		Host host = new Host(); // cursor 0: this install never synced
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		ledger.outbox.add(trade("t1", "1"));
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		SyncV2Status s = engine.tick();
		assertEquals(SyncV2Status.State.IDLE, s.getState());
		assertTrue(s.getDetail(), s.getDetail().startsWith("first sync in "));
		long at = s.getNextAttemptAt();
		assertTrue(at > clock.get() && at <= clock.get() + SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		assertTrue("meanwhile this PC writes the accounts it plays", engine.isLocal());
		engine.requestSync(); // an offer recorded meanwhile: it waits too
		clock.set(at - 1);
		engine.tick();
		assertEquals("nothing sent before the spread ends", 0, stub.calls);
		clock.set(at);
		assertEquals(SyncV2Status.State.SYNCED, engine.tick().getState());
		assertTrue("the first upload went", ledger.outbox.isEmpty());
		assertFalse(engine.isLocal());
	}

	/** Who asks for the next pull gets a round that began after, whole or failed, and nothing when none will run. */
	@Test
	public void theNextPullIsOverOnceItHasEverything()
	{
		Host host = new Host();
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), host, clock::get);
		engine.tick();
		int before = stub.pulls;
		for (int i = 0; i < 2 * SyncV2Engine.MAX_PAGES_PER_TICK + 1; i++)
		{
			stub.remote.add(trade("r" + i, "1")); // two a page: a page more than one tick pulls
		}
		stub.serverCursor = stub.remote.size();
		CompletableFuture<Void> f = engine.nextPull();
		assertFalse(f.isDone());
		engine.tick();
		assertTrue("asked for a round", stub.pulls > before);
		assertFalse("the site has more", f.isDone());
		engine.tick();
		assertTrue(f.isDone());
		assertEquals(clock.get(), engine.pulledAllAt());

		// a round under way when it is asked for doesn't count
		CompletableFuture<?>[] during = {null};
		stub.onPull = () -> during[0] = during[0] == null ? engine.nextPull() : during[0];
		engine.requestSync();
		engine.tick();
		assertFalse(during[0].isDone());
		engine.tick();
		assertTrue(during[0].isDone());
	}

	@Test
	public void theNextPullOfASyncThatCantRunIsNone()
	{
		Host host = new Host();
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), host, clock::get);
		stub.failure = new IOException("offline (test)");
		CompletableFuture<Void> f = engine.nextPull();
		engine.tick();
		assertTrue("failed: over", f.isDone());
		assertNull("backing off", engine.nextPull());
		clock.addAndGet(SyncV2Engine.MAX_BACKOFF_MS);
		assertFalse("tried again", engine.nextPull().isDone());

		host.enabled = false;
		assertNull("signed out", engine.nextPull());

	}

	/** An install that never synced, in the random delay before its first round: a login asks the site, and only that. */
	@Test
	public void aLoginBeforeTheFirstSyncWaitsOnlyWhenAnotherPcSynced()
	{
		Stub nothing = new Stub();
		Ledger ledger = new Ledger();
		ledger.outbox.add(trade("t1", "1"));
		SyncV2Engine engine = new SyncV2Engine(nothing, ledger, new Host(), clock::get, new Random(1));
		engine.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		engine.tick();
		assertEquals(0, nothing.calls);
		CompletableFuture<Void> f = engine.nextPull();
		engine.tick();
		assertTrue("the site has nothing to wait for", f.isDone());
		assertEquals("one hello", 1, nothing.calls);
		assertEquals("the upload keeps its delay", 1, ledger.outbox.size());

		Stub used = new Stub();
		used.remote.add(trade("r1", "1"));
		used.serverCursor = 1;
		Ledger second = new Ledger();
		second.outbox.add(trade("t2", "1"));
		SyncV2Engine late = new SyncV2Engine(used, second, new Host(), clock::get, new Random(1));
		late.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		late.tick();
		f = late.nextPull();
		late.tick();
		assertTrue(f.isDone());
		assertTrue("pulled before the login went on", used.pulls > 0);
		assertTrue(late.pulledAllAt() > 0);

		Stub down = new Stub();
		down.failure = new IOException("offline (test)");
		SyncV2Engine offline = new SyncV2Engine(down, new Ledger(), new Host(), clock::get, new Random(1));
		offline.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		f = offline.nextPull();
		offline.tick();
		assertTrue("no answer: no wait", f.isDone());
	}

	/** A round due only later: who waits gets one anyway, never an answer without a pull. */
	@Test
	public void aWaiterIsNeverAnsweredWithoutAPull()
	{
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), new Host(), clock::get);
		engine.tick();
		clock.addAndGet(1_000);
		engine.tick();
		int before = stub.pulls;
		CompletableFuture<Void> f = engine.nextPull();
		engine.unrequestForTest(); // as a tick that comes between the question and the request sees it
		engine.tick();
		assertTrue(f.isDone());
		assertEquals(before + 1, stub.pulls);
	}

	@Test
	public void syncNowSkipsTheSpreadAndOnlyANeverSyncedInstallAtStartHasOne()
	{
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), new Host(), clock::get, new Random(1));
		engine.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		assertEquals(SyncV2Status.State.IDLE, engine.tick().getState());
		engine.syncNow();
		assertEquals("Sync now", SyncV2Status.State.SYNCED, engine.tick().getState());

		Host synced = new Host();
		synced.cursor = 42;
		Stub site = new Stub();
		site.serverCursor = 42;
		SyncV2Engine again = new SyncV2Engine(site, new Ledger(), synced, clock::get, new Random(1));
		again.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		assertEquals("synced here before: no spread", SyncV2Status.State.SYNCED, again.tick().getState());

		Host late = new Host();
		late.enabled = false;
		SyncV2Engine signIn = new SyncV2Engine(new Stub(), new Ledger(), late, clock::get, new Random(1));
		signIn.spreadFirstSync(SyncV2Engine.FIRST_SYNC_SPREAD_MS);
		signIn.tick();
		late.enabled = true;
		assertEquals("signed in after the start: at once", SyncV2Status.State.SYNCED, signIn.tick().getState());
	}

	@Test
	public void signingOutPushesAndReleasesThenGoesLocalUntilTheNextSignIn()
	{
		Host host = new Host();
		host.accounts.add("1");
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertTrue(engine.isWriter("1"));
		ledger.outbox.add(trade("late", "1"));

		engine.logout(); // SyncV2Wiring.signingOut: the session is still valid
		assertTrue("the last push went", ledger.outbox.isEmpty());
		assertEquals("the lease is released: another PC writes at once", 1, stub.releases);
		host.enabled = false; // then the session is dropped
		engine.tick();
		assertTrue("signed out: this PC writes its accounts on its own", engine.isLocal());

		host.enabled = true; // signed in again
		clock.addAndGet(5_000);
		engine.tick();
		assertFalse(engine.isLocal());
		assertTrue(engine.isWriter("1"));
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
			public SyncWire.Hello hello(Long since) throws IOException, SyncException
			{
				return stub.hello(since);
			}

			@Override
			public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
				throws IOException, SyncException
			{
				if (!release)
				{
					asked.add(accountId);
				}
				return stub.lease(game, accountId, deviceId, release, playing, idle);
			}

			@Override
			public SyncWire.PushResponse push(String game, String deviceId, long since, Long seen, List<SyncLedger.Outgoing> records)
			{
				return stub.push(game, deviceId, since, seen, records);
			}

			@Override
			public SyncWire.PullPage pull(String game, long since, int limit) throws IOException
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

	/** The site shows when an account's game was last open: only the lease of an account logged in here says so. */
	@Test
	public void theLeaseSaysWhetherTheAccountIsPlayedHere()
	{
		Host host = new Host();
		host.accounts.add("1");
		List<String> asked = new ArrayList<>();
		Stub stub = new Stub()
		{
			@Override
			public SyncWire.Lease lease(String game, String accountId, String deviceId, boolean release, boolean playing, boolean idle)
				throws SyncException, IOException
			{
				asked.add(accountId + (release ? " release" : playing ? " playing" : " waiting"));
				return super.lease(game, accountId, deviceId, release, playing, idle);
			}
		};
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		ledger.canApply.add("B");
		ledger.needs.add("B"); // played here before, its derived lines wait for a writer
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		assertEquals(new TreeSet<>(Arrays.asList("1 playing", "B waiting")), new TreeSet<>(asked));

		// logged out: the next tick lets the lease go, which tells the site
		asked.clear();
		host.accounts.clear();
		clock.addAndGet(60_000);
		engine.requestSync();
		engine.tick();
		assertTrue(asked.toString(), asked.contains("1 release"));
		assertFalse(asked.toString(), asked.contains("1 playing"));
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
		stub.protocol = 4;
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

	// ------------------------------------------------------------------ version negotiation

	@Test
	public void aPluginOlderThanTheSitesMinimumIsIncompatibleAndDoesNotRetry()
	{
		Host host = new Host();
		host.version = "2.0.3";
		Stub stub = new Stub();
		stub.minClient = "2.1.0";
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		SyncV2Status s = engine.tick();
		assertEquals(SyncV2Status.State.INCOMPATIBLE, s.getState());
		assertTrue(s.getDetail(), s.getDetail().contains("2.1.0") && s.getDetail().contains("update"));
		for (int i = 0; i < 5; i++)
		{
			engine.requestSync();
			clock.addAndGet(60_000);
			engine.tick();
		}
		assertEquals("one hello, then nothing for an hour", 1, stub.calls);
		assertTrue("this PC writes on its own meanwhile", engine.isLocal());
	}

	@Test
	public void minClientComparesReleasesAndIgnoresPreTwoPointOhAndDevBuilds()
	{
		assertTrue(SyncWire.tooOld("2.0.0", "2.0.1"));
		assertTrue(SyncWire.tooOld("2.9.9", "3.0.0"));
		assertFalse(SyncWire.tooOld("2.0.0", "2.0.0"));
		assertFalse("a beta of the minimum release may talk to the site", SyncWire.tooOld("2.0.0-beta.3", "2.0.0"));
		assertFalse(SyncWire.tooOld("2.1", "2.0.5"));
		// builds before 2.0 carry sync v2 behind a hidden setting: the site's current minClient "2.0.0" would lock them out
		assertFalse(SyncWire.tooOld("1.4.1", "2.0.0"));
		assertFalse(SyncWire.tooOld("dev", "2.0.0"));
		assertFalse(SyncWire.tooOld("2.0.0", null));

		Host host = new Host();
		host.version = "1.4.1";
		Stub stub = new Stub();
		stub.minClient = "2.0.0";
		assertEquals(SyncV2Status.State.SYNCED,
			new SyncV2Engine(stub, new Ledger(), host, clock::get, new Random(1)).tick().getState());
	}

	@Test
	public void aSiteThatStillSpeaksThisProtocolIsCompatible()
	{
		Stub stub = new Stub();
		stub.protocol = 4;
		stub.protocols = java.util.Arrays.asList(2, 3);
		assertEquals(SyncV2Status.State.SYNCED,
			new SyncV2Engine(stub, new Ledger(), new Host(), clock::get, new Random(1)).tick().getState());
		stub.protocols = Collections.singletonList(4);
		assertEquals(SyncV2Status.State.INCOMPATIBLE,
			new SyncV2Engine(stub, new Ledger(), new Host(), clock::get, new Random(1)).tick().getState());
	}

	@Test
	public void aSiteRefusingThisVersionIsIncompatible()
	{
		Stub stub = new Stub();
		stub.helloError = new SyncException(426, "CLIENT_TOO_OLD", "update");
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), new Host(), clock::get, new Random(1));
		assertEquals(SyncV2Status.State.INCOMPATIBLE, engine.tick().getState());
		clock.addAndGet(60_000);
		engine.requestSync();
		engine.tick();
		assertEquals(1, stub.calls);
	}

	@Test
	public void localModeComesAfterTheSitesLeaseTtl()
	{
		Stub stub = new Stub();
		stub.ttl = 90_000;
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		assertEquals(SyncV2Status.State.SYNCED, engine.tick().getState());
		stub.failure = new IOException("down");
		for (int i = 0; i < 20 && !engine.isLocal(); i++)
		{
			clock.addAndGet(5_000);
			engine.requestSync();
			engine.tick();
			assertEquals("the site's TTL after the first failure", i >= 18, engine.isLocal());
		}
		assertTrue(engine.isLocal());
	}

	// ------------------------------------------------------------------ push results by id

	@Test
	public void pushResultsAreMatchedByIdNotPosition()
	{
		Stub stub = new Stub();
		stub.reverseResults = true;
		Ledger ledger = new Ledger();
		ledger.outbox.add(trade("t1", "1"));
		ledger.outbox.add(trade("t2", "1"));
		ledger.outbox.add(trade("t3", "1"));
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		engine.tick();
		assertEquals(1, ledger.acks.size());
		List<String> ids = new ArrayList<>();
		for (SyncResult r : ledger.acks.get(0))
		{
			ids.add(r.getId());
		}
		assertEquals(java.util.Arrays.asList("t1", "t2", "t3"), ids);
		assertEquals(0, ledger.unsent);
	}

	@Test
	public void anAnswerNamingOtherRecordsLeavesTheBatchUnsent()
	{
		Stub stub = new Stub();
		stub.wrongIds = true;
		Ledger ledger = new Ledger();
		ledger.outbox.add(trade("t1", "1"));
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, new Host(), clock::get, new Random(1));
		SyncV2Status s = engine.tick();
		assertEquals(SyncV2Status.State.OFFLINE, s.getState());
		assertTrue(ledger.acks.isEmpty());
		assertEquals(1, ledger.unsent);
		assertEquals("still in the outbox", 1, ledger.outbox.size());
	}

	@Test
	public void resultsWithoutIdsFromAnOlderSiteAreTakenByPosition() throws IOException
	{
		List<SyncLedger.Outgoing> batch = java.util.Arrays.asList(new SyncLedger.Outgoing("1", trade("a", "1"), 1),
			new SyncLedger.Outgoing("1", FillRecord.builder().tradeId("a").seq(2).itemId(1).buy(true).qty(1).spent(1).atMin(1)
				.atMax(1).quality(Quality.LIVE).build(), 2));
		List<SyncResult> anonymous = java.util.Arrays.asList(new SyncResult(null, null, "ok", 1L, null, null),
			new SyncResult("", "", "ok", 2L, null, null));
		assertEquals(anonymous, SyncV2Engine.matchResults(batch, anonymous));
		// a fill is answered under "trade:seq", as the site's recordId
		List<SyncResult> named = java.util.Arrays.asList(SyncResult.ok("f", "a:2", 2), SyncResult.ok("t", "a", 1));
		assertEquals(java.util.Arrays.asList(named.get(1), named.get(0)), SyncV2Engine.matchResults(batch, named));
		try
		{
			SyncV2Engine.matchResults(batch, Collections.singletonList(SyncResult.ok("t", "a", 1)));
			throw new AssertionError("a short answer must fail");
		}
		catch (IOException expected)
		{
			// the batch stays unsent
		}
	}

	// ------------------------------------------------------------------ unreadable records

	@Test
	public void unreadablePulledRecordsArePulledAgainAfterAnUpdate()
	{
		Host host = new Host();
		host.version = "2.0.0";
		Stub stub = new Stub();
		for (int i = 0; i < 6; i++)
		{
			stub.remote.add(trade("r" + i, "A"));
		}
		stub.serverCursor = 6;
		stub.unreadableAt.add(2L); // the page from cursor 2 had a record of a newer plugin
		Ledger ledger = new Ledger();
		ledger.canApply.add("A");
		new SyncV2Engine(stub, ledger, host, clock::get, new Random(1)).tick();
		assertEquals("the sync goes on past them", 6, host.cursor);
		assertEquals(new SyncV2Host.Unreadable(2, "2.0.0"), host.unreadable);

		// a restart of the same version: nothing pulled again
		int pulls = stub.pulls;
		new SyncV2Engine(stub, ledger, host, clock::get, new Random(1)).tick();
		assertEquals(pulls + 1, stub.pulls);
		assertEquals(6, host.cursor);

		// the plugin is updated: pulled again from where they start, and the mark is gone once read
		host.version = "2.0.1";
		stub.unreadableAt.clear();
		ledger.applied.clear();
		new SyncV2Engine(stub, ledger, host, clock::get, new Random(1)).tick();
		assertEquals(java.util.Arrays.asList("r2", "r3", "r4", "r5"), ledger.applied);
		assertEquals(6, host.cursor);
		assertEquals(null, host.unreadable);
	}

	// ------------------------------------------------------------------ a new folder

	/** A PC in step with the site, whose account 1 has a new folder; the site has {@code n} lines of it. */
	private SyncV2Engine withANewFolder(Host host, Stub stub, Ledger ledger, int n)
	{
		host.accounts.add("1");
		ledger.canApply.add("1");
		for (int i = 0; i < n; i++)
		{
			stub.remote.add(trade("r" + i, "1"));
		}
		stub.serverCursor = n;
		host.cursor = n;
		ledger.fresh.add("1");
		return new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
	}

	@Test
	public void anAccountWithANewFolderIsPulledFromTheStartBeforeItWrites()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		SyncV2Engine engine = withANewFolder(host, stub, ledger, 5);
		stub.onPull = () -> assertFalse("not before it has everything", ledger.calls.contains("writer 1 true"));
		java.util.concurrent.CompletableFuture<Void> pull = engine.nextPull();
		engine.tick();
		stub.onPull = () -> { };
		assertEquals(5, ledger.applied.size());
		assertTrue(pull.isDone());
		assertTrue("then it writes", ledger.calls.indexOf("writer 1 true") > ledger.calls.indexOf("whole [1]"));
		assertTrue(host.held.isEmpty());
		int pulls = stub.pulls;
		engine.requestSync();
		engine.tick();
		assertEquals("once", pulls + 1, stub.pulls);
		assertEquals(5, ledger.applied.size());

		// another folder, while it writes
		ledger.fresh.add("1");
		engine.requestSync();
		engine.tick();
		assertEquals(10, ledger.applied.size());
		assertTrue("it stops writing meanwhile", ledger.calls.lastIndexOf("writer 1 false") > ledger.calls.indexOf("writer 1 true"));
		assertTrue(engine.isWriter("1"));
	}

	/** An install's first pull has everything already. */
	@Test
	public void theFirstPullIsNotDoneTwice()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		SyncV2Engine engine = withANewFolder(host, stub, ledger, 5);
		host.cursor = 0;
		engine.tick();
		assertEquals(5, ledger.applied.size());
		assertEquals(3, stub.pulls);
		assertTrue(engine.isWriter("1"));
	}

	/** Others wrote while it was away: an order it knew can have ended there, and the site keeps the units a trade once had. */
	@Test
	public void whatOthersWroteComesBeforeItsOwnGoesUp()
	{
		for (int since : new int[]{5, 4, 0})
		{
			Host host = new Host();
			Stub stub = new Stub();
			Ledger ledger = new Ledger();
			SyncV2Engine engine = withANewFolder(host, stub, ledger, 5);
			ledger.fresh.clear();
			stub.seen = true;
			host.cursor = since;
			ledger.outbox.add(trade("mine", "1"));
			int[] waiting = {-1};
			stub.onPull = () -> waiting[0] = waiting[0] < 0 ? ledger.outbox.size() : waiting[0];
			engine.tick();
			assertEquals(5 - since, ledger.applied.size());
			assertEquals("nothing new, the first sync ever, or away", since == 4 ? 1 : 0, Math.max(0, waiting[0]));
			assertEquals("pushed", 1, ledger.acks.size());
			assertEquals("not asked twice", since == 0 ? 3 : 1, Math.max(1, stub.pulls));
		}
	}

	/** What the file of the pull positions lost (a crash, a disk) is noticed: the account says it isn't done. */
	@Test
	public void aLostPositionStartsOver()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		SyncV2Engine engine = withANewFolder(host, stub, ledger, 5);
		ledger.fresh.clear();
		ledger.pulling.put("1", false);
		engine.tick();
		assertEquals(5, ledger.applied.size());
		assertTrue(ledger.pulling.isEmpty());
	}

	/** A long history over a bad line: each try goes on where the last one stopped, waits longer, and asks for the next itself. */
	@Test
	public void aFailingPullGoesOnWhereItStopped()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		int n = 60; // 30 pages
		SyncV2Engine engine = withANewFolder(host, stub, ledger, n);
		int[] left = {0};
		boolean[] down = {false};
		stub.onPull = () ->
		{
			if (left[0]-- == 0)
			{
				down[0] = true;
				throw new java.io.UncheckedIOException(new IOException("reset (test)"));
			}
		};
		java.util.concurrent.CompletableFuture<Void> pull = null;
		int tries = 0;
		while (ledger.pulling.containsKey("1") || ledger.fresh.contains("1"))
		{
			assertTrue("ends: " + host.held, ++tries < 20);
			left[0] = 5; // the pull at the cursor, then four pages
			long before = host.held.getOrDefault("1", 0L);
			pull = engine.nextPull();
			SyncV2Status s = engine.tick();
			if (pull != null)
			{
				assertTrue("a failure isn't waited for", pull.isDone());
			}
			if (down[0])
			{
				down[0] = false;
				assertEquals("what was applied stays", before + 8, (long) host.held.get("1"));
				int calls = stub.calls;
				engine.tick();
				assertEquals("no call before the backoff is over", calls, stub.calls);
				assertEquals("and whoever asks then doesn't wait", null, engine.nextPull());
				clock.addAndGet(s.getNextAttemptAt() - clock.get());
			}
		}
		assertEquals("no line twice", n, ledger.applied.size());
		assertTrue(engine.isWriter("1"));
	}

	/** Who waits for the site's lines waits for all of them, over as many rounds as it takes. */
	@Test
	public void theWaitIsForTheWholeHistory()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		int n = 250; // 125 pages, more than one round pulls
		SyncV2Engine engine = withANewFolder(host, stub, ledger, n);
		java.util.concurrent.CompletableFuture<Void> pull = engine.nextPull();
		engine.tick();
		assertFalse("not all of it yet", pull.isDone());
		assertEquals(0, engine.pulledAllAt());
		engine.tick(); // comes back at once
		assertTrue(pull.isDone());
		assertEquals(n, ledger.applied.size());
	}

	/** The idle interval doesn't hold up an account that misses lines. */
	@Test
	public void afterAFailureItDoesntWaitForAnIdleRound()
	{
		Host host = new Host();
		Stub stub = new Stub();
		Ledger ledger = new Ledger();
		SyncV2Engine engine = withANewFolder(host, stub, ledger, 5);
		ledger.fresh.clear();
		engine.tick(); // in step: the next idle round is an interval away
		ledger.fresh.add("1");
		stub.failure = new IOException("down");
		engine.requestSync();
		SyncV2Status s = engine.tick();
		stub.failure = null;
		clock.set(s.getNextAttemptAt());
		assertTrue(s.getNextAttemptAt() < clock.get() + SyncV2Engine.SYNC_INTERVAL_MS);
		engine.tick();
		assertEquals(5, ledger.applied.size());
	}

	// ------------------------------------------------------------------ threads and bounds

	@Test
	public void catchingUpHeldRecordsIsCappedPerRound()
	{
		Host host = new Host();
		Stub stub = new Stub();
		int n = 250; // stub pages are 2 records: 125 pages
		for (int i = 0; i < n; i++)
		{
			stub.remote.add(trade("b" + i, "B"));
		}
		Ledger ledger = new Ledger();
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		engine.tick();
		engine.requestSync();
		engine.tick();
		assertEquals(n, host.cursor);
		assertEquals(Collections.singletonMap("B", 0L), host.held);

		ledger.canApply.add("B");
		int pulls = stub.pulls;
		engine.requestSync();
		engine.tick();
		assertTrue("at most " + SyncV2Engine.MAX_PAGES_PER_TICK + " catch-up pages a round: " + (stub.pulls - pulls),
			stub.pulls - pulls <= SyncV2Engine.MAX_PAGES_PER_TICK + 1);
		assertEquals("goes on from where it stopped", Long.valueOf(2L * SyncV2Engine.MAX_PAGES_PER_TICK), host.held.get("B"));
		assertFalse("still catching up: not the writer", engine.isWriter("B"));
		engine.tick(); // comes back at once
		assertTrue(host.held.isEmpty());
		assertEquals(n, ledger.applied.size());
	}

	@Test
	public void requestSyncAndStatusNeverWaitForARoundAndAStopCutsItShort() throws Exception
	{
		Host host = new Host();
		host.accounts.add("1");
		Stub stub = new Stub();
		for (int i = 0; i < 100; i++)
		{
			stub.remote.add(trade("r" + i, "1"));
		}
		Ledger ledger = new Ledger();
		ledger.canApply.add("1");
		SyncV2Engine engine = new SyncV2Engine(stub, ledger, host, clock::get, new Random(1));
		java.util.concurrent.CountDownLatch inPull = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
		stub.onPull = () ->
		{
			if (stub.pulls == 1)
			{
				inPull.countDown();
				try
				{
					release.await(10, java.util.concurrent.TimeUnit.SECONDS);
				}
				catch (InterruptedException e)
				{
					Thread.currentThread().interrupt();
				}
			}
		};
		Thread round = new Thread(engine::tick, "test-sync-round");
		round.start();
		assertTrue(inPull.await(10, java.util.concurrent.TimeUnit.SECONDS));
		// the round holds the engine's lock, blocked in its first pull
		long t0 = System.nanoTime();
		engine.requestSync();
		engine.status();
		engine.isLocal();
		assertTrue("no wait for the round", System.nanoTime() - t0 < 1_000_000_000L);

		// a stop: the round gives up at its next call, the last push and the release follow
		engine.beginStop();
		release.countDown();
		engine.logout();
		round.join(10_000);
		assertFalse(round.isAlive());
		assertEquals("the round stopped after the page it was in", 1, stub.pulls);
		assertEquals("the lease is released", 1, stub.releases);
	}

	/** Like any other failure: it backs off, a login doesn't wait for it, and the next round runs. */
	@Test
	public void anErrorInARoundIsAFailedRound()
	{
		Stub stub = new Stub();
		SyncV2Engine engine = new SyncV2Engine(stub, new Ledger(), new Host(), clock::get);
		engine.tick();
		stub.remote.add(trade("r1", "1"));
		stub.serverCursor = 1;
		stub.onPull = () ->
		{
			throw new NoClassDefFoundError("round boom");
		};
		try (Logged log = new Logged())
		{
			CompletableFuture<Void> f = engine.nextPull();
			SyncV2Status status = engine.tick();
			assertEquals(1, log.count("round boom"));
			assertTrue(f.isDone());
			assertEquals(SyncV2Status.Reason.SITE_ERROR, status.getReason());
			assertNull("backing off", engine.nextPull());
		}
		stub.onPull = () -> { };
		clock.addAndGet(SyncV2Engine.MAX_BACKOFF_MS);
		CompletableFuture<Void> f = engine.nextPull();
		assertNull(engine.tick().getReason());
		assertTrue(f.isDone());
	}
}
