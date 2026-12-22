package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * An account's latest trades of one item in the hot window, for the live surfaces (the "last buy/sell" chips, chart
 * dots, "your last flip"): trades with a fill, neither deleted nor excluded, in replay order (update time, buys before
 * sells at the same instant, creation time, id). Immutable.
 */
@Value
public class LastPrices
{
	/** How many of the newest trades {@link #recent} keeps. */
	public static final int RECENT = 30;

	/** The latest buy / sell trade, or null. */
	TradeRecord lastBuy;
	TradeRecord lastSell;
	/** The item's latest transaction on the account (newest closing time), or null. */
	TransactionRecord lastSale;
	/** The newest trades (at most {@link #RECENT}), oldest first. */
	List<TradeRecord> recent;

	public static Long unitPrice(TradeRecord t)
	{
		return t == null || t.getFilledQty() <= 0 ? null : t.getSpent() / t.getFilledQty();
	}

	public Long lastBuyPrice()
	{
		return unitPrice(lastBuy);
	}

	public Long lastSellPrice()
	{
		return unitPrice(lastSell);
	}

	LastPrices withSale(TransactionRecord sale)
	{
		return new LastPrices(lastBuy, lastSell, sale, recent);
	}

	static final LastPrices NONE = new LastPrices(null, null, null, Collections.emptyList());
}
