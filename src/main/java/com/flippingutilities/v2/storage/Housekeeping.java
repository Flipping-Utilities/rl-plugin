package com.flippingutilities.v2.storage;

import java.io.IOException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;

/**
 * What the writer does when it takes the lease ({@link AccountStore#tryAcquireLease}): removes stale temp files,
 * finishes an interrupted seal, repairs torn tails and checks the index against the sealed files.
 *
 * <p>Ownership: one per store; runs on the thread taking the lease, under the writer lease and the exclusive guard.
 */
final class Housekeeping
{
	/** How old a player's temp file must be before housekeeping removes it (a younger one may be a live write). */
	static final long STALE_PLAYER_TMP_MS = 10 * 60_000L;

	private final StoreContext ctx;
	private final JournalCaches caches;
	private final JournalWriter writer;
	private final Sealer sealer;

	Housekeeping(StoreContext ctx, JournalCaches caches, JournalWriter writer, Sealer sealer)
	{
		this.ctx = ctx;
		this.caches = caches;
		this.writer = writer;
		this.sealer = sealer;
	}

	void run() throws IOException
	{
		if (ctx.isReadOnly())
		{
			return;
		}
		try (AccountLock.Held ignored = ctx.lock.exclusive())
		{
			removeStaleTemps();
			sealer.finishInterruptedSeals();
			for (YearMonth m : caches.listing().months())
			{
				Filepath plain = ctx.dir.joinSegment(Months.plainName(m));
				if (plain.exists())
				{
					writer.repairTail(plain);
				}
			}
			// rebuilds index entries of sealed months whose file doesn't match the index
			caches.index().check(caches.listing().months());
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
		try (Stream<Filepath> files = Dirs.listing(ctx.dir))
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
			ctx.health.count(StorageHealth.Event.STALE_TMP_REMOVED);
		}
	}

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
}
