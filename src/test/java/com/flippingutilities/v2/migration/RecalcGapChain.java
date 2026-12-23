package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.RecipeFlipGroup;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Tax;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The items part of the gap, one rule at a time (docs/v2/recalc-gap.md): v1's list-order header → time order →
 * causal FIFO (missing buys split out) → per-fill tax → the converted fills → the engine. Test code, aggregates only.
 */
final class RecalcGapChain
{
	/** Per item, gp: [S0 list order, S1 time order, S2 causal, S2 missing-buy effect, S3 per-fill tax, S4 fills]. */
	static final int S0 = 0, S1 = 1, S2 = 2, MISSING = 3, S3 = 4, S4 = 5, WIDTH = 6;

	private static final class P
	{
		final boolean buy;
		final long qty;
		final long price;
		final long pre;
		final long t;
		final long avail;
		long m1;
		long c1;
		long m2;

		P(boolean buy, long qty, long price, long pre, long t, long avail)
		{
			this.buy = buy;
			this.qty = qty;
			this.price = price;
			this.pre = pre;
			this.t = t;
			this.avail = avail;
		}
	}

	private RecalcGapChain()
	{
	}

	/** S0–S3 from the v1 file (recipe-consumed units removed, like the header). */
	static Map<Integer, long[]> v1Steps(AccountData data)
	{
		List<RecipeFlipGroup> groups = data.getRecipeFlipGroups() == null ? Collections.emptyList() : data.getRecipeFlipGroups();
		Map<Integer, Map<String, Integer>> byRecipes = V1Baseline.usedByRecipes(groups);
		Map<Integer, long[]> out = new TreeMap<>();
		for (FlippingItem item : data.getTrades())
		{
			Map<String, Integer> partials = byRecipes.getOrDefault(item.getItemId(), Collections.emptyMap());
			List<P> buys = new ArrayList<>();
			List<P> sells = new ArrayList<>();
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (o.getTime() == null || !o.getTime().isAfter(Instant.EPOCH))
				{
					continue;
				}
				long q = o.getCurrentQuantityInTrade() - partials.getOrDefault(o.getUuid(), 0);
				long t = o.getTime().toEpochMilli();
				Instant st = o.getTradeStartedAt();
				long avail = st == null ? t : Math.min(t, st.toEpochMilli());
				P p = new P(o.isBuy(), q, o.getPrice(), o.getPreTaxPrice(), t, avail);
				(o.isBuy() ? buys : sells).add(p);
			}
			if (buys.isEmpty() && sells.isEmpty())
			{
				continue;
			}
			long[] v = out.computeIfAbsent(item.getItemId(), k -> new long[WIDTH]);
			v[S0] += listOrder(buys, sells);
			v[S1] += timeOrder(buys, sells);
			long[] c = causal(item.getItemId(), buys, sells);
			v[S2] += c[0];
			v[MISSING] += c[1];
			v[S3] += c[2];
		}
		return out;
	}

	private static long listOrder(List<P> buys, List<P> sells)
	{
		long b = 0;
		long s = 0;
		for (P p : buys)
		{
			b += p.qty;
		}
		for (P p : sells)
		{
			s += p.qty;
		}
		long n = Math.min(b, s);
		return upTo(sells, n) - upTo(buys, n);
	}

	private static long upTo(List<P> ps, long limit)
	{
		long seen = 0;
		long money = 0;
		for (P p : ps)
		{
			if (seen + p.qty >= limit)
			{
				money += (limit - seen) * p.price;
				break;
			}
			money += p.qty * p.price;
			seen += p.qty;
		}
		return money;
	}

	/** v1's pairing in time order (a sale may use a later buy): the first N sold units with the first N bought. */
	private static long timeOrder(List<P> buys, List<P> sells)
	{
		List<P> b = new ArrayList<>(buys);
		List<P> s = new ArrayList<>(sells);
		b.sort(Comparator.comparingLong(p -> p.t));
		s.sort(Comparator.comparingLong(p -> p.t));
		int bi = 0;
		long left = b.isEmpty() ? 0 : Math.max(0, b.get(0).qty);
		long profit = 0;
		for (P sp : s)
		{
			long need = Math.max(0, sp.qty);
			while (need > 0 && bi < b.size())
			{
				if (left <= 0)
				{
					bi++;
					left = bi < b.size() ? Math.max(0, b.get(bi).qty) : 0;
					continue;
				}
				long take = Math.min(left, need);
				sp.m1 += take;
				sp.c1 += take * b.get(bi).price;
				left -= take;
				need -= take;
			}
			profit += sp.m1 * sp.price - sp.c1;
		}
		return profit;
	}

	/**
	 * Causal FIFO with v1's prices (buys usable from when they were placed, sales at their last update): [profit, the
	 * time-order profit of the units that lose their buy, profit with per-fill tax].
	 */
	private static long[] causal(int itemId, List<P> buys, List<P> sells)
	{
		List<P> ev = new ArrayList<>();
		ev.addAll(buys);
		ev.addAll(sells);
		ev.sort(Comparator.comparingLong((P p) -> p.buy ? p.avail : p.t).thenComparing(p -> !p.buy));
		java.util.ArrayDeque<long[]> lots = new java.util.ArrayDeque<>();
		long profit = 0;
		long missingEffect = 0;
		long taxed = 0;
		for (P p : ev)
		{
			if (p.buy)
			{
				if (p.qty > 0)
				{
					lots.add(new long[]{p.qty, p.price});
				}
				continue;
			}
			long need = Math.max(0, p.qty);
			long cost = 0;
			while (need > 0 && !lots.isEmpty())
			{
				long[] l = lots.peek();
				long take = Math.min(l[0], need);
				cost += take * l[1];
				l[0] -= take;
				need -= take;
				p.m2 += take;
				if (l[0] == 0)
				{
					lots.poll();
				}
			}
			profit += p.m2 * p.price - cost;
			long spent = Math.max(0, p.qty) * p.pre;
			long fillTax = p.qty > 0 ? Tax.fillTax(itemId, p.qty, spent, p.t) : 0;
			long tax = p.qty > 0 ? fillTax * p.m2 / p.qty : 0;
			taxed += p.m2 * p.pre - tax - cost;
			// units matched in time order but not causally: the last (m1 − m2) of the time-order matched ones
			if (p.m1 > p.m2)
			{
				long lost = p.m1 - p.m2;
				missingEffect -= (p.m1 * p.price - p.c1) * lost / p.m1;
			}
		}
		return new long[]{profit, missingEffect, taxed};
	}

	/**
	 * S4: causal FIFO on the converted fills, minus the units the engine's recipe transactions use, with exact spent
	 * and per-fill tax (buys from {@code atMin}, sales at {@code atMax}).
	 */
	static Map<Integer, Long> fillSteps(Collection<FillRecord> fills, Map<String, TradeRecord> trades,
		Collection<TransactionRecord> txs)
	{
		Map<String, Long> used = new HashMap<>();
		for (TransactionRecord x : txs)
		{
			if (x.getType() != TxKind.RECIPE)
			{
				continue;
			}
			for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
			{
				for (Leg l : legs)
				{
					used.merge(l.getRef(), l.getTo() - l.getFrom(), Long::sum);
				}
			}
		}
		Map<Integer, List<FillRecord>> byItem = new HashMap<>();
		for (FillRecord f : fills)
		{
			TradeRecord t = trades.get(f.getTradeId());
			if (t == null || t.isExcluded() || t.isDeleted())
			{
				continue;
			}
			byItem.computeIfAbsent(f.getItemId(), k -> new ArrayList<>()).add(f);
		}
		Map<Integer, Long> out = new TreeMap<>();
		for (Map.Entry<Integer, List<FillRecord>> e : byItem.entrySet())
		{
			List<FillRecord> l = e.getValue();
			l.sort(Comparator.comparingLong((FillRecord f) -> f.isBuy() ? f.getAtMin() : f.getAtMax())
				.thenComparing(f -> !f.isBuy()).thenComparing(f -> trades.get(f.getTradeId()).getCreatedAt())
				.thenComparing(FillRecord::getTradeId));
			java.util.ArrayDeque<long[]> lots = new java.util.ArrayDeque<>();
			long profit = 0;
			for (FillRecord f : l)
			{
				long u = used.getOrDefault(Refs.fill(f.getTradeId(), f.getSeq()), 0L);
				if (f.isBuy())
				{
					if (f.getQty() > u)
					{
						lots.add(new long[]{u, f.getQty(), f.getSpent(), f.getQty()});
					}
					continue;
				}
				long from = u;
				long need = f.getQty() - u;
				long cost = 0;
				long got = 0;
				while (need > 0 && !lots.isEmpty())
				{
					long[] lot = lots.peek();
					long take = Math.min(lot[1] - lot[0], need);
					cost += share(lot[2], lot[0] + take, lot[3]) - share(lot[2], lot[0], lot[3]);
					lot[0] += take;
					need -= take;
					got += take;
					if (lot[0] == lot[1])
					{
						lots.poll();
					}
				}
				if (got > 0)
				{
					long proceeds = share(f.getSpent(), from + got, f.getQty()) - share(f.getSpent(), from, f.getQty());
					long tax = Tax.fillTax(f.getItemId(), f.getQty(), f.getSpent(), f.getAtMax());
					long legTax = share(tax, from + got, f.getQty()) - share(tax, from, f.getQty());
					profit += proceeds - legTax - cost;
				}
			}
			out.put(e.getKey(), profit);
		}
		return out;
	}

	private static long share(long total, long units, long qty)
	{
		return MigrationBuild.floorShare(total, units, qty);
	}
}
