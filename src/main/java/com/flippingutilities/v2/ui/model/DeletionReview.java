package com.flippingutilities.v2.ui.model;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Value;

/**
 * Trades removed from an account's 1.x file outside 2.0, waiting for the user (review m3): each one with the
 * transactions it counts in, so the user picks trade by trade and sees the profit at stake before anything is
 * deleted.
 */
@Value
public class DeletionReview
{
	String accountId;
	String displayName;
	List<Row> rows;
	/** Profit of every transaction a held trade counts in, by transaction id. */
	Map<String, Long> transactionProfit;

	@Value
	public static class Row
	{
		String tradeId;
		String itemName;
		boolean buy;
		long qty;
		long spent;
		/** When it last changed (epoch ms). */
		long at;
		/** The transactions it counts in: deleting it takes their profit away (or re-matches what's left). */
		List<String> transactions;
	}

	/** Profit of the transactions the given trades count in, each transaction once. */
	public long profit(Set<String> tradeIds)
	{
		Set<String> txs = new HashSet<>();
		for (Row r : rows)
		{
			if (tradeIds.contains(r.tradeId))
			{
				txs.addAll(r.transactions);
			}
		}
		long p = 0;
		for (String t : txs)
		{
			p += transactionProfit.getOrDefault(t, 0L);
		}
		return p;
	}
}
