package com.flippingutilities.v2.recipes;

import com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct;
import com.flippingutilities.v2.ledger.RecipeCatalog.Component;
import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.model.RecipeNode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * The one place a catalog (or custom) recipe becomes the ledger's whole-unit batch ({@link Template}, records.md §6.3).
 * The Unresolved recipe guesses and the engine's recipe seam both build their templates here, so one recipe id always
 * means the same batch.
 * <ul>
 *   <li>Fractional amounts are scaled to the smallest whole batch: by the denominators' LCM
 *   ({@link CatalogRecipe#integerMultiplier}), then divided by the GCD of every amount (2 bars making 2 swords is 1 → 1).</li>
 *   <li>Coins in and out are the batch's other cost; by-products are left out (amount not fixed by the recipe); an
 *   input with no amount is left out.</li>
 *   <li>Several main outputs (a set broken into its pieces, a dismantle's parts) make the product and the others as
 *   co-products (review M22): craft lots of their own items, so a later sale of another piece is paid by its lot. The
 *   batch cost is split by value when every output has one, else by units.</li>
 * </ul>
 */
public final class RecipeTemplates
{
	private RecipeTemplates()
	{
	}

	/** {@link #template(CatalogRecipe, int, IntFunction)} splitting a multi-output batch's cost by units. */
	public static Template template(CatalogRecipe r, int product)
	{
		return template(r, product, null);
	}

	/**
	 * The batch of {@code r} that makes {@code product}; {@code unitValue} (may be null, or return null) weighs the
	 * outputs' shares of the batch cost.
	 */
	public static Template template(CatalogRecipe r, int product, IntFunction<Long> unitValue)
	{
		long mult = r.integerMultiplier();
		long makes = r.outputQty(product).times(mult).floor();
		List<long[]> cos = new ArrayList<>();
		for (RecipeComponent o : r.getOutputs())
		{
			if (!o.isByproduct() && !o.isCoins() && o.getItemId() != product)
			{
				long q = o.getQty().times(mult).floor();
				if (q > 0)
				{
					cos.add(new long[]{o.getItemId(), q});
				}
			}
		}
		List<Component> comps = new ArrayList<>();
		for (RecipeComponent in : r.getInputs())
		{
			if (in.isCoins())
			{
				continue;
			}
			long q = in.getQty().times(mult).floor();
			if (q > 0)
			{
				comps.add(new Component(in.getItemId(), q));
			}
		}
		long other = r.coinsIn().times(mult).floor() - r.coinsOut().times(mult).floor();
		long g = makes;
		for (Component c : comps)
		{
			g = gcd(g, c.getQty());
		}
		for (long[] co : cos)
		{
			g = gcd(g, co[1]);
		}
		g = gcd(g, Math.abs(other));
		if (g > 1)
		{
			List<Component> red = new ArrayList<>();
			for (Component c : comps)
			{
				red.add(new Component(c.getItemId(), c.getQty() / g));
			}
			comps = red;
			makes /= g;
			other /= g;
			for (long[] co : cos)
			{
				co[1] /= g;
			}
		}
		makes = Math.max(1, makes);
		if (cos.isEmpty())
		{
			return new Template(r.getId(), product, makes, Collections.unmodifiableList(comps), other);
		}
		// weights: value of each output when all are known, else units
		boolean byValue = unitValue != null && unitValue.apply(product) != null;
		for (long[] co : cos)
		{
			byValue &= unitValue != null && unitValue.apply((int) co[0]) != null;
		}
		long weight = byValue ? Math.multiplyExact(makes, Math.max(1, unitValue.apply(product))) : makes;
		long[] ws = new long[cos.size()];
		long max = weight;
		for (int i = 0; i < ws.length; i++)
		{
			ws[i] = byValue ? Math.multiplyExact(cos.get(i)[1], Math.max(1, unitValue.apply((int) cos.get(i)[0]))) : cos.get(i)[1];
			max = Math.max(max, ws[i]);
		}
		// keep weights within the record's bounds (only their ratio matters)
		long div = max / RecipeNode.MAX_WEIGHT + 1;
		weight = Math.max(1, weight / div);
		List<CoProduct> out = new ArrayList<>();
		for (int i = 0; i < ws.length; i++)
		{
			out.add(new CoProduct((int) cos.get(i)[0], cos.get(i)[1], Math.max(1, ws[i] / div)));
		}
		return new Template(r.getId(), product, makes, Collections.unmodifiableList(comps), other, Collections.unmodifiableList(out),
			weight);
	}

	/**
	 * The batch a recipe id stands for when no sale says which output it was for: its main product is the first output
	 * that isn't coins or a by-product (the others are co-products). Empty when it has no such output or no input other
	 * than coins.
	 */
	public static Optional<Template> mainTemplate(CatalogRecipe r)
	{
		for (RecipeComponent o : r.getOutputs())
		{
			if (!o.isCoins() && !o.isByproduct())
			{
				Template t = template(r, o.getItemId());
				return t.getComponents().isEmpty() ? Optional.empty() : Optional.of(t);
			}
		}
		return Optional.empty();
	}

	private static long gcd(long a, long b)
	{
		while (b != 0)
		{
			long t = a % b;
			a = b;
			b = t;
		}
		return Math.abs(a);
	}
}
