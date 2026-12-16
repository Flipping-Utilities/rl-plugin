package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.Schema;
import com.flippingutilities.v2.model.UnknownRecord;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Builds a whole account folder off to the side ({@code accounts/<hash>.building-<ms>/}) and swaps it in at the end,
 * for bulk writers: the v1 converter and backup restore. Records are bucketed by arrival month into staging files
 * (bounded memory: one month at a time is sorted), then each month is written as a sealed block-gzip file (months
 * before {@code sealBefore}) or a plain journal, with index.json and account.json. A crash leaves only the side
 * folder, which is ignored and can be deleted; the live account is untouched until the final rename.
 */
@Slf4j
public final class JournalBuilder implements AutoCloseable
{
	private final Filepath accountsDir;
	private final String accountHash;
	private final StoreOptions options;
	private final Filepath staging;
	private final Map<YearMonth, BufferedWriter> writers = new TreeMap<>();
	private final boolean writeHeaders;
	private final AccountLock buildLock;
	private long seq;
	private long invalid;
	private boolean finished;
	private boolean mirrorAtEnd = true;

	/**
	 * @param writeHeaders add a header line per month (false when the added lines already contain them: restore)
	 */
	public JournalBuilder(Filepath accountsDir, String accountHash, StoreOptions options, boolean writeHeaders)
		throws IOException
	{
		this.accountsDir = accountsDir;
		this.accountHash = accountHash;
		this.options = options;
		this.writeHeaders = writeHeaders;
		accountsDir.createDirectories();
		this.buildLock = AccountLock.acquire(accountsDir, accountHash + ".build.lock");
		if (!buildLock.tryLease(this))
		{
			buildLock.close();
			throw new IOException("another client is building account " + accountHash);
		}
		this.staging = accountsDir.joinSegment(accountHash + ".building-" + options.now());
		staging.createDirectories();
	}

	/** Adds a record arriving at {@code arrivedAt}; months are sorted by arrival, then by insertion order. */
	public void add(LedgerRecord r, long arrivedAt, int[] items) throws IOException
	{
		if (!(r instanceof UnknownRecord) && !RecordValidator.isValid(r))
		{
			throw new IllegalArgumentException("invalid " + r.kind() + " record: " + RecordValidator.problems(r));
		}
		addLine(Months.of(arrivedAt), arrivedAt, JournalLines.encode(r, arrivedAt, items));
	}

	/** Adds a raw line to a month, sorted by {@code sortKey} then insertion order (restore passes 0: file order). */
	/**
	 * Whether {@link #finish} records the end of what was built as the linked v1 file's mirror point (true: the
	 * converter, whose lines all came from that file). A restore turns it off: the backup's state is kept as is.
	 */
	public void setMirrorAtEnd(boolean mirrorAtEnd)
	{
		this.mirrorAtEnd = mirrorAtEnd;
	}

	public void addLine(YearMonth month, long sortKey, String line) throws IOException
	{
		if (line.indexOf('\n') >= 0)
		{
			throw new IllegalArgumentException("a line can't contain a newline");
		}
		BufferedWriter w = writers.get(month);
		if (w == null)
		{
			w = staging.joinSegment("staging-" + month + ".txt").openBufferedWriter(StandardOpenOption.CREATE,
				StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
			writers.put(month, w);
		}
		w.write(Long.toString(sortKey));
		w.write('\t');
		w.write(Long.toString(seq++));
		w.write('\t');
		w.write(line);
		w.write('\n');
	}

	/** Result of {@link #finish}. */
	public static final class Result
	{
		public int months;
		public int sealedMonths;
		public long lines;
		public long plainBytes;
		public long sealedBytes;
		public long uncompressedBytes;
		public long invalidLines;
		/** Position just past the last line written (the start of whatever is appended next). */
		public long endPosition;
	}

	/**
	 * Writes the journals, index.json and account.json, then moves the folder to {@code accounts/<hash>}. The target
	 * must not hold journals (a fresh, empty store folder is replaced).
	 *
	 * @param sealBefore months before this one are written sealed
	 */
	public Result finish(AccountState state, YearMonth sealBefore) throws IOException
	{
		return finish(state, sealBefore, null);
	}

	/** Runs just before the built folder is swapped in, after everything is written (a restore moves the old one aside). */
	public interface BeforeSwap
	{
		void run() throws IOException;
	}

	/**
	 * {@link #finish(AccountState, YearMonth)} with a step run once the staging folder is complete, right before the
	 * swap.
	 */
	public Result finish(AccountState state, YearMonth sealBefore, BeforeSwap beforeSwap) throws IOException
	{
		for (BufferedWriter w : writers.values())
		{
			w.close();
		}
		Result res = new Result();
		Map<YearMonth, MonthIndex> index = new TreeMap<>();
		for (YearMonth m : writers.keySet())
		{
			Filepath st = staging.joinSegment("staging-" + m + ".txt");
			List<String[]> rows = new ArrayList<>();
			try (BufferedReader r = st.openBufferedReader())
			{
				String l;
				while ((l = r.readLine()) != null)
				{
					int a = l.indexOf('\t');
					int b = l.indexOf('\t', a + 1);
					rows.add(new String[]{l.substring(0, a), l.substring(a + 1, b), l.substring(b + 1)});
				}
			}
			rows.sort((x, y) ->
			{
				int c = Long.compare(Long.parseLong(x[0]), Long.parseLong(y[0]));
				return c != 0 ? c : Long.compare(Long.parseLong(x[1]), Long.parseLong(y[1]));
			});
			ByteArrayOutputStream stream = new ByteArrayOutputStream(rows.size() * 200 + 256);
			if (writeHeaders)
			{
				HeaderRecord h = HeaderRecord.builder().version(Schema.VERSION).account(accountHash)
					.month(m.toString()).createdAt(options.now()).app(options.getApp()).build();
				stream.write((JournalLines.encode(h, options.now(), null) + "\n").getBytes(StandardCharsets.UTF_8));
			}
			for (String[] row : rows)
			{
				stream.write((row[2] + "\n").getBytes(StandardCharsets.UTF_8));
			}
			byte[] bytes = stream.toByteArray();
			rows = null;
			res.months++;
			res.uncompressedBytes += bytes.length;
			res.endPosition = JournalLines.position(m, bytes.length);
			MonthIndex idx = new MonthIndex(m);
			long[] lines = {0};
			LineScanner.scan(new ByteArrayInputStream(bytes), 0, (off, len, text) ->
			{
				lines[0]++;
				LedgerRecord rec = null;
				int[] items = new int[0];
				try
				{
					JournalLines.Decoded d = JournalLines.decode(text, Months.startMs(m));
					rec = d.record; // a header counts nowhere (not as an unreadable line either)
					items = d.items;
				}
				catch (RecordFormatException | IllegalArgumentException e)
				{
					invalid++;
				}
				idx.add(items, off, rec);
			});
			res.lines += lines[0];
			if (m.isBefore(sealBefore))
			{
				Filepath out = staging.joinSegment(Months.sealedName(m));
				BlockGzip.Writer w;
				try (FileChannel ch = out.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
					StandardOpenOption.TRUNCATE_EXISTING))
				{
					w = new BlockGzip.Writer(Channels.newOutputStream(ch));
					w.raw(bytes, 0, bytes.length);
					w.finish();
					ch.force(true);
				}
				idx.file = out.getFileName();
				idx.lines = w.lines();
				idx.bytes = w.uncompressedBytes();
				idx.gzBytes = w.compressedBytes();
				idx.crc = w.crc();
				idx.blocks = new ArrayList<>(w.blocks());
				index.put(m, idx);
				res.sealedMonths++;
				res.sealedBytes += w.compressedBytes();
			}
			else
			{
				Filepath out = staging.joinSegment(Months.plainName(m));
				try (FileChannel ch = out.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
					StandardOpenOption.TRUNCATE_EXISTING))
				{
					AtomicFiles.writeFully(ch, java.nio.ByteBuffer.wrap(bytes));
					ch.force(true);
				}
				res.plainBytes += bytes.length;
			}
			st.delete();
		}
		res.invalidLines = invalid;
		com.google.gson.JsonObject io = new com.google.gson.JsonObject();
		io.addProperty("v", Schema.VERSION);
		io.addProperty("ac", accountHash);
		com.google.gson.JsonObject months = new com.google.gson.JsonObject();
		YearMonth lastSealed = null;
		for (MonthIndex idx : index.values())
		{
			months.add(idx.month().toString(), idx.toJson());
			lastSealed = idx.month();
		}
		io.add("months", months);
		AtomicFiles.writeString(staging, AccountStore.INDEX_FILE, io.toString());
		if (lastSealed != null)
		{
			state.setSealedThrough(lastSealed.toString());
		}
		if (mirrorAtEnd && state.v1() != null)
		{
			// everything built here came from the linked v1 file: dual-write starts after it
			state.v1().addProperty("mirroredPos", res.endPosition);
			state.v1().remove("mirrored"); // V1Sync rebuilds its per-month cursor from this point
		}
		// every file of the folder is written with this schema (records.md §13): an older build then opens it read-only
		state.json().addProperty("v", Schema.VERSION);
		byte[] st = state.toBytes();
		AtomicFiles.write(staging, AccountStore.STATE_FILE, st);
		AtomicFiles.write(staging, AccountStore.STATE_BACKUP, st);
		if (beforeSwap != null)
		{
			beforeSwap.run();
		}
		swapIn();
		finished = true;
		return res;
	}

	private void swapIn() throws IOException
	{
		Filepath target = accountsDir.joinSegment(accountHash);
		if (target.exists())
		{
			try (Stream<Filepath> files = target.walk(1))
			{
				Iterator<Filepath> it = files.iterator();
				while (it.hasNext())
				{
					Filepath f = it.next();
					if (!f.equals(target) && (Months.parseFileName(f.getFileName()) != null || f.isDirectory()))
					{
						throw new IOException("account " + accountHash + " already has a journal; import into it instead");
					}
				}
			}
			// only state/lock files of a fresh store: keep them aside rather than deleting
			Filepath aside = accountsDir.joinSegment(accountHash + ".replaced-" + options.now());
			Dirs.move(target, aside);
		}
		// retried: on Windows a file of the fresh folder held open for a moment (antivirus) refuses the rename
		Dirs.move(staging, target, StandardCopyOption.ATOMIC_MOVE);
	}

	/** Lines that didn't decode while indexing (always 0 for the converter). */
	public long invalidLines()
	{
		return invalid;
	}

	@Override
	public void close()
	{
		for (BufferedWriter w : writers.values())
		{
			try
			{
				w.close();
			}
			catch (IOException e)
			{
				log.debug("couldn't close a staging file", e);
			}
		}
		if (!finished)
		{
			try
			{
				staging.deleteRecursively();
			}
			catch (IOException e)
			{
				log.warn("couldn't remove the unfinished build folder {}", staging, e);
			}
		}
		buildLock.releaseLease(this);
		buildLock.close();
	}
}
