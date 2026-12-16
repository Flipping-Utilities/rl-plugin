package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.io.IOException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Synthetic account histories shaped like the real files (no real data is committed). The order count per item
 * follows the measured rank curve of the largest real account (2,069 items, 179,429 orders, top item 5,793, median
 * item 4), spread over three years; one trade + one fill per order. Written through the engine with a reopen every
 * month (a user logging in and out), so the journal, item tags and derived state are the engine's own.
 */
final class SyntheticHistory
{
	static final long START = 1704067200000L; // 2024-01-01
	static final long END = START + 3L * 365 * Ledger.DAY_MS;

	/** Measured rank → orders points of the largest real account (log-log interpolated). */
	private static final double[][] NOVITAS_CURVE = {{1, 5793}, {10, 3932}, {50, 800}, {100, 300}, {500, 15}, {1000, 4},
		{2069, 1}};

	private SyntheticHistory()
	{
	}

	static final class Result
	{
		String account;
		int items;
		int orders;
		int topItem;
		int topItemOrders;
		String topItemFirstBuy;
		long lastTime;
		long writeMillis;
		long hotCommands;
		long componentBuilds;
	}

	/** Orders per item for {@code items} items scaled to {@code total} orders, largest first. */
	static int[] curve(int items, int total)
	{
		double[] w = new double[items];
		double sum = 0;
		for (int r = 1; r <= items; r++)
		{
			double x = 1 + (r - 1) * (2068.0 / Math.max(1, items - 1));
			w[r - 1] = interp(x);
			sum += w[r - 1];
		}
		int[] out = new int[items];
		for (int i = 0; i < items; i++)
		{
			out[i] = Math.max(1, (int) Math.round(w[i] * total / sum));
		}
		return out;
	}

	private static double interp(double x)
	{
		for (int i = 1; i < NOVITAS_CURVE.length; i++)
		{
			if (x <= NOVITAS_CURVE[i][0])
			{
				double x0 = Math.log(NOVITAS_CURVE[i - 1][0]), x1 = Math.log(NOVITAS_CURVE[i][0]);
				double y0 = Math.log(NOVITAS_CURVE[i - 1][1]), y1 = Math.log(NOVITAS_CURVE[i][1]);
				return Math.exp(y0 + (Math.log(x) - x0) * (y1 - y0) / (x1 - x0));
			}
		}
		return 1;
	}

	/**
	 * Generates and journals a history. Orders are kept as primitive columns until their day is fed, so generating a
	 * large account costs little more than the engine itself.
	 */
	static Result write(LedgerStore store, String account, int items, int totalOrders, long seed, IdSource ids)
		throws IOException
	{
		Random rnd = new Random(seed);
		int[] perItem = curve(items, totalOrders);
		int n = Arrays.stream(perItem).sum();
		long[] time = new long[n];
		int[] item = new int[n];
		boolean[] buy = new boolean[n];
		long[] qty = new long[n];
		long[] spent = new long[n];
		int k = 0;
		Result res = new Result();
		res.account = account;
		res.items = items;
		res.orders = n;
		for (int r = 0; r < items; r++)
		{
			int id = 2000 + r * 7;
			long[] ts = new long[perItem[r]];
			for (int i = 0; i < ts.length; i++)
			{
				ts[i] = START + (long) (rnd.nextDouble() * (END - START));
			}
			Arrays.sort(ts);
			double base = Math.exp(Math.log(50) + rnd.nextDouble() * (Math.log(50_000_000) - Math.log(50)));
			long maxQ = Math.max(1, Math.min(r < 50 ? 5000 : 300, (long) (2_000_000_000L / base / 20)));
			long held = 0;
			for (long t : ts)
			{
				long unit = Math.max(1, (long) (base * (0.97 + rnd.nextDouble() * 0.06)));
				boolean b;
				long q;
				if (held == 0 && rnd.nextInt(100) != 0)
				{
					b = true;
				}
				else
				{
					b = rnd.nextBoolean();
				}
				if (b)
				{
					q = 1 + (long) (rnd.nextDouble() * maxQ);
					held += q;
				}
				else
				{
					q = held == 0 ? 1 + rnd.nextInt(10) : (rnd.nextInt(10) < 6 ? held : 1 + (long) (rnd.nextDouble() * held));
					held = Math.max(0, held - q);
				}
				time[k] = t;
				item[k] = id;
				buy[k] = b;
				qty[k] = q;
				spent[k] = q * unit;
				k++;
			}
			if (r == 0)
			{
				res.topItem = id;
				res.topItemOrders = perItem[0];
			}
		}
		Integer[] order = new Integer[n];
		for (int i = 0; i < n; i++)
		{
			order[i] = i;
		}
		Arrays.sort(order, (a, b) -> time[a] != time[b] ? Long.compare(time[a], time[b]) : Integer.compare(a, b));
		AtomicLong clock = new AtomicLong(START);
		LedgerEngine.Options opt = LedgerEngine.Options.builder().inline(true).clock(clock::get).ids(ids).build();
		LedgerEngine e = new LedgerEngine(store, opt);
		e.open().join();
		long t0 = System.currentTimeMillis();
		List<LedgerRecord> day = new ArrayList<>();
		long dayEnd = dayEnd(START);
		int month = IndexMath.epochMonth(START);
		for (int x = 0; x < n; x++)
		{
			int i = order[x];
			if (time[i] >= dayEnd)
			{
				if (!day.isEmpty())
				{
					clock.set(dayEnd - 1);
					e.append(account, day).join();
					day.clear();
				}
				dayEnd = dayEnd(time[i]);
				int m = IndexMath.epochMonth(time[i]);
				if (m != month)
				{
					// log out / log in: the hot state comes back from derived state
					res.hotCommands += e.stats.hotCommands;
					res.componentBuilds += e.stats.componentBuilds;
					e.flush().join();
					clock.set(time[i]);
					e = new LedgerEngine(store, opt);
					e.open().join();
					month = m;
				}
			}
			String tid = "s" + i;
			if (res.topItemFirstBuy == null && item[i] == res.topItem && buy[i])
			{
				res.topItemFirstBuy = tid;
			}
			day.add(TradeRecord.builder().id(tid).account(account).itemId(item[i]).buy(buy[i]).totalQty(qty[i])
				.filledQty(qty[i]).spent(spent[i]).state(TradeState.COMPLETE).createdAt(time[i] - 5000).updatedAt(time[i]).build());
			day.add(FillRecord.builder().tradeId(tid).seq(0).account(account).itemId(item[i]).buy(buy[i]).qty(qty[i])
				.spent(spent[i]).atMin(time[i]).atMax(time[i]).quality(Quality.LIVE).build());
			res.lastTime = time[i];
		}
		clock.set(dayEnd - 1);
		e.append(account, day).join();
		res.hotCommands += e.stats.hotCommands;
		res.componentBuilds += e.stats.componentBuilds;
		e.flush().join();
		res.writeMillis = System.currentTimeMillis() - t0;
		return res;
	}

	private static long dayEnd(long t)
	{
		return Instant.ofEpochMilli(t).atOffset(ZoneOffset.UTC).toLocalDate().plusDays(1).atStartOfDay()
			.toInstant(ZoneOffset.UTC).toEpochMilli();
	}
}
