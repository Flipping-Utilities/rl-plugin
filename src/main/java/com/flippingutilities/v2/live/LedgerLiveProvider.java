package com.flippingutilities.v2.live;

import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.v2.ledger.LastPrices;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.OldSales;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * The live snapshot from the ledger: positions are the ledger's open lots in the flip pool (Investments and Kept left out, as the
 * sidebar counts them), the trade-level fields (last buy/sell, chart dots, last flip) come from
 * {@link LedgerSnapshot#getLastPrices}, the session's profit from the ledger's transactions (those of a session older than
 * its hot window are summed once, {@link #setOldSales}), GE limits from the account's
 * recent buys ({@link BuyWindow}), and the slots and session time from {@link GeOfferTracker} (pushed by the live loop).
 * Every account is keyed by its account hash.
 * <p>
 * [Flip] lines: the live loop reports each sell the tracker saw finish ({@link #saleFinished}); once the ledger has
 * that trade (the writer journals it within a second), its transactions make the {@link SaleResult} given to
 * {@link Listener#onSalesFinished}. Units no transaction covers are the missing buy.
 * <p>
 * Threading as {@code V1LiveSnapshotAdapter}: every input only copies references and posts a task to the provider's
 * own thread, which builds the immutable snapshot and swaps it in. It reads the ledger's published snapshot only (a
 * volatile read), never blocks on the ledger thread.
 */
@Slf4j
public final class LedgerLiveProvider implements LiveSnapshotProvider
{
	/** How long a finished sale waits for the ledger to record it before its [Flip] line is given up. */
	static final long SALE_WAIT_MS = 60_000;

	/** How long it waits for the answer that its last units get like the earlier ones: written right after them. */
	static final long ANSWER_WAIT_MS = 5_000;

	/** A sell the tracker saw finish, waiting for its transactions. */
	@Value
	static class FinishedSale
	{
		String account;
		String tradeId;
		int itemId;
		long filledQty;
		long spent;
		long at;
	}

	private final AtomicReference<LiveSnapshot> current = new AtomicReference<>(LiveSnapshot.EMPTY);
	private final List<Listener> listeners = new CopyOnWriteArrayList<>();
	private final Executor executor;
	private final ExecutorService ownedExecutor;
	private final LongSupplier clock;
	private final AtomicBoolean publishPending = new AtomicBoolean();
	/** Item names seen in the slots (the ledger has ids only). Any thread. */
	private final Map<Integer, String> names = new ConcurrentHashMap<>();

	// ---- confined to the provider's thread
	private Supplier<LedgerSnapshot> ledger = () -> null;
	private Map<Integer, WikiItemMargins> latest = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg1h = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg6h = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg24h = Collections.emptyMap();
	private Map<Integer, MarketPrices> market = Collections.emptyMap();
	private boolean marketDirty;
	private List<SnapshotBuilder.SlotInput> slots = Collections.emptyList();
	private Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys = account -> null;
	private IntUnaryOperator limitSize = item -> 0;
	private Function<String, BuysOnTheWay> buysOnTheWay = account -> BuysOnTheWay.NONE;
	/** Of the snapshot being built, read before the ledger's. */
	private BuysOnTheWay waits = BuysOnTheWay.NONE;
	private BiFunction<String, Integer, CompletableFuture<LastPrices>> lookup;
	private LongSupplier lookupChanges = () -> 0;
	private long seenChanges;
	/** Last prices looked up for items a surface shows ({@link #want}), of the logged-in account. */
	private final Map<Integer, LastPrices> older = new HashMap<>();
	private final Set<Integer> asked = new HashSet<>();
	/** Items a surface wants the last prices of, not looked at yet (any thread). */
	private final Set<Integer> wanted = ConcurrentHashMap.newKeySet();
	private String accountId;
	private long sessionStartMs;
	private BiFunction<String, Long, CompletableFuture<OldSales>> oldSales;
	/** The session's sales from before the hot window, as last read; null: not yet. */
	private OldSales old;
	/** The version {@link #old} was last asked for, null when a read is due; and that read (an earlier one's answer is dropped). */
	private Long oldAskedFor;
	private Object oldRead;
	private LongSupplier loggedInMs = () -> 0;
	private SnapshotBuilder.Settings settings = SnapshotBuilder.Settings.builder().build();
	private final List<FinishedSale> waitingSales = new ArrayList<>();
	private final Map<FinishedSale, Long> waitingSince = new HashMap<>();
	/** Sell trades already given a [Flip] line (a re-observed finish must not repeat it), newest last. */
	private final java.util.LinkedHashSet<String> reportedTrades = new java.util.LinkedHashSet<>();
	private long generation;

	public LedgerLiveProvider()
	{
		this.ownedExecutor = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "flipping-utilities-live");
			t.setDaemon(true);
			return t;
		});
		this.executor = ownedExecutor;
		this.clock = System::currentTimeMillis;
	}

	/** For tests: run tasks on the given executor (e.g. Runnable::run) with a fixed clock. */
	public LedgerLiveProvider(Executor executor, LongSupplier clock)
	{
		this.ownedExecutor = null;
		this.executor = executor;
		this.clock = clock;
	}

	/** Stops the provider's thread, waiting up to a second for it (plugin shutdown: no thread outlives it). */
	public void shutdown()
	{
		shutdown(true);
	}

	/** {@code wait} false only interrupts the thread, for callers on the client thread. */
	public void shutdown(boolean wait)
	{
		listeners.clear();
		if (ownedExecutor != null)
		{
			ownedExecutor.shutdownNow();
			if (!wait)
			{
				return;
			}
			try
			{
				ownedExecutor.awaitTermination(1, TimeUnit.SECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		}
	}

	@Override
	public LiveSnapshot current()
	{
		return current.get();
	}

	@Override
	public void addListener(Listener listener)
	{
		listeners.add(listener);
	}

	@Override
	public void removeListener(Listener listener)
	{
		listeners.remove(listener);
	}

	// ------------------------------------------------------------------ inputs (any thread)

	/** The ledger's published snapshot (2.0 started), or null (stopped). */
	public void setLedger(Supplier<LedgerSnapshot> ledger)
	{
		Supplier<LedgerSnapshot> l = ledger == null ? () -> null : ledger;
		post(() ->
		{
			this.ledger = l;
			schedulePublish();
		});
	}

	/**
	 * What GE limits are counted from.
	 *
	 * @param recentBuys an account's recent buys per item, by hash (null: 2.0 doesn't know), fills not journaled yet
	 *                   included
	 * @param limitSize  an item's 4-hour buy limit (0: not known yet)
	 */
	public void setLimits(Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys, IntUnaryOperator limitSize)
	{
		post(() ->
		{
			this.recentBuys = recentBuys == null ? account -> null : recentBuys;
			this.limitSize = limitSize == null ? item -> 0 : limitSize;
			schedulePublish();
		});
	}

	/** The buys of an account (by hash) that the ledger can still get; null: none. */
	public void setBuysOnTheWay(Function<String, BuysOnTheWay> buysOnTheWay)
	{
		post(() ->
		{
			this.buysOnTheWay = buysOnTheWay == null ? account -> BuysOnTheWay.NONE : buysOnTheWay;
			schedulePublish();
		});
	}

	/**
	 * Where the last prices of items traded before the ledger's hot window come from: {@code lookup} (account hash and
	 * item) for the items a surface shows, and a counter that moves when what it answered may no longer hold.
	 */
	public void setLastPrices(BiFunction<String, Integer, CompletableFuture<LastPrices>> lookup, LongSupplier changes)
	{
		post(() ->
		{
			this.lookup = lookup;
			this.lookupChanges = changes == null ? () -> 0 : changes;
			forgetOlder();
			schedulePublish();
		});
	}

	/**
	 * Where the part of a session from before the ledger's hot window comes from: (account hash, session start) → its sales
	 * up to the hot window, or null when they can't be read now. Sessions last until they are reset, for months if need be.
	 */
	public void setOldSales(BiFunction<String, Long, CompletableFuture<OldSales>> oldSales)
	{
		post(() ->
		{
			this.oldSales = oldSales;
			forgetOldSales();
			schedulePublish();
		});
	}

	private void forgetOldSales()
	{
		old = null;
		oldAskedFor = null;
		oldRead = null;
	}

	/** The session's sales from before the snapshot's hot window; those last read while newer ones are being read. */
	private OldSales oldSales(LedgerSnapshot l)
	{
		Long version = l.getOldVersions().get(accountId);
		if (oldSales == null || version == null || sessionStartMs >= l.getHotStart())
		{
			return OldSales.NONE;
		}
		if (old != null && old.getVersion() == version)
		{
			oldAskedFor = null; // whatever comes next is new, a version seen before included (an undo)
		}
		else if (!version.equals(oldAskedFor))
		{
			Object read = new Object();
			oldRead = read;
			oldAskedFor = version;
			oldSales.apply(accountId, sessionStartMs).whenComplete((o, e) -> post(() ->
			{
				if (oldRead != read)
				{
					return;
				}
				if (o == null)
				{
					log.debug("the session's old sales", e);
					oldAskedFor = null; // the next refresh asks again
					return;
				}
				old = o;
				schedulePublish();
			}));
		}
		return old == null ? OldSales.NONE : old;
	}

	/**
	 * A surface shows this item (the offer setup, the chart, a search result): its last prices are looked up when the
	 * snapshot lacks some of them. Any thread, every frame: a map lookup unless something is missing.
	 */
	public void want(int itemId)
	{
		LiveSnapshot s = current.get();
		if (itemId <= 0 || s.getAccountId() == null)
		{
			return;
		}
		Position p = s.position(itemId);
		if ((p == null || p.getLastBuyPrice() == null || p.getLastSellPrice() == null) && wanted.add(itemId))
		{
			post(() -> lookUp(itemId));
		}
	}

	private void lookUp(int itemId)
	{
		String account = accountId;
		if (lookup == null || account == null || !asked.add(itemId))
		{
			return;
		}
		lookup.apply(account, itemId).whenComplete((p, e) -> post(() ->
		{
			if (e != null || p == null)
			{
				log.debug("last prices of item {}", itemId, e);
				return;
			}
			if (account.equals(accountId) && asked.contains(itemId) && p != LastPrices.NONE)
			{
				older.put(itemId, p);
				schedulePublish();
			}
		}));
	}

	private void forgetOlder()
	{
		older.clear();
		asked.clear();
		wanted.clear();
	}

	/** The ledger published a new snapshot. */
	public void ledgerChanged()
	{
		refresh();
	}

	/** The logged-in account (its hash; null after logout) and its session. */
	public void setAccount(String accountHash, long sessionStartMs, LongSupplier loggedInMs)
	{
		post(() ->
		{
			if (accountHash == null || !accountHash.equals(this.accountId))
			{
				waitingSales.clear();
				waitingSince.clear();
				forgetOlder();
			}
			if (accountHash == null || !accountHash.equals(this.accountId) || sessionStartMs != this.sessionStartMs)
			{
				forgetOldSales();
			}
			this.accountId = accountHash;
			this.sessionStartMs = sessionStartMs;
			this.loggedInMs = loggedInMs == null ? () -> 0 : loggedInMs;
			schedulePublish();
		});
	}

	public void updateSlots(List<SnapshotBuilder.SlotInput> slots)
	{
		List<SnapshotBuilder.SlotInput> copy = Collections.unmodifiableList(new ArrayList<>(slots));
		for (SnapshotBuilder.SlotInput s : copy)
		{
			if (s != null && s.getItemId() > 0 && s.getItemName() != null)
			{
				names.put(s.getItemId(), s.getItemName());
			}
		}
		post(() ->
		{
			this.slots = copy;
			schedulePublish();
		});
	}

	public void updateSettings(SnapshotBuilder.Settings settings)
	{
		post(() ->
		{
			this.settings = settings;
			schedulePublish();
		});
	}

	/** A /latest tick from the wiki (the map is not copied; the fetcher never mutates a published response). */
	public void updateLatest(Map<Integer, WikiItemMargins> latest)
	{
		post(() ->
		{
			this.latest = latest == null ? Collections.emptyMap() : latest;
			marketDirty = true;
			schedulePublish();
		});
	}

	public void updateAverages(Map<Integer, MarketPrices.Window> avg1h, Map<Integer, MarketPrices.Window> avg6h,
		Map<Integer, MarketPrices.Window> avg24h)
	{
		post(() ->
		{
			if (avg1h != null)
			{
				this.avg1h = avg1h;
			}
			if (avg6h != null)
			{
				this.avg6h = avg6h;
			}
			if (avg24h != null)
			{
				this.avg24h = avg24h;
			}
			marketDirty = true;
			schedulePublish();
		});
	}

	/**
	 * A sell of the logged-in account finished (completed, or cancelled with fills): its [Flip] line goes out once the
	 * ledger has it.
	 */
	public void saleFinished(String account, String tradeId, int itemId, long filledQty, long spent, long at)
	{
		if (account == null || tradeId == null || filledQty <= 0)
		{
			return;
		}
		FinishedSale s = new FinishedSale(account, tradeId, itemId, filledQty, spent, at);
		post(() ->
		{
			if (!waitingSince.containsKey(s) && !reportedTrades.contains(s.getTradeId()))
			{
				waitingSales.add(s);
				waitingSince.put(s, clock.getAsLong());
			}
			schedulePublish();
		});
	}

	/** Republish (once a minute, so session time and valuations stay current). */
	public void refresh()
	{
		post(this::schedulePublish);
	}

	// ------------------------------------------------------------------ provider thread

	private void post(Runnable task)
	{
		try
		{
			executor.execute(() ->
			{
				try
				{
					task.run();
				}
				catch (Throwable e)
				{
					log.warn("live snapshot task failed", e);
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			log.debug("live snapshot provider is shut down, dropping a task");
		}
	}

	private void schedulePublish()
	{
		if (publishPending.compareAndSet(false, true))
		{
			post(this::publish);
		}
	}

	private void publish()
	{
		publishPending.set(false);
		long now = clock.getAsLong();
		if (marketDirty)
		{
			market = buildMarket(latest, avg1h, avg6h, avg24h);
			marketDirty = false;
		}
		waits = accountId == null ? BuysOnTheWay.NONE : buysOnTheWay.apply(accountId);
		LedgerSnapshot l = ledger.get();
		if (l == null)
		{
			l = LedgerSnapshot.EMPTY;
		}
		long changes = lookupChanges.getAsLong();
		if (changes != seenChanges)
		{
			seenChanges = changes;
			forgetOlder(); // the surfaces ask again
		}
		LiveSnapshot snapshot = build(++generation, now, l);
		current.set(snapshot);
		List<SaleResult> finished = finishedSales(l, now);
		for (Listener listener : listeners)
		{
			try
			{
				listener.onSnapshot(snapshot);
				if (!finished.isEmpty())
				{
					listener.onSalesFinished(snapshot, finished);
				}
			}
			catch (Throwable e)
			{
				log.warn("live snapshot listener failed", e);
			}
		}
	}

	LiveSnapshot build(long gen, long now, LedgerSnapshot l)
	{
		Map<String, Map<Integer, Position>> positions = positions(l, now);
		Map<Integer, Position> mine = accountId == null ? Collections.emptyMap()
			: positions.getOrDefault(accountId, Collections.emptyMap());
		Map<String, List<TransactionRecord>> sales = accountId == null ? Collections.emptyMap() : salesByTrade(l, accountId, slotTrades());
		List<SlotView> slotViews = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			SnapshotBuilder.SlotInput si = i < slots.size() ? slots.get(i) : null;
			if (si == null || si.getPhase() == SlotView.Phase.EMPTY || si.getItemId() <= 0)
			{
				slotViews.add(SlotView.empty(i));
				continue;
			}
			Position p = mine.get(si.getItemId());
			List<TransactionRecord> soFar = si.getTradeId() == null ? null : sales.get(si.getTradeId());
			TradeRecord known = soFar == null ? null : recordedSell(l, accountId, si.getItemId(), si.getTradeId());
			// units sold since its last line aren't a sale without a buy
			boolean behind = known != null && known.getFilledQty() < si.getFilledQty();
			SaleResult sale = soFar == null ? null : sale(accountId, si.getItemId(), si.getTradeId(), soFar,
				behind ? known.getFilledQty() : si.getFilledQty(), behind ? known.getSpent() : si.getSpent(), false);
			slotViews.add(SnapshotBuilder.slot(si, market.get(si.getItemId()), sale, p == null ? null : p.getOpenLots(),
				waits.ofSale(si.getItemId()), settings, now));
		}

		long profit = 0;
		int flips = 0;
		int missing = 0;
		List<SaleResult> sessionSales = new ArrayList<>();
		if (accountId != null)
		{
			OldSales before = oldSales(l);
			profit = before.getProfit();
			flips = (int) before.getFlips();
			missing = (int) before.getUnknownCount();
			Map<String, List<TransactionRecord>> session = new LinkedHashMap<>();
			Set<String> counted = new HashSet<>(before.getGoingOn());
			for (TransactionRecord x : l.getRecent())
			{
				if (accountId.equals(x.getAccount()) && x.getClosedAt() >= sessionStartMs)
				{
					String trade = tradeOf(x);
					if (x.getProfit() != null)
					{
						profit += x.getProfit();
						// an offer that takes hours is recorded in parts: still one flip; and units gone or moved are none
						flips += PeriodTotals.isSale(x.getType()) && (trade == null || counted.add(trade)) ? 1 : 0;
					}
					else
					{
						missing++;
					}
					if (trade != null)
					{
						session.computeIfAbsent(trade, k -> new ArrayList<>()).add(x);
					}
				}
			}
			session.forEach((trade, xs) -> sessionSales.add(sale(accountId, itemOf(l, accountId, trade, xs), trade, xs, -1, -1, true)));
			sessionSales.sort(java.util.Comparator.comparingLong(SaleResult::getClosedAt));
		}
		return new LiveSnapshot(gen, now, accountId, Collections.unmodifiableMap(positions), Collections.unmodifiableList(slotViews),
			new SessionTotals(sessionStartMs, profit, flips, missing, loggedInMs.getAsLong()),
			limits(now), market, Collections.unmodifiableList(sessionSales), waits);
	}

	/** The logged-in account's GE limit windows still running. */
	private Map<Integer, LimitInfo> limits(long now)
	{
		Map<Integer, List<BuyWindow.Buy>> buys = accountId == null ? null : recentBuys.apply(accountId);
		if (buys == null)
		{
			return Collections.emptyMap();
		}
		Map<Integer, LimitInfo> out = new HashMap<>();
		buys.forEach((item, list) ->
		{
			BuyWindow.Usage u = BuyWindow.at(list, now);
			if (u != null)
			{
				out.put(item, new LimitInfo(item, limitSize.applyAsInt(item), (int) Math.min(Integer.MAX_VALUE, u.getUsed()), u.getResetAt()));
			}
		});
		return Collections.unmodifiableMap(out);
	}

	private Set<String> slotTrades()
	{
		Set<String> ids = new HashSet<>();
		for (SnapshotBuilder.SlotInput si : slots)
		{
			if (si != null && si.getTradeId() != null && !si.isBuy())
			{
				ids.add(si.getTradeId());
			}
		}
		return ids;
	}

	// ------------------------------------------------------------------ positions

	private Map<String, Map<Integer, Position>> positions(LedgerSnapshot l, long now)
	{
		Set<String> accounts = new HashSet<>(l.getPositions().keySet());
		accounts.addAll(l.getLastPrices().keySet());
		if (!older.isEmpty())
		{
			accounts.add(accountId);
		}
		Map<String, Map<Integer, Position>> out = new HashMap<>();
		for (String account : accounts)
		{
			Map<Integer, LedgerPosition> held = l.getPositions().getOrDefault(account, Collections.emptyMap());
			Map<Integer, LastPrices> traded = l.getLastPrices().getOrDefault(account, Collections.emptyMap());
			Map<Integer, LastPrices> before = account.equals(accountId) ? older : Collections.emptyMap();
			Set<Integer> items = new HashSet<>(held.keySet());
			items.addAll(traded.keySet());
			items.addAll(before.keySet());
			Map<Integer, Position> byItem = new HashMap<>(items.size() * 2);
			for (int item : items)
			{
				LastPrices t = traded.get(item);
				LastPrices o = before.get(item);
				byItem.put(item, position(account, item, held.get(item), t == null || o == null ? (t == null ? o : t) : t.over(o), now));
			}
			out.put(account, Collections.unmodifiableMap(byItem));
		}
		return out;
	}

	private Position position(String account, int item, LedgerPosition p, LastPrices t, long now)
	{
		List<OpenLot> lots = new ArrayList<>();
		Long since = null;
		if (p != null)
		{
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				if (Stock.poolOf(u) != Pool.FLIP)
				{
					continue;
				}
				since = since == null ? u.orderTime : Math.min(since, u.orderTime);
				lots.add(new OpenLot(Refs.isFill(u.ref) ? Refs.id(u.ref) : u.ref, u.orderTime, u.qty(), u.qty(), u.value()));
			}
		}
		MarketPrices m = market.get(item);
		MarketPrices.Valuation valuation = m == null ? null : m.sellValuation(settings.getMinValuationVolume());
		Stock held = p == null ? Stock.NONE : Stock.toFlip(p);
		Long ifSold = held.getQty() > 0 && held.getCost() != null && valuation != null
			? LiveTax.profitIfSold(item, valuation.getPrice(), held.getQty(), held.getCost(), now) : null;
		Position.PositionBuilder b = Position.builder().accountId(account).itemId(item).itemName(names.get(item))
			.heldQty(held.getQty()).costTotal(held.getCost()).heldSince(since)
			.breakEven(held.breakEven(item, now))
			.valuation(valuation).profitIfSoldNow(ifSold).openLots(Collections.unmodifiableList(lots));
		if (t != null)
		{
			b.lastBuyPrice(t.lastBuyPrice()).lastBuyAt(t.getLastBuy() == null ? null : t.getLastBuy().getUpdatedAt())
				.lastSellPrice(t.lastSellPrice()).lastSellAt(t.getLastSell() == null ? null : t.getLastSell().getUpdatedAt());
			if (t.getLastFlip() != null)
			{
				String trade = tradeOf(t.getLastFlip());
				b.lastFlip(sale(account, item, trade, Collections.singletonList(t.getLastFlip()), -1, -1, true));
			}
			List<Fill> fills = new ArrayList<>(t.getRecent().size());
			for (TradeRecord r : t.getRecent())
			{
				fills.add(new Fill(r.getUpdatedAt(), r.getSpent() / r.getFilledQty(), r.getFilledQty(), r.isBuy()));
			}
			b.recentFills(Collections.unmodifiableList(fills));
		}
		return b.build();
	}

	// ------------------------------------------------------------------ sales

	/** The sell trade a transaction realizes (its first output fill), or null. */
	static String tradeOf(TransactionRecord x)
	{
		return PeriodTotals.saleOf(x);
	}

	/** A transaction of {@code trade}: its fills are that trade's, or a trade the fill coalescer split from it. */
	static boolean ofTrade(String txTrade, String trade)
	{
		return txTrade != null && (txTrade.equals(trade) || txTrade.startsWith(trade + "."));
	}

	/** The account's hot transactions of the given sell trades (null: every sell trade), by trade id. */
	private static Map<String, List<TransactionRecord>> salesByTrade(LedgerSnapshot l, String account, Set<String> trades)
	{
		Map<String, List<TransactionRecord>> out = new HashMap<>();
		if (trades != null && trades.isEmpty())
		{
			return out;
		}
		for (TransactionRecord x : l.getRecent())
		{
			if (!account.equals(x.getAccount()))
			{
				continue;
			}
			String t = tradeOf(x);
			if (t == null)
			{
				continue;
			}
			if (trades == null)
			{
				out.computeIfAbsent(t, k -> new ArrayList<>()).add(x);
				continue;
			}
			for (String want : trades)
			{
				if (ofTrade(t, want))
				{
					out.computeIfAbsent(want, k -> new ArrayList<>()).add(x);
				}
			}
		}
		return out;
	}

	private static int itemOf(LedgerSnapshot l, String account, String trade, List<TransactionRecord> xs)
	{
		Map<Integer, LastPrices> byItem = l.getLastPrices().getOrDefault(account, Collections.emptyMap());
		for (Map.Entry<Integer, LastPrices> e : byItem.entrySet())
		{
			LastPrices p = e.getValue();
			if ((p.getLastSell() != null && ofTrade(p.getLastSell().getId(), trade)) || xs.contains(p.getLastSale()))
			{
				return e.getKey();
			}
			for (TradeRecord r : p.getRecent())
			{
				if (ofTrade(r.getId(), trade))
				{
					return e.getKey();
				}
			}
		}
		TransactionRecord x = xs.get(0);
		return x.getTree() != null ? x.getTree().getItemId() : 0;
	}

	/**
	 * One sale from its transactions: the part with a profit; units of the trade no transaction covers had no buy, those of
	 * one without a profit had a buy at an unknown price.
	 *
	 * @param filled the sell trade's filled units and proceeds, or -1 when only the transactions are known
	 */
	static SaleResult sale(String account, int item, String trade, List<TransactionRecord> xs, long filled, long spent,
		boolean finished)
	{
		long matched = 0;
		long buyTotal = 0;
		long sellTotal = 0;
		long tax = 0;
		long profit = 0;
		Long openedAt = null;
		long closedAt = 0;
		long unknown = 0;
		long unknownRevenue = 0;
		for (TransactionRecord x : xs)
		{
			closedAt = Math.max(closedAt, x.getClosedAt());
			if (x.getProfit() == null)
			{
				unknown += x.outputQty();
				unknownRevenue += x.getProceeds() == null ? 0 : x.getProceeds();
				continue;
			}
			matched += x.outputQty();
			buyTotal += x.getCost() == null ? 0 : x.getCost();
			sellTotal += x.getProceeds() == null ? 0 : x.getProceeds();
			tax += x.getTax();
			profit += x.getProfit();
			if (x.getOpenedAt() != null)
			{
				openedAt = openedAt == null ? x.getOpenedAt() : Math.min(openedAt, x.getOpenedAt());
			}
		}
		long unmatched = filled < 0 ? unknown : Math.max(0, filled - matched);
		long unmatchedRevenue = filled < 0 ? unknownRevenue : unmatched == 0 ? 0 : Math.max(0, spent - sellTotal);
		return new SaleResult(account, item, trade, matched, buyTotal, sellTotal, tax, profit, unmatched, unmatchedRevenue,
			unknown > 0, openedAt, closedAt, finished);
	}

	/** Sales that finished live and that the ledger has recorded since the last publish, oldest first. */
	private List<SaleResult> finishedSales(LedgerSnapshot l, long now)
	{
		if (waitingSales.isEmpty())
		{
			return Collections.emptyList();
		}
		List<SaleResult> out = new ArrayList<>();
		for (Iterator<FinishedSale> it = waitingSales.iterator(); it.hasNext(); )
		{
			FinishedSale s = it.next();
			if (!s.getAccount().equals(accountId))
			{
				it.remove();
				waitingSince.remove(s);
				continue;
			}
			String trade = ledgerTradeOf(l, s);
			if (trade != null)
			{
				List<TransactionRecord> xs = salesByTrade(l, accountId, Collections.singleton(trade))
					.getOrDefault(trade, Collections.emptyList());
				SaleResult r = sale(s.getAccount(), s.getItemId(), s.getTradeId(), xs, s.getFilledQty(), s.getSpent(), true);
				if (SnapshotBuilder.MISSING_BUY.equals(r.unknownReason()) && (waits.ofSale(s.getItemId())
					|| now - waitingSince.getOrDefault(s, now) < ANSWER_WAIT_MS && UnresolvedService.answerHolds(l, s.getItemId(), trade)))
				{
					continue; // a line can't be taken back: it goes out once its buy is there, or nothing can come any more
				}
				out.add(xs.isEmpty() ? new SaleResult(r.getAccountId(), r.getItemId(), r.getTradeId(), 0, 0, 0, 0, 0,
					r.getUnmatchedQty(), r.getUnmatchedRevenue(), false, null, s.getAt(), true) : r);
				reportedTrades.add(s.getTradeId());
				if (reportedTrades.size() > 256)
				{
					reportedTrades.remove(reportedTrades.iterator().next());
				}
				it.remove();
				waitingSince.remove(s);
			}
			else if (waits.isAll())
			{
				waitingSince.put(s, now); // the sale itself waits to be recorded
			}
			else if (now - waitingSince.getOrDefault(s, now) > SALE_WAIT_MS)
			{
				log.debug("sale {} isn't in the ledger after {} s; no [Flip] line", s.getTradeId(), SALE_WAIT_MS / 1000);
				it.remove();
				waitingSince.remove(s);
			}
		}
		return out;
	}

	/**
	 * The ledger's id of a finished sale once it has the sale's last snapshot (its transactions are derived in the same
	 * command), or null while it doesn't. Usually the tracker's id; when the runtime recorded the snapshot as the
	 * continuation of the trade open in that slot (the tracker had lost that order), the ledger's last sell of the item,
	 * finished at that time with those units, is that sale.
	 */
	static String ledgerTradeOf(LedgerSnapshot l, FinishedSale s)
	{
		LastPrices p = l.lastPrices(s.getAccount(), s.getItemId());
		TradeRecord last = p == null ? null : p.getLastSell();
		if (last == null)
		{
			return null;
		}
		TradeRecord r = recordedSell(l, s.getAccount(), s.getItemId(), s.getTradeId());
		if (r != null)
		{
			return r.getState() != TradeState.ACTIVE || r.getFilledQty() >= s.getFilledQty() ? s.getTradeId() : null;
		}
		if (last.getUpdatedAt() >= s.getAt() && last.getState() != TradeState.ACTIVE && last.getFilledQty() == s.getFilledQty())
		{
			int dot = last.getId().indexOf('.');
			return dot < 0 ? last.getId() : last.getId().substring(0, dot);
		}
		// a later sell of the item is recorded: this one was journaled before it
		return last.getUpdatedAt() > s.getAt() ? s.getTradeId() : null;
	}

	/** The ledger's last line of a sell trade, or null when it has none (or many trades of the item since). */
	private static TradeRecord recordedSell(LedgerSnapshot l, String account, int item, String trade)
	{
		LastPrices p = l.lastPrices(account, item);
		for (int i = p == null ? -1 : p.getRecent().size() - 1; i >= 0; i--)
		{
			TradeRecord r = p.getRecent().get(i);
			if (!r.isBuy() && ofTrade(r.getId(), trade))
			{
				return r;
			}
		}
		return null;
	}

	static Map<Integer, MarketPrices> buildMarket(Map<Integer, WikiItemMargins> latest, Map<Integer, MarketPrices.Window> avg1h,
		Map<Integer, MarketPrices.Window> avg6h, Map<Integer, MarketPrices.Window> avg24h)
	{
		Set<Integer> ids = new HashSet<>(latest.keySet());
		ids.addAll(avg1h.keySet());
		ids.addAll(avg24h.keySet());
		Map<Integer, MarketPrices> out = new HashMap<>(ids.size() * 2);
		for (int id : ids)
		{
			WikiItemMargins m = latest.get(id);
			out.put(id, new MarketPrices(id,
				m == null ? 0 : m.getHigh(),
				m == null || m.getHighTime() == null ? 0 : m.getHighTime(),
				m == null ? 0 : m.getLow(),
				m == null || m.getLowTime() == null ? 0 : m.getLowTime(),
				avg1h.get(id), avg6h.get(id), avg24h.get(id)));
		}
		return Collections.unmodifiableMap(out);
	}
}
