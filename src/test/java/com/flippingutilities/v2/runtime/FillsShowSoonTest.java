package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.model.FillRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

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

	private boolean cantSave()
	{
		return c.rt.notices().stream().anyMatch(n -> n.getAccountHash().equals(A) && n.getKind() == V2Runtime.Notice.Kind.WRITE_FAILING);
	}

	/** Nothing can be written in the account's files, as when something else holds them. */
	private void writable(boolean yes) throws Exception
	{
		try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(root.resolve("accounts").resolve(A)))
		{
			for (java.nio.file.Path p : (Iterable<java.nio.file.Path>) all.filter(p -> p.toString().endsWith(".jsonl"))::iterator)
			{
				assertTrue(p.toFile().setWritable(yes));
			}
		}
	}

	/** "Couldn't be saved" comes when what an order filled can't be recorded, stays while it can't, and goes once it is. */
	@Test
	public void whatCantBeSavedIsSaidUntilItIs() throws Exception
	{
		begin(703);
		login();
		game.place(0, ITEM, true, 1000, 50);
		pass(2);
		assertFalse(cantSave());
		writable(false);
		try
		{
			org.junit.Assume.assumeFalse("root writes read-only files", java.nio.file.Files.isWritable(file()));
			game.fill(0, 40);
			pass(11);
			assertTrue("said", cantSave());
			assertUnits("not recorded", 0, ITEM);
			c.rt.tickNow().join();
			assertTrue("the minute's save of the session isn't the order's", cantSave());
			pass(70);
			assertTrue("tried again", cantSave());
		}
		finally
		{
			writable(true);
		}
		pass(61);
		assertUnits("recorded", 40, ITEM);
		assertFalse("gone", cantSave());
	}

	private java.nio.file.Path file() throws Exception
	{
		try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(root.resolve("accounts").resolve(A)))
		{
			return all.filter(p -> p.toString().endsWith(".jsonl")).findFirst().get();
		}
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
