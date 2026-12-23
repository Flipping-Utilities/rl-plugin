package com.flippingutilities.v2.runtime;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Item names for the surfaces, by id. Seeded once in bulk from the tradeable items list (RuneLite's price list, which
 * any thread may read); an id it lacks (untradeable: a recipe's product, a charged item) is looked up once on the
 * client thread and shows up on the next refresh. Replaces the names the sidebar took from the loaded 1.x histories.
 * <p>
 * Threading: {@link #apply} is any thread, O(1), and never blocks.
 */
@Slf4j
public final class ItemNames implements IntFunction<String>
{
	private final Map<Integer, String> names = new ConcurrentHashMap<>();
	private final Set<Integer> asked = ConcurrentHashMap.newKeySet();
	private final Supplier<Map<Integer, String>> bulk;
	private final Consumer<Runnable> clientThread;
	private final IntFunction<String> lookup;
	private final AtomicBoolean seeded = new AtomicBoolean();

	/**
	 * @param bulk every tradeable item's name (read once, on the first miss, off the client thread)
	 * @param clientThread runs a lookup on the client thread
	 * @param lookup one item's name (client thread only), or null
	 */
	public ItemNames(Supplier<Map<Integer, String>> bulk, Consumer<Runnable> clientThread, IntFunction<String> lookup)
	{
		this.bulk = bulk;
		this.clientThread = clientThread;
		this.lookup = lookup;
	}

	/** The item's name, or null until it is known. */
	@Override
	public String apply(int itemId)
	{
		String n = names.get(itemId);
		if (n != null)
		{
			return n;
		}
		if (seeded.compareAndSet(false, true))
		{
			try
			{
				Map<Integer, String> all = bulk.get();
				if (all != null)
				{
					all.forEach((id, name) ->
					{
						if (usable(name))
						{
							names.putIfAbsent(id, name);
						}
					});
				}
			}
			catch (RuntimeException e)
			{
				log.debug("couldn't read the item list for names", e);
			}
			n = names.get(itemId);
			if (n != null)
			{
				return n;
			}
		}
		if (itemId > 0 && asked.add(itemId))
		{
			try
			{
				clientThread.accept(() ->
				{
					String found = lookup.apply(itemId);
					if (usable(found))
					{
						names.put(itemId, found);
					}
				});
			}
			catch (RuntimeException e)
			{
				asked.remove(itemId);
			}
		}
		return null;
	}

	/** A name known some other way (a GE search, the item page). */
	public void put(int itemId, String name)
	{
		if (usable(name))
		{
			names.put(itemId, name);
		}
	}

	private static boolean usable(String name)
	{
		return name != null && !name.isEmpty() && !"null".equalsIgnoreCase(name);
	}
}
