package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import net.runelite.client.util.Filepath;

/**
 * Following the journal as other clients (or other stores of this JVM) append to it: {@link #poll}, where following
 * resumes ({@link #skipToEnd}), and the positions of lines this store appended itself, so a poll skips them. The
 * follow positions themselves live in {@link JournalCaches} (loads set them too, lease changes drop them).
 *
 * <p>Ownership: one per store. {@link #poll}, {@link #skipToEnd} and {@link #relist} run on the store's caller thread;
 * {@link #appended} may run on any appending thread (under the exclusive guard), so the own-positions set is
 * synchronized.
 */
final class Follower
{
	private final StoreContext ctx;
	private final JournalCaches caches;
	private final MonthScanner scanner;
	private final Set<Long> ownPositions = new HashSet<>();

	Follower(StoreContext ctx, JournalCaches caches, MonthScanner scanner)
	{
		this.ctx = ctx;
		this.caches = caches;
		this.scanner = scanner;
	}

	/** See {@link AccountStore#poll}. */
	List<JournalEntry> poll() throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		boolean first = !caches.isTailing();
		caches.startTailing();
		if (!ctx.holdsLease())
		{
			// a follower lists the folder once per poll (another client may have created or sealed a month)
			caches.journalFilesChanged();
			try (AccountLock.Held ignored = ctx.lock.shared())
			{
				caches.followIndex();
			}
		}
		MonthListing.Files listed = caches.listing().get();
		for (YearMonth m : listed.months)
		{
			Long tp = caches.readPosition(m);
			MonthIndex known = caches.index().get(m);
			if (tp != null && !listed.plain.contains(m) && known != null && tp >= known.bytes)
			{
				// a sealed month nothing was added to (the folder was just listed, the index re-read): no file access
				continue;
			}
			Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
			String name = plain.getFileName();
			List<JournalEntry> buffer = new ArrayList<>();
			long end;
			try (AccountLock.Held ignored = ctx.lock.shared())
			{
				caches.followIndex();
				long base = plain.exists() ? caches.index().streamBase(m, plain) : -1;
				if (tp == null && first)
				{
					// the first poll only marks where following starts
					caches.readTo(m, scanner.streamEnd(m, plain));
					continue;
				}
				long from = tp == null ? 0 : tp;
				if (plain.exists() && from >= base)
				{
					// the usual case: new bytes at the end of the plain journal
					long fileStart = from - base;
					try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
					{
						if (ch.size() <= fileStart)
						{
							continue;
						}
						long[] e = {from};
						ch.position(fileStart);
						LineScanner.scan(Channels.newInputStream(ch), fileStart, (off, len, text) ->
						{
							e[0] = base + off + len;
							follow(m, name, base + off, false, text, buffer);
						});
						end = e[0];
					}
				}
				else
				{
					if (!plain.exists() && from >= scanner.streamEnd(m, plain))
					{
						// a sealed month nothing was added to: its length is in the index, no need to read it
						continue;
					}
					// sealed since the last poll: the lines past `from` now start in the sealed file
					long fromPos = JournalLines.position(m, from);
					end = scanner.scanMonthUnlocked(m, (e, text) ->
					{
						if (e != null && e.getPosition() >= fromPos && !(e.getRecord() instanceof HeaderRecord)
							&& !isOwn(e.getPosition()))
						{
							buffer.add(e);
						}
					});
					end = Math.max(end, from);
				}
			}
			caches.readTo(m, end);
			out.addAll(buffer);
		}
		return out;
	}

	/** See {@link AccountStore#relist}. */
	void relist()
	{
		if (!ctx.holdsLease())
		{
			caches.journalFilesChanged();
		}
	}

	/** See {@link AccountStore#skipToEnd}. */
	void skipToEnd() throws IOException
	{
		caches.startTailing();
		if (!ctx.holdsLease())
		{
			caches.journalFilesChanged();
		}
		for (YearMonth m : caches.listing().months())
		{
			Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
			try (AccountLock.Held ignored = ctx.lock.shared())
			{
				caches.followIndex();
				// every month, sealed ones included: one this store sealed itself since it last followed would be read
				// again from the old position
				caches.readTo(m, scanner.streamEnd(m, plain));
			}
		}
		synchronized (ownPositions)
		{
			ownPositions.clear();
		}
	}

	/**
	 * Lines this store just appended (exclusive guard held): a store appending without the lease (an older plugin's
	 * follower) skips its own lines when it polls; the lease holder never follows its own journal (skipToEnd before it
	 * lets go).
	 */
	void appended(YearMonth month, long[] offsets)
	{
		if (!caches.isTailing() || ctx.holdsLease())
		{
			return;
		}
		synchronized (ownPositions)
		{
			if (ownPositions.size() > 100_000)
			{
				// nobody polls: forget them (a later poll may hand our own lines back; they are idempotent)
				ownPositions.clear();
			}
			for (long o : offsets)
			{
				ownPositions.add(JournalLines.position(month, o));
			}
		}
	}

	private void follow(YearMonth m, String file, long offset, boolean sealed, String text, List<JournalEntry> buffer)
	{
		if (isOwn(JournalLines.position(m, offset)))
		{
			return;
		}
		JournalEntry e = ctx.decode(m, file, offset, sealed, text);
		if (e != null && !(e.getRecord() instanceof HeaderRecord))
		{
			buffer.add(e);
		}
	}

	/** True (once) for a line this instance appended itself. */
	private boolean isOwn(long position)
	{
		synchronized (ownPositions)
		{
			return ownPositions.remove(position);
		}
	}
}
