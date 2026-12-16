package com.flippingutilities.v2.selfcheck;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Collects what the self-check report sends: invariant pass/fail counts and operation timings, since the last report.
 * Thread-safe and cheap (a map lookup and an array write), so the engine and the store can record from any thread,
 * whether or not the report is turned on.
 *
 * <p>Names must be metric names ({@code ^[a-z][a-z0-9_.]{0,63}$}, the site's rule): fixed strings in code, never
 * built from account names, items or prices. Anything else is dropped and counted in {@link #droppedNames()}.
 *
 * <p>Seams: W2 records invariants ({@link #invariant}) and the replay/preview timings; W1 the journal load/save
 * timings. The 1.x file load and save are recorded today ({@link #V1_LOAD}, {@link #V1_SAVE}).
 */
public final class SelfCheckMetrics
{
	public static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_.]{0,63}$");
	/** The site accepts at most 64 invariants and 64 timings per report. */
	public static final int MAX_ENTRIES = 64;
	/** Samples kept per timing between reports (the newest ones), so memory stays bounded. */
	static final int MAX_SAMPLES = 512;

	/** Timing names the 2.0 components use (W1 storage, W2 engine). */
	public static final String LEDGER_LOAD = "ledger.load";
	public static final String STORE_SAVE = "store.save";
	public static final String LEDGER_REPLAY = "ledger.replay";
	public static final String LEDGER_PREVIEW = "ledger.preview";
	/** The 1.x files, recorded by DataHandler until the journal store replaces them. */
	public static final String V1_LOAD = "v1.load";
	public static final String V1_SAVE = "v1.save";

	/** One timing's statistics for the report period. */
	public static final class TimingStats
	{
		public final String name;
		public final long count;
		public final double p50Ms;
		public final double p95Ms;
		public final double maxMs;

		TimingStats(String name, long count, double p50Ms, double p95Ms, double maxMs)
		{
			this.name = name;
			this.count = count;
			this.p50Ms = p50Ms;
			this.p95Ms = p95Ms;
			this.maxMs = maxMs;
		}
	}

	/** One invariant's counts for the report period. */
	public static final class InvariantCounts
	{
		public final String name;
		public final long passed;
		public final long failed;

		InvariantCounts(String name, long passed, long failed)
		{
			this.name = name;
			this.passed = passed;
			this.failed = failed;
		}
	}

	/** Everything recorded since the last {@link #drain()}. */
	public static final class Period
	{
		public final List<InvariantCounts> invariants;
		public final List<TimingStats> timings;

		Period(List<InvariantCounts> invariants, List<TimingStats> timings)
		{
			this.invariants = invariants;
			this.timings = timings;
		}

		public long failedInvariants()
		{
			long n = 0;
			for (InvariantCounts c : invariants)
			{
				n += c.failed;
			}
			return n;
		}
	}

	private static final class Samples
	{
		final double[] ms = new double[MAX_SAMPLES];
		long count;
		double max;

		void add(double v)
		{
			ms[(int) (count % MAX_SAMPLES)] = v;
			count++;
			max = Math.max(max, v);
		}
	}

	private final Map<String, long[]> invariants = new LinkedHashMap<>();
	private final Map<String, Samples> timings = new LinkedHashMap<>();
	private long droppedNames;

	public static boolean validName(String name)
	{
		return name != null && NAME.matcher(name).matches();
	}

	/** Records one invariant check. */
	public void invariant(String name, boolean passed)
	{
		invariants(name, passed ? 1 : 0, passed ? 0 : 1);
	}

	/** Records a batch of checks of one invariant. */
	public synchronized void invariants(String name, long passed, long failed)
	{
		if (!validName(name) || passed < 0 || failed < 0)
		{
			droppedNames++;
			return;
		}
		long[] c = invariants.computeIfAbsent(name, k -> new long[2]);
		c[0] += passed;
		c[1] += failed;
	}

	/** Records how long an operation took. */
	public synchronized void timing(String name, double millis)
	{
		if (!validName(name) || !(millis >= 0) || Double.isInfinite(millis))
		{
			droppedNames++;
			return;
		}
		timings.computeIfAbsent(name, k -> new Samples()).add(millis);
	}

	/** Times {@code r} under {@code name} (also when it throws). */
	public void time(String name, Runnable r)
	{
		long start = System.nanoTime();
		try
		{
			r.run();
		}
		finally
		{
			timing(name, (System.nanoTime() - start) / 1e6);
		}
	}

	public synchronized long droppedNames()
	{
		return droppedNames;
	}

	/** Returns everything recorded since the last call and starts a new period. */
	public synchronized Period drain()
	{
		List<InvariantCounts> inv = new ArrayList<>();
		for (Map.Entry<String, long[]> e : invariants.entrySet())
		{
			inv.add(new InvariantCounts(e.getKey(), e.getValue()[0], e.getValue()[1]));
		}
		// failures first, then the most checked, so truncation never hides a failing invariant
		inv.sort(Comparator.comparingLong((InvariantCounts c) -> -c.failed).thenComparingLong(c -> -(c.passed + c.failed)));
		if (inv.size() > MAX_ENTRIES)
		{
			inv = new ArrayList<>(inv.subList(0, MAX_ENTRIES));
		}

		List<TimingStats> tim = new ArrayList<>();
		for (Map.Entry<String, Samples> e : timings.entrySet())
		{
			Samples s = e.getValue();
			int n = (int) Math.min(s.count, MAX_SAMPLES);
			double[] sorted = Arrays.copyOf(s.ms, n);
			Arrays.sort(sorted);
			tim.add(new TimingStats(e.getKey(), s.count, percentile(sorted, 0.50), percentile(sorted, 0.95), s.max));
		}
		tim.sort(Comparator.comparingLong((TimingStats t) -> -t.count));
		if (tim.size() > MAX_ENTRIES)
		{
			tim = new ArrayList<>(tim.subList(0, MAX_ENTRIES));
		}
		invariants.clear();
		timings.clear();
		return new Period(inv, tim);
	}

	/** Nearest-rank percentile of sorted samples. */
	static double percentile(double[] sorted, double p)
	{
		if (sorted.length == 0)
		{
			return 0;
		}
		int rank = (int) Math.ceil(p * sorted.length);
		return sorted[Math.max(0, Math.min(sorted.length - 1, rank - 1))];
	}
}
