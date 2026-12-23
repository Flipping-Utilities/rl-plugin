package com.flippingutilities.v2.unresolved;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.After;
import org.junit.Test;
import org.junit.experimental.categories.Category;

/** The queue right after a big upgrade (hundreds) on the plugin's threads: answers, the scans they start, and undo. */
@Category(SlowTests.class)
public class UnresolvedThreadsTest
{
	private static final AccountScope MAIN = AccountScope.of(UnresolvedDemo.MAIN);

	private final UnresolvedDemo demo = UnresolvedDemo.build(1_766_300_000_000L, ZoneOffset.UTC, UnresolvedDemo.Scene.QUEUE, null, true);
	private final UnresolvedSidebar s = demo.sidebar;

	@After
	public void close()
	{
		demo.close();
	}

	private long profit()
	{
		return demo.engine.totals(0, Long.MAX_VALUE, java.util.Collections.singleton(UnresolvedDemo.MAIN)).join().getTotal().getProfit();
	}

	private List<UnresolvedRow> open() throws InterruptedException
	{
		demo.settle();
		return s.unresolved(MAIN).getRows();
	}

	@Test(timeout = 120_000)
	public void manyAnsweredAndTakenBack() throws Exception
	{
		List<UnresolvedRow> before = open();
		assertTrue(before.size() > 90);
		long profit = profit();
		for (String answer : new String[]{UnresolvedSidebar.GUESS, AnswerId.LEAVE})
		{
			ActionResult a = s.actions(null).answerGroup(MAIN, "MISSING_BUY|now", answer);
			assertTrue(a.getMessage(), a.isOk());
			assertNotEquals(before, open());
			UnresolvedGroup left = s.group(MAIN, "MISSING_BUY|now");
			assertEquals("8 are answered, a 9th in part: it stays open for the rest", answer.equals(AnswerId.LEAVE) ? 0 : 67, left == null ? 0 : left.getCount());
			// from the toast
			a.getUndo().run();
			assertEquals(answer, before, open());
			assertEquals(answer, profit, profit());
			// and from the list of answers, all together
			assertTrue(s.actions(null).answerGroup(MAIN, "MISSING_BUY|now", answer).isOk());
			demo.settle();
			ResolvedRow given = s.resolved(MAIN).get(0);
			assertTrue(given.getParts().size() > 1);
			assertTrue(s.actions(null).undoResolved(MAIN, given.getKey()).isOk());
			assertEquals(answer, before, open());
			assertEquals(answer, profit, profit());
			demo.clock.addAndGet(1_000);
		}
	}

	@Test(timeout = 120_000)
	public void oneAfterTheOtherWithoutWaiting() throws Exception
	{
		List<UnresolvedRow> before = open();
		java.util.Deque<Runnable> undo = new java.util.ArrayDeque<>();
		long profit = profit();
		int n = 0;
		for (UnresolvedRow r : before)
		{
			if (r.getGuess() != null && n < 12)
			{
				ActionResult a = s.actions(null).acceptGuess(MAIN, r.getKey());
				if (a.isOk())
				{
					undo.push(a.getUndo());
					n++;
				}
			}
		}
		assertTrue(n > 5);
		while (!undo.isEmpty())
		{
			undo.pop().run();
		}
		assertEquals(before, open());
		assertEquals(profit, profit());
	}
}
