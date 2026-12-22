package com.flippingutilities.controller;

import com.flippingutilities.utilities.Safely;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import lombok.extern.slf4j.Slf4j;

/**
 * The plugin's own thread for blocking file work: 1.x saves and reloads and the account-file poll. None of it may run on
 * the client thread or the EDT (both freeze the game or the UI), nor on RuneLite's scheduler, a single thread shared by
 * every plugin. Created in startUp; {@link #close} lets queued work finish, drops delayed and periodic tasks, and the
 * thread ends once it is idle. A daemon thread, so it never holds up the client's exit.
 */
@Slf4j
final class PluginIo
{
	static final String THREAD_NAME = "flipping-io";

	private final ScheduledThreadPoolExecutor executor;

	PluginIo()
	{
		executor = new ScheduledThreadPoolExecutor(1, r ->
		{
			Thread t = new Thread(r, THREAD_NAME);
			t.setDaemon(true);
			return t;
		});
		executor.setExecuteExistingDelayedTasksAfterShutdownPolicy(false);
		executor.setContinueExistingPeriodicTasksAfterShutdownPolicy(false);
		executor.setRemoveOnCancelPolicy(true);
	}

	/** For periodic and delayed tasks (the account-file poll, the periodic save). Tasks must not throw. */
	ScheduledExecutorService scheduler()
	{
		return executor;
	}

	/**
	 * Runs the task on the IO thread. The future completes (never exceptionally) once it ran or failed; at once when the
	 * thread is closed, in which case the task doesn't run.
	 */
	CompletableFuture<Void> submit(String what, Runnable task)
	{
		CompletableFuture<Void> done = new CompletableFuture<>();
		try
		{
			executor.execute(() ->
			{
				try
				{
					Safely.run(what, task);
				}
				finally
				{
					done.complete(null);
				}
			});
		}
		catch (RejectedExecutionException e)
		{
			log.warn("not {}: the plugin's IO thread is closed", what);
			done.complete(null);
		}
		return done;
	}

	boolean isClosed()
	{
		return executor.isShutdown();
	}

	/**
	 * Lets the work queued so far finish, then the thread ends. Delayed and periodic tasks are dropped. Never blocks.
	 *
	 * @return completes once the queued work is done
	 */
	CompletableFuture<Void> close()
	{
		CompletableFuture<Void> drained = submit("finishing the queued file work", () ->
		{
		});
		executor.shutdown();
		return drained;
	}
}
