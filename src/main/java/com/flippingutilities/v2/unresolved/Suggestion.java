package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * A detector's finding with everything the Unresolved views need: the stable record (records.md §12), what we saw in
 * plain words, our best guess and the other answers. Immutable; rebuilt on every detector run.
 */
@Value
@Builder(toBuilder = true)
public class Suggestion
{
	SuggestionRecord record;
	UnresolvedKind kind;
	String itemName;
	/** Units the suggestion is about (sold units with a missing buy, held units...). */
	long qty;
	/** Units of {@link #qty} with no buy at all before an answer (a missing buy); 0 when the sale is paired already. */
	long uncovered;
	/** When the anchor happened (the sale, or the oldest held buy): ages and "new" use it. */
	long atMs;
	/** gp at stake: the sale value not counted in profit, or the cost of the held units. */
	long stake;
	/** Units valued at today's price (backlog totals), or null without a price. */
	Long valueNow;
	/** Under the name on the detail page: "sold 1 · 1.48B · Mon 14 Dec". */
	String saleLine;
	/** Short guess for the list row: "from {Kept}", "blowpipe + scales", "rebought 9h later". */
	String guessText;
	/** Row result when it is a word rather than gp ("reverse", "Investments"). */
	String guessResult;
	/** Plain words, may use {Kept} markers. */
	String whatWeSaw;
	/** Display group for bulk answers: the recipe name, "Torva platebody", ... */
	String group;
	/** Id of the recommended choice (the guess), or null when there is none. */
	String guessChoice;
	@Singular
	List<Choice> choices;
	/**
	 * A recipe or decant guess the detector rates sure that the engine hasn't checked yet (pre-2.0 backlog guesses are
	 * checked lazily, see {@link UnresolvedService#requestChecks}). Its confidence stays likely until the check says sure.
	 */
	boolean unchecked;
	/**
	 * Id of the engine check this guess carries (key, estimate and unpaired units: a sale can get two suggestions under
	 * one key), set when the view is published; null for guesses that aren't engine-checked.
	 */
	String checkId;
	/** Lot units a guess would consume, so later detectors don't flag them: "account|item" -> units. */
	@Builder.Default
	List<Claim> claims = Collections.emptyList();

	public String getKey()
	{
		return record.getKey();
	}

	public String getDetector()
	{
		return record.getDetector();
	}

	public String getAccount()
	{
		return record.getAccount();
	}

	public int getItemId()
	{
		return record.getItemId();
	}

	public Confidence getConfidence()
	{
		return guessChoice == null ? null : record.getConfidence();
	}

	public boolean isLive()
	{
		return record.getOrigin() != Origin.MIGRATION;
	}

	public Choice choice(String id)
	{
		for (Choice c : choices)
		{
			if (c.getId().equals(id))
			{
				return c;
			}
		}
		return null;
	}

	public Choice guess()
	{
		return guessChoice == null ? null : choice(guessChoice);
	}

	/** Units of an item a guess would use up on an account (recipe inputs, transferred lots). */
	@Value
	public static class Claim
	{
		String account;
		int itemId;
		long units;
		/** A specific lot (ref), or null for "the oldest units of the item". */
		String ref;
	}
}
