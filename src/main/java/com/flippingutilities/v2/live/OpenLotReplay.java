package com.flippingutilities.v2.live;

import com.flippingutilities.flips.FlipCalculator;
import com.flippingutilities.flips.GeTaxPolicy;
import com.flippingutilities.sync.Trade;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Chronological FIFO over one account + item: fifo_v2 without the margin-check pairing (margin checks are removed in
 * 2.0, see PLAN.md). A sell is funded by the oldest buys that came before it; what is left of the buys are the open
 * lots (your holding). Pure and deterministic; runs on the provider thread.
 * <p>
 * Equivalent to {@link FlipCalculator} fifo_v2 on histories without 1-unit margin-check pairs (tested).
 */
public final class OpenLotReplay
{
	/** fifo_v2 replay order: updatedAt, buys before sells at the same instant, then createdAt, then id. */
	static final Comparator<Trade> REPLAY_ORDER = Comparator.comparingLong(Trade::getUpdatedAt)
		.thenComparing(t -> t.isBuy() ? 0 : 1)
		.thenComparingLong(Trade::getCreatedAt)
		.thenComparing(t -> t.getId() == null ? "" : t.getId());

	static final int MAX_RECENT_FILLS = 60;

	/** An open lot: the unused part of a buy trade. */
	public static final class Lot
	{
		public final String tradeId;
		public final long openedAt;
		public final long qty;
		public final long remainingQty;
		public final long remainingCost;

		public Lot(String tradeId, long openedAt, long qty, long remainingQty, long remainingCost)
		{
			this.tradeId = tradeId;
			this.openedAt = openedAt;
			this.qty = qty;
			this.remainingQty = remainingQty;
			this.remainingCost = remainingCost;
		}
	}

	/** Everything the snapshot needs from one account + item. */
	public static final class Result
	{
		public final List<Lot> openLots;
		/** Sale per sell trade id, in replay order. */
		public final Map<String, SaleResult> sales;
		public final List<Fill> recentFills;
		public final Long lastBuyPrice;
		public final Long lastBuyAt;
		public final Long lastSellPrice;
		public final Long lastSellAt;

		Result(List<Lot> openLots, Map<String, SaleResult> sales, List<Fill> recentFills, Long lastBuyPrice,
			   Long lastBuyAt, Long lastSellPrice, Long lastSellAt)
		{
			this.openLots = openLots;
			this.sales = sales;
			this.recentFills = recentFills;
			this.lastBuyPrice = lastBuyPrice;
			this.lastBuyAt = lastBuyAt;
			this.lastSellPrice = lastSellPrice;
			this.lastSellAt = lastSellAt;
		}

		public long heldQty()
		{
			long q = 0;
			for (Lot l : openLots)
			{
				q += l.remainingQty;
			}
			return q;
		}

		public long heldCost()
		{
			long c = 0;
			for (Lot l : openLots)
			{
				c += l.remainingCost;
			}
			return c;
		}

		public Long heldSince()
		{
			return openLots.isEmpty() ? null : openLots.get(0).openedAt;
		}

		public SaleResult lastSale()
		{
			SaleResult last = null;
			for (SaleResult s : sales.values())
			{
				last = s;
			}
			return last;
		}
	}

	private static final class MutableLot
	{
		final Trade trade;
		long used;

		MutableLot(Trade trade)
		{
			this.trade = trade;
		}
	}

	private OpenLotReplay()
	{
	}

	/**
	 * @param trades the trades of one account + item, in any order
	 */
	public static Result replay(List<Trade> trades)
	{
		List<Trade> pool = new ArrayList<>(trades.size());
		for (Trade t : trades)
		{
			if (!t.isDeleted() && !t.isExcluded() && t.getFilledQty() > 0)
			{
				pool.add(t);
			}
		}
		pool.sort(REPLAY_ORDER);

		Deque<MutableLot> lots = new ArrayDeque<>();
		Map<String, SaleResult> sales = new LinkedHashMap<>();
		ArrayDeque<Fill> fills = new ArrayDeque<>();
		Long lastBuyPrice = null;
		Long lastBuyAt = null;
		Long lastSellPrice = null;
		Long lastSellAt = null;

		for (Trade t : pool)
		{
			long q = t.getFilledQty();
			long unit = t.getSpent() / q;
			fills.addLast(new Fill(t.getUpdatedAt(), unit, q, t.isBuy()));
			if (fills.size() > MAX_RECENT_FILLS)
			{
				fills.pollFirst();
			}
			if (t.isBuy())
			{
				lots.addLast(new MutableLot(t));
				lastBuyPrice = unit;
				lastBuyAt = t.getUpdatedAt();
				continue;
			}
			lastSellPrice = unit;
			lastSellAt = t.getUpdatedAt();

			long matched = 0;
			long buyTotal = 0;
			Long openedAt = null;
			while (matched < q && !lots.isEmpty())
			{
				MutableLot lot = lots.peekFirst();
				long lotQty = lot.trade.getFilledQty();
				long take = Math.min(lotQty - lot.used, q - matched);
				buyTotal += FlipCalculator.share(lot.trade.getSpent(), lot.used, lot.used + take, lotQty);
				lot.used += take;
				matched += take;
				if (openedAt == null)
				{
					openedAt = lot.trade.getUpdatedAt();
				}
				if (lot.used == lotQty)
				{
					lots.pollFirst();
				}
			}
			long tradeTax = GeTaxPolicy.tradeTax(t);
			long sellTotal = FlipCalculator.share(t.getSpent(), 0, matched, q);
			long tax = FlipCalculator.share(tradeTax, 0, matched, q);
			long unmatchedRevenue = FlipCalculator.share(t.getSpent(), matched, q, q);
			sales.put(t.getId(), new SaleResult(t.getAccountId(), t.getItemId(), t.getId(), matched, buyTotal,
				sellTotal, tax, sellTotal - tax - buyTotal, q - matched, unmatchedRevenue, openedAt, t.getUpdatedAt(),
				t.isTerminal()));
		}

		List<Lot> open = new ArrayList<>(lots.size());
		for (MutableLot l : lots)
		{
			long qty = l.trade.getFilledQty();
			long remainingCost = FlipCalculator.share(l.trade.getSpent(), l.used, qty, qty);
			open.add(new Lot(l.trade.getId(), l.trade.getUpdatedAt(), qty, qty - l.used, remainingCost));
		}
		return new Result(Collections.unmodifiableList(open), Collections.unmodifiableMap(sales),
			Collections.unmodifiableList(new ArrayList<>(fills)), lastBuyPrice, lastBuyAt, lastSellPrice, lastSellAt);
	}
}
