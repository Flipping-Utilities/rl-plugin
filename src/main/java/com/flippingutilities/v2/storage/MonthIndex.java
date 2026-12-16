package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Index of one journal month: per item, the byte offsets of its lines (uncompressed offsets for sealed months) and
 * fact/transaction totals, so one item's history or a month's per-item totals need no full read. Sealed months are
 * persisted in {@code index.json}; unsealed months are indexed in memory when read.
 */
public final class MonthIndex
{
	/**
	 * Per-item entry. Offsets are ascending. Once a month is complete ({@link #compact}) they are kept as an exact-size
	 * int array when they fit (a month's uncompressed bytes): sealed indexes of every month stay in memory, ~5 MB of
	 * growth-padded longs on the largest corpus history before (perf follow-up).
	 */
	public static final class ItemEntry
	{
		private long[] offsets = new long[4];
		private int[] packed;
		private int count;
		/** Fill totals: buy qty / buy spent / sell qty / sell spent (gp before tax). */
		public long buyQty;
		public long buySpent;
		public long sellQty;
		public long sellSpent;
		/** Trade lines (all versions). */
		public int tradeLines;
		/** Transaction lines in this month and the sum of their known profit (voids not subtracted). */
		public int transactions;
		public long profit;
		/** Void lines in this month. */
		public int voids;

		void add(long offset)
		{
			if (packed != null)
			{
				offsets = new long[Math.max(4, count * 2)];
				for (int i = 0; i < count; i++)
				{
					offsets[i] = packed[i];
				}
				packed = null;
			}
			if (count == offsets.length)
			{
				offsets = Arrays.copyOf(offsets, count * 2);
			}
			offsets[count++] = offset;
		}

		long at(int i)
		{
			return packed != null ? packed[i] : offsets[i];
		}

		public long[] offsets()
		{
			long[] out = new long[count];
			for (int i = 0; i < count; i++)
			{
				out[i] = at(i);
			}
			return out;
		}

		void compact()
		{
			if (packed != null)
			{
				return;
			}
			if (count > 0 && offsets[count - 1] <= Integer.MAX_VALUE && offsets[0] >= 0)
			{
				packed = new int[count];
				for (int i = 0; i < count; i++)
				{
					packed[i] = (int) offsets[i];
				}
				offsets = null;
			}
			else if (offsets.length != count)
			{
				offsets = Arrays.copyOf(offsets, Math.max(count, 1));
			}
		}

		public int lines()
		{
			return count;
		}

		void count(LedgerRecord r)
		{
			if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				if (f.isBuy())
				{
					buyQty += f.getQty();
					buySpent += f.getSpent();
				}
				else
				{
					sellQty += f.getQty();
					sellSpent += f.getSpent();
				}
			}
			else if (r instanceof TradeRecord)
			{
				tradeLines++;
			}
			else if (r instanceof TransactionRecord)
			{
				transactions++;
				Long pf = ((TransactionRecord) r).getProfit();
				if (pf != null)
				{
					profit += pf;
				}
			}
			else if (r instanceof VoidRecord)
			{
				voids++;
			}
		}
	}

	private final YearMonth month;
	private final Map<Integer, ItemEntry> items = new TreeMap<>();
	/** Offsets of choice lines (acct, pol, d): every replay needs them, whatever their month. */
	private final ItemEntry choices = new ItemEntry();
	/** Sealed file facts; null for unsealed months. {@code bytes} = uncompressed length (positions of late plain lines start there). */
	public String file;
	public long lines;
	public long bytes;
	public long gzBytes;
	public long crc;
	public List<long[]> blocks = new ArrayList<>();
	/** CRC/size of the plain file merged by the seal in progress, for crash recovery (see AccountStore.seal). */
	public long mergedPlainBytes = -1;
	public long mergedPlainCrc;
	/** CRC of the sealed file this one replaced (crash recovery), -1 when it's the first seal. */
	public long previousCrc = -1;
	/**
	 * Month-wide line stats for period totals: the earliest {@code closedAt} of its transaction lines (MAX = none), the
	 * months those closedAt fall in (sorted epoch months, null = unknown), its void lines and lines that didn't decode.
	 * {@code settledKnown} is false for an index saved before they existed.
	 */
	private boolean settledKnown = true;
	private long minClosedAt = Long.MAX_VALUE;
	private int[] closedMonths = new int[0];
	private int voidLines;
	private int unreadLines;

	public MonthIndex(YearMonth month)
	{
		this.month = month;
	}

	public YearMonth month()
	{
		return month;
	}

	/**
	 * Adds a line under each of its items (no items = account-wide, kept under item 0). {@code r} is null for lines
	 * that don't decode.
	 */
	public void add(int[] lineItems, long offset, LedgerRecord r)
	{
		if (lineItems.length == 0)
		{
			add(0, offset, r);
		}
		for (int item : lineItems)
		{
			add(item, offset, r);
		}
		if (r instanceof AccountRecord || r instanceof PolicyRecord || r instanceof DecisionRecord)
		{
			choices.add(offset);
		}
		if (r instanceof TransactionRecord)
		{
			long c = ((TransactionRecord) r).getClosedAt();
			minClosedAt = Math.min(minClosedAt, c <= 0 ? Long.MIN_VALUE : c);
			if (c > 0 && closedMonths != null)
			{
				int em = epochMonth(c);
				int i = Arrays.binarySearch(closedMonths, em);
				if (i < 0)
				{
					int at = -i - 1;
					int[] n = new int[closedMonths.length + 1];
					System.arraycopy(closedMonths, 0, n, 0, at);
					n[at] = em;
					System.arraycopy(closedMonths, at, n, at + 1, closedMonths.length - at);
					closedMonths = n;
				}
			}
		}
		else if (r instanceof VoidRecord)
		{
			voidLines++;
		}
		else if (r == null)
		{
			unreadLines++;
		}
	}

	/**
	 * Whether the month may change the totals of transactions closed before {@code closedBeforeMs}: it holds such a
	 * transaction, a void (of a transaction anywhere), a line that didn't decode, or its stats are unknown. Partial-month
	 * totals skip the months that can't.
	 */
	public boolean maySettleBefore(long closedBeforeMs)
	{
		return !settledKnown || voidLines > 0 || unreadLines > 0 || minClosedAt < closedBeforeMs;
	}

	/**
	 * {@link #maySettleBefore} narrowed to transactions closed in {@code [closedFromMs, closedBeforeMs)}, by the months
	 * their closedAt fall in. Keep-past journals need it: a legacy result is filed after its last fact, often months
	 * after the time it counts at, so most months hold some old closedAt.
	 */
	public boolean maySettle(long closedFromMs, long closedBeforeMs)
	{
		if (!maySettleBefore(closedBeforeMs))
		{
			return false;
		}
		if (voidLines > 0 || unreadLines > 0 || !settledKnown || closedMonths == null || minClosedAt == Long.MIN_VALUE
			|| closedFromMs <= 0 || closedBeforeMs <= closedFromMs)
		{
			return true;
		}
		int lo = epochMonth(closedFromMs);
		int hi = epochMonth(closedBeforeMs - 1);
		int i = Arrays.binarySearch(closedMonths, lo);
		int at = i >= 0 ? i : -i - 1;
		return at < closedMonths.length && closedMonths[at] <= hi;
	}

	private static int epochMonth(long ms)
	{
		YearMonth m = Months.of(ms);
		return m.getYear() * 12 + m.getMonthValue() - 1;
	}

	private void add(int item, long offset, LedgerRecord r)
	{
		ItemEntry e = items.computeIfAbsent(item, k -> new ItemEntry());
		e.add(offset);
		if (r != null)
		{
			e.count(r);
		}
	}

	/** Offsets of the month's acct / pol / d lines. */
	public long[] choiceOffsets()
	{
		return choices.offsets();
	}

	public ItemEntry item(int itemId)
	{
		return items.get(itemId);
	}

	public Map<Integer, ItemEntry> items()
	{
		return Collections.unmodifiableMap(items);
	}

	public JsonObject toJson()
	{
		JsonObject o = new JsonObject();
		o.addProperty("file", file);
		o.addProperty("lines", lines);
		o.addProperty("bytes", bytes);
		o.addProperty("gz", gzBytes);
		o.addProperty("crc", crc);
		if (previousCrc >= 0)
		{
			o.addProperty("prevCrc", previousCrc);
		}
		if (mergedPlainBytes >= 0)
		{
			o.addProperty("mergedBytes", mergedPlainBytes);
			o.addProperty("mergedCrc", mergedPlainCrc);
		}
		JsonArray bl = new JsonArray();
		for (long[] b : blocks)
		{
			JsonArray p = new JsonArray();
			p.add(b[0]);
			p.add(b[1]);
			bl.add(p);
		}
		o.add("blocks", bl);
		o.add("choices", deltas(choices));
		if (settledKnown)
		{
			JsonObject st = new JsonObject();
			if (minClosedAt != Long.MAX_VALUE)
			{
				st.addProperty("minClosed", minClosedAt);
			}
			putNonZero(st, "voids", voidLines);
			putNonZero(st, "unread", unreadLines);
			if (closedMonths != null)
			{
				JsonArray cm = new JsonArray();
				for (int em : closedMonths)
				{
					cm.add(em);
				}
				st.add("months", cm);
			}
			o.add("settled", st);
		}
		JsonObject it = new JsonObject();
		for (Map.Entry<Integer, ItemEntry> e : items.entrySet())
		{
			ItemEntry v = e.getValue();
			JsonObject j = new JsonObject();
			j.add("o", deltas(v));
			putNonZero(j, "bq", v.buyQty);
			putNonZero(j, "bs", v.buySpent);
			putNonZero(j, "sq", v.sellQty);
			putNonZero(j, "ss", v.sellSpent);
			putNonZero(j, "t", v.tradeLines);
			putNonZero(j, "x", v.transactions);
			putNonZero(j, "pf", v.profit);
			putNonZero(j, "xv", v.voids);
			it.add(Integer.toString(e.getKey()), j);
		}
		o.add("items", it);
		return o;
	}

	public static MonthIndex fromJson(YearMonth month, JsonObject o)
	{
		MonthIndex m = new MonthIndex(month);
		m.file = o.get("file").getAsString();
		m.lines = o.get("lines").getAsLong();
		m.bytes = o.get("bytes").getAsLong();
		m.gzBytes = o.get("gz").getAsLong();
		m.crc = o.get("crc").getAsLong();
		m.previousCrc = o.has("prevCrc") ? o.get("prevCrc").getAsLong() : -1;
		if (o.has("mergedBytes"))
		{
			m.mergedPlainBytes = o.get("mergedBytes").getAsLong();
			m.mergedPlainCrc = o.get("mergedCrc").getAsLong();
		}
		for (JsonElement b : o.getAsJsonArray("blocks"))
		{
			JsonArray p = b.getAsJsonArray();
			m.blocks.add(new long[]{p.get(0).getAsLong(), p.get(1).getAsLong()});
		}
		m.settledKnown = o.has("settled") && o.get("settled").isJsonObject();
		if (m.settledKnown)
		{
			JsonObject st = o.getAsJsonObject("settled");
			m.minClosedAt = st.has("minClosed") ? st.get("minClosed").getAsLong() : Long.MAX_VALUE;
			m.voidLines = (int) getLong(st, "voids");
			m.unreadLines = (int) getLong(st, "unread");
			if (st.has("months"))
			{
				JsonArray cm = st.getAsJsonArray("months");
				m.closedMonths = new int[cm.size()];
				for (int i = 0; i < cm.size(); i++)
				{
					m.closedMonths[i] = cm.get(i).getAsInt();
				}
			}
			else
			{
				m.closedMonths = null;
			}
		}
		if (o.has("choices"))
		{
			long prev = 0;
			for (JsonElement d : o.getAsJsonArray("choices"))
			{
				prev += d.getAsLong();
				m.choices.add(prev);
			}
		}
		for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("items").entrySet())
		{
			JsonObject j = e.getValue().getAsJsonObject();
			ItemEntry v = new ItemEntry();
			long prev = 0;
			for (JsonElement d : j.getAsJsonArray("o"))
			{
				prev += d.getAsLong();
				v.add(prev);
			}
			v.buyQty = getLong(j, "bq");
			v.buySpent = getLong(j, "bs");
			v.sellQty = getLong(j, "sq");
			v.sellSpent = getLong(j, "ss");
			v.tradeLines = (int) getLong(j, "t");
			v.transactions = (int) getLong(j, "x");
			v.profit = getLong(j, "pf");
			v.voids = (int) getLong(j, "xv");
			m.items.put(Integer.parseInt(e.getKey()), v);
		}
		return m.compact();
	}

	/** Trims the offset arrays of a complete month (a later {@code add} still works). */
	public MonthIndex compact()
	{
		choices.compact();
		for (ItemEntry e : items.values())
		{
			e.compact();
		}
		return this;
	}

	private static JsonArray deltas(ItemEntry v)
	{
		JsonArray offs = new JsonArray();
		long prev = 0;
		for (int i = 0; i < v.count; i++)
		{
			offs.add(v.at(i) - prev);
			prev = v.at(i);
		}
		return offs;
	}

	private static void putNonZero(JsonObject j, String k, long v)
	{
		if (v != 0)
		{
			j.addProperty(k, v);
		}
	}

	private static long getLong(JsonObject j, String k)
	{
		return j.has(k) ? j.get(k).getAsLong() : 0;
	}
}
