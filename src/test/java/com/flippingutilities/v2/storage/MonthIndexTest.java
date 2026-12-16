package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.google.gson.JsonObject;
import java.time.YearMonth;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class MonthIndexTest
{
	private static final YearMonth JAN = YearMonth.of(2026, 1), FEB = YearMonth.of(2026, 2), MAR = YearMonth.of(2026, 3),
		APR = YearMonth.of(2026, 4);

	private static TransactionRecord closed(String id, long at)
	{
		return TransactionRecord.builder().id(id).type(TxKind.FLIP).method(Method.LEGACY).input(Leg.of("f:" + id + "b:0", 0, 1))
			.cost(1L).proceeds(2L).tax(0).profit(1L).openedAt(at).closedAt(at).build();
	}

	@Test
	public void tellsWhichClosedMonthsAMonthHolds()
	{
		// an April month holding results counted in January and March (keep past: filed after their last fact)
		MonthIndex idx = new MonthIndex(APR);
		idx.file = Months.sealedName(APR);
		idx.add(new int[]{1}, 0, closed("a", Months.startMs(JAN) + 1000));
		idx.add(new int[]{1}, 100, closed("b", Months.startMs(MAR) + 1000));
		assertTrue(idx.maySettle(Months.startMs(JAN), Months.startMs(FEB)));
		assertFalse("nothing closed in February", idx.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		assertFalse(idx.maySettle(Months.startMs(FEB) + 5, Months.startMs(FEB) + 10));
		assertTrue(idx.maySettle(Months.startMs(FEB), Months.startMs(MAR) + 1));
		assertTrue("the coarse check alone would read it", idx.maySettleBefore(Months.startMs(MAR)));

		// persisted; without the months the coarse check decides
		MonthIndex back = MonthIndex.fromJson(APR, idx.toJson());
		assertFalse(back.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		JsonObject old = idx.toJson();
		old.getAsJsonObject("settled").remove("months");
		assertTrue(MonthIndex.fromJson(APR, old).maySettle(Months.startMs(FEB), Months.startMs(MAR)));
	}

	@Test
	public void voidsAndUndatedResultsAlwaysRead()
	{
		MonthIndex v = new MonthIndex(APR);
		v.add(new int[]{1}, 0, closed("a", Months.startMs(MAR)));
		v.add(new int[0], 100, VoidRecord.builder().transactionId("x").at(Months.startMs(APR)).reason("rematch").build());
		assertTrue(v.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		MonthIndex u = new MonthIndex(APR);
		u.add(new int[]{1}, 0, closed("a", 0));
		assertTrue(u.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
	}

	@Test
	public void compactOffsetsReadTheSame()
	{
		MonthIndex idx = new MonthIndex(APR);
		idx.file = Months.sealedName(APR);
		for (int i = 0; i < 9; i++)
		{
			idx.add(new int[]{7}, i * 1000L, closed("t" + i, Months.startMs(APR)));
		}
		long[] before = idx.item(7).offsets();
		idx.compact();
		assertArrayEquals(before, idx.item(7).offsets());
		idx.add(new int[]{7}, 99_000L, closed("late", Months.startMs(APR)));
		assertArrayEquals(new long[]{0, 1000, 2000, 3000, 4000, 5000, 6000, 7000, 8000, 99_000}, idx.item(7).offsets());
		assertArrayEquals(idx.item(7).offsets(), MonthIndex.fromJson(APR, idx.toJson()).item(7).offsets());
	}
}
