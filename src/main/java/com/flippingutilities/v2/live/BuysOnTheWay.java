package com.flippingutilities.v2.live;

import java.util.Collections;
import java.util.Set;
import lombok.Value;

/**
 * Which buys of an account can still reach the ledger: seen here, or on another PC, but not recorded yet. A sale without a buy
 * says {@link SnapshotBuilder#ON_ITS_WAY} while its buy can be one of them, and only then.
 */
@Value
public class BuysOnTheWay
{
	public static final BuysOnTheWay NONE = new BuysOnTheWay(false, Collections.emptySet(), Collections.emptySet());

	/** Any item's: the account is being upgraded or rebuilt, or its offers wait for another PC's lines. */
	boolean all;
	/** Items with a buy on its way to the ledger. */
	Set<Integer> items;
	/** Items with units of a running buy that are recorded with its next line. Those of a sell order already there never are. */
	Set<Integer> running;

	/** A sale, or a sell order in a slot, can still get its buy. */
	public boolean ofSale(int itemId)
	{
		return all || items.contains(itemId);
	}

	/** Units about to be offered can have been bought just now. */
	public boolean ofNextSale(int itemId)
	{
		return ofSale(itemId) || running.contains(itemId);
	}
}
