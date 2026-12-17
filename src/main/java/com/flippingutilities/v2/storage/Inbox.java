package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.LedgerRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Stream;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * An account's inbox (docs/v2/multi-client.md): facts recorded by the client playing the account, waiting for the
 * profile's writer to journal them. One writer per file, crash safe:
 * <ul>
 * <li>{@code inbox-<n>.jsonl}: append-only segments written only by the holder of the account's player lease. One
 * line per batch ({@code {"r":[<journal line>,…]}}, the journal's own line encoding with its {@code @a}/{@code @i}),
 * one {@code write()}, fsync'd: a batch is in or out as a whole. A crash mid-write leaves a fragment without a newline;
 * readers stop before it and the next player cuts it (saved aside first).</li>
 * <li>{@code inbox.ack}: how far the writer journaled (segment and byte offset), written only by the writer lease
 * holder after the journal append. A crash between the two replays the batch: journaling is idempotent for facts
 * (fills by trade and seq, trades and movements by id: records.md §2).</li>
 * </ul>
 * The player starts a new segment once the current one is fully journaled and past {@link #ROTATE_BYTES}, and deletes
 * the segments the writer has moved past. Ledger thread only (per process).
 */
@Slf4j
public final class Inbox
{
	public static final String PREFIX = "inbox-";
	public static final String SUFFIX = ".jsonl";
	public static final String ACK = "inbox.ack";
	static final long ROTATE_BYTES = 256 * 1024;

	private final AccountStore store;
	private final Filepath dir;
	/** Player side: the segment appended to, once known. */
	private int writeSeg = -1;

	/** A place in the inbox: segment number and byte offset in it (always at a line start). */
	@Value
	public static class Pos
	{
		int seg;
		long off;
	}

	/** A batch read from the inbox and where the next one starts. */
	@Value
	public static class Batch
	{
		List<AccountStore.Append> records;
		Pos end;
	}

	public Inbox(AccountStore store)
	{
		this.store = store;
		this.dir = store.directory();
	}

	static String name(int seg)
	{
		return PREFIX + seg + SUFFIX;
	}

	/** Segment numbers on disk, ascending. */
	TreeSet<Integer> segments() throws IOException
	{
		TreeSet<Integer> out = new TreeSet<>();
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				String n = it.next().getFileName();
				if (n.startsWith(PREFIX) && n.endsWith(SUFFIX))
				{
					try
					{
						out.add(Integer.parseInt(n.substring(PREFIX.length(), n.length() - SUFFIX.length())));
					}
					catch (NumberFormatException ignored)
					{
						// not ours
					}
				}
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ player side

	/**
	 * Appends one batch (all or nothing; fsync'd when the store fsyncs). Player lease holder only. Every record must
	 * pass the journal's validation, so the writer never meets a batch it can't journal.
	 */
	public void append(List<AccountStore.Append> batch) throws IOException
	{
		if (batch.isEmpty())
		{
			return;
		}
		if (!store.holdsPlayer())
		{
			throw new IllegalStateException("the player lease of account " + store.accountHash() + " isn't held");
		}
		StringBuilder sb = new StringBuilder(batch.size() * 200 + 8).append("{\"r\":[");
		validate(batch);
		for (int i = 0; i < batch.size(); i++)
		{
			AccountStore.Append a = batch.get(i);
			LedgerRecord r = a.getRecord();
			String line = JournalLines.encode(r, a.getArrivedAt(), a.getItems());
			if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0)
			{
				throw new IllegalArgumentException("a record line can't contain a newline");
			}
			sb.append(i == 0 ? "" : ",").append(line);
		}
		sb.append("]}\n");
		int seg = writeSegment();
		Filepath f = dir.joinSegment(name(seg));
		if (endsTorn(f))
		{
			// an append of this lease failed part-way (disk full): the retry must not join the fragment
			repairTail(f);
		}
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.APPEND))
		{
			AtomicFiles.writeFully(ch, ByteBuffer.wrap(sb.toString().getBytes(StandardCharsets.UTF_8)));
			if (store.options().isFsync())
			{
				ch.force(false);
			}
		}
	}

	/** What {@link #append} refuses: a record the journal wouldn't take. */
	public static void validate(List<AccountStore.Append> batch)
	{
		for (AccountStore.Append a : batch)
		{
			LedgerRecord r = a.getRecord();
			List<String> problems = com.flippingutilities.v2.model.RecordValidator.problems(r);
			if (!problems.isEmpty())
			{
				throw new IllegalArgumentException("invalid " + r.kind() + " record: " + problems);
			}
		}
	}

	/** The segment to append to: cuts a torn tail first (once per lease), rotates when the writer journaled it all. */
	private int writeSegment() throws IOException
	{
		if (writeSeg < 0)
		{
			TreeSet<Integer> segs = segments();
			if (segs.isEmpty())
			{
				// never reuse a segment number the ack already points into: its offset would skip the new lines
				Pos ack = readAck();
				writeSeg = ack.off > 0 ? ack.seg + 1 : ack.seg;
			}
			else
			{
				writeSeg = segs.last();
				repairTail(dir.joinSegment(name(writeSeg)));
			}
		}
		Filepath f = dir.joinSegment(name(writeSeg));
		long size = f.exists() ? f.size() : 0;
		if (size >= ROTATE_BYTES)
		{
			Pos ack = readAck();
			if (ack.seg > writeSeg || (ack.seg == writeSeg && ack.off >= size))
			{
				// everything up to here is journaled: a new segment, and the old ones go
				writeSeg++;
				for (int s : segments())
				{
					if (s < writeSeg)
					{
						dir.joinSegment(name(s)).deleteIfExists();
					}
				}
			}
		}
		return writeSeg;
	}

	private static boolean endsTorn(Filepath f) throws IOException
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
			ch.read(b, size - 1);
			return b.get(0) != (byte) 10; // newline
		}
	}

	/** The player lease changed hands: the next append looks at the files again. */
	public void forgetWriteSegment()
	{
		writeSeg = -1;
	}

	/** A crash mid-write left a line without its newline: saved aside and cut (player lease holder, no reader past it). */
	private void repairTail(Filepath f) throws IOException
	{
		if (!f.exists())
		{
			return;
		}
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ, StandardOpenOption.WRITE))
		{
			long size = ch.size();
			long frag = trailingFragment(ch, size);
			if (frag == 0)
			{
				return;
			}
			ByteBuffer b = ByteBuffer.allocate((int) Math.min(frag, 1 << 20));
			ch.read(b, size - frag);
			dir.joinSegment(f.getFileName() + AccountStore.TORN_SUFFIX + store.options().now()).write(
				java.util.Arrays.copyOf(b.array(), b.position()));
			ch.truncate(size - frag);
			ch.force(true);
			store.health().count(StorageHealth.Event.TORN_TAIL_REPAIRED);
			log.warn("inbox {} of account {} ended with a torn batch ({} bytes); saved aside and cut", f.getFileName(),
				store.accountHash(), frag);
		}
	}

	private static long trailingFragment(FileChannel ch, long size) throws IOException
	{
		long pos = size;
		ByteBuffer b = ByteBuffer.allocate(4096);
		while (pos > 0)
		{
			int n = (int) Math.min(4096, pos);
			b.clear().limit(n);
			ch.read(b, pos - n);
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

	// ------------------------------------------------------------------ writer side

	/** How far the writer journaled; the first segment on disk when it never did. */
	@SuppressWarnings("deprecation")
	public Pos readAck() throws IOException
	{
		byte[] data = store.readFile(ACK);
		if (data != null)
		{
			try
			{
				JsonObject o = new JsonParser().parse(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
				return new Pos(o.get("seg").getAsInt(), o.get("off").getAsLong());
			}
			catch (RuntimeException e)
			{
				// an unreadable ack replays the inbox from its first segment: idempotent
				log.warn("inbox.ack of account {} is unreadable; replaying the inbox", store.accountHash(), e);
			}
		}
		TreeSet<Integer> segs = segments();
		return new Pos(segs.isEmpty() ? 0 : segs.first(), 0);
	}

	/** Saves how far the writer journaled (writer lease holder). Not fsync'd: a lost ack replays idempotent batches. */
	public void writeAck(Pos p) throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("seg", p.getSeg());
		o.addProperty("off", p.getOff());
		store.writeFile(ACK, o.toString().getBytes(StandardCharsets.UTF_8), false);
	}

	/**
	 * Whether there may be something past {@code from}: usually one stat, no read (the writer checks every account
	 * every tick). The player starts a new segment only once the current one is past {@link #ROTATE_BYTES}.
	 */
	public boolean hasMore(Pos from) throws IOException
	{
		long size;
		try
		{
			size = dir.joinSegment(name(from.getSeg())).size();
		}
		catch (java.nio.file.NoSuchFileException e)
		{
			size = -1;
		}
		if (size > from.getOff())
		{
			return true;
		}
		if (size >= 0 ? size < ROTATE_BYTES : from.getOff() == 0)
		{
			// a segment that isn't full, or none yet: the player's next batch goes there (writeSegment)
			return false;
		}
		return dir.joinSegment(name(from.getSeg() + 1)).exists();
	}

	/**
	 * Whole batches past {@code from}, at most {@code max}, moving on to the next segment at the end of one (the
	 * player only starts a segment once the previous one is complete). A batch that doesn't decode is counted and
	 * skipped: it never journals, but it doesn't block the ones after it.
	 */
	public List<Batch> read(Pos from, int max) throws IOException
	{
		List<Batch> out = new ArrayList<>();
		Pos at = from;
		while (out.size() < max)
		{
			Filepath f = dir.joinSegment(name(at.getSeg()));
			if (f.exists() && f.size() > at.getOff())
			{
				final int seg = at.getSeg();
				long[] end = {at.getOff()};
				try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
				{
					ch.position(at.getOff());
					List<Batch> found = new ArrayList<>();
					int room = max - out.size();
					LineScanner.scan(Channels.newInputStream(ch), at.getOff(), (off, len, text) ->
					{
						if (found.size() >= room)
						{
							return;
						}
						end[0] = off + len;
						List<AccountStore.Append> recs = decodeBatch(text, f.getFileName(), off);
						found.add(new Batch(recs, new Pos(seg, off + len)));
					});
					out.addAll(found);
				}
				if (end[0] == at.getOff())
				{
					return out; // only a fragment (a write in progress)
				}
				at = new Pos(seg, end[0]);
				continue;
			}
			Filepath next = dir.joinSegment(name(at.getSeg() + 1));
			if (!next.exists())
			{
				return out;
			}
			at = new Pos(at.getSeg() + 1, 0);
			if (out.isEmpty() || !out.get(out.size() - 1).getEnd().equals(at))
			{
				// an empty marker batch moves the cursor to the next segment even when nothing is in it yet
				out.add(new Batch(Collections.emptyList(), at));
			}
		}
		return out;
	}

	@SuppressWarnings("deprecation")
	private List<AccountStore.Append> decodeBatch(String text, String file, long off)
	{
		List<AccountStore.Append> recs = new ArrayList<>();
		try
		{
			JsonArray arr = new JsonParser().parse(text).getAsJsonObject().getAsJsonArray("r");
			for (JsonElement e : arr)
			{
				JournalLines.Decoded d = JournalLines.decode(e.toString(), store.options().now());
				recs.add(new AccountStore.Append(d.record, d.arrivedAt, d.items));
			}
			return recs;
		}
		catch (RuntimeException e)
		{
			store.health().count(StorageHealth.Event.MALFORMED_LINE);
			log.warn("inbox {} of account {}: unreadable batch at {} skipped: {}", file, store.accountHash(), off,
				e.getMessage());
			return Collections.emptyList();
		}
	}

	/** Every record past the writer's ack (the player's view of what isn't journaled yet), oldest first. */
	public List<AccountStore.Append> pending() throws IOException
	{
		List<AccountStore.Append> out = new ArrayList<>();
		Pos at = readAck();
		while (true)
		{
			List<Batch> bs = read(at, 1000);
			if (bs.isEmpty())
			{
				return out;
			}
			for (Batch b : bs)
			{
				out.addAll(b.getRecords());
				at = b.getEnd();
			}
		}
	}
}
