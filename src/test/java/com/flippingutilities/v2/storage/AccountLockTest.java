package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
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

	/**
	 * A thread is interrupted while it locks, which closes the file, and others go on using the lock: another process never gets a lease that
	 * this one says it holds. (Linux drops every lock of a process on a file when the process closes one of its handles on it.)
	 */
	@Test
	public void noOtherProcessGetsALeaseWhileTheFileIsOpenedAgain() throws Exception
	{
		Filepath dir = tempRoot("lock");
		String java = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
		Process other = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), LeaseTaker.class.getName(),
			path(dir).resolve(AccountLock.FILE).toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
		try (PrintStream to = new PrintStream(other.getOutputStream(), true, "UTF-8");
			BufferedReader from = new BufferedReader(new InputStreamReader(other.getInputStream(), StandardCharsets.UTF_8)))
		{
			for (int round = 0; round < 1_000; round++)
			{
				try (AccountLock lock = AccountLock.acquire(dir))
				{
					Object me = new Object();
					assertTrue(lock.tryLease(me));
					assertTrue(lock.tryPlayer(me));
					CountDownLatch go = new CountDownLatch(1);
					AtomicBoolean stop = new AtomicBoolean();
					Thread[] threads = new Thread[4];
					for (int i = 0; i < threads.length; i++)
					{
						boolean interrupted = i == 0;
						threads[i] = new Thread(() ->
						{
							try
							{
								go.await();
								if (interrupted)
								{
									Thread.currentThread().interrupt();
									lock.shared().close();
								}
							}
							catch (InterruptedException | IOException e)
							{
								// (its file is closed now)
							}
							while (!interrupted && !stop.get())
							{
								lock.holdsLease(me);
							}
							stop.set(true);
						});
						threads[i].start();
					}
					go.countDown();
					for (Thread t : threads)
					{
						t.join();
					}
					assertTrue("round " + round + ": still the writer", lock.holdsLease(me));
					assertTrue("round " + round + ": still the player", lock.holdsPlayer(me));
					to.println("try");
					assertEquals("round " + round + ": what another process gets", "nothing", from.readLine());
				}
			}
		}
		finally
		{
			other.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
		}
	}

	/** Another client: tries to take both leases for every line on stdin. */
	public static final class LeaseTaker
	{
		public static void main(String[] args) throws Exception
		{
			BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
			while (in.readLine() != null)
			{
				String got = "";
				try (FileChannel ch = FileChannel.open(Paths.get(args[0]), StandardOpenOption.WRITE))
				{
					for (int at : new int[]{0, AccountLock.PLAYER_BYTE})
					{
						got += ch.tryLock(at, 1, false) == null ? "" : at == 0 ? "the writer's lease " : "the player's lease";
					}
				}
				System.out.println(got.isEmpty() ? "nothing" : got);
			}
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
