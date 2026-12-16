package com.flippingutilities.v2.ledger;

import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.flips.FlipCalculator;
import com.flippingutilities.flips.FlipReport;
import com.flippingutilities.flips.GeTaxPolicy;
import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Shared pieces of the equivalence suite: random histories, trade → journal conversion, normalized reports. */
final class EquivalenceKit
{
	static final long T0 = 1767225600000L; // 2026-01-01
	static final int WHIP = 4151;
	static final int AGS = 11802;
	static final int NATURE = 561;

	private EquivalenceKit()
	{
	}

	/** A journal line with its arrival time. */
	static final class Line
	{
		final LedgerRecord record;
		long arrivedAt;
		final long orderTime;

		Line(LedgerRecord record, long arrivedAt, long orderTime)
		{
			this.record = record;
			this.arrivedAt = arrivedAt;
			this.orderTime = orderTime;
		}
	}

	/**
	 * Random history (PoC shape): 2 accounts, 5 items, 1-unit check pairs (some unpaired), equal timestamps,
	 * partial ACTIVE/CANCELLED trades, unit prices at the tax cap and fractional averages.
	 */
	static List<Trade> randomTrades(Random rnd, int n)
	{
		List<Trade> out = new ArrayList<>();
		String[] accounts = {"acc-a", "acc-b"};
		int[] items = {WHIP, AGS, NATURE, 20997, 13190};
		long t = T0;
		int id = 0;
		for (int i = 0; i < n; i++)
		{
			t += rnd.nextInt(10) == 0 ? 0 : 1000L * rnd.nextInt(600);
			String account = accounts[rnd.nextInt(accounts.length)];
			int item = items[rnd.nextInt(items.length)];
			long unit = item == 20997 ? 1_500_000_000L + rnd.nextInt(1000) : 100 + rnd.nextInt(5000);
			int kind = rnd.nextInt(10);
			if (kind == 0)
			{
				out.add(ticks(trade("t" + (id++), account, item, true, 1, unit + 50, t), 1));
				if (rnd.nextInt(4) != 0)
				{
					out.add(ticks(trade("t" + (id++), account, item, false, 1, unit - 10, t + 1000L * rnd.nextInt(90)), 1));
				}
				continue;
			}
			boolean isBuy = rnd.nextInt(100) < 52;
			long qty = 1 + rnd.nextInt(rnd.nextInt(5) == 0 ? 2000 : 30);
			long spent = qty * unit + rnd.nextInt((int) Math.min(qty, 1000));
			Trade tr = ticks(trade("t" + (id++), account, item, isBuy, qty, spent, t), 5 + rnd.nextInt(50));
			if (rnd.nextInt(25) == 0)
			{
				// a fast 1-unit regular trade: a check without a partner
				tr = ticks(trade("t" + (id++), account, item, isBuy, 1, unit, t), 1);
			}
			if (rnd.nextInt(30) == 0)
			{
				tr.setState(rnd.nextBoolean() ? Trade.ACTIVE : Trade.CANCELLED);
				tr.setTotalQty(qty * 2);
			}
			out.add(tr);
		}
		return out;
	}

	static Trade ticks(Trade t, int ticks)
	{
		t.setTicksToFirstFill(ticks);
		return t;
	}

	static Trade trade(String id, String account, int item, boolean buy, long qty, long spent, long at)
	{
		Trade t = new Trade();
		t.setId(id);
		t.setAccountId(account);
		t.setGame("osrs");
		t.setItemId(item);
		t.setBuy(buy);
		t.setTotalQty(qty);
		t.setFilledQty(qty);
		t.setSpent(spent);
		t.setState(Trade.COMPLETE);
		t.setCreatedAt(at - 5000);
		t.setUpdatedAt(at);
		return t;
	}

	/**
	 * One trade line + one fill per trade. {@code legacyRanges}: the fill covers {@code [createdAt, updatedAt]}
	 * (converted v1 records); otherwise one live fill at updatedAt (as fifo_v2 sees it). Lines are returned in time
	 * order (fifo_v2's replay order) and arrive at their order time.
	 */
	static List<Line> lines(List<Trade> trades, boolean legacyRanges)
	{
		List<Trade> sorted = trades.stream()
			.filter(t -> t.getFilledQty() > 0)
			.sorted(Comparator.comparingLong(Trade::getUpdatedAt).thenComparing(t -> t.isBuy() ? 0 : 1)
				.thenComparingLong(Trade::getCreatedAt).thenComparing(Trade::getId))
			.collect(Collectors.toList());
		List<Line> out = new ArrayList<>(sorted.size() * 2);
		for (Trade t : sorted)
		{
			TradeRecord tr = TradeRecord.builder().id(t.getId()).account(t.getAccountId()).itemId(t.getItemId())
				.buy(t.isBuy()).totalQty(Math.max(t.getTotalQty(), t.getFilledQty())).filledQty(t.getFilledQty())
				.spent(t.getSpent()).state(TradeState.fromWire(t.getState())).createdAt(t.getCreatedAt())
				.updatedAt(t.getUpdatedAt()).excluded(t.isExcluded()).deleted(t.isDeleted()).build();
			long a0 = legacyRanges ? Math.min(t.getCreatedAt(), t.getUpdatedAt()) : t.getUpdatedAt();
			FillRecord f = FillRecord.builder().tradeId(t.getId()).seq(0).account(t.getAccountId()).itemId(t.getItemId())
				.buy(t.isBuy()).qty(t.getFilledQty()).spent(t.getSpent()).atMin(a0).atMax(t.getUpdatedAt())
				.quality(legacyRanges ? Quality.LEGACY : Quality.LIVE).build();
			long order = f.orderTime();
			out.add(new Line(tr, t.getUpdatedAt(), order));
			out.add(new Line(f, t.getUpdatedAt(), order));
		}
		return out;
	}

	static Ledger feed(Ledger l, List<Line> lines)
	{
		for (Line x : lines)
		{
			l.apply(null, x.record, x.arrivedAt);
		}
		return l;
	}

	// ------------------------------------------------------------------ normalized reports

	/** Sorted "account|item|qty|buy|sell|tax|profit|openedAt|closedAt" flips + "U account|item|qty|revenue". */
	static List<String> report(FlipReport r)
	{
		List<String> out = new ArrayList<>();
		r.getFlips().forEach(f -> out.add(f.getAccountId() + "|" + f.getItemId() + "|" + f.getQty() + "|" + f.getBuyTotal()
			+ "|" + f.getSellTotal() + "|" + f.getTax() + "|" + f.getProfit() + "|" + f.getOpenedAt() + "|" + f.getClosedAt()));
		r.getUnmatched().forEach(u -> out.add("U " + u.getAccountId() + "|" + u.getItemId() + "|" + u.getQty() + "|" + u.getRevenue()));
		out.sort(null);
		return out;
	}

	static List<String> report(Ledger l)
	{
		List<String> out = new ArrayList<>();
		for (TransactionRecord x : l.transactions())
		{
			if (x.getType() != TxKind.FLIP)
			{
				out.add("?" + x);
				continue;
			}
			Leg o = x.getOutputs().get(0);
			Ledger.OpenUnits probe = null;
			int item = l.source(o.getRef()).item;
			out.add(x.getAccount() + "|" + item + "|" + x.outputQty() + "|" + x.getCost() + "|" + x.getProceeds() + "|"
				+ x.getTax() + "|" + x.getProfit() + "|" + x.getOpenedAt() + "|" + x.getClosedAt());
		}
		Map<String, long[]> un = new TreeMap<>();
		for (Ledger.OpenUnits u : l.unfunded())
		{
			long[] a = un.computeIfAbsent(u.account + "|" + u.itemId, k -> new long[2]);
			a[0] += u.qty();
			a[1] += u.value();
		}
		un.forEach((k, v) -> out.add("U " + k + "|" + v[0] + "|" + v[1]));
		out.sort(null);
		return out;
	}

	/** fifo_v2 as shipped (margin checks paired first). */
	static FlipReport fifoV2(List<Trade> trades)
	{
		return FlipCalculator.compute(FlipAlgorithm.FIFO_V2, null, trades);
	}

	/** fifo_v2 without margin pairing: chronological causal FIFO per account + item (the 2.0 rule). */
	static FlipReport fifoNoMargin(List<Trade> trades)
	{
		FlipReport report = new FlipReport();
		Map<String, List<Trade>> groups = trades.stream()
			.filter(t -> !t.isDeleted() && !t.isExcluded() && t.getFilledQty() > 0)
			.collect(Collectors.groupingBy(t -> t.getAccountId() + "\u0000" + t.getItemId(), TreeMap::new, Collectors.toList()));
		for (List<Trade> g : groups.values())
		{
			g.sort(Comparator.comparingLong(Trade::getUpdatedAt).thenComparing(t -> t.isBuy() ? 0 : 1)
				.thenComparingLong(Trade::getCreatedAt).thenComparing(Trade::getId));
			Deque<long[]> lots = new ArrayDeque<>(); // [index, used]
			List<Trade> byIndex = new ArrayList<>();
			for (Trade t : g)
			{
				if (t.isBuy())
				{
					byIndex.add(t);
					lots.addLast(new long[]{byIndex.size() - 1, 0});
					continue;
				}
				long q = t.getFilledQty();
				long matched = 0;
				long buyTotal = 0;
				Long openedAt = null;
				while (matched < q && !lots.isEmpty())
				{
					long[] lot = lots.peekFirst();
					Trade b = byIndex.get((int) lot[0]);
					long take = Math.min(b.getFilledQty() - lot[1], q - matched);
					buyTotal += Shares.share(b.getSpent(), lot[1], lot[1] + take, b.getFilledQty());
					lot[1] += take;
					matched += take;
					if (openedAt == null)
					{
						openedAt = b.getUpdatedAt();
					}
					if (lot[1] == b.getFilledQty())
					{
						lots.pollFirst();
					}
				}
				long tradeTax = GeTaxPolicy.tradeTax(t);
				if (matched > 0)
				{
					long sell = Shares.share(t.getSpent(), 0, matched, q);
					long tax = Shares.share(tradeTax, 0, matched, q);
					report.getFlips().add(new com.flippingutilities.flips.ComputedFlip(t.getAccountId(), t.getItemId(), matched,
						buyTotal, sell, tax, sell - tax - buyTotal, openedAt, t.getUpdatedAt(), false));
				}
				if (matched < q)
				{
					report.getUnmatched().add(new com.flippingutilities.flips.UnmatchedSale(t.getAccountId(), t.getItemId(),
						q - matched, Shares.share(t.getSpent(), matched, q, q), t.getUpdatedAt()));
				}
			}
		}
		// aggregate unmatched per account + item like FlipCalculator
		Map<String, com.flippingutilities.flips.UnmatchedSale> agg = new TreeMap<>();
		for (com.flippingutilities.flips.UnmatchedSale u : report.getUnmatched())
		{
			agg.merge(u.getAccountId() + "|" + u.getItemId(), new com.flippingutilities.flips.UnmatchedSale(u.getAccountId(),
				u.getItemId(), u.getQty(), u.getRevenue(), u.getClosedAt()), (a, b) -> {
				a.setQty(a.getQty() + b.getQty());
				a.setRevenue(a.getRevenue() + b.getRevenue());
				return a;
			});
		}
		report.getUnmatched().clear();
		report.getUnmatched().addAll(agg.values());
		return report;
	}

	static long profit(FlipReport r)
	{
		return r.getFlips().stream().mapToLong(com.flippingutilities.flips.ComputedFlip::getProfit).sum();
	}

	static long unmatchedQty(FlipReport r)
	{
		return r.getUnmatched().stream().mapToLong(com.flippingutilities.flips.UnmatchedSale::getQty).sum();
	}

	/** Delays a fraction of the fills by up to {@code maxDelayMs} and re-sorts by arrival (trade lines travel with them). */
	static List<Line> delay(List<Line> lines, Random rnd, double fraction, long maxDelayMs)
	{
		List<Line> out = new ArrayList<>(lines.size());
		for (int i = 0; i < lines.size(); i += 2)
		{
			Line t = lines.get(i);
			Line f = lines.get(i + 1);
			long arr = f.arrivedAt;
			if (rnd.nextDouble() < fraction)
			{
				arr += 1 + (long) (rnd.nextDouble() * maxDelayMs);
			}
			out.add(new Line(t.record, arr, t.orderTime));
			out.add(new Line(f.record, arr, f.orderTime));
		}
		// stable sort keeps the trade line before its fill
		out.sort(Comparator.comparingLong(x -> x.arrivedAt));
		return out;
	}
}
