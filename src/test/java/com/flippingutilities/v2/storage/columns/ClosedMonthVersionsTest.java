package com.flippingutilities.v2.storage.columns;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32;
import org.junit.Test;
import static org.junit.Assert.*;

/** Two builds with the same file version, one knowing more kinds or values than the other. */
public class ClosedMonthVersionsTest
{
	/** The file with a text of its first group replaced (same length), checksums made right again: what a newer build would write. */
	public static byte[] withText(byte[] file, String from, String to)
	{
		MonthFile f = MonthFile.of(file);
		byte[] b = file.clone();
		byte[] x = from.getBytes(StandardCharsets.UTF_8);
		byte[] y = to.getBytes(StandardCharsets.UTF_8);
		assertEquals(x.length, y.length);
		MonthFile.Group g = f.groups().get(0);
		int at = -1;
		for (int i = g.fileOffset; i < g.fileOffset + g.fileBytes - x.length && at < 0; i++)
		{
			at = Arrays.equals(b, i, i + x.length, x, 0, x.length) ? i : -1;
		}
		assertTrue(at >= 0);
		System.arraycopy(y, 0, b, at, y.length);
		ColumnOut d = new ColumnOut();
		d.count(f.lines());
		d.count(f.bytes());
		d.count(f.mergedBytes());
		d.count(f.mergedCrc());
		d.count(f.groups().size());
		ColumnOut data = new ColumnOut();
		for (MonthFile.Group h : f.groups())
		{
			CRC32 c = new CRC32();
			c.update(b, h.fileOffset, h.fileBytes);
			d.count(h.lines);
			d.count(h.bytes);
			d.count(h.fileBytes);
			d.count(c.getValue());
			data.bytes(b, h.fileOffset, h.fileBytes);
		}
		return assemble(d.toBytes(), data.toBytes());
	}

	private static byte[] assemble(byte[] d, byte[] data)
	{
		CRC32 c = new CRC32();
		c.update(d);
		ColumnOut out = new ColumnOut();
		out.bytes("FUMC".getBytes(StandardCharsets.US_ASCII));
		out.raw(1);
		out.fixed32(d.length);
		out.bytes(d);
		out.fixed32(c.getValue());
		out.bytes(data);
		out.fixed32(d.length);
		out.bytes(d);
		out.fixed32(c.getValue());
		out.fixed32(d.length + 8);
		out.raw(1);
		out.bytes("FUMC".getBytes(StandardCharsets.US_ASCII));
		return out.toBytes();
	}

	private static byte[] twoTrades()
	{
		String t = "{\"k\":\"t\",\"i\":\"a\",\"it\":560,\"b\":true,\"q\":5,\"f\":5,\"sp\":50,\"st\":\"" + HandWrittenLines.STATES[2] + "\",\"c\":1,\"u\":2}\n"
			+ "{\"k\":\"t\",\"i\":\"b\",\"it\":560,\"b\":true,\"q\":5,\"f\":5,\"sp\":50,\"st\":\"" + HandWrittenLines.STATES[0] + "\",\"c\":1,\"u\":2}\n";
		byte[] b = t.getBytes(StandardCharsets.UTF_8);
		return new MonthFile.Builder(HandWrittenLines::decode, false).add(b, 0, b.length).build();
	}

	/**
	 * A value the columns shouldn't hold (only a build that broke {@link ColumnValues} writes one): its line alone is missing,
	 * and said to be; a backup reads the rest, and closing the month again keeps it as it is.
	 */
	@Test
	public void aValueThisBuildDoesntKnowCostsItsLineOnly() throws Exception
	{
		String known = HandWrittenLines.STATES[2];
		byte[] file = withText(twoTrades(), known, known.substring(1) + "Q");
		MonthFile f = MonthFile.of(file);
		assertFalse(f.isDamaged());
		int[] n = {0, 0};
		f.read(RowFilter.ALL, (off, len, d, text, items) -> n[d == null ? 1 : 0]++, (o, k) -> fail());
		assertEquals("one read, one that can't be", 1, n[0]);
		assertEquals(1, n[1]);
		long[] lines = {0, 0};
		f.read(RowFilter.LINES, (off, len, d, text, items) ->
		{
			assertEquals(len, text.length + 1);
			lines[0]++;
		}, (o, k) -> lines[1] += k);
		assertEquals("the other line", 1, lines[0]);
		assertEquals("told", 1, lines[1]);

		byte[] late = "{\"k\":\"zz\"}\n".getBytes(StandardCharsets.UTF_8);
		MonthFile again = MonthFile.of(new MonthFile.Builder(HandWrittenLines::decode, false).keep(f).add(late, 0, late.length).build());
		assertEquals("its group is carried over, not written again", 2, again.groups().size());
		MonthFile.Group g = again.groups().get(0);
		MonthFile.Group was = f.groups().get(0);
		assertEquals(was.crc, g.crc);
		assertEquals(f.bytes() + late.length, again.bytes());
	}

	/** A later build's values are written as text, which every build gives back. The lists only hold what version 1 started with. */
	@Test
	public void aNewValueIsKeptAsText()
	{
		com.flippingutilities.v2.model.WireEnum later = () -> "later";
		assertFalse(ColumnValues.holds(ColumnValues.TRADE_STATES, later));
		assertTrue(ColumnValues.holds(ColumnValues.WRITEOFFS, null));
		assertEquals("frozen: a value added later isn't added here", Arrays.asList(3, 3, 8, 2, 3, 3, 2), Arrays.asList(
			ColumnValues.TRADE_STATES.size(), ColumnValues.QUALITIES.size(), ColumnValues.TX_KINDS.size(), ColumnValues.TX_STATES.size(),
			ColumnValues.METHODS.size(), ColumnValues.POOLS.size(), ColumnValues.WRITEOFFS.size()));
	}

	/** A field an older build doesn't know, in a trade and a fill it does: a newer one reads the text, not the older one's record. */
	@Test
	public void aFieldAnOlderBuildDidntKnowIsKeptAsText() throws Exception
	{
		String t = "{\"k\":\"t\",\"i\":\"a\",\"it\":560,\"b\":true,\"q\":5,\"f\":5,\"sp\":50,\"st\":\"" + HandWrittenLines.STATES[2] + "\",\"c\":1,\"u\":2";
		String lines = t + "}\n" + t + ",\"est\":1}\n" + t + ",\"later\":7}\n";
		byte[] b = lines.getBytes(StandardCharsets.UTF_8);
		MonthFile f = MonthFile.of(new MonthFile.Builder(HandWrittenLines::decode, false).add(b, 0, b.length).build());
		java.util.List<Boolean> text = new java.util.ArrayList<>();
		f.read(RowFilter.ALL, (off, len, d, line, items) -> text.add(d == null), (o, k) -> fail());
		assertEquals(Arrays.asList(false, false, true), text);
	}

	/** An older build closes a month holding a choice and a trade it doesn't understand: no read of a newer one misses them. */
	@Test
	public void whatAnOlderBuildDidntUnderstandReachesEveryRead() throws Exception
	{
		String t = "{\"k\":\"t\",\"i\":\"a\",\"it\":560,\"b\":true,\"q\":5,\"f\":5,\"sp\":50,\"st\":\"" + HandWrittenLines.STATES[2] + "\",\"c\":1,\"u\":2}\n"
			+ "{\"k\":\"t\",\"i\":\"b\",\"it\":560,\"b\":true,\"q\":5,\"f\":5,\"sp\":50,\"st\":\"" + HandWrittenLines.STATES[0] + "\",\"c\":1,\"u\":2}\n"
			+ "{\"k\":\"d\",\"i\":\"rd-1\",\"ty\":\"" + HandWrittenLines.DECISIONS[0] + "\",\"it\":560,\"a\":3}\n";
		byte[] b = t.getBytes(StandardCharsets.UTF_8);
		MonthFile f = MonthFile.of(new MonthFile.Builder((off, line) -> line.contains("\"i\":\"a\"") ? HandWrittenLines.decode(off, line) : null, false)
			.add(b, 0, b.length).build());
		for (RowFilter filter : new RowFilter[]{RowFilter.CHOICES, RowFilter.RESULTS, RowFilter.items(Collections.singleton(560)),
			RowFilter.items(Collections.singleton(7)), RowFilter.ALL})
		{
			int[] unsure = {0};
			f.read(filter, (off, len, d, text, items) -> unsure[0] += items == null ? 1 : 0, (o, k) -> fail());
			assertEquals("to be decided by whoever reads", 2, unsure[0]);
		}
	}

	/** Lengths with a right checksum: not chance, but the file is input all the same. */
	@Test
	public void aHugeCountWithARightChecksum() throws Exception
	{
		ColumnOut d = new ColumnOut();
		d.count(1);
		d.count(1);
		d.count(0);
		d.count(0);
		d.count(Integer.MAX_VALUE - 16L);
		String got;
		try
		{
			got = "damaged=" + MonthFile.of(assemble(d.toBytes(), new byte[0])).isDamaged();
		}
		catch (Throwable e)
		{
			got = e.toString();
		}
		// a group whose column says it inflates to 2 GB
		assertEquals("damaged=true", got);
	}
}
