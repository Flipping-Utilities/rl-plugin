package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.storage.JournalLines;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.EnumSet;
import java.util.Random;
import java.util.Set;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.fail;

/**
 * A closed month written by an earlier build must read the same for ever: users' history is in such files. {@code
 * closed-month-v1.col} was written when version 1 was made, from the lines in {@code closed-month-v1.jsonl.gz}.
 *
 * <p>When this fails, the reader changed: a column's meaning, an expectation in {@link Facts} or {@link Legs}, the order
 * of the columns. Undo that, or add a version ({@link MonthFile#VERSION}) with its own file here and keep reading this one.
 * {@code REGEN_V2_FIXTURES=1} writes the files again: only for a version nobody has yet.
 */
public class MonthFileFormatTest
{
	private static final String COLUMNS = "closed-month-v1.col";
	private static final String LINES = "closed-month-v1.jsonl.gz";
	private static final Path DIR = Paths.get("src", "test", "resources", "v2");

	private static byte[] resource(String name) throws IOException
	{
		try (InputStream in = MonthFileFormatTest.class.getResourceAsStream("/v2/" + name))
		{
			assertNotNull(name, in);
			return in.readAllBytes();
		}
	}

	@Test
	public void version1StillReads() throws Exception
	{
		if ("1".equals(System.getenv("REGEN_V2_FIXTURES")))
		{
			regenerate();
		}
		byte[] expected = new GZIPInputStream(new ByteArrayInputStream(resource(LINES))).readAllBytes();
		MonthFile f = MonthFile.of(resource(COLUMNS));
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		f.read(RowFilter.LINES, (offset, length, d, text, items) ->
		{
			assertEquals(out.size(), offset);
			out.write(text);
			out.write('\n');
		}, (offset, lines) -> fail("damaged at " + offset));
		assertArrayEquals(expected, out.toByteArray());
	}

	/** The file must use every column, or a change to one of them would go unnoticed. */
	@Test
	public void theFileUsesEveryColumn() throws Exception
	{
		Set<Column> empty = EnumSet.allOf(Column.class);
		byte[] file = resource(COLUMNS);
		for (MonthFile.Group g : MonthFile.of(file).groups())
		{
			ColumnIn in = new ColumnIn(file, g.fileOffset);
			in.skip(4);
			in.skip(in.size());
			Texts.read(in);
			in.size();
			for (Column c : Column.values())
			{
				if (in.size() > 0)
				{
					in.size();
					empty.remove(c);
				}
			}
		}
		assertEquals(EnumSet.noneOf(Column.class), empty);
	}

	private static void regenerate() throws IOException
	{
		byte[] text = MonthFileTest.journal(new Random(1), false, 900);
		ByteArrayOutputStream gz = new ByteArrayOutputStream();
		try (GZIPOutputStream z = new GZIPOutputStream(gz))
		{
			z.write(text);
		}
		Files.write(DIR.resolve(LINES), gz.toByteArray());
		byte[] file = new MonthFile.Builder((offset, line) ->
		{
			try
			{
				return JournalLines.decode(line, 0);
			}
			catch (RuntimeException e)
			{
				return null;
			}
		}, false).add(text, 0, text.length).build();
		Files.write(DIR.resolve(COLUMNS), file);
		System.out.println("wrote " + file.length + " bytes, " + new String(text, StandardCharsets.UTF_8).split("\n").length + " lines");
	}
}
