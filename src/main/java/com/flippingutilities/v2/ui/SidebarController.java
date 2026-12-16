package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Threading and state for the 2.0 sidebar. Data is read on one worker thread and handed to the EDT as immutable
 * snapshots; the EDT only binds values to components (UX budget: under 16 ms per task, logged when exceeded).
 * Loads are coalesced per key: while one is running a second request only marks it dirty, so a burst of price ticks
 * never queues work. Edits run on the worker and come back as a toast with Undo.
 */
@Slf4j
public class SidebarController
{
	/** EDT tasks slower than this are logged (plan DoD: no EDT task over 16 ms). */
	static final long EDT_BUDGET_NANOS = 16_000_000L;

	private final SidebarSources sources;
	private final SidebarViewState state;
	private final Consumer<SidebarViewState> saver;
	private final Executor worker;
	private final Executor edt;
	private final Map<String, Boolean> running = new HashMap<>();
	private final Map<String, Runnable> pending = new HashMap<>();
	private volatile List<AccountRef> accounts = Collections.emptyList();
	private Consumer<ActionResult> toaster = r -> { };
	private Runnable afterEdit = () -> { };
	private long slowestEdtNanos;

	public SidebarController(SidebarSources sources, SidebarViewState state, Consumer<SidebarViewState> saver,
		Executor worker, Executor edt)
	{
		this.sources = sources;
		this.state = state;
		this.saver = saver == null ? s -> { } : saver;
		this.worker = worker;
		this.edt = edt;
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
	 * back to the only/first known account.
	 */
	public AccountScope scope()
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

	/**
	 * Run {@code work} on the worker and {@code apply} its result on the EDT. Requests for a key that is already
	 * loading collapse into one rerun after it finishes.
	 */
	public <T> void load(String key, Supplier<T> work, Consumer<T> apply)
	{
		Runnable task = () -> load(key, work, apply);
		synchronized (running)
		{
			if (Boolean.TRUE.equals(running.get(key)))
			{
				pending.put(key, task);
				return;
			}
			running.put(key, true);
		}
		worker.execute(() ->
		{
			T result = null;
			Throwable error = null;
			try
			{
				result = work.get();
			}
			catch (RuntimeException e)
			{
				error = e;
				log.warn("sidebar load {} failed", key, e);
			}
			T r = result;
			boolean ok = error == null;
			edt.execute(() ->
			{
				try
				{
					if (ok)
					{
						timed(key, () -> apply.accept(r));
					}
				}
				finally
				{
					Runnable again;
					synchronized (running)
					{
						running.put(key, false);
						again = pending.remove(key);
					}
					if (again != null)
					{
						again.run();
					}
				}
			});
		});
	}

	/** Run an edit on the worker; its toast (with Undo) shows on the EDT, then the views refresh. */
	public void act(Supplier<ActionResult> action)
	{
		worker.execute(() ->
		{
			ActionResult result;
			try
			{
				result = action.get();
			}
			catch (RuntimeException e)
			{
				log.warn("sidebar action failed", e);
				result = ActionResult.failed("That didn't work. Nothing was changed");
			}
			ActionResult r = result;
			edt.execute(() ->
			{
				toaster.accept(r);
				afterEdit.run();
			});
		});
	}

	/** Undo from a toast: runs on the worker, then refreshes. */
	public void undo(Runnable undo)
	{
		worker.execute(() ->
		{
			ActionResult r;
			try
			{
				undo.run();
				r = ActionResult.done("Undone", null);
			}
			catch (RuntimeException e)
			{
				// never say "Undone" when it wasn't (review B6)
				log.warn("sidebar undo failed", e);
				String m = e.getMessage();
				r = ActionResult.failed(m == null || m.isEmpty() ? "Couldn't undo that" : "Couldn't undo: " + m);
			}
			ActionResult shown = r;
			edt.execute(() ->
			{
				toaster.accept(shown);
				afterEdit.run();
			});
		});
	}

	/** Run on the worker without a result (e.g. saving state). */
	public void background(Runnable r)
	{
		worker.execute(r);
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
