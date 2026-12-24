package com.flippingutilities.v2.live;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import lombok.Value;

/**
 * Which buys of an account can still reach the ledger: seen here, or on another PC, but not recorded yet. A sale without a buy
 * says {@link SnapshotBuilder#ON_ITS_WAY} while its buy can be one of them, and only then.
 */
@Value
public class BuysOnTheWay
{
	public static final BuysOnTheWay NONE = new BuysOnTheWay(false, Collections.emptySet(), Collections.emptyMap());

	/** Any item's: the account is being upgraded or rebuilt, or its offers wait for another PC's lines. */
	boolean all;
	/** Items with a buy on its way to the ledger. */
	Set<Integer> items;
	/** Units of running buys, by item, that are recorded with the next line. Those of a sell order already there never are. */
	Map<Integer, Long> running;

	/** A sale, or a sell order in a slot, can still get its buy. */
	public boolean ofSale(int itemId)
	{
		return all || items.contains(itemId);
	}

	/** So many units about to be offered, without a buy as far as is known, can have been bought just now. */
	public boolean ofNextSale(int itemId, long units)
	{
		return ofSale(itemId) || running.getOrDefault(itemId, 0L) >= units;
	}
}
