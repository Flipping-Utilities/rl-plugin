package com.flippingutilities.itemview;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntToDoubleFunction;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import lombok.Value;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;
import net.runelite.http.api.item.ItemPrice;

/**
 * Every tradeable item (RuneLite's price list, an in-memory map any thread may read), found the way players type
 * ({@link ItemMatch}), best first.
 */
public final class RuneLiteItemCatalog implements ItemCatalog
{
	private final Supplier<? extends Collection<ItemPrice>> items;
	private final ItemManager itemManager;
	private final IntToDoubleFunction traded;

	/** @param traded gp of an item traded a day, 0 while unknown: of two equal matches the busier item comes first */
	public RuneLiteItemCatalog(ItemManager itemManager, IntToDoubleFunction traded)
	{
		this(() -> itemManager.search(""), itemManager, traded);
	}

	RuneLiteItemCatalog(Supplier<? extends Collection<ItemPrice>> items, ItemManager itemManager, IntToDoubleFunction traded)
	{
		this.items = items;
		this.itemManager = itemManager;
		this.traded = traded;
	}

	@Value
	private static class Hit
	{
		ItemPrice item;
		ItemMatch.Fit fit;
	}

	@Override
	public List<ItemRef> search(String query, int max)
	{
		ItemMatch q = new ItemMatch(query);
		if (q.isEmpty())
		{
			return Collections.emptyList();
		}
		Collection<ItemPrice> all = items.get();
		List<Hit> hits = new ArrayList<>();
		for (ItemPrice p : all)
		{
			// an item's number finds it too
			ItemMatch.Fit f = String.valueOf(p.getId()).equals(query.trim()) ? new ItemMatch.Fit(ItemMatch.Tier.EXACT, Double.MAX_VALUE)
				: q.of(p.getName(), traded.applyAsDouble(p.getId()));
			if (f != null)
			{
				hits.add(new Hit(p, f));
			}
		}
		// "bond" isn't short for Bone dagger when something is called a bond
		if (hits.stream().anyMatch(h -> h.fit.getTier().compareTo(ItemMatch.Tier.NICKNAME) <= 0
			|| h.fit.getTier() == ItemMatch.Tier.WORDS && q.length() > 2))
		{
			hits.removeIf(h -> h.fit.getTier() == ItemMatch.Tier.SHORT);
		}
		if (hits.isEmpty())
		{
			hits = typos(q, all);
		}
		return hits.stream().sorted(Comparator.comparing((Hit h) -> h.fit.getTier())
				.thenComparing(Comparator.comparingDouble((Hit h) -> h.fit.getWeight()).reversed())
				.thenComparingInt(h -> h.item.getName().length()).thenComparing(h -> h.item.getName()))
			.filter(firstOfItsName()).limit(max).map(h -> ref(h.item.getId(), h.item.getName())).collect(Collectors.toList());
	}

	/** Drops what nobody trades and is called like something people do: a minigame's copy of the whip. */
	private Predicate<Hit> firstOfItsName()
	{
		Set<String> seen = new HashSet<>();
		return h -> seen.add(h.item.getName()) || traded.applyAsDouble(h.item.getId()) > 0;
	}

	/** Only the closest spellings. */
	private List<Hit> typos(ItemMatch q, Collection<ItemPrice> all)
	{
		List<Hit> out = new ArrayList<>();
		List<Double> edits = new ArrayList<>();
		double best = Double.POSITIVE_INFINITY;
		for (ItemPrice p : all)
		{
			Double e = q.typo(p.getName());
			if (e != null)
			{
				best = Math.min(best, e);
				edits.add(e);
				out.add(new Hit(p, q.typoFit(p.getName(), traded.applyAsDouble(p.getId()), e)));
			}
		}
		List<Hit> close = new ArrayList<>();
		for (int i = 0; i < out.size(); i++)
		{
			if (edits.get(i) <= best + 1)
			{
				close.add(out.get(i));
			}
		}
		return close;
	}

	@Override
	public ItemRef get(int itemId)
	{
		// getItemComposition needs the client thread; the name is taken from the search index
		// by callers instead, so this only resolves limit metadata.
		return ref(itemId, null);
	}

	private ItemRef ref(int id, String name)
	{
		ItemStats stats = itemManager == null ? null : itemManager.getItemStats(id);
		return new ItemRef(id, name, null, stats == null ? 0 : stats.getGeLimit());
	}
}
