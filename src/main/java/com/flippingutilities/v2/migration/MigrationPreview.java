package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Value;
import lombok.With;

/**
 * The wizard's numbers (mockup 05-B/C): v1 (what the 1.x header showed) against a dry-run recalculation, by period,
 * the items that change most, and the carry-in candidates. Computed in the background on a throwaway copy; the
 * account's real journal is only written when the user applies a choice.
 */
@Value
@AllArgsConstructor(access = AccessLevel.PRIVATE)
public class MigrationPreview
{
	@Value
	public static class Row
	{
		String label;
		long v1;
		long v2;
	}

	@Value
	public static class ItemChange
	{
		int itemId;
		long v1;
		long v2;
	}

	/** Units v1 thinks were never sold (carry-in candidates). */
	@Value
	public static class Unsold
	{
		int itemId;
		long qty;
		long cost;
		/** Time of the newest of these buys. */
		long newestAt;
	}

	long computedAt;
	int orders;
	long v1AllTime;
	long v2AllTime;
	List<Row> periods;
	List<ItemChange> biggest;
	int moreItems;
	/** v2 sales with a missing buy (v1 counted them at 0 cost or skipped them). */
	long missingBuyQty;
	int missingBuyItems;
	List<Unsold> unsold;
	String v1Sha;
	/**
	 * Items bought over a year ago the recalculation never sold, when there are enough to ask about at upgrade time
	 * ({@link OldStock}); null otherwise.
	 */
	OldStock.Summary oldStock;
	/** Trades that came days late, on an account that isn't only here: a recalculation leaves the sales around them as they are. */
	@With
	int lateTrades;
	/** The items the player said to have still, and where they were put. */
	@With
	java.util.Map<Integer, com.flippingutilities.v2.model.Pool> held;

	public MigrationPreview(long computedAt, int orders, long v1AllTime, long v2AllTime, List<Row> periods, List<ItemChange> biggest,
		int moreItems, long missingBuyQty, int missingBuyItems, List<Unsold> unsold, String v1Sha, OldStock.Summary oldStock)
	{
		this(computedAt, orders, v1AllTime, v2AllTime, periods, biggest, moreItems, missingBuyQty, missingBuyItems, unsold, v1Sha, oldStock, 0, java.util.Collections.emptyMap());
	}

	/**
	 * A period of the recalculation with the old-stock answer: used up is a loss dated at each item's last trade, so it
	 * lands in all time, and in a recent period only for items traded then.
	 */
	public long v2With(Row r, OldStock.Answer a)
	{
		if (a != OldStock.Answer.USED || oldStock == null || "Flips".equals(r.getLabel()))
		{
			return r.getV2();
		}
		long days = "Last 90 days".equals(r.getLabel()) ? 90 : "Last 30 days".equals(r.getLabel()) ? 30 : 0;
		long from = days == 0 ? Long.MIN_VALUE : computedAt - days * Migrator.DAY_MS;
		return r.getV2() - oldStock.costBoughtIn(from, days == 0 ? Long.MAX_VALUE : computedAt + 1);
	}

	/** |v2 − v1| / |v1| (1 when v1 is 0 and v2 isn't). */
	public double gap()
	{
		if (v1AllTime == 0)
		{
			return v2AllTime == 0 ? 0 : 1;
		}
		return Math.abs((double) v2AllTime - v1AllTime) / Math.abs((double) v1AllTime);
	}

	/** The wizard recommends recalculating when the gap is large (owner, review round). */
	public boolean recommendRecalc()
	{
		return gap() >= MigrationPolicy.GAP;
	}

	public static final int BIGGEST = 5;

	/**
	 * @param all whole history of the dry-run recalculation, {@code d90} and {@code d30} its last 90 and 30 days
	 *            (relative to the baseline's time)
	 */
	public static MigrationPreview of(Migrator.Baseline base, PeriodTotals all, PeriodTotals d90, PeriodTotals d30)
	{
		return of(base, all, d90, d30, null);
	}

	public static MigrationPreview of(Migrator.Baseline base, PeriodTotals all, PeriodTotals d90, PeriodTotals d30,
		OldStock.Summary oldStock)
	{
		V1Baseline.Result b = base.getResult();
		List<Row> periods = new ArrayList<>();
		periods.add(new Row("All time", b.getAllTime(), all.getTotal().getProfit()));
		periods.add(new Row("Last 90 days", base.getLast90(), d90.getTotal().getProfit()));
		periods.add(new Row("Last 30 days", base.getLast30(), d30.getTotal().getProfit()));
		PeriodTotals.Row flips = all.getByKind().get(TxKind.FLIP);
		periods.add(new Row("Flips", b.getSlices().size(), flips == null ? 0 : flips.getCount()));

		Map<Integer, Long> v1 = new HashMap<>(b.getByItem());
		for (V1Baseline.RecipeSlice r : b.getRecipes())
		{
			// a recipe flip counts under its (first) output, like the ledger files a recipe under the item sold
			if (!r.getOutputs().isEmpty())
			{
				v1.merge(r.getOutputs().keySet().iterator().next(), r.getProfit(), Long::sum);
			}
		}
		Set<Integer> items = new HashSet<>(v1.keySet());
		items.addAll(all.getByItem().keySet());
		List<ItemChange> changes = new ArrayList<>();
		int missingItems = 0;
		for (int item : items)
		{
			PeriodTotals.Row r = all.getByItem().get(item);
			long a = v1.getOrDefault(item, 0L);
			long c = r == null ? 0 : r.getProfit();
			if (r != null && r.getMissingQty() > 0)
			{
				missingItems++;
			}
			if (a != c)
			{
				changes.add(new ItemChange(item, a, c));
			}
		}
		changes.sort(Comparator.comparingLong((ItemChange x) -> -Math.abs(x.getV2() - x.getV1())).thenComparingInt(ItemChange::getItemId));
		List<ItemChange> biggest = new ArrayList<>(changes.subList(0, Math.min(BIGGEST, changes.size())));

		List<Unsold> unsold = new ArrayList<>();
		for (Map.Entry<Integer, List<V1Baseline.Part>> e : b.getUnsold().entrySet())
		{
			long qty = 0;
			long cost = 0;
			long newest = 0;
			for (V1Baseline.Part p : e.getValue())
			{
				qty += p.getTo() - p.getFrom();
				cost += p.getUnitPrice() * (p.getTo() - p.getFrom());
				newest = Math.max(newest, p.getTime());
			}
			if (qty > 0)
			{
				unsold.add(new Unsold(e.getKey(), qty, cost, newest));
			}
		}
		// newest first: what you bought lately is what you most likely still hold
		unsold.sort(Comparator.comparingLong((Unsold u) -> -u.getNewestAt()).thenComparingInt(Unsold::getItemId));
		return new MigrationPreview(base.getComputedAt(), b.getOrders(), b.getAllTime(), all.getTotal().getProfit(), periods,
			biggest, changes.size() - biggest.size(), all.getTotal().getMissingQty(), missingItems, unsold, base.getSha(), oldStock);
	}
}
