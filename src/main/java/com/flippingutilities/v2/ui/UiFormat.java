package com.flippingutilities.v2.ui;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * The one number format of the 2.0 sidebar (#127, UX rule 3.5): K/M/B with the same precision everywhere, an
 * explicit + on gains and - on losses, and an em dash for unknown values (never 0). What is drawn in the game and
 * written in the chat formats through here too, so one value reads the same everywhere.
 * <p>
 * Thread safe. The RuneScape fonts have no U+2212 minus sign, so negatives use '-'.
 */
public final class UiFormat
{
	public static final String UNKNOWN = "—";
	public static final String DOT = " · ";

	private static final ThreadLocal<DecimalFormat> GROUPED = ThreadLocal.withInitial(
		() -> new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ENGLISH)));
	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);
	private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
	private static final DateTimeFormatter SHORT_DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);

	private UiFormat()
	{
	}

	/** 1,180,000 */
	public static String exact(long value)
	{
		return GROUPED.get().format(value);
	}

	/** +1,180,000 / -46,000 / 0 */
	public static String signedExact(long value)
	{
		return (value > 0 ? "+" : "") + exact(value);
	}

	/**
	 * Compact amount (profits, totals): below 10,000 exact, then K/M/B with 3 significant digits, truncated so a
	 * value never reads higher than it is: 9,999 · 15.2K · 952K · 4.10M · 1.48B.
	 */
	public static String gp(long value)
	{
		return compact(value, 3, 10_000);
	}

	public static String gp(Long value)
	{
		return value == null ? UNKNOWN : gp(value.longValue());
	}

	/** +952K / -184K / 0 */
	public static String signedGp(long value)
	{
		return (value > 0 ? "+" : "") + gp(value);
	}

	public static String signedGp(Long value)
	{
		return value == null ? UNKNOWN : signedGp(value.longValue());
	}

	/**
	 * A unit price, one digit more precise than {@link #gp}: below 100,000 exact, then 4 significant digits:
	 * 99,999 · 117.5K · 14.65M · 1.402B.
	 */
	public static String price(long value)
	{
		return compact(value, 4, 100_000);
	}

	public static String price(Long value)
	{
		return value == null ? UNKNOWN : price(value.longValue());
	}

	/** Item counts: exact below 10,000 (8,400), then 3 significant digits (18.0K, 400K, 2.10M). */
	public static String qty(long value)
	{
		return compact(value, 3, 10_000);
	}

	private static String compact(long value, int digits, long exactBelow)
	{
		if (value == Long.MIN_VALUE)
		{
			value = Long.MIN_VALUE + 1;
		}
		long abs = Math.abs(value);
		String sign = value < 0 ? "-" : "";
		if (abs < exactBelow)
		{
			return sign + exact(abs);
		}
		if (abs < 1_000_000)
		{
			return sign + scaled(abs, 1_000, "K", digits);
		}
		if (abs < 1_000_000_000)
		{
			return sign + scaled(abs, 1_000_000, "M", digits);
		}
		return sign + scaled(abs, 1_000_000_000L, "B", digits);
	}

	private static String scaled(long abs, long unit, String suffix, int digits)
	{
		long whole = abs / unit;
		int wholeDigits = Long.toString(whole).length();
		int decimals = Math.max(0, digits - wholeDigits);
		if (decimals == 0)
		{
			return whole + suffix;
		}
		long pow = 1;
		for (int i = 0; i < decimals; i++)
		{
			pow *= 10;
		}
		// integer arithmetic: truncation is exact (no 0.1 + 0.2 surprises)
		long frac = (abs % unit) * pow / unit;
		String fracText = Long.toString(frac);
		while (fracText.length() < decimals)
		{
			fracText = "0" + fracText;
		}
		return whole + "." + fracText + suffix;
	}

	/** ROI as "2.4%" (one decimal, signed only when negative), or the unknown dash. */
	public static String percent(Double ratio)
	{
		if (ratio == null || ratio.isNaN() || ratio.isInfinite())
		{
			return UNKNOWN;
		}
		double p = Math.round(ratio * 1000) / 10.0;
		if (p == 0)
		{
			p = 0; // no "-0.0%"
		}
		return String.format(Locale.ENGLISH, "%.1f%%", p);
	}

	/** Durations the way players read them: "now", "4m", "47m", "2h14", "9h", "2d". Null reads as the dash. */
	public static String duration(Long millis)
	{
		if (millis == null)
		{
			return UNKNOWN;
		}
		long ms = Math.max(0, millis);
		long minutes = ms / 60_000;
		if (minutes < 1)
		{
			return "now";
		}
		if (minutes < 60)
		{
			return minutes + "m";
		}
		long hours = minutes / 60;
		if (hours < 10)
		{
			long rem = minutes % 60;
			return rem == 0 ? hours + "h" : hours + "h" + (rem < 10 ? "0" : "") + rem;
		}
		if (hours < 48)
		{
			return hours + "h";
		}
		return (hours / 24) + "d";
	}

	/** "4m ago", "just now". */
	public static String ago(long millis)
	{
		return millis < 60_000 ? "just now" : duration(millis) + " ago";
	}

	/** "~6h" for typical durations, the dash when unknown. */
	public static String approxDuration(Long millis)
	{
		return millis == null ? UNKNOWN : "~" + duration(millis);
	}

	/** GE limit as used/total: "5/8", "2K/2K"; the dash when the limit is unknown. */
	public static String limit(Integer used, Integer total)
	{
		if (total == null || total <= 0)
		{
			return UNKNOWN;
		}
		return compactQty(used == null ? 0 : used) + "/" + compactQty(total);
	}

	/** Counts for tight columns (GE limits, volumes): exact below 1,000, then K/M with 2 significant digits: 2K · 18K · 3.1K. */
	public static String compactQty(long value)
	{
		if (Math.abs(value) < 1000)
		{
			return String.valueOf(value);
		}
		return compact(value, 2, 1000).replaceFirst("\\.0([KMB])$", "$1");
	}

	/** "Sat 12 Dec" */
	/** "12 Mar 2026". */
	public static String date(long at, ZoneId zone)
	{
		return DATE.format(Instant.ofEpochMilli(at).atZone(zone));
	}

	public static String day(LocalDate day)
	{
		return DAY.format(day);
	}

	/** "4 Nov" */
	public static String shortDay(long epochMs, ZoneId zone)
	{
		return SHORT_DAY.format(Instant.ofEpochMilli(epochMs).atZone(zone));
	}

	public static String plural(long n, String one, String many)
	{
		return exact(n) + " " + (n == 1 ? one : many);
	}

	/** Parses "1.4b", "950m", "12k", "12,000" (gp). Null when unreadable. */
	public static Long parseGp(String s)
	{
		if (s == null)
		{
			return null;
		}
		String t = s.trim().toLowerCase(Locale.ROOT).replace(",", "").replace(" ", "").replace("gp", "");
		if (t.isEmpty())
		{
			return null;
		}
		long mult = 1;
		char last = t.charAt(t.length() - 1);
		if (last == 'k' || last == 'm' || last == 'b')
		{
			mult = last == 'k' ? 1_000L : last == 'm' ? 1_000_000L : 1_000_000_000L;
			t = t.substring(0, t.length() - 1);
		}
		try
		{
			return new java.math.BigDecimal(t).multiply(java.math.BigDecimal.valueOf(mult)).setScale(0, java.math.RoundingMode.HALF_UP)
				.longValueExact();
		}
		catch (NumberFormatException | ArithmeticException e)
		{
			return null;
		}
	}
}
