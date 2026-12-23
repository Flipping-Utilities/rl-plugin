package com.flippingutilities.v2.runtime;

import com.flippingutilities.Logged;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/**
 * An Error (an assertion, a class that can't be loaded) on the ledger or the upgrade thread: it is logged, the trades are all
 * recorded, once, and the work after it runs.
 */
public class WorkerErrorsTest extends RecordingFixture
{
	@After
	public void noMoreFailures()
	{
		AccountRuntime.failObserveForTest = null;
	}

	/** Thrown the first time only. */
	private static void once(AtomicBoolean done, String what)
	{
		if (done.compareAndSet(false, true))
		{
			throw new NoClassDefFoundError(what);
		}
	}

	/** Surfaces are told on the ledger thread, between an offer's line and the end of its record. */
	@Test
	public void aSurfaceThatFailsDoesntTouchTheRecord() throws Exception
	{
		begin(601);
		login();
		game.place(0, 100, true, 10, 50);
		rest();
		AtomicBoolean listener = new AtomicBoolean(), snapshot = new AtomicBoolean();
		try (Logged log = new Logged())
		{
			c.rt.addListener(r -> once(listener, "listener boom"));
			c.rt.engine().addListener(s -> once(snapshot, "snapshot boom"));
			game.fill(0, 10);
			rest();
			assertEquals(1, log.count("listener boom"));
			assertEquals(1, log.count("snapshot boom"));
		}
		assertUnits("once", 10, 100);
		game.place(1, 100, false, 10, 60);
		game.fill(1, 10);
		rest();
		assertUnits("both sides", 20, 100);
		assertEquals(2, trades(c, 100).size());
	}

	/** An offer that can't be written because of an Error waits and is tried again, as after a full disk. */
	@Test
	public void anOfferIsTriedAgainAfterAnError() throws Exception
	{
		begin(602);
		login();
		game.place(0, 100, true, 10, 50);
		rest();
		AtomicBoolean failed = new AtomicBoolean();
		try (Logged log = new Logged())
		{
			AccountRuntime.failObserveForTest = t ->
			{
				if (t.getFilledQty() == 10) // the last one: no later one says the same again
				{
					once(failed, "write boom");
				}
				return false;
			};
			game.fill(0, 4);
			game.fill(0, 6);
			rest();
			assertEquals(1, log.count("write boom"));
		}
		assertUnits("nothing lost", 10, 100);
		assertEquals(1, trades(c, 100).size());
	}

	/** The upgrade that fails says so, its account records meanwhile, and the next file is upgraded. */
	@Test
	public void anUpgradeThatFailsWithAnErrorDoesntHoldItsAccount() throws Exception
	{
		String broken = seed(603, 5, "9801"), fine = seed(604, 5, "9802");
		AtomicBoolean failed = new AtomicBoolean();
		gameName = () ->
		{
			once(failed, "upgrade boom");
			return "osrs";
		};
		try (Logged log = new Logged())
		{
			CompletableFuture<Void> gate = new CompletableFuture<>();
			Client w = clientWith(r -> r.holdMigrationForTest(gate));
			w.rt.onLogin("9801", broken, now.get()); // its file goes first
			now.addAndGet(10_000);
			w.rt.observe("9801", trade("t1", true, 5, 500, now.get()), now.get(), now.get(), Quality.LIVE);
			gate.complete(null);
			awaitUpgraded(w, fine);
			assertEquals(MigrationStatus.State.FAILED, w.rt.statuses().get(broken + ".json").getState());
			await("its offers are recorded", () ->
			{
				settle();
				return !w.rt.buysOnTheWay("9801").isAll() && Long.valueOf(5).equals(filled(w.rt, "9801").get("t1"));
			});
			assertEquals(1, log.count("upgrade boom"));
		}
	}
}
