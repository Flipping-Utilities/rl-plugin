package com.flippingutilities.v2.live;

import lombok.Builder;
import lombok.Value;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Turns replayed positions + slots + wiki prices into a {@link LiveSnapshot}. Pure (no client, no threads), so the
 * same math is unit tested and shared by any provider.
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

	/** Replay result of one account + item. */
	@Value
	public static class ItemState
	{
		String accountId;
		int itemId;
		String itemName;
		OpenLotReplay.Result replay;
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

	@Value
	@Builder
	public static class Inputs
	{
		String accountId;
		long sessionStartMs;
		long loggedInMs;
		/** accountId -> itemId -> replay. */
		Map<String, Map<Integer, ItemState>> items;
		Map<Integer, LimitInfo> limits;
		List<SlotInput> slots;
		Map<Integer, MarketPrices> market;
		Settings settings;
	}

	private SnapshotBuilder()
	{
	}

	public static LiveSnapshot build(long generation, long nowMs, Inputs in)
	{
		Settings settings = in.getSettings() == null ? Settings.builder().build() : in.getSettings();
		Map<Integer, MarketPrices> market = in.getMarket() == null ? Collections.emptyMap() : in.getMarket();

		Map<String, Map<Integer, Position>> positions = new HashMap<>();
		if (in.getItems() != null)
		{
			for (Map.Entry<String, Map<Integer, ItemState>> acc : in.getItems().entrySet())
			{
				Map<Integer, Position> byItem = new HashMap<>(acc.getValue().size() * 2);
				for (ItemState s : acc.getValue().values())
				{
					byItem.put(s.getItemId(), position(s, market.get(s.getItemId()), settings, nowMs));
				}
				positions.put(acc.getKey(), Collections.unmodifiableMap(byItem));
			}
		}

		Map<Integer, ItemState> mine = in.getAccountId() == null || in.getItems() == null
			? Collections.emptyMap()
			: in.getItems().getOrDefault(in.getAccountId(), Collections.emptyMap());

		List<SlotView> slots = new ArrayList<>(8);
		for (int i = 0; i < 8; i++)
		{
			SlotInput si = in.getSlots() != null && i < in.getSlots().size() ? in.getSlots().get(i) : null;
			if (si == null || si.getPhase() == SlotView.Phase.EMPTY || si.getItemId() <= 0)
			{
				slots.add(SlotView.empty(i));
				continue;
			}
			slots.add(slot(si, market.get(si.getItemId()), mine.get(si.getItemId()), settings, nowMs));
		}

		long sessionProfit = 0;
		int flips = 0;
		int missing = 0;
		List<SaleResult> sessionSales = new ArrayList<>();
		for (ItemState s : mine.values())
		{
			for (SaleResult sale : s.getReplay().sales.values())
			{
				if (sale.getClosedAt() < in.getSessionStartMs())
				{
					continue;
				}
				sessionProfit += sale.getProfit();
				if (sale.getMatchedQty() > 0)
				{
					flips++;
				}
				if (sale.getUnmatchedQty() > 0)
				{
					missing++;
				}
				if (sale.isFinished())
				{
					sessionSales.add(sale);
				}
			}
		}
		sessionSales.sort(Comparator.comparingLong(SaleResult::getClosedAt));

		return new LiveSnapshot(generation, nowMs, in.getAccountId(), Collections.unmodifiableMap(positions),
			Collections.unmodifiableList(slots),
			new SessionTotals(in.getSessionStartMs(), sessionProfit, flips, missing, in.getLoggedInMs()),
			in.getLimits() == null ? Collections.emptyMap() : Collections.unmodifiableMap(in.getLimits()),
			market, Collections.unmodifiableList(sessionSales));
	}

	static Position position(ItemState s, MarketPrices market, Settings settings, long nowMs)
	{
		OpenLotReplay.Result r = s.getReplay();
		long held = r.heldQty();
		long cost = r.heldCost();
		MarketPrices.Valuation valuation = market == null ? null : market.sellValuation(settings.getMinValuationVolume());
		Long ifSold = held > 0 && valuation != null
			? LiveTax.profitIfSold(s.getItemId(), valuation.getPrice(), held, cost, nowMs)
			: null;
		return Position.builder()
			.accountId(s.getAccountId())
			.itemId(s.getItemId())
			.itemName(s.getItemName())
			.heldQty(held)
			.costTotal(cost)
			.heldSince(r.heldSince())
			.breakEven(held > 0 ? LiveTax.breakEvenSell(s.getItemId(), cost, held, nowMs) : null)
			.valuation(valuation)
			.profitIfSoldNow(ifSold)
			.lastBuyPrice(r.lastBuyPrice)
			.lastBuyAt(r.lastBuyAt)
			.lastSellPrice(r.lastSellPrice)
			.lastSellAt(r.lastSellAt)
			.lastSale(r.lastSale())
			.openLots(r.openLots)
			.recentFills(r.recentFills)
			.build();
	}

	static SlotView slot(SlotInput si, MarketPrices m, ItemState item, Settings settings, long nowMs)
	{
		SaleResult soFar = item == null || si.getTradeId() == null ? null : item.getReplay().sales.get(si.getTradeId());
		return slot(si, m, soFar, item == null ? null : item.getReplay().openLots, settings, nowMs);
	}

	/**
	 * @param soFar what the slot's sell trade made so far (its matched part), or null when nothing of it is recorded
	 * @param lots  the account's held lots of the item, oldest first, or null when it holds none it knows of
	 */
	static SlotView slot(SlotInput si, MarketPrices m, SaleResult soFar, List<OpenLotReplay.Lot> lots, Settings settings,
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
	static Long costOfFirst(List<OpenLotReplay.Lot> lots, long qty)
	{
		if (qty <= 0)
		{
			return 0L;
		}
		long need = qty;
		long cost = 0;
		for (OpenLotReplay.Lot lot : lots)
		{
			long take = Math.min(need, lot.remainingQty);
			cost += com.flippingutilities.flips.FlipCalculator.share(lot.remainingCost, 0, take, lot.remainingQty);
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
