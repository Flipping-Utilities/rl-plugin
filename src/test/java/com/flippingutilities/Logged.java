package com.flippingutilities;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

/** What is logged while it is open: tests log to System.err (slf4j-simple). */
public final class Logged implements AutoCloseable
{
	private final PrintStream err = System.err;
	private final ByteArrayOutputStream log = new ByteArrayOutputStream();

	public Logged()
	{
		System.setErr(new PrintStream(log, true));
	}

	/** How often a failure was logged, by the message of what was thrown. */
	public int count(String thrown)
	{
		int first = 0, causes = 0;
		for (String line : log.toString().split("\n"))
		{
			boolean cause = line.startsWith("Caused by");
			causes += cause && line.contains(thrown) ? 1 : 0;
			first += !cause && line.contains(thrown) ? 1 : 0;
		}
		return first > 0 ? first : causes; // the one it caused can say it too
	}

	@Override
	public void close()
	{
		System.setErr(err);
		err.print(log);
	}
}
