package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.storage.columns.RowFilter;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import net.runelite.client.util.Filepath;

/**
 * The store's reads (the public {@code load*}/{@code scan*} methods of {@link AccountStore}, which documents them):
 * whole months, the hot window, items (the closed months that hold them, and the plain journals through their in-memory item
 * indexes), settling reads, and a month's end and index.
 *
 * <p>Ownership: no state of its own beyond {@link JournalCaches}; one per store, used from the store's caller thread
 * only (reads refresh the shared caches outside the guard, see the store's threading contract).
 */
final class JournalReader
{
	private final StoreContext ctx;
	private final JournalCaches caches;
	private final MonthScanner scanner;

	JournalReader(StoreContext ctx, JournalCaches caches, MonthScanner scanner)
	{
		this.ctx = ctx;
		this.caches = caches;
		this.scanner = scanner;
	}

	private List<YearMonth> months() throws IOException
	{
		return caches.listing().months();
	}

	// ------------------------------------------------------------------ months

	/** See {@link AccountStore#monthEnd}. */
	long monthEnd(YearMonth m) throws IOException
	{
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			caches.followIndex();
			SealedIndex index = caches.index();
			Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
			if (plain.exists())
			{
				return index.streamBase(m, plain) + JournalFile.wholeLinesSize(plain);
			}
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			return sealed.exists() ? index.of(m, sealed).bytes : 0;
		}
	}

	/** The index of any month: persisted for sealed months without late lines, else built by a scan. */
	MonthIndex indexOf(YearMonth m) throws IOException
	{
		MonthIndex sealed = caches.index().get(m);
		if (sealed != null && !ctx.dir.joinSegment(Months.plainName(m)).exists())
		{
			return sealed;
		}
		MonthIndex idx = new MonthIndex(m);
		scanMonth(m, e -> idx.add(e.getItems(), e.getRecord()));
		return idx;
	}

	/** The filtered lines of a month that hold a record, headers left out. */
	private void scan(YearMonth m, RowFilter filter, AccountStore.Sink sink) throws IOException
	{
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			scanner.scan(m, filter, records(sink));
		}
	}

	private static AccountStore.RawSink records(AccountStore.Sink sink)
	{
		return (e, line) ->
		{
			if (e != null && !(e.getRecord() instanceof HeaderRecord))
			{
				sink.accept(e);
			}
		};
	}

	void scanMonth(YearMonth m, AccountStore.Sink sink) throws IOException
	{
		scan(m, RowFilter.ALL, sink);
	}

	void scanMonthRaw(YearMonth m, AccountStore.RawSink sink) throws IOException
	{
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			scanner.scan(m, RowFilter.LINES, sink);
		}
	}

	void scanMonthFrom(YearMonth m, long from, AccountStore.Sink sink) throws IOException
	{
		try
		{
			scan(m, RowFilter.from(from), sink);
		}
		catch (AccountStore.StopScan stop)
		{
			// the sink has what it needs
		}
	}

	static boolean containsAny(int[] items, Set<Integer> itemIds)
	{
		for (int i : items)
		{
			if (itemIds.contains(i))
			{
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ whole months

	List<JournalEntry> loadMonth(YearMonth m) throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		loadMonthInto(m, out::add);
		return out;
	}

	/** Reads a whole month and marks it delivered up to its end (following resumes there). */
	private void loadMonthInto(YearMonth m, AccountStore.Sink sink) throws IOException
	{
		long end;
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			end = scanner.scan(m, RowFilter.ALL, records(buffer::add));
		}
		caches.readTo(m, end);
		for (JournalEntry e : buffer)
		{
			sink.accept(e);
		}
	}

	void loadHot(YearMonth fromMonth, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		caches.startTailing();
		MonthListing listing = caches.listing();
		for (YearMonth m : months())
		{
			if (!m.isBefore(fromMonth))
			{
				loadMonthInto(m, sink);
				continue;
			}
			MonthIndex idx = caches.index().get(m);
			if (idx != null && listing.isSealed(m) && !listing.hasPlain(m) && !idx.mayHoldChoices())
			{
				continue;
			}
			scan(m, RowFilter.CHOICES, sink);
		}
	}

	List<JournalEntry> loadRecent(int n) throws IOException
	{
		caches.followIndex();
		caches.startTailing();
		YearMonth first = Months.of(ctx.options.now()).minusMonths(n - 1);
		List<JournalEntry> out = new ArrayList<>();
		for (YearMonth m : months())
		{
			if (!m.isBefore(first))
			{
				loadMonthInto(m, out::add);
			}
		}
		return out;
	}

	void loadMonths(YearMonth from, YearMonth to, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		for (YearMonth m : months())
		{
			if (!m.isBefore(from) && !m.isAfter(to))
			{
				scanMonth(m, sink);
			}
		}
	}

	private static boolean maySettle(MonthIndex idx, List<TimeSpan> closedIn)
	{
		for (TimeSpan s : closedIn)
		{
			if (idx.maySettle(s.getFromMs(), s.getToMs()))
			{
				return true;
			}
		}
		return false;
	}

	void loadSettling(YearMonth from, YearMonth to, List<TimeSpan> closedIn, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		MonthListing listing = caches.listing();
		for (YearMonth m : months())
		{
			if (m.isBefore(from) || m.isAfter(to))
			{
				continue;
			}
			MonthIndex idx = caches.index().get(m);
			if (idx != null && listing.isSealed(m) && !listing.hasPlain(m) && !maySettle(idx, closedIn))
			{
				continue;
			}
			scan(m, RowFilter.RESULTS, sink);
		}
	}

	void loadAll(AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		for (YearMonth m : months())
		{
			scanMonth(m, sink);
		}
	}

	// ------------------------------------------------------------------ items

	void loadItem(int itemId, YearMonth from, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		Set<Integer> items = Collections.singleton(itemId);
		for (YearMonth m : months())
		{
			if (from == null || !m.isBefore(from))
			{
				loadItemsOf(m, items, sink);
			}
		}
	}

	void loadItems(Set<Integer> itemIds, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		for (YearMonth m : months())
		{
			loadItemsOf(m, itemIds, sink);
		}
	}

	void loadItemsMonth(YearMonth m, Set<Integer> itemIds, AccountStore.Sink sink) throws IOException
	{
		caches.followIndex();
		loadItemsOf(m, itemIds, sink);
	}

	void indexMonth(YearMonth m) throws IOException
	{
		caches.followIndex();
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			plainItems(m, Collections.emptySet(), new ArrayList<>());
		}
	}

	/**
	 * The lines of a month concerning any of the items, once each, in order: its closed file's, then the plain journal's. One
	 * guard for both, with the index and the file list of that moment: another client may close the month at any time while
	 * a follower goes from month to month.
	 */
	private void loadItemsOf(YearMonth m, Set<Integer> itemIds, AccountStore.Sink sink) throws IOException
	{
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			caches.followIndex();
			MonthListing listing = caches.listing();
			MonthIndex idx = caches.index().get(m);
			if (listing.isSealed(m) && (idx == null || idx.mayConcern(itemIds)))
			{
				scanner.scanSealed(m, RowFilter.items(itemIds), records(buffer::add));
			}
			if (!ctx.holdsLease() || listing.hasPlain(m))
			{
				plainItems(m, itemIds, buffer);
			}
		}
		for (JournalEntry e : buffer)
		{
			sink.accept(e);
		}
	}

	/** Lines of a month's plain file concerning any of the items, once each, in file order. The caller holds the guard. */
	private void plainItems(YearMonth m, Set<Integer> itemIds, List<JournalEntry> buffer) throws IOException
	{
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return;
		}
		long skip = caches.index().mergedPrefix(m, plain);
		long base = caches.index().streamBase(m, plain);
		String name = plain.getFileName();
		long size = plain.size();
		JournalCaches.PlainItems idx = caches.plainItems(name, skip, size);
		try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
		{
			synchronized (idx)
			{
				if (size > idx.scanned)
				{
					JournalCaches.PlainItems into = idx;
					long[] end = {idx.scanned};
					ch.position(idx.scanned);
					LineScanner.scan(Channels.newInputStream(ch), idx.scanned, (off, len, text) ->
					{
						end[0] = off + len;
						JournalEntry e = ctx.decode(m, name, base + off, text);
						if (e == null || e.getRecord() instanceof HeaderRecord || len >= (1 << 24))
						{
							return;
						}
						for (int it : e.getItems())
						{
							into.add(it, off << 24 | len);
						}
					});
					// a torn tail (no newline yet) is read again next time
					idx.scanned = end[0];
				}
				long[] wanted = packedOf(idx, itemIds);
				for (long packed : wanted)
				{
					long off = packed >>> 24;
					int len = (int) (packed & 0xFFFFFF);
					ByteBuffer bb = ByteBuffer.allocate(len);
					while (bb.hasRemaining() && ch.read(bb, off + bb.position()) > 0)
					{
						// positional reads until the line is in
					}
					int l = bb.position();
					while (l > 0 && (bb.get(l - 1) == 10 || bb.get(l - 1) == 13))
					{
						l--;
					}
					String text = new String(bb.array(), 0, l, StandardCharsets.UTF_8);
					JournalEntry e = ctx.decode(m, name, base + off, text);
					if (e != null && containsAny(e.getItems(), itemIds))
					{
						buffer.add(e);
					}
				}
			}
		}
	}

	/** Packed line entries of the items, sorted by offset, each line once. */
	private static long[] packedOf(JournalCaches.PlainItems idx, Set<Integer> itemIds)
	{
		int total = 0;
		for (int item : itemIds)
		{
			total += idx.counts.getOrDefault(item, 0);
		}
		long[] out = new long[total];
		int k = 0;
		for (int item : itemIds)
		{
			long[] a = idx.lines.get(item);
			int n = idx.counts.getOrDefault(item, 0);
			if (n > 0)
			{
				System.arraycopy(a, 0, out, k, n);
				k += n;
			}
		}
		if (itemIds.size() == 1)
		{
			return out;
		}
		Arrays.sort(out);
		int u = 0;
		for (int i = 0; i < out.length; i++)
		{
			if (u == 0 || out[i] != out[u - 1])
			{
				out[u++] = out[i];
			}
		}
		return Arrays.copyOf(out, u);
	}
}
