package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.fills.FactLog;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import java.nio.file.Files;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;

/**
 * What a day of trading takes in the journal, open and closed: {@code ./gradlew slowTest --tests '*FillCostProbe'}. Eight slots; two
 * orders in five fill at once, the others over 2 to 10 minutes, 1 to 3 hours or 4 to 10 hours, with a fill every 5 to 60 s, 1 to
 * 5 minutes or 2 to 15 minutes. What is bought is sold.
 */
@org.junit.experimental.categories.Category(com.flippingutilities.SlowTests.class)
public class FillCostProbe
{
	private static final class Fill
	{
		final long at;
		final TradeRecord t;

		Fill(long at, TradeRecord t)
		{
			this.at = at;
			this.t = t;
		}
	}

	private final Random rnd = new Random(7);
	private int orders;

	/** The sights of one order from {@code at} on; returns when it ends. */
	private long order(List<Fill> out, int slot, int item, boolean buy, int total, long price, long at)
	{
		int kind = rnd.nextInt(5);
		long length = kind < 2 ? rnd.nextInt(3) * 1000L : kind == 2 ? (2 + rnd.nextInt(9)) * 60_000L : kind == 3 ? (60 + rnd.nextInt(121)) * 60_000L
			: (240 + rnd.nextInt(361)) * 60_000L;
		long step = kind == 2 ? 5_000 + rnd.nextInt(55_000) : kind == 3 ? 60_000 + rnd.nextInt(240_000) : 120_000 + rnd.nextInt(780_000);
		int n = kind < 2 ? 1 + rnd.nextInt(3) : (int) Math.max(2, length / step);
		n = Math.min(n, total);
		String id = java.util.UUID.nameUUIDFromBytes(("o" + orders++).getBytes()).toString();
		for (int i = 1; i <= n; i++)
		{
			long t = at + length * i / n;
			long filled = (long) total * i / n;
			out.add(new Fill(t, TradeRecord.builder().id(id).itemId(item).buy(buy).slot(slot).offerPrice(price).totalQty(total).filledQty(filled)
				.spent(filled * price).state(i == n ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(at).updatedAt(t).source("plugin").build()));
		}
		return at + length;
	}

	@Test
	public void day() throws Exception
	{
		measure("a small day", 2, 12);
		measure("a busy day", 8, 160);
	}

	private void measure(String what, int slots, int max) throws Exception
	{
		orders = 0;
		List<Fill> fills = new ArrayList<>();
		long day = java.time.Instant.parse("2026-01-12T00:00:00Z").toEpochMilli();
		for (int slot = 0; slot < slots; slot++)
		{
			long at = day + rnd.nextInt(3_600_000);
			while (at < day + 14 * 3_600_000L && orders < max)
			{
				int item = 4000 + orders;
				int total = 5 + rnd.nextInt(5_000);
				long price = 100 + rnd.nextInt(100_000);
				at = order(fills, slot, item, true, total, price, at) + 5_000;
				at = order(fills, slot, item, false, total, price + price / 20, at) + 60_000 + rnd.nextInt(1_800_000);
			}
		}
		fills.sort(Comparator.comparingLong(f -> f.at));
		AtomicLong clock = new AtomicLong(day);
		Filepath root = tempRoot("cost");
		try (ProfileStore profile = new ProfileStore(root, options(clock)))
		{
			LedgerEngine engine = new LedgerEngine(new JournalLedgerStore(profile), LedgerEngine.Options.builder().inline(true).clock(clock::get).build());
			engine.open().join();
			AccountStore s = profile.account(ACC);
			s.tryAcquireLease();
			FactLog store = FactLog.of(s);
			FillCoalescer c = new FillCoalescer(new FactLog()
			{
				@Override
				public String accountHash()
				{
					return ACC;
				}

				@Override
				public StorageHealth health()
				{
					return store.health();
				}

				@Override
				public void append(List<? extends LedgerRecord> records)
				{
					engine.append(ACC, new ArrayList<>(records)).join();
				}

				@Override
				public void loadItem(int itemId, AccountStore.Sink sink) throws java.io.IOException
				{
					store.loadItem(itemId, sink);
				}

				@Override
				public void loadAll(AccountStore.Sink sink) throws java.io.IOException
				{
					store.loadAll(sink);
				}

				@Override
				public byte[] readFile(String name) throws java.io.IOException
				{
					return store.readFile(name);
				}

				@Override
				public void writeFile(String name, byte[] data, boolean durable) throws java.io.IOException
				{
					store.writeFile(name, data, durable);
				}
			});
			int next = 0;
			for (long t = day; next < fills.size(); t += 1000)
			{
				clock.set(t);
				for (; next < fills.size() && fills.get(next).at <= t; next++)
				{
					TradeRecord r = fills.get(next).t.toBuilder().account(ACC).build();
					c.sellSeen(r);
					c.observe(r, r.getUpdatedAt(), r.getUpdatedAt(), Quality.LIVE);
				}
				c.flushDue(t);
			}
			long[] n = new long[6];
			YearMonth jan = YearMonth.of(2026, 1);
			for (String line : Files.readAllLines(path(root).resolve("accounts").resolve(ACC).resolve("journal-2026-01.jsonl")))
			{
				LedgerRecord r = null;
				n[5] += line.length() + 1;
				int k = line.contains("\"k\":\"t\"") ? 0 : line.contains("\"k\":\"f\"") ? 1 : line.contains("\"k\":\"x\"") ? 2 : 3;
				n[k]++;
				n[4] += k == 2 ? line.length() + 1 : 0;
			}
			s.seal(jan);
			long closed;
			try (java.util.stream.Stream<java.nio.file.Path> files = Files.list(path(root).resolve("accounts").resolve(ACC)))
			{
				closed = files.filter(f -> f.getFileName().toString().contains("2026-01")).mapToLong(f -> f.toFile().length()).sum();
			}
			System.out.println(String.format("COST %s: %d orders, %d sights; lines: %d trade, %d fill, %d result, %d other; %.1f KB open (%d B an order), of it"
				+ " results %.1f KB (%d B each); %.1f KB closed (%d B an order)", what, orders, fills.size(), n[0], n[1], n[2], n[3], n[5] / 1000.0,
				n[5] / orders, n[4] / 1000.0, n[4] / Math.max(1, n[2]), closed / 1000.0, closed / orders));
		}
	}
}
