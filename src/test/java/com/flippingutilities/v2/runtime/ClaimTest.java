package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.V1Baseline;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.DirFaults;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * An account renamed since 1.x saved its file: nobody logs in under that name again, so the file waits. {@link V2Runtime#claim} gives it
 * to the account, whatever that has already. What fails on the way is in {@link ClaimStepsTest}.
 */
public class ClaimTest extends ClaimFixture
{
	/** Nobody is logged in, and nothing of the account is here: only its id is known. */
	@Test
	public void anAccountThatNeverLoggedInHere() throws Exception
	{
		Path f = file(9001);
		expected();
		byte[] was = Files.readAllBytes(f);
		Client w = waiting();
		Claims.Claimable c = w.rt.claimable().get(0);
		assertEquals(old + ".json", c.getFile());
		assertEquals(old, c.getDisplayName());
		assertNotNull(c.getFirstYear());
		assertNotNull(c.getAllTimeProfit());

		w.rt.claim(old + ".json", A, NEW).join();
		assertEquals(fromFile, filled(w.rt, A));
		assertEquals(Collections.emptyList(), offered(w));
		assertFalse("named after the account", Files.exists(f));
		assertArrayEquals(was, Files.readAllBytes(root.resolve(NEW + ".json")));
		assertEquals(old + ".json", w.rt.takenOver(A).join().getFile());
		assertEquals(MigrationStatus.State.MIGRATED, w.rt.statusOf(A).getState());
		assertStays("claimed", w, fromFile);
		// a login goes on with it
		trade2(w, "since", NEW);
		assertEquals(plus(fromFile, "since"), filled(w.rt, A));
		assertOriginalKept(was);
	}

	/** The account traded in 2.0 under its new name. */
	@Test
	public void anAccountWithoutA1xFile() throws Exception
	{
		Path f = file(9002);
		expected();
		byte[] was = Files.readAllBytes(f);
		Client w = waiting();
		trade2(w, "before", NEW);
		w.rt.claim(old + ".json", A).join();
		assertStays("claimed", w, plus(fromFile, "before"));
		assertFalse(Files.exists(f));
		trade2(w, "since", NEW);
		// a 1.x client goes on under the new name
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(NEW);
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		w.rt.checkV1Soon();
		settle();
		Map<String, Long> all = filled(w.rt, A);
		assertEquals(fromFile.size() + 3, all.size());
		assertOriginalKept(was); // 1.x saved over the file itself
		// it goes with the account, and comes back with it
		w.rt.confirm(A).join();
		String key = w.rt.deleteAccount(A, true).join();
		assertEquals(Collections.emptyList(), copies());
		w.rt.bringBack(key).join();
		settle();
		assertOriginalKept(was);
		assertEquals(all, filled(w.rt, A));
	}

	/** After the rename 1.x started a file of its own, nearly empty. */
	@Test
	public void anAccountWithAFileOfItsOwn() throws Exception
	{
		Path f = file(9003);
		expected();
		byte[] was = Files.readAllBytes(f);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		V1ClientSim.Order o = x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		String in1x = o.uuids.iterator().next();
		Client w = waiting();
		trade2(w, "before", NEW);
		Map<String, Long> own = filled(w.rt, A);
		assertEquals(2, own.size());

		w.rt.claim(old + ".json", A).join();
		Map<String, Long> all = new HashMap<>(fromFile);
		all.putAll(own);
		assertStays("claimed", w, all);
		assertArrayEquals("it stays where it is", was, Files.readAllBytes(f));
		assertEquals("and isn't offered again", Collections.emptyList(), offered(w));
		// 1.x goes on with its own file: nothing it lacks was deleted
		x.login(NEW);
		V1ClientSim.Order more = x.place(1333, true, 6, 9_000, 6, now.addAndGet(60_000));
		x.logout();
		w.rt.checkV1Soon();
		settle();
		all.put(more.uuids.iterator().next(), 6L);
		assertStays("1.x went on", w, all);
		close(w);
		Client next = client();
		assertEquals(all, filled(next.rt, A));
		assertEquals(Collections.emptyList(), offered(next));

		assertTrue(own.containsKey(in1x));
		assertArrayEquals(was, Files.readAllBytes(f));
		assertStays("after a restart", next, all);
		assertOriginalKept(was);
	}

	/** What 1.x made of the two files adds up, after the claim, a restart and each way to calculate the account. Only the user changes the way. */
	@Test
	public void bothFilesBringTheir1xProfit() throws Exception
	{
		long oldAlone;
		UpgradeScenes alone = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
		try
		{
			alone.file("Old name", 400, 4, 10).start();
			alone.login(A, "Old name");
			alone.await(() -> alone.runtime().upgraded(A));
			assertTrue(alone.runtime().rebuild(A, MigrationMode.RECALC, null, null).join());
			oldAlone = profit(alone);
		}
		finally
		{
			alone.close();
		}
		for (MigrationMode picked : new MigrationMode[]{null, MigrationMode.RECALC, MigrationMode.FRESH})
		{
			UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
			try
			{
				// (a large one once: that the ways of counting agree doesn't depend on the size)
				s.file("Novitas", 400, 1, 0).file("Old name", picked == null ? 4_000 : 400, 4, 10).start();
				long old = in1x(s, "Old name");
				long both = in1x(s, "Novitas") + old;
				s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
				s.login(A, "Novitas");
				s.await(() -> s.runtime().upgraded(A));
				assertTrue(picked == null || s.runtime().rebuild(A, picked, null, null).join());
				s.runtime().claim("Old name.json", A).join();
				MigrationMode mode = picked == null ? MigrationMode.HYBRID : picked;
				assertEquals(mode, s.runtime().statusOf(A).getMode());
				// (both files have the same time of their last change: what the own one lacks still wasn't removed from it)
				assertEquals(Collections.emptyList(), s.runtime().notices());
				long recalculated = profit(s);
				// the card about it shows what the old file brought
				MigrationStatus shown = s.runtime().statusOf(A);
				assertEquals(new MigrationStatus.Both(both, recalculated), shown.getBoth());
				assertEquals(old, shown.getV1AllTime());
				assertEquals(mode == MigrationMode.HYBRID ? old : mode == MigrationMode.FRESH ? 0 : oldAlone, shown.getV2AllTime());
				if (mode != MigrationMode.RECALC)
				{
					assertEquals(mode == MigrationMode.HYBRID ? both : 0, recalculated);
					assertTrue(s.runtime().rebuild(A, MigrationMode.RECALC, null, null).join());
					recalculated = profit(s);
				}
				assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
				assertEquals(both, profit(s));
				s.closeFirst();
				s.start();
				s.await(() -> s.runtime().upgraded(A));
				assertEquals(both, profit(s));
				// its own file isn't needed any more
				Files.delete(s.root.resolve("Novitas.json"));
				assertTrue(s.runtime().rebuild(A, MigrationMode.RECALC, null, null).join());
				assertEquals(recalculated, profit(s));
				assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
				assertEquals(both, profit(s));
			}
			finally
			{
				s.close();
			}
		}
	}

	/** The account's own 1.x file was deleted since the upgrade: 2.0 has a copy of it. Without that the claim is refused, and changes nothing. */
	@Test
	public void itsOwnFileIsGone() throws Exception
	{
		for (boolean backup : new boolean[]{true, false})
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
				try
				{
					s.file("Novitas", 400, 1, 0).file("Old name", 400, 4, 10).start();
					long own = in1x(s, "Novitas"), both = own + in1x(s, "Old name");
					s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
					s.login(A, "Novitas");
					s.await(() -> s.runtime().upgraded(A));
					assertTrue(s.runtime().rebuild(A, mode, null, null).join());
					Files.delete(s.root.resolve("Novitas.json"));
					if (!backup)
					{
						com.google.common.io.MoreFiles.deleteRecursively(s.root.resolve("accounts").resolve(".backups"),
							com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					}
					if (!backup && mode == MigrationMode.HYBRID)
					{
						Map<String, Long> was = filled(s.runtime(), A);
						String said = refused(s.runtime().claim("Old name.json", A));
						assertTrue(said, said.startsWith("Novitas.json is gone, and the profit 1.x showed is in it. Put it back into ")
							&& said.contains(s.root.getFileName().toString()));
						assertEquals(own, profit(s));
						assertEquals(was, filled(s.runtime(), A));
						assertTrue(s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old")));
						assertFalse(Files.exists(s.root.resolve("accounts").resolve(".1x")));
						continue;
					}
					s.runtime().claim("Old name.json", A).join();
					assertEquals(mode, s.runtime().statusOf(A).getMode());
					long shown = profit(s);
					assertTrue(mode == MigrationMode.RECALC || shown == both);
					if (!backup)
					{
						String said = refused(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null));
						assertTrue(said, said.startsWith("What 1.x showed for ") && said.contains("\"The 2.0 way\" and \"Start at zero\" still work"));
						assertEquals(shown, profit(s));
					}
					if (backup)
					{
						assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
						assertEquals(both, profit(s));
					}
					assertTrue(s.runtime().rebuild(A, mode, null, null).join());
					assertEquals(shown, profit(s));
				}
				finally
				{
					s.close();
				}
			}
		}
	}

	/** What happened to the account's own 1.x file between its upgrade and the claim. */
	private enum Lacks
	{
		/** 1.x started the file anew: only trades from after the upgrade are in it. */
		ALL,
		/** Offers were removed in 1.x, and 2.0 still asks about them. */
		A_SALE,
		/** 2.0 was told to keep them. */
		A_SALE_THAT_WAS_KEPT,
		/** 2.0 was told to remove them too: nothing is missing. */
		A_REMOVED_SALE,
		/** One was removed in both, 2.0 still asks about another one. */
		A_SALE_AND_A_REMOVED_ONE,
	}

	/**
	 * The account's own 1.x file is there, but trades that 2.0 has from it are not in it any more. What 1.x made of them is counted from
	 * the copy 2.0 has, and what 1.x added since stays too. Without such a copy the claim is refused, and changes nothing.
	 */
	@Test
	public void itsOwnFileLacksTrades() throws Exception
	{
		for (Lacks how : Lacks.values())
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
			{
				for (boolean copy : new boolean[]{true, false})
				{
					if (mode == MigrationMode.RECALC && how != Lacks.ALL && how != Lacks.A_SALE)
					{
						continue; // (what the player said about the others is read before the ways of counting differ)
					}
					String what = how + ", " + mode + (copy ? "" : ", no copy");
					again();
					long day = 86_400_000L, t = now.get() - 100 * day;
					V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.startEmpty("Old Name");
					x.place(2434, true, 10, 2_000, 10, t - 5 * day);
					x.place(2434, false, 10, 2_400, 10, t - 4 * day);
					Map<String, Long> oldUnits = x.finished().stream().collect(Collectors.toMap(id -> id, id -> 10L));
					x.logout();
					x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.startEmpty(NEW);
					x.place(4151, true, 10, 1_000, 10, t);
					x.place(4151, false, 5, 1_500, 5, t + day);
					x.place(4151, false, 3, 1_600, 3, t + 2 * day);
					x.place(4151, false, 2, 1_700, 2, t + 3 * day);
					x.logout();
					long old = V1Baseline.compute(V1Baseline.load(Filepath.Unchecked.getRooted(root.resolve("Old Name.json")), GSON)).getAllTime();
					Client w = waiting();
					w.rt.onLogin(A, NEW, now.addAndGet(60_000));
					await("open", () -> w.rt.upgraded(A));
					w.rt.onLogout(A);
					settle();
					assertTrue(w.rt.rebuild(A, mode, null, null).join());
					now.addAndGet(day);
					x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					if (how == Lacks.ALL)
					{
						Files.delete(root.resolve(NEW + ".json"));
						x.startEmpty(NEW);
					}
					else
					{
						x.login(NEW);
						List<String> done = x.finished();
						x.delete(done.get(1));
						if (how == Lacks.A_SALE_AND_A_REMOVED_ONE)
						{
							x.logout();
							looksAgain(w);
							w.rt.resolvePendingDeletions(A, true).join();
							x.login(NEW);
							x.delete(done.get(2));
						}
					}
					x.place(561, true, 7, 100, 7, now.addAndGet(60_000));
					x.place(561, false, 7, 150, 7, now.addAndGet(60_000));
					x.logout();
					looksAgain(w);
					if (how == Lacks.A_SALE_THAT_WAS_KEPT || how == Lacks.A_REMOVED_SALE)
					{
						assertEquals(what, 1, w.rt.pendingDeletions(A).join().getTrades().size());
						w.rt.resolvePendingDeletions(A, how == Lacks.A_REMOVED_SALE).join();
					}
					settle();
					if (!copy)
					{
						com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts").resolve(".backups"),
							com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					}
					Map<String, Long> units = filled(w.rt, A);
					long before = profit(w), own = how == Lacks.A_REMOVED_SALE || how == Lacks.A_SALE_AND_A_REMOVED_ONE ? 3_365 : 5_715;
					assertEquals(what, own, before);
					if (!copy && how != Lacks.A_REMOVED_SALE)
					{
						String said = refused(w.rt.claim("Old Name.json", A));
						assertTrue(said, said.startsWith("New Name.json lacks " + (how == Lacks.ALL ? "4 trades" : "1 trade") + " 2.0 has from it"));
						settle();
						assertEquals(what, before, profit(w));
						assertEquals(what, units, filled(w.rt, A));
						assertEquals(what, Collections.singletonList("Old Name.json"), offered(w));
						assertEquals(what, Collections.emptyList(), copies());
						// it says what to do, and that helps
						if (how != Lacks.A_SALE_THAT_WAS_KEPT)
						{
							assertTrue(said, said.contains("First say whether to keep"));
							w.rt.resolvePendingDeletions(A, false).join();
							said = refused(w.rt.claim("Old Name.json", A));
						}
						assertTrue(said, said.contains("Add my 2.0 trades to it"));
						assertEquals(1, w.rt.writeV1Copy(A).join().getWritten());
						v1MayChange(root.resolve(NEW + ".json"));
					}
					int asked = w.rt.pendingDeletions(A).join().getTrades().size();
					w.rt.claim("Old Name.json", A).join();
					settle();
					assertEquals(what, own + old, profit(w));
					// the file is given back: as before, also when the account's own file is looked at again
					w.rt.unclaim(A).join();
					for (int look = 0; look < 2; look++)
					{
						settle();
						assertEquals(what + ", given back", own, profit(w));
						assertEquals(what + ", given back", units, filled(w.rt, A));
						assertEquals(what + ", given back", mode, w.rt.statusOf(A).getMode());
						assertEquals(what + ", given back", asked, w.rt.pendingDeletions(A).join().getTrades().size());
						looksAgain(w);
					}
					w.rt.claim("Old Name.json", A).join();
					settle();
					assertEquals(what + ", again", own + old, profit(w));
					units.putAll(oldUnits);
					for (MigrationMode m : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
					{
						assertTrue(w.rt.rebuild(A, m, null, null).join());
						settle();
						assertEquals(what + ", then " + m, own + old, profit(w));
						assertEquals(what + ", then " + m, units, filled(w.rt, A));
						assertEquals(what, 0, w.rt.pendingDeletions(A).join().getTrades().size());
					}
				}
			}
		}
	}

	/** Its own file is there, but it can't be read: 2.0's copy says what 1.x showed. Without one the claim says which file it is about. */
	@Test
	public void itsOwnFileCantBeRead() throws Exception
	{
		for (String how : new String[]{"null", "damaged", "open in another program"})
		{
			if (how.startsWith("open") && java.io.File.separatorChar != '\\')
			{
				continue; // only Windows refuses to read a file that another program has locked
			}
			for (boolean copy : new boolean[]{true, false})
			{
				String what = how + (copy ? "" : ", no copy");
				UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
				try
				{
					s.file("Novitas", 400, 1, 0).file("Old name", 400, 4, 10).start();
					long own = in1x(s, "Novitas"), both = own + in1x(s, "Old name");
					s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
					s.login(A, "Novitas");
					s.await(() -> s.runtime().upgraded(A));
					assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
					Path file = s.root.resolve("Novitas.json");
					if (!how.startsWith("open"))
					{
						Files.write(file, how.equals("null") ? "null".getBytes() : Arrays.copyOf(Files.readAllBytes(file), 4_000));
						s.v1MayChange(file);
					}
					if (!copy)
					{
						com.google.common.io.MoreFiles.deleteRecursively(s.root.resolve("accounts").resolve(".backups"),
							com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					}
					try (java.nio.channels.FileChannel c = java.nio.channels.FileChannel.open(file, java.nio.file.StandardOpenOption.WRITE);
						java.nio.channels.FileLock l = how.startsWith("open") ? c.lock() : null)
					{
						if (!copy)
						{
							String said = refused(s.runtime().claim("Old name.json", A));
							assertTrue(what + ": " + said, said.startsWith(l != null ? "Novitas.json couldn't be copied, so nothing changed. "
								: "Novitas.json is damaged, and the profit 1.x showed is in it. Put a good copy of it back into "));
							assertEquals(what, own, profit(s));
							assertTrue(what, s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old")));
							continue;
						}
						s.runtime().claim("Old name.json", A).join();
						assertEquals(what, both, profit(s));
					}
					assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
					assertEquals(what, both, profit(s));
				}
				finally
				{
					s.close();
				}
			}
		}
	}

	/**
	 * What a claim kept of the account's own file is lost later. The file itself, or 2.0's copy of it from the upgrade, says the same.
	 * Without either only the 2.0 way is left, and the sidebar says so.
	 */
	@Test
	public void theCopyOfItsOwnFileIsLostLater() throws Exception
	{
		for (String how : new String[]{"deleted", "damaged", "deleted, and the file", "all of them"})
		{
			UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
			try
			{
				s.file("Novitas", 400, 1, 0).file("Old name", 400, 4, 10).start();
				long both = in1x(s, "Novitas") + in1x(s, "Old name");
				s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
				s.login(A, "Novitas");
				s.await(() -> s.runtime().upgraded(A));
				assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
				s.runtime().claim("Old name.json", A).join();
				assertEquals(how, both, profit(s));
				assertEquals(Collections.emptyList(), s.runtime().notices());
				assertTrue(s.runtime().rebuild(A, MigrationMode.RECALC, null, null).join());
				long recalculated = profit(s);
				assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
				Path copy;
				try (java.util.stream.Stream<Path> f = Files.list(s.root.resolve("accounts").resolve(".1x")))
				{
					copy = f.filter(p -> p.getFileName().toString().startsWith("own-")).findFirst().get();
				}
				if (how.equals("damaged"))
				{
					Files.write(copy, Arrays.copyOf(Files.readAllBytes(copy), 200));
				}
				else
				{
					Files.delete(copy);
				}
				if (how.endsWith("the file") || how.equals("all of them"))
				{
					Files.delete(s.root.resolve("Novitas.json"));
				}
				if (how.equals("all of them"))
				{
					com.google.common.io.MoreFiles.deleteRecursively(s.root.resolve("accounts").resolve(".backups"),
						com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
					String said = refused(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null));
					assertTrue(said, said.startsWith("What 1.x showed for Novitas before it took over Old name isn't known any more"));
					assertEquals(both, profit(s));
					// (asked for in the window, nobody waits for the answer)
					String file = s.runtime().statusOf(A).getV1File();
					s.runtime().review(A).join();
					s.await(() -> s.runtime().statusOf(A).getState() == MigrationStatus.State.REVIEW);
					s.runtime().apply(file, MigrationMode.HYBRID, null);
					s.await(() -> s.runtime().notices().stream().anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.NOT_CALCULATED && said.equals(n.getDetail())));
					assertEquals("another way can be picked", MigrationStatus.State.REVIEW, s.runtime().statusOf(A).getState());
					s.runtime().cancelReview(A).join();
					s.runtime().dismissV1Notice(A).join();
					assertEquals(Collections.emptyList(), s.runtime().notices());
				}
				else
				{
					s.runtime().review(A).join();
					s.await(() -> s.runtime().statusOf(A).getState() == MigrationStatus.State.REVIEW);
					assertEquals(how, both, s.runtime().statusOf(A).getPreview().getV1AllTime());
					s.runtime().cancelReview(A).join();
					for (int i = 0; i < 2; i++)
					{
						assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
						assertEquals(how, both, profit(s));
						Files.deleteIfExists(s.root.resolve("Novitas.json")); // (it has a copy again)
					}
				}
				assertTrue(s.runtime().rebuild(A, MigrationMode.RECALC, null, null).join());
				assertEquals(how, recalculated, profit(s));
			}
			finally
			{
				s.close();
			}
		}
	}

	/**
	 * The claim's copy of the account's own file and 2.0's others are lost, and what has the file's name now isn't it, or says less than was
	 * recorded: nothing is taken from it. What needs nothing of 1.x still works.
	 */
	@Test
	public void aFileThatIsntSurelyItsOwnIsntTaken() throws Exception
	{
		long day = 86_400_000L;
		for (String how : new String[]{"an order with fewer units", "an order open then, with fewer units", "one order less", "another account's, own open",
			"another account's, own deleted", "another account's, own in both", "an older copy with all of it"})
		{
			UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
			try
			{
				long t = now.get() - 100 * day;
				String b1 = order("b1", true, 10, 10, 1_000, t), s1 = order("s1", false, 4, 4, 2_000, t + 1_000_000),
					s2 = how.contains("open then") ? order("s2", false, 4, 6, 2_500, t + 2_000_000) : order("s2", false, 6, 6, 2_500, t + 2_000_000);
				String own = how.endsWith("own open") ? order("n1", true, 3, 9, 1_000, t) : how.endsWith("deleted") || how.endsWith("in both") ? b1
					: b1 + "," + s1 + "," + s2;
				String old = (how.endsWith("in both") ? b1 + "," : "") + order("o1", true, 10, 10, 300, t - 5_000_000) + "," + order("o2", false, 9, 9, 350, t - 4_000_000);
				s.raw("Novitas", fileOf(A, own)).raw("Old name", fileOf(null, old)).start();
				s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
				s.login(A, "Novitas");
				s.await(() -> s.runtime().upgraded(A));
				s.runtime().onLogout(A);
				assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
				if (how.endsWith("deleted"))
				{
					s.runtime().engine().apply(A, com.flippingutilities.v2.model.DecisionRecord.builder().id("d1").account(A).type(com.flippingutilities.v2.model.DecisionType.EDIT)
						.op(com.flippingutilities.v2.model.DecisionOp.DELETE_TRADE).tradeId("b1").madeAt(now.get()).modifiedAt(now.get())
						.origin(com.flippingutilities.v2.model.Origin.USER).build(), 4151).join();
				}
				s.runtime().claim("Old name.json", A).join();
				Map<String, Long> units = filled(s.runtime(), A);
				long profit = profit(s);
				try (java.util.stream.Stream<Path> f = Files.list(s.root.resolve("accounts").resolve(".1x")))
				{
					for (Path p : f.filter(p -> p.getFileName().toString().startsWith("own-")).collect(java.util.stream.Collectors.toList()))
					{
						Files.delete(p);
					}
				}
				com.google.common.io.MoreFiles.deleteRecursively(s.root.resolve("accounts").resolve(".backups"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
				String less = b1 + "," + s1 + "," + order("s2", false, 2, 6, 2_500, t + 1_900_000);
				s.raw("Novitas", how.startsWith("another") ? fileOf("999", order("y1", true, 10, 10, 1_000, t) + "," + order("y2", false, 10, 10, 90_000, t + 1_000_000))
					: fileOf(A, how.equals("one order less") ? b1 + "," + s2 : how.endsWith("fewer units") ? less : own));
				if (how.endsWith("all of it"))
				{
					assertTrue(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null).join());
					assertEquals(how, units, filled(s.runtime(), A));
					assertEquals(how, profit, profit(s));
					continue;
				}
				for (int i = 0; i < 2; i++)
				{
					String said = refused(s.runtime().rebuild(A, MigrationMode.HYBRID, null, null));
					assertTrue(how + ": " + said, said.startsWith("What 1.x showed for Novitas before it took over Old name isn't known any more"));
					assertEquals(how, units, filled(s.runtime(), A));
					assertEquals(how, i == 0 ? profit : 0, profit(s));
					assertTrue(how, s.runtime().rebuild(A, i == 0 ? MigrationMode.FRESH : MigrationMode.RECALC, null, null).join());
					assertEquals(how + ", " + i, units, filled(s.runtime(), A));
				}
			}
			finally
			{
				s.close();
			}
		}
	}

	private static String order(String id, boolean buy, long filled, long total, long price, long t)
	{
		return "{\"uuid\":\"" + id + "\",\"b\":" + buy + ",\"id\":4151,\"cQIT\":" + filled + ",\"tQIT\":" + total + ",\"p\":" + price + ",\"t\":" + t + ",\"s\":1,\"st\":\""
			+ (filled < total ? buy ? "BUYING" : "SELLING" : buy ? "BOUGHT" : "SOLD") + "\",\"tradeStartedAt\":" + (t - 1_000) + "}";
	}

	private static String fileOf(String account, String orders)
	{
		return "{\"trades\":[{\"id\":4151,\"name\":\"Whip\",\"tGL\":70,\"h\":{\"sO\":[" + orders + "]}}],\"lastOffers\":{},\"recipeFlipGroups\":[],\"lastModifiedAt\":1"
			+ (account == null ? "" : ",\"accountId\":\"" + account + "\"") + "}";
	}

	/** The account's own file stopped when 4 of 10 were bought, the one it takes over has the whole order, under the same id. */
	@Test
	public void anOrderTheClaimedFileKnowsMoreOf() throws Exception
	{
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC})
		{
			UpgradeScenes s = new UpgradeScenes(now.get(), java.time.ZoneOffset.UTC);
			try
			{
				long t = now.get() - 100 * 86_400_000L;
				String file = "{'trades':[{'id':4151,'name':'Whip','tGL':70,'h':{'sO':[{'uuid':'x','b':true,'id':4151,'cQIT':%d,'tQIT':10,'p':1000,'t':%d,'s':1,"
					+ "'st':'%s','tradeStartedAt':" + (t - 1_000) + "}]}}],'lastOffers':{},'recipeFlipGroups':[],'lastModifiedAt':%d}";
				s.raw("Novitas", String.format(file, 4, t, "BUYING", t).replace((char) 39, '"'));
				s.raw("Old name", String.format(file, 10, t + 5_000, "BOUGHT", t + 9_000).replace((char) 39, '"')).start();
				s.await(() -> s.runtime().claimable().stream().anyMatch(x -> x.getFile().startsWith("Old") && x.getOrders() != null));
				s.login(A, "Novitas");
				s.await(() -> s.runtime().upgraded(A));
				assertTrue(s.runtime().rebuild(A, mode, null, null).join());
				assertEquals(Collections.singletonMap("x", 4L), filled(s.runtime(), A));
				s.runtime().claim("Old name.json", A).join();
				assertEquals(mode.toString(), Collections.singletonMap("x", 10L), filled(s.runtime(), A));
				assertTrue(s.runtime().rebuild(A, mode, null, null).join());
				assertEquals(mode.toString(), Collections.singletonMap("x", 10L), filled(s.runtime(), A));
			}
			finally
			{
				s.close();
			}
		}
	}

	/** What the player said to have still, at the upgrade, stays after a claim. Of the file it takes over nothing is open: nobody asked. */
	@Test
	public void whatWasStillHeldStays() throws Exception
	{
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.FRESH})
		{
			for (Pool pool : new Pool[]{Pool.FLIP, Pool.MERCH})
			{
				String what = mode + ", " + pool;
				again();
				long day = 86_400_000L, t = now.get() - 100 * day;
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.startEmpty("Old Name");
				// of the same item, and newer than what the account has
				x.place(4151, true, 7, 1_100, 7, t + 5 * day);
				x.place(2434, true, 5, 2_000, 5, t + 6 * day);
				x.logout();
				x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.startEmpty(NEW);
				x.place(4151, true, 8, 900, 8, t);
				x.place(4151, true, 2, 1_000, 2, t + day);
				x.place(4151, false, 6, 1_500, 6, t + 2 * day);
				x.place(561, true, 9, 100, 9, t + 3 * day);
				x.logout();
				Client w = waiting();
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				await("open", () -> w.rt.upgraded(A));
				assertTrue(w.rt.rebuild(A, mode, Collections.singletonMap(4151, new MigrationBuild.CarryIn(4, pool)), null).join());
				settle();
				assertEquals(what, Collections.singletonMap(4151, Collections.singletonMap(pool, 4L)), held(w));
				if (pool == Pool.FLIP)
				{
					long since = profit(w);
					w.rt.observe(A, TradeRecord.builder().id("since").itemId(4151).buy(false).slot(0).offerPrice(2_000L).totalQty(3).filledQty(3).spent(6_000)
						.state(TradeState.COMPLETE).createdAt(now.get() + 1_000).updatedAt(now.addAndGet(60_000)).source("plugin").build(), now.get(), now.get(),
						Quality.LIVE).join();
					settle();
					assertEquals(what, Collections.singletonMap(4151, Collections.singletonMap(pool, 1L)), held(w));
					assertTrue(what, profit(w) > since);
				}
				w.rt.onLogout(A);
				settle();
				Map<Integer, Map<Pool, Long>> held = held(w);
				long profit = profit(w);
				w.rt.claim("Old Name.json", A).join();
				settle();
				assertEquals(what, mode, w.rt.statusOf(A).getMode());
				assertEquals(what, held, held(w));
				assertEquals(what, profit, profit(w));
				// now of the file's too: that answer goes with it, the one about the account's own stock stays
				Map<Integer, Map<Pool, Long>> both = new HashMap<>(held);
				both.put(2434, Collections.singletonMap(pool, 5L));
				assertTrue(w.rt.rebuild(A, mode, Collections.singletonMap(2434, new MigrationBuild.CarryIn(5, pool)), null).join());
				settle();
				assertEquals(what, both, held(w));
				w.rt.unclaim(A).join();
				settle();
				assertEquals(what + ", given back", mode, w.rt.statusOf(A).getMode());
				assertEquals(what + ", given back", held, held(w));
				assertEquals(what + ", given back", profit, profit(w));
				assertTrue(w.rt.rebuild(A, mode, null, null).join());
				settle();
				assertEquals(what + ", rebuilt", held, held(w));
				w.rt.claim("Old Name.json", A).join();
				settle();
				assertEquals(what + ", taken again", held, held(w));
				assertTrue(w.rt.rebuild(A, mode, Collections.singletonMap(2434, new MigrationBuild.CarryIn(5, pool)), null).join());
				settle();
				assertEquals(what + ", taken again and said again", both, held(w));
			}
		}
	}

	private static Map<Integer, Map<Pool, Long>> held(Client w)
	{
		Map<Integer, Map<Pool, Long>> out = new HashMap<>();
		w.rt.snapshot().getPositions().getOrDefault(A, Collections.emptyMap()).forEach((item, p) ->
		{
			if (p.getHeldQty() != 0)
			{
				out.put(item, p.getByPool());
			}
		});
		return out;
	}

	private static long profit(Client w)
	{
		return w.rt.engine().totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal().getProfit();
	}

	private static long in1x(UpgradeScenes s, String name) throws Exception
	{
		return V1Baseline.compute(V1Baseline.load(Filepath.Unchecked.getRooted(s.root.resolve(name + ".json")), GSON)).getAllTime();
	}

	private static long profit(UpgradeScenes s)
	{
		return s.runtime().engine().totals(0, Long.MAX_VALUE, Collections.singleton(A)).join().getTotal().getProfit();
	}

	/** Sync pulled the account's history here first: another PC upgraded the same 1.x file, and traded since. */
	@Test
	public void anAccountPulledFromTheSite() throws Exception
	{
		file(9004);
		expected();
		Client w = waiting();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		w.rt.onLogout(A);
		settle();
		TradeRecord there = trade("other-pc", false, 3, 30_000, now.get());
		w.rt.engine().append(A, Arrays.asList(there, fill(there))).join();
		w.rt.read(() ->
		{
			AccountRuntime a = w.rt.accountRuntime(A);
			a.store.state().section(LedgerSync.SECTION).addProperty(LedgerSync.RECONCILED, true);
			a.store.saveState();
			return null;
		}).join();
		w.rt.claim(old + ".json", A).join();
		Map<String, Long> all = new HashMap<>(fromFile);
		all.put("other-pc", 3L);
		assertStays("claimed", w, all);
		assertFalse("the site's history is pulled again", w.rt.read(() -> w.rt.accountRuntime(A).store.state().section(LedgerSync.SECTION)
			.get(LedgerSync.RECONCILED).getAsBoolean()).join());
	}

	/** Placed in 2.0 after the claim, and gone on in the account's own 1.x file: still one order. */
	@Test
	public void anOrderThatWentOnInItsOwn1xFile() throws Exception
	{
		file(9003);
		expected();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		Client w = waiting();
		trade2(w, "before", NEW);
		Map<String, Long> own = filled(w.rt, A);
		w.rt.claim(old + ".json", A).join();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		long placed = now.addAndGet(60_000);
		w.rt.observe(A, running(40, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		x.login(NEW);
		x.snapshot(x.found(3, 1333, true, 100, 9_000, 40), 30, now.addAndGet(60_000));
		x.logout();
		w.rt.checkV1Soon();
		settle();
		own.put("running", 70L);
		assertStays("in both", w, plus(own, fromFile));
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		w.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		own.put("running", 100L);
		assertStays("and goes on", w, plus(own, fromFile));
	}

	/** An account with a claimed file and one of its own is rebuilt while it plays: the next offer is recorded, and doesn't wait. */
	@Test
	public void rebuiltWhileItPlays() throws Exception
	{
		file(9003);
		expected();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		Client w = waiting();
		trade2(w, "before", NEW);
		w.rt.claim(old + ".json", A).join();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.observe(A, running(100, TradeState.COMPLETE, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
		assertEquals(Long.valueOf(100), filled(w.rt, A).get("running"));
	}

	/**
	 * While a file is claimed, 1.x takes an unfinished offer out of the account's own file, as it does when the next one of the item
	 * comes. That isn't taken for an offer the user removed there.
	 */
	@Test
	public void anOrder1xReplacedMeanwhileIsNotAskedAbout() throws Exception
	{
		file(9003);
		expected();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
		x.logout();
		Client w = waiting();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		long placed = now.addAndGet(60_000);
		w.rt.observe(A, running(40, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		x.login(NEW);
		x.snapshot(x.found(3, 1333, true, 100, 9_000, 40), 0, now.addAndGet(60_000));
		x.logout();
		w.rt.checkV1Soon();
		settle();
		w.rt.claim(old + ".json", A).join();
		settle();
		x.login(NEW);
		x.snapshot(x.found(3, 1333, true, 80, 9_000, 0), 25, now.addAndGet(60_000));
		x.logout();
		w.rt.checkV1Soon();
		settle();
		assertEquals(Collections.emptyList(), w.rt.pendingDeletions(A).join().getTrades());
		Map<String, Long> now2 = filled(w.rt, A);
		assertEquals("the one before counts", Long.valueOf(40), now2.get("running"));
		assertTrue("and the next one: " + now2, now2.containsValue(25L));
	}

	/** The same when that one was over before the history was made again: recalculated, or with another file, or without that one again. */
	@Test
	public void anOrder1xHadOpenIsNotAskedAboutLater() throws Exception
	{
		List<String> asked = new ArrayList<>();
		for (String how : new String[]{"recalculated", "claimed", "claimed and given back"})
		{
			file(9003);
			expected();
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.startEmpty(NEW);
			x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
			x.logout();
			Client w = waiting();
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			await("open", () -> w.rt.upgraded(A));
			long placed = now.addAndGet(60_000);
			w.rt.observe(A, running(40, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			x.login(NEW);
			x.snapshot(x.found(3, 1333, true, 100, 9_000, 40), 0, now.addAndGet(60_000));
			x.logout();
			w.rt.checkV1Soon();
			settle();
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			w.rt.observe(A, running(40, TradeState.CANCELLED, placed), now.addAndGet(60_000), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			if (how.equals("recalculated"))
			{
				assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			}
			else
			{
				w.rt.claim(old + ".json", A).join();
				settle();
				if (!how.equals("claimed"))
				{
					w.rt.unclaim(A).join();
				}
			}
			settle();
			x.login(NEW);
			x.snapshot(x.found(3, 1333, true, 80, 9_000, 0), 25, now.addAndGet(60_000));
			x.logout();
			w.rt.checkV1Soon();
			settle();
			w.rt.pendingDeletions(A).join().getTrades().forEach(t -> asked.add(how + ": " + t));
			Map<String, Long> after = filled(w.rt, A);
			assertEquals(how, Long.valueOf(40), after.get("running"));
			assertTrue(how + ", the next one: " + after, after.containsValue(25L));
			again();
		}
		assertEquals(Collections.emptyList(), asked);
	}

	private static FillRecord fill(TradeRecord t)
	{
		return FillRecord.builder().tradeId(t.getId()).seq(0).itemId(t.getItemId()).buy(t.isBuy()).qty(t.getFilledQty()).spent(t.getSpent())
			.atMin(t.getUpdatedAt()).atMax(t.getUpdatedAt()).quality(Quality.LIVE).build();
	}

	/**
	 * An order whose first units are recorded already, in two parts, and some not yet: the claim, a rebuild and a restart in between
	 * keep each part once, and the next ones follow them.
	 */
	@Test
	public void anOrderRecordedInPartsRunsMeanwhile() throws Exception
	{
		file(9005);
		expected();
		Client w = waiting();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		long placed = now.get();
		w.rt.observe(A, running(10, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		soon();
		w.rt.observe(A, running(25, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		soon();
		assertEquals("two parts", Arrays.asList(10L, 15L), parts(w, "running"));
		w.rt.observe(A, running(40, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.claim(old + ".json", A).join();
		assertEquals("claimed", Arrays.asList(10L, 15L, 15L), parts(w, "running"));
		w.rt.observe(A, running(60, TradeState.ACTIVE, placed), now.addAndGet(60_000), now.get(), Quality.LIVE).join();
		now.addAndGet(20 * 60_000);
		settle();
		assertEquals("goes on", Arrays.asList(10L, 15L, 15L, 20L), parts(w, "running"));
		w.rt.observe(A, running(65, TradeState.ACTIVE, placed), now.addAndGet(60_000), now.get(), Quality.LIVE).join();
		close(w);
		Client again = client();
		await("opened again", () -> again.rt.upgraded(A));
		assertTrue(again.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertEquals("rebuilt", Long.valueOf(65), filled(again.rt, A).get("running"));
		again.rt.onLogin(A, NEW, now.addAndGet(60_000));
		again.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		again.rt.onLogout(A);
		settle();
		assertStays("over", again, plus(fromFile, Collections.singletonMap("running", 100L)));
		assertEquals(Arrays.asList(10L, 15L, 15L, 20L, 5L, 35L), parts(again, "running"));
	}

	private void soon() throws Exception
	{
		now.addAndGet(90_000);
		settle(); // what every two seconds does
	}

	/** An order's fill records, in the order they were made. */
	private static List<Long> parts(Client w, String order)
	{
		Map<Integer, Long> bySeq = new java.util.TreeMap<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals(order))
				{
					FillRecord f = (FillRecord) e.getRecord();
					assertEquals("written once", null, bySeq.put(f.getSeq(), f.getQty()));
				}
			});
			return null;
		}).join();
		return new ArrayList<>(bySeq.values());
	}

	/** An order that ran in 2.0 when the file was claimed goes on, and is whole. */
	@Test
	public void anOrderThatRunsMeanwhile() throws Exception
	{
		file(9005);
		expected();
		Client w = waiting();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		long placed = now.get();
		w.rt.observe(A, running(40, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.claim(old + ".json", A).join();
		now.addAndGet(60_000);
		w.rt.observe(A, running(70, TradeState.ACTIVE, placed), now.get(), now.get(), Quality.LIVE).join();
		now.addAndGet(60_000);
		w.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		assertStays("over", w, plus(fromFile, Collections.singletonMap("running", 100L)));
	}

	/** An offer that was open when 1.x closed, and that 2.0 went on with before it knew of the file: one order, counted once. */
	@Test
	public void anOrderThatWasOpenIn1x() throws Exception
	{
		for (boolean over : new boolean[]{false, true})
		{
			for (int another = 0; another < 2; another++)
			{
				Path f = file(9010);
				expected();
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.login(old);
				V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
				x.logout();
				Client w = waiting();
				w.rt.onLogin(A, NEW, now.addAndGet(3600_000));
				await("open", () -> w.rt.upgraded(A));
				long seen = now.get();
				// 2.0 finds it further along; or an offer that looks the same, but had less then: another one
				long first = another == 0 ? 55 : 10;
				w.rt.observe(A, in(o.slot, first, TradeState.ACTIVE, seen), seen - 1000, seen, Quality.OFFLINE).join();
				w.rt.onLogout(A);
				settle();
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				if (over)
				{
					w.rt.observe(A, in(o.slot, 100, TradeState.COMPLETE, seen), now.get(), now.get(), Quality.LIVE).join();
				}
				w.rt.claim(f.getFileName().toString(), A).join();
				if (!over)
				{
					now.addAndGet(60_000);
					w.rt.observe(A, in(o.slot, 100, TradeState.COMPLETE, seen), now.get(), now.get(), Quality.LIVE).join();
				}
				w.rt.onLogout(A);
				settle();
				String what = (over ? "over" : "running") + (another == 0 ? "" : ", another one");
				long file = fromFile.values().stream().mapToLong(q -> q).sum();
				for (int round = 0; round < 2; round++)
				{
					Map<String, Long> all = filled(w.rt, A);
					assertEquals(what, Long.valueOf(100), all.get("running"));
					assertEquals(what, file + 100 + another * 40, all.values().stream().mapToLong(q -> q).sum());
					assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
					settle();
				}
				again();
			}
		}
	}

	/** After the rename the player copied the old file to the new name, with an offer open. 1.x went on with it in the copy. */
	@Test
	public void theFileWasCopiedToTheNewName() throws Exception
	{
		for (int c = 0; c < 3; c++)
		{
			Path f = file(9011 + c);
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(old);
			V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
			x.logout();
			Path copy = root.resolve(NEW + ".json");
			Files.copy(f, copy);
			v1MayChange(copy);
			V1ClientSim y = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			y.login(NEW);
			V1ClientSim.Order same = new V1ClientSim.Order(NEW, o.slot, 1333, true, 100, 9_000, o.started);
			same.filled = 40;
			y.orders.add(same);
			if (c < 2)
			{
				y.snapshot(same, c == 0 ? 30 : 60, now.addAndGet(600_000)); // on, or to its end
			}
			y.place(561, true, 9, 100, 9, now.addAndGet(60_000));
			y.logout();
			Client w = waiting();
			trade2(w, "before", NEW);
			if (c == 2)
			{
				// it goes on in 2.0 only
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				w.rt.observe(A, in(o.slot, 70, TradeState.ACTIVE, now.get()), now.get() - 1000, now.get(), Quality.OFFLINE).join();
				w.rt.onLogout(A);
				settle();
			}
			Map<String, Long> all = filled(w.rt, A);
			w.rt.claim(old + ".json", A).join();
			assertStays("claimed, case " + c, w, all);
			y.login(NEW);
			V1ClientSim.Order more = y.place(561, true, 3, 100, 3, now.addAndGet(60_000));
			y.logout();
			looksAgain(w);
			all.put(more.uuids.iterator().next(), 3L);
			assertEquals("1.x went on, case " + c, all, filled(w.rt, A));
			close(w);
			assertStays("after a restart, case " + c, client(), all);
			again();
		}
	}

	/**
	 * 1.x gives an offer it first sees at a login the start of the one before it in the slot. Two orders of the same item and size then have
	 * one start, and the player has a copy of the file under the new name: they stay two orders, whichever of them the copy has.
	 */
	@Test
	public void twoOrdersWithOneStart() throws Exception
	{
		for (int first : new int[]{100, 30})
		{
			for (String copied : new String[]{"before the second", "after the second", "after it, 1.x goes on", "after it, 2.0 goes on"})
			{
				String what = first + " units, copied " + copied;
				Path f = file(9012);
				expected();
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.login(old);
				V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 0, now.addAndGet(60_000));
				x.snapshot(o, first, true, now.addAndGet(60_000));
				x.logout();
				Path copy = root.resolve(NEW + ".json");
				if (copied.startsWith("before"))
				{
					Files.copy(f, copy);
				}
				GameSim.Order second = new GameSim.Order(1333, true, 100, 9_000);
				second.filled = 40;
				second.spent = 40 * 9_000;
				now.addAndGet(3_600_000);
				x.login(old);
				assertTrue(x.changed(o.slot, second, now.get(), true));
				x.logout();
				long all = units(fromFile) + first + 40;
				if (!copied.startsWith("before"))
				{
					Files.copy(f, copy);
				}
				v1MayChange(copy);
				if (copied.endsWith("1.x goes on"))
				{
					V1ClientSim y = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					y.login(NEW);
					second.filled = 70;
					second.spent = 70 * 9_000;
					y.changed(o.slot, second, now.addAndGet(600_000), false);
					y.logout();
					all += 30;
				}
				Client w = waiting();
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				await("open", () -> w.rt.upgraded(A));
				if (copied.endsWith("2.0 goes on"))
				{
					w.rt.observe(A, in(o.slot, 80, TradeState.ACTIVE, now.get()), now.get() - 1000, now.get(), Quality.OFFLINE).join();
					all += 40;
				}
				w.rt.onLogout(A);
				settle();
				w.rt.claim(old + ".json", A).join();
				settle();
				assertEquals(what, all, units(filled(w.rt, A)));
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				settle();
				assertEquals(what + ", rebuilt", all, units(filled(w.rt, A)));
				again();
			}
		}
	}

	/**
	 * The file is a copy of the account's own, saved with an order further than 2.0's upgrade had read it: 2.0 knows already which one that
	 * is. Another order of the same item and size, that 2.0 first saw running, came after it in the slot.
	 */
	@Test
	public void theOpenOrderIsKnownAlready() throws Exception
	{
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.startEmpty(NEW);
		V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
		x.place(561, true, 4, 100, 4, now.addAndGet(60_000));
		x.logout();
		Client w = client();
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		awaitUpgraded(w, NEW);
		w.rt.onLogout(A);
		settle();
		x.login(NEW);
		x.snapshot(o, 5, now.addAndGet(600_000));
		x.logout();
		looksAgain(w);
		assertEquals("one order so far", 4 + 45, units(filled(w.rt, A)));
		old = "Old Name";
		Path copy = root.resolve(old + ".json");
		Files.copy(root.resolve(NEW + ".json"), copy);
		v1MayChange(copy);
		w.rt.onLogin(A, NEW, now.addAndGet(600_000));
		w.rt.observe(A, in(0, 50, TradeState.CANCELLED, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		w.rt.onLogin(A, NEW, now.addAndGet(600_000));
		w.rt.observe(A, in(0, 60, TradeState.ACTIVE, now.get()).toBuilder().id("second").build(), now.get() - 1000, now.get(), Quality.OFFLINE).join();
		w.rt.onLogout(A);
		settle();
		Map<String, Long> all = filled(w.rt, A);
		assertEquals("two orders", 4 + 50 + 60, units(all));
		Map<String, String> ids = w.rt.accountRuntime(A).v1.orderIds();
		assertEquals("1.x gave the order a second id", 1, ids.size());
		await("read", () -> w.rt.claimable().stream().anyMatch(c -> c.getOrders() != null));
		w.rt.claim(old + ".json", A).join();
		settle();
		assertEquals("still the same order", ids, w.rt.accountRuntime(A).v1.orderIds());
		assertStays("claimed", w, all);
	}

	/**
	 * The file has only an order that was running when 1.x first saw it: 1.x noted no start. Saved once more, as it was, further or
	 * complete, it stays the account's. A file of somebody who has the name now, with an order that only looks like one of them, is theirs.
	 */
	@Test
	public void anOpenOfferWithoutAStart() throws Exception
	{
		for (boolean ownFile : new boolean[]{false, true})
		{
			for (int more : new int[]{0, 30, 60, -1})
			{
				String what = more + " more" + (ownFile ? ", own file" : "");
				old = "Old Name";
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.startEmpty(old);
				V1ClientSim.Order o = x.found(0, 1333, true, 100, 9_000, 20);
				x.snapshot(o, 20, now.addAndGet(60_000));
				boolean another = more < 0;
				if (another)
				{
					x.snapshot(x.found(1, 561, false, 1_000, 100, 200), 300, now.addAndGet(60_000));
				}
				x.logout();
				if (ownFile)
				{
					ownFile(true);
				}
				Client w = waiting();
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				await("open", () -> w.rt.upgraded(A));
				w.rt.onLogout(A);
				settle();
				w.rt.claim(old + ".json", A).join();
				v1MayChange(root.resolve(NEW + ".json")); // the file got that name, or the account has one of its own
				long had = units(filled(w.rt, A));
				if (another)
				{
					x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.startEmpty(old);
					o = x.found(0, 1333, true, 100, 9_000, 40);
				}
				x.login(old);
				x.view(old);
				if (more != 0)
				{
					x.snapshot(o, Math.max(more, 10), now.addAndGet(600_000));
				}
				x.logout();
				looksAgain(w);
				looksAgain(w);
				if (another)
				{
					assertEquals(what, Collections.singletonList(old + ".json"), offered(w));
				}
				w.rt.onLogin("9832", old, now.addAndGet(60_000));
				await("open", () -> w.rt.upgraded("9832"));
				looksAgain(w);
				w.rt.onLogout("9832");
				settle();
				assertEquals(what, another ? 50 : 0, units(filled(w.rt, "9832")));
				assertEquals(what, had + Math.max(0, more), units(filled(w.rt, A)));
				assertEquals(what, Collections.emptyList(), offered(w));
				again();
			}
		}
	}

	/** The file has open offers only. 1.x saves it once more, further along: it stays the account's, and nobody else gets it. */
	@Test
	public void aFileWithoutAFinishedOffer() throws Exception
	{
		for (boolean ownFile : new boolean[]{false, true})
		{
			old = "Old Name";
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.startEmpty(old);
			V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
			x.logout();
			if (ownFile)
			{
				ownFile(true);
			}
			Client w = waiting();
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			await("open", () -> w.rt.upgraded(A));
			w.rt.observe(A, trade("before", true, 5, 50_000, now.get()).toBuilder().slot(5).build(), now.get(), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			long had = units(filled(w.rt, A));
			w.rt.claim(old + ".json", A).join();
			v1MayChange(root.resolve(NEW + ".json")); // the file got that name, or the account has one of its own
			for (int step = 0; step < 2; step++)
			{
				x.login(old);
				x.snapshot(o, 30, now.addAndGet(600_000));
				x.logout();
				looksAgain(w);
				looksAgain(w);
				assertEquals(Collections.emptyList(), offered(w));
				assertEquals(had + o.filled, units(filled(w.rt, A)));
			}
			w.rt.onLogin("9832", old, now.addAndGet(60_000));
			await("open", () -> w.rt.upgraded("9832"));
			looksAgain(w);
			assertEquals(Collections.emptyMap(), filled(w.rt, "9832"));
			w.rt.onLogout("9832");
			again();
		}
	}

	/** Another account logs in under the file's name while it is claimed. It has a file of its own, or none. */
	@Test
	public void anotherAccountLogsInMeanwhile() throws Exception
	{
		for (boolean itsOwn : new boolean[]{false, true})
		{
			for (boolean ownFile : new boolean[]{false, true})
			{
				Path f = file(9009);
				expected();
				if (ownFile)
				{
					ownFile();
				}
				if (itsOwn)
				{
					V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.startEmpty("Bee");
					x.place(1333, true, 3, 9_000, 3, now.addAndGet(60_000));
					x.logout();
				}
				Client w = waiting();
				w.rt.onLogin("9832", "Bee", now.addAndGet(60_000));
				await("open", () -> w.rt.upgraded("9832"));
				w.rt.onLogout("9832");
				settle();
				trade2(w, "before", NEW);
				Map<String, Long> all = plus(fromFile, filled(w.rt, A)), its = filled(w.rt, "9832");
				boolean[] in = {false};
				try (DirFaults d = DirFaults.refuse((from, to) ->
				{
					if (!in[0] && from.contains(".building") && to.equals(A))
					{
						in[0] = true;
						w.rt.onLogin("9832", old, now.addAndGet(60_000));
						w.rt.tickNow().join();
					}
					return false;
				}))
				{
					w.rt.claim(f.getFileName().toString(), A).join();
				}
				assertTrue(in[0]);
				looksAgain(w);
				w.rt.onLogout("9832");
				assertStays("claimed", w, all);
				assertEquals(its, filled(w.rt, "9832"));
				close(w);
				Client next = client();
				next.rt.onLogin("9832", old, now.addAndGet(60_000));
				looksAgain(next);
				next.rt.onLogout("9832");
				assertStays("after a restart", next, all);
				assertEquals(its, filled(next.rt, "9832"));
				again();
			}
		}
	}

	/** An order that 1.x left open fills again seconds after the login that first shows it: 2.0 has both in one record. */
	@Test
	public void theOrderFillsRightAfterTheLogin() throws Exception
	{
		file(9010);
		expected();
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(old);
		V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
		x.logout();
		Client w = waiting();
		w.rt.onLogin(A, NEW, now.addAndGet(3600_000));
		await("open", () -> w.rt.upgraded(A));
		long seen = now.get();
		w.rt.observe(A, in(o.slot, 55, TradeState.ACTIVE, seen), seen - 1000, seen, Quality.OFFLINE).join();
		long then = now.addAndGet(3_000);
		w.rt.observe(A, in(o.slot, 60, TradeState.ACTIVE, seen).toBuilder().updatedAt(then).build(), then, then, Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		w.rt.claim(old + ".json", A).join();
		assertEquals(units(fromFile) + 60, units(filled(w.rt, A)));
	}

	/**
	 * A 1.x client is still open under the old name when the file is claimed, with an order that 2.0 went on with. It saves the file once
	 * more: with the order as it was, as far as 2.0 has it, or further.
	 */
	@Test
	public void theOld1xClientSavesTheOpenOrderAgain() throws Exception
	{
		for (long further : new long[]{0, 15, 30})
		{
			for (boolean ownFile : new boolean[]{false, true})
			{
				String what = further + " more" + (ownFile ? ", own file" : "");
				file(9010);
				expected();
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.login(old);
				V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
				x.logout();
				if (ownFile)
				{
					ownFile(true);
				}
				Client w = waiting();
				w.rt.onLogin(A, NEW, now.addAndGet(3600_000));
				await("open", () -> w.rt.upgraded(A));
				long seen = now.get();
				w.rt.observe(A, in(o.slot, 55, TradeState.ACTIVE, seen), seen - 1000, seen, Quality.OFFLINE).join();
				w.rt.onLogout(A);
				settle();
				long had = units(filled(w.rt, A)) - 55 + units(fromFile); // (all but this order)
				w.rt.claim(old + ".json", A).join();
				settle();
				assertEquals(what + ", claimed", had + 55, units(filled(w.rt, A)));
				v1MayChange(root.resolve(NEW + ".json"));
				x.login(old);
				if (further > 0)
				{
					x.snapshot(o, (int) further, now.addAndGet(600_000));
				}
				x.place(561, true, 6, 100, 6, now.addAndGet(60_000));
				x.logout();
				looksAgain(w);
				long all = had + 6 + Math.max(55, 40 + further);
				assertEquals(what, all, units(filled(w.rt, A)));
				now.addAndGet(60_000);
				x.view(old);
				x.save();
				looksAgain(w);
				assertEquals(what + ", saved again", all, units(filled(w.rt, A)));
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				settle();
				assertEquals(what + ", rebuilt", all, units(filled(w.rt, A)));
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
				w.rt.observe(A, in(o.slot, 100, TradeState.COMPLETE, seen), now.get(), now.get(), Quality.LIVE).join();
				w.rt.onLogout(A);
				close(w);
				Client next = client();
				await("open", () -> next.rt.upgraded(A));
				settle();
				assertEquals(what + ", over", had + 6 + 100, units(filled(next.rt, A)));
				again();
			}
		}
	}

	private static long units(Map<String, Long> m)
	{
		return m.values().stream().mapToLong(q -> q).sum();
	}

	private TradeRecord in(int slot, long filled, TradeState state, long placed)
	{
		return running(filled, state, placed).toBuilder().slot(slot).build();
	}

	/** Asked right after a start, while the files are read: it waits for that. And the list has the file all the time. */
	@Test
	public void whileTheFileIsRead() throws Exception
	{
		for (boolean known : new boolean[]{false, true})
		{
			Path f = file(9013);
			expected();
			if (known)
			{
				Client w = waiting();
				trade2(w, "before", NEW);
				close(w);
			}
			java.util.concurrent.CompletableFuture<Void> gate = new CompletableFuture<>();
			Client n = clientWith(rt -> rt.holdMigrationForTest(gate));
			n.rt.read(() -> null).join();
			CompletableFuture<Void> claimed = n.rt.claim(f.getFileName().toString(), A, NEW);
			assertEquals(Collections.singletonList(f.getFileName().toString()), offered(n));
			assertFalse(claimed.isDone());
			gate.complete(null);
			claimed.join();
			assertEquals(known ? plus(fromFile, "before") : fromFile, filled(n.rt, A));
			assertEquals(Collections.emptyList(), offered(n));
			again();
		}
	}

	/** Months later the file is kept compressed. */
	@Test
	public void afterTheFileWasCompressed() throws Exception
	{
		file(9011);
		expected();
		Client w = waiting();
		trade2(w, "before", NEW);
		w.rt.confirm(A).join();
		now.addAndGet(V1ArchiveTest.LATER);
		w.rt.claim(old + ".json", A).join();
		// that the account was looked at before says nothing about this file: its time starts when the player confirms it
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(root.resolve(NEW + ".json")));
		now.addAndGet(V1ArchiveTest.LATER);
		w.rt.confirm(A).join();
		w.rt.cleanUpNow().join();
		assertTrue(Files.exists(root.resolve(NEW + ".json")));
		now.addAndGet(V1ArchiveTest.LATER);
		w.rt.cleanUpNow().join();
		assertFalse(Files.exists(root.resolve(NEW + ".json")));
		trade2(w, "since", NEW);
		assertStays("compressed", w, plus(fromFile, "before", "since"));
	}

	/** A restore changes the history, not whose file it is: a backup from before would only have the file imported into it again. */
	@Test
	public void aBackupIsRestored() throws Exception
	{
		for (boolean ownFile : new boolean[]{false, true})
		{
			file(191);
			expected();
			if (ownFile)
			{
				ownFile();
			}
			Client w = waiting();
			trade2(w, "before", NEW);
			Path b = root.resolve("b.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
			w.rt.claim(old + ".json", A).join();
			Map<String, String> read = judged(w);
			assertTrue("the file has some of each: " + read.values(), read.values().stream().anyMatch(x -> x.contains("v1dup"))
				&& read.values().stream().anyMatch(x -> x.contains("v1stuck")));
			Map<String, Long> all = filled(w.rt, A);
			Path since = root.resolve("since.jsonl");
			w.rt.backupTo(A, Filepath.Unchecked.getRooted(since)).join();
			trade2(w, "later", NEW);

			List<String> folders = folders();
			assertTrue(refused(w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b))).contains("is from before the history of " + old));
			V2Runtime.AutomaticBackup own = w.rt.automaticBackups(A).stream().filter(x -> x.getReason().equals("before-claim")).findFirst().get();
			assertTrue(refused(w.rt.restoreFrom(A, own.getFile())).contains("is from before the history of " + old));
			assertEquals("nothing was moved", folders, folders());
			assertEquals(plus(all, "later"), filled(w.rt, A));

			w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(since)).join();
			settle();
			assertEquals("one made since", all, filled(w.rt, A));
			assertEquals(read, judged(w));
			assertEquals(old + ".json", w.rt.takenOver(A).join().getFile());
			assertEquals(Collections.emptyList(), offered(w));
			trade2(w, "s2", NEW);
			assertStays("restored", w, plus(all, "s2"));
			close(w);
			Client next = client();
			assertStays("and started again", next, plus(all, "s2"));
			assertEquals(Collections.emptyList(), offered(next));
			again();
		}
	}

	/** No page undoes a claim: this is how support does it, with RuneLite closed. All it needs is kept as long as the claim stands. */
	@Test
	public void putBackByHand() throws Exception
	{
		for (int c = 0; c < 3; c++)
		{
			boolean ownFile = c == 1, isNew = c == 2;
			Path f = file(9014);
			expected();
			byte[] was = Files.readAllBytes(f);
			if (ownFile)
			{
				ownFile();
			}
			Client w = waiting();
			if (!isNew)
			{
				trade2(w, "before", NEW);
			}
			Map<String, Long> own = isNew ? Collections.emptyMap() : filled(w.rt, A);
			w.rt.claim(old + ".json", A, NEW).join();
			trade2(w, "since", NEW);
			for (int i = 0; i < 5; i++)
			{
				// rebuilds and restores leave backups and folders, and those are cleaned up
				w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
				Path b = root.resolve("b.jsonl");
				w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
				w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
				now.addAndGet(40L * 86_400_000);
				w.rt.cleanUpNow().join();
			}
			w.rt.bringBack(w.rt.deleteAccount(A, false).join()).join();
			w.rt.rebuild(A, MigrationMode.RECALC, null, null).join(); // (leaves a folder, too)
			settle();
			assertEquals(!isNew, w.rt.automaticBackups(A).stream().anyMatch(x -> x.getReason().equals("before-claim")));
			assertOriginalKept(was);
			List<String> before = folders().stream().filter(x -> x.contains(".before-claim-")).collect(Collectors.toList());
			assertEquals(isNew ? 0 : 1, before.size());
			close(w);

			Path accounts = root.resolve("accounts");
			for (String folder : folders())
			{
				if (!before.contains(folder))
				{
					Files.move(accounts.resolve(folder), root.resolve("claimed-" + folder));
				}
			}
			if (!isNew)
			{
				Files.move(accounts.resolve(before.get(0)), accounts.resolve(A));
			}
			Files.deleteIfExists(accounts.resolve(".1x").resolve(A + ".json.gz"));
			if (!Files.exists(f))
			{
				Files.move(root.resolve(NEW + ".json"), f);
			}
			assertArrayEquals(was, Files.readAllBytes(f));
			v1MayChange(f);

			Client next = client();
			settle();
			assertEquals(own, filled(next.rt, A));
			await("waits again", () -> offered(next).contains(old + ".json"));
			if (ownFile)
			{
				assertStays("by hand", next, own);
			}
			// and its real owner logs in under that name after all
			next.rt.onLogin("9832", old, now.addAndGet(60_000));
			await("upgraded", () -> next.rt.upgraded("9832"));
			assertEquals(fromFile, filled(next.rt, "9832"));
			next.rt.onLogout("9832");
			again();
		}
	}

	/** While it is claimed, and when a 1.x client that had it open saves it again: nobody else is offered it, and what is new in it counts. */
	@Test
	public void itIsOfferedToNobodyElse() throws Exception
	{
		for (boolean ownFile : new boolean[]{false, true})
		{
			Path f = file(9009);
			expected();
			if (ownFile)
			{
				ownFile();
			}
			Client w = waiting();
			trade2(w, "before", NEW);
			Map<String, Long> all = plus(fromFile, filled(w.rt, A));
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.view(old);
			boolean[] looked = {false};
			try (DirFaults d = DirFaults.refuse((from, to) ->
			{
				if (!looked[0] && from.contains(".building") && to.equals(A))
				{
					looked[0] = true;
					w.rt.tickNow().join(); // the minute's look for new files
					assertEquals(Collections.emptyList(), offered(w));
				}
				return false;
			}))
			{
				w.rt.claim(f.getFileName().toString(), A).join();
			}
			assertTrue(looked[0]);
			looksAgain(w);
			assertEquals(Collections.emptyList(), offered(w));

			now.addAndGet(3_600_000);
			x.view(old);
			x.save();
			assertTrue(Files.exists(f));
			looksAgain(w);
			assertEquals(Collections.emptyList(), offered(w));
			assertStays("saved again", w, all);
			// the player goes on under the old name in that client
			x.login(old);
			V1ClientSim.Order more = x.place(1333, true, 6, 9_000, 6, now.addAndGet(60_000));
			x.logout();
			looksAgain(w);
			all.put(more.uuids.iterator().next(), 6L);
			assertEquals(all, filled(w.rt, A));
			assertEquals(Collections.emptyList(), offered(w));
			close(w);
			Client next = client();
			looksAgain(next);
			assertStays("after a restart", next, all);
			assertEquals(Collections.emptyList(), offered(next));
			assertTrue(refused(next.rt.claim(old + ".json", "9832", "Another")).contains("no history of " + old));

			// somebody else has the old name now, and starts a file there: it is theirs
			Files.deleteIfExists(f);
			V1ClientSim y = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			y.startEmpty(old);
			y.place(1333, true, 9, 9_000, 9, now.addAndGet(60_000));
			y.logout();
			looksAgain(next);
			await("offered", () -> offered(next).equals(Collections.singletonList(old + ".json")));
			assertEquals(all, filled(next.rt, A));
			next.rt.onLogin("9832", old, now.addAndGet(60_000));
			await("upgraded", () -> next.rt.upgraded("9832"));
			assertEquals(1, filled(next.rt, "9832").size());
			next.rt.onLogout("9832");
			again();
		}
	}

	/** The PC's clock was an hour ahead at the claim. A crash during a later rebuild brings back the history from just before that one. */
	@Test
	public void theClockWasAheadAtTheClaim() throws Exception
	{
		Path f = file(9009);
		expected();
		Client w = waiting();
		trade2(w, "before", NEW);
		now.addAndGet(3_600_000);
		w.rt.claim(f.getFileName().toString(), A).join();
		now.addAndGet(-3_600_000);
		trade2(w, "since", NEW);
		Map<String, Long> all = plus(fromFile, "before", "since");
		Path b = root.resolve("b.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
		w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
		Path[] copy = {null};
		try (DirFaults d = DirFaults.refuse((from, to) ->
		{
			if (copy[0] == null && from.contains(".building") && to.equals(A))
			{
				copy[0] = copyProfile();
			}
			return false;
		}))
		{
			w.rt.rebuild(A, MigrationMode.RECALC, null, null).join();
		}
		assertStays("not cut off", w, all);
		close(w);
		Path here = root;
		root = copy[0];
		Client next = client();
		assertStays("cut off", next, all);
		close(next);
		root = here;
	}

	/** Its own 1.x file was compressed after months, then written back for 1.x: that copy would be read for the claimed file's. */
	@Test
	public void anAccountWhoseFileWasCompressedAndPutBack() throws Exception
	{
		for (boolean loggedIn : new boolean[]{false, true})
		{
			file(9009);
			ownFile();
			Client w = waiting();
			trade2(w, "before", NEW);
			w.rt.confirm(A).join();
			now.addAndGet(V1ArchiveTest.LATER);
			w.rt.cleanUpNow().join();
			assertFalse(Files.exists(root.resolve(NEW + ".json")));
			w.rt.writeV1Copy(A).join();
			settle();
			assertTrue(Files.exists(root.resolve(NEW + ".json")));
			v1MayChange(root.resolve(NEW + ".json"));
			Map<String, Long> own = filled(w.rt, A);
			List<String> copies = copies();
			assertEquals(1, copies.size());
			if (loggedIn)
			{
				w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			}
			assertTrue(refused(w.rt.claim(old + ".json", A)).contains("compressed and written back"));
			assertEquals(copies, copies());
			assertEquals(Collections.singletonList(A), folders());
			assertEquals(Collections.singletonList(old + ".json"), offered(w));
			trade2(w, "since", NEW);
			assertStays("refused", w, plus(own, "since"));
			close(w);
			Client next = client();
			assertStays("and started again", next, plus(own, "since"));
			again();
		}
	}

	/** What was made of each trade: 1.x's duplicates don't count, and an order whose slot held a later one ended. */
	private Map<String, String> judged(Client w) throws Exception
	{
		settle();
		return w.rt.read(() ->
		{
			Map<String, String> out = new java.util.TreeMap<>();
			w.rt.accountRuntime(A).store.loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					out.put(t.getId(), t.getState() + " " + t.isExcluded() + " " + t.getExtra());
				}
			});
			return out;
		}).join();
	}

	private TradeRecord running(long filled, TradeState state, long placed)
	{
		return trade("running", true, 100, 100 * 9_000, now.get()).toBuilder().slot(3).filledQty(filled).spent(filled * 9_000).createdAt(placed)
			.state(state).build();
	}

	@Test
	public void whatIsRefused() throws Exception
	{
		Path f = file(9006);
		expected();
		String linked = seed(9007, 10, "9833");
		Client w = waiting();
		await("upgraded", () -> w.rt.upgraded("9833"));
		assertTrue(refused(w.rt.claim(linked + ".json", A)).contains("belongs to another account"));
		assertTrue(refused(w.rt.claim("nobody.json", A)).contains("no history of nobody here"));
		assertTrue(refused(w.rt.claim("../x.json", A)).contains("no history of"));
		assertTrue(refused(w.rt.claim(old + ".json", "not an id")).contains("no such account"));
		Client other = client();
		trade2(w, "before", NEW);
		settle();
		other.rt.onLogin(A, NEW, now.get());
		other.rt.observe(A, trade("there", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		settle();
		assertTrue(refused(w.rt.claim(old + ".json", A)).contains("in the other RuneLite client first"));
		other.rt.onLogout(A);
		settle();
		close(other);
		// a program holds the folder: nothing changes, and it is offered still
		Map<String, Long> had = filled(w.rt, A);
		try (DirFaults no = DirFaults.refuse((from, to) -> to.contains(".before-claim-")))
		{
			assertEquals(V2Runtime.HELD, refused(w.rt.claim(old + ".json", A)));
		}
		assertEquals(had, filled(w.rt, A));
		assertTrue(Files.exists(f));
		assertEquals(Collections.singletonList(old + ".json"), offered(w));
		w.rt.claim(old + ".json", A).join();
		assertTrue(refused(w.rt.claim(old + ".json", "9834")).contains("no history of"));
		w.rt.deleteAccount("9833", false).join();
		Path g = file(9008);
		w.rt.tickNow().join();
		await("offered", () -> offered(w).contains(g.getFileName().toString()));
		assertTrue(refused(w.rt.claim(g.getFileName().toString(), "9833")).contains("was deleted here"));
		assertTrue(refused(w.rt.claim(g.getFileName().toString(), A)).contains("has a history from before 2.0 already"));
		assertTrue(offered(w).contains(g.getFileName().toString()));
	}
}
