package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.RandomJournal;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** The closed-month format against the text it was made from: whole, by item, by kind and from an offset; then damaged. */
public class MonthFileTest
{
	private static final long JAN = 1_767_225_600_000L;

	/** A line of the reference: the text itself. */
	private static final class Line
	{
		long offset;
		byte[] bytes;
		JournalLines.Decoded d;
	}

	private static JournalLines.Decoded decode(long offset, String line)
	{
		try
		{
			return JournalLines.decode(line, JAN);
		}
		catch (RuntimeException e)
		{
			return null;
		}
	}

	static JournalLines.Decoded decodeLine(byte[] text)
	{
		int end = text.length > 0 && text[text.length - 1] == '\r' ? text.length - 1 : text.length;
		return end == 0 ? null : decode(0, new String(text, 0, end, StandardCharsets.UTF_8));
	}

	static byte[] journal(Random random, boolean ordinary, int lines) throws IOException
	{
		RandomJournal journal = new RandomJournal(random, ordinary);
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		int n = 0;
		for (long at = JAN; n < lines; at += random.nextInt(400_000))
		{
			for (String l : journal.next(at))
			{
				out.write(l.getBytes(StandardCharsets.UTF_8));
				out.write('\n');
				n++;
			}
			if (!ordinary && random.nextInt(100) == 0)
			{
				// not even text
				byte[] b = new byte[random.nextInt(60)];
				random.nextBytes(b);
				for (int i = 0; i < b.length; i++)
				{
					b[i] = b[i] == '\n' ? 1 : b[i];
				}
				out.write(b);
				out.write('\n');
				n++;
			}
		}
		return out.toByteArray();
	}

	private static List<Line> lines(byte[] text)
	{
		List<Line> out = new ArrayList<>();
		int start = 0;
		for (int i = 0; i < text.length; i++)
		{
			if (text[i] == '\n')
			{
				Line l = new Line();
				l.offset = start;
				l.bytes = Arrays.copyOfRange(text, start, i);
				int end = i > start && text[i - 1] == '\r' ? i - 1 : i;
				l.d = end == start ? null : decode(start, new String(text, start, end - start, StandardCharsets.UTF_8));
				out.add(l);
				start = i + 1;
			}
		}
		return out;
	}

	private static byte[] build(byte[] text)
	{
		return new MonthFile.Builder(MonthFileTest::decode, false).add(text, 0, text.length).build();
	}

	/** What the filter should give, from the text alone. */
	private static void compare(String what, List<Line> all, MonthFile f, RowFilter filter) throws IOException
	{
		List<Line> expected = new ArrayList<>();
		for (Line l : all)
		{
			if (filter.wants(l.d == null ? null : l.d.record, l.offset, l.d == null ? new int[0] : l.d.items))
			{
				expected.add(l);
			}
		}
		int[] i = {0};
		f.read(filter, (offset, length, d, text, items) ->
		{
			if (items == null)
			{
				// not understood when the month was closed: every read gets it, and the store decides like this
				JournalLines.Decoded now = decodeLine(text);
				items = now == null ? new int[0] : now.items;
				if (!filter.wants(now == null ? null : now.record, offset, items))
				{
					return;
				}
			}
			assertTrue(what + ": more lines than expected", i[0] < expected.size());
			Line l = expected.get(i[0]++);
			assertEquals(what, l.offset, offset);
			assertEquals(what, l.bytes.length + 1, length);
			if (d == null || filter == RowFilter.LINES)
			{
				assertArrayEquals(what, l.bytes, text);
			}
			if (d != null)
			{
				assertEquals(what, l.d.record, d.record);
				assertEquals(what, l.d.arrivedAt, d.arrivedAt);
				assertEquals(what, l.d.remote, d.remote);
			}
			assertArrayEquals(what, l.d == null ? new int[0] : l.d.items, items);
		}, (offset, lines) -> fail(what + ": damaged at " + offset));
		assertEquals(what, expected.size(), i[0]);
	}

	@Test
	public void everyReadGivesWhatTheTextHolds() throws Exception
	{
		for (int seed = 0; seed < 14; seed++)
		{
			Random random = new Random(seed);
			boolean ordinary = seed % 3 == 0;
			// some months are longer than two row groups
			byte[] text = journal(random, ordinary, seed % 7 == 0 ? 2 * RowGroup.ROWS + 500 : 1 + random.nextInt(1500));
			List<Line> all = lines(text);
			MonthFile f = MonthFile.of(build(text));
			assertEquals(text.length, f.bytes());
			assertEquals(all.size(), f.lines());
			compare(seed + " lines", all, f, RowFilter.LINES);
			compare(seed + " all", all, f, RowFilter.ALL);
			compare(seed + " choices", all, f, RowFilter.CHOICES);
			compare(seed + " results", all, f, RowFilter.RESULTS);
			Set<Integer> items = new HashSet<>();
			all.forEach(l -> Arrays.stream(l.d == null ? new int[0] : l.d.items).forEach(items::add));
			List<Integer> some = new ArrayList<>(items);
			Collections.shuffle(some, random);
			for (int k = 0; k < Math.min(12, some.size()); k++)
			{
				compare(seed + " item", all, f, RowFilter.items(Collections.singleton(some.get(k))));
				compare(seed + " items", all, f, RowFilter.items(some.subList(0, k)));
				long from = all.get(random.nextInt(all.size())).offset;
				compare(seed + " from " + from, all, f, RowFilter.from(from));
				compare(seed + " from " + (from + 1), all, f, RowFilter.from(from + 1));
			}
			compare(seed + " no such item", all, f, RowFilter.items(Collections.singleton(123_456_789)));
			compare(seed + " past the end", all, f, RowFilter.from(text.length));
		}
	}

	/** What the plugin writes must take the columns: as text it would be right, but large and slow. */
	@Test
	public void ordinaryLinesBecomeColumns() throws Exception
	{
		byte[] text = journal(new Random(1), true, 3000);
		int[] asText = new int[1];
		MonthFile.of(build(text)).read(RowFilter.ALL, (offset, length, d, line, items) ->
		{
			if (d == null && !new String(line, StandardCharsets.UTF_8).startsWith("{\"k\":\"xv\""))
			{
				asText[0]++;
			}
		}, (offset, lines) -> fail());
		assertEquals("trades, fills or transactions kept as text", 0, asText[0]);
	}

	@Test
	public void textOnlyGivesTheSameLines() throws Exception
	{
		byte[] text = journal(new Random(2), false, 900);
		byte[] file = new MonthFile.Builder(MonthFileTest::decode, true).add(text, 0, text.length).build();
		compare("text only", lines(text), MonthFile.of(file), RowFilter.LINES);
	}

	/** Late lines are added group by group: the old groups are kept, except a small last one. */
	@Test
	public void addingLinesEqualsWritingThemAtOnce() throws Exception
	{
		Random random = new Random(4);
		byte[] text = journal(random, false, RowGroup.ROWS + 900);
		List<Line> all = lines(text);
		byte[] file = null;
		int from = 0;
		while (from < text.length)
		{
			int to = from == 0 ? (int) all.get(RowGroup.ROWS + 20).offset : (int) all.get(Math.min(all.size() - 1,
				Collections.binarySearch(offsets(all), (long) from) + 1 + random.nextInt(300))).offset;
			to = to <= from ? text.length : to;
			MonthFile.Builder b = new MonthFile.Builder(MonthFileTest::decode, false);
			if (file != null)
			{
				b.keep(MonthFile.of(file));
			}
			file = b.add(text, from, to).build();
			from = to;
		}
		MonthFile f = MonthFile.of(file);
		compare("added", all, f, RowFilter.LINES);
		assertEquals("few groups", 2, f.groups().size());
	}

	private static List<Long> offsets(List<Line> all)
	{
		List<Long> out = new ArrayList<>();
		all.forEach(l -> out.add(l.offset));
		return out;
	}

	// ------------------------------------------------------------------ damage

	/** Every line read is right, and every line missing is inside a part reported as damaged. */
	private static long readDamaged(List<Line> all, byte[] file) throws IOException
	{
		MonthFile f = MonthFile.of(file);
		assertFalse("a damaged file isn't taken for a newer one", f.isNewer());
		Set<Long> read = new HashSet<>();
		Set<Long> starts = new HashSet<>();
		List<Long> offsets = offsets(all);
		f.read(RowFilter.LINES, (offset, length, d, text, items) ->
		{
			Line l = all.get(Collections.binarySearch(offsets, offset));
			assertArrayEquals(l.bytes, text);
			assertTrue("once", read.add(offset));
		}, (offset, lines) -> starts.add(offset));
		if (starts.contains(-1L))
		{
			assertEquals(0, read.size());
			return all.size();
		}
		assertEquals("offsets are kept", all.get(all.size() - 1).offset + all.get(all.size() - 1).bytes.length + 1, f.bytes());
		long missing = 0;
		for (int i = 0; i < all.size(); i++)
		{
			if (!read.contains(all.get(i).offset))
			{
				missing++;
				assertTrue("told of the damage at line " + i, starts.contains(all.get(i / RowGroup.ROWS * RowGroup.ROWS).offset));
			}
		}
		return missing;
	}

	@Test
	public void damageCostsOneRowGroup() throws Exception
	{
		byte[] text = journal(new Random(5), true, 3 * RowGroup.ROWS - 60);
		List<Line> all = lines(text);
		byte[] good = build(text);
		MonthFile f = MonthFile.of(good);
		assertEquals(3, f.groups().size());
		assertEquals(0, readDamaged(all, good));
		for (MonthFile.Group g : f.groups())
		{
			byte[] bad = good.clone();
			bad[g.fileOffset + g.fileBytes / 2] ^= 4;
			assertEquals(g.lines, readDamaged(all, bad));

			// late lines added to the damaged file: the damage stays what it is
			byte[] late = "{\"k\":\"zz\"}\n".getBytes(StandardCharsets.UTF_8);
			byte[] again = new MonthFile.Builder(MonthFileTest::decode, false).keep(MonthFile.of(bad)).add(late, 0, late.length).build();
			byte[] withLate = Arrays.copyOf(text, text.length + late.length);
			System.arraycopy(late, 0, withLate, text.length, late.length);
			assertEquals(text.length + late.length, MonthFile.of(again).bytes());
			long[] lines = {0};
			MonthFile.of(again).read(RowFilter.LINES, (offset, length, d, line, items) -> lines[0]++, (offset, n) ->
				assertEquals(g.offset, offset));
			assertEquals(all.size() - g.lines + 1, lines[0]);
		}
		// either directory alone is enough
		byte[] front = good.clone();
		front[9] ^= 1;
		assertEquals(0, readDamaged(all, front));
		byte[] back = good.clone();
		back[good.length - 20] ^= 1;
		assertEquals(0, readDamaged(all, back));
		front[good.length - 20] ^= 1;
		assertEquals("both: nothing can be found", all.size(), readDamaged(all, front));
		// cut anywhere: whole groups before the cut are read
		MonthFile.Group second = f.groups().get(1);
		int end = second.fileOffset + second.fileBytes;
		assertEquals(all.size() - RowGroup.ROWS, readDamaged(all, Arrays.copyOf(good, end - 1)));
		assertEquals(all.size() - 2L * RowGroup.ROWS, readDamaged(all, Arrays.copyOf(good, end)));
		for (int n = 0; n < 40; n++)
		{
			readDamaged(all, Arrays.copyOf(good, n * 3));
		}
	}

	@Test
	public void lostLinesKeepTheOffsetsOfTheNextOnes() throws Exception
	{
		byte[] late = "{\"k\":\"zz\"}\n".getBytes(StandardCharsets.UTF_8);
		MonthFile f = MonthFile.of(new MonthFile.Builder(MonthFileTest::decode, false).lost(5000).add(late, 0, late.length).build());
		assertEquals(5000 + late.length, f.bytes());
		long[] at = {-1, -1};
		f.read(RowFilter.ALL, (offset, length, d, text, items) -> at[0] = offset, (offset, lines) -> at[1] = offset);
		assertEquals(5000, at[0]);
		assertEquals(0, at[1]);
	}

	@Test
	public void aNewerFormatIsRecognised() throws Exception
	{
		byte[] file = build(journal(new Random(6), true, 50));
		byte[] newer = file.clone();
		newer[4]++;
		assertFalse("one end only: damage", MonthFile.of(newer).isNewer());
		newer[file.length - 5]++;
		assertTrue(MonthFile.of(newer).isNewer());
		newer[7] ^= 9; // whatever is inside
		assertTrue(MonthFile.of(newer).isNewer());
	}

	/** A sink's own failure isn't taken for damage. */
	@Test(expected = IllegalStateException.class)
	public void theSinksFailurePassesThrough() throws Exception
	{
		MonthFile.of(build(journal(new Random(6), true, 50))).read(RowFilter.ALL, (offset, length, d, text, items) ->
		{
			throw new IllegalStateException("the sink's");
		}, (offset, lines) -> fail("not damage"));
	}
}
