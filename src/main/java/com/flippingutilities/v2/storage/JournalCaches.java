package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.time.YearMonth;
import java.util.HashMap;
import java.util.Map;
import net.runelite.client.util.Filepath;

/**
 * The in-memory views the parts of an {@link AccountStore} share: the sealed index ({@link SealedIndex}), the folder
 * listing ({@link MonthListing}), the item index of each plain journal ({@link PlainItems}) and the follow positions
 * (per month, the stream offset up to which lines were delivered). Several parts make them stale (a seal, a cut, a
 * tail repair, another client's seal, a lease change), so every invalidation goes through one of the methods below,
 * named for the event, rather than each part clearing what it thinks depends on it.
 *
 * <p>Ownership: one per store, used from the store's caller thread. Appends (several threads, see the store's
 * contract) only invalidate the listing (volatile) and the plain item indexes (synchronized on their map); the follow
 * positions and the sealed index are the caller thread's.
 */
final class JournalCaches
{
	/**
	 * Per-item line offsets of one plain journal file, built by one scan and extended as the file grows (W3: a
	 * migration journals every derived transaction into the current month, and every recalculation's
	 * {@code loadItem} would otherwise decode that whole month again). Each entry packs {@code offset << 24 | length}.
	 * Callers synchronize on the instance while they extend or read it.
	 */
	static final class PlainItems
	{
		long start;
		long scanned;
		final Map<Integer, long[]> lines = new HashMap<>();
		final Map<Integer, Integer> counts = new HashMap<>();

		void add(int item, long packed)
		{
			long[] a = lines.get(item);
			int n = counts.getOrDefault(item, 0);
			if (a == null || n == a.length)
			{
				long[] b = new long[a == null ? 4 : a.length * 2];
				if (a != null)
				{
					System.arraycopy(a, 0, b, 0, n);
				}
				a = b;
				lines.put(item, a);
			}
			a[n] = packed;
			counts.put(item, n + 1);
		}
	}

	private final StoreContext ctx;
	private final SealedIndex index;
	private final MonthListing listing;
	private final Map<String, PlainItems> plainItems = new HashMap<>();
	/** Per month, the stream offset up to which lines were delivered (stable across seals, unlike file offsets). */
	private final Map<YearMonth, Long> readTo = new HashMap<>();
	/** Following started: a load or poll marked where it reads from. */
	private volatile boolean tailing;

	JournalCaches(StoreContext ctx)
	{
		this.ctx = ctx;
		this.index = new SealedIndex(ctx);
		this.listing = new MonthListing(ctx);
	}

	SealedIndex index()
	{
		return index;
	}

	MonthListing listing()
	{
		return listing;
	}

	// ------------------------------------------------------------------ events

	/** The store opened: reads the index, and lists the folder so that a month in an unknown format shows at once. */
	void opened()
	{
		index.load();
		try
		{
			listing.get();
		}
		catch (IOException e)
		{
			listing.invalidate(); // listed again by the first read, which reports it
		}
	}

	/** A journal file was created or removed (an append's new month, a seal, a cut prefix, a lease change, close). */
	void journalFilesChanged()
	{
		listing.invalidate();
	}

	/**
	 * A plain journal's bytes were cut, sealed away or rewritten: its item index is dropped, so a re-created file
	 * under the same name is scanned from its start (review M7: stale offsets read the wrong lines and counted false
	 * corruption).
	 */
	void plainRewritten(Filepath plain)
	{
		synchronized (plainItems)
		{
			plainItems.remove(plain.getFileName());
		}
	}

	/**
	 * A store that doesn't hold the writer lease reads the index file again when the writer changed it (a seal): stream
	 * offsets of a month's plain journal start where the writer's latest seal ended, and a stale index put them where
	 * an older one did (a follower read mid-line, an appender returned wrong positions or read a deleted plain file:
	 * the flaky {@code ConcurrencyTest}). Call it under the guard, so no seal runs between the check and the read.
	 * Follow positions are stream offsets and stay valid.
	 */
	void followIndex()
	{
		if (ctx.holdsLease())
		{
			return;
		}
		if (index.changedOnDisk())
		{
			index.load();
			clearPlainItems();
			listing.invalidate();
		}
	}

	/**
	 * The lease was just taken: if another client wrote the index file since this store read it, it is read again and
	 * the follow positions and plain item indexes go with the old one (the caller re-lists the folder).
	 */
	void leaseTaken()
	{
		if (index.changedOnDisk())
		{
			index.load();
			readTo.clear();
			clearPlainItems();
		}
	}

	/** A bulk writer replaced the folder's files under the lease: the index file is read again, following restarts. */
	void reloaded()
	{
		index.load();
		readTo.clear();
	}

	private void clearPlainItems()
	{
		synchronized (plainItems)
		{
			plainItems.clear();
		}
	}

	// ------------------------------------------------------------------ plain item indexes

	/**
	 * The item index of a plain journal whose first {@code skip} bytes are already sealed, now {@code size} bytes long:
	 * the kept one, or a new, empty one when the file was cut or its sealed prefix moved.
	 */
	PlainItems plainItems(String name, long skip, long size)
	{
		synchronized (plainItems)
		{
			PlainItems idx = plainItems.get(name);
			if (idx == null || idx.start != skip || size < idx.scanned)
			{
				idx = new PlainItems();
				idx.start = skip;
				idx.scanned = skip;
				plainItems.put(name, idx);
			}
			return idx;
		}
	}

	// ------------------------------------------------------------------ follow positions

	/** The stream offset up to which the month's lines were delivered, or null when none were. */
	Long readPosition(YearMonth m)
	{
		return readTo.get(m);
	}

	void readTo(YearMonth m, long end)
	{
		readTo.put(m, end);
	}

	boolean isTailing()
	{
		return tailing;
	}

	void startTailing()
	{
		tailing = true;
	}
}
