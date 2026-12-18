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
 * ({@link Migrator#fileByMonth}) on each component's ledger as it is replayed ({@link LedgerEngine#answerOnRebuild}), so
 * it costs no read or replay of its own: a few seconds on the largest history.</p>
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
		Map<Integer, LedgerPosition> positions = snap.getPositions().get(account);
		return positions == null ? new ArrayList<>() : find(positions.values(), now);
	}

	/** {@link #find} on some positions of one account (a component's, during the upgrade's derivation). */
	static List<Item> find(java.util.Collection<LedgerPosition> positions, long now)
	{
		List<Item> out = new ArrayList<>();
		for (LedgerPosition p : positions)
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
	 * The answer made during the upgrade's first derivation ({@link LedgerEngine#answerOnRebuild}): each component's
	 * items of the group, answered on the component's ledger right after its replay: the same lots and records as the
	 * sidebar's answer on the derived account. {@link #items} counts the group's items, for {@link #MIN_ITEMS}.
	 */
	static final class Answerer implements LedgerEngine.RebuildAnswer
	{
		private final String account;
		private final Answer answer;
		private final long now;
		private final Supplier<String> ids;
		int items;

		Answerer(String account, Answer answer, long now, Supplier<String> ids)
		{
			this.account = account;
			this.answer = answer;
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
			for (Item i : find(positions, now))
			{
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
	static int answerDuringOpen(LedgerEngine engine, String account, Answer a, long now, Supplier<String> ids)
	{
		Answerer answerer = new Answerer(account, a, now, ids);
		engine.answerOnRebuild(answerer).join();
		engine.open().join();
		List<LedgerRecord> done = engine.finishRebuildAnswer(answerer.items >= MIN_ITEMS).join();
		return (int) done.stream().filter(r -> r instanceof com.flippingutilities.v2.model.DecisionRecord)
			.mapToInt(r -> ((com.flippingutilities.v2.model.DecisionRecord) r).getItemId()).distinct().count();
	}
}
