package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlip;
import com.flippingutilities.model.RecipeFlipGroup;
import com.flippingutilities.v2.storage.v1.V1Source;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.google.gson.Gson;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.LongStream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * What the 1.x Stats header showed for "All" (the number migration previews quote as "v1"), computed exactly like
 * the released plugin (Plugin Hub pin 56660b28 = 7cf3c31, unchanged on master):
 * <pre>
 *   per item:   offers = the item's history with recipe-consumed units removed (partial-offer adjusted view)
 *               N = min(units bought, units sold)
 *               profit = value of the first N sold units − value of the first N bought units (list order, post-tax
 *                        sell price, whole-gp v1 prices)
 *   + per recipe flip: Σ consumed sell units × post-tax price − Σ consumed buy units × price − coin cost
 * </pre>
 * See docs/v2/w3-migration.md §1 for why the PoC harnesses disagreed (65.5B vs 20.5B on Novitas: one skipped the
 * recipe adjustment, the other the recipe flips; the header is 25.54B).
 * <p>
 * The same walk yields the per-sale {@link Slice}s that hybrid migration freezes as legacy transactions: summing
 * their profits gives back the item part of the header exactly.
 */
@Slf4j
public final class V1Baseline
{
	/** Units [from, to) of one v1 offer. */
	@Value
	public static class Part
	{
		String uuid;
		long from;
		long to;
		/** Per-unit price used by the header: post-tax for sells. */
		long unitPrice;
		/** Per-unit pre-tax price. */
		long preTaxPrice;
		long time;
	}

	/** One sell offer's matched units and the buy units the header paired them with (in list order). */
	@Value
	public static class Slice
	{
		int itemId;
		Part sale;
		List<Part> buys;

		public long cost()
		{
			long c = 0;
			for (Part b : buys)
			{
				c += (b.to - b.from) * b.unitPrice;
			}
			return c;
		}

		public long proceedsAfterTax()
		{
			return (sale.to - sale.from) * sale.unitPrice;
		}

		public long proceeds()
		{
			return (sale.to - sale.from) * sale.preTaxPrice;
		}

		public long profit()
		{
			return proceedsAfterTax() - cost();
		}
	}

	/** One recipe flip as the header counted it. */
	@Value
	public static class RecipeSlice
	{
		/** Its place among the recipe flips of its file. */
		int index;
		long time;
		long coinCost;
		/** item id → consumed parts (sells for outputs, buys for inputs). */
		Map<Integer, List<Part>> outputs;
		Map<Integer, List<Part>> inputs;
		long profit;
		long tax;
		/** Of the account's journal: the file hasn't got it any more. Null: it has. */
		KeptRecipe kept;
	}

	@Value
	public static class Result
	{
		long allTime;
		long itemsProfit;
		long recipeProfit;
		/** Distinct v1 orders (compressed offer events), the wizard threshold's "orders". */
		int orders;
		Map<Integer, Long> byItem;
		List<Slice> slices;
		List<RecipeSlice> recipes;
		/** Recipe-consumed units per offer uuid (they come first in the offer, by convention). */
		Map<String, Long> consumed;
		/** Per item, the bought units the header never paired with a sale ("items v1 thinks you never sold"). */
		Map<Integer, List<Part>> unsold;

		public long unsoldQty(int itemId)
		{
			long q = 0;
			for (Part p : unsold.getOrDefault(itemId, Collections.emptyList()))
			{
				q += p.to - p.from;
			}
			return q;
		}
	}

	/** Up to when: everything the file has. */
	static final long ALL = Long.MAX_VALUE;

	private V1Baseline()
	{
	}

	/** Reads a v1 file through the client's Gson and completes it the way 1.x does for these numbers. */
	public static AccountData load(Filepath file, Gson gson) throws IOException
	{
		return load(new V1Source(file.getFileName(), file), gson, Collections.emptyMap());
	}

	/** With the account's own file when it took this one over ({@link V1Source#getOwn}). */
	static AccountData load(V1Source source, Gson gson, Map<String, MigrationBuild.Then> then) throws IOException
	{
		if (source.getOwn() == null)
		{
			return loadOne(source, gson);
		}
		Both both = new Both(loadOne(source.getOwn(), gson), loadOne(source, gson), then);
		hydrate(both);
		return both;
	}

	/**
	 * Two files of one account. 1.x saw each by itself, so an item that is in both has a list from each, and what they made adds up. Only
	 * where both have the same offer (the player copied the file, or the order ran during the rename) they are one list, with that offer
	 * once. The own file comes first: what was made of it before stays as it was.
	 */
	private static final class Both extends AccountData
	{
		/** How many of the recipe flip groups are the own file's. */
		private final int ownGroups;
		/** What the header showed of the other file alone. */
		private final long claimedAllTime;
		/** For a recipe flip of the other file: how many before it were in the own one too, and aren't here twice. */
		private final Map<RecipeFlip, Integer> skipped = new java.util.IdentityHashMap<>();
		/** Orders that came too late for the own file's results ({@link MigrationBuild.Then#NOT_YET}), but that the other file had. */
		private final java.util.Set<String> hadThem = new java.util.HashSet<>();

		Both(AccountData own, AccountData claimed, Map<String, MigrationBuild.Then> then)
		{
			claimed.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().stream().map(OfferEvent::getUuid)
				.filter(id -> then.get(id) == MigrationBuild.Then.NOT_YET).forEach(hadThem::add));
			own.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().removeIf(o -> hadThem.contains(o.getUuid())));
			claimedAllTime = compute(claimed).getAllTime();
			setSessionStartTime(own.getSessionStartTime());
			setAccumulatedSessionTimeMillis(own.getAccumulatedSessionTimeMillis());
			List<FlippingItem> items = new ArrayList<>(own.getTrades());
			Map<Integer, FlippingItem> byId = new HashMap<>();
			items.forEach(i -> byId.putIfAbsent(i.getItemId(), i));
			for (FlippingItem i : claimed.getTrades())
			{
				FlippingItem o = byId.get(i.getItemId());
				if (o == null || !join(o.getHistory().getCompressedOfferEvents(), i.getHistory().getCompressedOfferEvents()))
				{
					items.add(i);
				}
			}
			setTrades(items);
			List<RecipeFlipGroup> groups = new ArrayList<>(groups(own));
			ownGroups = groups.size();
			java.util.Set<String> known = new java.util.HashSet<>();
			groups.forEach(g -> g.getRecipeFlips().forEach(f -> known.add(text(f))));
			int n = 0;
			for (RecipeFlipGroup g : groups(claimed))
			{
				List<RecipeFlip> more = new ArrayList<>();
				for (RecipeFlip f : g.getRecipeFlips())
				{
					if (known.contains(text(f)))
					{
						n++;
						continue;
					}
					more.add(f);
					skipped.put(f, n);
				}
				groups.add(new RecipeFlipGroup(g.getRecipeKey(), more));
			}
			setRecipeFlipGroups(groups);
		}

		/** False: the two have no offer in common. */
		private static boolean join(List<OfferEvent> own, List<OfferEvent> claimed)
		{
			Map<String, Integer> at = new HashMap<>();
			for (int i = 0; i < own.size(); i++)
			{
				at.put(own.get(i).getUuid(), i);
			}
			if (claimed.stream().noneMatch(o -> at.containsKey(o.getUuid())))
			{
				return false;
			}
			for (OfferEvent o : claimed)
			{
				Integer i = at.get(o.getUuid());
				if (i == null)
				{
					own.add(o);
				}
				else if (o.getCurrentQuantityInTrade() > own.get(i).getCurrentQuantityInTrade())
				{
					own.set(i, o);
				}
			}
			return true;
		}

		private static String text(RecipeFlip f)
		{
			StringBuilder b = new StringBuilder().append(f.getTimeOfCreation()).append('|').append(f.getCoinCost());
			for (Map<Integer, Map<String, PartialOffer>> side : java.util.Arrays.asList(f.getOutputs(), f.getInputs()))
			{
				List<String> parts = new ArrayList<>();
				side.values().forEach(m -> m.values().forEach(p -> parts.add(p.getOfferUuid() + "x" + p.amountConsumed)));
				Collections.sort(parts);
				b.append('|').append(parts);
			}
			return b.toString();
		}
	}

	/** What 1.x showed of a file the account took over, when it is one of two; else null. */
	static Long claimedAllTime(AccountData data)
	{
		return data instanceof Both ? ((Both) data).claimedAllTime : null;
	}

	private static AccountData loadOne(V1Source source, Gson gson) throws IOException
	{
		AccountData data;
		try (Reader r = new BufferedReader(new InputStreamReader(source.open(), StandardCharsets.UTF_8)))
		{
			data = gson.fromJson(r, AccountData.class);
		}
		if (data == null)
		{
			throw new IOException("v1 file " + source.getName() + " is empty");
		}
		if (!V1Sync.nameTheNameless(data, source))
		{
			log.warn("{} reads differently twice: what 1.x made of offers without an id isn't tied to their trades", source.getName());
		}
		leaveOut(data, source.getLeftOut());
		V1Sync.renameAliases(data, source.getOrderIds());
		hydrate(data);
		return data;
	}

	/** Without the orders that aren't this account's, and the recipe flips that used one. */
	private static void leaveOut(AccountData data, java.util.Set<String> ids)
	{
		if (ids.isEmpty())
		{
			return;
		}
		for (FlippingItem item : data.getTrades())
		{
			item.getHistory().getCompressedOfferEvents().removeIf(o -> ids.contains(o.getUuid()));
		}
		for (RecipeFlipGroup g : data.getRecipeFlipGroups())
		{
			g.getRecipeFlips().removeIf(f -> f.getPartialOffers().stream().anyMatch(p -> ids.contains(p.getOfferUuid())));
		}
	}

	/** When the first offer of the file was, epoch ms; 0 when it has none. */
	static long since(AccountData data)
	{
		return times(data).min().orElse(0);
	}

	/** When its last one was, 0 when it has none. */
	static long until(AccountData data)
	{
		return times(data).max().orElse(0);
	}

	private static LongStream times(AccountData data)
	{
		return data.getTrades().stream().flatMap(i -> i.getHistory().getCompressedOfferEvents().stream())
			.filter(o -> o.getTime() != null).mapToLong(o -> o.getTime().toEpochMilli()).filter(t -> t > 0);
	}

	static void hydrate(AccountData data)
	{
		Map<String, OfferEvent> byUuid = new HashMap<>();
		for (FlippingItem item : data.getTrades())
		{
			item.addMissingIds();
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				byUuid.put(o.getUuid(), o);
			}
		}
		for (RecipeFlipGroup g : data.getRecipeFlipGroups())
		{
			for (PartialOffer po : g.getPartialOffers())
			{
				po.hydrateOffer(byUuid);
			}
		}
	}

	public static Result compute(AccountData data)
	{
		return compute(data, ALL, Collections.emptyMap());
	}

	/**
	 * What the header showed at {@code until}: without the offers and recipe flips from then on, without what the file only got later ({@link
	 * MigrationBuild.Then#NOT_YET}), and without the recipe flips of an order that was removed from the file and deleted here. 1.x keeps only an order's last snapshot, so one that went on since counts as {@code then} has
	 * it, or not at all.
	 */
	static Result compute(AccountData data, long until, Map<String, MigrationBuild.Then> then)
	{
		java.util.Set<String> notYet = new java.util.HashSet<>();
		then.forEach((id, t) ->
		{
			if (t == MigrationBuild.Then.NOT_YET && !(data instanceof Both && ((Both) data).hadThem.contains(id)))
			{
				notYet.add(id);
			}
		});
		List<RecipeFlipGroup> groups = new ArrayList<>();
		Map<RecipeFlip, RecipeFlip> inFile = new java.util.IdentityHashMap<>();
		for (RecipeFlipGroup g : groups(data))
		{
			List<RecipeFlip> before = new ArrayList<>();
			for (RecipeFlip f : g.getRecipeFlips())
			{
				if ((f.getTimeOfCreation() == null || f.getTimeOfCreation().toEpochMilli() < until)
					&& f.getPartialOffers().stream().noneMatch(p -> notYet.contains(p.getOfferUuid())
					|| p.getOffer() == null && then.containsKey(p.getOfferUuid()) && then.get(p.getOfferUuid()).isGone()))
				{
					RecipeFlip was = asItWas(f, until, then);
					inFile.put(was, f);
					before.add(was);
				}
			}
			groups.add(new RecipeFlipGroup(g.getRecipeKey(), before));
		}
		Map<Integer, Map<String, Integer>> byRecipes = usedByRecipes(groups);
		Map<String, Long> consumed = new HashMap<>();
		long items = 0;
		int orders = 0;
		Map<Integer, Long> byItem = new LinkedHashMap<>();
		List<Slice> slices = new ArrayList<>();
		Map<Integer, List<Part>> unsold = new LinkedHashMap<>();
		Map<Integer, List<OfferEvent>> dropped = new LinkedHashMap<>();
		then.values().stream().filter(MigrationBuild.Then::isDropped).map(t -> then(t.getTrade()))
			.forEach(o -> dropped.computeIfAbsent(o.getItemId(), k -> new ArrayList<>()).add(o));
		for (FlippingItem item : withThose(data.getTrades(), dropped))
		{
			List<OfferEvent> history = item.getHistory() == null ? Collections.emptyList() : item.getHistory().getCompressedOfferEvents();
			orders += history.size();
			Map<String, Integer> partials = byRecipes.getOrDefault(item.getItemId(), Collections.emptyMap());
			List<OfferEvent> offers = new ArrayList<>();
			List<OfferEvent> ran = new ArrayList<>();
			java.util.Set<String> ids = new java.util.HashSet<>();
			for (OfferEvent o : history)
			{
				if (o.getTime() == null || !o.getTime().isAfter(Instant.EPOCH) || notYet.contains(o.getUuid()))
				{
					continue;
				}
				com.flippingutilities.v2.model.TradeRecord was = wentOn(o, until, then);
				if (was == null && (o.getTime().toEpochMilli() < until || then.get(o.getUuid()) == MigrationBuild.Then.AHEAD))
				{
					offers.add(o);
					ids.add(o.getUuid());
				}
				else if (was != null && ids.add(o.getUuid()))
				{
					ran.add(then(was));
					offers.add(ran.get(ran.size() - 1));
				}
			}
			List<OfferEvent> gone = dropped.getOrDefault(item.getItemId(), Collections.emptyList());
			dropped.remove(item.getItemId()); // (two files can have a list of the item)
			ran.addAll(gone);
			offers.addAll(gone);
			backInPlace(offers, ran);
			if (offers.isEmpty())
			{
				continue;
			}
			long profit = walk(item.getItemId(), offers, partials, slices, consumed, unsold);
			items += profit;
			byItem.merge(item.getItemId(), profit, Long::sum);
		}
		long recipe = 0;
		List<RecipeSlice> recipes = new ArrayList<>();
		Both both = data instanceof Both ? (Both) data : null;
		int n = 0;
		for (int i = 0; i < groups.size(); i++)
		{
			n = both != null && i == both.ownGroups ? 0 : n;
			for (RecipeFlip f : groups.get(i).getRecipeFlips())
			{
				RecipeFlip of = inFile.get(f);
				RecipeSlice s = recipeSlice(n++ + (both == null ? 0 : both.skipped.getOrDefault(of, 0)), f, of instanceof KeptRecipe.Flip ? ((KeptRecipe.Flip) of).of : null);
				recipe += s.profit;
				recipes.add(s);
			}
		}
		return new Result(items + recipe, items, recipe, orders, byItem, slices, recipes, consumed, unsold);
	}

	/**
	 * Those the file doesn't have. A recipe flip of the journal can be one of two that the file has as one, as "The 2.0 way" counts each sale by
	 * itself. One the player made anew in 1.x, of the same units, takes the place of the one that was here.
	 */
	static List<KeptRecipe> notIn(AccountData data, KeptRecipe.All all)
	{
		List<KeptRecipe> rest = new ArrayList<>(all.getRecipes());
		if (rest.isEmpty())
		{
			return rest;
		}
		List<RecipeFlip> flips = new ArrayList<>();
		groups(data).forEach(g -> flips.addAll(g.getRecipeFlips()));
		Map<String, Long> free = new HashMap<>(all.getFilled());
		data.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().forEach(o -> free.merge(o.getUuid(), (long) o.getCurrentQuantityInTrade(), Math::max)));
		List<Map<String, Long>> sold = new ArrayList<>(), bought = new ArrayList<>();
		for (RecipeFlip f : flips)
		{
			sold.add(units(f.getOutputs(), all));
			bought.add(units(f.getInputs(), all));
			sold.get(sold.size() - 1).forEach((id, n) -> free.merge(id, -n, Long::sum));
			bought.get(bought.size() - 1).forEach((id, n) -> free.merge(id, -n, Long::sum));
		}
		// (a sale can be in several made of the same purchases: first the one that was made at that time, then one of as many units)
		for (int like = 2; like >= (all.isLost() ? 1 : 0); like--)
		{
			boolean sameTime = like == 2, sameUnits = like == 1;
			rest.removeIf(k ->
			{
				for (int i = 0; i < flips.size(); i++)
				{
					Instant at = flips.get(i).getTimeOfCreation();
					if ((!sameTime || at != null && at.toEpochMilli() == k.madeAt()) && isIn(k, sold.get(i), bought.get(i), sameUnits))
					{
						return true;
					}
				}
				return false;
			});
		}
		rest.removeIf(k ->
		{
			Map<String, Long> of = k.units();
			if (of.entrySet().stream().anyMatch(e -> free.getOrDefault(e.getKey(), 0L) < e.getValue()))
			{
				log.info("a recipe flip that the 1.x file doesn't have any more isn't made again: the file has its trades in another one");
				return true;
			}
			of.forEach((id, n) -> free.merge(id, -n, Long::sum));
			return false;
		});
		return rest;
	}

	/** @param sold the units a recipe flip of the file has of each sale: without this one's, when it is that one or a part of it */
	private static boolean isIn(KeptRecipe k, Map<String, Long> sold, Map<String, Long> bought, boolean sameUnits)
	{
		java.util.Set<String> parts = new java.util.HashSet<>();
		k.getBought().values().forEach(m -> parts.addAll(m.keySet()));
		Map<String, Long> of = new HashMap<>();
		k.getSold().values().forEach(of::putAll);
		if (of.entrySet().stream().anyMatch(e -> sold.getOrDefault(e.getKey(), 0L) < e.getValue() || sameUnits && !sold.get(e.getKey()).equals(e.getValue()))
			|| !bought.isEmpty() && !parts.isEmpty() && Collections.disjoint(parts, bought.keySet()))
		{
			return false;
		}
		of.forEach((id, n) -> sold.merge(id, -n, Long::sum));
		return true;
	}

	private static Map<String, Long> units(Map<Integer, Map<String, PartialOffer>> side, KeptRecipe.All all)
	{
		Map<String, Long> out = new HashMap<>();
		if (side != null)
		{
			side.values().forEach(m -> m.values().stream().filter(p -> p.getOfferUuid() != null).forEach(p ->
				out.merge(all.getRepeats().getOrDefault(p.getOfferUuid(), p.getOfferUuid()), (long) p.amountConsumed, Long::sum)));
		}
		return out;
	}

	/** Those recipe flips count with the file's, if all their orders are known. Returns the file's groups, to put them back. */
	static List<RecipeFlipGroup> add(AccountData data, List<KeptRecipe> kept, Map<String, MigrationBuild.Then> dropped)
	{
		List<RecipeFlipGroup> file = data.getRecipeFlipGroups();
		if (kept.isEmpty())
		{
			return file;
		}
		Map<String, OfferEvent> offers = new HashMap<>();
		data.getTrades().forEach(i -> i.getHistory().getCompressedOfferEvents().forEach(o -> offers.put(o.getUuid(), o)));
		List<RecipeFlip> flips = new ArrayList<>();
		for (KeptRecipe k : kept)
		{
			if (k.units().keySet().stream().allMatch(id -> offers.containsKey(id) || dropped.containsKey(id)))
			{
				RecipeFlip f = k.flip();
				f.getPartialOffers().forEach(p -> p.hydrateOffer(offers));
				flips.add(f);
			}
		}
		List<RecipeFlipGroup> all = new ArrayList<>(groups(data));
		all.add(new RecipeFlipGroup(null, flips));
		data.setRecipeFlipGroups(all);
		return file;
	}

	private static List<RecipeFlipGroup> groups(AccountData data)
	{
		return data.getRecipeFlipGroups() == null ? Collections.emptyList() : data.getRecipeFlipGroups();
	}

	/** When the last offer or recipe flip of the file was, epoch ms; 0 when it has none. */
	static long last(AccountData data)
	{
		long last = 0;
		for (FlippingItem i : data.getTrades())
		{
			for (OfferEvent o : i.getHistory().getCompressedOfferEvents())
			{
				last = Math.max(last, o.getTime() == null ? 0 : o.getTime().toEpochMilli());
			}
		}
		for (RecipeFlipGroup g : groups(data))
		{
			for (RecipeFlip f : g.getRecipeFlips())
			{
				last = Math.max(last, f.getTimeOfCreation() == null ? 0 : f.getTimeOfCreation().toEpochMilli());
			}
		}
		return last;
	}

	/**
	 * 1.x takes an order that goes on out of its list and adds it at the end. At the upgrade it was in front of what was saved after its last
	 * change until then, and the header pairs in the list's order.
	 */
	private static void backInPlace(List<OfferEvent> offers, List<OfferEvent> ran)
	{
		ran.sort(java.util.Comparator.comparing(OfferEvent::getTime));
		for (OfferEvent o : ran)
		{
			int at = 0;
			while (offers.get(at) != o)
			{
				at++;
			}
			for (; at > 0 && offers.get(at - 1).getTime().isAfter(o.getTime()); at--)
			{
				Collections.swap(offers, at, at - 1);
			}
		}
	}

	/** What the upgrade read of an order that 1.x saved more of since; null: it is as it was, or came later. */
	private static com.flippingutilities.v2.model.TradeRecord wentOn(OfferEvent o, long until, Map<String, MigrationBuild.Then> then)
	{
		com.flippingutilities.v2.model.TradeRecord was = then.containsKey(o.getUuid()) ? then.get(o.getUuid()).getTrade() : null;
		return was == null || o.getTime() != null && o.getTime().toEpochMilli() < until && o.getCurrentQuantityInTrade() == was.getFilledQty() ? null : was;
	}

	/** A recipe flip with its orders as they were: what 1.x saved more of one moved its price, and so what the flip made. */
	private static RecipeFlip asItWas(RecipeFlip f, long until, Map<String, MigrationBuild.Then> then)
	{
		boolean[] any = {false};
		List<Map<Integer, Map<String, PartialOffer>>> sides = new ArrayList<>();
		for (Map<Integer, Map<String, PartialOffer>> side : java.util.Arrays.asList(f.getOutputs(), f.getInputs()))
		{
			Map<Integer, Map<String, PartialOffer>> out = new LinkedHashMap<>();
			side.forEach((item, offers) ->
			{
				Map<String, PartialOffer> parts = new LinkedHashMap<>();
				offers.forEach((key, p) ->
				{
					MigrationBuild.Then t = then.get(p.getOfferUuid());
					com.flippingutilities.v2.model.TradeRecord was = t == null ? null : p.getOffer() == null ? t.getTrade() : wentOn(p.getOffer(), until, then);
					any[0] |= was != null;
					parts.put(key, was == null ? p : new PartialOffer(then(was), p.amountConsumed));
				});
				out.put(item, parts);
			});
			sides.add(out);
		}
		return any[0] ? new RecipeFlip(f.getTimeOfCreation(), sides.get(0), sides.get(1), f.getCoinCost()) : f;
	}

	/** The items of the file, and those that only orders are of that 1.x dropped from it since. */
	private static List<FlippingItem> withThose(List<FlippingItem> items, Map<Integer, List<OfferEvent>> dropped)
	{
		java.util.Set<Integer> there = items.stream().map(FlippingItem::getItemId).collect(java.util.stream.Collectors.toSet());
		List<FlippingItem> all = new ArrayList<>(items);
		dropped.keySet().stream().filter(id -> !there.contains(id)).forEach(id -> all.add(new FlippingItem(id, "", 0, "")));
		return all;
	}

	/** An offer as it was when 2.0 read it at the upgrade. */
	private static OfferEvent then(com.flippingutilities.v2.model.TradeRecord was)
	{
		OfferEvent o = new OfferEvent();
		o.setUuid(was.getId());
		o.setBuy(was.isBuy());
		o.setItemId(was.getItemId());
		o.setCurrentQuantityInTrade((int) was.getFilledQty());
		o.setPrice(was.getFilledQty() == 0 ? 0 : was.getSpent() / was.getFilledQty());
		o.setTime(Instant.ofEpochMilli(was.getUpdatedAt()));
		return o;
	}

	/** What the header showed for a "-Nd" interval: offers and recipe flips after {@code fromMs} only. */
	public static long periodTotal(AccountData data, long fromMs)
	{
		List<RecipeFlipGroup> groups = data.getRecipeFlipGroups() == null ? Collections.emptyList() : data.getRecipeFlipGroups();
		Map<Integer, Map<String, Integer>> byRecipes = usedByRecipes(groups);
		long total = 0;
		for (FlippingItem item : data.getTrades())
		{
			List<OfferEvent> offers = new ArrayList<>();
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (o.getTime() != null && o.getTime().toEpochMilli() > fromMs)
				{
					offers.add(o);
				}
			}
			if (!offers.isEmpty())
			{
				total += walk(item.getItemId(), offers, byRecipes.getOrDefault(item.getItemId(), Collections.emptyMap()), new ArrayList<>(), new HashMap<>(),
					new HashMap<>());
			}
		}
		for (RecipeFlipGroup g : groups)
		{
			for (RecipeFlip f : g.getRecipeFlips())
			{
				if (f.getTimeOfCreation() != null && f.getTimeOfCreation().toEpochMilli() > fromMs)
				{
					total += f.getProfit();
				}
			}
		}
		return total;
	}

	/** The header's per-item number, recording the slices; partial offers reduce an offer's units (first units). */
	private static long walk(int itemId, List<OfferEvent> offers, Map<String, Integer> partials, List<Slice> slices,
		Map<String, Long> consumed, Map<Integer, List<Part>> unsold)
	{
		List<Part> buys = new ArrayList<>();
		List<Part> sells = new ArrayList<>();
		long bought = 0;
		long sold = 0;
		for (OfferEvent o : offers)
		{
			long qty = o.getCurrentQuantityInTrade();
			long used = 0;
			Integer inRecipes = partials.get(o.getUuid());
			if (inRecipes != null)
			{
				used = inRecipes;
				consumed.merge(o.getUuid(), used, Long::sum);
			}
			long remaining = qty - used;
			// 1.x sums a negative remainder too (an over-consumed offer): keep its arithmetic
			Part p = new Part(o.getUuid(), used, used + remaining, o.getPrice(), o.getPreTaxPrice(), o.getTime().toEpochMilli());
			if (o.isBuy())
			{
				buys.add(p);
				bought += remaining;
			}
			else
			{
				sells.add(p);
				sold += remaining;
			}
		}
		long n = Math.min(bought, sold);
		long buyValue = valueUpTo(buys, n);
		long sellValue = valueUpTo(sells, n);

		// slices: pair the first n sold units with the first n bought units, sale by sale
		int bi = 0;
		long bOff = 0;
		long left = n;
		for (Part s : sells)
		{
			long units = s.to - s.from;
			if (left <= 0 || units <= 0)
			{
				if (left <= 0)
				{
					break;
				}
				continue;
			}
			long take = Math.min(units, left);
			left -= take;
			List<Part> used = new ArrayList<>();
			long need = take;
			while (need > 0 && bi < buys.size())
			{
				Part b = buys.get(bi);
				long avail = (b.to - b.from) - bOff;
				if (avail <= 0)
				{
					bi++;
					bOff = 0;
					continue;
				}
				long t = Math.min(avail, need);
				used.add(new Part(b.uuid, b.from + bOff, b.from + bOff + t, b.unitPrice, b.preTaxPrice, b.time));
				bOff += t;
				need -= t;
			}
			slices.add(new Slice(itemId, new Part(s.uuid, s.from, s.from + take, s.unitPrice, s.preTaxPrice, s.time), used));
		}
		// what is left of the buys after the first n units
		long skip = n;
		for (Part b : buys)
		{
			long q = b.to - b.from;
			if (q <= 0)
			{
				continue;
			}
			long s = Math.min(q, skip);
			skip -= s;
			if (s < q)
			{
				unsold.computeIfAbsent(itemId, k -> new ArrayList<>())
					.add(new Part(b.uuid, b.from + s, b.to, b.unitPrice, b.preTaxPrice, b.time));
			}
		}
		return sellValue - buyValue;
	}

	/** {@code HistoryManager.getValueOfOffersUpToLimit} as released (whole-gp prices, list order). */
	private static long valueUpTo(List<Part> parts, long limit)
	{
		long seen = 0;
		long money = 0;
		for (Part p : parts)
		{
			long q = p.to - p.from;
			if (seen + q >= limit)
			{
				money += (limit - seen) * p.unitPrice;
				break;
			}
			money += q * p.unitPrice;
			seen += q;
		}
		return money;
	}

	/** Item to offer to the units the recipe flips use of it (1.x: summed over an item's recipe flips). */
	static Map<Integer, Map<String, Integer>> usedByRecipes(List<RecipeFlipGroup> groups)
	{
		Map<Integer, Map<String, Integer>> out = new HashMap<>();
		for (RecipeFlipGroup g : groups)
		{
			for (RecipeFlip f : g.getRecipeFlips())
			{
				addUsed(f.getOutputs(), out);
				addUsed(f.getInputs(), out);
			}
		}
		return out;
	}

	private static void addUsed(Map<Integer, Map<String, PartialOffer>> side, Map<Integer, Map<String, Integer>> out)
	{
		side.forEach((item, offers) ->
		{
			Map<String, Integer> byOffer = out.computeIfAbsent(item, k -> new HashMap<>());
			offers.values().forEach(po -> byOffer.merge(po.getOfferUuid(), po.amountConsumed, Integer::sum));
		});
	}

	private static RecipeSlice recipeSlice(int index, RecipeFlip f, KeptRecipe kept)
	{
		Map<Integer, List<Part>> outputs = parts(f.getOutputs());
		Map<Integer, List<Part>> inputs = parts(f.getInputs());
		long tax = 0;
		for (Map<String, PartialOffer> m : f.getOutputs().values())
		{
			for (PartialOffer po : m.values())
			{
				if (po.getOffer() != null)
				{
					tax += po.getOffer().getTaxPaidPerItem() * po.amountConsumed;
				}
			}
		}
		long time = f.getTimeOfCreation() == null ? 0 : f.getTimeOfCreation().toEpochMilli();
		return new RecipeSlice(index, time, f.getCoinCost(), outputs, inputs, f.getProfit(), tax, kept);
	}

	/** Consumed parts of a recipe flip side; the part's from/to are filled in by {@link ConsumptionCursor}. */
	private static Map<Integer, List<Part>> parts(Map<Integer, Map<String, PartialOffer>> side)
	{
		Map<Integer, List<Part>> out = new LinkedHashMap<>();
		if (side == null)
		{
			return out;
		}
		for (Map.Entry<Integer, Map<String, PartialOffer>> e : side.entrySet())
		{
			List<Part> l = new ArrayList<>();
			for (PartialOffer po : e.getValue().values())
			{
				OfferEvent o = po.getOffer();
				if (o == null || po.amountConsumed <= 0)
				{
					continue;
				}
				l.add(new Part(po.getOfferUuid(), 0, po.amountConsumed, o.isBuy() ? o.getPrice() : o.getPrice(),
					o.getPreTaxPrice(), o.getTime() == null ? 0 : o.getTime().toEpochMilli()));
			}
			out.put(e.getKey(), l);
		}
		return out;
	}

	/**
	 * Hands out each offer's recipe-consumed units in order ([0, consumed) of the offer, then the next flip's), so
	 * recipe parts and the header's remaining units never overlap.
	 */
	public static final class ConsumptionCursor
	{
		private final Map<String, Long> next = new HashMap<>();

		/** Units of an offer that are used already. */
		void startAt(String uuid, long units)
		{
			next.putIfAbsent(uuid, units);
		}

		public Part place(Part p)
		{
			long at = next.getOrDefault(p.uuid, 0L);
			long q = p.to - p.from;
			next.put(p.uuid, at + q);
			return new Part(p.uuid, at, at + q, p.unitPrice, p.preTaxPrice, p.time);
		}
	}
}
