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
	/** Why a profit isn't known, as every surface words it. */
	public static final String MISSING_BUY = "missing buy";
	/** No buy yet, but one can still come ({@link BuysOnTheWay}): said instead of {@link #MISSING_BUY}, and right again by itself. */
	public static final String ON_ITS_WAY = "buy on its way";
	public static final String COST_UNKNOWN = "cost unknown";
	public static final String NO_PRICE = "no wiki price";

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
	 * @param waits the buy of what it sells can still come
	 */
	static SlotView slot(SlotInput si, MarketPrices m, SaleResult soFar, List<OpenLot> lots, boolean waits, Settings settings,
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

		// competition, with the thresholds of 1.x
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
				competition = si.getListedPrice() < threshold ? SlotView.Competition.OUTBID
					: si.getListedPrice() > Math.max(m.getLow(), m.getHigh()) ? SlotView.Competition.OVERCUT : SlotView.Competition.COMPETITIVE;
				outbidBy = Math.max(0, threshold - si.getListedPrice());
				reprice = threshold + undercut(threshold, settings);
			}
			else
			{
				threshold = Math.max(m.getLow(), m.getHigh());
				thresholdTime = threshold == m.getHigh() ? m.getHighTime() : m.getLowTime();
				competition = si.getListedPrice() > threshold ? SlotView.Competition.OUTBID
					: si.getListedPrice() < Math.min(m.getLow(), m.getHigh()) ? SlotView.Competition.OVERCUT : SlotView.Competition.COMPETITIVE;
				outbidBy = Math.max(0, si.getListedPrice() - threshold);
				reprice = Math.max(1, threshold - undercut(threshold, settings));
			}
		}
		b.competition(competition).marketPrice(threshold).marketPriceTime(thresholdTime).outbidBy(outbidBy)
			.repricePrice(reprice);

		// profit if the whole offer fills; a finished one won't fill any further
		long total = si.getPhase() == SlotView.Phase.DONE ? si.getFilledQty() : si.getTotalQty();
		long remaining = Math.max(0, total - si.getFilledQty());
		if (total <= 0)
		{
			return b.build(); // cancelled before anything traded
		}
		if (si.isBuy())
		{
			MarketPrices.Valuation v = m == null ? null : m.sellValuation(settings.getMinValuationVolume());
			if (v == null)
			{
				b.profitUnknownReason(NO_PRICE);
			}
			else
			{
				long cost = si.getSpent() + remaining * si.getListedPrice();
				b.resalePrice(v.getPrice()).profitIfFilled(LiveTax.netUnit(si.getItemId(), v.getPrice(), nowMs) * total - cost);
			}
			return b.build();
		}
		// a sale the history doesn't have (yet), or its latest units (recorded some seconds to an hour after they sell): valued like the remaining part
		long open = soFar == null ? total : Math.max(0, total - soFar.totalQty());
		String unknown = soFar == null ? null : soFar.unknownReason();
		Long openCost = open == 0 ? Long.valueOf(0) : lots == null ? null : costOfFirst(lots, open);
		if (unknown == null && openCost == null)
		{
			unknown = lots == null || lots.stream().mapToLong(l -> l.remainingQty).sum() < open ? MISSING_BUY : COST_UNKNOWN;
		}
		if (unknown != null)
		{
			b.profitUnknownReason(waits && MISSING_BUY.equals(unknown) ? ON_ITS_WAY : unknown);
		}
		else
		{
			b.profitIfFilled((soFar == null ? 0 : soFar.getProfit())
				+ LiveTax.netUnit(si.getItemId(), si.getListedPrice(), nowMs) * open - openCost);
		}
		return b.build();
	}

	/** FIFO cost of the first {@code qty} held units, or null when fewer are held or the cost of some isn't known. */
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
			if (lot.remainingCost == null)
			{
				return null;
			}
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
