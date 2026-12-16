package com.flippingutilities.v2.model;

import lombok.Builder;
import lombok.Value;

/**
 * First line of every journal file ({@code k = "h"}). A file without a header is read as schema 1.
 */
@Value
@Builder(toBuilder = true)
public class HeaderRecord implements LedgerRecord
{
	/** Schema version of the lines in this file. */
	int version;
	/** Account hash (unsigned decimal) owning the file. */
	String account;
	/** "YYYY-MM" of the journal month, null for files that aren't monthly. */
	String month;
	long createdAt;
	/** Plugin version that created the file, e.g. "2.0.0". */
	String app;
	String extra;

	@Override
	public String kind()
	{
		return Kinds.HEADER;
	}
}
