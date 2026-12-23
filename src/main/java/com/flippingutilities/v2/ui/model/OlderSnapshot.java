package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Builder;
import lombok.Value;

/** The "Older than 2.0" backlog: pre-2.0 suggestions grouped by kind and age, sorted out in bulk. */
@Value
@Builder
public class OlderSnapshot
{
	public static final OlderSnapshot EMPTY = OlderSnapshot.builder().build();

	int count;
	long atCost;
	Long worthNow;
	@Builder.Default
	List<UnresolvedGroup> groups = Collections.emptyList();
	/** Guesses still waiting for their engine check before they can count as sure. */
	int checking;
	/** A background bulk answer in progress, or null. */
	String progress;
}
