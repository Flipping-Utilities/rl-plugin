package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.DirFaults;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * An account's folder is moved by an upgrade, a rebuild, a restore, a deletion and a return. The client can stop before each of those
 * renames, and a program can hold a file: the next start has every trade, and what the user deleted stays deleted. A crash is a copy
 * of the profile taken right before a rename, on which a new client starts, twice.
 */
public class FolderCrashTest extends MultiClientFixture
{
	private static final String A = "9821";
	private final List<Path> copies = new ArrayList<>();
	private final List<String> at = new ArrayList<>();

	private Path accounts()
	{
		return root.resolve("accounts");
	}

	private void copy(String when)
	{
		copies.add(copyProfile());
		at.add(when);
	}

	private static String plain(String n)
	{
		return n.replaceAll("\\d{6,}", "#").replace(A, "<a>");
	}

	/** A copy before every rename; {@code again}: the account's folder is created again before the new one goes in, the first time. */
	private DirFaults copying(boolean again)
	{
		AtomicBoolean did = new AtomicBoolean();
		return DirFaults.refuse((from, to) ->
		{
			copy(plain(from) + " -> " + plain(to));
			if (again && from.contains(".building-") && to.equals(A) && did.compareAndSet(false, true))
			{
				try
				{
					Files.createDirectories(accounts().resolve(A));
					Files.write(accounts().resolve(A).resolve(AccountRuntime.SESSION_FILE), "{}".getBytes(StandardCharsets.UTF_8));
				}
				catch (IOException e)
				{
					throw new AssertionError(e);
				}
				copy("folder created again before " + plain(from) + " -> " + plain(to));
			}
			return false;
		});
	}

	private List<String> folders() throws IOException
	{
		try (Stream<Path> s = Files.list(accounts()))
		{
			return s.filter(Files::isDirectory).map(p -> plain(p.getFileName().toString())).filter(n -> !n.equals("<a>")).sorted().collect(Collectors.toList());
		}
	}

	/** Starts on each copy, twice, and compares with what the history has to be. */
	private int startOnCopies(String what, String name, Map<String, Long> want, boolean deletable) throws Exception
	{
		int bad = 0;
		Path was = root;
		for (int i = 0; i < copies.size(); i++)
		{
			root = copies.get(i);
			v1Seen.clear();
			for (Path p : Collections.singletonList(root.resolve(name + ".json")))
			{
				if (Files.exists(p))
				{
					v1MayChange(p);
				}
			}
			String result = "";
			for (int start = 0; start < 2; start++)
			{
				now.addAndGet(60_000);
				Client n = client();
				n.rt.read(() -> null).join();
				settle();
				boolean gone = deletable && !Files.exists(accounts().resolve(A)) && !n.rt.deletedAccounts().isEmpty();
				if (gone)
				{
					result += " deleted";
					if (start == 1)
					{
						n.rt.bringBack(n.rt.deletedAccounts().get(0).getKey()).join();
						result += filled(n.rt, A).equals(want) ? "+back" : "+BACK WRONG";
					}
				}
				else
				{
					awaitUpgraded(n, name);
					Map<String, Long> got = filled(n.rt, A);
					MigrationStatus s = n.rt.statuses().get(name + ".json");
					result += (got.equals(want) ? " whole" : " WRONG " + got.size() + " of " + want.size()) + (s.getState() == MigrationStatus.State.FAILED
						? " FAILED" : "") + (n.rt.pendingDeletions(A).join().getTrades().isEmpty() ? "" : " ASKED");
				}
				n.rt.cleanUpNow().join();
				close(n);
			}
			boolean ok = !result.matches(".*[A-Z]{4}.*");
			bad += ok ? 0 : 1;
			if (!ok)
			{
				System.out.println("CRASH " + what + ", stopped before " + at.get(i) + ":" + result + "  left " + folders());
			}
			com.google.common.io.MoreFiles.deleteRecursively(root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		}
		root = was;
		copies.clear();
		at.clear();
		return bad;
	}

	private Client upgradedWithMore(String name) throws Exception
	{
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		w.rt.observe(A, trade("only-in-2", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		w.rt.cleanUpNow().join();
		now.addAndGet(60_000);
		return w;
	}

	@Test
	@Category(SlowTests.class)
	public void aCrashBeforeEachRename() throws Exception
	{
		int bad = 0;
		for (boolean again : new boolean[]{false, true})
		{
			String more = again ? " (folder there again)" : "";
			String name = seed(8001, 25, A);
			Client w;
			try (DirFaults f = copying(again))
			{
				w = client();
				awaitUpgraded(w, name);
			}
			Map<String, Long> all = filled(w.rt, A);
			close(w);
			bad += startOnCopies("upgrade" + more, name, all, false);
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);

			w = upgradedWithMore(name);
			all = filled(w.rt, A);
			Path b = root.resolve("b.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
			try (DirFaults f = copying(again))
			{
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			}
			assertEquals(all, filled(w.rt, A));
			w.rt.cleanUpNow().join();
			bad += startOnCopies("rebuild" + more, name, all, false);
			now.addAndGet(60_000);
			try (DirFaults f = copying(again))
			{
				w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
			}
			assertEquals(all, filled(w.rt, A));
			bad += startOnCopies("restore" + more, name, all, false);
			now.addAndGet(60_000);
			if (!again)
			{
				String key;
				try (DirFaults f = copying(false))
				{
					key = w.rt.deleteAccount(A, false).join();
				}
				copy("nothing (deleted)");
				bad += startOnCopies("delete", name, all, true);
				try (DirFaults f = copying(false))
				{
					w.rt.bringBack(key).join();
				}
				assertEquals(all, filled(w.rt, A));
				bad += startOnCopies("bring back", name, all, true);
			}
			close(w);
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(root.resolve(name + ".json"));
			now.addAndGet(60_000);
		}
		assertEquals(0, bad);
	}

	/** A rebuild's old folder is still there when the account is deleted: the next start, and the other client. */
	@Test
	public void deletedRightAfterARebuild() throws Exception
	{
		for (boolean second : new boolean[]{false, true})
		{
			String name = seed(8010, 25, A);
			Client w = upgradedWithMore(name);
			Client other = second ? client() : null;
			settle();
			Map<String, Long> all = filled(w.rt, A);
			w.rt.cleanupForTest().stepHook = s ->
			{
				throw new IllegalStateException("something holds a file: it stays for now");
			};
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			w.rt.cleanUpNow().join();
			settle();
			String left = folders().toString();
			w.rt.deleteAccount(A, false).join();
			settle();
			String afterDelete = Files.exists(accounts().resolve(A)) ? "THERE AGAIN" : "gone";
			if (second)
			{
				crash(w); // the other one takes over
				now.addAndGet(60_000);
				other.rt.syncNow().join();
				await("takes over", () ->
				{
					other.rt.syncNow().join();
					return other.rt.isWriter();
				});
				settle();
			}
			else
			{
				close(w);
			}
			now.addAndGet(60_000);
			Client n = second ? other : client();
			n.rt.read(() -> null).join();
			settle();
			assertTrue("the rebuild's old folder was still there: " + left, left.contains(".rebuild-"));
			assertEquals("gone", afterDelete);
			assertFalse(second ? "after the other client took over" : "after a start", Files.exists(accounts().resolve(A)));
			// it can still come back, and is recovered like any account then
			assertEquals(1, n.rt.deletedAccounts().size());
			n.rt.bringBack(n.rt.deletedAccounts().get(0).getKey()).join();
			assertEquals(all, filled(n.rt, A));
			for (Client c : live())
			{
				close(c);
			}
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(root.resolve(name + ".json"));
			now.addAndGet(60_000);
		}
	}

	/** The first upgrade can't take its place in several starts in a row; nothing, or something, recorded meanwhile. */
	@Test
	@Category(SlowTests.class)
	public void theFirstUpgradeFailsSeveralTimes() throws Exception
	{
		for (boolean records : new boolean[]{false, true})
		{
			String name = seed(8030, 25, A);
			Client e = client();
			awaitUpgraded(e, name);
			Map<String, Long> all = filled(e.rt, A);
			close(e);
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			for (int start = 1; start <= 4; start++)
			{
				now.addAndGet(60_000);
				boolean works = start == 4;
				AtomicInteger tries = new AtomicInteger();
				try (DirFaults f = DirFaults.refuse((from, to) ->
				{
					boolean in = from.contains(".building-") && to.equals(A);
					if (in)
					{
						tries.incrementAndGet();
						try
						{
							if (!works)
							{
								Files.createDirectories(accounts().resolve(A));
								Files.write(accounts().resolve(A).resolve(AccountRuntime.SESSION_FILE), "{}".getBytes(StandardCharsets.UTF_8));
							}
						}
						catch (IOException x)
						{
							throw new AssertionError(x);
						}
					}
					return false;
				}))
				{
					Client w = client();
					await("settled", () ->
					{
						MigrationStatus s = w.rt.statuses().get(name + ".json");
						return tries.get() >= (works ? 1 : 5) && w.rt.upgradedAccounts().contains(A) && (s == null || s.getState() != MigrationStatus.State.RUNNING
							&& s.getState() != MigrationStatus.State.QUEUED);
					});
					Thread.sleep(500);
					settle();
					w.rt.tickNow().join();
					settle();
					w.rt.read(() -> null).join();
					MigrationStatus s = w.rt.statuses().get(name + ".json");
					assertEquals("start " + start + " " + folders(), works ? MigrationStatus.State.MIGRATED : MigrationStatus.State.FAILED,
						s == null ? null : s.getState());
					if (records)
					{
						String id = "start-" + start;
						w.rt.onLogin(A, name, now.addAndGet(60_000));
						w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
						w.rt.onLogout(A);
						settle();
						all.put(id, 5L);
					}
					Map<String, Long> got = filled(w.rt, A);
					close(w);
					if (works)
					{
						assertEquals(all, got);
					}
				}
			}
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(root.resolve(name + ".json"));
			now.addAndGet(60_000);
		}
	}

	/** Neither the new folder nor the old one can take the place for a while (a program holds files of both). */
	@Test
	public void neitherFolderCanTakeThePlace() throws Exception
	{
		for (boolean restore : new boolean[]{false, true})
		{
			String name = seed(8060, 25, A);
			Client w = upgradedWithMore(name);
			Map<String, Long> all = filled(w.rt, A);
			Path b = root.resolve("b.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
			String said;
			try (DirFaults f = DirFaults.refuse((from, to) -> to.equals(A)))
			{
				(restore ? w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)) : w.rt.rebuild(A, MigrationMode.RECALC, null, null)).join();
				said = "worked";
			}
			catch (CompletionException e)
			{
				said = String.valueOf(e.getCause().getMessage());
			}
			settle();
			String now1 = w.rt.upgraded(A) ? "open with " + filled(w.rt, A).size() + " of " + all.size() : "not open";
			close(w);
			now.addAndGet(60_000);
			Client n = client();
			n.rt.read(() -> null).join();
			awaitUpgraded(n, name);
			assertEquals(V2Runtime.AWAY, said);
			assertEquals("closed until its folder is there again", "not open", now1);
			assertEquals(restore ? "restore" : "rebuild", all, filled(n.rt, A));
			close(n);
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(root.resolve(name + ".json"));
			now.addAndGet(60_000);
		}
	}

	/** The same without a restart: the account opens by itself once the files are free, with what was traded meanwhile. */
	@Test
	public void itOpensByItselfOnceTheFilesAreFree() throws Exception
	{
		for (boolean restore : new boolean[]{false, true})
		{
			String name = seed(8061, 25, A);
			Client w = upgradedWithMore(name);
			Map<String, Long> all = filled(w.rt, A);
			Path b = root.resolve("b.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
			try (DirFaults f = DirFaults.refuse((from, to) -> to.equals(A)))
			{
				(restore ? w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)) : w.rt.rebuild(A, MigrationMode.RECALC, null, null)).join();
				throw new AssertionError("should fail");
			}
			catch (CompletionException e)
			{
				assertEquals(V2Runtime.AWAY, e.getCause().getMessage());
			}
			w.rt.onLogin(A, name, now.addAndGet(60_000));
			w.rt.observe(A, trade("meanwhile", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
			settle();
			assertFalse("nothing is started in its place", Files.exists(accounts().resolve(A)));
			w.rt.tickNow().join();
			settle();
			w.rt.onLogout(A);
			settle();
			all.put("meanwhile", 5L);
			assertEquals(restore ? "restore" : "rebuild", all, filled(w.rt, A));
			close(w);
			com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			Files.delete(root.resolve(name + ".json"));
			now.addAndGet(60_000);
		}
	}

	/** What was recorded in a folder that stood there for a moment is in the history: the folder goes like any other after 30 days. */
	@Test
	public void aShortLivedFolderGoesOnceItsOrdersAreRecorded() throws Exception
	{
		String name = seed(8062, 25, A);
		Client w = upgradedWithMore(name);
		AtomicBoolean did = new AtomicBoolean();
		try (DirFaults f = DirFaults.refuse((from, to) ->
		{
			if (from.contains(".building-") && to.equals(A) && did.compareAndSet(false, true))
			{
				FolderSwapTest.record(root, A, now.get(), Collections.singletonList(trade("in-between", true, 5, 50_000, now.get())));
			}
			return false;
		}))
		{
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		}
		now.addAndGet(ProfileCleanup.ASIDE_MS + 60_000);
		w.rt.cleanUpNow().join();
		// (on a slow PC this client has recorded the order already, as it does every few seconds with what waits, and the folder can go)
		assertTrue("its order still waits: " + folders(), folders().toString().contains(".replaced-") || filled(w.rt, A).containsKey("in-between"));
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		w.rt.onLogout(A);
		settle();
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("in-between"));
		w.rt.cleanUpNow().join();
		assertFalse(folders().toString(), folders().toString().contains(".replaced-"));
	}

	/** The client closes while the clean-up removes an old folder: that stops between two files, and the next start goes on with it. */
	@Test
	public void closingStopsTheCleanUp() throws Exception
	{
		String name = seed(8063, 25, A);
		Client w = upgradedWithMore(name);
		java.util.concurrent.CountDownLatch deletes = new java.util.concurrent.CountDownLatch(1);
		AtomicInteger files = new AtomicInteger();
		w.rt.cleanupForTest().stepHook = s ->
		{
			if (s.startsWith("deletes "))
			{
				files.incrementAndGet();
				deletes.countDown();
				try
				{
					Thread.sleep(200);
				}
				catch (InterruptedException e)
				{
					Thread.currentThread().interrupt();
				}
			}
		};
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertTrue(deletes.await(30, java.util.concurrent.TimeUnit.SECONDS));
		long t0 = System.nanoTime();
		close(w);
		long ms = (System.nanoTime() - t0) / 1_000_000;
		int then = files.get();
		String left = folders().toString();
		assertTrue("some of it is left: " + left, left.contains(".deleting-"));
		Thread.sleep(500);
		assertEquals("nothing goes on", then, files.get());
		assertTrue(ms + " ms", ms < 10_000);
		now.addAndGet(60_000);
		Client n = client();
		awaitUpgraded(n, name);
		n.rt.cleanUpNow().join();
		assertFalse(folders().toString(), folders().toString().contains(".deleting-"));
	}

	private void more(Client w, String name, String id)
	{
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		now.addAndGet(60_000);
	}

	private void again(String name) throws Exception
	{
		for (Client c : live())
		{
			close(c);
		}
		com.google.common.io.MoreFiles.deleteRecursively(accounts(), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		Files.deleteIfExists(root.resolve(name + ".json"));
		Files.deleteIfExists(root.resolve("b.jsonl"));
		now.addAndGet(60_000);
	}

	/** The files are still held at the next start, or the next two: nothing is upgraded or started anew in the account's place. */
	@Test
	public void heldAtTheNextStartsToo() throws Exception
	{
		for (int how = 0; how < 4; how++)
		{
			boolean restore = how < 2;
			boolean in1x = how != 1;
			String name = in1x ? seed(8064, 25, A) : "Only In Two";
			Client w = client();
			if (in1x)
			{
				awaitUpgraded(w, name);
			}
			more(w, name, "first");
			more(w, name, "second");
			Map<String, Long> all = filled(w.rt, A);
			Path b = root.resolve("b.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
			String what = (restore ? "restore" : "rebuild") + (in1x ? "" : ", no 1.x file") + (how == 3 ? ", played" : "");
			try (DirFaults f = DirFaults.refuse((from, to) -> to.equals(A)))
			{
				if (!in1x && !restore)
				{
					continue;
				}
				try
				{
					(restore ? w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)) : w.rt.rebuild(A, MigrationMode.RECALC, null, null)).join();
					throw new AssertionError("should fail");
				}
				catch (CompletionException e)
				{
					assertEquals(V2Runtime.AWAY, e.getCause().getMessage());
				}
				readsNothing(w);
				assertFalse(what, Files.exists(accounts().resolve(A)));
				close(w);
				for (int start = 0; start < 2; start++)
				{
					now.addAndGet(60_000);
					Client n = client();
					n.rt.read(() -> null).join();
					if (how == 3 && start == 1)
					{
						more(n, name, "meanwhile");
						all.put("meanwhile", 5L);
					}
					n.rt.tickNow().join();
					settle();
					readsNothing(n);
					Thread.sleep(200);
					assertFalse(what + ", start " + start, Files.exists(accounts().resolve(A)));
					MigrationStatus s = n.rt.statuses().get(in1x ? name + ".json" : V2Runtime.NO_FILE + A);
					assertEquals(what, MigrationStatus.State.FAILED, s.getState());
					assertEquals(what, V2Runtime.AWAY, s.getError());
					assertFalse(what, n.rt.upgraded(A));
					close(n);
				}
			}
			now.addAndGet(60_000);
			Client n = client();
			n.rt.read(() -> null).join();
			settle();
			assertTrue(what, n.rt.upgraded(A));
			assertEquals(what, all, filled(n.rt, A));
			again(name);
		}
	}

	/** A page can still ask for the account: it is empty then, and no folder is made for it in the history's place. */
	private void readsNothing(Client c)
	{
		assertTrue(c.rt.folderAway(A));
		assertTrue(c.rt.engine().itemHistory(A, 1333).join().getTransactions().isEmpty());
		assertTrue(c.rt.engine().itemHistories(A, java.util.Arrays.asList(1333, 4151)).get(1333).getFacts().isEmpty());
		c.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(A)).join();
	}

	/** The files are free again while the client that started without them runs. */
	@Test
	public void freeAMinuteAfterTheStart() throws Exception
	{
		String name = seed(8065, 25, A);
		Client w = upgradedWithMore(name);
		Map<String, Long> all = filled(w.rt, A);
		Client n;
		try (DirFaults f = DirFaults.refuse((from, to) -> to.equals(A)))
		{
			try
			{
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				throw new AssertionError("should fail");
			}
			catch (CompletionException e)
			{
				assertEquals(V2Runtime.AWAY, e.getCause().getMessage());
			}
			close(w);
			n = client();
			n.rt.read(() -> null).join();
			assertFalse(n.rt.upgraded(A));
		}
		n.rt.tickNow().join();
		settle();
		assertEquals(all, filled(n.rt, A));
		assertEquals(MigrationStatus.State.MIGRATED, n.rt.statusOf(A).getState());
	}

	/**
	 * RuneLite died in the middle of a rebuild, and at the next start a program holds the half-made folder that stands in the account's
	 * place: that one is never taken for the history, however often it is tried.
	 */
	@Test
	public void aHalfMadeFolderIsHeldInItsPlace() throws Exception
	{
		String name = seed(8069, 25, A);
		Client w = upgradedWithMore(name);
		Map<String, Long> all = filled(w.rt, A);
		List<Path> cutOff = new ArrayList<>();
		w.rt.beforeRebuildDoneForTest = h ->
		{
			try
			{
				cutOff.add(copyProfile());
			}
			catch (Exception e)
			{
				throw new AssertionError(e);
			}
		};
		w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
		close(w);
		root = cutOff.get(0);
		now.addAndGet(60_000);
		Client n;
		// both folders are held, then only the half-made one
		try (DirFaults f = DirFaults.refuse((from, to) -> from.equals(A) || to.equals(A)))
		{
			n = client();
			n.rt.read(() -> null).join();
			heldStill(n, name);
		}
		try (DirFaults f = DirFaults.refuse((from, to) -> from.equals(A)))
		{
			heldStill(n, name);
			n.rt.retry(name + ".json");
			heldStill(n, name);
		}
		now.addAndGet(60_000);
		n.rt.tickNow().join();
		settle();
		assertTrue(folders().toString(), n.rt.upgraded(A));
		assertEquals(all, filled(n.rt, A));
		more(n, name, "after");
		all.put("after", 5L);
		close(n);
		Client next = client();
		next.rt.read(() -> null).join();
		settle();
		assertEquals(all, filled(next.rt, A));
	}

	private void heldStill(Client n, String name) throws Exception
	{
		for (int minute = 0; minute < 2; minute++)
		{
			now.addAndGet(60_000);
			n.rt.tickNow().join();
			settle();
			assertTrue(com.flippingutilities.v2.migration.Migrator.unfinished(n.rt.profile(), A));
			readsNothing(n);
			assertFalse(n.rt.upgraded(A));
			MigrationStatus s = n.rt.statuses().get(name + ".json");
			assertEquals(MigrationStatus.State.FAILED, s.getState());
			assertEquals(V2Runtime.AWAY, s.getError());
		}
	}

	/** What a restore left beside an account that is deleted since stays there, whatever stands in the account's place, and whatever the clock says. */
	@Test
	public void whatWasBesideADeletedAccountStaysThere() throws Exception
	{
		for (String place : new String[]{"nothing", "account.lock", AccountRuntime.SESSION_FILE, "a cut-off upgrade"})
		{
			for (boolean clockBack : new boolean[]{false, true})
			{
				String name = seed(8066, 25, A);
				Client w = upgradedWithMore(name);
				Path b = root.resolve("b.jsonl");
				w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
				w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
				now.addAndGet(24 * 3600_000L);
				more(w, name, "after-the-restore");
				Map<String, Long> all = filled(w.rt, A);
				assertTrue(folders().toString(), folders().toString().contains(".before-restore-"));
				now.addAndGet(clockBack ? -3 * 24 * 3600_000L : 0);
				w.rt.deleteAccount(A, false).join();
				close(w);
				Path dir = accounts().resolve(A);
				if (place.equals("a cut-off upgrade"))
				{
					Files.createDirectories(dir);
					Files.write(dir.resolve("account.json"), "{\"v\":1,\"migration\":{\"pending\":true}}".getBytes(StandardCharsets.UTF_8));
				}
				else if (!place.equals("nothing"))
				{
					Files.createDirectories(dir);
					Files.write(dir.resolve(place), "{}".getBytes(StandardCharsets.UTF_8));
				}
				now.addAndGet(60_000);
				Client n = client();
				n.rt.read(() -> null).join();
				settle();
				String what = place + (clockBack ? ", clock set back" : "");
				assertFalse(what, n.rt.upgraded(A));
				assertTrue(what + " " + folders(), folders().toString().contains(".before-restore-"));
				if (!Files.exists(dir))
				{
					n.rt.bringBack(n.rt.deletedAccounts().get(0).getKey()).join();
					assertEquals(what, all, filled(n.rt, A));
					assertFalse(what, Files.exists(dir.resolve("beside-at-delete")));
				}
				again(name);
			}
		}
	}

	/** While one account waits for its folder, another one is rebuilt: the minute's look for the first doesn't touch it. */
	@Test
	public void anotherAccountIsRebuiltMeanwhile() throws Exception
	{
		String name = seed(8067, 25, A);
		String other = seed(8068, 20, "9822");
		Client w = upgradedWithMore(name);
		awaitUpgraded(w, other);
		Map<String, Long> all = filled(w.rt, A);
		Map<String, Long> others = filled(w.rt, "9822");
		AtomicBoolean ticked = new AtomicBoolean();
		try (DirFaults f = DirFaults.refuse((from, to) ->
		{
			if (from.startsWith("9822.building-") && to.equals("9822") && ticked.compareAndSet(false, true))
			{
				w.rt.tickNow().join();
			}
			return to.equals(A);
		}))
		{
			try
			{
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				throw new AssertionError("should fail");
			}
			catch (CompletionException e)
			{
				assertEquals(V2Runtime.AWAY, e.getCause().getMessage());
			}
			assertTrue(w.rt.rebuild("9822", MigrationMode.RECALC, null, null).join());
			assertTrue(ticked.get());
			assertEquals(others, filled(w.rt, "9822"));
		}
		w.rt.tickNow().join();
		settle();
		assertEquals(all, filled(w.rt, A));
		assertEquals(others, filled(w.rt, "9822"));
	}

	/** The minute's look while the account itself is rebuilt or restored, before a rename: it moves nothing. */
	@Test
	public void theMinutesLookDuringASwapMovesNothing() throws Exception
	{
		String name = seed(8069, 25, A);
		Client w = upgradedWithMore(name);
		Map<String, Long> all = filled(w.rt, A);
		Path b = root.resolve("b.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
		AtomicInteger looks = new AtomicInteger();
		try (DirFaults f = DirFaults.refuse((from, to) ->
		{
			if (!Thread.currentThread().getName().equals("flipping-ledger")) // that thread looks itself, so never then
			{
				w.rt.tickNow().join();
				looks.incrementAndGet();
			}
			return false;
		}))
		{
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			assertEquals(all, filled(w.rt, A));
			w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
			assertEquals(all, filled(w.rt, A));
		}
		assertTrue(looks.get() + " looks", looks.get() >= 1);
		close(w);
		Client n = client();
		n.rt.read(() -> null).join();
		assertEquals(all, filled(n.rt, A));
	}
}
