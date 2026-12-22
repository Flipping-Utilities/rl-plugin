package com.flippingutilities.v2.storage;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * {@code index.json} in memory: the index of every sealed month, the file's other sections (kept as their text), and
 * its stamp; plus what is derived from it alone (where a month's plain journal starts in its stream, the prefix an
 * interrupted seal already merged) and the checks of the index against the sealed files on disk.
 *
 * <p>Ownership: {@link JournalCaches} holds the one instance of a store; only {@code JournalCaches} reloads it (see its
 * invalidation methods). Used from the store's caller thread; appends and seals use it under the exclusive guard.
 */
@Slf4j
final class SealedIndex
{
	private final StoreContext ctx;
	private final Map<YearMonth, MonthIndex> months = new TreeMap<>();
	/**
	 * Other sections of index.json (the engine's per-month totals), kept as their JSON text: a parsed tree of a large
	 * account's totals is several MB of nodes held for nothing between two saves.
	 */
	private Map<String, String> extra = new LinkedHashMap<>();
	/** Size and mtime of index.json when it was last read or written ({@link StoreContext#stamp}). */
	private long[] stamp = new long[2];
	/** {@link #dropUnreplacedSeals} changed the in-memory index; the lease holder saves it. */
	private boolean unsavedFix;

	SealedIndex(StoreContext ctx)
	{
		this.ctx = ctx;
	}

	/** The persisted index of a sealed month (null for unsealed months). */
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

	/** True when index.json changed on disk since this store last read or wrote it (another client sealed). */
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

	/** Reads index.json (call {@link JournalCaches}' methods, which also drop what was derived from the old one). */
	@SuppressWarnings("deprecation")
	void load()
	{
		stamp = ctx.stamp(AccountStore.INDEX_FILE);
		months.clear();
		extra = new LinkedHashMap<>();
		Filepath f = ctx.dir.joinSegment(AccountStore.INDEX_FILE);
		if (!f.exists())
		{
			return;
		}
		try
		{
			JsonObject o = new JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
				.getAsJsonObject();
			if (o.has("v") && !ctx.options.canWrite(o.get("v").getAsInt()))
			{
				ctx.markNewer();
				return;
			}
			for (Map.Entry<String, JsonElement> e : o.getAsJsonObject("months").entrySet())
			{
				YearMonth m = YearMonth.parse(e.getKey());
				months.put(m, MonthIndex.fromJson(m, e.getValue().getAsJsonObject()));
			}
			for (Map.Entry<String, JsonElement> e : o.entrySet())
			{
				if (!e.getKey().equals("v") && !e.getKey().equals("ac") && !e.getKey().equals("months"))
				{
					extra.put(e.getKey(), e.getValue().toString());
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("index.json of account {} is unreadable, it will be rebuilt", ctx.accountHash, e);
			months.clear();
			extra = new LinkedHashMap<>();
			ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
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
		for (MonthIndex idx : all())
		{
			if (idx.mergedPlainBytes < 0)
			{
				continue;
			}
			YearMonth m = idx.month();
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			if (sealed.exists() && crcOfGzip(sealed) == idx.crc)
			{
				continue; // replaced: only the plain prefix is left to cut (mergedPrefix skips it meanwhile)
			}
			try
			{
				if (sealed.exists())
				{
					months.put(m, rebuild(m, sealed).compact());
				}
				else
				{
					months.remove(m);
				}
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't re-index month {} of account {}", m, ctx.accountHash, e);
				months.remove(m);
			}
			unsavedFix = true;
			ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
		}
	}

	void save() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", ctx.options.getSchema());
		o.addProperty("ac", ctx.accountHash);
		JsonObject ms = new JsonObject();
		for (MonthIndex m : months.values())
		{
			ms.add(m.month().toString(), m.toJson());
		}
		o.add("months", ms);
		StringBuilder sb = new StringBuilder(o.toString());
		sb.setLength(sb.length() - 1); // the closing brace: the extra sections follow as they are
		for (Map.Entry<String, String> e : extra.entrySet())
		{
			sb.append(',').append(new JsonPrimitive(e.getKey())).append(':').append(e.getValue());
		}
		sb.append('}');
		AtomicFiles.writeString(ctx.dir, AccountStore.INDEX_FILE, sb.toString());
		stamp = ctx.stamp(AccountStore.INDEX_FILE);
	}

	/** A section of index.json besides the storage part, parsed from its saved text, or null. */
	@SuppressWarnings("deprecation")
	JsonElement extra(String key)
	{
		String raw = extra.get(key);
		return raw == null ? null : new JsonParser().parse(raw);
	}

	/** Drops a section of index.json at its next write. */
	void removeExtra(String key)
	{
		extra.remove(key);
	}

	/**
	 * Rebuilds index entries of sealed months whose file doesn't match the index, and drops entries of months without
	 * a sealed file; saves index.json if anything changed (lease holder).
	 */
	void check(List<YearMonth> listed) throws IOException
	{
		boolean changed = false;
		for (YearMonth m : listed)
		{
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			if (!sealed.exists())
			{
				if (months.remove(m) != null)
				{
					changed = true;
				}
				continue;
			}
			MonthIndex idx = months.get(m);
			if (idx == null || idx.gzBytes != sealed.size() || !sealed.getFileName().equals(idx.file))
			{
				months.put(m, rebuild(m, sealed).compact());
				ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
				changed = true;
			}
		}
		if (changed)
		{
			save();
		}
	}

	/**
	 * Indexes an existing sealed file. Without its block table the whole file is one block (random access then
	 * decompresses the whole month: GZIPInputStream reads concatenated members in one go).
	 */
	MonthIndex rebuild(YearMonth m, Filepath sealed) throws IOException
	{
		MonthIndex idx = new MonthIndex(m);
		idx.file = sealed.getFileName();
		idx.gzBytes = sealed.size();
		long[] stats = new long[2];
		try (InputStream in = new GZIPInputStream(sealed.openInputStream(), 1 << 16))
		{
			LineScanner.scan(in, 0, (off, len, text) ->
			{
				stats[0]++;
				stats[1] = off + len;
				JournalEntry e = ctx.decode(m, idx.file, off, true, text);
				idx.add(e == null ? new int[0] : e.getItems(), off, e == null ? null : e.getRecord());
			});
		}
		catch (EOFException | ZipException e)
		{
			ctx.countOnce(StorageHealth.Event.GZIP_DAMAGED, idx.file, -1);
		}
		idx.lines = stats[0];
		idx.bytes = stats[1];
		idx.crc = crcOfGzip(sealed);
		idx.blocks = new ArrayList<>();
		idx.blocks.add(new long[]{0, 0});
		return idx;
	}

	/**
	 * Offset in the month's stream of the plain file's byte 0: the sealed file's uncompressed size minus the plain
	 * bytes already merged into it (an interrupted seal), or 0 when the month isn't sealed.
	 */
	long streamBase(YearMonth m, Filepath plain) throws IOException
	{
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		if (!sealed.exists())
		{
			return 0;
		}
		MonthIndex idx = months.get(m);
		if (idx == null)
		{
			// sealed file without an index entry (index.json lost): index it in memory now
			idx = rebuild(m, sealed);
			months.put(m, idx.compact());
		}
		return idx.bytes - mergedPrefix(m, plain);
	}

	/** Bytes at the start of a plain journal already merged into its sealed file (a seal cut short). */
	long mergedPrefix(YearMonth m, Filepath plain) throws IOException
	{
		MonthIndex idx = months.get(m);
		if (idx == null || idx.mergedPlainBytes < 0 || !plain.exists())
		{
			return 0;
		}
		return prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc) ? idx.mergedPlainBytes : 0;
	}

	/** True when an index entry describes this sealed file (block table usable). */
	static boolean describes(MonthIndex idx, Filepath sealed) throws IOException
	{
		return idx != null && idx.blocks != null && !idx.blocks.isEmpty() && idx.mergedPlainBytes < 0
			&& sealed.getFileName().equals(idx.file) && idx.gzBytes == sealed.size();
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

	/** CRC of a gzip file's uncompressed bytes, or -2 when it can't be read whole. */
	static long crcOfGzip(Filepath f)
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
}
