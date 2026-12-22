package com.flippingutilities.v2.ledger;

/** Tests of what waits while pulled lines of an account are settled ({@link LedgerEngine#isSettling}): holds that state. */
public final class Settling
{
	private Settling()
	{
	}

	public static void begin(LedgerEngine e, String account)
	{
		e.submit(() ->
		{
			e.state.settling.add(account);
			return null;
		}).join();
	}

	/** The settle ends, as the last slice of one does. */
	public static void end(LedgerEngine e)
	{
		e.submit(() ->
		{
			e.state.settling.clear();
			e.settler.settledHooks.forEach(Runnable::run);
			return null;
		}).join();
	}
}
