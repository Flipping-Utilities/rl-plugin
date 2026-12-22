package com.flippingutilities.v2.storage;

import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.assertEquals;

/** A damaged block, or a block table that doesn't match the file, costs only the lines of that block. */
public class BlockGzipTest
{
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	private final List<String> lines = new ArrayList<>();
	private final List<Long> offsets = new ArrayList<>();
	private List<long[]> blocks;
	private Path path;

	private Filepath write() throws Exception
	{
		path = folder.newFile("month.gz").toPath();
		try (OutputStream out = Files.newOutputStream(path))
		{
			BlockGzip.Writer w = new BlockGzip.Writer(out);
			for (int i = 0; i < 2800; i++)
			{
				lines.add(i + " " + Integer.toHexString(i * 7919).repeat(8));
				offsets.add(w.line(lines.get(i)));
			}
			w.finish();
			blocks = w.blocks();
		}
		assertEquals(3, blocks.size());
		return Filepath.Unchecked.getRooted(path.getParent()).joinSegment("month.gz");
	}

	/** The lines read, with those of one block (or none: -1) missing. */
	private List<String> without(int block)
	{
		List<String> out = new ArrayList<>(lines);
		for (int i = 0; i < out.size() && block >= 0; i++)
		{
			long at = offsets.get(i);
			if (at >= blocks.get(block)[0] && (block + 1 == blocks.size() || at < blocks.get(block + 1)[0]))
			{
				out.set(i, null);
			}
		}
		return out;
	}

	private List<String> read(Filepath f, List<long[]> table) throws Exception
	{
		return BlockGzip.readLinesAt(f, table, offsets.stream().mapToLong(Long::longValue).toArray());
	}

	private static List<Integer> lengths(Filepath f, List<long[]> table) throws Exception
	{
		List<Integer> out = new ArrayList<>();
		BlockGzip.forEachBlock(f, table, (start, data) -> out.add(data == null ? -1 : data.length));
		return out;
	}

	@Test
	public void aDamagedBlockIsMissingAlone() throws Exception
	{
		Filepath f = write();
		assertEquals(lines, read(f, blocks));
		byte[] good = Files.readAllBytes(path);
		for (int b = 0; b < blocks.size(); b++)
		{
			int end = b + 1 == blocks.size() ? good.length : (int) blocks.get(b + 1)[1];
			// in the data, in the checksum, and in the length at the end of the block
			for (int at : new int[]{(int) blocks.get(b)[1] + 200, end - 8, end - 1})
			{
				byte[] bad = good.clone();
				bad[at] ^= 0x55;
				Files.write(path, bad);
				assertEquals("block " + b + " damaged at " + at, without(b), read(f, blocks));
				assertEquals(-1, (int) lengths(f, blocks).get(b));
			}
		}
	}

	@Test
	public void aBlockOfAnotherLengthThanTheTableSaysIsMissing() throws Exception
	{
		Filepath f = write();
		int first = (int) blocks.get(1)[0];
		for (long wrong : new long[]{0, 1, first - 1, first + 1, 1L << 25, 1L << 40})
		{
			List<long[]> table = new ArrayList<>(blocks);
			table.set(1, new long[]{wrong, blocks.get(1)[1]});
			assertEquals("the table says " + wrong, -1, (int) lengths(f, table).get(0));
		}
		assertEquals(Arrays.asList(first, (int) (blocks.get(2)[0] - first), lengths(f, blocks).get(2)), lengths(f, blocks));
	}
}
