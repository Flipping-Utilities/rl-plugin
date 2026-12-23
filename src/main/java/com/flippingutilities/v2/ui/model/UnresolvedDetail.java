package com.flippingutilities.v2.ui.model;

import java.util.List;
import lombok.Value;

/** The detail page of one Unresolved row: what we saw, the choices and their effect. */
@Value
public class UnresolvedDetail
{
	UnresolvedRow row;
	/** Position among the open rows, for "1 of 5" (1-based). */
	int index;
	int total;
	/** Sale line under the name: "sold 1 · 1.48B · Mon 14 Dec". */
	String saleLine;
	/** What we saw, plain words. */
	String whatWeSaw;
	List<UnresolvedChoice> choices;
	/** Why an answer the player may look for isn't offered (a loss out of scale), or null. */
	String notOffered;
	/** The sales before and after it in the list's order (an older one: in its group), or null. */
	String previous;
	String next;
}
