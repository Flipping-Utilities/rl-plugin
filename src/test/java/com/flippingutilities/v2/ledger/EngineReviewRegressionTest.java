package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Regression tests for the engine findings of the v2.0 correctness review (scratch/v2-poc/REVIEW-V2-CODE.md, B2, B3,
 * M15-M18, L1, L2). Each started as the reviewer's probe.
 */
public class EngineReviewRegressionTest
{
	static final String A = "1000000000000000001";
	static final String B = "1000000000000000002";
	static final long T = EquivalenceKit.T0;
	static final long H = 3_600_000L;
	static final int HERB = 249, POT = 99, WHIP = 4151;

	static List<LedgerRecord> trade(String acct, String id, int item, boolean buy, long qty, long spent, long at)
	{
		return Arrays.asList(
			TradeRecord.builder().id(id).account(acct).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(spent)
				.state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build(),
			FillRecord.builder().tradeId(id).seq(0).account(acct).itemId(item).buy(buy).qty(qty).spent(spent).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
	}

	static List<LedgerRecord> trade(String id, int item, boolean buy, long qty, long spent, long at)
	{
		return trade(A, id, item, buy, qty, spent, at);
	}

	static void feed(Ledger l, List<LedgerRecord> rs, long at)
	{
		for (LedgerRecord r : rs)
		{
			l.apply(A, r, at);
		}
	}

	static DecisionRecord recipe(String id, int pot, String saleRef, long from, long to, long potQty, long herbQty, long at)
	{
		RecipeNode tree = RecipeNode.builder().itemId(pot).qty(potQty).child(RecipeNode.builder().itemId(HERB).qty(herbQty).build()).build();
		return DecisionRecord.builder().id(id).account(A).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref(saleRef).from(from).to(to)
			.tree(tree).pinned(true).madeAt(at).origin(Origin.USER).build();
	}

	static Ledger ledger(String prefix)
	{
		return new Ledger(Ledger.DAY_MS, IdSource.sequential(prefix), PriceSource.NONE);
	}

	static long fillLines(InMemoryLedgerStore store, String account, String tradeId) throws Exception
	{
		long[] n = {0};
		store.loadAll(account, s -> {
			if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getTradeId().equals(tradeId))
			{
				n[0]++;
			}
		});
		return n[0];
	}

	static long lines(InMemoryLedgerStore store, String account, Class<?> type) throws Exception
	{
		long[] n = {0};
		store.loadAll(account, s -> {
			if (type.isInstance(s.getRecord()))
			{
				n[0]++;
			}
		});
		return n[0];
	}

	static List<TransactionRecord> ofKind(Iterable<TransactionRecord> txs, TxKind kind)
	{
		List<TransactionRecord> out = new ArrayList<>();
		for (TransactionRecord x : txs)
		{
			if (x.getType() == kind)
			{
				out.add(x);
			}
		}
		return out;
	}

	static long allTime(LedgerEngine e)
	{
		return e.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
	}

	// ------------------------------------------------------------------ B2

	/** B2: a late fill (and a move) on the higher item of a recipe tie used to NPE in components(). */
	@Test
	public void lateFillOnAnyItemOfATieIsJournaled() throws Exception
	{
		for (int pot : new int[]{POT, 999})
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(T + H);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			e.append(A, trade("b1", HERB, true, 20, 2000, T + H)).join();
			clock.set(T + 3 * H);
			e.append(A, trade("s1", pot, false, 10, 10000, T + 3 * H)).join();
			clock.set(T + 3 * H + 60_000);
			e.apply(A, recipe("d1", pot, "f:s1:0", 0, 10, 10, 20, T + 3 * H + 60_000), pot, HERB).join();
			clock.set(T + 4 * H);
			e.append(A, trade("hz", HERB, false, 5, 750, T + 4 * H)).join();
			clock.set(T + 5 * H);
			e.append(A, trade("hs", HERB, false, 20, 3000, T + 2 * H)).join();
			assertEquals("pot " + pot + ": the late GE sale is journaled", 1, fillLines(store, A, "hs"));
			clock.set(T + 6 * H);
			e.append(A, trade("b2", HERB, true, 5, 500, T + 6 * H)).join();
			e.apply(A, DecisionRecord.builder().id("mv").account(A).type(DecisionType.EDIT).op(DecisionOp.MOVE).ref("f:b2:0")
				.from(0L).to(5L).pool(Pool.MERCH).madeAt(T + 6 * H).origin(Origin.USER).build(), HERB).join();
			assertEquals(Collections.emptyList(), e.hotLedger().checkInvariants());
			// the journal is what one plain ledger holding everything derives
			LedgerEngine re = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
			re.open().join();
			assertEquals("pot " + pot + ": a rebuild repairs nothing", 0, re.stats.repairs);
		}
	}

	/** B2: lines journaled after the derived state on the higher item of a tie (a crash before flush): open(). */
	@Test
	public void openAfterCrashOnAnyItemOfATie()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("b1", HERB, true, 20, 2000, T + H)).join();
		clock.set(T + 3 * H);
		e.append(A, trade("s1", POT, false, 10, 10000, T + 3 * H)).join();
		clock.set(T + 3 * H + 60_000);
		e.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 3 * H + 60_000), POT, HERB).join();
		e.flush().join();
		clock.set(T + 4 * H);
		e.append(A, trade("b2", HERB, true, 5, 500, T + 4 * H)).join();
		LedgerEngine e2 = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e2.open().join();
		assertEquals(5, e2.snapshot().getPositions().get(A).get(HERB).getHeldQty());
	}

	/** B2: two recipes sharing one input (the second's item set holds the herb but not the first's product). */
	@Test
	public void twoRecipesShareAnInput() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("b1", HERB, true, 40, 4000, T + H)).join();
		clock.set(T + 3 * H);
		e.append(A, trade("s1", POT, false, 10, 10000, T + 3 * H)).join();
		e.append(A, trade("s2", 999, false, 10, 10000, T + 3 * H + 1)).join();
		clock.set(T + 4 * H);
		e.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 4 * H), POT, HERB).join();
		e.apply(A, recipe("d2", 999, "f:s2:0", 0, 10, 10, 20, T + 4 * H + 1), 999, HERB).join();
		List<TransactionRecord> recipes = ofKind(EngineKit.journaled(store).values(), TxKind.RECIPE);
		assertEquals(2, recipes.size());
		for (TransactionRecord x : recipes)
		{
			assertEquals(Long.valueOf(2000), x.getCost());
		}
	}

	/**
	 * Found on the real data (accepting a backlog of sure guesses): in one batch, the second recipe rematches a herb flip
	 * the first recipe had just re-made. That void was journaled without item tags, so per-item loads kept the flip alive
	 * and the next rebuild "repaired" the journal. Every void is now indexed under its transaction's items.
	 */
	@Test
	public void batchVoidsAreIndexedUnderTheirItems() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("b1", HERB, true, 70, 7000, T + H)).join();
		clock.set(T + 3 * H);
		e.append(A, trade("s1", POT, false, 10, 10000, T + 3 * H)).join();
		e.append(A, trade("s2", 999, false, 10, 10000, T + 3 * H + 1)).join();
		e.append(A, trade("s3", 998, false, 10, 10000, T + 3 * H + 2)).join();
		e.append(A, trade("hs", HERB, false, 2, 300, T + 3 * H + 3)).join();
		clock.set(T + 4 * H);
		// each recipe takes 20 herbs before the herb sale: d1 and d2 each re-make its flip, the middle one included
		e.applyAll(A, Arrays.asList(recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 4 * H),
			recipe("d2", 999, "f:s2:0", 0, 10, 10, 20, T + 4 * H), recipe("d3", 998, "f:s3:0", 0, 10, 10, 20, T + 4 * H)),
			POT, 999, 998, HERB).join();
		List<TransactionRecord> flips = ofKind(EngineKit.journaled(store).values(), TxKind.FLIP);
		assertEquals("the herb sale is paired once", 1, flips.size());
		assertEquals(60, flips.get(0).getInputs().get(0).getFrom());
		store.loadAll(A, s -> {
			if (s.getRecord() instanceof com.flippingutilities.v2.model.VoidRecord)
			{
				assertTrue("a void is indexed under its items", s.getItems().length > 0);
			}
		});
		long repairs = e.stats.repairs;
		e.rebuild(A).join();
		assertEquals("a rebuild finds the journal as derived", repairs, e.stats.repairs);
	}

	// ------------------------------------------------------------------ B3

	/** B3: a late ingredient sale takes the herbs a recipe used: same result as the time-ordered replay, no throw. */
	@Test
	public void lateIngredientSaleEqualsTimeOrder()
	{
		Ledger l = ledger("x");
		feed(l, trade("b1", HERB, true, 20, 2000, T + H), T + H);
		feed(l, trade("s1", POT, false, 10, 10000, T + 3 * H), T + 3 * H);
		l.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 4 * H), T + 4 * H);
		feed(l, trade("hs", HERB, false, 20, 3000, T + 2 * H), T + 5 * H);
		assertEquals(Collections.emptyList(), l.checkInvariants());

		Ledger r = ledger("y");
		feed(r, trade("b1", HERB, true, 20, 2000, T + H), T + H);
		feed(r, trade("hs", HERB, false, 20, 3000, T + 2 * H), T + 2 * H);
		feed(r, trade("s1", POT, false, 10, 10000, T + 3 * H), T + 3 * H);
		assertEquals(EngineKit.signatures(r.transactions()), EngineKit.signatures(l.transactions()));
		assertEquals("the potion sale is unresolved again", 10, EngineKit.unresolvedQty(l));

		// an account-wide policy recalculates the recipe that can no longer be funded: degraded, not thrown
		long profit = l.profit();
		l.apply(A, PolicyRecord.builder().id("p1").account(A).type(PolicyType.SELL).addPool(Pool.FLIP)
			.since(0).applyTo(ApplyTo.FUTURE_AND_PAST).build(), T + 6 * H);
		assertEquals(profit, l.profit());
		assertEquals(Collections.emptyList(), l.checkInvariants());
	}

	/** B3: the engine journals a real GE sale whose recalculation replays a recipe that lost its ingredients. */
	@Test
	public void engineJournalsLateIngredientSale() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("b1", HERB, true, 20, 2000, T + H)).join();
		clock.set(T + 3 * H);
		e.append(A, trade("s1", 999, false, 10, 10000, T + 3 * H)).join();
		clock.set(T + 4 * H);
		e.apply(A, recipe("d1", 999, "f:s1:0", 0, 10, 10, 20, T + 4 * H), 999, HERB).join();
		clock.set(T + 5 * H);
		e.append(A, trade("hs", HERB, false, 20, 3000, T + 2 * H)).join();
		assertEquals(1, fillLines(store, A, "hs"));
		assertTrue("the recipe is gone, visibly", ofKind(EngineKit.journaled(store).values(), TxKind.RECIPE).isEmpty());
		assertEquals(10L, (long) e.snapshot().getUnresolved().get(A)[0]);
		LedgerEngine re = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
		re.open().join();
		assertEquals("a rebuild finds the same", 0, re.stats.repairs);
	}

	/** B3: a refused decision leaves the ledger exactly as it was (also an edit of a decision already in force). */
	@Test
	public void refusedRecipeChangesNothing()
	{
		Ledger l = ledger("x");
		feed(l, trade("b1", HERB, true, 20, 2000, T + H), T + H);
		feed(l, trade("s1", POT, false, 10, 10000, T + 3 * H), T + 3 * H);
		feed(l, trade("s2", 999, false, 10, 10000, T + 3 * H + 1), T + 3 * H + 1);
		l.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 4 * H), T + 4 * H);
		List<String> sig = EngineKit.signatures(l.transactions());
		Map<String, Long> lots = EngineKit.lots(l.openLots());
		long profit = l.profit();
		long unresolved = EngineKit.unresolvedQty(l);
		// no herb left for a second recipe
		try
		{
			l.apply(A, recipe("d2", 999, "f:s2:0", 0, 10, 10, 20, T + 5 * H), T + 5 * H);
			fail("refused");
		}
		catch (LedgerException expected)
		{
			// refused
		}
		// an edit of d1 to an ingredient never bought
		RecipeNode other = RecipeNode.builder().itemId(POT).qty(10).child(RecipeNode.builder().itemId(12345).qty(1).build()).build();
		try
		{
			l.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 6 * H).toBuilder().tree(other).build(), T + 6 * H);
			fail("refused");
		}
		catch (LedgerException expected)
		{
			// refused
		}
		assertEquals(sig, EngineKit.signatures(l.transactions()));
		assertEquals(lots, EngineKit.lots(l.openLots()));
		assertEquals(profit, l.profit());
		assertEquals(unresolved, EngineKit.unresolvedQty(l));
		assertEquals(Collections.emptyList(), l.checkInvariants());
		// and the ledger goes on: a new herb buy funds the second recipe
		feed(l, trade("b2", HERB, true, 20, 2000, T + 2 * H), T + 7 * H);
		l.apply(A, recipe("d2", 999, "f:s2:0", 0, 10, 10, 20, T + 8 * H), T + 8 * H);
		assertEquals(2, ofKind(l.transactions(), TxKind.RECIPE).size());
		assertEquals(Collections.emptyList(), l.checkInvariants());
	}

	/** B3: an account-wide policy after the late ingredient sale applies, and a rebuild repairs nothing. */
	@Test
	public void widePolicyAfterDegradedRecipe() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("w1", 2, true, 10, 1000, T + H)).join();
		e.append(A, trade("b1", HERB, true, 20, 2000, T + H)).join();
		clock.set(T + 3 * H);
		e.append(A, trade("s1", 999, false, 10, 10000, T + 3 * H)).join();
		e.append(A, trade("w2", 2, false, 10, 900, T + 3 * H)).join();
		clock.set(T + 4 * H);
		e.apply(A, recipe("d1", 999, "f:s1:0", 0, 10, 10, 20, T + 4 * H), 999, HERB).join();
		clock.set(T + 5 * H);
		e.append(A, trade("hs", HERB, false, 20, 3000, T + 2 * H)).join();
		clock.set(T + 6 * H);
		e.apply(A, PolicyRecord.builder().id("p1").account(A).type(PolicyType.PRODUCED).producedMode(ProducedMode.ZERO)
			.since(0).applyTo(ApplyTo.FUTURE_AND_PAST).build()).join();
		assertEquals(1, lines(store, A, PolicyRecord.class));
		int active = EngineKit.journaled(store).size();
		long profit = allTime(e);
		LedgerEngine re = EngineKit.engine(EngineKit.withoutDerived(store), clock, Ledger.DAY_MS);
		re.open().join();
		assertEquals(0, re.stats.repairs);
		assertEquals(active, EngineKit.journaled(store).size());
		assertEquals(profit, allTime(re));
		assertEquals(Collections.emptyList(), re.hotLedger().checkInvariants());
	}

	/** B3: an account-wide choice that fails on one component is not journaled, and nothing of it stays in force. */
	@Test
	public void failedWideChoiceLeavesNothing() throws Exception
	{
		AtomicBoolean broken = new AtomicBoolean(false);
		int bad = 9999;
		PriceSource prices = (item, at) -> {
			if (broken.get() && item == bad)
			{
				throw new IllegalStateException("price source down");
			}
			return 100L;
		};
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + H);
		LedgerEngine e = new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get)
			.ids(IdSource.sequential("w")).prices(prices).build());
		e.open().join();
		// two items with a missing buy each: a "produced at market value" policy changes both
		e.append(A, trade("s1", WHIP, false, 5, 5000, T + H)).join();
		e.append(A, trade("s2", bad, false, 5, 5000, T + H + 1)).join();
		clock.set(T + 2 * H);
		long profit = allTime(e);
		Map<String, TransactionRecord> before = EngineKit.journaled(store);
		long[] unresolved = e.snapshot().getUnresolved().get(A).clone();
		broken.set(true);
		PolicyRecord p = PolicyRecord.builder().id("p1").account(A).type(PolicyType.PRODUCED).producedMode(ProducedMode.MARKET)
			.since(0).applyTo(ApplyTo.FUTURE_AND_PAST).build();
		try
		{
			e.apply(A, p).join();
			fail("the second component fails");
		}
		catch (CompletionException expected)
		{
			// failed
		}
		assertEquals("the policy line is not journaled", 0, lines(store, A, PolicyRecord.class));
		assertEquals(EngineKit.signatures(before.values()), EngineKit.signatures(EngineKit.journaled(store).values()));
		assertEquals(profit, allTime(e));
		assertEquals(unresolved[0], e.snapshot().getUnresolved().get(A)[0]);
		assertEquals(Collections.emptyList(), e.hotLedger().checkInvariants());
		// once the cause is gone the same choice applies in full
		broken.set(false);
		e.apply(A, p).join();
		assertEquals(1, lines(store, A, PolicyRecord.class));
		assertEquals(2, ofKind(EngineKit.journaled(store).values(), TxKind.PRODUCED).size());
	}

	// ------------------------------------------------------------------ M15

	/** M15: a later decision on part of a recipe sale scales the ingredients of the part the recipe still makes. */
	@Test
	public void recipeSubRangeScalesTheTree()
	{
		Ledger l = ledger("x");
		feed(l, trade("b1", HERB, true, 40, 4000, T + H), T + H);
		feed(l, trade("s1", POT, false, 10, 10000, T + 3 * H), T + 3 * H);
		l.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 4 * H), T + 4 * H);
		DecisionRecord half = DecisionRecord.builder().id("d2").account(A).type(DecisionType.EDIT).op(DecisionOp.PRODUCED)
			.ref("f:s1:0").from(0L).to(5L).producedMode(ProducedMode.NONE).pinned(true).madeAt(T + 5 * H).origin(Origin.USER).build();
		l.apply(A, half, T + 5 * H);
		List<TransactionRecord> r = ofKind(l.transactions(), TxKind.RECIPE);
		assertEquals(1, r.size());
		assertEquals(Long.valueOf(1000), r.get(0).getCost());
		assertEquals(10, r.get(0).getTree().getChildren().get(0).getQty());
		assertEquals(30, EngineKit.lots(l.openLots()).get("f:b1:0|FLIP").longValue());
		l.apply(A, half.toBuilder().revertedAt(T + 6 * H).build(), T + 6 * H);
		l.apply(A, half.toBuilder().id("d3").from(3L).to(5L).madeAt(T + 7 * H).build(), T + 7 * H);
		long herbs = 0, cost = 0;
		for (TransactionRecord x : ofKind(l.transactions(), TxKind.RECIPE))
		{
			herbs += x.getTree().getChildren().get(0).getQty();
			cost += x.getCost();
		}
		assertEquals("8 potions use 16 herbs", 16, herbs);
		assertEquals(1600, cost);
		assertEquals(Collections.emptyList(), l.checkInvariants());
	}

	// ------------------------------------------------------------------ M16

	/** M16: per-item period totals and the last sale after a reopen. */
	@Test
	public void totalsByItemAfterReopen()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + 30 * H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		clock.set(T + 31 * H);
		e.append(A, trade("b1", WHIP, true, 10, 10_000_000, T + 31 * H)).join();
		clock.set(T + 32 * H);
		e.append(A, trade("s1", WHIP, false, 5, 6_000_000, T + 32 * H)).join();
		clock.set(T + 33 * H);
		e.flush().join();
		LedgerEngine e2 = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e2.open().join();
		PeriodTotals day = e2.totals(T + 24 * H, T + 48 * H, null).join();
		assertEquals(Collections.singleton(WHIP), day.getByItem().keySet());
		assertNotNull(e2.snapshot().getPositions().get(A).get(WHIP).getLastSale());
	}

	// ------------------------------------------------------------------ M17

	/** M17: previewAll of two account-wide choices is what applyAll does. */
	@Test
	public void previewAllEqualsApplyAll()
	{
		long[] deltas = new long[4];
		for (int pass = 0; pass < 2; pass++)
		{
			InMemoryLedgerStore store = new InMemoryLedgerStore();
			AtomicLong clock = new AtomicLong(T + H);
			LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
			e.append(A, trade("b1", WHIP, true, 10, 10_000_000, T + H)).join();
			clock.set(T + 2 * H);
			e.append(A, trade("s1", WHIP, false, 10, 12_000_000, T + 2 * H)).join();
			clock.set(T + 3 * H);
			List<LedgerRecord> pols = Arrays.asList(
				PolicyRecord.builder().id("p1").account(A).type(PolicyType.POOL).pool(Pool.MERCH).since(0).applyTo(ApplyTo.FUTURE_AND_PAST).build(),
				PolicyRecord.builder().id("p2").account(A).type(PolicyType.SELL).addPool(Pool.MERCH).since(0).applyTo(ApplyTo.FUTURE_AND_PAST).build());
			long before = allTime(e);
			Preview p = pass == 0 ? e.previewAll(A, pols).join() : e.applyAll(A, pols).join();
			deltas[2 * pass] = p.getProfitDelta();
			deltas[2 * pass + 1] = p.getUnresolvedQtyDelta();
			if (pass == 1)
			{
				assertEquals("the preview is the ledger change", p.getProfitDelta(), allTime(e) - before);
			}
		}
		assertEquals(deltas[0], deltas[2]);
		assertEquals(deltas[1], deltas[3]);
	}

	// ------------------------------------------------------------------ M18

	/** M18: undoing a rematch brings back the unpinned decisions it dropped. */
	@Test
	public void undoRematchRestoresDroppedDecisions()
	{
		Ledger l = ledger("x");
		feed(l, trade("s1", WHIP, false, 10, 12_000_000, T + 2 * H), T + 2 * H);
		l.apply(A, DecisionRecord.builder().id("d1").account(A).type(DecisionType.ANSWER).op(DecisionOp.PRODUCED).ref("f:s1:0")
			.from(0L).to(10L).producedMode(ProducedMode.ZERO).madeAt(T + 3 * H).origin(Origin.USER).build(), T + 3 * H);
		long before = l.profit();
		assertTrue(before > 0);
		DecisionRecord r = DecisionRecord.builder().id("r1").account(A).type(DecisionType.EDIT).op(DecisionOp.REMATCH).itemId(WHIP)
			.pinned(true).madeAt(T + 4 * H).origin(Origin.USER).build();
		l.apply(A, r, T + 4 * H);
		assertEquals(0, l.profit());
		l.apply(A, r.toBuilder().revertedAt(T + 5 * H).build(), T + 5 * H);
		assertEquals(before, l.profit());
		assertEquals(Collections.emptyList(), l.checkInvariants());
	}

	// ------------------------------------------------------------------ L1 / L2

	/** L1: creating a group with a hybrid account keeps its frozen v1 results. */
	@Test
	public void groupKeepsFrozenLegacyResults() throws Exception
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T);
		long fz = T + 9 * H;
		List<StoredRecord> a = new ArrayList<>();
		a.add(StoredRecord.of(T, new int[0], AccountRecord.builder().id(A).frozenBefore(fz).build()));
		for (LedgerRecord r : trade("b1", WHIP, true, 10, 10_000_000, T + H))
		{
			a.add(StoredRecord.of(T + H, new int[]{WHIP}, r));
		}
		for (LedgerRecord r : trade("s1", WHIP, false, 10, 12_000_000, T + 2 * H))
		{
			a.add(StoredRecord.of(T + 2 * H, new int[]{WHIP}, r));
		}
		a.add(StoredRecord.of(fz, new int[]{WHIP}, TransactionRecord.builder().id("L1").account(A).type(TxKind.FLIP)
			.method(Method.LEGACY).provenance("legacy@1").input(Leg.of("f:b1:0", 0, 10)).output(Leg.of("f:s1:0", 0, 10))
			.cost(10_000_000L).proceeds(12_000_000L).tax(240_000).profit(1_760_000L).openedAt(T + H).closedAt(T + 2 * H).createdAt(fz).build()));
		store.append(A, a);
		List<StoredRecord> bl = new ArrayList<>();
		for (LedgerRecord r : trade(B, "sb", WHIP, false, 4, 4_800_000, T + 3 * H))
		{
			bl.add(StoredRecord.of(T + 3 * H, new int[]{WHIP}, r));
		}
		store.append(B, bl);
		clock.set(T + 20 * H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		assertEquals(1_760_000L, allTime(e));
		e.append(A, Collections.singletonList(GroupRecord.builder().id("g1").name("g").member(A).member(B).build())).join();
		Map<String, TransactionRecord> j = EngineKit.journaled(store);
		assertTrue("the v1 result stays", j.containsKey("L1"));
		assertEquals(1_760_000L, allTime(e));
		assertEquals("B's sale is a missing buy, not funded by units v1 used", 4L, (long) e.snapshot().getUnresolved().get(B)[0]);
		assertEquals(Collections.emptyList(), e.hotLedger().checkInvariants());
	}

	/** L2: legacy results pulled from another device are applied and journaled. */
	@Test
	public void remoteLegacyResultsAreApplied()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T + 30 * H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		List<StoredRecord> lines = new ArrayList<>();
		for (LedgerRecord r : trade("b1", WHIP, true, 10, 10_000_000, T + H))
		{
			lines.add(StoredRecord.of(T + H, new int[]{WHIP}, r));
		}
		for (LedgerRecord r : trade("s1", WHIP, false, 10, 12_000_000, T + 2 * H))
		{
			lines.add(StoredRecord.of(T + 2 * H, new int[]{WHIP}, r));
		}
		lines.add(StoredRecord.of(T + 3 * H, new int[0], AccountRecord.builder().id(A).frozenBefore(T + 3 * H).build()));
		lines.add(StoredRecord.of(T + 3 * H, new int[]{WHIP}, TransactionRecord.builder().id("L1").account(A).type(TxKind.FLIP)
			.method(Method.LEGACY).provenance("legacy@1").input(Leg.of("f:b1:0", 0, 10)).output(Leg.of("f:s1:0", 0, 10))
			.cost(10_000_000L).proceeds(12_000_000L).tax(240_000).profit(1_760_000L).openedAt(T + H).closedAt(T + 2 * H).build()));
		lines.add(StoredRecord.of(T + 3 * H, new int[0], TransactionRecord.builder().id("L2").account(A).type(TxKind.FLIP)
			.method(Method.LEGACY).provenance("legacy@1").cost(1L).proceeds(100L).tax(0).profit(99L).closedAt(T + 2 * H).build()));
		List<StoredRecord> j = e.appendRemote(A, lines).join();
		// journaled as pulled; the pull's end settles what they touch
		e.settleRemote().join();
		long legacy = j.stream().filter(s -> s.getRecord() instanceof TransactionRecord
			&& ((TransactionRecord) s.getRecord()).getMethod() == Method.LEGACY).count();
		assertEquals(2, legacy);
		assertEquals(1_760_099L, allTime(e));
		assertFalse("v1 used the buy", EngineKit.lots(e.hotLedger().openLots()).containsKey("f:b1:0|FLIP"));
	}
}
