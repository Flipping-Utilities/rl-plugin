package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import lombok.extern.slf4j.Slf4j;

/**
 * The item histories one detector run reads. The last ones used are kept, and a pass over many items says which come next
 * so that they are read together: a closed month costs nearly the same to read for one item as for sixty, and an upgraded
 * history has thousands of items.
 *
 * <p>Ownership: one per {@link Detectors}, on that run's thread.
 */
@Slf4j
final class ItemLoads implements Detectors.ItemSource
{
	/** Histories kept for the detectors' second look (a product's inputs, a rebuy). */
	private static final int KEPT = 96;
	/** Items read together at most; the engine takes fewer when their lines need too much memory. */
	static final int TOGETHER = 64;

	private final LedgerEngine engine;
	private final LongAdder loads;
	private final LongAdder loadMicros;
	private final Map<AccountItem, ItemFacts> kept = new LinkedHashMap<AccountItem, ItemFacts>(64, 0.75f, true)
	{
		@Override
		protected boolean removeEldestEntry(Map.Entry<AccountItem, ItemFacts> e)
		{
			return size() > KEPT;
		}
	};
	/** The accounts each account shares its lots with, read once: these loads serve one pass or one screen. */
	private final Map<String, java.util.Set<String>> groups = new HashMap<>();
	/** Read ahead, each until it is asked for. */
	private final Map<AccountItem, LedgerEngine.ItemHistory> ahead = new HashMap<>();
	/** Fewer after a read that came to nothing (someone trades meanwhile), more again after one that did. */
	private int together = TOGETHER;

	/** @param loads, loadMicros counters of the histories read and the time it took */
	ItemLoads(LedgerEngine engine, LongAdder loads, LongAdder loadMicros)
	{
		this.engine = engine;
		this.loads = loads;
		this.loadMicros = loadMicros;
	}

	/**
	 * The items a pass is about to scan, in its order, from the one it scans now. When that one wasn't read yet, it and the
	 * next ones are read together. Nothing depends on it: an item it didn't get is read when it is asked for.
	 */
	void coming(String account, List<Integer> items)
	{
		if (items.size() < 2 || has(AccountItem.of(account, items.get(0))))
		{
			return;
		}
		ahead.clear(); // the last batch's items nothing asked for
		List<Integer> next = new ArrayList<>();
		for (int i = 0; i < items.size() && next.size() < together; i++)
		{
			if (!kept.containsKey(AccountItem.of(account, items.get(i))))
			{
				next.add(items.get(i));
			}
		}
		if (next.size() < 2)
		{
			together = Math.min(TOGETHER, together * 2);
			return;
		}
		long t0 = System.nanoTime();
		try
		{
			engine.itemHistories(account, next).forEach((item, h) -> ahead.put(AccountItem.of(account, item), h));
		}
		catch (RuntimeException e)
		{
			log.debug("reading {} items together failed; they are read one by one", next.size(), e);
		}
		together = ahead.isEmpty() ? Math.max(1, together / 4) : Math.min(TOGETHER, together * 2);
		loadMicros.add((System.nanoTime() - t0) / 1000);
	}

	private boolean has(AccountItem k)
	{
		return ahead.containsKey(k) || kept.containsKey(k);
	}

	@Override
	public ItemFacts load(String account, int item)
	{
		AccountItem k = AccountItem.of(account, item);
		ItemFacts f = kept.get(k);
		if (f == null)
		{
			f = new ItemFacts(item, history(k));
			f.group = groups.computeIfAbsent(account, a -> engine.sharing(a).join());
			kept.put(k, f);
		}
		return f;
	}

	private LedgerEngine.ItemHistory history(AccountItem k)
	{
		loads.increment();
		LedgerEngine.ItemHistory h = ahead.remove(k);
		if (h != null)
		{
			return h;
		}
		long t0 = System.nanoTime();
		try
		{
			return engine.itemHistory(k.getAccount(), k.getItem()).join();
		}
		finally
		{
			loadMicros.add((System.nanoTime() - t0) / 1000);
		}
	}
}
