package com.flippingutilities.v2.storage;

import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** 2.0 stops while its background work is about to lock a folder: Java closes the lock file under everybody then ({@link AccountLock}). */
public class AccountLockInterruptTest
{
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private static void interrupted(AccountLock lock) throws Exception
	{
		Thread t = new Thread(() ->
		{
			Thread.currentThread().interrupt();
			try (AccountLock.Held ignored = lock.exclusive())
			{
				fail("interrupted");
			}
			catch (java.io.IOException e)
			{
				// (its file is closed now)
			}
		});
		t.start();
		t.join();
	}

	@Test
	public void theOthersGoOn() throws Exception
	{
		Filepath dir = tempRoot("lock");
		Object writer = new Object(), next = new Object();
		try (AccountLock lock = AccountLock.acquire(dir))
		{
			assertTrue(lock.tryLease(writer));
			assertTrue(lock.tryPlayer(writer));
			interrupted(lock);
			assertTrue("still the writer", lock.holdsLease(writer));
			assertTrue(lock.holdsPlayer(writer));
			assertFalse(lock.playerFree());
			assertFalse(lock.tryLease(next));
			try (FileChannel c = FileChannel.open(path(dir).resolve(AccountLock.FILE), StandardOpenOption.WRITE))
			{
				c.tryLock(0, 1, false);
				fail("the lease isn't held any more");
			}
			catch (OverlappingFileLockException e)
			{
				// held
			}
			try (AccountLock.Held ignored = lock.exclusive())
			{
				assertTrue(lock.holdsLease(writer));
			}
			interrupted(lock);
			try (AccountLock.Held a = lock.shared(); AccountLock.Held b = lock.shared())
			{
				assertTrue(lock.holdsLease(writer));
			}
			interrupted(lock);
			lock.releaseLease(writer);
			lock.releasePlayer(writer);
			assertTrue(lock.playerFree());
			interrupted(lock);
			assertTrue("a client started again in this RuneLite", lock.tryLease(next));
		}
	}

	/** A read that is under way when the file is closed ends as if nothing happened. */
	@Test
	public void closedDuringARead() throws Exception
	{
		Filepath dir = tempRoot("lock");
		try (AccountLock lock = AccountLock.acquire(dir))
		{
			try (AccountLock.Held ignored = lock.shared())
			{
				Thread t = new Thread(() ->
				{
					try
					{
						Thread.currentThread().interrupt();
						lock.shared().close();
						// the first reader has the file's lock: nothing to wait for
					}
					catch (java.io.IOException e)
					{
						// also right
					}
				});
				t.start();
				t.join();
			}
			try (AccountLock.Held ignored = lock.exclusive())
			{
				assertTrue(lock.tryLease(this));
			}
		}
	}
}
