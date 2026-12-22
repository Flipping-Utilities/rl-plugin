package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.storage.columns.MonthFile;
import com.flippingutilities.v2.storage.columns.RowFilter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.zip.CRC32;
import lombok.extern.slf4j.Slf4j;

/**
 * A closed month's file built from its lines, checked in memory, with its index: what {@link Sealer} and {@link
 * JournalBuilder} write. The file is read back before anything is done with it, and must give every line back byte for
 * byte at its offset. If columns ever don't, the month is stored as text instead (larger, never wrong).
 */
@Slf4j
final class MonthBuild
{
	final byte[] file;
	/** Marked as merging the plain journal ({@link MonthIndex#mergedPlainBytes}) until that one is gone. */
	final MonthIndex index;

	private MonthBuild(byte[] file, MonthIndex index)
	{
		this.file = file;
		this.index = index;
	}

	/**
	 * @param old     the month's current file, whose row groups are kept as they are, or null
	 * @param lost    bytes of earlier lines that can't be found any more ({@link MonthFile#isDamaged}): keeps the offsets
	 * @param lines   the plain journal, whole lines; the ones from byte {@code from} on are added
	 * @param decoder decodes a line and gives the items reads file it under (null: it can't be read)
	 * @throws IOException when neither way gives the lines back
	 */
	static MonthBuild of(YearMonth m, MonthFile old, long lost, byte[] lines, int from, MonthFile.LineDecoder decoder)
		throws IOException
	{
		CRC32 crc = new CRC32();
		crc.update(lines);
		for (boolean textOnly : new boolean[]{false, true})
		{
			MonthFile.Builder b = new MonthFile.Builder(decoder, textOnly);
			if (old != null)
			{
				b.keep(old);
			}
			b.lost(lost).add(lines, from, lines.length).merges(lines.length, crc.getValue());
			byte[] file = b.build();
			MonthIndex index = check(m, file, b.newFrom(), b.newLines(), decoder);
			if (index != null)
			{
				return new MonthBuild(file, index);
			}
			log.error("month {} doesn't read back exactly {}", m, textOnly ? "as text either" : "as columns; storing it as text");
		}
		throw new IOException("month " + m + " doesn't read back exactly");
	}

	/**
	 * The index of the file as it reads back, or null when a line at or past {@code from} differs from {@code lines}
	 * (earlier ones are an older file's groups, covered by their CRC). A line stored as text is compared byte for byte. One
	 * stored as columns is compared as a record: it only got columns because encoding its record gives the line exactly.
	 */
	private static MonthIndex check(YearMonth m, byte[] file, long from, byte[] lines, MonthFile.LineDecoder decoder)
		throws IOException
	{
		MonthFile f = MonthFile.of(file);
		MonthIndex index = new MonthIndex(m);
		long[] next = {from};
		boolean[] differs = {f.isDamaged() || f.isNewer() || f.bytes() != from + lines.length};
		f.read(RowFilter.ALL, (offset, length, d, text, items) ->
		{
			if (offset >= from)
			{
				int at = (int) (offset - from);
				differs[0] |= offset != next[0] || (d == null ? !same(text, length, lines, at)
					: !same(d, decoder, offset, length, lines, at));
				next[0] = offset + length;
			}
			JournalLines.Decoded line = d != null ? d : decode(decoder, offset, text);
			if (line != null || !isEmpty(text))
			{
				index.add(line == null ? new int[0] : line.items, line == null ? null : line.record);
			}
		}, (offset, count) ->
		{
			differs[0] |= offset >= from;
			index.unread(count);
		});
		if (differs[0] || next[0] != from + lines.length)
		{
			return null;
		}
		describe(index, f);
		index.mergedPlainBytes = f.mergedBytes();
		index.mergedPlainCrc = f.mergedCrc();
		return index;
	}

	private static boolean same(byte[] text, int length, byte[] lines, int at)
	{
		if (text.length != length - 1 || at < 0 || at + length > lines.length || lines[at + length - 1] != '\n')
		{
			return false;
		}
		return java.util.Arrays.equals(text, 0, text.length, lines, at, at + text.length);
	}

	private static boolean same(JournalLines.Decoded d, MonthFile.LineDecoder decoder, long offset, int length, byte[] lines, int at)
	{
		if (at < 0 || at + length > lines.length || lines[at + length - 1] != '\n')
		{
			return false;
		}
		JournalLines.Decoded was = decoder.decode(offset, new String(lines, at, length - 1, StandardCharsets.UTF_8));
		return was != null && d.record.equals(was.record) && d.arrivedAt == was.arrivedAt && d.remote == was.remote && sameItems(d, was);
	}

	/** A line that doesn't name its items may be decoded with or without them, by what the store has seen meanwhile. */
	private static boolean sameItems(JournalLines.Decoded d, JournalLines.Decoded was)
	{
		return java.util.Arrays.equals(d.items, was.items)
			|| ((d.untagged || was.untagged) && (d.items.length == 0 || was.items.length == 0));
	}

	private static JournalLines.Decoded decode(MonthFile.LineDecoder decoder, long offset, byte[] text)
	{
		String line = text(text);
		return line.isEmpty() ? null : decoder.decode(offset, line);
	}

	private static boolean isEmpty(byte[] text)
	{
		return text != null && text(text).isEmpty();
	}

	/** A line of a closed month as {@link LineScanner} gives the same line of a plain journal. */
	static String text(byte[] line)
	{
		int end = line.length > 0 && line[line.length - 1] == '\r' ? line.length - 1 : line.length;
		return new String(line, 0, end, StandardCharsets.UTF_8);
	}

	/** Records in the index which file it is about. */
	static void describe(MonthIndex index, MonthFile f)
	{
		index.file = Months.sealedName(index.month());
		index.lines = f.lines();
		index.bytes = f.bytes();
		index.fileBytes = f.size();
		index.identity = f.identity();
	}
}
