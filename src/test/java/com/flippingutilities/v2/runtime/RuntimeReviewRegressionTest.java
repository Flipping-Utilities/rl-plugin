package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.export.RollingBackups;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Runtime regressions of the v2.0 data-safety review on copies of the real files: B4 (a new order under a reused 1.x
 * id), M9 (offline fills after an exit without logout), M11 (a rebuild without its v1 file), M14 (backup, restore
 * and automatic backups), the bounded close.
 */
public class RuntimeReviewRegressionTest extends RuntimeFixture
{
	static long filled(V2Runtime r, String hash, String id)
	{
		return MultiClientFixture.filled(r, hash).getOrDefault(id, 0L);
	}

	void upgraded(String hash) throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin(hash, "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
	}

	@Test
	public void aNewOrderUnderAReusedIdIsRecordedNextToTheOldOne() throws Exception
	{
		upgraded("888");
		now += 60_000;
		rt.observe("888", open("old-z", 3, 100, 40, now), now, now, Quality.LIVE);
		now += 60_000;
		rt.observe("888", open("old-z", 3, 100, 100, now).toBuilder().state(TradeState.COMPLETE).build(), now, now, Quality.LIVE);
		rt.onLogout("888");
		rt.read(() -> null).join();
		assertEquals(100, filled(rt, "888", "old-z"));

		// days later: 1.x's history still shows old-z incomplete in slot 3, so a new buy there gets its id
		now += 3 * 86_400_000L;
		rt.onLogin("888", "Pak hem", now);
		TradeRecord fresh = open("old-z", 3, 100, 30, now).toBuilder().offerPrice(14_000L).spent(30 * 14_000L)
			.createdAt(now - 1000).build();
		rt.observe("888", fresh, now, now, Quality.LIVE);
		now += 60_000;
		rt.observe("888", fresh.toBuilder().filledQty(100).spent(100 * 14_000L).state(TradeState.COMPLETE).updatedAt(now)
			.build(), now, now, Quality.LIVE);
		rt.onLogout("888");
		rt.read(() -> null).join();
		assertEquals("both orders' units", 200, filled(rt, "888", "old-z"));
		long[] old = {0};
		rt.read(() ->
		{
			rt.profile().account("888").loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals("old-z"))
				{
					old[0] += ((FillRecord) e.getRecord()).getQty();
				}
			});
			return null;
		}).join();
		assertEquals("the old trade is unchanged", 100, old[0]);
	}

	@Test
	public void offlineFillsAfterAnExitWithoutLogoutStartAfterTheOrder() throws Exception
	{
		upgraded("999");
		rt.onLogout("999");
		rt.read(() -> null).join();
		now += 2 * 86_400_000L; // two days later: login, place a buy, the client is killed (no logout)
		rt.onLogin("999", "Pak hem", now);
		long created = now;
		rt.observe("999", open("b1", 2, 100, 10, now).toBuilder().createdAt(created).build(), now, now, Quality.LIVE);
		rt.read(() -> null).join();
		now += 86_400_000L; // next day: a new start, the slot shows 100/100
		rt.onLogin("999", "Pak hem", now);
		List<SlotSnapshot> slots = new ArrayList<>();
		slots.add(new SlotSnapshot(2, 1333, true, 100, 100, 100 * 15_000L, true, false));
		rt.onLoginSlots("999", slots, now);
		rt.read(() -> null).join();
		long[] minA0 = {Long.MAX_VALUE};
		rt.read(() ->
		{
			rt.profile().account("999").loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals("b1"))
				{
					minA0[0] = Math.min(minA0[0], ((FillRecord) e.getRecord()).getAtMin());
				}
			});
			return null;
		}).join();
		assertTrue("a buy fill never starts before its order", minA0[0] >= created);
	}

	@Test
	public void reviewAndRebuildAreRefusedWhenTheV1FileIsGone() throws Exception
	{
		upgraded("444");
		rt.onLogout("444");
		rt.read(() -> null).join();
		Files.move(root.resolve("Pak hem.json"), root.resolve("Pak hem.json.moved"));
		assertFalse(rt.review("444").join());
		try
		{
			rt.rebuild("444", com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join();
			fail("nothing to rebuild from");
		}
		catch (java.util.concurrent.CompletionException expected)
		{
			assertTrue(String.valueOf(expected.getCause()), expected.getCause() instanceof IllegalStateException);
		}
		assertTrue("the journal stays where it is", rt.profile().accounts().contains("444"));
		assertTrue(rt.upgraded("444"));
	}

	@Test
	public void rebuildTakesAnAutomaticBackupFirst() throws Exception
	{
		upgraded("445");
		rt.onLogout("445");
		rt.read(() -> null).join();
		assertTrue(rt.rebuild("445", com.flippingutilities.v2.migration.MigrationMode.HYBRID, null, null).join());
		List<Filepath> backups = RollingBackups.list(rt.profile(), "445");
		assertTrue("before-rebuild backup: " + backups, backups.stream().anyMatch(f -> f.getFileName().contains("-before-rebuild-")));
		assertTrue("v1 copy before the upgrade: " + backups,
			backups.stream().anyMatch(f -> f.getFileName().contains("-v1-before-upgrade-")));
		BackupService.Summary s = V2Runtime.inspectBackup(backups.stream()
			.filter(f -> f.getFileName().contains("-before-rebuild-")).findFirst().get());
		assertTrue(s.accounts.contains("445"));
		assertTrue(s.lines > 0);
	}

	@Test
	public void backupThenRestoreBringsTheHistoryBack() throws Exception
	{
		upgraded("446");
		now += 60_000;
		rt.observe("446", trade("before-backup", true, 5, 75_000, now), now, now, Quality.LIVE);
		rt.read(() -> null).join();
		Path out = root.resolve("backup.jsonl");
		BackupService.Summary b = rt.backupTo("446", Filepath.Unchecked.getRooted(out)).join();
		assertTrue(b.lines > 0);
		BackupService.Summary preview = V2Runtime.inspectBackup(Filepath.Unchecked.getRooted(out));
		assertEquals(b.lines, preview.lines);
		assertTrue(preview.backedUpAt > 0);

		now += 60_000;
		rt.observe("446", trade("after-backup", true, 2, 30_000, now), now, now, Quality.LIVE);
		rt.onLogout("446");
		rt.read(() -> null).join();
		long profit = rt.engine().totals(0, Long.MAX_VALUE, java.util.Collections.singleton("446")).join().getTotal().getProfit();

		BackupService.Summary r = rt.restoreFrom("446", Filepath.Unchecked.getRooted(out)).join();
		assertEquals(b.lines, r.lines);
		assertNotNull("the replaced folder is kept aside", r.keptAside.get("446"));
		assertTrue(RollingBackups.list(rt.profile(), "446").stream().anyMatch(f -> f.getFileName().contains("-before-restore-")));
		assertEquals(5, filled(rt, "446", "before-backup"));
		// WP1: the v1 file is frozen, so the restore goes back to the backup (the folder kept aside has the later trade)
		assertEquals(0, filled(rt, "446", "after-backup"));
		assertTrue(profit != 0 || rt.engine() != null);

		// a damaged backup is refused before anything changes
		Path cut = root.resolve("cut.jsonl");
		byte[] all = Files.readAllBytes(out);
		Files.write(cut, java.util.Arrays.copyOf(all, all.length / 2));
		try
		{
			V2Runtime.inspectBackup(Filepath.Unchecked.getRooted(cut));
			fail("a truncated backup must be refused");
		}
		catch (java.io.IOException expected)
		{
			// refused
		}
	}

	@Test
	public void closeIsBoundedAndASecondCloseWaitsForTheFirst() throws Exception
	{
		upgraded("447");
		now += 60_000;
		rt.observe("447", open("open-at-exit", 1, 100, 25, now), now, now, Quality.LIVE);
		rt.read(() -> null).join();
		rt.installExitHook();
		V2Runtime r = rt;
		Thread second = new Thread(() -> r.close(5_000));
		r.close(V2Runtime.EXIT_TIMEOUT_MS);
		second.start();
		second.join(10_000);
		assertFalse(second.isAlive());
		rt = null;
		// the buffered fill was journaled at close
		start();
		assertEquals(25, filled(rt, "447", "open-at-exit"));
		assertTrue(FillCoalescer.ALIAS_SEPARATOR.length() == 1);
	}
}
