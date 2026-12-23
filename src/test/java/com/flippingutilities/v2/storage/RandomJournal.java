package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordGen;
import com.flippingutilities.v2.model.Schema;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.UUID;

/**
 * Journal lines of a made-up player, for tests of anything that stores or reads them: orders in several steps with their
 * fills and the transactions settling them (as the runtime journals them, a 1.x conversion does, and sync pulls them),
 * mixed with records of every kind with odd values, unknown kinds and lines that aren't records at all.
 */
public final class RandomJournal
{
	private static final String ACCOUNT = "1234567890123456789";
	private static final String[] JUNK = {"", " ", "{", "null", "{\"k\":\"t\",\"i\":\"cut", "{\"k\":\"f\"}", "[1,2]", "\u0001\u0001",
		"été 日本語 😀", "{\"k\":\"zz\",\"q\":[1,{\"a\":\"é\"}],\"i\":\"7f1c2d3e-0000-4000-8000-000000000001\"}",
		"{\"q\":1,\"k\":\"new\"}", "7f1c2d3e-0000-4000-8000-000000000001", "\r"};

	private static final class Order
	{
		TradeRecord trade;
		int fills;
		long filledQty;
		long filledSpent;
	}

	private static final class Lot
	{
		FillRecord fill;
		long used;
		long left()
		{
			return fill.getQty() - used;
		}
	}

	private final Random random;
	private final RecordGen gen;
	private final boolean ordinary;
	private final List<Order> open = new ArrayList<>();
	private final List<Lot> bought = new ArrayList<>();
	private final List<String> settled = new ArrayList<>();
	private final Class<?>[] kinds = RecordGen.recordClasses().toArray(new Class<?>[0]);

	/** @param ordinary only what the plugin itself journals: no odd values, no junk */
	public RandomJournal(Random random, boolean ordinary)
	{
		this.random = random;
		this.gen = RecordGen.random(random);
		this.ordinary = ordinary;
	}

	private String id()
	{
		byte[] b = new byte[16];
		random.nextBytes(b);
		return UUID.nameUUIDFromBytes(b).toString();
	}

	/** The next lines, arriving around {@code at}. Never empty; none holds a newline. */
	public List<String> next(long at)
	{
		List<String> out = new ArrayList<>();
		int what = random.nextInt(100);
		if (!ordinary && what < 6)
		{
			LedgerRecord r = gen.build(kinds[random.nextInt(kinds.length)]);
			if (r instanceof HeaderRecord)
			{
				r = ((HeaderRecord) r).toBuilder().version(Schema.VERSION).build(); // a newer one makes the store read-only
			}
			int[] items = random.nextInt(3) == 0 ? new int[]{random.nextInt(9) - 4, random.nextInt(), 560} : null;
			if (items == null && JournalLines.derivedItems(r).length == 0)
			{
				items = new int[]{item()}; // the engine always names them: finding them depends on what was read before
			}
			out.add(JournalLines.encode(r, at, items, random.nextInt(4) == 0));
		}
		else if (!ordinary && what < 8)
		{
			out.add(JUNK[random.nextInt(JUNK.length)]);
		}
		else if (what < 30 && !bought.isEmpty())
		{
			sell(at, out);
		}
		else if (what < 33 && !settled.isEmpty())
		{
			add(out, VoidRecord.builder().transactionId(settled.remove(random.nextInt(settled.size()))).at(at).reason("rematch").build(), at, new int[]{item()});
		}
		else if (what < 60 && !open.isEmpty())
		{
			step(open.get(random.nextInt(open.size())), at, out);
		}
		else
		{
			place(at, out);
		}
		return out;
	}

	private int item()
	{
		return 550 + (int) (Math.pow(random.nextDouble(), 3) * 40);
	}

	private void add(List<String> out, LedgerRecord r, long arrivedAt, int[] items)
	{
		out.add(JournalLines.encode(r, arrivedAt, items, remote));
	}

	/** Whether the order being written was pulled by sync. */
	private boolean remote;

	private void place(long at, List<String> out)
	{
		remote = random.nextInt(5) == 0;
		Order o = new Order();
		int item = item();
		TradeRecord.TradeRecordBuilder b = TradeRecord.builder().id(id()).itemId(item).buy(random.nextInt(3) > 0)
			.totalQty(1 + random.nextInt(random.nextBoolean() ? 3 : 10_000)).createdAt(at).updatedAt(at).state(TradeState.ACTIVE);
		if (random.nextInt(4) > 0)
		{
			b.slot(random.nextInt(8)).offerPrice(price(item)).source("plugin");
		}
		if (random.nextBoolean())
		{
			b.account(ACCOUNT);
		}
		if (random.nextInt(10) == 0)
		{
			b.extra("{\"est\":1}").source("import");
		}
		o.trade = b.build();
		if (random.nextInt(3) == 0)
		{
			// journaled when placed; else only once something filled
			add(out, o.trade, at, null);
		}
		open.add(o);
		if (random.nextInt(3) == 0)
		{
			step(o, at + random.nextInt(60_000), out);
		}
	}

	private long price(int item)
	{
		return (long) Math.exp((item % 17) + 3) + random.nextInt(5);
	}

	/** Some units fill, or the order ends. */
	private void step(Order o, long at, List<String> out)
	{
		TradeRecord t = o.trade;
		long left = t.getTotalQty() - t.getFilledQty();
		boolean cancel = random.nextInt(6) == 0;
		long more = cancel ? 0 : random.nextInt(3) == 0 ? left : 1 + (long) (random.nextDouble() * (left - 1));
		long filled = t.getFilledQty() + more;
		at = Math.max(at, t.getUpdatedAt());
		t = t.toBuilder().filledQty(filled).spent(t.getSpent() + more * price(t.getItemId())).updatedAt(at)
			.ticksToFirstFill(t.getFilledQty() == 0 && more > 0 && random.nextBoolean() ? Integer.valueOf(random.nextInt(50))
				: t.getTicksToFirstFill())
			.excluded(random.nextInt(50) == 0)
			.state(cancel ? TradeState.CANCELLED : filled == t.getTotalQty() ? TradeState.COMPLETE : TradeState.ACTIVE).build();
		o.trade = t;
		if (t.getState() != TradeState.ACTIVE)
		{
			open.remove(o);
		}
		long arrivedAt = random.nextInt(4) == 0 ? at + random.nextInt(100_000) : at;
		add(out, t, arrivedAt, null);
		if (more == 0)
		{
			return;
		}
		FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(o.fills++).account(t.getAccount()).itemId(t.getItemId())
			.buy(t.isBuy()).qty(filled - o.filledQty).spent(t.getSpent() - o.filledSpent)
			.atMin(o.fills == 1 && random.nextBoolean() ? t.getCreatedAt() : at - random.nextInt(1000)).atMax(at)
			.quality(t.getExtra() != null ? Quality.LEGACY : random.nextInt(10) == 0 ? Quality.OFFLINE : Quality.LIVE)
			.extra(t.getExtra()).build();
		o.filledQty = filled;
		o.filledSpent = t.getSpent();
		add(out, f, arrivedAt, null);
		if (t.isBuy())
		{
			Lot l = new Lot();
			l.fill = f;
			bought.add(l);
		}
	}

	/** A sale of what a few lots of an item hold, and its transaction. */
	private void sell(long at, List<String> out)
	{
		remote = random.nextInt(5) == 0;
		int item = bought.get(random.nextInt(bought.size())).fill.getItemId();
		TransactionRecord.TransactionRecordBuilder x = TransactionRecord.builder().id((random.nextInt(4) == 0 ? "lg-" : "") + id());
		long qty = 0;
		long cost = 0;
		long opened = Long.MAX_VALUE;
		for (Lot l : new ArrayList<>(bought))
		{
			if (l.fill.getItemId() != item || random.nextInt(4) == 0)
			{
				continue;
			}
			long n = random.nextInt(3) == 0 ? 1 + (long) (random.nextDouble() * (l.left() - 1)) : l.left();
			x.input(new Leg(l.fill.ref(), l.used, l.used + n));
			cost += Shares.share(l.fill.getSpent(), l.used, l.used + n, l.fill.getQty());
			opened = Math.min(opened, l.fill.getAtMin());
			l.used += n;
			qty += n;
			if (l.left() == 0)
			{
				bought.remove(l);
			}
		}
		if (qty == 0)
		{
			place(at, out);
			return;
		}
		x.type(TxKind.FLIP).method(random.nextInt(4) == 0 ? Method.LEGACY : Method.V2).openedAt(opened).closedAt(at)
			.provenance(random.nextInt(5) == 0 ? "decision:rd-" + id() : "fifo@1").cost(cost);
		if (random.nextInt(8) == 0)
		{
			x.type(TxKind.WRITEOFF).writeoffMode(WriteoffMode.CLOSE).reason("older-than-90").pool(Pool.PERSONAL).proceeds(0L).profit(0L);
		}
		else
		{
			TradeRecord t = TradeRecord.builder().id(id()).itemId(item).buy(false).slot(1).totalQty(qty).filledQty(qty)
				.spent(qty * (price(item) + 1)).state(TradeState.COMPLETE).createdAt(at - 5000).updatedAt(at).source("plugin").build();
			FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(0).itemId(item).buy(false).qty(qty).spent(t.getSpent())
				.atMin(at - 100).atMax(at).quality(Quality.LIVE).build();
			add(out, t, at, null);
			add(out, f, at, null);
			x.output(new Leg(f.ref(), 0, qty)).proceeds(t.getSpent()).tax(f.tax()).profit(t.getSpent() - f.tax() - cost);
		}
		if (random.nextInt(3) > 0)
		{
			x.createdAt(at + random.nextInt(100));
		}
		if (random.nextInt(10) == 0 && !settled.isEmpty())
		{
			x.supersedes(settled.get(0));
		}
		TransactionRecord r = x.build();
		settled.add(r.getId());
		add(out, r, at + random.nextInt(200), random.nextInt(12) == 0 ? new int[]{item, 5} : new int[]{item});
	}
}
