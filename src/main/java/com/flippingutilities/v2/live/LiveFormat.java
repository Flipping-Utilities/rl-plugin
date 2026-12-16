package com.flippingutilities.v2.live;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.Locale;

/**
 * The one number format of the live loop (UX rule: K/M/B with the same precision everywhere, explicit +/- on
 * profits, and an em dash for unknown values, never 0). Thread safe; every surface (chips, slot footers, chat lines,
 * HUD) formats through here so the same value reads the same everywhere.
 */
public final class LiveFormat
{
	public static final String UNKNOWN = "—";

	private static final ThreadLocal<DecimalFormat> GROUPED = ThreadLocal.withInitial(
		() -> new DecimalFormat("#,##0", DecimalFormatSymbols.getInstance(Locale.ENGLISH)));

	private LiveFormat()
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
	 * Compact gp: below 10,000 exact (9,999), then K / M / B with 3 significant digits (15.2K, 952K, 4.10M, 1.48B).
	 */
	public static String gp(long value)
	{
		long abs = Math.abs(value);
		String sign = value < 0 ? "-" : "";
		if (abs < 10_000)
		{
			return sign + exact(abs);
		}
		if (abs < 1_000_000)
		{
			return sign + scaled(abs, 1_000, "K");
		}
		if (abs < 1_000_000_000)
		{
			return sign + scaled(abs, 1_000_000, "M");
		}
		return sign + scaled(abs, 1_000_000_000L, "B");
	}

	/** +952K / -184K / 0 */
	public static String signedGp(long value)
	{
		return (value > 0 ? "+" : "") + gp(value);
	}

	public static String gp(Long value)
	{
		return value == null ? UNKNOWN : gp(value.longValue());
	}

	public static String signedGp(Long value)
	{
		return value == null ? UNKNOWN : signedGp(value.longValue());
	}

	private static String scaled(long abs, long unit, String suffix)
	{
		// truncate (never round up past what was made) to 3 significant digits
		double v = (double) abs / unit;
		String text;
		if (v >= 100)
		{
			text = Long.toString(abs / unit);
		}
		else if (v >= 10)
		{
			text = trimTo(Math.floor(v * 10) / 10, 1);
		}
		else
		{
			text = trimTo(Math.floor(v * 100) / 100, 2);
		}
		return text + suffix;
	}

	private static String trimTo(double v, int decimals)
	{
		return String.format(Locale.ENGLISH, "%." + decimals + "f", v);
	}

	/** ROI as "4.6%" (one decimal), or the unknown dash. */
	public static String percent(Double ratio)
	{
		if (ratio == null || ratio.isNaN() || ratio.isInfinite())
		{
			return UNKNOWN;
		}
		return String.format(Locale.ENGLISH, "%.1f%%", ratio * 100);
	}

	/** Durations the way players read them: "now", "4m", "47m", "2h14", "9h", "2d". */
	public static String duration(long millis)
	{
		if (millis < 0)
		{
			millis = 0;
		}
		long minutes = millis / 60_000;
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
}
