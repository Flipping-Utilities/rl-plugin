package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A sale answered while its order is in a slot isn't asked about again at every part: one question covers the rest when
 * the order ends. What waits for that is in no profit, and is said to be so all along. The answers here are those of a version that
 * didn't mark them to be followed; {@link FollowedAnswersTest} has the others.
 */
public class AnsweredWhileSellingTest
{
	private static final int WHIP = 4151;
	private static final long EACH = 1_800_000L;
	private static final String[] ANSWERS = {AnswerId.KEPT, AnswerId.COST, Det.CROSS_ACCOUNT};

	private long sold;
	private int parts;

	private static UnresolvedSidebar sidebar(UnresolvedKit k)
	{
		return new UnresolvedSidebar(k.service, k.engine, UnresolvedSidebar.Options.builder().zone(ZoneOffset.UTC).clock(k.clock::get)
			.itemNames(i -> "Whip").accountNames(a -> a.equals(A) ? "Main" : "Alt").build());
	}

	/** Units kept before (or bought on Alt), of which 40 of 100 have sold; answered. */
	private UnresolvedKit answered(String answer)
	{
		UnresolvedKit k = selling(answer);
		answer(k, answer);
		return k;
	}

	private UnresolvedKit selling(String answer)
	{
		sold = 0;
		parts = 0;
		UnresolvedKit k = new UnresolvedKit();
		if (answer.equals(Det.CROSS_ACCOUNT))
		{
			k.buy(B, WHIP, 100, 1_600_000L, T - 4 * D);
		}
		else
		{
			k.move(A, WHIP, k.buy(A, WHIP, 100, 1_600_000L, T - 40 * D), 100, Pool.PERSONAL, T - 39 * D);
		}
		sells(k, 40, TradeState.ACTIVE, T);
		return k;
	}

	private static ActionResult answer(UnresolvedKit k, String answer)
	{
		Suggestion s = k.service.suggestions(AccountScope.ALL, true).get(0);
		Choice c = s.getChoices().stream().filter(x -> x.getId().startsWith(answer)).findFirst().get();
		ActionResult r = sidebar(k).actions(null).applyChoice(AccountScope.ALL, s.getKey(), c.getId(),
			c.getInput() == Choice.Input.COST ? "1.5m" : null, false);
		assertTrue(r.getMessage(), r.isOk());
		long at = k.clock.addAndGet(1);
		for (DecisionRecord d : k.engine.snapshot().getAnswers())
		{
			if (d.getExtra() != null)
			{
				k.engine.appendRemote(d.getAccount(), Collections.singletonList(StoredRecord.of(at, new int[]{WHIP},
					d.toBuilder().extra(null).modifiedAt(at).build()))).join();
			}
		}
		k.engine.settleRemote().join();
		k.scan();
		return r;
	}

	/** The order sells {@code qty} more (or none: only its state changes), as one line of the journal, from whichever client. */
	private void sells(UnresolvedKit k, long qty, TradeState state, long at)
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

	/** Units asked about and units waiting; what the page and the Profit tab say isn't counted has both. */
	private static String state(UnresolvedKit k)
	{
		UnresolvedSnapshot s = sidebar(k).unresolved(AccountScope.ALL);
		List<Suggestion> waiting = k.service.waiting(AccountScope.ALL);
		long units = waiting.stream().mapToLong(Suggestion::getUncovered).sum();
		assertEquals(waiting.size(), s.getWaiting());
		assertEquals("no unit without a buy goes unsaid", k.unresolvedValue(A), s.getNotCounted());
		assertEquals(s.getRows().isEmpty() && units == 0, s.allCaughtUp());
		assertEquals("no dot for what can't be answered yet", !s.getRows().isEmpty(), k.service.newCount(AccountScope.ALL) > 0);
		return s.getRows().stream().mapToLong(UnresolvedRow::getQty).sum() + " asked in " + s.getRows().size() + ", " + units + " waiting";
	}

	@Test
	public void oneQuestionForTheRestWhenItEnds()
	{
		for (String answer : ANSWERS)
		{
			UnresolvedKit k = selling(answer);
			assertEquals("asked at once, while it sells", "40 asked in 1, 0 waiting", state(k));
			answer(k, answer);
			assertEquals(answer, "0 asked in 0, 0 waiting", state(k));
			sells(k, 10, TradeState.ACTIVE, T + H);
			assertEquals(answer, "0 asked in 0, 10 waiting", state(k));
			sells(k, 20, TradeState.ACTIVE, T + 2 * H);
			assertEquals(answer, "0 asked in 0, 30 waiting", state(k));
			sells(k, 30, TradeState.COMPLETE, T + 3 * H);
			assertEquals(answer, "60 asked in 1, 0 waiting", state(k));
			answer(k, answer);
			assertEquals(answer, "0 asked in 0, 0 waiting", state(k));
		}
	}

	/** Cancelled with nothing sold since the last part: only the order's state changes. */
	@Test
	public void theOrderIsCancelled()
	{
		for (String answer : ANSWERS)
		{
			UnresolvedKit k = answered(answer);
			sells(k, 10, TradeState.ACTIVE, T + H);
			sells(k, 0, TradeState.CANCELLED, T + 2 * H);
			assertEquals(answer, "10 asked in 1, 0 waiting", state(k));
			UnresolvedKit none = answered(answer);
			sells(none, 0, TradeState.CANCELLED, T + H);
			assertEquals("nothing sold after the answer", "0 asked in 0, 0 waiting", state(none));
		}
	}

	/** The player looked at "To review" while the rest waited, and saw nothing of it: it is new when it is asked, until the next look. */
	@Test
	public void theQuestionIsNewWhenItIsAsked()
	{
		for (boolean restart : new boolean[]{false, true})
		{
			UnresolvedKit k = answered(AnswerId.COST);
			sells(k, 10, TradeState.ACTIVE, T + H);
			k.clock.set(T + 2 * H);
			k.service.markSeen();
			assertEquals("nothing to see yet", 0, k.service.newCount(AccountScope.ALL));
			if (restart)
			{
				k = restarted(k, H);
				k.service.markSeen();
			}
			sells(k, 0, TradeState.CANCELLED, T + 4 * H);
			assertEquals("restart " + restart, 1, k.service.newCount(AccountScope.ALL));
			k.service.markSeen();
			assertEquals("seen", 0, k.service.newCount(AccountScope.ALL));
			k.scan();
			assertEquals("still seen", 0, k.service.newCount(AccountScope.ALL));
		}
	}

	/** Seen, and then not asked for a moment because another buy of the item is on its way: it isn't new again. */
	@Test
	public void aQuestionThatWasSeenIsNotNewAfterAMoment()
	{
		UnresolvedKit k = new UnresolvedKit();
		boolean[] coming = {false};
		UnresolvedService service = new UnresolvedService(k.engine, k.options().buyMayCome((a, i, at) -> coming[0]).build());
		k.buy(A, 4151, 1, 1_500_000L, T);
		k.sell(A, 4151, 5, 1_800_000L, T + H);
		service.fullPass();
		assertEquals(1, service.newCount(AccountScope.ALL));
		k.clock.set(T + 2 * H);
		service.markSeen();
		for (int look = 0; look < 2; look++)
		{
			coming[0] = true;
			service.fullPass();
			assertEquals("not asked now", 0, service.suggestions(AccountScope.ALL, true).size());
			if (look == 1)
			{
				service.markSeen(); // (looked while it was hidden: still the one that was seen)
			}
			coming[0] = false;
			service.fullPass();
			assertEquals("asked again", 1, service.suggestions(AccountScope.ALL, true).size());
			assertEquals("the player saw it", 0, service.newCount(AccountScope.ALL));
		}
	}

	/** The question is there with the order's end, before the detectors have looked again. */
	@Test
	public void theEndNeedsNoPass()
	{
		UnresolvedKit k = answered(AnswerId.KEPT);
		sells(k, 10, TradeState.ACTIVE, T + H);
		k.engine.append(A, line(0, TradeState.CANCELLED, T + 2 * H)).join();
		assertEquals("10 asked in 1, 0 waiting", state(k));
	}

	/** An answer taken back while the order runs: all that has sold is a question again, and is asked at once. */
	@Test
	public void theAnswerIsUndoneWhileItSells()
	{
		for (String answer : ANSWERS)
		{
			UnresolvedKit k = selling(answer);
			ActionResult r = answer(k, answer);
			sells(k, 10, TradeState.ACTIVE, T + H);
			assertEquals(answer, "0 asked in 0, 10 waiting", state(k));
			r.getUndo().run();
			k.scan();
			assertEquals(answer, "50 asked in 1, 0 waiting", state(k));
			answer(k, answer);
			sells(k, 50, TradeState.COMPLETE, T + 2 * H);
			assertEquals(answer, "50 asked in 1, 0 waiting", state(k));
		}
	}

	/** RuneLite restarts while it sells; the order goes on, is still there days later, and ends. */
	@Test
	public void aRestartInBetween()
	{
		for (String answer : ANSWERS)
		{
			UnresolvedKit k = answered(answer);
			sells(k, 10, TradeState.ACTIVE, T + H);
			UnresolvedKit next = restarted(k, H);
			assertEquals(answer, "0 asked in 0, 10 waiting", state(next));
			next = restarted(next, 6 * D);
			assertEquals("still open for days", "0 asked in 0, 10 waiting", state(next));
			sells(next, 20, TradeState.ACTIVE, T + 7 * D);
			assertEquals(answer, "0 asked in 0, 30 waiting", state(next));
			sells(next, 0, TradeState.CANCELLED, T + 8 * D);
			assertEquals(answer, "30 asked in 1, 0 waiting", state(restarted(next, H)));
		}
	}

	/** An account nobody logs into again: no end is ever seen. From the month after next it is asked about anyway. */
	@Test
	public void anOrderNobodySeesTheEndOf()
	{
		UnresolvedKit k = answered(AnswerId.KEPT);
		sells(k, 10, TradeState.ACTIVE, T + H);
		assertEquals("10 asked in 1, 0 waiting", state(restarted(k, 100 * D)));
		assertEquals("0 asked in 0, 10 waiting", state(restarted(k, 50 * D)));
	}

	private static UnresolvedKit restarted(UnresolvedKit k, long later)
	{
		UnresolvedKit out = new UnresolvedKit(k.store, false, k.clock.get() + later);
		out.scan();
		return out;
	}

	/** Only a part of what had sold got a buy: the rest of that waits too. */
	@Test
	public void anAnswerForAPart()
	{
		sold = 0;
		parts = 0;
		UnresolvedKit k = new UnresolvedKit();
		k.buy(B, WHIP, 30, 1_600_000L, T - 4 * D);
		sells(k, 40, TradeState.ACTIVE, T);
		ActionResult r = answer(k, Det.CROSS_ACCOUNT);
		assertEquals(r.getMessage(), "0 asked in 0, 10 waiting", state(k));
		sells(k, 60, TradeState.COMPLETE, T + H);
		assertEquals("70 asked in 1, 0 waiting", state(k));
	}

	/** Left as it is: that is an answer for all of the sale, its later parts too. */
	@Test
	public void leftAsItIsStaysSo()
	{
		UnresolvedKit k = selling(AnswerId.KEPT);
		k.service.dismiss(k.service.suggestions(AccountScope.ALL, true).get(0).getKey());
		sells(k, 60, TradeState.COMPLETE, T + H);
		assertEquals(Collections.emptyList(), k.service.suggestions(AccountScope.ALL, true));
		assertEquals(Collections.emptyList(), k.service.waiting(AccountScope.ALL));
	}

	/** Another sale of the item is asked about while the answered one goes on. */
	@Test
	public void anotherSaleIsAskedAbout()
	{
		UnresolvedKit k = answered(AnswerId.KEPT);
		sells(k, 10, TradeState.ACTIVE, T + H);
		k.sell(A, WHIP, 5, EACH, T + H + 1);
		k.scan();
		assertEquals("5 asked in 1, 10 waiting", state(k));
	}
}
