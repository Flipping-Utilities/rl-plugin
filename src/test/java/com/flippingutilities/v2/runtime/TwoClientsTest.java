package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.util.Collections;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A few RuneLite clients on one profile (docs/v2/multi-client.md): one writes, every one records the account logged
 * in there and shows every account live, a choice made anywhere works, and a restart, a crash or two clients on one
 * account lose nothing.
 */
public class TwoClientsTest extends MultiClientFixture
{
	static final String A = "1001", B = "1002";

	String nameA, nameB;

	Client first() throws Exception
	{
		nameA = seed(1, 15, A);
		nameB = seed(2, 15, B);
		Client c = client();
		awaitUpgraded(c, nameA);
		awaitUpgraded(c, nameB);
		return c;
	}

	@Test
	public void aFollowerRecordsItsAccountAndEveryClientShowsIt() throws Exception
	{
		Client a = first();
		Client b = client();
		assertTrue(a.rt.isWriter());
		assertFalse(b.rt.isWriter());
		long v1Before = java.nio.file.Files.getLastModifiedTime(root.resolve(nameA + ".json")).toMillis();

		b.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		b.rt.observe(A, trade("b-buy", true, 10, 150_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(10), filled(a.rt, A).get("b-buy"));
		assertEquals("the follower shows what the writer journaled", view(a.rt), view(b.rt));

		b.rt.onLogout(A);
		b.rt.read(() -> null).join();
		close(a);
		assertFalse("the v1 file is frozen: nothing is written to it", v1Offers(root.resolve(nameA + ".json")).contains("b-buy"));
		assertEquals(v1Before, java.nio.file.Files.getLastModifiedTime(root.resolve(nameA + ".json")).toMillis());
		b.rt.syncNow().join();
		assertTrue("the follower takes over when the writer closes", b.rt.isWriter());
	}

	@Test
	public void aChoiceInAFollowerMakesItTheWriter() throws Exception
	{
		Client a = first();
		Client b = client();
		Client c = client();
		// B groups A and B: it asks the writer to let go and becomes the writer (the idle client C doesn't, N4)
		b.rt.engine().append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("mains").member(A).member(B)
			.modifiedAt(now.get()).build())).join();
		assertTrue(b.rt.isWriter());
		assertFalse(a.rt.isWriter());
		assertFalse(c.rt.isWriter());
		assertEquals(0, c.rt.roleChanges()[0]);
		settle();
		assertFalse("the request went to the requester only", c.rt.isWriter());
		assertEquals(0, c.rt.roleChanges()[0]);
		assertEquals(view(b.rt), view(a.rt));
		assertEquals(view(b.rt), view(c.rt));
	}

	@Test
	public void boughtInOneClientSoldInAnotherTheSellerClaimsTheProfit() throws Exception
	{
		Client a = first();
		Client b = client();
		a.rt.engine().append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("mains").member(A).member(B)
			.modifiedAt(now.get()).build())).join();
		a.rt.onLogin(A, nameA, now.get());
		b.rt.onLogin(B, nameB, now.get());
		now.addAndGet(60_000);
		a.rt.observe(A, trade("x-buy", true, 10, 100_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		settle();
		now.addAndGet(60_000);
		b.rt.observe(B, trade("x-sell", false, 10, 200_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		settle();
		for (Client c : live())
		{
			assertTrue(c + ": B claims the flip", c.rt.snapshot().getRecent().stream().anyMatch(t -> B.equals(t.getAccount())
				&& t.getProfit() != null && t.getProfit() > 0 && t.getClosedAt() == now.get()));
			long[] u = c.rt.snapshot().getUnresolved().get(B);
			assertTrue(c + ": no missing buy on B", u == null || u[0] == 0);
		}
		Client fresh = client();
		assertEquals("the follower equals a fresh open", view(fresh.rt), view(b.rt));
		assertEquals(view(a.rt), view(b.rt));
	}

	@Test
	public void twoClientsOnOneAccountRecordOnceTheFirstLetsGo() throws Exception
	{
		Client a = first();
		Client b = client();
		a.rt.onLogin(A, nameA, now.get());
		a.rt.read(() -> null).join();
		b.rt.onLogin(A, nameA, now.get()); // still logged in on A (closing, or a stale login)
		b.rt.read(() -> null).join();
		b.rt.onLoginSlots(A, Collections.singletonList(new SlotSnapshot(0, 1333, true, 10, 0, 0, false, false)), now.get());
		now.addAndGet(60_000);
		b.rt.observe(A, trade("waits", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.observe(A, trade("first", true, 3, 30_000, now.get()), now.get(), now.get(), Quality.LIVE);
		settle();
		assertNull("B waits for the player lease", filled(a.rt, A).get("waits"));
		now.addAndGet(20_000);
		b.rt.syncNow().join();
		assertTrue(TwoClientsTest.notice(b.rt, A, V2Runtime.Notice.Kind.FOLLOWER));

		a.rt.onLogout(A);
		a.rt.read(() -> null).join();
		settle();
		Map<String, Long> f = filled(a.rt, A);
		assertEquals(Long.valueOf(3), f.get("first"));
		assertEquals("recorded once B got the account", Long.valueOf(5), f.get("waits"));
		assertFalse(TwoClientsTest.notice(b.rt, A, V2Runtime.Notice.Kind.FOLLOWER));
		assertEquals(view(a.rt), view(b.rt));
	}

	@Test
	public void snapshotsLeftWaitingSurviveALoginAgain() throws Exception
	{
		Client a = first();
		Client b = client();
		a.rt.onLogin(A, nameA, now.get());
		a.rt.read(() -> null).join();
		b.rt.onLogin(A, nameA, now.get());
		b.rt.read(() -> null).join();
		now.addAndGet(60_000);
		b.rt.observe(A, trade("waits", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		settle();
		// B leaves before A lets go (its snapshot waits in its pending file), then plays the account again
		b.rt.onLogout(A);
		b.rt.read(() -> null).join();
		now.addAndGet(10_000);
		b.rt.onLogin(A, nameA, now.get());
		b.rt.read(() -> null).join();
		b.rt.observe(A, trade("later", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
		settle();
		a.rt.onLogout(A);
		a.rt.read(() -> null).join();
		settle();
		Map<String, Long> f = filled(a.rt, A);
		assertEquals("left waiting, recorded after the second login", Long.valueOf(5), f.get("waits"));
		assertEquals(Long.valueOf(2), f.get("later"));
	}

	/**
	 * A client takes the lease and records the snapshots another client left waiting while that client, still
	 * waiting, adds one to its pending file. The file used to be deleted after it was read: the added snapshot was then
	 * only in the waiting client's memory, and lost when it crashed (TenClientsTest seeds 7 and 95028, rarely).
	 */
	@Test
	public void aSnapshotAddedWhileItsPendingFileIsRecordedElsewhereIsKept() throws Exception
	{
		Client a = first();
		Client b = client();
		a.rt.onLogin(A, nameA, now.get());
		a.rt.read(() -> null).join();
		b.rt.onLogin(A, nameA, now.get());
		b.rt.read(() -> null).join();
		now.addAndGet(60_000);
		b.rt.observe(A, trade("w1", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		b.rt.onLogout(A); // w1 waits in B's pending file
		b.rt.read(() -> null).join();
		a.rt.onLogout(A);
		a.rt.read(() -> null).join();
		java.util.concurrent.atomic.AtomicBoolean once = new java.util.concurrent.atomic.AtomicBoolean();
		// while A records B's file: B plays the account again and waits with one more snapshot
		AccountRuntime.failObserveForTest = t -> {
			if (t.getId().equals("w1") && once.compareAndSet(false, true))
			{
				b.rt.onLogin(A, nameA, now.get());
				b.rt.observe(A, trade("w2", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
				b.rt.read(() -> null).join();
			}
			return false;
		};
		try
		{
			now.addAndGet(10_000);
			a.rt.onLogin(A, nameA, now.get());
			a.rt.read(() -> null).join();
		}
		finally
		{
			AccountRuntime.failObserveForTest = null;
		}
		assertTrue("A recorded B's file", once.get());
		crash(b);
		a.rt.onLogout(A);
		a.rt.read(() -> null).join();
		now.addAndGet(10_000);
		a.rt.onLogin(A, nameA, now.get());
		a.rt.read(() -> null).join();
		settle();
		Map<String, Long> f = filled(a.rt, A);
		assertEquals(Long.valueOf(5), f.get("w1"));
		assertEquals("the snapshot B added meanwhile", Long.valueOf(2), f.get("w2"));
	}

	@Test
	public void aSnapshotAFailedWriteDidntRecordIsRecordedLater() throws Exception
	{
		Client a = first();
		Client b = client();
		b.rt.onLogin(A, nameA, now.get());
		b.rt.read(() -> null).join();
		settle();
		java.util.concurrent.atomic.AtomicInteger failures = new java.util.concurrent.atomic.AtomicInteger(2);
		AccountRuntime.failObserveForTest = t -> t.getId().equals("flaky") && failures.getAndDecrement() > 0;
		try
		{
			now.addAndGet(60_000);
			// the write fails (on Linux: a folder listing that met a file renamed meanwhile, CI of PR #148)
			b.rt.observe(A, trade("flaky", true, 8, 80_000, now.get()), now.get(), now.get(), Quality.LIVE);
			b.rt.read(() -> null).join();
			now.addAndGet(1_000);
			b.rt.observe(A, trade("after", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
			b.rt.read(() -> null).join();
			settle();
		}
		finally
		{
			AccountRuntime.failObserveForTest = null;
		}
		settle();
		Map<String, Long> f = filled(a.rt, A);
		assertEquals("retried until it went through, once", Long.valueOf(8), f.get("flaky"));
		assertEquals(Long.valueOf(2), f.get("after"));
		b.rt.onLogout(A);
		b.rt.read(() -> null).join();
		settle();
		assertEquals(view(a.rt), view(b.rt));
	}

	@Test
	public void aRestartOverlappingTheOldProcessLosesNothing() throws Exception
	{
		Client a = first();
		a.rt.onLogin(A, nameA, now.get());
		Client b = client(); // the new process starts while the old one still runs
		b.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		b.rt.observe(A, trade("during-overlap", true, 7, 70_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		close(a);
		b.rt.syncNow().join();
		assertTrue(b.rt.isWriter());
		b.rt.syncNow().join();
		assertEquals(Long.valueOf(7), filled(b.rt, A).get("during-overlap"));
	}

	@Test
	public void aCrashedWriterIsReplacedAndItsInboxesJournaled() throws Exception
	{
		Client a = first();
		Client b = client();
		b.rt.onLogin(B, nameB, now.get());
		now.addAndGet(60_000);
		b.rt.observe(B, trade("before-crash", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join(); // in B's inbox, not journaled yet (A's ticks may or may not have run)
		crash(a);
		b.rt.syncNow().join();
		assertTrue(b.rt.isWriter());
		assertEquals(Long.valueOf(2), filled(b.rt, B).get("before-crash"));
		Client c = client();
		assertNotNull(c);
		settle();
		assertEquals(view(b.rt), view(c.rt));
	}

	/**
	 * TenClientsTest seed 95028 (dual-write era): a writer journaled a player's trade, then let the role go before the
	 * player left, and the trade reached the v1 file late. WP1: the file is frozen; the trade reaches it only through
	 * the escape hatch, whichever client writes then, and only once nobody plays the account.
	 */
	@Test
	public void aTradeTheLastWriterJournaledReachesTheEscapeHatchCopy() throws Exception
	{
		Client a = first();
		Client b = client();
		Client c = client();
		String file = nameA + ".json";
		// C plays A: the writer writes what it may owe the file, A first, then B once it takes the role
		c.rt.onLogin(A, nameA, now.get());
		settle();
		b.rt.engine().append(B, Collections.singletonList(GroupRecord.builder().id("g1").name("solo").member(B)
			.modifiedAt(now.get()).build())).join();
		assertTrue(b.rt.isWriter());
		b.rt.syncNow().join();

		now.addAndGet(60_000);
		c.rt.observe(A, trade("before-hand-over", true, 4, 40_000, now.get()), now.get(), now.get(), Quality.LIVE);
		c.rt.read(() -> null).join();
		b.rt.syncNow().join();
		assertEquals(Long.valueOf(4), filled(b.rt, A).get("before-hand-over"));
		assertFalse("frozen", v1Offers(root.resolve(file)).contains("before-hand-over"));
		V2Runtime.V1CopyResult refused = b.rt.writeV1Copy(A).join();
		assertEquals("refused while another client plays the account", 0, refused.getWritten());
		assertEquals(1, refused.getSkipped().size());

		// A takes the role back, then C logs out: the escape hatch writes the trade now
		a.rt.engine().append(B, Collections.singletonList(GroupRecord.builder().id("g1").name("solo").member(B)
			.modifiedAt(now.get()).build())).join();
		assertTrue(a.rt.isWriter());
		c.rt.onLogout(A);
		c.rt.read(() -> null).join();
		a.rt.syncNow().join();
		assertFalse("still frozen when its player left", v1Offers(root.resolve(file)).contains("before-hand-over"));
		V2Runtime.V1CopyResult done = a.rt.writeV1Copy(A).join();
		assertEquals(done.getSkipped().toString(), 1, done.getWritten());
		v1MayChange(root.resolve(file));
		assertTrue("written on request", v1Offers(root.resolve(file)).contains("before-hand-over"));
	}

	static boolean notice(V2Runtime r, String hash, V2Runtime.Notice.Kind kind)
	{
		return r.notices().stream().anyMatch(n -> n.getAccountHash().equals(hash) && n.getKind() == kind);
	}
}
