package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * An account as the sidebar shows it. Keyed by the RuneLite account hash ({@link #id}), so a name change keeps the
 * same history; the current name is shown and older names go in the tooltip.
 */
@Value
public class AccountRef
{
	/** Account hash (unsigned decimal), or the display name for v1 data that never saw a hash. */
	String id;
	String displayName;
	List<String> formerNames;
	boolean loggedIn;

	public static AccountRef of(String id, String displayName)
	{
		return new AccountRef(id, displayName, Collections.emptyList(), false);
	}

	/** "Previously: A, B", or null without former names. */
	public String tooltip()
	{
		return formerNames == null || formerNames.isEmpty() ? null : "Previously: " + String.join(", ", formerNames);
	}
}
