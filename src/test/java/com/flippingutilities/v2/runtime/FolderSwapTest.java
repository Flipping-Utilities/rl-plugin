package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.DirFaults;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.InboxFactLog;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * An account's folder is replaced in two renames: the old one aside, the new one in. When somebody saves a file of the account in
 * between, its folder is there again and the second rename fails. No history is lost by that, and an empty one never passes for a
 * finished upgrade.
 */
public class FolderSwapTest extends MultiClientFixture
{
	private static final String A = "9811";

	/** Creates the account's folder again right before the new one takes its place, for these swaps (counted from 1). */
	private DirFaults createdAgain(int from, int to)
	{
		AtomicInteger swaps = new AtomicInteger();
		return DirFaults.refuse((a, b) ->
		{
			if (a.startsWith(A + ".building-") && b.equals(A))
			{
				int n = swaps.incrementAndGet();
				if (n >= from && n <= to)
				{
					Path dir = root.resolve("accounts").resolve(A);
					try
					{
						Files.createDirectories(dir);
						Files.write(dir.resolve(AccountRuntime.SESSION_FILE), "{}".getBytes(StandardCharsets.UTF_8));
					}
					catch (IOException e)
					{
						throw new AssertionError(e);
					}
				}
			}
			return false;
		});
	}

	private List<String> leftovers() throws IOException
	{
		try (Stream<Path> s = Files.list(root.resolve("accounts")))
		{
			return s.map(p -> p.getFileName().toString()).filter(n -> n.startsWith(A + ".") && (n.contains("building") || n.contains("repartitioned")))
				.collect(Collectors.toList());
		}
	}

	/** What an upgrade without trouble gives. */
	private Map<String, Long> expected(String name) throws Exception
	{
		Client w = client();
		awaitUpgraded(w, name);
		Map<String, Long> out = filled(w.rt, A);
		assertTrue(out.size() > 10);
		close(w);
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		return out;
	}

	@Test
	public void aFirstUpgradeTriesAgain() throws Exception
	{
		String name = seed(901, 30, A);
		Map<String, Long> all = expected(name);
		for (int swap = 1; swap <= 2; swap++)
		{
			try (DirFaults f = createdAgain(swap, swap))
			{
				Client w = client();
				awaitUpgraded(w, name);
				assertEquals("swap " + swap, all, filled(w.rt, A));
				assertEquals(Collections.emptyList(), leftovers());
				close(w);
			}
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		}
	}

	/** The months can't be filed: the history stays as converted, whole. */
	@Test
	public void aFirstUpgradeWhoseSecondSwapNeverWorksKeepsTheHistory() throws Exception
	{
		String name = seed(902, 30, A);
		Map<String, Long> all = expected(name);
		try (DirFaults f = createdAgain(2, 1_000))
		{
			Client w = client();
			awaitUpgraded(w, name);
			assertEquals(all, filled(w.rt, A));
			close(w);
		}
		Client next = client();
		awaitUpgraded(next, name);
		assertEquals(all, filled(next.rt, A));
	}

	/** The converted history can't be put in place at all: that is a failed upgrade, and the next start does it. */
	@Test
	public void aFirstUpgradeThatCantFinishSaysSo() throws Exception
	{
		String name = seed(903, 30, A);
		Map<String, Long> all = expected(name);
		try (DirFaults f = createdAgain(1, 1_000))
		{
			Client w = client();
			await("tried", () ->
			{
				MigrationStatus s = w.rt.statuses().get(name + ".json");
				return s != null && (s.isUpgraded() || s.getState() == MigrationStatus.State.FAILED);
			});
			MigrationStatus s = w.rt.statuses().get(name + ".json");
			assertEquals("never an empty history as a finished upgrade", MigrationStatus.State.FAILED, s.getState());
			assertNotNull(s.getError());
			// it records meanwhile
			await("open", () -> w.rt.upgradedAccounts().contains(A));
			w.rt.observe(A, trade("meanwhile", true, 5, 50_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
			settle();
			close(w);
		}
		Client next = client();
		await("done by itself", () -> next.rt.statuses().get(name + ".json") != null
			&& next.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.MIGRATED);
		next.rt.read(() -> null).join();
		all.put("meanwhile", 5L);
		assertEquals(all, filled(next.rt, A));
	}

	@Test
	public void aRebuildAndARestoreKeepTheHistory() throws Exception
	{
		String name = seed(904, 30, A);
		Client w = client();
		awaitUpgraded(w, name);
		Map<String, Long> all = filled(w.rt, A);
		Path backup = root.resolve("backup.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(backup)).join();
		for (int swap = 1; swap <= 2; swap++)
		{
			now.addAndGet(60_000);
			try (DirFaults f = createdAgain(swap, swap))
			{
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				assertEquals("rebuild, swap " + swap, all, filled(w.rt, A));
			}
		}
		now.addAndGet(60_000);
		try (DirFaults f = createdAgain(1, 1))
		{
			w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(backup)).join();
			assertEquals("restore", all, filled(w.rt, A));
		}
		now.addAndGet(60_000);
		try (DirFaults f = createdAgain(1, 1_000))
		{
			try
			{
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				throw new AssertionError("should fail");
			}
			catch (CompletionException e)
			{
				assertEquals("the rebuild put it back", all, filled(w.rt, A));
			}
			now.addAndGet(60_000);
			try
			{
				w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(backup)).join();
				throw new AssertionError("should fail");
			}
			catch (CompletionException e)
			{
				assertEquals("the restore put it back", all, filled(w.rt, A));
			}
		}
		close(w);
		Client next = client();
		awaitUpgraded(next, name);
		assertEquals(all, filled(next.rt, A));
	}

	/** The client died between the two renames, and another one saved the account's session before the next start. */
	@Test
	public void aCrashBetweenTheRenames() throws Exception
	{
		String name = seed(905, 30, A);
		Client w = client();
		awaitUpgraded(w, name);
		// what the 1.x file doesn't have
		w.rt.observe(A, trade("only-in-2", true, 5, 50_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
		settle();
		w.rt.read(() -> null).join();
		close(w);
		Client again = client();
		settle();
		Map<String, Long> all = filled(again.rt, A);
		assertEquals(Long.valueOf(5), all.get("only-in-2"));
		close(again);
		Path dir = root.resolve("accounts").resolve(A);
		for (String aside : new String[]{".repartitioned-123", ".rebuild-123"})
		{
			Files.move(dir, root.resolve("accounts").resolve(A + aside));
			Files.createDirectories(dir);
			Files.write(dir.resolve(AccountRuntime.SESSION_FILE), "{}".getBytes(StandardCharsets.UTF_8));
			now.addAndGet(60_000);
			Client next = client();
			awaitUpgraded(next, name);
			assertEquals(aside, all, filled(next.rt, A));
			assertFalse(next.rt.statuses().get(name + ".json").getState() == MigrationStatus.State.FAILED);
			close(next);
		}
	}

	/** A second client looks around at the very moment the folder is away: it neither creates it nor takes it for an upgraded one. */
	@Test
	public void aFollowerLooksInBetween() throws Exception
	{
		String name = seed(906, 30, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client other = client();
		settle();
		Map<String, Long> all = filled(w.rt, A);
		AtomicInteger looked = new AtomicInteger();
		AtomicInteger created = new AtomicInteger();
		try (DirFaults f = DirFaults.refuse((a, b) ->
		{
			if (a.startsWith(A + ".building-") && b.equals(A))
			{
				Path dir = root.resolve("accounts").resolve(A);
				boolean away = !Files.exists(dir);
				other.rt.syncNow().join();
				looked.incrementAndGet();
				created.addAndGet(away && Files.exists(dir) ? 1 : 0);
			}
			return false;
		}))
		{
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		}
		assertTrue(looked.get() >= 2);
		assertEquals("the other client leaves the place alone", 0, created.get());
		settle();
		assertEquals(all, filled(w.rt, A));
		assertEquals(all, filled(other.rt, A));
		assertEquals(view(w.rt), view(other.rt));
	}

	/**
	 * What a client playing the account does in a folder that stands there only for a moment, with the client's own classes: 60 of an
	 * order of 100 (the history knows it with 40), all 5 of a new one, and the tracker's state.
	 */
	private void recordInBetween(long at)
	{
		record(root, A, at, java.util.Arrays.asList(running(60, at), trade("in-between", true, 5, 50_000, at)));
	}

	static void record(Path root, String hash, long at, List<TradeRecord> seen)
	{
		try (ProfileStore p = new ProfileStore(Filepath.Unchecked.getRooted(root), StoreOptions.builder().fsync(false).clock(() -> at).build()))
		{
			AccountStore s = p.account(hash);
			assertTrue(s.tryAcquirePlayer());
			FillCoalescer c = new FillCoalescer(new InboxFactLog(s, new Inbox(s), null));
			c.recover();
			for (TradeRecord t : seen)
			{
				c.observe(t, at, at, Quality.LIVE);
			}
			c.flushAll();
			s.writePlayerFile(AccountRuntime.SESSION_FILE, ("{\"lv\":1,\"seeded\":true,\"sessionStart\":1,\"sessionMs\":77,\"savedAt\":" + at + "}")
				.getBytes(StandardCharsets.UTF_8), false);
			s.releasePlayer();
		}
		catch (IOException e)
		{
			throw new AssertionError(e);
		}
	}

	private static TradeRecord running(long filled, long at)
	{
		return trade("running", true, 100, 100 * 9_000, at).toBuilder().slot(3).filledQty(filled).spent(filled * 9_000)
			.createdAt(1_797_000_000_500L).state(TradeState.ACTIVE).build();
	}

	/** Records into the short-lived folder before the given swap; gives how often it did. */
	private DirFaults recordedInBetween(int swap, AtomicInteger done, boolean refuseAfter)
	{
		AtomicInteger swaps = new AtomicInteger();
		return DirFaults.refuse((a, b) ->
		{
			if (!a.startsWith(A + ".building-") || !b.equals(A))
			{
				return false;
			}
			if (swaps.incrementAndGet() == swap)
			{
				recordInBetween(now.get());
				done.incrementAndGet();
			}
			return refuseAfter && swaps.get() >= swap;
		});
	}

	private void assertRecordedOnce(Client w, String what)
	{
		settle();
		w.rt.onLogout(A); // what an open order got is journaled now
		settle();
		Map<String, Long> now = filled(w.rt, A);
		assertEquals(what, Long.valueOf(60), now.get("running"));
		assertEquals(what, Long.valueOf(5), now.get("in-between"));
		assertEquals(what + ": the tracker's state", 77, w.rt.loadSession(A).join().getSessionMs());
	}

	/** Another client records into the short-lived folder: that reaches the history that takes its place, once. */
	@Test
	public void whatWasRecordedInBetweenReachesTheHistory() throws Exception
	{
		String name = seed(907, 30, A);
		// first upgrade: nothing is known of the running order yet
		for (int swap = 1; swap <= 2; swap++)
		{
			AtomicInteger done = new AtomicInteger();
			Client w;
			try (DirFaults f = recordedInBetween(swap, done, false))
			{
				w = client();
				awaitUpgraded(w, name);
			}
			assertEquals(1, done.get());
			w.rt.onLogin(A, name, now.addAndGet(60_000));
			assertRecordedOnce(w, "upgrade, swap " + swap);
			close(w);
			Client next = client();
			next.rt.onLogin(A, name, now.addAndGet(60_000));
			assertRecordedOnce(next, "after a restart, swap " + swap);
			close(next);
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		}
	}

	@Test
	public void whatWasRecordedDuringARebuildOrARestoreReachesTheHistory() throws Exception
	{
		String name = seed(908, 30, A);
		for (String what : new String[]{"rebuild 1", "rebuild 2", "restore 1", "failed rebuild 1", "failed rebuild 2", "failed restore 1"})
		{
			Client w = client();
			awaitUpgraded(w, name);
			w.rt.onLogin(A, name, now.addAndGet(60_000));
			w.rt.observe(A, running(40, now.get()), now.get(), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			assertEquals(Long.valueOf(40), filled(w.rt, A).get("running"));
			Path backup = root.resolve("backup-" + what.replace(' ', '-') + ".jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(backup)).join();
			now.addAndGet(60_000);
			AtomicInteger done = new AtomicInteger();
			boolean fails = what.startsWith("failed");
			try (DirFaults f = recordedInBetween(what.endsWith("2") ? 2 : 1, done, fails))
			{
				if (what.contains("restore"))
				{
					w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(backup)).join();
				}
				else
				{
					w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				}
				assertFalse(what, fails && !what.endsWith("2")); // (without the months' order the converted history still counts)
			}
			catch (CompletionException e)
			{
				assertTrue(what + " " + e, fails);
			}
			assertEquals(what, 1, done.get());
			w.rt.onLogin(A, name, now.addAndGet(60_000));
			assertRecordedOnce(w, what);
			w.rt.onLogout(A);
			close(w);
			Client next = client();
			next.rt.onLogin(A, name, now.addAndGet(60_000));
			assertRecordedOnce(next, what + ", after a restart");
			close(next);
			com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		}
	}

	/** The same without a chosen moment: a second client looks around all the time while the account is rebuilt again and again. */
	@Test
	@Category(SlowTests.class)
	public void aFollowerLooksAroundAllTheTime() throws Exception
	{
		String name = seed(909, 30, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client other = client();
		settle();
		Map<String, Long> all = filled(w.rt, A);
		java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
		Thread looks = new Thread(() ->
		{
			while (!stop.get())
			{
				other.rt.syncNow().join();
			}
		});
		looks.start();
		int failed = 0;
		int times = Integer.getInteger("v2.swap.times", 20);
		try
		{
			for (int i = 0; i < times; i++)
			{
				now.addAndGet(60_000);
				try
				{
					w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				}
				catch (CompletionException e)
				{
					failed++;
				}
			}
		}
		finally
		{
			stop.set(true);
			looks.join();
		}
		System.out.println("FOLDER SWAP " + times + " rebuilds with a second client looking: " + failed + " failed");
		assertEquals(0, failed);
		settle();
		assertEquals(all, filled(w.rt, A));
		assertEquals(all, filled(other.rt, A));
	}
}
