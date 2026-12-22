package com.flippingutilities.v2.storage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/**
 * Files other clients write in an account folder while this one lists or opens it (CI of PR #148, Linux: listing a
 * folder reads each entry's attributes after listing it, and a temporary file renamed meanwhile failed the listing).
 */
public class ConcurrentFilesTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	@Test
	public void aListingSurvivesFilesRenamedWhileItRuns() throws Exception
	{
		Filepath root = tempRoot("listing");
		Filepath dir = root.joinSegment(ACC);
		dir.createDirectories();
		AtomicBoolean stop = new AtomicBoolean();
		AtomicReference<Throwable> writerFailed = new AtomicReference<>();
		Thread writer = new Thread(() ->
		{
			byte[] data = "{}".getBytes(StandardCharsets.UTF_8);
			try
			{
				while (!stop.get())
				{
					// what a player does every few seconds, as fast as it can
					AtomicFiles.write(dir, "slots.json", data, false);
					AtomicFiles.write(dir, "pending-x.json", data, false);
				}
			}
			catch (Throwable t)
			{
				writerFailed.set(t);
			}
		});
		writer.start();
		try
		{
			long end = System.currentTimeMillis() + 3_000;
			int listings = 0;
			while (System.currentTimeMillis() < end)
			{
				try (Stream<Filepath> s = Dirs.listing(dir))
				{
					List<String> names = s.map(Filepath::getFileName).collect(Collectors.toList());
					assertTrue(names.contains(ACC)); // the folder itself first, as walk(1)
				}
				listings++;
			}
			assertTrue(listings > 100);
		}
		finally
		{
			stop.set(true);
			writer.join();
		}
		assertNull(writerFailed.get());
	}

	@Test
	public void temporaryFilesAreNamedPerWrite() throws Exception
	{
		Filepath root = tempRoot("tmpnames");
		Filepath dir = root.joinSegment(ACC);
		dir.createDirectories();
		// a temporary file another writer left (or is writing) under the old fixed name stays untouched
		Path other = path(dir).resolve("slots.json.tmp");
		Files.write(other, "theirs".getBytes(StandardCharsets.UTF_8));
		AtomicFiles.write(dir, "slots.json", "mine".getBytes(StandardCharsets.UTF_8), false);
		assertEquals("theirs", new String(Files.readAllBytes(other), StandardCharsets.UTF_8));
		assertEquals("mine", new String(Files.readAllBytes(path(dir).resolve("slots.json")), StandardCharsets.UTF_8));
	}

	@Test
	public void theWriterLeavesAPlayersLiveTemporaryFileAlone() throws Exception
	{
		Filepath root = tempRoot("staletmp");
		Filepath dir = root.joinSegment(ACC);
		AtomicLong clock = new AtomicLong(T0);
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
		}
		Path live = path(dir).resolve("slots.json.1a2b.tmp");
		Path crashed = path(dir).resolve("session.json.3c4d.tmp");
		Path writers = path(dir).resolve("account.json.5e6f.tmp");
		for (Path p : new Path[]{live, crashed, writers})
		{
			Files.write(p, "x".getBytes(StandardCharsets.UTF_8));
		}
		Files.setLastModifiedTime(crashed, FileTime.fromMillis(System.currentTimeMillis() - AccountStore.STALE_PLAYER_TMP_MS - 60_000));
		try (AccountStore s = AccountStore.open(root, ACC, options(clock)))
		{
			assertTrue(s.tryAcquireLease());
		}
		assertTrue("another client may be writing it right now", Files.exists(live));
		assertFalse("a player's temporary file this old was left by a crash", Files.exists(crashed));
		assertFalse("the writer's own can't be in flight", Files.exists(writers));
	}
}
