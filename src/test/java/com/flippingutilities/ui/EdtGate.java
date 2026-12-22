package com.flippingutilities.ui;

import javax.swing.SwingUtilities;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Holds the EDT busy so a test can call a panel method from its own thread and check that nothing changed before the
 * EDT ran (a method that hops to the EDT can't have run yet). Closing it releases the EDT and waits for what was queued.
 */
public final class EdtGate implements AutoCloseable
{
	private final CountDownLatch entered = new CountDownLatch(1);
	private final CountDownLatch release = new CountDownLatch(1);

	private EdtGate()
	{
	}

	public static EdtGate hold() throws InterruptedException
	{
		EdtGate gate = new EdtGate();
		SwingUtilities.invokeLater(() -> {
			gate.entered.countDown();
			try
			{
				gate.release.await(30, TimeUnit.SECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		});
		if (!gate.entered.await(30, TimeUnit.SECONDS))
		{
			throw new AssertionError("the EDT never became free");
		}
		return gate;
	}

	@Override
	public void close() throws Exception
	{
		release.countDown();
		SwingUtilities.invokeAndWait(() -> { });
	}
}
