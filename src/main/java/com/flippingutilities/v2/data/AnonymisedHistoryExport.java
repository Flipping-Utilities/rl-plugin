package com.flippingutilities.v2.data;

import com.google.gson.JsonObject;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;
import com.google.gson.stream.JsonWriter;
import java.io.IOException;
import java.io.Reader;
import java.io.StringWriter;
import java.io.Writer;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * "Export my history" for beta testers (W10): their 1.x account files as anonymised JSONL, for the migration corpus.
 * Streams each file (a 47 MB file never sits in memory as a tree) and keeps it as written, quirks included (both time
 * encodings, old field names, duplicates), because those are what the converter must survive.
 *
 * <p>Anonymised:
 * <ul>
 *     <li>the account hash ({@code accountId}) is replaced by a random id, new for every export;</li>
 *     <li>account names are gone: the file name (the RSN) becomes {@code account-N}, and {@code fB} (flipped by), the
 *     sync outbox and slot timers are dropped;</li>
 *     <li>free-text trade notes ({@code n}) are dropped.</li>
 * </ul>
 * Item ids, prices, quantities and times stay: they are the history.
 *
 * <p>Format, one JSON object per line:
 * <pre>
 * {"kind":"fu-history-export","v":1,"exportId":"…","plugin":"2.0.0-beta.1","exportedAt":1765800000000,"accounts":2}
 * {"kind":"item","account":"account-1","item":{…one FlippingItem, as in the file…}}
 * {"kind":"account","account":"account-1","accountId":"…random…","fields":{…the file's other top-level fields…}}
 * </pre>
 */
public final class AnonymisedHistoryExport
{
	public static final String KIND = "fu-history-export";
	public static final int VERSION = 1;

	/** Keys dropped at any depth. */
	static final Set<String> DROPPED = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
		"fB", "n", "sync", "slotTimers", "madeBy", "rsn", "displayName", "accountName")));
	/** Keys whose value is replaced by the account's random id. */
	static final String ACCOUNT_ID = "accountId";

	/** One account file to export. */
	public interface Source
	{
		/** Opens the raw file. The export closes it. */
		Reader open() throws IOException;
	}

	/** What one export wrote. */
	public static final class Summary
	{
		public int accounts;
		public long items;
		public int failedAccounts;
	}

	private AnonymisedHistoryExport()
	{
	}

	public static Summary write(List<Source> accounts, String pluginVersion, long now, Writer out) throws IOException
	{
		Summary summary = new Summary();
		JsonObject header = new JsonObject();
		header.addProperty("kind", KIND);
		header.addProperty("v", VERSION);
		header.addProperty("exportId", UUID.randomUUID().toString());
		header.addProperty("plugin", pluginVersion);
		header.addProperty("exportedAt", now);
		header.addProperty("accounts", accounts.size());
		out.write(header.toString());
		out.write('\n');

		int n = 0;
		for (Source source : accounts)
		{
			String label = "account-" + (++n);
			try (Reader r = source.open())
			{
				summary.items += account(r, label, UUID.randomUUID().toString(), out);
				summary.accounts++;
			}
			catch (IOException | RuntimeException e)
			{
				// an unreadable file is skipped; the lines already written for it stay (they are valid on their own)
				summary.failedAccounts++;
			}
		}
		out.flush();
		return summary;
	}

	/** Streams one account file. Returns the number of item lines written. */
	static long account(Reader raw, String label, String randomId, Writer out) throws IOException
	{
		JsonReader in = new JsonReader(raw);
		in.setLenient(true);
		StringWriter fieldsBuffer = new StringWriter();
		JsonWriter fields = writer(fieldsBuffer);
		fields.beginObject();
		long items = 0;
		boolean sawAccountId = false;
		in.beginObject();
		while (in.hasNext())
		{
			String name = in.nextName();
			if (name.equals("trades") && in.peek() == JsonToken.BEGIN_ARRAY)
			{
				in.beginArray();
				while (in.hasNext())
				{
					StringWriter item = new StringWriter();
					JsonWriter w = writer(item);
					copy(in, w, randomId);
					w.flush();
					out.write("{\"kind\":\"item\",\"account\":\"" + label + "\",\"item\":");
					out.write(item.toString());
					out.write("}\n");
					items++;
				}
				in.endArray();
			}
			else if (DROPPED.contains(name))
			{
				in.skipValue();
			}
			else if (name.equals(ACCOUNT_ID))
			{
				in.skipValue();
				sawAccountId = true;
			}
			else
			{
				fields.name(name);
				copy(in, fields, randomId);
			}
		}
		in.endObject();
		fields.endObject();
		fields.flush();
		JsonObject line = new JsonObject();
		line.addProperty("kind", "account");
		line.addProperty("account", label);
		line.addProperty("accountId", sawAccountId ? randomId : null);
		String head = line.toString();
		out.write(head.substring(0, head.length() - 1));
		out.write(",\"fields\":");
		out.write(fieldsBuffer.toString());
		out.write("}\n");
		return items;
	}

	private static JsonWriter writer(Writer w)
	{
		JsonWriter jw = new JsonWriter(w);
		jw.setLenient(true);
		jw.setSerializeNulls(true);
		return jw;
	}

	/** Copies one value, dropping {@link #DROPPED} keys and replacing account ids at any depth. */
	private static void copy(JsonReader in, JsonWriter out, String randomId) throws IOException
	{
		switch (in.peek())
		{
			case BEGIN_OBJECT:
				in.beginObject();
				out.beginObject();
				while (in.hasNext())
				{
					String name = in.nextName();
					if (DROPPED.contains(name))
					{
						in.skipValue();
					}
					else if (name.equals(ACCOUNT_ID))
					{
						in.skipValue();
						out.name(name).value(randomId);
					}
					else
					{
						out.name(name);
						copy(in, out, randomId);
					}
				}
				in.endObject();
				out.endObject();
				break;
			case BEGIN_ARRAY:
				in.beginArray();
				out.beginArray();
				while (in.hasNext())
				{
					copy(in, out, randomId);
				}
				in.endArray();
				out.endArray();
				break;
			case STRING:
				out.value(in.nextString());
				break;
			case NUMBER:
				out.jsonValue(in.nextString());
				break;
			case BOOLEAN:
				out.value(in.nextBoolean());
				break;
			case NULL:
				in.nextNull();
				out.nullValue();
				break;
			default:
				throw new IOException("unexpected " + in.peek());
		}
	}
}
