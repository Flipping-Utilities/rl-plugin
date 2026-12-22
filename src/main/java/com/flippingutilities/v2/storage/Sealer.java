package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.storage.columns.MonthFile;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.zip.CRC32;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Sealing months (plain journal → closed month file, see {@link AccountStore#seal}) and finishing seals a crash cut
 * short.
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
		MonthFile old = sealed.exists() ? MonthFile.read(sealed) : null;
		if (old != null && old.isNewer())
		{
			ctx.markNewer();
			return false;
		}
		long lost = old != null && old.isDamaged() ? lostBytes(m, sealed) : 0;
		if (old != null && old.isCut())
		{
			// what is left of a cut row group isn't carried over: keep the file as it was
			keepDamaged(sealed);
		}
		long skip = old != null ? index.mergedPrefix(m, plain) : 0;
		byte[] plainBytes = AtomicFiles.read(plain);
		CRC32 pc = new CRC32();
		pc.update(plainBytes);
		MonthBuild built;
		try
		{
			built = MonthBuild.of(m, lost > 0 ? null : old, lost, plainBytes, (int) skip, (offset, line) ->
				ctx.decoded(m, Months.sealedName(m), offset, line));
		}
		catch (IOException e)
		{
			ctx.health.count(StorageHealth.Event.SEAL_VERIFY_FAILED);
			log.warn("sealing {} of account {} failed; the journal is kept", m, ctx.accountHash, e);
			return false;
		}
		Filepath tmp = ctx.dir.joinSegment(sealed.getFileName() + AtomicFiles.TMP_SUFFIX);
		if (!writeAndReadBack(tmp, built.file))
		{
			ctx.health.count(StorageHealth.Event.SEAL_VERIFY_FAILED);
			tmp.deleteIfExists();
			log.warn("sealing {} of account {} failed its read-back check; the journal is kept", m, ctx.accountHash);
			return false;
		}
		sealStep("verified");
		MonthIndex idx = built.index;
		idx.mergedPlainBytes = plainBytes.length;
		idx.mergedPlainCrc = pc.getValue();
		replace(m, idx, tmp, sealed);
		sealStep("replaced");
		plain.delete();
		caches.plainRewritten(plain);
		sealStep("deleted");
		idx.mergedPlainBytes = -1;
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

	/** A closed file nothing can be read of: kept aside; the index still knows how long its lines were. */
	private long lostBytes(YearMonth m, Filepath sealed) throws IOException
	{
		ctx.countOnce(StorageHealth.Event.MONTH_DAMAGED, sealed.getFileName(), -1);
		keepDamaged(sealed);
		MonthIndex known = caches.index().get(m);
		return known == null ? 0 : known.bytes;
	}

	private void keepDamaged(Filepath sealed) throws IOException
	{
		sealed.copyTo(ctx.dir.joinSegment(sealed.getFileName() + ".damaged-" + ctx.options.now()));
	}

	private static boolean writeAndReadBack(Filepath tmp, byte[] file) throws IOException
	{
		try (FileChannel ch = tmp.openFileChannel(StandardOpenOption.CREATE, StandardOpenOption.WRITE,
			StandardOpenOption.TRUNCATE_EXISTING))
		{
			AtomicFiles.writeFully(ch, ByteBuffer.wrap(file));
			ch.force(true);
		}
		return Arrays.equals(file, AtomicFiles.read(tmp));
	}

	/** Saves the new index entry, then puts the closed file in place. */
	private void replace(YearMonth m, MonthIndex idx, Filepath tmp, Filepath sealed) throws IOException
	{
		SealedIndex index = caches.index();
		MonthIndex previous = index.get(m);
		index.put(m, idx);
		try
		{
			index.save();
			sealStep("indexed");
			AtomicFiles.replace(tmp, sealed);
		}
		catch (IOException | RuntimeException e)
		{
			// the closed file wasn't replaced: the new entry would hide the plain lines (they look merged) and the next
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
			if (SealedIndex.isOf(idx, sealed))
			{
				// the new closed file is in place: drop the merged prefix of the plain journal
				if (plain.exists() && SealedIndex.prefixMatches(plain, idx.mergedPlainBytes, idx.mergedPlainCrc))
				{
					cutPrefix(plain, idx.mergedPlainBytes);
				}
				idx.mergedPlainBytes = -1;
			}
			else
			{
				// the replace didn't happen: index what is really there; the plain journal is sealed again later
				index.indexWhatIsThere(m, sealed);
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
