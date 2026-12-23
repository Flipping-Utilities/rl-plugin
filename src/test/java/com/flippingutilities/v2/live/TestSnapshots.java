package com.flippingutilities.v2.live;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Value;

/** A {@link LiveSnapshot} from plain trades ({@link OpenLotReplay}), slots and prices, without a ledger. */
public final class TestSnapshots
{
	/** Replay result of one account + item. */
	@Value
	public static class ItemState
	{
		String accountId;
		int itemId;
		String itemName;
		OpenLotReplay.Result replay;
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
		List<SnapshotBuilder.SlotInput> slots;
		Map<Integer, MarketPrices> market;
		SnapshotBuilder.Settings settings;
	}

	private TestSnapshots()
	{
	}

	public static LiveSnapshot build(long generation, long nowMs, Inputs in)
	{
		SnapshotBuilder.Settings settings = in.getSettings() == null ? SnapshotBuilder.Settings.builder().build() : in.getSettings();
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
			SnapshotBuilder.SlotInput si = in.getSlots() != null && i < in.getSlots().size() ? in.getSlots().get(i) : null;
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

	static Position position(ItemState s, MarketPrices market, SnapshotBuilder.Settings settings, long nowMs)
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
			.lastFlip(r.lastFlip())
			.openLots(r.openLots)
			.recentFills(r.recentFills)
			.build();
	}

	static SlotView slot(SnapshotBuilder.SlotInput si, MarketPrices m, ItemState item, SnapshotBuilder.Settings settings, long nowMs)
	{
		SaleResult soFar = item == null || si.getTradeId() == null ? null : item.getReplay().sales.get(si.getTradeId());
		return SnapshotBuilder.slot(si, m, soFar, item == null ? null : item.getReplay().openLots, false, settings, nowMs);
	}
}
