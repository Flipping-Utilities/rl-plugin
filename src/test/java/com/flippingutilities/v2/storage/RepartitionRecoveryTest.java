package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.ACC;
import static com.flippingutilities.v2.storage.TestRecords.DAY;
import static com.flippingutilities.v2.storage.TestRecords.T0;
import static com.flippingutilities.v2.storage.TestRecords.flipOf;
import static com.flippingutilities.v2.storage.TestRecords.options;
import static com.flippingutilities.v2.storage.TestRecords.tempRoot;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Review recheck N3: a folder move refused during {@link Repartition} (a file held open on Windows) leaves the account
 * as it was, and whatever an interrupted swap left in {@code accounts/} is put back or removed at the next start.
 */
public class RepartitionRecoveryTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	/** An account as the converter leaves it: three months of facts, every transaction filed at upgrade time. */
	private Filepath converted(ProfileStore p) throws Exception
	{
		AccountStore s = p.account(ACC);
		assertTrue(s.tryAcquireLease());
		List<AccountStore.Append> facts = new ArrayList<>();
		List<LedgerRecord> txs = new ArrayList<>();
		for (int i = 0; i < 3; i++)
		{
			for (LedgerRecord r : flipOf("m" + i + "-", 100 + i, T0 + i * 31 * DAY))
			{
				if (r instanceof TransactionRecord)
				{
					txs.add(r);
				}
				else
				{
					long at = r instanceof FillRecord ? ((FillRecord) r).getAtMax() : ((TradeRecord) r).getUpdatedAt();
					facts.add(new AccountStore.Append(r, at, null));
				}
			}
		}
		s.appendBatch(facts);
		clock.set(T0 + 200 * DAY);
		s.append(txs);
		s.saveState();
		return p.accountsDir();
	}

	private static List<String> names(Filepath dir)
	{
		File[] files = TestRecords.path(dir).toFile().listFiles();
		return files == null ? new ArrayList<>() : Arrays.stream(files).map(File::getName).sorted().collect(Collectors.toList());
	}

	private static long lines(ProfileStore p) throws Exception
	{
		long[] n = {0};
		p.account(ACC).loadAll(e -> n[0]++);
		return n[0];
	}

	private static List<String> leftovers(Filepath accounts)
	{
		return names(accounts).stream().filter(n -> n.contains(".repartitioned-") || n.contains(".building-"))
			.collect(Collectors.toList());
	}

	@Test
	public void asideMoveRefusedKeepsTheAccount() throws Exception
	{
		try (ProfileStore p = new ProfileStore(tempRoot("rr-aside"), options(clock)))
		{
			Filepath accounts = converted(p);
			long before = lines(p);
			try (DirFaults f = DirFaults.refuse((from, to) -> to.startsWith(ACC + ".repartitioned-")))
			{
				Repartition.run(p, ACC);
				fail("the refused move fails the repartition");
			}
			catch (java.io.IOException expected)
			{
				// the caller (Migrator.fileByMonth) keeps the journal as converted
			}
			assertEquals(before, lines(p));
			assertTrue(p.account(ACC).tryAcquireLease());
			assertEquals(Arrays.asList(), leftovers(accounts));
		}
	}

	@Test
	public void stagingMoveRefusedPutsTheFolderBack() throws Exception
	{
		try (ProfileStore p = new ProfileStore(tempRoot("rr-staging"), options(clock)))
		{
			Filepath accounts = converted(p);
			long before = lines(p);
			try (DirFaults f = DirFaults.refuse((from, to) -> from.startsWith(ACC + ".building-")))
			{
				Repartition.run(p, ACC);
				fail("the refused move fails the repartition");
			}
			catch (java.io.IOException expected)
			{
				// the folder moved aside came back
			}
			assertTrue(names(accounts).contains(ACC));
			assertEquals(before, lines(p));
			assertTrue(p.account(ACC).tryAcquireLease());
			Dirs.recoverLeftovers(accounts, null);
			assertEquals(Arrays.asList(), leftovers(accounts));
		}
	}

	/** Somebody created the account's folder again between the two renames (a file it saved at that moment): the history isn't that. */
	@Test
	public void aFolderCreatedInBetweenIsntTheAccount() throws Exception
	{
		try (ProfileStore p = new ProfileStore(tempRoot("rr-between"), options(clock)))
		{
			Filepath accounts = converted(p);
			long before = lines(p);
			Path account = TestRecords.path(accounts).resolve(ACC);
			try (DirFaults f = DirFaults.refuse((from, to) ->
			{
				if (!from.startsWith(ACC + ".building-"))
				{
					return false;
				}
				try
				{
					Files.createDirectories(account);
					Files.write(account.resolve("session.json"), new byte[]{'{', '}'});
				}
				catch (java.io.IOException e)
				{
					throw new AssertionError(e);
				}
				return true;
			}))
			{
				Repartition.run(p, ACC);
				fail("the refused move fails the repartition");
			}
			catch (java.io.IOException expected)
			{
				// the journal as converted stays
			}
			Dirs.recoverLeftovers(accounts, null);
			assertEquals(before, lines(p));
			assertTrue(p.account(ACC).tryAcquireLease());
		}
	}

	/** The same, found at the next start. */
	@Test
	public void aLeftoverAsideNextToAnEmptyFolderIsTheAccount() throws Exception
	{
		Filepath root = tempRoot("rr-empty");
		long before;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			converted(p);
			before = lines(p);
		}
		Path accounts = TestRecords.path(root).resolve("accounts");
		Files.move(accounts.resolve(ACC), accounts.resolve(ACC + ".repartitioned-123"));
		Files.createDirectories(accounts.resolve(ACC));
		Files.write(accounts.resolve(ACC).resolve("session.json"), new byte[]{'{', '}'});
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			Dirs.recoverLeftovers(p.accountsDir(), null);
			assertEquals(before, lines(p));
		}
	}

	/** A crash between the two renames: the account folder is missing and the old one is aside. */
	@Test
	public void aLeftoverAsideIsTheAccountWhenItsFolderIsMissing() throws Exception
	{
		Filepath root = tempRoot("rr-crash");
		long before;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			converted(p);
			before = lines(p);
		}
		Path accounts = TestRecords.path(root).resolve("accounts");
		Files.move(accounts.resolve(ACC), accounts.resolve(ACC + ".repartitioned-123"));
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			assertFalse(p.accounts().contains(ACC));
			assertEquals(1, Dirs.recoverLeftovers(p.accountsDir(), null));
			assertTrue(p.accounts().contains(ACC));
			assertEquals(before, lines(p));
			assertEquals(Arrays.asList(), leftovers(p.accountsDir()));
		}
	}

	/** The swap finished but deleting the old folder didn't: removed at the next start, the account untouched. */
	@Test
	public void aLeftoverAsideNextToItsAccountIsRemoved() throws Exception
	{
		Filepath root = tempRoot("rr-done");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			Filepath accounts = converted(p);
			long before = lines(p);
			p.closeAccount(ACC);
			Path dir = TestRecords.path(root).resolve("accounts");
			Path aside = dir.resolve(ACC + ".repartitioned-123");
			Files.createDirectories(aside);
			Files.write(aside.resolve("journal-2020-01.jsonl"), new byte[]{1, 2, 3});
			assertEquals(1, Dirs.recoverLeftovers(accounts, null));
			assertFalse(Files.exists(aside));
			assertEquals(before, lines(p));
		}
	}

	/** An unfinished build is removed only when no client is building that account. */
	@Test
	public void anUnfinishedBuildIsRemovedOnlyWhenItsLockIsFree() throws Exception
	{
		Filepath root = tempRoot("rr-building");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			Filepath accounts = converted(p);
			Path staging = TestRecords.path(root).resolve("accounts").resolve(ACC + ".building-77");
			Files.createDirectories(staging);
			Files.write(staging.resolve("journal-2020-01.jsonl"), new byte[]{1});
			AccountLock lock = AccountLock.acquire(accounts, ACC + ".build.lock");
			Object owner = new Object();
			assertTrue(lock.tryLease(owner));
			assertEquals(0, Dirs.recoverLeftovers(accounts, null));
			assertTrue("a build in progress is left alone", Files.exists(staging));
			lock.releaseLease(owner);
			lock.close();
			assertEquals(0, Dirs.recoverLeftovers(accounts, "someone-else"));
			assertTrue(Files.exists(staging));
			assertEquals(1, Dirs.recoverLeftovers(accounts, ACC));
			assertFalse(Files.exists(staging));
		}
	}

	/** A refused move is retried while the hold lasts (an antivirus scan is short). */
	@Test
	public void aShortHoldIsRetried() throws Exception
	{
		Filepath root = tempRoot("rr-retry");
		Path dir = TestRecords.path(root);
		Files.createDirectories(dir.resolve("a"));
		int[] refused = {0};
		long retry = Dirs.retryMs;
		Dirs.retryMs = 2000;
		Dirs.refuse = (from, to) -> refused[0]++ < 3;
		try
		{
			Dirs.move(root.joinSegment("a"), root.joinSegment("b"));
		}
		finally
		{
			Dirs.refuse = null;
			Dirs.retryMs = retry;
		}
		assertEquals(4, refused[0]);
		assertTrue(Files.exists(dir.resolve("b")));
	}
}
