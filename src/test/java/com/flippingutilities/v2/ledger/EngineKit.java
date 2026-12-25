package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/** Helpers to drive a {@link LedgerEngine} over a store and compare it with a plain {@link Ledger}. */
final class EngineKit
{
	private EngineKit()
	{
	}

	/** Shared: a reopened engine must not reuse ids journaled before (production ids are random UUIDs). */
	private static final IdSource IDS = IdSource.sequential("e");

	static LedgerEngine engine(LedgerStore store, AtomicLong clock, long window)
	{
		IdSource ids = IDS;
		return new LedgerEngine(store, LedgerEngine.Options.builder().inline(true).clock(clock::get)
			.autoRematchWindowMs(window).ids(ids).build());
	}

	/** Feeds lines one by one at their arrival time, journaling under the record's account. */
	static void feed(LedgerEngine e, AtomicLong clock, List<EquivalenceKit.Line> lines)
	{
		for (EquivalenceKit.Line x : lines)
		{
			clock.set(Math.max(clock.get(), x.arrivedAt));
			e.append(accountOf(x.record), java.util.Collections.singletonList(x.record)).join();
		}
	}

	static String accountOf(LedgerRecord r)
	{
		if (r instanceof com.flippingutilities.v2.model.FillRecord)
		{
			return ((com.flippingutilities.v2.model.FillRecord) r).getAccount();
		}
		if (r instanceof com.flippingutilities.v2.model.TradeRecord)
		{
			return ((com.flippingutilities.v2.model.TradeRecord) r).getAccount();
		}
		if (r instanceof com.flippingutilities.v2.model.MovementRecord)
		{
			return ((com.flippingutilities.v2.model.MovementRecord) r).getAccount();
		}
		if (r instanceof com.flippingutilities.v2.model.DecisionRecord)
		{
			return ((com.flippingutilities.v2.model.DecisionRecord) r).getAccount();
		}
		return null;
	}

	/** Active transactions in the journals (x minus xv), by id. */
	static Map<String, TransactionRecord> journaled(LedgerStore store) throws IOException
	{
		LiveTransactions<TransactionRecord> live = new LiveTransactions<>();
		for (String a : store.accounts())
		{
			store.loadAll(a, s -> live.add(s.getRecord(), s.getRecord() instanceof TransactionRecord ? (TransactionRecord) s.getRecord() : null));
		}
		Map<String, TransactionRecord> out = new LinkedHashMap<>();
		live.all().forEach(x -> out.put(x.getId(), x));
		return out;
	}

	/** Content signatures (ids and bookkeeping fields dropped), sorted. */
	static List<String> signatures(Iterable<TransactionRecord> txs)
	{
		List<String> out = new ArrayList<>();
		txs.forEach(x -> out.add(RecordCodec.encode(Ledger.signature(x))));
		out.sort(null);
		return out;
	}

	/** Open units by ref|pool → "from-to" runs, sorted. */
	static Map<String, Long> lots(List<Ledger.OpenUnits> units)
	{
		Map<String, Long> out = new TreeMap<>();
		for (Ledger.OpenUnits u : units)
		{
			out.merge(u.ref + "|" + u.pool, u.qty(), Long::sum);
		}
		return out;
	}

	static long unresolvedQty(Ledger l)
	{
		long q = 0;
		for (Ledger.OpenUnits u : l.unfunded())
		{
			q += u.qty();
		}
		return q;
	}

	/** A store whose derived state is never found (forces a rebuild on open). */
	static LedgerStore withoutDerived(LedgerStore s)
	{
		return new LedgerStore()
		{
			public List<String> accounts() throws IOException
			{
				return s.accounts();
			}

			public boolean isHere(String account)
			{
				return s.isHere(account);
			}

			public boolean isAway(String account)
			{
				return s.isAway(account);
			}

			public boolean takesChoices(String account)
			{
				return s.takesChoices(account);
			}

			public List<StoredRecord> append(String account, List<StoredRecord> batch) throws IOException
			{
				return s.append(account, batch);
			}

			public void loadHot(String account, YearMonth fromMonth, RecordSink sink) throws IOException
			{
				s.loadHot(account, fromMonth, sink);
			}

			public void loadItem(String account, int itemId, RecordSink sink) throws IOException
			{
				s.loadItem(account, itemId, sink);
			}

			public void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink) throws IOException
			{
				s.loadMonths(account, from, to, sink);
			}

			public void loadAll(String account, RecordSink sink) throws IOException
			{
				s.loadAll(account, sink);
			}

			public Optional<DerivedState> loadDerived(String account)
			{
				return Optional.empty();
			}

			public void saveDerived(String account, DerivedState state) throws IOException
			{
				s.saveDerived(account, state);
			}

			public List<StoredRecord> appendProfile(List<StoredRecord> batch) throws IOException
			{
				return s.appendProfile(batch);
			}

			public void loadProfile(RecordSink sink) throws IOException
			{
				s.loadProfile(sink);
			}
		};
	}
}
