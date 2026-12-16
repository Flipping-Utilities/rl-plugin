package com.flippingutilities.v2.storage;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;

/**
 * Journal months are UTC calendar months ("YYYY-MM"), the same everywhere (plugin, site, exports).
 */
public final class Months
{
	public static final String JOURNAL_PREFIX = "journal-";
	public static final String PLAIN_SUFFIX = ".jsonl";
	public static final String SEALED_SUFFIX = ".jsonl.gz";

	private Months()
	{
	}

	public static YearMonth of(long epochMs)
	{
		return YearMonth.from(Instant.ofEpochMilli(epochMs).atZone(ZoneOffset.UTC));
	}

	public static long startMs(YearMonth m)
	{
		return m.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
	}

	public static long endMs(YearMonth m)
	{
		return startMs(m.plusMonths(1));
	}

	public static String plainName(YearMonth m)
	{
		return JOURNAL_PREFIX + m + PLAIN_SUFFIX;
	}

	public static String sealedName(YearMonth m)
	{
		return JOURNAL_PREFIX + m + SEALED_SUFFIX;
	}

	/** The month of a journal file name ({@code journal-YYYY-MM.jsonl[.gz]}), or null for any other name. */
	public static YearMonth parseFileName(String name)
	{
		if (!name.startsWith(JOURNAL_PREFIX))
		{
			return null;
		}
		String rest;
		if (name.endsWith(SEALED_SUFFIX))
		{
			rest = name.substring(JOURNAL_PREFIX.length(), name.length() - SEALED_SUFFIX.length());
		}
		else if (name.endsWith(PLAIN_SUFFIX))
		{
			rest = name.substring(JOURNAL_PREFIX.length(), name.length() - PLAIN_SUFFIX.length());
		}
		else
		{
			return null;
		}
		try
		{
			return YearMonth.parse(rest);
		}
		catch (DateTimeParseException e)
		{
			return null;
		}
	}
}
