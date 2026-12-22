package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.Shares;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * The fifo_v2 flip calculation 1.x shipped with (margin checks paired first, then chronological FIFO per account + item
 * over whole trades). The plugin has no 1.x calculation any more: this is the reference the 2.0 ledger is compared with.
 */
public final class FlipCalculator
{
	/** Margin-check pairs: the sell must come within this many ms after the buy (same as legacy). */
	static final long MARGIN_PAIR_WINDOW_MS = 60_000;

	/** Canonical input order: updatedAt, then createdAt, then id. */
	static final Comparator<Trade> BY_TIME = Comparator.comparingLong(Trade::getUpdatedAt)
		.thenComparingLong(Trade::getCreatedAt)
		.thenComparing(Trade::getId);

	/**
	 * fifo_v2 replay order: updatedAt, buys before sells at the same instant, then the canonical order (createdAt, id;
	 * the shared one also orders a missing id first instead of throwing).
	 */
	static final Comparator<Trade> REPLAY_ORDER = FifoMatcher.REPLAY_ORDER;

	/** Output order of flips: closedAt, accountId, itemId, openedAt, qty, buyTotal, sellTotal (then tax, margin). */
	public static final Comparator<ComputedFlip> FLIP_ORDER = Comparator.comparingLong(ComputedFlip::getClosedAt)
		.thenComparing(f -> f.getAccountId() == null ? "" : f.getAccountId())
		.thenComparingInt(ComputedFlip::getItemId)
		.thenComparing(ComputedFlip::getOpenedAt, Comparator.nullsFirst(Comparator.naturalOrder()))
		.thenComparingLong(ComputedFlip::getQty)
		.thenComparingLong(ComputedFlip::getBuyTotal)
		.thenComparingLong(ComputedFlip::getSellTotal)
		.thenComparingLong(ComputedFlip::getTax)
		.thenComparing(ComputedFlip::isMarginCheck);

	private FlipCalculator()
	{
	}

	public static FlipReport compute(Collection<Trade> trades)
	{
		FlipReport report = new FlipReport();
		for (List<Trade> group : groupByAccountAndItem(trades).values())
		{
			report.addAll(fifoV2(group));
		}
		report.getFlips().sort(FLIP_ORDER);
		List<UnmatchedSale> aggregated = aggregate(report.getUnmatched());
		report.getUnmatched().clear();
		report.getUnmatched().addAll(aggregated);
		return report;
	}

	/**
	 * Unmatched sells are reported as one entry per account + item (qty and revenue summed), ordered by accountId
	 * then itemId.
	 */
	static List<UnmatchedSale> aggregate(List<UnmatchedSale> sells)
	{
		Map<String, UnmatchedSale> byKey = new TreeMap<>();
		for (UnmatchedSale u : sells)
		{
			String account = u.getAccountId() == null ? "" : u.getAccountId();
			String key = account + "\u0000" + String.format("%011d", u.getItemId());
			UnmatchedSale entry = byKey.get(key);
			if (entry == null)
			{
				byKey.put(key, new UnmatchedSale(u.getAccountId(), u.getItemId(), u.getQty(), u.getRevenue(), u.getClosedAt()));
			}
			else
			{
				entry.setQty(entry.getQty() + u.getQty());
				entry.setRevenue(entry.getRevenue() + u.getRevenue());
				entry.setClosedAt(Math.max(entry.getClosedAt(), u.getClosedAt()));
			}
		}
		return new ArrayList<>(byKey.values());
	}

	static Map<String, List<Trade>> groupByAccountAndItem(Collection<Trade> trades)
	{
		return trades.stream()
			.filter(t -> !t.isDeleted() && !t.isExcluded() && t.getFilledQty() > 0)
			.sorted(BY_TIME)
			.collect(Collectors.groupingBy(t -> accountKey(t) + "\u0000" + t.getItemId(), TreeMap::new, Collectors.toList()));
	}

	private static String accountKey(Trade t)
	{
		return t.getAccountId() == null ? "" : t.getAccountId();
	}

	// ---------------------------------------------------------------- fifo_v2

	/**
	 * margin_then_fifo_v2 on one account + item.
	 */
	static FlipReport fifoV2(List<Trade> group)
	{
		FlipReport report = new FlipReport();
		List<Trade> trades = new ArrayList<>(group);
		trades.sort(BY_TIME);

		List<Trade> marginBuys = new ArrayList<>();
		List<Trade> marginSells = new ArrayList<>();
		List<Trade> pool = new ArrayList<>();
		for (Trade t : trades)
		{
			if (t.isMarginCheck())
			{
				(t.isBuy() ? marginBuys : marginSells).add(t);
			}
			else
			{
				pool.add(t);
			}
		}

		//1. margin checks are paired first, exactly like legacy pairMarginChecks
		int sellIdx = 0;
		int buyIdx;
		for (buyIdx = 0; buyIdx < marginBuys.size(); buyIdx++)
		{
			if (sellIdx == marginSells.size())
			{
				break;
			}
			Trade buy = marginBuys.get(buyIdx);
			Trade sell = marginSells.get(sellIdx);
			long gap = sell.getUpdatedAt() - buy.getUpdatedAt();
			if (gap >= 0 && gap < MARGIN_PAIR_WINDOW_MS)
			{
				long tax = GeTaxPolicy.tradeTax(sell);
				report.getFlips().add(new ComputedFlip(sell.getAccountId(), sell.getItemId(), 1, buy.getSpent(),
					sell.getSpent(), tax, sell.getSpent() - tax - buy.getSpent(), buy.getUpdatedAt(),
					sell.getUpdatedAt(), true));
				sellIdx++;
			}
			else if (gap >= 0)
			{
				pool.add(buy);
			}
			else
			{
				pool.add(sell);
				sellIdx++;
				buyIdx--;
			}
		}
		pool.addAll(marginSells.subList(sellIdx, marginSells.size()));
		pool.addAll(marginBuys.subList(Math.min(buyIdx, marginBuys.size()), marginBuys.size()));

		//2. chronological fifo: a sell can only be funded by buys that came before it
		pool.sort(REPLAY_ORDER);
		FifoMatcher.replay(pool, (t, matched, buyTotal, openedAt) ->
		{
			long q = t.getFilledQty();
			long tradeTax = GeTaxPolicy.tradeTax(t);
			if (matched > 0)
			{
				long sellTotal = share(t.getSpent(), 0, matched, q);
				long tax = share(tradeTax, 0, matched, q);
				report.getFlips().add(new ComputedFlip(t.getAccountId(), t.getItemId(), matched, buyTotal, sellTotal,
					tax, sellTotal - tax - buyTotal, openedAt, t.getUpdatedAt(), false));
			}
			if (matched < q)
			{
				report.getUnmatched().add(new UnmatchedSale(t.getAccountId(), t.getItemId(), q - matched,
					share(t.getSpent(), matched, q, q), t.getUpdatedAt()));
			}
		});
		return report;
	}

	/**
	 * The part of a batch total T of Q units that belongs to units [a, b): floor(T*b/Q) - floor(T*a/Q). The parts
	 * of consecutive ranges always add up to T.
	 */
	public static long share(long total, long a, long b, long q)
	{
		return Shares.share(total, a, b, q);
	}
}
