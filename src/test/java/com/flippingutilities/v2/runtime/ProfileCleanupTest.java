package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * {@link ProfileCleanup}: which copies of a history go, when, and that an interrupted or refused step loses nothing.
 */
public class ProfileCleanupTest extends MultiClientFixture
{
	static final String A = "9501";
	static final long DAY = 24 * 3600_000L;

	/** 1.x's own backup of a v1 file, saved at its last start. */
	Path v1Backup(String name, byte[] content) throws Exception
	{
		Path b = root.resolve(name + ".backup.json");
		Files.write(b, content);
		Files.setLastModifiedTime(b, FileTime.fromMillis(now.get()));
		v1MayChange(b);
		return b;
	}

	List<String> folders(String marker) throws Exception
	{
		try (Stream<Path> s = Files.list(root.resolve("accounts")))
		{
			return s.map(p -> p.getFileName().toString()).filter(n -> n.contains(marker)).sorted().collect(Collectors.toList());
		}
	}

	List<String> backups(Client c, String kind) throws Exception
	{
		return RollingBackups.list(c.rt.profile(), A).stream().map(Filepath::getFileName)
			.filter(n -> n.startsWith(A + "-" + kind + "-")).collect(Collectors.toList());
	}

	byte[] unpack(Client c, String file) throws Exception
	{
		try (InputStream in = RollingBackups.open(RollingBackups.dir(c.rt.profile()).joinSegment(file)))
		{
			return in.readAllBytes();
		}
	}

	void record(Client c, String id, long qty)
	{
		now.addAndGet(10_000);
		c.rt.observe(A, trade(id, true, qty, qty * 10_000, now.get()), now.get(), now.get(), Quality.LIVE);
		c.rt.read(() -> null).join();
	}

	// ------------------------------------------------------------------ 1.x's own backup

	@Test
	public void the1xBackupGoesOnceTheUpgradedFileIsKeptCompressed() throws Exception
	{
		String name = seed(701, 20, A);
		byte[] file = Files.readAllBytes(root.resolve(name + ".json"));
		Path backup = v1Backup(name, file);

		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();

		assertFalse(Files.exists(backup));
		assertArrayEquals("the v1 file stays", file, Files.readAllBytes(root.resolve(name + ".json")));
		assertEquals("no second copy of the same file", 1, backups(w, "v1-before-upgrade").size() + backups(w, "v1-frozen").size());
		assertArrayEquals(file, unpack(w, backups(w, "v1-before-upgrade").get(0)));
	}

	/** Damaged like its file: a good one is read instead of the file, and the upgrade works ({@link DamagedV1FileTest}). */
	@Test
	public void the1xBackupOfAFailedUpgradeStays() throws Exception
	{
		String name = seed(702, 10, A);
		Path file = root.resolve(name + ".json");
		byte[] damaged = ("{\"trades\":[{\"id\":1,,}],\"accountId\":\"" + A + "\"}").getBytes(StandardCharsets.UTF_8);
		Path backup = v1Backup(name, damaged);
		Files.write(file, damaged);
		v1MayChange(file);

		Client w = client();
		await("failed, open", () ->
		{
			MigrationStatus s = w.rt.statuses().get(name + ".json");
			return s != null && s.getState() == MigrationStatus.State.FAILED && s.isOpen();
		});
		w.rt.cleanUpNow().join();
		assertTrue("1.x falls back to it", Files.exists(backup));
	}

	/** 1.x never backs an empty file up, so after its file was emptied the backup is all that is left of the history. */
	@Test
	public void a1xBackupWithTradesTheFileLacksIsKeptCompressed() throws Exception
	{
		String name = seed(703, 20, A);
		Path file = root.resolve(name + ".json");
		byte[] whole = Files.readAllBytes(file);
		JsonObject emptied = new JsonParser().parse(new String(whole, StandardCharsets.UTF_8)).getAsJsonObject();
		emptied.add("trades", new JsonArray());
		Files.write(file, emptied.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(file);
		Path backup = v1Backup(name, whole);

		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();

		assertFalse(Files.exists(backup));
		assertEquals(1, backups(w, "v1-" + RollingBackups.V1_BACKUP).size());
		assertArrayEquals(whole, unpack(w, backups(w, "v1-" + RollingBackups.V1_BACKUP).get(0)));
		// never pruned: however many other copies come
		for (int i = 0; i < 4; i++)
		{
			now.addAndGet(1000);
			RollingBackups.v1File(w.rt.profile(), A, Filepath.Unchecked.getRooted(file), "before-upgrade");
		}
		w.rt.cleanUpNow().join();
		assertEquals(1, backups(w, "v1-" + RollingBackups.V1_BACKUP).size());
		assertEquals(RollingBackups.KEEP, backups(w, "v1-before-upgrade").size());
	}

	@Test
	public void a1xClientThatWritesTheBackupAgainIsLeftAloneForAMonth() throws Exception
	{
		String name = seed(704, 10, A);
		byte[] file = Files.readAllBytes(root.resolve(name + ".json"));
		v1Backup(name, file);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();

		Path again = v1Backup(name, file);
		now.addAndGet(10 * DAY);
		w.rt.cleanUpNow().join();
		assertTrue("not a loop with a 1.x client in use", Files.exists(again));
		now.addAndGet(21 * DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(again));
	}

	@Test
	public void a1xSaveNotImportedYetKeepsTheBackup() throws Exception
	{
		String name = seed(705, 10, A);
		Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();
		Path backup = v1Backup(name, Files.readAllBytes(file));
		String read = V1Converter.sha256(Filepath.Unchecked.getRooted(file));
		// a 1.x client saves the file now: 2.0 has read an older one
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(file), StandardCharsets.UTF_8)).getAsJsonObject();
		o.addProperty("accumulatedSessionTimeMillis", 12_345L);
		Files.write(file, o.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(file);
		assertFalse(V1BackupFile.remove(w.rt.profile(), A, name + ".json", read, 0, () -> true));
		assertTrue(Files.exists(backup));

		now.addAndGet(60_000);
		w.rt.checkV1Soon();
		settle();
		w.rt.cleanUpNow().join();
		assertFalse("imported: the file as it is now gets its own copy, then the backup goes", Files.exists(backup));
		assertArrayEquals(Files.readAllBytes(file), unpack(w, backups(w, "v1-frozen").get(0)));
	}

	// ------------------------------------------------------------------ folders set aside

	@Test
	public void aRebuildsOldFolderGoesOnceItsBackupReadBack() throws Exception
	{
		String name = seed(711, 15, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		record(w, "in-2", 3);
		w.rt.onLogout(A);
		settle();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.cleanUpNow().join();
		assertEquals(Collections.emptyList(), folders(".rebuild-"));
		assertEquals(Collections.emptyList(), folders(".deleting-"));
		assertEquals(1, backups(w, "before-rebuild").size());
		assertEquals(Long.valueOf(3), filled(w.rt, A).get("in-2"));
	}

	@Test
	public void aRebuildsOldFolderStaysWithoutAReadableBackup() throws Exception
	{
		String name = seed(712, 15, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.beforeRebuildDoneForTest = hash ->
		{
			try
			{
				// the disk damaged the backup before anything checked it
				for (String b : backups(w, "before-rebuild"))
				{
					Path p = root.resolve("accounts").resolve(RollingBackups.DIR).resolve(b);
					byte[] x = Files.readAllBytes(p);
					Files.write(p, java.util.Arrays.copyOf(x, x.length / 2));
				}
			}
			catch (Exception e)
			{
				throw new RuntimeException(e);
			}
		};
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.cleanUpNow().join();
		assertEquals(1, folders(".rebuild-").size());
		now.addAndGet(40 * DAY);
		w.rt.cleanUpNow().join();
		assertEquals("still the only copy a month later", 1, folders(".rebuild-").size());
	}

	/** Lines that couldn't be read are in no backup: the folder holding the damaged closed month stays. */
	@Test
	public void aRebuildsOldFolderWithADamagedMonthStays() throws Exception
	{
		String name = seed(714, 40, A);
		Client w = client();
		awaitUpgraded(w, name);
		Path month;
		try (Stream<Path> s = Files.list(root.resolve("accounts").resolve(A)))
		{
			month = s.filter(p -> p.getFileName().toString().endsWith(".col")).sorted().findFirst().orElseThrow(AssertionError::new);
		}
		byte[] b = Files.readAllBytes(month);
		b[b.length / 2] ^= 1;
		Files.write(month, b);
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.cleanUpNow().join();
		assertEquals(1, folders(".rebuild-").size());
	}

	/** A crash at any step of the deletion leaves the account's history whole, and the next start finishes. */
	@Test
	public void aCrashWhileARebuildsFolderGoesLosesNothing() throws Exception
	{
		for (String stop : new String[]{"checked", "renamed"})
		{
			String name = seed(713, 15, A);
			Client w = client();
			awaitUpgraded(w, name);
			w.rt.onLogin(A, name, now.get());
			record(w, "in-2-" + stop, 3);
			w.rt.onLogout(A);
			settle();
			w.rt.cleanUpNow().join();
			List<String> seen = Collections.synchronizedList(new ArrayList<>());
			w.rt.cleanupForTest().stepHook = s ->
			{
				seen.add(s);
				if (s.startsWith(stop))
				{
					throw new IllegalStateException("crash after " + s);
				}
			};
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			await("the cleanup after the rebuild stops there", () -> seen.stream().anyMatch(s -> s.startsWith(stop)));
			assertEquals(1, folders("checked".equals(stop) ? ".rebuild-" : ".deleting-").size());
			String before = RebuildCarriesFactsTest.withoutTxIds(view(w.rt));
			crash(w);

			now.addAndGet(60_000);
			Client next = client();
			settle();
			assertEquals(stop, before, RebuildCarriesFactsTest.withoutTxIds(view(next.rt)));
			next.rt.cleanUpNow().join();
			assertEquals(Collections.emptyList(), folders(".rebuild-"));
			assertEquals(Collections.emptyList(), folders(".deleting-"));
			assertEquals(Long.valueOf(3), filled(next.rt, A).get("in-2-" + stop));
			close(next);
			now.addAndGet(60_000);
		}
	}

	@Test
	public void aRebuildInProgressKeepsItsFolder() throws Exception
	{
		String name = seed(714, 15, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();
		java.util.concurrent.CompletableFuture<Void> gate = new java.util.concurrent.CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		// queued before the rebuild's conversion, runs after the folder moved aside
		java.util.concurrent.CompletableFuture<Void> cleanup = w.rt.cleanUpNow();
		java.util.concurrent.CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		await("moved aside", () ->
		{
			try
			{
				return folders(".rebuild-").size() == 1;
			}
			catch (Exception e)
			{
				throw new RuntimeException(e);
			}
		});
		List<String> steps = new ArrayList<>();
		w.rt.cleanupForTest().stepHook = steps::add;
		gate.complete(null);
		cleanup.join();
		assertEquals("nothing checked while the rebuild needs it", Collections.emptyList(), steps);
		assertTrue(rebuilt.join());
		w.rt.cleanUpNow().join();
		assertEquals(Collections.emptyList(), folders(".rebuild-"));
	}

	@Test
	public void whatARestoreReplacedStaysAMonth() throws Exception
	{
		String name = seed(715, 15, A);
		Client w = client();
		awaitUpgraded(w, name);
		Path out = root.resolve("mine.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(out)).join();
		w.rt.onLogin(A, name, now.get());
		record(w, "after-backup", 2);
		w.rt.onLogout(A);
		settle();
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(out)).join();
		w.rt.cleanUpNow().join();
		assertEquals(1, folders(".before-restore-").size());
		now.addAndGet(29 * DAY);
		w.rt.cleanUpNow().join();
		assertEquals(1, folders(".before-restore-").size());

		// its automatic backup is gone and no newer one exists: the folder is the only copy of that history
		Path bk = root.resolve("accounts").resolve(RollingBackups.DIR).resolve(backups(w, "before-restore").get(0));
		byte[] kept = Files.readAllBytes(bk);
		Files.delete(bk);
		now.addAndGet(2 * DAY);
		w.rt.cleanUpNow().join();
		assertEquals(1, folders(".before-restore-").size());
		Files.write(bk, kept);
		w.rt.cleanUpNow().join();
		assertEquals(Collections.emptyList(), folders(".before-restore-"));
		assertTrue(Files.exists(bk));
	}

	@Test
	public void aFailedUpgradesFolderStaysAMonthAndLongerWithUnjournaledOffers() throws Exception
	{
		String name = seed(716, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		Path accounts = root.resolve("accounts");
		Path failed = accounts.resolve(A + ".failed-" + now.get());
		Files.createDirectories(failed);
		Files.write(failed.resolve("journal-2026-01.jsonl"), new byte[0]);
		Path offers = accounts.resolve(A + ".failed-" + (now.get() + 1));
		Files.createDirectories(offers);
		copyInboxWithAnOffer(offers);
		Path stranger = accounts.resolve("777.failed-" + now.get());
		Files.createDirectories(stranger);

		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(failed));
		now.addAndGet(31 * DAY);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(failed));
		assertTrue("offers nobody journaled", Files.exists(offers));
		assertTrue("an account that isn't open here", Files.exists(stranger));
	}

	/** One batch as a player writes it. */
	private void copyInboxWithAnOffer(Path to) throws Exception
	{
		Path tmp = Files.createTempDirectory("inbox-");
		try (ProfileStore p = new ProfileStore(Filepath.Unchecked.getRooted(tmp),
			StoreOptions.builder().fsync(false).clock(now::get).build()))
		{
			assertTrue(p.account("1").tryAcquirePlayer());
			new Inbox(p.account("1")).append(Collections.singletonList(
				new AccountStore.Append(trade("never-journaled", true, 1, 5, now.get()), now.get(), null)));
			try (Stream<Path> s = Files.list(tmp.resolve("accounts").resolve("1")))
			{
				for (Path f : (Iterable<Path>) s.filter(x -> x.getFileName().toString().startsWith("inbox-"))::iterator)
				{
					Files.copy(f, to.resolve(f.getFileName()));
				}
			}
		}
	}

	@Test
	public void aFollowerCleansNothing() throws Exception
	{
		String name = seed(717, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.cleanUpNow().join();
		Client follower = client();
		Path failed = root.resolve("accounts").resolve(A + ".failed-" + (now.get() - 60 * DAY));
		Files.createDirectories(failed);
		follower.rt.cleanUpNow().join();
		assertTrue(Files.exists(failed));
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(failed));
	}
}
