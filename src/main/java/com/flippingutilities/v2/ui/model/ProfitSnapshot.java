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

	Period period;
	long profit;
	int flips;
	Double roi;
	Long gpPerHour;
	@Builder.Default
	List<DayBar> bars = Collections.emptyList();
	@Builder.Default
	List<ProfitRow> items = Collections.emptyList();
	@Builder.Default
	List<ProfitRow> recipes = Collections.emptyList();

	/** Holding tile: shown once something is held past a day (progressive disclosure). */
	boolean showHolding;
	long holdingAtCost;
	Long holdingIfSold;

	/** Unresolved tile: shown once there is an unresolved sale (stays, green, when it reaches 0). */
	boolean showUnresolved;
	int unresolvedCount;
	long unresolvedNotCounted;
	/** Something new needs the user: the tab label gets a dot. */
	boolean unresolvedNew;

	/** "Hide history before…" cut-off in effect, or null. */
	Long hiddenBeforeMs;
	/** False for a fresh install: the tab shows its explanatory empty state. */
	boolean hasHistory;
}
