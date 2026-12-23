package com.flippingutilities.v2.ui;

import java.util.function.LongSupplier;

/**
 * An answer takes its row away and the next one moves up under the pointer: the second click of a double click would
 * answer that one too. So nothing happens for a moment after an answer.
 */
final class ClickGuard
{
	/** As long as a slow double click takes. */
	private static final long MOMENT_NANOS = 500_000_000L;

	private final LongSupplier nanos;
	private boolean ran;
	private long last;

	ClickGuard()
	{
		this(System::nanoTime);
	}

	ClickGuard(LongSupplier nanos)
	{
		this.nanos = nanos;
	}

	void run(Runnable action)
	{
		long now = nanos.getAsLong();
		if (ran && now - last < MOMENT_NANOS)
		{
			return;
		}
		ran = true;
		last = now;
		action.run();
	}
}
