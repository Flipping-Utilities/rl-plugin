package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * When {@link V2Runtime} couldn't start (its constructor or {@code start()} threw), the session's offers would be lost:
 * 1.x no longer writes its file (WP1). This keeps them in {@code accounts/.pending/<hash>/<client id>.json}, the files
 * a running 2.0 folds when the account opens ({@link PreAccountStore}), with nothing else of the runtime. Its client id
 * is its own, so the next start takes the files as another client's and records them exactly once.
 * <p>
 * Calls return at once; the writes run on a thread of their own.
 */
@Slf4j
public final class PendingRecorder implements AutoCloseable
{
	private final PreAccountStore pre;
	private final ExecutorService thread = Executors.newSingleThreadExecutor(r ->
	{
		Thread t = new Thread(r, "flipping-pending");
		t.setDaemon(true);
		return t;
	});

	public PendingRecorder(Filepath gameRoot)
	{
		String clientId = "nostart-" + Long.toString(System.currentTimeMillis(), 36) + "-"
			+ Integer.toString(java.util.concurrent.ThreadLocalRandom.current().nextInt(1 << 30), 36);
		this.pre = new PreAccountStore(gameRoot.joinSegment(ProfileStore.ACCOUNTS_DIR), clientId, StoreOptions.defaults());
	}

	public void observe(String hash, TradeRecord t, long atMin, long atMax, Quality q)
	{
		run(() -> pre.add(hash, t, atMin, atMax, q));
	}

	public void loginSlots(String hash, List<SlotSnapshot> slots, long at)
	{
		List<SlotSnapshot> copy = new ArrayList<>(slots);
		run(() -> pre.slots(hash, copy, at));
	}

	private void run(Runnable r)
	{
		try
		{
			thread.execute(() ->
			{
				try
				{
					r.run();
				}
				catch (RuntimeException e)
				{
					log.warn("couldn't keep an offer for 2.0's next start", e);
				}
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			log.warn("an offer after the stop isn't kept", e);
		}
	}

	/** Waits for the writes queued so far. */
	@Override
	public void close()
	{
		thread.shutdown();
		try
		{
			if (!thread.awaitTermination(10, TimeUnit.SECONDS))
			{
				log.warn("offers kept for 2.0's next start were still being written at the stop");
			}
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
		}
	}
}
