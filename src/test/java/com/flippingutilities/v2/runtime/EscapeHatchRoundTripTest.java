package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WP1's escape hatch ({@code V2Runtime.writeV1Copy}): 2.0 writes its trades into an account's frozen 1.x file only on
 * request. Going back to 1.x and forward again loses and duplicates nothing; what 1.x saved since the last import is
 * imported before the write; another 2.0 client playing the account refuses it; an account 2.0 started gets a file.
 */
public class EscapeHatchRoundTripTest extends MultiClientFixture
{
	static final String A = "9201";

	boolean notice(V2Runtime r, V2Runtime.Notice.Kind kind)
	{
		return r.notices().stream().anyMatch(n -> n.getAccountHash().equals(A) && n.getKind() == kind);
	}

	void importNow(Client w)
	{
		w.rt.checkV1Soon();
		w.rt.syncNow().join();
	}

	@Test
	public void backTo1xAndForwardAgainLosesNothing() throws Exception
	{
		String name = seed(401, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, trade("e1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(10_000);
		w.rt.observe(A, trade("e2", false, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertFalse("frozen", v1Offers(file).contains("e1"));
		String before = view(w.rt);

		// "Write my 2.0 trades into it"
		V2Runtime.V1CopyResult r = w.rt.writeV1Copy(A).join();
		assertEquals(r.getSkipped().toString(), 1, r.getWritten());
		v1MayChange(file);
		assertTrue(v1Offers(file).contains("e1") && v1Offers(file).contains("e2"));
		assertFalse("not a 1.x save", notice(w.rt, V2Runtime.Notice.Kind.ONE_X_SAVED));

		// the Plugin Hub release plays the account for a while (2.0 still runs: it imports what 1.x saves)
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = hub.place(1333, true, 8, 9_000, 8, now.get());
		hub.logout();
		importNow(w);
		settle();
		assertEquals("the 1.x trade is imported", 8, OtherVersionsTest.units(filled(w.rt, A), o));
		assertEquals("2.0's own trades once", Long.valueOf(5), filled(w.rt, A).get("e1"));
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("e2"));
		assertFalse("the file has every trade: nothing held", OtherVersionsTest.held(w.rt));
		assertFalse("the one-time notice offers the escape hatch: used already", notice(w.rt, V2Runtime.Notice.Kind.ONE_X_SAVED));

		// a restart shows the same; the file is still the release's save
		String after = view(w.rt);
		assertFalse(before.equals(after));
		close(w);
		Client again = client();
		settle();
		assertEquals(after, view(again.rt));
		assertFalse(notice(again.rt, V2Runtime.Notice.Kind.ONE_X_SAVED));
	}

	@Test
	public void whatOneXSavedIsImportedBeforeTheWrite() throws Exception
	{
		String name = seed(402, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, trade("e3", true, 2, 18_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();

		// a 1.x client saves the frozen file (without e3) just before the request
		V1ClientSim classic = new V1ClientSim("older beta, Classic", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = classic.place(1333, false, 3, 9_500, 3, now.get());
		classic.logout();
		assertEquals(1, w.rt.writeV1Copy(A).join().getWritten());
		v1MayChange(file);
		assertTrue("the 1.x save survives the write", v1Offers(file).containsAll(o.uuids));
		assertTrue(v1Offers(file).contains("e3"));
		assertEquals("and is journaled", 3, OtherVersionsTest.units(filled(w.rt, A), o));
		assertFalse(OtherVersionsTest.held(w.rt));
	}

	@Test
	public void refusedWhileAnother2Point0ClientPlaysTheAccount() throws Exception
	{
		String name = seed(403, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		Client f = client();
		f.rt.onLogin(A, name, now.get());
		f.rt.read(() -> null).join();
		settle();
		long mtime = Files.getLastModifiedTime(file).toMillis();
		V2Runtime.V1CopyResult r = w.rt.writeV1Copy(null).join();
		assertEquals(0, r.getWritten());
		assertTrue(r.getSkipped().toString(), r.getSkipped().get(0).contains("another RuneLite client is playing it"));
		assertEquals(mtime, Files.getLastModifiedTime(file).toMillis());

		// the player itself may (its fills are flushed first)
		now.addAndGet(10_000);
		f.rt.observe(A, trade("e4", true, 1, 9_000, now.get()), now.get(), now.get(), Quality.LIVE);
		assertEquals(1, f.rt.writeV1Copy(A).join().getWritten());
		v1MayChange(file);
		assertTrue(v1Offers(file).contains("e4"));
	}

	@Test
	public void anAccount2Point0StartedGetsAFile() throws Exception
	{
		Client w = client();
		w.rt.onLogin("9202", "Brand New", now.get());
		await("opened", () -> w.rt.upgraded("9202"));
		now.addAndGet(10_000);
		w.rt.observe("9202", trade("n1", true, 4, 36_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout("9202");
		w.rt.read(() -> null).join();
		Path file = root.resolve("Brand New.json");
		assertFalse(Files.exists(file));
		assertEquals(1, w.rt.writeV1Copy("9202").join().getWritten());
		v1MayChange(file);
		assertTrue(v1Offers(file).contains("n1"));
		// a 1.x client reads it
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		assertTrue(hub.loaded.containsKey("Brand New"));
		assertEquals(1, hub.loaded.get("Brand New").getTrades().size());
	}
}
