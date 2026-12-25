package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

import static org.junit.Assert.*;

/** What the player chose stays until they take it back, also while it can't apply, and it counts the same however its lines came in. */
public class ChoicesInEffectTest
{
	private static final String A = "78";
	private static final long T0 = 1_797_000_000_000L;
	private static final int PART = 1, WHOLE = 2, OTHER = 3;

	private final AtomicLong clock = new AtomicLong(T0);

	private static List<LedgerRecord> offer(String id, int item, boolean buy, long qty, long each, long at)
	{
		return Arrays.asList(TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).slot(0).totalQty(qty).filledQty(qty).spent(qty * each)
				.state(TradeState.COMPLETE).createdAt(at - 1).updatedAt(at).source("plugin").build(),
			FillRecord.builder().tradeId(id).seq(0).account(A).itemId(item).buy(buy).qty(qty).spent(qty * each).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
	}

	private static List<StoredRecord> lines(List<LedgerRecord> offer, long at)
	{
		List<StoredRecord> out = new ArrayList<>();
		offer.forEach(r -> out.add(StoredRecord.of(at, new int[]{PART}, r)));
		return out;
	}

	private static Map<String, Integer> notApplied(LedgerEngine e)
	{
		Map<String, Integer> out = new TreeMap<>();
		e.snapshot().getNotApplied().forEach((d, item) -> out.put(d.getId(), item));
		return out;
	}

	private void hide(LedgerEngine e, LedgerRecord trade, boolean hidden, long at)
	{
		clock.set(at);
		e.append(A, Collections.singletonList(((TradeRecord) trade).toBuilder().excluded(hidden).modifiedAt(at).build())).join();
	}

	private LedgerEngine open(LedgerStore store)
	{
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		return e;
	}

	/** Its sale is hidden: the recipe has no effect, is listed, also after a restart, and counts again with the sale. */
	@Test
	public void aChoiceThatCannotApplyIsKeptUntilItCan() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = open(store);
		e.append(A, offer("b", PART, true, 2, 1_000, T0)).join();
		clock.set(T0 + 10);
		List<LedgerRecord> sale = offer("s", WHOLE, false, 1, 2_900, T0 + 10);
		e.append(A, sale).join();
		clock.set(T0 + 20);
		DecisionRecord d = DecisionRecord.builder().id("d1").account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref("f:s:0").from(0L).to(1L)
			.tree(RecipeNode.builder().itemId(WHOLE).qty(1).child(RecipeNode.builder().itemId(PART).qty(2).build()).build()).madeAt(T0 + 20)
			.origin(Origin.USER).build();
		e.apply(A, d).join();
		List<String> made = EngineKit.signatures(EngineKit.journaled(store).values());
		assertEquals(1, made.size());
		assertEquals("in effect", Collections.emptyMap(), notApplied(e));

		hide(e, sale.get(0), true, T0 + 30);
		assertEquals(0, EngineKit.journaled(store).size());
		assertEquals(Collections.singletonMap("d1", WHOLE), notApplied(e));
		e.flush().join();
		LedgerEngine again = open(store);
		assertEquals("after a restart", Collections.singletonMap("d1", WHOLE), notApplied(again));
		assertEquals("from the journal alone", Collections.singletonMap("d1", WHOLE), notApplied(open(EngineKit.withoutDerived(store))));

		hide(again, sale.get(0), false, T0 + 40);
		assertEquals("counts again", made, EngineKit.signatures(EngineKit.journaled(store).values()));
		assertEquals(Collections.emptyMap(), notApplied(again));

		// hidden once more, and the player takes the answer back meanwhile: nothing is left to list
		hide(again, sale.get(0), true, T0 + 50);
		assertEquals(Collections.singletonMap("d1", WHOLE), notApplied(again));
		clock.set(T0 + 60);
		again.apply(A, d.toBuilder().revertedAt(T0 + 60).modifiedAt(T0 + 60).build()).join();
		assertEquals("taken back", Collections.emptyMap(), notApplied(again));
	}

	/** What a purchase of long ago says again when it counts again, after a restart too: its item is calculated again. */
	@Test
	public void aTradeHiddenLongAgoCountsAgain() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = open(store);
		List<LedgerRecord> buy = offer("b", PART, true, 2, 1_000, T0);
		e.append(A, buy).join();
		hide(e, buy.get(0), true, T0 + 10);
		assertEquals("{}", EngineKit.lots(e.hotLedger().openLots()).toString());
		clock.set(T0 + 90 * Ledger.DAY_MS);
		e.flush().join();
		LedgerEngine again = open(store);
		hide(again, buy.get(0), false, T0 + 90 * Ledger.DAY_MS + 10);
		assertEquals("{f:b:0|FLIP=2}", EngineKit.lots(again.hotLedger().openLots()).toString());
	}

	private static DecisionRecord takenApart(String sale, long at)
	{
		return DecisionRecord.builder().id("r").account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref("f:" + sale + ":0").from(0L).to(1L)
			.madeAt(at).origin(Origin.USER).tree(RecipeNode.builder().itemId(PART).qty(1).child(RecipeNode.builder().itemId(WHOLE).qty(1).build())
				.weight(700).coProduct(new RecipeNode.CoProduct(OTHER, 1, "m:r.co0", 300)).build()).build();
	}

	private void sameAnew(String what, LedgerStore store, LedgerEngine e) throws Exception
	{
		LedgerEngine fresh = open(EngineKit.withoutDerived(store));
		assertEquals(what, EngineKit.lots(fresh.hotLedger().openLots()), EngineKit.lots(e.hotLedger().openLots()));
		assertEquals(what, notApplied(fresh), notApplied(e));
		assertEquals(what, fresh.totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal().getProfit(),
			e.totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal().getProfit());
	}

	/**
	 * A set is taken apart and one piece written off. The recipe is taken back and chosen again, so the write-off can count again, from
	 * that moment on: a piece sold later isn't that one, here and in every recalculation.
	 */
	@Test
	public void aChoiceCountsFromWhereItCanAgain() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		LedgerEngine e = open(store);
		e.append(A, offer("set", WHOLE, true, 1, 1_000, T0)).join();
		e.append(A, offer("piece", PART, false, 1, 700, T0 + 10)).join();
		clock.set(T0 + 20);
		e.apply(A, takenApart("piece", T0 + 20)).join();
		clock.set(T0 + 30);
		e.apply(A, DecisionRecord.builder().id("w").account(A).type(DecisionType.EDIT).op(DecisionOp.WRITEOFF).ref("m:r.co0").from(0L).to(1L)
			.writeoffMode(WriteoffMode.LOSS).madeAt(T0 + 30).origin(Origin.USER).build()).join();
		clock.set(T0 + 40);
		e.apply(A, takenApart("piece", T0 + 20).toBuilder().revertedAt(T0 + 40).modifiedAt(T0 + 40).build()).join();
		assertEquals("[w]", notApplied(e).keySet().toString());
		clock.set(T0 + 50);
		e.apply(A, takenApart("piece", T0 + 20).toBuilder().modifiedAt(T0 + 50).build()).join();
		assertEquals("{}", notApplied(e).toString());
		clock.set(T0 + 60);
		e.append(A, offer("later", OTHER, false, 1, 400, T0 + 60)).join();
		assertEquals("{}", notApplied(e).toString());
		sameAnew("a sale after it", store, e);
	}

	/** A recipe of a PC whose clock is behind came before what it uses, which was recorded here: it counts once that is here. */
	@Test
	public void aChoiceFromBeforeItsPurchase() throws Exception
	{
		for (boolean restart : new boolean[]{false, true})
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			clock.set(T0 + 100);
			LedgerEngine e = open(store);
			e.append(A, offer("piece", PART, false, 1, 700, T0 + 10)).join();
			e.appendRemote(A, Collections.singletonList(StoredRecord.of(T0 + 100, new int[]{PART, WHOLE, OTHER}, takenApart("piece", T0 + 20)))).join();
			e.settleRemote().join();
			assertEquals("[r]", notApplied(e).keySet().toString());
			if (restart)
			{
				e.flush().join();
				e = open(store);
			}
			clock.set(T0 + 200);
			e.append(A, offer("other", WHOLE, true, 1, 900, T0 + 200)).join();
			assertEquals("bought too late for it", "[r]", notApplied(e).keySet().toString());
			sameAnew("bought too late for it", store, e);
			clock.set(T0 + 300);
			e.append(A, offer("set", WHOLE, true, 1, 1_000, T0)).join();
			assertEquals("{}", notApplied(e).toString());
			sameAnew("the purchase came", store, e);
		}
	}

	private Map<String, Long> held(List<StoredRecord> lines)
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		lines.forEach(l -> store.append(A, Collections.singletonList(l)));
		clock.set(T0 + 100_000);
		LedgerEngine e = open(store);
		assertEquals("the player hears of their own choices only", Collections.emptyMap(), notApplied(e));
		return EngineKit.lots(e.hotLedger().openLots());
	}

	/** The upgrade's answer about old stock doesn't replace what the player said about the same units, whichever came or was dated later. */
	@Test
	public void theAnswerOfTheUpgradeYieldsToThePlayers()
	{
		List<StoredRecord> trades = lines(offer("b", PART, true, 10, 1_000, T0), T0);
		DecisionRecord.DecisionRecordBuilder move = DecisionRecord.builder().account(A).type(DecisionType.EDIT).op(DecisionOp.MOVE).ref("f:b:0");
		StoredRecord own = StoredRecord.of(T0 + 20, new int[]{PART}, move.id("own").from(0L).to(4L).pool(Pool.MERCH).madeAt(T0 + 20).origin(Origin.USER).build());
		List<StoredRecord> alone = new ArrayList<>(trades);
		alone.add(own);
		Map<String, Long> want = held(alone);
		assertEquals("{f:b:0|FLIP=6, f:b:0|MERCH=4}", want.toString());
		for (long at : new long[]{T0 + 10, T0 + 500})
		{
			StoredRecord upgrade = StoredRecord.of(at, new int[]{PART},
				move.id("up").from(0L).to(10L).pool(Pool.PERSONAL).madeAt(at).origin(Origin.MIGRATION).build());
			for (boolean first : new boolean[]{true, false})
			{
				List<StoredRecord> all = new ArrayList<>(trades);
				all.add(first ? upgrade : own);
				all.add(first ? own : upgrade);
				assertEquals("made at " + (at - T0) + ", its line first " + first, want, held(all));
			}
		}
	}

	/** Another PC's upgrade had a 1.x result before one of the fills it names: it gets those units all the same, and nothing else does. */
	@Test
	public void aResultOf1xBeforeItsFills() throws Exception
	{
		List<String> want = null;
		for (long resultAt : new long[]{T0 + 1_000, T0 + 5})
		{
			for (long purchaseAt : new long[]{T0, T0 + 900})
			{
				List<StoredRecord> all = new ArrayList<>();
				all.add(StoredRecord.of(T0, new int[0], AccountRecord.builder().id(A).frozenBefore(T0 + 50).build()));
				all.addAll(lines(offer("b1", PART, true, 10, 1_000, T0), purchaseAt));
				all.addAll(lines(offer("b2", PART, true, 10, 1_100, T0 + 1), T0 + 1));
				all.addAll(lines(offer("s1", PART, false, 10, 1_300, T0 + 20), T0 + 20));
				all.addAll(lines(offer("s2", PART, false, 5, 1_400, T0 + 60), T0 + 60));
				all.add(StoredRecord.of(resultAt, new int[]{PART}, TransactionRecord.builder().id("L1").account(A).type(TxKind.FLIP).method(Method.LEGACY)
					.provenance("legacy@1").input(Leg.of("f:b1:0", 0, 10)).output(Leg.of("f:s1:0", 0, 10)).cost(10_000L).proceeds(13_000L).tax(0)
					.profit(3_000L).openedAt(T0).closedAt(T0 + 20).build()));
				all.sort(Comparator.comparingLong(StoredRecord::getArrivedAt));
				InMemoryLedgerStore store = new InMemoryLedgerStore();
				all.forEach(l -> store.append(A, Collections.singletonList(l)));
				clock.set(T0 + 100_000);
				LedgerEngine e = open(store);
				List<String> got = EngineKit.signatures(EngineKit.journaled(store).values());
				got.add(EngineKit.lots(e.hotLedger().openLots()).toString());
				want = want == null ? got : want;
				assertEquals("the result at " + (resultAt - T0) + ", its purchase at " + (purchaseAt - T0), want, got);
			}
		}
		assertEquals("1.x's result, the later sale, and what is left: " + want, 3, want.size());
		assertEquals("{f:b2:0|FLIP=5}", want.get(2));
	}

	private static StoredRecord of1x(String id, String purchase, long at)
	{
		return StoredRecord.of(at, new int[]{PART}, TransactionRecord.builder().id(id).account(A).type(TxKind.FLIP).method(Method.LEGACY)
			.provenance("legacy@1").input(Leg.of("f:" + purchase + ":0", 0, 10)).output(Leg.of("f:s1:0", 0, 10)).cost(10_000L).proceeds(13_000L).tax(0)
			.profit(3_000L).openedAt(T0).closedAt(T0 + 20).build());
	}

	/** Two PCs' upgrades each had a result of 1.x for the same sale: one of them counts, the same one whatever came first, and all else goes on. */
	@Test
	public void twoResultsOf1xForTheSameUnits() throws Exception
	{
		String want = null;
		for (boolean first : new boolean[]{true, false})
		{
			List<StoredRecord> all = new ArrayList<>();
			all.add(StoredRecord.of(T0, new int[0], AccountRecord.builder().id(A).frozenBefore(T0 + 50).build()));
			all.addAll(lines(offer("b1", PART, true, 10, 1_000, T0), T0));
			all.addAll(lines(offer("b2", PART, true, 10, 1_100, T0 + 1), T0 + 1));
			all.addAll(lines(offer("s1", PART, false, 10, 1_300, T0 + 20), T0 + 20));
			all.add(of1x(first ? "L1" : "L2", first ? "b1" : "b2", T0 + 100));
			all.add(of1x(first ? "L2" : "L1", first ? "b2" : "b1", T0 + 100));
			all.addAll(lines(offer("s2", PART, false, 5, 1_400, T0 + 200), T0 + 200));
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			all.forEach(l -> store.append(A, Collections.singletonList(l)));
			clock.set(T0 + 100_000);
			LedgerEngine e = open(store);
			assertEquals("the account opens", 1, e.snapshot().getPositions().size());
			String got = EngineKit.signatures(EngineKit.journaled(store).values()) + " " + EngineKit.lots(e.hotLedger().openLots());
			want = want == null ? got : want;
			assertEquals(want, got);
		}
	}
}
