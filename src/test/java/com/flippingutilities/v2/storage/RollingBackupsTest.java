package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.storage.export.BackupService;
import com.flippingutilities.v2.storage.export.RollingBackups;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** Automatic backups (review M14): restorable, out of the account list, the last few per account and reason. */
public class RollingBackupsTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	@Test
	public void keepsTheLastFewAndTheyRestore() throws Exception
	{
		Filepath root = tempRoot("rolling");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			assertTrue(s.tryAcquireLease());
			s.append(Collections.singletonList(trade("a1", 100, true, 1, 100, T0)));
			for (int i = 0; i < RollingBackups.KEEP + 3; i++)
			{
				clock.addAndGet(1000);
				RollingBackups.journal(p, ACC, "before-redo");
			}
			clock.addAndGet(1000);
			RollingBackups.journal(p, ACC, "before-restore");
			assertEquals("taking a backup deletes none", RollingBackups.KEEP + 4, RollingBackups.list(p, ACC).size());
			assertEquals(0, RollingBackups.prune(p, () -> false));
			assertEquals(3, RollingBackups.prune(p, () -> true));
			List<Filepath> all = RollingBackups.list(p, ACC);
			assertEquals("KEEP per reason", RollingBackups.KEEP + 1, all.size());
			assertTrue("newest first", all.get(0).getFileName().contains("-before-restore-"));
			assertEquals("the backups folder is no account", Collections.singletonList(ACC), p.accounts());

			BackupService.Summary sum = BackupService.inspect(() -> RollingBackups.open(all.get(1)));
			assertEquals(Collections.singletonList(ACC), sum.accounts);
			assertEquals("the month header and the trade", 2, sum.lines);
		}
	}

	/** A backup that doesn't read back doesn't count: an older good one stays instead. */
	@Test
	public void aDamagedBackupNeverPushesAGoodOneOut() throws Exception
	{
		Filepath root = tempRoot("rolling-damaged");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account(ACC);
			assertTrue(s.tryAcquireLease());
			s.append(Collections.singletonList(trade("a1", 100, true, 1, 100, T0)));
			List<Filepath> made = new java.util.ArrayList<>();
			for (int i = 0; i < 5; i++)
			{
				clock.addAndGet(1000);
				made.add(RollingBackups.journal(p, ACC, "before-rebuild"));
			}
			for (int i = 2; i < 5; i++)
			{
				byte[] b = AtomicFiles.read(made.get(i));
				made.get(i).write(java.util.Arrays.copyOf(b, b.length - 9));
			}
			assertEquals("the three damaged ones are newer and stay; nothing older than two good ones", 0,
				RollingBackups.prune(p, () -> true));
			assertEquals(5, RollingBackups.list(p, ACC).size());
			clock.addAndGet(1000);
			RollingBackups.journal(p, ACC, "before-rebuild");
			assertEquals("the oldest good one goes", 1, RollingBackups.prune(p, () -> true));
			assertFalse(made.get(0).exists());
			assertTrue(made.get(1).exists());
		}
	}

	@Test
	public void copiesTheV1FileCompressed() throws Exception
	{
		Filepath root = tempRoot("rolling-v1");
		Filepath v1 = root.joinSegment("Some Name.json");
		v1.write("{\"trades\":[]}".getBytes(StandardCharsets.UTF_8));
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			Filepath copy = RollingBackups.v1File(p, ACC, v1, "before-upgrade");
			assertNotNull(copy);
			try (java.io.InputStream in = RollingBackups.open(copy))
			{
				assertEquals("{\"trades\":[]}", new String(in.readAllBytes(), StandardCharsets.UTF_8));
			}
			assertNull(RollingBackups.v1File(p, ACC, root.joinSegment("missing.json"), "before-upgrade"));
		}
	}
}
