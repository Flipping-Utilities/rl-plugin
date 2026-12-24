package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.unresolved.AnswerId;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.Suggestion;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.After;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * A sale without a buy, answered while the game still sells it: the rest is one question once the order's end is known, however
 * it comes to be known, and is counted as "not counted" until then.
 */
public class AnsweredSaleGoesOnTest extends RecordingFixture
{
	private static final int ITEM = 100;
	private static final int EACH = 140_000;

	private UnresolvedService review;

	@After
	public void stopReview()
	{
		if (review != null)
		{
			review.close();
		}
	}

	private void show()
	{
		stopReview();
		review = new UnresolvedService(c.rt.engine(), UnresolvedService.Options.builder().clock(now::get).inline(true)
			.recipes(new RecipeIndex(() -> null)).buyMayCome(c.rt::buyMayCome).build());
	}

	/** What the game shows is recorded: a part of a running order after some seconds. */
	private void pass() throws Exception
	{
		for (int i = 0; i < 70; i++)
		{
			now.addAndGet(1000);
			c.rt.syncNow().join();
		}
		rest();
	}

	private void assertAsks(String what, long asked, long waiting)
	{
		review.fullPass();
		assertEquals(what, asked + " asked, " + waiting + " wait", units(review.suggestions(AccountScope.of(A), true)) + " asked, "
			+ units(review.waiting(AccountScope.of(A))) + " wait");
		long[] none = c.rt.snapshot().getUnresolved().get(A);
		assertEquals(what + ": all that has no buy", asked + waiting, none == null ? 0 : none[0]);
	}

	private static long units(List<Suggestion> of)
	{
		return of.stream().mapToLong(Suggestion::getUncovered).sum();
	}

	/** 40 of 100 sold without a buy and answered, then 10 more; another offer is open too. */
	private void answeredAndGoesOn(long seed) throws Exception
	{
		begin(seed);
		show();
		login();
		game.place(5, ITEM, true, 1, 100_000);
		game.fill(5, 1);
		game.collect(5);
		game.place(5, ITEM, false, 1, EACH);
		game.fill(5, 1);
		game.collect(5);
		game.place(6, 555, true, 10, 50);
		game.fill(6, 1);
		game.place(1, ITEM, false, 100, EACH);
		game.fill(1, 40);
		pass();
		assertAsks("sold without a buy", 40, 0);
		review.accept(review.suggestions(AccountScope.of(A), true).get(0).getKey(), AnswerId.COST, "100k", false, false);
		assertAsks("answered", 0, 0);
		game.fill(1, 10);
		pass();
		assertAsks("goes on", 0, 10);
	}

	@Test
	public void itIsCancelled() throws Exception
	{
		answeredAndGoesOn(801);
		game.cancel(1);
		rest();
		assertAsks("cancelled", 10, 0);
	}

	@Test
	public void itSellsOut() throws Exception
	{
		answeredAndGoesOn(802);
		game.fill(1, 50);
		rest();
		assertAsks("sold out", 60, 0);
	}

	/** The rest sells while logged out, and is still in its slot at the login. */
	@Test
	public void itEndsWhileLoggedOut() throws Exception
	{
		answeredAndGoesOn(803);
		logout();
		assertAsks("logged out", 0, 10);
		now.addAndGet(3_600_000);
		game.fill(1, 50);
		login();
		assertAsks("back", 60, 0);
	}

	/** Collected on mobile: the slot is empty at the login. */
	@Test
	public void itIsCollectedElsewhere() throws Exception
	{
		answeredAndGoesOn(804);
		logout();
		now.addAndGet(3_600_000);
		game.slots[1] = null;
		login();
		assertAsks("gone from its slot", 10, 0);
	}

	/** The other PC saw the end, and its lines come with a sync round. */
	@Test
	public void itEndsOnAnotherPc() throws Exception
	{
		answeredAndGoesOn(805);
		logout();
		now.addAndGet(3_600_000);
		TradeRecord t = trades(c, ITEM).stream().filter(x -> x.getState() == TradeState.ACTIVE).findFirst().get();
		long at = now.get() - 60_000;
		c.rt.engine().append(A, Arrays.asList(t.toBuilder().filledQty(100).spent(100L * EACH).state(TradeState.COMPLETE).updatedAt(at).build(),
			FillRecord.builder().tradeId(t.getId()).seq(7).account(A).itemId(ITEM).buy(false).qty(50).spent(50L * EACH).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
		assertAsks("synced", 60, 0);
	}

	/** RuneLite restarts, once with a crash; the order goes on for days before it ends. */
	@Test
	public void restartsAndDays() throws Exception
	{
		answeredAndGoesOn(806);
		crash(c);
		game.close();
		now.addAndGet(600_000);
		c = client();
		plugIn(c);
		show();
		assertAsks("started", 0, 10);
		login();
		assertAsks("logged in", 0, 10);
		logout();
		now.addAndGet(5 * 86_400_000L);
		login();
		assertAsks("days later", 0, 10);
		game.fill(1, 20);
		pass();
		assertAsks("goes on", 0, 30);
		game.cancel(1);
		rest();
		assertAsks("cancelled", 30, 0);
		assertEquals(Collections.emptyList(), review.waiting(AccountScope.ALL));
	}
}
