package com.flippingutilities.v2.storage;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipException;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Sealing months (plain journal → block gzip, see {@link AccountStore#seal}) and finishing seals a crash cut short.
 *
 * <p>Ownership: one per store; lease holder only. {@link #seal} may run on several threads at once with appends: it
 * holds the guard exclusive throughout. {@link #finishInterruptedSeals} runs inside housekeeping, under the same guard.
 */
@Slf4j
final class Sealer
{
	/** Test hook, called between the steps of a seal (a test throws from it to simulate a crash there). */
	static volatile Consumer<String> sealStepHook;

	private final StoreContext ctx;
	private final JournalCaches caches;
	private final JournalWriter writer;
	private final StateFile stateFile;

	Sealer(StoreContext ctx, JournalCaches caches, JournalWriter writer, StateFile stateFile)
	{
		this.ctx = ctx;
		this.caches = caches;
		this.writer = writer;
		this.stateFile = stateFile;
	}

	/** See {@link AccountStore#sealDue(long)}. */
	List<YearMonth> sealDue(long budgetNanos) throws IOException
	{
		ctx.requireLease();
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
	List<YearMonth> dueForSeal() throws IOException
	{
		List<YearMonth> out = new ArrayList<>();
		long now = ctx.options.now();
		for (YearMonth m : caches.listing().months())
		{
			if (Months.endMs(m) + ctx.options.getSealGraceMs() <= now && ctx.dir.joinSegment(Months.plainName(m)).exists())
			{
				out.add(m);
			}
		}
		return out;
	}

	/** See {@link AccountStore#seal}. */
	boolean seal(YearMonth m) throws IOException
	{
		ctx.requireLease();
		try (AccountLock.Held ignored = ctx.lock.exclusive())
		{
			return sealLocked(m);
		}
		finally
		{
			caches.journalFilesChanged();
		}
	}

	private static void sealStep(String step)
	{
		Consumer<String> h = sealStepHook;
		if (h != null)
		{
			h.accept(step);
		}
	}

	private boolean sealLocked(YearMonth m) throws IOException
	{
		SealedIndex index = caches.index();
		Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
		Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
		if (!plain.exists())
		{
			return false;
		}
		writer.repairTail(plain);
		// memory: the old sealed bytes (in the stream's own buffer, never copied) and the plain bytes; the index is built
		// from the two in sequence rather than from a third, concatenated copy of the month
		byte[] oldBytes = new byte[0];
		int oldLen = 0;
		long oldCrc = -1;
		if (sealed.exists())
		{
			Bytes old = new Bytes();
			boolean[] damaged = {false};
			MonthIndex prev = index.get(m);
			if (SealedIndex.describes(prev, sealed))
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
				ctx.countOnce(StorageHealth.Event.GZIP_DAMAGED, sealed.getFileName(), -1);
				sealed.copyTo(ctx.dir.joinSegment(sealed.getFileName() + ".damaged-" + ctx.options.now()));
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
		long skip = sealed.exists() ? index.mergedPrefix(m, plain) : 0;
		byte[] plainBytes = AtomicFiles.read(plain);
		CRC32 pc = new CRC32();
		pc.update(plainBytes);

		Filepath tmp = ctx.dir.joinSegment(sealed.getFileName() + AtomicFiles.TMP_SUFFIX);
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
			ctx.health.count(StorageHealth.Event.SEAL_VERIFY_FAILED);
			tmp.deleteIfExists();
			log.warn("sealing {} of account {} failed its read-back check; the journal is kept", m, ctx.accountHash);
			return false;
		}
		sealStep("verified");
		MonthIndex idx = new MonthIndex(m);
		String name = sealed.getFileName();
		// the old part ends with a newline, so no line spans the two parts
		LineScanner.scan(new SequenceInputStream(new ByteArrayInputStream(oldBytes, 0, oldLen),
			new ByteArrayInputStream(plainBytes, (int) skip, plainBytes.length - (int) skip)), 0, (off, len, text) ->
		{
			JournalEntry e = ctx.decode(m, name, off, true, text);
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
		MonthIndex previous = index.get(m);
		index.put(m, idx.compact());
		try
		{
			index.save();
			sealStep("indexed");
			AtomicFiles.replace(tmp, sealed);
		}
		catch (IOException | RuntimeException e)
		{
			// the sealed file wasn't replaced: the new entry would hide the plain lines (they look merged) and the next
			// seal would cut them (review M6). Back to the entry that describes the file on disk.
			if (previous == null)
			{
				index.remove(m);
			}
			else
			{
				index.put(m, previous);
			}
			try
			{
				index.save();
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
		caches.plainRewritten(plain);
		sealStep("deleted");
		idx.mergedPlainBytes = -1;
		idx.previousCrc = -1;
		index.save();
		String through = stateFile.state().sealedThrough();
		if (through == null || YearMonth.parse(through).isBefore(m))
		{
			stateFile.state().setSealedThrough(m.toString());
			// what AccountStore.saveState does: the lease check, then the write
			ctx.requireLease();
			stateFile.save();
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
	void finishInterruptedSeals() throws IOException
	{
		SealedIndex index = caches.index();
		boolean changed = index.takeUnsavedFix();
		for (MonthIndex idx : index.all())
		{
			if (idx.mergedPlainBytes < 0)
			{
				continue;
			}
			YearMonth m = idx.month();
			Filepath sealed = ctx.dir.joinSegment(Months.sealedName(m));
			Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
			long gzCrc = sealed.exists() ? SealedIndex.crcOfGzip(sealed) : -1;
			if (gzCrc == idx.crc)
			{
				// the new sealed file is in place: drop the merged prefix of the plain journal
				if (plain.exists() && SealedIndex.prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc))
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
					index.put(m, index.rebuild(m, sealed).compact());
				}
				else
				{
					index.remove(m);
				}
				ctx.health.count(StorageHealth.Event.INDEX_REBUILT);
			}
			changed = true;
		}
		if (changed)
		{
			index.save();
		}
	}

	private void cutPrefix(Filepath plain, long bytes) throws IOException
	{
		caches.plainRewritten(plain);
		caches.journalFilesChanged();
		long size = plain.size();
		if (size == bytes)
		{
			plain.delete();
			return;
		}
		byte[] all = AtomicFiles.read(plain);
		AtomicFiles.write(ctx.dir, plain.getFileName(), Arrays.copyOfRange(all, (int) bytes, all.length));
	}
}
