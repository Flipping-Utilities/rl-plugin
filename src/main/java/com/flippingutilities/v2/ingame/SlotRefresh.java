package com.flippingutilities.v2.ingame;

/**
 * When the live loop re-reads the GE slots. Their inputs (the client's offers, the account's history and slot
 * timers) only change with a GE offer event, so the slots are read on the tick after one; a slow re-read every
 * {@link #FALLBACK_TICKS} catches anything that changed without one. Client thread only.
 */
final class SlotRefresh
{
	/** About 6 seconds. */
	static final int FALLBACK_TICKS = 10;

	private boolean dirty = true;
	private int ticksSinceRead;

	/** A GE offer changed. */
	void markDirty()
	{
		dirty = true;
	}

	/** Called each tick: whether to read the slots now. */
	boolean due()
	{
		return dirty || ++ticksSinceRead >= FALLBACK_TICKS;
	}

	/** The slots were just read. */
	void rebuilt()
	{
		dirty = false;
		ticksSinceRead = 0;
	}

	void reset()
	{
		dirty = true;
		ticksSinceRead = 0;
	}
}
