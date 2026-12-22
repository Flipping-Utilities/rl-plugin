package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import java.io.ByteArrayInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.zip.GZIPInputStream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The line reads every other read builds on: one month's stream (its sealed bytes, block by block when the index
 * describes the file, then the plain journal past the part already sealed), the lines of a sealed month at given
 * offsets, the plain part of a sealed month, and where a month's stream ends.
 *
 * <p>Ownership: stateless beyond {@link JournalCaches}; one per store, used from the store's caller thread. The
 * {@code scanMonthUnlocked} methods expect the caller to hold the guard (shared or exclusive); the other methods take
 * it shared themselves.
 */
@Slf4j
final class MonthScanner
{
	/** Which decoded entries a read keeps. */
	interface Filter
	{
		boolean test(JournalEntry e);
	}

	private final StoreContext ctx;
	private final JournalCaches caches;

	MonthScanner(StoreContext ctx, JournalCaches caches)
	{
		this.ctx = ctx;
		this.caches = caches;
	}

	/** @return stream offset just past the month's last whole line */
	long scanMonthUnlocked(YearMonth m, AccountStore.RawSink sink) throws IOException
	{
		return scanMonthUnlocked(m, null, sink);
	}

	/** @param keep raw lines to decode and deliver (null = all) */
	long scanMonthUnlocked(YearMonth m, Predicate<String> keep, AccountStore.RawSink sink) throws IOException
	{
		return scanMonthUnlocked(m, keep, sink, 0);
	}

	/** Reads the month's lines from stream offset {@code from} on (earlier lines are skipped before decoding). */
	long scanMonthUnlocked(YearMonth m, Predicate<String> keep, AccountStore.RawSink sink, long from)
		throws IOException
	{
		SealedIndex index = caches.index();
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		long sealedBytes = 0;
		MonthIndex sidx = index.get(m);
		if (sealed.exists() && SealedIndex.describes(sidx, sealed))
		{
			String name = sealed.getFileName();
			// blocks that end before the offset asked for aren't even decompressed
			int firstBlock = 0;
			while (from > 0 && firstBlock + 1 < sidx.blocks.size() && sidx.blocks.get(firstBlock + 1)[0] <= from)
			{
				firstBlock++;
			}
			BlockGzip.forEachBlock(sealed, sidx.blocks, firstBlock, (uStart, data) ->
			{
				if (data == null)
				{
					ctx.countOnce(StorageHealth.Event.GZIP_DAMAGED, name, uStart);
					return;
				}
				LineScanner.scan(new ByteArrayInputStream(data), uStart, (off, len, text) ->
				{
					if (off >= from && (keep == null || keep.test(text)))
					{
						deliver(m, name, off, true, text, sink);
					}
				});
			});
			sealedBytes = sidx.bytes;
		}
		else if (sealed.exists())
		{
			String name = sealed.getFileName();
			long[] end = {0};
			try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
			{
				LineScanner.scan(in, 0, (off, len, text) ->
				{
					end[0] = off + len;
					if (off >= from && (keep == null || keep.test(text)))
					{
						deliver(m, name, off, true, text, sink);
					}
				});
			}
			catch (EOFException | java.util.zip.ZipException e)
			{
				ctx.countOnce(StorageHealth.Event.GZIP_DAMAGED, name, -1);
				log.warn("sealed month {} of account {} is damaged; read what precedes the damage", m, ctx.accountHash, e);
			}
			sealedBytes = end[0];
		}
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return sealedBytes;
		}
		long skip = sealed.exists() ? index.mergedPrefix(m, plain) : 0;
		long base = sealedBytes - skip;
		String name = plain.getFileName();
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
				if (base + off >= from && (keep == null || keep.test(text)))
				{
					deliver(m, name, base + off, false, text, sink);
				}
			});
			return base + end[0];
		}
	}

	private void deliver(YearMonth m, String file, long off, boolean sealed, String text, AccountStore.RawSink sink)
		throws IOException
	{
		JournalEntry e = ctx.decode(m, file, off, sealed, text);
		if (e != null && e.getRecord() instanceof HeaderRecord && !ctx.options.canWrite(
			((HeaderRecord) e.getRecord()).getVersion()))
		{
			ctx.markNewer();
		}
		sink.accept(e, text);
	}

	/** The lines of a sealed month at the given stream offsets, through its block table (guard taken shared). */
	void readSealedOffsets(YearMonth m, MonthIndex idx, long[] offsets, Filter filter, AccountStore.Sink sink)
		throws IOException
	{
		if (offsets.length == 0)
		{
			return;
		}
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		List<String> lines;
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			lines = BlockGzip.readLinesAt(sealed, idx.blocks, offsets);
		}
		for (int i = 0; i < lines.size(); i++)
		{
			if (lines.get(i) == null)
			{
				ctx.countOnce(StorageHealth.Event.GZIP_DAMAGED, sealed.getFileName(), offsets[i]);
				continue;
			}
			JournalEntry e = ctx.decode(m, sealed.getFileName(), offsets[i], true, lines.get(i));
			if (e != null && !(e.getRecord() instanceof HeaderRecord) && filter.test(e))
			{
				sink.accept(e);
			}
		}
	}

	/** Plain lines of a sealed month (appended after sealing; guard taken shared). */
	void scanPlainPart(YearMonth m, Filter filter, AccountStore.Sink sink) throws IOException
	{
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return;
		}
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = ctx.lock.shared())
		{
			SealedIndex index = caches.index();
			long skip = index.mergedPrefix(m, plain);
			long base = index.streamBase(m, plain);
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				ch.position(skip);
				LineScanner.scan(Channels.newInputStream(ch), skip, (off, len, text) ->
				{
					JournalEntry e = ctx.decode(m, plain.getFileName(), base + off, false, text);
					if (e != null && !(e.getRecord() instanceof HeaderRecord) && filter.test(e))
					{
						buffer.add(e);
					}
				});
			}
		}
		for (JournalEntry e : buffer)
		{
			sink.accept(e);
		}
	}

	/**
	 * Stream offset past a month's last whole line, without decoding it: a sealed-only month's length is in its index
	 * (scanning it would decode, and teach the resolver, the whole month). The caller holds the guard.
	 */
	long streamEnd(YearMonth m, Filepath plain) throws IOException
	{
		if (plain.exists())
		{
			return caches.index().streamBase(m, plain) + JournalFile.wholeLinesSize(plain);
		}
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		MonthIndex idx = caches.index().get(m);
		if (sealed.exists() && SealedIndex.describes(idx, sealed))
		{
			return idx.bytes;
		}
		return scanMonthUnlocked(m, (e, l) ->
		{
		});
	}
}
