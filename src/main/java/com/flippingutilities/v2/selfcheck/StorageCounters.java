package com.flippingutilities.v2.selfcheck;

/**
 * Storage health for the self-check report, summed over every account store. Seam for W1: its {@code StorageHealth}
 * counters are cumulative across sessions (persisted in each account.json), so this reports cumulative totals and
 * the reporter sends the change since its last report.
 *
 * <p>Suggested mapping from W1's {@code StorageHealth.Event}:
 * <ul>
 *     <li>{@code corruptLines} = MALFORMED_LINE + INVALID_RECORD;</li>
 *     <li>{@code repairedTails} = TORN_TAIL_REPAIRED;</li>
 *     <li>{@code failedLoads} = MONTH_DAMAGED + STATE_UNREADABLE + LOTS_UNREADABLE + SEAL_VERIFY_FAILED + V1_UNREADABLE;</li>
 *     <li>{@code journalBytes} = sum of {@code AccountStore.bytesOnDisk()}.</li>
 * </ul>
 * W1 should also call {@code SelfCheckReporter.onCorruption()} when one of those events happens, so the report goes
 * out right away instead of the next day.
 */
public interface StorageCounters
{
	/** No journal store yet (1.x files only): every counter is zero. */
	StorageCounters NONE = () -> new Snapshot(0, 0, 0, 0);

	Snapshot snapshot();

	final class Snapshot
	{
		public final long corruptLines;
		public final long repairedTails;
		public final long failedLoads;
		public final long journalBytes;

		public Snapshot(long corruptLines, long repairedTails, long failedLoads, long journalBytes)
		{
			this.corruptLines = corruptLines;
			this.repairedTails = repairedTails;
			this.failedLoads = failedLoads;
			this.journalBytes = journalBytes;
		}

		public long problems()
		{
			return corruptLines + repairedTails + failedLoads;
		}
	}
}
