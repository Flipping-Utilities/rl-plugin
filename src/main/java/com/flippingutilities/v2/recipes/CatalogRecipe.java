package com.flippingutilities.v2.recipes;

import com.google.gson.annotations.SerializedName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * A recipe template of the v2 model: N inputs to N outputs, exact fractional quantities, coins on either side,
 * by-product outputs, and a flexible flag for recipes whose ratio varies in game.
 *
 * <p>Ids (see docs/v2/recipes.md):
 * <ul>
 * <li>catalog: {@code r:<sorted input item ids>><sorted output item ids>}, ids joined with "." (e.g.
 * {@code r:1734.1745>1135}). Derived from the item sets, not the quantities, so a quantity fix keeps the id. A retired
 * id stays resolvable through the catalog's aliases.</li>
 * <li>custom (user) recipes: {@code c:<10 hex>}, assigned once and kept when the recipe is edited.</li>
 * </ul>
 * A ledger transaction records the recipe id and catalog version next to its actual legs; the recipe is only the
 * template the legs were proposed from, so editing or fixing a recipe never rewrites past transactions.
 */
public final class CatalogRecipe
{
	public static final String CUSTOM_PREFIX = "c:";
	public static final String CATALOG_PREFIX = "r:";
	/**
	 * Bounds of a usable recipe (review M23): a downloaded catalog is checked against them, so one bad recipe can't
	 * overflow the detectors or journal absurd stock. Far above anything the game has (bundled catalog: quantities up
	 * to 150,000 units and 1.5M coins, denominators up to 5, at most 6 components a side).
	 */
	public static final long MAX_UNITS = 1_000_000L;
	public static final long MAX_COINS = 10_000_000_000L;
	public static final long MAX_DENOMINATOR = 10_000L;
	/** Largest whole batch (the lcm of the denominators) and largest component amount in a whole batch. */
	public static final long MAX_MULTIPLIER = 1_000_000L;
	public static final int MAX_COMPONENTS = 32;
	public static final int MAX_ITEM_ID = 1 << 20;

	private String id;
	private String name;
	private String family;
	@SerializedName("in")
	private List<RecipeComponent> inputs;
	@SerializedName("out")
	private List<RecipeComponent> outputs;
	/** The ratio is typical, not fixed: the user may consume any positive amount of each component (#61). */
	private Boolean flexible;
	private String note;
	/** v1 recipe keys ("id:qty,...|id:qty") this recipe replaces, so v1 recipe flip groups keep resolving. */
	private List<String> legacy;

	/** For Gson. */
	CatalogRecipe()
	{
	}

	public CatalogRecipe(String id, String name, String family, List<RecipeComponent> inputs, List<RecipeComponent> outputs,
		boolean flexible, String note, List<String> legacy)
	{
		this.id = id;
		this.name = name;
		this.family = family;
		this.inputs = new ArrayList<>(inputs);
		this.outputs = new ArrayList<>(outputs);
		this.flexible = flexible ? Boolean.TRUE : null;
		this.note = note;
		this.legacy = legacy == null || legacy.isEmpty() ? null : new ArrayList<>(legacy);
	}

	/** A recipe on lists made for it (not copied): a big catalog makes these all the time. */
	static CatalogRecipe packed(String id, String name, String family, List<RecipeComponent> inputs, List<RecipeComponent> outputs,
		boolean flexible, String note, List<String> legacy)
	{
		CatalogRecipe r = new CatalogRecipe();
		r.id = id;
		r.name = name;
		r.family = family;
		r.inputs = inputs;
		r.outputs = outputs;
		r.flexible = flexible ? Boolean.TRUE : null;
		r.note = note;
		r.legacy = legacy;
		return r;
	}

	/** The catalog id the builder would give these item sets. */
	public static String catalogId(List<RecipeComponent> inputs, List<RecipeComponent> outputs)
	{
		return CATALOG_PREFIX + joinIds(inputs) + ">" + joinIds(outputs);
	}

	private static String joinIds(List<RecipeComponent> cs)
	{
		return cs.stream().map(RecipeComponent::getItemId).collect(Collectors.toCollection(TreeSet::new)).stream()
			.map(String::valueOf).collect(Collectors.joining("."));
	}

	public String getId()
	{
		return id;
	}

	public String getName()
	{
		return name;
	}

	public String getFamily()
	{
		return family;
	}

	public List<RecipeComponent> getInputs()
	{
		return inputs == null ? Collections.emptyList() : Collections.unmodifiableList(inputs);
	}

	public List<RecipeComponent> getOutputs()
	{
		return outputs == null ? Collections.emptyList() : Collections.unmodifiableList(outputs);
	}

	public boolean isFlexible()
	{
		return Boolean.TRUE.equals(flexible);
	}

	public String getNote()
	{
		return note;
	}

	public List<String> getLegacy()
	{
		return legacy == null ? Collections.emptyList() : Collections.unmodifiableList(legacy);
	}

	public boolean isCustom()
	{
		return id != null && id.startsWith(CUSTOM_PREFIX);
	}

	public Set<Integer> getItemIds()
	{
		Set<Integer> ids = new LinkedHashSet<>();
		getInputs().forEach(c -> ids.add(c.getItemId()));
		getOutputs().forEach(c -> ids.add(c.getItemId()));
		return ids;
	}

	public boolean isInput(int itemId)
	{
		return getInputs().stream().anyMatch(c -> c.getItemId() == itemId);
	}

	public boolean isOutput(int itemId)
	{
		return getOutputs().stream().anyMatch(c -> c.getItemId() == itemId);
	}

	/** Produced as a main (non by-product) output. */
	public boolean produces(int itemId)
	{
		return getOutputs().stream().anyMatch(c -> c.getItemId() == itemId && !c.isByproduct());
	}

	public Qty inputQty(int itemId)
	{
		return sum(getInputs(), itemId);
	}

	public Qty outputQty(int itemId)
	{
		return sum(getOutputs(), itemId);
	}

	private static Qty sum(List<RecipeComponent> cs, int itemId)
	{
		Qty q = null;
		for (RecipeComponent c : cs)
		{
			if (c.getItemId() == itemId)
			{
				q = q == null ? c.getQty() : q.plus(c.getQty());
			}
		}
		return q;
	}

	/** Coins paid per batch (0 when none). */
	public Qty coinsIn()
	{
		Qty q = inputQty(RecipeComponent.COINS);
		return q == null ? Qty.of(0) : q;
	}

	/** Coins received per batch (0 when none). */
	public Qty coinsOut()
	{
		Qty q = outputQty(RecipeComponent.COINS);
		return q == null ? Qty.of(0) : q;
	}

	public boolean isFractional()
	{
		return getInputs().stream().anyMatch(c -> !c.getQty().isInteger())
			|| getOutputs().stream().anyMatch(c -> !c.getQty().isInteger());
	}

	/** The smallest whole number of batches with integer amounts of everything (1 unless fractional). */
	public long integerMultiplier()
	{
		long m = 1;
		for (RecipeComponent c : getInputs())
		{
			m = Qty.lcm(m, c.getQty().den());
		}
		for (RecipeComponent c : getOutputs())
		{
			m = Qty.lcm(m, c.getQty().den());
		}
		return m;
	}

	/** This recipe with every quantity multiplied by {@code factor} (same id). */
	public CatalogRecipe scaled(Qty factor)
	{
		return new CatalogRecipe(id, name, family,
			getInputs().stream().map(c -> c.scaled(factor)).collect(Collectors.toList()),
			getOutputs().stream().map(c -> c.scaled(factor)).collect(Collectors.toList()),
			isFlexible(), note, legacy);
	}

	public CatalogRecipe withId(String newId)
	{
		return new CatalogRecipe(newId, name, family, getInputs(), getOutputs(), isFlexible(), note, legacy);
	}

	/** Problems that make this recipe unusable; empty when valid. */
	public List<String> problems()
	{
		List<String> p = new ArrayList<>();
		if (id == null || id.isEmpty())
		{
			p.add("missing id");
		}
		if (name == null || name.trim().isEmpty())
		{
			p.add(id + ": missing name");
		}
		if (getInputs().isEmpty() || getOutputs().isEmpty())
		{
			p.add(id + ": needs at least one input and one output");
		}
		for (RecipeComponent c : getInputs())
		{
			if (c.getQty() == null || !c.getQty().isPositive() || c.getItemId() < 0)
			{
				p.add(id + ": bad input " + c);
			}
			if (c.isByproduct())
			{
				p.add(id + ": input " + c.getItemId() + " marked as a by-product");
			}
		}
		for (RecipeComponent c : getOutputs())
		{
			if (c.getQty() == null || !c.getQty().isPositive() || c.getItemId() < 0)
			{
				p.add(id + ": bad output " + c);
			}
			if (isInput(c.getItemId()))
			{
				p.add(id + ": item " + c.getItemId() + " is both an input and an output");
			}
		}
		if (!getOutputs().isEmpty() && getOutputs().stream().allMatch(RecipeComponent::isByproduct))
		{
			p.add(id + ": only by-product outputs");
		}
		if (getInputs().size() > MAX_COMPONENTS || getOutputs().size() > MAX_COMPONENTS)
		{
			p.add(id + ": too many components");
		}
		List<RecipeComponent> all = new ArrayList<>(getInputs());
		all.addAll(getOutputs());
		long mult = 1;
		for (RecipeComponent c : all)
		{
			Qty q = c.getQty();
			if (c.getItemId() > MAX_ITEM_ID)
			{
				p.add(id + ": item id out of range " + c.getItemId());
			}
			if (q == null)
			{
				continue;
			}
			if (q.den() > MAX_DENOMINATOR || q.num() > (c.isCoins() ? MAX_COINS : MAX_UNITS))
			{
				p.add(id + ": amount out of bounds " + c);
				continue;
			}
			// the whole-batch multiplier, without overflow: denominators are bounded above
			mult = mult / Qty.gcd(mult, q.den()) * q.den();
			if (mult > MAX_MULTIPLIER)
			{
				p.add(id + ": no whole batch below " + MAX_MULTIPLIER + " units");
				return p;
			}
		}
		if (p.isEmpty())
		{
			for (RecipeComponent c : all)
			{
				if (!c.isCoins() && c.getQty().num() * (mult / c.getQty().den()) > MAX_MULTIPLIER)
				{
					p.add(id + ": a whole batch needs too many of item " + c.getItemId());
				}
			}
		}
		return p;
	}

	@Override
	public boolean equals(Object o)
	{
		if (!(o instanceof CatalogRecipe))
		{
			return false;
		}
		CatalogRecipe r = (CatalogRecipe) o;
		return Objects.equals(id, r.id) && Objects.equals(name, r.name) && Objects.equals(family, r.family)
			&& getInputs().equals(r.getInputs()) && getOutputs().equals(r.getOutputs()) && isFlexible() == r.isFlexible()
			&& Objects.equals(note, r.note);
	}

	@Override
	public int hashCode()
	{
		return Objects.hash(id, name, getInputs(), getOutputs());
	}

	@Override
	public String toString()
	{
		return id + " " + name + ": " + getInputs() + " -> " + getOutputs() + (isFlexible() ? " (flexible)" : "");
	}
}
