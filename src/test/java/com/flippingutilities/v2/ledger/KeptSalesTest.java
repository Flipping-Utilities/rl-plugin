package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.Collections;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/** Which sales from before an upgrade that kept 1.x's results count again ({@link KeptSales}). */
public class KeptSalesTest
{
	private static TradeRecord purchase(boolean deleted, String sameAs)
	{
		return TradeRecord.builder().id("bought").account("acc").itemId(560).buy(true).slot(3).offerPrice(100L).totalQty(10).filledQty(10).spent(1_000)
			.state(TradeState.COMPLETE).createdAt(10).updatedAt(10).deleted(deleted).sameAs(sameAs).modifiedAt(deleted ? 5_000L : null).source("plugin").build();
	}

	private static FillRecord fill(String trade, boolean buy, long at)
	{
		return FillRecord.builder().tradeId(trade).seq(0).itemId(560).buy(buy).qty(10).spent(1_000).atMin(at).atMax(at).quality(Quality.LIVE).build();
	}

	private static String kept(TradeRecord bought)
	{
		KeptSales k = new KeptSales(account -> 1_000L);
		k.add("acc", bought);
		k.add("acc", fill("bought", true, 10));
		k.add("acc", fill("sold", false, 20));
		return k.kept().toString();
	}

	/** A sale 1.x had no purchase for stays that way, until the player deletes a purchase of the item. Another PC's record of one isn't that. */
	@Test
	public void aCopyIsNoPurchaseThatWasDeleted()
	{
		assertEquals(Collections.singleton("f:sold:0").toString(), kept(purchase(false, null)));
		assertEquals("[]", kept(purchase(true, null)));
		assertEquals(Collections.singleton("f:sold:0").toString(), kept(purchase(true, "first")));
	}
}
