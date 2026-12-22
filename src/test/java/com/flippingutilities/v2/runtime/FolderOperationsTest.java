package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import org.junit.experimental.categories.Category;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import java.io.File;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CompletionException;
import net.runelite.client.util.Filepath;
import org.junit.Assume;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Rebuild (WP1's review) and Restore with other clients open (review N1, N2): the writer tells them to close the account, moves
 * the folder (retrying on Windows), and never drops the account before the move succeeded.
 */
@Category(SlowTests.class)
public class FolderOperationsTest extends MultiClientFixture
{
	static final String A = "3001";
	String nameA;

	Client first() throws Exception
	{
		nameA = seed(7, 15, A);
		Client c = client();
		awaitUpgraded(c, nameA);
		return c;
	}

	boolean folderAside(String marker)
	{
		String[] names = root.resolve("accounts").toFile().list();
		return names != null && Arrays.stream(names).anyMatch(n -> n.startsWith(A + marker));
	}

	/**
	 * N1 (with WP1's rebuild): the follower's open lock file used to make the rename fail after the account was dropped.
	 * The rebuild converts the frozen v1 file again and carries over what 2.0 recorded since the upgrade; offers seen
	 * while it runs wait in .pending and are recorded once.
	 */
	@Test
	public void rebuildWithASecondClientOpen() throws Exception
	{
		Client a = first();
		Client b = client();
		b.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		b.rt.observe(A, trade("before-rebuild", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(5), filled(a.rt, A).get("before-rebuild"));
		// recorded by B but not journaled yet when the rebuild starts: journaled during the wait
		now.addAndGet(60_000);
		b.rt.observe(A, trade("just-before-rebuild", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		long v1Mtime = Files.getLastModifiedTime(root.resolve(nameA + ".json")).toMillis();

		java.util.concurrent.CompletableFuture<Boolean> rebuilt = a.rt.rebuild(A, MigrationMode.RECALC, Collections.emptyMap(),
			null);
		// B is still logged in: an offer meanwhile is kept and recorded once
		now.addAndGet(60_000);
		b.rt.observe(A, trade("during-rebuild", true, 4, 40_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		assertTrue("rebuild goes through with another client open", rebuilt.join());
		a.rt.cleanUpNow().join();
		assertFalse("the old folder goes once its backup, late lines of B included, read back", folderAside(".rebuild-"));
		assertEquals("the v1 file isn't written", v1Mtime, Files.getLastModifiedTime(root.resolve(nameA + ".json")).toMillis());
		awaitUpgraded(a, nameA);
		await("B follows the rebuilt account", () ->
		{
			settle();
			return Long.valueOf(4).equals(filled(a.rt, A).get("during-rebuild"));
		});
		settle();
		assertEquals("carried over", Long.valueOf(5), filled(a.rt, A).get("before-rebuild"));
		assertEquals("carried over", Long.valueOf(2), filled(a.rt, A).get("just-before-rebuild"));
		assertEquals(MigrationStatus.State.CONFIRMED, a.rt.statusOf(A).getState());
		assertEquals(view(a.rt), view(b.rt));
	}

	/** N1: a folder another program keeps open isn't moved; the account stays recorded by 2.0. */
	@Test
	public void aRebuildThatCantMoveTheFolderChangesNothing() throws Exception
	{
		Assume.assumeTrue("only Windows refuses to rename a folder with an open file", File.separatorChar == '\\');
		Client a = first();
		Path held = root.resolve("accounts").resolve(A).resolve("index.json.gz");
		assertTrue(Files.exists(held));
		try (FileChannel ignored = FileChannel.open(held, StandardOpenOption.READ))
		{
			try
			{
				a.rt.rebuild(A, MigrationMode.RECALC, Collections.emptyMap(), null).join();
				fail("the folder can't move");
			}
			catch (CompletionException e)
			{
				assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
			}
		}
		assertFalse(folderAside(".rebuild-"));
		assertTrue("still upgraded", a.rt.upgraded(A));
		a.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		a.rt.observe(A, trade("after-failed-rebuild", true, 3, 30_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		assertEquals(Long.valueOf(3), filled(a.rt, A).get("after-failed-rebuild"));
	}

	/**
	 * N2: Restore with a second client open used to race its lease and leave this client following the account with
	 * its 1.x locked out. Now no other client can take the account meanwhile, and the restore goes through.
	 */
	@Test
	public void restoreWithASecondClientOpen() throws Exception
	{
		Client a = first();
		a.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		a.rt.observe(A, trade("in-backup", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		Path bk = root.resolve("bk.jsonl");
		a.rt.backupTo(A, Filepath.Unchecked.getRooted(bk)).join();
		now.addAndGet(60_000);
		a.rt.observe(A, trade("after-backup", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		Client b = client();
		Client c = client();
		settle();

		assertNotNull(a.rt.restoreFrom(A, Filepath.Unchecked.getRooted(bk)).join());
		assertTrue(folderAside(".before-restore-"));
		assertTrue("still the writer", a.rt.isWriter());
		assertFalse("no other client took the account meanwhile", b.rt.isWriter() || c.rt.isWriter());
		assertEquals(Long.valueOf(5), filled(a.rt, A).get("in-backup"));
		// WP1: the v1 file is frozen, so a restore goes back to the backup (the history kept aside has the later trade)
		assertEquals(null, filled(a.rt, A).get("after-backup"));

		now.addAndGet(60_000);
		a.rt.observe(A, trade("after-restore", true, 1, 10_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		settle();
		settle();
		assertEquals(Long.valueOf(1), filled(b.rt, A).get("after-restore"));
		assertEquals("followers read the restored account afresh", view(a.rt), view(b.rt));
		assertEquals(view(a.rt), view(c.rt));
	}
}
