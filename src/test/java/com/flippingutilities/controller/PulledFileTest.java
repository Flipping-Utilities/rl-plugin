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
		look = r;
		return timer.schedule(() -> { }, 1, TimeUnit.HOURS);
	}

	@Test
	public void waitsForAPullThatBeganAfterTheLogin() throws Exception
	{
		assertNull("nobody ever synced here", other.next(this::repeat));
		syncs.write(clock.get());
		clock.addAndGet(20_000);
		CompletableFuture<Void> pull = other.next(this::repeat);
		look.run();
		assertFalse("the last round began before", pull.isDone());
		clock.addAndGet(3_000);
		syncs.write(clock.get());
		look.run();
		assertTrue(pull.isDone());
	}

	@Test
	public void doesntWaitForAClientThatStoppedSyncing() throws Exception
	{
		syncs.write(clock.get());
		clock.addAndGet(PulledFile.RECENTLY_MS + 1);
		assertNull(other.next(this::repeat));
		syncs.write(clock.get());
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
		assertEquals(0, new PulledFile(dir, clock::get).read());
	}
}
