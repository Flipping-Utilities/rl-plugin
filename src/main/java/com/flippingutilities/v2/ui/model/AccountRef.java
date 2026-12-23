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
	/** A line about the account's state, e.g. that its 1.x history loads when it logs in, or null. Shown in the tooltip. */
	String note;

	public AccountRef(String id, String displayName, List<String> formerNames, boolean loggedIn, String note)
	{
		this.id = id;
		this.displayName = displayName;
		this.formerNames = formerNames;
		this.loggedIn = loggedIn;
		this.note = note;
	}

	public AccountRef(String id, String displayName, List<String> formerNames, boolean loggedIn)
	{
		this(id, displayName, formerNames, loggedIn, null);
	}

	public static AccountRef of(String id, String displayName)
	{
		return new AccountRef(id, displayName, Collections.emptyList(), false);
	}

	/** "Previously: A, B" and the note, or null without either. */
	public String tooltip()
	{
		String former = formerNames == null || formerNames.isEmpty() ? null : "Previously: " + String.join(", ", formerNames);
		if (note == null)
		{
			return former;
		}
		return former == null ? note : former + ". " + note;
	}
}
