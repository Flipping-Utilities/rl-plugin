package com.flippingutilities.controller;

import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The clients of a PC that don't sync wait for the pull of the one that does. */
public class PulledFileTest
{
	private final AtomicLong clock = new AtomicLong(1_797_000_000_000L);
	private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
	private PulledFile syncs;
	private PulledFile other;
	/** The look the other client repeats: run by hand. */
	private Runnable look;
	private Runnable first;

	@Before
	public void setUp() throws IOException
	{
		Filepath dir = Filepath.Unchecked.getRooted(Files.createTempDirectory("pulled-"));
		syncs = new PulledFile(dir, clock::get);
		other = new PulledFile(dir, clock::get);
	}

	@After
	public void tearDown()
	{
		timer.shutdownNow();
	}

	private ScheduledFuture<?> repeat(Runnable r, long everyMs)
	{
		if (everyMs == 0)
		{
			first = r;
		}
		else
		{
			look = r;
		}
		return timer.schedule(() -> { }, 1, TimeUnit.HOURS);
	}

	@Test
	public void waitsForAPullThatBeganAfterTheLogin() throws Exception
	{
		CompletableFuture<Void> never = other.next(this::repeat);
		assertFalse("the caller's thread reads no file", never.isDone());
		first.run();
		assertTrue("nobody ever synced here", never.isDone());
		long pulled = clock.get();
		syncs.write(pulled, pulled);
		clock.addAndGet(8 * 60_000);
		syncs.write(pulled, clock.get()); // quiet since: its rounds had nothing to ask the site
		clock.addAndGet(20_000);
		CompletableFuture<Void> pull = other.next(this::repeat);
		first.run();
		look.run();
		assertFalse("the last round began before", pull.isDone());
		clock.addAndGet(3_000);
		syncs.write(pulled, clock.get());
		look.run();
		assertFalse("a round that asked nothing isn't an answer", pull.isDone());
		syncs.write(clock.get(), clock.get());
		look.run();
		assertTrue(pull.isDone());
	}

	@Test
	public void doesntWaitForAClientThatStoppedSyncing() throws Exception
	{
		syncs.write(clock.get(), clock.get());
		clock.addAndGet(PulledFile.RECENTLY_MS + 1);
		CompletableFuture<Void> stopped = other.next(this::repeat);
		first.run();
		assertTrue(stopped.isDone());
		assertNull("the thread is gone: nothing to wait for", other.next((r, ms) -> null));
		syncs.write(clock.get(), clock.get());
		CompletableFuture<Void> pull = other.next(this::repeat);
		clock.addAndGet(PulledFile.RECENTLY_MS + 1);
		look.run();
		assertTrue("nor looks for ever", pull.isDone());
	}

	@Test
	public void anUnreadableFileIsNoPull() throws Exception
	{
		Filepath dir = Filepath.Unchecked.getRooted(Files.createTempDirectory("pulled-"));
		dir.joinSegment(PulledFile.NAME).write("not a time");
		assertEquals(0, new PulledFile(dir, clock::get).pulledAllAt());
		assertEquals(0, new PulledFile(dir, clock::get).roundAt());
	}
}
