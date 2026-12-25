package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * An answer given while its order sells holds for what the order sells later: the result is that of the same answer given once at the
 * end, and nothing is asked in between.
 */
public class FollowedAnswersTest
{
	private static final int WHIP = 4151;
	private static final long EACH = 1_800_000L;
	private static final String[] ANSWERS = {AnswerId.KEPT, AnswerId.COST, Det.CROSS_ACCOUNT};

	private UnresolvedKit k;
	private long sold;
	private int parts;
	/** The most units that were asked about at any moment since the last answer. */
	private long asked;

	private static UnresolvedSidebar sidebar(UnresolvedKit k)
	{
		return new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC).clock(k.clock::get)
			.itemNames(i -> "Whip").accountNames(a -> a.equals(A) ? "Main" : "Alt").build());
	}

	/** Units kept before, or bought on Alt. */
	private void begin(String answer, long stock)
	{
		k = new UnresolvedKit();
		if (answer.equals(Det.CROSS_ACCOUNT))
		{
			k.buy(B, WHIP, stock, 1_600_000L, T - 4 * D);
		}
		else
		{
			k.move(A, WHIP, k.buy(A, WHIP, stock, 1_600_000L, T - 40 * D), stock, Pool.PERSONAL, T - 39 * D);
		}
		sold = 0;
		parts = 0;
		watch();
	}

	private void watch()
	{
		UnresolvedKit of = k;
		k.service.addViewListener(() -> asked = Math.max(asked, of.service.suggestions(AccountScope.ALL, true).stream().mapToLong(Suggestion::getUncovered).sum()));
	}

	private ActionResult answer(String answer)
	{
		return answer(answer, "1.5m");
	}

	private ActionResult answer(String answer, String cost)
	{
		Suggestion s = k.service.suggestions(AccountScope.ALL, true).get(0);
		Choice c = s.getChoices().stream().filter(x -> x.getId().startsWith(answer)).findFirst().get();
		ActionResult r = sidebar(k).actions(null).applyChoice(AccountScope.ALL, s.getKey(), c.getId(), c.getInput() == Choice.Input.COST ? cost : null, false);
		assertTrue(r.getMessage(), r.isOk());
		k.scan();
		asked = 0;
		return r;
	}

	private void sells(long qty, TradeState state, long at)
	{
		k.clock.set(Math.max(k.clock.get(), at));
		k.engine.append(A, line(qty, state, at)).join();
		k.scan();
	}

	private List<LedgerRecord> line(long qty, TradeState state, long at)
	{
		sold += qty;
		List<LedgerRecord> rs = new ArrayList<>();
		rs.add(TradeRecord.builder().id("sale").account(A).itemId(WHIP).buy(false).totalQty(100).filledQty(sold).spent(sold * EACH).state(state)
			.createdAt(T - 1000).updatedAt(at).slot(1).build());
		if (qty > 0)
		{
			rs.add(FillRecord.builder().tradeId("sale").seq(parts++).account(A).itemId(WHIP).buy(false).qty(qty).spent(qty * EACH).atMin(at).atMax(at)
				.quality(Quality.LIVE).build());
		}
		return rs;
	}

	/** Profit, and what each account holds. */
	private String result()
	{
		StringBuilder b = new StringBuilder().append(k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit());
		for (String a : new String[]{A, B})
		{
			LedgerPosition p = k.engine.snapshot().position(a, WHIP);
			b.append(a.equals(A) ? ", Main " : ", Alt ").append(p == null || p.getHeldQty() == 0 ? "-" : new TreeMap<>(p.getByPool()) + " for " + p.getCostTotal());
		}
		return b.toString();
	}

	private void nothingAsked(String what)
	{
		assertEquals(what + ": asked at some moment", 0, asked);
		assertEquals(what, Collections.emptyList(), k.service.suggestions(AccountScope.ALL, true));
		assertEquals(what, Collections.emptyList(), k.service.waiting(AccountScope.ALL));
		assertEquals(what + ": no dot", 0, k.service.newCount(AccountScope.ALL));
		assertEquals(what + ": all of it counts", 0, k.unresolvedValue(A));
	}

	/** Every answer's records that count now. */
	private long active()
	{
		return k.engine.snapshot().getAnswers().stream().filter(d -> d.getType() == DecisionType.ANSWER).count();
	}

	private void restart(long later)
	{
		k = new UnresolvedKit(k.store, false, k.clock.get() + later);
		watch();
		k.scan();
	}

	@Test
	public void theRestGetsTheSameAnswer()
	{
		for (String answer : ANSWERS)
		{
			begin(answer, 100);
			sells(40, TradeState.ACTIVE, T);
			sells(60, TradeState.COMPLETE, T + 3 * H);
			answer(answer);
			String atTheEnd = result();

			for (TradeState end : new TradeState[]{TradeState.COMPLETE, TradeState.CANCELLED})
			{
				begin(answer, 100);
				sells(40, TradeState.ACTIVE, T);
				answer(answer);
				sells(10, TradeState.ACTIVE, T + H);
				nothingAsked(answer);
				sells(20, TradeState.ACTIVE, T + 2 * H);
				nothingAsked(answer);
				sells(30, end, T + 3 * H);
				nothingAsked(answer);
				assertEquals(answer, atTheEnd, result());
				assertEquals("one row under Resolved", 1, k.service.recentAnswers(AccountScope.ALL).size());
			}
		}
	}

	/** RuneLite is closed, or 1.x goes on with the order; the parts are found at the next start, with the order's end or without. */
	@Test
	public void theRestIsFoundAtTheNextStart()
	{
		for (String answer : ANSWERS)
		{
			for (TradeState state : new TradeState[]{TradeState.ACTIVE, TradeState.COMPLETE})
			{
				begin(answer, 100);
				sells(40, TradeState.ACTIVE, T);
				answer(answer);
				sells(10, TradeState.ACTIVE, T + H);
				k.service.close();
				k.engine.append(A, line(50, state, T + 2 * D)).join();
				k.engine.close();
				restart(3 * D);
				nothingAsked(answer + ", " + state);
				restart(H);
				nothingAsked(answer + ", " + state + ", again");
			}
		}
	}

	/** There is enough for some of the rest only: what misses is asked about once, when the order ends, and is new then. */
	@Test
	public void theStockRunsOut()
	{
		for (String answer : new String[]{AnswerId.KEPT, Det.CROSS_ACCOUNT})
		{
			begin(answer, 55);
			sells(40, TradeState.ACTIVE, T);
			answer(answer);
			sells(10, TradeState.ACTIVE, T + H);
			nothingAsked(answer);
			sells(10, TradeState.ACTIVE, T + 2 * H);
			assertEquals(answer + ": waits for the end", 0, asked);
			assertEquals(answer, 5, k.service.waiting(AccountScope.ALL).get(0).getUncovered());
			k.service.markSeen();
			sells(10, TradeState.ACTIVE, T + 3 * H);
			assertEquals(answer + ": waits for the end", 0, asked);
			sells(30, TradeState.COMPLETE, T + 4 * H);
			assertEquals(answer, 45, k.service.suggestions(AccountScope.ALL, true).get(0).getUncovered());
			assertEquals(answer, 1, k.service.newCount(AccountScope.ALL));
		}
	}

	/** Taken back while the order goes on, with the button of the message or under "Resolved": all of it. Then another answer. */
	@Test
	public void undoneAndAnsweredAnew()
	{
		for (String answer : ANSWERS)
		{
			for (boolean button : new boolean[]{true, false})
			{
				String what = answer + (button ? ", the message's button" : ", under Resolved");
				begin(answer, 100);
				String before = null;
				sells(40, TradeState.ACTIVE, T);
				ActionResult r = answer(answer);
				sells(10, TradeState.ACTIVE, T + H);
				sells(10, TradeState.ACTIVE, T + 2 * H);
				nothingAsked(what);
				k.clock.addAndGet(1000);
				if (button)
				{
					r.getUndo().run();
				}
				else
				{
					k.service.undoResolved(k.service.recentAnswers(AccountScope.ALL));
				}
				k.scan();
				assertEquals(what + ": nothing of it is left", 0, active());
				assertEquals(what, 60, k.service.suggestions(AccountScope.ALL, true).get(0).getUncovered());
				sells(5, TradeState.ACTIVE, T + 3 * H);
				assertEquals(what + ": not followed any more", 0, active());

				k.clock.addAndGet(1000);
				answer(AnswerId.COST, "1.7m");
				sells(35, TradeState.COMPLETE, T + 4 * H);
				nothingAsked(what + ", another answer");
				assertEquals(what, 100 * (EACH - EACH / 50 - 1_700_000L), k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit());
			}
		}
	}

	/** A purchase that arrives late, of before the sale: it ends as with one answer for all of it. */
	@Test
	public void aPurchaseArrivesLate()
	{
		for (String answer : ANSWERS)
		{
			for (long bought : new long[]{5, 45, 100})
			{
				String[] ends = new String[2];
				for (int i = 0; i < 2; i++)
				{
					begin(answer, 100);
					sells(40, TradeState.ACTIVE, T);
					if (i == 0)
					{
						answer(answer);
					}
					sells(20, TradeState.ACTIVE, T + H);
					sells(40, TradeState.COMPLETE, T + 2 * H);
					if (i == 1)
					{
						answer(answer);
					}
					k.clock.set(T + 3 * H);
					k.buy(A, WHIP, bought, 1_550_000L, T - H);
					k.scan();
					ends[i] = result();
				}
				assertEquals(answer + ", " + bought + " bought", ends[1], ends[0]);
			}
		}
	}

	/** The account is another PC's to write: it answers the part. The question comes only when that takes too long. */
	@Test
	public void anotherPcWritesTheAccount()
	{
		for (String answer : ANSWERS)
		{
			begin(answer, 100);
			sells(40, TradeState.ACTIVE, T);
			answer(answer);
			long was = active();
			k.engine.setSyncFollow(true);
			sells(60, TradeState.COMPLETE, T + H);
			assertEquals(answer + ": the other PC does it", was, active());
			assertEquals(answer, 0, k.service.suggestions(AccountScope.ALL, true).size());
			assertEquals(answer, 1, k.service.waiting(AccountScope.ALL).size());
			k.clock.addAndGet(FollowedAnswers.OTHER_PC_MS);
			assertEquals(answer, 60, k.service.suggestions(AccountScope.ALL, true).get(0).getUncovered());
			assertEquals(answer, 0, k.service.waiting(AccountScope.ALL).size());

			k.engine.setSyncWriter(A, true).join();
			k.scan();
			assertTrue(answer + ": this PC writes it now", active() > was);
			asked = 0;
			nothingAsked(answer);
		}
	}

	/** Taken back on another PC, which didn't know of the later parts: they go too. */
	@Test
	public void undoneOnAnotherPc()
	{
		for (String answer : ANSWERS)
		{
			begin(answer, 100);
			sells(40, TradeState.ACTIVE, T);
			answer(answer);
			List<DecisionRecord> first = new ArrayList<>(k.engine.snapshot().getAnswers());
			sells(10, TradeState.ACTIVE, T + H);
			sells(10, TradeState.ACTIVE, T + 2 * H);
			assertTrue(active() > first.size());
			long at = k.clock.addAndGet(1000);
			for (DecisionRecord d : first)
			{
				k.engine.appendRemote(d.getAccount(), Collections.singletonList(StoredRecord.of(at, new int[]{WHIP},
					d.toBuilder().revertedAt(at).modifiedAt(at).build()))).join();
			}
			k.engine.settleRemote().join();
			k.scan();
			assertEquals(answer, 0, active());
		}
	}

	/** An answer given after the order ended, or by a version that didn't mark it, isn't followed; nor is one for another sale. */
	@Test
	public void onlyWhatWasAnsweredWhileItSold()
	{
		begin(AnswerId.KEPT, 100);
		sells(40, TradeState.ACTIVE, T);
		answer(AnswerId.KEPT);
		k.sell(A, WHIP, 5, EACH, T + H);
		k.scan();
		assertEquals("another sale is asked about", 5, k.service.suggestions(AccountScope.ALL, true).get(0).getUncovered());
		for (DecisionRecord d : k.engine.snapshot().getAnswers())
		{
			assertTrue(d.getExtra().contains(FollowedAnswers.FOLLOWS));
		}
		begin(AnswerId.KEPT, 100);
		sells(40, TradeState.CANCELLED, T);
		answer(AnswerId.KEPT);
		assertFalse(k.engine.snapshot().getAnswers().stream().anyMatch(d -> d.getExtra() != null));
	}

	/** With "Always do this", and as one of many answers at once: the end is the same, and one undo takes it all back. */
	@Test
	public void withARuleOrInABulk()
	{
		for (String answer : ANSWERS)
		{
			for (boolean bulk : new boolean[]{true, false})
			{
				String what = answer + (bulk ? ", bulk" : ", always");
				begin(answer, 100);
				sells(40, TradeState.ACTIVE, T);
				answer(answer);
				sells(60, TradeState.COMPLETE, T + H);
				String once = result();

				begin(answer, 100);
				sells(40, TradeState.ACTIVE, T);
				Suggestion s = k.service.suggestions(AccountScope.ALL, true).get(0);
				Choice c = s.getChoices().stream().filter(x -> x.getId().startsWith(answer)).findFirst().get();
				if (bulk && c.getInput() == Choice.Input.COST)
				{
					continue; // (a cost is entered for one sale)
				}
				UnresolvedService.Applied a = bulk ? k.service.bulk(Collections.singletonList(s), x -> c.getId(), "test")
					: k.service.accept(s.getKey(), c.getId(), c.getInput() == Choice.Input.COST ? "1.5m" : null, true, false);
				assertEquals(what, 1, a.getSuggestions());
				k.scan();
				asked = 0;
				sells(10, TradeState.ACTIVE, T + H);
				sells(50, TradeState.COMPLETE, T + 2 * H);
				nothingAsked(what);
				assertEquals(what, once, result());
				k.clock.addAndGet(1000);
				k.service.undo(a);
				k.scan();
				assertEquals(what, 0, active());
				assertEquals(what, 100, k.service.suggestions(AccountScope.ALL, true).get(0).getUncovered());
			}
		}
	}

	/** Random parts, stock, restarts and late purchases: profit and holdings are those of one answer at the end. */
	@Test
	public void theSameAsOneAnswerAtTheEnd()
	{
		int from = Integer.getInteger("v2.follow.seed", 1);
		for (int seed = from; seed < from + Integer.getInteger("v2.follow.runs", 60); seed++)
		{
			String[] ends = new String[2];
			String story = null;
			for (int i = 0; i < 2; i++)
			{
				Random r = new Random(seed);
				String answer = ANSWERS[r.nextInt(ANSWERS.length)];
				begin(answer, 100 + r.nextInt(30));
				int[] parts = r.ints(1 + r.nextInt(6), 1, 16).toArray();
				story = "seed " + seed + ", " + answer + " " + Arrays.toString(parts);
				int answeredAfter = r.nextInt(parts.length);
				long at = T;
				for (int p = 0; p < parts.length; p++)
				{
					at += 60_000 * (1 + r.nextInt(300));
					sells(parts[p], p == parts.length - 1 ? TradeState.CANCELLED : TradeState.ACTIVE, at);
					if (i == 0 && p == answeredAfter)
					{
						answer(answer);
					}
					if (r.nextInt(4) == 0)
					{
						k.engine.close();
						restart(1000);
					}
				}
				if (i == 0)
				{
					nothingAsked(story);
				}
				else
				{
					answer(answer);
				}
				ends[i] = result();
			}
			assertEquals(story, ends[1], ends[0]);
		}
	}
}
