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
import com.flippingutilities.v2.unresolved.Det;
import com.flippingutilities.v2.unresolved.Guesses;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/**
 * The upgrade's one early answer (W4, "answers at upgrade time"): items bought over a year ago that the recalculated
 * history never sold. They would all land in Unresolved › Older than 2.0 as long-held stock, the largest group of a
 * long history (over a thousand rows on the biggest corpus file). The wizard offers one row for the whole group:
 * keep as stock (don't ask), used up (a loss of what they cost), or decide later (the default: nothing written, the
 * rows wait in Unresolved as before).
 *
 * <p>The answer is exactly the Unresolved sidebar's answer for each item of the group ("Keep it as Flip stock" or
 * "Used up" on the long-held row: same lots, same suggestion key), written during the upgrade's first derivation
 * ({@link Migrator#fileByMonth}) through the engine's prepared groups, so its cost stays a part of that derivation.</p>
 */
@Slf4j
public final class OldStock
{
	public enum Answer
	{
		LATER, KEEP, USED
	}

	/** "Over a year ago": the oldest bucket of the Unresolved sidebar's long-held rows. */
	public static final long AGE = 365 * Migrator.DAY_MS;
	/** Fewer items than this aren't a large group: the wizard doesn't ask, Unresolved lists them as usual. */
	public static final int MIN_ITEMS = 10;
	/** Groups prepared and written together, and the journal lines their kept components may hold (memory). */
	static final int CHUNK = 48;
	static final long KEEP_LINES = 60_000;

	/**
	 * The group in the wizard: items, units and what they cost (known costs only), and when each lot was bought (used
	 * up, each lot's loss is dated at its item's last trade): {@code boughtAt[i]} (that date) with {@code lotCost[i]},
	 * oldest first.
	 */
	@Value
	public static class Summary
	{
		int items;
		long qty;
		long cost;
		long[] boughtAt;
		long[] lotCost;

		public Summary(int items, long qty, long cost)
		{
			this(items, qty, cost, new long[0], new long[0]);
		}

		public Summary(int items, long qty, long cost, long[] boughtAt, long[] lotCost)
		{
			this.items = items;
			this.qty = qty;
			this.cost = cost;
			this.boughtAt = boughtAt;
			this.lotCost = lotCost;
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
	}

	/** One item of the group: its long-held lots, as the sidebar's row has them. */
	static final class Item
	{
		final int itemId;
		final String key;
		final List<Ledger.OpenUnits> lots = new ArrayList<>();
		/** The item's last fact: used up is dated then ({@link Guesses#usedUpAt}). */
		Long lastFactAt;
		long qty;
		long cost;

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
	 * The account's items whose oldest Flip lot is over a year old at {@code now}, each with every Flip lot held long
	 * enough to be flagged (the sidebar's long-held row: lots over {@link Det#STALE_AGE}).
	 */
	static List<Item> find(LedgerSnapshot snap, String account, long now)
	{
		List<Item> out = new ArrayList<>();
		Map<Integer, LedgerPosition> positions = snap.getPositions().get(account);
		if (positions == null)
		{
			return out;
		}
		for (LedgerPosition p : positions.values())
		{
			Item it = null;
			long oldest = Long.MAX_VALUE;
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				if (u.pool != null && u.pool != Pool.FLIP || u.from >= u.to || now - u.orderTime < Det.STALE_AGE)
				{
					continue;
				}
				if (it == null)
				{
					it = new Item(p.getItemId(), SuggestionRecord.key(Det.STALE, p.getItemId(),
						Collections.singletonList(Refs.id(u.ref))));
				}
				it.lots.add(u);
				it.qty += u.qty();
				Long v = u.value();
				it.cost += v == null ? 0 : v;
				oldest = Math.min(oldest, u.orderTime);
			}
			if (it != null && now - oldest >= AGE)
			{
				it.lastFactAt = p.getLastFactAt();
				out.add(it);
			}
		}
		out.sort(java.util.Comparator.comparingInt(i -> i.itemId));
		return out;
	}

	/** The wizard's row, or null when the group isn't large enough to ask about. */
	public static Summary summary(LedgerSnapshot snap, String account, long now)
	{
		List<Item> items = find(snap, account, now);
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
			for (Ledger.OpenUnits u : i.lots)
			{
				Long v = u.value();
				lots.add(new long[]{Guesses.usedUpAt(u, i.lastFactAt, null), v == null ? 0 : v});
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
		return new Summary(items.size(), qty, cost, at, c);
	}

	/**
	 * The records of the answer, one engine group per component (items recalculated together: a recipe ties its items,
	 * and one group per item of a large recipe component would recalculate the whole component once per item).
	 */
	static List<LedgerEngine.Group> groups(List<Item> items, String account, Answer a, long now, Supplier<String> ids,
		List<Set<Integer>> components)
	{
		Map<Integer, Item> byId = new java.util.HashMap<>();
		for (Item i : items)
		{
			byId.put(i.itemId, i);
		}
		List<LedgerEngine.Group> out = new ArrayList<>();
		for (Set<Integer> comp : components)
		{
			List<LedgerRecord> records = new ArrayList<>();
			List<Integer> its = new ArrayList<>();
			for (int id : comp)
			{
				Item i = byId.get(id);
				if (i != null)
				{
					records.addAll(records(i, account, a, now, ids));
					its.add(id);
				}
			}
			if (!records.isEmpty())
			{
				out.add(new LedgerEngine.Group(account, records, its.stream().mapToInt(Integer::intValue).toArray()));
			}
		}
		return out;
	}

	/** One item's answer, as the sidebar writes it for its long-held row. */
	private static List<LedgerRecord> records(Item i, String account, Answer a, long now, Supplier<String> ids)
	{
		{
			List<LedgerRecord> templates = new ArrayList<>();
			if (a == Answer.KEEP)
			{
				templates.add(Guesses.dismiss(account, i.itemId, i.key));
			}
			else
			{
				for (Ledger.OpenUnits u : i.lots)
				{
					// dated at the item's last trade: a loss of then, not of the upgrade's month
					templates.add(Guesses.writeoff(account, i.itemId, u.ref, u.from, u.to, WriteoffMode.LOSS, "consumed",
						Guesses.usedUpAt(u, i.lastFactAt, null)));
				}
			}
			return Guesses.finish(templates, i.key, ids, now, Origin.MIGRATION, false);
		}
	}

	/**
	 * Writes the answer on an engine holding the just-converted account (the upgrade's first derivation). Returns the
	 * items answered; a group that couldn't be written stays in Unresolved (logged), the upgrade goes on.
	 */
	static int apply(LedgerEngine engine, String account, Answer a, long now, Supplier<String> ids)
	{
		if (a == null || a == Answer.LATER)
		{
			return 0;
		}
		List<Item> items = find(engine.snapshot(), account, now);
		if (items.size() < MIN_ITEMS)
		{
			return 0;
		}
		List<Integer> ids0 = new ArrayList<>();
		for (Item i : items)
		{
			ids0.add(i.itemId);
		}
		List<LedgerEngine.Group> groups = groups(items, account, a, now, ids, engine.components(account, ids0).join());
		// nothing else writes this throwaway engine: what was prepared is what is written (no second check); in chunks
		// with a cap on the components kept, like a bulk answer in Unresolved (memory)
		for (int i = 0; i < groups.size(); i += CHUNK)
		{
			List<LedgerEngine.Group> chunk = groups.subList(i, Math.min(groups.size(), i + CHUNK));
			engine.prepare(chunk, KEEP_LINES);
			engine.commit(chunk, false);
		}
		int done = 0;
		for (LedgerEngine.Group g : groups)
		{
			if (g.isCommitted())
			{
				done += (int) g.getRecords().stream().filter(r -> r instanceof com.flippingutilities.v2.model.DecisionRecord)
					.mapToInt(r -> ((com.flippingutilities.v2.model.DecisionRecord) r).getItemId()).distinct().count();
			}
			else
			{
				log.warn("upgrade answer not written ({} records): {}", g.getRecords().size(),
					g.getError() == null ? null : g.getError().getMessage());
			}
		}
		return done;
	}
}
