package com.flippingutilities.v2.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import lombok.extern.slf4j.Slf4j;

/**
 * Reads again what another program holds for a moment (an antivirus, a backup tool): at the start, one such file would keep
 * 2.0 closed for the whole session. Sleeps, so never on the client thread or Swing's.
 */
@Slf4j
final class LockedReads
{
	private static final long[] PAUSES_MS = {250, 500, 1000};

	interface Read<T>
	{
		T get() throws IOException;
	}

	private LockedReads()
	{
	}

	/** What the read gives, tried up to four times over about 2 s while it fails on I/O. Any other failure is told at once. */
	static <T> T retry(Read<T> read) throws IOException
	{
		for (int i = 0; ; i++)
		{
			try
			{
				return read.get();
			}
			catch (IOException | RuntimeException e)
			{
				if (i == PAUSES_MS.length || !isIo(e))
				{
					throw e;
				}
				log.info("a file of the profile can't be read; trying again in {} ms", PAUSES_MS[i], e);
				try
				{
					Thread.sleep(PAUSES_MS[i]);
				}
				catch (InterruptedException x)
				{
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}

	private static boolean isIo(Throwable e)
	{
		for (Throwable t = e; t != null; t = t.getCause())
		{
			if (t instanceof IOException || t instanceof UncheckedIOException)
			{
				return true;
			}
		}
		return false;
	}
}
