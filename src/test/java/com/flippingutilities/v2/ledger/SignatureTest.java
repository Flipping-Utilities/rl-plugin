package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.TxState;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.assertEquals;
import org.junit.Test;

/**
 * {@code Ledger.signature} is a content record compared with {@code equals}; it used to be the encoded line. Both must
 * group transactions the same way, or ids adopted by content would change.
 */
public class SignatureTest
{
	/** What the signature used to be: the encoded line without the identity and bookkeeping fields. */
	private static String encoded(TransactionRecord x)
	{
		return RecordCodec.encode(x.toBuilder().id("x").createdAt(null).supersedes(null).provenance(null).note(null)
			.extra(null).build());
	}

	@Test
	public void equalSignaturesExactlyWhenTheEncodedContentIsEqual()
	{
		TransactionRecord base = TransactionRecord.builder().id("t1").account("1").type(TxKind.FLIP).method(Method.V2)
			.input(Leg.of("f:b1:0", 0, 6)).output(Leg.of("f:s1:0", 0, 6)).cost(1000L).proceeds(1200L).tax(20).profit(180L)
			.openedAt(1L).closedAt(2L).provenance("fifo@1").createdAt(3L).build();
		List<TransactionRecord> xs = new ArrayList<>();
		xs.add(base);
		xs.add(base.toBuilder().id("t2").createdAt(9L).note("n").provenance("other").supersedes("t0").build());
		xs.add(base.toBuilder().extra("{\"zz\":1}").build());
		xs.add(base.toBuilder().extra("{\"pf\":5}").build());
		xs.add(base.toBuilder().state(null).build());
		xs.add(base.toBuilder().state(TxState.CLOSED).build());
		xs.add(base.toBuilder().state(TxState.AWAITING_REBUY).build());
		xs.add(base.toBuilder().pool(null).build());
		xs.add(base.toBuilder().pool(Pool.FLIP).build());
		xs.add(base.toBuilder().pool(Pool.MERCH).build());
		xs.add(base.toBuilder().pool(null).state(null).build());
		xs.add(base.toBuilder().cost(null).build());
		xs.add(base.toBuilder().cost(0L).build());
		xs.add(base.toBuilder().tax(0).build());
		xs.add(base.toBuilder().profit(181L).build());
		xs.add(base.toBuilder().clearInputs().input(Leg.of("f:b1:0", 0, 5)).build());
		xs.add(base.toBuilder().make(Leg.of("m:c1", 0, 1)).build());
		xs.add(base.toBuilder().type(TxKind.RECIPE).tree(RecipeNode.builder().itemId(1).qty(2).leg(0).build()).build());
		xs.add(base.toBuilder().type(TxKind.RECIPE).tree(RecipeNode.builder().itemId(1).qty(2).leg(0).weight(3).build()).build());
		xs.add(base.toBuilder().account(null).build());
		xs.add(base.toBuilder().group("g").build());
		for (TransactionRecord a : xs)
		{
			for (TransactionRecord b : xs)
			{
				boolean old = encoded(a).equals(encoded(b));
				assertEquals(a + " vs " + b, old, Ledger.signature(a).equals(Ledger.signature(b)));
				if (old)
				{
					assertEquals(Ledger.signature(a).hashCode(), Ledger.signature(b).hashCode());
				}
			}
		}
	}
}
