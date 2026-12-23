package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.columns.MonthFile;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

/**
 * What the store knows of one journal month without opening it: which items it holds lines of, with their fact and
 * transaction totals, whether it holds choices, and what it can change in period totals. A read skips the months that
 * have nothing for it. Closed months are persisted in the index file ({@link SealedIndex}); others are indexed when asked.
 */
public final class MonthIndex
{
	/** Totals of one item's lines. */
	public static final class ItemEntry
	{
		/** Lines of any kind. */
		private int lines;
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

		public int lines()
		{
			return lines;
		}

		void count(LedgerRecord r)
		{
			lines++;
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
	/** Choice lines (acct, pol, d): every replay needs them, whatever their month. */
	private int choiceLines;
	/** Closed file facts; null for other months. {@code bytes} = its lines as text (positions of late plain lines start there). */
	public String file;
	public long lines;
	public long bytes;
	/** Bytes of the file, and what tells it from another version of the month ({@link MonthFile#identity}). */
	public long fileBytes;
	public long identity;
	/** Size and CRC of the plain journal its last seal took in, as the file itself says ({@link MonthFile#mergedBytes}). */
	public long mergedPlainBytes;
	public long mergedPlainCrc;
	/**
	 * While a seal is in progress: the bytes of the lines in the file it replaces (0: none), so that a crash can't lose
	 * where late lines start even if that file is damaged. -1 otherwise.
	 */
	public long closingOver = -1;
	/**
	 * Month-wide line stats for period totals: the earliest {@code closedAt} of its transaction lines (MAX = none), the
	 * months those closedAt fall in (sorted epoch months), its void lines and lines this build didn't understand (a newer
	 * one may: they can be anything).
	 */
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

	/** Adds a line under each of its items (no items = item 0). {@code r} is null for lines that don't decode. */
	public void add(int[] lineItems, LedgerRecord r)
	{
		if (lineItems.length == 0)
		{
			items.computeIfAbsent(0, k -> new ItemEntry()).count(r);
		}
		for (int item : lineItems)
		{
			items.computeIfAbsent(item, k -> new ItemEntry()).count(r);
		}
		if (r instanceof AccountRecord || r instanceof PolicyRecord || r instanceof DecisionRecord)
		{
			choiceLines++;
		}
		else if (r instanceof TransactionRecord)
		{
			closed(((TransactionRecord) r).getClosedAt());
		}
		else if (r instanceof VoidRecord)
		{
			voidLines++;
		}
		else if (r == null || r instanceof UnknownRecord)
		{
			unreadLines++;
		}
	}

	private void closed(long at)
	{
		minClosedAt = Math.min(minClosedAt, at <= 0 ? Long.MIN_VALUE : at);
		if (at <= 0)
		{
			return;
		}
		int em = epochMonth(at);
		int i = Arrays.binarySearch(closedMonths, em);
		if (i < 0)
		{
			int to = -i - 1;
			int[] n = new int[closedMonths.length + 1];
			System.arraycopy(closedMonths, 0, n, 0, to);
			n[to] = em;
			System.arraycopy(closedMonths, to, n, to + 1, closedMonths.length - to);
			closedMonths = n;
		}
	}

	/** Lines that couldn't be read at all (a damaged part of the file): the month may hold anything. */
	void unread(long count)
	{
		unreadLines += (int) Math.max(1, Math.min(count, Integer.MAX_VALUE / 2));
	}

	/**
	 * Whether the month may change the totals of transactions closed before {@code closedBeforeMs}: it holds such a
	 * transaction, a void (of a transaction anywhere) or a line that didn't decode. Partial-month totals skip the months
	 * that can't.
	 */
	public boolean maySettleBefore(long closedBeforeMs)
	{
		return voidLines > 0 || unreadLines > 0 || minClosedAt < closedBeforeMs;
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
		if (voidLines > 0 || unreadLines > 0 || minClosedAt == Long.MIN_VALUE || closedFromMs <= 0 || closedBeforeMs <= closedFromMs)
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

	/** Whether the month has choice lines, or lines nobody could read (which may be some). */
	public boolean mayHoldChoices()
	{
		return choiceLines > 0 || unreadLines > 0;
	}

	/** Whether a line of the month may concern any of the items. */
	public boolean mayConcern(Collection<Integer> itemIds)
	{
		return unreadLines > 0 || itemIds.stream().anyMatch(items::containsKey);
	}

	/** Totals of an item, or null when no line known to concern it is there. */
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
		o.addProperty("format", MonthFile.VERSION);
		o.addProperty("lines", lines);
		o.addProperty("bytes", bytes);
		o.addProperty("size", fileBytes);
		o.addProperty("id", identity);
		putNonZero(o, "mergedBytes", mergedPlainBytes);
		putNonZero(o, "mergedCrc", mergedPlainCrc);
		if (closingOver >= 0)
		{
			o.addProperty("closingOver", closingOver);
		}
		putNonZero(o, "choices", choiceLines);
		if (minClosedAt != Long.MAX_VALUE)
		{
			o.addProperty("minClosed", minClosedAt);
		}
		JsonArray cm = new JsonArray();
		for (int em : closedMonths)
		{
			cm.add(em);
		}
		o.add("closedIn", cm);
		putNonZero(o, "voids", voidLines);
		putNonZero(o, "unread", unreadLines);
		JsonObject it = new JsonObject();
		for (Map.Entry<Integer, ItemEntry> e : items.entrySet())
		{
			ItemEntry v = e.getValue();
			JsonObject j = new JsonObject();
			j.addProperty("n", v.lines);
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

	/** Whether an index entry is of a month file in a newer format than this build's (its other fields mean nothing here). */
	static boolean isNewer(JsonObject o)
	{
		return getLong(o, "format") > MonthFile.VERSION;
	}

	public static MonthIndex fromJson(YearMonth month, JsonObject o)
	{
		MonthIndex m = new MonthIndex(month);
		m.file = o.get("file").getAsString();
		m.lines = o.get("lines").getAsLong();
		m.bytes = o.get("bytes").getAsLong();
		m.fileBytes = o.get("size").getAsLong();
		m.identity = o.get("id").getAsLong();
		m.mergedPlainBytes = getLong(o, "mergedBytes");
		m.mergedPlainCrc = getLong(o, "mergedCrc");
		m.closingOver = o.has("closingOver") ? o.get("closingOver").getAsLong() : -1;
		m.choiceLines = (int) getLong(o, "choices");
		m.minClosedAt = o.has("minClosed") ? o.get("minClosed").getAsLong() : Long.MAX_VALUE;
		JsonArray cm = o.getAsJsonArray("closedIn");
		m.closedMonths = new int[cm.size()];
		for (int i = 0; i < cm.size(); i++)
		{
			m.closedMonths[i] = cm.get(i).getAsInt();
		}
		m.voidLines = (int) getLong(o, "voids");
		m.unreadLines = (int) getLong(o, "unread");
		for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("items").entrySet())
		{
			JsonObject j = e.getValue().getAsJsonObject();
			ItemEntry v = new ItemEntry();
			v.lines = (int) getLong(j, "n");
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
		return m;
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
