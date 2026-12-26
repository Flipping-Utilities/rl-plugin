package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.v1.LeftOutTrades;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import net.runelite.client.util.Filepath;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The wrong account took over a 1.x file: it gives it back, and the right one gets it. (With sync: {@link MultiPcSyncTest}.) */
@Category(SlowTests.class)
public class UnclaimTest extends ClaimFixture
{
	private static final String B = "9832";
	private static final String[] ACCOUNTS = {"new", "traded in 2.0", "own file"};

	private Map<String, Long> own;
	private String figures;
	private long placed;

	/** The account as it is right before the claim. */
	private Client ready(String how, long seed) throws Exception
	{
		file(seed);
		expected();
		if (how.equals("own file"))
		{
			ownFile();
		}
		Client w = waiting();
		if (!how.equals("new"))
		{
			trade2(w, "before", NEW);
		}
		own = how.equals("new") ? new HashMap<>() : filled(w.rt, A);
		figures = how.equals("new") ? null : figures(w, A);
		return w;
	}

	private static String figures(Client w, String hash)
	{
		String v = view(w.rt);
		int from = v.indexOf("== " + hash);
		return v.substring(from, v.indexOf("\n==", from));
	}

	void looksAgain(Client w) throws Exception
	{
		now.addAndGet(120_000);
		w.rt.tickNow().join();
		w.rt.checkV1Soon();
		settle();
	}

	private void assertOffered(String what, Client w) throws Exception
	{
		await(what + ": " + old + " is offered, not " + offered(w), () -> offered(w).equals(Collections.singletonList(old + ".json")));
	}

	@Test
	public void itIsAsBefore() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			for (String since : new String[]{"at once", "traded", "traded, logged in", "started again", "rebuilt", "a week later"})
			{
				String what = how + ", " + since;
				Client w = ready(how, 9009);
				byte[] was = Files.readAllBytes(root.resolve(old + ".json"));
				w.rt.claim(old + ".json", A, NEW).join();
				settle();
				assertEquals(what, plus(fromFile, own), filled(w.rt, A));
				boolean loggedIn = since.endsWith("logged in");
				if (since.startsWith("traded"))
				{
					trade2(w, "since", NEW);
					own = plus(own, "since");
				}
				if (loggedIn)
				{
					w.rt.onLogin(A, NEW, now.addAndGet(60_000));
					settle();
				}
				if (since.equals("started again"))
				{
					close(w);
					w = client();
					w.rt.read(() -> null).join();
				}
				if (since.equals("rebuilt"))
				{
					assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
				}
				if (since.equals("a week later"))
				{
					now.addAndGet(8L * 86_400_000);
					w.rt.cleanUpNow().join();
				}
				settle();
				Claims.Back p = w.rt.unclaimPreview(A).join();
				assertEquals(what, Arrays.asList(old, fromFile.size(), own.size(), 0),
					Arrays.asList(p.getDisplayName(), p.getTrades(), p.getStaying(), p.getChoices()));

				w.rt.unclaim(A).join();
				settle();
				assertEquals(what, own, filled(w.rt, A));
				if (figures != null && !since.startsWith("traded"))
				{
					assertEquals(what, figures, figures(w, A));
				}
				assertNull(what, w.rt.takenOver(A).join());
				assertArrayEquals(what, was, Files.readAllBytes(root.resolve(old + ".json")));
				assertOffered(what, w);
				assertEquals(what, Collections.singleton(A), w.rt.claimable().get(0).getNotOf());
				assertTrue(refused(w.rt.unclaim(A)).contains("took over no history"));

				if (loggedIn)
				{
					w.rt.onLogout(A);
				}
				trade2(w, "after", NEW);
				own = plus(own, "after");
				goesOn(what, w, how);
				again();
			}
		}
	}

	/**
	 * The account's own 1.x file was upgraded one way or the other, on 2.0's own or as the player chose: how, its results and 1.x's total
	 * are what they were, whatever was chosen for both files together.
	 */
	@Test
	public void howItsOwnFileWasUpgraded() throws Exception
	{
		for (MigrationMode chosen : new MigrationMode[]{null, MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			for (MigrationMode since : new MigrationMode[]{null, MigrationMode.RECALC, MigrationMode.HYBRID})
			{
				String what = "own file " + chosen + ", with the other one " + since;
				Files.move(file(9022), root.resolve(NEW + ".json"));
				v1MayChange(root.resolve(NEW + ".json"));
				file(9009);
				Client w = waiting();
				trade2(w, "before", NEW);
				if (chosen != null)
				{
					assertTrue(what, w.rt.rebuild(A, chosen, null, null).join());
					settle();
				}
				own = filled(w.rt, A);
				figures = figures(w, A);
				String upgraded = upgraded(w);
				assertEquals(what, chosen == MigrationMode.HYBRID, upgraded.contains("HYBRID"));
				w.rt.claim(old + ".json", A, NEW).join();
				settle();
				if (since != null)
				{
					assertTrue(what, w.rt.rebuild(A, since, null, null).join());
					settle();
				}
				assertFalse(what, figures.equals(figures(w, A)));
				w.rt.unclaim(A).join();
				settle();
				assertEquals(what, own, filled(w.rt, A));
				assertEquals(what, figures, figures(w, A));
				assertEquals(what, upgraded, upgraded(w));
				close(w);
				w = client();
				w.rt.read(() -> null).join();
				settle();
				assertEquals(what + ", started again", figures, figures(w, A));
				assertEquals(what + ", started again", upgraded, upgraded(w));
				again();
			}
		}
	}

	/** Its own file was deleted, or cut short, before it took the other one over: 2.0's copy of it says what 1.x had shown. */
	@Test
	public void itsOwnFileIsNotWhatItWas() throws Exception
	{
		for (String since : new String[]{"gone", "gone, saved again since", "put back since"})
		{
			for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
			{
				String what = "own file " + since + ", " + mode;
				Files.move(file(9022), root.resolve(NEW + ".json"));
				v1MayChange(root.resolve(NEW + ".json"));
				byte[] ownBytes = Files.readAllBytes(root.resolve(NEW + ".json"));
				file(9009);
				byte[] was = Files.readAllBytes(root.resolve(old + ".json"));
				Client w = waiting();
				trade2(w, "before", NEW);
				assertTrue(what, w.rt.rebuild(A, mode, null, null).join());
				settle();
				own = filled(w.rt, A);
				figures = figures(w, A);
				Files.delete(root.resolve(NEW + ".json"));
				looksAgain(w);
				w.rt.claim(old + ".json", A, NEW).join();
				settle();
				assertTrue(what, filled(w.rt, A).size() > own.size() + 20);
				if (since.startsWith("put back"))
				{
					// (its place is taken when the file it took over got that name)
					Path back = root.resolve(Files.exists(root.resolve(NEW + ".json")) ? "Copy.json" : NEW + ".json");
					Files.write(back, ownBytes);
					v1MayChange(back);
				}
				else if (since.endsWith("since"))
				{
					V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.login(NEW);
					V1ClientSim.Order o = x.place(1333, true, 5, 9_000, 5, now.addAndGet(60_000));
					x.logout();
					looksAgain(w);
					own.put(o.uuids.iterator().next(), 5L);
				}
				w.rt.unclaim(A).join();
				settle();
				looksAgain(w);
				assertEquals(what, own, filled(w.rt, A));
				if (!since.endsWith("again since"))
				{
					assertEquals(what, figures, figures(w, A));
				}
				assertArrayEquals(what, was, Files.readAllBytes(root.resolve(old + ".json")));
				v1MayChange(root.resolve(old + ".json")); // (1.x saved over it: it is written anew)
				assertEquals(what, Collections.emptyList(), copies().stream().filter(c -> c.startsWith("own-")).collect(Collectors.toList()));
				close(w);
				w = client();
				w.rt.read(() -> null).join();
				looksAgain(w);
				assertEquals(what + ", started again", own, filled(w.rt, A));
				again();
			}
		}
	}

	/** Nothing readable said any more what its own file had when it took the other one over: its trades from there stay all the same. */
	@Test
	public void itsOwnFileCannotBeRead() throws Exception
	{
		for (String since : new String[]{"gone", "damaged"})
		{
			Path mine = root.resolve(NEW + ".json");
			Files.move(file(9022), mine);
			v1MayChange(mine);
			file(9009);
			Client w = waiting();
			trade2(w, "before", NEW);
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			settle();
			own = filled(w.rt, A);
			figures = figures(w, A);
			loseCopies();
			if (since.equals("gone"))
			{
				Files.delete(mine);
			}
			else
			{
				Files.write(mine, "{\"trades\":[{".getBytes(StandardCharsets.UTF_8));
				v1MayChange(mine);
			}
			looksAgain(w);
			w.rt.claim(old + ".json", A, NEW).join();
			settle();
			assertTrue(since, filled(w.rt, A).size() > own.size() + 20);
			assertTrue(since, w.rt.unclaimPreview(A).join().getStaying() >= own.size());
			w.rt.unclaim(A).join();
			settle();
			looksAgain(w);
			assertEquals(since, own, filled(w.rt, A));
			assertEquals(since, figures, figures(w, A));
			assertOffered(since, w);
			close(w);
			w = client();
			w.rt.read(() -> null).join();
			looksAgain(w);
			assertEquals(since + ", started again", own, filled(w.rt, A));
			again();
		}
	}

	/**
	 * The file it gave back has all of the account's own trades too, as 1.x copied it to the new name, and lies under that name when the
	 * copy of the own one is lost during the next claim. A rebuild reads it for the own trades only.
	 */
	@Test
	public void theFileGivenBackIsntTakenForItsOwn() throws Exception
	{
		Path f = file(9009), mine = root.resolve(NEW + ".json"), next = root.resolve("Third.json");
		String first = old;
		byte[] was = Files.readAllBytes(f);
		JsonObject some = new JsonParser().parse(new String(was, StandardCharsets.UTF_8)).getAsJsonObject();
		JsonArray items = some.getAsJsonArray("trades");
		while (items.size() > 2)
		{
			items.remove(items.size() - 1);
		}
		some.add("recipeFlipGroups", new JsonArray());
		Files.write(mine, some.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(mine);
		Files.move(file(9022), next);
		v1MayChange(next);
		old = first;
		Files.write(f, was);
		v1MayChange(f);
		Client w = client();
		await("read", () -> w.rt.claimable().stream().filter(x -> x.getOrders() != null).count() == 3);
		trade2(w, "before", NEW);
		assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
		settle();
		own = filled(w.rt, A);
		figures = figures(w, A);
		w.rt.claim(old + ".json", A, NEW).join();
		w.rt.unclaim(A).join();
		settle();
		looksAgain(w);
		assertEquals(own, filled(w.rt, A));
		assertEquals(figures, figures(w, A));
		// what both files have stays its own
		Set<String> leftOut = LeftOutTrades.of(w.rt.accountRuntime(A).store.state(), w.rt.profile().gameRoot());
		assertTrue(leftOut.size() > 20);
		assertTrue(Collections.disjoint(leftOut, own.keySet()));
		w.rt.claim("Third.json", A, NEW).join();
		settle();
		Map<String, Long> both = filled(w.rt, A);
		String shown = figures(w, A);
		assertTrue(both.size() > own.size() + 20);
		loseCopies();
		for (String c : copies())
		{
			if (c.startsWith("own-"))
			{
				Files.delete(root.resolve("accounts").resolve(".1x").resolve(c));
			}
		}
		Files.write(mine, was);
		v1MayChange(mine);
		looksAgain(w);
		assertEquals("read again", both, filled(w.rt, A));
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			settle();
			assertEquals("rebuilt, " + mode, both, filled(w.rt, A));
		}
		assertEquals(shown, figures(w, A));
		w.rt.unclaim(A).join();
		settle();
		assertEquals("given back too", own, filled(w.rt, A));
		assertEquals(figures, figures(w, A));
	}

	/** The heap is full at the last step of a claim, and of the way back: nothing changed, the player reads why, and 2.0 goes on. */
	@Test
	public void memoryRunsOut() throws Exception
	{
		file(9009);
		Client w = waiting();
		trade2(w, "before", NEW);
		own = filled(w.rt, A);
		java.util.concurrent.atomic.AtomicBoolean full = new java.util.concurrent.atomic.AtomicBoolean(true);
		w.rt.beforeRebuildDoneForTest = hash ->
		{
			if (full.get())
			{
				throw new OutOfMemoryError("for the test");
			}
		};
		assertTrue(refused(w.rt.claim(old + ".json", A, NEW)).startsWith("RuneLite ran out of memory. Nothing changed."));
		assertEquals(own, filled(w.rt, A));
		trade2(w, "after", NEW);
		own = plus(own, "after");
		assertEquals(own, filled(w.rt, A));
		await("offered", () -> offered(w).contains(old + ".json"));
		await("not at work any more", () -> w.rt.statuses().get(old + ".json").getState() == com.flippingutilities.v2.migration.MigrationStatus.State.WAITING);
		full.set(false);
		w.rt.claim(old + ".json", A, NEW).join();
		Map<String, Long> all = filled(w.rt, A);
		assertTrue(all.size() > own.size() + 20);
		full.set(true);
		assertTrue(refused(w.rt.unclaim(A)).startsWith("RuneLite ran out of memory. Nothing changed."));
		assertEquals(all, filled(w.rt, A));
		full.set(false);
		w.rt.unclaim(A).join();
		assertEquals(own, filled(w.rt, A));
	}

	/** 2.0's own copies of the account's 1.x file. */
	private void loseCopies() throws Exception
	{
		Path dir = root.resolve("accounts").resolve(".backups");
		if (Files.exists(dir))
		{
			com.google.common.io.MoreFiles.deleteRecursively(dir, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		}
	}

	private static String upgraded(Client w)
	{
		return w.rt.statuses().values().stream().filter(s -> A.equals(s.getAccountHash())).map(s -> s.getV1File() + " " + s.getState() + " " + s.getMode()
			+ ", 1.x " + s.getV1AllTime() + ", 2.0 " + s.getV2AllTime() + ", large " + s.isLarge() + ", auto " + s.isAuto() + ", " + s.getCutover())
			.collect(Collectors.joining("; "));
	}

	/** Played, started again, rebuilt, restored; then the right account gets it, and then this one again. */
	private void goesOn(String what, Client w, String how) throws Exception
	{
		assertEquals(what, own, filled(w.rt, A));
		w.rt.cleanUpNow().join();
		close(w);
		now.addAndGet(60_000);
		Client next = client();
		next.rt.read(() -> null).join();
		looksAgain(next);
		assertEquals(what + ", started again", own, filled(next.rt, A));
		assertOffered(what + ", started again", next);
		assertEquals(what, Collections.singleton(A), next.rt.claimable().get(0).getNotOf());
		if (how.equals("own file"))
		{
			assertStays(what, next, own);
			assertEquals(own, filled(next.rt, A));
		}
		Path b = root.resolve("b.jsonl");
		next.rt.backupTo(A, Filepath.Unchecked.getRooted(b)).join();
		next.rt.restoreFrom(A, Filepath.Unchecked.getRooted(b)).join();
		settle();
		assertEquals(what + ", restored", own, filled(next.rt, A));
		assertOffered(what + ", restored", next);
		// it doesn't get the file by its name either
		next.rt.onLogin(A, old, now.addAndGet(60_000));
		looksAgain(next);
		next.rt.onLogout(A);
		assertEquals(what + ", under the old name", own, filled(next.rt, A));
		next.rt.onLogin(A, NEW, now.addAndGet(60_000));
		next.rt.onLogout(A);

		assertOffered(what, next);
		next.rt.claim(old + ".json", B, "Another").join();
		settle();
		assertEquals(what + ", the right one", fromFile, filled(next.rt, B));
		assertEquals(what, Integer.valueOf(0), next.rt.leftOutOfClaim(B).join());
		assertEquals(what, own, filled(next.rt, A));
		assertEquals(Collections.emptyList(), offered(next));
		next.rt.unclaim(B).join();
		settle();
		assertEquals(what, Collections.emptyMap(), filled(next.rt, B));
		assertOffered(what, next);
		next.rt.claim(old + ".json", A, NEW).join();
		settle();
		Map<String, Long> all = plus(fromFile, own);
		assertStays(what + ", claimed again", next, all);
		close(next);
		Client last = client();
		last.rt.read(() -> null).join();
		looksAgain(last);
		assertStays(what + ", claimed again and started again", last, all);
	}

	/** The account is deleted and brought back, with the file or after it gave it back: the file can be offered again either way. */
	@Test
	public void deletedAndBroughtBack() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			for (boolean undoneFirst : new boolean[]{false, true})
			{
				String what = how + (undoneFirst ? ", given back, then deleted" : ", deleted with the file");
				Client w = ready(how, 9016);
				byte[] was = Files.readAllBytes(root.resolve(old + ".json"));
				w.rt.claim(old + ".json", A, NEW).join();
				settle();
				if (undoneFirst)
				{
					w.rt.unclaim(A).join();
					settle();
				}
				String key = w.rt.deleteAccount(A, false).join();
				looksAgain(w);
				if (undoneFirst)
				{
					assertOffered(what + ", deleted", w);
				}
				else
				{
					assertEquals(what, Collections.emptyList(), offered(w));
				}
				close(w);
				w = client();
				w.rt.read(() -> null).join();
				w.rt.bringBack(key).join();
				looksAgain(w);
				if (!undoneFirst)
				{
					assertEquals(what, plus(fromFile, own), filled(w.rt, A));
					w.rt.unclaim(A).join();
					settle();
				}
				assertArrayEquals(what, was, Files.readAllBytes(root.resolve(old + ".json")));
				assertOffered(what, w);
				goesOn(what, w, how);
				again();
			}
		}
	}

	/** An order of the file that went on in 2.0 is the account's: it stays, and whoever gets the file later doesn't get that one. */
	@Test
	public void anOrderThatWentOn() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			file(9010);
			expected();
			if (how.equals("own file"))
			{
				ownFile();
			}
			V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
			x.login(old);
			V1ClientSim.Order o = x.place(1333, true, 100, 9_000, 40, now.addAndGet(60_000));
			x.logout();
			placed = now.get();
			Client w = waiting();
			if (!how.equals("new"))
			{
				trade2(w, "before", NEW);
			}
			w.rt.claim(old + ".json", A, NEW).join();
			w.rt.onLogin(A, NEW, now.addAndGet(60_000));
			await("open", () -> w.rt.upgraded(A));
			w.rt.observe(A, in(o, 55, TradeState.ACTIVE), placed, now.get(), Quality.OFFLINE).join();
			settle();
			w.rt.unclaim(A).join();
			w.rt.observe(A, in(o, 100, TradeState.COMPLETE), now.addAndGet(60_000), now.get(), Quality.LIVE).join();
			w.rt.onLogout(A);
			settle();
			Map<String, Long> kept = filled(w.rt, A);
			assertEquals(how, 100 + (how.equals("new") ? 0 : 5) + (how.equals("own file") ? 4 : 0), sum(kept));

			w.rt.claim(old + ".json", B, "Another").join();
			settle();
			assertEquals(how, fromFile, filled(w.rt, B));
			assertEquals(how, Integer.valueOf(1), w.rt.leftOutOfClaim(B).join());
			assertTrue(w.rt.rebuild(B, MigrationMode.RECALC, null, null).join());
			settle();
			assertEquals(how + ", rebuilt", fromFile, filled(w.rt, B));
			close(w);
			Client next = client();
			looksAgain(next);
			assertEquals(how, fromFile, filled(next.rt, B));
			assertEquals(how, kept, filled(next.rt, A));
			again();
		}
	}

	/** Units of the file were moved to a third account: they go from there too, and the right account's don't come instead. */
	@Test
	public void unitsAnotherAccountGotFromIt() throws Exception
	{
		String main = "9840";
		file(9010);
		V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
		x.login(old);
		String bought = x.place(7777, true, 10, 500, 10, now.addAndGet(60_000)).uuids.iterator().next();
		x.logout();
		Client w = waiting();
		w.rt.onLogin(main, "Main", now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(main));
		w.rt.observe(main, trade("sold", false, 10, 6_000, now.get()).toBuilder().itemId(7777).build(), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(main);
		settle();
		String before = figures(w, main);
		w.rt.claim(old + ".json", A, NEW).join();
		settle();
		w.rt.engine().apply(A, com.flippingutilities.v2.model.DecisionRecord.builder().id("moved").account(A)
			.type(com.flippingutilities.v2.model.DecisionType.EDIT).op(com.flippingutilities.v2.model.DecisionOp.TRANSFER).ref("f:" + bought + ":0")
			.from(0L).to(10L).toAccount(main).madeAt(now.addAndGet(60_000)).origin(com.flippingutilities.v2.model.Origin.USER).build(), 7777).join();
		settle();
		assertFalse("Main sold them", before.equals(figures(w, main)));
		assertEquals(1, w.rt.unclaimPreview(A).join().getChoices());
		w.rt.unclaim(A).join();
		settle();
		assertEquals(before, figures(w, main));
		w.rt.claim(old + ".json", B, "Another").join();
		settle();
		assertEquals(before, figures(w, main));
		assertTrue(figures(w, B), figures(w, B).contains("pos 7777 10 5000 "));
		close(w);
		Client next = client();
		next.rt.read(() -> null).join();
		settle();
		assertEquals(before, figures(next, main));
		assertTrue(next.rt.rebuild(B, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(before, figures(next, main));
		assertTrue(figures(next, B), figures(next, B).contains("pos 7777 10 5000 "));
	}

	private static long sum(Map<String, Long> trades)
	{
		return trades.values().stream().mapToLong(q -> q).sum();
	}

	private TradeRecord in(V1ClientSim.Order o, long filled, TradeState state)
	{
		return trade("running", true, 100, 100 * 9_000, now.get()).toBuilder().slot(o.slot).filledQty(filled).spent(filled * 9_000)
			.createdAt(placed).state(state).build();
	}

	/** The account that gave the file back has the file's name, or takes it later: that alone doesn't bring the file in again. */
	@Test
	public void itLogsInUnderTheFilesName() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			Client w = ready(how, 9009);
			w.rt.claim(old + ".json", A, NEW).join();
			w.rt.unclaim(A).join();
			settle();
			trade2(w, "renamed", old);
			own = plus(own, "renamed");
			looksAgain(w);
			assertEquals(how, own, filled(w.rt, A));
			close(w);
			w = client();
			looksAgain(w);
			trade2(w, "again", old);
			own = plus(own, "again");
			looksAgain(w);
			assertEquals(how + ", started again", own, filled(w.rt, A));
			w.rt.onLogin(B, old, now.addAndGet(60_000));
			Client open = w;
			await(how + ": the right one logs in", () -> open.rt.upgraded(B));
			looksAgain(w);
			assertEquals(how + ", the right one logs in", fromFile, filled(w.rt, B));
			assertEquals(how + ", the right one logs in", own, filled(w.rt, A));
			w.rt.onLogout(B);
			settle();
			again();
		}
	}

	/** 1.x's file was saved on, deleted or taken by somebody else's meanwhile. */
	@Test
	public void theFileChangedMeanwhile() throws Exception
	{
		for (String how : ACCOUNTS)
		{
			for (String meanwhile : new String[]{"saved on", "gone", "a new holder of the name"})
			{
				String what = how + ", " + meanwhile;
				Client w = ready(how, 9009);
				Path f = root.resolve(old + ".json");
				byte[] was = Files.readAllBytes(f);
				V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
				x.view(old);
				w.rt.claim(old + ".json", A, NEW).join();
				Map<String, Long> file = new HashMap<>(fromFile);
				if (meanwhile.equals("saved on"))
				{
					x.login(old);
					file.put(x.place(1333, true, 6, 9_000, 6, now.addAndGet(60_000)).uuids.iterator().next(), 6L);
					x.logout();
					looksAgain(w);
					assertEquals(what, plus(file, own), filled(w.rt, A));
				}
				else
				{
					Files.deleteIfExists(f);
					looksAgain(w);
				}
				if (meanwhile.startsWith("a new holder"))
				{
					V1ClientSim y = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					y.startEmpty(old);
					y.place(1333, true, 9, 9_000, 9, now.addAndGet(60_000));
					y.logout();
					looksAgain(w);
				}
				w.rt.unclaim(A).join();
				looksAgain(w);
				assertEquals(what, own, filled(w.rt, A));
				trade2(w, "after", NEW);
				own = plus(own, "after");
				List<Claims.Claimable> list = w.rt.claimable();
				String name = list.stream().filter(c -> c.getNotOf().contains(A)).findFirst().get().getFile();
				if (meanwhile.startsWith("a new holder"))
				{
					assertFalse(what, name.equals(old + ".json"));
					assertEquals(what, 2, list.size());
				}
				else
				{
					assertEquals(what, old + ".json", name);
					assertEquals(what, 1, list.size());
				}
				if (!meanwhile.equals("saved on"))
				{
					assertArrayEquals(what, was, Files.readAllBytes(root.resolve(name)));
				}
				close(w);
				Client next = client();
				looksAgain(next);
				assertEquals(what + ", started again", own, filled(next.rt, A));
				await("read", () -> next.rt.claimable().stream().allMatch(c -> c.getOrders() != null));
				next.rt.claim(name, B, "Another").join();
				v1MayChange(root.resolve("Another.json"));
				settle();
				assertEquals(what, file, filled(next.rt, B));
				assertEquals(what, own, filled(next.rt, A));
				again();
			}
		}
	}

	/** Another account here has some of the file's trades: they stay there, count once, and the claim says how many. */
	@Test
	public void anotherAccountHasSomeOfIt() throws Exception
	{
		file(9009);
		expected();
		// 2.0 took the first ones for B: a second copy of the file that ended earlier
		Path f = root.resolve(old + ".json");
		Path half = root.resolve("Another.json");
		com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(new String(Files.readAllBytes(f), "UTF-8")).getAsJsonObject();
		com.google.gson.JsonArray trades = o.getAsJsonArray("trades");
		while (trades.size() > 3)
		{
			trades.remove(trades.size() - 1);
		}
		Files.write(half, o.toString().getBytes("UTF-8"));
		v1MayChange(half);
		Client w = waiting();
		w.rt.onLogin(B, "Another", now.addAndGet(60_000));
		await("upgraded", () -> w.rt.upgraded(B));
		w.rt.onLogout(B);
		settle();
		Map<String, Long> theirs = filled(w.rt, B);
		assertTrue(theirs.size() + " of " + fromFile.size(), theirs.size() > 0 && theirs.size() < fromFile.size());

		w.rt.claim(old + ".json", A, NEW).join();
		settle();
		Map<String, Long> rest = new HashMap<>(fromFile);
		rest.keySet().removeAll(theirs.keySet());
		assertEquals(rest, filled(w.rt, A));
		assertTrue(w.rt.leftOutOfClaim(A).join() >= theirs.size());
		assertStays("left out", w, rest);
		w.rt.unclaim(A).join();
		settle();
		assertEquals(Collections.emptyMap(), filled(w.rt, A));
		assertEquals(theirs, filled(w.rt, B));

		// all of it: nothing to take over
		Files.write(root.resolve("Third.json"), Files.readAllBytes(half));
		v1MayChange(root.resolve("Third.json"));
		looksAgain(w);
		await("offered", () -> offered(w).contains("Third.json"));
		assertTrue(refused(w.rt.claim("Third.json", A, NEW)).startsWith("Another already has every trade of Third. "));
	}

	/** A backup from the time of the claim has the file's trades in it: restored, they would count for two accounts. */
	@Test
	public void backups() throws Exception
	{
		Client w = ready("own file", 9009);
		w.rt.claim(old + ".json", A, NEW).join();
		Path during = root.resolve("during.jsonl");
		w.rt.backupTo(A, Filepath.Unchecked.getRooted(during)).join();
		w.rt.unclaim(A).join();
		settle();
		assertTrue(w.rt.automaticBackups(A).stream().anyMatch(b -> b.getReason().equals("before-unclaim")));
		List<String> folders = folders();
		assertEquals("This backup contains the history of " + old + ", which was taken out of this account. Nothing changed. Add that history"
			+ " again first.", refused(w.rt.restoreFrom(A, Filepath.Unchecked.getRooted(during))));
		assertEquals(folders, folders());
		// one from before the claim is fine again
		V2Runtime.AutomaticBackup before = w.rt.automaticBackups(A).stream().filter(b -> b.getReason().equals("before-claim")).findFirst().get();
		w.rt.restoreFrom(A, before.getFile()).join();
		settle();
		assertEquals(own, filled(w.rt, A));
		assertStays("restored", w, own);
		assertOffered("restored", w);
	}

	@Test
	public void whatIsRefused() throws Exception
	{
		Client w = ready("own file", 9009);
		assertTrue(refused(w.rt.unclaim(A)).contains("took over no history"));
		assertTrue(refused(w.rt.unclaim(B)).contains("isn't open"));
		assertTrue(refused(w.rt.unclaim(null)).contains("isn't open"));
		w.rt.claim(old + ".json", A, NEW).join();
		settle();
		Map<String, Long> all = filled(w.rt, A);
		Client other = client();
		other.rt.onLogin(A, NEW, now.addAndGet(60_000));
		settle();
		assertTrue(refused(w.rt.unclaim(A)).contains("Log out of " + NEW + " in the other RuneLite client first"));
		other.rt.onLogout(A);
		settle();
		// what it needs is gone
		String original = copies().stream().filter(c -> c.startsWith("claimed-")).findFirst().get();
		Path kept = root.resolve("accounts").resolve(".1x").resolve(original), away = root.resolve("away");
		Files.move(kept, away);
		assertTrue(refused(w.rt.unclaim(A)).contains("is gone from this computer"));
		Files.move(away, kept);
		// or damaged: no use to try again
		byte[] whole = Files.readAllBytes(kept);
		for (byte[] damaged : new byte[][]{java.util.Arrays.copyOf(whole, whole.length / 2), new byte[whole.length], new byte[0]})
		{
			Files.write(kept, damaged);
			String said = refused(w.rt.unclaim(A));
			assertTrue(said, said.contains("is damaged") && !said.contains("Try again"));
			assertEquals(said, refused(w.rt.unclaimPreview(A)));
		}
		Files.write(kept, whole);
		// it is calculated again meanwhile
		CompletableFuture<Void> gate = new CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		CompletableFuture<Claims.Back> asked = w.rt.unclaimPreview(A);
		CompletableFuture<Void> undone = w.rt.unclaim(A);
		CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		w.rt.read(() -> null).join();
		gate.complete(null);
		assertTrue(refused(asked).contains("being calculated again right now"));
		assertTrue(refused(undone).contains("being calculated again right now"));
		assertTrue(rebuilt.join());
		settle();
		// (looked at once: the folder from before the calculation is being cleaned up meanwhile)
		assertEquals(Collections.emptyList(), folders().stream().filter(n -> n.contains("unclaim")).collect(Collectors.toList()));
		assertEquals(all, filled(w.rt, A));
		w.rt.unclaim(A).join();
		settle();
		assertEquals(own, filled(w.rt, A));
	}
}
