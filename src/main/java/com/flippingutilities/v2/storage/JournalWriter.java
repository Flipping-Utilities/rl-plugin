package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.HeaderRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.UnknownRecord;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Appends to the journal: validates and encodes a batch, writes it as one append under the exclusive guard (header
 * first in a new month file), and repairs a torn tail first ({@link JournalFile}'s policy).
 *
 * <p>Ownership: one per store. {@link #appendBatch} and {@link #appendLines} may run on several threads at once:
 * everything they touch is under the exclusive guard or thread-safe ({@code ConcurrencyTest}).
 */
@Slf4j
final class JournalWriter
{
	private final StoreContext ctx;
	private final JournalCaches caches;
	private final Follower follower;

	JournalWriter(StoreContext ctx, JournalCaches caches, Follower follower)
	{
		this.ctx = ctx;
		this.caches = caches;
		this.follower = follower;
	}

	/** See {@link AccountStore#appendBatch}. */
	List<JournalEntry> appendBatch(List<AccountStore.Append> batch) throws IOException
	{
		if (batch.isEmpty())
		{
			return new ArrayList<>();
		}
		ctx.requireWritable();
		List<String> lines = new ArrayList<>(batch.size());
		for (AccountStore.Append a : batch)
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
			AccountStore.Append a = batch.get(i);
			int[] items = a.getItems() != null ? JournalLines.sorted(a.getItems())
				: ctx.fallbackItems(a.getRecord(), JournalLines.derivedItems(a.getRecord()));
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
		Filepath f = ctx.dir.joinSegment(Months.plainName(month));
		long[] offsets = new long[lines.size()];
		try (AccountLock.Held ignored = ctx.lock.exclusive())
		{
			caches.followIndex();
			boolean created = !f.exists();
			if (!created && JournalFile.endsTorn(f))
			{
				repairTail(f);
			}
			long size = created ? 0 : f.size();
			StringBuilder sb = new StringBuilder(lines.size() * 200);
			if (size == 0)
			{
				sb.append(JournalLines.encode(header(month), ctx.options.now(), null)).append('\n');
			}
			long base = caches.index().streamBase(month, f);
			long pos = size + sb.toString().getBytes(StandardCharsets.UTF_8).length;
			for (int i = 0; i < lines.size(); i++)
			{
				offsets[i] = base + pos;
				String l = lines.get(i);
				sb.append(l).append('\n');
				pos += l.getBytes(StandardCharsets.UTF_8).length + 1;
			}
			JournalFile.append(f, sb.toString().getBytes(StandardCharsets.UTF_8), ctx.options.isFsync());
			if (created)
			{
				caches.journalFilesChanged();
			}
			follower.appended(month, offsets);
		}
		return offsets;
	}

	private HeaderRecord header(YearMonth month)
	{
		return HeaderRecord.builder().version(ctx.options.getSchema()).account(ctx.accountHash).month(month.toString())
			.createdAt(ctx.options.now()).app(ctx.options.getApp()).build();
	}

	/**
	 * Repairs a last line without a newline (a crash mid-write) like every line file ({@link JournalFile}): a complete
	 * record gets its newline, anything else is saved whole to {@code <file>.torn-<epochMs>} and cut, so nothing is
	 * destroyed. The guard must be held exclusive (then no append is in flight, so a fragment can only be a crash
	 * remnant).
	 */
	void repairTail(Filepath plain) throws IOException
	{
		JournalFile.Tail t = JournalFile.repairTail(plain, ctx.options.now());
		if (t == JournalFile.Tail.CLEAN)
		{
			return;
		}
		caches.plainRewritten(plain);
		ctx.health.count(StorageHealth.Event.TORN_TAIL_REPAIRED);
		log.warn("journal {} of account {} had a torn last line ({})", plain.getFileName(), ctx.accountHash,
			t == JournalFile.Tail.COMPLETED ? "a whole record: its newline was added" : "saved aside and cut");
	}
}
