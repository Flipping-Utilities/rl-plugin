package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.A;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.H;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.HERB;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.POT;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.T;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.WHIP;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.recipe;
import static com.flippingutilities.v2.ledger.EngineReviewRegressionTest.trade;
import static org.junit.Assert.assertEquals;

/** {@code LedgerEngine.components}: every kind of tie between items is followed to a fixpoint. */
public class EngineComponentsTest
{
	/**
	 * A multi-item legacy result ties WHIP and HERB, and a recipe decision ties HERB and POT. A recalculation of WHIP
	 * must gather POT too: the legacy tie brings in HERB, whose recipe tie then brings in POT.
	 */
	@Test
	public void legacyTieThenRecipeTieIsOneComponent()
	{
		InMemoryLedgerStore store = new InMemoryLedgerStore();
		AtomicLong clock = new AtomicLong(T);
		long fz = T + 9 * H;
		List<StoredRecord> lines = new ArrayList<>();
		lines.add(StoredRecord.of(T, new int[0], AccountRecord.builder().id(A).frozenBefore(fz).build()));
		add(lines, trade("bw", WHIP, true, 10, 10_000_000, T + H), WHIP);
		add(lines, trade("sh", HERB, false, 10, 12_000_000, T + 2 * H), HERB);
		// a v1 combination result over two items (frozen, kept as journaled)
		lines.add(StoredRecord.of(fz, new int[]{HERB, WHIP}, TransactionRecord.builder().id("L1").account(A).type(TxKind.FLIP)
			.method(Method.LEGACY).provenance("legacy@1").input(Leg.of("f:bw:0", 0, 10)).output(Leg.of("f:sh:0", 0, 10))
			.cost(10_000_000L).proceeds(12_000_000L).tax(0).profit(2_000_000L).openedAt(T + H).closedAt(T + 2 * H)
			.createdAt(fz).build()));
		store.append(A, lines);
		clock.set(T + 20 * H);
		LedgerEngine e = EngineKit.engine(store, clock, Ledger.DAY_MS);
		e.open().join();
		e.append(A, trade("b1", HERB, true, 20, 2000, T + 10 * H)).join();
		clock.set(T + 21 * H);
		e.append(A, trade("s1", POT, false, 10, 10000, T + 21 * H)).join();
		clock.set(T + 22 * H);
		e.apply(A, recipe("d1", POT, "f:s1:0", 0, 10, 10, 20, T + 22 * H), POT, HERB).join();

		Set<Integer> all = new TreeSet<>(java.util.Arrays.asList(HERB, POT, WHIP));
		for (int seed : new int[]{WHIP, HERB, POT})
		{
			List<Set<Integer>> comps = e.components(A, Collections.singleton(seed)).join();
			assertEquals("from " + seed, Collections.singletonList(all), comps);
		}
	}

	private static void add(List<StoredRecord> lines, List<LedgerRecord> rs, int item)
	{
		for (LedgerRecord r : rs)
		{
			lines.add(StoredRecord.of(((com.flippingutilities.v2.model.FillRecord) (rs.get(1))).getAtMax(), new int[]{item}, r));
		}
	}
}
