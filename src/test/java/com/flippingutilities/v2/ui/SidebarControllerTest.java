package com.flippingutilities.v2.ui;

import com.flippingutilities.Logged;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import java.util.Arrays;
import java.util.Collections;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

public class SidebarControllerTest
{
	/** Runs queued tasks only when told to. */
	static final class Manual implements Executor
	{
		final Deque<Runnable> tasks = new ArrayDeque<>();

		@Override
		public void execute(Runnable r)
		{
			tasks.add(r);
		}

		void runAll()
		{
			while (!tasks.isEmpty())
			{
				tasks.poll().run();
			}
		}
	}

	private final Manual worker = new Manual();
	private final Manual edt = new Manual();
	private final SidebarController ctl = new SidebarController(SidebarSources.builder().build(), new SidebarViewState(),
		null, worker, edt);

	@Test
	public void loadsForTheSameKeyCoalesceIntoOneRerun()
	{
		AtomicInteger runs = new AtomicInteger();
		List<Integer> applied = new ArrayList<>();
		ctl.load("trade", runs::incrementAndGet, applied::add);
		ctl.load("trade", runs::incrementAndGet, applied::add);
		ctl.load("trade", runs::incrementAndGet, applied::add);
		assertEquals(1, worker.tasks.size());
		worker.runAll();
		edt.runAll(); // applies the first result, then queues exactly one rerun
		worker.runAll();
		edt.runAll();
		assertEquals(2, runs.get());
		assertEquals(2, applied.size());
	}

	@Test
	public void differentKeysLoadIndependently()
	{
		ctl.load("a", () -> 1, v -> { });
		ctl.load("b", () -> 2, v -> { });
		assertEquals(2, worker.tasks.size());
	}

	@Test
	public void aFailedLoadDoesNotWedgeItsKey()
	{
		ctl.load("x", () ->
		{
			throw new IllegalStateException("boom");
		}, v -> { });
		worker.runAll();
		edt.runAll();
		AtomicInteger applied = new AtomicInteger();
		ctl.load("x", () -> 1, v -> applied.incrementAndGet());
		worker.runAll();
		edt.runAll();
		assertEquals(1, applied.get());
	}

	/** What the client throws at a call off its thread: an Error, not an exception. The search stayed blank for good. */
	private static <T> T offTheClientThread()
	{
		throw new AssertionError("must be called on client thread");
	}

	private void runAll()
	{
		while (!worker.tasks.isEmpty() || !edt.tasks.isEmpty())
		{
			worker.runAll();
			edt.runAll();
		}
	}

	@Test
	public void anErrorFreesTheKeyAndTellsTheUserOnce()
	{
		List<ActionResult> toasts = new ArrayList<>();
		ctl.onToast(toasts::add);
		List<Integer> applied = new ArrayList<>();
		ctl.load("x", SidebarControllerTest::<Integer>offTheClientThread, applied::add);
		ctl.load("x", SidebarControllerTest::<Integer>offTheClientThread, applied::add); // asked again meanwhile
		runAll();
		assertEquals(Collections.singletonList(ActionResult.failed(SidebarController.NOT_READ)), toasts);
		ctl.load("x", () -> 1, applied::add);
		runAll();
		assertEquals(Collections.singletonList(1), applied);
		ctl.load("x", SidebarControllerTest::<Integer>offTheClientThread, applied::add);
		runAll();
		assertEquals("it worked in between: said again", 2, toasts.size());
	}

	@Test
	public void aPageThatHasItsOwnMessageGetsEveryFailureAndNoToast()
	{
		List<ActionResult> toasts = new ArrayList<>();
		ctl.onToast(toasts::add);
		AtomicInteger failed = new AtomicInteger();
		ctl.load("x", SidebarControllerTest::<Integer>offTheClientThread, v -> { }, failed::incrementAndGet);
		runAll();
		// showing it can fail too
		ctl.load("x", () -> 1, v -> SidebarControllerTest.<Integer>offTheClientThread(), failed::incrementAndGet);
		runAll();
		assertEquals(2, failed.get());
		assertTrue(toasts.isEmpty());
		List<Integer> applied = new ArrayList<>();
		ctl.load("x", () -> 1, applied::add, failed::incrementAndGet);
		runAll();
		assertEquals(Collections.singletonList(1), applied);
	}

	@Test
	public void anErrorEndsAnActionAnUndoAndAQuestion()
	{
		List<ActionResult> toasts = new ArrayList<>();
		ctl.onToast(toasts::add);
		ctl.act("Backing up…", SidebarControllerTest::<ActionResult>offTheClientThread);
		assertEquals("Backing up…", ctl.busy());
		runAll();
		assertEquals(null, ctl.busy());
		ctl.undo(SidebarControllerTest::<ActionResult>offTheClientThread);
		runAll();
		assertEquals(null, ctl.busy());
		assertEquals(Arrays.asList("That didn't work. Nothing was changed", "Couldn't undo that"),
			toasts.stream().map(ActionResult::getMessage).collect(java.util.stream.Collectors.toList()));
		List<Integer> answers = new ArrayList<>();
		ctl.ask("Reading…", SidebarControllerTest::<Integer>offTheClientThread, answers::add);
		runAll();
		assertEquals(Collections.singletonList(null), answers);
		assertEquals(null, ctl.busy());
		List<Throwable> failed = new ArrayList<>();
		ctl.loadAsync("quote", 1, SidebarControllerTest::<java.util.concurrent.CompletableFuture<Integer>>offTheClientThread, answers::add, failed::add);
		runAll();
		assertEquals(1, failed.size());
	}

	@Test
	public void actionsToastThenRefreshAndUndoRuns()
	{
		List<ActionResult> toasts = new ArrayList<>();
		AtomicInteger refreshes = new AtomicInteger();
		AtomicInteger undone = new AtomicInteger();
		ctl.onToast(toasts::add);
		ctl.onAfterEdit(refreshes::incrementAndGet);
		ctl.act(() -> ActionResult.done("Moved", undone::incrementAndGet));
		worker.runAll();
		edt.runAll();
		assertEquals("Moved", toasts.get(0).getMessage());
		assertEquals(1, refreshes.get());
		ctl.undo(toasts.get(0).getUndo());
		worker.runAll();
		edt.runAll();
		assertEquals(1, undone.get());
		assertEquals("Undone", toasts.get(1).getMessage());
		assertEquals(2, refreshes.get());
	}

	@Test
	public void aThrowingActionBecomesAFailedToast()
	{
		List<ActionResult> toasts = new ArrayList<>();
		ctl.onToast(toasts::add);
		ctl.act(() ->
		{
			throw new IllegalStateException("boom");
		});
		worker.runAll();
		edt.runAll();
		assertFalse(toasts.get(0).isOk());
		assertTrue(toasts.get(0).getMessage().contains("Nothing was changed"));
	}

	private static AccountRef account(String id, boolean loggedIn)
	{
		return new AccountRef(id, id, Collections.emptyList(), loggedIn);
	}

	/**
	 * After a restart the sidebar starts on the first account; a slow query for it must not land under the label of
	 * the account that logs in meanwhile (seen in the client during the W4 first pass).
	 */
	@Test
	public void aSlowResultForThePreviousAccountIsDroppedAndReadAgain()
	{
		ctl.setAccounts(Arrays.asList(account("A", false), account("B", false)));
		List<String> applied = new ArrayList<>();
		ctl.load("profit", () -> "profit of " + ctl.scope().getAccountId(), applied::add);
		worker.runAll(); // read for A
		ctl.setAccounts(Arrays.asList(account("A", false), account("B", true))); // B logs in, the label follows
		assertEquals(AccountScope.of("B"), ctl.scope());
		edt.runAll(); // A's result is stale: dropped, read again
		assertTrue(applied.isEmpty());
		worker.runAll();
		edt.runAll();
		assertEquals(Collections.singletonList("profit of B"), applied);
	}

	@Test
	public void anInvalidateDropsResultsReadBeforeIt()
	{
		List<Integer> applied = new ArrayList<>();
		AtomicInteger reads = new AtomicInteger();
		ctl.load("profit", reads::incrementAndGet, applied::add);
		worker.runAll();
		ctl.invalidate(); // another runtime
		edt.runAll();
		assertTrue(applied.isEmpty());
		worker.runAll();
		edt.runAll();
		assertEquals(Collections.singletonList(2), applied);
	}

	@Test
	public void aResultForTheSameScopeIsShown()
	{
		ctl.setAccounts(Arrays.asList(account("A", true)));
		List<String> applied = new ArrayList<>();
		ctl.load("profit", () -> "p", applied::add);
		worker.runAll();
		ctl.setAccounts(Arrays.asList(account("A", true), account("B", false))); // same scope, new list
		edt.runAll();
		assertEquals(Collections.singletonList("p"), applied);
		assertTrue(worker.tasks.isEmpty());
	}

	/** Reads run on their own executor: a slow read never queues behind an edit, nor another key's read. */
	@Test
	public void readsRunOnTheirOwnExecutor()
	{
		Manual edits = new Manual();
		Manual reads = new Manual();
		SidebarController c = new SidebarController(SidebarSources.builder().build(), new SidebarViewState(), null, edits,
			reads, edt);
		c.load("profit", () -> 1, v -> { });
		c.load("item", () -> 2, v -> { });
		c.act(() -> ActionResult.done("Moved", null));
		assertEquals(2, reads.tasks.size());
		assertEquals(1, edits.tasks.size());
	}

	/** A load reads the scope that was on screen when it started, even if the EDT changes the state meanwhile. */
	@Test
	public void aLoadReadsTheScopeCapturedWhenItStarted()
	{
		ctl.setAccounts(Arrays.asList(account("A", true), account("B", false)));
		List<String> read = new ArrayList<>();
		ctl.load("profit", () -> read.add(ctl.scope().getAccountId()), v -> { });
		ctl.state().setAccountId("B"); // the user picks B before the read thread gets to it
		worker.runAll();
		assertEquals(Collections.singletonList("A"), read);
		assertEquals(AccountScope.of("B"), ctl.scope());
	}

	@Test
	public void anEditUsesTheScopeOfWhenItWasClicked()
	{
		ctl.setAccounts(Arrays.asList(account("A", true), account("B", false)));
		List<String> edited = new ArrayList<>();
		ctl.act(() ->
		{
			edited.add(ctl.scope().getAccountId());
			return ActionResult.done("ok", null);
		});
		ctl.state().setAccountId("B");
		worker.runAll();
		assertEquals(Collections.singletonList("A"), edited);
	}

	@Test
	public void loadAsyncAppliesOnlyTheLatestAnswerPerKey()
	{
		java.util.concurrent.CompletableFuture<String> first = new java.util.concurrent.CompletableFuture<>();
		java.util.concurrent.CompletableFuture<String> second = new java.util.concurrent.CompletableFuture<>();
		List<String> applied = new ArrayList<>();
		ctl.loadAsync("chart", "1d", () -> first, applied::add, null);
		ctl.loadAsync("chart", "1w", () -> second, applied::add, null);
		second.complete("1w");
		first.complete("1d"); // the range the user already left answers late
		edt.runAll();
		assertEquals(Collections.singletonList("1w"), applied);
	}

	@Test
	public void loadAsyncReportsFailuresOnTheEdt()
	{
		java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
		List<String> applied = new ArrayList<>();
		List<Throwable> failed = new ArrayList<>();
		ctl.loadAsync("quote", 4151, () -> f, applied::add, failed::add);
		f.completeExceptionally(new IllegalStateException("offline"));
		assertTrue(failed.isEmpty());
		edt.runAll();
		assertTrue(applied.isEmpty());
		assertEquals("offline", failed.get(0).getMessage());
	}

	/** Refreshes ask for the same quote every second: a slow answer is applied instead of being replaced forever. */
	@Test
	public void loadAsyncCoalescesTheSameRequestWhileItIsOnItsWay()
	{
		java.util.concurrent.CompletableFuture<String> slow = new java.util.concurrent.CompletableFuture<>();
		AtomicInteger started = new AtomicInteger();
		List<String> applied = new ArrayList<>();
		for (int i = 0; i < 3; i++)
		{
			ctl.loadAsync("quote", 4151, () ->
			{
				started.incrementAndGet();
				return slow;
			}, applied::add, null);
		}
		assertEquals(1, started.get());
		slow.complete("q");
		edt.runAll();
		assertEquals(Collections.singletonList("q"), applied);
		ctl.loadAsync("quote", 4151, () ->
		{
			started.incrementAndGet();
			return java.util.concurrent.CompletableFuture.completedFuture("q2");
		}, applied::add, null);
		edt.runAll();
		assertEquals(2, started.get());
		assertEquals(Arrays.asList("q", "q2"), applied);
	}

	/** "Backing up…" ends and the toast comes, or the sidebar would show it until the next start. */
	@Test
	public void anErrorInAnActionEndsIt()
	{
		List<ActionResult> toasts = new ArrayList<>();
		ctl.onToast(toasts::add);
		List<String> answers = new ArrayList<>();
		try (Logged log = new Logged())
		{
			ctl.act("Backing up…", () ->
			{
				throw new NoClassDefFoundError("sidebar action boom");
			});
			ctl.<String>ask("Reading…", () ->
			{
				throw new AssertionError("sidebar question boom");
			}, answers::add);
			ctl.undo(() ->
			{
				throw new AssertionError("sidebar undo boom");
			});
			ctl.background(() ->
			{
				throw new AssertionError("sidebar save boom");
			});
			worker.runAll();
			edt.runAll();
			for (String what : new String[]{"action", "question", "undo", "save"})
			{
				assertEquals(what, 1, log.count("sidebar " + what + " boom"));
			}
		}
		assertEquals(null, ctl.busy());
		assertFalse(toasts.get(0).isOk());
		assertFalse(toasts.get(1).isOk());
		assertEquals(Collections.singletonList((String) null), answers);
		ctl.act(() -> ActionResult.done("Moved", null));
		worker.runAll();
		edt.runAll();
		assertTrue(toasts.get(2).isOk());
	}
}
