package com.flippingutilities.v2.unresolved;

/**
 * The ids of a suggestion's answers ({@link Choice#getId}). They are wire strings: the sidebar and the screens send them
 * back to {@code accept}, bulk answers group by them, and the pass cache stores them, so a value never changes (a new
 * answer gets a new id). The guess of a detector answers with the detector's own name ({@link Det#RECIPE},
 * {@link Det#DECANT}, {@link Det#CROSS_ACCOUNT}, {@link Det#REVERSE}, {@link Det#REMATCH}).
 */
public final class AnswerId
{
	/** Leave it unresolved (a long-held lot: keep it as Flip stock). */
	public static final String LEAVE = "leave";
	/** "Enter what it cost…": takes a gp amount. */
	public static final String COST = "cost";
	/** "From another account…": takes an account name. */
	public static final String ACCOUNT = "account";
	/** A broken order: remove the extra (double-counted) order. */
	public static final String DELETE = "delete";
	/** A missing buy paid by the account's Kept units. */
	public static final String KEPT = "kept";
	/** A long-held lot moved to Investments. */
	public static final String INVEST = "invest";
	/** A long-held lot moved to Kept. */
	public static final String KEPT_POOL = "kept-pool";
	/** A long-held lot used up: booked as an expense. */
	public static final String USED = "used";
	/** A long-held lot gone: booked as a loss. */
	public static final String GONE_LOSS = "gone-loss";
	/** A long-held lot gone: closed with no profit change. */
	public static final String GONE_CLOSE = "gone-close";
	/** A long-held lot sold or used where the plugin didn't see it: closed with no profit change. */
	public static final String OUTSIDE = "outside";

	private AnswerId()
	{
	}
}
