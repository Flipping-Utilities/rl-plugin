package com.flippingutilities.v2.live;

import com.flippingutilities.v2.model.Shares;
import lombok.Builder;
import lombok.Value;

import java.util.List;

/**
 * What the live snapshot derives for a GE slot from the account's lots and the wiki prices. Pure (no client, no threads).
 */
public final class SnapshotBuilder
{
	/** A slot as read from the client on the client thread (raw facts, no derived values). */
	@Value
	@Builder
	public static class SlotInput
	{
		int index;
		int itemId;
		String itemName;
		boolean buy;
		SlotView.Phase phase;
		long listedPrice;
		long filledQty;
		long totalQty;
		long spent;
		Long lastActivityAt;
		/** Id of the trade in the history, to find what a running sell has made so far; may be null. */
		String tradeId;
	}

	/** Settings that change derived values. */
	@Value
	@Builder
	public static class Settings
	{
		/** Undercut in gp (used when {@link #undercutPercent} is 0). */
		@Builder.Default
		long undercutGp = 1;
		/** Undercut in percent of the wiki price; 0 to use {@link #undercutGp}. */
		@Builder.Default
		double undercutPercent = 0;
		/** Minimum units traded in a window for its average to value holdings. */
		@Builder.Default
		long minValuationVolume = 1;
	}

	private SnapshotBuilder()
	{
	}

	/**
	 * @param soFar what the slot's sell trade made so far (its matched part), or null when nothing of it is recorded
	 * @param lots  the account's held lots of the item, oldest first, or null when it holds none it knows of
	 */
	static SlotView slot(SlotInput si, MarketPrices m, SaleResult soFar, List<OpenLot> lots, Settings settings,
		long nowMs)
	{
		SlotView.SlotViewBuilder b = SlotView.builder()
			.index(si.getIndex())
			.itemId(si.getItemId())
			.itemName(si.getItemName())
			.buy(si.isBuy())
			.phase(si.getPhase())
			.listedPrice(si.getListedPrice())
			.filledQty(si.getFilledQty())
			.totalQty(si.getTotalQty())
			.lastActivityAt(si.getLastActivityAt());

		// competition, with the same thresholds as the v1 slot borders (SlotPredictedState)
		SlotView.Competition competition = SlotView.Competition.UNKNOWN;
		long threshold = 0;
		long thresholdTime = 0;
		long outbidBy = 0;
		Long reprice = null;
		if (m != null && m.hasHigh() && m.hasLow())
		{
			if (si.isBuy())
			{
				threshold = Math.min(m.getLow(), m.getHigh());
				thresholdTime = threshold == m.getLow() ? m.getLowTime() : m.getHighTime();
				competition = si.getListedPrice() >= threshold ? SlotView.Competition.COMPETITIVE : SlotView.Competition.OUTBID;
				outbidBy = Math.max(0, threshold - si.getListedPrice());
				reprice = threshold + undercut(threshold, settings);
			}
			else
			{
				threshold = Math.max(m.getLow(), m.getHigh());
				thresholdTime = threshold == m.getHigh() ? m.getHighTime() : m.getLowTime();
				competition = si.getListedPrice() <= threshold ? SlotView.Competition.COMPETITIVE : SlotView.Competition.OUTBID;
				outbidBy = Math.max(0, si.getListedPrice() - threshold);
				reprice = Math.max(1, threshold - undercut(threshold, settings));
			}
		}
		b.competition(competition).marketPrice(threshold).marketPriceTime(thresholdTime).outbidBy(outbidBy)
			.repricePrice(reprice);

		// profit if the whole offer fills
		if (si.isBuy())
		{
			MarketPrices.Valuation v = m == null ? null : m.sellValuation(settings.getMinValuationVolume());
			if (v == null)
			{
				b.profitUnknownReason("no wiki price");
			}
			else
			{
				long remaining = Math.max(0, si.getTotalQty() - si.getFilledQty());
				long cost = si.getSpent() + remaining * si.getListedPrice();
				b.profitIfFilled(LiveTax.netUnit(si.getItemId(), v.getPrice(), nowMs) * si.getTotalQty() - cost);
			}
		}
		else
		{
			long remaining = Math.max(0, si.getTotalQty() - si.getFilledQty());
			long soFarProfit = 0;
			boolean missing = false;
			if (soFar != null)
			{
				soFarProfit = soFar.getProfit();
				missing = soFar.getUnmatchedQty() > 0;
			}
			else if (si.getFilledQty() > 0)
			{
				// the history doesn't have this trade (yet): value the filled part like the remaining part
				remaining = si.getTotalQty();
			}
			Long remainingCost = lots == null ? null : costOfFirst(lots, remaining);
			if (missing || remainingCost == null)
			{
				b.profitUnknownReason("missing buy");
			}
			else
			{
				b.profitIfFilled(soFarProfit + LiveTax.netUnit(si.getItemId(), si.getListedPrice(), nowMs) * remaining - remainingCost);
			}
		}
		return b.build();
	}

	/** FIFO cost of the first {@code qty} held units, or null when fewer are held. */
	static Long costOfFirst(List<OpenLot> lots, long qty)
	{
		if (qty <= 0)
		{
			return 0L;
		}
		long need = qty;
		long cost = 0;
		for (OpenLot lot : lots)
		{
			long take = Math.min(need, lot.remainingQty);
			cost += Shares.share(lot.remainingCost, 0, take, lot.remainingQty);
			need -= take;
			if (need == 0)
			{
				return cost;
			}
		}
		return null;
	}

	/** The undercut amount for a price: N% of it (at least 1 gp) or N gp. */
	public static long undercut(long price, Settings settings)
	{
		if (settings.getUndercutPercent() > 0)
		{
			return Math.max(1, Math.round(price * settings.getUndercutPercent() / 100d));
		}
		return Math.max(0, settings.getUndercutGp());
	}
}
