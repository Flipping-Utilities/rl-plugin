package com.flippingutilities.v2.ui.model;

import com.flippingutilities.v2.model.Confidence;
import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** The Unresolved view: open rows by group, the pre-2.0 backlog count and what was resolved this month. */
@Value
@Builder(toBuilder = true)
public class UnresolvedSnapshot
{
	public static final UnresolvedSnapshot EMPTY = UnresolvedSnapshot.builder().build();

	/** Sale value not counted in profit until these are sorted out. */
	long notCounted;
	/** Open rows (2.0 era), most gp first within each kind. */
	@Builder.Default
	List<UnresolvedRow> rows = Collections.emptyList();
	/** Rows seen for the first time since the view was last opened. */
	int newCount;
	/** Pre-2.0 backlog, handled in bulk. */
	int olderCount;
	int resolvedThisMonth;
	/** What the sure guesses are ("recipes"), for the bulk button. */
	String sureWhat;

	public long sureCount()
	{
		return rows.stream().filter(r -> r.getConfidence() == Confidence.SURE).count();
	}

	public boolean allCaughtUp()
	{
		return rows.isEmpty();
	}
}
