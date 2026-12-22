package com.flippingutilities.v2.recipes;

import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.reflect.TypeToken;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Bridges the v2 recipe model and the v1 {@link Recipe} (integer quantities) still used by the recipe flip screens
 * and the v1 files: v2 → v1 views (fractional recipes scaled to whole numbers) and the migration of v1 custom recipes.
 */
public final class V1Recipes
{
	private static final SecureRandom RANDOM = new SecureRandom();

	private V1Recipes()
	{
	}

	/**
	 * The v1 view of a v2 recipe: fractional quantities are multiplied up to whole numbers (thread 0.2 per body →
	 * 15 leather + 1 thread → 5 bodies). Returns null when a quantity doesn't fit an int.
	 */
	public static Recipe toV1(CatalogRecipe r)
	{
		long m = r.integerMultiplier();
		List<RecipeItem> ins = new ArrayList<>();
		List<RecipeItem> outs = new ArrayList<>();
		try
		{
			for (RecipeComponent c : r.getInputs())
			{
				ins.add(new RecipeItem(c.getItemId(), Math.toIntExact(c.getQty().times(m).num())));
			}
			for (RecipeComponent c : r.getOutputs())
			{
				outs.add(new RecipeItem(c.getItemId(), Math.toIntExact(c.getQty().times(m).num())));
			}
		}
		catch (ArithmeticException e)
		{
			return null;
		}
		return new Recipe(ins, outs, r.getName(), r);
	}

	/** v1 RecipeHandler.createRecipeKey: "inputId:qty,...|outputId:qty,..." sorted by id then quantity. */
	public static String key(Recipe r)
	{
		return part(r.getInputs()) + "|" + part(r.getOutputs());
	}

	private static String part(List<RecipeItem> items)
	{
		return items.stream()
			.sorted(Comparator.comparingInt(RecipeItem::getId).thenComparingInt(RecipeItem::getQuantity))
			.map(i -> i.getId() + ":" + i.getQuantity())
			.collect(Collectors.joining(","));
	}

	/**
	 * A v1 custom recipe as a v2 custom recipe. The id is derived from the v1 recipe, so two PCs migrating the same file
	 * get the same id. Returns null for a v1 recipe the v2 model can't hold (no inputs/outputs, quantity < 1, an
	 * item on both sides).
	 */
	public static CatalogRecipe fromV1(Recipe r)
	{
		if (r == null || r.getInputs() == null || r.getOutputs() == null)
		{
			return null;
		}
		List<RecipeComponent> ins = new ArrayList<>();
		List<RecipeComponent> outs = new ArrayList<>();
		for (RecipeItem i : r.getInputs())
		{
			ins.add(RecipeComponent.of(i.getId(), i.getQuantity()));
		}
		for (RecipeItem i : r.getOutputs())
		{
			outs.add(RecipeComponent.of(i.getId(), i.getQuantity()));
		}
		String name = r.getName() == null || r.getName().trim().isEmpty() ? "Custom recipe" : r.getName();
		CatalogRecipe v2 = new CatalogRecipe(CatalogRecipe.CUSTOM_PREFIX + hash(key(r) + "#" + name), name, "custom",
			ins, outs, false, null, null);
		return v2.problems().isEmpty() ? v2 : null;
	}

	/**
	 * The custom recipes to use after loading: the stored v2 list, plus v1 recipes not in it (all of them on the first
	 * 2.0 run; afterwards only recipes added by a 1.x install since, which still writes only the v1 list).
	 */
	public static List<CatalogRecipe> migrate(List<Recipe> v1, List<CatalogRecipe> v2)
	{
		List<CatalogRecipe> out = new ArrayList<>();
		Set<String> ids = new HashSet<>();
		Set<String> keys = new HashSet<>();
		if (v2 != null)
		{
			for (CatalogRecipe r : v2)
			{
				if (r != null && r.problems().isEmpty() && ids.add(r.getId()))
				{
					out.add(r);
					Recipe view = toV1(r);
					if (view != null)
					{
						keys.add(key(view) + "#" + r.getName());
					}
				}
			}
		}
		if (v1 != null)
		{
			for (Recipe r : v1)
			{
				if (r == null || r.getInputs() == null || r.getOutputs() == null || keys.contains(key(r) + "#" + r.getName()))
				{
					continue;
				}
				CatalogRecipe m = fromV1(r);
				if (m != null && ids.add(m.getId()))
				{
					out.add(m);
				}
			}
		}
		return out;
	}

	/** The v1 list written beside the v2 list so a 1.x install still sees every custom recipe. */
	public static List<Recipe> v1Mirror(List<CatalogRecipe> v2)
	{
		List<Recipe> out = new ArrayList<>();
		for (CatalogRecipe r : v2)
		{
			Recipe view = toV1(r);
			if (view != null)
			{
				out.add(new Recipe(view.getInputs(), view.getOutputs(), view.getName()));
			}
		}
		return out;
	}

	/**
	 * {@link #migrate} over the v1 list as stored in {@code accountwide.json} ({@code localRecipes}; null or a list that
	 * doesn't parse counts as empty). For {@link RecipeService}, which never handles the 1.x types itself.
	 */
	public static List<CatalogRecipe> migrate(JsonElement v1, List<CatalogRecipe> v2, Gson gson)
	{
		List<Recipe> list = null;
		if (v1 != null && !v1.isJsonNull())
		{
			try
			{
				list = gson.fromJson(v1, new TypeToken<List<Recipe>>()
				{
				}.getType());
			}
			catch (JsonParseException | IllegalStateException e)
			{
				list = null;
			}
		}
		return migrate(list, v2);
	}

	/** {@link #v1Mirror} as the JSON 1.x reads from {@code accountwide.json}'s {@code localRecipes}. */
	public static JsonElement v1MirrorJson(List<CatalogRecipe> v2, Gson gson)
	{
		return gson.toJsonTree(v1Mirror(v2), new TypeToken<List<Recipe>>()
		{
		}.getType());
	}

	public static String newCustomId()
	{
		byte[] b = new byte[5];
		RANDOM.nextBytes(b);
		return CatalogRecipe.CUSTOM_PREFIX + hex(b);
	}

	private static String hash(String s)
	{
		try
		{
			byte[] d = MessageDigest.getInstance("SHA-1").digest(s.getBytes(StandardCharsets.UTF_8));
			byte[] b = new byte[5];
			System.arraycopy(d, 0, b, 0, 5);
			return hex(b);
		}
		catch (NoSuchAlgorithmException e)
		{
			throw new IllegalStateException(e);
		}
	}

	private static String hex(byte[] b)
	{
		StringBuilder sb = new StringBuilder();
		for (byte x : b)
		{
			sb.append(String.format("%02x", x));
		}
		return sb.toString();
	}
}
