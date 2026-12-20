package com.flippingutilities.v2.model;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import org.junit.Test;
import static org.junit.Assert.assertEquals;

/** The hand-written id and ref checks agree with the patterns they replace (every id of every line read goes through them). */
public class RefsTest
{
	private static final String CHARS = "aZ09_.-:fm/ é\u0660";

	@Test
	public void handChecksMatchThePatterns()
	{
		List<String> fixed = Arrays.asList("", "a", "f:", "m:", "f::1", "f:a:", "f:a:1", "f:a:123456789", "f:a:1234567890", "m:a",
			"m:a:1", "f:a:b:1", "x:a", "f:a:\u0661", "M:a", "f:a:-1", "f:" + repeat(64) + ":0", "f:" + repeat(65) + ":0",
			"m:" + repeat(64), "m:" + repeat(65), repeat(64), repeat(65), "e2b1c0de-1111-4a4a-9b9b-0123456789ab");
		for (String s : fixed)
		{
			check(s);
		}
		Random r = new Random(7);
		for (int i = 0; i < 200_000; i++)
		{
			StringBuilder b = new StringBuilder();
			if (r.nextInt(3) > 0)
			{
				b.append(r.nextBoolean() ? "f:" : "m:");
			}
			int n = r.nextInt(r.nextInt(10) == 0 ? 80 : 12);
			for (int k = 0; k < n; k++)
			{
				b.append(CHARS.charAt(r.nextInt(CHARS.length())));
			}
			if (r.nextBoolean())
			{
				b.append(':').append(r.nextInt(r.nextBoolean() ? 10 : Integer.MAX_VALUE));
			}
			check(b.toString());
		}
		assertEquals(false, Refs.isValidId(null));
		assertEquals(false, Refs.isValid(null));
	}

	private static void check(String s)
	{
		assertEquals("id " + s, Refs.ID.matcher(s).matches(), Refs.isValidId(s));
		assertEquals("ref " + s, Refs.REF.matcher(s).matches(), Refs.isValid(s));
	}

	private static String repeat(int n)
	{
		StringBuilder b = new StringBuilder();
		for (int i = 0; i < n; i++)
		{
			b.append((char) ('a' + i % 26));
		}
		return b.toString();
	}
}
