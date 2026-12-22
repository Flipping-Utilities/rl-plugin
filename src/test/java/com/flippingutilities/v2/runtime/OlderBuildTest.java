package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Schema;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * An older 2.0 build next to a newer one on one profile (docs/v2/multi-client.md, "Older 2.0 builds"): an account a
 * newer schema wrote opens read-only in the older build. It shows the account, never journals anything into it (what
 * it sees of the account waits in {@code .pending}, which the newer writer records; a real older beta's 1.x saves the
 * v1 file instead, which the newer build imports), never journals another client's inbox into it, lets a newer client
 * write, and says why.
 */
public class OlderBuildTest extends MultiClientFixture
{
	static final String A = "7001";
	static final int OLDER = Schema.VERSION - 1;

	static boolean newer(V2Runtime r, String hash)
	{
		return r.notices().stream().anyMatch(n -> n.getAccountHash().equals(hash) && n.getKind() == V2Runtime.Notice.Kind.NEWER_VERSION);
	}

	/** An account the current build upgraded (its files carry the current schema), the client closed. */
	String upgradedByNewer(long seed) throws Exception
	{
		String name = seed(seed, 10, A);
		Client n = client();
		awaitUpgraded(n, name);
		close(n);
		return name;
	}

	@Test
	public void anOlderWriterLetsANewerClientWrite() throws Exception
	{
		String name = upgradedByNewer(41);
		Client old = client(OLDER);
		assertTrue(old.rt.isWriter());
		assertTrue("the older build says why it doesn't record the account", newer(old.rt, A));

		Client n = client();
		settle();
		assertTrue("a newer client takes the writer role from an older one", n.rt.isWriter());
		assertFalse(old.rt.isWriter());
		settle();
		assertFalse("and keeps it", old.rt.isWriter());

		n.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		n.rt.observe(A, trade("n1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		n.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(5), filled(n.rt, A).get("n1"));
		assertEquals("the older build shows what the newer one records", Long.valueOf(5), filled(old.rt, A).get("n1"));
		assertTrue(newer(old.rt, A));
	}

	@Test
	public void anOlderWriterNeverJournalsANewerPlayersInbox() throws Exception
	{
		String name = upgradedByNewer(42);
		Client n = client();
		Client old = client(OLDER);
		// the newer client plays the account; the older one holds the writer role for a moment (it asked to write)
		n.rt.onLogin(A, name, now.get());
		n.rt.read(() -> null).join();
		settle();
		old.rt.requestPrimaryForTest().join();
		assertTrue(old.rt.isWriter());
		now.addAndGet(10_000);
		n.rt.observe(A, trade("n2", true, 3, 27_000, now.get()), now.get(), now.get(), Quality.LIVE);
		n.rt.read(() -> null).join();
		old.rt.syncNow().join();
		assertNull("not journaled by a build that would drop what it doesn't know", filled(old.rt, A).get("n2"));
		settle();
		assertTrue("the newer client writes again", n.rt.isWriter());
		n.rt.onLogout(A);
		n.rt.read(() -> null).join();
		settle();
		assertEquals("left in the inbox, journaled by the newer writer", Long.valueOf(3), filled(n.rt, A).get("n2"));
	}

	@Test
	public void anOlderFollowerLeavesTheAccountTo1x() throws Exception
	{
		String name = upgradedByNewer(43);
		Client n = client();
		Client old = client(OLDER);
		assertTrue(newer(old.rt, A));

		// logged in on the older client: it journals nothing into the account; its offers wait in .pending, which the
		// newer writer records (an older beta's 1.x would save the v1 file instead: below)
		old.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		old.rt.observe(A, trade("o1", true, 4, 36_000, now.get()), now.get(), now.get(), Quality.LIVE);
		old.rt.read(() -> null).join();
		// the writer folds other clients' waiting offers every 2 s
		await("o1 folded", () ->
		{
			settle();
			return filled(n.rt, A).get("o1") != null;
		});
		assertEquals("the newer writer records what the older client kept waiting", Long.valueOf(4), filled(n.rt, A).get("o1"));
		V1ClientSim classic = new V1ClientSim("older build's 1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		V1ClientSim.Order o = classic.place(1333, false, 6, 9_000, 6, now.get());
		classic.logout();
		n.rt.checkV1Soon();
		settle();
		assertEquals("the newer writer imports what the older build's 1.x saved, once", 6,
			OtherVersionsTest.units(filled(n.rt, A), o));
		old.rt.onLogout(A);
		old.rt.read(() -> null).join();

		Client fresh = client();
		settle();
		assertEquals(view(fresh.rt), view(n.rt));
	}

	@Test
	public void anAccountANewerClientStampsGoesBackTo1xInTheOlderOne() throws Exception
	{
		// the older build upgraded the account: its schema, writable there
		String name = seed(44, 10, A);
		Client old = client(OLDER);
		awaitUpgraded(old, name);
		assertFalse(newer(old.rt, A));
		old.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		old.rt.observe(A, trade("o1", true, 2, 18_000, now.get()), now.get(), now.get(), Quality.LIVE);
		old.rt.read(() -> null).join();
		assertEquals(Long.valueOf(2), filled(old.rt, A).get("o1"));

		// a newer client starts and writes: the account carries its schema from now on. A trade the older client
		// records meanwhile (journaled by it while it still writes, or left in the inbox) is kept either way
		Client n = client();
		now.addAndGet(10_000);
		old.rt.observe(A, trade("o2", true, 1, 9_000, now.get()), now.get(), now.get(), Quality.LIVE);
		old.rt.read(() -> null).join();
		settle();
		settle();
		assertTrue(n.rt.isWriter());
		assertTrue("the older client says why it stopped recording", newer(old.rt, A));
		Map<String, Long> f = filled(n.rt, A);
		assertEquals(Long.valueOf(2), f.get("o1"));
		assertEquals(Long.valueOf(1), f.get("o2"));

		// from now on the older client keeps the account's offers waiting (the newer writer records them); an older
		// beta's 1.x saves the file instead, which the newer writer imports
		now.addAndGet(10_000);
		old.rt.observe(A, trade("o3", true, 1, 9_000, now.get()), now.get(), now.get(), Quality.LIVE);
		old.rt.read(() -> null).join();
		V1ClientSim classic = new V1ClientSim("older build's 1.x", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		V1ClientSim.Order o = classic.place(1333, true, 3, 9_000, 3, now.get());
		classic.logout();
		n.rt.checkV1Soon();
		settle();
		await("o3 folded", () ->
		{
			settle();
			return filled(n.rt, A).get("o3") != null;
		});
		f = filled(n.rt, A);
		assertEquals("recorded by the newer writer from what the older client kept waiting", Long.valueOf(1), f.get("o3"));
		assertEquals(3, OtherVersionsTest.units(f, o));
		assertTrue(old.rt.notices().stream().anyMatch(x -> x.getKind() == V2Runtime.Notice.Kind.NEWER_VERSION));
	}
}
