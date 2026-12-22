package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.storage.columns.MonthFile;
import com.flippingutilities.v2.storage.columns.RowFilter;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The line reads every other read builds on: one month's stream (its closed file, then the plain journal past the part
 * already in it), either part alone, and where a month's stream ends.
 *
 * <p>Ownership: stateless beyond {@link JournalCaches}; one per store, used from the store's caller thread. The caller
 * holds the guard (shared or exclusive).
 */
@Slf4j
final class MonthScanner
{
	private final StoreContext ctx;
	private final JournalCaches caches;

	MonthScanner(StoreContext ctx, JournalCaches caches)
	{
		this.ctx = ctx;
		this.caches = caches;
	}

	/**
	 * Reads the month's lines the filter wants, in order. The sink gets a line's text only when the filter asks for it.
	 *
	 * @return stream offset just past the month's last whole line
	 */
	long scan(YearMonth m, RowFilter filter, AccountStore.RawSink sink) throws IOException
	{
		long sealedBytes = scanSealed(m, filter, sink);
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return sealedBytes;
		}
		long skip = caches.index().mergedPrefix(m, plain);
		return scanPlain(m, plain, skip, sealedBytes - skip, filter, sink);
	}

	/**
	 * The lines of the month's closed file; nothing when it has none.
	 *
	 * @return the bytes of its lines: where the plain part's lines start
	 */
	long scanSealed(YearMonth m, RowFilter filter, AccountStore.RawSink sink) throws IOException
	{
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		String name = sealed.getFileName();
		MonthFile f;
		try
		{
			f = MonthFile.read(sealed);
		}
		catch (NoSuchFileException e)
		{
			return 0;
		}
		if (f.isNewer())
		{
			ctx.markNewer();
			return bytesOf(m, f);
		}
		f.read(filter, (offset, length, d, text, items) ->
			ctx.sealedLine(m, name, offset, d, text, items, filter, (e, line) -> deliver(e, line, sink)),
			(offset, lines) -> damaged(m, name, offset, lines));
		return bytesOf(m, f);
	}

	/** A damaged file doesn't know how long its lines were; the index does, and the plain part's offsets depend on it. */
	private long bytesOf(YearMonth m, MonthFile f)
	{
		MonthIndex idx = caches.index().get(m);
		return (f.isDamaged() || f.isNewer()) && idx != null ? idx.bytes : f.bytes();
	}

	private void damaged(YearMonth m, String name, long offset, long lines)
	{
		if (ctx.countOnce(StorageHealth.Event.MONTH_DAMAGED, name, offset))
		{
			log.warn("closed month {} of account {} is damaged: {}", m, ctx.accountHash,
				offset < 0 ? "none of it can be read" : lines + " lines from offset " + offset + " can't be read");
		}
	}

	/** The plain journal's lines past its first {@code skip} bytes; file offset + {@code base} = stream offset. */
	private long scanPlain(YearMonth m, Filepath plain, long skip, long base, RowFilter filter, AccountStore.RawSink sink)
		throws IOException
	{
		String name = plain.getFileName();
		long from = filter.from();
		try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
		{
			// a scan from an offset starts there (sliced readers resume at an offset every few ms: reading the month from
			// its start each time never got past a large month's prefix)
			long start = JournalFile.lineStartAt(ch, from - base, skip);
			long[] end = {start};
			ch.position(start);
			LineScanner.scan(Channels.newInputStream(ch), start, (off, len, text) ->
			{
				end[0] = off + len;
				if (base + off < from || !filter.mayWant(text))
				{
					return;
				}
				JournalEntry e = ctx.decode(m, name, base + off, text);
				LedgerRecord r = e == null ? null : e.getRecord();
				if (filter.wants(r, base + off, e == null ? new int[0] : e.getItems()))
				{
					deliver(e, text, sink);
				}
			});
			return base + end[0];
		}
	}

	private void deliver(JournalEntry e, String text, AccountStore.RawSink sink) throws IOException
	{
		if (e != null && e.getRecord() instanceof HeaderRecord && !ctx.options.canWrite(((HeaderRecord) e.getRecord()).getVersion()))
		{
			ctx.markNewer();
		}
		sink.accept(e, text);
	}

	/**
	 * Stream offset past a month's last whole line, without decoding it: a closed month's length is in its index
	 * (reading it would teach the resolver the whole month).
	 */
	long streamEnd(YearMonth m, Filepath plain) throws IOException
	{
		if (plain.exists())
		{
			return caches.index().streamBase(m, plain) + JournalFile.wholeLinesSize(plain);
		}
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		if (!sealed.exists())
		{
			return 0;
		}
		MonthIndex idx = caches.index().get(m);
		return SealedIndex.describes(idx, sealed) ? idx.bytes : bytesOf(m, MonthFile.read(sealed));
	}
}
