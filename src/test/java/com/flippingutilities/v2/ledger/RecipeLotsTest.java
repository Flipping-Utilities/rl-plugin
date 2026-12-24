package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

import static org.junit.Assert.*;

/** The lots a recipe makes: written with its result however that came to be, and left out when nothing was there to make them of. */
public class RecipeLotsTest
{
	private static final String A = "77";
	private static final long T0 = 1_797_000_000_000L;
	private static final int SET = 1, PIECE = 2, OTHER = 3, PART = 4, ORE = 5;

	private final AtomicLong clock = new AtomicLong(T0);
	private InMemoryLedgerStore store = new InMemoryLedgerStore();

	private static List<LedgerRecord> offer(String id, int item, boolean buy, long qty, long each, long at)
	{
		return Arrays.asList(TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).slot(0).totalQty(qty).filledQty(qty).spent(qty * each)
				.state(TradeState.COMPLETE).createdAt(at - 1).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(0).account(A).itemId(item).buy(buy).qty(qty).spent(qty * each).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
	}

	private static DecisionRecord recipe(String id, String sale, RecipeNode tree, long at)
	{
		return DecisionRecord.builder().id(id).account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref("f:" + sale + ":0").from(0L)
			.to(tree.getQty()).tree(tree).madeAt(at).origin(Origin.USER).build();
	}

	private static RecipeNode takenApart()
	{
		return RecipeNode.builder().itemId(PIECE).qty(1).child(RecipeNode.builder().itemId(SET).qty(1).build()).weight(3)
			.coProduct(new RecipeNode.CoProduct(OTHER, 1, "m:d1.co0", 1)).build();
	}

	/** As the 1.x converter leaves a journal: trades, fills and choices, no results. */
	private void journal(List<LedgerRecord> records)
	{
		for (LedgerRecord r : records)
		{
			long at = r instanceof TradeRecord ? ((TradeRecord) r).getUpdatedAt() : r instanceof FillRecord ? ((FillRecord) r).getAtMax()
				: ((DecisionRecord) r).getMadeAt();
			int[] items = r instanceof TradeRecord ? new int[]{((TradeRecord) r).getItemId()} : r instanceof FillRecord
				? new int[]{((FillRecord) r).getItemId()} : new int[]{SET, PIECE, OTHER};
			store.append(A, Collections.singletonList(StoredRecord.of(at, items, r)));
		}
	}

	private List<MovementRecord> lots()
	{
		List<MovementRecord> out = new ArrayList<>();
		store.loadAll(A, s ->
		{
			if (s.getRecord() instanceof MovementRecord)
			{
				out.add((MovementRecord) s.getRecord());
			}
		});
		return out;
	}

	private static void valid(Iterable<TransactionRecord> results)
	{
		for (TransactionRecord x : results)
		{
			assertEquals(x.toString(), Collections.emptyList(), RecordValidator.problems(x));
		}
	}

	/** The site needs a result's lots to accept it. A first derivation and a repair wrote the result alone. */
	@Test
	public void theFirstDerivationWritesTheLotsToo() throws Exception
	{
		List<LedgerRecord> all = new ArrayList<>(offer("b", SET, true, 1, 1000, T0));
		all.addAll(offer("s", PIECE, false, 1, 900, T0 + 10));
		all.add(recipe("d1", "s", takenApart(), T0 + 20));
		all.addAll(offer("s2", OTHER, false, 1, 400, T0 + 30));
		journal(all);
		clock.set(T0 + 100);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		assertEquals("the recipe, and the sale of its other piece", 2, EngineKit.journaled(store).size());
		valid(EngineKit.journaled(store).values());
		assertEquals(1, lots().size());
		assertEquals("d1.co0", lots().get(0).getId());
		assertEquals(Long.valueOf(250), lots().get(0).getValue());
		assertNull("written for the first time", lots().get(0).getModifiedAt());
		e.flush().join();

		// opened again, from the saved state and from the journal alone: nothing more to write
		EngineKit.engine(store, clock, Ledger.DAY_MS).open().join();
		EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS).open().join();
		assertEquals(1, lots().size());
	}

	/** A lot that changes says when, or nobody can tell which line is the newer one. */
	@Test
	public void aChangedLotSaysWhen() throws Exception
	{
		List<LedgerRecord> all = new ArrayList<>(offer("b", SET, true, 1, 1000, T0));
		all.addAll(offer("s", PIECE, false, 1, 900, T0 + 10));
		all.add(recipe("d1", "s", takenApart(), T0 + 20));
		journal(all);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		assertEquals(Long.valueOf(250), lots().get(0).getValue());
		// a cheaper set turns up that was bought before
		clock.set(T0 + 1_000);
		e.append(A, offer("b0", SET, true, 1, 600, T0 - 50)).join();
		List<MovementRecord> now = lots();
		MovementRecord last = now.get(now.size() - 1);
		assertEquals(Long.valueOf(150), last.getValue());
		assertEquals(Long.valueOf(T0 + 1_000), last.getModifiedAt());
		valid(EngineKit.journaled(store).values());
	}

	/** An ingredient that is made itself, of things nobody bought: it leaves the tree, and what else it would make isn't there to sell. */
	@Test
	public void aPartMadeOfNothingLeavesTheTree() throws Exception
	{
		RecipeNode part = RecipeNode.builder().itemId(PART).qty(1).produced(3).leftover("m:d1.l").child(RecipeNode.builder().itemId(ORE).qty(2).build())
			.build();
		RecipeNode tree = RecipeNode.builder().itemId(PIECE).qty(1).child(RecipeNode.builder().itemId(SET).qty(1).build()).child(part).build();
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, offer("b", SET, true, 1, 1000, T0)).join();
		e.append(A, offer("s", PIECE, false, 1, 900, T0 + 10)).join();
		clock.set(T0 + 100);
		e.apply(A, recipe("d1", "s", tree, T0 + 20)).join();
		assertEquals(1, EngineKit.journaled(store).size());
		TransactionRecord x = EngineKit.journaled(store).values().iterator().next();
		assertEquals("only the set", 1, x.getTree().getChildren().size());
		assertNull("a cost nobody knows", x.getCost());
		valid(EngineKit.journaled(store).values());
		assertTrue(lots().isEmpty());

		// with the ore: the whole tree, and the part's other units
		clock.set(T0 + 1_000);
		e.append(A, offer("o", ORE, true, 2, 30, T0 + 1_000)).join();
		e.append(A, offer("b2", SET, true, 1, 1000, T0 + 1_001)).join();
		e.append(A, offer("s2", PIECE, false, 1, 900, T0 + 1_010)).join();
		e.apply(A, recipe("d2", "s2", tree, T0 + 1_020)).join();
		x = EngineKit.journaled(store).values().stream().filter(q -> "decision:d2".equals(q.getProvenance())).findFirst().get();
		assertEquals(2, x.getTree().getChildren().size());
		assertEquals(1, lots().size());
		valid(EngineKit.journaled(store).values());
	}

	/** The versions of the lot in the journal, and the one that counts by the rule the sync sends by. */
	private MovementRecord counts(int versions)
	{
		StoredRecord[] best = {null};
		int[] n = {0};
		store.loadAll(A, s ->
		{
			if (s.getRecord() instanceof MovementRecord)
			{
				n[0]++;
				StoredRecord b = best[0];
				best[0] = b == null || LedgerEngine.newerLot(b.getArrivedAt(), b.getPosition(), s.getArrivedAt(), s.getPosition()) ? s : b;
			}
		});
		assertEquals("versions", versions, n[0]);
		return (MovementRecord) best[0].getRecord();
	}

	/**
	 * Another PC's version of a lot comes with a pull after this PC calculated the lot: made earlier, it doesn't count and nothing is
	 * written. Made later (its clock is ahead), this PC writes its own again, and that one counts from then on.
	 */
	@Test
	public void theVersionThatCountsIsTheOneTheEngineMakes() throws Exception
	{
		for (long ahead : new long[]{-50, 3_600_000L})
		{
			String what = ahead < 0 ? "made earlier" : "its clock is ahead";
			store = new InMemoryLedgerStore();
			List<LedgerRecord> all = new ArrayList<>(offer("b", SET, true, 1, 1000, T0));
			all.addAll(offer("s", PIECE, false, 1, 900, T0 + 10));
			all.add(recipe("d1", "s", takenApart(), T0 + 20));
			journal(all);
			clock.set(T0 + 100);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			MovementRecord own = counts(1);
			assertEquals(what, Long.valueOf(250), own.getValue());
			e.appendRemote(A, Collections.singletonList(StoredRecord.of(clock.get() + ahead, new int[]{SET, PIECE, OTHER},
				own.toBuilder().account(A).value(300L).build()))).join();
			e.settleRemote().join();
			int versions = ahead < 0 ? 2 : 3;
			assertEquals(what, Long.valueOf(250), counts(versions).getValue());
			for (int i = 0; i < 2; i++)
			{
				clock.addAndGet(1000);
				e.reloadItems(A, Collections.singleton(OTHER), false).join();
				assertEquals(what + ", calculated again", Long.valueOf(250), counts(versions).getValue());
			}
			e.close();
		}
	}
}
