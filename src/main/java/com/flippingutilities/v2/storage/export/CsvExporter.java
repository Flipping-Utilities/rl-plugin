package com.flippingutilities.v2.storage.export;

import com.flippingutilities.v2.ledger.LedgerStore;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * CSV exports of one account for a period (RFC 4180: comma separated, quoted when needed, CRLF rows, UTF-8, times in
 * ISO-8601 UTC, money in exact gp). Latest version of each record; deleted trades, their fills and voided
 * transactions are left out unless asked for.
 * <ul>
 * <li>trades: in the period when updated in it;</li>
 * <li>fills: when the latest time they cover ({@code atMax}) is in it;</li>
 * <li>transactions: when closed in it.</li>
 * </ul>
 * A file has what is the account's own, each once: its trades and fills, and the flips of its sales, wherever they are written.
 * What follows from another account's trade or choice ("Bought on ...", a group) is in that account's journal, and so is what
 * voids it. With every account in one file, the rows are all the flips there are.
 */
public final class CsvExporter
{
	public enum Kind
	{
		TRADES, FILLS, TRANSACTIONS
	}

	static final List<String> TRADE_COLUMNS = Arrays.asList("account", "trade_id", "item_id", "side", "state",
		"created_at", "updated_at", "total_qty", "filled_qty", "spent", "avg_price", "offer_price", "slot", "source",
		"note", "excluded", "deleted", "estimate");
	/** With {@link Extra}. */
	static final List<String> NAME_COLUMNS = Arrays.asList("item", "account_name");
	static final List<String> FILL_COLUMNS = Arrays.asList("account", "trade_id", "seq", "item_id", "side", "qty",
		"spent", "avg_price", "at_min", "at_max", "quality", "estimate");
	static final List<String> TRANSACTION_COLUMNS = Arrays.asList("account", "transaction_id", "type", "method",
		"item_ids", "qty_in", "qty_out", "cost", "proceeds", "tax", "other_cost", "profit", "opened_at", "closed_at",
		"group", "note", "voided", "sale_trade_id");

	/** Names next to the ids, and several accounts one after the other in one file. */
	@lombok.Value
	public static class Extra
	{
		/** False for every account but the first. */
		boolean header;
		String accountName;
		/** An item's name, null when unknown. */
		java.util.function.IntFunction<String> itemNames;

		private List<String> cells(java.util.Collection<Integer> items)
		{
			return Arrays.asList(items.stream().map(i -> nz(itemNames.apply(i))).collect(java.util.stream.Collectors.joining("; ")),
				nz(accountName));
		}
	}

	private CsvExporter()
	{
	}

	/**
	 * @param journals the accounts whose journals can hold the account's transactions or voids of them, itself included
	 *                 ({@code LedgerEngine.journalsOf})
	 * @param fromMs start of the period, inclusive (null: from the beginning)
	 * @param toMs end of the period, exclusive (null: up to now)
	 * @param includeRemoved also export deleted trades (and their fills) and voided transactions
	 * @return rows written (without the header)
	 */
	public static int export(LedgerStore store, String account, Set<String> journals, Kind kind, Long fromMs, Long toMs,
		boolean includeRemoved, OutputStream out) throws IOException
	{
		return export(store, account, journals, kind, fromMs, toMs, includeRemoved, null, out);
	}

	/** @param extra adds the {@link #NAME_COLUMNS} at the end; null: without */
	public static int export(LedgerStore store, String account, Set<String> journals, Kind kind, Long fromMs, Long toMs,
		boolean includeRemoved, Extra extra, OutputStream out) throws IOException
	{
		long from = fromMs == null ? Long.MIN_VALUE : fromMs;
		long to = toMs == null ? Long.MAX_VALUE : toMs;
		Map<String, TradeRecord> trades = new LinkedHashMap<>();
		Map<String, FillRecord> fills = new LinkedHashMap<>();
		Map<String, StoredRecord> txs = new LinkedHashMap<>();
		Set<String> voided = new HashSet<>();
		LedgerStore.RecordSink sink = e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				trades.remove(((TradeRecord) r).getId());
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			else if (kind == Kind.FILLS && r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				fills.put(f.getTradeId() + ":" + f.getSeq(), f);
			}
		};
		// records arrive at (or after) their own time, so later arrival months can only add to the period
		if (kind == Kind.TRADES || kind == Kind.FILLS)
		{
			// a trade's latest line may arrive months after the period (a late edit): the full history is needed
			store.loadAll(account, sink);
		}
		else
		{
			for (String journal : journals)
			{
				LedgerStore.RecordSink flips = e ->
				{
					LedgerRecord r = e.getRecord();
					if (r instanceof VoidRecord)
					{
						voided.add(((VoidRecord) r).getTransactionId());
					}
					else if (r instanceof TransactionRecord)
					{
						// (converted 1.x lines don't name the account: the journal's)
						String of = ((TransactionRecord) r).getAccount();
						if (account.equals(of == null ? journal : of))
						{
							txs.put(((TransactionRecord) r).getId(), e);
						}
					}
				};
				List<YearMonth> months = store.months(journal);
				if (months == null)
				{
					store.loadAll(journal, flips);
				}
				else if (!months.isEmpty())
				{
					YearMonth first = from == Long.MIN_VALUE ? months.get(0) : Months.of(from);
					store.loadMonths(journal, first, months.get(months.size() - 1), flips);
				}
			}
		}
		Writer w = new BufferedWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), 1 << 16);
		int rows = 0;
		if (extra == null || extra.isHeader())
		{
			row(w, with(columns(kind), extra == null ? null : NAME_COLUMNS));
		}
		switch (kind)
		{
			case TRADES:
				for (TradeRecord t : trades.values())
				{
					if (t.getFilledQty() == 0 || t.getUpdatedAt() < from || t.getUpdatedAt() >= to || (t.isDeleted() && !includeRemoved) || t.isGivenBack() || t.copyOf() != null)
					{
						continue;
					}
					row(w, with(Arrays.asList(account, t.getId(), str(t.getItemId()), t.isBuy() ? "buy" : "sell",
						t.getState().wire(), iso(t.getCreatedAt()), iso(t.getUpdatedAt()), str(t.getTotalQty()),
						str(t.getFilledQty()), str(t.getSpent()), avg(t.getSpent(), t.getFilledQty()),
						t.getOfferPrice() == null ? "" : str(t.getOfferPrice()), t.getSlot() == null ? "" : str(t.getSlot()),
						nz(t.getSource()), nz(t.getNote()), flag(t.isExcluded()), flag(t.isDeleted()),
						flag(V1Mapping.isEstimate(t.getExtra()))), names(extra, t.getItemId())));
					rows++;
				}
				break;
			case FILLS:
				for (FillRecord f : fills.values())
				{
					TradeRecord t = trades.get(f.getTradeId());
					boolean removed = t != null && t.isDeleted();
					if (f.getAtMax() < from || f.getAtMax() >= to || (removed && (!includeRemoved || t.isGivenBack() || t.copyOf() != null)))
					{
						continue;
					}
					row(w, with(Arrays.asList(account, f.getTradeId(), str(f.getSeq()), str(f.getItemId()),
						f.isBuy() ? "buy" : "sell", str(f.getQty()), str(f.getSpent()), avg(f.getSpent(), f.getQty()),
						iso(f.getAtMin()), iso(f.getAtMax()), f.getQuality().wire(),
						flag(V1Mapping.isEstimate(f.getExtra()))), names(extra, f.getItemId())));
					rows++;
				}
				break;
			default:
				List<StoredRecord> sorted = new ArrayList<>(txs.values());
				if (journals.size() > 1)
				{
					sorted.sort(java.util.Comparator.comparingLong(StoredRecord::getArrivedAt)); // as in one journal
				}
				for (StoredRecord line : sorted)
				{
					TransactionRecord x = (TransactionRecord) line.getRecord();
					boolean isVoid = voided.contains(x.getId());
					if (x.getClosedAt() < from || x.getClosedAt() >= to || (isVoid && !includeRemoved))
					{
						continue;
					}
					TreeSet<Integer> items = new TreeSet<>();
					int[] it = line.getItems();
					if (it != null)
					{
						for (int i : it)
						{
							items.add(i);
						}
					}
					StringBuilder ids = new StringBuilder();
					for (int i : items)
					{
						ids.append(ids.length() == 0 ? "" : ";").append(i);
					}
					row(w, with(Arrays.asList(account, x.getId(), x.getType().wire(), x.getMethod() == null ? ""
							: x.getMethod().wire(), ids.toString(), str(units(x.getInputs())), str(units(x.getOutputs())),
						opt(x.getCost()), opt(x.getProceeds()), str(x.getTax()), str(x.getOtherCost()), opt(x.getProfit()),
						x.getOpenedAt() == null ? "" : iso(x.getOpenedAt()), iso(x.getClosedAt()), nz(x.getGroup()),
						nz(x.getNote()), flag(isVoid), sale(x)), extra == null ? null : extra.cells(items)));
					rows++;
				}
		}
		w.flush();
		return rows;
	}

	/** The sell order ({@code trade_id} of the trades): one recorded in parts, or sold from several buys, has a row for each. */
	private static String sale(TransactionRecord x)
	{
		return x.getOutputs() == null ? "" : x.getOutputs().stream().filter(l -> Refs.isFill(l.getRef())).map(l -> Refs.id(l.getRef())).distinct()
			.collect(java.util.stream.Collectors.joining(";"));
	}

	private static List<String> names(Extra extra, int itemId)
	{
		return extra == null ? null : extra.cells(java.util.Collections.singletonList(itemId));
	}

	private static List<String> with(List<String> cells, List<String> more)
	{
		if (more == null)
		{
			return cells;
		}
		List<String> all = new ArrayList<>(cells);
		all.addAll(more);
		return all;
	}

	private static long units(List<Leg> legs)
	{
		long n = 0;
		if (legs != null)
		{
			for (Leg l : legs)
			{
				n += l.getTo() - l.getFrom();
			}
		}
		return n;
	}

	static String avg(long spent, long qty)
	{
		return qty <= 0 ? "" : BigDecimal.valueOf(spent).divide(BigDecimal.valueOf(qty), 2, RoundingMode.HALF_UP)
			.toPlainString();
	}

	private static String iso(long ms)
	{
		return Instant.ofEpochMilli(ms).toString();
	}

	private static String str(long v)
	{
		return Long.toString(v);
	}

	private static String opt(Long v)
	{
		return v == null ? "" : v.toString();
	}

	private static String nz(String s)
	{
		return s == null ? "" : s;
	}

	private static String flag(boolean b)
	{
		return b ? "1" : "";
	}

	static void row(Writer w, List<String> cells) throws IOException
	{
		for (int i = 0; i < cells.size(); i++)
		{
			if (i > 0)
			{
				w.write(',');
			}
			w.write(escape(cells.get(i)));
		}
		w.write("\r\n");
	}

	/** RFC 4180 quoting; a leading = + - @ is prefixed with ' so spreadsheets don't run it as a formula. */
	static String escape(String s)
	{
		if (s.isEmpty())
		{
			return s;
		}
		char c0 = s.charAt(0);
		if ((c0 == '=' || c0 == '+' || c0 == '@' || (c0 == '-' && !isNumber(s))) || c0 == '\t' || c0 == '\r')
		{
			s = "'" + s;
		}
		if (s.indexOf(',') >= 0 || s.indexOf('"') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('\r') >= 0)
		{
			return '"' + s.replace("\"", "\"\"") + '"';
		}
		return s;
	}

	private static boolean isNumber(String s)
	{
		return s.matches("-?\\d+(\\.\\d+)?");
	}

	/** Columns of an export kind (for UIs and tests). */
	public static List<String> columns(Kind kind)
	{
		return new ArrayList<>(kind == Kind.TRADES ? TRADE_COLUMNS : kind == Kind.FILLS ? FILL_COLUMNS
			: TRANSACTION_COLUMNS);
	}

}
