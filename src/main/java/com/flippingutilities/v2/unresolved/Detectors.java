package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.ledger.RecipeCatalog.Component;
import com.flippingutilities.v2.ledger.RecipeCatalog.Template;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.Tax;
import com.flippingutilities.v2.model.RecordedTwice;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.function.IntFunction;

/**
 * The Unresolved detectors (W4), in the order the analysis found matters: broken records, recipes and decants,
 * cross-account, remaining missing buys, long-held lots, reverse-flip candidates. Phase 1 ({@link #scanItem}) reads
 * one item's history at a time; phase 2 ({@link #stale}) reads only the snapshot's open lots, after phase 1 has said
 * which lots its guesses would use up. Not thread-safe: one instance per detector run, on the detector thread.
 */
public final class Detectors
{
	/** Loads one item's history for an account's cluster. */
	@FunctionalInterface
	public interface ItemSource
	{
		ItemFacts load(String account, int itemId);
	}

	private final LedgerSnapshot snap;
	private final long now;
	private final RecipeIndex recipes;
	private final ItemSource items;
	/** The orders that were seen in a GE slot at some time. */
	interface SlotSource
	{
		List<TradeRecord> between(String account, int slot, long from, long to);
	}

	private final SlotSource slots;
	private final IntFunction<String> names;
	private final Function<String, String> accountNames;
	/** Live prices: phase 2 only (its rows are never kept between passes). */
	private final PriceSource prices;
	/** Rounded prices ({@link PriceBuckets}): phase 1 reads these only, to split a multi-output batch's cost by value. */
	private final PriceSource splitPrices;
	private final IntFunction<Integer> limits;
	private final ZoneId zone;
	private final List<String> accounts;
	/** Per account, the latest order time of a converted (pre-2.0) fill seen so far: lots up to it are pre-2.0. */
	final Map<String, Long> legacyUntil;
	/** What the last {@link #scanItem} found for {@link #legacyUntil} (the pass cache keeps it per item). */
	final Map<String, Long> scanLegacy = new TreeMap<>();
	/** Items the last {@link #scanItem} loaded ({@link #reads}). */
	private final Set<Integer> scanReads = new java.util.TreeSet<>();
	/** Counters for the measurements (detector -> count), produced sales skipped. */
	final Map<String, Long> counts = new TreeMap<>();
	long producedSkipped;

	public Detectors(LedgerSnapshot snap, long now, RecipeIndex recipes, ItemSource items, IntFunction<String> names,
		Function<String, String> accountNames, PriceSource prices, PriceSource splitPrices, IntFunction<Integer> limits, ZoneId zone,
		Map<String, Long> legacyUntil, SlotSource slots)
	{
		this.legacyUntil = legacyUntil;
		this.slots = slots;
		this.snap = snap;
		this.now = now;
		this.recipes = recipes;
		this.items = (a, i) -> {
			scanReads.add(i);
			return items.load(a, i);
		};
		this.names = names;
		this.accountNames = accountNames;
		this.prices = prices == null ? PriceSource.NONE : prices;
		this.splitPrices = splitPrices == null ? PriceSource.NONE : splitPrices;
		this.limits = limits == null ? i -> null : limits;
		this.zone = zone;
		Set<String> a = new java.util.TreeSet<>(snap.getPositions().keySet());
		a.addAll(snap.getActivity().keySet());
		this.accounts = new ArrayList<>(a);
	}

	// ================================================================== phase 1: one item's sales

	/** Suggestions about the sales (and orders) of one item on one account. */
	public List<Suggestion> scanItem(String account, int itemId)
	{
		scanLegacy.clear();
		scanReads.clear();
		ItemFacts f = items.load(account, itemId);
		for (ItemFacts.Fill x : f.fills.values())
		{
			if (x.legacy() && x.account() != null)
			{
				legacyUntil.merge(x.account(), x.orderTime, Math::max);
				scanLegacy.merge(x.account(), x.orderTime, Math::max);
			}
		}
		List<Suggestion> out = new ArrayList<>();
		Set<String> broken = broken(account, f, out);
		// missing buys, grouped per sell trade (a trade's flushes share its id, so they share a key)
		Map<String, List<ItemFacts.Run>> missing = new LinkedHashMap<>();
		Map<String, List<ItemFacts.Run>> oldBasis = new LinkedHashMap<>();
		for (ItemFacts.Fill s : f.sells)
		{
			if (!account.equals(s.account()) || broken.contains(s.f.getTradeId()))
			{
				continue;
			}
			for (ItemFacts.Run r : f.runs(s))
			{
				if (r.tx == null)
				{
					if (!f.asksAbout(s))
					{
						continue;
					}
					missing.computeIfAbsent(s.f.getTradeId(), k -> new ArrayList<>()).add(r);
				}
				else if (ItemFacts.isRegularFlip(r.tx))
				{
					Long oldest = f.oldestInput(r.tx);
					if (oldest != null && s.orderTime - oldest >= Det.OLD_BASIS)
					{
						oldBasis.computeIfAbsent(s.f.getTradeId(), k -> new ArrayList<>()).add(r);
					}
				}
			}
		}
		for (Map.Entry<String, List<ItemFacts.Run>> e : missing.entrySet())
		{
			Suggestion s = recipe(account, f, e.getKey(), e.getValue(), false);
			if (s == null)
			{
				s = crossAccount(account, f, e.getKey(), e.getValue());
			}
			if (s == null)
			{
				s = missingBuy(account, f, e.getKey(), e.getValue());
			}
			if (s != null)
			{
				add(out, s);
			}
		}
		for (Map.Entry<String, List<ItemFacts.Run>> e : oldBasis.entrySet())
		{
			Suggestion s = recipe(account, f, e.getKey(), e.getValue(), true);
			if (s == null)
			{
				s = reverse(account, f, e.getKey(), e.getValue());
			}
			if (s != null)
			{
				add(out, s);
			}
		}
		return out;
	}

	/**
	 * The items other than {@code itemId} the last {@link #scanItem} read (a recipe's inputs, a potion's other doses):
	 * its result can only change when one of them or the item itself does. The detectors read other items only through
	 * their {@link ItemSource}; other accounts' lots of the item itself come from the snapshot.
	 */
	int[] reads(int itemId)
	{
		return scanReads.stream().filter(i -> i != itemId).mapToInt(Integer::intValue).toArray();
	}

	private void add(List<Suggestion> out, Suggestion s)
	{
		out.add(s);
		counts.merge(s.getDetector(), 1L, Long::sum);
	}

	// ------------------------------------------------------------------ 1. broken records

	/** Exact duplicate orders and GE-history imports that repeat a tracked order. Returns the flagged trade ids. */
	private Set<String> broken(String account, ItemFacts f, List<Suggestion> out)
	{
		Set<String> flagged = new HashSet<>();
		Map<String, TradeRecord> seen = new HashMap<>();
		List<TradeRecord> tracked = new ArrayList<>();
		for (TradeRecord t : f.trades.values())
		{
			if (!account.equals(t.getAccount()) || !f.usable(t.getId(), t) || t.getFilledQty() <= 0)
			{
				continue;
			}
			if (!"import".equals(t.getSource()))
			{
				tracked.add(t);
			}
			String sig = t.isBuy() + "|" + t.getFilledQty() + "|" + t.getSpent() + "|" + t.getCreatedAt() + "|" + t.getUpdatedAt();
			TradeRecord first = seen.putIfAbsent(sig, t);
			if (first != null)
			{
				flagged.add(t.getId());
				add(out, brokenSuggestion(account, f, t, first, "Two identical orders: same amount, price and times. "
					+ "Probably one order, read twice."));
			}
		}
		for (TradeRecord t : f.trades.values())
		{
			if (!account.equals(t.getAccount()) || !"import".equals(t.getSource()) || flagged.contains(t.getId())
				|| !f.usable(t.getId(), t) || t.getFilledQty() <= 0)
			{
				continue;
			}
			for (TradeRecord o : tracked)
			{
				if (o.isBuy() == t.isBuy() && o.getFilledQty() == t.getFilledQty() && o.getSpent() == t.getSpent()
					&& Math.abs(o.getUpdatedAt() - t.getUpdatedAt()) <= Det.IMPORT_DUP_WINDOW)
				{
					flagged.add(t.getId());
					add(out, brokenSuggestion(account, f, t, o, "This order was added from the GE history and matches a tracked order "
						+ UiFormat.duration(Math.abs(o.getUpdatedAt() - t.getUpdatedAt())) + " apart: it's counted twice."));
					break;
				}
			}
		}
		perhapsOne(account, f, flagged, out);
		return flagged;
	}

	/**
	 * Two records of orders just alike in one slot, from two PCs that didn't know of each other: one order explains what both saw, and so do
	 * two ({@link RecordedTwice}). They count as two until the player says so; the extra one is the one with fewer units, all of which the
	 * other has.
	 */
	private void perhapsOne(String account, ItemFacts f, Set<String> flagged, List<Suggestion> out)
	{
		Map<String, RecordedTwice.Order> all = new LinkedHashMap<>();
		f.recorded.forEach((id, fills) ->
		{
			if (account.equals(f.trades.get(id).getAccount()))
			{
				all.put(id, new RecordedTwice.Order(f.trades.get(id), new ArrayList<>(fills.values())));
			}
		});
		RecordedTwice.withoutTheOneBefore(all.values());
		Map<String, RecordedTwice.Order> orders = new LinkedHashMap<>(all);
		orders.values().removeIf(o -> o.trade.copyOf() != null);
		List<List<RecordedTwice.Order>> lists = RecordedTwice.alike(orders.values());
		if (lists.isEmpty())
		{
			return;
		}
		all.forEach((id, copy) ->
		{
			String first = f.trades.get(id).copyOf();
			for (int i = 0; i < 16 && first != null && f.trades.containsKey(first) && f.trades.get(first).copyOf() != null; i++)
			{
				first = f.trades.get(first).copyOf();
			}
			if (first != null && orders.containsKey(first))
			{
				orders.get(first).isAlso(copy);
			}
		});
		RecordedTwice.Others others = (t, from, to) -> slots.between(account, t.getSlot(), from, to).stream().anyMatch(o -> !SameOrder.alike(o, t)
			&& (o.getCreatedAt() > from && o.getCreatedAt() < to || o.getUpdatedAt() > from && o.getUpdatedAt() < to));
		for (List<RecordedTwice.Order> alike : lists)
		{
			List<int[]> near = RecordedTwice.near(alike);
			for (int i = 0; i < alike.size(); i++)
			{
				for (int k : near.get(i))
				{
					TradeRecord a = alike.get(i).trade, b = alike.get(k).trade;
					if (flagged.contains(a.getId()) || flagged.contains(b.getId()) || !f.usable(a.getId(), a) || !f.usable(b.getId(), b)
						|| RecordedTwice.verdict(alike.get(i), alike.get(k), alike, others) != RecordedTwice.Verdict.UNSURE)
					{
						continue;
					}
					TradeRecord extra = a.getFilledQty() < b.getFilledQty() ? a : b, kept = extra == a ? b : a;
					flagged.add(extra.getId());
					add(out, brokenSuggestion(account, f, extra, kept, "The same item, slot, size and price, probably seen on two PCs: one saw "
						+ UiFormat.qty(extra.getFilledQty()) + " of " + UiFormat.qty(extra.getTotalQty()) + ", the other "
						+ UiFormat.qty(kept.getFilledQty()) + ". It's one order, unless you placed it again in between."));
				}
			}
		}
	}

	private Suggestion brokenSuggestion(String account, ItemFacts f, TradeRecord dup, TradeRecord original, String saw)
	{
		int item = f.itemId;
		String key = SuggestionRecord.key(Det.BROKEN, item, java.util.Arrays.asList(dup.getId(), original.getId()));
		long stake = dup.getSpent();
		DecisionRecord del = Guesses.deleteTrade(account, item, dup.getId());
		Choice remove = Choice.builder().id(AnswerId.DELETE).label("Remove the extra order").effect("counts it once")
			.account(account).records(Collections.singletonList(del)).items(new int[]{item}).build();
		boolean legacy = legacyTrade(f, dup.getId());
		return base(Det.BROKEN, item, dup.getUpdatedAt())
			.qty(dup.getFilledQty()).stake(stake)
			.saleLine((dup.isBuy() ? "bought " : "sold ") + UiFormat.qty(dup.getFilledQty()) + UiFormat.DOT + UiFormat.gp(dup.getSpent())
				+ UiFormat.DOT + day(dup.getUpdatedAt()))
			.guessText("The same order twice").whatWeSaw(saw).group("Double-counted orders")
			.guessChoice(AnswerId.DELETE).choice(remove).choice(leave(account, item, Det.BROKEN, "Both orders are real", "keeps both"))
			.record(record(Det.BROKEN, key, account, item, dup.getId(), original.getId(), null, Det.baseConfidence(Det.BROKEN),
				legacy, dup.getUpdatedAt(), del))
			.build();
	}

	// ------------------------------------------------------------------ 2. recipes and decants

	private Suggestion recipe(String account, ItemFacts f, String tradeId, List<ItemFacts.Run> runs, boolean old)
	{
		int item = f.itemId;
		if (!recipes.isProduct(item))
		{
			return null;
		}
		long qty = 0, proceeds = 0, tax = 0, at = 0, first = Long.MAX_VALUE;
		for (ItemFacts.Run r : runs)
		{
			qty += r.qty();
			proceeds += r.proceeds();
			tax += r.tax();
			at = Math.max(at, r.sale.orderTime);
			first = Math.min(first, r.sale.orderTime);
		}
		Map<Integer, ItemFacts> inputs = new HashMap<>();
		RecipeIndex.Hit hit = recipes.detect(item, qty, at, (in, from, to) ->
			inputs.computeIfAbsent(in, i -> items.load(account, i)).boughtUnits(from, to));
		if (hit == null)
		{
			return null;
		}
		String det = hit.isDecant() ? Det.DECANT : Det.RECIPE;
		Template t = RecipeIndex.template(hit.getRecipe(), item, i -> splitPrices.unitValue(i, now));
		List<LedgerRecord> recs = new ArrayList<>();
		// the first parts can have sold before any ingredient was bought: the engine refuses an answer about those, and with it the
		// whole answer. They stay without a buy, and are asked about on their own
		boolean any = false;
		for (ItemFacts.Run r : runs)
		{
			any |= t.getComponents().stream().anyMatch(c -> inputs.computeIfAbsent(c.getItemId(), i -> items.load(account, i))
				.fifoAt(account, r.sale.orderTime, 1)[0] > 0);
			if (any)
			{
				recs.add(Guesses.recipe(account, t, r.sale.ref(), r.from, r.to));
			}
		}
		boolean gone = false;
		if (recs.isEmpty())
		{
			long sold = at;
			// all of them were sold or used before the sale: the ledger refuses this answer, but the sale still needs one
			gone = t.getComponents().stream().noneMatch(c -> inputs.get(c.getItemId()).cameOtherwise(account, sold));
			runs.forEach(r -> recs.add(Guesses.recipe(account, t, r.sale.ref(), r.from, r.to)));
		}
		long batches = (qty + t.getMakes() - 1) / t.getMakes();
		long cost = Math.multiplyExact(t.getOtherCost(), batches);
		// the units left over carry what the last batch cost (as the engine books it)
		long before = Math.multiplyExact(t.getOtherCost(), batches - 1);
		List<Suggestion.Claim> claims = new ArrayList<>();
		List<String> parts = new ArrayList<>();
		List<String> bought = new ArrayList<>();
		boolean costKnown = true;
		// some of the ingredients weren't bought, or changed pools: which ones the ledger takes isn't known here
		boolean unclear = false;
		// ingredients were bought or sold on their own while the sale went on: each part had others to use
		boolean later = false;
		// whole batches there is enough for
		long made = batches;
		long staleSince = Long.MAX_VALUE;
		int staleItem = 0;
		for (Component c : t.getComponents())
		{
			long need = Math.multiplyExact(c.getQty(), batches);
			ItemFacts in = inputs.computeIfAbsent(c.getItemId(), i -> items.load(account, i));
			long[] b = in.bought(at - Det.RECIPE_WINDOW, at);
			// the engine takes the oldest free units (FIFO), which may be older than the buys we saw
			long[] fifo = in.fifoAt(account, at, need);
			if (fifo[0] >= need)
			{
				cost = Math.addExact(cost, fifo[1]);
				before = Math.addExact(before, in.fifoAt(account, at, need - c.getQty())[1]);
				if (fifo[2] < at - Det.RECIPE_WINDOW && fifo[2] < staleSince)
				{
					staleSince = fifo[2];
					staleItem = c.getItemId();
				}
			}
			else
			{
				costKnown = false;
				made = Math.min(made, fifo[0] / c.getQty());
			}
			unclear |= in.unclearAt(account, at);
			later |= first < at && in.movedBetween(account, first, at);
			claims.add(new Suggestion.Claim(account, c.getItemId(), need, null));
			parts.add(shortName(c.getItemId()));
			bought.add(UiFormat.qty(b[0]) + " " + names.apply(c.getItemId()));
		}
		if (!t.getCoProducts().isEmpty())
		{
			// the batch also makes other items (a set's other pieces): this product carries its weight's share only
			long total = t.getWeight();
			for (com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct co : t.getCoProducts())
			{
				total = Math.addExact(total, co.getWeight());
			}
			cost = com.flippingutilities.v2.model.Shares.share(cost, 0, t.getWeight(), total);
			before = com.flippingutilities.v2.model.Shares.share(before, 0, t.getWeight(), total);
		}
		long unitCost = before + com.flippingutilities.v2.model.Shares.share(cost - before, 0, qty - (batches - 1) * t.getMakes(),
			t.getMakes());
		// enough for some of the batches: the ledger counts those, and not the rest. Which ones depends on what was there at each
		// part when some was bought or sold between them: no figure then
		long counted = unclear ? 0 : costKnown ? qty : later ? 0 : made * t.getMakes();
		Long newProfit = counted == 0 ? null : costKnown ? Long.valueOf(proceeds - tax - unitCost)
			: Long.valueOf(netOf(runs, counted) - costOf(account, t, inputs, at, made));
		Long current = old ? currentProfit(runs) : null;
		Long effect = newProfit == null ? null : old ? (current == null ? null : newProfit - current) : newProfit;
		String key = SuggestionRecord.key(det, item, Collections.singletonList(tradeId));
		String recipeName = hit.getRecipe().getName();
		String guess = (hit.isDecant() ? "Decanted from " : "Made from ") + String.join(" + ", parts);
		StringBuilder saw = new StringBuilder();
		if (old)
		{
			saw.append("This sale was paired with a buy from ").append(UiFormat.duration(at - oldestOf(f, runs))).append(" before it. ");
		}
		else
		{
			saw.append(noBuy(f, tradeId, qty)).append(' ');
		}
		saw.append("In the 7 days before it you bought ").append(String.join(" and ", bought))
			.append(hit.isDecant() ? ": the same potion in other doses." : ": what " + lowerFirst(recipeName) + " needs.");
		Confidence confidence = Det.baseConfidence(det);
		if (unclear)
		{
			confidence = Confidence.LIKELY;
			saw.append(" Some of what you had of them wasn't bought on this account, or was moved, so the profit shows once you answer.");
		}
		else if (!costKnown && confidence == Confidence.SURE)
		{
			// the inputs in Flip stock don't cover the batch: the recipe's profit would be unknown (review M19)
			confidence = Confidence.LIKELY;
			saw.append(gone ? " But all of them were sold or used before this sale, so it needs another answer."
				: counted == 0 ? " But there aren't enough of them left in Flip stock to make it, so its cost isn't known."
				: " But what is left of them in Flip stock is enough for " + UiFormat.qty(counted) + " of the " + UiFormat.qty(qty)
					+ ". The profit is of those; the cost of the rest isn't known.");
		}
		if (staleItem != 0)
		{
			// the guess would use old stock, not those buys: not sure enough for a bulk accept
			confidence = Confidence.LIKELY;
			saw.append(" But older ").append(names.apply(staleItem)).append(" (from ").append(UiFormat.duration(at - staleSince))
				.append(" before) are still in Flip stock and would be used first; sort out what's held a long time first.");
		}
		Choice accept = Choice.builder().id(Det.RECIPE).label(guess).effect(counted == 0 ? null : part(counted, qty))
			.profitDelta(effect).account(account).records(recs)
			.items(itemsOf(item, t)).build();
		Suggestion.SuggestionBuilder b = base(det, item, at)
			.qty(qty).uncovered(old ? 0 : qty).stake(proceeds)
			.saleLine("sold " + UiFormat.qty(qty) + UiFormat.DOT + UiFormat.gp(proceeds) + UiFormat.DOT + day(at))
			.guessText(guess).whatWeSaw(saw.toString()).group(recipeName).guessChoice(Det.RECIPE).choice(accept)
			.claims(claims);
		if (!old)
		{
			b.choice(costChoice(account, item, runs));
		}
		b.choice(old ? leave(account, item, det, "It was a regular flip", "keeps the profit as it is") : leave(account, item, det));
		return b.record(record(det, key, account, item, tradeId, null, effect, confidence, runs.get(0).sale.legacy(), at,
			(DecisionRecord) recs.get(0))).build();
	}

	/** What the first {@code units} of a sale brought in, after tax. */
	private static long netOf(List<ItemFacts.Run> runs, long units)
	{
		long out = 0;
		for (ItemFacts.Run r : runs)
		{
			long n = Math.min(units, r.qty());
			ItemFacts.Run part = new ItemFacts.Run(r.sale, r.from, r.from + n, r.tx);
			out += part.proceeds() - part.tax();
			units -= n;
		}
		return out;
	}

	/** What whole batches cost that there are enough ingredients for: this product's share, where a batch makes other items too. */
	private static long costOf(String account, Template t, Map<Integer, ItemFacts> inputs, long at, long batches)
	{
		long cost = Math.multiplyExact(t.getOtherCost(), batches);
		for (Component c : t.getComponents())
		{
			cost = Math.addExact(cost, inputs.get(c.getItemId()).fifoAt(account, at, Math.multiplyExact(c.getQty(), batches))[1]);
		}
		long total = t.getWeight();
		for (com.flippingutilities.v2.ledger.RecipeCatalog.CoProduct co : t.getCoProducts())
		{
			total = Math.addExact(total, co.getWeight());
		}
		return t.getCoProducts().isEmpty() ? cost : com.flippingutilities.v2.model.Shares.share(cost, 0, t.getWeight(), total);
	}

	private static int[] itemsOf(int item, Template t)
	{
		int[] out = new int[t.getComponents().size() + 1];
		out[0] = item;
		for (int i = 0; i < t.getComponents().size(); i++)
		{
			out[i + 1] = t.getComponents().get(i).getItemId();
		}
		return out;
	}

	private static long oldestOf(ItemFacts f, List<ItemFacts.Run> runs)
	{
		long o = Long.MAX_VALUE;
		for (ItemFacts.Run r : runs)
		{
			Long t = r.tx == null ? null : f.oldestInput(r.tx);
			if (t != null)
			{
				o = Math.min(o, t);
			}
		}
		return o == Long.MAX_VALUE ? runs.get(0).sale.orderTime : o;
	}

	/** Profit the covering transactions give these units today (their share), or null when unknown. */
	private static Long currentProfit(List<ItemFacts.Run> runs)
	{
		long sum = 0;
		for (ItemFacts.Run r : runs)
		{
			if (r.tx == null || r.tx.getProfit() == null)
			{
				return null;
			}
			long q = 0;
			for (Leg l : r.tx.getOutputs())
			{
				q += l.qty();
			}
			sum += q == 0 ? 0 : r.tx.getProfit() * r.qty() / q;
		}
		return sum;
	}

	// ------------------------------------------------------------------ 3. cross-account

	private Suggestion crossAccount(String account, ItemFacts f, String tradeId, List<ItemFacts.Run> runs)
	{
		int item = f.itemId;
		long qty = 0, proceeds = 0, tax = 0, at = 0;
		for (ItemFacts.Run r : runs)
		{
			qty += r.qty();
			proceeds += r.proceeds();
			tax += r.tax();
			at = Math.max(at, r.sale.orderTime);
		}
		Elsewhere best = null;
		for (Elsewhere e : elsewhere(account, f, soldFrom(runs), soldFrom(runs) - Det.CROSS_WINDOW))
		{
			if (e.have >= qty * Det.CROSS_MIN_COVERAGE && (best == null || e.have > best.have))
			{
				best = e;
			}
		}
		if (best == null)
		{
			return null;
		}
		String other = accountNames.apply(best.account);
		String key = SuggestionRecord.key(Det.CROSS_ACCOUNT, item, Collections.singletonList(tradeId));
		Choice accept = boughtOn(Det.CROSS_ACCOUNT, best, account, item, qty, proceeds, tax, soldFrom(runs));
		Long effect = accept.getProfitDelta();
		List<Suggestion.Claim> claims = new ArrayList<>();
		for (LedgerRecord r : accept.getRecords())
		{
			DecisionRecord d = (DecisionRecord) r;
			claims.add(new Suggestion.Claim(best.account, item, d.getTo() - d.getFrom(), d.getRef()));
		}
		List<Choice> others = new ArrayList<>();
		for (Elsewhere e : elsewhere(account, f, soldFrom(runs), Long.MIN_VALUE))
		{
			if (!e.account.equals(best.account) && others.size() < OTHER_ACCOUNTS)
			{
				others.add(boughtOn(AnswerId.ACCOUNT + ":" + e.account, e, account, item, qty, proceeds, tax, soldFrom(runs)));
			}
		}
		String before = UiFormat.duration(at - best.lots.get(0).orderTime);
		boolean legacy = runs.get(0).sale.legacy();
		return base(Det.CROSS_ACCOUNT, item, at)
			.qty(qty).uncovered(qty).stake(proceeds)
			.saleLine("sold " + UiFormat.qty(qty) + UiFormat.DOT + UiFormat.gp(proceeds) + UiFormat.DOT + day(at))
			.guessText("Bought on " + other)
			.whatWeSaw(noBuy(f, tradeId, qty) + " " + other + " still has " + UiFormat.qty(best.have) + ", bought " + before + " earlier.")
			.group(other).guessChoice(Det.CROSS_ACCOUNT).choice(accept).choices(others).choice(costChoice(account, item, runs))
			.choice(leave(account, item, Det.CROSS_ACCOUNT))
			.claims(claims)
			.record(record(Det.CROSS_ACCOUNT, key, account, item, tradeId, null, effect, Det.baseConfidence(Det.CROSS_ACCOUNT), legacy,
				at, (DecisionRecord) accept.getRecords().get(0)))
			.build();
	}

	/** Other accounts offered for one sale, at most. */
	private static final int OTHER_ACCOUNTS = 4;

	/** What another account holds of the item, bought before a sale. */
	private static final class Elsewhere
	{
		final String account;
		/** Oldest first. */
		final List<Ledger.OpenUnits> lots = new ArrayList<>();
		long have;

		Elsewhere(String account)
		{
			this.account = account;
		}
	}

	/** The accounts holding units bought before {@code at} (and since {@code since}), most first; Investments stay out. */
	private List<Elsewhere> elsewhere(String account, ItemFacts f, long at, long since)
	{
		List<Elsewhere> out = new ArrayList<>();
		for (String other : accounts)
		{
			// the same group already shares its lots
			LedgerPosition p = other.equals(account) || f.group.contains(other) ? null : snap.position(other, f.itemId);
			if (p == null)
			{
				continue;
			}
			Elsewhere e = new Elsewhere(other);
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				if (u.availableAt < at && u.orderTime >= since && u.pool != Pool.MERCH)
				{
					e.lots.add(u);
					e.have += u.qty();
				}
			}
			if (e.have > 0)
			{
				e.lots.sort(java.util.Comparator.comparingLong((Ledger.OpenUnits u) -> u.orderTime).thenComparing(u -> u.ref));
				out.add(e);
			}
		}
		out.sort(java.util.Comparator.comparingLong((Elsewhere e) -> e.have).reversed().thenComparing(e -> e.account));
		return out;
	}

	/** "Bought on Alt": moves that account's units to the seller just before the sale, oldest first, as many as it needs. */
	private Choice boughtOn(String id, Elsewhere from, String account, int item, long qty, long proceeds, long tax, long at)
	{
		List<LedgerRecord> transfers = new ArrayList<>();
		long used = 0, cost = 0;
		boolean known = true;
		for (Ledger.OpenUnits u : from.lots)
		{
			long n = Math.min(u.qty(), qty - used);
			if (n <= 0)
			{
				break;
			}
			transfers.add(Guesses.transfer(from.account, account, item, u.ref, u.from, u.from + n, at - 1));
			used += n;
			known &= u.value() != null;
			cost += u.value() == null ? 0 : u.value() * n / u.qty();
		}
		Long effect = known ? Long.valueOf(proceeds * used / qty - tax * used / qty - cost) : null;
		return Choice.builder().id(id).label("Bought on " + accountNames.apply(from.account)).effect(part(used, qty))
			.profitDelta(effect).account(from.account).records(transfers).items(new int[]{item}).build();
	}

	/**
	 * When the first units of a sale sold. An order that takes hours is recorded in parts: what its answer brings (some kept
	 * before, another account's, a cost) has to be there for the first of them.
	 */
	private static long soldFrom(List<ItemFacts.Run> runs)
	{
		return runs.stream().mapToLong(r -> r.sale.orderTime).min().orElse(0);
	}

	/** "covers 3 of 5" when an answer has a buy for only part of a sale, else null. */
	private static String part(long used, long qty)
	{
		return used >= qty ? null : "covers " + UiFormat.qty(used) + " of " + UiFormat.qty(qty);
	}

	/** "No buy recorded for 60 of the 100 you sold." */
	private static String noBuy(ItemFacts f, String tradeId, long missing)
	{
		TradeRecord t = f.trades.get(tradeId);
		long sold = t == null ? missing : t.getFilledQty();
		return sold > missing ? "No buy recorded for " + UiFormat.qty(missing) + " of the " + UiFormat.qty(sold) + " you sold."
			: "No buy recorded for this sale.";
	}

	// ------------------------------------------------------------------ 4. remaining missing buys

	private Suggestion missingBuy(String account, ItemFacts f, String tradeId, List<ItemFacts.Run> runs)
	{
		int item = f.itemId;
		long qty = 0, proceeds = 0, tax = 0, at = 0;
		for (ItemFacts.Run r : runs)
		{
			qty += r.qty();
			proceeds += r.proceeds();
			tax += r.tax();
			at = Math.max(at, r.sale.orderTime);
		}
		LedgerPosition pos = snap.position(account, item);
		if (!f.everBought() && (pos == null || pos.getHeldQty() == 0) && !heldElsewhere(account, item))
		{
			producedSkipped++;
			return null; // produced items: no profit by default, never in Unresolved (decision 4)
		}
		String name = names.apply(item);
		List<Choice> choices = new ArrayList<>();
		String guessChoice = null;
		Confidence conf = null;
		String guessText = null;
		Long guessEffect = null;
		StringBuilder saw = new StringBuilder(noBuy(f, tradeId, qty));
		List<Suggestion.Claim> claims = new ArrayList<>();
		// a) Kept units bought before the sale
		if (pos != null)
		{
			List<LedgerRecord> moves = new ArrayList<>();
			long need = qty, used = 0, cost = 0, keptQty = 0, oldest = Long.MAX_VALUE, unit = 0;
			long from = soldFrom(runs);
			for (Ledger.OpenUnits u : pos.getOpenLots())
			{
				if (u.pool != Pool.PERSONAL || u.orderTime >= from)
				{
					continue;
				}
				keptQty += u.qty();
				if (need > 0)
				{
					long n = Math.min(need, u.qty());
					moves.add(Guesses.move(account, item, u.ref, u.from, u.from + n, Pool.FLIP, from - 1));
					claims.add(new Suggestion.Claim(account, item, n, u.ref));
					Long v = u.value();
					cost += v == null ? 0 : v * n / u.qty();
					unit = v == null ? 0 : v / u.qty();
					oldest = Math.min(oldest, u.orderTime);
					need -= n;
					used += n;
				}
			}
			if (used > 0)
			{
				long effect = proceeds * used / qty - tax * used / qty - cost;
				choices.add(Choice.builder().id(AnswerId.KEPT).label(qty == 1 ? "It was one I kept" : "They were some I kept")
					.effect(part(used, qty))
					.profitDelta(effect).account(account).records(moves).items(new int[]{item})
					.rule(Rule.builder().when(Rule.Predicate.builder().item(item).buy(false).account(account).build())
						.policy(PolicyType.SELL).addPool(Pool.FLIP).addPool(Pool.PERSONAL).build())
					.ruleText("Sales of " + name + " also use your Kept ones").build());
				guessChoice = AnswerId.KEPT;
				conf = Confidence.LIKELY;
				guessText = qty == 1 ? "One you kept" : "Some you kept";
				guessEffect = effect;
				saw.append(" You have ").append(UiFormat.qty(keptQty)).append(" in Kept (bought ")
					.append(UiFormat.duration(at - oldest)).append(" before at ").append(UiFormat.price(unit)).append(keptQty == 1 ? ")" : " each)");
			}
		}
		// b) a re-buy after the sale: a reverse flip
		ItemFacts.BuyOrder rebuy = rebuy(f, account, at, qty, proceeds);
		if (rebuy != null)
		{
			boolean open = isOpen(account, item, rebuy.refs());
			boolean lowFreq = f.tradeCount(account) <= Det.REVERSE_MAX_TRADES && !recipes.isRecipeItem(item);
			long effect = proceeds - tax - rebuy.spent;
			List<LedgerRecord> swaps = new ArrayList<>();
			for (ItemFacts.Run r : runs)
			{
				swaps.add(Guesses.swapReverse(account, item, r.sale.ref(), r.from, r.to, rebuy.refs(), !open));
			}
			choices.add(Choice.builder().id(Det.REVERSE).label("I sold first, then bought it back")
				.effect(open ? null : "changes the later sale too")
				.profitDelta(effect).account(account).records(swaps).items(new int[]{item}).build());
			String gap = UiFormat.duration(rebuy.orderTime() - at);
			saw.append(guessChoice == null ? " You" : ", and you").append(" bought ").append(UiFormat.qty(rebuy.qty))
				.append(" again ").append(gap).append(" later");
			if (guessChoice == null)
			{
				guessChoice = Det.REVERSE;
				conf = open && lowFreq ? Confidence.LIKELY : Confidence.MAYBE;
				guessText = "Sold first, bought back " + gap + " later";
				guessEffect = effect;
			}
		}
		if (saw.charAt(saw.length() - 1) != '.')
		{
			saw.append('.');
		}
		if (guessChoice == null)
		{
			saw.append(f.buys.isEmpty() ? " It was never bought on this account." : " Your earlier buys went to other sales.");
		}
		int offered = 0;
		for (Elsewhere e : elsewhere(account, f, soldFrom(runs), Long.MIN_VALUE))
		{
			if (offered++ < OTHER_ACCOUNTS)
			{
				choices.add(boughtOn(AnswerId.ACCOUNT + ":" + e.account, e, account, item, qty, proceeds, tax, soldFrom(runs)));
			}
		}
		choices.add(costChoice(account, item, runs));
		choices.add(leave(account, item, Det.MISSING_BUY));
		String key = SuggestionRecord.key(Det.MISSING_BUY, item, Collections.singletonList(tradeId));
		Choice g = null;
		for (Choice c : choices)
		{
			if (c.getId().equals(guessChoice))
			{
				g = c;
			}
		}
		boolean legacy = runs.get(0).sale.legacy();
		Suggestion.SuggestionBuilder b = base(Det.MISSING_BUY, item, at)
			.qty(qty).uncovered(qty).stake(proceeds)
			.saleLine("sold " + UiFormat.qty(qty) + UiFormat.DOT + UiFormat.gp(proceeds) + UiFormat.DOT + day(at))
			.guessText(guessText).whatWeSaw(saw.toString())
			.group(name).guessChoice(guessChoice).choices(choices).claims(claims);
		return b.record(record(Det.MISSING_BUY, key, account, item, tradeId, null, guessEffect,
			conf == null ? Confidence.MAYBE : conf, legacy, at,
			g == null || g.getRecords().isEmpty() ? null : (DecisionRecord) g.getRecords().get(0))).build();
	}

	private boolean heldElsewhere(String account, int item)
	{
		for (String a : accounts)
		{
			if (!a.equals(account) && snap.position(a, item) != null)
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * The first buy order of the same quantity, cheaper, placed after the sale and done within 7 days of it. Either can be
	 * recorded in parts: orders are compared, whole. One that is still buying says nothing yet.
	 *
	 * @param soldAt the last of the sale
	 */
	private static ItemFacts.BuyOrder rebuy(ItemFacts f, String account, long soldAt, long qty, long proceeds)
	{
		long saleUnit = proceeds / qty;
		for (ItemFacts.BuyOrder b : f.buyOrders())
		{
			ItemFacts.Fill first = b.parts.get(0);
			if (!account.equals(first.account()) || first.orderTime <= soldAt)
			{
				continue;
			}
			if (b.orderTime() - soldAt > Det.REVERSE_WINDOW)
			{
				break;
			}
			TradeRecord t = b.trade();
			boolean placedAfter = t != null && t.getCreatedAt() > 0 ? t.getCreatedAt() > soldAt
				: first.orderTime - soldAt >= Det.REVERSE_MIN_GAP;
			boolean buying = t != null && t.getState() == TradeState.ACTIVE && t.getFilledQty() < t.getTotalQty();
			if (placedAfter && !buying && b.qty == qty && b.unit() < saleUnit)
			{
				return b;
			}
		}
		return null;
	}

	/** Whether any of the lots still has units. */
	private boolean isOpen(String account, int item, List<String> refs)
	{
		LedgerPosition p = snap.position(account, item);
		if (p == null)
		{
			return false;
		}
		for (Ledger.OpenUnits u : p.getOpenLots())
		{
			if (refs.contains(u.ref))
			{
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ 6. reverse-flip candidates (paired sales)

	/**
	 * The analysis' narrow tier: a sale paired with a buy >= 30 days old, followed within 7 days by a cheaper re-buy of
	 * the same quantity placed after it and still held (or held >= 30 days), on an item traded <= 20 times and not in
	 * any recipe.
	 */
	private Suggestion reverse(String account, ItemFacts f, String tradeId, List<ItemFacts.Run> runs)
	{
		int item = f.itemId;
		if (f.tradeCount(account) > Det.REVERSE_MAX_TRADES || recipes.isRecipeItem(item))
		{
			return null;
		}
		long qty = 0, proceeds = 0, tax = 0, at = 0;
		for (ItemFacts.Run r : runs)
		{
			qty += r.qty();
			proceeds += r.proceeds();
			tax += r.tax();
			at = Math.max(at, r.sale.orderTime);
		}
		ItemFacts.BuyOrder b = rebuy(f, account, at, qty, proceeds);
		if (b == null)
		{
			return null;
		}
		boolean open = isOpen(account, item, b.refs());
		boolean heldLong = open;
		for (ItemFacts.Fill part : b.parts)
		{
			for (TransactionRecord x : f.usersOf(part.ref()))
			{
				heldLong |= x.getClosedAt() - part.orderTime >= Det.OLD_BASIS;
			}
		}
		if (!heldLong)
		{
			return null;
		}
		Long current = currentProfit(runs);
		long newProfit = proceeds - tax - b.spent;
		Long effect = current == null ? null : newProfit - current;
		List<LedgerRecord> swaps = new ArrayList<>();
		for (ItemFacts.Run r : runs)
		{
			swaps.add(Guesses.swapReverse(account, item, r.sale.ref(), r.from, r.to, b.refs(), !open));
		}
		String gap = UiFormat.duration(b.orderTime() - at);
		String key = SuggestionRecord.key(Det.REVERSE, item, Arrays2.of(tradeId, b.parts.get(0).f.getTradeId()));
		Choice accept = Choice.builder().id(Det.REVERSE).label("I sold first, then bought it back")
			.profitDelta(effect).account(account).records(swaps)
			.items(new int[]{item}).build();
		Choice keep = Choice.builder().id(AnswerId.LEAVE).label("It was a regular flip").effect("keeps the profit as it is")
			.account(account).items(new int[]{item})
			.rule(Rule.builder().when(Rule.Predicate.builder().item(item).account(account).detector(Det.REVERSE).build()).dismiss(true).build())
			.ruleText("Don't ask about reverse flips of " + names.apply(item)).build();
		boolean legacy = runs.get(0).sale.legacy();
		return base(Det.REVERSE, item, at)
			.qty(qty).stake(effect == null ? proceeds : Math.abs(effect))
			.saleLine("sold " + UiFormat.qty(qty) + UiFormat.DOT + UiFormat.gp(proceeds) + UiFormat.DOT + day(at))
			.guessText("Sold first, bought back " + gap + " later")
			.whatWeSaw("We counted this sale against a buy from " + UiFormat.duration(at - oldestOf(f, runs)) + " before. You bought "
				+ UiFormat.qty(b.qty) + " back " + gap + " later for less.")
			.group(names.apply(item)).guessChoice(Det.REVERSE).choice(accept).choice(keep)
			.record(record(Det.REVERSE, key, account, item, tradeId, b.parts.get(0).f.getTradeId(), effect, Confidence.LIKELY, legacy, at,
				(DecisionRecord) swaps.get(0)))
			.build();
	}

	// ================================================================== phase 2: long-held lots

	/**
	 * Flip-stock lots held at least 30 days, one suggestion per account and item, skipping the units phase 1's guesses
	 * would use (recipe inputs, transferred or Kept lots): the analysis found most long-held cost is unrecorded recipe
	 * inputs, so this runs after recipes.
	 */
	public List<Suggestion> stale(List<Suggestion.Claim> claims)
	{
		return stale(claims, null, null);
	}

	/** {@link #stale(List)} of one account and item only (null = all). */
	public List<Suggestion> stale(List<Suggestion.Claim> claims, String onlyAccount, Integer onlyItem)
	{
		ClaimTotals t = new ClaimTotals();
		claims.forEach(t::add);
		return stale(t, onlyAccount, onlyItem);
	}

	/**
	 * What phase 1's guesses claim, summed: units of the oldest lots per account and item, and units per lot. The
	 * service keeps these totals between passes (a rescan of a long-held row needs them), not the claims themselves.
	 */
	static final class ClaimTotals
	{
		final Map<AccountItem, Long> oldest = new HashMap<>();
		final Map<String, Long> byRef = new HashMap<>();
		/** The account+item whose lot each claimed ref is (a claim names its lot's owner). */
		final Map<String, AccountItem> owners = new HashMap<>();

		void add(Suggestion.Claim c)
		{
			AccountItem k = AccountItem.of(c.getAccount(), c.getItemId());
			if (c.getRef() == null)
			{
				oldest.merge(k, c.getUnits(), Long::sum);
			}
			else
			{
				byRef.merge(c.getRef(), c.getUnits(), Long::sum);
				owners.put(c.getRef(), k);
			}
		}

		/** The account+items whose claimed units differ from {@code before}'s (their long-held rows may change). */
		Set<AccountItem> changedSince(ClaimTotals before)
		{
			Set<AccountItem> out = new java.util.TreeSet<>();
			Set<AccountItem> keys = new HashSet<>(oldest.keySet());
			keys.addAll(before.oldest.keySet());
			for (AccountItem k : keys)
			{
				if (!java.util.Objects.equals(oldest.get(k), before.oldest.get(k)))
				{
					out.add(k);
				}
			}
			Set<String> refs = new HashSet<>(byRef.keySet());
			refs.addAll(before.byRef.keySet());
			for (String r : refs)
			{
				if (!java.util.Objects.equals(byRef.get(r), before.byRef.get(r)))
				{
					AccountItem k = owners.containsKey(r) ? owners.get(r) : before.owners.get(r);
					if (k != null)
					{
						out.add(k);
					}
				}
			}
			return out;
		}
	}

	/** {@link #stale(List, String, Integer)} of some account+items only. */
	List<Suggestion> stale(ClaimTotals totals, Set<AccountItem> only)
	{
		List<Suggestion> out = new ArrayList<>();
		for (AccountItem k : only)
		{
			LedgerPosition p = snap.position(k.getAccount(), k.getItem());
			Suggestion s = p == null ? null : staleItem(k.getAccount(), p, totals.oldest.getOrDefault(k, 0L), totals.byRef);
			if (s != null)
			{
				add(out, s);
			}
		}
		return out;
	}

	/** {@link #stale(List, String, Integer)} with the claims already summed. */
	List<Suggestion> stale(ClaimTotals totals, String onlyAccount, Integer onlyItem)
	{
		Map<AccountItem, Long> oldestClaims = totals.oldest;
		Map<String, Long> refClaims = totals.byRef;
		List<Suggestion> out = new ArrayList<>();
		for (Map.Entry<String, Map<Integer, LedgerPosition>> ea : snap.getPositions().entrySet())
		{
			String account = ea.getKey();
			if (onlyAccount != null && !onlyAccount.equals(account))
			{
				continue;
			}
			for (LedgerPosition p : ea.getValue().values())
			{
				if (onlyItem != null && onlyItem != p.getItemId())
				{
					continue;
				}
				Suggestion s = staleItem(account, p, oldestClaims.getOrDefault(AccountItem.of(account, p.getItemId()), 0L), refClaims);
				if (s != null)
				{
					add(out, s);
				}
			}
		}
		return out;
	}

	private Suggestion staleItem(String account, LedgerPosition p, long skip, Map<String, Long> refClaims)
	{
		int item = p.getItemId();
		List<Ledger.OpenUnits> lots = new ArrayList<>();
		List<long[]> ranges = new ArrayList<>();
		long qty = 0, cost = 0, oldest = Long.MAX_VALUE;
		boolean costKnown = true;
		for (Ledger.OpenUnits u : p.getOpenLots())
		{
			if (u.pool != null && u.pool != Pool.FLIP)
			{
				continue;
			}
			long from = u.from + Math.min(u.qty(), refClaims.getOrDefault(u.ref, 0L));
			long take = Math.min(skip, u.to - from);
			skip -= take;
			from += take;
			if (from >= u.to || now - u.orderTime < Det.STALE_AGE)
			{
				continue;
			}
			lots.add(u);
			ranges.add(new long[]{from, u.to});
			qty += u.to - from;
			Long v = u.value();
			if (v == null)
			{
				costKnown = false;
			}
			else
			{
				cost += v * (u.to - from) / u.qty();
			}
			oldest = Math.min(oldest, u.orderTime);
		}
		if (lots.isEmpty())
		{
			return null;
		}
		String name = names.apply(item);
		Integer limit = limits.apply(item);
		boolean big = cost >= Det.INVEST_MIN_COST || (limit != null && limit > 0 && qty >= (long) Det.INVEST_LIMITS * limit);
		String anchor = ItemFacts.tradeIdOf(lots.get(0).ref);
		String key = SuggestionRecord.key(Det.STALE, item, Collections.singletonList(anchor));
		Long value = valueNow(item, qty);
		List<Choice> choices = new ArrayList<>();
		choices.add(moveChoice(AnswerId.INVEST, "Move to Investments", "I'm holding it long term", account, item, lots, ranges, Pool.MERCH, qty, name));
		choices.add(moveChoice(AnswerId.KEPT_POOL, "Move to Kept", "I use it", account, item, lots, ranges, Pool.PERSONAL, qty, name));
		// old stock from before 2.0 used up: the loss dated at the item's last 1.x trade, as the upgrade's answer does
		long[] usedAt = new long[lots.size()];
		for (int i = 0; i < lots.size(); i++)
		{
			usedAt[i] = legacyLot(account, lots.get(i)) ? Guesses.usedUpAt(lots.get(i), p.getLastFactAt(), legacyUntil.get(account)) : 0;
		}
		boolean dated = false;
		for (long t : usedAt)
		{
			dated |= t > 0;
		}
		choices.add(writeoffChoice(AnswerId.USED, "Used up or lost", dated ? "counts the cost, on its last 1.x trade" : "counts the cost", account, item, lots,
			ranges, WriteoffMode.LOSS, "consumed", usedAt, costKnown ? -cost : null, Rule.builder().when(Rule.Predicate.builder().item(item).buy(true).account(account).build())
				.policy(PolicyType.CONSUMED).build(), "Future " + name + " buys are used up"));
		// bought before 2.0 and sold or used where the plugin didn't see it (a recipe it never recorded, another client):
		// closed with no profit change, dated like used up
		choices.add(writeoffChoice(AnswerId.OUTSIDE, "Gone, don't count it", "sold or used elsewhere", account, item, lots,
			ranges, WriteoffMode.CLOSE, Det.OUTSIDE, dated ? usedAt : null, 0L, null, null));
		choices.add(Choice.builder().id(AnswerId.LEAVE).label("Still flipping it").effect("stays in Flip stock")
			.account(account).items(new int[]{item})
			.rule(Rule.builder().when(Rule.Predicate.builder().item(item).account(account).detector(Det.STALE).build()).dismiss(true).build())
			.ruleText("Don't ask about " + name + " you hold").build());
		String guess = big ? AnswerId.INVEST : AnswerId.KEPT_POOL;
		boolean legacy = legacyLot(account, lots.get(0));
		String held = UiFormat.duration(now - oldest);
		return base(Det.STALE, item, oldest)
			.qty(qty).stake(cost).valueNow(value)
			.saleLine(UiFormat.qty(qty) + " held" + UiFormat.DOT + "cost " + UiFormat.gp(cost) + UiFormat.DOT + held)
			.guessText(big ? "An investment" : "Yours to keep")
			.whatWeSaw("Still in Flip stock" + (value == null ? "" : ", worth " + UiFormat.gp(value) + " now") + ". "
				+ (big ? "That's a lot to hold for a flip." : "Maybe you use it, or it's gone."))
			.group(name).guessChoice(guess).choices(choices)
			.record(record(Det.STALE, key, account, item, anchor, null, 0L, Det.baseConfidence(Det.STALE), legacy, oldest,
				(DecisionRecord) choices.get(big ? 0 : 1).getRecords().get(0)))
			.build();
	}

	private Choice moveChoice(String id, String label, String note, String account, int item, List<Ledger.OpenUnits> lots,
		List<long[]> ranges, Pool pool, long qty, String name)
	{
		List<LedgerRecord> recs = new ArrayList<>();
		for (int i = 0; i < lots.size(); i++)
		{
			recs.add(Guesses.move(account, item, lots.get(i).ref, ranges.get(i)[0], ranges.get(i)[1], pool, 0));
		}
		return Choice.builder().id(id).label(label).effect(note)
			.profitDelta(0L).account(account).records(recs).items(new int[]{item})
			.rule(Rule.builder().when(Rule.Predicate.builder().item(item).buy(true).account(account).build()).policy(PolicyType.POOL)
				.pool(pool).build())
			.ruleText("Future " + name + " buys go to " + pool.label()).build();
	}

	/** @param at each lot's write-off time (0 = when answered), or null */
	private Choice writeoffChoice(String id, String label, String note, String account, int item, List<Ledger.OpenUnits> lots,
		List<long[]> ranges, WriteoffMode mode, String why, long[] at, Long effect, Rule rule, String ruleText)
	{
		List<LedgerRecord> recs = new ArrayList<>();
		for (int i = 0; i < lots.size(); i++)
		{
			recs.add(Guesses.writeoff(account, item, lots.get(i).ref, ranges.get(i)[0], ranges.get(i)[1], mode, why,
				at == null ? 0 : at[i]));
		}
		return Choice.builder().id(id).label(label).effect(note).profitDelta(effect).account(account).records(recs).items(new int[]{item}).rule(rule)
			.ruleText(ruleText).build();
	}

	// ================================================================== shared

	private Suggestion.SuggestionBuilder base(String det, int item, long at)
	{
		return Suggestion.builder().kind(kind(det)).itemName(names.apply(item)).atMs(at);
	}

	private static UnresolvedKind kind(String det)
	{
		return Det.kind(det);
	}

	private SuggestionRecord record(String det, String key, String account, int item, String anchor, String anchor2, Long gp,
		Confidence conf, boolean legacy, long at, DecisionRecord guess)
	{
		SuggestionRecord.SuggestionRecordBuilder b = SuggestionRecord.builder().key(key).detector(det).itemId(item).account(account)
			.anchor(anchor).gp(gp).confidence(conf).origin(legacy ? Origin.MIGRATION : Origin.LIVE).createdAt(at)
			.guess(guess == null ? null : guess.toBuilder().id(null).build());
		if (anchor2 != null)
		{
			b.anchor(anchor2);
		}
		return b.build();
	}

	private Choice costChoice(String account, int item, List<ItemFacts.Run> runs)
	{
		return Choice.builder().id(AnswerId.COST).label("I know what it cost").account(account).input(Choice.Input.COST).soldFrom(soldFrom(runs))
			.items(new int[]{item}).build();
	}

	private Choice leave(String account, int item, String det)
	{
		return leave(account, item, det, "Not a flip, or not sure", "stays out of profit");
	}

	private Choice leave(String account, int item, String det, String label, String effect)
	{
		return Choice.builder().id(AnswerId.LEAVE).label(label).effect(effect)
			.account(account).items(new int[]{item})
			.rule(Rule.builder().when(Rule.Predicate.builder().item(item).account(account).detector(det).build()).dismiss(true).build())
			.ruleText("Don't ask about " + names.apply(item) + " sales like this").build();
	}

	private Long valueNow(int item, long qty)
	{
		Long u = prices.unitValue(item, now);
		return u == null ? null : qty * (u - Tax.taxFor(item, u, now));
	}

	private boolean legacyTrade(ItemFacts f, String tradeId)
	{
		for (ItemFacts.Fill x : f.fills.values())
		{
			if (x.f.getTradeId().equals(tradeId))
			{
				return x.legacy();
			}
		}
		return false;
	}

	/** Lots don't carry their fill's quality: a lot ordered before the account's last converted fill is pre-2.0. */
	private boolean legacyLot(String account, Ledger.OpenUnits lot)
	{
		Long until = legacyUntil.get(account);
		return until != null && lot.orderTime <= until;
	}

	private String shortName(int item)
	{
		String n = names.apply(item);
		if (n.indexOf(" (") > 0)
		{
			return n; // "Torva platebody (damaged)": the variant matters
		}
		String[] words = n.split(" ");
		return words.length > 2 ? words[words.length - 1].toLowerCase(Locale.ROOT) : n;
	}

	private static String lowerFirst(String s)
	{
		return s.isEmpty() ? s : Character.toLowerCase(s.charAt(0)) + s.substring(1);
	}

	private String day(long at)
	{
		return DAY.format(Instant.ofEpochMilli(at).atZone(zone));
	}

	private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH);

	/** Tiny list helper (Java 11 has List.of, but keys need mutable copies). */
	static final class Arrays2
	{
		static List<String> of(String a, String b)
		{
			List<String> l = new ArrayList<>(2);
			l.add(a);
			l.add(b);
			return l;
		}
	}
}
