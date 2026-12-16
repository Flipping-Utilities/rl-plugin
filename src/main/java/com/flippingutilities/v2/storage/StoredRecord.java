package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import java.time.YearMonth;
import lombok.Value;

/** A decoded journal line and where it came from. */
@Value
public class StoredRecord
{
	YearMonth month;
	/** Byte offset of the line: uncompressed for sealed months, in the plain file otherwise. */
	long offset;
	boolean sealed;
	LedgerRecord record;
}
