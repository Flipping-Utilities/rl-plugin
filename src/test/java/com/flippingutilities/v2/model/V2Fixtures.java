package com.flippingutilities.v2.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Loading and canonical formatting of the shared ledger fixtures in src/test/resources/v2/fixtures (format: docs/v2/
 * records.md, "Golden fixtures").
 */
public final class V2Fixtures
{
	static final String FORMAT = "flipping-utilities/ledger-fixtures";
	static final String DIR = "/v2/fixtures";
	static final Path SOURCE_DIR = Paths.get("src", "test", "resources", "v2", "fixtures");

	/** Arrays whose elements are written one per line, compact. */
	private static final Set<String> ONE_PER_LINE = new HashSet<>(Arrays.asList(
		"input", "transactions", "unfunded", "lots", "movements", "prices"));
	/** Arrays written on one line. */
	private static final Set<String> INLINE = new HashSet<>(Arrays.asList("tags", "suggestions"));

	private V2Fixtures()
	{
	}

	public static List<Path> files() throws IOException, URISyntaxException
	{
		URL url = V2Fixtures.class.getResource(DIR);
		if (url == null)
		{
			throw new IllegalStateException("no fixtures at " + DIR);
		}
		try (Stream<Path> s = Files.list(Paths.get(url.toURI())))
		{
			return s.filter(p -> p.toString().endsWith(".json")).sorted().collect(Collectors.toList());
		}
	}

	@SuppressWarnings("deprecation")
	public static JsonObject load(Path p) throws IOException
	{
		return new JsonParser().parse(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	@SuppressWarnings("deprecation")
	static JsonObject resource(String name) throws IOException
	{
		try (java.io.InputStream in = V2Fixtures.class.getResourceAsStream(name))
		{
			if (in == null)
			{
				throw new IllegalStateException("missing resource " + name);
			}
			return new JsonParser().parse(new java.io.InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
		}
	}

	/** A copy of an input line without its fixture-only keys (those starting with '@'). */
	static JsonObject stripMeta(JsonObject line)
	{
		JsonObject o = new JsonObject();
		for (Map.Entry<String, JsonElement> e : line.entrySet())
		{
			if (!e.getKey().startsWith("@"))
			{
				o.add(e.getKey(), e.getValue());
			}
		}
		return o;
	}

	/** Canonical text: structure indented with tabs, records one compact JSON object per line. */
	static String format(JsonObject root)
	{
		StringBuilder sb = new StringBuilder();
		write(sb, root, 0, null);
		sb.append('\n');
		return sb.toString();
	}

	private static void write(StringBuilder sb, JsonElement e, int depth, String key)
	{
		if (e.isJsonObject())
		{
			JsonObject o = e.getAsJsonObject();
			if (o.size() == 0)
			{
				sb.append("{}");
				return;
			}
			sb.append("{\n");
			int i = 0;
			for (Map.Entry<String, JsonElement> en : o.entrySet())
			{
				indent(sb, depth + 1);
				sb.append(new com.google.gson.JsonPrimitive(en.getKey())).append(": ");
				write(sb, en.getValue(), depth + 1, en.getKey());
				sb.append(++i < o.size() ? ",\n" : "\n");
			}
			indent(sb, depth);
			sb.append('}');
		}
		else if (e.isJsonArray())
		{
			JsonArray a = e.getAsJsonArray();
			if (a.size() == 0)
			{
				sb.append("[]");
				return;
			}
			if (INLINE.contains(key))
			{
				sb.append(a);
				return;
			}
			boolean compact = ONE_PER_LINE.contains(key);
			sb.append("[\n");
			for (int i = 0; i < a.size(); i++)
			{
				indent(sb, depth + 1);
				if (compact)
				{
					sb.append(a.get(i));
				}
				else
				{
					write(sb, a.get(i), depth + 1, null);
				}
				sb.append(i + 1 < a.size() ? ",\n" : "\n");
			}
			indent(sb, depth);
			sb.append(']');
		}
		else
		{
			sb.append(e);
		}
	}

	private static void indent(StringBuilder sb, int depth)
	{
		for (int i = 0; i < depth; i++)
		{
			sb.append('\t');
		}
	}
}
