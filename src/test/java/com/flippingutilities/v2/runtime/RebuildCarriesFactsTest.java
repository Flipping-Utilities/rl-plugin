package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.google.gson.JsonObject;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WP1: {@code V2Runtime.rebuild} (the review's Apply, a failed upgrade's Retry) converts the frozen v1 file again with
 * the original cutover, then carries over what 2.0 recorded since: new trades and their fills, the rest of an order
 * the file has part of (only what the file lacks), and the choices made in 2.0. Rebuilding twice changes nothing more;
 * the sync section is kept, to be reconciled again.
 */
public class RebuildCarriesFactsTest extends MultiClientFixture
{
	static final String A = "9101";

	static long policies(V2Runtime r, String hash)
	{
		long[] n = {0};
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof PolicyRecord && !((PolicyRecord) e.getRecord()).isDeleted())
				{
					n[0]++;
				}
			});
			return null;
		}).join();
		return n[0];
	}

	@Test
	public void aRebuildKeepsWhat2Point0RecordedOnce() throws Exception
	{
		String name = seed(301, 10, A);
		// 1.x saved part of an order before 2.0 started: 2 of 10 bought
		V1ClientSim classic = new V1ClientSim("1.x before 2.0", V1ClientSim.Flavour.CLASSIC, root, GSON);
		classic.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = classic.place(1333, true, 10, 9_000, 2, now.get());
		classic.logout();
		String id = o.uuids.iterator().next();

		Client w = client();
		awaitUpgraded(w, name);
		assertEquals(2, OtherVersionsTest.units(filled(w.rt, A), o));
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		// 2.0 sees the rest of that order, and a new one
		w.rt.observe(A, TradeRecord.builder().id(id).account(null).itemId(1333).buy(true).slot(o.slot).offerPrice(9_000L)
			.totalQty(10).filledQty(10).spent(90_000).state(TradeState.COMPLETE).createdAt(o.started.toEpochMilli())
			.updatedAt(now.get()).source("plugin").build(), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(10_000);
		w.rt.observe(A, trade("new-in-2", false, 7, 70_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		assertEquals("the order's rest joined it", 10, OtherVersionsTest.units(filled(w.rt, A), o));
		// a choice made in 2.0
		w.rt.engine().apply(A, PolicyRecord.builder().id("keep-sell").account(A).type(PolicyType.SELL).addPool(Pool.FLIP)
			.since(0).applyTo(ApplyTo.FUTURE_AND_PAST).modifiedAt(now.get()).build()).join();
		// the account syncs with the site
		w.rt.read(() ->
		{
			AccountRuntime a = w.rt.accountRuntime(A);
			JsonObject s = a.store.state().section(LedgerSync.SECTION);
			s.addProperty("marker", "kept");
			s.addProperty(LedgerSync.PLAYED, true);
			s.addProperty(LedgerSync.RECONCILED, true);
			if (!s.has(LedgerSync.PULL))
			{
				// what was sent, by its place in this journal
				s.addProperty(LedgerSync.PULL, "whole");
				s.add(LedgerSync.PUSHED, new com.google.gson.JsonParser().parse("{\"2026-12\":123}"));
				s.add(LedgerSync.REPAIRS, new com.google.gson.JsonParser().parse("{\"n\":6}"));
				s.add(LedgerSync.REFUSED, new com.google.gson.JsonParser().parse("[5]"));
			}
			a.store.saveState();
			return null;
		}).join();
		String before = view(w.rt);

		for (MigrationMode mode : new MigrationMode[]{MigrationMode.HYBRID, MigrationMode.RECALC, MigrationMode.RECALC})
		{
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			w.rt.read(() -> null).join();
			settle();
			Map<String, Long> f = filled(w.rt, A);
			assertEquals(mode + ": the order once, whole", 10, OtherVersionsTest.units(f, o));
			assertEquals(mode + ": the new trade once", Long.valueOf(7), f.get("new-in-2"));
			assertEquals(mode + ": the choice applied again", 1, policies(w.rt, A));
			JsonObject s = w.rt.read(() -> w.rt.accountRuntime(A).store.state().section(LedgerSync.SECTION).deepCopy()).join();
			assertEquals("kept", s.get("marker").getAsString());
			assertTrue(s.get(LedgerSync.PLAYED).getAsBoolean());
			for (String place : new String[]{LedgerSync.PULL, LedgerSync.PUSHED, LedgerSync.REFUSED, LedgerSync.REPAIRS, "dead"})
			{
				assertFalse(mode + ": the lines are others now: " + s, s.has(place));
			}
			assertFalse("reconciled again before anything goes up", s.get(LedgerSync.RECONCILED).getAsBoolean());
			assertEquals(MigrationStatus.State.CONFIRMED, w.rt.statusOf(A).getState());
			assertEquals(mode, w.rt.statusOf(A).getMode());
		}
		// the same mode again: the same history (transaction ids are minted anew)
		String recalc = withoutTxIds(view(w.rt));
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		w.rt.read(() -> null).join();
		assertEquals(recalc, withoutTxIds(view(w.rt)));
		assertFalse(before.isEmpty());

		// a restart reads the same
		String last = view(w.rt);
		close(w);
		Client again = client();
		settle();
		assertEquals(last, view(again.rt));
	}

	/**
	 * A rebuild is marked finished only once what 2.0 recorded since is carried over: a crash before then finds the
	 * rebuilt folder unfinished, and the next start puts the history aside back (it used to keep the rebuilt folder
	 * without the carried trades).
	 */
	@Test
	public void aRebuildIsUnfinishedUntilItsFactsAreCarriedOver() throws Exception
	{
		String name = seed(302, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, trade("new-in-2", false, 7, 70_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();

		java.util.List<String> seen = new java.util.ArrayList<>();
		w.rt.beforeRebuildDoneForTest = hash ->
		{
			seen.add("unfinished=" + com.flippingutilities.v2.migration.Migrator.unfinished(w.rt.profile(), hash));
			Map<String, Long> f = new java.util.HashMap<>();
			try
			{
				w.rt.profile().account(hash).loadAll(e ->
				{
					if (e.getRecord() instanceof com.flippingutilities.v2.model.FillRecord)
					{
						f.merge(((com.flippingutilities.v2.model.FillRecord) e.getRecord()).getTradeId(),
							((com.flippingutilities.v2.model.FillRecord) e.getRecord()).getQty(), Long::sum);
					}
				});
			}
			catch (java.io.IOException e)
			{
				throw new java.io.UncheckedIOException(e);
			}
			seen.add("carried=" + f.get("new-in-2"));
		};
		assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
		w.rt.beforeRebuildDoneForTest = null;
		assertEquals("[unfinished=true, carried=7]", seen.toString());
		assertFalse("finished afterwards", w.rt.read(() ->
			com.flippingutilities.v2.migration.Migrator.unfinished(w.rt.profile(), A)).join());
		settle();
		assertEquals(Long.valueOf(7), filled(w.rt, A).get("new-in-2"));
	}

	static String withoutTxIds(String view)
	{
		return view.replaceAll("(?m)^ tx \\S+ ", " tx ");
	}

	/** An order placed in 2.0 and finished in 1.x has another id in the 1.x file: one order, after a rebuild too, and again. */
	@Test
	public void anOrderFinishedIn1xIsOneOrderAfterARebuild() throws Exception
	{
		String name = seed(71, 12, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(60_000);
		com.flippingutilities.v2.model.TradeRecord placed = trade("placed-in-2", true, 100, 100 * 9_000, now.get()).toBuilder().slot(3)
			.filledQty(40).spent(40 * 9_000).state(com.flippingutilities.v2.model.TradeState.ACTIVE).build();
		w.rt.observe(A, placed, now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		settle();
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order o = hub.found(3, 1333, true, 100, 9_000, 40);
		hub.snapshot(o, 30, now.addAndGet(60_000));
		hub.logout();
		w.rt.checkV1Soon();
		settle();
		assertEquals(Long.valueOf(70), filled(w.rt, A).get("placed-in-2"));
		java.util.Map<String, Long> before = filled(w.rt, A);
		for (int i = 0; i < 2; i++)
		{
			assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
			settle();
			assertEquals(before, filled(w.rt, A));
		}
		// and 1.x goes on with it: still the same one
		hub.login(name);
		hub.snapshot(o, 30, now.addAndGet(60_000));
		hub.logout();
		w.rt.checkV1Soon();
		settle();
		assertEquals(before.size(), filled(w.rt, A).size());
		assertEquals(Long.valueOf(100), filled(w.rt, A).get("placed-in-2"));
		assertTrue(w.rt.rebuild(A, MigrationMode.HYBRID, null, null).join());
		settle();
		assertEquals(before.size(), filled(w.rt, A).size());
		assertEquals(Long.valueOf(100), filled(w.rt, A).get("placed-in-2"));
	}

	/** What 2.0 recorded was never in the 1.x file: the next 1.x save doesn't "lack" it. */
	@Test
	public void after1xSavesAgainNobodyIsAskedAbout2Point0sTrades() throws Exception
	{
		String name = seed(72, 30, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		for (int i = 0; i < 5; i++)
		{
			now.addAndGet(60_000);
			w.rt.observe(A, trade("made-in-2-" + i, i % 2 == 0, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		}
		w.rt.onLogout(A);
		settle();
		now.addAndGet(45L * 86_400_000); // the rebuild converts in a later month than the one those are filed in
		for (MigrationMode mode : new MigrationMode[]{MigrationMode.RECALC, MigrationMode.HYBRID})
		{
			assertTrue(w.rt.rebuild(A, mode, null, null).join());
			settle();
			V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
			hub.login(name);
			hub.place(1333, true, 7, 9_000, 7, now.addAndGet(60_000));
			hub.logout();
			w.rt.checkV1Soon();
			settle();
			assertEquals(mode + "", java.util.Collections.emptyList(), w.rt.pendingDeletions(A).join().getTrades());
			assertEquals(Long.valueOf(5), filled(w.rt, A).get("made-in-2-0"));
		}
		// one that 1.x does delete is asked about, still
		String gone = v1Offers(root.resolve(name + ".json")).stream().filter(filled(w.rt, A)::containsKey).findFirst().get();
		HeldDeletionsTest.removeFromV1(root.resolve(name + ".json"), java.util.Collections.singleton(gone));
		v1MayChange(root.resolve(name + ".json"));
		w.rt.checkV1Soon();
		settle();
		assertEquals(java.util.Collections.singletonList(gone), w.rt.pendingDeletions(A).join().getTrades().stream()
			.map(com.flippingutilities.v2.model.TradeRecord::getId).collect(java.util.stream.Collectors.toList()));
	}

	/** A crashed client leaves fills it hadn't journaled in the account's folder, which a rebuild and a restore set aside. */
	@Test
	public void whatACrashedClientStillBufferedIsCarriedOverToo() throws Exception
	{
		String name = seed(73, 12, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(60_000);
		com.flippingutilities.v2.model.TradeRecord running = trade("running", true, 100, 100 * 9_000, now.get()).toBuilder().slot(3)
			.filledQty(40).spent(40 * 9_000).state(com.flippingutilities.v2.model.TradeState.ACTIVE).build();
		w.rt.observe(A, running, now.get(), now.get(), Quality.LIVE).join();
		assertFalse("not journaled yet", filled(w.rt, A).containsKey("running"));
		crash(w);
		now.addAndGet(60_000);
		Client next = client();
		settle();
		assertTrue(next.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(Long.valueOf(40), filled(next.rt, A).get("running"));
	}

	/** The live tracker's slots, GE limits and session aren't history: a rebuild and a restored backup leave them as they are. */
	@Test
	public void theSessionAndTheSlotsStay() throws Exception
	{
		String name = seed(74, 12, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		w.rt.read(() -> null).join();
		w.rt.onLogout(A, now.addAndGet(60_000));
		settle();
		java.nio.file.Path session = root.resolve("accounts").resolve(A).resolve(AccountRuntime.SESSION_FILE);
		byte[] before = java.nio.file.Files.readAllBytes(session);
		assertTrue(new String(before, java.nio.charset.StandardCharsets.UTF_8).contains(AccountRuntime.LAST_LOGOUT));
		java.nio.file.Path backup = root.resolve("backup.jsonl");
		w.rt.backupTo(A, net.runelite.client.util.Filepath.Unchecked.getRooted(backup)).join();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		org.junit.Assert.assertArrayEquals(before, java.nio.file.Files.readAllBytes(session));
		w.rt.restoreFrom(A, net.runelite.client.util.Filepath.Unchecked.getRooted(backup)).join();
		settle();
		org.junit.Assert.assertArrayEquals(before, java.nio.file.Files.readAllBytes(session));
	}

	/** A crash cut the last write short: nobody reads that half, and it mustn't keep anything from working. */
	@Test
	public void halfALineBlocksNothing() throws Exception
	{
		String name = seed(75, 12, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		w.rt.observe(A, trade("before", true, 5, 45_000, now.addAndGet(60_000)), now.get(), now.get(), Quality.LIVE).join();
		w.rt.onLogout(A);
		settle();
		java.nio.file.Path backup = root.resolve("backup.jsonl");
		w.rt.backupTo(A, net.runelite.client.util.Filepath.Unchecked.getRooted(backup)).join();
		tear();
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("before"));
		tear();
		w.rt.restoreFrom(A, net.runelite.client.util.Filepath.Unchecked.getRooted(backup)).join();
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("before"));
		tear();
		w.rt.deleteAccount(A, false).join();
		assertFalse(w.rt.upgraded(A));
	}

	private void tear() throws Exception
	{
		java.nio.file.Path inbox = root.resolve("accounts").resolve(A).resolve("inbox-0.jsonl");
		try (java.util.stream.Stream<java.nio.file.Path> s = java.nio.file.Files.list(root.resolve("accounts").resolve(A)))
		{
			inbox = s.filter(f -> f.getFileName().toString().startsWith("inbox-")).max(java.util.Comparator.naturalOrder()).orElse(inbox);
		}
		java.nio.file.Files.write(inbox, "{\"r\":[{\"k\":\"t\",\"id\":\"ha".getBytes(java.nio.charset.StandardCharsets.UTF_8),
			java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
	}

	/** The review's detectors and the page that shows go on reading while the account's folder is set aside. */
	@Test
	public void readingTheAccountMeanwhileDoesntStopARebuild() throws Exception
	{
		String name = seed(302, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		String before = view(w.rt);
		java.util.concurrent.CompletableFuture<Void> gate = new java.util.concurrent.CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		java.util.concurrent.CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		w.rt.read(() -> null).join(); // set aside; the conversion comes next
		assertTrue(w.rt.engine().itemHistory(A, 1333).join().getTransactions().isEmpty());
		assertTrue(w.rt.engine().itemHistories(A, java.util.Arrays.asList(1333, 4151)).get(1333).getFacts().isEmpty());
		w.rt.engine().totals(0, Long.MAX_VALUE, java.util.Collections.singleton(A)).join();
		long day = 86_400_000L;
		w.rt.engine().totals(java.util.Collections.singletonList(new com.flippingutilities.v2.ledger.TimeSpan(now.get() - 200 * day, now.get())),
			java.util.Collections.singleton(A)).join(); // from within an old month
		assertFalse("not there again", java.nio.file.Files.exists(root.resolve("accounts").resolve(A)));
		gate.complete(null);
		assertTrue(rebuilt.join());
		assertEquals(before, view(w.rt));
	}

	/** The minute's tick moves a folder back that a rebuild left aside: not the one of a rebuild that still runs, whose trades it would lose. */
	@Test
	public void theMinutesTickLeavesARunningRebuildAlone() throws Exception
	{
		String name = seed(302, 10, A);
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.onLogin(A, name, now.get());
		now.addAndGet(10_000);
		w.rt.observe(A, trade("new-in-2", true, 7, 70_000, now.get()), now.get(), now.get(), Quality.LIVE);
		w.rt.onLogout(A);
		w.rt.read(() -> null).join();
		settle();
		String before = view(w.rt);
		java.util.concurrent.CompletableFuture<Void> gate = new java.util.concurrent.CompletableFuture<>();
		w.rt.holdMigrationForTest(gate);
		java.util.concurrent.CompletableFuture<Boolean> rebuilt = w.rt.rebuild(A, MigrationMode.RECALC, null, null);
		w.rt.read(() -> null).join(); // set aside; the conversion comes next
		w.rt.tickNow().join();
		assertFalse("still aside", java.nio.file.Files.exists(root.resolve("accounts").resolve(A)));
		gate.complete(null);
		assertTrue(rebuilt.join());
		w.rt.read(() -> null).join();
		settle();
		assertEquals(Long.valueOf(7), filled(w.rt, A).get("new-in-2"));
		assertEquals(before, view(w.rt));
		close(w);
		Client again = client();
		again.rt.read(() -> null).join();
		assertEquals("after a restart", before, view(again.rt));
	}

	/**
	 * A sale that was open in the 1.x file goes on for days in 2.0. After a rebuild its units are still on their days, under the
	 * same numbers: osrs.cloud has them like that.
	 */
	@Test
	public void eachPartOfARunningOrderStays() throws Exception
	{
		String name = seed(71, 12, A);
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order o = hub.found(3, 1333, false, 100, 9_000, 0);
		hub.snapshot(o, 40, now.addAndGet(60_000));
		hub.logout();
		Client w = client();
		w.rt.onLogin(A, name, now.get());
		await("upgraded", () -> w.rt.upgraded(A));
		String[] found = {null};
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == 1333
					&& ((TradeRecord) e.getRecord()).getState() == TradeState.ACTIVE)
				{
					found[0] = ((TradeRecord) e.getRecord()).getId();
				}
			});
			return null;
		}).join();
		String id = found[0];
		int filled = 40;
		for (int part : new int[]{5, 10, 15})
		{
			now.addAndGet(26 * 3_600_000L);
			filled += part;
			w.rt.observe(A, trade(id, false, 100, 100 * 9_000, now.get()).toBuilder().slot(3).filledQty(filled).spent(filled * 9_000)
				.state(TradeState.ACTIVE).build(), now.get(), now.get(), Quality.LIVE).join();
			now.addAndGet(60_000);
			settle();
		}
		List<String> before = fills(w, id);
		assertEquals(before.toString(), 4, before.size());
		assertTrue(w.rt.rebuild(A, MigrationMode.RECALC, null, null).join());
		settle();
		assertEquals(before, fills(w, id));
	}

	/** The file has some of the units already: the first of the parts is cut, and they keep adding up. */
	@Test
	public void partsTheFileHasSomeOf()
	{
		TradeRecord c = trade("t", false, 100, 1_000, 9).toBuilder().filledQty(70).spent(700).build();
		List<StoredRecord> parts = new ArrayList<>();
		int seq = 1;
		for (int qty : new int[]{5, 10, 15})
		{
			parts.add(StoredRecord.of(100 + seq, null, FillRecord.builder().tradeId("t").seq(seq).itemId(1333)
				.buy(false).qty(qty).spent(qty * 10L).atMin(seq).atMax(seq).quality(Quality.LIVE).build()));
			seq++;
		}
		StoredRecord at = StoredRecord.of(500, null, c); // the order's line
		assertEquals("all", "[1:5/50@1-1 101, 2:10/100@2-2 102, 3:15/150@3-3 103]", text(V2Runtime.missingParts(at, 30, 300, parts, 4)));
		assertEquals("the last", "[3:15/150@3-3 103]", text(V2Runtime.missingParts(at, 15, 150, parts, 4)));
		assertEquals("cut", "[4:3/29@2-2 102, 3:15/150@3-3 103]", text(V2Runtime.missingParts(at, 18, 179, parts, 4)));
		assertEquals("more than they have", "[4:31/310@1-3 103]", text(V2Runtime.missingParts(at, 31, 310, parts, 4)));
		assertEquals("paid less than they say", "[4:18/140@1-3 103]", text(V2Runtime.missingParts(at, 18, 140, parts, 4)));
		parts.add(parts.get(1));
		assertEquals("a line written twice", "[4:8/80@2-2 102, 3:15/150@3-3 103]", text(V2Runtime.missingParts(at, 23, 230, parts, 4)));
		assertEquals("none", "[4:2/20@9-9 500]", text(V2Runtime.missingParts(at, 2, 20, Collections.emptyList(), 4)));
	}

	/** Whatever the file has of an order: the parts it lacks have the units and the money it lacks, none twice. */
	@Test
	public void missingPartsAddUp()
	{
		java.util.Random rnd = new java.util.Random(7);
		int apart = 0;
		for (int i = 0; i < 100_000; i++)
		{
			List<StoredRecord> parts = new ArrayList<>();
			long units = 0, paid = 0;
			int n = rnd.nextInt(6);
			for (int s = 1; s <= n; s++)
			{
				long q = 1 + rnd.nextInt(20), p = q * (90 + rnd.nextInt(20));
				units += q;
				paid += p;
				StoredRecord part = StoredRecord.of(1_000 + s, null, FillRecord.builder().tradeId("t").seq(s).itemId(1).buy(true).qty(q).spent(p)
					.atMin(s).atMax(s).quality(Quality.LIVE).build());
				parts.add(part);
				if (rnd.nextInt(30) == 0)
				{
					parts.add(part); // written twice (after a kill)
				}
			}
			long qty = 1 + rnd.nextInt((int) units + 5);
			long spent = Math.max(0, Math.round(qty * (units == 0 ? 100.0 : (double) paid / units)) + rnd.nextInt(41) - 20);
			List<StoredRecord> out = V2Runtime.missingParts(StoredRecord.of(5_000, null, trade("t", true, 1_000, 1_000, 9)), qty, spent, parts, n + 1);
			String what = i + ": " + qty + "/" + spent + " of " + text(parts) + " " + text(out);
			long q = 0, p = 0;
			java.util.Set<Integer> numbers = new java.util.HashSet<>();
			for (StoredRecord s : out)
			{
				FillRecord f = (FillRecord) s.getRecord();
				q += f.getQty();
				p += f.getSpent();
				assertTrue(what, f.getQty() > 0 && f.getSpent() >= 0 && numbers.add(f.getSeq()));
				// under a number the order had, a part is as it was
				assertTrue(what, f.getSeq() == n + 1 || parts.stream().anyMatch(x -> x.getRecord().equals(f)));
			}
			assertEquals(what, qty, q);
			assertEquals(what, spent, p);
			apart += out.size() > 1 ? 1 : 0;
		}
		assertTrue(String.valueOf(apart), apart > 30_000);
	}

	private static String text(List<StoredRecord> lines)
	{
		List<String> out = new ArrayList<>();
		for (StoredRecord s : lines)
		{
			FillRecord f = (FillRecord) s.getRecord();
			out.add(f.getSeq() + ":" + f.getQty() + "/" + f.getSpent() + "@" + f.getAtMin() + "-" + f.getAtMax() + " " + s.getArrivedAt());
		}
		return out.toString();
	}

	private static List<String> fills(Client w, String id)
	{
		List<String> out = new ArrayList<>();
		w.rt.read(() ->
		{
			w.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals(id))
				{
					FillRecord f = (FillRecord) e.getRecord();
					out.add("#" + f.getSeq() + " " + f.getQty() + " for " + f.getSpent() + " " + f.getAtMin() + "-" + f.getAtMax()
						+ (f.getSeq() == 0 ? "" : " arrived " + e.getArrivedAt()));
				}
			});
			return null;
		}).join();
		Collections.sort(out);
		return out;
	}
}
