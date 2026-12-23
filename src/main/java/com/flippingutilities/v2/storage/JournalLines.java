package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Journal line encoding: a record's codec JSON plus optional storage metadata under keys starting with {@code @}
 * (the convention of the fixtures' {@code @arr}; readers strip them before decoding):
 * <ul>
 * <li>{@code @a}: arrival epoch ms, omitted when equal to the record's own time ({@link #naturalTime});</li>
 * <li>{@code @i}: the items the line concerns, omitted when derivable from the record ({@link #derivedItems});</li>
 * <li>{@code @s}: {@code 1} on a line pulled from osrs.cloud (sync v2): written by another device or the site, so never
 * pushed back. Older builds ignore it (every {@code @} key is stripped).</li>
 * </ul>
 * What {@link #encode} writes for an existing record is part of the closed-month format (see {@link RecordCodec}): it must
 * never change.
 */
public final class JournalLines
{
	public static final String ARRIVAL = "@a";
	public static final String ITEMS = "@i";
	public static final String REMOTE = "@s";
	private static final int[] NONE = new int[0];
	private static final long OFFSET_MASK = (1L << 40) - 1;

	private JournalLines()
	{
	}

	/** A decoded line. */
	public static final class Decoded
	{
		public final LedgerRecord record;
		public final long arrivedAt;
		public final int[] items;
		/** Pulled from the server ({@link #REMOTE}). */
		public final boolean remote;
		/** {@link #items} aren't in the line: the store found them (a transaction written without its items). */
		public final boolean untagged;

		public Decoded(LedgerRecord record, long arrivedAt, int[] items, boolean remote)
		{
			this(record, arrivedAt, items, remote, false);
		}

		public Decoded(LedgerRecord record, long arrivedAt, int[] items, boolean remote, boolean untagged)
		{
			this.record = record;
			this.arrivedAt = arrivedAt;
			this.items = items;
			this.remote = remote;
			this.untagged = untagged;
		}
	}

	/**
	 * @param items null = derive from the record
	 */
	public static String encode(LedgerRecord r, long arrivedAt, int[] items)
	{
		return encode(r, arrivedAt, items, false);
	}

	/**
	 * @param items  null = derive from the record
	 * @param remote a line pulled from the server (marked {@link #REMOTE})
	 */
	public static String encode(LedgerRecord r, long arrivedAt, int[] items, boolean remote)
	{
		if (r instanceof UnknownRecord)
		{
			return ((UnknownRecord) r).getJson();
		}
		JsonObject o = RecordCodec.toJson(r);
		if (remote)
		{
			o.addProperty(REMOTE, 1);
		}
		Long natural = naturalTime(r);
		if (natural == null || natural != arrivedAt)
		{
			o.addProperty(ARRIVAL, arrivedAt);
		}
		if (items != null && !Arrays.equals(sorted(items), derivedItems(r)))
		{
			JsonArray a = new JsonArray();
			for (int i : sorted(items))
			{
				a.add(i);
			}
			o.add(ITEMS, a);
		}
		return o.toString();
	}

	/**
	 * @param fallbackArrival used when the line has no {@code @a} and the record has no own time (unknown kinds)
	 * @throws RecordFormatException when the line isn't a valid record
	 */
	public static Decoded decode(String line, long fallbackArrival)
	{
		Decoded fast = FastLines.decode(line);
		return fast != null ? fast : decodeGeneral(line, fallbackArrival);
	}

	/** {@link #decode} through a JSON tree: reads every line, and alone the unusual ones ({@link FastLines}). */
	@SuppressWarnings("deprecation")
	static Decoded decodeGeneral(String line, long fallbackArrival)
	{
		JsonElement e;
		try
		{
			e = new JsonParser().parse(line);
		}
		catch (JsonParseException | IllegalStateException ex)
		{
			throw new RecordFormatException("not JSON: " + ex.getMessage(), ex);
		}
		if (e == null || !e.isJsonObject())
		{
			throw new RecordFormatException("a record must be a JSON object");
		}
		JsonObject o = e.getAsJsonObject();
		Long arrival = null;
		int[] items = null;
		boolean remote = false;
		List<String> meta = null;
		for (Map.Entry<String, JsonElement> en : o.entrySet())
		{
			if (en.getKey().startsWith("@"))
			{
				if (meta == null)
				{
					meta = new ArrayList<>(2);
				}
				meta.add(en.getKey());
			}
		}
		if (meta != null)
		{
			try
			{
				if (o.has(ARRIVAL))
				{
					arrival = o.get(ARRIVAL).getAsLong();
				}
				remote = o.has(REMOTE) && o.get(REMOTE).getAsInt() == 1;
				if (o.has(ITEMS))
				{
					JsonArray a = o.getAsJsonArray(ITEMS);
					items = new int[a.size()];
					for (int i = 0; i < items.length; i++)
					{
						items[i] = a.get(i).getAsInt();
					}
				}
			}
			catch (RuntimeException ex)
			{
				throw new RecordFormatException("bad storage metadata: " + ex.getMessage(), ex);
			}
			for (String k : meta)
			{
				o.remove(k);
			}
		}
		LedgerRecord r = RecordCodec.fromJson(o);
		if (r instanceof UnknownRecord)
		{
			r = new UnknownRecord(r.kind(), line);
		}
		if (arrival == null)
		{
			Long natural = naturalTime(r);
			arrival = natural != null ? natural : fallbackArrival;
		}
		return new Decoded(r, arrival, items != null ? sorted(items) : derivedItems(r), remote);
	}

	/** The record's own time, the default arrival (records.md §17 {@code @arr} defaults); null when it has none. */
	public static Long naturalTime(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getUpdatedAt();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAtMax();
		}
		if (r instanceof MovementRecord)
		{
			return ((MovementRecord) r).getAt();
		}
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			return x.getCreatedAt() != null ? x.getCreatedAt() : x.getClosedAt();
		}
		if (r instanceof VoidRecord)
		{
			return ((VoidRecord) r).getAt();
		}
		if (r instanceof DecisionRecord)
		{
			return ((DecisionRecord) r).getMadeAt();
		}
		if (r instanceof PolicyRecord)
		{
			return ((PolicyRecord) r).getSince();
		}
		if (r instanceof AccountRecord)
		{
			return ((AccountRecord) r).getModifiedAt();
		}
		if (r instanceof GroupRecord)
		{
			return ((GroupRecord) r).getModifiedAt();
		}
		if (r instanceof SuggestionRecord)
		{
			return ((SuggestionRecord) r).getCreatedAt();
		}
		if (r instanceof HeaderRecord)
		{
			return ((HeaderRecord) r).getCreatedAt();
		}
		return null;
	}

	/** Items a record names itself (sorted); empty for transactions, voids and account-wide records. */
	public static int[] derivedItems(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return new int[]{((TradeRecord) r).getItemId()};
		}
		if (r instanceof FillRecord)
		{
			return new int[]{((FillRecord) r).getItemId()};
		}
		if (r instanceof MovementRecord)
		{
			return new int[]{((MovementRecord) r).getItemId()};
		}
		if (r instanceof DecisionRecord && ((DecisionRecord) r).getItemId() != null)
		{
			return new int[]{((DecisionRecord) r).getItemId()};
		}
		if (r instanceof SuggestionRecord)
		{
			return new int[]{((SuggestionRecord) r).getItemId()};
		}
		return NONE;
	}

	static int[] sorted(int[] items)
	{
		int[] c = items.clone();
		Arrays.sort(c);
		int n = 0;
		for (int i = 0; i < c.length; i++)
		{
			if (n == 0 || c[n - 1] != c[i])
			{
				c[n++] = c[i];
			}
		}
		return n == c.length ? c : Arrays.copyOf(c, n);
	}

	public static long position(YearMonth m, long offset)
	{
		return ((long) (m.getYear() * 12 + m.getMonthValue() - 1) << 40) | offset;
	}

	public static long offsetOf(long position)
	{
		return position & OFFSET_MASK;
	}

	public static YearMonth monthOf(long position)
	{
		int ord = (int) (position >>> 40);
		return YearMonth.of(ord / 12, ord % 12 + 1);
	}
}
