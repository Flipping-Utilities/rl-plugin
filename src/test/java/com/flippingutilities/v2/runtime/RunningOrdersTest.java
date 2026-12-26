package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** What an order that is recorded while it runs becomes, whatever happens to it then. */
public class RunningOrdersTest extends RecordingFixture
{
	private static final int ITEM = 100;

	private void pass(int seconds) throws Exception
	{
		for (int i = 0; i < seconds; i++)
		{
			now.addAndGet(1000);
			for (Client x : live())
			{
				x.rt.syncNow().join();
			}
		}
	}

	private void all(java.util.function.Consumer<LedgerRecord> to)
	{
		Client w = writer();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e -> to.accept(e.getRecord()));
			return null;
		}).join();
	}

	private List<FillRecord> fills(int item)
	{
		Map<String, FillRecord> out = new LinkedHashMap<>();
		all(r ->
		{
			if (r instanceof FillRecord && ((FillRecord) r).getItemId() == item)
			{
				out.putIfAbsent(((FillRecord) r).ref(), (FillRecord) r);
			}
		});
		return new ArrayList<>(out.values());
	}

	private PeriodTotals.Row totals()
	{
		return writer().rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal();
	}

	/** 40 recorded early, 5 more buffered. */
	private void early() throws Exception
	{
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 40);
		pass(11);
		assertUnits("recorded early", 40, ITEM);
		game.fill(0, 5);
		c.rt.read(() -> null).join();
		assertUnits("buffered", 40, ITEM);
	}

	private void assertOrders(String what, int orders, long units) throws Exception
	{
		assertUnits(what, units, ITEM);
		assertEquals(what + lines(writer(), ITEM), orders, trades(writer(), ITEM).size());
		assertEquals(what + ", spent", units * 50, fills(ITEM).stream().mapToLong(FillRecord::getSpent).sum());
		LedgerPosition p = writer().rt.snapshot().position(A, ITEM);
		assertEquals(what + ", held", units, p == null ? 0 : p.getHeldQty());
		assertEquals(what + ", cost", units * 50, p == null ? 0 : p.getCostTotal());
	}

	@Test
	public void cancelledThenTheSameAgainInItsSlot() throws Exception
	{
		begin(801);
		login();
		early();
		game.cancel(0);
		game.collect(0);
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 40);
		pass(11);
		assertOrders("two", 2, 85);
		game.hop();
		pass(2);
		game.fill(0, 7);
		pass(70);
		assertOrders("after a hop", 2, 92);
		logout();
		game.fill(0, 8);
		game.cancel(0);
		login();
		assertOrders("ended while logged out", 2, 100);
		game.collect(0);
		rest();
		logout();
		assertOrders("collected", 2, 100);
	}

	/** Nobody saw the first one end; the same offer runs in its slot at the next login. */
	@Test
	public void replacedByTheSameWhileLoggedOut() throws Exception
	{
		begin(802);
		login();
		early();
		logout();
		now.addAndGet(3_600_000);
		game.slots[0] = null;
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 12);
		login();
		pass(15);
		assertOrders("two", 2, 57);
	}

	@Test
	public void crashThenItEndedMeanwhile() throws Exception
	{
		begin(803);
		login();
		early();
		crash(c);
		game.close();
		now.addAndGet(600_000);
		game.fill(0, 955);
		c = client();
		plugIn(c);
		login();
		pass(5);
		assertOrders("complete", 1, 1000);
		crash(c);
		game.close();
		c = client();
		plugIn(c);
		login();
		logout();
		assertOrders("shown again", 1, 1000);
	}

	/** The client that plays isn't the one that writes the journal: its lines go through the inbox. */
	@Test
	public void aSecondClientPlays() throws Exception
	{
		begin(804);
		Client writer = c;
		c = client();
		plugIn(c);
		assertTrue(writer.rt.isWriter());
		login();
		game.place(0, ITEM, true, 1000, 50);
		game.fill(0, 40);
		pass(12);
		settle();
		assertUnits("through the inbox", 40, ITEM);
		game.fill(0, 5);
		c.rt.read(() -> null).join();
		crash(writer);
		pass(62);
		settle();
		assertTrue(c.rt.isWriter());
		assertOrders("the writer crashed", 1, 45);
		game.fill(0, 10);
		c.rt.read(() -> null).join();
		crash(c);
		game.close();
		c = client();
		plugIn(c);
		login();
		assertOrders("both crashed", 1, 55);
	}

	@Test
	public void rebuiltWhileItRuns() throws Exception
	{
		begin(805);
		login();
		early();
		assertTrue(c.rt.rebuild(A, com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join());
		settle();
		game.fill(0, 5);
		pass(310);
		assertOrders("rebuilt", 1, 50);
		game.fill(0, 950);
		pass(2);
		assertOrders("ended", 1, 1000);
	}

	/** A backup from between two of its records, restored while it runs. */
	@Test
	public void restoredWhileItRuns() throws Exception
	{
		begin(806);
		login();
		early();
		Filepath file = Filepath.Unchecked.getRooted(root).joinSegment("mine.jsonl");
		c.rt.backupTo(A, file).join();
		pass(70);
		assertOrders("before", 1, 45);
		game.fill(0, 15);
		pass(1);
		c.rt.restoreFrom(A, file).join();
		settle();
		pass(400);
		game.fill(0, 10);
		pass(1);
		logout();
		assertOrders("restored", 1, 70);
	}

	@Test
	public void deletedAndBroughtBackWhileItRuns() throws Exception
	{
		begin(807);
		login();
		early();
		logout();
		String key = c.rt.deleteAccount(A, false).join();
		settle();
		game.fill(0, 5);
		now.addAndGet(60_000);
		c.rt.bringBack(key).join();
		settle();
		login();
		game.fill(0, 5);
		pass(1300);
		assertOrders("brought back", 1, 55);
	}

	private void decide(DecisionOp op, String id, String trade)
	{
		c.rt.engine().applyAll(A, Collections.singletonList(DecisionRecord.builder().id(id).account(A).type(DecisionType.EDIT).op(op)
			.tradeId(trade).madeAt(now.get()).origin(Origin.USER).build()), ITEM).join();
	}

	/** The user deletes the running order in its history; more fills later. */
	@Test
	public void theOrderIsDeletedWhileItRuns() throws Exception
	{
		begin(808);
		login();
		early();
		String id = trades(c, ITEM).get(0).getId();
		decide(DecisionOp.DELETE_TRADE, "del", id);
		game.fill(0, 10);
		pass(70);
		assertUnits("still recorded", 55, ITEM);
		LedgerPosition p = c.rt.snapshot().position(A, ITEM);
		assertEquals("deleted", 0, p == null ? 0 : p.getHeldQty());
		decide(DecisionOp.INCLUDE_TRADE, "inc", id);
		assertOrders("back", 1, 55);
	}

	/** It is deleted in 1.x, which is in the trade itself. The order goes on, in front of the client or not: it stays deleted. */
	@Test
	public void theOrderIsDeletedElsewhereWhileItRuns() throws Exception
	{
		deletedElsewhere(true, "a rebuild");
	}

	/** Also on the site, and whatever comes before its next units. */
	@Test
	@Category(SlowTests.class)
	public void theOrderIsDeletedElsewhereWhileItRunsInEveryWay() throws Exception
	{
		for (boolean in1x : new boolean[]{false, true})
		{
			for (String then : new String[]{"nothing", "a new login", "a rebuild", "a rebuild while logged out", "a restart"})
			{
				deletedElsewhere(in1x, then);
				tearDownClients();
				clients.clear();
				setUpClients();
			}
		}
	}

	private void deletedElsewhere(boolean in1x, String then) throws Exception
	{
		begin(809 + then.length());
		if (in1x)
		{
			deletedIn1x();
		}
		else
		{
			login();
			early();
			TradeRecord t = trades(c, ITEM).get(0);
			c.rt.engine().append(A, Collections.<LedgerRecord>singletonList(t.toBuilder().deleted(true).modifiedAt(now.get()).build())).join();
		}
		boolean out = then.endsWith("logged out");
		if (out)
		{
			logout();
		}
		if (then.startsWith("a rebuild"))
		{
			assertTrue(c.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			settle();
		}
		else if (then.equals("a new login"))
		{
			logout();
			game.fill(0, 5);
			login();
		}
		else if (then.equals("a restart"))
		{
			crash(c);
			game.close();
			c = client();
			plugIn(c);
			login();
		}
		if (out)
		{
			game.fill(0, 5);
			login();
		}
		game.fill(0, 10);
		pass(70);
		game.fill(0, 1000 - (int) game.slots[0].filled);
		pass(70);
		logout();
		String what = (in1x ? "in 1.x, then " : "on the site, then ") + then;
		LedgerPosition p = c.rt.snapshot().position(A, ITEM);
		assertEquals(what, 0, p == null ? 0 : p.getHeldQty());
		assertEquals(what, 1, trades(c, ITEM).size());
		// it can be brought back from the item's page, with all it got
		TradeEdits edits = new TradeEdits(() -> c.rt, () -> java.time.ZoneOffset.UTC);
		String id = trades(c, ITEM).get(0).getId();
		assertEquals(what, Collections.singletonList(TradeEdits.DELETED + A + ":" + id), edits.read(A, ITEM).rows().stream().map(r -> r.key)
			.collect(java.util.stream.Collectors.toList()));
		assertTrue(what, edits.bringBack(ITEM, TradeEdits.DELETED + A + ":" + id).isOk());
		settle();
		assertEquals(what, 1000, c.rt.snapshot().position(A, ITEM).getHeldQty());
	}

	/** An order that started in 1.x and went on here is deleted in 1.x, and the player says yes to that here. */
	private void deletedIn1x() throws Exception
	{
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		GameSim.Order o = new GameSim.Order(ITEM, true, 1000, 50);
		x.changed(0, o, now.addAndGet(600), false);
		o.filled = 40;
		o.spent = 2000;
		x.changed(0, o, now.addAndGet(600), false);
		x.logout();
		game.slots[0] = o;
		game.orders.add(o);
		c.rt.checkV1Soon();
		settle();
		login();
		game.fill(0, 5);
		pass(70);
		x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(name);
		x.delete(x.loaded.get(name).getTrades().get(0).getHistory().getCompressedOfferEvents().get(0).getUuid());
		x.logout();
		c.rt.checkV1Soon();
		settle();
		assertEquals(1, c.rt.pendingDeletions(A).join().getTrades().size());
		c.rt.resolvePendingDeletions(A, true).join();
	}

	// ------------------------------------------------------------------ results

	private int results;
	private int voids;

	/** What each sell order came to: units, proceeds, tax, cost, profit. */
	private Map<String, long[]> sales()
	{
		Map<String, TransactionRecord> live = new TreeMap<>();
		int[] n = new int[2];
		all(r ->
		{
			if (r instanceof TransactionRecord)
			{
				live.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
				n[0]++;
			}
			else if (r instanceof VoidRecord)
			{
				live.remove(((VoidRecord) r).getTransactionId());
				n[1]++;
			}
		});
		results = n[0];
		voids = n[1];
		Map<String, long[]> out = new TreeMap<>();
		for (TransactionRecord x : live.values())
		{
			for (Leg l : x.getOutputs())
			{
				long[] v = out.computeIfAbsent(Refs.id(l.getRef()), k -> new long[5]);
				v[0] += l.qty();
				v[1] += x.getProceeds();
				v[2] += x.getTax();
				v[3] += x.getCost();
				v[4] += x.getProfit();
			}
		}
		return out;
	}

	private void playedOut(long seed) throws Exception
	{
		Random rnd = new Random(seed);
		long[] held = new long[3];
		for (int step = 0; step < 700; step++)
		{
			int s = rnd.nextInt(8);
			GameSim.Order o = game.slots[s];
			if (o == null)
			{
				int i = rnd.nextInt(3);
				boolean sell = held[i] > 0 && rnd.nextInt(3) > 0;
				int q = sell ? (int) (rnd.nextBoolean() ? held[i] : 1 + rnd.nextInt((int) held[i])) : 20 + rnd.nextInt(400);
				game.place(s, 5000 + i, !sell, q, sell ? 1010 + rnd.nextInt(300) : 1000 - rnd.nextInt(60));
				held[i] -= sell ? q : 0;
			}
			else if (!o.active())
			{
				game.collect(s);
			}
			else
			{
				int was = o.filled;
				int each = o.buy ? o.price - rnd.nextInt(3) : o.price + rnd.nextInt(3);
				game.fill(s, 1 + rnd.nextInt(rnd.nextInt(4) == 0 ? o.total : 1 + o.total / 8), each);
				// (collected from the running order, and offered)
				held[o.item - 5000] += o.buy ? o.filled - was : 0;
			}
			pass(rnd.nextInt(5) == 0 ? 30 + rnd.nextInt(120) : rnd.nextInt(12));
		}
		for (int s = 0; s < 8; s++)
		{
			GameSim.Order o = game.slots[s];
			if (o == null)
			{
				continue;
			}
			if (o.active())
			{
				held[o.item - 5000] += o.buy ? o.total - o.filled : 0;
				game.fill(s, o.total);
				pass(1);
			}
			game.collect(s);
		}
		for (int i = 0; i < 3; i++)
		{
			if (held[i] > 1)
			{
				game.place(i, 5000 + i, false, (int) held[i], 1100);
				game.fill(i, (int) held[i] / 2);
				pass(400);
				game.fill(i, (int) held[i]);
				game.collect(i);
			}
			else if (held[i] > 0)
			{
				game.place(i, 5000 + i, false, 1, 1100);
				game.fill(i, 1);
				game.collect(i);
			}
		}
		rest();
	}

	/**
	 * Random orders of three items, bought and sold at once, some for hours. Every unit is sold in the end: what each sale came to
	 * has to add up to what was sold, less what was bought, less the tax; and each sell order is one flip.
	 */
	@Test
	public void whatIsMadeAddsUp() throws Exception
	{
		for (long seed = 1; seed <= 6; seed++)
		{
			tearDownClients();
			clients.clear();
			v1Seen.clear();
			setUpClients();
			begin(900 + seed);
			login();
			PeriodTotals.Row before = totals();
			Set<String> others = sales().keySet();
			playedOut(seed);
			long in = 0, out = 0, units = 0;
			int sold = 0;
			for (GameSim.Order o : game.orders)
			{
				in += o.buy ? o.spent : 0;
				out += o.buy ? 0 : o.spent;
				units += o.buy ? 0 : o.filled;
				sold += o.buy ? 0 : 1;
			}
			Map<String, long[]> sales = sales();
			sales.keySet().removeAll(new HashSet<>(others));
			long[] sum = new long[5];
			sales.values().forEach(v ->
			{
				for (int i = 0; i < 5; i++)
				{
					sum[i] += v[i];
				}
			});
			PeriodTotals.Row t = totals();
			String said = "seed " + seed + ": orders " + game.orders.size() + ", sales " + sold + ", flips " + (t.flips() - before.flips()) + ", results " + results
				+ ", voids " + voids + ", fills " + (fills(5000).size() + fills(5001).size() + fills(5002).size()) + ", units " + sum[0] + " of " + units
				+ ", tax " + sum[2] + " (2% is " + out / 50 + "), profit " + sum[4];
			assertEquals(said, units, sum[0]);
			assertEquals(said, out, sum[1]);
			assertEquals(said, in, sum[3]);
			assertEquals(said, out - in - sum[2], sum[4]);
			assertEquals(said, sum[4], t.getProfit() - before.getProfit());
			assertEquals(said, sold, t.flips() - before.flips());
		}
	}

	/** The number of flips of a month doesn't change when the month is over. */
	@Test
	public void theFlipsOfAnOldMonth() throws Exception
	{
		begin(809);
		login();
		long before = totals().flips();
		for (int i = 0; i < 10; i++)
		{
			game.place(0, ITEM + i, true, 100, 1000);
			game.fill(0, 100);
			game.collect(0);
			game.place(0, ITEM + i, false, 100, 1100);
			for (int k = 0; k < 20; k++)
			{
				game.fill(0, 5);
				pass(120);
			}
			game.collect(0);
		}
		rest();
		long then = totals().flips() - before;
		logout();
		close(c);
		now.addAndGet(100L * 86_400_000);
		c = client();
		c.rt.ready().join();
		c.rt.read(() -> null).join();
		long later = totals().flips() - before;
		assertEquals(10, then);
		assertEquals(10, later);
	}
}
