package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.Qty;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeComponent;
import com.flippingutilities.v2.unresolved.Det;
import com.flippingutilities.v2.unresolved.Guesses;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * The upgrade's one early answer (W4, "answers at upgrade time"): items bought over a year ago that the recalculated
 * history never sold. They would all land in Unresolved › Older than 2.0 as long-held stock, the largest group of a
 * long history (over a thousand rows on the biggest corpus file). The wizard offers one row for the whole group:
 * keep as stock (don't ask), sold or used elsewhere (closed, no profit change), used up (a loss of what they cost;
 * not offered when that loss is out of scale, {@link #lossOutOfScale}) or decide later (the default: nothing
 * written, the rows wait in Unresolved as before).
 *
 * <p>Units that are recipe parts of products the account sold without a buy ({@link #reserved}) are left out of the
 * group: they wait in Unresolved, whose recipe guesses link them to those sales.</p>
 *
 * <p>The answer is exactly the Unresolved sidebar's answer for each item of the group ("Keep it as Flip stock",
 * "Sold or used elsewhere" or "Used up" on the long-held row: same lots, same suggestion key), written during the
 * upgrade's first derivation ({@link Migrator#fileByMonth}) on each component's ledger as it is replayed
 * ({@link LedgerEngine#answerOnRebuild}), so it costs no read or replay of its own: a few seconds on the largest
 * history.</p>
 */
@Slf4j
public final class OldStock
{
	public enum Answer
	{
		LATER, KEEP, USED, CLOSE
	}

	/** "Over a year ago": the oldest bucket of the Unresolved sidebar's long-held rows. */
	public static final long AGE = 365 * Migrator.DAY_MS;
	/** Fewer items than this aren't a large group: the wizard doesn't ask, Unresolved lists them as usual. */
	public static final int MIN_ITEMS = 10;
	/**
	 * A loss under this is never out of scale ({@link #lossOutOfScale}): a small group on an account that made little
	 * (or lost) can still be used up.
	 */
	public static final long LOSS_FLOOR = Det.LOSS_FLOOR;
	/** Write-off reason of "Sold or used elsewhere" (closed, no profit change), the long-held row's answer. */
	public static final String OUTSIDE = Det.OUTSIDE;

	/**
	 * Whether booking {@code loss} as a loss is absurd for an account whose (recalculated) all-time profit is
	 * {@code allTime}: it is more than everything the account ever made (and over {@link #LOSS_FLOOR}). A loss that
	 * large means the units were sold or used without the plugin seeing it (on the largest history, 2.78T against
	 * 29.3B), so "used up" and "count as a loss" aren't offered for it.
	 */
	public static boolean lossOutOfScale(long loss, long allTime)
	{
		return Det.lossOutOfScale(loss, allTime);
	}

	/** The one line shown instead of the loss answers when {@link #lossOutOfScale}. */
	public static String outOfScaleReason(long loss, long allTime, String what)
	{
		return Det.outOfScaleReason(loss, allTime, what);
	}

	/**
	 * The wizard's answer with what it needs from the dry run: the units of each item kept for recipes
	 * ({@link #reserved}), so the real conversion answers exactly the group the wizard showed.
	 */
	@Value
	public static class Plan
	{
		Answer answer;
		Map<Integer, Long> reserved;

		public static Plan of(Answer a)
		{
			return new Plan(a == null ? Answer.LATER : a, Collections.emptyMap());
		}

		public static Plan of(Answer a, Summary s)
		{
			return new Plan(a == null ? Answer.LATER : a, s == null ? Collections.emptyMap() : s.getReserved());
		}
	}

	/**
	 * The group in the wizard: items, units and what they cost (known costs only), and when each lot was bought (used
	 * up, each lot's loss is dated at its item's last trade): {@code boughtAt[i]} (that date) with {@code lotCost[i]},
	 * oldest first. {@code partsItems}/{@code partsQty}/{@code partsCost}: the old units left out because they are
	 * recipe parts of products sold without a buy ({@link #reserved}), and {@code reserved} the units per item.
	 */
	@Value
	public static class Summary
	{
		int items;
		long qty;
		long cost;
		long[] boughtAt;
		long[] lotCost;
		int partsItems;
		long partsQty;
		long partsCost;
		Map<Integer, Long> reserved;

		public Summary(int items, long qty, long cost)
		{
			this(items, qty, cost, new long[0], new long[0]);
		}

		public Summary(int items, long qty, long cost, long[] boughtAt, long[] lotCost)
		{
			this(items, qty, cost, boughtAt, lotCost, 0, 0, 0, Collections.emptyMap());
		}

		public Summary(int items, long qty, long cost, long[] boughtAt, long[] lotCost, int partsItems, long partsQty,
			long partsCost, Map<Integer, Long> reserved)
		{
			this.items = items;
			this.qty = qty;
			this.cost = cost;
			this.boughtAt = boughtAt;
			this.lotCost = lotCost;
			this.partsItems = partsItems;
			this.partsQty = partsQty;
			this.partsCost = partsCost;
			this.reserved = reserved;
		}

		/** Cost of the lots bought in {@code [from, to)}: the loss "used up" puts in that period. */
		public long costBoughtIn(long from, long to)
		{
			if (boughtAt.length == 0)
			{
				return from == Long.MIN_VALUE ? cost : 0; // no dates (a test summary): all of it in all time
			}
			long c = 0;
			for (int i = 0; i < boughtAt.length; i++)
			{
				c += boughtAt[i] >= from && boughtAt[i] < to ? lotCost[i] : 0;
			}
			return c;
		}

		/** Whether "used up" would book an absurd loss for an account whose all-time profit is {@code allTime}. */
		public boolean usedUpOutOfScale(long allTime)
		{
			return lossOutOfScale(cost, allTime);
		}
	}

	/** One item of the group: its long-held lots (the units of each in {@link #ranges}), as the sidebar's row has them. */
	static final class Item
	{
		final int itemId;
		final String key;
		final List<Ledger.OpenUnits> lots = new ArrayList<>();
		final List<long[]> ranges = new ArrayList<>();
		/** The item's last fact: used up is dated then ({@link Guesses#usedUpAt}). */
		Long lastFactAt;
		long qty;
		long cost;
		/** Old units left out as recipe parts, and their cost. */
		long partsQty;
		long partsCost;

		Item(int itemId, String key)
		{
			this.itemId = itemId;
			this.key = key;
		}
	}

	private OldStock()
	{
	}

	/**
	 * Units of each item to keep for recipes: for every product the account sold without a buy ({@code missing}: item →
	 * units), what the catalog's recipes making it need of each input (the most any one recipe needs, rounded up),
	 * summed over the products. Units the Unresolved recipe guesses would use; the wizard leaves them out of the group.
	 */
	public static Map<Integer, Long> reserved(Map<Integer, Long> missing, RecipeCatalog catalog)
	{
		Map<Integer, Long> out = new HashMap<>();
		if (catalog == null || missing == null)
		{
			return out;
		}
		for (Map.Entry<Integer, Long> e : missing.entrySet())
		{
			long sold = e.getValue() == null ? 0 : e.getValue();
			if (sold <= 0)
			{
				continue;
			}
			Map<Integer, Long> need = new HashMap<>();
			for (CatalogRecipe r : catalog.producersOf(e.getKey()))
			{
				Qty made = r.outputQty(e.getKey());
				if (made == null || !made.isPositive())
				{
					continue;
				}
				for (RecipeComponent in : r.getInputs())
				{
					if (in.isCoins() || !in.getQty().isPositive() || in.getItemId() == e.getKey())
					{
						continue;
					}
					double units = Math.ceil(sold * in.getQty().toDouble() / made.toDouble());
					long u = units >= Long.MAX_VALUE / 4 ? Long.MAX_VALUE / 4 : (long) units;
					need.merge(in.getItemId(), u, Math::max);
				}
			}
			need.forEach((item, u) -> out.merge(item, u, (a, b) -> Math.min(Long.MAX_VALUE / 4, a + b)));
		}
		return out;
	}

	/**
	 * The account's items whose oldest Flip lot is over a year old at {@code now}, each with every Flip lot held long
	 * enough to be flagged (the sidebar's long-held row: lots over {@link Det#STALE_AGE}).
	 */
	static List<Item> find(LedgerSnapshot snap, String account, long now)
	{
		return find(snap, account, now, Collections.emptyMap());
	}

	static List<Item> find(LedgerSnapshot snap, String account, long now, Map<Integer, Long> reserved)
	{
		Map<Integer, LedgerPosition> positions = snap.getPositions().get(account);
		return positions == null ? new ArrayList<>() : find(positions.values(), now, reserved);
	}

	/**
	 * {@link #find} on some positions of one account (a component's, during the upgrade's derivation). The oldest
	 * {@code reserved} units of each item are skipped, as the sidebar's long-held row skips the units recipe guesses
	 * claim (they take the oldest units). An item whose old units are all skipped is still returned (empty) when it
	 * had some, so the wizard can count what went to Unresolved.
	 */
	static List<Item> find(java.util.Collection<LedgerPosition> positions, long now, Map<Integer, Long> reserved)
	{
		List<Item> out = new ArrayList<>();
		for (LedgerPosition p : positions)
		{
			Item it = null;
			long oldest = Long.MAX_VALUE;
			long skip = reserved.getOrDefault(p.getItemId(), 0L);
			long partsQty = 0, partsCost = 0;
			boolean oldParts = false;
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				if (u.pool != null && u.pool != Pool.FLIP || u.from >= u.to)
				{
					continue;
				}
				long take = Math.min(skip, u.to - u.from);
				skip -= take;
				long from = u.from + take;
				if (now - u.orderTime < Det.STALE_AGE)
				{
					continue;
				}
				Long v = u.value();
				if (take > 0)
				{
					partsQty += take;
					partsCost += v == null ? 0 : v * take / u.qty();
					oldParts |= now - u.orderTime >= AGE;
				}
				if (from >= u.to)
				{
					continue;
				}
				if (it == null)
				{
					it = new Item(p.getItemId(), SuggestionRecord.key(Det.STALE, p.getItemId(),
						Collections.singletonList(Refs.id(u.ref))));
				}
				it.lots.add(u);
				it.ranges.add(new long[]{from, u.to});
				it.qty += u.to - from;
				it.cost += v == null ? 0 : (from == u.from ? v : v * (u.to - from) / u.qty());
				oldest = Math.min(oldest, u.orderTime);
			}
			if (it != null && now - oldest >= AGE)
			{
				it.lastFactAt = p.getLastFactAt();
				it.partsQty = partsQty;
				it.partsCost = partsCost;
				out.add(it);
			}
			else if (oldParts)
			{
				Item parts = new Item(p.getItemId(), null);
				parts.partsQty = partsQty;
				parts.partsCost = partsCost;
				out.add(parts);
			}
		}
		out.sort(java.util.Comparator.comparingInt(i -> i.itemId));
		return out;
	}

	/** The wizard's row, or null when the group isn't large enough to ask about. */
	public static Summary summary(LedgerSnapshot snap, String account, long now)
	{
		return summary(snap, account, now, Collections.emptyMap());
	}

	/** {@link #summary} with the units kept for recipes ({@link #reserved}). */
	public static Summary summary(LedgerSnapshot snap, String account, long now, Map<Integer, Long> reserved)
	{
		List<Item> found = find(snap, account, now, reserved);
		List<Item> items = new ArrayList<>();
		int partsItems = 0;
		long partsQty = 0, partsCost = 0;
		for (Item i : found)
		{
			if (i.partsQty > 0)
			{
				partsItems++;
				partsQty += i.partsQty;
				partsCost += i.partsCost;
			}
			if (i.key != null)
			{
				items.add(i);
			}
		}
		if (items.size() < MIN_ITEMS)
		{
			return null;
		}
		long qty = 0;
		long cost = 0;
		List<long[]> lots = new ArrayList<>();
		for (Item i : items)
		{
			qty += i.qty;
			cost += i.cost;
			for (int k = 0; k < i.lots.size(); k++)
			{
				Ledger.OpenUnits u = i.lots.get(k);
				long[] r = i.ranges.get(k);
				Long v = u.value();
				lots.add(new long[]{Guesses.usedUpAt(u, i.lastFactAt, null), v == null ? 0 : v * (r[1] - r[0]) / u.qty()});
			}
		}
		lots.sort(java.util.Comparator.comparingLong(l -> l[0]));
		long[] at = new long[lots.size()];
		long[] c = new long[lots.size()];
		for (int k = 0; k < lots.size(); k++)
		{
			at[k] = lots.get(k)[0];
			c[k] = lots.get(k)[1];
		}
		return new Summary(items.size(), qty, cost, at, c, partsItems, partsQty, partsCost,
			reserved == null ? Collections.emptyMap() : Collections.unmodifiableMap(new HashMap<>(reserved)));
	}

	/** One item's answer, as the sidebar writes it for its long-held row. */
	private static List<LedgerRecord> records(Item i, String account, Answer a, long now, Supplier<String> ids)
	{
		List<LedgerRecord> templates = new ArrayList<>();
		if (a == Answer.KEEP)
		{
			templates.add(Guesses.dismiss(account, i.itemId, i.key));
		}
		else
		{
			boolean close = a == Answer.CLOSE;
			for (int k = 0; k < i.lots.size(); k++)
			{
				Ledger.OpenUnits u = i.lots.get(k);
				long[] r = i.ranges.get(k);
				// dated at the item's last trade: a loss of then, not of the upgrade's month
				templates.add(Guesses.writeoff(account, i.itemId, u.ref, r[0], r[1], close ? WriteoffMode.CLOSE : WriteoffMode.LOSS,
					close ? OUTSIDE : "consumed", Guesses.usedUpAt(u, i.lastFactAt, null)));
			}
		}
		return Guesses.finish(templates, i.key, ids, now, Origin.MIGRATION, false);
	}

	/**
	 * The answer made during the upgrade's first derivation ({@link LedgerEngine#answerOnRebuild}): each component's
	 * items of the group, answered on the component's ledger right after its replay: the same lots and records as the
	 * sidebar's answer on the derived account. {@link #items} counts the group's items, for {@link #MIN_ITEMS}.
	 */
	static final class Answerer implements LedgerEngine.RebuildAnswer
	{
		private final String account;
		private final Answer answer;
		private final Map<Integer, Long> reserved;
		private final long now;
		private final Supplier<String> ids;
		int items;

		Answerer(String account, Plan plan, long now, Supplier<String> ids)
		{
			this.account = account;
			this.answer = plan.getAnswer();
			this.reserved = plan.getReserved();
			this.now = now;
			this.ids = ids;
		}

		@Override
		public List<LedgerRecord> answer(String acct, List<LedgerPosition> positions)
		{
			if (!account.equals(acct))
			{
				return Collections.emptyList();
			}
			List<LedgerRecord> out = new ArrayList<>();
			for (Item i : find(positions, now, reserved))
			{
				if (i.key == null)
				{
					continue; // all its old units are recipe parts: left to Unresolved
				}
				items++;
				out.addAll(records(i, account, answer, now, ids));
			}
			return out;
		}
	}

	/**
	 * Opens {@code engine} on a just-converted account (its first derivation) with the answer: written on each
	 * component as it is derived, then journaled once every component is, when the group is large enough
	 * ({@link #MIN_ITEMS}), else taken back. Returns the items answered; a component whose answer the ledger refuses
	 * stays in Unresolved (logged), the upgrade goes on.
	 */
	static int answerDuringOpen(LedgerEngine engine, String account, Plan plan, long now, Supplier<String> ids)
	{
		Answerer answerer = new Answerer(account, plan, now, ids);
		engine.answerOnRebuild(answerer).join();
		engine.open().join();
		List<LedgerRecord> done = engine.finishRebuildAnswer(answerer.items >= MIN_ITEMS).join();
		return (int) done.stream().filter(r -> r instanceof com.flippingutilities.v2.model.DecisionRecord)
			.mapToInt(r -> ((com.flippingutilities.v2.model.DecisionRecord) r).getItemId()).distinct().count();
	}

	static int answerDuringOpen(LedgerEngine engine, String account, Answer a, long now, Supplier<String> ids)
	{
		return answerDuringOpen(engine, account, Plan.of(a), now, ids);
	}
}
