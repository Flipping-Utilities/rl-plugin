package com.flippingutilities.v2.live;

import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.utilities.WikiItemMargins;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * {@link LiveSnapshotProvider} over today's v1 history: fifo_v2 (without margin pairing) per account + item for open
 * lots and average cost, recomputed on its own thread after each offer event and each wiki price tick.
 * <p>
 * Threading: every public method only copies references and posts a task, so callers on the client thread stay well
 * under a millisecond. All state below is confined to the adapter's single thread ("ledger thread" in the plan's
 * threading rule); the published snapshot is immutable and swapped atomically.
 */
@Slf4j
public class V1LiveSnapshotAdapter implements LiveSnapshotProvider
{
	/** One item's history as copied on the client thread (references only; offers are not mutated in place). */
	@Value
	public static class ItemHistory
	{
		String accountId;
		int itemId;
		String itemName;
		List<OfferEvent> offers;
		/** Recipe-consumed parts of offers (offer uuid -> partial offer), may be empty. */
		Map<String, PartialOffer> partialOffers;
	}

	private final AtomicReference<LiveSnapshot> current = new AtomicReference<>(LiveSnapshot.EMPTY);
	private final List<Listener> listeners = new CopyOnWriteArrayList<>();
	private final Executor executor;
	private final ExecutorService ownedExecutor;
	private final LongSupplier clock;
	private final String game;
	private final AtomicBoolean publishPending = new AtomicBoolean();

	// ---- confined to the executor thread
	private final Map<String, Map<Integer, SnapshotBuilder.ItemState>> items = new HashMap<>();
	private Map<Integer, WikiItemMargins> latest = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg1h = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg6h = Collections.emptyMap();
	private Map<Integer, MarketPrices.Window> avg24h = Collections.emptyMap();
	private Map<Integer, MarketPrices> market = Collections.emptyMap();
	private boolean marketDirty;
	private List<SnapshotBuilder.SlotInput> slots = Collections.emptyList();
	private Map<Integer, LimitInfo> limits = Collections.emptyMap();
	private String accountId;
	private long sessionStartMs;
	private LongSupplier loggedInMs = () -> 0;
	private SnapshotBuilder.Settings settings = SnapshotBuilder.Settings.builder().build();
	private final List<SaleResult> pendingFinishedSales = new ArrayList<>();
	private long generation;

	public V1LiveSnapshotAdapter(String game)
	{
		this.ownedExecutor = Executors.newSingleThreadExecutor(r -> {
			Thread t = new Thread(r, "flipping-utilities-live");
			t.setDaemon(true);
			return t;
		});
		this.executor = ownedExecutor;
		this.clock = System::currentTimeMillis;
		this.game = game;
	}

	/** For tests: run tasks on the given executor (e.g. Runnable::run) with a fixed clock. */
	public V1LiveSnapshotAdapter(String game, Executor executor, LongSupplier clock)
	{
		this.ownedExecutor = null;
		this.executor = executor;
		this.clock = clock;
		this.game = game;
	}

	/** Stops the adapter's thread, waiting up to a second for it (plugin shutdown: no thread outlives it). */
	public void shutdown()
	{
		shutdown(true);
	}

	/**
	 * Stops the adapter's thread. {@code wait} false only interrupts it and returns at once, for callers on the
	 * client thread (a replay in flight finishes on its own; its listeners are already gone).
	 */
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

	/**
	 * Rewrites each snapshot before it is published (W3: positions and session totals of upgraded accounts come from
	 * the ledger). Runs on the adapter's thread; must be quick and must not block on the ledger thread.
	 */
	public interface Overlay
	{
		LiveSnapshot apply(LiveSnapshot snapshot, SnapshotBuilder.Settings settings);
	}

	private volatile Overlay overlay;

	public void setOverlay(Overlay overlay)
	{
		this.overlay = overlay;
		refresh();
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

	/** Replaces every account's history (login, data reload). Sales already finished are not reported. */
	public void replaceAll(List<ItemHistory> histories)
	{
		post(() -> {
			items.clear();
			for (ItemHistory h : histories)
			{
				putItem(h);
			}
			schedulePublish();
		});
	}

	/**
	 * One item changed (an offer event). Sales of the logged-in account that became finished with this update are
	 * reported to listeners when {@code live} is true (not for history re-imports).
	 */
	public void updateItem(ItemHistory history, boolean live)
	{
		post(() -> {
			Map<String, SaleResult> before = finishedSales(history.getAccountId(), history.getItemId());
			SnapshotBuilder.ItemState state = putItem(history);
			if (live && history.getAccountId() != null && history.getAccountId().equals(accountId))
			{
				for (SaleResult sale : state.getReplay().sales.values())
				{
					if (sale.isFinished() && !before.containsKey(sale.getTradeId()))
					{
						pendingFinishedSales.add(sale);
					}
				}
			}
			schedulePublish();
		});
	}

	public void setAccount(String accountId, long sessionStartMs, LongSupplier loggedInMs)
	{
		post(() -> {
			this.accountId = accountId;
			this.sessionStartMs = sessionStartMs;
			this.loggedInMs = loggedInMs == null ? () -> 0 : loggedInMs;
			schedulePublish();
		});
	}

	public void updateSlots(List<SnapshotBuilder.SlotInput> slots)
	{
		List<SnapshotBuilder.SlotInput> copy = Collections.unmodifiableList(new ArrayList<>(slots));
		post(() -> {
			this.slots = copy;
			schedulePublish();
		});
	}

	public void updateLimits(Map<Integer, LimitInfo> limits)
	{
		Map<Integer, LimitInfo> copy = Collections.unmodifiableMap(new HashMap<>(limits));
		post(() -> {
			this.limits = copy;
			schedulePublish();
		});
	}

	public void updateSettings(SnapshotBuilder.Settings settings)
	{
		post(() -> {
			this.settings = settings;
			schedulePublish();
		});
	}

	/** A /latest tick from the wiki (the map is not copied; the fetcher never mutates a published response). */
	public void updateLatest(Map<Integer, WikiItemMargins> latest)
	{
		post(() -> {
			this.latest = latest == null ? Collections.emptyMap() : latest;
			marketDirty = true;
			schedulePublish();
		});
	}

	public void updateAverages(Map<Integer, MarketPrices.Window> avg1h, Map<Integer, MarketPrices.Window> avg6h,
							   Map<Integer, MarketPrices.Window> avg24h)
	{
		post(() -> {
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

	/** Republish (e.g. once a minute so "logged in" time and valuations stay current). */
	public void refresh()
	{
		post(this::schedulePublish);
	}

	// ------------------------------------------------------------------ executor thread

	private void post(Runnable task)
	{
		try
		{
			executor.execute(() -> {
				try
				{
					task.run();
				}
				catch (RuntimeException e)
				{
					log.warn("live snapshot task failed", e);
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			log.debug("live snapshot adapter is shut down, dropping a task");
		}
	}

	private SnapshotBuilder.ItemState putItem(ItemHistory h)
	{
		List<OfferEvent> offers = h.getPartialOffers() == null || h.getPartialOffers().isEmpty()
			? h.getOffers()
			: FlippingItem.getPartialOfferAdjustedView(h.getOffers(), h.getPartialOffers());
		List<Trade> trades = new ArrayList<>(offers.size());
		for (OfferEvent o : offers)
		{
			if (o == null || o.getTime() == null)
			{
				continue;
			}
			trades.add(TradeMapper.toTrade(o, h.getAccountId(), game));
		}
		SnapshotBuilder.ItemState state = new SnapshotBuilder.ItemState(h.getAccountId(), h.getItemId(),
			h.getItemName(), OpenLotReplay.replay(trades));
		items.computeIfAbsent(h.getAccountId(), k -> new HashMap<>()).put(h.getItemId(), state);
		return state;
	}

	private Map<String, SaleResult> finishedSales(String account, int itemId)
	{
		Map<Integer, SnapshotBuilder.ItemState> byItem = items.get(account);
		SnapshotBuilder.ItemState s = byItem == null ? null : byItem.get(itemId);
		if (s == null)
		{
			return Collections.emptyMap();
		}
		Map<String, SaleResult> out = new HashMap<>();
		for (SaleResult sale : s.getReplay().sales.values())
		{
			if (sale.isFinished())
			{
				out.put(sale.getTradeId(), sale);
			}
		}
		return out;
	}

	/** Coalesces bursts (8 slots updating on login) into one rebuild at the end of the queue. */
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
			market = buildMarket();
			marketDirty = false;
		}
		Map<String, Map<Integer, SnapshotBuilder.ItemState>> itemsCopy = new HashMap<>();
		for (Map.Entry<String, Map<Integer, SnapshotBuilder.ItemState>> e : items.entrySet())
		{
			itemsCopy.put(e.getKey(), new HashMap<>(e.getValue()));
		}
		SnapshotBuilder.Inputs inputs = SnapshotBuilder.Inputs.builder()
			.accountId(accountId)
			.sessionStartMs(sessionStartMs)
			.loggedInMs(loggedInMs.getAsLong())
			.items(itemsCopy)
			.limits(limits)
			.slots(slots)
			.market(market)
			.settings(settings)
			.build();
		LiveSnapshot snapshot = SnapshotBuilder.build(++generation, now, inputs);
		Overlay o = overlay;
		if (o != null)
		{
			try
			{
				snapshot = o.apply(snapshot, settings);
			}
			catch (RuntimeException e)
			{
				log.warn("live snapshot overlay failed; showing the 1.x numbers", e);
			}
		}
		current.set(snapshot);
		List<SaleResult> finished = pendingFinishedSales.isEmpty()
			? Collections.emptyList()
			: Collections.unmodifiableList(new ArrayList<>(pendingFinishedSales));
		pendingFinishedSales.clear();
		for (Listener l : listeners)
		{
			try
			{
				l.onSnapshot(snapshot);
				if (!finished.isEmpty())
				{
					l.onSalesFinished(snapshot, finished);
				}
			}
			catch (RuntimeException e)
			{
				log.warn("live snapshot listener failed", e);
			}
		}
	}

	private Map<Integer, MarketPrices> buildMarket()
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
