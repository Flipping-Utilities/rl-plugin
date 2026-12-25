package com.flippingutilities.controller;

import com.flippingutilities.Logged;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;

import static org.junit.Assert.*;

public class PluginIoTest
{
	@Test
	public void closeLetsQueuedWorkFinishThenRefusesMore() throws Exception
	{
		PluginIo io = new PluginIo();
		List<Integer> done = java.util.Collections.synchronizedList(new ArrayList<>());
		AtomicReference<Thread> thread = new AtomicReference<>();
		CountDownLatch release = new CountDownLatch(1);
		io.submit("first", () ->
		{
			thread.set(Thread.currentThread());
			try
			{
				release.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
			done.add(1);
		});
		io.submit("second", () -> done.add(2));
		CompletableFuture<Void> closed = io.close();
		assertFalse("close never waits", closed.isDone());
		release.countDown();
		closed.get(10, TimeUnit.SECONDS);

		assertEquals("queued work ran, in order", java.util.Arrays.asList(1, 2), done);
		assertTrue(thread.get().isDaemon());
		assertEquals(PluginIo.THREAD_NAME, thread.get().getName());
		CompletableFuture<Void> late = io.submit("too late", () -> done.add(3));
		assertTrue("refused at once", late.isDone());
		assertEquals(2, done.size());
	}

	@Test
	public void aFailingTaskDoesntStopTheThread() throws Exception
	{
		PluginIo io = new PluginIo();
		io.submit("failing", () ->
		{
			throw new IllegalStateException("boom");
		}).get(10, TimeUnit.SECONDS);
		AtomicReference<String> ran = new AtomicReference<>();
		io.submit("next", () -> ran.set("yes")).get(10, TimeUnit.SECONDS);
		assertEquals("yes", ran.get());
		io.close().get(10, TimeUnit.SECONDS);
	}

	/** The caller waits for the future, and the poll repeats: neither may end with an Error nobody sees. */
	@Test
	public void anErrorDoesntStopTheThreadEither() throws Exception
	{
		PluginIo io = new PluginIo();
		try (Logged log = new Logged())
		{
			io.submit("failing", () ->
			{
				throw new AssertionError("io boom");
			}).get(10, TimeUnit.SECONDS);
			AtomicReference<String> ran = new AtomicReference<>();
			io.submit("next", () -> ran.set("yes")).get(10, TimeUnit.SECONDS);
			assertEquals("yes", ran.get());
			assertEquals(1, log.count("io boom"));
		}
		io.close().get(10, TimeUnit.SECONDS);
	}
}
