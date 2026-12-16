package com.flippingutilities.v2.model;

import java.util.List;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import org.junit.Test;

public class RecordValidatorTest
{
	@Test
	public void everySampleIsValid()
	{
		for (LedgerRecord r : Samples.all())
		{
			assertEquals(RecordCodec.encode(r), "[]", RecordValidator.problems(r).toString());
		}
	}

	private static void invalid(LedgerRecord r, String expectedProblem)
	{
		List<String> p = RecordValidator.problems(r);
		assertTrue("expected '" + expectedProblem + "' in " + p, p.stream().anyMatch(s -> s.contains(expectedProblem)));
	}

	@Test
	public void profitArithmeticIsExact()
	{
		invalid(Samples.flip().toBuilder().profit(181L).build(), "profit 181 != ");
		invalid(Samples.flip().toBuilder().cost(null).build(), "profit must be null");
		invalid(Samples.flip().toBuilder().profit(null).build(), "profit must be set");
	}

	@Test
	public void legsAreUnitRangesThatNeverOverlap()
	{
		invalid(Samples.flip().toBuilder().clearInputs().input(Leg.of("f:b1:0", 0, 6)).input(Leg.of("f:b1:0", 5, 9))
			.build(), "overlapping legs");
		invalid(Samples.flip().toBuilder().clearInputs().input(Leg.of("f:b1:0", 3, 3)).build(), "bad unit range");
		invalid(Samples.flip().toBuilder().clearInputs().input(Leg.of("b1", 0, 10)).build(), "bad ref");
		invalid(Samples.flip().toBuilder().clearInputs().input(Leg.of("f:b1:0", 0, 9)).build(), "units must match");
	}

	@Test
	public void unfundedUnitsAreNeverAStoredFlip()
	{
		invalid(Samples.flip().toBuilder().clearInputs().cost(null).profit(null).build(), "a flip has inputs");
		// a frozen v1 result may be numbers only
		assertEquals("[]", RecordValidator.problems(Samples.flip().toBuilder().method(Method.LEGACY).clearInputs()
			.clearOutputs().build()).toString());
	}

	@Test
	public void awaitingRebuyHasNoInputsAndUnknownProfit()
	{
		invalid(Samples.awaitingRebuy().toBuilder().input(Leg.of("f:b9:0", 0, 1)).build(), "awaiting_rebuy has no inputs");
		invalid(Samples.awaitingRebuy().toBuilder().cost(1L).profit(1L).build(), "unknown cost and profit");
		invalid(Samples.flip().toBuilder().state(TxState.AWAITING_REBUY).build(), "only a reverse flip");
	}

	@Test
	public void writeoffModes()
	{
		invalid(Samples.writeoff(WriteoffMode.LOSS).toBuilder().profit(0L).build(), "profit 0 != ");
		invalid(Samples.writeoff(WriteoffMode.CLOSE).toBuilder().profit(-5_000L).build(), "writeoff close: profit 0");
		invalid(Samples.writeoff(WriteoffMode.LOSS).toBuilder().writeoffMode(null).build(), "writeoffMode is required");
		invalid(Samples.writeoff(WriteoffMode.LOSS).toBuilder().output(Leg.of("f:s1:0", 0, 1)).build(),
			"writeoff outputs can only be outflow movements");
		assertEquals("[]", RecordValidator.problems(Samples.writeoff(WriteoffMode.LOSS).toBuilder()
			.output(Leg.of("m:dropped", 0, 1)).build()).toString());
		// unknown cost: a loss is unknown, a close is still 0
		assertEquals("[]", RecordValidator.problems(Samples.writeoff(WriteoffMode.LOSS).toBuilder().cost(null)
			.profit(null).build()).toString());
		assertEquals("[]", RecordValidator.problems(Samples.writeoff(WriteoffMode.CLOSE).toBuilder().cost(null)
			.build()).toString());
	}

	@Test
	public void producedModes()
	{
		invalid(Samples.produced(ProducedMode.NONE).toBuilder().cost(0L).profit(196_000L).build(),
			"produced none: cost = proceeds - tax");
		invalid(Samples.produced(ProducedMode.ZERO).toBuilder().cost(1L).profit(195_999L).build(), "produced zero");
		invalid(Samples.produced(ProducedMode.MARKET).toBuilder().unitValue(151L).build(), "cost = unitValue * units");
		invalid(Samples.produced(ProducedMode.NONE).toBuilder().input(Leg.of("f:b1:0", 0, 1000)).build(),
			"no inputs");
	}

	@Test
	public void recipeTreeGuards()
	{
		TransactionRecord ok = Samples.recipe();
		RecipeNode root = ok.getTree();
		// cycle: the component node makes the product itself
		RecipeNode cyclic = root.toBuilder().clearChildren()
			.child(root.getChildren().get(0).toBuilder().itemId(100).build()).build();
		invalid(ok.toBuilder().tree(cyclic).build(), "recipe cycle");
		// an input leg not used by any node
		invalid(ok.toBuilder().tree(root.toBuilder().clearLegs().build()).build(), "exactly one tree node");
		// leftover units without a leftover lot
		RecipeNode noLeftover = root.toBuilder().clearChildren()
			.child(root.getChildren().get(0).toBuilder().leftover(null).build()).build();
		invalid(ok.toBuilder().tree(noLeftover).build(), "leftover required");
		// depth guard
		RecipeNode deep = RecipeNode.builder().itemId(1000).qty(1).leg(1).build();
		for (int i = 1; i <= RecipeNode.MAX_DEPTH + 1; i++)
		{
			deep = RecipeNode.builder().itemId(1000 + i).qty(1).otherCost(1).child(deep).build();
		}
		invalid(ok.toBuilder().tree(root.toBuilder().clearChildren().child(deep).build()).build(), "deeper than");
		invalid(ok.toBuilder().otherCost(2_000_000).profit(21_333_334L).build(), "otherCost must be the sum");
	}

	@Test
	public void decisionsCarryTheirArguments()
	{
		invalid(Samples.swap().toBuilder().to(null).build(), "unit range");
		invalid(Samples.swap().toBuilder().op(DecisionOp.WRITEOFF).build(), "writeoffMode (asked each time)");
		invalid(Samples.swap().toBuilder().op(DecisionOp.TRANSFER).build(), "toAccount");
		invalid(Samples.rule().toBuilder().applyTo(null).build(), "applyTo");
		invalid(Samples.rule().toBuilder().rule(Samples.rule().getRule().toBuilder().policy(PolicyType.MERCH_NEXT)
			.build()).build(), "one-shot");
		invalid(DecisionRecord.builder().id("d").type(DecisionType.DISMISS).build(), "suggestion key");
	}

	@Test
	public void policiesGroupsAccountsSuggestions()
	{
		invalid(Samples.merchNext().toBuilder().count(0L).build(), "count > 0");
		invalid(Samples.sell().toBuilder().addPool(Pool.MERCH).build(), "distinct");
		invalid(Samples.group().toBuilder().member(Samples.ACC).build(), "duplicate member");
		invalid(Samples.account().toBuilder().name(new AccountRecord.NameSince("Older", 0)).build(), "order seen");
		invalid(Samples.suggestion().toBuilder().key("recipe:100:trade-b+trade-a").build(), "sorted anchors");
		invalid(Samples.suggestion().toBuilder().origin(Origin.USER).build(), "migration or live");
	}

	@Test
	public void factsAreSane()
	{
		invalid(Samples.fill().toBuilder().atMax(Samples.fill().getAtMin() - 1).build(), "atMin must be <= atMax");
		invalid(Samples.fill().toBuilder().qty(0).build(), "qty must be > 0");
		invalid(Samples.movement().toBuilder().qty(5).build(), "consumed movements are outflows");
		invalid(Samples.trade().toBuilder().filledQty(11).build(), "filledQty must be <= totalQty");
		invalid(Samples.trade().toBuilder().id("has space").build(), "id must match");
	}

	@Test
	public void suggestionKeysAreStable()
	{
		assertEquals("recipe:100:a+b+c", SuggestionRecord.key("recipe", 100, java.util.Arrays.asList("c", "a", "b")));
	}

	@Test
	public void refs()
	{
		assertEquals("f:abc-1:3", Refs.fill("abc-1", 3));
		assertEquals("abc-1", Refs.id("f:abc-1:3"));
		assertEquals(3, Refs.seq("f:abc-1:3"));
		assertEquals("mv", Refs.id("m:mv"));
		assertTrue(Refs.isValid("f:7f1c2d3e-0000-4000-8000-000000000001:12"));
		assertTrue(!Refs.isValid("x:abc"));
	}

	@Test
	public void taxIsPerFillAtAtMax()
	{
		long before = 1748514600_000L - 1; // just before the 2025-05-29 change: 1%
		long after = 1748514600_000L;
		assertEquals(10 * 1000, Tax.fillTax(4151, 10, 1_000_000, before));
		assertEquals(10 * 2000, Tax.fillTax(4151, 10, 1_000_000, after));
		assertEquals(0, Tax.fillTax(13190, 1, 10_000_000, after)); // bond: always exempt
		assertEquals(5_000_000, Tax.fillTax(20997, 1, 300_000_000, after)); // cap
		assertEquals(0, Tax.fillTax(4151, 0, 0, after));
	}
}
