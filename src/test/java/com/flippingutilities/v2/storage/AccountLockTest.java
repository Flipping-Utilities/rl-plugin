package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** {@link AccountLock} across processes. Spawns a JVM, hence slow. */
@Category(SlowTests.class)
public class AccountLockTest
{
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	/**
	 * While another process holds the guard exclusive (it seals), a reader waits for it in {@code shared()}; the lease
	 * and player calls of other threads must not wait with it (they used to: the wait held the lock's monitor).
	 */
	@Test
	public void leaseCallsAnswerWhileASharedGuardWaitsForAnotherProcess() throws Exception
	{
		Filepath dir = tempRoot("lock");
		Path lockFile = path(dir).resolve(AccountLock.FILE);
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		Process other = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
			GuardHolder.class.getName(), lockFile.toString()).start();
		ExecutorService pool = Executors.newFixedThreadPool(2);
		try (AccountLock lock = AccountLock.acquire(dir))
		{
			BufferedReader out = new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8));
			assertEquals("locked", out.readLine());

			CountDownLatch waiting = new CountDownLatch(1);
			Future<?> reader = pool.submit(() ->
			{
				waiting.countDown();
				try (AccountLock.Held ignored = lock.shared())
				{
					return null;
				}
			});
			waiting.await();
			Thread.sleep(200); // the reader is now blocked on the OS lock
			assertFalse("the reader waits for the other process", reader.isDone());

			Object owner = new Object();
			Future<?> leaseCalls = pool.submit(() ->
			{
				assertTrue(lock.tryLease(owner));
				assertTrue(lock.holdsLease(owner));
				assertTrue(lock.tryPlayer(owner));
				lock.releasePlayer(owner);
				lock.releaseLease(owner);
				return null;
			});
			try
			{
				leaseCalls.get(5, TimeUnit.SECONDS);
			}
			catch (TimeoutException e)
			{
				fail("lease calls waited for another client's seal");
			}
			finally
			{
				// let the other process go in every case, or a failure would hang the reader
				other.getOutputStream().write('\n');
				other.getOutputStream().flush();
			}
			reader.get(30, TimeUnit.SECONDS);
		}
		finally
		{
			other.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
			pool.shutdownNow();
		}
	}

	/** Another client: holds the guard byte exclusive until a line arrives on stdin. */
	public static final class GuardHolder
	{
		public static void main(String[] args) throws Exception
		{
			try (RandomAccessFile f = new RandomAccessFile(args[0], "rw"); FileChannel ch = f.getChannel();
				FileLock ignored = ch.lock(1, 1, false))
			{
				System.out.println("locked");
				System.out.flush();
				System.in.read();
			}
		}
	}
}
