package com.flippingutilities.v2.ledger;

/** A command the engine refused (a decision that cannot apply). Nothing changed and nothing is journaled. */
public class LedgerException extends RuntimeException
{
	public LedgerException(String message)
	{
		super(message);
	}
}
