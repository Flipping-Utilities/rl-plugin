package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** Everything the Profit tab shows for one period, immutable. Lists are unsorted; the UI sorts. */
@Value
@Builder(toBuilder = true)
public class ProfitSnapshot
{
	public static final ProfitSnapshot EMPTY = ProfitSnapshot.builder().period(Period.THIS_WEEK).build();
	/** {@link #notCounted}: there are some, how many isn't known. */
	public static final int SOME = -1;

	Period period;
	/** After tax. */
	long profit;
	/** Sales whose profit is known, each offer once, recipes included (the Trade tab's session counts the same). */
	int flips;
	/** Profit over what the sold units cost, or null when nothing with a cost was sold. */
	Double roi;
	/** The session's profit per hour logged in; null for every other period. */
	Long gpPerHour;
	/** GE tax paid on the counted sales; {@link #profit} is after it. */
	long tax;
	/** Sales in the period that {@link #profit} leaves out (their buy is missing), or {@link #SOME}. */
	int notCounted;
	/** Empty when nothing was sold in the period. */
	@Builder.Default
	List<ProfitBar> bars = Collections.emptyList();
	/** Per item, recipes left out. */
	@Builder.Default
	List<ProfitRow> items = Collections.emptyList();
	/** Per product of a recipe. */
	@Builder.Default
	List<ProfitRow> recipes = Collections.emptyList();

	/** Something is held: flip stock and investments, as the Holdings page counts them. */
	boolean showHolding;
	long holdingAtCost;
	/** What selling it all at wiki prices would make, or null without any price. */
	Long holdingIfSold;

	/** There is (or was, this month) a sale to review. */
	boolean showUnresolved;
	/** Of any time, not only this period's. */
	int unresolvedCount;
	/** What the sales to review sold for, and the {@link #unresolvedWaiting} ones. */
	long unresolvedNotCounted;
	/** Answered sales that sold more: asked about again when their order ends. Not in {@link #unresolvedCount}. */
	int unresolvedWaiting;
	/** Something new needs the user: the tab label gets a dot. */
	boolean unresolvedNew;

	/** "Hide history before…" cut-off in effect, or null. */
	Long hiddenBeforeMs;
	/** All accounts: they don't all hide the same; {@link #hiddenBeforeMs} is the latest. */
	boolean hiddenDiffers;
	/** False for a fresh install: the tab shows its explanatory empty state. */
	boolean hasHistory;
	/** False while the account's history isn't loaded (being upgraded, or waiting for its login): nothing here is known. */
	@Builder.Default
	boolean ready = true;
}
