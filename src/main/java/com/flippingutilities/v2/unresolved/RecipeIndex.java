package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct;
import com.flippingutilities.v2.ledger.RecipeCatalog.Component;
import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.PotionDoses;
import com.flippingutilities.v2.recipes.Qty;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeComponent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import lombok.Value;

/**
 * The recipe detector's view of W8's catalog (docs/v2/recipes.md): which recipes make an item, potion dose groups, and
 * the selection rule measured in docs/v2/recipe-detector-eval.md:
 * <ol>
 *   <li>a potion sale is a <b>decant</b> when other doses of the same potion were bought in the 7 days before it,
 *   covering at least half the doses sold;</li>
 *   <li>otherwise, among the recipes making the item whose every non-coin input was bought in the 7 days before the
 *   sale at >= 50% of what the recipe needs, pick the <b>best coverage</b>: bought amounts closest to the amounts
 *   needed, then the recipe with the most inputs (this is what tells a Torva repair from a set break).</li>
 * </ol>
 * The catalog may be swapped at runtime (remote refresh), so it is read through a supplier on every call.
 */
public final class RecipeIndex
{
	private final Supplier<RecipeCatalog> catalog;

	public RecipeIndex(Supplier<RecipeCatalog> catalog)
	{
		this.catalog = catalog;
	}

	public static RecipeIndex of(RecipeCatalog c)
	{
		return new RecipeIndex(() -> c);
	}

	/** Units of an input item bought by the sale's account in a window before the sale. */
	@FunctionalInterface
	public interface Bought
	{
		long units(int itemId, long fromMs, long toMs);
	}

	/** A detector hit: the recipe and how well its inputs were covered. */
	@Value
	public static class Hit
	{
		CatalogRecipe recipe;
		boolean decant;
		/** min over inputs of bought / needed. */
		double coverage;
	}

	/** Which catalog this reads (version, hash, size); 0 without one. The pass cache is used under the same one. */
	long digest()
	{
		RecipeCatalog c = catalog.get();
		if (c == null)
		{
			return 0;
		}
		return (31L * c.getVersion() + java.util.Objects.hashCode(c.getHash())) * 1_000_003L + c.size();
	}

	public boolean isProduct(int itemId)
	{
		RecipeCatalog c = catalog.get();
		return c != null && (!c.producersOf(itemId).isEmpty() || c.potionOf(itemId).isPresent());
	}

	public boolean isRecipeItem(int itemId)
	{
		RecipeCatalog c = catalog.get();
		return c != null && (!c.producersOf(itemId).isEmpty() || !c.consumersOf(itemId).isEmpty() || c.potionOf(itemId).isPresent());
	}

	/** Items any recipe making {@code itemId} uses (other doses included), coins excluded. */
	public List<Integer> inputsOf(int itemId)
	{
		RecipeCatalog c = catalog.get();
		List<Integer> out = new ArrayList<>();
		if (c == null)
		{
			return out;
		}
		Optional<PotionDoses> p = c.potionOf(itemId);
		p.ifPresent(g -> g.getDoses().forEach(d -> {
			if (d.getId() != itemId && !out.contains(d.getId()))
			{
				out.add(d.getId());
			}
		}));
		for (CatalogRecipe r : c.producersOf(itemId))
		{
			for (RecipeComponent in : r.getInputs())
			{
				if (!in.isCoins() && !out.contains(in.getItemId()))
				{
					out.add(in.getItemId());
				}
			}
		}
		return out;
	}

	/**
	 * Products a guess could make from {@code itemId}: outputs of the recipes using it and the other doses of its
	 * potion. When the item's lots change, these products' guesses change too (review M20).
	 */
	public List<Integer> productsUsing(int itemId)
	{
		RecipeCatalog c = catalog.get();
		List<Integer> out = new ArrayList<>();
		if (c == null)
		{
			return out;
		}
		c.potionOf(itemId).ifPresent(g -> g.getDoses().forEach(d -> {
			if (d.getId() != itemId && !out.contains(d.getId()))
			{
				out.add(d.getId());
			}
		}));
		for (CatalogRecipe r : c.consumersOf(itemId))
		{
			for (RecipeComponent o : r.getOutputs())
			{
				if (!o.isCoins() && o.getItemId() != itemId && !out.contains(o.getItemId()))
				{
					out.add(o.getItemId());
				}
			}
		}
		return out;
	}

	/** The recipe that most likely made {@code qty} units of {@code itemId} sold at {@code atMs}, or null. */
	public Hit detect(int itemId, long qty, long atMs, Bought bought)
	{
		RecipeCatalog c = catalog.get();
		if (c == null || qty <= 0)
		{
			return null;
		}
		long from = atMs - Det.RECIPE_WINDOW;
		Optional<PotionDoses> potion = c.potionOf(itemId);
		if (potion.isPresent())
		{
			int dose = doseOf(potion.get(), itemId);
			long have = 0;
			int bestDose = 0;
			long bestUnits = 0;
			for (PotionDoses.Dose d : potion.get().getDoses())
			{
				if (d.getId() == itemId)
				{
					continue;
				}
				long u = bought.units(d.getId(), from, atMs) * d.getDose();
				have += u;
				if (u > bestUnits)
				{
					bestUnits = u;
					bestDose = d.getId();
				}
			}
			if (dose > 0 && have * 2 >= qty * dose)
			{
				CatalogRecipe r = decantRecipe(c, bestDose, itemId);
				if (r != null)
				{
					return new Hit(r, true, (double) have / (qty * dose));
				}
			}
		}
		Hit best = null;
		double bestA = 0;
		int bestN = 0;
		boolean bestFit = false;
		for (CatalogRecipe r : c.producersOf(itemId))
		{
			Qty outQ = r.outputQty(itemId);
			if (outQ == null || !outQ.isPositive())
			{
				continue;
			}
			double cov = Double.MAX_VALUE;
			int n = 0;
			for (RecipeComponent in : r.getInputs())
			{
				if (in.isCoins() || !in.getQty().isPositive())
				{
					continue;
				}
				n++;
				double need = in.getQty().toDouble() * qty / outQ.toDouble();
				cov = Math.min(cov, bought.units(in.getItemId(), from, atMs) / need);
			}
			if (n == 0 || cov < Det.RECIPE_MIN_COVERAGE)
			{
				continue;
			}
			// a whole batch must fit in the sale: a bigger batch leaves crafted units that would pair other sales
			boolean fit = template(r, itemId).getMakes() <= qty;
			// then best coverage: bought amounts closest to the amounts needed, then the most inputs
			double a = -Math.abs(Math.min(cov, 2) - 1);
			if (best == null || fit && !bestFit || fit == bestFit && (a > bestA || (a == bestA && n > bestN)))
			{
				best = new Hit(r, "decant".equals(r.getFamily()), cov);
				bestA = a;
				bestN = n;
				bestFit = fit;
			}
		}
		return best;
	}

	private static int doseOf(PotionDoses p, int itemId)
	{
		for (PotionDoses.Dose d : p.getDoses())
		{
			if (d.getId() == itemId)
			{
				return d.getDose();
			}
		}
		return 0;
	}

	/** The catalog's decant from one dose to another (every ordered dose pair is generated). */
	private static CatalogRecipe decantRecipe(RecipeCatalog c, int fromId, int toId)
	{
		CatalogRecipe fallback = null;
		for (CatalogRecipe r : c.producersOf(toId))
		{
			if (!"decant".equals(r.getFamily()))
			{
				continue;
			}
			boolean usesFrom = false;
			int others = 0;
			for (RecipeComponent in : r.getInputs())
			{
				if (in.isCoins())
				{
					continue;
				}
				if (in.getItemId() == fromId)
				{
					usesFrom = true;
				}
				else
				{
					others++;
				}
			}
			if (usesFrom && others == 0)
			{
				return r;
			}
			if (usesFrom && fallback == null)
			{
				fallback = r;
			}
		}
		return fallback;
	}

	/** {@link #template(CatalogRecipe, int, IntFunction)} splitting a multi-output batch's cost equally per unit. */
	public static Template template(CatalogRecipe r, int product)
	{
		return template(r, product, null);
	}

	/**
	 * One whole-unit batch of {@code r} for the engine's recipe decision (records.md §6.3): fractional amounts scaled to
	 * the smallest whole batch, coins in/out as other cost, by-products left out. When the recipe makes several main
	 * outputs (a set broken into its pieces, a dismantle's parts), the batch makes {@code product} and the other main
	 * outputs as co-products: craft lots of their own items, so a later sale of another piece is paid by its lot instead
	 * of another set (review M22). The batch cost is split by value ({@code unitValue}, when every output has one) or
	 * equally per unit.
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
		long div = max / com.flippingutilities.v2.model.RecipeNode.MAX_WEIGHT + 1;
		weight = Math.max(1, weight / div);
		List<CoProduct> out = new ArrayList<>();
		for (int i = 0; i < ws.length; i++)
		{
			out.add(new CoProduct((int) cos.get(i)[0], cos.get(i)[1], Math.max(1, ws[i] / div)));
		}
		return new Template(r.getId(), product, makes, Collections.unmodifiableList(comps), other, Collections.unmodifiableList(out),
			weight);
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
