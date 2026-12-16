package com.flippingutilities.v2.selfcheck;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Builds the self-check report body for {@code POST /api/plugin/v1/selfcheck} (prices.osrs.cloud
 * docs/plugin-selfcheck.md, schema 1). Pure: everything comes from {@link Inputs}.
 *
 * <p>The schema has no field for an account name, account hash, RSN, item, price or trade, and this class has no way
 * to put one in: names come only from {@link SelfCheckMetrics} (metric-name pattern), the rest are counts and
 * version strings that are checked against the site's patterns and left out when they don't match.
 */
public final class SelfCheckReport
{
	public static final int SCHEMA = 1;
	public static final int MAX_BYTES = 16 * 1024;
	private static final Pattern VERSION = Pattern.compile("^[0-9A-Za-z.+_-]{1,32}$");

	/** What goes into one report. */
	public static final class Inputs
	{
		public String installId;
		public String pluginVersion;
		/** "release" / "beta" / "dev". */
		public String channel;
		/** "osrs" / "osrs-hc" / "rs3", or null. */
		public String game;
		public String runeliteVersion;
		public String javaVersion;
		/** {@code os.name}, mapped to the site's values. */
		public String osName;
		public long uptimeSeconds = -1;
		public int accountCount = -1;
		public SelfCheckMetrics.Period period;
		public long heapUsedBytes = -1;
		public long heapMaxBytes = -1;
		/** Storage problems since the last report, and the journal size now; null when there is no journal store. */
		public StorageCounters.Snapshot storageDelta;
	}

	private SelfCheckReport()
	{
	}

	public static JsonObject build(Inputs in)
	{
		JsonObject o = new JsonObject();
		o.addProperty("schema", SCHEMA);
		o.addProperty("installId", in.installId);
		o.addProperty("pluginVersion", versionOr(in.pluginVersion, "unknown"));
		o.addProperty("channel", in.channel);
		if (in.game != null && (in.game.equals("osrs") || in.game.equals("osrs-hc") || in.game.equals("rs3")))
		{
			o.addProperty("game", in.game);
		}
		String rl = version(in.runeliteVersion);
		if (rl != null)
		{
			o.addProperty("runeliteVersion", rl);
		}
		String java = version(in.javaVersion);
		if (java != null)
		{
			o.addProperty("javaVersion", java);
		}
		if (in.osName != null)
		{
			o.addProperty("os", os(in.osName));
		}
		if (in.uptimeSeconds >= 0)
		{
			o.addProperty("uptimeSeconds", in.uptimeSeconds);
		}
		if (in.accountCount >= 0)
		{
			o.addProperty("accountCount", Math.min(in.accountCount, 1000));
		}

		JsonArray invariants = new JsonArray();
		JsonArray timings = new JsonArray();
		if (in.period != null)
		{
			for (SelfCheckMetrics.InvariantCounts c : in.period.invariants)
			{
				JsonObject i = new JsonObject();
				i.addProperty("name", c.name);
				i.addProperty("passed", c.passed);
				i.addProperty("failed", c.failed);
				invariants.add(i);
			}
			for (SelfCheckMetrics.TimingStats t : in.period.timings)
			{
				JsonObject i = new JsonObject();
				i.addProperty("name", t.name);
				i.addProperty("count", t.count);
				i.addProperty("p50Ms", ms(t.p50Ms));
				i.addProperty("p95Ms", ms(t.p95Ms));
				i.addProperty("maxMs", ms(t.maxMs));
				timings.add(i);
			}
		}
		o.add("invariants", invariants);
		o.add("timings", timings);

		if (in.heapUsedBytes >= 0 && in.heapMaxBytes >= 0)
		{
			JsonObject heap = new JsonObject();
			heap.addProperty("usedBytes", in.heapUsedBytes);
			heap.addProperty("maxBytes", in.heapMaxBytes);
			o.add("heap", heap);
		}
		if (in.storageDelta != null)
		{
			JsonObject s = new JsonObject();
			s.addProperty("corruptLines", Math.max(0, in.storageDelta.corruptLines));
			s.addProperty("repairedTails", Math.max(0, in.storageDelta.repairedTails));
			s.addProperty("failedLoads", Math.max(0, in.storageDelta.failedLoads));
			if (in.storageDelta.journalBytes > 0)
			{
				s.addProperty("journalBytes", in.storageDelta.journalBytes);
			}
			o.add("storage", s);
		}
		return o;
	}

	/** The site's {@code os} values. */
	static String os(String osName)
	{
		String n = osName.toLowerCase(Locale.ROOT);
		if (n.contains("win"))
		{
			return "windows";
		}
		if (n.contains("mac") || n.contains("darwin"))
		{
			return "macos";
		}
		if (n.contains("linux"))
		{
			return "linux";
		}
		return "other";
	}

	/** A version string the site accepts, or null ("11.0.32+9-LTS" stays, "1.11.20 (beta)" is cut at the space). */
	static String version(String v)
	{
		if (v == null)
		{
			return null;
		}
		String t = v.trim();
		int space = t.indexOf(' ');
		if (space > 0)
		{
			t = t.substring(0, space);
		}
		if (t.length() > 32)
		{
			t = t.substring(0, 32);
		}
		return VERSION.matcher(t).matches() ? t : null;
	}

	private static String versionOr(String v, String fallback)
	{
		String s = version(v);
		return s != null ? s : fallback;
	}

	/** Milliseconds rounded to 0.01, capped at the site's one-day limit. */
	private static double ms(double v)
	{
		return Math.min(86_400_000d, Math.round(Math.max(0, v) * 100) / 100d);
	}
}
