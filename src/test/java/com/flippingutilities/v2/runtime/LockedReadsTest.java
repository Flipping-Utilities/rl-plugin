package com.flippingutilities.v2.runtime;

import java.io.File;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** A file another program holds at the start: read again for a moment, then the start fails as a whole and writes nothing. */
public class LockedReadsTest extends MultiClientFixture
{
	private static final String HASH = "9501";

	@Test
	public void aReadThatFailsOnceWorks() throws Exception
	{
		int[] tries = {0};
		assertEquals("read", LockedReads.retry(() ->
		{
			if (tries[0]++ == 0)
			{
				throw new CompletionException(new IOException("locked")); // as an engine command tells it
			}
			return "read";
		}));
		assertEquals(2, tries[0]);
	}

	@Test
	public void itGivesUp() throws Exception
	{
		int[] tries = {0};
		try
		{
			LockedReads.retry(() ->
			{
				tries[0]++;
				throw new IOException("locked");
			});
			fail();
		}
		catch (IOException e)
		{
			assertEquals(4, tries[0]);
		}
	}

	@Test
	public void anythingElseIsToldAtOnce() throws Exception
	{
		int[] tries = {0};
		try
		{
			LockedReads.retry(() ->
			{
				tries[0]++;
				throw new IllegalStateException("a bug");
			});
			fail();
		}
		catch (IllegalStateException e)
		{
			assertEquals(1, tries[0]);
		}
	}

	/** Windows, where a lock stops reads: the first closed month, read at the start as there is no derived state. */
	private FileChannel lockAMonth() throws Exception
	{
		Assume.assumeTrue(File.separatorChar == '\\');
		String name = seed(714, 60, HASH);
		Client w = client();
		awaitUpgraded(w, name);
		close(w);
		Path account = root.resolve("accounts").resolve(HASH);
		Files.delete(account.resolve("lots.json.gz"));
		Path month;
		try (Stream<Path> s = Files.list(account))
		{
			month = s.filter(p -> p.toString().endsWith(".col")).sorted().findFirst().get();
		}
		FileChannel ch = FileChannel.open(month, StandardOpenOption.READ, StandardOpenOption.WRITE);
		ch.lock();
		return ch;
	}

	@Test
	public void aShortLockDoesntStopTheStart() throws Exception
	{
		try (FileChannel ch = lockAMonth())
		{
			scheduler.schedule(() ->
			{
				ch.close();
				return null;
			}, 400, TimeUnit.MILLISECONDS);
			Client c = client();
			assertFalse("the lock was in the way", ch.isOpen());
			assertTrue(c.rt.upgradedAccounts().contains(HASH));
			assertFalse(filled(c.rt, HASH).isEmpty());
		}
	}

	@Test
	public void aLongLockStopsTheStartAndNothingIsWritten() throws Exception
	{
		try (FileChannel ch = lockAMonth())
		{
			Map<String, Long> before = journals();
			try
			{
				client();
				fail("started");
			}
			catch (CompletionException e)
			{
				assertEquals(before, journals());
			}
		}
	}

	private Map<String, Long> journals() throws IOException
	{
		Map<String, Long> out = new TreeMap<>();
		try (Stream<Path> s = Files.list(root.resolve("accounts").resolve(HASH)))
		{
			for (Path p : (Iterable<Path>) s::iterator)
			{
				if (p.getFileName().toString().startsWith("journal-"))
				{
					out.put(p.getFileName().toString(), Files.size(p));
				}
			}
		}
		return out;
	}
}
