package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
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
	private static final int ITEM = 7_001;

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

	/** 1.x under the new name saw 3 of 10 units of an order that is open. */
	private Client withAnOrderUnder(String file, long seed) throws Exception
	{
		String old = seed(seed, 10, A);
		Client w = client();
		awaitUpgraded(w, old);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.startEmpty(file);
		hub.place(ITEM, true, 10, 50, 3, now.addAndGet(60_000));
		hub.logout();
		v1MayChange(root.resolve(file + ".json"));
		now.addAndGet(60_000);
		await("waits for its login", () ->
		{
			w.rt.tickNow().join();
			w.rt.checkV1Soon();
			return w.rt.statuses().containsKey(file + ".json") && w.rt.statuses().get(file + ".json").getState() == MigrationStatus.State.WAITING;
		});
		return w;
	}

	/** The login shows 5 of them: 2.0 first sees the order there. */
	private void shown(Client w)
	{
		long at = now.addAndGet(60_000);
		w.rt.observe(A, TradeRecord.builder().id("seen").account(A).itemId(ITEM).buy(true).slot(0).offerPrice(50L).totalQty(10).filledQty(5)
			.spent(250).state(TradeState.ACTIVE).createdAt(at).updatedAt(at).source("plugin").build(), 0, at, Quality.OFFLINE).join();
	}

	private long units(Client w) throws Exception
	{
		Map<String, Long> out = new HashMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadItem(ITEM, e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					out.put(((FillRecord) e.getRecord()).ref(), ((FillRecord) e.getRecord()).getQty());
				}
			});
			return null;
		}).join();
		return out.values().stream().mapToLong(q -> q).sum();
	}

	/** What 1.x recorded of an open order is from before the login that brings its file in: imported after it, it counted twice. */
	@Test
	public void theFileGoesInFrontOfWhatItsLoginShows() throws Exception
	{
		for (String how : new String[]{"no sync", "sync", "the site doesn't answer"})
		{
			Client w = withAnOrderUnder("Renamed Three", 603);
			CompletableFuture<Void> pull = new CompletableFuture<>();
			if (!how.equals("no sync"))
			{
				w.rt.setOtherPcs(new V2Runtime.OtherPcs()
				{
					@Override
					public CompletableFuture<?> pull()
					{
						return pull;
					}

					@Override
					public void push()
					{
					}
				});
			}
			w.rt.onLogin(A, "Renamed Three", now.get());
			shown(w);
			if (how.equals("sync"))
			{
				pull.complete(null);
			}
			else if (!how.equals("no sync"))
			{
				pull.completeExceptionally(new java.io.IOException("no answer"));
			}
			w.rt.read(() -> null).join();
			w.rt.onLogout(A);
			settle();
			assertEquals(how, 5, units(w));
			assertNull(how, w.rt.statuses().get("Renamed Three.json") == null ? null : queuedOrWaiting(w.rt, "Renamed Three.json"));
			tearDownClients();
			clients.clear();
			setUpClients();
		}
	}

	/** The login in another client is seen right before a rebuild: the file isn't taken for the history of an account 2.0 doesn't have. */
	@Test
	public void theLoginComesDuringARebuild() throws Exception
	{
		Client w = withAnOrderUnder("Renamed Four", 604);
		int before = filled(w.rt, A).size();
		Client other = client();
		settle();
		assertFalse(other.rt.isWriter());
		CompletableFuture<Void> gate = new CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		other.rt.onLogin(A, "Renamed Four", now.addAndGet(60_000));
		other.rt.read(() -> null).join();
		w.rt.tickNow().join();
		assertNull("the login is seen, and the file is on its way", w.rt.statuses().get("Renamed Four.json").getError());
		other.rt.onLogout(A);
		close(other);
		CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		w.rt.read(() -> null).join();
		gate.complete(null);
		assertTrue(rebuilt.join());
		settle();
		w.rt.onLogin(A, "Renamed Four", now.addAndGet(60_000));
		w.rt.read(() -> null).join();
		w.rt.onLogout(A);
		settle();
		assertEquals("the old ones, and the new one", before + 1, filled(w.rt, A).size());
		assertEquals(3, units(w));
	}

	/**
	 * The same login comes in this client while the account is rebuilt, and shows an order that is open in both: the file goes in front of
	 * the offers that waited for the rebuild, too.
	 */
	@Test
	public void thePlayerLogsInHereDuringARebuild() throws Exception
	{
		Client w = withAnOrderUnder("Renamed Five", 605);
		CompletableFuture<Void> gate = new CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		w.rt.read(() -> null).join();
		w.rt.onLogin(A, "Renamed Five", now.get());
		shown(w);
		gate.complete(null);
		assertTrue(rebuilt.join());
		w.rt.tickNow().join();
		settle();
		w.rt.onLogout(A);
		settle();
		assertEquals(5, units(w));
	}

	static MigrationStatus queuedOrWaiting(V2Runtime r, String file)
	{
		MigrationStatus s = r.statuses().get(file);
		return s != null && (s.getState() == MigrationStatus.State.QUEUED || s.getState() == MigrationStatus.State.WAITING
			|| s.getState() == MigrationStatus.State.FAILED) ? s : null;
	}
}
