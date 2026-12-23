package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.LedgerRecord;
import java.util.Arrays;
import java.util.Collection;

/**
 * Which lines of a month a read wants. What it leaves out is mostly not even decompressed, so a read asks for no more
 * than it needs.
 */
public final class RowFilter
{
	/** Every line. */
	public static final RowFilter ALL = new RowFilter(RowKind.EVERYTHING, null, 0, false);
	/** Every line with its text (a backup, a check). */
	public static final RowFilter LINES = new RowFilter(RowKind.EVERYTHING, null, 0, true);
	/** The account, policy and decision lines. */
	public static final RowFilter CHOICES = new RowFilter(RowKind.CHOICES, null, 0, false);
	/** What period totals need: transactions, voids, and lines that aren't known to be anything else. */
	public static final RowFilter RESULTS = new RowFilter(RowKind.RESULTS, null, 0, false);

	/** {@link RowKind} class bits. */
	final int classes;
	/** Sorted; null for every item. */
	private final int[] items;
	/** Lines starting before this offset of the month's stream are left out. */
	final long from;
	/** Whether the lines' text is wanted besides their records. */
	final boolean text;

	private RowFilter(int classes, int[] items, long from, boolean text)
	{
		this.classes = classes;
		this.items = items;
		this.from = from;
		this.text = text;
	}

	/** The lines concerning any of the items. */
	public static RowFilter items(Collection<Integer> items)
	{
		return new RowFilter(RowKind.EVERYTHING, items.stream().mapToInt(Integer::intValue).sorted().toArray(), 0, false);
	}

	/** The lines from an offset of the month's stream on. */
	public static RowFilter from(long offset)
	{
		return new RowFilter(RowKind.EVERYTHING, null, offset, false);
	}

	/** {@link #LINES} of a month's last row group. */
	static RowFilter linesOf(MonthFile.Group last)
	{
		return new RowFilter(RowKind.EVERYTHING, null, last.offset, true);
	}

	public long from()
	{
		return from;
	}

	/** Whether the read wants this record at this offset, under these items (null: a line that doesn't decode). */
	public boolean wants(LedgerRecord r, long offset, int[] lineItems)
	{
		return offset >= from && (classes & RowKind.classOf(r)) != 0 && wantsAny(lineItems);
	}

	/**
	 * False for a line whose text shows it is of a kind this read leaves out: it needn't be decoded. (The codec writes the
	 * kind first; anything else is decoded to know.)
	 */
	public boolean mayWant(String line)
	{
		if (classes == RowKind.EVERYTHING || line.length() < 8 || !line.startsWith("{\"k\":\"") || line.charAt(7) != '"')
		{
			return true;
		}
		switch (line.charAt(6))
		{
			case 't':
			case 'f':
			case 'm':
				return (classes & RowKind.FACTS) != 0;
			case 'x':
				return (classes & RowKind.RESULTS) != 0;
			case 'd':
				return (classes & RowKind.CHOICES) != 0;
			default:
				return true;
		}
	}

	boolean wants(int item)
	{
		return items == null || (items.length == 1 ? items[0] == item : Arrays.binarySearch(items, item) >= 0);
	}

	boolean wantsAny(int[] lineItems)
	{
		if (items == null)
		{
			return true;
		}
		for (int i : lineItems)
		{
			if (wants(i))
			{
				return true;
			}
		}
		return false;
	}
}
