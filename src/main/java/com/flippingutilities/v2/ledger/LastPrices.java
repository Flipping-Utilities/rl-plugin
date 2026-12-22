package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Value;

/**
 * An account's latest trades of one item, for the live surfaces (the "last buy/sell" chips, chart dots, "your last
 * flip"): trades with a fill, neither deleted nor excluded, in replay order (update time, buys before sells at the same
 * instant, creation time, id). Immutable.
 * <p>
 * {@link LedgerSnapshot#getLastPrices} has the hot window's (the last two months); an item last traded before that is
 * read from its history when a surface shows it ({@link #of}) and laid under the hot part ({@link #over}).
 */
@Value
public class LastPrices
{
	/** How many of the newest trades {@link #recent} keeps. */
	public static final int RECENT = 30;
	public static final LastPrices NONE = new LastPrices(null, null, null, null, Collections.emptyList());

	/** The latest buy / sell trade, or null. */
	TradeRecord lastBuy;
	TradeRecord lastSell;
	/** The item's latest transaction on the account (newest closing time), or null. */
	TransactionRecord lastSale;
	/** The latest one that is a flip (or reverse flip) with a known profit, or null. */
	TransactionRecord lastFlip;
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

	/** When the item was last traded, 0 if never. */
	public long lastAt()
	{
		return Math.max(lastBuy == null ? 0 : lastBuy.getUpdatedAt(), lastSell == null ? 0 : lastSell.getUpdatedAt());
	}

	/** Nothing older can add to it. */
	public boolean isComplete()
	{
		return lastBuy != null && lastSell != null && lastFlip != null;
	}

	LastPrices withSale(TransactionRecord sale, TransactionRecord flip)
	{
		return new LastPrices(lastBuy, lastSell, sale, flip, recent);
	}

	static boolean isFlip(TransactionRecord x)
	{
		return (x.getType() == TxKind.FLIP || x.getType() == TxKind.REVERSE) && x.getProfit() != null;
	}

	/** This part (newer) over {@code older}: what this one lacks comes from there. */
	public LastPrices over(LastPrices older)
	{
		if (older == null || older == NONE)
		{
			return this;
		}
		List<TradeRecord> both = recent;
		if (recent.size() < RECENT && !older.recent.isEmpty())
		{
			Map<String, TradeRecord> byId = new LinkedHashMap<>();
			older.recent.forEach(t -> byId.put(t.getId(), t));
			recent.forEach(t -> byId.put(t.getId(), t));
			both = newest(new ArrayList<>(byId.values()));
		}
		return new LastPrices(lastBuy != null ? lastBuy : older.lastBuy, lastSell != null ? lastSell : older.lastSell,
			lastSale != null ? lastSale : older.lastSale, lastFlip != null ? lastFlip : older.lastFlip, both);
	}

	private static List<TradeRecord> newest(List<TradeRecord> trades)
	{
		trades.sort(SnapshotPublisher.TRADE_ORDER);
		return Collections.unmodifiableList(new ArrayList<>(trades.subList(Math.max(0, trades.size() - RECENT), trades.size())));
	}

	/** The trade-level part (no sale) of the trades counted. */
	static LastPrices latest(List<TradeRecord> trades)
	{
		TradeRecord buy = null;
		TradeRecord sell = null;
		List<TradeRecord> recent = newest(trades);
		for (int i = trades.size() - 1; i >= 0 && (buy == null || sell == null); i--)
		{
			TradeRecord t = trades.get(i);
			if (t.isBuy() && buy == null)
			{
				buy = t;
			}
			else if (!t.isBuy() && sell == null)
			{
				sell = t;
			}
		}
		return new LastPrices(buy, sell, null, null, recent);
	}

	/** True for a trade the last prices count. */
	static boolean counts(TradeRecord t)
	{
		return t.getFilledQty() > 0 && !t.isDeleted() && !t.isExcluded();
	}

	/** The latest trades and sales of an item over its whole history on one account. */
	public static LastPrices of(String account, int itemId, LedgerEngine.ItemHistory history)
	{
		Map<String, TradeRecord> trades = new LinkedHashMap<>();
		for (StoredRecord s : history.getFacts())
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof TradeRecord && ((TradeRecord) r).getItemId() == itemId && account.equals(((TradeRecord) r).getAccount()))
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
		}
		TransactionRecord sale = null;
		TransactionRecord flip = null;
		for (TransactionRecord x : history.getTransactions())
		{
			if (!account.equals(x.getAccount()) || !isOf(x, itemId, trades))
			{
				continue;
			}
			if (sale == null || EngineState.HOT_ORDER.compare(x, sale) > 0)
			{
				sale = x;
			}
			if (isFlip(x) && (flip == null || EngineState.HOT_ORDER.compare(x, flip) > 0))
			{
				flip = x;
			}
		}
		trades.values().removeIf(t -> !counts(t));
		return latest(new ArrayList<>(trades.values())).withSale(sale, flip);
	}

	/** A transaction of the item itself: its recipe's product, or its first output's; not one that only used it. */
	private static boolean isOf(TransactionRecord x, int itemId, Map<String, TradeRecord> trades)
	{
		if (x.getTree() != null)
		{
			return x.getTree().getItemId() == itemId;
		}
		if (x.getOutputs().isEmpty())
		{
			return true;
		}
		String ref = x.getOutputs().get(0).getRef();
		return !Refs.isFill(ref) || trades.containsKey(Refs.id(ref));
	}
}
