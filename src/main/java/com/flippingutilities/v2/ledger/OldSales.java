package com.flippingutilities.v2.ledger;

import java.util.Collections;
import java.util.Set;
import lombok.Value;

/**
 * What an account's transactions closed from a time up to {@link LedgerSnapshot#getHotStart} add up to: the part of an old
 * session that the snapshot doesn't hold ({@link LedgerEngine#oldSales}).
 */
@Value
public class OldSales
{
	public static final OldSales NONE = new OldSales(0, 0, 0, 0, Collections.emptySet());

	/** Sales with a known profit ({@link PeriodTotals.Row#flips}). */
	long flips;
	/** Known profit. */
	long profit;
	/** Transactions with an unknown profit. */
	long unknownCount;
	/** It holds while the snapshot has this version for the account ({@link LedgerSnapshot#getOldVersions}). */
	long version;
	/** Those of {@link #flips} that sold more since: still one flip each. */
	Set<String> goingOn;
}
