package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import java.nio.file.Files;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * WP1: a 1.x client renamed an upgraded account's file while 2.0 wasn't running (the account changed its name there:
 * 1.x saves the history under the new name and deletes the old file). 2.0 attaches the new file to the account: at
 * its start when the file records the account id, at the account's login otherwise. The link follows the new name,
 * what 1.x recorded is imported once, and no second account or upgrade appears.
 */
public class RenamedWhileAwayTest extends MultiClientFixture
{
	static final String A = "9401";

	String linked(V2Runtime r)
	{
		return r.read(() -> r.accountRuntime(A).store.state().v1().get("file").getAsString()).join();
	}

	@Test
	public void aFileWithTheAccountIdIsAttachedAtStart() throws Exception
	{
		String old = seed(601, 10, A);
		Client first = client();
		awaitUpgraded(first, old);
		int before = filled(first.rt, A).size();
		close(first);

		// an older beta in Classic mode (keeps the account id) renames it
		V1ClientSim classic = new V1ClientSim("older beta", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(old);
		classic.rename(old, "Renamed One");
		V1ClientSim.Order o = classic.place(1333, true, 5, 9_000, 5, now.get() + 10_000);
		classic.logout();
		assertFalse(Files.exists(root.resolve(old + ".json")));

		Client w = client();
		await("attached", () ->
		{
			w.rt.checkV1Soon();
			w.rt.syncNow().join();
			return "Renamed One.json".equals(linked(w.rt));
		});
		w.rt.tickNow().join();
		settle();
		Map<String, Long> f = filled(w.rt, A);
		assertEquals("the new trade once", 5, OtherVersionsTest.units(f, o));
		assertEquals("the old ones once", before + 1, f.size());
		assertEquals(1, w.rt.read(() -> w.rt.profile().accounts().size()).join().intValue());
		assertNull("no upgrade of the renamed file", queuedOrWaiting(w.rt, "Renamed One.json"));
	}

	@Test
	public void aFileWithoutTheAccountIdIsAttachedAtLogin() throws Exception
	{
		String old = seed(602, 10, A);
		Client first = client();
		awaitUpgraded(first, old);
		int before = filled(first.rt, A).size();
		close(first);

		// the Plugin Hub release (no account id in what it saves) renames it
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(old);
		hub.rename(old, "Renamed Two");
		V1ClientSim.Order o = hub.place(1333, false, 4, 9_500, 4, now.get() + 10_000);
		hub.logout();

		Client w = client();
		assertTrue(w.rt.upgraded(A));
		w.rt.onLogin(A, "Renamed Two", now.get());
		await("attached", () ->
		{
			w.rt.syncNow().join();
			return "Renamed Two.json".equals(linked(w.rt));
		});
		w.rt.read(() -> null).join();
		settle();
		Map<String, Long> f = filled(w.rt, A);
		assertEquals(4, OtherVersionsTest.units(f, o));
		assertEquals(before + 1, f.size());
		assertEquals(1, w.rt.read(() -> w.rt.profile().accounts().size()).join().intValue());
		assertNull(queuedOrWaiting(w.rt, "Renamed Two.json"));
		assertTrue(w.rt.upgraded(A));
	}

	static MigrationStatus queuedOrWaiting(V2Runtime r, String file)
	{
		MigrationStatus s = r.statuses().get(file);
		return s != null && (s.getState() == MigrationStatus.State.QUEUED || s.getState() == MigrationStatus.State.WAITING
			|| s.getState() == MigrationStatus.State.FAILED) ? s : null;
	}
}
