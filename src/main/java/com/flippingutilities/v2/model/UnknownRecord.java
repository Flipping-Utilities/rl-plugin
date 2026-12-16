package com.flippingutilities.v2.model;

import lombok.Value;

/**
 * A line whose {@code k} this schema version doesn't know (a newer plugin's record). Readers skip it and count it;
 * compaction writes it back unchanged.
 */
@Value
public class UnknownRecord implements LedgerRecord
{
	String kind;
	/** The whole line, as read. */
	String json;

	@Override
	public String kind()
	{
		return kind;
	}

	@Override
	public String getExtra()
	{
		return null;
	}
}
