package com.flippingutilities.v2.runtime;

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
}
