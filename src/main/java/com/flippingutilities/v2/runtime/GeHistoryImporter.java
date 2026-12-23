package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.GeImportSource;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;

/**
 * The GE history tab import over 2.0: the tab's entries (captured on the client thread when the tab opens) are
 * matched against the account's latest trades (multiset by item, side, quantity and price: {@link GeHistoryDedup}), and
 * the selected untracked ones are written with {@link V2Runtime#importTrades} (source {@code import}). Serves the sidebar
 * screen ({@link GeImportSource}).
 * <p>
 * <b>When.</b> The tab shows no times, only an order: newest first. An untracked entry happened between its tracked
 * neighbours, so that is the time it gets: a buy imported below a sale already recorded can still pay for that sale.
 * <p>
 * <b>The rest of an order.</b> An order that ended while logged out, collected before 2.0 saw it, is closed with the
 * units 2.0 had seen. Its tab entry shows all of them: importing it completes that trade instead of adding a second one.
 * <p>
 * Threading: {@link #captured} is any thread; the rest runs off the EDT and the client thread (it waits for the
 * ledger thread).
 */
public final class GeHistoryImporter implements GeImportSource
{
	/** One tab entry as captured. */
	@Value
	public static class Entry
	{
		int itemId;
		boolean buy;
		long qty;
		long priceEach;
		/** Everything paid or received, before tax: exact where the tab shows a total, which a price each rounds off. */
		long total;

		public Entry(int itemId, boolean buy, long qty, long priceEach)
		{
			this(itemId, buy, qty, priceEach, qty * priceEach);
		}

		public Entry(int itemId, boolean buy, long qty, long priceEach, long total)
		{
			this.itemId = itemId;
			this.buy = buy;
			this.qty = qty;
			this.priceEach = priceEach;
			this.total = total;
		}

		GeHistoryDedup.Key key()
		{
			return new GeHistoryDedup.Key(itemId, buy, qty, priceEach);
		}
	}

	/** What the tab showed, for which account. */
	@Value
	static class Tab
	{
		String id;
		String hash;
		String accountName;
		/** When the tab was read: everything on it happened before. */
		long at;
		List<Entry> entries;
		/** Ids the selection of this tab is written under (a double click sends the same ids: written once). */
		List<String> ids;
	}

	private final Supplier<V2Runtime> runtimes;
	private final IntFunction<String> names;
	private volatile Tab tab;
	/** The screen's last match: reused while the ledger didn't change (its refreshes don't rescan the journals). */
	private volatile Cached cached;

	@Value
	private static class Cached
	{
		String hash;
		long generation;
		List<TradeRecord> trades;
	}

	private final LongSupplier clock;

	public GeHistoryImporter(Supplier<V2Runtime> runtimes, IntFunction<String> names)
	{
		this(runtimes, names, System::currentTimeMillis);
	}

	/** @param clock when a tab was read */
	public GeHistoryImporter(Supplier<V2Runtime> runtimes, IntFunction<String> names, LongSupplier clock)
	{
		this.runtimes = runtimes;
		this.names = names;
		this.clock = clock;
	}

	/** The GE history tab opened in game: its entries, top (newest) first. */
	public void captured(String hash, String accountName, List<Entry> entries)
	{
		List<String> ids = new ArrayList<>();
		for (int i = 0; i < entries.size(); i++)
		{
			ids.add("ge-" + UUID.randomUUID().toString().replace("-", ""));
		}
		tab = new Tab(UUID.randomUUID().toString(), hash, accountName, clock.getAsLong(), Collections.unmodifiableList(new ArrayList<>(entries)), ids);
	}

	public static Entry entryOf(OfferEvent o)
	{
		long qty = o.getCurrentQuantityInTrade();
		Double exact = o.getExactPreTaxPrice();
		return new Entry(o.getItemId(), o.isBuy(), qty, o.getPreTaxPrice(), exact == null ? qty * o.getPreTaxPrice() : Math.round(exact * qty));
	}

	/** The account's latest finished trades, read again when the ledger moved. */
	private List<TradeRecord> latest(V2Runtime r, String hash)
	{
		long gen = r.snapshot().getGeneration();
		Cached c = cached;
		if (c != null && c.getHash().equals(hash) && c.getGeneration() == gen)
		{
			return c.getTrades();
		}
		List<TradeRecord> trades = r.latestTrades(hash, GeHistoryDedup.RECENT_TRADES).join();
		cached = new Cached(hash, gen, trades);
		return trades;
	}

	private static GeHistoryDedup.Key keyOf(TradeRecord t)
	{
		return new GeHistoryDedup.Key(t.getItemId(), t.isBuy(), t.getFilledQty(), t.getSpent() / t.getFilledQty());
	}

	private static List<GeHistoryDedup.Key> keysOf(List<TradeRecord> trades)
	{
		List<GeHistoryDedup.Key> out = new ArrayList<>();
		trades.forEach(t -> out.add(keyOf(t)));
		return out;
	}

	/** When each tab entry already tracked happened, by its trade; 0 for the others. {@code matched}: takes those trades. */
	private static long[] trackedAt(Tab t, List<TradeRecord> latest, Set<String> matched)
	{
		long[] at = new long[t.getEntries().size()];
		boolean[] used = new boolean[latest.size()];
		for (int i = 0; i < at.length; i++)
		{
			for (int k = 0; k < used.length && at[i] == 0; k++)
			{
				if (!used[k] && keyOf(latest.get(k)).equals(t.getEntries().get(i).key()))
				{
					used[k] = true;
					at[i] = latest.get(k).getUpdatedAt();
					matched.add(latest.get(k).getId());
				}
			}
		}
		return at;
	}

	/** The rows to write as trades, each between its tracked neighbours' times. */
	private static List<V2Runtime.Imported> plan(Tab t, List<Integer> rows, List<TradeRecord> latest)
	{
		// trades that are a row of their own, or already finished by one: no other row finishes them
		Set<String> taken = new java.util.HashSet<>();
		long[] tracked = trackedAt(t, latest, taken);
		List<V2Runtime.Imported> out = new ArrayList<>();
		long before = t.getAt();
		for (int i = 0; i < tracked.length; i++)
		{
			if (tracked[i] > 0)
			{
				before = Math.min(before, tracked[i]);
			}
			if (!rows.contains(i))
			{
				continue;
			}
			long after = 0;
			for (int j = i + 1; j < tracked.length && after == 0; j++)
			{
				after = tracked[j];
			}
			long at = Math.max(before - 1, Math.min(after, before));
			before = at;
			Entry e = t.getEntries().get(i);
			TradeRecord open = endedUnseen(e, latest, taken);
			out.add(new V2Runtime.Imported(TradeRecord.builder().id(t.getIds().get(i)).itemId(e.getItemId()).buy(e.isBuy())
				.totalQty(e.getQty()).filledQty(e.getQty()).spent(e.getTotal()).offerPrice(e.getPriceEach())
				.state(TradeState.COMPLETE).createdAt(after == 0 ? at : Math.min(after, at)).updatedAt(at).build(),
				open == null ? null : open.getId()));
		}
		return out;
	}

	/**
	 * The trade 2.0 closed without seeing its end ({@link FillCoalescer#UNOBSERVED}) that this entry finishes: same item
	 * and side, more units than it has, no more than it was listed for.
	 *
	 * @param taken trades other rows are
	 */
	private static TradeRecord endedUnseen(Entry e, List<TradeRecord> latest, Set<String> taken)
	{
		for (TradeRecord t : latest)
		{
			if (t.getExtra() != null && t.getExtra().contains("\"" + FillCoalescer.UNOBSERVED + "\"") && t.getItemId() == e.getItemId()
				&& t.isBuy() == e.isBuy() && t.getFilledQty() < e.getQty() && t.getTotalQty() >= e.getQty()
				&& t.getSpent() <= e.getTotal() && taken.add(t.getId()))
			{
				return t;
			}
		}
		return null;
	}

	private static List<GeHistoryDedup.Key> keys(Tab t)
	{
		List<GeHistoryDedup.Key> out = new ArrayList<>();
		t.getEntries().forEach(e -> out.add(e.key()));
		return out;
	}

	private String unavailable(V2Runtime r, String hash)
	{
		if (r == null)
		{
			return "2.0 isn't running";
		}
		if (hash == null || !r.upgraded(hash))
		{
			return "This account isn't recorded by 2.0 yet";
		}
		if (r.holdsOffers(hash))
		{
			return V2Runtime.STILL_SYNCING;
		}
		return null;
	}

	// ================================================================== GeImportSource

	@Override
	public Snapshot tab()
	{
		Tab t = tab;
		if (t == null)
		{
			return null;
		}
		V2Runtime r = runtimes.get();
		String why = unavailable(r, t.getHash());
		boolean[] tracked = why != null ? new boolean[t.getEntries().size()] : GeHistoryDedup.tracked(keys(t), keysOf(latest(r, t.getHash())));
		List<Row> rows = new ArrayList<>();
		for (int i = 0; i < t.getEntries().size(); i++)
		{
			Entry e = t.getEntries().get(i);
			String n = names.apply(e.getItemId());
			rows.add(new Row(i, e.getItemId(), n == null ? "Item " + e.getItemId() : n, e.isBuy(), e.getQty(), e.getPriceEach(),
				tracked[i]));
		}
		return new Snapshot(t.getId(), t.getAccountName(), Collections.unmodifiableList(rows), why);
	}

	@Override
	public ActionResult importRows(String tabId, Set<Integer> indexes)
	{
		Tab t = tab;
		V2Runtime r = runtimes.get();
		String why = t == null ? "Open the GE history in game first"
			: !t.getId().equals(tabId) ? "The GE history was opened again: check the list and add again"
			: unavailable(r, t.getHash());
		if (why != null)
		{
			return ActionResult.failed(why);
		}
		List<TradeRecord> latest = r.latestTrades(t.getHash(), GeHistoryDedup.RECENT_TRADES).join();
		List<Integer> write = GeHistoryDedup.toImport(keys(t), indexes, keysOf(latest));
		if (write.isEmpty())
		{
			return ActionResult.failed("Those are tracked already");
		}
		int n;
		try
		{
			n = r.importGeHistory(t.getHash(), plan(t, write, latest)).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			Throwable c = e.getCause() == null ? e : e.getCause();
			return ActionResult.failed(c instanceof IllegalStateException ? c.getMessage() : "That didn't work. Nothing was added");
		}
		if (n == 0)
		{
			return ActionResult.failed("Those are tracked already");
		}
		// no undo: a trade is removed from its item page's history, like any recorded trade
		return ActionResult.done("Added " + n + " trade" + (n == 1 ? "" : "s") + " from the GE history", null);
	}
}
