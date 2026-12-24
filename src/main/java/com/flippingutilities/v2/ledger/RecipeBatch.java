package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.RecipeNode;
import java.util.ArrayList;
import java.util.List;

/**
 * What one batch of a {@code recipe} decision makes and takes. The decision's tree has the amounts for the units it was made
 * for; a sale recorded in parts has a decision for some of the parts only, or one for each, so the engine has to know what a
 * single batch is ({@link RecipeMatcher}).
 */
public final class RecipeBatch
{
	/** Units of the product. */
	final long makes;
	final long otherCost;
	final List<RecipeNode> components;
	final List<RecipeNode.CoProduct> coProducts;
	final long weight;

	private RecipeBatch(long makes, long otherCost, List<RecipeNode> components, List<RecipeNode.CoProduct> coProducts, long weight)
	{
		this.makes = makes;
		this.otherCost = otherCost;
		this.components = components;
		this.coProducts = coProducts;
		this.weight = weight;
	}

	public long getMakes()
	{
		return makes;
	}

	/** Batches needed for so many units. */
	public long batches(long units)
	{
		return (units + makes - 1) / makes;
	}

	/**
	 * The batch of a decision made by {@link RecipeCatalog#decision}: its components by FIFO, amounts in lowest terms (a batch
	 * has no smaller whole one), so their greatest common divisor is the number of batches. Null for any other recipe: one with
	 * lots the player picked, one made of other recipes, or one that makes more than its sale needs.
	 */
	public static RecipeBatch of(DecisionRecord d)
	{
		RecipeNode t = d.getTree();
		if (d.getOp() != DecisionOp.RECIPE || t == null || !d.getRefs().isEmpty() || !t.getLegs().isEmpty() || t.getChildren().isEmpty()
			|| d.getFrom() == null || d.getTo() == null || t.getQty() != d.getTo() - d.getFrom() || t.getQty() <= 0)
		{
			return null;
		}
		long n = gcd(t.batch(), Math.abs(t.getOtherCost()));
		for (RecipeNode c : t.getChildren())
		{
			if (!c.getLegs().isEmpty() || !c.getChildren().isEmpty() || !c.getCoProducts().isEmpty() || c.getOtherCost() != 0
				|| c.batch() != c.getQty() || c.getQty() <= 0)
			{
				return null;
			}
			n = gcd(n, c.getQty());
		}
		for (RecipeNode.CoProduct co : t.getCoProducts())
		{
			n = gcd(n, co.getQty());
		}
		List<RecipeNode> components = new ArrayList<>();
		for (RecipeNode c : t.getChildren())
		{
			components.add(c.toBuilder().qty(c.getQty() / n).produced(0).build());
		}
		List<RecipeNode.CoProduct> cos = new ArrayList<>();
		for (RecipeNode.CoProduct co : t.getCoProducts())
		{
			cos.add(new RecipeNode.CoProduct(co.getItemId(), co.getQty() / n, co.getLot(), co.getWeight()));
		}
		RecipeBatch out = new RecipeBatch(t.batch() / n, t.getOtherCost() / n, components, cos, t.getWeight());
		return out.batches(t.getQty()) == n ? out : null;
	}

	private static long gcd(long a, long b)
	{
		while (b != 0)
		{
			long r = a % b;
			a = b;
			b = r;
		}
		return a;
	}
}
