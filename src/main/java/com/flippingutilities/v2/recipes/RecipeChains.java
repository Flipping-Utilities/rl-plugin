package com.flippingutilities.v2.recipes;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * Recipe chains: any input of a recipe can itself be produced by another recipe (Torva platebody ← damaged platebody +
 * components ← Bandos chestplate). A chain is a root recipe id plus a choice of producing recipe per input item; that
 * is what a ledger transaction records ({@code recipe} + {@code chain}: item id → recipe id), so it stays stable when
 * the catalog changes.
 *
 * <p>Every walk is cycle-protected (sets ↔ pieces, sigil ↔ shield are cycles in the catalog) and depth-limited.
 */
public final class RecipeChains
{
	public static final int MAX_DEPTH = 8;

	private final RecipeCatalog catalog;
	private final Map<String, CatalogRecipe> extra = new HashMap<>();
	private final Map<Integer, List<CatalogRecipe>> extraProducers = new HashMap<>();

	public RecipeChains(RecipeCatalog catalog, Collection<CatalogRecipe> customRecipes)
	{
		this.catalog = catalog;
		for (CatalogRecipe r : customRecipes)
		{
			extra.put(r.getId(), r);
			for (RecipeComponent c : r.getOutputs())
			{
				if (!c.isByproduct() && !c.isCoins())
				{
					extraProducers.computeIfAbsent(c.getItemId(), k -> new ArrayList<>()).add(r);
				}
			}
		}
	}

	public Optional<CatalogRecipe> recipe(String id)
	{
		CatalogRecipe r = extra.get(id);
		return r != null ? Optional.of(r) : catalog.resolve(id);
	}

	/** Catalog and custom recipes that make this item (main outputs only). */
	public List<CatalogRecipe> producersOf(int itemId)
	{
		List<CatalogRecipe> l = new ArrayList<>(catalog.producersOf(itemId));
		l.addAll(extraProducers.getOrDefault(itemId, Collections.emptyList()));
		return l;
	}

	/**
	 * Items that can end up in {@code itemId} through up to {@code maxDepth} recipe steps (its inputs, their inputs...),
	 * coins excluded. Used by detectors: a sale of the output can be explained by buys of any of these.
	 */
	public Set<Integer> ingredientsOf(int itemId, int maxDepth)
	{
		Set<Integer> seen = new LinkedHashSet<>();
		Deque<int[]> queue = new ArrayDeque<>();
		queue.add(new int[]{itemId, 0});
		Set<Integer> expanded = new HashSet<>();
		expanded.add(itemId);
		while (!queue.isEmpty())
		{
			int[] cur = queue.poll();
			if (cur[1] >= Math.min(maxDepth, MAX_DEPTH))
			{
				continue;
			}
			for (CatalogRecipe r : producersOf(cur[0]))
			{
				for (RecipeComponent c : r.getInputs())
				{
					if (c.isCoins() || c.getItemId() == itemId)
					{
						continue;
					}
					seen.add(c.getItemId());
					if (expanded.add(c.getItemId()))
					{
						queue.add(new int[]{c.getItemId(), cur[1] + 1});
					}
				}
			}
		}
		return seen;
	}

	/**
	 * Flattens a chain into one recipe: the bought (leaf) inputs, the root's outputs, and any surplus of an intermediate
	 * item as an extra output (e.g. a chestplate gives 3 components, a helm needs 1: 2 left over). Intermediate items cancel out.
	 *
	 * @param rootId     the recipe whose outputs are sold
	 * @param choices    item id → id of the recipe that produced that input (inputs without a choice are bought)
	 * @param wholeRuns  round every intermediate recipe up to whole runs (you can't break 2/3 of a chestplate); false
	 *                   keeps exact fractional runs, which is the ratio a catalog "chain" recipe uses
	 * @return the flattened recipe, id {@code chain:<rootId>|<item>=<recipe>,...}, for one run of the root
	 */
	public CatalogRecipe flatten(String rootId, Map<Integer, String> choices, boolean wholeRuns) throws ChainException
	{
		CatalogRecipe root = recipe(rootId).orElseThrow(() -> new ChainException("unknown recipe " + rootId));
		Map<Integer, CatalogRecipe> chosen = new HashMap<>();
		for (Map.Entry<Integer, String> e : choices.entrySet())
		{
			CatalogRecipe p = recipe(e.getValue()).orElseThrow(() -> new ChainException("unknown recipe " + e.getValue()));
			if (!p.produces(e.getKey()))
			{
				throw new ChainException(p.getId() + " does not produce item " + e.getKey());
			}
			chosen.put(e.getKey(), p);
		}
		List<Integer> order = topologicalOrder(root, chosen);

		Map<Integer, Qty> net = new LinkedHashMap<>(); // > 0: needed, < 0: produced
		Set<Integer> byproducts = new HashSet<>();
		apply(net, byproducts, root, Qty.ONE);
		for (int item : order)
		{
			Qty need = net.get(item);
			if (need == null || need.compareTo(Qty.of(0)) <= 0)
			{
				continue;
			}
			CatalogRecipe p = chosen.get(item);
			Qty runs = need.dividedBy(p.outputQty(item));
			if (wholeRuns && !runs.isInteger())
			{
				runs = Qty.of(runs.floor() + 1);
			}
			apply(net, byproducts, p, runs);
		}

		List<RecipeComponent> ins = new ArrayList<>();
		List<RecipeComponent> outs = new ArrayList<>();
		for (Map.Entry<Integer, Qty> e : net.entrySet())
		{
			int cmp = e.getValue().compareTo(Qty.of(0));
			if (cmp > 0)
			{
				ins.add(RecipeComponent.of(e.getKey(), e.getValue()));
			}
			else if (cmp < 0)
			{
				Qty q = e.getValue().times(-1);
				boolean by = byproducts.contains(e.getKey()) || !root.isOutput(e.getKey());
				outs.add(new RecipeComponent(e.getKey(), q, by));
			}
		}
		StringBuilder id = new StringBuilder("chain:").append(root.getId());
		String sep = "|";
		for (Map.Entry<Integer, String> e : new TreeMap<>(choices).entrySet())
		{
			id.append(sep).append(e.getKey()).append('=').append(e.getValue());
			sep = ",";
		}
		return new CatalogRecipe(id.toString(), root.getName(), root.getFamily(), ins, outs,
			root.isFlexible() || chosen.values().stream().anyMatch(CatalogRecipe::isFlexible), null, null);
	}

	private static void apply(Map<Integer, Qty> net, Set<Integer> byproducts, CatalogRecipe r, Qty runs)
	{
		for (RecipeComponent c : r.getInputs())
		{
			net.merge(c.getItemId(), c.getQty().times(runs), Qty::plus);
		}
		for (RecipeComponent c : r.getOutputs())
		{
			net.merge(c.getItemId(), c.getQty().times(runs).times(-1), Qty::plus);
			if (c.isByproduct())
			{
				byproducts.add(c.getItemId());
			}
		}
	}

	/**
	 * Chosen items in the order they must be expanded (an item before the items its producer needs), reachable from the
	 * root. Throws when the choices form a cycle or go deeper than {@link #MAX_DEPTH}.
	 */
	private static List<Integer> topologicalOrder(CatalogRecipe root, Map<Integer, CatalogRecipe> chosen) throws ChainException
	{
		List<Integer> post = new ArrayList<>();
		Set<Integer> done = new HashSet<>();
		Set<Integer> onPath = new HashSet<>();
		for (RecipeComponent c : root.getInputs())
		{
			visit(c.getItemId(), chosen, done, onPath, post, 1, root);
		}
		Collections.reverse(post);
		return post;
	}

	private static void visit(int item, Map<Integer, CatalogRecipe> chosen, Set<Integer> done, Set<Integer> onPath,
		List<Integer> post, int depth, CatalogRecipe root) throws ChainException
	{
		CatalogRecipe p = chosen.get(item);
		if (p == null || done.contains(item))
		{
			return;
		}
		if (root.isOutput(item) || !onPath.add(item))
		{
			throw new ChainException("recipe cycle through item " + item);
		}
		if (depth > MAX_DEPTH)
		{
			throw new ChainException("recipe chain deeper than " + MAX_DEPTH);
		}
		for (RecipeComponent c : p.getInputs())
		{
			if (root.isOutput(c.getItemId()))
			{
				throw new ChainException("recipe cycle: " + p.getId() + " uses the chain's own output " + c.getItemId());
			}
			visit(c.getItemId(), chosen, done, onPath, post, depth + 1, root);
		}
		onPath.remove(item);
		done.add(item);
		post.add(item);
	}

	public static final class ChainException extends Exception
	{
		public ChainException(String message)
		{
			super(message);
		}
	}
}
