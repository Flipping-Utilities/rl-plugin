package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.io.IOException;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import net.runelite.client.util.Filepath;

/**
 * What every part of one {@link AccountStore} shares: the account folder, options, lock and lease owner, the health
 * counters, the item resolver, the read-only flag, and line decoding.
 *
 * <p>Ownership: created by the store, one per store. Its references never change; the counters, the read-only flag
 * and the once-per-line set are safe from any thread, so every part may use it under the store's threading contract.
 */
final class StoreContext
{
	final Filepath dir;
	final String accountHash;
	final StoreOptions options;
	final AccountLock lock;
	/** The lease owner: the {@link AccountStore} itself, so every part holds or tests the lease as one store. */
	final Object owner;
	final StorageHealth health = new StorageHealth();
	/** Bounded: lines carry their items; the resolver only places old lines without them (see ItemResolver). */
	final ItemResolver resolver = new ItemResolver(4096, 1 << 16);
	private final Set<String> countedLines = new HashSet<>();
	private volatile boolean readOnly;

	StoreContext(Filepath dir, String accountHash, StoreOptions options, AccountLock lock, Object owner)
	{
		this.dir = dir;
		this.accountHash = accountHash;
		this.options = options;
		this.lock = lock;
		this.owner = owner;
	}

	boolean holdsLease()
	{
		return lock.holdsLease(owner);
	}

	/** True when a file of this account was written by a newer schema: nothing may be written (records.md §13). */
	boolean isReadOnly()
	{
		return readOnly;
	}

	void markNewer()
	{
		if (!readOnly)
		{
			readOnly = true;
			health.count(StorageHealth.Event.NEWER_SCHEMA);
		}
	}

	void requireLease()
	{
		if (!lock.holdsLease(owner))
		{
			throw new IllegalStateException("the writer lease of account " + accountHash + " isn't held");
		}
		requireWritable();
	}

	void requireWritable()
	{
		if (readOnly)
		{
			throw new IllegalStateException("account " + accountHash + " was written by a newer version");
		}
	}

	/**
	 * Size and mtime of a file of the folder (account.json / index.json: to notice another writer). A stat, not a
	 * read: followers check it on every poll. Every write is a whole-file replace, so two versions only look the same
	 * when they have the same size and were written within one mtime tick; the mtime is kept at the file system's
	 * full precision (100 ns on NTFS, 1 ns on ext4/APFS), not in ms. A generation counter inside the files would need a
	 * read per check, so there is none.
	 */
	long[] stamp(String name)
	{
		Filepath f = dir.joinSegment(name);
		try
		{
			return f.exists() ? new long[]{f.size(), f.getLastModifiedTime().to(TimeUnit.NANOSECONDS)}
				: new long[2];
		}
		catch (IOException e)
		{
			return new long[]{-1, -1};
		}
	}

	/** Counts a line event once per line per session. */
	void countOnce(StorageHealth.Event e, String file, long off)
	{
		synchronized (countedLines)
		{
			if (countedLines.add(e.name() + ':' + file + ':' + off))
			{
				health.count(e);
			}
		}
	}

	/** Decodes and validates a line; counts and returns null when it's malformed or invalid. */
	JournalEntry decode(YearMonth m, String file, long off, boolean sealed, String text)
	{
		JournalLines.Decoded d;
		try
		{
			d = JournalLines.decode(text, Months.startMs(m));
		}
		catch (RecordFormatException | IllegalArgumentException e)
		{
			countOnce(StorageHealth.Event.MALFORMED_LINE, file, off);
			return null;
		}
		LedgerRecord r = d.record;
		if (r instanceof UnknownRecord)
		{
			countOnce(StorageHealth.Event.UNKNOWN_KIND, file, off);
		}
		else if (options.isValidateOnRead() && !(r instanceof HeaderRecord) && !RecordValidator.isValid(r))
		{
			countOnce(StorageHealth.Event.INVALID_RECORD, file, off);
			return null;
		}
		int[] items = fallbackItems(r, d.items);
		return new JournalEntry(m, JournalLines.position(m, off), d.arrivedAt, items, r, sealed, d.remote);
	}

	/** Lines written without {@code @i} whose record names no item: best effort through the resolver. */
	int[] fallbackItems(LedgerRecord r, int[] items)
	{
		int resolved = resolver.resolve(r);
		if (items.length == 0 && resolved != ItemResolver.UNKNOWN
			&& (r instanceof TransactionRecord || r instanceof VoidRecord || r instanceof DecisionRecord))
		{
			return new int[]{resolved};
		}
		return items;
	}
}
