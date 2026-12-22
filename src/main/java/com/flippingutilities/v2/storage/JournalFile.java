package com.flippingutilities.v2.storage;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.io.EOFException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import net.runelite.client.util.Filepath;

/**
 * The line files every writer appends to (account journals, inboxes, {@code profile.jsonl}) and the one torn-tail
 * policy they share. Callers hold whatever guard makes them the only appender; nothing here locks.
 *
 * <p>A crash mid-append leaves a fragment after the last newline. Before the next append it is repaired:
 * <ul>
 * <li>a fragment that is a whole JSON object (the write ended right before its newline) gets its newline: it is a
 * complete record, and cutting it would drop it;</li>
 * <li>anything else is copied whole to {@code <file>.torn-<ms>} (streamed, whatever its size), and only then cut, so
 * nothing is destroyed and no new record is glued onto the fragment.</li>
 * </ul>
 */
final class JournalFile
{
	/** What {@link #repairTail} did. */
	enum Tail
	{
		/** The file ended with a newline (or was empty). */
		CLEAN,
		/** The last line was complete but for its newline, which was added. */
		COMPLETED,
		/** The fragment was saved aside and cut. */
		CUT
	}

	/** A fragment longer than this is never a record line: it is saved and cut without being parsed. */
	static final int MAX_LINE_CHECK = 16 << 20;
	private static final int CHUNK = 1 << 16;

	private JournalFile()
	{
	}

	/** Appends whole lines in one write (the file is created if missing), fsync'd when asked. */
	static void append(Filepath f, byte[] wholeLines, boolean fsync) throws IOException
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.APPEND))
		{
			AtomicFiles.writeFully(ch, ByteBuffer.wrap(wholeLines));
			if (fsync)
			{
				ch.force(false);
			}
		}
	}

	/** Bytes after the last newline (all of them when there is none). */
	static long trailingFragment(FileChannel ch, long size) throws IOException
	{
		long pos = size;
		ByteBuffer b = ByteBuffer.allocate(4096);
		while (pos > 0)
		{
			int n = (int) Math.min(4096, pos);
			b.clear().limit(n);
			readFully(ch, b, pos - n);
			for (int i = n - 1; i >= 0; i--)
			{
				if (b.get(i) == '\n')
				{
					return size - (pos - n + i + 1);
				}
			}
			pos -= n;
		}
		return size;
	}

	/** Size of a line file up to its last newline. */
	static long wholeLinesSize(Filepath f) throws IOException
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			return size - trailingFragment(ch, size);
		}
	}

	/** True when the file exists, isn't empty and doesn't end with a newline (a torn last line). */
	static boolean endsTorn(Filepath f) throws IOException
	{
		if (!f.exists())
		{
			return false;
		}
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			if (size == 0)
			{
				return false;
			}
			ByteBuffer b = ByteBuffer.allocate(1);
			return ch.read(b, size - 1) != 1 || b.get(0) != '\n';
		}
	}

	/**
	 * Where a scan for lines at or past {@code wanted} (a file offset) may start: {@code wanted} when a line starts
	 * there, else {@code floor}.
	 */
	static long lineStartAt(FileChannel ch, long wanted, long floor) throws IOException
	{
		if (wanted <= floor || wanted > ch.size())
		{
			return floor;
		}
		ByteBuffer one = ByteBuffer.allocate(1);
		return ch.read(one, wanted - 1) == 1 && one.get(0) == '\n' ? wanted : floor;
	}

	/**
	 * Repairs a torn last line (see the class doc). The caller must be the only appender (no write in flight, so a
	 * fragment is a crash remnant). The copy of a cut fragment is {@code <file>.torn-<now>} next to the file (a
	 * {@code -<n>} suffix when that name is taken), written in full and fsync'd before the cut.
	 */
	static Tail repairTail(Filepath f, long now) throws IOException
	{
		if (!f.exists())
		{
			return Tail.CLEAN;
		}
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ, StandardOpenOption.WRITE))
		{
			long size = ch.size();
			long frag = trailingFragment(ch, size);
			if (frag == 0)
			{
				return Tail.CLEAN;
			}
			long start = size - frag;
			if (frag <= MAX_LINE_CHECK)
			{
				ByteBuffer b = ByteBuffer.allocate((int) frag);
				readFully(ch, b, start);
				if (isWholeObject(new String(b.array(), StandardCharsets.UTF_8)))
				{
					AtomicFiles.writeFully(ch.position(size), ByteBuffer.wrap(new byte[]{'\n'}));
					ch.force(false);
					return Tail.COMPLETED;
				}
			}
			saveAside(ch, start, size, f, now);
			ch.truncate(start);
			ch.force(true);
			return Tail.CUT;
		}
	}

	/** Copies {@code [from, to)} of the file to a new {@code .torn-} file, streamed, fsync'd. */
	private static void saveAside(FileChannel ch, long from, long to, Filepath f, long now) throws IOException
	{
		Filepath dir = f.getParent();
		String base = f.getFileName() + AccountStore.TORN_SUFFIX + now;
		String name = base;
		for (int n = 1; dir.joinSegment(name).exists(); n++)
		{
			name = base + "-" + n;
		}
		Filepath tmp = dir.joinSegment(name + AtomicFiles.TMP_SUFFIX);
		try (FileChannel out = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING))
		{
			ByteBuffer buf = ByteBuffer.allocate(CHUNK);
			for (long pos = from; pos < to; )
			{
				buf.clear().limit((int) Math.min(CHUNK, to - pos));
				readFully(ch, buf, pos);
				buf.flip();
				pos += buf.remaining();
				AtomicFiles.writeFully(out, buf);
			}
			out.force(true);
		}
		catch (IOException e)
		{
			tmp.deleteIfExists();
			throw e;
		}
		AtomicFiles.replace(tmp, dir.joinSegment(name));
	}

	/**
	 * A complete JSON object: what every line of these files is. A prefix of one never is (its outer brace closes
	 * last), so this tells a line that only lacks its newline from a cut one.
	 */
	@SuppressWarnings("deprecation")
	static boolean isWholeObject(String text)
	{
		String t = text.trim();
		if (!t.startsWith("{") || !t.endsWith("}") || t.indexOf('\n') >= 0)
		{
			return false;
		}
		try
		{
			JsonElement e = new JsonParser().parse(t);
			return e != null && e.isJsonObject();
		}
		catch (JsonParseException | IllegalStateException e)
		{
			return false;
		}
	}

	private static void readFully(FileChannel ch, ByteBuffer b, long pos) throws IOException
	{
		while (b.hasRemaining())
		{
			int n = ch.read(b, pos);
			if (n < 0)
			{
				throw new EOFException("file shrank while reading it");
			}
			pos += n;
		}
	}
}
