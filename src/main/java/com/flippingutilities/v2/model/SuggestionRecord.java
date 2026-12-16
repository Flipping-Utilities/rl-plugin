package com.flippingutilities.v2.model;

import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * An Unresolved suggestion ({@code k = "sug"}), produced by a detector. Suggestions are derived (a cache file,
 * rebuildable); answers and dismissals are decisions that carry the suggestion's stable key, so they survive
 * rebuilds, detector changes and sync (the site may run different detectors).
 */
@Value
@Builder(toBuilder = true)
public class SuggestionRecord implements LedgerRecord
{
	/** {@code <detector>:<itemId>:<anchor>+<anchor>...} with anchors sorted (see {@link #key}). */
	String key;
	/** "broken", "recipe", "decant", "cross-account", "missing-buy", "stale", "reverse", "rematch"... */
	String detector;
	int itemId;
	String account;
	/** Trade ids (or movement ids) the suggestion is about. */
	@Singular("anchor")
	List<String> anchors;
	/** Profit change if the best guess is accepted (signed gp); null when it can't be estimated. */
	Long gp;
	Confidence confidence;
	/** MIGRATION (raised while converting pre-2.0 history) or LIVE (raised on new data). */
	Origin origin;
	long createdAt;
	/** The decision accepting it would write (without id, madeAt, origin); null when there's no guess. */
	DecisionRecord guess;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.SUGGESTION;
	}

	/** Builds the stable key: detector, item, then the anchor ids sorted and joined with '+'. */
	public static String key(String detector, int itemId, List<String> anchors)
	{
		List<String> sorted = new ArrayList<>(anchors);
		sorted.sort(null);
		return detector + ":" + itemId + ":" + String.join("+", sorted);
	}
}
