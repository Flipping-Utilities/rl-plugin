package com.flippingutilities.utilities;

import com.flippingutilities.Logged;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class SafelyTest
{
	/** An executor stops a repeating task that throws, and tells nobody. */
	@Test
	public void aRepeatingTaskSurvivesAnError() throws Exception
	{
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		CountDownLatch runs = new CountDownLatch(3);
		AtomicBoolean failed = new AtomicBoolean();
		try (Logged log = new Logged())
		{
			executor.scheduleWithFixedDelay(Safely.safely("testing", () ->
			{
				runs.countDown();
				if (failed.compareAndSet(false, true))
				{
					throw new NoClassDefFoundError("com/example/Gone");
				}
			}), 0, 5, TimeUnit.MILLISECONDS);
			assertTrue(runs.await(20, TimeUnit.SECONDS));
			assertEquals(1, log.count("com/example/Gone"));
		}
		finally
		{
			executor.shutdownNow();
		}
	}
}
