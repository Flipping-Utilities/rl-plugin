package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.storage.JournalLines;
import java.nio.charset.StandardCharsets;
import java.util.*;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.*;

/**
 * The closed-month format against {@link HandWrittenLines}: every read of files closed in random slices, then every byte of a
 * small file flipped, every cut, and zeros from or up to every place.
 */
public class ClosedMonthFuzzTest
{
	static int columns;

	static void check(String what, List<HandWrittenLines.L> all, MonthFile f, RowFilter filter) throws Exception
	{
		List<HandWrittenLines.L> want = new ArrayList<>();
		for (HandWrittenLines.L l : all)
		{
			if (filter.wants(l.d == null ? null : l.d.record, l.off, l.d == null ? new int[0] : l.d.items))
			{
				want.add(l);
			}
		}
		int[] i = {0};
		f.read(filter, (off, len, d, text, items) ->
		{
			if (items == null)
			{
				// nobody understood it: every read gets it, and the store decides like this
				JournalLines.Decoded now = MonthFileTest.decodeLine(text);
				items = now == null ? new int[0] : now.items;
				if (!filter.wants(now == null ? null : now.record, off, items))
				{
					return;
				}
			}
			HandWrittenLines.L l = want.get(i[0]++);
			String w = what;
			assertEquals(w, l.off, off);
			assertEquals(w, l.b.length + 1, len);
			if (text != null)
			{
				assertArrayEquals(w, l.b, text);
			}
			else
			{
				assertNotNull(d);
			}
			if (d != null)
			{
				columns++;
				assertNotNull(w, l.d);
				assertEquals(w, l.d.record, d.record);
				assertEquals(w, l.d.arrivedAt, d.arrivedAt);
				assertEquals(w, l.d.remote, d.remote);
				assertArrayEquals(w, l.d.items, d.items);
			}
			assertArrayEquals(w, l.d == null ? new int[0] : l.d.items, items);
		}, (o, n) -> fail(what + " damage at " + o));
		assertEquals(what, want.size(), i[0]);
	}

	@Test
	public void everyReadOfOddLines() throws Exception
	{
		rounds(0, 12);
	}

	@Test
	@Category(SlowTests.class)
	public void everyReadOfManyOddLines() throws Exception
	{
		rounds(12, 150);
		assertTrue(columns > 10_000);
	}

	private static void rounds(int first, int last) throws Exception
	{
		int total = 0;
		for (int seed = first; seed < last; seed++)
		{
			HandWrittenLines z = new HandWrittenLines(seed);
			byte[] t = z.journal(seed % 25 == 0 ? RowGroup.ROWS * 2 + 77 : seed % 25 == 1 ? RowGroup.ROWS : 1 + z.r.nextInt(900));
			List<HandWrittenLines.L> all = HandWrittenLines.parse(t);
			total += all.size();
			// in random slices, as re-seals do
			byte[] file = null;
			int from = 0;
			int k = 0;
			while (from < t.length || file == null)
			{
				k = Math.min(all.size(), k + 1 + z.r.nextInt(all.size()));
				int to = k == all.size() ? t.length : (int) all.get(k).off;
				MonthFile.Builder b = new MonthFile.Builder(HandWrittenLines::decode, z.r.nextInt(12) == 0);
				if (file != null)
				{
					b.keep(MonthFile.of(file));
				}
				file = b.add(t, from, to).merges(to, 5).build();
				from = to;
			}
			MonthFile f = MonthFile.of(file);
			assertEquals(t.length, f.bytes());
			assertEquals(all.size(), f.lines());
			String w = "seed " + seed;
			check(w + " lines", all, f, RowFilter.LINES);
			check(w + " all", all, f, RowFilter.ALL);
			check(w + " choices", all, f, RowFilter.CHOICES);
			check(w + " results", all, f, RowFilter.RESULTS);
			TreeSet<Integer> items = new TreeSet<>();
			for (HandWrittenLines.L l : all)
			{
				for (int x : l.d == null ? new int[0] : l.d.items)
				{
					items.add(x);
				}
			}
			List<Integer> il = new ArrayList<>(items);
			for (int n = 0; n < 6 && !il.isEmpty(); n++)
			{
				check(w + " item", all, f, RowFilter.items(Collections.singleton(il.get(z.r.nextInt(il.size())))));
				Set<Integer> some = new HashSet<>();
				for (int j = z.r.nextInt(5); j >= 0; j--)
				{
					some.add(il.get(z.r.nextInt(il.size())));
				}
				check(w + " items", all, f, RowFilter.items(some));
				check(w + " from", all, f, RowFilter.from(z.r.nextInt(t.length + 3)));
				check(w + " from line", all, f, RowFilter.from(all.get(z.r.nextInt(all.size())).off));
			}
		}
	}

	/** Every byte of a small file flipped and every cut; random damage of a three-group file. */
	@Test
	@Category(SlowTests.class)
	public void damageAnywhereCostsOnlyWhatItHits() throws Exception
	{
		HandWrittenLines z = new HandWrittenLines(99);
		byte[] t = z.journal(60);
		byte[] good = new MonthFile.Builder(HandWrittenLines::decode, false).add(t, 0, t.length).build();
		List<HandWrittenLines.L> all = HandWrittenLines.parse(t);
		int newer = 0;
		for (int i = 0; i < good.length; i++)
		{
			for (int m : new int[]{1, 2, 0x80, 0xff})
			{
				byte[] b = good.clone();
				b[i] ^= m;
				newer += damaged("flip " + i + "^" + m, all, b);
			}
			newer += damaged("cut " + i, all, Arrays.copyOf(good, i));
			byte[] zeros = good.clone();
			Arrays.fill(zeros, i, zeros.length, (byte) 0);
			newer += damaged("zeros from " + i, all, zeros);
			byte[] z2 = good.clone();
			Arrays.fill(z2, 0, i, (byte) 0);
			newer += damaged("zeros to " + i, all, z2);
		}
		byte[] t3 = z.journal(RowGroup.ROWS * 3 - 5);
		byte[] g3 = new MonthFile.Builder(HandWrittenLines::decode, false).add(t3, 0, t3.length).build();
		List<HandWrittenLines.L> all3 = HandWrittenLines.parse(t3);
		for (int n = 0; n < 60; n++)
		{
			byte[] b = g3.clone();
			int at = z.r.nextInt(b.length);
			for (int e = Math.min(b.length, at + 1 + z.r.nextInt(n % 3 == 0 ? 4096 : 3)); at < e; at++)
			{
				b[at] ^= 1 + z.r.nextInt(255);
			}
			damaged("big " + n, all3, b);
		}
		assertEquals("damage isn't a newer format", 0, newer);
		assertEquals("reading a damaged file never throws", 0, thrown);
	}

	static int thrown;

	/** @return 1 when taken for a newer format */
	static int damaged(String what, List<HandWrittenLines.L> all, byte[] b) throws Exception
	{
		MonthFile f;
		try
		{
			f = MonthFile.of(b);
		}
		catch (RuntimeException e)
		{
			thrown++;
			if (thrown < 12 || thrown % 500 == 0)
			{
			}
			return 0;
		}
		if (f.isNewer())
		{
			return 1;
		}
		Map<Long, HandWrittenLines.L> by = new HashMap<>();
		all.forEach(l -> by.put(l.off, l));
		Set<Long> read = new HashSet<>();
		List<long[]> gone = new ArrayList<>();
		f.read(RowFilter.LINES, (off, len, d, text, items) ->
		{
			HandWrittenLines.L l = by.get(off);
			assertNotNull(what, l);
			assertArrayEquals(what, l.b, text);
			assertTrue(what, read.add(off));
		}, (o, n) -> gone.add(new long[]{o, n}));
		long lost = gone.stream().mapToLong(g -> g[0] < 0 ? all.size() : g[1]).sum();
		assertEquals(what + ": what is missing is reported", all.size() - read.size(), lost);
		// a rebuild on top keeps what was there
		if (!f.isDamaged() && all.size() < 100)
		{
			byte[] late = "{\"k\":\"zz\"}\n".getBytes(StandardCharsets.UTF_8);
			MonthFile g = MonthFile.of(new MonthFile.Builder(HandWrittenLines::decode, false).keep(f).add(late, 0, late.length).build());
			int[] n = {0};
			g.read(RowFilter.LINES, (off, len, d, text, items) -> n[0]++, (o, k) -> { });
			assertEquals(what, read.size() + 1, n[0]);
			assertEquals(what, f.bytes() + late.length, g.bytes());
		}
		return 0;
	}
}
