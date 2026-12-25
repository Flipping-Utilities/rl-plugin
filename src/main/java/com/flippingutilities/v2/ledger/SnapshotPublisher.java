package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Tax;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;

/**
 * Publishes the immutable {@link LedgerSnapshot} readers see after each command: positions per account and item
 * (from a cache of open lots per position, refreshed for the items a command touched), the hot window's transactions
 * in snapshot order, totals and suggestions. Also keeps the hot window's transactions by id and item, and the change
 * counters prepared groups check ({@link #touched}, {@link #unchangedSince}).
 */
// logs under the engine's name, as before the split
@Slf4j(topic = "com.flippingutilities.v2.ledger.LedgerEngine")
final class SnapshotPublisher
{
	// All fields belong to the ledger thread, like the ledger (not thread-safe).
	private final EngineState state;

	/**
	 * Open lots per account and item as of the last snapshot, with their aggregates (held, cost, unknown-cost units,
	 * held since, units per pool). Rebuilding them from every open lot of the hot ledger took ~35 ms on the largest
	 * corpus history (26k lots, sorted) after every command, most of the ledger thread's time per trade (perf
	 * follow-up). The in-order hot path only changes the books of the items it journals, so the next snapshot redoes
	 * those items only; anything else (open, rebuild, recalculation, reseed) drops the cache and the next snapshot
	 * redoes everything.
	 */
	Map<String, Map<Integer, OpenAgg>> openCache;
	final Set<Integer> openDirty = new HashSet<>();
	private static final Pool[] POOLS = Pool.values();
	static final Comparator<Ledger.OpenUnits> LOT_ORDER = Comparator.comparingLong((Ledger.OpenUnits u) -> u.orderTime)
		.thenComparing(u -> u.ref).thenComparingLong(u -> u.from);
	/** Tests: every incremental snapshot is compared with one rebuilt from every open lot. */
	static final boolean CHECK_SNAPSHOTS = Boolean.getBoolean("flipping.v2.checkSnapshots");

	SnapshotPublisher(EngineState state)
	{
		this.state = state;
	}

	private static final class OpenAgg
	{
		/** Lot order. Never changed once the aggregate is built (snapshots share it). */
		final List<Ledger.OpenUnits> lots;
		/** held, cost, unknown-cost units, held since, then units per pool (flip, merch, personal). */
		final long[] a = {0, 0, 0, Long.MAX_VALUE, 0, 0, 0};
		/** Units and known value per pool (every pool, by ordinal), for the holdings. */
		final long[] byPool = new long[POOLS.length * 2];

		OpenAgg()
		{
			lots = new ArrayList<>();
		}

		/** A compact book's lots, read lazily (StubLots). */
		OpenAgg(List<Ledger.OpenUnits> lots)
		{
			this.lots = lots;
		}
	}

	LedgerSnapshot publish()
	{
		assert state.onLedgerThread() : EngineState.LEDGER_THREAD_ONLY;
		if (state.settle != null && !state.inSettle)
		{
			// a settle runs between this task's slices: its accounts are half rebuilt, the last snapshot stays until
			// it ends (then everything is published)
			return state.snapshot;
		}
		long now = state.now();
		// the trades behind lastPrices change with the same commands as the open lots: refreshed for the same items
		Set<Integer> priceItems = openCache == null || tradeCache == null ? null : new HashSet<>(openDirty);
		Map<String, Map<Integer, LedgerPosition.LedgerPositionBuilder>> pos = new TreeMap<>();
		Map<String, Map<Integer, long[]>> agg = new HashMap<>();
		Map<String, Map<Pool, long[]>> holdings = new TreeMap<>();
		for (Map.Entry<String, Map<Integer, OpenAgg>> ae : openByPosition().entrySet())
		{
			String account = ae.getKey();
			if (!state.accounts.contains(account) && !state.store.isHere(account) && !state.store.isAway(account))
			{
				continue; // units moved to an account that was deleted, or isn't here yet: nothing of it is shown
			}
			for (Map.Entry<Integer, OpenAgg> ie : ae.getValue().entrySet())
			{
				int itemId = ie.getKey();
				OpenAgg g = ie.getValue();
				pos.computeIfAbsent(account, k -> new TreeMap<>()).put(itemId,
					LedgerPosition.builder().accountId(account).itemId(itemId).openLots(Collections.unmodifiableList(g.lots))
						.lastFactAt(lastFactAt(account, itemId, g.lots)));
				agg.computeIfAbsent(account, k -> new HashMap<>()).put(itemId, g.a);
				for (int p = 0; p < POOLS.length; p++)
				{
					if (g.byPool[2 * p] == 0 && g.byPool[2 * p + 1] == 0)
					{
						continue;
					}
					long[] h = holdings.computeIfAbsent(account, k -> new EnumMap<>(Pool.class))
						.computeIfAbsent(POOLS[p], k -> new long[2]);
					h[0] += g.byPool[2 * p];
					h[1] += g.byPool[2 * p + 1];
				}
			}
		}
		// per account: one account's position never shows another account's last sale
		Map<String, Map<Integer, TransactionRecord>> lastByItem = new HashMap<>();
		Map<String, Map<Integer, TransactionRecord>> lastFlipByItem = new HashMap<>();
		if (state.hotSorted == null)
		{
			state.hotSorted = new ArrayList<>(state.hotTx.values());
			state.hotSorted.sort(EngineState.HOT_ORDER);
		}
		else if (CHECK_SNAPSHOTS)
		{
			List<TransactionRecord> sorted = new ArrayList<>(state.hotTx.values());
			sorted.sort(EngineState.HOT_ORDER);
			if (!sorted.equals(state.hotSorted))
			{
				throw new IllegalStateException("hot transactions out of order: " + state.hotSorted.size() + " kept, " + sorted.size() + " hot");
			}
		}
		List<TransactionRecord> recent = new ArrayList<>(state.hotSorted);
		List<TransactionRecord> session = new ArrayList<>();
		Map<String, long[]> sessionTotals = new TreeMap<>();
		for (TransactionRecord x : recent)
		{
			int item = itemOfRecord(x);
			lastByItem.computeIfAbsent(x.getAccount(), k -> new HashMap<>()).put(item, x);
			if (LastPrices.isFlip(x))
			{
				lastFlipByItem.computeIfAbsent(x.getAccount(), k -> new HashMap<>()).put(item, x);
			}
			if (x.getClosedAt() >= state.sessionStart)
			{
				session.add(x);
				long[] t = sessionTotals.computeIfAbsent(x.getAccount(), k -> new long[3]);
				t[0]++;
				if (x.getProfit() == null)
				{
					t[2]++;
				}
				else
				{
					t[1] += x.getProfit();
				}
			}
		}
		Map<String, Map<Integer, LedgerPosition>> positions = new TreeMap<>();
		Pool[] pools = Pool.values();
		for (Map.Entry<String, Map<Integer, LedgerPosition.LedgerPositionBuilder>> e : pos.entrySet())
		{
			Map<Integer, LedgerPosition> m = new TreeMap<>();
			for (Map.Entry<Integer, LedgerPosition.LedgerPositionBuilder> pe : e.getValue().entrySet())
			{
				long[] a = agg.get(e.getKey()).get(pe.getKey());
				int item = pe.getKey();
				LedgerPosition.LedgerPositionBuilder b = pe.getValue().heldQty(a[0]).costTotal(a[1]).unknownCostQty(a[2])
					.heldSince(a[0] > 0 ? a[3] : null);
				for (int i = 0; i < Math.min(3, pools.length); i++)
				{
					if (a[4 + i] > 0)
					{
						b.pool(pools[i], a[4 + i]);
					}
				}
				long known = a[0] - a[2];
				if (known > 0)
				{
					b.breakEven(breakEven(item, a[1], known, now));
				}
				Long price = state.opt.getPrices().unitValue(item, now);
				if (price != null && a[0] > 0 && a[2] == 0)
				{
					b.valueNow(price);
					b.profitIfSoldNow(a[0] * (price - Tax.taxFor(item, price, now)) - a[1]);
				}
				else if (price != null)
				{
					b.valueNow(price);
				}
				b.lastSale(lastByItem.getOrDefault(e.getKey(), Collections.emptyMap()).get(item));
				m.put(item, b.build());
			}
			positions.put(e.getKey(), Collections.unmodifiableMap(m));
		}
		Map<String, long[]> unresolved = new TreeMap<>();
		Map<String, Map<Integer, long[]>> activity = new TreeMap<>();
		int hotMonth = IndexMath.epochMonth(state.hotStart);
		Map<String, Long> oldVersions = new TreeMap<>(state.index.acrossVersions(hotMonth));
		for (Map.Entry<Long, long[]> e : state.index.rows.entrySet())
		{
			long[] v = e.getValue();
			String acct = state.index.accountOf(e.getKey());
			if (IndexMath.Acc.monthOf(e.getKey()) < hotMonth)
			{
				oldVersions.merge(acct, IndexMath.Acc.version(e.getKey(), v), Long::sum);
			}
			if (v[IndexMath.MISSING_QTY] != 0)
			{
				long[] u = unresolved.computeIfAbsent(acct, k -> new long[2]);
				u[0] += v[IndexMath.MISSING_QTY];
				u[1] += v[IndexMath.MISSING_PROCEEDS];
			}
			if (v[IndexMath.COUNT] == 0 && v[IndexMath.MISSING_QTY] == 0)
			{
				continue;
			}
			long[] act = activity.computeIfAbsent(acct, k -> new HashMap<>())
				.computeIfAbsent(IndexMath.Acc.itemOf(e.getKey()), k -> new long[4]);
			act[LedgerSnapshot.ACT_COUNT] += v[IndexMath.COUNT];
			act[LedgerSnapshot.ACT_MISSING_QTY] += v[IndexMath.MISSING_QTY];
			act[LedgerSnapshot.ACT_MISSING_PROCEEDS] += v[IndexMath.MISSING_PROCEEDS];
			act[LedgerSnapshot.ACT_LAST_MONTH] = Math.max(act[LedgerSnapshot.ACT_LAST_MONTH], IndexMath.Acc.monthOf(e.getKey()));
		}
		// the counters are arrays: every reader gets copies (CopyOnReadMap), so none can change what the others see
		Map<String, Map<Integer, long[]>> activityView = new TreeMap<>();
		activity.forEach((k, v) -> activityView.put(k, CopyOnReadMap.of(v)));
		Map<String, Map<Pool, long[]>> holdingsView = new TreeMap<>();
		holdings.forEach((k, v) -> holdingsView.put(k, CopyOnReadMap.of(v)));
		LedgerSnapshot s = new LedgerSnapshot(++state.generation, now, state.sessionStart, Collections.unmodifiableMap(positions),
			Collections.unmodifiableMap(holdingsView), Collections.unmodifiableList(session), CopyOnReadMap.of(sessionTotals),
			CopyOnReadMap.of(unresolved), Collections.unmodifiableList(state.hot.suggestions()),
			Collections.unmodifiableList(recent), Collections.unmodifiableMap(activityView), state.answers(),
			lastPrices(priceItems, lastByItem, lastFlipByItem), state.hotStart, Collections.unmodifiableMap(oldVersions),
			selling(), notApplied());
		state.snapshot = s;
		for (Consumer<LedgerSnapshot> l : state.listeners)
		{
			try
			{
				l.accept(s);
			}
			catch (Throwable e)
			{
				// the command is journaled: a listener's failure must not make it look refused, or it is written twice
				log.warn("ledger snapshot listener failed", e);
			}
		}
		return s;
	}

	/** One that hasn't sold since before the hot window isn't waited for: its account may never be seen again, nor its end. */
	private Set<String> selling()
	{
		Set<String> out = new HashSet<>();
		for (TradeRecord t : state.hot.trades().values())
		{
			if (!t.isBuy() && t.getState() == TradeState.ACTIVE && !t.isDeleted() && t.getUpdatedAt() >= state.hotStart)
			{
				out.add(t.getId());
			}
		}
		return Collections.unmodifiableSet(out);
	}

	/**
	 * account → item → latest trades of the hot window ({@link LastPrices} without the sale), refreshed like
	 * {@link #openCache}: the items a command touched, everything after any other change.
	 */
	private Map<String, Map<Integer, LastPrices>> tradeCache;

	private Map<DecisionRecord, Integer> notApplied()
	{
		if (state.notApplied.isEmpty())
		{
			return Collections.emptyMap();
		}
		Map<DecisionRecord, Integer> out = new java.util.LinkedHashMap<>();
		state.notApplied.forEach((id, n) ->
		{
			EngineState.Held h = state.latestChoices.get(id);
			if (h != null && h.line.getRecord() instanceof DecisionRecord && ((DecisionRecord) h.line.getRecord()).isActive())
			{
				DecisionRecord d = (DecisionRecord) h.line.getRecord();
				out.put(d.getAccount() == null ? d.toBuilder().account(h.account).build() : d, n.item);
			}
		});
		return Collections.unmodifiableMap(out);
	}

	/** The trade-level part of {@link LedgerSnapshot#getLastPrices}, plus each position's latest sale. */
	private Map<String, Map<Integer, LastPrices>> lastPrices(Set<Integer> items,
		Map<String, Map<Integer, TransactionRecord>> lastSale, Map<String, Map<Integer, TransactionRecord>> lastFlip)
	{
		if (items == null || !items.isEmpty())
		{
			Map<String, Map<Integer, List<TradeRecord>>> found = new HashMap<>();
			for (TradeRecord t : state.hot.trades().values())
			{
				if (t.getAccount() == null || !LastPrices.counts(t)
					|| (items != null && !items.contains(t.getItemId())))
				{
					continue;
				}
				found.computeIfAbsent(t.getAccount(), k -> new HashMap<>()).computeIfAbsent(t.getItemId(), k -> new ArrayList<>()).add(t);
			}
			if (items == null)
			{
				tradeCache = new HashMap<>();
			}
			else
			{
				for (Map<Integer, LastPrices> byItem : tradeCache.values())
				{
					byItem.keySet().removeAll(items);
				}
			}
			found.forEach((account, byItem) -> byItem.forEach((item, trades) ->
				tradeCache.computeIfAbsent(account, k -> new HashMap<>()).put(item, LastPrices.latest(trades))));
			tradeCache.values().removeIf(Map::isEmpty);
		}
		Map<String, Map<Integer, LastPrices>> out = new TreeMap<>();
		tradeCache.forEach((account, byItem) ->
		{
			Map<Integer, TransactionRecord> sales = lastSale.getOrDefault(account, Collections.emptyMap());
			Map<Integer, TransactionRecord> flips = lastFlip.getOrDefault(account, Collections.emptyMap());
			Map<Integer, LastPrices> m = new HashMap<>(byItem.size() * 2);
			byItem.forEach((item, p) -> m.put(item, p.withSale(sales.get(item), flips.get(item))));
			out.put(account, m);
		});
		lastSale.forEach((account, sales) -> sales.forEach((item, sale) ->
		{
			Map<Integer, LastPrices> m = out.computeIfAbsent(account, k -> new HashMap<>());
			if (!m.containsKey(item))
			{
				m.put(item, LastPrices.NONE.withSale(sale, lastFlip.getOrDefault(account, Collections.emptyMap()).get(item)));
			}
		}));
		Map<String, Map<Integer, LastPrices>> view = new TreeMap<>();
		out.forEach((k, v) -> view.put(k, Collections.unmodifiableMap(v)));
		return Collections.unmodifiableMap(view);
	}

	/** Replay order (update time, buys first at the same instant, creation time, id), as 1.x's last prices used. */
	static final Comparator<TradeRecord> TRADE_ORDER = Comparator.comparingLong(TradeRecord::getUpdatedAt)
		.thenComparing(t -> !t.isBuy()).thenComparingLong(TradeRecord::getCreatedAt).thenComparing(TradeRecord::getId);

	void invalidatePositions()
	{
		openCache = null;
		openDirty.clear();
		bumpAll();
	}

	void bumpAll()
	{
		state.epochSeq = ++state.seq;
	}

	void bumpItems(int[] items)
	{
		if (items.length == 0)
		{
			bumpAll();
			return;
		}
		long v = ++state.seq;
		for (int i : items)
		{
			state.itemSeq.put(i, v);
		}
	}

	void bumpItems(Collection<Integer> items)
	{
		long v = ++state.seq;
		for (int i : items)
		{
			state.itemSeq.put(i, v);
		}
	}

	/** True while nothing touched these items (or the whole state) after {@code since}. */
	boolean unchangedSince(long since, Collection<Integer> items)
	{
		if (state.epochSeq > since)
		{
			return false;
		}
		for (int i : items)
		{
			Long v = state.itemSeq.get(i);
			if (v != null && v > since)
			{
				return false;
			}
		}
		return true;
	}

	void touched(int[] items)
	{
		if (openCache != null)
		{
			for (int i : items)
			{
				openDirty.add(i);
			}
		}
	}

	private static void addLot(Map<String, Map<Integer, OpenAgg>> m, Ledger.OpenUnits u)
	{
		OpenAgg g = m.computeIfAbsent(u.account, k -> new TreeMap<>()).computeIfAbsent(u.itemId, k -> new OpenAgg());
		count(g, u);
		g.lots.add(u);
	}

	private static void count(OpenAgg g, Ledger.OpenUnits u)
	{
		long[] a = g.a;
		Long v = u.value();
		a[0] += u.qty();
		if (v == null)
		{
			a[2] += u.qty();
		}
		else
		{
			a[1] += v;
		}
		a[3] = Math.min(a[3], u.orderTime);
		int p = u.pool == null ? 0 : u.pool.ordinal();
		a[4 + Math.min(p, 2)] += u.qty();
		int hp = (u.pool == null ? Pool.FLIP : u.pool).ordinal();
		g.byPool[2 * hp] += u.qty();
		g.byPool[2 * hp + 1] += v == null ? 0 : v;
	}

	/** Adds open lots (some items, or all when null) of the hot ledger; compact books stay lazy lists. */
	private void addOpenLots(Map<String, Map<Integer, OpenAgg>> m, Set<Integer> items)
	{
		List<Ledger.OpenUnits> open = new ArrayList<>();
		List<StubLots> compact = new ArrayList<>();
		state.hot.openLotsForSnapshot(items, open, compact);
		open.sort(LOT_ORDER);
		for (Ledger.OpenUnits u : open)
		{
			addLot(m, u);
		}
		for (StubLots lots : compact)
		{
			if (lots.isEmpty())
			{
				continue;
			}
			Map<Integer, OpenAgg> byItem = m.computeIfAbsent(lots.account(), k -> new TreeMap<>());
			OpenAgg prev = byItem.get(lots.item);
			OpenAgg g = new OpenAgg(lots);
			if (prev != null)
			{
				// not expected (a single-account book holds all of the account's units of the item): merge as objects
				List<Ledger.OpenUnits> all = new ArrayList<>(prev.lots);
				all.addAll(lots);
				all.sort(LOT_ORDER);
				g = new OpenAgg();
				for (Ledger.OpenUnits u : all)
				{
					count(g, u);
					g.lots.add(u);
				}
			}
			else
			{
				for (int i = 0; i < lots.size(); i++)
				{
					count(g, lot(lots, i));
				}
			}
			byItem.put(lots.item, g);
		}
	}

	/** The open lots per account and item, from the cache when only some items changed since the last snapshot. */
	private Map<String, Map<Integer, OpenAgg>> openByPosition()
	{
		if (openCache == null)
		{
			Map<String, Map<Integer, OpenAgg>> m = new TreeMap<>();
			addOpenLots(m, null);
			openCache = m;
		}
		else if (!openDirty.isEmpty())
		{
			for (Map<Integer, OpenAgg> byItem : openCache.values())
			{
				byItem.keySet().removeAll(openDirty);
			}
			addOpenLots(openCache, openDirty);
			openCache.values().removeIf(Map::isEmpty);
			if (CHECK_SNAPSHOTS)
			{
				checkOpenCache();
			}
		}
		openDirty.clear();
		return openCache;
	}

	private void checkOpenCache()
	{
		// the full rebuild takes every lot as an object (no lazy lists): the incremental path is checked against it
		List<Ledger.OpenUnits> open = state.hot.openLots();
		open.sort(LOT_ORDER);
		Map<String, Map<Integer, OpenAgg>> full = new TreeMap<>();
		for (Ledger.OpenUnits u : open)
		{
			addLot(full, u);
		}
		String a = describe(full), b = describe(openCache);
		if (!a.equals(b))
		{
			throw new IllegalStateException("incremental snapshot differs from a full one:\n" + b + "\nvs\n" + a);
		}
	}

	private static String describe(Map<String, Map<Integer, OpenAgg>> m)
	{
		StringBuilder sb = new StringBuilder();
		m.forEach((acct, items) -> items.forEach((item, g) ->
		{
			sb.append(acct).append('#').append(item).append(Arrays.toString(g.a));
			for (Ledger.OpenUnits u : g.lots)
			{
				sb.append(' ').append(u.ref).append('[').append(u.from).append(',').append(u.to).append(')').append(u.pool)
					.append('@').append(u.availableAt);
			}
			sb.append('\n');
		}));
		return sb.toString();
	}

	/** The item's last sale on the account's books, or its newest open lot's buy, whichever is later. */
	Long lastFactAt(String account, int itemId, List<Ledger.OpenUnits> lots)
	{
		return lastFactAt(state.hot, account, itemId, lots);
	}

	static Long lastFactAt(Ledger l, String account, int itemId, List<Ledger.OpenUnits> lots)
	{
		Book b = l.books().get(Book.key(l.scopeFor(account), itemId));
		long t = b == null || b.lastOutflow == OKey.MIN ? Long.MIN_VALUE : b.lastOutflow.time;
		for (int i = 0; i < lots.size(); i++)
		{
			Ledger.OpenUnits u = lot(lots, i);
			t = Math.max(t, Math.max(u.orderTime, u.availableAt));
		}
		return t == Long.MIN_VALUE ? null : t;
	}

	/**
	 * Lot {@code i} of a list the engine reads once per publish: a compact book's entry is made without being kept, so
	 * only what readers ask for stays cached (StubLots). Lists are random access (array lists or stub lots).
	 */
	private static Ledger.OpenUnits lot(List<Ledger.OpenUnits> lots, int i)
	{
		return lots instanceof StubLots ? ((StubLots) lots).make(i) : lots.get(i);
	}

	void hotItemPut(String id, int item)
	{
		Integer old = state.hotItem.put(id, item);
		if (old != null && old != item)
		{
			unindexItem(id, old);
		}
		state.hotByItem.computeIfAbsent(item, k -> new HashSet<>()).add(id);
	}

	void hotItemRemove(String id)
	{
		Integer old = state.hotItem.remove(id);
		if (old != null)
		{
			unindexItem(id, old);
		}
	}

	private void unindexItem(String id, int item)
	{
		Set<String> ids = state.hotByItem.get(item);
		if (ids != null && ids.remove(id) && ids.isEmpty())
		{
			state.hotByItem.remove(item);
		}
	}

	/** Puts a hot transaction, keeping {@link EngineState#hotSorted} in order. */
	void hotPut(TransactionRecord x)
	{
		TransactionRecord old = state.hotTx.put(x.getId(), x);
		if (state.hotSorted == null || old != null && !unsort(old))
		{
			return;
		}
		int i = Collections.binarySearch(state.hotSorted, x, EngineState.HOT_ORDER);
		state.hotSorted.add(i < 0 ? -i - 1 : i, x);
	}

	TransactionRecord hotRemove(String id)
	{
		TransactionRecord old = state.hotTx.remove(id);
		if (old != null && state.hotSorted != null)
		{
			unsort(old);
		}
		return old;
	}

	/** Takes a transaction out of {@link EngineState#hotSorted}; false (and a sort on the next publish) when it is not found. */
	private boolean unsort(TransactionRecord old)
	{
		int i = Collections.binarySearch(state.hotSorted, old, EngineState.HOT_ORDER);
		if (i < 0 || state.hotSorted.get(i) != old)
		{
			state.hotSorted = null;
			return false;
		}
		state.hotSorted.remove(i);
		return true;
	}

	int itemOfRecord(TransactionRecord x)
	{
		Integer known = state.hotItem.get(x.getId());
		return known != null ? known : itemOfRecord(x, null);
	}

	/** Item of a transaction: its recipe's product, else its first output's (or input's) source, else its line's tags. */
	int itemOfRecord(TransactionRecord x, int[] tags)
	{
		if (x.getTree() != null)
		{
			return x.getTree().getItemId();
		}
		List<Leg> legs = !x.getOutputs().isEmpty() ? x.getOutputs() : x.getInputs();
		if (!legs.isEmpty())
		{
			Src s = state.hot.source(legs.get(0).getRef());
			if (s != null)
			{
				return s.item;
			}
		}
		return tags != null && tags.length > 0 && !legs.isEmpty() ? tags[0] : 0;
	}

	/** Lowest unit price p with p − tax(p) ≥ ⌈cost / qty⌉. */
	static long breakEven(int item, long cost, long qty, long at)
	{
		long avg = (cost + qty - 1) / qty;
		long lo = Math.max(0, avg);
		long hi = Math.max(lo, avg + avg / 10 + 5_000_001L);
		while (lo < hi)
		{
			long mid = lo + (hi - lo) / 2;
			if (mid - Tax.taxFor(item, mid, at) >= avg)
			{
				hi = mid;
			}
			else
			{
				lo = mid + 1;
			}
		}
		return lo;
	}
}
