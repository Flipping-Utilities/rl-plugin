package com.flippingutilities.v2.storage.columns;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.RecordGen;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.JournalLines;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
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
	private static final int RECORD_KINDS = 11;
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
			if (d != null)
			{
				// the text comes from the record: it must be the right one as well
				assertEquals(MonthFileTest.decodeLine(text).record, d.record);
			}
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
			in.skip(5); // rows, and rows of each class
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

	/**
	 * It must hold every record kind there was, with every field, as columns and as text, and lines nobody understood. The
	 * number is what it was made with: a kind added later isn't in it, and is kept as text.
	 */
	@Test
	public void theFileHoldsEveryKindOfLine() throws Exception
	{
		Set<Class<?>> records = new HashSet<>();
		boolean[] columns = new boolean[3];
		int[] text = new int[RowKind.TEXT_NOT_UNDERSTOOD + 1];
		MonthFile f = MonthFile.of(resource(COLUMNS));
		f.read(RowFilter.ALL, (offset, length, d, line, items) ->
		{
			JournalLines.Decoded now = d != null ? d : MonthFileTest.decodeLine(line);
			LedgerRecord record = now == null ? null : now.record;
			if (RowKind.understood(record))
			{
				records.add(record.getClass());
			}
			if (d == null)
			{
				text[RowKind.textKind(record)]++;
			}
			else
			{
				columns[record instanceof TradeRecord ? RowKind.TRADE : record instanceof FillRecord ? RowKind.FILL : RowKind.TX] = true;
			}
		}, (offset, lines) -> fail("damaged at " + offset));
		assertEquals("record kinds", RECORD_KINDS, records.size());
		for (int i = 0; i < 3; i++)
		{
			assertTrue("in columns " + i, columns[i]);
		}
		for (int i = RowKind.TEXT_FACT; i < text.length; i++)
		{
			assertTrue("as text " + i, text[i] > 0);
		}
	}

	/** Only column rows depend on how records are encoded and what they are expected to hold: each field and value needs one. */
	@Test
	public void theFileHoldsEveryFieldAndValueInColumns() throws Exception
	{
		List<String> rows = new ArrayList<>();
		MonthFile.of(resource(COLUMNS)).read(RowFilter.LINES, (offset, length, d, text, items) ->
		{
			if (d != null)
			{
				rows.add(new String(text, StandardCharsets.UTF_8));
			}
		}, (offset, lines) -> fail("damaged at " + offset));
		Set<String> missing = new TreeSet<>(GoldenRows.EVERYTHING);
		missing.removeAll(GoldenRows.covered(rows));
		assertEquals(new TreeSet<>(), missing);
	}

	/** Every kind twice with all its fields, then with spaces no build writes: kept as text. */
	private static List<String> everyKind()
	{
		List<String> out = new ArrayList<>();
		for (Class<?> c : RecordGen.recordClasses())
		{
			for (int variant = 0; variant < 2; variant++)
			{
				String l = RecordCodec.encode(RecordGen.full(variant).build(c));
				out.add(l);
				out.add(l.replaceFirst("\\{", "{ "));
			}
		}
		return out;
	}

	private static void regenerate() throws IOException
	{
		ByteArrayOutputStream lines = new ByteArrayOutputStream();
		lines.write(MonthFileTest.journal(new Random(1), false, 900));
		List<String> more = everyKind();
		more.addAll(GoldenRows.lines());
		for (String l : more)
		{
			lines.write(l.getBytes(StandardCharsets.UTF_8));
			lines.write('\n');
		}
		byte[] text = lines.toByteArray();
		ByteArrayOutputStream gz = new ByteArrayOutputStream();
		try (GZIPOutputStream z = new GZIPOutputStream(gz))
		{
			z.write(text);
		}
		Files.write(DIR.resolve(LINES), gz.toByteArray());
		byte[] file = new MonthFile.Builder((offset, line) -> GoldenRows.decode(line), false).add(text, 0, text.length).build();
		Files.write(DIR.resolve(COLUMNS), file);
		System.out.println("wrote " + file.length + " bytes, " + new String(text, StandardCharsets.UTF_8).split("\n").length + " lines");
	}
}
