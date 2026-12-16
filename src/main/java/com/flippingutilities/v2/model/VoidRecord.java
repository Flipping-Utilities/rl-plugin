package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * Tombstone of a transaction ({@code k = "xv"}). Sticky: a voided transaction is never revived (a new one is written
 * instead). Its input units become open lots again and its outputs are re-matched or become missing buys.
 */
@Value
@Builder(toBuilder = true)
public class VoidRecord implements LedgerRecord
{
	/** Id of the voided transaction. */
	String transactionId;
	long at;
	/** "rematch", "decision", "revert", "cascade", "delete", "late", "sync". */
	String reason;
	/** Id of the decision (or transaction, for cascades) that caused it; null for engine rematches. */
	String by;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.VOID;
	}
}
