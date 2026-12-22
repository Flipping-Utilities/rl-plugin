package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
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
 * matched against the account's recent trades ({@link V2Runtime#recentTrades}, multiset by item, side, quantity and
 * price: {@link GeHistoryDedup}), and the selected untracked ones are written with {@link V2Runtime#importTrades}
 * (source {@code import}). Serves the sidebar screen ({@link GeImportSource}); the classic panel keeps its 1.x path
 * (it reads on the EDT) until it is deleted.
 * <p>
 * Threading: {@link #captured} is any thread; the rest runs off the EDT and the client thread (it waits for the
 * ledger thread).
 */
public final class GeHistoryImporter implements GeImportSource
{
	/** How far back the tab is matched: the tab holds the last 20 offers, rarely older than this. */
	static final long LOOKBACK_MS = 400L * 86_400_000L;

	/** One tab entry as captured. */
	@Value
	public static class Entry
	{
		int itemId;
		boolean buy;
		long qty;
		long priceEach;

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
		List<GeHistoryDedup.Key> keys;
	}

	private final LongSupplier clock;

	public GeHistoryImporter(Supplier<V2Runtime> runtimes, IntFunction<String> names)
	{
		this(runtimes, names, System::currentTimeMillis);
	}

	/** @param clock for how far back the tab is matched (the trades themselves are stamped by the runtime) */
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
		tab = new Tab(UUID.randomUUID().toString(), hash, accountName, Collections.unmodifiableList(new ArrayList<>(entries)), ids);
	}

	public static Entry entryOf(OfferEvent o)
	{
		return new Entry(o.getItemId(), o.isBuy(), o.getCurrentQuantityInTrade(), o.getPreTaxPrice());
	}

	/**
	 * Keys of the account's most recent finished trades (complete, or cancelled after a fill: the tab lists those too),
	 * newest first, at most {@code limit}.
	 */
	private List<GeHistoryDedup.Key> existing(V2Runtime r, String hash, int limit)
	{
		List<TradeRecord> trades = new ArrayList<>(r.recentTrades(hash, clock.getAsLong() - LOOKBACK_MS).join());
		trades.removeIf(t -> t.isDeleted() || t.getFilledQty() <= 0 || t.getState() == TradeState.ACTIVE);
		trades.sort((a, b) -> Long.compare(b.getUpdatedAt(), a.getUpdatedAt()));
		List<GeHistoryDedup.Key> out = new ArrayList<>();
		for (TradeRecord t : trades.subList(0, Math.min(limit, trades.size())))
		{
			out.add(new GeHistoryDedup.Key(t.getItemId(), t.isBuy(), t.getFilledQty(), t.getSpent() / t.getFilledQty()));
		}
		return out;
	}

	private List<GeHistoryDedup.Key> existingCached(V2Runtime r, String hash)
	{
		long gen = r.snapshot().getGeneration();
		Cached c = cached;
		if (c != null && c.getHash().equals(hash) && c.getGeneration() == gen)
		{
			return c.getKeys();
		}
		List<GeHistoryDedup.Key> keys = existing(r, hash, GeHistoryDedup.RECENT_TRADES);
		cached = new Cached(hash, gen, keys);
		return keys;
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
		boolean[] tracked = why != null ? new boolean[t.getEntries().size()] : GeHistoryDedup.tracked(keys(t), existingCached(r, t.getHash()));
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
		List<Integer> write = GeHistoryDedup.toImport(keys(t), indexes, existing(r, t.getHash(), GeHistoryDedup.RECENT_TRADES));
		if (write.isEmpty())
		{
			return ActionResult.failed("Those are tracked already");
		}
		List<TradeRecord> trades = new ArrayList<>();
		for (int i : write)
		{
			Entry e = t.getEntries().get(i);
			trades.add(TradeRecord.builder().id(t.getIds().get(i)).itemId(e.getItemId()).buy(e.isBuy()).totalQty(e.getQty())
				.filledQty(e.getQty()).spent(e.getQty() * e.getPriceEach()).offerPrice(e.getPriceEach())
				.state(TradeState.COMPLETE).build());
		}
		int n;
		try
		{
			n = r.importTrades(t.getHash(), trades).join();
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
