package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.UnresolvedKind;

/**
 * Detector names (the {@code det} of a suggestion record and the first part of its stable key) and the thresholds
 * measured in the PoC analysis (scratch/v2-poc/analysis/REPORT.md, "Recommended review queue").
 */
public final class Det
{
	public static final String BROKEN = "broken";
	public static final String RECIPE = "recipe";
	public static final String DECANT = "decant";
	public static final String CROSS_ACCOUNT = "cross-account";
	public static final String MISSING_BUY = "missing-buy";
	public static final String STALE = "stale";
	/**
	 * Write-off reason: sold or used where the plugin didn't see it (closed, no profit change). The same string as the
	 * answer that writes it ({@link AnswerId#OUTSIDE}).
	 */
	public static final String OUTSIDE = AnswerId.OUTSIDE;
	public static final String REVERSE = "reverse";
	public static final String REMATCH = "rematch";

	/** Detector order: each one only sees what the earlier ones left (records.md §12, analysis "the order matters"). */
	public static final String[] ORDER = {BROKEN, RECIPE, DECANT, CROSS_ACCOUNT, MISSING_BUY, STALE, REVERSE, REMATCH};

	public static final long HOUR = 3_600_000L;
	public static final long DAY = 24 * HOUR;
	/** Recipe inputs (or other doses) must have been bought in this window before the sale. */
	public static final long RECIPE_WINDOW = 7 * DAY;
	/** ... covering at least this share of what the recipe needs. */
	public static final double RECIPE_MIN_COVERAGE = 0.5;
	/** A sale paired with lots at least this old is "old basis" (FIFO leaked onto old stock). */
	public static final long OLD_BASIS = 30 * DAY;
	/** Cross-account: the other account's lot was bought within this window before the sale. */
	public static final long CROSS_WINDOW = 14 * DAY;
	public static final double CROSS_MIN_COVERAGE = 0.5;
	/** Reverse flips: the re-buy follows the sale within this window, placed at least this long after it. */
	public static final long REVERSE_WINDOW = 7 * DAY;
	public static final long REVERSE_MIN_GAP = HOUR;
	/** Reverse flips: low-frequency items only (the pattern is ordinary flipping on busy items). */
	public static final int REVERSE_MAX_TRADES = 20;
	/** Long-held lots in Flip stock. */
	public static final long STALE_AGE = 30 * DAY;
	/** Investments hint: a lot this big, or at least this many GE limits held. */
	public static final long INVEST_MIN_COST = 10_000_000L;
	public static final int INVEST_LIMITS = 2;
	/** Broken: an import matching a tracked trade within this window is a double count. */
	public static final long IMPORT_DUP_WINDOW = 7 * DAY;
	/**
	 * Inbox: suggestions at stake at least this much, or the top N; the rest is one click away. The source of these
	 * numbers: the screen that filters the inbox (v2/ui UnresolvedScreen) keeps a copy, since the UI doesn't depend on
	 * this package; DetVersionTest checks the two match.
	 */
	public static final long INBOX_MIN_GP = 1_000_000L;
	public static final int INBOX_TOP = 10;

	/**
	 * Version of what the phase-1 detectors produce. The persisted pass cache ({@link PassCache}) is only used under the
	 * same version: bump it whenever a detector, a threshold above or a text of a backlog row changes.
	 */
	static final int VERSION = 4;

	/**
	 * A loss under this is never out of scale ({@link #lossOutOfScale}): a small group on an account that made little (or
	 * lost) can still be used up.
	 */
	public static final long LOSS_FLOOR = 10_000_000L;
	/** Long-held answers that book what the units cost as a loss. */
	public static final java.util.Set<String> LOSS_ANSWERS = java.util.Collections.singleton(AnswerId.USED);

	/**
	 * Whether booking {@code loss} as a loss is absurd for accounts whose all-time profit is {@code allTime}: more than
	 * everything they ever made (and over {@link #LOSS_FLOOR}). Units that large were sold or used without the plugin
	 * seeing it (on the largest history, 2.78T of old stock against 29.3B all time), so the loss answers aren't offered.
	 */
	public static boolean lossOutOfScale(long loss, long allTime)
	{
		return loss > LOSS_FLOOR && loss > Math.max(0, allTime);
	}

	/** The one line shown instead of the loss answers when {@link #lossOutOfScale}. */
	public static String outOfScaleReason(long loss, long allTime, String what)
	{
		return "\"Used up\" isn't offered: " + what + " cost " + UiFormat.gp(loss) + ", more than you ever made"
			+ (allTime > 0 ? " (" + UiFormat.gp(allTime) + ")." : ".");
	}

	private Det()
	{
	}

	/** Measured precision of a detector's guesses: only >= 90% earns "sure" (recipes, decants). */
	public static Confidence baseConfidence(String det)
	{
		switch (det)
		{
			case RECIPE:
			case DECANT:
			case REMATCH:
				return Confidence.SURE;
			case BROKEN:
			case CROSS_ACCOUNT:
				return Confidence.LIKELY;
			default:
				return Confidence.MAYBE;
		}
	}

	/** True when "Accept N sure guesses" may apply this detector's guesses (precision >= 90% on the corpus). */
	public static boolean bulkSure(String det)
	{
		return RECIPE.equals(det) || DECANT.equals(det);
	}

	public static UnresolvedKind kind(String det)
	{
		switch (det)
		{
			case RECIPE:
			case DECANT:
				return UnresolvedKind.MADE_FROM_PARTS;
			case CROSS_ACCOUNT:
				return UnresolvedKind.OTHER_ACCOUNT;
			case STALE:
				return UnresolvedKind.LONG_HELD;
			case REVERSE:
				return UnresolvedKind.REVERSE;
			case BROKEN:
			case REMATCH:
				return UnresolvedKind.MISTAKE;
			default:
				return UnresolvedKind.MISSING_BUY;
		}
	}

	/**
	 * The sale a suggestion about a missing buy is for ("4151:s2"), whichever detector asks: when an answer or a trade
	 * makes another detector ask about the same sale, it is still the same question. Null for the other detectors.
	 */
	static String saleOfKey(String key)
	{
		int c = key.indexOf(':');
		String det = c < 0 ? key : key.substring(0, c);
		return c > 0 && (MISSING_BUY.equals(det) || CROSS_ACCOUNT.equals(det) || RECIPE.equals(det) || DECANT.equals(det))
			? key.substring(c + 1) : null;
	}

	/** The constant instance of a detector name (lean rows share it), or the name itself when unknown. */
	static String canonical(String det)
	{
		for (String d : ORDER)
		{
			if (d.equals(det))
			{
				return d;
			}
		}
		return det;
	}

	public static int itemOfKey(String key)
	{
		String[] p = key.split(":", 3);
		try
		{
			return p.length > 1 ? Integer.parseInt(p[1]) : 0;
		}
		catch (NumberFormatException e)
		{
			return 0;
		}
	}
}
