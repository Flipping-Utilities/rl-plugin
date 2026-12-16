package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecipeNode;
import java.util.List;
import java.util.Optional;
import lombok.Value;

/**
 * Seam to W8's recipe catalog: the engine never reads recipe definitions itself, it only applies {@code recipe}
 * decisions carrying a {@link RecipeNode} tree (records.md §6.3). W8 implements this interface over its catalog
 * (catalog and custom recipes, fractional quantities, by-products); {@link #decision} turns one template into the
 * decision for a sale of its product.
 */
public interface RecipeCatalog
{
	/** A recipe by id ({@code r:…} catalog, {@code c:…} custom), or empty when unknown. */
	Optional<Template> recipe(String recipeId);

	/**
	 * One batch of a recipe in whole units: {@code makes} units of the product from {@code components} (each a whole
	 * number of units per batch) plus {@code otherCost} gp per batch (negative when the recipe pays coins out).
	 * Fractional catalog quantities are scaled by W8 to the smallest whole batch; by-products are separate recipes.
	 */
	@Value
	class Template
	{
		String id;
		int productItemId;
		long makes;
		List<Component> components;
		long otherCost;
		/** Other items one batch makes (a set's other pieces), each with its weight in the batch cost (review M22). */
		List<CoProduct> coProducts;
		/** Weight of the {@code makes} product units in the batch cost (used only with co-products). */
		long weight;

		public Template(String id, int productItemId, long makes, List<Component> components, long otherCost)
		{
			this(id, productItemId, makes, components, otherCost, java.util.Collections.emptyList(), 0);
		}

		public Template(String id, int productItemId, long makes, List<Component> components, long otherCost,
			List<CoProduct> coProducts, long weight)
		{
			this.id = id;
			this.productItemId = productItemId;
			this.makes = makes;
			this.components = components;
			this.otherCost = otherCost;
			this.coProducts = coProducts;
			this.weight = weight;
		}
	}

	@Value
	class CoProduct
	{
		int itemId;
		/** Units per batch. */
		long qty;
		long weight;
	}

	@Value
	class Component
	{
		int itemId;
		long qty;
	}

	/**
	 * The {@code recipe} decision for units {@code [from, to)} of a product sale: one FIFO node per component (each
	 * takes the units it needs from its item's lots, causal to the sale), batches rounded up with the extra product
	 * units left as a craft lot. Explicit lot picks and nested recipes are built by the caller on the tree directly.
	 */
	static DecisionRecord decision(String id, String account, Template t, String saleRef, long from, long to, long madeAt)
	{
		long units = to - from;
		long batches = (units + t.getMakes() - 1) / t.getMakes();
		long made = Math.multiplyExact(batches, t.getMakes());
		RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(t.getProductItemId()).qty(units);
		if (made != units || t.getOtherCost() != 0 || !t.getCoProducts().isEmpty())
		{
			// the product is a batch of its own: its components are children, the extra units a leftover lot, the other
			// items it makes craft lots of their own items (review M22)
			RecipeNode.RecipeNodeBuilder batch = RecipeNode.builder().itemId(t.getProductItemId()).qty(units)
				.produced(made).otherCost(Math.multiplyExact(batches, t.getOtherCost()));
			if (made != units)
			{
				batch.leftover("m:" + id + ".lo");
			}
			if (!t.getCoProducts().isEmpty())
			{
				batch.weight(t.getWeight());
				int i = 0;
				for (CoProduct co : t.getCoProducts())
				{
					batch.coProduct(new RecipeNode.CoProduct(co.getItemId(), Math.multiplyExact(co.getQty(), batches),
						"m:" + id + ".co" + i++, co.getWeight()));
				}
			}
			for (Component c : t.getComponents())
			{
				batch.child(RecipeNode.builder().itemId(c.getItemId()).qty(Math.multiplyExact(c.getQty(), batches)).build());
			}
			return base(id, account, saleRef, from, to, madeAt).tree(batch.build()).build();
		}
		for (Component c : t.getComponents())
		{
			root.child(RecipeNode.builder().itemId(c.getItemId()).qty(Math.multiplyExact(c.getQty(), batches)).build());
		}
		return base(id, account, saleRef, from, to, madeAt).tree(root.build()).build();
	}

	static DecisionRecord.DecisionRecordBuilder base(String id, String account, String saleRef, long from, long to, long madeAt)
	{
		return DecisionRecord.builder().id(id).account(account).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref(saleRef)
			.from(from).to(to).pinned(true).madeAt(madeAt).origin(Origin.USER);
	}
}
