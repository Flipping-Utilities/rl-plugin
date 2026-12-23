package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.model.Pool;
import java.util.Collection;
import lombok.Value;

/**
 * Units held and what they cost: one way to value them, so the Trade tab, the item page, Holdings and the Profit tab say the
 * same of the same stock.
 */
@Value
class Stock
{
	static final Stock NONE = new Stock(0, 0L);

	long qty;
	/** Null when the price of some of them isn't known. */
	Long cost;

	static Stock of(Collection<Ledger.OpenUnits> units)
	{
		long qty = 0;
		Long cost = 0L;
		for (Ledger.OpenUnits u : units)
		{
			Long value = u.value();
			qty += u.qty();
			cost = cost == null || value == null ? null : Long.valueOf(cost + value);
		}
		return new Stock(qty, cost);
	}

	/** What the accounts hold of an item to flip. */
	static Stock toFlip(LedgerSnapshot ledger, Collection<String> accounts, int item)
	{
		Stock all = NONE;
		for (String a : accounts)
		{
			LedgerPosition p = ledger.position(a, item);
			for (Ledger.OpenUnits u : p == null ? java.util.Collections.<Ledger.OpenUnits>emptyList() : p.getOpenLots())
			{
				if (poolOf(u) == Pool.FLIP)
				{
					Long value = u.value();
					all = new Stock(all.qty + u.qty(), all.cost == null || value == null ? null : Long.valueOf(all.cost + value));
				}
			}
		}
		return all;
	}

	static Pool poolOf(Ledger.OpenUnits u)
	{
		return u.pool == null ? Pool.FLIP : u.pool;
	}

	Long average()
	{
		return qty <= 0 || cost == null ? null : Long.valueOf(cost / qty);
	}

	Long breakEven(int item, long nowMs)
	{
		return qty <= 0 || cost == null ? null : LiveTax.breakEvenSell(item, cost, qty, nowMs);
	}

	/** What one sells for now, or null without a price. */
	static Long price(LiveSnapshot live, int item)
	{
		MarketPrices m = live == null ? null : live.market(item);
		MarketPrices.Valuation v = m == null ? null : m.sellValuation(1);
		return v == null ? null : Long.valueOf(v.getPrice());
	}

	/** What selling it all at that price brings after tax, or null without a price. */
	Long worth(LiveSnapshot live, int item, long nowMs)
	{
		Long price = price(live, item);
		return price == null ? null : Long.valueOf(LiveTax.profitIfSold(item, price, qty, 0, nowMs));
	}

	/** What selling it all now makes, or null without a price or a cost. */
	Long gain(LiveSnapshot live, int item, long nowMs)
	{
		Long worth = qty <= 0 || cost == null ? null : worth(live, item, nowMs);
		return worth == null ? null : Long.valueOf(worth - cost);
	}
}
