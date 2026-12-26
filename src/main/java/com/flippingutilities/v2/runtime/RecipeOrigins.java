package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.KeptRecipe;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Which recipe flip of 1.x a choice of "The 2.0 way" stands for. The choice has its orders, but not when 1.x made it, nor the id its result
 * has in "As 1.x showed it". Made again there without those it would get another id, and count beside the result that osrs.cloud still has.
 */
final class RecipeOrigins
{
	/** One that choices can stand for. */
	private static final class Flip
	{
		final KeptRecipe flip;
		/** Units of its sales that no choice stands for yet. */
		final Map<String, Long> left = new HashMap<>();
		final Set<String> bought = new HashSet<>();
		/** Its result on osrs.cloud, or null. */
		final TransactionRecord there;
		/** One of its choices has the id that is made of it: another one that only has the same orders isn't its. */
		boolean known;

		Flip(KeptRecipe flip, TransactionRecord there, Map<String, String> ids)
		{
			this.flip = flip;
			this.there = there;
			flip.getSold().values().forEach(sales -> sales.forEach((id, n) -> left.merge(ids.getOrDefault(id, id), n, Long::sum)));
			flip.getBought().values().forEach(orders -> orders.keySet().forEach(id -> bought.add(ids.getOrDefault(id, id))));
		}
	}

	private final String account;
	private final Map<String, String> ids;
	private final List<Flip> flips = new ArrayList<>();
	private final Map<String, KeptRecipe> byChoice = new HashMap<>();

	/**
	 * @param before of an earlier rebuild
	 * @param there  those whose result osrs.cloud has, with that
	 * @param ids    those that change with this rebuild: osrs.cloud has the new ones
	 */
	RecipeOrigins(String account, Collection<KeptRecipe> before, Map<KeptRecipe, TransactionRecord> there, Map<String, String> ids)
	{
		Map<String, TransactionRecord> known = new HashMap<>();
		there.forEach((k, x) -> known.put(result(k), x));
		this.account = account;
		this.ids = ids;
		Set<String> results = new HashSet<>();
		for (KeptRecipe k : before)
		{
			KeptRecipe flip = k.getOf() != null ? k.getOf() : k.getChoice() == null ? k : null;
			if (k.getChoice() != null && k.getOf() != null)
			{
				byChoice.put(((DecisionRecord) k.getChoice().getRecord()).getId(), k.getOf());
			}
			if (flip != null && results.add(result(flip)))
			{
				flips.add(new Flip(flip, known.get(result(flip)), ids));
			}
		}
		there.keySet().stream().filter(k -> results.add(result(k))).forEach(k -> flips.add(new Flip(k, known.get(result(k)), ids)));
	}

	/**
	 * The same, each choice with the flip it stands for where that is known.
	 *
	 * @param changed the choices the player changed or took apart: theirs isn't another one's
	 */
	List<KeptRecipe> of(List<KeptRecipe> found, Collection<DecisionRecord> changed)
	{
		changed.forEach(this::byId);
		Map<KeptRecipe, Flip> of = new HashMap<>();
		List<KeptRecipe> rest = new ArrayList<>();
		for (KeptRecipe k : found)
		{
			Flip f = k.getChoice() == null || k.getOf() != null ? null : byId((DecisionRecord) k.getChoice().getRecord());
			if (f != null)
			{
				of.put(k, f);
			}
			else if (k.getChoice() != null && k.getOf() == null)
			{
				rest.add(k);
			}
		}
		for (KeptRecipe k : rest)
		{
			DecisionRecord d = (DecisionRecord) k.getChoice().getRecord();
			flips.stream().filter(f -> !f.known && f.there != null && sameOrders(d, f) && sameUnits(d, f.there)).findFirst().ifPresent(f ->
			{
				of.put(k, f);
				use(d, f);
			});
		}
		List<KeptRecipe> out = new ArrayList<>();
		found.forEach(k -> out.add(of.containsKey(k) ? k.withOf(of.get(k).flip) : k));
		return out;
	}

	private Flip byId(DecisionRecord d)
	{
		KeptRecipe named = byChoice.get(d.getId());
		for (Flip f : flips)
		{
			if (named != null ? f.flip.getResult().equals(named.getResult()) : MigrationBuild.isChoiceOf(account, f.flip, d))
			{
				f.known = true;
				use(d, f);
				return f;
			}
		}
		return null;
	}

	private void use(DecisionRecord d, Flip f)
	{
		f.left.merge(orderOf(d.getRef()), -d.getTree().getQty(), Long::sum);
	}

	private boolean sameOrders(DecisionRecord d, Flip f)
	{
		return f.left.getOrDefault(orderOf(d.getRef()), 0L) >= d.getTree().getQty()
			&& d.getRefs().stream().filter(Refs::isFill).allMatch(ref -> f.bought.contains(orderOf(ref)))
			&& d.getTree().getChildren().stream().allMatch(n -> f.flip.getBought().containsKey(n.getItemId()))
			&& d.getTree().getCoProducts().stream().allMatch(c -> f.flip.getSold().containsKey(c.getItemId()));
	}

	/**
	 * The result has one of the units of the sale that the choice is for, unless it was moved to others. A flip that 1.x made after the upgrade
	 * is a choice in every way, and can have the same orders as one from before: its units are the next ones.
	 */
	private boolean sameUnits(DecisionRecord d, TransactionRecord x)
	{
		return !x.getId().equals(TradeEdits.ownId(x)) || x.getOutputs().stream().noneMatch(l -> onTheSale(d, l))
			|| x.getOutputs().stream().anyMatch(l -> onTheSale(d, l) && l.getFrom() < d.getTo() && d.getFrom() < l.getTo());
	}

	private boolean onTheSale(DecisionRecord d, Leg l)
	{
		return Refs.isFill(l.getRef()) && orderOf(l.getRef()).equals(orderOf(d.getRef())) && Refs.seq(l.getRef()) == Refs.seq(d.getRef());
	}

	private String orderOf(String ref)
	{
		String id = Refs.isFill(ref) ? Refs.id(ref) : ref;
		return ids.getOrDefault(id, id);
	}

	/** Without the suffix a result gets when it moves to other units. */
	private static String result(KeptRecipe k)
	{
		return TradeEdits.ownId(k.getResult());
	}

	/** Those that are there as a whole, by their result. */
	private static Set<String> wholes(List<KeptRecipe> found)
	{
		return found.stream().filter(k -> k.getChoice() == null).map(RecipeOrigins::result).collect(Collectors.toSet());
	}

	/** As "The 2.0 way" counts them: a flip goes on with its choices, not as itself too. (One that has a choice less was changed there.) */
	static List<KeptRecipe> parts(List<KeptRecipe> found)
	{
		Set<String> of = found.stream().filter(k -> k.getOf() != null).map(k -> result(k.getOf())).collect(Collectors.toSet());
		return found.stream().filter(k -> k.getChoice() != null || !of.contains(result(k))).collect(Collectors.toList());
	}

	/**
	 * As "As 1.x showed it" counts them: the choices of one flip are that flip, with its own result, once. One that has only a part of its choices
	 * left is what they say, unless osrs.cloud has the result of the whole: that counts then.
	 *
	 * @param there ids of the results osrs.cloud has
	 */
	static List<KeptRecipe> whole(List<KeptRecipe> found, Set<String> there)
	{
		Set<String> wholes = wholes(found);
		Map<String, List<KeptRecipe>> parts = new HashMap<>();
		found.stream().filter(k -> k.getOf() != null).forEach(k -> parts.computeIfAbsent(result(k.getOf()), r -> new ArrayList<>()).add(k));
		List<KeptRecipe> out = new ArrayList<>();
		for (KeptRecipe k : found)
		{
			if (k.getOf() == null)
			{
				out.add(k);
				continue;
			}
			String of = result(k.getOf());
			List<KeptRecipe> all = parts.get(of);
			if (wholes.contains(of))
			{
				continue;
			}
			if (!covers(all))
			{
				if (!there.contains(of))
				{
					out.add(k.withOf(null));
				}
			}
			else if (all.get(0) == k)
			{
				out.add(k.getOf());
			}
		}
		return out;
	}

	private static boolean covers(List<KeptRecipe> parts)
	{
		Map<String, Long> sold = new HashMap<>();
		boolean several = false;
		for (KeptRecipe k : parts)
		{
			DecisionRecord d = (DecisionRecord) k.getChoice().getRecord();
			sold.merge(Refs.id(d.getRef()), d.getTree().getQty(), Long::sum);
			several |= !d.getTree().getCoProducts().isEmpty();
		}
		Map<String, Long> of = new HashMap<>();
		parts.get(0).getOf().getSold().values().forEach(sales -> sales.forEach((id, n) -> of.merge(id, n, Long::sum)));
		if (several)
		{
			// (one that made several items has a choice for one of them only)
			of.keySet().retainAll(sold.keySet());
		}
		return of.equals(sold);
	}
}
