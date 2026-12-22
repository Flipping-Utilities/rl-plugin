package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordFormatException;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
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
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The journal store of one account: {@code accounts/<accountHash>/} under a game root (docs/v2/storage.md).
 *
 * <pre>
 * account.json          small state (tmp + fsync + atomic replace, .bak copy)
 * account.lock          writer lease + append/seal guard ({@link AccountLock})
 * journal-YYYY-MM.jsonl         arrival months still open: append-only, one record per line, header first
 * journal-YYYY-MM.jsonl.gz      sealed months: the same bytes, block-gzip ({@link BlockGzip}), never appended to
 * index.json            per sealed month: block table, per-item and choice line offsets, totals ({@link MonthIndex})
 * lots.json, slots.json…        whole files written by their owners through {@link #writeFile}
 * </pre>
 *
 * Rules (from the PoC's crash and concurrency tests):
 * <ul>
 * <li>One append batch = one {@code write()} of whole lines on an APPEND channel, under the guard held exclusive,
 * so every batch gets an exact position. A torn last line (crash mid-write) is saved aside and cut first, so it can
 * never swallow a new record.</li>
 * <li>Whole files only via tmp + fsync + atomic replace; leftover {@code *.tmp} files are removed on open.</li>
 * <li>Sealing keeps every byte (positions stay valid) and holds the guard exclusive, so no append is ever lost to it.
 * Only the lease holder seals and writes derived files.</li>
 * <li>Loading never fails as a whole: bad lines are skipped and counted, and kept verbatim.</li>
 * </ul>
 * Threading contract: one caller at a time, the ledger thread (records.md §15). What is safe beyond that:
 * <ul>
 * <li>across processes and across stores of one folder: appends, seals and tail repairs, through the guard;</li>
 * <li>inside one store: {@link #appendBatch} and {@link #seal} from several threads at once (they hold the guard
 * exclusive; {@code ConcurrencyTest}).</li>
 * </ul>
 * Nothing else is: the reads, {@link #poll}, the state and whole-file methods share unsynchronized caches (the month
 * index, follow positions, the plain-month index) and refresh them outside the guard ({@code followIndex} at the
 * start of a read), so two of them on different threads at once, or one of them next to an append, can corrupt the
 * caches. Handing the store from one thread to another between calls is fine (tests do).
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
	/** Bounded: lines carry their items; the resolver only places old lines without them (see ItemResolver). */
	private final ItemResolver resolver = new ItemResolver(4096, 1 << 16);
	private final Set<String> countedLines = new HashSet<>();
	private final Map<YearMonth, MonthIndex> sealedIndex = new TreeMap<>();
	/** Per month, the stream offset up to which lines were delivered (stable across seals, unlike file offsets). */
	private final Map<YearMonth, Long> tailPos = new HashMap<>();
	private final Set<Long> ownPositions = new HashSet<>();
	/**
	 * Other sections of index.json (the engine's per-month totals), kept as their JSON text: a parsed tree of a large
	 * account's totals is several MB of nodes held for nothing between two saves.
	 */
	private Map<String, String> indexExtra = new java.util.LinkedHashMap<>();
	private AccountState state;
	private volatile boolean readOnly;
	private volatile boolean tailing;
	/** {@link #dropUnreplacedSeals} changed the in-memory index; the lease holder saves it. */
	private boolean unsavedIndexFix;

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
		catch (RuntimeException e)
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
		if (!accountHash.matches("[A-Za-z0-9_.-]{1,64}"))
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
		refreshIfChanged();
		monthFilesChanged();
		try
		{
			housekeeping();
		}
		finally
		{
			monthFilesChanged();
		}
		if (!readOnly && state.version() < options.getSchema())
		{
			// stamp the schema before this build appends anything an older build would misread (recheck m2)
			saveState();
		}
		return true;
	}

	/**
	 * Size and mtime of account.json / index.json when they were last read (to notice another writer). A stat, not a
	 * read: followers check it on every poll. Every write is a whole-file replace, so two versions only look the same
	 * when they have the same size and were written within one mtime tick; the mtime is kept at the file system's
	 * full precision (100 ns on NTFS, 1 ns on ext4/APFS), not in ms. A generation counter inside the files would need a
	 * read per check, so there is none.
	 */
	private long[] stateStamp = new long[2];
	private long[] indexStamp = new long[2];

	private long[] stamp(String name)
	{
		Filepath f = dir.joinSegment(name);
		try
		{
			return f.exists() ? new long[]{f.size(), f.getLastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS)}
				: new long[2];
		}
		catch (IOException e)
		{
			return new long[]{-1, -1};
		}
	}

	/**
	 * The lease was just taken: if another client wrote account.json or index.json since this store read them (it
	 * held the lease meanwhile), they are read again, so this holder never writes stale state over newer state (the
	 * migration confirmation, the v1 mirror cursor, the last logout time; storage review #7). Health counters of this
	 * session are kept.
	 */
	private void refreshIfChanged()
	{
		if (!java.util.Arrays.equals(stateStamp, stamp(STATE_FILE)))
		{
			loadState(false);
		}
		if (!java.util.Arrays.equals(indexStamp, stamp(INDEX_FILE)))
		{
			loadIndex();
			tailPos.clear();
			synchronized (plainIdx)
			{
				plainIdx.clear();
			}
		}
	}

	public boolean holdsLease()
	{
		return lock.holdsLease(this);
	}

	/**
	 * A follower (another client holds the lease): reads account.json again when the writer changed it since this
	 * store read it (migration state, v1 cursor, confirmation). Health counters of this session are kept.
	 *
	 * @return whether it was read again
	 */
	public boolean refreshState()
	{
		if (lock.holdsLease(this) || java.util.Arrays.equals(stateStamp, stamp(STATE_FILE)))
		{
			return false;
		}
		loadState(false);
		return true;
	}

	/**
	 * The runtime follows this account (another client writes it, or this one let it go): helpers that take the lease
	 * quietly when it is free (the engine saving derived state) must not, or a client that just let the account go
	 * would take it straight back (review B1).
	 */
	private volatile boolean following;

	public void setFollowing(boolean following)
	{
		this.following = following;
	}

	public boolean isFollowing()
	{
		return following;
	}

	public void releaseLease()
	{
		lock.releaseLease(this);
	}

	/**
	 * Takes the player lease (the client where the account is logged in: GE offers, {@code slots.json},
	 * {@code session.json}, the inbox). Independent of the writer lease.
	 */
	public boolean tryAcquirePlayer() throws IOException
	{
		return lock.tryPlayer(this);
	}

	public boolean holdsPlayer()
	{
		return lock.holdsPlayer(this);
	}

	/** True when no client holds this account's player lease (nobody records it in 2.0 right now). */
	public boolean playerFree()
	{
		return lock.playerFree();
	}

	public void releasePlayer()
	{
		lock.releasePlayer(this);
	}

	/** Test hook: this store's leases go without saving anything, as when its process is killed. */
	public void crashForTest()
	{
		lock.dropForTest(this);
	}

	/**
	 * Writes a whole file the player lease holder owns ({@code slots.json}, {@code session.json}): tmp + atomic
	 * replace, fsync'd when {@code durable}.
	 */
	public void writePlayerFile(String name, byte[] data, boolean durable) throws IOException
	{
		if (!lock.holdsPlayer(this))
		{
			throw new IllegalStateException("the player lease of account " + accountHash + " isn't held");
		}
		requireWritable();
		if (Months.parseFileName(name) != null || name.equals(STATE_FILE) || name.equals(STATE_BACKUP)
			|| name.equals(INDEX_FILE) || name.equals(AccountLock.FILE))
		{
			throw new IllegalArgumentException(name + " is managed by the store");
		}
		AtomicFiles.write(dir, name, data, durable && options.isFsync());
	}

	/**
	 * A store that doesn't hold the writer lease reads index.json again when the writer changed it (a seal): stream
	 * offsets of a month's plain journal start where the writer's latest seal ended, and a stale index put them where
	 * an older one did (a follower read mid-line, an appender returned wrong positions or read a deleted plain file:
	 * the flaky {@code ConcurrencyTest}). Call it under the guard, so no seal runs between the check and the read.
	 * Positions already followed are stream offsets and stay valid.
	 */
	private void followIndex()
	{
		if (lock.holdsLease(this))
		{
			return;
		}
		long[] now = stamp(INDEX_FILE);
		if (!java.util.Arrays.equals(indexStamp, now))
		{
			loadIndex();
			synchronized (plainIdx)
			{
				plainIdx.clear();
			}
			monthFilesChanged();
		}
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

	private void loadState()
	{
		loadState(true);
	}

	private void loadState(boolean mergeHealth)
	{
		stateStamp = stamp(STATE_FILE);
		state = null;
		Filepath f = dir.joinSegment(STATE_FILE);
		if (!f.exists() && !dir.joinSegment(STATE_BACKUP).exists())
		{
			state = AccountState.fresh(accountHash, options.now(), options.getSchema());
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
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't read {} of account {}", name, accountHash, e);
				keepUnreadable(p);
			}
		}
		if (state == null)
		{
			health.count(StorageHealth.Event.STATE_UNREADABLE);
			state = AccountState.fresh(accountHash, options.now(), options.getSchema());
		}
		if (!options.canWrite(state.version()))
		{
			markNewer();
		}
		if (mergeHealth)
		{
			health.merge(state.json().has("health") && state.json().get("health").isJsonObject()
				? state.json().getAsJsonObject("health") : null);
		}
	}

	/** Writes {@code account.json} (lease holder only). Also persists the cumulative health counters. */
	public void saveState() throws IOException
	{
		requireLease();
		state.json().add("health", health.toJson());
		// this build writes its own schema's records into the account from now on: an older build must open it
		// read-only rather than drop keys it doesn't know (records.md §13, review recheck m2)
		state.json().addProperty("v", options.getSchema());
		byte[] data = state.toBytes();
		rotateBackup(data);
		AtomicFiles.write(dir, STATE_FILE, data);
		stateStamp = stamp(STATE_FILE);
	}

	/**
	 * Keeps the version being replaced as {@code account.json.bak}, so the fallback really is the previous state (a
	 * copy of the new bytes, as before, failed the same way the new file would). Copied, not moved: account.json is
	 * whole at every moment. Only a current file that parses is kept, and an unchanged save keeps the older backup.
	 */
	private void rotateBackup(byte[] next) throws IOException
	{
		Filepath current = dir.joinSegment(STATE_FILE);
		byte[] prev = current.exists() ? AtomicFiles.read(current) : null;
		if (prev == null)
		{
			if (!dir.joinSegment(STATE_BACKUP).exists())
			{
				// the first save: a backup from the start, as every build had one
				AtomicFiles.write(dir, STATE_BACKUP, next);
			}
			return;
		}
		if (java.util.Arrays.equals(prev, next))
		{
			return;
		}
		try
		{
			AccountState.parse(prev);
		}
		catch (RuntimeException e)
		{
			return; // an unreadable current file never replaces a good backup (loadState kept a copy of it)
		}
		AtomicFiles.write(dir, STATE_BACKUP, prev);
	}

	/**
	 * Copies an unreadable state file aside before anything can overwrite it ({@code <name>.unreadable-<crc>}: one copy
	 * per distinct content, however often the store is opened).
	 */
	private void keepUnreadable(Filepath p)
	{
		try
		{
			byte[] data = AtomicFiles.read(p);
			CRC32 c = new CRC32();
			c.update(data);
			Filepath copy = dir.joinSegment(p.getFileName() + ".unreadable-" + Long.toHexString(c.getValue()));
			if (!copy.exists())
			{
				AtomicFiles.write(dir, copy.getFileName(), data);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't keep a copy of unreadable {} of account {}", p.getFileName(), accountHash, e);
		}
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
		indexStamp = stamp(INDEX_FILE);
		sealedIndex.clear();
		indexExtra = new java.util.LinkedHashMap<>();
		Filepath f = dir.joinSegment(INDEX_FILE);
		if (!f.exists())
		{
			return;
		}
		try
		{
			JsonObject o = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
				.getAsJsonObject();
			if (o.has("v") && !options.canWrite(o.get("v").getAsInt()))
			{
				markNewer();
				return;
			}
			for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("months").entrySet())
			{
				YearMonth m = YearMonth.parse(e.getKey());
				sealedIndex.put(m, MonthIndex.fromJson(m, e.getValue().getAsJsonObject()));
			}
			for (Map.Entry<String, JsonElement> e : o.entrySet())
			{
				if (!e.getKey().equals("v") && !e.getKey().equals("ac") && !e.getKey().equals("months"))
				{
					indexExtra.put(e.getKey(), e.getValue().toString());
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("index.json of account {} is unreadable, it will be rebuilt", accountHash, e);
			sealedIndex.clear();
			indexExtra = new java.util.LinkedHashMap<>();
			health.count(StorageHealth.Event.INDEX_REBUILT);
		}
		dropUnreplacedSeals();
	}

	/**
	 * A seal that crashed after saving its index but before replacing the sealed file leaves an entry describing a file
	 * that isn't there: every reader replaces it in memory with what is really on disk (the lease holder saves the fix),
	 * so the plain lines it would have merged stay visible.
	 */
	private void dropUnreplacedSeals()
	{
		for (MonthIndex idx : new ArrayList<>(sealedIndex.values()))
		{
			if (idx.mergedPlainBytes < 0)
			{
				continue;
			}
			YearMonth m = idx.month();
			Filepath sealed = dir.joinSegment(Months.sealedName(m));
			if (sealed.exists() && crcOfGzip(sealed) == idx.crc)
			{
				continue; // replaced: only the plain prefix is left to cut (mergedPrefix skips it meanwhile)
			}
			try
			{
				if (sealed.exists())
				{
					sealedIndex.put(m, rebuildSealedIndex(m, sealed).compact());
				}
				else
				{
					sealedIndex.remove(m);
				}
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't re-index month {} of account {}", m, accountHash, e);
				sealedIndex.remove(m);
			}
			unsavedIndexFix = true;
			health.count(StorageHealth.Event.INDEX_REBUILT);
		}
	}

	private void saveIndex() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", options.getSchema());
		o.addProperty("ac", accountHash);
		JsonObject months = new JsonObject();
		for (MonthIndex m : sealedIndex.values())
		{
			months.add(m.month().toString(), m.toJson());
		}
		o.add("months", months);
		StringBuilder sb = new StringBuilder(o.toString());
		sb.setLength(sb.length() - 1); // the closing brace: the extra sections follow as they are
		for (Map.Entry<String, String> e : indexExtra.entrySet())
		{
			sb.append(',').append(new com.google.gson.JsonPrimitive(e.getKey())).append(':').append(e.getValue());
		}
		sb.append('}');
		AtomicFiles.writeString(dir, INDEX_FILE, sb.toString());
		indexStamp = stamp(INDEX_FILE);
	}

	/**
	 * A section of index.json besides the storage part, parsed from its saved text, or null. Older builds kept the
	 * engine's per-month totals there ("totals", now {@code totals.json}): index.json was rewritten on every engine
	 * flush. Sections are kept as they are when the index is written, unless removed.
	 */
	@SuppressWarnings("deprecation")
	public JsonElement indexExtra(String key)
	{
		String raw = indexExtra.get(key);
		return raw == null ? null : new JsonParser().parse(raw);
	}

	/** Drops a section of index.json at its next write (a seal); index.json isn't rewritten for it. */
	public void removeIndexExtra(String key)
	{
		indexExtra.remove(key);
	}

	/** The persisted index of a sealed month (null for unsealed months). */
	public MonthIndex sealedIndex(YearMonth m)
	{
		return sealedIndex.get(m);
	}

	/** The index of any month: persisted for sealed months without late lines, else built by a scan. */
	public MonthIndex indexOf(YearMonth m) throws IOException
	{
		MonthIndex sealed = sealedIndex.get(m);
		if (sealed != null && !dir.joinSegment(Months.plainName(m)).exists())
		{
			return sealed;
		}
		MonthIndex idx = new MonthIndex(m);
		scanMonth(m, e -> idx.add(e.getItems(), e.offset(), e.getRecord()));
		return idx;
	}

	// ------------------------------------------------------------------ listing

	/**
	 * The journal files as last listed. Listing the folder and checking each month's files took ~7 ms plus a stat per
	 * month on every item load (W3: a large part of the ledger thread's time per trade on a 41-month account), so the
	 * lease holder keeps the listing: nobody else seals or cuts its months, it forgets the listing whenever it creates
	 * or removes a journal file itself, and another client's append can only create the current month's file, which is
	 * checked on each use. Followers list every time.
	 */
	private static final class MonthFiles
	{
		final List<YearMonth> months;
		final java.util.Set<YearMonth> sealed;
		final java.util.Set<YearMonth> plain;

		MonthFiles(List<YearMonth> months, java.util.Set<YearMonth> sealed, java.util.Set<YearMonth> plain)
		{
			this.months = java.util.Collections.unmodifiableList(months);
			this.sealed = sealed;
			this.plain = plain;
		}
	}

	private volatile MonthFiles monthFiles;

	/** Forgets the journal file listing (after creating or removing a journal file). */
	private void monthFilesChanged()
	{
		monthFiles = null;
	}

	private MonthFiles monthFiles() throws IOException
	{
		MonthFiles c = monthFiles;
		if (c != null)
		{
			YearMonth current = Months.of(options.now());
			if (c.plain.contains(current) || !dir.joinSegment(Months.plainName(current)).exists())
			{
				return c;
			}
			// another client appended the first line of a new month
		}
		TreeSet<YearMonth> set = new TreeSet<>();
		java.util.Set<YearMonth> sealed = new java.util.HashSet<>();
		java.util.Set<YearMonth> plain = new java.util.HashSet<>();
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String name = f.getFileName();
				YearMonth m = Months.parseFileName(name);
				if (m != null && f.isFile())
				{
					set.add(m);
					(name.endsWith(Months.SEALED_SUFFIX) ? sealed : plain).add(m);
				}
			}
		}
		c = new MonthFiles(new ArrayList<>(set), sealed, plain);
		// followers keep it too: poll() lists again, and a changed index.json (a seal) forgets it
		monthFiles = c;
		return c;
	}

	/** Every month with a journal file, ascending. */
	public List<YearMonth> months() throws IOException
	{
		return new ArrayList<>(monthFiles().months);
	}

	public boolean isSealed(YearMonth m)
	{
		try
		{
			return monthFiles().sealed.contains(m);
		}
		catch (IOException e)
		{
			return dir.joinSegment(Months.sealedName(m)).exists();
		}
	}

	/** Whether the month has a plain journal file (lines appended since its seal, or not sealed yet). */
	private boolean hasPlain(YearMonth m) throws IOException
	{
		return monthFiles().plain.contains(m);
	}

	/**
	 * The end of a month's line stream (its sealed bytes, then the plain journal's whole lines past the part already
	 * sealed): the offset its next line gets, the same across a seal. 0 for a month without a file. Cursors that must
	 * not skip a line appended to an older month keep one of these per month (positions are month-major, not in
	 * arrival order).
	 */
	public long monthEnd(YearMonth m) throws IOException
	{
		try (AccountLock.Held ignored = lock.shared())
		{
			followIndex();
			Filepath plain = dir.joinSegment(Months.plainName(m));
			if (plain.exists())
			{
				return streamBase(m, plain) + wholeLinesSize(plain);
			}
			Filepath sealed = dir.joinSegment(Months.sealedName(m));
			if (!sealed.exists())
			{
				return 0;
			}
			MonthIndex idx = sealedIndex.get(m);
			if (idx == null)
			{
				idx = rebuildSealedIndex(m, sealed);
				sealedIndex.put(m, idx);
			}
			return idx.bytes;
		}
	}

	public boolean hasJournal() throws IOException
	{
		return !months().isEmpty();
	}

	// ------------------------------------------------------------------ append

	/** A record to append with its arrival time and items (null items = derive from the record). */
	@Value
	public static class Append
	{
		LedgerRecord record;
		long arrivedAt;
		int[] items;
		/** A line pulled from osrs.cloud (sync v2): marked so it is never pushed back. */
		boolean remote;

		public Append(LedgerRecord record, long arrivedAt, int[] items)
		{
			this(record, arrivedAt, items, false);
		}

		public Append(LedgerRecord record, long arrivedAt, int[] items, boolean remote)
		{
			this.record = record;
			this.arrivedAt = arrivedAt;
			this.items = items;
			this.remote = remote;
		}
	}

	/**
	 * Where {@link #append} sends facts when the runtime runs an engine over this store (W3): the fill coalescer,
	 * v1 re-import and recovery write through it, so the engine applies (matches) what they journal instead of
	 * finding it only at the next open. The appender journals the records itself (normally {@code LedgerEngine.append},
	 * which ends in {@link #appendBatch}) and returns every line it wrote.
	 */
	public interface Appender
	{
		List<JournalEntry> append(List<? extends LedgerRecord> records) throws IOException;
	}

	private volatile Appender appender;

	/** Null restores plain appends. */
	public void setAppender(Appender appender)
	{
		this.appender = appender;
	}

	/** Appends records arriving now (items derived from the records), through the {@link Appender} when set. */
	public List<JournalEntry> append(List<? extends LedgerRecord> records) throws IOException
	{
		Appender a = appender;
		if (a != null)
		{
			return a.append(records);
		}
		long now = options.now();
		List<Append> batch = new ArrayList<>(records.size());
		for (LedgerRecord r : records)
		{
			batch.add(new Append(r, now, null));
		}
		return appendBatch(batch);
	}

	/**
	 * Appends one batch to the journal of the arrival month of its first record, as one write (arrival order).
	 * Every record must pass single-record validation; a failing record rejects the whole batch before anything is
	 * written. Returns the entries with their positions.
	 */
	public List<JournalEntry> appendBatch(List<Append> batch) throws IOException
	{
		if (batch.isEmpty())
		{
			return new ArrayList<>();
		}
		requireWritable();
		List<String> lines = new ArrayList<>(batch.size());
		for (Append a : batch)
		{
			LedgerRecord r = a.getRecord();
			if (!(r instanceof UnknownRecord))
			{
				List<String> problems = RecordValidator.problems(r);
				if (!problems.isEmpty())
				{
					throw new IllegalArgumentException("invalid " + r.kind() + " record: " + problems);
				}
			}
			String line = JournalLines.encode(r, a.getArrivedAt(), a.getItems(), a.isRemote());
			if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0)
			{
				throw new IllegalArgumentException("a record line can't contain a newline");
			}
			lines.add(line);
		}
		YearMonth month = Months.of(batch.get(0).getArrivedAt());
		long[] offsets = appendLines(month, lines);
		List<JournalEntry> out = new ArrayList<>(batch.size());
		for (int i = 0; i < batch.size(); i++)
		{
			Append a = batch.get(i);
			int[] items = a.getItems() != null ? JournalLines.sorted(a.getItems())
				: fallbackItems(a.getRecord(), JournalLines.derivedItems(a.getRecord()));
			out.add(new JournalEntry(month, JournalLines.position(month, offsets[i]), a.getArrivedAt(), items,
				a.getRecord(), false, a.isRemote()));
		}
		return out;
	}

	/**
	 * Appends whole lines to a month's plain journal under the exclusive guard. Returns each line's offset in the
	 * month's stream (sealed bytes first).
	 */
	long[] appendLines(YearMonth month, List<String> lines) throws IOException
	{
		Filepath f = dir.joinSegment(Months.plainName(month));
		long[] offsets = new long[lines.size()];
		try (AccountLock.Held ignored = lock.exclusive())
		{
			followIndex();
			boolean created = !f.exists();
			if (!created && JournalFile.endsTorn(f))
			{
				repairTail(f);
			}
			long size = created ? 0 : f.size();
			StringBuilder sb = new StringBuilder(lines.size() * 200);
			if (size == 0)
			{
				sb.append(JournalLines.encode(header(month), options.now(), null)).append('\n');
			}
			long base = streamBase(month, f);
			long pos = size + sb.toString().getBytes(StandardCharsets.UTF_8).length;
			for (int i = 0; i < lines.size(); i++)
			{
				offsets[i] = base + pos;
				String l = lines.get(i);
				sb.append(l).append('\n');
				pos += l.getBytes(StandardCharsets.UTF_8).length + 1;
			}
			JournalFile.append(f, sb.toString().getBytes(StandardCharsets.UTF_8), options.isFsync());
			if (created)
			{
				monthFilesChanged();
			}
			if (tailing && !lock.holdsLease(this))
			{
				// a store appending without the lease (an older plugin's follower) skips its own lines when it polls;
				// the lease holder never follows its own journal (skipToEnd before it lets go)
				synchronized (ownPositions)
				{
					if (ownPositions.size() > 100_000)
					{
						// nobody polls: forget them (a later poll may hand our own lines back; they are idempotent)
						ownPositions.clear();
					}
					for (long o : offsets)
					{
						ownPositions.add(JournalLines.position(month, o));
					}
				}
			}
		}
		return offsets;
	}

	private HeaderRecord header(YearMonth month)
	{
		return HeaderRecord.builder().version(options.getSchema()).account(accountHash).month(month.toString())
			.createdAt(options.now()).app(options.getApp()).build();
	}

	/**
	 * Offset in the month's stream of the plain file's byte 0: the sealed file's uncompressed size minus the plain
	 * bytes already merged into it (an interrupted seal), or 0 when the month isn't sealed.
	 */
	private long streamBase(YearMonth m, Filepath plain) throws IOException
	{
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		if (!sealed.exists())
		{
			return 0;
		}
		MonthIndex idx = sealedIndex.get(m);
		if (idx == null)
		{
			// sealed file without an index entry (index.json lost): index it in memory now
			idx = rebuildSealedIndex(m, sealed);
			sealedIndex.put(m, idx.compact());
		}
		return idx.bytes - mergedPrefix(m, plain);
	}

	// ------------------------------------------------------------------ reading

	/** Receives the decoded entries of a read. */
	public interface Sink
	{
		void accept(JournalEntry entry) throws IOException;
	}

	/** Receives every raw line of a read with its entry (null for lines that don't decode), headers included. */
	public interface RawSink
	{
		void accept(JournalEntry entry, String line) throws IOException;
	}

	/** Reads one month in journal order: the sealed bytes, then the plain lines appended after sealing. */
	public void scanMonth(YearMonth m, Sink sink) throws IOException
	{
		scanMonthRaw(m, (e, line) ->
		{
			if (e != null && !(e.getRecord() instanceof HeaderRecord))
			{
				sink.accept(e);
			}
		});
	}

	public void scanMonthRaw(YearMonth m, RawSink sink) throws IOException
	{
		try (AccountLock.Held ignored = lock.shared())
		{
			scanMonthUnlocked(m, null, sink);
		}
	}

	/**
	 * Lines a settling read never needs: trades, fills and movements (the codec writes {@code k} first). Skipping them
	 * before decoding makes a keep-past month read ~3× cheaper; anything else (transactions, voids, unknown or damaged
	 * lines) is decoded as usual.
	 */
	static boolean mayConcernTotals(String line)
	{
		return !(line.startsWith("{\"k\":\"t\",") || line.startsWith("{\"k\":\"f\",") || line.startsWith("{\"k\":\"m\","));
	}

	/** True when an index entry describes this sealed file (block table usable). */
	private static boolean describes(MonthIndex idx, Filepath sealed) throws IOException
	{
		return idx != null && idx.blocks != null && !idx.blocks.isEmpty() && idx.mergedPlainBytes < 0
			&& sealed.getFileName().equals(idx.file) && idx.gzBytes == sealed.size();
	}

	/** @return stream offset just past the month's last whole line */
	private long scanMonthUnlocked(YearMonth m, RawSink sink) throws IOException
	{
		return scanMonthUnlocked(m, null, sink);
	}

	/** @param keep raw lines to decode and deliver (null = all) */
	private long scanMonthUnlocked(YearMonth m, java.util.function.Predicate<String> keep, RawSink sink) throws IOException
	{
		return scanMonthUnlocked(m, keep, sink, 0);
	}

	/**
	 * Reads the lines of a month from stream offset {@code from} on (earlier lines are skipped before decoding): what a
	 * cursor kept with {@link #monthEnd} hasn't seen yet.
	 */
	public void scanMonthFrom(YearMonth m, long from, Sink sink) throws IOException
	{
		try (AccountLock.Held ignored = lock.shared())
		{
			scanMonthUnlocked(m, null, (e, line) ->
			{
				if (e != null && !(e.getRecord() instanceof HeaderRecord))
				{
					sink.accept(e);
				}
			}, from);
		}
		catch (StopScan stop)
		{
			// the sink has what it needs
		}
	}

	/**
	 * Thrown by the {@link Sink} of {@link #scanMonthFrom} to end the read early (a batch is full, a time slice is used
	 * up); the scan then returns normally. Control flow: no stack trace.
	 */
	public static final class StopScan extends IOException
	{
		public static final StopScan INSTANCE = new StopScan();

		private StopScan()
		{
			super("scan stopped");
		}

		@Override
		public synchronized Throwable fillInStackTrace()
		{
			return this;
		}
	}

	private long scanMonthUnlocked(YearMonth m, java.util.function.Predicate<String> keep, RawSink sink, long from)
		throws IOException
	{
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		long sealedBytes = 0;
		MonthIndex sidx = sealedIndex.get(m);
		if (sealed.exists() && describes(sidx, sealed))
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
					countOnce(StorageHealth.Event.GZIP_DAMAGED, name, uStart);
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
			catch (EOFException | ZipException e)
			{
				countOnce(StorageHealth.Event.GZIP_DAMAGED, name, -1);
				log.warn("sealed month {} of account {} is damaged; read what precedes the damage", m, accountHash, e);
			}
			sealedBytes = end[0];
		}
		Filepath plain = dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return sealedBytes;
		}
		long skip = sealed.exists() ? mergedPrefix(m, plain) : 0;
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

	private void deliver(YearMonth m, String file, long off, boolean sealed, String text, RawSink sink)
		throws IOException
	{
		JournalEntry e = decode(m, file, off, sealed, text);
		if (e != null && e.getRecord() instanceof HeaderRecord && !options.canWrite(
			((HeaderRecord) e.getRecord()).getVersion()))
		{
			markNewer();
		}
		sink.accept(e, text);
	}

	/** Decodes and validates a line; counts and returns null when it's malformed or invalid. */
	JournalEntry decode(YearMonth m, String file, long off, boolean sealed, String text)
	{
		JournalLines.Decoded d;
		try
		{
			d = JournalLines.decode(text, Months.startMs(m));
		}
		catch (RecordFormatException | IllegalArgumentException e)
		{
			countOnce(StorageHealth.Event.MALFORMED_LINE, file, off);
			return null;
		}
		LedgerRecord r = d.record;
		if (r instanceof UnknownRecord)
		{
			countOnce(StorageHealth.Event.UNKNOWN_KIND, file, off);
		}
		else if (options.isValidateOnRead() && !(r instanceof HeaderRecord) && !RecordValidator.isValid(r))
		{
			countOnce(StorageHealth.Event.INVALID_RECORD, file, off);
			return null;
		}
		int[] items = fallbackItems(r, d.items);
		return new JournalEntry(m, JournalLines.position(m, off), d.arrivedAt, items, r, sealed, d.remote);
	}

	/** Lines written without {@code @i} whose record names no item: best effort through the resolver. */
	private int[] fallbackItems(LedgerRecord r, int[] items)
	{
		int resolved = resolver.resolve(r);
		if (items.length == 0 && resolved != ItemResolver.UNKNOWN
			&& (r instanceof TransactionRecord || r instanceof VoidRecord || r instanceof DecisionRecord))
		{
			return new int[]{resolved};
		}
		return items;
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

	/** Every valid entry of a month, in journal order. Starts tailing the month's plain file after it. */
	public List<JournalEntry> loadMonth(YearMonth m) throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		loadMonthInto(m, out::add);
		return out;
	}

	private void loadMonthInto(YearMonth m, Sink sink) throws IOException
	{
		long end;
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = lock.shared())
		{
			end = scanMonthUnlocked(m, (e, line) ->
			{
				if (e != null && !(e.getRecord() instanceof HeaderRecord))
				{
					buffer.add(e);
				}
			});
		}
		tailPos.put(m, end);
		for (JournalEntry e : buffer)
		{
			sink.accept(e);
		}
	}

	/**
	 * The hot window: every entry of the arrival months {@code >= fromMonth}, plus every {@code acct}/{@code pol}/
	 * {@code d} entry of older months (from the index for sealed months), in position order. Starts tailing.
	 */
	public void loadHot(YearMonth fromMonth, Sink sink) throws IOException
	{
		followIndex();
		tailing = true;
		for (YearMonth m : months())
		{
			if (!m.isBefore(fromMonth))
			{
				loadMonthInto(m, sink);
				continue;
			}
			MonthIndex idx = sealedIndex.get(m);
			if (idx != null && isSealed(m))
			{
				readSealedOffsets(m, idx, idx.choiceOffsets(), e -> true, sink);
				scanPlainPart(m, e -> isChoice(e.getRecord()), sink);
			}
			else
			{
				scanMonth(m, e ->
				{
					if (isChoice(e.getRecord()))
					{
						sink.accept(e);
					}
				});
			}
		}
	}

	/**
	 * Loads the last {@code n} arrival months (n = 2: current + previous) and starts tailing them. Only tests use it so
	 * far (the runtime loads through {@link #loadHot}).
	 */
	public List<JournalEntry> loadRecent(int n) throws IOException
	{
		followIndex();
		tailing = true;
		YearMonth first = Months.of(options.now()).minusMonths(n - 1);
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

	static boolean isChoice(LedgerRecord r)
	{
		return r instanceof AccountRecord || r instanceof PolicyRecord || r instanceof DecisionRecord;
	}

	/**
	 * Every entry concerning one item, oldest month first: sealed months through index offsets (only the gzip
	 * blocks holding them are decompressed), other months by a scan.
	 */
	public void loadItem(int itemId, Sink sink) throws IOException
	{
		loadItem(itemId, null, sink);
	}

	/**
	 * {@link #loadItem(int, Sink)} from the arrival month {@code from} on (null = every month): lines that can only
	 * have arrived after some time (a trade's lines, after the trade was placed) skip the older months.
	 */
	public void loadItem(int itemId, YearMonth from, Sink sink) throws IOException
	{
		followIndex();
		for (YearMonth m : months())
		{
			if (from != null && m.isBefore(from))
			{
				continue;
			}
			MonthIndex idx = sealedIndex.get(m);
			boolean sealed = isSealed(m);
			if (idx != null && sealed)
			{
				MonthIndex.ItemEntry ie = idx.item(itemId);
				if (ie != null)
				{
					readSealedOffsets(m, idx, ie.offsets(), e -> contains(e.getItems(), itemId), sink);
				}
				if (hasPlain(m))
				{
					plainItem(m, itemId, sink);
				}
			}
			else if (!sealed)
			{
				plainItem(m, itemId, sink);
			}
			else
			{
				scanMonth(m, e ->
				{
					if (contains(e.getItems(), itemId))
					{
						sink.accept(e);
					}
				});
			}
		}
	}

	public List<JournalEntry> itemHistory(int itemId) throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		loadItem(itemId, out::add);
		return out;
	}

	/** Every entry of the arrival months {@code [from, to]}, in order. */
	public void loadMonths(YearMonth from, YearMonth to, Sink sink) throws IOException
	{
		followIndex();
		for (YearMonth m : months())
		{
			if (!m.isBefore(from) && !m.isAfter(to))
			{
				scanMonth(m, sink);
			}
		}
	}

	/**
	 * The transaction and void lines (and lines of other kinds than trades, fills and movements) of the months
	 * {@code [from, to]}, skipping sealed months without late lines whose index shows they can't change the totals of
	 * transactions closed before {@code closedBeforeMs} (see {@link MonthIndex#maySettleBefore}).
	 */
	public void loadSettling(YearMonth from, YearMonth to, long closedBeforeMs, Sink sink) throws IOException
	{
		loadSettling(from, to, Long.MIN_VALUE, closedBeforeMs, sink);
	}

	/** {@link #loadSettling(YearMonth, YearMonth, long, Sink)} for transactions closed in {@code [closedFromMs, closedBeforeMs)}. */
	public void loadSettling(YearMonth from, YearMonth to, long closedFromMs, long closedBeforeMs, Sink sink) throws IOException
	{
		followIndex();
		for (YearMonth m : months())
		{
			if (m.isBefore(from) || m.isAfter(to))
			{
				continue;
			}
			MonthIndex idx = sealedIndex.get(m);
			if (idx != null && isSealed(m) && !hasPlain(m) && !idx.maySettle(closedFromMs, closedBeforeMs))
			{
				continue;
			}
			try (AccountLock.Held ignored = lock.shared())
			{
				scanMonthUnlocked(m, AccountStore::mayConcernTotals, (e, line) ->
				{
					if (e != null && !(e.getRecord() instanceof HeaderRecord))
					{
						sink.accept(e);
					}
				});
			}
		}
	}

	/** The whole journal, in order. */
	public void loadAll(Sink sink) throws IOException
	{
		followIndex();
		for (YearMonth m : months())
		{
			scanMonth(m, sink);
		}
	}

	private interface Filter
	{
		boolean test(JournalEntry e);
	}

	private void readSealedOffsets(YearMonth m, MonthIndex idx, long[] offsets, Filter filter, Sink sink)
		throws IOException
	{
		if (offsets.length == 0)
		{
			return;
		}
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		List<String> lines;
		try (AccountLock.Held ignored = lock.shared())
		{
			lines = BlockGzip.readLinesAt(sealed, idx.blocks, offsets);
		}
		for (int i = 0; i < lines.size(); i++)
		{
			if (lines.get(i) == null)
			{
				countOnce(StorageHealth.Event.GZIP_DAMAGED, sealed.getFileName(), offsets[i]);
				continue;
			}
			JournalEntry e = decode(m, sealed.getFileName(), offsets[i], true, lines.get(i));
			if (e != null && !(e.getRecord() instanceof HeaderRecord) && filter.test(e))
			{
				sink.accept(e);
			}
		}
	}

	/**
	 * Per-item line offsets of one plain journal file, built by one scan and extended as the file grows (W3: a
	 * migration journals every derived transaction into the current month, and every recalculation's
	 * {@link #loadItem} would otherwise decode that whole month again). Each entry packs {@code offset << 24 | length}.
	 */
	private static final class PlainIdx
	{
		long start;
		long scanned;
		final Map<Integer, long[]> lines = new HashMap<>();
		final Map<Integer, Integer> counts = new HashMap<>();

		void add(int item, long packed)
		{
			long[] a = lines.get(item);
			int n = counts.getOrDefault(item, 0);
			if (a == null || n == a.length)
			{
				long[] b = new long[a == null ? 4 : a.length * 2];
				if (a != null)
				{
					System.arraycopy(a, 0, b, 0, n);
				}
				a = b;
				lines.put(item, a);
			}
			a[n] = packed;
			counts.put(item, n + 1);
		}
	}

	private final Map<String, PlainIdx> plainIdx = new HashMap<>();

	/**
	 * Drops the in-memory item index of a plain file whose bytes were cut, sealed away or rewritten: a re-created file
	 * under the same name must be scanned from its start (review M7: stale offsets read the wrong lines and counted
	 * false corruption).
	 */
	private void forgetPlainIndex(Filepath plain)
	{
		synchronized (plainIdx)
		{
			plainIdx.remove(plain.getFileName());
		}
	}

	/** The item's lines of a month's plain file (after the part already sealed), through the in-memory item index. */
	private void plainItem(YearMonth m, int itemId, Sink sink) throws IOException
	{
		plainItems(m, java.util.Collections.singleton(itemId), sink);
	}

	/** Lines of a month's plain file concerning any of the items, once each, in file order. */
	private void plainItems(YearMonth m, java.util.Set<Integer> itemIds, Sink sink) throws IOException
	{
		Filepath plain = dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return;
		}
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = lock.shared())
		{
			long skip = mergedPrefix(m, plain);
			long base = streamBase(m, plain);
			String name = plain.getFileName();
			long size = plain.size();
			PlainIdx idx;
			synchronized (plainIdx)
			{
				idx = plainIdx.get(name);
				if (idx == null || idx.start != skip || size < idx.scanned)
				{
					idx = new PlainIdx();
					idx.start = skip;
					idx.scanned = skip;
					plainIdx.put(name, idx);
				}
			}
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				synchronized (idx)
				{
					if (size > idx.scanned)
					{
						PlainIdx into = idx;
						long[] end = {idx.scanned};
						ch.position(idx.scanned);
						LineScanner.scan(Channels.newInputStream(ch), idx.scanned, (off, len, text) ->
						{
							end[0] = off + len;
							JournalEntry e = decode(m, name, base + off, false, text);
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
						JournalEntry e = decode(m, name, base + off, false, text);
						if (e != null && containsAny(e.getItems(), itemIds))
						{
							buffer.add(e);
						}
					}
				}
			}
		}
		for (JournalEntry e : buffer)
		{
			sink.accept(e);
		}
	}

	/** Packed line entries of the items, sorted by offset, each line once. */
	private static long[] packedOf(PlainIdx idx, java.util.Set<Integer> itemIds)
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
		java.util.Arrays.sort(out);
		int u = 0;
		for (int i = 0; i < out.length; i++)
		{
			if (u == 0 || out[i] != out[u - 1])
			{
				out[u++] = out[i];
			}
		}
		return java.util.Arrays.copyOf(out, u);
	}

	static boolean containsAny(int[] items, java.util.Set<Integer> itemIds)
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

	/**
	 * Every entry concerning any of the items, each once, oldest month first (W3: the engine rebuilds a batch of
	 * components with one read per month instead of one per item and month).
	 */
	public void loadItems(java.util.Set<Integer> itemIds, Sink sink) throws IOException
	{
		followIndex();
		for (YearMonth m : months())
		{
			loadItemsOf(m, itemIds, sink);
		}
	}

	/** {@link #loadItems} for one month (a settle reads a batch of items a month at a time). */
	public void loadItemsMonth(YearMonth m, java.util.Set<Integer> itemIds, Sink sink) throws IOException
	{
		followIndex();
		loadItemsOf(m, itemIds, sink);
	}

	/** Builds the in-memory item index of the month's plain lines now (the next item reads of it are short). */
	public void indexMonth(YearMonth m) throws IOException
	{
		followIndex();
		plainItems(m, java.util.Collections.emptySet(), e -> { });
	}

	private void loadItemsOf(YearMonth m, java.util.Set<Integer> itemIds, Sink sink) throws IOException
	{
		MonthIndex idx = sealedIndex.get(m);
		if (idx != null && isSealed(m))
		{
			java.util.TreeSet<Long> offs = new java.util.TreeSet<>();
			for (int item : itemIds)
			{
				MonthIndex.ItemEntry ie = idx.item(item);
				if (ie != null)
				{
					for (long o : ie.offsets())
					{
						offs.add(o);
					}
				}
			}
			long[] offsets = new long[offs.size()];
			int k = 0;
			for (long o : offs)
			{
				offsets[k++] = o;
			}
			readSealedOffsets(m, idx, offsets, e -> containsAny(e.getItems(), itemIds), sink);
			plainItems(m, itemIds, sink);
		}
		else if (!dir.joinSegment(Months.sealedName(m)).exists())
		{
			plainItems(m, itemIds, sink);
		}
		else
		{
			scanMonth(m, e ->
			{
				if (containsAny(e.getItems(), itemIds))
				{
					sink.accept(e);
				}
			});
		}
	}

	/** Plain lines of a sealed month (appended after sealing). */
	private void scanPlainPart(YearMonth m, Filter filter, Sink sink) throws IOException
	{
		Filepath plain = dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return;
		}
		List<JournalEntry> buffer = new ArrayList<>();
		try (AccountLock.Held ignored = lock.shared())
		{
			long skip = mergedPrefix(m, plain);
			long base = streamBase(m, plain);
			try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
			{
				ch.position(skip);
				LineScanner.scan(Channels.newInputStream(ch), skip, (off, len, text) ->
				{
					JournalEntry e = decode(m, plain.getFileName(), base + off, false, text);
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

	static boolean contains(int[] items, int itemId)
	{
		for (int i : items)
		{
			if (i == itemId)
			{
				return true;
			}
		}
		return false;
	}

	// ------------------------------------------------------------------ follower

	/**
	 * Returns entries appended by other clients (or other stores of this JVM) since the last call, from every plain
	 * journal. Starts where {@link #loadHot}/{@link #loadRecent}/{@link #loadMonth} stopped reading, or at the current
	 * end of files nothing was read from; a month file created later is read from its start. Lines this store
	 * appended itself are skipped. Following is by stream offset, which a seal doesn't change: a month sealed (and
	 * its plain journal re-created) meanwhile still yields each line once, at its final position. Entries are
	 * idempotent anyway (identity rules of records.md §2).
	 */
	public List<JournalEntry> poll() throws IOException
	{
		List<JournalEntry> out = new ArrayList<>();
		boolean first = !tailing;
		tailing = true;
		if (!holdsLease())
		{
			// a follower lists the folder once per poll (another client may have created or sealed a month)
			monthFilesChanged();
			try (AccountLock.Held ignored = lock.shared())
			{
				followIndex();
			}
		}
		MonthFiles listed = monthFiles();
		for (YearMonth m : listed.months)
		{
			Long tp = tailPos.get(m);
			MonthIndex known = sealedIndex.get(m);
			if (tp != null && !listed.plain.contains(m) && known != null && tp >= known.bytes)
			{
				// a sealed month nothing was added to (the folder was just listed, the index re-read): no file access
				continue;
			}
			Filepath plain = dir.joinSegment(Months.plainName(m));
			String name = plain.getFileName();
			List<JournalEntry> buffer = new ArrayList<>();
			long end;
			try (AccountLock.Held ignored = lock.shared())
			{
				followIndex();
				long base = plain.exists() ? streamBase(m, plain) : -1;
				if (tp == null && first)
				{
					// the first poll only marks where following starts
					tailPos.put(m, streamEnd(m, plain));
					continue;
				}
				long from = tp == null ? 0 : tp;
				if (plain.exists() && from >= base)
				{
					// the usual case: new bytes at the end of the plain journal
					long fileStart = from - base;
					try (FileChannel ch = plain.openFileChannel(StandardOpenOption.READ))
					{
						if (ch.size() <= fileStart)
						{
							continue;
						}
						long[] e = {from};
						ch.position(fileStart);
						LineScanner.scan(Channels.newInputStream(ch), fileStart, (off, len, text) ->
						{
							e[0] = base + off + len;
							follow(m, name, base + off, false, text, buffer);
						});
						end = e[0];
					}
				}
				else
				{
					if (!plain.exists() && from >= streamEnd(m, plain))
					{
						// a sealed month nothing was added to: its length is in the index, no need to read it
						continue;
					}
					// sealed since the last poll: the lines past `from` now start in the sealed file
					long fromPos = JournalLines.position(m, from);
					end = scanMonthUnlocked(m, (e, text) ->
					{
						if (e != null && e.getPosition() >= fromPos && !(e.getRecord() instanceof HeaderRecord)
							&& !isOwn(e.getPosition()))
						{
							buffer.add(e);
						}
					});
					end = Math.max(end, from);
				}
			}
			tailPos.put(m, end);
			out.addAll(buffer);
		}
		return out;
	}

	/**
	 * A store without the writer lease lists the folder again at its next read: a month file another client created
	 * since (a late line in an older month) is read too. The player calls it before it recovers its fills.
	 */
	public void relist()
	{
		if (!lock.holdsLease(this))
		{
			monthFilesChanged();
		}
	}

	/**
	 * Following resumes from the journal's current end, without reading what's before it: the writer calls this before
	 * it lets the lease go (it already applied everything it journaled) and when it takes it (the reopen reads it all).
	 */
	public void skipToEnd() throws IOException
	{
		tailing = true;
		if (!holdsLease())
		{
			monthFilesChanged();
		}
		for (YearMonth m : months())
		{
			Filepath plain = dir.joinSegment(Months.plainName(m));
			try (AccountLock.Held ignored = lock.shared())
			{
				followIndex();
				// every month, sealed ones included: one this store sealed itself since it last followed would be read
				// again from the old position
				tailPos.put(m, streamEnd(m, plain));
			}
		}
		synchronized (ownPositions)
		{
			ownPositions.clear();
		}
	}

	/**
	 * Stream offset past a month's last whole line, without decoding it: a sealed-only month's length is in its index
	 * (scanning it would decode, and teach the resolver, the whole month).
	 */
	private long streamEnd(YearMonth m, Filepath plain) throws IOException
	{
		if (plain.exists())
		{
			return streamBase(m, plain) + wholeLinesSize(plain);
		}
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		MonthIndex idx = sealedIndex.get(m);
		if (sealed.exists() && describes(idx, sealed))
		{
			return idx.bytes;
		}
		return scanMonthUnlocked(m, (e, l) ->
		{
		});
	}

	private void follow(YearMonth m, String file, long offset, boolean sealed, String text, List<JournalEntry> buffer)
	{
		if (isOwn(JournalLines.position(m, offset)))
		{
			return;
		}
		JournalEntry e = decode(m, file, offset, sealed, text);
		if (e != null && !(e.getRecord() instanceof HeaderRecord))
		{
			buffer.add(e);
		}
	}

	/** True (once) for a line this instance appended itself. */
	private boolean isOwn(long position)
	{
		synchronized (ownPositions)
		{
			return ownPositions.remove(position);
		}
	}

	/** Size of a plain journal up to its last newline. */
	private static long wholeLinesSize(Filepath plain) throws IOException
	{
		return JournalFile.wholeLinesSize(plain);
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

	/**
	 * Temporary files a crash left. The writer's own (journals, seals, account state) can't be in flight: this runs
	 * under the writer lease and the exclusive guard. A player's ({@code slots.json}, {@code session.json}, pending
	 * snapshots) may be: another client records without the writer lease, so only one older than
	 * {@link #STALE_PLAYER_TMP_MS} goes (deleting a live one made that client's write fail).
	 */
	private void removeStaleTemps() throws IOException
	{
		List<Filepath> stale = new ArrayList<>();
		long wall = System.currentTimeMillis();
		try (Stream<Filepath> files = Dirs.listing(dir))
		{
			files.filter(f -> f.getFileName().endsWith(AtomicFiles.TMP_SUFFIX) && f.isFile()).forEach(f ->
			{
				if (!playerFile(f.getFileName()) || olderThan(f, wall - STALE_PLAYER_TMP_MS))
				{
					stale.add(f);
				}
			});
		}
		for (Filepath f : stale)
		{
			f.deleteIfExists();
			health.count(StorageHealth.Event.STALE_TMP_REMOVED);
		}
	}

	static final long STALE_PLAYER_TMP_MS = 10 * 60_000L;

	/** A file the account's player writes (no writer lease needed). */
	static boolean playerFile(String name)
	{
		return name.startsWith("slots.json") || name.startsWith("session.json") || name.startsWith("pending-");
	}

	private static boolean olderThan(Filepath f, long wall)
	{
		try
		{
			return f.getLastModifiedTime().toMillis() < wall;
		}
		catch (IOException e)
		{
			return false; // gone already
		}
	}

	/**
	 * Repairs a last line without a newline (a crash mid-write) like every line file ({@link JournalFile}): a complete
	 * record gets its newline, anything else is saved whole to {@code <file>.torn-<epochMs>} and cut, so nothing is
	 * destroyed. The guard must be held exclusive (then no append is in flight, so a fragment can only be a crash
	 * remnant).
	 */
	private void repairTail(Filepath plain) throws IOException
	{
		JournalFile.Tail t = JournalFile.repairTail(plain, options.now());
		if (t == JournalFile.Tail.CLEAN)
		{
			return;
		}
		forgetPlainIndex(plain);
		health.count(StorageHealth.Event.TORN_TAIL_REPAIRED);
		log.warn("journal {} of account {} had a torn last line ({})", plain.getFileName(), accountHash,
			t == JournalFile.Tail.COMPLETED ? "a whole record: its newline was added" : "saved aside and cut");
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
				sealedIndex.put(m, rebuildSealedIndex(m, sealed).compact());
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
	 * Indexes an existing sealed file. Without its block table the whole file is one block (random access then
	 * decompresses the whole month: GZIPInputStream reads concatenated members in one go).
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
				stats[0]++;
				stats[1] = off + len;
				JournalEntry e = decode(m, idx.file, off, true, text);
				idx.add(e == null ? new int[0] : e.getItems(), off, e == null ? null : e.getRecord());
			});
		}
		catch (EOFException | ZipException e)
		{
			countOnce(StorageHealth.Event.GZIP_DAMAGED, idx.file, -1);
		}
		idx.lines = stats[0];
		idx.bytes = stats[1];
		idx.crc = crcOfGzip(sealed);
		idx.blocks = new ArrayList<>();
		idx.blocks.add(new long[]{0, 0});
		return idx;
	}

	// ------------------------------------------------------------------ sealing

	/**
	 * Seals every month that ended more than the grace period ago and still has a plain journal (lease holder).
	 *
	 * @return the months sealed
	 */
	public List<YearMonth> sealDue() throws IOException
	{
		return sealDue(Long.MAX_VALUE);
	}

	/**
	 * {@link #sealDue} for about {@code budgetNanos} (at least one month): a fresh PC's pull leaves years of plain months,
	 * and sealing them all at once held the ledger thread for seconds. The rest waits for the next call
	 * ({@link #dueForSeal} isn't empty).
	 */
	public List<YearMonth> sealDue(long budgetNanos) throws IOException
	{
		requireLease();
		long t0 = System.nanoTime();
		List<YearMonth> done = new ArrayList<>();
		for (YearMonth m : dueForSeal())
		{
			if (!done.isEmpty() && System.nanoTime() - t0 >= budgetNanos)
			{
				break;
			}
			if (seal(m))
			{
				done.add(m);
			}
		}
		return done;
	}

	/** Months {@link #sealDue} would seal: ended more than the grace period ago, with a plain journal. */
	public List<YearMonth> dueForSeal() throws IOException
	{
		List<YearMonth> out = new ArrayList<>();
		long now = options.now();
		for (YearMonth m : months())
		{
			if (Months.endMs(m) + options.getSealGraceMs() <= now && dir.joinSegment(Months.plainName(m)).exists())
			{
				out.add(m);
			}
		}
		return out;
	}

	/**
	 * Moves a month's plain journal into its sealed file (lease holder). The month's stream (old sealed bytes, then the
	 * plain bytes) is written verbatim as block-gzip, so positions and unknown or damaged lines are all kept.
	 * Crash-safe at every step:
	 * <ol>
	 * <li>cut a torn tail (saved aside), read the old sealed bytes and the plain bytes;</li>
	 * <li>write {@code .gz.tmp}, fsync, read it back and compare the CRC of the whole stream;</li>
	 * <li>write index.json with the new CRC, the replaced file's CRC and the size + CRC of the plain bytes merged;</li>
	 * <li>replace the sealed file, delete the plain journal, clear the merge marker.</li>
	 * </ol>
	 * {@link #finishInterruptedSeals} completes or rolls back a seal cut short between 3 and 4. The guard is held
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
		finally
		{
			monthFilesChanged();
		}
	}

	/** Test hook, called between the steps of a seal (a test throws from it to simulate a crash there). */
	static volatile java.util.function.Consumer<String> sealStepHook;

	private static void sealStep(String step)
	{
		java.util.function.Consumer<String> h = sealStepHook;
		if (h != null)
		{
			h.accept(step);
		}
	}

	private boolean sealLocked(YearMonth m) throws IOException
	{
		Filepath sealed = dir.joinSegment(Months.sealedName(m));
		Filepath plain = dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return false;
		}
		repairTail(plain);
		// memory: the old sealed bytes (in the stream's own buffer, never copied) and the plain bytes; the index is built
		// from the two in sequence rather than from a third, concatenated copy of the month
		byte[] oldBytes = new byte[0];
		int oldLen = 0;
		long oldCrc = -1;
		if (sealed.exists())
		{
			Bytes old = new Bytes();
			boolean[] damaged = {false};
			MonthIndex prev = sealedIndex.get(m);
			if (describes(prev, sealed))
			{
				// block by block: a damaged block costs its own lines only
				BlockGzip.forEachBlock(sealed, prev.blocks, (uStart, data) ->
				{
					if (data == null)
					{
						damaged[0] = true;
					}
					else
					{
						old.write(data, 0, data.length);
					}
				});
			}
			else
			{
				try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
				{
					AtomicFiles.copy(in, old);
				}
				catch (EOFException | ZipException e)
				{
					damaged[0] = true;
				}
			}
			if (damaged[0])
			{
				countOnce(StorageHealth.Event.GZIP_DAMAGED, sealed.getFileName(), -1);
				sealed.copyTo(dir.joinSegment(sealed.getFileName() + ".damaged-" + options.now()));
			}
			oldBytes = old.array();
			oldLen = old.size();
			// a damaged member may end mid-line: keep whole lines only (the damaged copy keeps the rest)
			while (oldLen > 0 && oldBytes[oldLen - 1] != '\n')
			{
				oldLen--;
			}
			CRC32 c = new CRC32();
			c.update(oldBytes, 0, oldLen);
			oldCrc = c.getValue();
		}
		long skip = sealed.exists() ? mergedPrefix(m, plain) : 0;
		byte[] plainBytes = AtomicFiles.read(plain);
		CRC32 pc = new CRC32();
		pc.update(plainBytes);

		Filepath tmp = dir.joinSegment(sealed.getFileName() + AtomicFiles.TMP_SUFFIX);
		BlockGzip.Writer w;
		try (FileChannel ch = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING))
		{
			w = new BlockGzip.Writer(Channels.newOutputStream(ch));
			if (oldLen > 0)
			{
				w.raw(oldBytes, 0, oldLen);
			}
			if (plainBytes.length > skip)
			{
				w.raw(plainBytes, (int) skip, plainBytes.length - (int) skip);
			}
			w.finish();
			ch.force(true);
		}
		// read back the whole stream
		CRC32 rc = new CRC32();
		long[] back = {0};
		try (InputStream in = new GZIPInputStream(tmp.openInputStream(), 1 << 16))
		{
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				rc.update(buf, 0, n);
				back[0] += n;
			}
		}
		catch (IOException e)
		{
			back[0] = -1;
		}
		if (back[0] != w.uncompressedBytes() || rc.getValue() != w.crc())
		{
			health.count(StorageHealth.Event.SEAL_VERIFY_FAILED);
			tmp.deleteIfExists();
			log.warn("sealing {} of account {} failed its read-back check; the journal is kept", m, accountHash);
			return false;
		}
		sealStep("verified");
		MonthIndex idx = new MonthIndex(m);
		String name = sealed.getFileName();
		// the old part ends with a newline, so no line spans the two parts
		LineScanner.scan(new java.io.SequenceInputStream(new ByteArrayInputStream(oldBytes, 0, oldLen),
			new ByteArrayInputStream(plainBytes, (int) skip, plainBytes.length - (int) skip)), 0, (off, len, text) ->
		{
			JournalEntry e = decode(m, name, off, true, text);
			idx.add(e == null ? new int[0] : e.getItems(), off, e == null ? null : e.getRecord());
		});
		idx.file = name;
		idx.lines = w.lines();
		idx.bytes = w.uncompressedBytes();
		idx.gzBytes = w.compressedBytes();
		idx.crc = w.crc();
		idx.blocks = new ArrayList<>(w.blocks());
		idx.previousCrc = oldCrc;
		idx.mergedPlainBytes = plainBytes.length;
		idx.mergedPlainCrc = pc.getValue();
		MonthIndex previous = sealedIndex.get(m);
		sealedIndex.put(m, idx.compact());
		try
		{
			saveIndex();
			sealStep("indexed");
			AtomicFiles.replace(tmp, sealed);
		}
		catch (IOException | RuntimeException e)
		{
			// the sealed file wasn't replaced: the new entry would hide the plain lines (they look merged) and the next
			// seal would cut them (review M6). Back to the entry that describes the file on disk.
			if (previous == null)
			{
				sealedIndex.remove(m);
			}
			else
			{
				sealedIndex.put(m, previous);
			}
			try
			{
				saveIndex();
			}
			catch (IOException | RuntimeException again)
			{
				// on disk the entry may still describe the new file: every open checks it against the real file first
				e.addSuppressed(again);
			}
			try
			{
				tmp.deleteIfExists();
			}
			catch (IOException ignored)
			{
				// removed as a stale temp file on the next open
			}
			throw e;
		}
		sealStep("replaced");
		plain.delete();
		forgetPlainIndex(plain);
		sealStep("deleted");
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

	/** A byte buffer whose array is handed out as it is (a month's bytes aren't copied once more to get them). */
	private static final class Bytes extends ByteArrayOutputStream
	{
		Bytes()
		{
			super(1 << 16);
		}

		byte[] array()
		{
			return buf;
		}
	}

	/**
	 * Completes seals interrupted between writing the index and deleting the plain journal (exclusive guard held).
	 */
	private void finishInterruptedSeals() throws IOException
	{
		boolean changed = unsavedIndexFix;
		unsavedIndexFix = false;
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
					sealedIndex.put(m, rebuildSealedIndex(m, sealed).compact());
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
		if (idx == null || idx.mergedPlainBytes < 0 || !plain.exists())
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
		forgetPlainIndex(plain);
		monthFilesChanged();
		long size = plain.size();
		if (size == bytes)
		{
			plain.delete();
			return;
		}
		byte[] all = AtomicFiles.read(plain);
		AtomicFiles.write(dir, plain.getFileName(), java.util.Arrays.copyOfRange(all, (int) bytes, all.length));
	}

	private static long crcOfGzip(Filepath f)
	{
		CRC32 c = new CRC32();
		try (InputStream in = new GZIPInputStream(f.openInputStream(), 1 << 16))
		{
			byte[] buf = new byte[1 << 16];
			int n;
			while ((n = in.read(buf)) > 0)
			{
				c.update(buf, 0, n);
			}
			return c.getValue();
		}
		catch (IOException e)
		{
			return -2;
		}
	}

	// ------------------------------------------------------------------ whole files

	/** Writes a whole file of this account (lease holder): lots.json, slots.json, suggestions.json… */
	public void writeFile(String name, byte[] data) throws IOException
	{
		writeFile(name, data, true);
	}

	/**
	 * {@link #writeFile(String, byte[])}; {@code durable} false skips the fsync (see {@link AtomicFiles#write(Filepath,
	 * String, byte[], boolean)}): for state that start-up reconciles with the journal.
	 */
	public void writeFile(String name, byte[] data, boolean durable) throws IOException
	{
		requireLease();
		if (Months.parseFileName(name) != null || name.equals(STATE_FILE) || name.equals(STATE_BACKUP)
			|| name.equals(INDEX_FILE) || name.equals(AccountLock.FILE))
		{
			throw new IllegalArgumentException(name + " is managed by the store");
		}
		AtomicFiles.write(dir, name, data, durable && options.isFsync());
	}

	/** Reads a whole file of this account, or null when it doesn't exist. */
	public byte[] readFile(String name) throws IOException
	{
		Filepath f = dir.joinSegment(name);
		return f.exists() ? AtomicFiles.read(f) : null;
	}

	/** Bytes on disk of every file in the account folder. */
	public long bytesOnDisk() throws IOException
	{
		long total = 0;
		try (Stream<Filepath> files = Dirs.listing(dir))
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

	/** Re-reads account.json and index.json (after a bulk writer replaced files under the lease). */
	void reload()
	{
		loadState();
		loadIndex();
		tailPos.clear();
	}

	@Override
	public void close()
	{
		monthFilesChanged();
		lock.releaseLease(this);
		lock.close();
	}

	@Override
	public String toString()
	{
		return "AccountStore[" + accountHash + "]";
	}
}
