package com.flippingutilities.v2.model;

/**
 * The {@code k} code of every record kind. Frequent journal lines get one-letter codes.
 */
public final class Kinds
{
	/** First line of every journal file: schema version and owner. */
	public static final String HEADER = "h";
	public static final String TRADE = "t";
	public static final String FILL = "f";
	public static final String MOVEMENT = "m";
	public static final String TRANSACTION = "x";
	/** Tombstone of a transaction (transactions are create-only). */
	public static final String VOID = "xv";
	public static final String DECISION = "d";
	public static final String ACCOUNT = "acct";
	public static final String GROUP = "grp";
	public static final String POLICY = "pol";
	public static final String SUGGESTION = "sug";

	private Kinds()
	{
	}
}
