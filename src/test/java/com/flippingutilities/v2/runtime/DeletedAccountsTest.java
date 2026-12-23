package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.DirFaults;
import com.flippingutilities.v2.storage.export.BackupService;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.function.Supplier;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static org.junit.Assert.*;

/** Delete, bring back, restore and its undo: nothing the user does on the Data page loses a trade. */
public class DeletedAccountsTest extends MultiClientFixture
{
	private static final String A = "9411", B = "9412";

	private Path file(String name)
	{
		return root.resolve(name + ".json");
	}

	private static String refused(Supplier<?> what)
	{
		try
		{
			what.get();
		}
		catch (CompletionException e)
		{
			assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
			return e.getCause().getMessage();
		}
		fail("not refused");
		return null;
	}

	@Test
	public void aDeletedAccountComesBackAsItWasInEveryClient() throws Exception
	{
		String a = seed(411, 12, A), b = seed(412, 6, B);
		Client w = client();
		awaitUpgraded(w, a);
		awaitUpgraded(w, b);
		Client other = client();
		await("the other client follows", () -> other.rt.upgraded(A));
		String before = view(w.rt);

		String key = w.rt.deleteAccount(A, false).join();
		await("gone in the other client", () -> !other.rt.upgraded(A));
		DeletedAccounts.Deleted d = w.rt.deletedAccounts().get(0);
		assertEquals(key, d.getKey());
		assertEquals(a, d.getName());
		assertEquals(A, d.getHash());
		assertEquals(a + ".json", d.getV1File());

		w.rt.bringBack(key).join();
		assertEquals(before, view(w.rt));
		assertTrue(w.rt.deletedAccounts().isEmpty());
		await("back in the other client", () -> other.rt.upgraded(A));
		settle();
		assertEquals(before, view(other.rt));
		// it records again, and a restart finds the same
		w.rt.onLogin(A, a, now.get());
		w.rt.read(() -> null).join();
		w.rt.onLogout(A);
		settle();
		close(other);
		close(w);
		Client again = client();
		await("opened", () -> again.rt.upgraded(A));
		assertEquals(before, view(again.rt));
	}

	@Test
	public void itsOneXFileComesBackToo() throws Exception
	{
		String a = seed(413, 8, A);
		Client w = client();
		awaitUpgraded(w, a);
		byte[] was = Files.readAllBytes(file(a));
		String before = view(w.rt);
		String key = w.rt.deleteAccount(A, true).join();
		assertFalse(Files.exists(file(a)));
		w.rt.bringBack(key).join();
		assertArrayEquals(was, Files.readAllBytes(file(a)));
		assertEquals(before, view(w.rt));
		assertFalse("nothing of it is left in the account's folder", hasLeftovers(A));
	}

	private boolean hasLeftovers(String hash) throws Exception
	{
		try (java.util.stream.Stream<Path> s = Files.list(root.resolve("accounts").resolve(hash)))
		{
			return s.anyMatch(p -> p.getFileName().toString().endsWith(DeletedAccounts.V1_SUFFIX)
				|| p.getFileName().toString().startsWith("1x-"));
		}
	}

	/** The client died between the two moves: the account is there, its 1.x file still inside its folder. */
	@Test
	public void aCrashWhileItComesBackIsFinishedAtTheNextStart() throws Exception
	{
		String a = seed(414, 8, A);
		Client w = client();
		awaitUpgraded(w, a);
		byte[] was = Files.readAllBytes(file(a));
		String before = view(w.rt);
		String key = w.rt.deleteAccount(A, true).join();
		close(w);
		Path accounts = root.resolve("accounts");
		Files.move(accounts.resolve(V2Runtime.DELETED_DIR).resolve(key), accounts.resolve(A));
		assertTrue(hasLeftovers(A));

		Client next = client();
		await("opened", () -> next.rt.upgraded(A));
		assertArrayEquals(was, Files.readAllBytes(file(a)));
		assertFalse(hasLeftovers(A));
		assertEquals(before, view(next.rt));
	}

	@Test
	public void aNewHistoryIsNeverReplacedAndTheOldOneIsStillABackup() throws Exception
	{
		String a = seed(415, 8, A);
		Client w = client();
		awaitUpgraded(w, a);
		String before = view(w.rt);
		String key = w.rt.deleteAccount(A, true).join();
		v1Seen.remove(file(a));
		w.rt.onLogin(A, a, now.get());
		await("a new history", () -> w.rt.upgraded(A));
		w.rt.onLogout(A);
		settle();
		assertTrue(refused(() -> w.rt.bringBack(key).join()).contains("has a new history here"));
		assertEquals(1, w.rt.deletedAccounts().size());

		List<V2Runtime.AutomaticBackup> backups = w.rt.automaticBackups(A);
		assertEquals("before-delete", backups.get(0).getReason());
		w.rt.restoreFrom(A, backups.get(0).getFile()).join();
		assertEquals(before, view(w.rt));
	}

	@Test
	public void aFileHeldOpenChangesNothing() throws Exception
	{
		String a = seed(416, 5, A);
		Client w = client();
		awaitUpgraded(w, a);
		String key = w.rt.deleteAccount(A, false).join();
		try (DirFaults held = DirFaults.refuse((from, to) -> from.equals(key)))
		{
			assertTrue(refused(() -> w.rt.bringBack(key).join()).contains("nothing changed"));
		}
		assertEquals(1, w.rt.deletedAccounts().size());
		w.rt.bringBack(key).join();
		assertTrue(w.rt.upgraded(A));
	}

	/** Undoing a restore restores the backup taken just before it. */
	@Test
	public void aRestoreCanBeUndoneAndTakesOneAccountOutOfABackupOfAll() throws Exception
	{
		String a = seed(417, 10, A), b = seed(418, 6, B);
		Client w = client();
		awaitUpgraded(w, a);
		awaitUpgraded(w, b);
		Path out = root.resolve("everything.jsonl");
		w.rt.backupTo(Arrays.asList(A, B), Filepath.Unchecked.getRooted(out)).join();
		assertEquals(new HashSet<>(Arrays.asList(A, B)),
			new HashSet<>(V2Runtime.inspectBackup(Filepath.Unchecked.getRooted(out)).accounts));

		String then = view(w.rt);
		w.rt.importTrades(A, Arrays.asList(trade("later", true, 5, 500, now.get()).toBuilder()
			.state(com.flippingutilities.v2.model.TradeState.COMPLETE).filledQty(5).build())).join();
		String later = view(w.rt);
		assertNotEquals(then, later);
		BackupService.Summary s = w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join();
		assertEquals(then, view(w.rt));
		now.addAndGet(5_000);
		w.rt.restoreFrom(A, s.before).join();
		assertEquals(later, view(w.rt));
	}

	private com.flippingutilities.v2.model.TradeRecord bought(String id)
	{
		now.addAndGet(60_000);
		return trade(id, true, 5, 500, now.get()).toBuilder().state(TradeState.COMPLETE).filledQty(5).build();
	}

	/** Deleted, with a 1.x file that is still here: it is never upgraded from that file again, and comes back as it was. */
	private void staysDeletedAndComesBack(String v1, String before) throws Exception
	{
		assertTrue(Files.exists(file(v1)));
		Client next = client();
		settle();
		assertFalse(next.rt.upgraded(A));
		assertFalse(String.valueOf(next.rt.statuses()), next.rt.statuses().values().stream().anyMatch(s -> (v1 + ".json").equals(s.getV1File())));
		next.rt.bringBack(next.rt.deletedAccounts().get(0).getKey()).join();
		assertEquals(before, view(next.rt));
		assertTrue(Files.exists(file(v1)));
	}

	@Test
	public void itsOneXFileHeldByAnotherProgramDoesntUndoTheDelete() throws Exception
	{
		String a = seed(419, 12, A);
		Client w = client();
		awaitUpgraded(w, a);
		w.rt.importTrades(A, Arrays.asList(bought("only-in-2.0"))).join();
		String before = view(w.rt);
		try (DirFaults held = DirFaults.refuse((from, to) -> from.equals(a + ".json")))
		{
			assertNotNull(w.rt.deleteAccount(A, true).join());
		}
		assertFalse(w.rt.upgraded(A));
		close(w);
		staysDeletedAndComesBack(a, before);
	}

	/** Nothing after the folder's move runs: the client died there. */
	@Test
	public void aCrashInTheMiddleOfADeleteDoesntUndoIt() throws Exception
	{
		String a = seed(420, 12, A);
		Client w = client();
		awaitUpgraded(w, a);
		w.rt.importTrades(A, Arrays.asList(bought("only-in-2.0"))).join();
		String before = view(w.rt);
		try (DirFaults dies = DirFaults.refuse((from, to) ->
		{
			if (from.equals(a + ".json"))
			{
				throw new AssertionError("dies here");
			}
			return false;
		}))
		{
			w.rt.deleteAccount(A, true).join();
			fail("still alive");
		}
		catch (CompletionException dead)
		{
			assertEquals("dies here", dead.getCause().getMessage());
		}
		crash(w);
		staysDeletedAndComesBack(a, before);
	}

	/** A delete that changed nothing leaves no trace: what 1.x saves later is still imported. */
	@Test
	public void aRefusedDeleteForgetsAboutTheOneXFile() throws Exception
	{
		String a = seed(421, 5, A);
		Client w = client();
		awaitUpgraded(w, a);
		try (DirFaults held = DirFaults.refuse((from, to) -> from.equals(A)))
		{
			assertTrue(refused(() -> w.rt.deleteAccount(A, true).join()).contains("nothing changed"));
		}
		assertTrue(w.rt.upgraded(A));
		assertFalse(new String(Files.readAllBytes(root.resolve("accounts").resolve(V2Runtime.DELETED_DIR).resolve(V2Runtime.V1_SKIP_FILE)))
			.contains(a));
	}

	/** Three backups tried, looking for the right one: the history the player started from is still in the list. */
	@Test
	public void afterManyRestoresTheFirstWayBackIsStillThere() throws Exception
	{
		String a = seed(422, 10, A);
		Client w = client();
		awaitUpgraded(w, a);
		Path out = root.resolve("old.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(out)).join();
		w.rt.importTrades(A, Arrays.asList(bought("newest"))).join();
		String start = view(w.rt);
		for (int i = 0; i < 4; i++)
		{
			now.addAndGet(5_000);
			w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join();
			w.rt.cleanUpNow().join();
		}
		assertNotEquals(start, view(w.rt));
		List<V2Runtime.AutomaticBackup> backups = w.rt.automaticBackups(A);
		V2Runtime.AutomaticBackup first = backups.stream().filter(b -> b.getReason().equals("before-restore"))
			.min(java.util.Comparator.comparingLong(V2Runtime.AutomaticBackup::getAt)).get();
		now.addAndGet(5_000);
		w.rt.restoreFrom(A, first.getFile()).join();
		assertEquals(start, view(w.rt));

		now.addAndGet(31L * 24 * 3600_000);
		w.rt.cleanUpNow().join();
		assertEquals("a month later", com.flippingutilities.v2.storage.export.RollingBackups.KEEP,
			w.rt.automaticBackups(A).stream().filter(b -> b.getReason().equals("before-restore")).count());
	}

	/** Another client plays the account and holds fills it hasn't handed over yet: undoing the restore brings them back too. */
	@Test
	public void theWayBackHasWhatTheOtherClientStillHeld() throws Exception
	{
		theWayBackHas60(false);
	}

	/** It crashed with them: nobody but the client that restores can record them. */
	@Test
	public void theWayBackHasWhatACrashedClientStillHeld() throws Exception
	{
		theWayBackHas60(true);
	}

	private void theWayBackHas60(boolean crashes) throws Exception
	{
		String a = seed(423, 10, A);
		Client w = client();
		awaitUpgraded(w, a);
		Path out = root.resolve("old.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(out)).join();
		Client other = client();
		await("follows", () -> other.rt.upgraded(A));
		other.rt.onLogin(A, a, now.get());
		other.rt.read(() -> null).join();
		settle();
		com.flippingutilities.v2.model.TradeRecord t = trade("part", true, 100, 1000, now.get()).toBuilder().state(TradeState.ACTIVE).filledQty(10)
			.spent(1000).createdAt(now.get()).build();
		other.rt.observe(A, t, now.get(), now.get(), com.flippingutilities.v2.model.Quality.LIVE);
		now.addAndGet(60_000);
		other.rt.observe(A, t.toBuilder().filledQty(60).spent(6000).updatedAt(now.get()).build(), now.get(), now.get(),
			com.flippingutilities.v2.model.Quality.LIVE);
		other.rt.read(() -> null).join();
		if (crashes)
		{
			crash(other);
		}
		BackupService.Summary s = w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join();
		assertEquals("one for each restore", 1,
			w.rt.automaticBackups(A).stream().filter(b -> b.getReason().equals("before-restore")).count());
		now.addAndGet(5_000);
		w.rt.restoreFrom(A, s.before).join();
		settle();
		if (!crashes)
		{
			other.rt.onLogout(A);
			settle();
		}
		assertEquals(Long.valueOf(60), filled(w.rt, A).get("part"));
	}

	private static void icacls(Path file, String... args) throws Exception
	{
		List<String> cmd = new java.util.ArrayList<>(Arrays.asList("icacls", file.toString()));
		cmd.addAll(Arrays.asList(args));
		Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
		p.getInputStream().readAllBytes();
		assertEquals(0, p.waitFor());
	}

	/** Windows: a month of the history can't be read. That is when a player needs the backup: it is restored, without an undo. */
	@Test
	public void aHistoryThatCantBeReadIsReplacedByTheBackup() throws Exception
	{
		org.junit.Assume.assumeTrue(java.io.File.pathSeparator.equals(";"));
		String a = seed(424, 20, A);
		Client w = client();
		awaitUpgraded(w, a);
		String before = view(w.rt);
		Path out = root.resolve("mine.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(out)).join();
		Path accounts = root.resolve("accounts");
		String month;
		try (java.util.stream.Stream<Path> s = Files.list(accounts.resolve(A)))
		{
			month = s.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(".col")).sorted().findFirst().get();
		}
		icacls(accounts.resolve(A).resolve(month), "/deny", System.getProperty("user.name") + ":(RD)");
		try
		{
			now.addAndGet(5_000);
			assertNull(w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join().before);
			assertEquals(before, view(w.rt));
		}
		finally
		{
			try (java.util.stream.Stream<Path> s = Files.walk(accounts))
			{
				for (Path p : s.filter(p -> p.getFileName().toString().equals(month)).collect(java.util.stream.Collectors.toList()))
				{
					icacls(p, "/reset");
				}
			}
		}
	}

	/** No room for the backup of what is there: the restore is refused, and the account goes on as it was. */
	@Test
	public void aRestoreWithoutRoomForItsBackupIsRefused() throws Exception
	{
		String a = seed(425, 10, A);
		Client w = client();
		awaitUpgraded(w, a);
		Path out = root.resolve("mine.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(out)).join();
		w.rt.importTrades(A, Arrays.asList(bought("newest"))).join();
		String before = view(w.rt);
		Path dir = root.resolve("accounts").resolve(".backups");
		if (Files.exists(dir))
		{
			Files.move(dir, root.resolve("backups-away"));
		}
		Files.write(dir, new byte[]{1});
		assertTrue(refused(() -> w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join()).contains("nothing changed"));
		assertEquals(before, view(w.rt));
		w.rt.importTrades(A, Arrays.asList(bought("after"))).join();
		assertTrue("it still records", filled(w.rt, A).containsKey("after"));
		Files.delete(dir);
		now.addAndGet(5_000);
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join();
		assertFalse(filled(w.rt, A).containsKey("newest"));
	}

	/** The 1.x file is held: its packed copies go along with the account all the same. */
	@Test
	public void thePackedCopiesGoAlongWithoutTheOneXFile() throws Exception
	{
		String a = seed(426, 8, A);
		Client w = client();
		awaitUpgraded(w, a);
		Path copies = Files.createDirectories(root.resolve("accounts").resolve(".1x"));
		Path copy = copies.resolve(A + "-1.json.gz");
		Files.write(copy, new byte[]{1});
		String key;
		try (DirFaults held = DirFaults.refuse((from, to) -> from.equals(a + ".json")))
		{
			key = w.rt.deleteAccount(A, true).join();
		}
		assertTrue(Files.exists(file(a)));
		assertFalse(Files.exists(copy));
		w.rt.bringBack(key).join();
		assertTrue(Files.exists(copy));
	}

	/** A client that crashed while it was logged in left its login record: that doesn't start the account anew once it is deleted. */
	@Test
	public void aCrashedClientsLoginDoesntBringItBack() throws Exception
	{
		String a = seed(421, 8, A);
		Client w = client();
		awaitUpgraded(w, a);
		Client crashed = client();
		crashed.rt.onLogin(A, a, now.get());
		crashed.rt.read(() -> null).join();
		crash(crashed);
		// one that runs is logged in to another account
		String b = seed(422, 8, B);
		awaitUpgraded(w, b);
		Client runs = client();
		runs.rt.onLogin(B, b, now.get());
		runs.rt.read(() -> null).join();
		settle();
		java.util.Map<String, Long> all = filled(w.rt, A);
		String key = w.rt.deleteAccount(A, false).join();
		Thread.sleep(2_100); // the login records are read every 2 s
		settle();
		w.rt.tickNow().join();
		settle();
		assertFalse("not there again", Files.exists(root.resolve("accounts").resolve(A)));
		assertEquals("the running client's record stays", 1, records());
		w.rt.bringBack(key).join();
		assertEquals(all, filled(w.rt, A));
	}

	private long records() throws Exception
	{
		try (java.util.stream.Stream<Path> s = Files.list(root.resolve("accounts").resolve(V2Runtime.CLIENTS_DIR)))
		{
			return s.filter(p -> p.getFileName().toString().endsWith(".json")).count();
		}
	}
}
