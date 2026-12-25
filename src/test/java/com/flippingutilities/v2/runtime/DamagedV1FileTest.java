package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletionException;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/** A 1.x file that was cut off or zeroed by a crash: 1.x starts from its {@code .backup.json} then, and so does the upgrade. */
public class DamagedV1FileTest extends MultiClientFixture
{
	private static final String A = "9841";
	private String name;
	private Path file;
	private Path backup;
	private byte[] good;

	private void damaged(long seed, String how) throws Exception
	{
		name = seed(seed, 25, A);
		file = root.resolve(name + ".json");
		backup = root.resolve(name + ".backup.json");
		good = Files.readAllBytes(file);
		Files.write(backup, good);
		Files.setLastModifiedTime(backup, FileTime.fromMillis(now.get() - 5 * 86_400_000L));
		Files.write(file, how.equals("cut") ? Arrays.copyOf(good, good.length / 2) : how.equals("zeros") ? new byte[good.length] : new byte[0]);
		v1MayChange(file);
	}

	private void startOver() throws Exception
	{
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		if (backup != null)
		{
			Files.deleteIfExists(backup);
			Files.deleteIfExists(file);
		}
		v1Seen.clear();
		now.addAndGet(60_000);
	}

	private Client upgraded() throws Exception
	{
		Client w = client();
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		awaitUpgraded(w, name);
		w.rt.onLogout(A);
		settle();
		return w;
	}

	private boolean standsIn()
	{
		return Files.exists(root.resolve("accounts").resolve(".1x").resolve(A + ".json.gz"));
	}

	@Test
	public void theBackupIsReadInstead() throws Exception
	{
		for (String how : new String[]{"cut", "zeros", "empty"})
		{
			name = seed(9101, 25, A);
			Client c = upgraded();
			Map<String, Long> want = filled(c.rt, A);
			assertEquals(0, c.rt.statusOf(A).getBackupAt());
			close(c);
			startOver();

			damaged(9101, how);
			byte[] bad = Files.readAllBytes(file);
			long saved = Files.getLastModifiedTime(backup).toMillis();
			Client w = upgraded();
			assertEquals(how, want, filled(w.rt, A));
			assertEquals(how, saved, w.rt.statusOf(A).getBackupAt());
			w.rt.checkV1Soon();
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			settle();
			assertEquals(how, want, filled(w.rt, A));
			assertEquals(how, saved, w.rt.statusOf(A).getBackupAt());

			// both files stay, however old they get
			w.rt.confirm(A).join();
			for (int i = 0; i < 3; i++)
			{
				now.addAndGet(V1ArchiveTest.LATER);
				w.rt.cleanUpNow().join();
			}
			assertArrayEquals(how, bad, Files.readAllBytes(file));
			assertArrayEquals(how, good, Files.readAllBytes(backup));
			close(w);

			Client next = client();
			next.rt.checkV1Soon();
			settle();
			assertEquals(how, want, filled(next.rt, A));
			assertEquals(how, saved, next.rt.statusOf(A).getBackupAt());

			// 1.x started from its backup too, and saves a good file again
			Files.write(file, good);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(name);
			V1ClientSim.Order more = x.place(1333, true, 6, 9_000, 6, now.addAndGet(60_000));
			x.logout();
			next.rt.checkV1Soon();
			settle();
			Map<String, Long> all = new HashMap<>(want);
			all.put(more.uuids.iterator().next(), 6L);
			assertEquals(how, all, filled(next.rt, A));
			assertEquals(how, 0, next.rt.pendingDeletions(A).join().getTrades().size());
			assertTrue(next.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			next.rt.checkV1Soon();
			settle();
			assertEquals(how + ", rebuilt", all, filled(next.rt, A));
			close(next);
			startOver();
		}
	}

	/** The upgrade stops after the backup was put in the file's place: the next start does it again, from the backup or from the file. */
	@Test
	public void aCrashDuringTheUpgrade() throws Exception
	{
		for (boolean repaired : new boolean[]{false, true})
		{
			damaged(9102, "cut");
			V1Archive.standFor(Filepath.Unchecked.getRooted(root), A, Filepath.Unchecked.getRooted(backup), StoreOptions.builder().clock(now::get).build());
			if (repaired)
			{
				Files.write(file, good);
				v1MayChange(file);
			}
			Client w = upgraded();
			assertTrue(filled(w.rt, A).size() > 20);
			assertEquals(repaired, w.rt.statusOf(A).getBackupAt() == 0);
			assertEquals(repaired, !standsIn());
			close(w);
			startOver();
		}
	}

	/** Nothing better is there: it fails as before, and says so. */
	@Test
	public void withoutAGoodBackup() throws Exception
	{
		for (boolean none : new boolean[]{true, false})
		{
			damaged(9103, "cut");
			if (none)
			{
				Files.delete(backup);
			}
			else
			{
				Files.write(backup, new byte[100]);
			}
			Client w = client();
			w.rt.onLogin(A, name, now.addAndGet(60_000));
			await("failed", () -> w.rt.statusOf(A) != null && w.rt.statusOf(A).getState() == MigrationStatus.State.FAILED);
			assertFalse(standsIn());
			close(w);
			startOver();
		}
	}

	/** A damaged file under an old name: it says what to do, and once that is done the account can have it. */
	@Test
	public void claimingADamagedFile() throws Exception
	{
		damaged(9104, "cut");
		JsonObject o = new JsonParser().parse(new String(good, StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		Files.write(backup, o.toString().getBytes(StandardCharsets.UTF_8));
		Client w = client();
		await("read", () -> w.rt.claimable().stream().anyMatch(x -> x.getOrders() != null));
		try
		{
			w.rt.claim(name + ".json", A, "New Name").join();
			fail("not refused");
		}
		catch (CompletionException e)
		{
			assertEquals(name + ".json is damaged. 1.x's backup of it can be read: rename " + name + ".backup.json to " + name + ".json first",
				e.getCause().getMessage());
		}
		close(w);
		Files.delete(file);
		Files.move(backup, file);
		v1MayChange(file);
		Client next = client();
		await("read", () -> next.rt.claimable().stream().anyMatch(x -> x.getOrders() != null));
		next.rt.claim(name + ".json", A, "New Name").join();
		assertTrue(filled(next.rt, A).size() > 20);
	}
}
