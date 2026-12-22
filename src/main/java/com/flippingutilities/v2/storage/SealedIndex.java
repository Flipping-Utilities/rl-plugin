package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.storage.columns.MonthFile;
import com.flippingutilities.v2.storage.columns.RowFilter;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * The index file ({@link AccountStore#INDEX_FILE}) in memory: the index of every closed month, and the file's stamp; plus
 * what is derived from it alone (where a month's plain journal starts in its stream, the prefix an interrupted seal
 * already merged) and the checks of the index against the closed files on disk.
 *
 * <p>Ownership: {@link JournalCaches} holds the one instance of a store; only {@code JournalCaches} reloads it (see its
 * invalidation methods). Used from the store's caller thread; appends and seals use it under the exclusive guard.
 */
@Slf4j
final class SealedIndex
{
	private final StoreContext ctx;
	private final Map<YearMonth, MonthIndex> months = new TreeMap<>();
	/** Size and mtime of the index file when it was last read or written ({@link StoreContext#stamp}). */
	private long[] stamp = new long[2];
	/** {@link #dropUnreplacedSeals} changed the in-memory index; the lease holder saves it. */
	private boolean unsavedFix;

	SealedIndex(StoreContext ctx)
	{
		this.ctx = ctx;
	}

	/** The persisted index of a closed month (null for other months). */
	MonthIndex get(YearMonth m)
	{
		return months.get(m);
	}

	void put(YearMonth m, MonthIndex idx)
	{
		months.put(m, idx);
	}

	MonthIndex remove(YearMonth m)
	{
		return months.remove(m);
	}

	/** A copy of every month's index, ascending (callers change the index while they walk it). */
	List<MonthIndex> all()
	{
		return new ArrayList<>(months.values());
	}

	/** True when the index file changed on disk since this store last read or wrote it (another client sealed). */
	boolean changedOnDisk()
	{
		return !Arrays.equals(stamp, ctx.stamp(AccountStore.INDEX_FILE));
	}

	/** Takes (and clears) the flag that {@link #dropUnreplacedSeals} fixed the index in memory only. */
	boolean takeUnsavedFix()
	{
		boolean fix = unsavedFix;
		unsavedFix = false;
		return fix;
	}

	/** Reads the index file (call {@link JournalCaches}' methods, which also drop what was derived from the old one). */
	@SuppressWarnings("deprecation")
	void load()
	{
		stamp = ctx.stamp(AccountStore.INDEX_FILE);
		months.clear();
		Filepath f = ctx.dir.joinSegment(AccountStore.INDEX_FILE);
		if (!f.exists())
		{
			return;
		}
		try
		{
			JsonObject o = new JsonParser().parse(new String(AtomicFiles.gunzip(AtomicFiles.read(f)), StandardCharsets.UTF_8))
				.getAsJsonObject();
			if (o.has("v") && !ctx.options.canWrite(o.get("v").getAsInt()))
			{
				ctx.markNewer();
				return;
			}
			for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("months").entrySet())
			{
				YearMonth m = YearMonth.parse(e.getKey());
				JsonObject month = e.getValue().getAsJsonObject();
				if (MonthIndex.isNewer(month))
				{
					ctx.markNewer(); // its file can't be read here: say so now rather than when something reads it
					continue;
				}
				months.put(m, MonthIndex.fromJson(m, month));
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("the index of account {} is unreadable, it will be rebuilt", ctx.accountHash, e);
			months.clear();
			ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
		}
		dropUnreplacedSeals();
	}

	/**
	 * A seal that crashed after saving its index but before replacing the closed file leaves an entry describing a file
	 * that isn't there: every reader replaces it in memory with what is really on disk (the lease holder saves the fix),
	 * so the plain lines it would have merged stay visible.
	 */
	private void dropUnreplacedSeals()
	{
		for (MonthIndex idx : all())
		{
			if (idx.mergedPlainBytes < 0)
			{
				continue;
			}
			YearMonth m = idx.month();
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			if (isOf(idx, sealed))
			{
				continue; // replaced: only the plain prefix is left to cut (mergedPrefix skips it meanwhile)
			}
			indexWhatIsThere(m, sealed);
			unsavedFix = true;
		}
	}

	/** Indexes the month's closed file as it is on disk, or forgets the month when it has none. */
	void indexWhatIsThere(YearMonth m, Filepath sealed)
	{
		months.remove(m);
		try
		{
			if (sealed.exists())
			{
				months.put(m, rebuild(m, sealed));
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't re-index month {} of account {}", m, ctx.accountHash, e);
		}
		ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
	}

	void save() throws IOException
	{
		AtomicFiles.write(ctx.dir, AccountStore.INDEX_FILE, encode(ctx.options.getSchema(), ctx.accountHash, months.values()));
		stamp = ctx.stamp(AccountStore.INDEX_FILE);
	}

	/** The index file's content (compressed). */
	static byte[] encode(int schema, String accountHash, Iterable<MonthIndex> months)
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", schema);
		o.addProperty("ac", accountHash);
		JsonObject ms = new JsonObject();
		for (MonthIndex m : months)
		{
			ms.add(m.month().toString(), m.toJson());
		}
		o.add("months", ms);
		return AtomicFiles.gzip(o.toString().getBytes(StandardCharsets.UTF_8));
	}

	/**
	 * Rebuilds index entries of closed months whose file doesn't match the index, and drops entries of months without
	 * a closed file; saves the index if anything changed (lease holder).
	 */
	void check(List<YearMonth> listed) throws IOException
	{
		boolean changed = false;
		for (YearMonth m : listed)
		{
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			if (!sealed.exists())
			{
				changed |= months.remove(m) != null;
			}
			else if (!describes(months.get(m), sealed))
			{
				MonthIndex known = months.get(m);
				indexWhatIsThere(m, sealed);
				keepLength(known, months.get(m));
				changed = true;
			}
		}
		if (changed && !ctx.isReadOnly())
		{
			save();
		}
	}

	/** A file nothing can be read of doesn't tell how long its lines were: the old entry does. */
	private static void keepLength(MonthIndex known, MonthIndex now)
	{
		if (known != null && now != null && now.bytes == 0 && known.mergedPlainBytes < 0)
		{
			now.bytes = known.bytes;
			now.lines = known.lines;
		}
	}

	/** Indexes an existing closed file by reading it. */
	MonthIndex rebuild(YearMonth m, Filepath sealed) throws IOException
	{
		MonthIndex idx = new MonthIndex(m);
		String name = sealed.getFileName();
		MonthFile f = MonthFile.read(sealed);
		if (f.isNewer())
		{
			ctx.markNewer();
		}
		else
		{
			f.read(RowFilter.ALL, (offset, length, d, text, items) -> ctx.sealedLine(m, name, offset, d, text, items,
				(e, line) -> idx.add(e == null ? new int[0] : e.getItems(), e == null ? null : e.getRecord())), (offset, lines) ->
			{
				ctx.countOnce(StorageHealth.Event.MONTH_DAMAGED, name, offset);
				idx.unread(lines);
			});
		}
		MonthBuild.describe(idx, f);
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (f.mergedBytes() > 0 && plain.exists() && prefixMatches(plain, f.mergedBytes(), f.mergedCrc()))
		{
			// a seal cut short before it deleted the plain journal, and the index lost since: its lines aren't new ones
			idx.mergedPlainBytes = f.mergedBytes();
			idx.mergedPlainCrc = f.mergedCrc();
		}
		return idx;
	}

	/**
	 * Offset in the month's stream of the plain file's byte 0: the bytes of the closed file's lines minus the plain bytes
	 * already merged into it (an interrupted seal), or 0 when the month isn't closed.
	 */
	long streamBase(YearMonth m, Filepath plain) throws IOException
	{
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		if (!sealed.exists())
		{
			return 0;
		}
		return of(m, sealed).bytes - mergedPrefix(m, plain);
	}

	/** The month's index, read from its closed file when the index file doesn't have it (lost, or not saved yet). */
	MonthIndex of(YearMonth m, Filepath sealed) throws IOException
	{
		MonthIndex idx = months.get(m);
		if (idx == null)
		{
			idx = rebuild(m, sealed);
			months.put(m, idx);
		}
		return idx;
	}

	/** Bytes at the start of a plain journal already merged into its closed file (a seal cut short). */
	long mergedPrefix(YearMonth m, Filepath plain) throws IOException
	{
		if (!plain.exists())
		{
			return 0;
		}
		MonthIndex idx = months.get(m);
		if (idx == null)
		{
			// without an entry (the index was lost) only the closed file tells
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			if (!sealed.exists())
			{
				return 0;
			}
			idx = of(m, sealed);
		}
		if (idx.mergedPlainBytes < 0)
		{
			return 0;
		}
		return prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc) ? idx.mergedPlainBytes : 0;
	}

	/** True when an index entry describes this closed file. */
	static boolean describes(MonthIndex idx, Filepath sealed) throws IOException
	{
		return idx != null && idx.mergedPlainBytes < 0 && sealed.getFileName().equals(idx.file) && idx.fileBytes == sealed.size();
	}

	/** Whether the closed file on disk is the very one the entry was made for (reads the file). */
	static boolean isOf(MonthIndex idx, Filepath sealed)
	{
		try
		{
			if (!sealed.exists() || sealed.size() != idx.fileBytes)
			{
				return false;
			}
			MonthFile f = MonthFile.read(sealed);
			return !f.isDamaged() && !f.isNewer() && f.identity() == idx.identity;
		}
		catch (IOException e)
		{
			return false;
		}
	}

	static boolean prefixMatches(Filepath f, long bytes, long crc) throws IOException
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
}
