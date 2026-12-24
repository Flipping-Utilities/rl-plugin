package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.DirFaults;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * An account renamed since 1.x saved its file: nobody logs in under that name again, so the file waits. {@link V2Runtime#claim} gives it
 * to the account, whatever that has already, and {@link V2Runtime#unclaim} takes it back without losing what was traded since.
 */
public class ClaimTest extends MultiClientFixture
{
	private static final String A = "9831";
	private static final String NEW = "New Name";
	private String old;
	private Map<String, Long> fromFile;

	/** A 1.x file as the release saves it: it doesn't say whose it is. */
	private Path file(long seed) throws Exception
	{
		old = seed(seed, 25, A);
		Path f = root.resolve(old + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		o.remove("accountId");
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
		return f;
	}

	/** What a login under the old name gives. */
	private void expected() throws Exception
	{
		Client w = client();
		w.rt.onLogin(A, old, now.get());
		awaitUpgraded(w, old);
		fromFile = filled(w.rt, A);
		assertTrue(fromFile.size() > 20);
		w.rt.onLogout(A);
		close(w);
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
	}

	private Client waiting() throws Exception
	{
		Client w = client();
		await("read", () -> w.rt.claimable().stream().anyMatch(x -> x.getOrders() != null));
		return w;
	}

	private void trade2(Client w, String id, String name) throws Exception
	{
		w.rt.onLogin(A, name, now.addAndGet(60_000));
		await("open", () -> w.rt.upgraded(A));
		w.rt.observe(A, trade(id, true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
	}

	private static Map<String, Long> plus(Map<String, Long> a, String... ids)
	{
		Map<String, Long> out = new HashMap<>(a);
		Arrays.asList(ids).forEach(id -> out.put(id, 5L));
		return out;
	}

	private static String refused(CompletableFuture<?> f)
	{
		try
		{
			f.join();
		}
		catch (CompletionException e)
		{
			assertTrue(String.valueOf(e.getCause()), e.getCause() instanceof IllegalStateException);
			return e.getCause().getMessage();
		}
		fail("not refused");
		return null;
	}

	private List<String> offered(Client w)
	{
		return w.rt.claimable().stream().map(Claims.Claimable::getFile).collect(Collectors.toList());
	}

	private void assertStays(String what, Client w, Map<String, Long> want) throws Exception
	{
		settle();
		assertEquals(what, want, filled(w.rt, A));
		assertEquals(what, 0, w.rt.pendingDeletions(A).join().getTrades().size());
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(what + ", rebuilt", want, filled(w.rt, A));
	}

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
		assertTrue(c.getNotOf().isEmpty());

		w.rt.claim(old + ".json", A, NEW).join();
		assertEquals(fromFile, filled(w.rt, A));
		assertEquals(Collections.emptyList(), offered(w));
		assertTrue("named after the account", Files.exists(root.resolve(NEW + ".json")) && !Files.exists(f));
		assertEquals(old + ".json", w.rt.claimedFile(A).join());
		assertEquals(MigrationStatus.State.MIGRATED, w.rt.statusOf(A).getState());
		assertStays("claimed", w, fromFile);
		// a login goes on with it
		trade2(w, "since", NEW);
		assertEquals(plus(fromFile, "since"), filled(w.rt, A));

		w.rt.unclaim(A).join();
		settle();
		assertEquals("what was traded since stays", plus(Collections.emptyMap(), "since"), filled(w.rt, A));
		assertArrayEquals(was, Files.readAllBytes(f));
		await("waits again", () -> offered(w).contains(old + ".json"));
		assertEquals(Collections.singleton(A), w.rt.claimable().get(0).getNotOf());
		// its real owner logs in under the old name after all
		close(w);
		Client next = client();
		assertEquals(plus(Collections.emptyMap(), "since"), filled(next.rt, A));
		next.rt.onLogin("9832", old, now.addAndGet(60_000));
		await("upgraded", () -> next.rt.upgraded("9832"));
		assertEquals(fromFile, filled(next.rt, "9832"));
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
		w.rt.unclaim(A).join();
		settle();
		Map<String, Long> left = filled(w.rt, A);
		assertEquals("1.x's own trade is in the file that goes back", plus(Collections.emptyMap(), "before", "since"), left);
		assertTrue(Files.exists(f) && !Arrays.equals(was, Files.readAllBytes(f)));
		await("waits again", () -> offered(w).contains(old + ".json"));
		// and again, by hand
		w.rt.claim(old + ".json", A).join();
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

		next.rt.unclaim(A).join();
		settle();
		own.put(more.uuids.iterator().next(), 6L);
		assertEquals(own, filled(next.rt, A));
		assertTrue(own.containsKey(in1x));
		assertArrayEquals(was, Files.readAllBytes(f));
		await("waits again", () -> offered(next).contains(old + ".json"));
		assertStays("as before", next, own);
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

		// the wrong account, and nothing of the file has left this PC: no trace of it stays, also no deletion the site could take
		w.rt.unclaim(A).join();
		settle();
		assertEquals(Collections.singletonMap("other-pc", 3L), filled(w.rt, A));
		java.util.Set<String> trades = new java.util.HashSet<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					trades.add(((TradeRecord) e.getRecord()).getId());
				}
			});
			return null;
		}).join();
		assertEquals(Collections.singleton("other-pc"), trades);
	}

	/** Placed in 2.0 after the claim, and gone on in the account's own 1.x file: still one order when the claim is undone. */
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
		assertEquals(plus(own, fromFile), filled(w.rt, A));

		w.rt.unclaim(A).join();
		settle();
		w.rt.checkV1Soon();
		settle();
		assertEquals("undone", own, filled(w.rt, A));
		w.rt.onLogin(A, NEW, now.addAndGet(60_000));
		w.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		own.put("running", 100L);
		assertEquals("and goes on", own, filled(w.rt, A));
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
	 * comes. Undone, that isn't taken for an offer the user removed there.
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
		w.rt.unclaim(A).join();
		settle();
		w.rt.checkV1Soon();
		settle();
		assertEquals(Collections.emptyList(), w.rt.pendingDeletions(A).join().getTrades());
		Map<String, Long> now2 = filled(w.rt, A);
		assertEquals("the one before counts", Long.valueOf(40), now2.get("running"));
		assertTrue("and the next one: " + now2, now2.containsValue(25L));
	}

	private static Map<String, Long> plus(Map<String, Long> a, Map<String, Long> b)
	{
		Map<String, Long> all = new HashMap<>(a);
		all.putAll(b);
		return all;
	}

	private static FillRecord fill(TradeRecord t)
	{
		return FillRecord.builder().tradeId(t.getId()).seq(0).itemId(t.getItemId()).buy(t.isBuy()).qty(t.getFilledQty()).spent(t.getSpent())
			.atMin(t.getUpdatedAt()).atMax(t.getUpdatedAt()).quality(Quality.LIVE).build();
	}

	/**
	 * An order whose first units are recorded already, in two parts, and some not yet: the claim, the undo and a restart in between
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
		again.rt.unclaim(A).join();
		assertEquals("undone", Long.valueOf(65), filled(again.rt, A).get("running"));
		again.rt.onLogin(A, NEW, now.addAndGet(60_000));
		again.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		again.rt.onLogout(A);
		settle();
		assertEquals(Collections.singletonMap("running", 100L), filled(again.rt, A));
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

	/** An order that ran in 2.0 when the file was claimed goes on, and is whole after the claim was undone too. */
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
		w.rt.unclaim(A).join();
		now.addAndGet(60_000);
		w.rt.observe(A, running(100, TradeState.COMPLETE, placed), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		assertEquals(Collections.singletonMap("running", 100L), filled(w.rt, A));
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
				w.rt.unclaim(A).join();
				settle();
				assertEquals(what, Collections.singletonMap("running", 100L), filled(w.rt, A));
				close(w);
				again(f);
			}
		}
	}

	private TradeRecord in(int slot, long filled, TradeState state, long placed)
	{
		return running(filled, state, placed).toBuilder().slot(slot).build();
	}

	private void again(Path f) throws Exception
	{
		com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
		Files.deleteIfExists(f);
		Files.deleteIfExists(root.resolve(NEW + ".json"));
		now.addAndGet(60_000);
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
			close(n);
			again(f);
		}
	}

	/** Months later the file is kept compressed: it is written again for whoever it belongs to. */
	@Test
	public void afterTheFileWasCompressed() throws Exception
	{
		Path f = file(9011);
		expected();
		byte[] was = Files.readAllBytes(f);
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
		Map<String, Long> all = plus(fromFile, "before", "since");
		assertEquals(all, filled(w.rt, A));
		List<Path> copies = new ArrayList<>();
		try (DirFaults d = DirFaults.refuse((from, to) ->
		{
			copies.add(copyProfile());
			return false;
		}))
		{
			w.rt.unclaim(A).join();
		}
		settle();
		Map<String, Long> own = plus(Collections.emptyMap(), "before", "since");
		assertEquals(own, filled(w.rt, A));
		assertArrayEquals(was, Files.readAllBytes(f));
		await("waits again", () -> offered(w).contains(old + ".json"));
		close(w);
		assertTrue(copies.size() >= 3);
		Path here = root;
		for (int i = 0; i < copies.size(); i++)
		{
			root = copies.get(i);
			String wrong = afterACrash(old + ".json", own, all);
			com.google.common.io.MoreFiles.deleteRecursively(root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
			root = here;
			assertEquals("stopped before rename " + i, null, wrong);
		}
		v1Seen.clear();
		v1MayChange(f); // written again from its copy
	}

	/** A restore changes the history, not whose file it is. */
	@Test
	public void afterARestore() throws Exception
	{
		Path f = file(191);
		expected();
		byte[] was = Files.readAllBytes(f);
		Client w = waiting();
		trade2(w, "before", NEW);
		Path b = root.resolve("b.jsonl");
		w.rt.backupTo(A, net.runelite.client.util.Filepath.Unchecked.getRooted(b)).join();
		w.rt.claim(old + ".json", A).join();
		Map<String, String> read = judged(w);
		assertTrue("the file has some of each: " + read.values(), read.values().stream().anyMatch(x -> x.contains("v1dup"))
			&& read.values().stream().anyMatch(x -> x.contains("v1stuck")));
		w.rt.restoreFrom(A, net.runelite.client.util.Filepath.Unchecked.getRooted(b)).join();
		assertEquals("imported as the upgrade read it", read, judged(w));
		trade2(w, "since", NEW);
		assertEquals(old + ".json", w.rt.claimedFile(A).join());
		assertEquals(Collections.emptyList(), offered(w));
		w.rt.unclaim(A).join();
		settle();
		assertEquals(plus(Collections.emptyMap(), "before", "since"), filled(w.rt, A));
		assertArrayEquals(was, Files.readAllBytes(f));
		await("waits again", () -> offered(w).contains(old + ".json"));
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
		assertTrue(refused(w.rt.unclaim(A)).contains("took over no history"));
		assertTrue(refused(w.rt.unclaim("9833")).contains("took over no history"));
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
		try (DirFaults no = DirFaults.refuse((from, to) -> to.contains(Claims.BEFORE)))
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

	/** The client dies before each rename of a claim, and of taking it back: afterwards it is done or it isn't, and nothing is missing. */
	@Test
	@Category(SlowTests.class)
	public void aCrashBeforeEachRename() throws Exception
	{
		StringBuilder bad = new StringBuilder();
		for (String how : new String[]{"new", "traded in 2.0", "own file"})
		{
			for (boolean undo : new boolean[]{false, true})
			{
				Path f = file(9009);
				expected();
				if (how.equals("own file"))
				{
					V1ClientSim x = new V1ClientSim("1.x", V1ClientSim.Flavour.RELEASED, root, GSON);
					x.startEmpty(NEW);
					x.place(1333, true, 4, 9_000, 4, now.addAndGet(60_000));
					x.logout();
				}
				Client w = waiting();
				if (!how.equals("new"))
				{
					trade2(w, "before", NEW);
				}
				Map<String, Long> own = how.equals("new") ? new HashMap<>() : filled(w.rt, A);
				Map<String, Long> all = new HashMap<>(fromFile);
				all.putAll(own);
				if (undo)
				{
					w.rt.claim(f.getFileName().toString(), A, NEW).join();
					trade2(w, "since", NEW);
					all.put("since", 5L);
					own.put("since", 5L);
					assertEquals(all, filled(w.rt, A));
				}
				List<Path> copies = new ArrayList<>();
				List<String> at = new ArrayList<>();
				try (DirFaults d = DirFaults.refuse((from, to) ->
				{
					copies.add(copyProfile());
					at.add(from + " -> " + to);
					return false;
				}))
				{
					(undo ? w.rt.unclaim(A) : w.rt.claim(f.getFileName().toString(), A, NEW)).join();
				}
				settle();
				assertEquals(undo ? own : all, filled(w.rt, A));
				copies.add(copyProfile());
				at.add("(done)");
				close(w);
				Path was = root;
				for (int i = 0; i < copies.size(); i++)
				{
					root = copies.get(i);
					v1Seen.clear();
					String wrong = afterACrash(f.getFileName().toString(), own, all);
					if (wrong != null)
					{
						bad.append(how).append(undo ? ", undone" : "").append(", before ").append(at.get(i)).append(": ").append(wrong).append('\n');
					}
					com.google.common.io.MoreFiles.deleteRecursively(root, com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
				}
				root = was;
				v1Seen.clear();
				com.google.common.io.MoreFiles.deleteRecursively(root.resolve("accounts"), com.google.common.io.RecursiveDeleteOption.ALLOW_INSECURE);
				Files.deleteIfExists(f);
				Files.deleteIfExists(root.resolve(NEW + ".json"));
				now.addAndGet(60_000);
			}
		}
		assertEquals("", bad.toString());
	}

	/** Two starts, then the opposite of what is there, and that again. */
	private String afterACrash(String file, Map<String, Long> own, Map<String, Long> all) throws Exception
	{
		now.addAndGet(60_000);
		Client n = client();
		n.rt.read(() -> null).join();
		settle();
		n.rt.cleanUpNow().join();
		close(n);
		now.addAndGet(60_000);
		Client next = client();
		next.rt.read(() -> null).join();
		settle();
		try
		{
			for (int i = 0; i < 3; i++)
			{
				boolean claimed = next.rt.claimedFile(A).join() != null;
				Map<String, Long> want = claimed ? all : own;
				Map<String, Long> got = next.rt.upgraded(A) ? filled(next.rt, A) : new HashMap<>();
				if (!got.equals(want))
				{
					return (claimed ? "claimed, " : "not claimed, ") + got.size() + " of " + want.size() + " trades, round " + i;
				}
				if (claimed)
				{
					next.rt.unclaim(A).join();
					settle();
				}
				else
				{
					long end = System.currentTimeMillis() + 20_000;
					while (!offered(next).contains(file) && System.currentTimeMillis() < end)
					{
						Thread.sleep(20);
					}
					if (!offered(next).contains(file))
					{
						return "not offered, round " + i;
					}
					next.rt.claim(file, A, NEW).join();
					settle();
				}
			}
			return null;
		}
		catch (CompletionException e)
		{
			return String.valueOf(e.getCause());
		}
		finally
		{
			close(next);
		}
	}
}
