package com.flippingutilities.sync;

import java.util.Objects;

/**
 * The client side of the contract's merge rules, applied when pulled trades meet local ones.
 */
public final class TradeMerge
{
	private TradeMerge()
	{
	}

	/**
	 * Fill facts never move backwards: more filled units win; at equal fills a terminal state (COMPLETE/CANCELLED)
	 * beats ACTIVE; otherwise the later updatedAt wins. Trades created on the site have no game facts, so for them
	 * the later modifiedAt wins.
	 */
	public static boolean incomingFactsWin(Trade current, Trade incoming)
	{
		if (Trade.SOURCE_SITE.equals(incoming.getSource()) || Trade.SOURCE_SITE.equals(current.getSource()))
		{
			return modifiedAt(incoming) > modifiedAt(current);
		}
		if (incoming.getFilledQty() != current.getFilledQty())
		{
			return incoming.getFilledQty() > current.getFilledQty();
		}
		if (incoming.isTerminal() != current.isTerminal())
		{
			return incoming.isTerminal();
		}
		return incoming.getUpdatedAt() > current.getUpdatedAt();
	}

	/** User fields (note, excluded, deleted): last writer wins on modifiedAt. */
	public static boolean incomingUserFieldsWin(Trade current, Trade incoming)
	{
		return modifiedAt(incoming) > modifiedAt(current);
	}

	static long modifiedAt(Trade t)
	{
		return t.getModifiedAt() == null ? 0 : t.getModifiedAt();
	}

	/**
	 * Identifies the pushed state of a trade, so an acknowledgement only clears the outbox entry if the trade hasn't
	 * changed again since it was sent.
	 */
	public static String fingerprint(Trade t)
	{
		return t.getItemId() + "|" + t.isBuy() + "|" + t.getFilledQty() + "|" + t.getTotalQty() + "|" + t.getSpent()
			+ "|" + t.getState() + "|" + t.getCreatedAt() + "|" + t.getUpdatedAt() + "|" + t.getSlot()
			+ "|" + t.getTicksToFirstFill() + "|" + Objects.toString(t.getNote()) + "|" + t.isExcluded()
			+ "|" + t.isDeleted() + "|" + t.getModifiedAt();
	}
}
