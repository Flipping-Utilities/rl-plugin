package com.flippingutilities.v2.recipes;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Checks whether the amounts a user picked for each item fit a recipe. Coins are never checked (they are computed),
 * by-product outputs may take any amount.
 * <ul>
 * <li>fixed integer recipes: every amount is the recipe quantity times the same whole number of batches (v1 rule);</li>
 * <li>fractional recipes (#78): there is a number of batches x with every amount within one unit of quantity * x, so
 * 1 Antidote++(4) + 18 scales -> 1 Anti-venom(4) fits a 1.075-yield recipe;</li>
 * <li>flexible recipes (#61): every item has a positive amount, in any ratio.</li>
 * </ul>
 */
public final class RecipeConsumption
{
	private RecipeConsumption()
	{
	}

	public static boolean fits(CatalogRecipe r, Map<Integer, Long> consumed)
	{
		List<RecipeComponent> checked = checkedComponents(r);
		if (checked.isEmpty())
		{
			return false;
		}
		for (RecipeComponent c : checked)
		{
			if (amount(consumed, c) <= 0)
			{
				return false;
			}
		}
		if (r.isFlexible())
		{
			return true;
		}
		if (!r.isFractional())
		{
			Long batches = null;
			for (RecipeComponent c : checked)
			{
				long a = amount(consumed, c);
				long q = c.getQty().num();
				if (a % q != 0 || (batches != null && batches != a / q))
				{
					return false;
				}
				batches = a / q;
			}
			return true;
		}
		// open intervals ((a-1)/q, (a+1)/q) must intersect
		Qty lo = Qty.of(0);
		Qty hi = null;
		for (RecipeComponent c : checked)
		{
			long a = amount(consumed, c);
			Qty l = Qty.of(a - 1).dividedBy(c.getQty());
			Qty h = Qty.of(a + 1).dividedBy(c.getQty());
			if (l.compareTo(lo) > 0)
			{
				lo = l;
			}
			if (hi == null || h.compareTo(hi) < 0)
			{
				hi = h;
			}
		}
		return lo.compareTo(hi) < 0;
	}

	/**
	 * Batches made, from the main outputs' amounts (the smallest ratio when they disagree). Zero when nothing is
	 * consumed.
	 */
	public static Qty batches(CatalogRecipe r, Map<Integer, Long> consumed)
	{
		Qty best = null;
		for (RecipeComponent c : r.getOutputs())
		{
			if (c.isCoins() || c.isByproduct())
			{
				continue;
			}
			Qty b = Qty.of(amount(consumed, c)).dividedBy(c.getQty());
			if (best == null || b.compareTo(best) < 0)
			{
				best = b;
			}
		}
		if (best == null)
		{
			// coins-only output (alching): count batches from the inputs
			for (RecipeComponent c : r.getInputs())
			{
				if (c.isCoins())
				{
					continue;
				}
				Qty b = Qty.of(amount(consumed, c)).dividedBy(c.getQty());
				if (best == null || b.compareTo(best) < 0)
				{
					best = b;
				}
			}
		}
		return best == null ? Qty.of(0) : best;
	}

	/** Coins paid minus coins received for these amounts (negative when the recipe makes coins, #80). */
	public static long netCoins(CatalogRecipe r, Map<Integer, Long> consumed)
	{
		Qty b = batches(r, consumed);
		return r.coinsIn().times(b).round() - r.coinsOut().times(b).round();
	}

	private static List<RecipeComponent> checkedComponents(CatalogRecipe r)
	{
		List<RecipeComponent> l = new ArrayList<>();
		for (RecipeComponent c : r.getInputs())
		{
			if (!c.isCoins())
			{
				l.add(c);
			}
		}
		for (RecipeComponent c : r.getOutputs())
		{
			if (!c.isCoins() && !c.isByproduct())
			{
				l.add(c);
			}
		}
		return l;
	}

	private static long amount(Map<Integer, Long> consumed, RecipeComponent c)
	{
		Long a = consumed.get(c.getItemId());
		return a == null ? 0 : a;
	}
}
