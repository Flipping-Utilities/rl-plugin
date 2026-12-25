package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.ledger.DerivedState;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.client.util.Filepath;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

/** The W2 {@code LedgerStore} contract on the journal store. */
public class JournalLedgerStoreTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0);

	private static DerivedState full(long position)
	{
		return DerivedState.builder().engineVersion(7).position(position).savedAt(T0 + 5).engineState("{\"v\":1,\"x\":[1]}")
			.lot(DerivedState.OpenLot.builder().account(ACC).itemId(4151).ref("f:b1:0").from(2).to(9).pool("merch")
				.availableAt(T0 + 1).orderTime(T0 + 2).sourceQty(10).sourceTotal(12345L).tieCreatedAt(T0 + 3)
				.producer("x-9").build())
			.lot(DerivedState.OpenLot.builder().account(ACC).itemId(2).ref("m:m1").from(0).to(1).availableAt(T0)
				.orderTime(T0).sourceQty(1).sourceTotal(null).tieCreatedAt(0).build())
			.total(DerivedState.MonthItemTotals.builder().month("2026-01").account(ACC).itemId(4151).kind("flip")
				.pool("flip").count(3).qty(30).proceeds(3000).tax(60).cost(2500).profit(440).unknownCount(1)
				.missingQty(2).missingProceeds(200).parts(1).across("s1").across("s2").build())
			.build();
	}

	/** Fails when W2 adds a field the store doesn't persist yet (update lots/totals JSON, then these counts). */
	@Test
	public void derivedStateFieldsAreAllPersisted()
	{
		assertEquals(fields(DerivedState.class).toString(), 6, fields(DerivedState.class).size());
		assertEquals(fields(DerivedState.OpenLot.class).toString(), 12, fields(DerivedState.OpenLot.class).size());
		assertEquals(fields(DerivedState.MonthItemTotals.class).toString(), 16,
			fields(DerivedState.MonthItemTotals.class).size());
	}

	private static List<String> fields(Class<?> c)
	{
		List<String> out = new ArrayList<>();
		for (Field f : c.getDeclaredFields())
		{
			if (!Modifier.isStatic(f.getModifiers()))
			{
				out.add(f.getName());
			}
		}
		return out;
	}

	@Test
	public void derivedStateRoundTripsExactlyAndIsRefusedWhenStale() throws Exception
	{
		Filepath root = tempRoot("jls");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			List<StoredRecord> written = s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null,
				trade("a", 4151, true, 1, 10, T0))));
			long pos = written.get(0).getPosition();
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			s.saveDerived(ACC, full(pos));
			assertEquals(Optional.of(full(pos)), s.loadDerived(ACC));
		}
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			assertEquals("survives a restart", full(s.loadDerived(ACC).get().getPosition()), s.loadDerived(ACC).get());
			// lots and totals disagreeing (a crash between the two writes): refused, the engine rebuilds
			Files.write(path(root).resolve("accounts").resolve(ACC).resolve(JournalLedgerStore.LOTS_FILE),
				AtomicFiles.gzip("{\"v\":1,\"engine\":7,\"pos\":1,\"at\":0,\"lots\":[]}".getBytes()));
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			Files.write(path(root).resolve("accounts").resolve(ACC).resolve(JournalLedgerStore.LOTS_FILE),
				AtomicFiles.gzip("{broken".getBytes()));
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			assertEquals(1, p.account(ACC).health().get(StorageHealth.Event.LOTS_UNREADABLE));
			Files.write(path(root).resolve("accounts").resolve(ACC).resolve(JournalLedgerStore.LOTS_FILE),
				"not compressed".getBytes());
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			assertEquals(2, p.account(ACC).health().get(StorageHealth.Event.LOTS_UNREADABLE));
		}
	}

	/** Many dead lines are in a file of their own, the later ones in account.json until there are many again. */
	@Test
	public void manyDeadLinesGoToAFile() throws Exception
	{
		Filepath root = tempRoot("jls-dead");
		Path dir = path(root).resolve("accounts").resolve(ACC);
		java.util.Set<Long> all = new java.util.HashSet<>();
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("a", 4151, true, 1, 10, T0))));
			assertTrue(p.account(ACC).tryAcquireLease());
			for (int part = 0; part < 6; part++)
			{
				List<Long> many = new ArrayList<>();
				for (long i = 0; i < JournalLedgerStore.DEAD_IN_STATE + 1; i++)
				{
					many.add(part * 100_000L + i);
				}
				s.markDead(ACC, many);
				all.addAll(many);
				for (String state : new String[]{"account.json", "account.json.bak"})
				{
					com.google.gson.JsonObject sync = new com.google.gson.Gson().fromJson(new String(Files.readAllBytes(dir.resolve(state))),
						com.google.gson.JsonObject.class).getAsJsonObject("sync");
					assertTrue(state + " after part " + part, sync == null || Files.exists(dir.resolve("dead-" + sync.get("deadFile").getAsInt() + ".json.gz")));
				}
			}
			s.markDead(ACC, Collections.singleton(7_000_000L));
			all.add(7_000_000L);
			assertEquals(all, s.dead(ACC));
			assertTrue("account.json stays small", Files.size(dir.resolve("account.json")) < 2_000);
		}
		int last;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			assertEquals("survives a restart", all, s.dead(ACC));
			last = p.account(ACC).state().section(JournalLedgerStore.SYNC_SECTION).get(JournalLedgerStore.DEAD_FILE).getAsInt();
		}
		Files.write(dir.resolve("dead-" + last + ".json.gz"), "not compressed".getBytes());
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			assertTrue(p.account(ACC).tryAcquireLease());
			com.google.gson.JsonObject sync = p.account(ACC).state().section(JournalLedgerStore.SYNC_SECTION);
			sync.addProperty(JournalLedgerStore.PULL, "whole");
			assertEquals("unreadable: those of account.json", Collections.singleton(7_000_000L), new JournalLedgerStore(p).dead(ACC));
			assertTrue("and the history is compared with the site's again", !sync.has(JournalLedgerStore.PULL)
				&& !sync.get(JournalLedgerStore.RECONCILED).getAsBoolean());
		}
	}

	/** Another PC's lines go to the months they were recorded in: a state saved before them doesn't know them, wherever they are. */
	@Test
	public void derivedStateIsRefusedWhenOlderMonthsGotLines() throws Exception
	{
		Filepath root = tempRoot("jls-older");
		long month = 40L * 24 * 3600 * 1000;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			s.append(ACC, Collections.singletonList(StoredRecord.of(T0 - month, null, trade("old", 2, true, 1, 10, T0 - month))));
			long pos = s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("a", 4151, true, 1, 10, T0))))
				.get(0).getPosition();
			s.saveDerived(ACC, full(pos));
			s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("b", 4151, true, 1, 10, T0))));
			assertTrue("the engine reads on from the position", s.loadDerived(ACC).isPresent());
			long late = s.append(ACC, Collections.singletonList(StoredRecord.of(T0 - month, null,
				trade("late", 2, true, 1, 10, T0 - month)))).get(0).getPosition();
			assertTrue(late < pos);
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			s.saveDerived(ACC, full(pos));
			assertTrue(s.loadDerived(ACC).isPresent());
			s.markDead(ACC, Collections.singleton(late));
			assertEquals("a line of it is gone", Optional.empty(), s.loadDerived(ACC));
			s.saveDerived(ACC, full(pos));
		}
		clock.addAndGet(2 * month);
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			assertTrue("nothing was added since", s.loadDerived(ACC).isPresent());
			s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("c", 4151, true, 1, 10, T0))));
			assertEquals("past the position, in a month the engine reads choices of only", Optional.empty(), s.loadDerived(ACC));
			clock.addAndGet(-2 * month);
		}
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			assertTrue(new JournalLedgerStore(p).loadDerived(ACC).isPresent());
		}
	}

	/** An engine flush doesn't rewrite (and fsync) the index, which changes only on a seal; both its files are compressed. */
	@Test
	public void derivedStateHasItsOwnCompressedFiles() throws Exception
	{
		Filepath root = tempRoot("jls-totals");
		java.nio.file.Path dir = path(root).resolve("accounts").resolve(ACC);
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			long pos = s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("a", 4151, true, 1, 10, T0))))
				.get(0).getPosition();
			assertTrue(p.account(ACC).tryAcquireLease());
			s.saveDerived(ACC, full(pos));
			assertFalse(Files.exists(dir.resolve(AccountStore.INDEX_FILE)));
			for (String f : new String[]{JournalLedgerStore.LOTS_FILE, JournalLedgerStore.TOTALS_FILE})
			{
				assertTrue(new String(AtomicFiles.gunzip(Files.readAllBytes(dir.resolve(f))), "UTF-8").startsWith("{\"v\":1,"));
			}
			// one of the two missing: rebuilt
			Files.delete(dir.resolve(JournalLedgerStore.TOTALS_FILE));
			assertEquals(Optional.empty(), s.loadDerived(ACC));
		}
	}

	private static byte[] edited(byte[] file, String from, String to) throws Exception
	{
		return AtomicFiles.gzip(new String(AtomicFiles.gunzip(file), "UTF-8").replace(from, to).getBytes("UTF-8"));
	}

	@Test
	public void derivedFilesOfANewerFormatAreRebuilt() throws Exception
	{
		Filepath root = tempRoot("jls-newer");
		java.nio.file.Path dir = path(root).resolve("accounts").resolve(ACC);
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			long pos = s.append(ACC, Collections.singletonList(StoredRecord.of(T0, null, trade("a", 4151, true, 1, 10, T0))))
				.get(0).getPosition();
			s.saveDerived(ACC, full(pos));
			assertTrue(s.loadDerived(ACC).isPresent());
			byte[] lots = Files.readAllBytes(dir.resolve(JournalLedgerStore.LOTS_FILE));
			Files.write(dir.resolve(JournalLedgerStore.LOTS_FILE), edited(lots, "\"v\":1", "\"v\":2"));
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			Files.write(dir.resolve(JournalLedgerStore.LOTS_FILE), lots);
			assertTrue(s.loadDerived(ACC).isPresent());
			byte[] totals = Files.readAllBytes(dir.resolve(JournalLedgerStore.TOTALS_FILE));
			Files.write(dir.resolve(JournalLedgerStore.TOTALS_FILE), edited(totals, "\"v\":1", "\"v\":\"x\""));
			assertEquals(Optional.empty(), s.loadDerived(ACC));
			assertEquals("a newer format isn't corruption", 0, p.account(ACC).health().get(StorageHealth.Event.LOTS_UNREADABLE));
			// a missing v is the first format
			Files.write(dir.resolve(JournalLedgerStore.TOTALS_FILE), edited(totals, "\"v\":1,", ""));
			assertTrue(s.loadDerived(ACC).isPresent());
		}
	}

	@Test
	public void derivedStateIsOnlySavedByTheLeaseHolder() throws Exception
	{
		Filepath root = tempRoot("jls");
		try (ProfileStore holder = new ProfileStore(root, options(clock));
			ProfileStore other = new ProfileStore(root, options(clock)))
		{
			assertTrue(holder.account(ACC).tryAcquireLease());
			new JournalLedgerStore(other).saveDerived(ACC, full(1));
			assertEquals(Optional.empty(), new JournalLedgerStore(holder).loadDerived(ACC));
		}
	}

	@Test
	public void hotWindowHasRecentMonthsAndEveryOlderChoice() throws Exception
	{
		Filepath root = tempRoot("jls");
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			JournalLedgerStore s = new JournalLedgerStore(p);
			PolicyRecord pol = PolicyRecord.builder().id("pol-1").account(ACC).itemId(4151).type(PolicyType.MERCH_NEXT)
				.count(5L).since(T0).applyTo(ApplyTo.FUTURE).modifiedAt(T0).build();
			s.append(ACC, Arrays.asList(StoredRecord.of(T0, null, trade("jan", 4151, true, 1, 10, T0)),
				StoredRecord.of(T0, new int[]{4151}, pol)));
			long mar = T0 + 60 * DAY;
			s.append(ACC, Collections.singletonList(StoredRecord.of(mar, null, trade("mar", 4151, true, 1, 10, mar))));
			List<String> hot = new ArrayList<>();
			s.loadHot(ACC, YearMonth.of(2026, 3), r -> hot.add(r.getRecord().kind() + ":" + id(r)));
			assertEquals(Arrays.asList("pol:pol-1", "t:mar"), hot);
			List<String> item = new ArrayList<>();
			s.loadItem(ACC, 4151, r -> item.add(id(r)));
			assertEquals(Arrays.asList("jan", "pol-1", "mar"), item);
			List<String> jan = new ArrayList<>();
			s.loadMonths(ACC, YearMonth.of(2026, 1), YearMonth.of(2026, 2), r -> jan.add(id(r)));
			assertEquals(Arrays.asList("jan", "pol-1"), jan);
			long[] prev = {-1};
			s.loadAll(ACC, r ->
			{
				assertTrue("position order", r.getPosition() > prev[0]);
				prev[0] = r.getPosition();
			});
			assertEquals(Collections.singletonList(ACC), s.accounts());

			s.appendProfile(Collections.singletonList(StoredRecord.of(T0, null, GroupRecord.builder().id("g").name("G")
				.member(ACC).modifiedAt(T0).build())));
			List<String> groups = new ArrayList<>();
			s.loadProfile(r -> groups.add(id(r)));
			assertEquals(Collections.singletonList("g"), groups);
		}
	}

	private static String id(StoredRecord r)
	{
		if (r.getRecord() instanceof com.flippingutilities.v2.model.TradeRecord)
		{
			return ((com.flippingutilities.v2.model.TradeRecord) r.getRecord()).getId();
		}
		if (r.getRecord() instanceof PolicyRecord)
		{
			return ((PolicyRecord) r.getRecord()).getId();
		}
		if (r.getRecord() instanceof GroupRecord)
		{
			return ((GroupRecord) r.getRecord()).getId();
		}
		return r.getRecord().kind();
	}
}
