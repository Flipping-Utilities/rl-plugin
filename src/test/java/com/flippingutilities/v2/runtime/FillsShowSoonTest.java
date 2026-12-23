package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.model.FillRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/** What a running order has filled is held, and counted, seconds later: the player doesn't wait for the order to end. */
public class FillsShowSoonTest extends RecordingFixture
{
	private static final int ITEM = 100;

	/** So many seconds pass in the game, with the client's ticks. */
	private void pass(int seconds) throws Exception
	{
		for (int i = 0; i < seconds; i++)
		{
			now.addAndGet(1000);
			c.rt.syncNow().join();
		}
	}

	private long made()
	{
		return c.rt.engine().totals(now.get() - 3_600_000, now.get() + 1, Collections.singleton(A)).join().getTotal().getProfit();
	}

	@Test
	public void aRunningOrdersUnitsAreHeldAndSold() throws Exception
	{
		begin(701);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 40);
		c.rt.read(() -> null).join();
		assertNull("it waits for the fills that follow", c.rt.snapshot().position(A, ITEM));
		game.fill(0, 60);
		pass(11);
		LedgerPosition p = c.rt.snapshot().position(A, ITEM);
		assertEquals(100, p.getHeldQty());
		assertEquals(5_000, p.getCostTotal());
		long before = made();
		game.place(1, ITEM, false, 100, 60);
		game.fill(1, 30);
		pass(11);
		assertEquals("a part-filled sale counts", before + 30 * (59 - 50), made());
		assertEquals(70, c.rt.snapshot().position(A, ITEM).getHeldQty());
		assertEquals("lines: " + fills(), 2, fills().size());
	}

	/** Crashed between two of them: the next session has each unit once, the time of its fill included. */
	@Test
	public void aCrashBetweenTwoLines() throws Exception
	{
		begin(702);
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 40);
		pass(11);
		game.fill(0, 5);
		c.rt.read(() -> null).join();
		assertUnits("the second waits a minute", 40, ITEM);
		long at = now.get();
		crash(c);
		game.close();
		now.addAndGet(600_000);
		c = client();
		plugIn(c);
		login();
		assertUnits("once", 45, ITEM);
		assertEquals("lines: " + fills(), 2, fills().size());
		assertEquals(at, fills().get(1).getAtMax(), 2_000);
		assertEquals(1, trades(c, ITEM).size());
	}

	private List<FillRecord> fills()
	{
		List<FillRecord> out = new ArrayList<>();
		c.rt.read(() ->
		{
			c.rt.profile().account(A).loadItem(ITEM, e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					out.add((FillRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return out;
	}
}
