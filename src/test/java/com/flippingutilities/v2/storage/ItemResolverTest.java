package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.T0;
import static com.flippingutilities.v2.storage.TestRecords.fill;
import static org.junit.Assert.assertEquals;

public class ItemResolverTest
{
	private static TransactionRecord sale(String id, String buyTrade)
	{
		return TransactionRecord.builder().id(id).type(TxKind.FLIP).method(Method.V2).input(Leg.of("f:" + buyTrade + ":0", 0, 1))
			.cost(1L).proceeds(2L).tax(0).profit(1L).openedAt(T0).closedAt(T0).build();
	}

	@Test
	public void placesATransactionThroughTheFillsItSaw()
	{
		ItemResolver r = new ItemResolver();
		r.resolve(fill("b", 0, 4151, true, 1, 1, T0));
		assertEquals(4151, r.resolve(sale("x", "b")));
	}

	@Test
	public void aBoundedResolverForgetsPastItsLimitAndFallsBackToUnknown()
	{
		ItemResolver r = new ItemResolver(16, 100);
		r.resolve(fill("first", 0, 4151, true, 1, 1, T0));
		for (int i = 0; i < 100; i++)
		{
			r.resolve(fill("t" + i, 0, 561, true, 1, 1, T0));
		}
		assertEquals("forgotten: every item read includes unknown lines", ItemResolver.UNKNOWN, r.resolve(sale("x", "first")));
		assertEquals("still learns", 561, r.resolve(sale("y", "t99")));
	}
}
