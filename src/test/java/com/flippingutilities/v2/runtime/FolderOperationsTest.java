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
import java.util.ArrayList;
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
 * Redo setup and Restore with other clients open (review N1, N2): the writer tells them to close the account, moves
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

	/** N1: the follower's open lock file used to make the rename fail after the account was dropped. */
	@Test
	public void redoWithASecondClientOpen() throws Exception
	{
		Client a = first();
		Client b = client();
		b.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		b.rt.observe(A, trade("before-redo", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(5), filled(a.rt, A).get("before-redo"));
		// recorded by B but not journaled yet when the redo starts: journaled during the wait
		now.addAndGet(60_000);
		b.rt.observe(A, trade("just-before-redo", true, 2, 20_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();

		assertTrue("redo goes through with another client open", a.rt.redo(A).join());
		assertTrue(folderAside(".redo-"));
		assertTrue("the writer's 1.x saves the account until it is set up again", a.calls.contains("giveBack " + nameA + " true"));
		assertTrue("the redo starts from a v1 file holding every trade", v1Offers(root.resolve(nameA + ".json")).contains("before-redo"));
		assertTrue("what was journaled during the wait is in it too", v1Offers(root.resolve(nameA + ".json")).contains("just-before-redo"));

		// B is still logged in: an offer meanwhile waits for the account to be set up again
		now.addAndGet(60_000);
		b.rt.observe(A, trade("during-redo", true, 4, 40_000, now.get()), now.get(), now.get(), Quality.LIVE);
		b.rt.read(() -> null).join();
		await("B gives the account back to its 1.x, which reloads the file", () ->
		{
			b.rt.syncNow().join();
			return b.calls.contains("giveBack " + nameA + " true");
		});
		assertTrue("B's offers waited in the plugin meanwhile", b.calls.contains("pauseOffers"));
		String file = nameA + ".json";
		await("redo wizard", () -> a.rt.statuses().get(file) != null
			&& a.rt.statuses().get(file).getState() == MigrationStatus.State.WIZARD);
		a.rt.apply(file, MigrationMode.RECALC, Collections.emptyMap());
		awaitUpgraded(a, nameA);
		settle();
		settle();
		assertEquals("B recorded what it saw meanwhile", Long.valueOf(4), filled(a.rt, A).get("during-redo"));
		assertEquals(view(a.rt), view(b.rt));
	}

	/** N1: a folder another program keeps open isn't moved; the account stays recorded by 2.0. */
	@Test
	public void aRedoThatCantMoveTheFolderChangesNothing() throws Exception
	{
		Assume.assumeTrue("only Windows refuses to rename a folder with an open file", File.separatorChar == '\\');
		Client a = first();
		Path held = root.resolve("accounts").resolve(A).resolve("index.json");
		assertTrue(Files.exists(held));
		try (FileChannel ignored = FileChannel.open(held, StandardOpenOption.READ))
		{
			try
			{
				a.rt.redo(A).join();
				fail("the folder can't move");
			}
			catch (CompletionException e)
			{
				assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
			}
		}
		assertFalse(folderAside(".redo-"));
		assertTrue("still upgraded", a.rt.upgraded(A));
		assertFalse("1.x isn't left believing 2.0 has it while 2.0 doesn't", a.calls.contains("giveBack " + nameA + " false"));
		a.rt.onLogin(A, nameA, now.get());
		now.addAndGet(60_000);
		a.rt.observe(A, trade("after-failed-redo", true, 3, 30_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.read(() -> null).join();
		assertEquals(Long.valueOf(3), filled(a.rt, A).get("after-failed-redo"));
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
		assertFalse("1.x stays handed over: 2.0 still records the account here", new ArrayList<>(a.calls).stream()
			.anyMatch(x -> x.startsWith("giveBack " + nameA)));
		assertEquals(Long.valueOf(5), filled(a.rt, A).get("in-backup"));
		// the trade made after the backup comes back from the v1 file (dual-written before the restore)
		assertEquals(Long.valueOf(2), filled(a.rt, A).get("after-backup"));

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
