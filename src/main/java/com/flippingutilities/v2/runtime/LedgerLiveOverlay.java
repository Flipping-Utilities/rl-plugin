package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.live.BuyWindow;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.OpenLotReplay;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SessionTotals;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.live.V1LiveSnapshotAdapter;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * The ledger behind the live surfaces (W11's snapshot, read by the slot overlay, offer chips, HUD, chat lines and the
 * Trade tab): for every upgraded account, positions are the ledger's open lots in the flip pool (Investments and
 * Kept are left out, the way the sidebar counts them), the session's profit is the ledger's, and GE limits count
 * the buys 2.0 recorded: the 1.x copy is loaded from a frozen file, so after a restart it lacks every buy since the
 * upgrade. Slots, prices and the trade-level fields (last buy/sell, chart dots) stay the 1.x replay's.
 * <p>
 * The live snapshot is keyed by 1.x display name, the ledger by account hash: {@code hashOf} maps an upgraded
 * account's name to its hash (null while the account is on 1.x).
 * <p>
 * Runs on the snapshot adapter's thread and only reads the engine's published snapshot (a volatile reference).
 */
public final class LedgerLiveOverlay implements V1LiveSnapshotAdapter.Overlay
{
	private final java.util.function.Supplier<LedgerSnapshot> ledger;
	private final java.util.function.Function<String, String> hashOf;
	private final java.util.function.Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys;
	private final java.util.function.IntUnaryOperator limitSize;

	/**
	 * @param recentBuys an account's recent buys per item, by hash (null: not known, the 1.x limits stay)
	 * @param limitSize  an item's 4-hour buy limit (0: not known yet)
	 */
	public LedgerLiveOverlay(java.util.function.Supplier<LedgerSnapshot> ledger, java.util.function.Function<String, String> hashOf,
		java.util.function.Function<String, Map<Integer, List<BuyWindow.Buy>>> recentBuys, java.util.function.IntUnaryOperator limitSize)
	{
		this.ledger = ledger;
		this.hashOf = hashOf;
		this.recentBuys = recentBuys;
		this.limitSize = limitSize;
	}

	@Override
	public LiveSnapshot apply(LiveSnapshot s, SnapshotBuilder.Settings settings)
	{
		LedgerSnapshot l = ledger.get();
		if (l == null || l.getGeneration() == 0)
		{
			return s;
		}
		boolean any = false;
		Map<String, Map<Integer, Position>> positions = new HashMap<>(s.getPositions());
		java.util.Set<String> accounts = new java.util.HashSet<>(positions.keySet());
		if (s.getAccountId() != null)
		{
			accounts.add(s.getAccountId());
		}
		for (String account : accounts)
		{
			String hash = hashOf.apply(account);
			if (hash == null)
			{
				continue;
			}
			any = true;
			positions.put(account, positionsOf(account, hash, s, l, settings));
		}
		if (!any)
		{
			return s;
		}
		SessionTotals session = s.getSession();
		String hash = s.getAccountId() == null ? null : hashOf.apply(s.getAccountId());
		if (hash != null)
		{
			long profit = 0;
			int flips = 0;
			int missing = 0;
			for (TransactionRecord x : l.getSessionSales())
			{
				if (hash.equals(x.getAccount()) && x.getClosedAt() >= session.getStartMs())
				{
					if (x.getProfit() != null)
					{
						profit += x.getProfit();
						flips++;
					}
					else
					{
						missing++;
					}
				}
			}
			session = new SessionTotals(session.getStartMs(), profit, flips, missing, session.getLoggedInMs());
		}
		return new LiveSnapshot(s.getGeneration(), s.getComputedAtMs(), s.getAccountId(), Collections.unmodifiableMap(positions),
			s.getSlots(), session, limits(hash, s), s.getMarket(), s.getSessionSales());
	}

	private Map<Integer, LimitInfo> limits(String hash, LiveSnapshot s)
	{
		Map<Integer, List<BuyWindow.Buy>> buys = hash == null ? null : recentBuys.apply(hash);
		if (buys == null)
		{
			return s.getLimits();
		}
		Map<Integer, LimitInfo> out = new HashMap<>();
		buys.forEach((item, list) ->
		{
			BuyWindow.Usage u = BuyWindow.at(list, s.getComputedAtMs());
			if (u != null)
			{
				out.put(item, new LimitInfo(item, limitSize.applyAsInt(item), (int) Math.min(Integer.MAX_VALUE, u.getUsed()), u.getResetAt()));
			}
		});
		return Collections.unmodifiableMap(out);
	}

	private static Map<Integer, Position> positionsOf(String account, String hash, LiveSnapshot s, LedgerSnapshot l,
		SnapshotBuilder.Settings settings)
	{
		Map<Integer, Position> v1 = s.getPositions().getOrDefault(account, Collections.emptyMap());
		Map<Integer, LedgerPosition> held = l.getPositions().getOrDefault(hash, Collections.emptyMap());
		Map<Integer, Position> out = new HashMap<>(v1.size() + held.size());
		long now = s.getComputedAtMs();
		for (Map.Entry<Integer, Position> e : v1.entrySet())
		{
			if (!held.containsKey(e.getKey()))
			{
				// traded before, nothing open in the ledger: keep the trade-level fields, no holding
				out.put(e.getKey(), e.getValue().toBuilder().heldQty(0).costTotal(0).heldSince(null).breakEven(null)
					.profitIfSoldNow(null).openLots(Collections.emptyList()).build());
			}
		}
		for (Map.Entry<Integer, LedgerPosition> e : held.entrySet())
		{
			int item = e.getKey();
			LedgerPosition p = e.getValue();
			List<OpenLotReplay.Lot> lots = new ArrayList<>();
			long qty = 0;
			long cost = 0;
			Long since = null;
			for (Ledger.OpenUnits u : p.getOpenLots())
			{
				if (u.pool != null && u.pool != Pool.FLIP)
				{
					continue;
				}
				long c = u.value() == null ? 0 : u.value();
				qty += u.qty();
				cost += c;
				since = since == null ? u.orderTime : Math.min(since, u.orderTime);
				lots.add(new OpenLotReplay.Lot(Refs.isFill(u.ref) ? Refs.id(u.ref) : u.ref, u.orderTime, u.qty(), u.qty(), c));
			}
			Position base = v1.get(item);
			MarketPrices m = s.market(item);
			MarketPrices.Valuation valuation = m == null ? null : m.sellValuation(settings.getMinValuationVolume());
			Long ifSold = qty > 0 && valuation != null ? LiveTax.profitIfSold(item, valuation.getPrice(), qty, cost, now) : null;
			Position.PositionBuilder b = base != null ? base.toBuilder() : Position.builder().accountId(account).itemId(item);
			out.put(item, b.heldQty(qty).costTotal(cost).heldSince(qty > 0 ? since : null)
				.breakEven(qty > 0 ? LiveTax.breakEvenSell(item, cost, qty, now) : null).valuation(valuation)
				.profitIfSoldNow(ifSold).openLots(lots).build());
		}
		return Collections.unmodifiableMap(out);
	}
}
