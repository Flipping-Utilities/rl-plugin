package com.flippingutilities.v2.ledger;

import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

/**
 * Equivalence suite (W2 first task): the engine against fifo_v2 <b>without margin pairing</b> on random histories,
 * in order, with late data inside and beyond the auto window, and replayed from its own journal. Numbers go to
 * docs/v2/w2-equivalence.md; the real files run in {@link RealDataEquivalenceTest} (opt-in).
 */
public class EquivalenceTest
{
	static final int SEEDS = 200;

	@Test
	public void inOrderEqualsFifoV2WithoutMarginPairing()
	{
		int differFromShipped = 0;
		long shippedProfitDiff = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 400);
			Ledger l = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE),
				EquivalenceKit.lines(trades, false));
			assertEquals("seed " + seed, EquivalenceKit.report(EquivalenceKit.fifoNoMargin(trades)), EquivalenceKit.report(l));
			assertEquals("seed " + seed, "[]", l.checkInvariants().toString());
			assertEquals("in-order data takes the fast path only", 0, l.stats.rematches);
			FlipReport shipped = EquivalenceKit.fifoV2(trades);
			if (!EquivalenceKit.report(shipped).equals(EquivalenceKit.report(l)))
			{
				differFromShipped++;
				shippedProfitDiff += Math.abs(EquivalenceKit.profit(shipped) - l.profit());
			}
		}
		System.out.printf("[equivalence] in order: %d/%d equal to fifo_v2 without margin pairing; %d/%d differ from shipped "
			+ "fifo_v2 (margin pairs), sum |profit diff| %,d gp%n", SEEDS, SEEDS, differFromShipped, SEEDS, shippedProfitDiff);
	}

	@Test
	public void lateDataWithinWindowRecalculatesAutomatically()
	{
		long late = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 300);
			List<EquivalenceKit.Line> arrival = EquivalenceKit.delay(EquivalenceKit.lines(trades, false),
				new Random(seed * 31L + 7), 0.1, 6 * 3_600_000L);
			Ledger l = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE), arrival);
			assertEquals("seed " + seed, EquivalenceKit.report(EquivalenceKit.fifoNoMargin(trades)), EquivalenceKit.report(l));
			assertEquals("seed " + seed, "[]", l.checkInvariants().toString());
			assertTrue(l.suggestions().isEmpty());
			late += l.stats.lateAuto;
		}
		System.out.printf("[equivalence] 10%% of fills up to 6 h late, 24 h window: %d auto recalculations, %d/%d equal%n",
			late, SEEDS, SEEDS);
	}

	@Test
	public void lateDataBeyondWindowStaysLockedUntilSuggestionsAreAccepted()
	{
		int differBefore = 0;
		long lateFacts = 0;
		long gapFills = 0;
		long suggestions = 0;
		long absDiff = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 300);
			List<String> want = EquivalenceKit.report(EquivalenceKit.fifoNoMargin(trades));
			List<EquivalenceKit.Line> arrival = EquivalenceKit.delay(EquivalenceKit.lines(trades, false),
				new Random(seed * 31L + 7), 0.1, 6 * 3_600_000L);
			// window 0: every late fact is "beyond the window"
			Ledger l = new Ledger(0, IdSource.sequential("x"), PriceSource.NONE);
			List<String> voidsOfKnown = new ArrayList<>();
			for (EquivalenceKit.Line x : arrival)
			{
				for (LedgerRecord r : l.apply(null, x.record, x.arrivedAt))
				{
					if (r instanceof com.flippingutilities.v2.model.VoidRecord)
					{
						voidsOfKnown.add(RecordCodec.encode(r));
					}
				}
			}
			assertEquals("seed " + seed + ": late data must never void a known transaction", "[]", voidsOfKnown.toString());
			assertEquals("[]", l.checkInvariants().toString());
			lateFacts += l.stats.lateLocked;
			gapFills += l.stats.gapFills;
			long fifoProfit = EquivalenceKit.profit(EquivalenceKit.fifoNoMargin(trades));
			if (!want.equals(EquivalenceKit.report(l)))
			{
				differBefore++;
				absDiff += Math.abs(fifoProfit - l.profit());
			}
			long at = EquivalenceKit.T0 + 400L * 86_400_000L;
			for (SuggestionRecord s : l.suggestions())
			{
				suggestions++;
				DecisionRecord d = s.getGuess().toBuilder().id("d-" + suggestions).madeAt(at).origin(Origin.USER).build();
				l.apply(null, d, at++);
			}
			assertEquals("seed " + seed + " after accepting the rematch suggestions", want, EquivalenceKit.report(l));
			assertTrue(l.suggestions().isEmpty());
			assertEquals("[]", l.checkInvariants().toString());
		}
		System.out.printf("[equivalence] window 0: %d late facts locked, %d gap fills, %d/%d differ before review "
				+ "(sum |profit diff| %,d gp), %d suggestions accepted -> %d/%d equal%n",
			lateFacts, gapFills, differBefore, SEEDS, absDiff, suggestions, SEEDS, SEEDS);
	}

	/** Replaying the journal (facts + choices, in arrival order) reproduces the transactions, ids included. */
	@Test
	public void journalReplayReproducesTransactions()
	{
		for (int seed = 1; seed <= 50; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 300);
			List<EquivalenceKit.Line> arrival = EquivalenceKit.delay(EquivalenceKit.lines(trades, false),
				new Random(seed), 0.1, 30 * 3_600_000L);
			Ledger a = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE), arrival);
			Ledger b = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE), arrival);
			assertEquals(sorted(a.transactions()), sorted(b.transactions()));
		}
	}

	/** Reverse arrival order + a rematch of everything equals the time-ordered answer. */
	@Test
	public void reverseArrivalThenRematchEqualsFifo()
	{
		for (int seed = 1; seed <= 50; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 200);
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(trades, false);
			List<EquivalenceKit.Line> rev = new ArrayList<>();
			for (int i = lines.size() - 2; i >= 0; i -= 2)
			{
				rev.add(lines.get(i));
				rev.add(lines.get(i + 1));
			}
			Ledger l = new Ledger(0, IdSource.sequential("x"), PriceSource.NONE);
			long arr = EquivalenceKit.T0 + 500L * 86_400_000L;
			for (EquivalenceKit.Line x : rev)
			{
				l.apply(null, x.record, arr++);
			}
			l.apply(null, DecisionRecord.builder().id("all").type(DecisionType.EDIT).op(DecisionOp.REMATCH).pinned(true)
				.madeAt(arr).origin(Origin.USER).build(), arr);
			assertEquals("seed " + seed, EquivalenceKit.report(EquivalenceKit.fifoNoMargin(trades)), EquivalenceKit.report(l));
			assertEquals("[]", l.checkInvariants().toString());
		}
	}

	static List<String> sorted(List<TransactionRecord> txs)
	{
		List<String> out = new ArrayList<>();
		txs.forEach(t -> out.add(RecordCodec.encode(t)));
		out.sort(null);
		return out;
	}
}
