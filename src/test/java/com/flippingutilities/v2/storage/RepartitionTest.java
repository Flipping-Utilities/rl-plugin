package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.ACC;
import static com.flippingutilities.v2.storage.TestRecords.DAY;
import static com.flippingutilities.v2.storage.TestRecords.T0;
import static com.flippingutilities.v2.storage.TestRecords.fill;
import static com.flippingutilities.v2.storage.TestRecords.flipOf;
import static com.flippingutilities.v2.storage.TestRecords.options;
import static com.flippingutilities.v2.storage.TestRecords.tempRoot;
import static com.flippingutilities.v2.storage.TestRecords.trade;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Filing a converted account's transactions under the months of their facts (perf follow-up). */
public class RepartitionTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	@Test
	public void transactionsMoveToTheirFactsMonthAndKeepTheirRecords() throws Exception
	{
		Filepath root = tempRoot("repartition");
		List<LedgerRecord> facts = new ArrayList<>();
		List<LedgerRecord> txs = new ArrayList<>();
		Map<String, Long> closedAt = new HashMap<>();
		for (int i = 0; i < 3; i++)
		{
			for (LedgerRecord r : flipOf("m" + i + "-", 100 + i, T0 + i * 31 * DAY))
			{
				if (r instanceof TransactionRecord)
				{
					txs.add(r);
					closedAt.put(((TransactionRecord) r).getId(), ((TransactionRecord) r).getClosedAt());
				}
				else
				{
					facts.add(r);
				}
			}
		}
		// a sale whose buy arrived a month after it closed (late data): the transaction files with the buy
		facts.add(trade("late-s", 200, false, 1, 50, T0));
		facts.add(fill("late-s", 0, 200, false, 1, 50, T0));
		facts.add(trade("late-b", 200, true, 1, 40, T0 + 35 * DAY));
		facts.add(fill("late-b", 0, 200, true, 1, 40, T0 + 35 * DAY));
		txs.add(TransactionRecord.builder().id("late-x").type(com.flippingutilities.v2.model.TxKind.FLIP)
			.method(com.flippingutilities.v2.model.Method.V2).input(com.flippingutilities.v2.model.Leg.of("f:late-b:0", 0, 1))
			.output(com.flippingutilities.v2.model.Leg.of("f:late-s:0", 0, 1)).cost(40L).proceeds(50L).tax(0).profit(10L)
			.openedAt(T0).closedAt(T0).build());
		long upgrade = T0 + 200 * DAY;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			assertTrue(s.tryAcquireLease());
			List<AccountStore.Append> appends = new ArrayList<>();
			for (LedgerRecord r : facts)
			{
				appends.add(new AccountStore.Append(r, at(r), null));
			}
			s.appendBatch(appends);
			clock.set(upgrade);
			s.append(txs); // the first derivation: everything at upgrade time
			s.state().section("v1").addProperty("mirroredPos", 123L);
			s.saveState();

			Repartition.Result res = Repartition.run(p, ACC);
			assertEquals(txs.size(), res.moved);
			assertTrue(res.plainBytesAfter < res.plainBytesBefore);

			AccountStore after = p.account(ACC);
			assertTrue(after.tryAcquireLease());
			Map<String, YearMonth> monthOf = new HashMap<>();
			List<LedgerRecord> all = new ArrayList<>();
			after.loadAll(e ->
			{
				all.add(e.getRecord());
				if (e.getRecord() instanceof TransactionRecord)
				{
					TransactionRecord x = (TransactionRecord) e.getRecord();
					monthOf.put(x.getId(), e.getMonth());
					assertTrue("never before its closedAt", e.getArrivedAt() >= x.getClosedAt());
				}
			});
			for (int i = 0; i < 3; i++)
			{
				assertEquals(Months.of(T0 + i * 31 * DAY), monthOf.get("m" + i + "-x"));
			}
			assertEquals("filed with its late buy", Months.of(T0 + 35 * DAY), monthOf.get("late-x"));
			// same records, nothing lost or added
			List<LedgerRecord> expected = new ArrayList<>(facts);
			expected.addAll(txs);
			assertEquals(set(expected), set(all));
			long mirrored = after.state().v1().get("mirroredPos").getAsLong();
			assertTrue("the v1 mirror point moves to the new end (positions changed)", mirrored != 123L && mirrored > 0);
			// sealed months tell whether they hold transactions closed before them (period totals skip the others)
			YearMonth feb = Months.of(T0 + 31 * DAY);
			assertTrue(after.isSealed(feb));
			assertTrue("February holds late-x, closed in January", after.sealedIndex(feb).maySettleBefore(Months.startMs(feb)));
			YearMonth mar = Months.of(T0 + 62 * DAY);
			assertFalse(after.sealedIndex(mar).maySettleBefore(Months.startMs(mar)));
			assertTrue("the old folder is gone", Arrays.stream(path(root).toFile().listFiles()).noneMatch(f -> f.getName().contains(".repartitioned-")));
		}
	}

	private static java.nio.file.Path path(Filepath root)
	{
		return TestRecords.path(root).resolve("accounts");
	}

	private static long at(LedgerRecord r)
	{
		if (r instanceof com.flippingutilities.v2.model.FillRecord)
		{
			return ((com.flippingutilities.v2.model.FillRecord) r).getAtMax();
		}
		return ((com.flippingutilities.v2.model.TradeRecord) r).getUpdatedAt();
	}

	private static java.util.Set<String> set(List<LedgerRecord> rs)
	{
		java.util.Set<String> out = new java.util.HashSet<>();
		for (LedgerRecord r : rs)
		{
			out.add(com.flippingutilities.v2.model.RecordCodec.encode(r));
		}
		return out;
	}
}
