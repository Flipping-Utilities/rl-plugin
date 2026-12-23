package com.flippingutilities.v2.storage;

import java.time.Instant;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Journal months are UTC calendar months ("YYYY-MM"), the same everywhere (plugin, site, exports).
 */
public final class Months
{
	public static final String JOURNAL_PREFIX = "journal-";
	public static final String PLAIN_SUFFIX = ".jsonl";
	/** Closed months ({@link com.flippingutilities.v2.storage.columns.MonthFile}). */
	public static final String SEALED_SUFFIX = ".col";
	/** Closed months of 2.0 builds before the release: never read, never deleted ({@link Dirs#recoverLeftovers}). */
	static final String OLD_SEALED_SUFFIX = ".jsonl.gz";
	/** {@code journal-2026-11.x} or {@code .x.y}, but not a copy or a temporary file the store made of one ({@code .torn-5}). */
	private static final Pattern MONTH_FILE = Pattern.compile("journal-\\d{4}-\\d{2}((\\.[a-z0-9]+){1,2})");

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

	/** What people and tools add to the name of a copy or an unfinished download: not a format. */
	private static final Set<String> COPY_SUFFIXES = new HashSet<>(Arrays.asList("bak", "backup", "bkp", "old", "orig", "copy", "save", "saved",
		"tmp", "temp", "part", "partial", "crdownload", "download", "conflict", "swp", "broken", "corrupt", "deleted"));

	/** Whether this is a month's file in a format this build doesn't know: its lines would be missing without a word. */
	static boolean isForeign(String name)
	{
		Matcher m = MONTH_FILE.matcher(name);
		return m.matches() && !m.group(1).equals(PLAIN_SUFFIX) && !m.group(1).equals(SEALED_SUFFIX)
			&& !COPY_SUFFIXES.contains(name.substring(name.lastIndexOf('.') + 1));
	}

	static boolean isOldSealed(String name)
	{
		return MONTH_FILE.matcher(name).matches() && name.endsWith(OLD_SEALED_SUFFIX);
	}

	/** The month of a journal file name ({@code journal-YYYY-MM.jsonl} or {@code .col}), or null for any other name. */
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
