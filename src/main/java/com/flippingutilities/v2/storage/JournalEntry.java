package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import java.time.YearMonth;
import lombok.Value;

/** A decoded journal line and where it lives. */
@Value
public class JournalEntry
{
	/** Arrival month (the journal file). */
	YearMonth month;
	/**
	 * Stable, strictly increasing per account in arrival order: {@code monthOrdinal << 40 | byteOffset}, where the
	 * byte offset is counted in the month's uncompressed stream (sealed bytes, then plain bytes). Sealing keeps the
	 * bytes verbatim, so positions never change.
	 */
	long position;
	/** Wall clock when the line was appended (stored as {@code @a} when it differs from the record's own time). */
	long arrivedAt;
	/** Items the line concerns (stored as {@code @i} when not derivable from the record); empty = account-wide. */
	int[] items;
	LedgerRecord record;
	boolean sealed;
	/** Pulled from osrs.cloud (sync v2, {@code @s}): never pushed back. */
	boolean remote;

	public JournalEntry(YearMonth month, long position, long arrivedAt, int[] items, LedgerRecord record, boolean sealed)
	{
		this(month, position, arrivedAt, items, record, sealed, false);
	}

	public JournalEntry(YearMonth month, long position, long arrivedAt, int[] items, LedgerRecord record, boolean sealed,
		boolean remote)
	{
		this.month = month;
		this.position = position;
		this.arrivedAt = arrivedAt;
		this.items = items;
		this.record = record;
		this.sealed = sealed;
		this.remote = remote;
	}

	public long offset()
	{
		return JournalLines.offsetOf(position);
	}
}
