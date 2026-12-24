package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryEntry.Fact;
import com.flippingutilities.v2.ui.model.HistoryGroup;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.ChartFill;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Offers;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Sales;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import java.lang.ref.SoftReference;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.function.Supplier;
import lombok.RequiredArgsConstructor;

/**
 * What the item page says about an item's past: its results (flips, recipes, holdings, sales without a buy…), its GE
 * offers, and their totals over a period.
 * <p>
 * An item's history is read from the journal once and kept until the ledger changes: the page asks every second while
 * prices move, and the busiest items have thousands of lines. Rows are light until they are shown.
 * <p>
 * A result counts for the item it sold, as on the Profit tab: on the page of a part, a recipe is only "used".
 * <p>
 * Threading: the sidebar's worker threads (each read waits for the ledger thread).
 */
@RequiredArgsConstructor
final class ItemPages
{
	/** The first group is these days, today included; then this many weeks, then months. */
	private static final int DAYS = 7;
	private static final int WEEKS = 8;
	/** Groups open by themselves, newest first, while they have no more rows than this together. */
	private static final int OPEN_ROWS = 8;
	/** Trade id prefix of an offer's key: {@code o:account:trade}. */
	static final String OFFER = "o:";

	private final Supplier<V2Runtime> runtimes;
	private final Supplier<ZoneId> zone;
	private final TradeEdits edits;
	private final IntFunction<String> names;
	/** Whether something makes the item. */
	private final IntPredicate hasRecipe;

	private volatile SoftReference<Book> last = new SoftReference<>(null);

	/** One line of a list, before its words are made. */
	static final class Row
	{
		String key;
		HistoryKind kind;
		long at;
		String account;
		long qty;
		/** What the units cost, all costs of a recipe included; null = unknown. */
		Long cost;
		Long proceeds;
		long tax;
		Long profit;
		/** The transactions it stands for: the parts of one offer that ended the same way. */
		List<TransactionRecord> parts = Collections.emptyList();
		TradeRecord trade;
		/** When the units were bought, or null. */
		Long since;
		/** A reverse flip that has no later buy yet. */
		boolean waiting;
		/** The item a part went into. */
		int product;
		/** Its trade ids. */
		Set<String> trades = Collections.emptySet();
	}

	/** An item as read: everything the page's lists and totals come from. */
	private static final class Book
	{
		final Map<String, String> accounts;
		final int itemId;
		/** From when on each account shows its history; no entry: all of it. */
		final Map<String, Long> hidden;
		final long generation;
		final Map<String, TradeEdits.Item> edit = new HashMap<>();
		/** Newest first. */
		final List<Row> results = new ArrayList<>();
		final List<Row> offers = new ArrayList<>();
		final List<ChartFill> fills = new ArrayList<>();

		Book(Map<String, String> accounts, int itemId, Map<String, Long> hidden, long generation)
		{
			this.accounts = accounts;
			this.itemId = itemId;
			this.hidden = hidden;
			this.generation = generation;
		}

		boolean is(Map<String, String> accounts, int itemId, Map<String, Long> hidden, long generation)
		{
			return itemId == this.itemId && generation == this.generation && accounts.equals(this.accounts) && hidden.equals(this.hidden);
		}

		boolean shows(String account, long at)
		{
			return at >= hidden.getOrDefault(account, 0L);
		}
	}

	/** @param accounts the names of the accounts shown, by id */
	private Book book(Map<String, String> accounts, int itemId, Map<String, Long> hidden)
	{
		V2Runtime r = runtimes.get();
		long generation = r.snapshot().getGeneration();
		Book b = last.get();
		if (b != null && b.is(accounts, itemId, hidden, generation))
		{
			return b;
		}
		b = new Book(accounts, itemId, hidden, generation);
		for (String a : accounts.keySet())
		{
			read(b, a, r.engine().itemHistory(a, itemId).join(), r.snapshot().position(a, itemId));
		}
		b.results.sort(Comparator.comparingLong((Row x) -> x.at).reversed());
		b.offers.sort(Comparator.comparingLong((Row x) -> x.at).reversed());
		b.fills.sort(Comparator.comparingLong(ChartFill::getAtMs));
		last = new SoftReference<>(b);
		return b;
	}

	private void read(Book b, String account, LedgerEngine.ItemHistory h, LedgerPosition p)
	{
		TradeEdits.Item edit = edits.item(account, h);
		b.edit.put(account, edit);
		Set<String> movements = new HashSet<>();
		Map<String, long[]> fills = new LinkedHashMap<>();
		for (StoredRecord s : h.getFacts())
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof MovementRecord && ((MovementRecord) r).getItemId() == b.itemId)
			{
				movements.add(((MovementRecord) r).getId());
			}
			else if (r instanceof FillRecord && ((FillRecord) r).getItemId() == b.itemId && account.equals(((FillRecord) r).getAccount()))
			{
				FillRecord f = (FillRecord) r;
				if (f.getQty() > 0 && edit.countsFill(f.getTradeId()))
				{
					// a fill written again replaces its line
					fills.put(f.getTradeId() + ":" + f.getSeq(), new long[]{f.getAtMax(), f.getSpent(), f.getQty(), f.isBuy() ? 1 : 0});
				}
			}
		}
		fills.values().forEach(f -> b.fills.add(new ChartFill(f[0], f[1] / f[2], f[3] == 1, f[2])));
		Map<String, List<TransactionRecord>> sales = new LinkedHashMap<>();
		for (TransactionRecord x : h.getTransactions())
		{
			if (account.equals(x.getAccount()) && b.shows(account, x.getClosedAt()))
			{
				sales.computeIfAbsent(saleKey(x, b.itemId, zone.get()), k -> new ArrayList<>(1)).add(x);
			}
		}
		sales.values().forEach(parts -> b.results.add(result(parts, account, b.itemId, edit, movements)));
		if (p != null)
		{
			lots(b, account, p);
		}
		for (Row x : edit.rows())
		{
			addIfShown(b, b.results, x);
		}
		for (TradeRecord t : edit.trades())
		{
			if (t.getItemId() == b.itemId && t.getFilledQty() > 0 && edit.counts(t))
			{
				addIfShown(b, b.offers, tradeRow(OFFER, t.isBuy() ? HistoryKind.BOUGHT : HistoryKind.SOLD, account, t, t.getFilledQty()));
			}
		}
	}

	private static void addIfShown(Book b, List<Row> to, Row x)
	{
		if (b.shows(x.account, x.at))
		{
			to.add(x);
		}
	}

	/** A row that stands for a trade: an offer, a sale without its buy, a deleted one. */
	static Row tradeRow(String prefix, HistoryKind kind, String account, TradeRecord t, long qty)
	{
		Row x = new Row();
		x.key = prefix + account + ":" + t.getId();
		x.kind = kind;
		x.at = t.getUpdatedAt();
		x.account = account;
		x.qty = qty;
		x.trade = t;
		x.trades = Collections.singleton(t.getId());
		return x;
	}

	/**
	 * What belongs on one row: an offer that filled in parts is one sale, not one per part. Parts of different days stay
	 * apart, so that the days add up to the Profit tab's; so do units whose profit isn't known (what they were made from ran out),
	 * so that the row of the others keeps theirs.
	 */
	private static String saleKey(TransactionRecord x, int itemId, ZoneId zone)
	{
		if (x.getMethod() == Method.LEGACY || x.getOutputs().isEmpty() || !Refs.isFill(x.getOutputs().get(0).getRef()))
		{
			return x.getId();
		}
		// on the page of what it was made from there is no profit to know
		boolean used = x.getType() == TxKind.RECIPE && x.getTree() != null && x.getTree().getItemId() != itemId;
		return Refs.id(x.getOutputs().get(0).getRef()) + ":" + x.getType() + ":" + x.isOpen() + ":" + x.getPool() + ":" + day(x.getClosedAt(), zone)
			+ ":" + (used || x.getProfit() != null);
	}

	/** The transactions of the row whose key is {@code id} (its first one's), or none when it is gone. */
	static List<TransactionRecord> sale(Collection<TransactionRecord> all, String account, int itemId, String id, ZoneId zone)
	{
		String key = null;
		for (TransactionRecord x : all)
		{
			key = x.getId().equals(id) && account.equals(x.getAccount()) ? saleKey(x, itemId, zone) : key;
		}
		List<TransactionRecord> out = new ArrayList<>();
		for (TransactionRecord x : all)
		{
			if (key != null && account.equals(x.getAccount()) && key.equals(saleKey(x, itemId, zone)))
			{
				out.add(x);
			}
		}
		return out;
	}

	private static Row result(List<TransactionRecord> parts, String account, int itemId, TradeEdits.Item edit, Set<String> movements)
	{
		TransactionRecord x = parts.get(0);
		Row r = new Row();
		r.key = x.getId();
		r.account = account;
		r.parts = parts;
		r.trades = new HashSet<>();
		boolean mine = x.getType() != TxKind.RECIPE || (x.getTree() != null ? x.getTree().getItemId() == itemId
			: x.getOutputs().stream().anyMatch(l -> ofItem(l, itemId, edit, movements)));
		r.kind = !mine ? HistoryKind.USED : kind(x);
		r.product = mine || x.getTree() == null ? 0 : x.getTree().getItemId();
		r.waiting = x.isOpen();
		boolean cost = true, proceeds = true, profit = true;
		long c = 0, s = 0, made = 0;
		for (TransactionRecord p : parts)
		{
			r.at = Math.max(r.at, p.getClosedAt());
			r.since = p.getOpenedAt() == null ? r.since : r.since == null ? p.getOpenedAt() : Long.valueOf(Math.min(r.since, p.getOpenedAt()));
			r.trades.addAll(TradeEdits.tradesOf(p));
			// a write-off only has what was written off; a part only the units of this item
			for (Leg l : !mine || p.getOutputs().isEmpty() ? p.getInputs() : p.getOutputs())
			{
				r.qty += mine || ofItem(l, itemId, edit, movements) ? l.qty() : 0;
			}
			cost &= p.getCost() != null;
			proceeds &= p.getProceeds() != null;
			profit &= p.getProfit() != null;
			c += p.getCost() == null ? 0 : p.getCost() + p.getOtherCost() - p.getRetained();
			s += p.getProceeds() == null ? 0 : p.getProceeds();
			r.tax += p.getTax();
			made += p.getProfit() == null ? 0 : p.getProfit();
		}
		if (mine)
		{
			r.cost = cost ? Long.valueOf(c) : null;
			r.proceeds = proceeds ? Long.valueOf(s) : null;
			r.profit = profit ? Long.valueOf(made) : null;
		}
		return r;
	}

	private static boolean ofItem(Leg l, int itemId, TradeEdits.Item edit, Set<String> movements)
	{
		TradeRecord t = Refs.isFill(l.getRef()) ? edit.trade(Refs.id(l.getRef())) : null;
		return t != null ? t.getItemId() == itemId : movements.contains(Refs.id(l.getRef()));
	}

	private static HistoryKind kind(TransactionRecord x)
	{
		switch (x.getType())
		{
			case REVERSE:
				return HistoryKind.REVERSE;
			case RECIPE:
				return HistoryKind.RECIPE;
			case ALCH:
				return HistoryKind.ALCH;
			case WRITEOFF:
				return HistoryKind.GONE;
			case TRADE:
				return HistoryKind.TRADED;
			case TRANSFER:
				return HistoryKind.MOVED;
			case PRODUCED:
				return HistoryKind.MADE;
			default:
				return HistoryKind.FLIP;
		}
	}

	/** What is held, a buy offer per row. */
	private static void lots(Book b, String account, LedgerPosition p)
	{
		Map<String, Row> rows = new LinkedHashMap<>();
		for (Ledger.OpenUnits u : p.getOpenLots())
		{
			if (!b.shows(account, u.orderTime))
			{
				continue;
			}
			Pool pool = u.pool == null ? Pool.FLIP : u.pool;
			String trade = Refs.isFill(u.ref) ? Refs.id(u.ref) : u.ref;
			Row x = rows.computeIfAbsent(pool + ":" + trade, k ->
			{
				Row n = new Row();
				// (not the unit it starts at: an open row stays open while more of them sell)
				n.key = account + ":h:" + trade + ":" + pool.wire();
				n.kind = pool == Pool.MERCH ? HistoryKind.INVEST : pool == Pool.PERSONAL ? HistoryKind.KEPT : HistoryKind.HOLDING;
				n.account = account;
				n.cost = 0L;
				n.trades = Refs.isFill(u.ref) ? Collections.singleton(trade) : Collections.<String>emptySet();
				return n;
			});
			x.at = Math.max(x.at, u.orderTime);
			x.qty += u.qty();
			x.cost = x.cost == null || u.value() == null ? null : Long.valueOf(x.cost + u.value());
		}
		b.results.addAll(rows.values());
	}

	// ------------------------------------------------------------------ the page

	/**
	 * Fills in what the item's past has to say.
	 *
	 * @param hidden from when on each account shows its history, for those that hide some
	 */
	void fill(ItemPageSnapshot.ItemPageSnapshotBuilder out, Map<String, String> accounts, int itemId, Map<String, Long> hidden, ItemQuery q, Period.Range range,
		long nowMs)
	{
		Book b = book(accounts, itemId, hidden);
		Sales sales = Sales.NONE;
		long made = 0;
		boolean anyMade = false;
		Row lastFlip = null;
		Map<HistoryKind, Integer> counts = new EnumMap<>(HistoryKind.class);
		List<Row> results = new ArrayList<>();
		for (Row r : b.results)
		{
			Row x = r.kind == HistoryKind.MISSING_BUY && runtimes.get().buyMayCome(r.account, itemId, r.at) ? coming(r) : r;
			boolean sale = x.profit != null && x.cost != null && x.proceeds != null && x.kind != HistoryKind.GONE && x.kind != HistoryKind.MOVED;
			lastFlip = lastFlip == null && sale ? x : lastFlip;
			if (!range.contains(x.at))
			{
				continue;
			}
			results.add(x);
			counts.merge(x.kind, 1, Integer::sum);
			if (x.profit != null)
			{
				made += x.profit;
				anyMade = true;
			}
			sales = sale ? sales.plus(x.qty, x.cost, x.proceeds, x.profit) : sales;
		}
		Offers bought = Offers.NONE;
		Offers sold = Offers.NONE;
		List<Row> offers = new ArrayList<>();
		for (Row x : b.offers)
		{
			if (range.contains(x.at))
			{
				offers.add(x);
				bought = x.trade.isBuy() ? bought.plus(x.trade.getFilledQty(), x.trade.getSpent()) : bought;
				sold = x.trade.isBuy() ? sold : sold.plus(x.trade.getFilledQty(), x.trade.getSpent());
			}
		}
		HistoryKind filter = q.isOffers() || !counts.containsKey(q.getFilter()) ? null : q.getFilter();
		List<Row> shown = q.isOffers() ? offers : results;
		if (filter != null)
		{
			shown.removeIf(x -> x.kind != filter);
		}
		long lastTraded = b.offers.isEmpty() ? 0 : b.offers.get(0).at;
		// history kept from 1.x may have results without their offers
		lastTraded = Math.max(lastTraded, b.results.isEmpty() ? 0 : b.results.get(0).at);
		out.period(q.getPeriod()).made(anyMade ? Long.valueOf(made) : null).sales(sales)
			.lastFlip(lastFlip == null ? null : Sales.NONE.plus(lastFlip.qty, lastFlip.cost, lastFlip.proceeds, lastFlip.profit))
			.lastFlipAt(lastFlip == null ? null : lastFlip.at).bought(bought).sold(sold).kindCounts(counts).filter(filter)
			.lastTradedAt(lastTraded == 0 ? null : lastTraded).fills(b.fills).groups(groups(b, shown, q, day(Math.max(0, range.getFromMs()), zone.get()), nowMs));
	}

	/** A sale without a buy, as long as that one can still come. Asked for each page: the book is kept until the ledger moves. */
	private static Row coming(Row x)
	{
		Row out = tradeRow("", HistoryKind.BUY_COMING, x.account, x.trade, x.qty);
		out.key = x.key;
		return out;
	}

	private static LocalDate day(long at, ZoneId zone)
	{
		return Instant.ofEpochMilli(at).atZone(zone).toLocalDate();
	}

	/** @param since the first day of the period */
	private List<HistoryGroup> groups(Book b, List<Row> rows, ItemQuery q, LocalDate since, long nowMs)
	{
		ZoneId z = zone.get();
		LocalDate today = day(nowMs, z);
		LocalDate firstDay = today.minusDays(DAYS - 1);
		LocalDate firstWeek = firstDay.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(WEEKS - 1);
		Map<String, List<Row>> by = new LinkedHashMap<>();
		Map<String, HistoryGroup> heads = new HashMap<>();
		for (Row x : rows)
		{
			LocalDate d = day(x.at, z);
			LocalDate from;
			LocalDate to;
			HistoryGroup.Span span;
			if (!d.isBefore(firstDay))
			{
				from = firstDay.isBefore(since) ? since : firstDay;
				to = today;
				span = HistoryGroup.Span.RECENT;
			}
			else if (!d.isBefore(firstWeek))
			{
				from = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
				to = min(from.plusDays(6), firstDay.minusDays(1));
				span = HistoryGroup.Span.WEEK;
			}
			else
			{
				from = d.withDayOfMonth(1);
				to = min(YearMonth.from(d).atEndOfMonth(), firstWeek.minusDays(1));
				span = HistoryGroup.Span.MONTH;
			}
			String key = span.name().charAt(0) + ":" + from;
			by.computeIfAbsent(key, k -> new ArrayList<>()).add(x);
			heads.computeIfAbsent(key, k -> HistoryGroup.builder().key(k).span(span).from(from).to(to).entries(Collections.emptyList()).build());
		}
		List<HistoryGroup> out = new ArrayList<>();
		int shown = 0;
		for (Map.Entry<String, List<Row>> e : by.entrySet())
		{
			List<Row> g = e.getValue();
			boolean everything = q.getOpen() == null;
			boolean byItself = out.isEmpty() || shown + g.size() <= OPEN_ROWS;
			boolean open = everything || q.getOpen().getOrDefault(e.getKey(), byItself);
			int n = !open ? 0 : everything ? g.size() : Math.min(g.size(), q.getRows().getOrDefault(e.getKey(), ItemQuery.GROUP_ROWS));
			// once one stays folded, so do the older ones
			shown = byItself ? shown + g.size() : Integer.MAX_VALUE / 2;
			Long profit = null;
			int notCounted = 0;
			for (Row x : g)
			{
				profit = x.profit == null ? profit : Long.valueOf((profit == null ? 0 : profit) + x.profit);
				notCounted += x.kind == HistoryKind.MISSING_BUY ? 1 : 0;
			}
			List<HistoryEntry> entries = new ArrayList<>(n);
			for (Row x : g.subList(0, n))
			{
				entries.add(entry(b, x, nowMs, z));
			}
			out.add(heads.get(e.getKey()).toBuilder().count(g.size()).profit(profit).notCounted(notCounted).open(open).entries(entries).build());
		}
		return out;
	}

	private static LocalDate min(LocalDate a, LocalDate b)
	{
		return a.isBefore(b) ? a : b;
	}

	// ------------------------------------------------------------------ words

	private HistoryEntry entry(Book b, Row x, long nowMs, ZoneId z)
	{
		HistoryEntry.HistoryEntryBuilder out = HistoryEntry.builder().key(x.key).kind(x.kind).atMs(x.at).accountName(b.accounts.get(x.account))
			.profit(x.profit).qty(x.qty);
		b.edit.get(x.account).mark(out, x.parts, x.trades);
		List<Fact> facts = new ArrayList<>();
		String when = when(x.at, z);
		if (x.trade != null)
		{
			long each = x.trade.getSpent() / Math.max(1, x.trade.getFilledQty());
			out.qtyText(UiFormat.qty(x.qty) + (x.trade.isBuy() ? " bought" : " sold")).detail(UiFormat.price(each));
			facts.add(new Fact("Price each", UiFormat.exact(each)));
			facts.add(new Fact("Total", UiFormat.exact(x.trade.getSpent())));
			if (x.trade.getTotalQty() > x.trade.getFilledQty())
			{
				facts.add(new Fact("Filled", UiFormat.exact(x.trade.getFilledQty()) + " of " + UiFormat.exact(x.trade.getTotalQty())));
			}
			facts.add(new Fact(x.trade.isBuy() ? "Bought" : "Sold", when));
			boolean missing = x.kind == HistoryKind.MISSING_BUY;
			return out.makeable(missing && hasRecipe.test(b.itemId)).facts(facts).build();
		}
		long q = Math.max(1, x.qty);
		boolean legacy = !x.parts.isEmpty() && x.parts.get(0).getMethod() == Method.LEGACY;
		switch (x.kind)
		{
			case HOLDING:
			case KEPT:
			case INVEST:
				out.qtyText(UiFormat.qty(x.qty) + " bought").detail(x.cost == null ? "" : UiFormat.price(x.cost / q))
					.sideText(UiFormat.duration(Math.max(0, nowMs - x.at)) + " ago");
				facts.add(new Fact("Price each", x.cost == null ? "unknown" : UiFormat.exact(x.cost / q)));
				facts.add(new Fact("Bought", when));
				return out.facts(facts).build();
			case USED:
				out.qtyText(UiFormat.qty(x.qty) + " used").detail(x.product == 0 ? "in a recipe" : "for " + names.apply(x.product));
				facts.add(new Fact("Used", when));
				return out.sideText("").facts(facts).build();
			case GONE:
				TransactionRecord gone = x.parts.get(0);
				out.qtyText(UiFormat.qty(x.qty) + " gone").detail(gone.getWriteoffMode() == WriteoffMode.LOSS ? "counted as a loss" : "");
				facts.add(new Fact("Marked as gone", when));
				return out.facts(facts).build();
			case MOVED:
				out.qtyText(UiFormat.qty(x.qty) + " moved").detail("to another account").profit(null).sideText("");
				facts.add(new Fact("Moved", when));
				return out.facts(facts).build();
			default:
		}
		out.qtyText(UiFormat.qty(x.qty));
		if (x.waiting)
		{
			out.qtyText(UiFormat.qty(x.qty) + " sold").detail(x.proceeds == null ? "" : UiFormat.price(x.proceeds / q)).sideText("waits for a buy");
		}
		else if (x.cost != null && x.proceeds != null)
		{
			out.detail(UiFormat.price(x.cost / q) + " -> " + UiFormat.price(x.proceeds / q));
			facts.add(new Fact(x.kind == HistoryKind.RECIPE ? "Parts cost each" : "Bought at", UiFormat.exact(x.cost / q)));
			facts.add(new Fact("Sold at", UiFormat.exact(x.proceeds / q)));
			facts.add(new Fact("Tax", UiFormat.exact(x.tax)));
			if (x.profit != null)
			{
				facts.add(new Fact("Profit", signed(x.profit) + (x.cost > 0 ? ", ROI " + UiFormat.percent((double) x.profit / x.cost) : "")));
				if (x.qty > 1)
				{
					facts.add(new Fact("Profit each", signed(x.profit / x.qty)));
				}
			}
		}
		else
		{
			out.detail(legacy ? "from 1.x" : x.proceeds == null ? "" : UiFormat.price(x.proceeds / q));
		}
		boolean back = x.kind == HistoryKind.REVERSE && !x.waiting;
		if (back && x.since != null)
		{
			facts.add(new Fact("Sold", when(x.since, z)));
		}
		facts.add(new Fact(back ? "Bought back" : "Sold", when));
		if (!back && x.since != null && x.at > x.since)
		{
			facts.add(new Fact("Held for", UiFormat.duration(x.at - x.since)));
		}
		boolean pairs = !legacy && (x.kind == HistoryKind.FLIP || x.kind == HistoryKind.REVERSE);
		return out.swappable(pairs).makeable(!legacy && x.kind == HistoryKind.FLIP && hasRecipe.test(b.itemId)).facts(facts).build();
	}

	private static String signed(long gp)
	{
		return (gp > 0 ? "+" : "") + UiFormat.exact(gp);
	}

	private static String when(long at, ZoneId z)
	{
		java.time.ZonedDateTime t = Instant.ofEpochMilli(at).atZone(z);
		return UiFormat.day(t.toLocalDate()) + " " + com.flippingutilities.utilities.ClockTime.of(t);
	}
}
