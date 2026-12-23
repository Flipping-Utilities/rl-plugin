package com.flippingutilities.controller;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.IntUnaryOperator;

/**
 * Items' 4-hour buy limits for threads that can't ask the item manager (client thread only): an unknown item is looked
 * up there, and {@code learned} runs once its limit is known.
 */
final class BuyLimitSizes
{
	private final IntUnaryOperator lookup;
	private final Executor clientThread;
	private final Runnable learned;
	private final Map<Integer, Integer> known = new ConcurrentHashMap<>();
	private final Set<Integer> asked = ConcurrentHashMap.newKeySet();

	BuyLimitSizes(IntUnaryOperator lookup, Executor clientThread, Runnable learned)
	{
		this.lookup = lookup;
		this.clientThread = clientThread;
		this.learned = learned;
	}

	/** The item's buy limit, or 0 while it isn't known. Never blocks. */
	int of(int itemId)
	{
		Integer limit = known.get(itemId);
		if (limit == null && asked.add(itemId))
		{
			clientThread.execute(() ->
			{
				try
				{
					int found = lookup.applyAsInt(itemId);
					if (found > 0)
					{
						known.put(itemId, found);
						learned.run();
					}
				}
				finally
				{
					// not found (the item stats still load): the next snapshot asks again
					asked.remove(itemId);
				}
			});
		}
		return limit == null ? 0 : limit;
	}
}
