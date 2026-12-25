package com.flippingutilities.v2.unresolved;

import com.flippingutilities.Logged;
import com.flippingutilities.v2.ledger.InMemoryLedgerStore;
import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.ui.model.AccountScope;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.Test;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static com.flippingutilities.v2.unresolved.UnresolvedReviewRegressionTest.state;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Answers are all or nothing (an answer with its rule, an undo from "Resolved this month"), incremental passes rescan
 * what a change can affect and no more, background bulk failures reach the caller, and one run on real threads.
 */
public class UnresolvedAnswersAndPassesTest
{
	static final int BAR = 2361, DAGGER = 1211, SWORD = 1287, BREW4 = 6685, BREW3 = 6687, WHIP = 4151, BOW = 20997;

	// ------------------------------------------------------------------ atomic answers

	/** "Always do this…" whose rule can't be written: the answer is taken back, the row stays, nothing changed. */
	@Test
	public void answerWithAFailedRuleIsTakenBack()
	{
		UnresolvedReviewRegressionTest.FailingStore store = new UnresolvedReviewRegressionTest.FailingStore();
		UnresolvedKit k = new UnresolvedKit(store);
		String bow = k.buy(A, BOW, 2, 1_400_000_000L, T);
		k.move(A, BOW, bow, 2, Pool.PERSONAL, T + H);
		k.sell(A, BOW, 1, 1_480_000_000L, T + 10 * D);
		k.scan();
		Suggestion s = k.service.view().getSuggestions().get(0);
		assertEquals("kept", s.getGuessChoice());
		String before = state(k);
		long live = countLive(k);
		store.failAfter.set(1); // the answer is written, the rule fails
		try
		{
			k.service.accept(s.getKey(), "kept", null, true, false);
			fail("the rule can't be written");
		}
		catch (UnresolvedService.AnswerException expected)
		{
			assertTrue(expected.getMessage(), expected.getMessage().contains("Nothing was changed"));
		}
		assertEquals(before, state(k));
		assertNotNull("the row stays", k.service.view().get(s.getKey()));
		assertEquals("no answer and no rule stand", live, countLive(k));
		// once the store works again the same answer goes through, with its rule
		UnresolvedService.Applied a = k.service.accept(s.getKey(), "kept", null, true, false);
		assertEquals(2, a.getBatches().size());
		assertNull(k.service.view().get(s.getKey()));
	}

	private static long countLive(UnresolvedKit k)
	{
		return k.engine.snapshot().getAnswers().stream().filter(d -> d.getRevertedAt() == null).count();
	}

	/** An undo from "Resolved this month" that fails changes nothing; one that works brings the row back right away. */
	@Test
	public void undoResolvedIsAtomicAndRescans()
	{
		UnresolvedReviewRegressionTest.FailingStore store = new UnresolvedReviewRegressionTest.FailingStore();
		UnresolvedKit k = new UnresolvedKit(store);
		k.buy(A, 11802, 1, 14_000_000L, T);
		k.sell(A, 11802, 1, 15_000_000L, T + H);
		k.sell(A, 11802, 1, 15_300_000L, T + D);
		k.scan();
		Suggestion s = k.service.view().getSuggestions().get(0);
		k.service.accept(s.getKey(), AnswerId.COST, "14.2m", false, false);
		k.scan();
		assertNull(k.service.view().get(s.getKey()));
		String answered = state(k);
		UnresolvedService.Resolved r = k.service.recentAnswers(AccountScope.of(A)).get(0);
		store.failAfter.set(0);
		try
		{
			k.service.undoResolved(Collections.singletonList(r));
			fail("the undo can't be written");
		}
		catch (UnresolvedService.AnswerException expected)
		{
			assertTrue(expected.getMessage(), expected.getMessage().contains("Nothing was changed"));
		}
		assertEquals(answered, state(k));
		assertNull(k.service.view().get(s.getKey()));
		k.service.undoResolved(Collections.singletonList(k.service.recentAnswers(AccountScope.of(A)).get(0)));
		assertNotNull("back in the list without waiting for another pass", k.service.view().get(s.getKey()));
		assertTrue(k.unresolvedValue(A) > 0);
	}

	/** A cost entered on a PC whose clock is ahead, or in the same millisecond: taking the answer back counts, also elsewhere. */
	@Test
	public void theUndoOfACostComesAfterTheCost()
	{
		for (long back : new long[]{0, 10 * 60_000L})
		{
			UnresolvedKit k = new UnresolvedKit();
			k.buy(A, 11802, 1, 14_000_000L, T);
			k.sell(A, 11802, 1, 15_000_000L, T + H);
			k.sell(A, 11802, 1, 15_300_000L, T + D);
			k.scan();
			Suggestion s = k.service.view().getSuggestions().get(0);
			k.service.accept(s.getKey(), AnswerId.COST, "14.2m", false, false);
			k.scan();
			assertEquals(0, k.unresolvedValue(A));
			k.clock.addAndGet(-back);
			k.service.undoResolved(k.service.recentAnswers(AccountScope.of(A)));
			List<Long> edits = new java.util.ArrayList<>();
			k.engine.itemHistory(A, 11802).join().getFacts().forEach(f -> {
				if (f.getRecord() instanceof MovementRecord)
				{
					edits.add(((MovementRecord) f.getRecord()).getModifiedAt());
				}
			});
			assertEquals("entered and deleted", 2, edits.size());
			assertTrue(back + ": " + edits, edits.get(1) > edits.get(0));
			k.engine.rebuild(A).join();
			k.scan();
			assertTrue(back + ": asked again", k.unresolvedValue(A) > 0);
			assertNotNull(k.service.view().get(s.getKey()));
		}
	}

	// ------------------------------------------------------------------ incremental passes

	/**
	 * A change to an input rescans the products whose scan read it (a sale with no buy looks for the recipe's inputs),
	 * not every product of the input, and not unrelated items.
	 */
	@Test
	public void incrementalRescansOnlyWhatReadTheChangedItem()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, BAR, 1, 2_000L, T);
		String dagger = k.sell(A, DAGGER, 1, 3_000L, T + 5 * H);
		// a product of the bar sold with its own buy: its scan never looks at bars
		k.buy(A, SWORD, 1, 3_500L, T + H);
		k.sell(A, SWORD, 1, 4_000L, T + 2 * H);
		// an unrelated decant
		k.buy(A, BREW3, 8, 6_000L, T);
		k.sell(A, BREW4, 3, 9_000L, T + H);
		k.scan();
		Suggestion d = k.service.view().get("recipe:" + DAGGER + ":" + dagger);
		assertNotNull(d);
		assertEquals(Confidence.SURE, d.getConfidence());
		// the bar is sold: the dagger's guess has no bar left to use
		k.sell(A, BAR, 1, 2_100L, T + 6 * H);
		k.service.incremental(k.engine.snapshot());
		assertTrue(k.service.lastIncremental().toString(), k.service.lastIncremental().contains(BAR));
		assertTrue("the dagger's scan read the bar", k.service.lastIncremental().contains(DAGGER));
		assertFalse("the sword's didn't", k.service.lastIncremental().contains(SWORD));
		assertFalse(k.service.lastIncremental().contains(BREW4));
		Suggestion after = k.service.view().get("recipe:" + DAGGER + ":" + dagger);
		assertTrue(after == null || after.getConfidence() != Confidence.SURE);
	}

	/** A sale skipped as produced (nothing bought) becomes a recipe guess when an input bought before it arrives late. */
	@Test
	public void lateInputTurnsASkippedSaleIntoARecipeGuess()
	{
		UnresolvedKit k = new UnresolvedKit();
		String dagger = k.sell(A, DAGGER, 1, 3_000L, T + 5 * H);
		k.scan();
		assertTrue(k.service.view().getSuggestions().isEmpty());
		k.buy(A, BAR, 1, 2_000L, T + H); // recorded later, bought before the sale
		k.service.incremental(k.engine.snapshot());
		assertTrue(k.service.lastIncremental().contains(DAGGER));
		assertNotNull(k.service.view().get("recipe:" + DAGGER + ":" + dagger));
	}

	/**
	 * Long-held rows of an item that didn't change follow the claims of another item's guesses: a late sale's recipe
	 * guess takes one of two old bars, so the bars' long-held row drops to one.
	 */
	@Test
	public void longHeldRowsFollowClaimsOfOtherItems()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, BAR, 2, 2_000L, T - 40 * D);
		k.scan();
		Suggestion held = longHeld(k, BAR);
		assertNotNull(held);
		assertEquals(2, held.getQty());
		k.sell(A, DAGGER, 1, 3_000L, T - 39 * D); // a late sale made from one of them
		k.service.incremental(k.engine.snapshot());
		assertFalse("the bars themselves didn't change", k.service.lastIncremental().contains(BAR));
		assertNotNull(row(k, DAGGER, Det.RECIPE));
		held = longHeld(k, BAR);
		assertNotNull(held);
		assertEquals(1, held.getQty());
	}

	/** Lots age into long-held with time alone: an incremental pass an hour or more later looks at every item again. */
	@Test
	public void longHeldRowsAgeInWithoutChanges()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, WHIP, 1, 1_700_000L, T - 29 * D);
		k.scan();
		assertNull(longHeld(k, WHIP));
		k.clock.set(T + 2 * D);
		k.buy(A, 11802, 1, 14_000_000L, T + 2 * D); // something else changes
		k.service.incremental(k.engine.snapshot());
		assertFalse(k.service.lastIncremental().contains(WHIP));
		assertNotNull(longHeld(k, WHIP));
	}

	static Suggestion longHeld(UnresolvedKit k, int item)
	{
		return row(k, item, Det.STALE);
	}

	static Suggestion row(UnresolvedKit k, int item, String detector)
	{
		for (Suggestion s : k.service.view().getSuggestions())
		{
			if (s.getItemId() == item && detector.equals(s.getDetector()))
			{
				return s;
			}
		}
		return null;
	}

	// ------------------------------------------------------------------ background bulk answers, threads

	/** A background bulk answer that fails before writing anything hands the failure to its callback (for a toast). */
	@Test(timeout = 30_000)
	public void backgroundBulkFailureReachesTheCallback() throws Exception
	{
		UnresolvedKit k = new UnresolvedKit();
		UnresolvedService svc = new UnresolvedService(k.engine, k.options().inline(false).backgroundBulk(0).build());
		try
		{
			k.buy(A, 11802, 1, 14_000_000L, T);
			k.sell(A, 11802, 1, 15_000_000L, T + H);
			k.sell(A, 11802, 1, 15_300_000L, T + D);
			svc.fullPass();
			List<Suggestion> rows = svc.suggestions(AccountScope.ALL, null);
			assertFalse(rows.isEmpty());
			assertTrue(svc.runsInBackground(rows.size()));
			CountDownLatch done = new CountDownLatch(1);
			AtomicReference<UnresolvedService.Applied> applied = new AtomicReference<>();
			AtomicReference<RuntimeException> failure = new AtomicReference<>();
			svc.bulkAsync(rows, s -> {
				throw new IllegalStateException("boom");
			}, "Sorting out", (a, e) -> {
				applied.set(a);
				failure.set(e);
				done.countDown();
			});
			assertTrue(done.await(20, TimeUnit.SECONDS));
			assertNull(applied.get());
			assertEquals("boom", failure.get().getMessage());
			assertNull("its progress is gone", svc.getBulkProgress());
		}
		finally
		{
			svc.close();
		}
	}

	/**
	 * The plugin's threading, end to end: the engine on its ledger thread, the detectors on theirs. The first pass
	 * finds a decant (engine-checked from the detector thread), an answer from this thread (the sidebar worker's role)
	 * hides it, and the pass its snapshot triggers keeps it hidden.
	 */
	@Test(timeout = 60_000)
	public void scanAndAcceptOnRealThreads() throws Exception
	{
		UnresolvedKit k = new UnresolvedKit(new InMemoryLedgerStore(), true);
		try
		{
			k.buy(A, BREW3, 8, 6_000L, T);
			k.sell(A, BREW4, 3, 9_000L, T + H);
			CountDownLatch first = new CountDownLatch(1);
			k.service.addViewListener(() -> {
				if (k.service.view().isComplete())
				{
					first.countDown();
				}
			});
			k.service.start();
			assertTrue(first.await(30, TimeUnit.SECONDS));
			Suggestion s = UnresolvedReviewRegressionTest.recipeRow(k, BREW4);
			assertNotNull(s);
			assertEquals(Confidence.SURE, s.getConfidence());
			assertTrue(k.service.loads.sum() > 0);
			CountDownLatch next = new CountDownLatch(1);
			k.service.addViewListener(next::countDown);
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			assertNull(k.service.view().get(s.getKey()));
			assertTrue(next.await(30, TimeUnit.SECONDS));
			assertNull(k.service.view().get(s.getKey()));
			assertEquals(0, k.service.scanErrors.get());
		}
		finally
		{
			k.service.close();
			k.engine.close();
		}
	}

	/** An Error is a failure like any other: the toast comes, and "Sorting out" ends. */
	@Test(timeout = 30_000)
	public void anErrorInABackgroundBulkReachesTheCallback() throws Exception
	{
		UnresolvedKit k = new UnresolvedKit();
		UnresolvedService svc = new UnresolvedService(k.engine, k.options().inline(false).backgroundBulk(0).build());
		try (Logged log = new Logged())
		{
			k.buy(A, 11802, 1, 14_000_000L, T);
			k.sell(A, 11802, 1, 15_000_000L, T + H);
			k.sell(A, 11802, 1, 15_300_000L, T + D);
			svc.fullPass();
			AtomicReference<RuntimeException> failure = new AtomicReference<>();
			CountDownLatch done = new CountDownLatch(1);
			svc.bulkAsync(svc.suggestions(AccountScope.ALL, null), s -> {
				throw new AssertionError("bulk boom");
			}, "Sorting out", (a, e) -> {
				failure.set(e);
				done.countDown();
			});
			assertTrue(done.await(20, TimeUnit.SECONDS));
			assertEquals("bulk boom", failure.get().getCause().getMessage());
			assertNull(svc.getBulkProgress());
			assertEquals(1, log.count("bulk boom"));
		}
		finally
		{
			svc.close();
		}
	}

	/** A first pass that fails was never tried again: the review said it was still looking until the next start. */
	@Test(timeout = 60_000)
	public void aFirstPassThatFailsIsTriedAgain() throws Exception
	{
		UnresolvedKit k = new UnresolvedKit();
		boolean[] fail = {true};
		k.buy(A, 11802, 1, 14_000_000L, T);
		k.sell(A, 11802, 1, 15_000_000L, T + H);
		k.sell(A, 11802, 1, 15_300_000L, T + D);
		UnresolvedService svc = new UnresolvedService(k.engine, k.options().passCache(new PassCache.Store()
		{
			@Override
			public byte[] read(String account)
			{
				if (fail[0])
				{
					throw new NoClassDefFoundError("first pass boom");
				}
				return null;
			}

			@Override
			public void write(String account, byte[] data)
			{
			}

			@Override
			public boolean writer()
			{
				return false;
			}

			@Override
			public com.flippingutilities.v2.ledger.LedgerStore journal()
			{
				return k.store;
			}
		}).build());
		try (Logged log = new Logged())
		{
			svc.start();
			assertFalse(svc.view().isComplete());
			assertEquals(1, log.count("first pass boom"));
			fail[0] = false;
			k.buy(A, 4151, 1, 1_000_000L, T + D + 30_000);
			assertFalse("not with every trade", svc.view().isComplete());
			k.buy(A, 4151, 1, 1_000_000L, T + D + H);
			assertTrue(svc.view().isComplete());
			assertFalse(svc.suggestions(AccountScope.ALL, null).isEmpty());
		}
		finally
		{
			svc.close();
		}
	}
}
