package com.flippingutilities.v2.storage.fills;

import lombok.Value;

/** The order an offer was recorded as, for the live tracker, which goes on with it under this id. */
@Value
public class RecordedAs
{
	String id;
	/**
	 * Null when it is the order the tracker takes it for. Else that one had ended while nobody watched and this is another:
	 * when this one was first seen.
	 */
	Long anotherSince;

	/** The tracker goes on with what it has. */
	public boolean isAsSeen(String seenAs)
	{
		return anotherSince == null && id.equals(seenAs);
	}
}
