package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.storage.JournalLines;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import net.runelite.client.util.Filepath;

/**
 * A closed month ({@code journal-YYYY-MM.col}): the month's lines in independent row groups ({@link RowGroup}), which give
 * every line back byte for byte and at its offset (docs/v2/storage.md, "Closed months").
 *
 * <pre>
 * "FUMC", version        5 bytes
 * directory              size (4), body, CRC-32 of the body (4)
 * row groups             one after the other
 * directory              the same again: one damaged spot can't take the whole month
 * its total size (4), version, "FUMC"
 *
 * directory body         line count, line bytes; the size and CRC-32 of the plain journal the last seal merged; group
 *                        count; per group: lines, line bytes, bytes in this file, CRC-32
 * </pre>
 *
 * A group of 0 bytes stands for lines that were lost (both directories of an earlier file were damaged): it keeps the
 * offsets of the lines after it. An instance is the file's content in memory, never changed.
 */
public final class MonthFile
{
	/** Version of the whole format: a build only reads files of its own version, and leaves an account with a newer one alone. */
	public static final int VERSION = 1;
	private static final byte[] MAGIC = "FUMC".getBytes(StandardCharsets.US_ASCII);
	private static final int HEAD = 5;
	private static final int TAIL = 9;

	/** One row group's place in the file and in the month's lines. */
	static final class Group
	{
		final long lines;
		/** Offset of its first line in the month's stream, and the bytes of its lines there. */
		final long offset;
		final long bytes;
		final int fileOffset;
		final int fileBytes;
		final long crc;

		Group(long lines, long offset, long bytes, int fileOffset, int fileBytes, long crc)
		{
			this.lines = lines;
			this.offset = offset;
			this.bytes = bytes;
			this.fileOffset = fileOffset;
			this.fileBytes = fileBytes;
			this.crc = crc;
		}
	}

	private final byte[] file;
	private final long identity;
	private final long lines;
	private final long bytes;
	private final long mergedBytes;
	private final long mergedCrc;
	private final List<Group> groups;
	private final boolean newer;
	private final boolean damaged;

	private MonthFile(byte[] file, boolean newer)
	{
		this.file = file;
		this.identity = -1;
		this.lines = 0;
		this.bytes = 0;
		this.mergedBytes = 0;
		this.mergedCrc = 0;
		this.groups = Collections.emptyList();
		this.newer = newer;
		this.damaged = !newer;
	}

	private MonthFile(byte[] file, byte[] directory, List<Group> groups, long[] head)
	{
		this.file = file;
		this.identity = crc(directory, 0, directory.length);
		this.newer = false;
		this.damaged = false;
		this.lines = head[0];
		this.bytes = head[1];
		this.mergedBytes = head[2];
		this.mergedCrc = head[3];
		this.groups = groups;
	}

	/** The file by the directory at a place of it, or null when there is none that makes sense. */
	private static MonthFile by(byte[] file, long at)
	{
		byte[] directory = at < HEAD || at > file.length ? null : directory(file, (int) at);
		if (directory == null)
		{
			return null;
		}
		try
		{
			ColumnIn in = new ColumnIn(directory, 0);
			long[] head = {in.count(), in.count(), in.count(), in.count()};
			int n = in.sizeOfRest();
			List<Group> groups = new ArrayList<>(n);
			long lines = 0;
			long bytes = 0;
			long place = HEAD + directory.length + 8L;
			for (int i = 0; i < n; i++)
			{
				Group g = new Group(in.count(), bytes, in.count(), (int) Math.min(place, file.length), in.size(), in.count());
				if (g.lines < 0 || g.bytes < g.lines || bytes + g.bytes < bytes)
				{
					return null;
				}
				groups.add(g);
				lines += g.lines;
				bytes += g.bytes;
				place += g.fileBytes;
			}
			return in.p == directory.length && lines == head[0] && bytes == head[1] ? new MonthFile(file, directory, groups, head) : null;
		}
		catch (IndexOutOfBoundsException e)
		{
			return null;
		}
	}

	public static MonthFile read(Filepath f) throws IOException
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			if (size > Integer.MAX_VALUE - 16)
			{
				throw new IOException(f.getFileName() + " is too large for a month: " + size);
			}
			ByteBuffer b = ByteBuffer.allocate((int) size);
			while (b.hasRemaining())
			{
				if (ch.read(b) < 0)
				{
					throw new EOFException(f.getFileName() + " shrank while it was read");
				}
			}
			return of(b.array());
		}
	}

	/** The file with this content (damaged or newer ones included: ask). */
	public static MonthFile of(byte[] file)
	{
		int end = file.length;
		boolean head = end >= HEAD && magic(file, 0);
		boolean tail = end >= HEAD + TAIL && magic(file, end - 4);
		int first = head ? file[4] : 0;
		int last = tail ? file[end - 5] : 0;
		// both ends must say so: one flipped bit doesn't make a month "newer"
		if (first > VERSION && (first == last || !tail) || last > VERSION && !head)
		{
			return new MonthFile(file, true);
		}
		MonthFile f = by(file, HEAD);
		if (f == null && end >= HEAD + TAIL)
		{
			f = by(file, end - TAIL - new ColumnIn(file, end - TAIL).fixed32());
		}
		if (f != null)
		{
			return f;
		}
		return new MonthFile(file, false);
	}

	private static boolean magic(byte[] file, int at)
	{
		for (int i = 0; i < MAGIC.length; i++)
		{
			if (file[at + i] != MAGIC[i])
			{
				return false;
			}
		}
		return true;
	}

	/** The directory body at a place of the file, or null when it isn't there whole. */
	private static byte[] directory(byte[] file, int at)
	{
		if (at + 8 > file.length)
		{
			return null;
		}
		long size = new ColumnIn(file, at).fixed32();
		if (size == 0 || size > file.length - at - 8)
		{
			return null; // zeros would pass: a size of 0 with a CRC of 0
		}
		int n = (int) size;
		if (crc(file, at + 4, n) != new ColumnIn(file, at + 4 + n).fixed32())
		{
			return null;
		}
		return java.util.Arrays.copyOfRange(file, at + 4, at + 4 + n);
	}

	private static long crc(byte[] b, int from, int len)
	{
		CRC32 c = new CRC32();
		c.update(b, from, len);
		return c.getValue();
	}

	/** Written by a newer build in a format this one doesn't know: nothing of it can be read. */
	public boolean isNewer()
	{
		return newer;
	}

	/** Neither directory is readable: none of its lines can be found. */
	public boolean isDamaged()
	{
		return damaged;
	}

	/** The file ends before its last row group does: what is there of that group is no use. */
	public boolean isCut()
	{
		return groups.stream().anyMatch(g -> g.fileOffset + (long) g.fileBytes > file.length);
	}

	/** Tells two versions of a month's file apart (it covers every group's CRC). */
	public long identity()
	{
		return identity;
	}

	/** Lines, damaged ones included. */
	public long lines()
	{
		return lines;
	}

	/** Bytes of the lines as text: the offset the month's next line gets. */
	public long bytes()
	{
		return bytes;
	}

	/**
	 * Size and CRC-32 of the plain journal whose lines the last seal added: a plain journal that still starts with those
	 * bytes is one a crash kept from being deleted, even when the index is lost. 0 when there was none.
	 */
	public long mergedBytes()
	{
		return mergedBytes;
	}

	public long mergedCrc()
	{
		return mergedCrc;
	}

	/** Bytes of this file. */
	public long size()
	{
		return file.length;
	}

	List<Group> groups()
	{
		return groups;
	}

	private boolean intact(Group g)
	{
		return g.fileBytes > 0 && g.fileOffset + (long) g.fileBytes <= file.length && crc(file, g.fileOffset, g.fileBytes) == g.crc;
	}

	/** Receives the lines of a read, in order. */
	public interface Sink
	{
		/**
		 * @param offset of the line in the month's stream
		 * @param length its bytes there, newline included
		 * @param d      its record, or null: the line is to be decoded from {@code text}
		 * @param text   the line without its newline; null for a record unless the filter asked for the text
		 * @param items  the items the line is filed under, or null: nobody understood the line when the month was closed. The
		 *               caller decodes it and asks {@link RowFilter#wants} itself (a newer build may know more)
		 */
		void line(long offset, int length, JournalLines.Decoded d, byte[] text, int[] items) throws IOException;
	}

	/** Told of each part of the month that can't be read. */
	public interface Damage
	{
		void at(long offset, long lines);
	}

	/** Gives the lines the filter wants to the sink. Damage costs the lines of its row group only. */
	public void read(RowFilter filter, Sink sink, Damage damage) throws IOException
	{
		if (damaged)
		{
			damage.at(-1, 0);
			return;
		}
		Inflater inflater = new Inflater(true);
		try
		{
			for (Group g : groups)
			{
				if (g.offset + g.bytes <= filter.from)
				{
					continue;
				}
				if (intact(g))
				{
					readGroup(g, filter, inflater, sink, damage);
				}
				else
				{
					damage.at(g.offset, g.lines);
				}
			}
		}
		finally
		{
			inflater.end();
		}
	}

	private void readGroup(Group g, RowFilter filter, Inflater inflater, Sink sink, Damage damage) throws IOException
	{
		try
		{
			RowGroup.read(file, g.fileOffset, g.offset, filter, inflater, (offset, length, d, text, items) ->
			{
				try
				{
					sink.line(offset, length, d, text, items);
				}
				catch (RuntimeException e)
				{
					throw new SinkFailed(e);
				}
			}, damage);
		}
		catch (SinkFailed e)
		{
			throw e.failure;
		}
		catch (RuntimeException e)
		{
			// its CRC is right, so it was written like this: nothing to do but tell
			damage.at(g.offset, g.lines);
		}
	}

	/** The sink's own failure, told apart from a group that doesn't decode. */
	private static final class SinkFailed extends RuntimeException
	{
		final RuntimeException failure;

		SinkFailed(RuntimeException failure)
		{
			super(failure);
			this.failure = failure;
		}
	}

	/** Decodes a line being stored; null when it can't be read. */
	public interface LineDecoder
	{
		/** @return the line's record, with the items reads will file it under */
		JournalLines.Decoded decode(long offset, String line);
	}

	/**
	 * Builds a month's file: the groups of an earlier one as they are (late lines never rewrite the month, and a damaged
	 * part stays what it is), then new lines.
	 */
	public static final class Builder
	{
		/** An earlier file's last group is written again with the new lines when it has fewer lines than this. */
		private static final int SMALL_GROUP = RowGroup.ROWS / 2;

		private final LineDecoder decoder;
		private final boolean textOnly;
		private final List<Group> kept = new ArrayList<>();
		private final ColumnOut body = new ColumnOut();
		private final ColumnOut lines = new ColumnOut();
		private long keptBytes;
		private long mergedBytes;
		private long mergedCrc;

		/** @param textOnly keeps every line as text (see {@link RowGroup.Writer}) */
		public Builder(LineDecoder decoder, boolean textOnly)
		{
			this.decoder = decoder;
			this.textOnly = textOnly;
		}

		/** Starts with the groups of an earlier file of the month. Call it first. */
		public Builder keep(MonthFile old) throws IOException
		{
			List<Group> groups = old.groups;
			for (int i = 0; i < groups.size(); i++)
			{
				Group g = groups.get(i);
				if (i == groups.size() - 1 && g.lines < SMALL_GROUP && old.intact(g) && reopen(old, g))
				{
					return this;
				}
				boolean there = g.fileOffset + (long) g.fileBytes <= old.file.length;
				keepGroup(g.lines, g.bytes, there ? g.fileBytes : 0, there ? g.crc : 0);
				if (there)
				{
					body.bytes(old.file, g.fileOffset, g.fileBytes);
				}
			}
			return this;
		}

		/** Takes the group's lines to write them again; false when this build can't give all of them back: it is kept as it is. */
		private boolean reopen(MonthFile old, Group g) throws IOException
		{
			ColumnOut text = new ColumnOut();
			old.read(RowFilter.linesOf(g), (offset, length, d, line, items) ->
			{
				text.bytes(line);
				text.raw('\n');
			}, (offset, n) -> { });
			if (text.size() != g.bytes)
			{
				return false;
			}
			lines.bytes(text.toBytes());
			return true;
		}

		/** Counts bytes of lines that are lost, so the lines after them keep their offsets. */
		public Builder lost(long bytes)
		{
			if (bytes > 0)
			{
				keepGroup(0, bytes, 0, 0);
			}
			return this;
		}

		private void keepGroup(long lineCount, long lineBytes, int fileBytes, long crc)
		{
			kept.add(new Group(lineCount, keptBytes, lineBytes, 0, fileBytes, crc));
			keptBytes += lineBytes;
		}

		/** Adds whole lines: the range must end with a newline. */
		public Builder add(byte[] b, int from, int to)
		{
			if (to > from && b[to - 1] != '\n')
			{
				throw new IllegalArgumentException("lines must end with a newline");
			}
			lines.bytes(b, from, to - from);
			return this;
		}

		/** Tells the file which plain journal it takes in ({@link MonthFile#mergedBytes}). */
		public Builder merges(long plainBytes, long plainCrc)
		{
			mergedBytes = plainBytes;
			mergedCrc = plainCrc;
			return this;
		}

		/** Where the lines this file stores anew start in the month's stream: those before are kept groups. */
		public long newFrom()
		{
			return keptBytes;
		}

		/** The lines stored anew, for checking the file against them. */
		public byte[] newLines()
		{
			return lines.toBytes();
		}

		public byte[] build()
		{
			byte[] b = lines.toBytes();
			List<Group> groups = new ArrayList<>(kept);
			ColumnOut data = new ColumnOut();
			data.bytes(body.toBytes());
			RowGroup.Writer w = new RowGroup.Writer(textOnly);
			int groupStart = 0;
			int start = 0;
			for (int i = 0; i < b.length; i++)
			{
				if (b[i] != '\n')
				{
					continue;
				}
				w.add(b, start, i + 1, decode(b, start, i));
				start = i + 1;
				if (w.rows() == RowGroup.ROWS || start == b.length)
				{
					byte[] bytes = w.finish();
					groups.add(new Group(w.rows(), 0, start - groupStart, 0, bytes.length, crc(bytes, 0, bytes.length)));
					data.bytes(bytes);
					w = new RowGroup.Writer(textOnly);
					groupStart = start;
				}
			}
			return assemble(groups, data);
		}

		private JournalLines.Decoded decode(byte[] b, int from, int to)
		{
			int end = to > from && b[to - 1] == '\r' ? to - 1 : to;
			return end == from ? null : decoder.decode(keptBytes + from, new String(b, from, end - from, StandardCharsets.UTF_8));
		}

		private byte[] assemble(List<Group> groups, ColumnOut data)
		{
			ColumnOut directory = new ColumnOut();
			directory.count(groups.stream().mapToLong(g -> g.lines).sum());
			directory.count(groups.stream().mapToLong(g -> g.bytes).sum());
			directory.count(mergedBytes);
			directory.count(mergedCrc);
			directory.count(groups.size());
			for (Group g : groups)
			{
				directory.count(g.lines);
				directory.count(g.bytes);
				directory.count(g.fileBytes);
				directory.count(g.crc);
			}
			byte[] d = directory.toBytes();
			ColumnOut out = new ColumnOut();
			out.bytes(MAGIC);
			out.raw(VERSION);
			directory(out, d);
			out.bytes(data.toBytes());
			directory(out, d);
			out.fixed32(d.length + 8);
			out.raw(VERSION);
			out.bytes(MAGIC);
			return out.toBytes();
		}

		private static void directory(ColumnOut out, byte[] d)
		{
			out.fixed32(d.length);
			out.bytes(d);
			out.fixed32(crc(d, 0, d.length));
		}
	}
}
