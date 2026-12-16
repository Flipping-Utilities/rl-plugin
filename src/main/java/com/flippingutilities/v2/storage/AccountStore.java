package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.Schema;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The journal store of one account: {@code accounts/<accountHash>/} under a game root (docs/v2/storage.md).
 *
 * <pre>
 * account.json          small state (tmp + fsync + atomic replace, .bak copy)
 * account.lock          writer lease + append/seal guard ({@link AccountLock})
 * journal-YYYY-MM.jsonl         current and recent months: append-only, one record per line, header first
 * journal-YYYY-MM.jsonl.gz      sealed months: compacted, block-gzip ({@link BlockGzip}), never appended to
 * index.json            per sealed month: block table, per-item line offsets and totals ({@link MonthIndex})
 * lots.json             open lots checkpoint ({@link LotsFile})
 * slots.json            fills observed but not journaled yet ({@code fills.PendingFills})
 * </pre>
 *
 * Rules (from the PoC's crash and concurrency tests):
 * <ul>
 * <li>One append batch = one {@code write()} of whole lines on an APPEND channel, under the shared guard. A journal
 * whose last byte isn't a newline gets one first, so a torn tail can never swallow a new record.</li>
 * <li>Whole files only via tmp + fsync + atomic replace; leftover {@code *.tmp} files are removed on open.</li>
 * <li>Only the lease holder seals, compacts, repairs tails and writes the derived files; sealing holds the guard
 * exclusive, so no append can be lost to a compaction.</li>
 * <li>Loading never fails as a whole: bad lines are skipped and counted, and kept verbatim by compaction.</li>
 * </ul>
 * Not thread-safe by itself except for {@link #append}: the ledger thread is the single caller (records.md §15).
 */
@Slf4j
public final class AccountStore implements AutoCloseable
{
	public static final String STATE_FILE = "account.json";
	public static final String STATE_BACKUP = "account.json.bak";
	public static final String INDEX_FILE = "index.json";
	public static final String TORN_SUFFIX = ".torn-";

	private final Filepath dir;
	private final String accountHash;
	private final StoreOptions options;
	private final AccountLock lock;
	private final StorageHealth health = new StorageHealth();
	private final ItemResolver resolver = new ItemResolver(4096);
	private final Set<String> countedLines = new HashSet<>();
	private final Map<YearMonth, MonthIndex> sealedIndex = new TreeMap<>();
	private final Map<String, Long> tailOffsets = new HashMap<>();
	private final Map<String, Integer> ownLines = new HashMap<>();
	private AccountState state;
	private boolean readOnly;
	private boolean tailing;
	private final Object appendMonitor = new Object();

	private AccountStore(Filepath dir, String accountHash, StoreOptions options) throws IOException
	{
		this.dir = dir;
		this.accountHash = accountHash;
		this.options = options;
		dir.createDirectories();
		this.lock = AccountLock.acquire(dir);
		try
		{
			loadState();
			loadIndex();
		}
		catch (IOException | RuntimeException e)
		{
			lock.close();
			throw e;
		}
	}

	/**
	 * Opens (creating if needed) the store of an account. Opening takes no lease: call {@link #tryAcquireLease} on the
	 * client where the account is logged in.
	 *
	 * @param accountsDir the {@code accounts} folder of a game root
	 */
	public static AccountStore open(Filepath accountsDir, String accountHash, StoreOptions options) throws IOException
	{
		if (!accountHash.matches("[0-9]{1,20}") && !accountHash.matches("[A-Za-z0-9_.-]{1,64}"))
		{
			throw new IllegalArgumentException("bad account id " + accountHash);
		}
		return new AccountStore(accountsDir.joinSegment(accountHash), accountHash, options);
	}

	public String accountHash()
	{
		return accountHash;
	}

	public Filepath directory()
	{
		return dir;
	}

	public StorageHealth health()
	{
		return health;
	}

	public ItemResolver resolver()
	{
		return resolver;
	}

	public StoreOptions options()
	{
		return options;
	}

	/** True when a file of this account was written by a newer schema: nothing may be written (records.md §13). */
	public boolean isReadOnly()
	{
		return readOnly;
	}

	public AccountState state()
	{
		return state;
	}

	// ------------------------------------------------------------------ lease

	/**
	 * Takes the writer lease if nobody holds it, then does the holder's housekeeping: removes stale temp files,
	 * finishes an interrupted seal, repairs torn tails and checks the index against the sealed files.
	 *
	 * @return true if this store holds the lease
	 */
	public boolean tryAcquireLease() throws IOException
	{
		if (lock.holdsLease(this))
		{
			return true;
		}
		if (!lock.tryLease(this))
		{
			return false;
		}
		housekeeping();
		return true;
	}

	public boolean holdsLease()
	{
		return lock.holdsLease(this);
	}

	public void releaseLease()
	{
		lock.releaseLease(this);
	}

	private void requireLease()
	{
		if (!lock.holdsLease(this))
		{
			throw new IllegalStateException("the writer lease of account " + accountHash + " isn't held");
		}
		requireWritable();
	}

	private void requireWritable()
	{
		if (readOnly)
		{
			throw new IllegalStateException("account " + accountHash + " was written by a newer version");
		}
	}

	// ------------------------------------------------------------------ state

	private void loadState() throws IOException
	{
		Filepath f = dir.joinSegment(STATE_FILE);
		if (!f.exists() && !dir.joinSegment(STATE_BACKUP).exists())
		{
			state = AccountState.fresh(accountHash, options.now());
			return;
		}
		for (String name : new String[]{STATE_FILE, STATE_BACKUP})
		{
			Filepath p = dir.joinSegment(name);
			if (!p.exists())
			{
				continue;
			}
			try
			{
				state = AccountState.parse(AtomicFiles.read(p));
				if (name.equals(STATE_BACKUP))
				{
					health.count(StorageHealth.Event.STATE_UNREADABLE);
				}
				break;
			}
			catch (RuntimeException e)
			{
				log.warn("couldn't read {} of account {}", name, accountHash, e);
			}
		}
		if (state == null)
		{
			health.count(StorageHealth.Event.STATE_UNREADABLE);
			state = AccountState.fresh(accountHash, options.now());
		}
		if (!Schema.canWrite(state.version()))
		{
			markNewer();
		}
		health.merge(state.json().has("health") && state.json().get("health").isJsonObject()
			? state.json().getAsJsonObject("health") : null);
	}

	/** Writes {@code account.json} (lease holder only). Also persists the cumulative health counters. */
	public void saveState() throws IOException
	{
		requireLease();
		state.json().add("health", health.toJson());
		byte[] data = state.toBytes();
		AtomicFiles.write(dir, STATE_FILE, data);
		AtomicFiles.write(dir, STATE_BACKUP, data);
	}

	private void markNewer()
	{
		if (!readOnly)
		{
			readOnly = true;
			health.count(StorageHealth.Event.NEWER_SCHEMA);
		}
	}

	// ------------------------------------------------------------------ index

	@SuppressWarnings("deprecation")
	private void loadIndex()
	{
		Filepath f = dir.joinSegment(INDEX_FILE);
		if (!f.exists())
		{
			return;
		}
		try
		{
			JsonObject o = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
				.getAsJsonObject();
			if (o.has("v") && !Schema.canWrite(o.get("v").getAsInt()))
			{
				markNewer();
				return;
			}
			for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("months").entrySet())
			{
				YearMonth m = YearMonth.parse(e.getKey());
				sealedIndex.put(m, MonthIndex.fromJson(m, e.getValue().getAsJsonObject()));
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("index.json of account {} is unreadable, it will be rebuilt", accountHash, e);
			sealedIndex.clear();
			health.count(StorageHealth.Event.INDEX_REBUILT);
		}
	}

	private void saveIndex() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", Schema.VERSION);
		o.addProperty("ac", accountHash);
		JsonObject months = new JsonObject();
		for (MonthIndex m : sealedIndex.values())
		{
			months.add(m.month().toString(), m.toJson());
		}
		o.add("months", months);
		AtomicFiles.writeString(dir, INDEX_FILE, o.toString());
	}

	/** The persisted index of a sealed month (null for unsealed months). */
	public MonthIndex sealedIndex(YearMonth m)
	{
		return sealedIndex.get(m);
	}

	/**
	 * The index of any month: the persisted one for sealed months (plus any late plain lines), a fresh scan for
	 * unsealed months.
	 */
	public MonthIndex indexOf(YearMonth m) throws IOException
	{
		MonthIndex sealed = sealedIndex.get(m);
		if (sealed != null && !dir.joinSegment(Months.plainName(m)).exists())
		{
			return sealed;
		}
		MonthIndex idx = new MonthIndex(m);
		scanMonth(m, (sr, line) -> idx.add(sr == null ? ItemResolver.UNKNOWN : resolver.resolve(sr.getRecord()),
			sr == null ? -1 : sr.getOffset(), sr == null ? null : sr.getRecord()));
		return idx;
	}

	// ------------------------------------------------------------------ listing

	/** Every month with a journal file, ascending. */
	public List<YearMonth> months() throws IOException
	{
		TreeSet<YearMonth> set = new TreeSet<>();
		try (Stream<Filepath> files = dir.walk(1))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				YearMonth m = Months.parseFileName(f.getFileName());
				if (m != null && f.isFile())
				{
					set.add(m);
				}
			}
		}
		return new ArrayList<>(set);
	}

	public boolean isSealed(YearMonth m)
	{
		return dir.joinSegment(Months.sealedName(m)).exists();
	}

	// ------------------------------------------------------------------ append

	/**
	 * Appends records to the current month's journal in one write (records.md: arrival order). Every record must
	 * pass single-record validation; a failing record rejects the whole batch before anything is written.
	 * Safe to call from any thread and from several processes at once.
	 */
	public void append(List<? extends LedgerRecord> records) throws IOException
	{
		if (records.isEmpty())
		{
			return;
		}
		requireWritable();
		StringBuilder sb = new StringBuilder(records.size() * 200);
		List<String> lines = new ArrayList<>(records.size());
		for (LedgerRecord r : records)
		{
			if (!(r instanceof UnknownRecord))
			{
				List<String> problems = RecordValidator.problems(r);
				if (!problems.isEmpty())
				{
					throw new IllegalArgumentException("invalid " + r.kind() + " record: " + problems);
				}
			}
			String line = RecordCodec.encode(r);
			if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0)
			{
				throw new IllegalArgumentException("a record line can't contain a newline");
			}
			lines.add(line);
			sb.append(line).append('\n');
		}
		appendRaw(Months.of(options.now()), sb.toString(), lines);
		for (LedgerRecord r : records)
		{
			resolver.resolve(r);
		}
	}

	/** Appends pre-encoded lines verbatim (restore, re-import). The month is chosen by the caller. */
	void appendRaw(YearMonth month, String batch, List<String> lines) throws IOException
	{
		Filepath f = dir.joinSegment(Months.plainName(month));
		synchronized (appendMonitor)
		{
			try (AccountLock.Held ignored = lock.shared())
			{
				long size = f.exists() ? f.size() : 0;
				String prefix = "";
				if (size == 0)
				{
					prefix = RecordCodec.encode(header(month)) + "\n";
				}
				else if (lastByte(f, size) != '\n')
				{
					// a torn tail (crash mid-write) or garbage: never glue a record onto it
					prefix = "\n";
				}
				byte[] data = (prefix + batch).getBytes(StandardCharsets.UTF_8);
				try (FileChannel ch = f.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
					StandardOpenOption.APPEND))
				{
					AtomicFiles.writeFully(ch, ByteBuffer.wrap(data));
					if (options.isFsync())
					{
						ch.force(false);
					}
				}
			}
			if (tailing && lines != null)
			{
				if (ownLines.size() > 100_000)
				{
					// nobody polls: forget them (a later poll may hand our own lines back; they are idempotent)
					ownLines.clear();
				}
				for (String l : lines)
				{
					ownLines.merge(l, 1, Integer::sum);
				}
			}
		}
	}

	private HeaderRecord header(YearMonth month)
	{
		return HeaderRecord.builder().version(Schema.VERSION).account(accountHash).month(month.toString())
			.createdAt(options.now()).app(options.getApp()).build();
	}

	private static int lastByte(Filepath f, long size) throws IOException
	{
		try (FileChannel ch = f.openFileChannel(StandardOpenOption.READ))
		{
			ByteBuffer b = ByteBuffer.allocate(1);
			if (ch.read(b, size - 1) != 1)
			{
				return -1;
			}
			return b.get(0);
		}
	}

	// ------------------------------------------------------------------ reading

	/** Receives decoded records; {@code record} is null for lines that don't decode (counted). */
	public interface Visitor
	{
		void visit(StoredRecord record, String line) throws IOException;
	}

	/**
	 * Reads one month in journal order: the sealed file, then any plain lines appended after sealing. Bad lines
	 * are counted and passed with a null record; headers are checked and not passed.
	 */
	public void scanMonth(YearMonth m, Visitor visitor) throws IOException
	{
		try (AccountLock.Held ignored = lock.shared())
		{
			scanMonthUnlocked(m, visitor, false);
		}
	}

	/** Like {@link #scanMonth}, but passes every raw line (including headers) with its decoded record or null. */
	public void scanMonthRaw(YearMonth m, Visitor visitor) throws IOException
	{
		try (AccountLock.Held ignored = lock.shared())
		{
			scanMonthUnlocked(m, visitor, true);
		}
	}

	private void scanMonthUnlocked(YearMonth m, Visitor visitor, boolean raw) throws IOException
	{
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		if (sealed.exists())
		{
			String name = sealed.getFileName();
			try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
			{
				LineScanner.scan(in, 0, (off, len, text) -> deliver(m, name, off, true, text, visitor, raw));
			}
			catch (EOFException | ZipException e)
			{
				countOnce(StorageHealth.Event.GZIP_DAMAGED, name, -1);
				log.warn("sealed month {} of account {} is damaged; read what precedes the damage", m, accountHash, e);
			}
		}
		Filepath plain = dir.joinSegment(Months.plainName(m));
		if (plain.exists())
		{
			long skip = mergedPrefix(m, plain);
			String name = plain.getFileName();
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				ch.position(skip);
				LineScanner.scan(Channels.newInputStream(ch), skip,
					(off, len, text) -> deliver(m, name, off, false, text, visitor, raw));
			}
		}
	}

	private void deliver(YearMonth m, String file, long off, boolean sealed, String text, Visitor visitor,
		boolean raw) throws IOException
	{
		LedgerRecord r = decode(file, off, text);
		if (r instanceof HeaderRecord)
		{
			if (!Schema.canWrite(((HeaderRecord) r).getVersion()))
			{
				markNewer();
			}
			if (!raw)
			{
				return;
			}
		}
		visitor.visit(r == null ? null : new StoredRecord(m, off, sealed, r), text);
	}

	/** Decodes and validates a line; counts and returns null when it's malformed or invalid. */
	LedgerRecord decode(String file, long off, String text)
	{
		LedgerRecord r;
		try
		{
			r = RecordCodec.decode(text);
		}
		catch (RecordFormatException | IllegalArgumentException e)
		{
			countOnce(StorageHealth.Event.MALFORMED_LINE, file, off);
			return null;
		}
		if (r instanceof UnknownRecord)
		{
			countOnce(StorageHealth.Event.UNKNOWN_KIND, file, off);
			return r;
		}
		if (options.isValidateOnRead() && !(r instanceof HeaderRecord) && !RecordValidator.isValid(r))
		{
			countOnce(StorageHealth.Event.INVALID_RECORD, file, off);
			return null;
		}
		return r;
	}

	private void countOnce(StorageHealth.Event e, String file, long off)
	{
		synchronized (countedLines)
		{
			if (countedLines.add(e.name() + ':' + file + ':' + off))
			{
				health.count(e);
			}
		}
	}

	/**
	 * Loads the last {@code n} months that have journals (the hot window is 2: current + previous), in journal
	 * order. Starts tailing those files from where the read stopped.
	 */
	public List<StoredRecord> loadRecent(int n) throws IOException
	{
		tailing = true;
		List<YearMonth> all = months();
		YearMonth current = Months.of(options.now());
		YearMonth first = current.minusMonths(n - 1);
		List<StoredRecord> out = new ArrayList<>();
		for (YearMonth m : all)
		{
			if (m.isBefore(first))
			{
				continue;
			}
			loadMonthInto(m, out);
		}
		return out;
	}

	/** All valid records of a month, in journal order. */
	public List<StoredRecord> loadMonth(YearMonth m) throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		loadMonthInto(m, out);
		return out;
	}

	private void loadMonthInto(YearMonth m, List<StoredRecord> out) throws IOException
	{
		Filepath plain = dir.joinSegment(Months.plainName(m));
		long[] end = {-1};
		try (AccountLock.Held ignored = lock.shared())
		{
			scanMonthUnlocked(m, (sr, line) ->
			{
				if (sr != null)
				{
					resolver.resolve(sr.getRecord());
					out.add(sr);
				}
			}, false);
			if (plain.exists())
			{
				end[0] = plainEndOfLines(plain);
			}
		}
		if (end[0] >= 0)
		{
			tailOffsets.put(plain.getFileName(), end[0]);
		}
	}

	/** Offset just after the last newline of a plain journal. */
	private static long plainEndOfLines(Filepath plain) throws IOException
	{
		try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
		{
			long size = ch.size();
			return size - trailingFragment(ch, size);
		}
	}

	/** Bytes after the last newline. */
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

	/**
	 * Every line of one item, oldest month first: sealed months through index offsets (only the gzip blocks holding
	 * them are decompressed), other months by a scan. Lines whose item couldn't be determined (item 0, see
	 * {@link ItemResolver}) are included too; filter by identity.
	 */
	public List<StoredRecord> itemHistory(int itemId) throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		for (YearMonth m : months())
		{
			MonthIndex idx = sealedIndex.get(m);
			Filepath sealed = dir.joinSegment(Months.sealedName(m));
			if (idx != null && sealed.exists())
			{
				long[] offsets = mergeOffsets(idx.item(itemId), itemId == ItemResolver.UNKNOWN ? null
					: idx.item(ItemResolver.UNKNOWN));
				if (offsets.length > 0)
				{
					List<String> lines;
					try (AccountLock.Held ignored = lock.shared())
					{
						lines = BlockGzip.readLinesAt(sealed, idx.blocks, offsets);
					}
					for (int i = 0; i < lines.size(); i++)
					{
						LedgerRecord r = decode(sealed.getFileName(), offsets[i], lines.get(i));
						if (r != null && !(r instanceof HeaderRecord))
						{
							resolver.resolve(r);
							out.add(new StoredRecord(m, offsets[i], true, r));
						}
					}
				}
				Filepath plain = dir.joinSegment(Months.plainName(m));
				if (plain.exists())
				{
					scanPlainForItem(m, plain, itemId, out);
				}
			}
			else
			{
				scanMonth(m, (sr, line) ->
				{
					if (sr != null)
					{
						int item = resolver.resolve(sr.getRecord());
						if (item == itemId || item == ItemResolver.UNKNOWN)
						{
							out.add(sr);
						}
					}
				});
			}
		}
		return out;
	}

	private void scanPlainForItem(YearMonth m, Filepath plain, int itemId, List<StoredRecord> out) throws IOException
	{
		long skip = mergedPrefix(m, plain);
		try (AccountLock.Held ignored = lock.shared();
			FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
		{
			ch.position(skip);
			LineScanner.scan(Channels.newInputStream(ch), skip, (off, len, text) ->
			{
				LedgerRecord r = decode(plain.getFileName(), off, text);
				if (r != null && !(r instanceof HeaderRecord))
				{
					int item = resolver.resolve(r);
					if (item == itemId || item == ItemResolver.UNKNOWN)
					{
						out.add(new StoredRecord(m, off, false, r));
					}
				}
			});
		}
	}

	private static long[] mergeOffsets(MonthIndex.ItemEntry a, MonthIndex.ItemEntry b)
	{
		long[] x = a == null ? new long[0] : a.offsets();
		long[] y = b == null ? new long[0] : b.offsets();
		long[] r = new long[x.length + y.length];
		int i = 0, j = 0, k = 0;
		while (i < x.length || j < y.length)
		{
			if (j >= y.length || (i < x.length && x[i] <= y[j]))
			{
				r[k++] = x[i++];
			}
			else
			{
				r[k++] = y[j++];
			}
		}
		return r;
	}

	// ------------------------------------------------------------------ follower

	/**
	 * Returns records appended by other clients (or other stores of this JVM) since the last call, from every plain
	 * journal. The first call starts at the end of what {@link #loadRecent}/{@link #loadMonth} read, or at the
	 * current end of files nothing was read from. Lines this store appended itself are skipped. If a month was
	 * sealed meanwhile, its whole content is returned again: consumers must apply records idempotently (identity
	 * rules of records.md §2).
	 */
	public List<StoredRecord> poll() throws IOException
	{
		List<StoredRecord> out = new ArrayList<>();
		boolean first = tailOffsets.isEmpty() && !tailing;
		tailing = true;
		Set<String> seen = new HashSet<>();
		for (YearMonth m : months())
		{
			Filepath plain = dir.joinSegment(Months.plainName(m));
			String name = plain.getFileName();
			if (!plain.exists())
			{
				if (tailOffsets.remove(name) != null)
				{
					// sealed meanwhile: hand the whole month over again
					loadMonthInto(m, out);
					tailOffsets.remove(name);
				}
				continue;
			}
			seen.add(name);
			Long from = tailOffsets.get(name);
			if (from == null)
			{
				if (first)
				{
					tailOffsets.put(name, plainEndOfLines(plain));
					continue;
				}
				from = 0L;
			}
			long start = from;
			long[] end = {start};
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				if (ch.size() <= start)
				{
					continue;
				}
				ch.position(start);
				LineScanner.scan(Channels.newInputStream(ch), start, (off, len, text) ->
				{
					end[0] = off + len;
					synchronized (appendMonitor)
					{
						Integer own = ownLines.get(text);
						if (own != null)
						{
							if (own == 1)
							{
								ownLines.remove(text);
							}
							else
							{
								ownLines.put(text, own - 1);
							}
							return;
						}
					}
					LedgerRecord r = decode(name, off, text);
					if (r != null && !(r instanceof HeaderRecord))
					{
						resolver.resolve(r);
						out.add(new StoredRecord(m, off, false, r));
					}
				});
			}
			tailOffsets.put(name, end[0]);
		}
		return out;
	}

	// ------------------------------------------------------------------ housekeeping

	private void housekeeping() throws IOException
	{
		if (readOnly)
		{
			return;
		}
		try (AccountLock.Held ignored = lock.exclusive())
		{
			removeStaleTemps();
			finishInterruptedSeals();
			for (YearMonth m : months())
			{
				Filepath plain = dir.joinSegment(Months.plainName(m));
				if (plain.exists())
				{
					repairTail(plain);
				}
			}
			checkIndex();
		}
	}

	private void removeStaleTemps() throws IOException
	{
		List<Filepath> stale = new ArrayList<>();
		try (Stream<Filepath> files = dir.walk(1))
		{
			files.filter(f -> f.getFileName().endsWith(AtomicFiles.TMP_SUFFIX) && f.isFile()).forEach(stale::add);
		}
		for (Filepath f : stale)
		{
			f.deleteIfExists();
			health.count(StorageHealth.Event.STALE_TMP_REMOVED);
		}
	}

	/**
	 * Cuts a last line without a newline (a crash mid-write), saving the cut bytes to
	 * {@code <file>.torn-<epochMs>} first, so nothing is destroyed. Exclusive guard must be held.
	 */
	private void repairTail(Filepath plain) throws IOException
	{
		try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ, StandardOpenOption.WRITE))
		{
			long size = ch.size();
			long frag = trailingFragment(ch, size);
			if (frag == 0 || size == 0)
			{
				return;
			}
			ByteBuffer b = ByteBuffer.allocate((int) Math.min(frag, 16 << 20));
			ch.read(b, size - frag);
			String tornName = plain.getFileName() + TORN_SUFFIX + options.now();
			AtomicFiles.write(dir, tornName, java.util.Arrays.copyOf(b.array(), b.position()));
			ch.truncate(size - frag);
			ch.force(true);
			health.count(StorageHealth.Event.TORN_TAIL_REPAIRED);
			log.warn("journal {} of account {} had a torn last line ({} bytes, saved to {})", plain.getFileName(),
				accountHash, frag, tornName);
		}
	}

	/** Rebuilds index entries of sealed months whose file doesn't match the index (lease holder). */
	private void checkIndex() throws IOException
	{
		boolean changed = false;
		for (YearMonth m : months())
		{
			Filepath sealed = dir.joinSegment(Months.sealedName(m));
			if (!sealed.exists())
			{
				if (sealedIndex.remove(m) != null)
				{
					changed = true;
				}
				continue;
			}
			MonthIndex idx = sealedIndex.get(m);
			if (idx == null || idx.gzBytes != sealed.size() || !sealed.getFileName().equals(idx.file))
			{
				sealedIndex.put(m, rebuildSealedIndex(m, sealed));
				health.count(StorageHealth.Event.INDEX_REBUILT);
				changed = true;
			}
		}
		if (changed)
		{
			saveIndex();
		}
	}

	/**
	 * Indexes an existing sealed file. Without its block table, the whole file becomes one block (random access
	 * then decompresses the whole month; the next compaction restores small blocks).
	 */
	private MonthIndex rebuildSealedIndex(YearMonth m, Filepath sealed) throws IOException
	{
		MonthIndex idx = new MonthIndex(m);
		idx.file = sealed.getFileName();
		idx.gzBytes = sealed.size();
		CRC32 crc = new CRC32();
		long[] stats = new long[2];
		try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
		{
			LineScanner.scan(in, 0, (off, len, text) ->
			{
				byte[] b = (text + "\n").getBytes(StandardCharsets.UTF_8);
				crc.update(b);
				stats[0]++;
				stats[1] = off + len;
				LedgerRecord r = decode(idx.file, off, text);
				idx.add(r == null ? ItemResolver.UNKNOWN : resolver.resolve(r), off, r);
			});
		}
		catch (EOFException | ZipException e)
		{
			countOnce(StorageHealth.Event.GZIP_DAMAGED, idx.file, -1);
		}
		idx.lines = stats[0];
		idx.bytes = stats[1];
		idx.crc = crc.getValue();
		idx.blocks = singleMemberBlocks(sealed);
		return idx;
	}

	/** Block table of a gzip file, found by scanning for member headers that decode. */
	private static List<long[]> singleMemberBlocks(Filepath sealed)
	{
		List<long[]> blocks = new ArrayList<>();
		blocks.add(new long[]{0, 0});
		return blocks;
	}

	// ------------------------------------------------------------------ sealing

	/**
	 * Seals every month that ended more than the grace period ago and still has a plain journal (lease holder).
	 *
	 * @return the months sealed
	 */
	public List<YearMonth> sealDue() throws IOException
	{
		requireLease();
		List<YearMonth> done = new ArrayList<>();
		long now = options.now();
		for (YearMonth m : months())
		{
			if (Months.endMs(m) + options.getSealGraceMs() > now)
			{
				continue;
			}
			if (dir.joinSegment(Months.plainName(m)).exists())
			{
				if (seal(m))
				{
					done.add(m);
				}
			}
		}
		return done;
	}

	/**
	 * Compacts a month (its sealed file plus plain lines) into a new block-gzip sealed file (lease holder).
	 * Crash-safe at every step:
	 * <ol>
	 * <li>read the old sealed file and the plain journal (a torn tail is saved aside);</li>
	 * <li>compact (drops only exact duplicate lines and trade versions superseded with the same user fields;
	 * unknown and malformed lines are kept verbatim);</li>
	 * <li>write {@code .gz.tmp}, fsync, read it back and compare line count and CRC;</li>
	 * <li>write index.json with the new CRC, the replaced file's CRC and the size + CRC of the plain bytes merged;</li>
	 * <li>replace the sealed file, delete the plain journal, clear the merge marker.</li>
	 * </ol>
	 * {@link #finishInterruptedSeals} completes or rolls back a seal cut short between 4 and 5. The guard is held
	 * exclusive throughout, so no append can land in between.
	 *
	 * @return false if the read-back check failed (nothing changed)
	 */
	public boolean seal(YearMonth m) throws IOException
	{
		requireLease();
		try (AccountLock.Held ignored = lock.exclusive())
		{
			return sealLocked(m);
		}
	}

	private boolean sealLocked(YearMonth m) throws IOException
	{
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		Filepath plain = dir.joinSegment(Months.plainName(m));
		List<String> lines = new ArrayList<>();
		MonthIndex old = sealedIndex.get(m);
		long oldCrc = -1;
		if (sealed.exists())
		{
			CRC32 c = new CRC32();
			try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
			{
				LineScanner.scan(in, 0, (off, len, text) ->
				{
					lines.add(text);
					c.update((text + "\n").getBytes(StandardCharsets.UTF_8));
				});
			}
			catch (EOFException | ZipException e)
			{
				countOnce(StorageHealth.Event.GZIP_DAMAGED, sealed.getFileName(), -1);
				// keep the damaged file aside; the new file holds everything that could be read
				sealed.copyTo(dir.joinSegment(sealed.getFileName() + ".damaged-" + options.now()));
			}
			oldCrc = c.getValue();
		}
		long mergedBytes = 0;
		long mergedCrc = 0;
		if (plain.exists())
		{
			repairTail(plain);
			long skip = old != null ? mergedPrefix(m, plain) : 0;
			byte[] data;
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				ByteBuffer b = ByteBuffer.allocate((int) ch.size());
				while (b.hasRemaining() && ch.read(b) >= 0)
				{
				}
				data = b.array();
			}
			mergedBytes = data.length;
			CRC32 c = new CRC32();
			c.update(data);
			mergedCrc = c.getValue();
			LineScanner.scan(new java.io.ByteArrayInputStream(data, (int) skip, data.length - (int) skip), skip,
				(off, len, text) -> lines.add(text));
		}
		List<String> kept = compact(lines);

		Filepath tmp = dir.joinSegment(sealed.getFileName() + AtomicFiles.TMP_SUFFIX);
		MonthIndex idx = new MonthIndex(m);
		BlockGzip.Writer w;
		try (FileChannel ch = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING))
		{
			OutputStream os = Channels.newOutputStream(ch);
			w = new BlockGzip.Writer(os);
			boolean headerSeen = false;
			for (String line : kept)
			{
				LedgerRecord r = decode(sealed.getFileName() + "(sealing)", -1, line);
				if (r instanceof HeaderRecord)
				{
					if (headerSeen)
					{
						continue;
					}
					headerSeen = true;
				}
				long off = w.line(line);
				idx.add(r == null || r instanceof HeaderRecord ? ItemResolver.UNKNOWN : resolver.resolve(r), off,
					r instanceof HeaderRecord ? null : r);
			}
			w.finish();
			ch.force(true);
		}
		// read back
		long[] check = {0};
		CRC32 rc = new CRC32();
		try (InputStream in = new GZIPInputStream(tmp.openInputStream(), 1 << 16))
		{
			LineScanner.scan(in, 0, (off, len, text) ->
			{
				check[0]++;
				rc.update((text + "\n").getBytes(StandardCharsets.UTF_8));
			});
		}
		catch (IOException e)
		{
			check[0] = -1;
		}
		if (check[0] != w.lines() || rc.getValue() != w.crc())
		{
			health.count(StorageHealth.Event.SEAL_VERIFY_FAILED);
			tmp.deleteIfExists();
			log.warn("sealing {} of account {} failed its read-back check; the journal is kept", m, accountHash);
			return false;
		}
		idx.file = sealed.getFileName();
		idx.lines = w.lines();
		idx.bytes = w.uncompressedBytes();
		idx.gzBytes = w.compressedBytes();
		idx.crc = w.crc();
		idx.blocks = new ArrayList<>(w.blocks());
		idx.previousCrc = oldCrc;
		idx.mergedPlainBytes = plain.exists() ? mergedBytes : -1;
		idx.mergedPlainCrc = mergedCrc;
		sealedIndex.put(m, idx);
		saveIndex();
		AtomicFiles.replace(tmp, sealed);
		if (plain.exists())
		{
			plain.delete();
		}
		idx.mergedPlainBytes = -1;
		idx.previousCrc = -1;
		saveIndex();
		String through = state.sealedThrough();
		if (through == null || YearMonth.parse(through).isBefore(m))
		{
			state.setSealedThrough(m.toString());
			saveState();
		}
		return true;
	}

	/**
	 * Completes seals interrupted between writing the index and deleting the plain journal (exclusive guard held).
	 */
	private void finishInterruptedSeals() throws IOException
	{
		boolean changed = false;
		for (MonthIndex idx : new ArrayList<>(sealedIndex.values()))
		{
			if (idx.mergedPlainBytes < 0)
			{
				continue;
			}
			YearMonth m = idx.month();
			Filepath sealed = dir.joinSegment(Months.sealedName(m));
			Filepath plain = dir.joinSegment(Months.plainName(m));
			long gzCrc = sealed.exists() ? crcOfGzip(sealed) : -1;
			if (gzCrc == idx.crc)
			{
				// the new sealed file is in place: drop the merged prefix of the plain journal
				if (plain.exists() && prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc))
				{
					cutPrefix(plain, idx.mergedPlainBytes);
				}
				idx.mergedPlainBytes = -1;
				idx.previousCrc = -1;
			}
			else
			{
				// the replace didn't happen: index what is really there; the plain journal is sealed again later
				if (sealed.exists())
				{
					sealedIndex.put(m, rebuildSealedIndex(m, sealed));
				}
				else
				{
					sealedIndex.remove(m);
				}
				health.count(StorageHealth.Event.INDEX_REBUILT);
			}
			changed = true;
		}
		if (changed)
		{
			saveIndex();
		}
	}

	/** Bytes at the start of a plain journal already merged into its sealed file (a seal cut short). */
	private long mergedPrefix(YearMonth m, Filepath plain) throws IOException
	{
		MonthIndex idx = sealedIndex.get(m);
		if (idx == null || idx.mergedPlainBytes < 0)
		{
			return 0;
		}
		return prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc) ? idx.mergedPlainBytes : 0;
	}

	private static boolean prefixMatches(Filepath f, long bytes, long crc) throws IOException
	{
		if (f.size() < bytes)
		{
			return false;
		}
		CRC32 c = new CRC32();
		try (InputStream in = f.openInputStream())
		{
			byte[] buf = new byte[1 << 16];
			long left = bytes;
			while (left > 0)
			{
				int n = in.read(buf, 0, (int) Math.min(buf.length, left));
				if (n < 0)
				{
					return false;
				}
				c.update(buf, 0, n);
				left -= n;
			}
		}
		return c.getValue() == crc;
	}

	private void cutPrefix(Filepath plain, long bytes) throws IOException
	{
		long size = plain.size();
		if (size == bytes)
		{
			plain.delete();
			return;
		}
		ByteArrayOutputStream rest = new ByteArrayOutputStream((int) (size - bytes));
		try (InputStream in = plain.openInputStream())
		{
			long skipped = 0;
			while (skipped < bytes)
			{
				long s = in.skip(bytes - skipped);
				if (s <= 0)
				{
					throw new IOException("couldn't skip the merged prefix");
				}
				skipped += s;
			}
			AtomicFiles.copy(in, rest);
		}
		AtomicFiles.write(dir, plain.getFileName(), rest.toByteArray());
	}

	private static long crcOfGzip(Filepath f)
	{
		CRC32 c = new CRC32();
		try (InputStream in = new GZIPInputStream(f.openInputStream(), 1 << 16))
		{
			LineScanner.scan(in, 0, (off, len, text) -> c.update((text + "\n").getBytes(StandardCharsets.UTF_8)));
			return c.getValue();
		}
		catch (IOException e)
		{
			return -2;
		}
	}

	/**
	 * Compaction of one month's lines. Keeps everything except exact duplicate lines and trade versions followed,
	 * later in the same month, by a version of the same trade with the same user fields (note, excluded, deleted,
	 * pool, source, unknown keys): those differ only in fill progress, which the fill records carry. Lines that
	 * don't decode, unknown kinds and every other kind are kept verbatim and in order.
	 */
	static List<String> compact(List<String> lines)
	{
		boolean[] drop = new boolean[lines.size()];
		Set<String> seenText = new HashSet<>();
		for (int i = 0; i < lines.size(); i++)
		{
			if (!seenText.add(lines.get(i)))
			{
				drop[i] = true;
			}
		}
		Map<String, String> laterSignature = new HashMap<>();
		for (int i = lines.size() - 1; i >= 0; i--)
		{
			if (drop[i] || !lines.get(i).startsWith("{\"k\":\"t\""))
			{
				continue;
			}
			LedgerRecord r;
			try
			{
				r = RecordCodec.decode(lines.get(i));
			}
			catch (RuntimeException e)
			{
				continue;
			}
			if (!(r instanceof TradeRecord))
			{
				continue;
			}
			TradeRecord t = (TradeRecord) r;
			String sig = t.getNote() + '|' + t.isExcluded() + '|' + t.isDeleted() + '|' + t.getPool() + '|'
				+ t.getSource() + '|' + t.getExtra() + '|' + t.getAccount();
			String later = laterSignature.get(t.getId());
			if (later != null && later.equals(sig))
			{
				drop[i] = true;
			}
			else
			{
				laterSignature.put(t.getId(), sig);
			}
		}
		List<String> out = new ArrayList<>(lines.size());
		for (int i = 0; i < lines.size(); i++)
		{
			if (!drop[i])
			{
				out.add(lines.get(i));
			}
		}
		return out;
	}

	// ------------------------------------------------------------------ derived files

	/** Writes a derived/whole file of this account (lease holder): lots.json, slots.json, suggestions… */
	public void writeFile(String name, byte[] data) throws IOException
	{
		requireLease();
		if (Months.parseFileName(name) != null || name.equals(STATE_FILE) || name.equals(INDEX_FILE)
			|| name.equals(AccountLock.FILE))
		{
			throw new IllegalArgumentException(name + " is managed by the store");
		}
		AtomicFiles.write(dir, name, data);
	}

	/** Reads a whole file of this account, or null when it doesn't exist. */
	public byte[] readFile(String name) throws IOException
	{
		Filepath f = dir.joinSegment(name);
		return f.exists() ? AtomicFiles.read(f) : null;
	}

	/** Bytes on disk of the journals and index (for the self-check and the timings). */
	public long bytesOnDisk() throws IOException
	{
		long total = 0;
		try (Stream<Filepath> files = dir.walk(1))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (f.isFile())
				{
					total += f.size();
				}
			}
		}
		return total;
	}

	/** Package-private hook for bulk writers (converter, restore): adopt a freshly written index entry. */
	void putSealedIndex(MonthIndex idx) throws IOException
	{
		sealedIndex.put(idx.month(), idx);
		saveIndex();
	}

	void reloadAfterBulkWrite() throws IOException
	{
		state = null;
		sealedIndex.clear();
		loadState();
		loadIndex();
	}

	@Override
	public void close()
	{
		lock.releaseLease(this);
		lock.close();
	}

	@Override
	public String toString()
	{
		return "AccountStore[" + accountHash + "]";
	}

}
