package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementKind;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.function.BiConsumer;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.B;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.D;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** An order recorded in parts is asked about, and answered, like the same order recorded in one go. */
public class OrdersInPartsTest
{
	private static final long[] ONCE = {100};
	private static final long[] PARTS = {20, 20, 30, 30};

	/** One order whose fills are recorded 10 s, 1 min, 5 min and 20 min after each other, the last at {@code end}. */
	private static void order(UnresolvedKit k, String id, int item, boolean buy, long unit, long end, long... parts)
	{
		long total = Arrays.stream(parts).sum();
		long filled = 0;
		long[] before = {5_170_000, 5_100_000, 4_800_000, 0};
		for (int i = 0; i < parts.length; i++)
		{
			filled += parts[i];
			long t = i == parts.length - 1 ? end : end - before[i];
			k.clock.set(Math.max(k.clock.get(), t));
			List<LedgerRecord> rs = Arrays.asList(
				TradeRecord.builder().id(id).account(A).itemId(item).buy(buy).totalQty(total).filledQty(filled).spent(filled * unit)
					.state(filled == total ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(end - 5_200_000).updatedAt(t).slot(1).build(),
				FillRecord.builder().tradeId(id).seq(i).account(A).itemId(item).buy(buy).qty(parts[i]).spent(parts[i] * unit).atMin(t).atMax(t)
					.quality(Quality.LIVE).build());
			k.engine.append(A, rs).join();
		}
	}

	private static String held(UnresolvedKit k, String account, int item)
	{
		LedgerPosition p = k.engine.snapshot().position(account, item);
		return p == null ? "none" : p.getHeldQty() + " for " + p.getCostTotal();
	}

	private static String result(UnresolvedKit k, int... items)
	{
		PeriodTotals.Row t = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal();
		StringBuilder out = new StringBuilder(" profit=" + t.getProfit() + " tax=" + t.getTax() + " flips=" + t.flips() + " unknown="
			+ t.getUnknownCount() + " noBuy=" + k.unresolvedValue(A));
		for (int item : items)
		{
			out.append(" held(").append(item).append(")=").append(held(k, A, item)).append(" and ").append(held(k, B, item));
		}
		return out.toString();
	}

	/** What every question and every answer to it comes to, with the orders of a history in parts or not. */
	private static List<String> answers(BiConsumer<UnresolvedKit, long[]> history, long[] parts)
	{
		List<String> out = new ArrayList<>();
		UnresolvedKit look = new UnresolvedKit();
		history.accept(look, parts);
		look.scan();
		for (Suggestion s : look.service.view().getSuggestions())
		{
			out.add(s.getDetector() + " guess=" + s.getGuessChoice() + " qty=" + s.getQty() + " confidence=" + s.getConfidence());
			for (Choice c : s.getChoices())
			{
				if (c.isLeave())
				{
					continue;
				}
				UnresolvedKit k = new UnresolvedKit();
				history.accept(k, parts);
				k.scan();
				k.service.accept(s.getKey(), c.getId(), c.getInput() == Choice.Input.COST ? "1.5m" : null, false, false);
				k.scan();
				out.add(c.getId() + " " + c.getEffect() + " about " + c.getProfitDelta() + ":" + result(k, 4151)
					+ " left=" + k.service.view().getSuggestions().size());
			}
		}
		return out;
	}

	private static void assertSame(String choice, BiConsumer<UnresolvedKit, long[]> history)
	{
		List<String> once = answers(history, ONCE);
		assertTrue("offered: " + once, once.stream().anyMatch(s -> s.startsWith(choice)));
		assertEquals(String.join("\n", once), String.join("\n", answers(history, PARTS)));
	}

	/** Sold 100, then bought 100 back for less: "I sold first, then bought it back" is the guess, however either was recorded. */
	@Test
	public void boughtBackInParts()
	{
		assertSame(Det.REVERSE + " null", (k, parts) ->
		{
			k.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
			k.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
			k.sell(A, 4151, 100, 1_800_000L, T);
			order(k, "again", 4151, true, 1_650_000L, T + 9 * H, parts);
		});
		assertSame(Det.REVERSE + " null", (k, parts) ->
		{
			k.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
			k.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
			order(k, "sale", 4151, false, 1_800_000L, T, parts);
			order(k, "again", 4151, true, 1_650_000L, T + 9 * H, parts);
		});
	}

	/** The sale took an old purchase, and the item was bought back for less: the paired question. */
	@Test
	public void boughtBackAfterSellingAnOldOne()
	{
		assertSame(Det.REVERSE + " guess", (k, parts) ->
		{
			k.buy(A, 4151, 100, 1_600_000L, T - 60 * D);
			order(k, "sale", 4151, false, 1_800_000L, T, parts);
			order(k, "again", 4151, true, 1_650_000L, T + 9 * H, parts);
		});
	}

	/** The buy back is used by a later sale already. */
	@Test
	public void boughtBackAndSoldAgain()
	{
		assertSame(Det.REVERSE + " changes", (k, parts) ->
		{
			k.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
			k.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
			order(k, "sale", 4151, false, 1_800_000L, T, parts);
			order(k, "again", 4151, true, 1_650_000L, T + 9 * H, parts);
			k.sell(A, 4151, 100, 1_900_000L, T + 20 * H);
		});
	}

	/** An order that is still buying says nothing yet, however much it has so far. */
	@Test
	public void stillBuyingBack()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
		k.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
		k.sell(A, 4151, 40, 1_800_000L, T);
		order(k, "again", 4151, true, 1_650_000L, T + 9 * H, 40, 60);
		k.scan();
		assertEquals(null, k.service.view().getSuggestions().get(0).getGuessChoice());
		TradeRecord half = TradeRecord.builder().id("again").account(A).itemId(4151).buy(true).totalQty(100).filledQty(40).spent(40 * 1_650_000L)
			.state(TradeState.ACTIVE).createdAt(T + H).updatedAt(T + 9 * H).slot(1).build();
		UnresolvedKit running = new UnresolvedKit();
		running.buy(A, 4151, 100, 1_600_000L, T - 400 * D);
		running.sell(A, 4151, 100, 1_700_000L, T - 399 * D);
		running.sell(A, 4151, 40, 1_800_000L, T);
		running.clock.set(T + 9 * H);
		running.engine.append(A, Arrays.asList(half, FillRecord.builder().tradeId("again").seq(0).account(A).itemId(4151).buy(true).qty(40)
			.spent(40 * 1_650_000L).atMin(T + 9 * H).atMax(T + 9 * H).quality(Quality.LIVE).build())).join();
		running.scan();
		assertEquals(null, running.service.view().getSuggestions().get(0).getGuessChoice());
	}

	/** Some were kept before, and there is a cost to enter: both are there for the first units sold. */
	@Test
	public void someOfTheKeptOnesSoldInParts()
	{
		assertSame(AnswerId.KEPT, (k, parts) ->
		{
			String b = k.buy(A, 4151, 100, 1_600_000L, T - 40 * D);
			k.move(A, 4151, b, 100, Pool.PERSONAL, T - 39 * D);
			order(k, "sale", 4151, false, 1_800_000L, T, parts);
		});
	}

	@Test
	public void boughtOnAnotherAccountSoldInParts()
	{
		assertSame(Det.CROSS_ACCOUNT, (k, parts) ->
		{
			k.buy(B, 4151, 100, 1_600_000L, T - 4 * D);
			order(k, "sale", 4151, false, 1_800_000L, T, parts);
		});
	}

	/** Prayer-potion like: 4 x brew(3) make 3 x brew(4). */
	private static String decant(long bought, long... parts)
	{
		UnresolvedKit k = new UnresolvedKit();
		k.buy(A, 6687, bought, 6_000L, T);
		order(k, "sale", 6685, false, 9_000L, T + 5 * H, parts);
		k.scan();
		List<String> how = new ArrayList<>();
		for (int i = 0; i < 6 && !k.service.view().getSuggestions().isEmpty(); i++)
		{
			Suggestion s = k.service.view().getSuggestions().get(0);
			if (!s.getDetector().equals(Det.DECANT))
			{
				how.add("left " + s.getDetector() + " " + s.getQty());
				break;
			}
			how.add(s.getConfidence() + " " + s.getQty() + " about " + s.getRecord().getGp());
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			k.scan();
		}
		return how + result(k, 6687, 6685);
	}

	@Test
	public void aDecantSoldInParts()
	{
		assertEquals(decant(100, 75), decant(100, 10, 13, 20, 32));
		assertEquals("whole batches", decant(100, 75), decant(100, 9, 12, 21, 33));
		assertEquals("something left over", decant(101, 74), decant(101, 10, 13, 20, 31));
		assertEquals("one at a time", decant(4, 3), decant(4, 1, 1, 1));
	}

	/** Too few ingredients for all of it: the question says for how many there are enough, and its figure is what the answer books. */
	@Test
	public void aDecantWithTooFewIngredients()
	{
		for (long[] parts : new long[][]{{75}, {10, 13, 20, 32}, {30, 45}, {74, 1}})
		{
			int partly = 0;
			for (long bought = 1; bought <= 100; bought++)
			{
				UnresolvedKit k = new UnresolvedKit();
				k.buy(A, 6687, 25, 5_500L, T - H);
				k.sell(A, 6687, 25, 5_600L, T - H + 1); // (an older lot, used up)
				k.buy(A, 6687, (bought + 1) / 2, 6_000L, T);
				k.buy(A, 6687, bought / 2 + 1, 6_300L, T + 1000);
				order(k, "sale", 6685, false, 9_000L, T + 5 * H, parts);
				k.scan();
				List<Suggestion> asked = k.service.view().getSuggestions();
				if (asked.isEmpty() || !asked.get(0).getDetector().equals(Det.DECANT))
				{
					continue; // too few to guess it
				}
				Suggestion s = asked.get(0);
				String what = bought + " bought, " + s.getWhatWeSaw();
				long before = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
				long batches = Math.min(25, (bought + 1) / 4); // one more than bought says, over the two lots
				partly += batches < 25 ? 1 : 0;
				assertEquals(what, batches < 25, s.getWhatWeSaw().endsWith("enough for " + 3 * batches
					+ " of the 75. The profit is of those; the cost of the rest isn't known."));
				assertEquals(what, batches < 25 ? "covers " + 3 * batches + " of 75" : null, s.guess().getEffect());
				k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
				assertEquals(what, Long.valueOf(k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit() - before), s.getRecord().getGp());
			}
			assertTrue("some with too few: " + partly, partly > 5);
		}
	}

	/** Some of the ingredients were bought while the sale went on: the parts before that can't have used them. */
	@Test
	public void aDecantWhoseIngredientsCameBetweenTheParts()
	{
		int partly = 0;
		for (long bought = 8; bought <= 110; bought++)
		{
			UnresolvedKit k = new UnresolvedKit();
			long end = T + 5 * H;
			k.buy(A, 6687, bought / 2, 6_000L, T);
			k.buy(A, 6687, bought - bought / 2, 6_300L, end - 3_000_000);
			order(k, "sale", 6685, false, 9_000L, end, 40, 35);
			k.scan();
			List<Suggestion> asked = k.service.view().getSuggestions();
			if (asked.isEmpty() || !asked.get(0).getDetector().equals(Det.DECANT))
			{
				continue;
			}
			Suggestion s = asked.get(0);
			String what = bought + " bought, " + s.getWhatWeSaw();
			long before = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			long booked = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit() - before;
			if (bought < 100)
			{
				partly++;
				assertEquals(what, null, s.guessDelta());
				assertEquals(what, null, s.guess().getEffect());
				assertTrue(what, s.getWhatWeSaw().endsWith("so its cost isn't known."));
			}
			else
			{
				assertEquals(what, Long.valueOf(booked), s.guessDelta());
			}
		}
		assertTrue("some with too few: " + partly, partly > 20);
	}

	/** Nothing was bought before the first part: the question is about the parts after it, and its answer isn't refused. */
	@Test
	public void aDecantWhoseIngredientsCameAfterTheFirstPart()
	{
		int answered = 0;
		for (long bought = 38; bought <= 130; bought += 4)
		{
			UnresolvedKit k = new UnresolvedKit();
			long end = T + 5 * H;
			k.buy(A, 6687, bought, 6_300L, end - 3_000_000);
			order(k, "sale", 6685, false, 9_000L, end, 40, 35);
			k.scan();
			List<Suggestion> asked = k.service.view().getSuggestions();
			if (asked.isEmpty() || !asked.get(0).getDetector().equals(Det.DECANT))
			{
				continue;
			}
			Suggestion s = asked.get(0);
			long before = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			long booked = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit() - before;
			assertTrue(bought + " bought: the second part has a profit", booked > 0);
			assertTrue(bought + " bought: says " + s.guessDelta() + ", books " + booked, s.guessDelta() == null || s.guessDelta() == booked);
			k.scan();
			assertTrue(bought + " bought: the first part is still asked about, and not as a decant", k.service.view().getSuggestions().stream()
				.anyMatch(x -> x.getItemId() == 6685 && x.getUncovered() >= 40 && !x.getDetector().equals(Det.DECANT)));
			answered++;
		}
		assertTrue("answered " + answered, answered > 15);
	}

	/** Every ingredient was sold on its own before the sale: the ledger refuses the answer, and the question says so beforehand. */
	@Test
	public void aDecantWithNothingLeftToMakeItFrom()
	{
		for (boolean moved : new boolean[]{false, true})
		{
			UnresolvedKit k = new UnresolvedKit();
			k.buy(A, 6687, 100, 6_000L, T);
			k.sell(A, 6687, 100, 6_500L, T + H);
			if (moved)
			{
				// some came from another account: those can have been used
				k.engine.append(A, Collections.singletonList(MovementRecord.builder().id("m").account(A).itemId(6687)
					.qty(100).value(600_000L).type(MovementKind.OPENING).at(T + 2 * H)
					.origin(Origin.USER).build())).join();
			}
			order(k, "sale", 6685, false, 9_000L, T + 5 * H, 75);
			k.scan();
			List<Suggestion> asked = k.service.view().getSuggestions();
			Suggestion s = asked.stream().filter(x -> x.getDetector().equals(Det.DECANT)).findFirst().get();
			assertEquals(s.getWhatWeSaw(), !moved, s.getWhatWeSaw().endsWith("so it needs another answer."));
			assertEquals("no figure", null, s.guessDelta());
			String refused = null;
			try
			{
				k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			}
			catch (UnresolvedService.AnswerException e)
			{
				refused = e.getMessage();
			}
			assertEquals(moved ? null : "None of its ingredients were left before this sale", refused);
		}
	}

	/**
	 * Decants and sets sold in parts, with ingredients bought, sold on their own, kept, and had from before, before and between the parts: an answer is
	 * refused only when the question says so, and a figure on the question is what the answer books. Without a sure one there is none.
	 */
	@Test
	public void theFigureIsWhatTheAnswerBooks()
	{
		int figures = 0, none = 0;
		int from = Integer.getInteger("v2.figures.seed", 1);
		for (int seed = from; seed < from + Integer.getInteger("v2.figures.runs", 600); seed++)
		{
			Random r = new Random(seed);
			boolean decant = r.nextBoolean();
			int product = decant ? 6685 : 11802;
			int[] of = decant ? new int[]{6687} : new int[]{11810, 11798};
			UnresolvedKit k = new UnresolvedKit();
			StringBuilder story = new StringBuilder("seed " + seed);
			long[] qty = new long[1 + r.nextInt(4)];
			Arrays.setAll(qty, i -> 1 + r.nextInt(decant ? 40 : 4));
			long all = Arrays.stream(qty).sum(), filled = 0, t = T;
			for (int i = 0; i < qty.length; i++)
			{
				for (int j = r.nextInt(i == 0 ? 4 : 3); j > 0; j--)
				{
					int item = of[r.nextInt(of.length)];
					long units = 1 + r.nextInt((int) Math.max(2, decant ? all * 4 / 3 : all));
					boolean buy = r.nextInt(5) > 0;
					units = buy ? units : Math.max(1, units / 3);
					long price = (decant ? 6_000 : 6_000_000) + r.nextInt(1000);
					int other = r.nextInt(12);
					t += 60_000;
					if (other == 0)
					{
						k.engine.append(A, Collections.singletonList(MovementRecord.builder().id("had" + t).account(A).itemId(item).qty(units).value(units * price)
							.type(MovementKind.OPENING).at(t).origin(Origin.USER).build())).join();
						story.append(", had ").append(item).append('x').append(units);
						continue;
					}
					String trade = k.trade(A, item, buy, units, price, t, false);
					story.append(buy ? ", buy " : ", sell ").append(item).append('x').append(units);
					if (other == 1 && buy)
					{
						k.move(A, item, trade, (units + 1) / 2, Pool.PERSONAL, t + 1);
						story.append(" (half kept)");
					}
				}
				k.clock.set(t += 60_000);
				filled += qty[i];
				k.engine.append(A, Arrays.asList(
					TradeRecord.builder().id("sale").account(A).itemId(product).buy(false).totalQty(all).filledQty(filled).spent(filled * (decant ? 9_000 : 15_000_000))
						.state(filled == all ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(T + 1).updatedAt(t).slot(1).build(),
					FillRecord.builder().tradeId("sale").seq(i).account(A).itemId(product).buy(false).qty(qty[i]).spent(qty[i] * (decant ? 9_000 : 15_000_000))
						.atMin(t).atMax(t).quality(Quality.LIVE).build())).join();
				story.append(", SOLD ").append(qty[i]);
			}
			k.scan();
			Suggestion s = k.service.view().getSuggestions().stream().filter(x -> x.getItemId() == product
				&& (x.getDetector().equals(Det.DECANT) || x.getDetector().equals(Det.RECIPE))).findFirst().orElse(null);
			if (s == null || s.getWhatWeSaw().endsWith("so it needs another answer."))
			{
				continue;
			}
			long before = k.engine.totals(0, Long.MAX_VALUE, null).join().getTotal().getProfit();
			k.service.accept(s.getKey(), s.getGuessChoice(), null, false, false);
			PeriodTotals after = k.engine.totals(0, Long.MAX_VALUE, null).join();
			if (s.guessDelta() == null)
			{
				none++;
				continue;
			}
			figures++;
			// (the profit of an ingredient's own sale can move with it: then it is what the total changes by)
			long booked = after.getByItem().containsKey(product) ? after.getByItem().get(product).getProfit() : 0;
			assertTrue(story + ": says " + s.guessDelta() + ", books " + booked + ". " + s.getWhatWeSaw(),
				s.guessDelta() == booked || s.guessDelta() == after.getTotal().getProfit() - before);
		}
		assertTrue("figures " + figures + ", none " + none, figures > none && none > 10);
	}

	/** Answered while it sells: what sells after the answer is asked about too, whatever the answer was. */
	@Test
	public void whatSellsAfterTheAnswerIsAskedAbout()
	{
		for (String answer : new String[]{AnswerId.KEPT, AnswerId.COST, Det.CROSS_ACCOUNT})
		{
			UnresolvedKit k = new UnresolvedKit();
			boolean other = answer.equals(Det.CROSS_ACCOUNT);
			String b = k.buy(other ? B : A, 4151, 100, 1_600_000L, T - (other ? 4 : 40) * D);
			if (!other)
			{
				k.move(A, 4151, b, 100, Pool.PERSONAL, T - 39 * D);
			}
			part(k, 0, 40, 40, T);
			k.scan();
			Suggestion s = k.service.view().getSuggestions().get(0);
			Choice c = s.getChoices().stream().filter(x -> x.getId().startsWith(answer)).findFirst().get();
			k.service.accept(s.getKey(), c.getId(), c.getInput() == Choice.Input.COST ? "1.5m" : null, false, false);
			k.scan();
			assertEquals(answer, 0, k.service.view().getSuggestions().size());
			part(k, 1, 60, 100, T + H);
			k.scan();
			assertEquals(answer, 1, k.service.view().getSuggestions().size());
			assertEquals(answer, 60, k.service.view().getSuggestions().get(0).getQty());
			// the same records a later start finds: a version that kept quiet about these units left them so
			UnresolvedKit later = new UnresolvedKit(k.store);
			later.clock.set(k.clock.get() + D);
			later.scan();
			assertEquals(answer + ", at the next start", 1, later.service.view().getSuggestions().size());
			assertEquals(answer + ", at the next start", 60, later.service.view().getSuggestions().get(0).getQty());
		}
	}

	private static void part(UnresolvedKit k, int seq, long qty, long filled, long at)
	{
		k.clock.set(Math.max(k.clock.get(), at));
		k.engine.append(A, Arrays.<LedgerRecord>asList(TradeRecord.builder().id("sale").account(A).itemId(4151).buy(false).totalQty(100).filledQty(filled)
				.spent(filled * 1_800_000L).state(filled == 100 ? TradeState.COMPLETE : TradeState.ACTIVE).createdAt(T - 1000).updatedAt(at).slot(1).build(),
			FillRecord.builder().tradeId("sale").seq(seq).account(A).itemId(4151).buy(false).qty(qty).spent(qty * 1_800_000L).atMin(at).atMax(at)
				.quality(Quality.LIVE).build())).join();
	}
}
