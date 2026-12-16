package com.flippingutilities.v2.recipes;

import com.google.gson.annotations.SerializedName;

import java.util.Objects;

/**
 * One input or output of a {@link CatalogRecipe}. Coins are item 995 like any other component: coins as an input are a
 * fee (tanning, Abbot Langley), coins as an output are proceeds (alching, #80).
 */
public final class RecipeComponent
{
	public static final int COINS = 995;

	@SerializedName("id")
	private int itemId;
	@SerializedName("q")
	private Qty qty;
	/**
	 * Outputs only: a by-product whose amount varies or that is often not kept (fish offcuts, roe, yellow fin, #70).
	 * It may be consumed in any amount, including none.
	 */
	@SerializedName("byproduct")
	private Boolean byproduct;

	/** For Gson. */
	RecipeComponent()
	{
	}

	public RecipeComponent(int itemId, Qty qty, boolean byproduct)
	{
		this.itemId = itemId;
		this.qty = qty;
		this.byproduct = byproduct ? Boolean.TRUE : null;
	}

	public static RecipeComponent of(int itemId, long qty)
	{
		return new RecipeComponent(itemId, Qty.of(qty), false);
	}

	public static RecipeComponent of(int itemId, Qty qty)
	{
		return new RecipeComponent(itemId, qty, false);
	}

	public static RecipeComponent byproduct(int itemId, Qty qty)
	{
		return new RecipeComponent(itemId, qty, true);
	}

	public int getItemId()
	{
		return itemId;
	}

	public Qty getQty()
	{
		return qty;
	}

	public boolean isByproduct()
	{
		return Boolean.TRUE.equals(byproduct);
	}

	public boolean isCoins()
	{
		return itemId == COINS;
	}

	RecipeComponent scaled(Qty factor)
	{
		return new RecipeComponent(itemId, qty.times(factor), isByproduct());
	}

	@Override
	public boolean equals(Object o)
	{
		if (!(o instanceof RecipeComponent))
		{
			return false;
		}
		RecipeComponent c = (RecipeComponent) o;
		return c.itemId == itemId && Objects.equals(c.qty, qty) && c.isByproduct() == isByproduct();
	}

	@Override
	public int hashCode()
	{
		return Objects.hash(itemId, qty, isByproduct());
	}

	@Override
	public String toString()
	{
		return qty + "x" + itemId + (isByproduct() ? "?" : "");
	}
}
