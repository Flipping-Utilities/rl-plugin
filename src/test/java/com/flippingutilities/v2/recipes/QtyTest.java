package com.flippingutilities.v2.recipes;

import com.google.gson.Gson;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class QtyTest
{
	@Test
	public void parsesDecimalsExactly()
	{
		assertEquals(Qty.of(1, 5), Qty.parse("0.2"));
		assertEquals(Qty.of(43, 40), Qty.parse("1.075"));
		assertEquals(Qty.of(2, 3), Qty.parse("2/3"));
		assertEquals(Qty.of(3), Qty.parse("3"));
		assertEquals(Qty.of(3), Qty.parse("3.0"));
	}

	@Test
	public void arithmeticStaysExact()
	{
		// 5 batches of a 0.2-thread recipe use exactly one thread
		assertEquals(Qty.ONE, Qty.parse("0.2").times(5));
		assertEquals(Qty.of(43), Qty.parse("1.075").times(40));
		assertEquals(Qty.of(1), Qty.of(1, 3).plus(Qty.of(2, 3)));
		assertEquals(Qty.of(3, 2), Qty.of(3).dividedBy(Qty.of(2)));
		assertEquals(1, Qty.of(3, 2).floor());
		assertEquals(2, Qty.of(3, 2).round());
		assertTrue(Qty.of(2, 3).compareTo(Qty.of(3, 4)) < 0);
	}

	@Test
	public void printsTheJsonForm()
	{
		assertEquals("0.2", Qty.parse("0.2").toString());
		assertEquals("1.075", Qty.parse("1.075").toString());
		assertEquals("2/3", Qty.of(2, 3).toString());
		assertEquals("7", Qty.of(14, 2).toString());
		assertFalse(Qty.of(2, 3).isDecimal());
	}

	@Test
	public void roundTripsThroughGson()
	{
		Gson gson = new Gson();
		assertEquals("0.2", gson.toJson(Qty.parse("0.2")));
		assertEquals("\"2/3\"", gson.toJson(Qty.of(2, 3)));
		assertEquals(Qty.parse("1.075"), gson.fromJson("1.075", Qty.class));
		assertEquals(Qty.of(2, 3), gson.fromJson("\"2/3\"", Qty.class));
		RecipeComponent c = gson.fromJson("{\"id\":1734,\"q\":0.2}", RecipeComponent.class);
		assertEquals(Qty.of(1, 5), c.getQty());
		assertEquals("{\"id\":1734,\"q\":0.2}", gson.toJson(c));
	}
}
