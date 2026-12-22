package com.flippingutilities.controller;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

public class BuyLimitSizesTest
{
	@Test
	public void anUnknownItemIsLookedUpOnceOnTheClientThread()
	{
		Map<Integer, Integer> stats = new HashMap<>();
		List<Runnable> clientThread = new ArrayList<>();
		int[] learned = {0};
		BuyLimitSizes sizes = new BuyLimitSizes(id -> stats.getOrDefault(id, 0), clientThread::add, () -> learned[0]++);

		assertEquals(0, sizes.of(561));
		assertEquals(0, sizes.of(561));
		assertEquals("asked once", 1, clientThread.size());
		clientThread.remove(0).run();
		assertEquals("no stats yet: nothing to show again", 0, learned[0]);

		stats.put(561, 18_000);
		assertEquals(0, sizes.of(561));
		clientThread.remove(0).run();
		assertEquals(1, learned[0]);
		assertEquals(18_000, sizes.of(561));
		assertEquals(0, clientThread.size());
	}
}
