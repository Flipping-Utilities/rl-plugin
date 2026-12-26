package com.flippingutilities.v2.unresolved;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

import static com.flippingutilities.v2.unresolved.UnresolvedKit.A;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.H;
import static com.flippingutilities.v2.unresolved.UnresolvedKit.T;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Two PCs recorded orders just alike in one slot ({@link com.flippingutilities.v2.model.RecordedTwice}): the player is asked about those that
 * one order explains, and about no others.
 */
public class OneOrderOrTwoTest
{
	private static final int WHIP = 4151;

	private static List<Suggestion> asked(UnresolvedKit k)
	{
		List<Suggestion> out = new ArrayList<>(k.service.view().getSuggestions());
		out.removeIf(s -> !Det.BROKEN.equals(s.getDetector()));
		return out;
	}

	private static long bought(UnresolvedKit k)
	{
		return k.engine.snapshot().position(A, WHIP).getHeldQty();
	}

	/** The second PC found 5 of 10; the first one had seen 3. */
	private static UnresolvedKit apart()
	{
		UnresolvedKit k = new UnresolvedKit();
		k.order(A, WHIP, "pc1", 5, 100, 10, new long[]{3, T, 1});
		k.order(A, WHIP, "pc2", 5, 100, 10, new long[]{5, T + H, 0});
		k.scan();
		return k;
	}

	@Test
	public void theOneWithFewerUnitsIsTheExtraOne()
	{
		UnresolvedKit k = apart();
		List<Suggestion> asked = asked(k);
		assertEquals(1, asked.size());
		assertEquals(3, asked.get(0).getQty());
		assertTrue(asked.get(0).getWhatWeSaw(), asked.get(0).getWhatWeSaw().contains("one saw 3 of 10, the other 5"));
		// the first PC goes on with it before anybody answers
		k.order(A, WHIP, "pc3", 6, 100, 10, new long[]{1, T + H, 1});
		k.scan();
		assertEquals("another slot changes nothing", 1, asked(k).size());
		k.service.accept(asked.get(0).getKey(), AnswerId.DELETE, null, false, false);
		k.scan();
		assertEquals(Collections.emptyList(), asked(k));
		assertEquals("5 of it, and the other order's", 6, bought(k));
	}

	@Test
	public void bothAreReal()
	{
		UnresolvedKit k = apart();
		k.service.accept(asked(k).get(0).getKey(), AnswerId.LEAVE, null, false, false);
		k.scan();
		assertEquals(Collections.emptyList(), asked(k));
		assertEquals(8, bought(k));
	}

	@Test
	public void whatOneOrderCantExplainIsNotAsked()
	{
		for (long[][] second : Arrays.asList(
			new long[][]{{2, T + H, 0}}, // fewer than the first one had by then
			new long[][]{{5, T + H, 1}}, // it saw its first units come
			new long[][]{{3, T + H, 0}})) // exactly as it was left: they are one, and get joined when they are synced
		{
			UnresolvedKit k = new UnresolvedKit();
			k.order(A, WHIP, "pc1", 5, 100, 10, new long[]{3, T, 1});
			k.order(A, WHIP, "pc2", 5, 100, 10, second);
			k.scan();
			assertEquals(Arrays.toString(second[0]), Collections.emptyList(), asked(k));
		}
	}

	/** Another item's order was in the slot in between; the PC that placed it synced after the question came up. */
	@Test
	public void anOrderInBetweenEndsTheQuestion()
	{
		UnresolvedKit k = apart();
		assertEquals(1, asked(k).size());
		k.order(A, 561, "between", 5, 10, 10, new long[]{10, T + H / 2, 1});
		k.service.incremental(k.engine.snapshot());
		assertEquals(Collections.emptyList(), asked(k));
	}
}
