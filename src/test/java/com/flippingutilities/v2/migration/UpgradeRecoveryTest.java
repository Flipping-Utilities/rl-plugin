package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.model.Schema;
import com.flippingutilities.v2.storage.AccountLock;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.DirFaults;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;
import static com.flippingutilities.v2.migration.V1Json.DAY;
import static com.flippingutilities.v2.migration.V1Json.T0;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Review recheck N3: an upgrade whose post-conversion {@link com.flippingutilities.v2.storage.Repartition} fails still
 * upgrades (the journal stays as converted), and the journal of an upgrade that didn't finish never blocks Retry nor
 * is adopted at the next start. Also m2: what the upgrade writes is stamped with the schema version.
 */
public class UpgradeRecoveryTest
{
	static final String HASH = "4242";
	static final long CUTOVER = T0 + 400 * DAY;

	/** Flips over three months (so the repartition has something to file). */
	static Path root() throws IOException
	{
		V1Json f = new V1Json();
		for (int i = 0; i < 3; i++)
		{
			f.offer("b" + i, 4151, true, 2, 1_000_000, T0 + i * 40 * DAY)
				.offer("s" + i, 4151, false, 2, 1_100_000, T0 + i * 40 * DAY + 3_600_000);
		}
		Path root = Files.createTempDirectory("upgrade-recovery-");
		Files.write(root.resolve("Acc.json"), f.json().getBytes(StandardCharsets.UTF_8));
		return root;
	}

	static ProfileStore profile(Path root) throws IOException
	{
		return new ProfileStore(MigrationCorpus.fp(root), StoreOptions.builder().fsync(false).build());
	}

	static Migrator.Outcome migrate(ProfileStore p) throws IOException
	{
		return Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), CUTOVER,
			RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false);
	}

	static List<String> accounts(Path root)
	{
		File[] files = root.resolve("accounts").toFile().listFiles();
		return files == null ? Collections.emptyList()
			: Arrays.stream(files).map(File::getName).filter(n -> !n.endsWith(".lock")).sorted().collect(Collectors.toList());
	}

	static long months(ProfileStore p) throws IOException
	{
		return p.account(HASH).months().size();
	}

	/** Transactions still filed in the upgrade month (the conversion writes them there; the repartition moves them). */
	static long inUpgradeMonth(ProfileStore p) throws IOException
	{
		java.time.YearMonth upgrade = com.flippingutilities.v2.storage.Months.of(p.options().now());
		long[] n = {0};
		p.account(HASH).loadAll(e -> n[0] += e.getRecord() instanceof com.flippingutilities.v2.model.TransactionRecord
			&& upgrade.equals(e.getMonth()) ? 1 : 0);
		return n[0];
	}

	static long allTime(ProfileStore p)
	{
		return allTime(p, true);
	}

	/** @param derived the account's transactions are already journaled (the engine adopts them: no repair) */
	static long allTime(ProfileStore p, boolean derived)
	{
		LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true).build());
		e.open().join();
		try
		{
			if (derived)
			{
				assertEquals("repairs", 0, e.stats.repairs);
			}
			return e.totals(0, Long.MAX_VALUE, Collections.singleton(HASH)).join().getTotal().getProfit();
		}
		finally
		{
			e.close();
		}
	}

	@Test
	public void anUpgradeFilesByMonthAndIsPendingUntilTheRuntimeTakesIt() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			Migrator.Outcome o = migrate(p);
			assertEquals("filed under the months of their facts", 0, inUpgradeMonth(p));
			assertTrue(Migrator.unfinished(p, HASH));
			assertEquals(o.baseline.getAllTime(), allTime(p));
			assertEquals(Arrays.asList(HASH), accounts(root));
		}
	}

	/** A folder move refused during the repartition (a held file): the upgrade still succeeds, as converted. */
	@Test
	public void aRefusedRepartitionKeepsTheJournalAsConverted() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root); DirFaults f = DirFaults.refuse((from, to) -> to.contains(".repartitioned-")))
		{
			Migrator.Outcome o = migrate(p);
			assertEquals("the transactions stay in the upgrade month", 3, inUpgradeMonth(p));
			assertEquals(o.baseline.getAllTime(), allTime(p));
			assertEquals(Arrays.asList(HASH), accounts(root));
		}
	}

	/** The folder was moved aside but the new one couldn't take its place: put back, the upgrade succeeds. */
	@Test
	public void aRefusedSwapPutsTheFolderBack() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			// the conversion alone, then the repartition with its swap-in refused
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), CUTOVER,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false, null, false);
			long before = allTime(p, false);
			try (DirFaults f = DirFaults.refuse((from, to) -> from.contains(".building-") && to.equals(HASH)))
			{
				Migrator.fileByMonth(p, HASH);
			}
			assertEquals(3, inUpgradeMonth(p));
			assertEquals(before, allTime(p));
			assertEquals(Arrays.asList(HASH), accounts(root));
		}
	}

	/**
	 * Retry after an upgrade that didn't finish (the runtime never took the account in): the old journal is set aside
	 * and the file upgraded again. Before: "account already has a journal" for ever.
	 */
	@Test
	public void retryAfterAnUnfinishedUpgrade() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			Migrator.Outcome first = migrate(p);
			assertTrue(Migrator.unfinished(p, HASH));
			Migrator.Outcome again = migrate(p);
			assertEquals(first.baseline.getAllTime(), allTime(p));
			List<String> names = accounts(root);
			assertEquals(names.toString(), 2, names.size());
			assertTrue(names.contains(HASH));
			assertTrue(names.toString(), names.stream().anyMatch(n -> n.startsWith(HASH + ".failed-")));
			assertEquals(first.baseline.getAllTime(), again.baseline.getAllTime());
		}
	}

	/** Another client holding the account (or upgrading it) keeps its journal where it is. */
	@Test
	public void setAsideRefusesWhileAnotherClientHoldsTheAccount() throws Exception
	{
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			migrate(p);
			p.closeAccount(HASH);
			Object other = new Object();
			AccountLock lease = AccountLock.acquire(p.accountsDir().joinSegment(HASH));
			assertTrue(lease.tryLease(other));
			try
			{
				Migrator.setAside(p, HASH, "failed");
				fail("refused while leased");
			}
			catch (IOException expected)
			{
				assertTrue(expected.getMessage().contains("holds"));
			}
			finally
			{
				lease.releaseLease(other);
				lease.close();
			}
			AccountLock build = AccountLock.acquire(p.accountsDir(), HASH + ".build.lock");
			assertTrue(build.tryLease(other));
			try
			{
				Migrator.setAside(p, HASH, "failed");
				fail("refused while another client builds it");
			}
			catch (IOException expected)
			{
				assertTrue(expected.getMessage().contains("upgrading"));
			}
			finally
			{
				build.releaseLease(other);
				build.close();
			}
			assertEquals(Arrays.asList(HASH), accounts(root));
			Migrator.setAside(p, HASH, "failed");
			assertFalse(accounts(root).contains(HASH));
		}
	}

	/** m2: the upgrade stamps account.json with this schema; a newer one opens read-only; an older one is stamped. */
	@Test
	public void accountsCarryTheSchemaVersion() throws Exception
	{
		Path root = root();
		Path state = root.resolve("accounts").resolve(HASH).resolve(AccountStore.STATE_FILE);
		try (ProfileStore p = profile(root))
		{
			migrate(p);
			assertEquals(Schema.VERSION, p.account(HASH).state().version());
			p.closeAccount(HASH);
		}
		String json = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
		assertTrue(json, json.contains("\"v\":" + Schema.VERSION));

		writeVersion(root, Schema.VERSION + 1);
		try (ProfileStore p = profile(root))
		{
			AccountStore s = p.account(HASH);
			assertTrue("a newer schema opens read-only", s.isReadOnly());
			p.closeAccount(HASH);
		}
		writeVersion(root, 1);
		try (ProfileStore p = profile(root))
		{
			AccountStore s = p.account(HASH);
			assertFalse(s.isReadOnly());
			assertTrue(s.tryAcquireLease());
			assertEquals("stamped before this build appends", Schema.VERSION, s.state().version());
			p.closeAccount(HASH);
		}
		json = new String(Files.readAllBytes(state), StandardCharsets.UTF_8);
		assertTrue(json, json.contains("\"v\":" + Schema.VERSION));
	}

	static void writeVersion(Path root, int v) throws IOException
	{
		for (String name : new String[]{AccountStore.STATE_FILE, AccountStore.STATE_BACKUP})
		{
			Path f = root.resolve("accounts").resolve(HASH).resolve(name);
			String json = new String(Files.readAllBytes(f), StandardCharsets.UTF_8);
			Files.write(f, json.replaceFirst("\"v\":\\d+", "\"v\":" + v).getBytes(StandardCharsets.UTF_8));
		}
	}

	/** The reviewer's probe on Windows: a journal file held open for the whole repartition. */
	@Test
	public void aHeldJournalFileLeavesARetryableUpgrade() throws Exception
	{
		Assume.assumeTrue("needs Windows rename semantics", System.getProperty("os.name").toLowerCase().contains("win"));
		Path root = root();
		try (ProfileStore p = profile(root))
		{
			Migrator.migrate(p, "Acc.json", HASH, "Acc", "osrs", MigrationMode.RECALC, Collections.emptyMap(), CUTOVER,
				RuneLiteAPI.GSON, Migrator.baseline(p, "Acc.json", RuneLiteAPI.GSON), false, null, false);
			Path held = null;
			try (DirectoryStream<Path> ds = Files.newDirectoryStream(root.resolve("accounts").resolve(HASH), "journal-*"))
			{
				held = ds.iterator().next();
			}
			try (InputStream in = Files.newInputStream(held))
			{
				Migrator.fileByMonth(p, HASH); // best effort: no exception
			}
			assertEquals(Arrays.asList(HASH), accounts(root));
			migrate(p); // Retry
			assertTrue(accounts(root).contains(HASH));
		}
	}
}
