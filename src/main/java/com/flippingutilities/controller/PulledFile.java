package com.flippingutilities.controller;

import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.sync.SyncV2Engine;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.function.LongSupplier;
import lombok.RequiredArgsConstructor;
import net.runelite.client.util.Filepath;

/**
 * When this PC last had everything the site has ({@code accounts/sync-v2.pulled}: epoch ms, when that round began). One client
 * of a PC syncs for all of them; the others read here whether a pull since their login is over.
 */
@RequiredArgsConstructor
final class PulledFile
{
	static final String NAME = "sync-v2.pulled";
	/** A time older than this: the client that syncs has stopped, or can't reach the site. */
	static final long RECENTLY_MS = 3 * SyncV2Engine.SYNC_INTERVAL_MS;
	private static final long LOOK_MS = 500;

	interface Repeat
	{
		/** Runs it every {@code everyMs}, or once at once when 0; null when that can't be done any more. */
		ScheduledFuture<?> every(Runnable r, long everyMs);
	}

	private final Filepath accountsDir;
	private final LongSupplier clock;
	private long written;

	/** Sync thread. */
	void write(long at) throws IOException
	{
		if (at > 0 && at != written)
		{
			AtomicFiles.write(accountsDir, NAME, String.valueOf(at).getBytes(StandardCharsets.UTF_8), false);
			written = at;
		}
	}

	/** 0 when it never was, or can't be read. */
	long read()
	{
		try
		{
			Filepath f = accountsDir.joinSegment(NAME);
			return f.exists() ? Long.parseLong(new String(AtomicFiles.read(f), StandardCharsets.UTF_8).trim()) : 0;
		}
		catch (IOException | RuntimeException e)
		{
			return 0;
		}
	}

	/**
	 * Completes once a pull that began after now is over, or at once when nobody syncs here just now. The client that does sees
	 * this login within seconds (its look at the logins), and syncs because of it. Reads the file on {@code repeat}'s thread only.
	 */
	CompletableFuture<Void> next(Repeat repeat)
	{
		long asked = clock.getAsLong();
		CompletableFuture<Void> f = new CompletableFuture<>();
		if (repeat.every(() ->
		{
			if (asked - read() > RECENTLY_MS)
			{
				f.complete(null);
			}
		}, 0) == null)
		{
			return null;
		}
		ScheduledFuture<?> look = repeat.every(() ->
		{
			if (read() >= asked || clock.getAsLong() - asked > RECENTLY_MS)
			{
				f.complete(null);
			}
		}, LOOK_MS);
		if (look == null)
		{
			return null;
		}
		f.whenComplete((v, e) -> look.cancel(false));
		return f;
	}
}
