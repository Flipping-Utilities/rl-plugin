package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The locks of one account folder, on the empty file {@code account.lock} (never on a journal: Windows locks are
 * mandatory and would block readers). Two byte regions:
 * <ul>
 * <li><b>lease</b> (byte 0, exclusive, {@code tryLock}, held for a session): the client where the account is logged
 * in. Only the holder seals months, compacts, repairs tails and writes {@code account.json}, {@code index.json.gz},
 * {@code lots.json.gz} and {@code slots.json}. The OS releases it when the process dies, even on a hard kill.</li>
 * <li><b>guard</b> (byte 1): every append holds it shared for the duration of one write; sealing, compaction and tail
 * repair hold it exclusive. So a compaction can never race an append (the PoC lost 42% of appends without it).</li>
 * <li><b>player</b> (byte 2, exclusive, {@code tryLock}): the client where the account is logged in now. Only it
 * observes the account's GE offers, writes {@code slots.json}, {@code session.json} and the account's inbox
 * (docs/v2/multi-client.md). Released at logout, or by the OS when the process dies.</li>
 * </ul>
 * Java refuses two overlapping locks on one file inside one JVM, so there is one instance per folder per JVM
 * ({@link #acquire}), with an in-process read/write lock in front of the guard.
 */
@Slf4j
public final class AccountLock implements AutoCloseable
{
	public static final String FILE = "account.lock";

	private static final Map<String, AccountLock> OPEN = new HashMap<>();

	private final String key;
	private final FileChannel channel;
	private final ReentrantReadWriteLock guard = new ReentrantReadWriteLock(true);
	private int refs;
	private FileLock lease;
	private Object leaseOwner;
	private FileLock player;
	private Object playerOwner;
	/** Byte of the player lease. */
	static final int PLAYER_BYTE = 2;
	/** Guards {@link #sharedGuard} and {@link #sharedHolders} (see {@link #shared}). */
	private final Object sharedMonitor = new Object();
	private FileLock sharedGuard;
	private int sharedHolders;

	private AccountLock(String key, FileChannel channel)
	{
		this.key = key;
		this.channel = channel;
	}

	/** The lock object of an account folder; {@link #close} once per call. */
	public static AccountLock acquire(Filepath accountDir) throws IOException
	{
		return acquire(accountDir, FILE);
	}

	/** The lock object on {@code fileName} in a folder (the profile journal uses {@code profile.lock}). */
	public static AccountLock acquire(Filepath accountDir, String fileName) throws IOException
	{
		String key = accountDir.joinSegment(fileName).toString();
		synchronized (OPEN)
		{
			AccountLock lock = OPEN.get(key);
			if (lock == null)
			{
				FileChannel ch = accountDir.joinSegment(fileName).openFileChannel(StandardOpenOption.CREATE,
					StandardOpenOption.READ, StandardOpenOption.WRITE);
				lock = new AccountLock(key, ch);
				OPEN.put(key, lock);
			}
			lock.refs++;
			return lock;
		}
	}

	/**
	 * Tries to take the writer lease for {@code owner}. Returns true if {@code owner} holds it afterwards. Another
	 * owner in this JVM, or another process, holding it makes this return false.
	 */
	public synchronized boolean tryLease(Object owner) throws IOException
	{
		if (lease != null)
		{
			return leaseOwner == owner;
		}
		try
		{
			FileLock l = channel.tryLock(0, 1, false);
			if (l == null)
			{
				return false;
			}
			lease = l;
			leaseOwner = owner;
			return true;
		}
		catch (OverlappingFileLockException e)
		{
			return false;
		}
	}

	public synchronized boolean holdsLease(Object owner)
	{
		return lease != null && leaseOwner == owner;
	}

	public synchronized void releaseLease(Object owner)
	{
		if (lease != null && leaseOwner == owner)
		{
			try
			{
				lease.release();
			}
			catch (IOException e)
			{
				log.debug("couldn't release lease", e);
			}
			lease = null;
			leaseOwner = null;
		}
	}

	/**
	 * Tries to take the player lease (byte 2) for {@code owner}: true if {@code owner} holds it afterwards. Another
	 * owner in this JVM, or another process, holding it makes this return false.
	 */
	public synchronized boolean tryPlayer(Object owner) throws IOException
	{
		if (player != null)
		{
			return playerOwner == owner;
		}
		try
		{
			FileLock l = channel.tryLock(PLAYER_BYTE, 1, false);
			if (l == null)
			{
				return false;
			}
			player = l;
			playerOwner = owner;
			return true;
		}
		catch (OverlappingFileLockException e)
		{
			return false;
		}
	}

	/**
	 * True when nobody holds the player lease (no client records the account): probed by taking and releasing it at
	 * once. A client trying to take it at that very moment fails once and retries at its next tick.
	 */
	public synchronized boolean playerFree()
	{
		if (player != null)
		{
			return false;
		}
		try
		{
			FileLock l = channel.tryLock(PLAYER_BYTE, 1, false);
			if (l == null)
			{
				return false;
			}
			l.release();
			return true;
		}
		catch (OverlappingFileLockException | IOException e)
		{
			return false;
		}
	}

	public synchronized boolean holdsPlayer(Object owner)
	{
		return player != null && playerOwner == owner;
	}

	public synchronized void releasePlayer(Object owner)
	{
		if (player != null && playerOwner == owner)
		{
			try
			{
				player.release();
			}
			catch (IOException e)
			{
				log.debug("couldn't release the player lease", e);
			}
			player = null;
			playerOwner = null;
		}
	}

	/**
	 * Test hook for a process that dies: the leases {@code owner} holds go, as the OS drops them on a hard kill.
	 * Nothing is saved.
	 */
	public synchronized void dropForTest(Object owner)
	{
		if (leaseOwner == owner)
		{
			releaseLease(owner);
		}
		if (playerOwner == owner)
		{
			releasePlayer(owner);
		}
	}

	/**
	 * Holds the guard shared (appends, reads) until the returned handle is closed.
	 *
	 * <p>The first holder in this JVM takes the OS lock on byte 1, which blocks while another process holds it
	 * exclusive (a seal). That wait happens under {@link #sharedMonitor}, not this object's monitor: only other
	 * {@code shared()} callers wait with it (they need the same OS lock anyway), while the lease and player methods
	 * ({@code holdsLease}, {@code tryPlayer}…, synchronized on this object) stay answerable during another client's seal.
	 * The lease, guard and player bytes never overlap, so the monitors never guard the same lock.
	 */
	public Held shared() throws IOException
	{
		guard.readLock().lock();
		try
		{
			synchronized (sharedMonitor)
			{
				if (sharedHolders == 0)
				{
					sharedGuard = channel.lock(1, 1, true);
				}
				sharedHolders++;
			}
		}
		catch (IOException | RuntimeException e)
		{
			guard.readLock().unlock();
			throw e;
		}
		return () ->
		{
			synchronized (sharedMonitor)
			{
				sharedHolders--;
				if (sharedHolders == 0 && sharedGuard != null)
				{
					try
					{
						sharedGuard.release();
					}
					finally
					{
						sharedGuard = null;
					}
				}
			}
			guard.readLock().unlock();
		};
	}

	/** Holds the guard exclusive (seal, compaction, tail repair) until the returned handle is closed. */
	public Held exclusive() throws IOException
	{
		guard.writeLock().lock();
		FileLock l;
		try
		{
			l = channel.lock(1, 1, false);
		}
		catch (IOException | RuntimeException e)
		{
			guard.writeLock().unlock();
			throw e;
		}
		return () ->
		{
			try
			{
				l.release();
			}
			finally
			{
				guard.writeLock().unlock();
			}
		};
	}

	@Override
	public void close()
	{
		synchronized (OPEN)
		{
			if (--refs > 0)
			{
				return;
			}
			OPEN.remove(key);
		}
		try
		{
			channel.close();
		}
		catch (IOException e)
		{
			log.debug("couldn't close {}", FILE, e);
		}
	}

	public interface Held extends AutoCloseable
	{
		@Override
		void close() throws IOException;
	}
}
