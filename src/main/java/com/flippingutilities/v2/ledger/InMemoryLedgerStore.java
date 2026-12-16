package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Kinds;
import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link LedgerStore} kept in memory: for tests, previews and benchmarks. Positions are 1, 2, 3… per account.
 * Thread-safe (synchronized) so tests may inspect it from another thread.
 */
public class InMemoryLedgerStore implements LedgerStore
{
	private final Map<String, List<StoredRecord>> journals = new LinkedHashMap<>();
	private final Map<String, DerivedState> derived = new LinkedHashMap<>();
	private final List<StoredRecord> profile = new ArrayList<>();

	@Override
	public synchronized List<String> accounts()
	{
		return new ArrayList<>(journals.keySet());
	}

	@Override
	public synchronized List<StoredRecord> append(String account, List<StoredRecord> batch)
	{
		List<StoredRecord> j = journals.computeIfAbsent(account, a -> new ArrayList<>());
		List<StoredRecord> out = new ArrayList<>(batch.size());
		for (StoredRecord r : batch)
		{
			StoredRecord p = r.withPosition(j.size() + 1);
			j.add(p);
			out.add(p);
		}
		return out;
	}

	@Override
	public synchronized void loadHot(String account, YearMonth fromMonth, RecordSink sink)
	{
		for (StoredRecord r : journal(account))
		{
			String k = r.getRecord().kind();
			boolean choice = Kinds.ACCOUNT.equals(k) || Kinds.POLICY.equals(k) || Kinds.DECISION.equals(k);
			if (choice || !month(r.getArrivedAt()).isBefore(fromMonth))
			{
				sink.accept(r);
			}
		}
	}

	@Override
	public synchronized void loadItem(String account, int itemId, RecordSink sink)
	{
		for (StoredRecord r : journal(account))
		{
			if (r.concerns(itemId))
			{
				sink.accept(r);
			}
		}
	}

	@Override
	public synchronized void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink)
	{
		for (StoredRecord r : journal(account))
		{
			YearMonth m = month(r.getArrivedAt());
			if (!m.isBefore(from) && !m.isAfter(to))
			{
				sink.accept(r);
			}
		}
	}

	@Override
	public synchronized void loadAll(String account, RecordSink sink)
	{
		for (StoredRecord r : journal(account))
		{
			sink.accept(r);
		}
	}

	@Override
	public synchronized Optional<DerivedState> loadDerived(String account)
	{
		return Optional.ofNullable(derived.get(account));
	}

	@Override
	public synchronized void saveDerived(String account, DerivedState state)
	{
		derived.put(account, state);
	}

	@Override
	public synchronized List<StoredRecord> appendProfile(List<StoredRecord> batch)
	{
		List<StoredRecord> out = new ArrayList<>(batch.size());
		for (StoredRecord r : batch)
		{
			StoredRecord p = r.withPosition(profile.size() + 1);
			profile.add(p);
			out.add(p);
		}
		return out;
	}

	@Override
	public synchronized void loadProfile(RecordSink sink)
	{
		for (StoredRecord r : profile)
		{
			sink.accept(r);
		}
	}

	/** Number of lines in an account's journal (tests). */
	public synchronized int size(String account)
	{
		return journal(account).size();
	}

	private List<StoredRecord> journal(String account)
	{
		return journals.getOrDefault(account, Collections.emptyList());
	}

	static YearMonth month(long epochMs)
	{
		return YearMonth.from(Instant.ofEpochMilli(epochMs).atOffset(ZoneOffset.UTC));
	}
}
