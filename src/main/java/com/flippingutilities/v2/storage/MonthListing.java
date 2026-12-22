package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;

/**
 * The journal files as last listed. Listing the folder and checking each month's files took ~7 ms plus a stat per
 * month on every item load (W3: a large part of the ledger thread's time per trade on a 41-month account), so the
 * lease holder keeps the listing: nobody else seals or cuts its months, it forgets the listing whenever it creates
 * or removes a journal file itself, and another client's append can only create the current month's file, which is
 * checked on each use. Followers forget it before each poll.
 *
 * <p>Ownership: {@link JournalCaches} holds the one instance of a store and is the only caller of {@link #invalidate}.
 * The listing is an immutable snapshot behind a volatile field, so a stale one is the worst a race can cause.
 */
final class MonthListing
{
	/** One listing of the folder. */
	static final class Files
	{
		final List<YearMonth> months;
		final Set<YearMonth> sealed;
		final Set<YearMonth> plain;

		Files(List<YearMonth> months, Set<YearMonth> sealed, Set<YearMonth> plain)
		{
			this.months = Collections.unmodifiableList(months);
			this.sealed = sealed;
			this.plain = plain;
		}
	}

	private final StoreContext ctx;
	private volatile Files files;

	MonthListing(StoreContext ctx)
	{
		this.ctx = ctx;
	}

	/** Forgets the listing (a journal file was created or removed). */
	void invalidate()
	{
		files = null;
	}

	Files get() throws IOException
	{
		Files c = files;
		if (c != null)
		{
			YearMonth current = Months.of(ctx.options.now());
			if (c.plain.contains(current) || !ctx.dir.joinSegment(Months.plainName(current)).exists())
			{
				return c;
			}
			// another client appended the first line of a new month
		}
		TreeSet<YearMonth> set = new TreeSet<>();
		Set<YearMonth> sealed = new HashSet<>();
		Set<YearMonth> plain = new HashSet<>();
		try (Stream<Filepath> listing = Dirs.listing(ctx.dir))
		{
			Iterator<Filepath> it = listing.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String name = f.getFileName();
				YearMonth m = Months.parseFileName(name);
				if (Months.isForeign(name))
				{
					ctx.markNewer(); // a month this build can't read: say so instead of showing a history with a hole
				}
				if (m != null && f.isFile())
				{
					set.add(m);
					(name.endsWith(Months.SEALED_SUFFIX) ? sealed : plain).add(m);
				}
			}
		}
		c = new Files(new ArrayList<>(set), sealed, plain);
		// followers keep it too: poll() lists again, and a changed index file (a seal) forgets it
		files = c;
		return c;
	}

	/** Every month with a journal file, ascending. */
	List<YearMonth> months() throws IOException
	{
		return new ArrayList<>(get().months);
	}

	boolean isSealed(YearMonth m)
	{
		try
		{
			return get().sealed.contains(m);
		}
		catch (IOException e)
		{
			return ctx.dir.joinSegment(Months.sealedName(m)).exists();
		}
	}

	/** Whether the month has a plain journal file (lines appended since its seal, or not sealed yet). */
	boolean hasPlain(YearMonth m) throws IOException
	{
		return get().plain.contains(m);
	}
}
