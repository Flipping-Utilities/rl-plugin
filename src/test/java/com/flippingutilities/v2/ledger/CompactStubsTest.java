package com.flippingutilities.v2.ledger;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Seeded lots kept in compact form ({@link Stubs}) behave exactly like the same lots seeded as sources: same open
 * lots, same snapshot lists, same derived state, and every later in-order fact journals the same records.
 */
public class CompactStubsTest
{
	private static final int SEEDS = 25;

	@Test
	public void compactStubsMatchStubSources()
	{
		int touchedSome = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			List<Trade> trades = EquivalenceKit.randomTrades(new Random(seed), 300);
			if (seed % 2 == 1)
			{
				// production trade ids are UUIDs: their fill refs are packed
				Random ids = new Random(-seed);
				trades.forEach(t -> t.setId(new UUID(ids.nextLong(), ids.nextLong()).toString()));
			}
			List<EquivalenceKit.Line> lines = EquivalenceKit.lines(trades, false);
			int half = lines.size() / 2;
			Ledger full = EquivalenceKit.feed(new Ledger(Ledger.DAY_MS, IdSource.sequential("p"), PriceSource.NONE),
				lines.subList(0, half));
			Ledger compact = seeded(full, "s" + seed);
			Ledger objects = seeded(full, "s" + seed);
			objects.hydrateAll();
			String where = "seed " + seed;
			assertSameLots(where + " after seeding", compact, objects);
			int applied = 0;
			for (EquivalenceKit.Line x : lines.subList(half, lines.size()))
			{
				if (compact.needsRecalculation(null, x.record) || objects.needsRecalculation(null, x.record))
				{
					assertEquals(where, compact.needsRecalculation(null, x.record), objects.needsRecalculation(null, x.record));
					continue; // the engine runs those on a component ledger
				}
				List<String> a = encode(compact.apply(null, x.record, x.arrivedAt));
				List<String> b = encode(objects.apply(null, x.record, x.arrivedAt));
				assertEquals(where + " at " + RecordCodec.encode(x.record), b, a);
				applied++;
				if (applied % 25 == 0)
				{
					assertSameLots(where + " after " + applied + " lines", compact, objects);
				}
			}
			assertSameLots(where + " at the end", compact, objects);
			if (compact.compactRows() < full.exportLots(null).size())
			{
				touchedSome++;
			}
		}
		assertTrue("in-order facts hydrated some books", touchedSome > 0);
	}

	/** A hot ledger seeded from another's derived state, as the engine reseeds it. */
	private static Ledger seeded(Ledger from, String ids)
	{
		Ledger l = new Ledger(Ledger.DAY_MS, IdSource.sequential(ids), PriceSource.NONE);
		for (TradeRecord t : from.trades().values())
		{
			l.restoreChoice(t);
		}
		l.seedLots(from.exportLots(null));
		for (Ledger.ShortState s : from.exportShorts(null))
		{
			l.seedShort(s.tx, s.saleRef, s.account, s.item, s.qty, s.total, s.tax, s.orderTime, s.tieCreated);
		}
		for (Book b : from.exportBooks(null))
		{
			l.seedBook(b.scope, b.item, b.lastOutflow, b.lateFrom, b.lateAnchors);
		}
		return l;
	}

	private static void assertSameLots(String where, Ledger compact, Ledger objects)
	{
		assertEquals(where + ": invariants", Collections.emptyList(), compact.checkInvariants());
		assertEquals(where + ": invariants", Collections.emptyList(), objects.checkInvariants());
		assertEquals(where + ": open lots", describe(objects.openLots()), describe(compact.openLots()));
		List<Ledger.OpenUnits> flat = new ArrayList<>();
		List<Ledger.StubLots> lazy = new ArrayList<>();
		compact.openLotsForSnapshot(null, flat, lazy);
		for (Ledger.StubLots s : lazy)
		{
			List<Ledger.OpenUnits> sorted = new ArrayList<>(s);
			sorted.sort(java.util.Comparator.comparingLong((Ledger.OpenUnits u) -> u.orderTime).thenComparing(u -> u.ref)
				.thenComparingLong(u -> u.from));
			assertEquals(where + ": lot order", inOrder(sorted), inOrder(s));
			for (Ledger.OpenUnits u : s)
			{
				assertEquals(where, s.account(), u.account);
				assertEquals(where, s.item, u.itemId);
			}
			flat.addAll(s);
		}
		assertEquals(where + ": snapshot lots", describe(objects.openLots()), describe(flat));
		assertEquals(where + ": exported lots", objects.exportLots(null), compact.exportLots(null));
		assertEquals(where + ": unfunded", describe(objects.unfunded()), describe(compact.unfunded()));
	}

	private static List<String> describe(List<Ledger.OpenUnits> lots)
	{
		return lots.stream().map(u -> u.account + "|" + u.itemId + "|" + u.ref + "[" + u.from + "," + u.to + ")" + u.pool + "@"
			+ u.availableAt + "/" + u.orderTime + "/" + u.value()).sorted().collect(Collectors.toList());
	}

	private static List<String> inOrder(List<Ledger.OpenUnits> lots)
	{
		return lots.stream().map(u -> u.ref + "[" + u.from + "," + u.to + ")").collect(Collectors.toList());
	}

	private static List<String> encode(List<LedgerRecord> out)
	{
		return out.stream().map(RecordCodec::encode).collect(Collectors.toList());
	}
}
