package com.flippingutilities.flips;

import com.flippingutilities.sync.Trade;
import com.flippingutilities.v2.model.Shares;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * The chronological FIFO of fifo_v2 over one account + item, shared by {@link FlipCalculator} and the 2.0 live replay
 * ({@code v2.live.OpenLotReplay}): a sell is funded by the oldest buys replayed before it, at the conserving share of
 * each buy's spent; what is left of the buys are the open lots. The 2.0 ledger has its own causal FIFO (fills, pools,
 * decisions): this one is the trade-level contract the site mirrors.
 */
public final class FifoMatcher
{
	/** fifo_v2 replay order: updatedAt, buys before sells at the same instant, then createdAt, then id. */
	public static final Comparator<Trade> REPLAY_ORDER = Comparator.comparingLong(Trade::getUpdatedAt)
		.thenComparing(t -> t.isBuy() ? 0 : 1)
		.thenComparingLong(Trade::getCreatedAt)
		.thenComparing(t -> t.getId() == null ? "" : t.getId());

	/** What a replay reports, trade by trade in replay order. */
	public interface Sink
	{
		/** A buy, before it becomes a lot. */
		default void buy(Trade buy)
		{
		}

		/**
		 * A sell: {@code matched} of its units were funded by lots costing {@code buyTotal}; {@code openedAt} is the
		 * first lot's updatedAt (null when nothing matched).
		 */
		void sale(Trade sell, long matched, long buyTotal, Long openedAt);
	}

	/** What is left of a buy after the replay. */
	public static final class OpenLot
	{
		public final Trade trade;
		/** Units of the buy that sales took. */
		public final long used;

		OpenLot(Trade trade, long used)
		{
			this.trade = trade;
			this.used = used;
		}

		public long remainingQty()
		{
			return trade.getFilledQty() - used;
		}

		/** The cost of the units left, at the conserving share. */
		public long remainingCost()
		{
			return Shares.share(trade.getSpent(), used, trade.getFilledQty(), trade.getFilledQty());
		}
	}

	private static final class Lot
	{
		final Trade trade;
		long used;

		Lot(Trade trade)
		{
			this.trade = trade;
		}
	}

	private FifoMatcher()
	{
	}

	/**
	 * Replays trades already in {@link #REPLAY_ORDER} (or any order the caller wants matched as is) and returns the open
	 * lots, oldest first.
	 */
	public static List<OpenLot> replay(List<Trade> ordered, Sink sink)
	{
		Deque<Lot> lots = new ArrayDeque<>();
		for (Trade t : ordered)
		{
			if (t.isBuy())
			{
				sink.buy(t);
				lots.addLast(new Lot(t));
				continue;
			}
			long q = t.getFilledQty();
			long matched = 0;
			long buyTotal = 0;
			Long openedAt = null;
			while (matched < q && !lots.isEmpty())
			{
				Lot lot = lots.peekFirst();
				long lotQty = lot.trade.getFilledQty();
				long take = Math.min(lotQty - lot.used, q - matched);
				buyTotal += Shares.share(lot.trade.getSpent(), lot.used, lot.used + take, lotQty);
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
			sink.sale(t, matched, buyTotal, openedAt);
		}
		List<OpenLot> open = new ArrayList<>(lots.size());
		for (Lot l : lots)
		{
			open.add(new OpenLot(l.trade, l.used));
		}
		return open;
	}
}
