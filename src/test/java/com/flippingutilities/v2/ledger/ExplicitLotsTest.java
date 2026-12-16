package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.A;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.H;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.HERB;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.POT;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.T;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.allTime;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.feed;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.ofKind;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.trade;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Recipe leaves that name their lots (an ingredient node with legs into the decision's refs, no children): the recipe
 * consumes exactly those units, not the oldest lots of the item (docs/v2/recalc-gap.md, the Torva case). A ref that no
 * longer holds them (two 1.x flips consumed the same units) falls back to FIFO for the rest.
 */
public class ExplicitLotsTest
{
	static DecisionRecord recipe(String id, String saleRef, long qty, long at, Object... refUnits)
	{
		RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(POT).qty(qty);
		DecisionRecord.DecisionRecordBuilder d = DecisionRecord.builder().id(id).account(A).type(DecisionType.EDIT)
			.op(DecisionOp.RECIPE).ref(saleRef).from(0L).to(qty).pinned(true).madeAt(at).origin(Origin.MIGRATION);
		for (int i = 0; i < refUnits.length; i += 2)
		{
			d.addRef((String) refUnits[i]);
			root.child(RecipeNode.builder().itemId(HERB).qty((Long) refUnits[i + 1]).leg(i / 2).build());
		}
		return d.tree(root.build()).build();
	}

	static long units(TransactionRecord x, String ref)
	{
		long n = 0;
		for (Leg l : x.getInputs())
		{
			n += l.getRef().equals(ref) ? l.qty() : 0;
		}
		return n;
	}

	static List<LedgerRecord> all(List<?>... parts)
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (List<?> p : parts)
		{
			for (Object r : p)
			{
				out.add((LedgerRecord) r);
			}
		}
		return out;
	}

	/** The recipe takes the recent buy it names; the older, dearer lot stays held. */
	@Test
	public void aLeafTakesTheLotsItNames()
	{
		Ledger l = EngineReviewRegressionTest.ledger("x");
		feed(l, trade("old", HERB, true, 10, 90_000, T), T);
		feed(l, trade("new", HERB, true, 10, 50_000, T + 10 * H), T + 10 * H);
		feed(l, trade("pots", POT, false, 10, 70_000, T + 11 * H), T + 11 * H);
		l.apply(A, recipe("d1", Refs.fill("pots", 0), 10, T + 11 * H, Refs.fill("new", 0), 10L), T + 11 * H);
		List<TransactionRecord> xs = ofKind(l.transactions(), TxKind.RECIPE);
		assertEquals(1, xs.size());
		TransactionRecord x = xs.get(0);
		assertEquals(10, units(x, Refs.fill("new", 0)));
		assertEquals(0, units(x, Refs.fill("old", 0)));
		assertNotNull(x.getProfit());
		long held = 0;
		for (Ledger.OpenUnits u : l.openLots())
		{
			held += u.ref.equals(Refs.fill("old", 0)) ? u.to - u.from : 0;
		}
		assertEquals(10, held);
		assertEquals(0, l.stats.explicitShort);
		assertEquals(Arrays.asList(), l.checkInvariants());
	}

	/** Without legs the same tree takes FIFO lots: the old buy (what the import did before). */
	@Test
	public void withoutLegsTheLeafTakesFifo()
	{
		Ledger l = EngineReviewRegressionTest.ledger("x");
		feed(l, trade("old", HERB, true, 10, 90_000, T), T);
		feed(l, trade("new", HERB, true, 10, 50_000, T + 10 * H), T + 10 * H);
		feed(l, trade("pots", POT, false, 10, 70_000, T + 11 * H), T + 11 * H);
		l.apply(A, EngineReviewRegressionTest.recipe("d1", POT, Refs.fill("pots", 0), 0, 10, 10, 10, T + 11 * H), T + 11 * H);
		TransactionRecord x = ofKind(l.transactions(), TxKind.RECIPE).get(0);
		assertEquals(10, units(x, Refs.fill("old", 0)));
	}

	/**
	 * Two recipes name the same 10 units (1.x consumed an order twice): the first gets them, the second takes its 10
	 * from FIFO and counts them in {@code explicitShort}.
	 */
	@Test
	public void aRefConsumedTwiceFallsBackToFifo()
	{
		Ledger l = EngineReviewRegressionTest.ledger("x");
		feed(l, trade("new", HERB, true, 10, 50_000, T), T);
		feed(l, trade("other", HERB, true, 10, 60_000, T + H), T + H);
		feed(l, trade("pots-a", POT, false, 10, 70_000, T + 2 * H), T + 2 * H);
		feed(l, trade("pots-b", POT, false, 10, 70_000, T + 3 * H), T + 3 * H);
		l.apply(A, recipe("d1", Refs.fill("pots-a", 0), 10, T + 2 * H, Refs.fill("new", 0), 10L), T + 3 * H);
		l.apply(A, recipe("d2", Refs.fill("pots-b", 0), 10, T + 3 * H, Refs.fill("new", 0), 10L), T + 3 * H);
		List<TransactionRecord> xs = ofKind(l.transactions(), TxKind.RECIPE);
		assertEquals(2, xs.size());
		long fromNew = 0, fromOther = 0;
		for (TransactionRecord x : xs)
		{
			assertNotNull("both costs known", x.getProfit());
			fromNew += units(x, Refs.fill("new", 0));
			fromOther += units(x, Refs.fill("other", 0));
		}
		assertEquals(10, fromNew);
		assertEquals(10, fromOther);
		assertEquals(10, l.stats.explicitShort);
		assertEquals(Arrays.asList(), l.checkInvariants());
	}

	/** The engine (per-item components, journal reopen) agrees with one plain ledger on explicit leaves. */
	@Test
	public void engineReopenAgrees() throws Exception
	{
		List<LedgerRecord> facts = all(
			trade("old", HERB, true, 10, 90_000, T),
			trade("new", HERB, true, 10, 50_000, T + 10 * H),
			trade("pots", POT, false, 10, 70_000, T + 11 * H));
		DecisionRecord d = recipe("d1", Refs.fill("pots", 0), 10, T + 11 * H, Refs.fill("new", 0), 10L);
		Ledger plain = EngineReviewRegressionTest.ledger("p");
		feed(plain, facts, T + 11 * H);
		plain.apply(A, d, T + 11 * H);

		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + 12 * H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, facts).join();
		e.append(A, Arrays.asList(d)).join();
		assertEquals(plain.profit(), allTime(e));
		e.close();
		LedgerEngine again = EngineKit.engine(store, clock, Ledger.DAY_MS);
		again.open().join();
		assertEquals(0, again.stats.repairs);
		assertEquals(plain.profit(), allTime(again));
		again.close();
	}
}
