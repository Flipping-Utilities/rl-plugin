package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import java.time.YearMonth;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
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
		idx.add(new int[]{1}, closed("a", Months.startMs(JAN) + 1000));
		idx.add(new int[]{1}, closed("b", Months.startMs(MAR) + 1000));
		assertTrue(idx.maySettle(Months.startMs(JAN), Months.startMs(FEB)));
		assertFalse("nothing closed in February", idx.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		assertFalse(idx.maySettle(Months.startMs(FEB) + 5, Months.startMs(FEB) + 10));
		assertTrue(idx.maySettle(Months.startMs(FEB), Months.startMs(MAR) + 1));
		assertTrue("the coarse check alone would read it", idx.maySettleBefore(Months.startMs(MAR)));

		// persisted
		MonthIndex back = MonthIndex.fromJson(APR, idx.toJson());
		assertFalse(back.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		assertTrue(back.maySettle(Months.startMs(FEB), Months.startMs(MAR) + 1));
	}

	@Test
	public void voidsAndUndatedResultsAlwaysRead()
	{
		MonthIndex v = new MonthIndex(APR);
		v.add(new int[]{1}, closed("a", Months.startMs(MAR)));
		v.add(new int[0], VoidRecord.builder().transactionId("x").at(Months.startMs(APR)).reason("rematch").build());
		assertTrue(v.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
		MonthIndex u = new MonthIndex(APR);
		u.add(new int[]{1}, closed("a", 0));
		assertTrue(u.maySettle(Months.startMs(FEB), Months.startMs(MAR)));
	}

	@Test
	public void keepsItemsTotalsAndWhetherThereAreChoices()
	{
		MonthIndex idx = new MonthIndex(APR);
		idx.file = Months.sealedName(APR);
		idx.bytes = 5_000_000_000L;
		idx.identity = 0xFFFFFFFFL;
		idx.add(new int[]{7}, TestRecords.fill("a", 0, 7, true, 3, 30, Months.startMs(APR)));
		idx.add(new int[]{7}, TestRecords.fill("b", 0, 7, false, 2, 50, Months.startMs(APR)));
		idx.add(new int[]{7, 9}, closed("t", Months.startMs(APR)));
		assertFalse(idx.mayHoldChoices());
		assertEquals(idx.toJson(), MonthIndex.fromJson(APR, idx.toJson()).toJson());
		MonthIndex back = MonthIndex.fromJson(APR, idx.toJson());
		assertEquals(3, back.item(7).lines());
		assertEquals(30, back.item(7).buySpent);
		assertEquals(2, back.item(7).sellQty);
		assertEquals(1, back.item(9).profit);
		assertNull("no line concerns it: the month isn't opened for it", back.item(8));
		assertEquals(5_000_000_000L, back.bytes);

		idx.add(new int[0], PolicyRecord.builder().id("p").type(PolicyType.MERCH_NEXT).since(1).build());
		assertTrue(MonthIndex.fromJson(APR, idx.toJson()).mayHoldChoices());
		MonthIndex damaged = new MonthIndex(APR);
		damaged.unread(4096);
		assertTrue("what can't be read may be anything", damaged.mayHoldChoices() && damaged.maySettle(1, 2));
	}
}
