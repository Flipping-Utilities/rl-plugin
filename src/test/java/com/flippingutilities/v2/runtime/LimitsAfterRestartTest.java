package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.ingame.GeClient;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.V1LiveSnapshotAdapter;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * GE buy limits of an upgraded account come from what 2.0 recorded: its 1.x file is frozen at the upgrade, so after a
 * restart the 1.x copy lacks every later buy and showed the whole limit as free.
 */
public class LimitsAfterRestartTest extends MultiClientFixture
{
	static final int ITEM = 1333;
	/** An item 1.x never had in this file. */
	static final int NEW_ITEM = 30_000;
	static final long HOUR = 3_600_000L;
	static final long MINUTE = 60_000L;
	static final String HASH = "9001";

	/** The live snapshot's limit of an item, wired as the plugin does after a restart: 1.x loads the frozen file. */
	LimitInfo limit(Client c, String name, int itemId) throws Exception
	{
		c.rt.read(() -> null).join();
		AccountData v1 = V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve(name + ".json")), GSON);
		V1LiveSnapshotAdapter live = new V1LiveSnapshotAdapter("osrs", Runnable::run, now::get);
		live.setOverlay(new LedgerLiveOverlay(c.rt::snapshot, c.rt::upgradedHashOf, c.rt::recentBuys, id -> 70));
		live.setAccount(name, now.get(), () -> 0);
		live.updateLimits(GeClient.limits(v1, now.get()));
		return live.current().limit(itemId);
	}

	Client start(String name) throws Exception
	{
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(HASH, name, now.get());
		c.rt.read(() -> null).join();
		return c;
	}

	void quit(Client c)
	{
		c.rt.onLogout(HASH);
		c.rt.read(() -> null).join();
		close(c);
	}

	/** A running buy offer of 100, {@code filled} so far. */
	void fills(Client c, String id, int itemId, long filled)
	{
		TradeRecord t = TradeRecord.builder().id(id).itemId(itemId).buy(true).slot(2).offerPrice(100L).totalQty(100).filledQty(filled)
			.spent(filled * 100).state(TradeState.ACTIVE).createdAt(1_796_999_000_000L).updatedAt(now.get()).source("plugin").build();
		c.rt.observe(HASH, t, now.get(), now.get(), Quality.LIVE);
	}

	static void assertUsed(long used, long resetAt, LimitInfo l)
	{
		assertNotNull("no window", l);
		assertEquals(used, l.getUsed());
		assertEquals(Long.valueOf(resetAt), l.getResetAt());
	}

	@Test
	public void aBuyOfTheLastSessionStillCountsAfterARestart() throws Exception
	{
		String name = seed(201, 10, HASH);
		Client first = start(name);
		long bought = now.addAndGet(10_000);
		first.rt.observe(HASH, trade("limit-1", true, 40, 360_000, bought), bought, bought, Quality.LIVE);
		assertUsed(40, bought + 4 * HOUR, limit(first, name, ITEM));
		quit(first);

		now.addAndGet(HOUR);
		Client again = start(name);
		assertUsed(40, bought + 4 * HOUR, limit(again, name, ITEM));
		assertEquals(Integer.valueOf(30), limit(again, name, ITEM).remaining(now.get()));

		now.set(bought + 4 * HOUR);
		assertNull("the window ended", limit(again, name, ITEM));
	}

	/** Many snapshots of one offer, unsaved fills included, then the crash that leaves them in slots.json only. */
	@Test
	public void aRunningOfferCountsOnceBufferedJournaledAndRecovered() throws Exception
	{
		String name = seed(202, 10, HASH);
		Client first = start(name);
		assertNull(limit(first, name, NEW_ITEM));
		long bought = now.addAndGet(10_000);
		for (int filled = 5; filled <= 30; filled += 5)
		{
			fills(first, "run-1", NEW_ITEM, filled);
			assertUsed(filled, bought + 4 * HOUR, limit(first, name, NEW_ITEM));
			now.addAndGet(5 * MINUTE);
		}
		assertNull("still buffered", filled(first.rt, HASH).get("run-1"));
		crash(first);

		Client again = start(name);
		settle();
		assertEquals(Long.valueOf(30), filled(again.rt, HASH).get("run-1"));
		assertUsed(30, bought + 4 * HOUR, limit(again, name, NEW_ITEM));

		// it goes on after the restart
		fills(again, "run-1", NEW_ITEM, 33);
		assertUsed(33, bought + 4 * HOUR, limit(again, name, NEW_ITEM));
		again.rt.onLogout(HASH);
		assertUsed(33, bought + 4 * HOUR, limit(again, name, NEW_ITEM));
	}

	@Test
	public void anOfferRunningOverTheResetCountsOnlyItsNewUnits() throws Exception
	{
		String name = seed(203, 10, HASH);
		Client c = start(name);
		long bought = now.addAndGet(10_000);
		fills(c, "over-1", NEW_ITEM, 60);
		now.set(bought + 4 * HOUR - 2 * MINUTE);
		fills(c, "over-1", NEW_ITEM, 70);
		now.set(bought + 4 * HOUR + 3 * MINUTE);
		fills(c, "over-1", NEW_ITEM, 75);
		assertUsed(5, now.get() + 4 * HOUR, limit(c, name, NEW_ITEM));
		// journaled as one fill record of 15 units over the reset: the times seen here stay
		c.rt.onLogout(HASH);
		assertUsed(5, now.get() + 4 * HOUR, limit(c, name, NEW_ITEM));
	}

	/** Filled on mobile while logged out: some time since the logout, so it counts as just bought. */
	@Test
	public void unitsBoughtWhileLoggedOutCountAsUsed() throws Exception
	{
		String name = seed(204, 10, HASH);
		Client first = start(name);
		now.addAndGet(10_000);
		fills(first, "away-1", NEW_ITEM, 5);
		quit(first);

		now.addAndGet(9 * HOUR);
		Client again = start(name);
		assertNull("the first window is over", limit(again, name, NEW_ITEM));
		TradeRecord t = TradeRecord.builder().id("away-1").itemId(NEW_ITEM).buy(true).slot(2).offerPrice(100L).totalQty(100)
			.filledQty(100).spent(10_000).state(TradeState.COMPLETE).createdAt(1_796_999_000_000L).updatedAt(now.get()).source("plugin").build();
		again.rt.observe(HASH, t, 0, now.get(), Quality.OFFLINE);
		assertUsed(95, now.get() + 4 * HOUR, limit(again, name, NEW_ITEM));
	}

	/** The account moves from the client that writes the profile to one that follows, and back. */
	@Test
	public void anotherClientSeesWhatTheFirstOneBought() throws Exception
	{
		String name = seed(205, 10, HASH);
		Client writer = start(name);
		long bought = now.addAndGet(10_000);
		fills(writer, "two-1", NEW_ITEM, 20);
		writer.rt.onLogout(HASH);
		writer.rt.read(() -> null).join();
		settle();

		Client follower = start(name);
		settle();
		assertUsed(20, bought + 4 * HOUR, limit(follower, name, NEW_ITEM));
		now.addAndGet(MINUTE);
		fills(follower, "two-1", NEW_ITEM, 50);
		assertUsed(50, bought + 4 * HOUR, limit(follower, name, NEW_ITEM));
		follower.rt.onLogout(HASH);
		follower.rt.read(() -> null).join();
		settle();
		assertUsed("journaled by the writer, followed here", 50, bought + 4 * HOUR, limit(follower, name, NEW_ITEM));

		writer.rt.onLogin(HASH, name, now.get());
		assertUsed(50, bought + 4 * HOUR, limit(writer, name, NEW_ITEM));
		writer.rt.onLogout(HASH);

		// the writer closes: the other client takes over writing, and has every buy
		close(writer);
		settle();
		follower.rt.onLogin(HASH, name, now.get());
		assertUsed(50, bought + 4 * HOUR, limit(follower, name, NEW_ITEM));
	}

	static void assertUsed(String why, long used, long resetAt, LimitInfo l)
	{
		assertNotNull(why, l);
		assertEquals(why, used, l.getUsed());
		assertEquals(why, Long.valueOf(resetAt), l.getResetAt());
	}
}
