package com.flippingutilities.v2.live;

import com.flippingutilities.Logged;
import com.flippingutilities.jobs.ManualClient;
import com.flippingutilities.utilities.WikiDataSource;
import com.google.gson.Gson;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class WikiAveragesFetcherTest
{
	/** Keeps the repeating task for the test to run. */
	private static final class Ticks extends ScheduledThreadPoolExecutor
	{
		Runnable tick;

		Ticks()
		{
			super(1);
		}

		@Override
		public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long first, long delay, TimeUnit unit)
		{
			tick = r;
			return null;
		}
	}

	private final Ticks ticks = new Ticks();

	@After
	public void stop()
	{
		ticks.shutdownNow();
	}

	/** The tick is on RuneLite's scheduler: thrown out of, it never comes again, and the averages stay as old as they are. */
	@Test
	public void anErrorDoesntEndTheTicks()
	{
		ManualClient client = new ManualClient();
		Error[] fail = {new NoClassDefFoundError("averages boom")};
		WikiAveragesFetcher f = new WikiAveragesFetcher(client, new Gson(), ticks, () -> WikiDataSource.REGULAR, () ->
		{
			if (fail[0] != null)
			{
				throw fail[0];
			}
			return true;
		}, (h1, h6, h24) -> { });
		f.start();
		try (Logged log = new Logged())
		{
			ticks.tick.run();
			assertEquals(1, log.count("averages boom"));
			fail[0] = null;
			client.rejectEnqueue = true;
			ticks.tick.run(); // the first of the three requests can't leave: tried again in a minute
			client.rejectEnqueue = false;
			ticks.tick.run();
			ticks.tick.run();
			assertEquals("the others go out", 3, client.calls.size());
		}
	}
}
