package com.flippingutilities.v2.ui;

import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Threading and state for the 2.0 sidebar. Data is read on one worker thread and handed to the EDT as immutable
 * snapshots; the EDT only binds values to components (UX budget: under 16 ms per task, logged when exceeded).
 * Loads are coalesced per key: while one is running a second request only marks it dirty, so a burst of price ticks
 * never queues work. Edits run on the worker and come back as a toast with Undo.
 * <p>
 * Loads may run on their own executor (several threads), so one slow query doesn't hold the others back; a key still
 * has at most one load in flight. A result is only shown when the account scope it was read for is still the scope
 * on screen and no {@link #invalidate()} happened since it started; otherwise it is dropped and read again, so a
 * slow query for the previous account never lands under the new account's label.
 * <p>
 * The view state and the account list are the EDT's. A load, edit or undo captures the scope on the thread that starts
 * it (the EDT) and {@link #scope()} returns that copy on the worker while the task runs, so workers never read state the
 * EDT is writing.
 * <p>
 * Nothing a load, edit or undo throws gets past here, an {@link Error} neither (the client's "must be called on client
 * thread" is one): its key is free again, the log has the cause and the user a message.
 */
@Slf4j
public class SidebarController
{
	/** Shown where something couldn't be read. */
	static final String NOT_READ = "This couldn't be loaded. RuneLite's log says why";

	/** EDT tasks slower than this are logged (plan DoD: no EDT task over 16 ms). */
	static final long EDT_BUDGET_NANOS = 16_000_000L;

	private final SidebarSources sources;
	private final SidebarViewState state;
	private final Consumer<SidebarViewState> saver;
	private final Executor worker;
	private final Executor loads;
	private final Executor edt;
	/** Bumped by {@link #invalidate()} (runtime or account switch): results read before it are dropped. */
	private final AtomicLong generation = new AtomicLong();
	private final Map<String, Boolean> running = new HashMap<>();
	private final Map<String, Runnable> pending = new HashMap<>();
	/** The keys whose last load failed: what refreshes every second is logged and told once. EDT. */
	private final Set<String> failing = new HashSet<>();
	/** The scope captured when the task running on this worker thread was started (null: not a sidebar task). */
	private final ThreadLocal<AccountScope> pinned = new ThreadLocal<>();
	/** Latest {@link #loadAsync} request per key: an older answer arriving late is dropped. */
	private final Map<String, AsyncRequest> asyncLatest = new ConcurrentHashMap<>();
	private final AtomicLong asyncRequests = new AtomicLong();
	private volatile List<AccountRef> accounts = Collections.emptyList();
	private Consumer<ActionResult> toaster = r -> { };
	private Runnable afterEdit = () -> { };
	private Runnable onBusy = () -> { };
	/** What a long action is doing, null when none runs. EDT. */
	private String busy;
	private long slowestEdtNanos;

	public SidebarController(SidebarSources sources, SidebarViewState state, Consumer<SidebarViewState> saver,
		Executor worker, Executor edt)
	{
		this(sources, state, saver, worker, worker, edt);
	}

	/**
	 * {@code worker} runs edits, undos and background tasks in order; {@code loads} runs reads (may be a pool, a key
	 * never has two loads in flight).
	 */
	public SidebarController(SidebarSources sources, SidebarViewState state, Consumer<SidebarViewState> saver,
		Executor worker, Executor loads, Executor edt)
	{
		this.sources = sources;
		this.state = state;
		this.saver = saver == null ? s -> { } : saver;
		this.worker = worker;
		this.loads = loads;
		this.edt = edt;
	}

	/** Drops every result still being read (they are read again): call when the data behind the views changes owner. */
	public void invalidate()
	{
		generation.incrementAndGet();
	}

	public SidebarSources sources()
	{
		return sources;
	}

	public SidebarViewState state()
	{
		return state;
	}

	public void save()
	{
		saver.accept(state);
	}

	void onToast(Consumer<ActionResult> toaster)
	{
		this.toaster = toaster;
	}

	/** Shows a toast. EDT. */
	void say(ActionResult r)
	{
		toaster.accept(r);
	}

	/** Called after every edit and undo (refreshes the visible screen). */
	void onAfterEdit(Runnable afterEdit)
	{
		this.afterEdit = afterEdit;
	}

	public List<AccountRef> accounts()
	{
		return accounts;
	}

	void setAccounts(List<AccountRef> accounts)
	{
		this.accounts = accounts;
	}

	/**
	 * The account(s) the views show: the selected one, all of them, or (by default) the logged-in account, falling
	 * back to the only/first known account. Inside a load, edit or undo this is the scope captured when it started.
	 */
	public AccountScope scope()
	{
		AccountScope p = pinned.get();
		return p != null ? p : currentScope();
	}

	private AccountScope currentScope()
	{
		if (state.isAllAccounts())
		{
			return AccountScope.ALL;
		}
		List<AccountRef> list = accounts;
		if (state.getAccountId() != null && list.stream().anyMatch(a -> a.getId().equals(state.getAccountId())))
		{
			return AccountScope.of(state.getAccountId());
		}
		return list.stream().filter(AccountRef::isLoggedIn).findFirst()
			.map(a -> AccountScope.of(a.getId()))
			.orElse(list.isEmpty() ? AccountScope.ALL : AccountScope.of(list.get(0).getId()));
	}

	public AccountRef scopedAccount()
	{
		AccountScope scope = scope();
		return scope.isAll() ? null : accounts.stream().filter(a -> a.getId().equals(scope.getAccountId())).findFirst().orElse(null);
	}

	/** {@link #load(String, Supplier, Consumer, Runnable)} for what has no place of its own for a message: a toast says it. */
	public <T> void load(String key, Supplier<T> work, Consumer<T> apply)
	{
		load(key, work, apply, null);
	}

	/**
	 * Run {@code work} on the worker and {@code apply} its result on the EDT. Requests for a key that is already
	 * loading collapse into one rerun after it finishes. Call on the EDT: the scope is captured here.
	 *
	 * @param failed called on the EDT each time {@code work} or {@code apply} threw (the log has the cause); null: a toast
	 *     says it, the first time
	 */
	public <T> void load(String key, Supplier<T> work, Consumer<T> apply, Runnable failed)
	{
		Runnable task = () -> load(key, work, apply, failed);
		synchronized (running)
		{
			if (Boolean.TRUE.equals(running.get(key)))
			{
				pending.put(key, task);
				return;
			}
			running.put(key, true);
		}
		long gen = generation.get();
		AccountScope asked = currentScope();
		loads.execute(() ->
		{
			T result = null;
			Throwable error = null;
			pinned.set(asked);
			try
			{
				result = work.get();
			}
			catch (Throwable e)
			{
				error = e;
			}
			finally
			{
				pinned.remove();
			}
			T r = result;
			Throwable thrown = error;
			edt.execute(() ->
			{
				// the scope or the data owner changed while this was read: never show it under the new label
				boolean stale = gen != generation.get() || !Objects.equals(asked, currentScope());
				try
				{
					if (thrown != null)
					{
						failed(key, thrown, failed);
					}
					else if (!stale)
					{
						timed(key, () -> apply.accept(r));
						failing.remove(key);
					}
				}
				catch (Throwable e)
				{
					failed(key, e, failed);
				}
				finally
				{
					Runnable again;
					synchronized (running)
					{
						running.put(key, false);
						again = pending.remove(key);
					}
					if (again == null && stale)
					{
						again = task;
					}
					if (again != null)
					{
						again.run();
					}
				}
			});
		});
	}

	private void failed(String key, Throwable e, Runnable tell)
	{
		boolean first = failing.add(key);
		if (first)
		{
			log.warn("sidebar load {} failed", key, e);
		}
		else
		{
			log.debug("sidebar load {} failed again: {}", key, e.toString());
		}
		if (tell != null)
		{
			tell.run();
		}
		else if (first)
		{
			toaster.accept(ActionResult.failed(NOT_READ));
		}
	}

	/** One {@link #loadAsync} request: what was asked, and whether its answer came. */
	private static final class AsyncRequest
	{
		final long token;
		final Object what;
		volatile boolean answered;

		AsyncRequest(long token, Object what)
		{
			this.token = token;
			this.what = what;
		}
	}

	/**
	 * Start a request that is already asynchronous (market prices, the chart) and apply its answer on the EDT, timed
	 * like {@link #load}. Only the latest request per key is applied: an answer for an item or range the user has
	 * already left is dropped. Asking again for the same {@code what} while it is still on its way starts nothing (its
	 * answer is applied), so frequent refreshes never starve a slow request. Market data isn't account data, so the
	 * scope and {@link #invalidate()} don't apply. Call on the EDT; {@code work} must not block (it only starts the
	 * request).
	 *
	 * @param what identifies the request (item id, chart range); equal values ask the same thing
	 * @param failed called on the EDT when the request fails; may be null
	 */
	public <T> void loadAsync(String key, Object what, Supplier<CompletableFuture<T>> work, Consumer<T> apply,
		Consumer<Throwable> failed)
	{
		AsyncRequest req;
		synchronized (asyncLatest)
		{
			AsyncRequest current = asyncLatest.get(key);
			if (current != null && !current.answered && Objects.equals(current.what, what))
			{
				return;
			}
			req = new AsyncRequest(asyncRequests.incrementAndGet(), what);
			asyncLatest.put(key, req);
		}
		CompletableFuture<T> f;
		try
		{
			f = work.get();
		}
		catch (Throwable e)
		{
			f = new CompletableFuture<>();
			f.completeExceptionally(e);
		}
		if (f == null)
		{
			f = CompletableFuture.completedFuture(null);
		}
		f.whenComplete((r, e) -> edt.execute(() ->
		{
			req.answered = true;
			if (asyncLatest.get(key) != req)
			{
				return;
			}
			if (e == null)
			{
				timed(key, () -> apply.accept(r));
				return;
			}
			Throwable cause = e instanceof CompletionException && e.getCause() != null ? e.getCause() : e;
			log.debug("sidebar request {} failed: {}", key, cause.toString());
			if (failed != null)
			{
				timed(key, () -> failed.accept(cause));
			}
		}));
	}

	/** Told on the EDT when {@link #busy} changes. */
	void onBusy(Runnable onBusy)
	{
		this.onBusy = onBusy;
	}

	/** "Backing up…" while a long action runs, whatever page shows; else null. Call on the EDT. */
	public String busy()
	{
		return busy;
	}

	private void setBusy(String busy)
	{
		if (!Objects.equals(busy, this.busy))
		{
			this.busy = busy;
			onBusy.run();
		}
	}

	/** Run an edit on the worker; its toast (with Undo) shows on the EDT, then the views refresh. */
	public void act(Supplier<ActionResult> action)
	{
		act(null, action);
	}

	/** An action that can take seconds: {@code doing} says what it does ({@link #busy}) until its toast shows. */
	public void act(String doing, Supplier<ActionResult> action)
	{
		onWorker(doing, () ->
		{
			try
			{
				return action.get();
			}
			catch (Throwable e)
			{
				log.warn("sidebar action failed", e);
				return ActionResult.failed("That didn't work. Nothing was changed");
			}
		}, r ->
		{
			toaster.accept(r);
			afterEdit.run();
		});
	}

	/** Looks something up on the worker for the page that asked; {@code then} gets it on the EDT, null when it failed. */
	public <T> void ask(String doing, Supplier<T> question, Consumer<T> then)
	{
		onWorker(doing, () ->
		{
			try
			{
				return question.get();
			}
			catch (Throwable e)
			{
				log.warn("sidebar question failed", e);
				return null;
			}
		}, then);
	}

	/** Undo from a toast: runs on the worker, then refreshes. */
	public void undo(Runnable undo)
	{
		onWorker("Undoing…", () ->
		{
			try
			{
				undo.run();
				return ActionResult.done("Undone", null);
			}
			catch (Throwable e)
			{
				// never say "Undone" when it wasn't (review B6)
				log.warn("sidebar undo failed", e);
				String m = e instanceof Error ? null : e.getMessage(); // an exception's words are ours, an error's aren't
				return ActionResult.failed(m == null || m.isEmpty() ? "Couldn't undo that" : "Couldn't undo: " + m);
			}
		}, r ->
		{
			toaster.accept(r);
			afterEdit.run();
		});
	}

	/** {@code work} may not throw. */
	private <T> void onWorker(String doing, Supplier<T> work, Consumer<T> done)
	{
		AccountScope asked = currentScope();
		if (doing != null)
		{
			setBusy(doing);
		}
		worker.execute(() ->
		{
			pinned.set(asked);
			T result;
			try
			{
				result = work.get();
			}
			finally
			{
				pinned.remove();
			}
			edt.execute(() ->
			{
				if (doing != null)
				{
					setBusy(null);
				}
				done.accept(result);
			});
		});
	}

	/** Run on the worker without a result (e.g. saving state). */
	public void background(Runnable r)
	{
		worker.execute(Safely.safely("saving what the sidebar shows", r));
	}

	private void timed(String key, Runnable r)
	{
		long t0 = System.nanoTime();
		r.run();
		long took = System.nanoTime() - t0;
		slowestEdtNanos = Math.max(slowestEdtNanos, took);
		if (took > EDT_BUDGET_NANOS)
		{
			log.debug("sidebar: applying {} took {} ms on the EDT", key, took / 1_000_000);
		}
	}

	/** Slowest EDT apply so far (tests, self-check). */
	public long slowestEdtNanos()
	{
		return slowestEdtNanos;
	}
}
