package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * A small file that every client of the profile reads, changes and writes whole: one at a time, or the second one writes over what the
 * first one changed. Held from before the read until after the write, on a file of its own. Not for the EDT or the client thread.
 */
@Slf4j
public final class SharedFile implements AutoCloseable
{
	private static final long WAIT_MS = 2_000;
	/** Java refuses a second lock on a file inside one JVM, so its clients take this one first. */
	private static final Map<String, ReentrantLock> IN_PROCESS = new ConcurrentHashMap<>();

	private final ReentrantLock local;
	private FileChannel channel;

	private SharedFile(ReentrantLock local)
	{
		this.local = local;
	}

	/** Waits for the others, 2 seconds at most: a client that hangs doesn't keep this one from saving. */
	public static SharedFile lock(Filepath dir, String lockFile) throws IOException
	{
		Filepath file = dir.joinSegment(lockFile);
		ReentrantLock local = IN_PROCESS.computeIfAbsent(file.toString(), k -> new ReentrantLock());
		try
		{
			if (!local.tryLock(WAIT_MS, TimeUnit.MILLISECONDS))
			{
				throw new IOException("another save under " + lockFile + " is taking too long");
			}
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			throw new InterruptedIOException("interrupted while waiting for " + lockFile);
		}
		SharedFile s = new SharedFile(local);
		try
		{
			s.channel = file.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE);
			waitFor(s.channel, lockFile);
			return s;
		}
		catch (IOException | RuntimeException e)
		{
			s.close();
			throw e;
		}
	}

	/** The lock goes with its channel. */
	@SuppressWarnings("resource")
	private static void waitFor(FileChannel ch, String lockFile) throws IOException
	{
		long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
		while (true)
		{
			try
			{
				FileLock l = ch.tryLock();
				if (l != null)
				{
					return;
				}
			}
			catch (OverlappingFileLockException e)
			{
				return; // (the same file under another path: held in this JVM)
			}
			if (System.nanoTime() >= until)
			{
				log.debug("{} is locked by another client for over {} ms; saving anyway", lockFile, WAIT_MS);
				return;
			}
			try
			{
				Thread.sleep(20);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
				return;
			}
		}
	}

	@Override
	public void close() throws IOException
	{
		try
		{
			if (channel != null)
			{
				channel.close();
			}
		}
		finally
		{
			local.unlock();
		}
	}
}
