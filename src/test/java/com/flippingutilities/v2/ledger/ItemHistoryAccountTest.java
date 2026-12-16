package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;

/** Converted v1 lines don't repeat their account; item history fills it in (decisions keep null = every account). */
public class ItemHistoryAccountTest
{
	@Test
	public void tradesAndFillsGetTheJournalsAccountDecisionsDont()
	{
		StoredRecord fill = StoredRecord.of(1, new int[]{4151}, FillRecord.builder().tradeId("t").seq(1).itemId(4151).buy(true)
			.qty(1).spent(10).atMin(1).atMax(1).quality(Quality.LEGACY).build()).withPosition(7);
		StoredRecord stamped = LedgerEngine.withAccount(fill, "123");
		assertEquals("123", ((FillRecord) stamped.getRecord()).getAccount());
		assertEquals(7, stamped.getPosition());

		StoredRecord trade = StoredRecord.of(1, new int[]{4151}, TradeRecord.builder().id("t").itemId(4151).account("999").build());
		assertSame("an account already set stays", trade, LedgerEngine.withAccount(trade, "123"));

		StoredRecord everyAccount = StoredRecord.of(1, new int[0], DecisionRecord.builder().id("d").type(DecisionType.RULE).build());
		assertNull(((DecisionRecord) LedgerEngine.withAccount(everyAccount, "123").getRecord()).getAccount());
	}
}
