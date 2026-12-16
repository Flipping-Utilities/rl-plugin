package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;

/** Record builders and fixtures shared by the storage tests. */
final class TestRecords
{
	static final String ACC = "1234567890123456789";
	/** 2026-01-10T00:00Z */
	static final long T0 = 1768003200000L;
	static final long DAY = 24L * 3600_000L;

	private TestRecords()
	{
	}

	static TradeRecord trade(String id, int item, boolean buy, long qty, long spent, long at)
	{
		return TradeRecord.builder().id(id).itemId(item).buy(buy).slot(1).offerPrice(spent / Math.max(1, qty))
			.totalQty(qty).filledQty(qty).spent(spent).state(TradeState.COMPLETE).createdAt(at).updatedAt(at)
			.source("plugin").build();
	}

	static FillRecord fill(String tradeId, int seq, int item, boolean buy, long qty, long spent, long at)
	{
		return FillRecord.builder().tradeId(tradeId).seq(seq).itemId(item).buy(buy).qty(qty).spent(spent)
			.atMin(at).atMax(at).quality(Quality.LIVE).build();
	}

	/** A buy, a sell and a flip transaction between them (5 records). */
	static List<LedgerRecord> flipOf(String prefix, int item, long at)
	{
		String b = prefix + "b", s = prefix + "s";
		return Arrays.asList(
			trade(b, item, true, 2, 200, at), fill(b, 0, item, true, 2, 200, at),
			trade(s, item, false, 2, 300, at + 1000), fill(s, 0, item, false, 2, 300, at + 1000),
			TransactionRecord.builder().id(prefix + "x").type(TxKind.FLIP).method(Method.V2)
				.input(Leg.of("f:" + b + ":0", 0, 2)).output(Leg.of("f:" + s + ":0", 0, 2))
				.cost(200L).proceeds(300L).tax(0).profit(100L).openedAt(at).closedAt(at + 1000).build());
	}

	static Filepath tempRoot(String name) throws IOException
	{
		Path p = Files.createTempDirectory("w1-" + name);
		return Filepath.Unchecked.getRooted(p);
	}

	static Path path(Filepath f)
	{
		return Filepath.Unchecked.getPath(f);
	}

	static StoreOptions options(AtomicLong clock)
	{
		return StoreOptions.builder().clock(clock::get).fsync(false).build();
	}
}
