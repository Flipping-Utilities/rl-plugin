package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.WireEnum;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * The named values columns may hold in version 1 of the format. <b>Frozen.</b> Every client with version 1 can give such a
 * line back; a line with any other value (one a later build adds) is stored as text, so that a client that doesn't know it
 * still keeps, backs up and closes it byte for byte. A new value never needs to be added here: it only takes more room.
 */
final class ColumnValues
{
	static final Set<String> TRADE_STATES = of("ACTIVE", "COMPLETE", "CANCELLED");
	static final Set<String> QUALITIES = of("live", "offline", "legacy");
	static final Set<String> TX_KINDS = of("flip", "reverse", "recipe", "alch", "trade", "transfer", "writeoff", "produced");
	static final Set<String> TX_STATES = of("closed", "awaiting_rebuy");
	static final Set<String> METHODS = of("v2", "user", "legacy");
	static final Set<String> POOLS = of("flip", "merch", "personal");
	static final Set<String> WRITEOFFS = of("loss", "close");

	/** The one unknown field 2.0 writes itself (a converted average was rounded). */
	private static final String ESTIMATED = "{\"est\":1}";

	private ColumnValues()
	{
	}

	private static Set<String> of(String... values)
	{
		return Collections.unmodifiableSet(new HashSet<>(Arrays.asList(values)));
	}

	/**
	 * Whether columns may hold the fields the record's build didn't know. Any other field is one a later build may know: it
	 * must read the line's text to find it.
	 */
	static boolean holdsExtra(String extra)
	{
		return extra == null || extra.equals(ESTIMATED);
	}

	/** Whether columns may hold the value; none at all is fine. */
	static boolean holds(Set<String> values, WireEnum v)
	{
		return v == null || values.contains(v.wire());
	}
}
