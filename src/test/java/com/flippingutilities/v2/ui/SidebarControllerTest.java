package com.flippingutilities.v2.ui;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.v2.ui.model.ActionResult;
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
}
