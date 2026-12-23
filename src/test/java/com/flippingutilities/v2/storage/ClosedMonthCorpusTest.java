package com.flippingutilities.v2.storage;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.storage.columns.MonthFile;
import com.flippingutilities.v2.storage.columns.RowFilter;
import com.flippingutilities.v2.storage.v1.V1Converter;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.*;
import java.util.zip.CRC32;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** The real histories closed at once and in random slices: every line back byte for byte. */
@Category(SlowTests.class)
public class ClosedMonthCorpusTest
{
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	@Test
	public void realHistories() throws Exception
	{
		Corpus.assumePresent();
		for (String account : new String[]{"Pak hem", "A big flip", "TakinaInoue", "Novitas"})
		{
			Filepath root = Corpus.gameRootWith(account);
			String hash = Corpus.hashOf(account);
			long lines = 0;
			long rows = 0;
			long text = 0;
			long colBytes = 0;
			long textBytes = 0;
			Random r = new Random(5);
			try (ProfileStore p = new ProfileStore(root, StoreOptions.builder().fsync(false).build()))
			{
				V1Converter.convert(p, account + ".json", hash, account, "osrs", null);
				AccountStore s = p.account(hash);
				for (YearMonth m : s.months())
				{
					Filepath f = s.directory().joinSegment(Months.sealedName(m));
					if (!f.exists())
					{
						continue;
					}
					ByteArrayOutputStream out = new ByteArrayOutputStream();
					MonthFile mf = MonthFile.read(f);
					mf.read(RowFilter.LINES, (off, len, d, t, items) ->
					{
						assertEquals(out.size(), off);
						assertEquals(len, t.length + 1);
						out.write(t);
						out.write('\n');
					}, (o, n) -> fail());
					byte[] t = out.toByteArray();
					// the conversion recorded the size and CRC of the lines it was given: an independent check of the text
					CRC32 c = new CRC32();
					c.update(t);
					assertEquals(mf.mergedBytes(), t.length);
					assertEquals("the lines that went in", mf.mergedCrc(), c.getValue());
					int[] n = {0, 0};
					mf.read(RowFilter.ALL, (off, len, d, x, items) -> n[d == null ? 1 : 0]++, (o, k) -> fail());
					rows += n[0];
					text += n[1];
					lines += mf.lines();
					colBytes += mf.size();
					textBytes += t.length;
					// closed in random slices instead
					byte[] file = null;
					int from = 0;
					while (from < t.length)
					{
						int to = Math.min(t.length, from + 1 + r.nextInt(t.length));
						while (t[to - 1] != '\n')
						{
							to++;
						}
						MonthFile.Builder b = new MonthFile.Builder((off, line) -> JournalLines.decode(line, 0), false);
						if (file != null)
						{
							b.keep(MonthFile.of(file));
						}
						file = b.add(t, from, to).build();
						from = to;
					}
					ByteArrayOutputStream again = new ByteArrayOutputStream();
					MonthFile.of(file).read(RowFilter.LINES, (off, len, d, x, items) ->
					{
						again.write(x);
						again.write('\n');
					}, (o, k) -> fail());
					assertArrayEquals(t, again.toByteArray());
					// item reads against the text
					Map<Integer, Integer> perItem = new TreeMap<>();
					MonthFile.of(file).read(RowFilter.ALL, (off, len, d, x, items) ->
					{
						for (int i : items)
						{
							perItem.merge(i, 1, Integer::sum);
						}
					}, (o, k) -> fail());
					List<Integer> ids = new ArrayList<>(perItem.keySet());
					for (int k = 0; k < 5 && !ids.isEmpty(); k++)
					{
						int item = ids.get(r.nextInt(ids.size()));
						int[] got = {0};
						mf.read(RowFilter.items(Collections.singleton(item)), (off, len, d, x, items) -> got[0]++, (o, q) -> fail());
						assertEquals((int) perItem.get(item), got[0]);
					}
				}
			}
		}
	}
}
