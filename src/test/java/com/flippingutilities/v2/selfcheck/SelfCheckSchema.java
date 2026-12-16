package com.flippingutilities.v2.selfcheck;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A Java mirror of the site's zod schema for self-check reports (prices.osrs.cloud
 * src/server/plugin/selfcheck.ts, docs/plugin-selfcheck.md, schema 1). Stricter than the site on one point: unknown
 * fields are errors here (the site drops them), so the plugin never sends anything outside the contract.
 */
final class SelfCheckSchema
{
	private static final Pattern METRIC = Pattern.compile("^[a-z][a-z0-9_.]{0,63}$");
	private static final Pattern VERSION = Pattern.compile("^[0-9A-Za-z.+_-]{1,32}$");
	private static final Pattern UUID = Pattern.compile(
		"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}$");
	private static final Set<String> TOP = new HashSet<>(Arrays.asList("schema", "installId", "pluginVersion", "channel",
		"game", "runeliteVersion", "javaVersion", "os", "uptimeSeconds", "accountCount", "invariants", "timings", "heap",
		"storage"));

	private SelfCheckSchema()
	{
	}

	/** Returns the violations (empty = valid). */
	static List<String> validate(JsonObject o)
	{
		List<String> errors = new ArrayList<>();
		if (o.toString().getBytes(StandardCharsets.UTF_8).length > 16 * 1024)
		{
			errors.add("body over 16 KiB");
		}
		for (Map.Entry<String, JsonElement> e : o.entrySet())
		{
			if (!TOP.contains(e.getKey()))
			{
				errors.add("unknown field " + e.getKey());
			}
		}
		if (!o.has("schema") || !o.get("schema").isJsonPrimitive() || o.get("schema").getAsInt() != 1)
		{
			errors.add("schema must be 1");
		}
		requireString(o, "installId", UUID, true, errors);
		requireString(o, "pluginVersion", VERSION, true, errors);
		requireEnum(o, "channel", true, errors, "beta", "release", "dev");
		requireEnum(o, "game", false, errors, "osrs", "osrs-hc", "rs3");
		requireString(o, "runeliteVersion", VERSION, false, errors);
		requireString(o, "javaVersion", VERSION, false, errors);
		requireEnum(o, "os", false, errors, "windows", "linux", "macos", "other");
		optionalInt(o, "uptimeSeconds", 0, 1e12, errors);
		optionalInt(o, "accountCount", 0, 1000, errors);
		array(o, "invariants", errors, item -> {
			only(item, errors, "invariants[]", "name", "passed", "failed");
			requireString(item, "name", METRIC, true, errors);
			requireInt(item, "passed", 0, 1e12, errors);
			requireInt(item, "failed", 0, 1e12, errors);
		});
		array(o, "timings", errors, item -> {
			only(item, errors, "timings[]", "name", "count", "p50Ms", "p95Ms", "maxMs");
			requireString(item, "name", METRIC, true, errors);
			requireInt(item, "count", 0, 1e12, errors);
			for (String k : new String[]{"p50Ms", "p95Ms", "maxMs"})
			{
				requireNumber(item, k, 0, 86_400_000, errors);
			}
		});
		if (o.has("heap"))
		{
			JsonObject h = o.getAsJsonObject("heap");
			only(h, errors, "heap", "usedBytes", "maxBytes");
			requireInt(h, "usedBytes", 0, 1e13, errors);
			requireInt(h, "maxBytes", 0, 1e13, errors);
		}
		if (o.has("storage"))
		{
			JsonObject s = o.getAsJsonObject("storage");
			only(s, errors, "storage", "corruptLines", "repairedTails", "failedLoads", "journalBytes");
			requireInt(s, "corruptLines", 0, 1e12, errors);
			requireInt(s, "repairedTails", 0, 1e12, errors);
			requireInt(s, "failedLoads", 0, 1e12, errors);
			optionalInt(s, "journalBytes", 0, 1e13, errors);
		}
		return errors;
	}

	private interface ItemCheck
	{
		void check(JsonObject item);
	}

	private static void array(JsonObject o, String k, List<String> errors, ItemCheck check)
	{
		if (!o.has(k))
		{
			return;
		}
		if (!o.get(k).isJsonArray())
		{
			errors.add(k + " must be an array");
			return;
		}
		JsonArray a = o.getAsJsonArray(k);
		if (a.size() > 64)
		{
			errors.add(k + " has more than 64 entries");
		}
		for (JsonElement e : a)
		{
			check.check(e.getAsJsonObject());
		}
	}

	private static void only(JsonObject o, List<String> errors, String where, String... keys)
	{
		Set<String> allowed = new HashSet<>(Arrays.asList(keys));
		for (String k : o.keySet())
		{
			if (!allowed.contains(k))
			{
				errors.add("unknown field " + where + "." + k);
			}
		}
	}

	private static void requireString(JsonObject o, String k, Pattern p, boolean required, List<String> errors)
	{
		if (!o.has(k))
		{
			if (required)
			{
				errors.add(k + " is required");
			}
			return;
		}
		JsonElement e = o.get(k);
		if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString() || !p.matcher(e.getAsString()).matches())
		{
			errors.add(k + " doesn't match " + p + ": " + e);
		}
	}

	private static void requireEnum(JsonObject o, String k, boolean required, List<String> errors, String... values)
	{
		if (!o.has(k))
		{
			if (required)
			{
				errors.add(k + " is required");
			}
			return;
		}
		if (!Arrays.asList(values).contains(o.get(k).getAsString()))
		{
			errors.add(k + " must be one of " + Arrays.toString(values));
		}
	}

	private static void optionalInt(JsonObject o, String k, double min, double max, List<String> errors)
	{
		if (o.has(k))
		{
			requireInt(o, k, min, max, errors);
		}
	}

	private static void requireInt(JsonObject o, String k, double min, double max, List<String> errors)
	{
		if (!o.has(k))
		{
			errors.add(k + " is required");
			return;
		}
		double v = o.get(k).getAsDouble();
		if (v != Math.rint(v) || v < min || v > max)
		{
			errors.add(k + " must be an integer in [" + min + ", " + max + "]: " + v);
		}
	}

	private static void requireNumber(JsonObject o, String k, double min, double max, List<String> errors)
	{
		if (!o.has(k))
		{
			errors.add(k + " is required");
			return;
		}
		double v = o.get(k).getAsDouble();
		if (v < min || v > max)
		{
			errors.add(k + " out of range: " + v);
		}
	}
}
