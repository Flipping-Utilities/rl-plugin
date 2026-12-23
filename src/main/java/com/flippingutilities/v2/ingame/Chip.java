package com.flippingutilities.v2.ingame;

import lombok.Builder;
import lombok.Value;

/** One price or quantity option of the offer setup strip, with its resolved value and hotkey. */
@Value
@Builder(toBuilder = true)
public class Chip
{
	/** The option source ({@code Option} property). */
	String property;
	String modifier;
	/** Short label ("Undercut", "Break-even", "Cost +3%"). */
	String label;
	/** The value the chip sets, or null when there is no data. */
	Long value;
	/** How old the wiki price behind the value is ("41m") when that is too old to trust, else null. */
	String age;
	/** Why there is no value ("no wiki price yet"); shown on hover. */
	String reason;
	/** Null when no option binds a key to this source. */
	Hotkey hotkey;
	boolean quantity;
	/** Highlighted as the suggested choice (e.g. the undercut after a Re-price). */
	boolean preselected;

	public boolean enabled()
	{
		return value != null;
	}
}
