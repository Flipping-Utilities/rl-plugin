package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.export.CsvExporter;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

public class ExportTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	/** An account with sealed and plain months, an unknown kind, an unreadable line and a profile record. */
	private Filepath sample() throws Exception
	{
		Filepath root = tempRoot("export");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			assertTrue(s.tryAcquireLease());
			for (int i = 0; i < 6; i++)
			{
				clock.set(T0 + i * 31 * DAY);
				s.append(flipOf("f" + i + "-", 100 + i, clock.get()));
			}
			s.appendLines(Months.of(clock.get()), Arrays.asList("{\"k\":\"zz\",\"i\":\"future\",\"q\":1}",
				"this is not json, \"quoted\""));
			s.append(Collections.singletonList(VoidRecord.builder().transactionId("f5-x").at(clock.get())
				.reason("rematch").build()));
			s.state().section("migration").addProperty("state", "converted");
			s.saveState();
			clock.set(T0 + 200 * DAY);
			assertEquals(6, s.sealDue().size());
			p.appendProfile(Collections.singletonList(GroupRecord.builder().id("g1").name("Main, alts").member(ACC)
				.modifiedAt(clock.get()).build()), new long[]{clock.get()});
		}
		return root;
	}

	private static Map<YearMonth, List<String>> raw(AccountStore s) throws IOException
	{
		Map<YearMonth, List<String>> out = new LinkedHashMap<>();
		for (YearMonth m : s.months())
		{
			List<String> lines = new ArrayList<>();
			s.scanMonthRaw(m, (e, text) -> lines.add(text));
			out.put(m, lines);
		}
		return out;
	}

	@Test
	public void backupRestoreRoundTripIsExact() throws Exception
	{
		Filepath root = sample();
		ByteArrayOutputStream backup = new ByteArrayOutputStream();
		Map<YearMonth, List<String>> before;
		String stateBefore;
		List<String> profileBefore = new ArrayList<>();
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			before = raw(s);
			stateBefore = s.state().json().toString();
			p.readProfileLines(profileBefore::add);
			BackupService.Summary sum = BackupService.backup(p, null, backup);
			assertEquals(Collections.singletonList(ACC), sum.accounts);
			assertTrue(s.isSealed(before.keySet().iterator().next()));
		}
		byte[] bytes = backup.toByteArray();
		assertTrue(new String(bytes, StandardCharsets.UTF_8).contains("this is not json"));

		Filepath fresh = tempRoot("restore");
		try (ProfileStore p = new ProfileStore(fresh, options(clock)))
		{
			BackupService.Summary sum = BackupService.restore(p, () -> new ByteArrayInputStream(bytes), null);
			assertEquals(Collections.singletonList(ACC), sum.accounts);
			assertTrue(sum.keptAside.isEmpty());
		}
		try (ProfileStore p = new ProfileStore(fresh, options(clock)))
		{
			AccountStore s = p.account(ACC);
			assertEquals("every line, in order, unknown and unreadable ones included", before, raw(s));
			assertEquals(stateBefore, s.state().json().toString());
			List<String> profileAfter = new ArrayList<>();
			p.readProfileLines(profileAfter::add);
			assertEquals(profileBefore, profileAfter);
			assertEquals(0, s.health().get(StorageHealth.Event.TORN_TAIL_REPAIRED));
			// and the restored copy backs up to the same bytes (apart from the start line's time)
			ByteArrayOutputStream again = new ByteArrayOutputStream();
			BackupService.backup(p, null, again);
			assertEquals(withoutFirstLine(bytes), withoutFirstLine(again.toByteArray()));
		}
	}

	private static String withoutFirstLine(byte[] b)
	{
		String s = new String(b, StandardCharsets.UTF_8);
		return s.substring(s.indexOf('\n') + 1);
	}

	@Test
	public void restoreOverAnExistingAccountKeepsTheOldDataAside() throws Exception
	{
		Filepath root = sample();
		ByteArrayOutputStream backup = new ByteArrayOutputStream();
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			BackupService.backup(p, null, backup);
			AccountStore s = p.account(ACC);
			assertTrue(s.tryAcquireLease());
			s.append(flipOf("later-", 999, clock.get()));
		}
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			BackupService.Summary sum = BackupService.restore(p, () -> new ByteArrayInputStream(backup.toByteArray()),
				null);
			String aside = sum.keptAside.get(ACC);
			assertNotNull(aside);
			assertTrue(Files.isDirectory(path(p.accountsDir()).resolve(aside)));
			assertFalse("aside folders aren't accounts", p.accounts().contains(aside));
			AccountStore s = p.account(ACC);
			assertTrue(s.itemHistory(999).isEmpty());
			assertEquals(1, p.mergeProfileLines(Collections.singletonList("{\"k\":\"grp\",\"i\":\"g2\"}")));
			assertEquals(0, p.mergeProfileLines(Collections.singletonList("{\"k\":\"grp\",\"i\":\"g2\"}")));
		}
	}

	@Test
	public void truncatedOrDamagedBackupsAreRefusedBeforeAnythingChanges() throws Exception
	{
		Filepath root = sample();
		ByteArrayOutputStream backup = new ByteArrayOutputStream();
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			BackupService.backup(p, null, backup);
		}
		String text = new String(backup.toByteArray(), StandardCharsets.UTF_8);
		String truncated = text.substring(0, text.lastIndexOf("{\"@backup\":\"end\""));
		String missingLine = text.replaceFirst("\n[^\n]*\"k\":\"t\"[^\n]*\n", "\n");
		String trailing = text + "{\"k\":\"t\"}\n";
		for (String bad : Arrays.asList(truncated, missingLine, trailing, "{\"k\":\"t\"}\n"))
		{
			try (ProfileStore p = new ProfileStore(root, options(clock)))
			{
				Map<YearMonth, List<String>> before = raw(p.account(ACC));
				byte[] b = bad.getBytes(StandardCharsets.UTF_8);
				try
				{
					BackupService.restore(p, () -> new ByteArrayInputStream(b), null);
					fail("restored a damaged backup");
				}
				catch (IOException expected)
				{
					// refused
				}
				assertEquals(before, raw(p.account(ACC)));
			}
		}
	}

	@Test
	public void csvExportsTradesFillsAndTransactionsForAPeriod() throws Exception
	{
		Filepath root = sample();
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			String trades = csv(p, CsvExporter.Kind.TRADES, null, null, false);
			String[] rows = trades.split("\r\n");
			assertEquals(String.join(",", CsvExporter.columns(CsvExporter.Kind.TRADES)), rows[0]);
			assertEquals(13, rows.length); // 6 flips x 2 trades
			assertTrue(rows[1].startsWith(ACC + ",f0-b,100,buy,COMPLETE,2026-01-10T00:00:00Z"));
			assertTrue(rows[1].contains(",2,2,200,100.00,"));

			long from = T0 + 31 * DAY;
			long to = T0 + 3 * 31 * DAY;
			assertEquals(5, csv(p, CsvExporter.Kind.TRADES, from, to, false).split("\r\n").length);
			assertEquals(5, csv(p, CsvExporter.Kind.FILLS, from, to, false).split("\r\n").length);

			String tx = csv(p, CsvExporter.Kind.TRANSACTIONS, null, null, false);
			assertEquals("f5-x is voided", 6, tx.split("\r\n").length);
			String withVoided = csv(p, CsvExporter.Kind.TRANSACTIONS, null, null, true);
			assertEquals(7, withVoided.split("\r\n").length);
			assertTrue(withVoided.contains(",f5-x,flip,v2,105,2,2,200,300,0,0,100,"));
			assertTrue(withVoided.trim().endsWith(",1,f5-s"));
			assertTrue("the sell order: " + tx, tx.split("\r\n")[1].endsWith(",f0-s"));

			// the sidebar's spreadsheet: names at the end, and a second account goes under the first without a header
			for (CsvExporter.Kind kind : CsvExporter.Kind.values())
			{
				ByteArrayOutputStream both = new ByteArrayOutputStream();
				int first = CsvExporter.export(new JournalLedgerStore(p), ACC, Collections.singleton(ACC), kind, null, null, false, new CsvExporter.Extra(true, "Pak hem", id -> "Item " + id), both);
				int second = CsvExporter.export(new JournalLedgerStore(p), ACC, Collections.singleton(ACC), kind, null, null, false, new CsvExporter.Extra(false, null, id -> null), both);
				String[] lines = both.toString("UTF-8").split("\r\n");
				assertEquals(1 + first + second, lines.length);
				assertTrue(lines[0], lines[0].endsWith(",item,account_name"));
				int cells = lines[0].split(",", -1).length;
				for (String line : lines)
				{
					assertEquals(line, cells, line.split(",", -1).length);
				}
				assertTrue(lines[1], lines[1].endsWith(",Item 100,Pak hem"));
				assertTrue("nothing known: empty", lines[first + 1].endsWith(",,"));
			}
		}
	}

	@Test
	public void csvEscaping()
	{
		assertEquals("plain", escapeOf("plain"));
		assertEquals("\"a,b\"", escapeOf("a,b"));
		assertEquals("\"say \"\"hi\"\"\"", escapeOf("say \"hi\""));
		assertEquals("\"two\nlines\"", escapeOf("two\nlines"));
		assertEquals("'=SUM(A1)", escapeOf("=SUM(A1)"));
		assertEquals("-12", escapeOf("-12"));
		assertEquals("'-x", escapeOf("-x"));
	}

	private static String escapeOf(String s)
	{
		try
		{
			java.lang.reflect.Method m = CsvExporter.class.getDeclaredMethod("escape", String.class);
			m.setAccessible(true);
			return (String) m.invoke(null, s);
		}
		catch (ReflectiveOperationException e)
		{
			throw new AssertionError(e);
		}
	}

	private static String csv(ProfileStore p, CsvExporter.Kind kind, Long from, Long to, boolean removed)
		throws IOException
	{
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		CsvExporter.export(new JournalLedgerStore(p), ACC, Collections.singleton(ACC), kind, from, to, removed, out);
		return new String(out.toByteArray(), StandardCharsets.UTF_8);
	}

	static List<LedgerRecord> none()
	{
		return Collections.emptyList();
	}
}
