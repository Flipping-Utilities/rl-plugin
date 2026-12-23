package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Trades removed from the v1 file outside 2.0 wait for the user (review m3): listed with the transactions they count
 * in, then deleted or kept trade by trade.
 */
public class HeldDeletionsTest extends MultiClientFixture
{
	static final String A = "4001";

	static void removeFromV1(Path file, Set<String> uuids) throws Exception
	{
		AccountData d = GSON.fromJson(new String(Files.readAllBytes(file), StandardCharsets.UTF_8), AccountData.class);
		for (FlippingItem i : d.getTrades())
		{
			i.getHistory().getCompressedOfferEvents().removeIf(o -> uuids.contains(o.getUuid()));
		}
		Files.write(file, GSON.toJson(d).getBytes(StandardCharsets.UTF_8));
		V1ClientSim.WRITTEN.put(file, v1Stamp(file)); // a 1.x save
	}

	static boolean deleted(V2Runtime r, String hash, String id)
	{
		boolean[] d = {false};
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getId().equals(id))
				{
					d[0] = ((TradeRecord) e.getRecord()).isDeleted();
				}
			});
			return null;
		}).join();
		return d[0];
	}

	@Test
	public void heldDeletionsAreListedThenDecidedTradeByTrade() throws Exception
	{
		String name = seed(9, 12, A);
		Client a = client();
		awaitUpgraded(a, name);
		a.rt.onLogin(A, name, now.get());
		now.addAndGet(60_000);
		a.rt.observe(A, trade("x1", true, 5, 50_000, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(60_000);
		a.rt.observe(A, trade("x2", false, 5, 60_000, now.get()), now.get(), now.get(), Quality.LIVE);
		now.addAndGet(60_000);
		a.rt.observe(A, trade("x3", true, 3, 30_000, now.get()), now.get(), now.get(), Quality.LIVE);
		a.rt.onLogout(A);
		a.rt.read(() -> null).join();
		Path v1 = root.resolve(name + ".json");
		assertFalse("frozen", v1Offers(v1).contains("x1"));
		// the escape hatch (going back to 1.x for a while)
		assertEquals(1, a.rt.writeV1Copy(A).join().getWritten());
		v1MayChange(v1);
		assertTrue(v1Offers(v1).containsAll(Arrays.asList("x1", "x2", "x3")));

		// a stale copy of the file without x1 and x3 (1.x, a backup, a second client)
		removeFromV1(v1, new HashSet<>(Arrays.asList("x1", "x3")));
		await("deletions held", () ->
		{
			a.rt.syncNow().join();
			return a.rt.notices().stream().anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.DELETIONS_PENDING);
		});

		V2Runtime.PendingDeletions p = a.rt.pendingDeletions(A).join();
		assertEquals(Arrays.asList("x1", "x3"), Arrays.asList(p.getTrades().get(0).getId(), p.getTrades().get(1).getId()));
		assertEquals("x1 funds the flip of x2", 1, p.getUses().get("x1").size());
		long flip = p.getProfit().get(p.getUses().get("x1").get(0));
		assertTrue("its profit is shown before deleting", flip != 0);
		assertFalse("x3 counts in no transaction", p.getUses().containsKey("x3"));

		assertArrayEquals(new int[]{1, 1}, a.rt.resolvePendingDeletions(A, Collections.singleton("x3")).join());
		assertTrue(deleted(a.rt, A, "x3"));
		assertFalse("kept", deleted(a.rt, A, "x1"));
		Set<String> after = v1Offers(v1);
		assertFalse("frozen: the kept trade isn't written back (the escape hatch would)", after.contains("x1"));
		assertFalse(after.contains("x3"));
		assertFalse(a.rt.notices().stream().anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.DELETIONS_PENDING));
		Map<String, Long> f = filled(a.rt, A);
		assertEquals(Long.valueOf(5), f.get("x1"));
	}

	@Test
	public void fillReferencesNameTheirTrade()
	{
		assertEquals("t54", V2Runtime.tradeOfRef("f:t54:0"));
		assertEquals("abc-1", V2Runtime.tradeOfRef("f:abc-1.2:3"));
		assertEquals(null, V2Runtime.tradeOfRef("m:x:0"));
	}

	/** "Keep" is an answer: the same trades aren't asked about again until the file has had them again. */
	@Test
	public void whatTheUserKeptIsntAskedAboutAgain() throws Exception
	{
		String name = seed(98, 30, "8301");
		java.nio.file.Path file = root.resolve(name + ".json");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.confirm("8301").join();
		java.util.List<String> two = v1Offers(file).stream().filter(filled(w.rt, "8301")::containsKey).sorted().limit(2)
			.collect(java.util.stream.Collectors.toList());
		removeFromV1(file, new java.util.HashSet<>(two));
		v1MayChange(file);
		w.rt.checkV1Soon();
		settle();
		assertEquals(2, w.rt.pendingDeletions("8301").join().getTrades().size());
		w.rt.resolvePendingDeletions("8301", java.util.Collections.emptySet()).join();

		for (int i = 0; i < 2; i++)
		{
			V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
			hub.login(name);
			hub.place(1333, true, 7, 9_000, 7, now.addAndGet(60_000));
			hub.logout();
			w.rt.checkV1Soon();
			settle();
			assertEquals("save " + i, 0, w.rt.pendingDeletions("8301").join().getTrades().size());
		}

		// written into the file, then removed in 1.x again: a new question
		assertEquals(1, w.rt.writeV1Copy("8301").join().getWritten());
		v1MayChange(file);
		assertTrue(v1Offers(file).containsAll(two));
		removeFromV1(file, java.util.Collections.singleton(two.get(0)));
		v1MayChange(file);
		w.rt.checkV1Soon();
		settle();
		assertEquals(two.subList(0, 1), w.rt.pendingDeletions("8301").join().getTrades().stream()
			.map(com.flippingutilities.v2.model.TradeRecord::getId).collect(java.util.stream.Collectors.toList()));

		// a rebuild asks for the answer first
		try
		{
			w.rt.rebuild("8301", com.flippingutilities.v2.migration.MigrationMode.RECALC, null, null).join();
			throw new AssertionError("should ask");
		}
		catch (java.util.concurrent.CompletionException e)
		{
			assertTrue(e.getCause().getMessage(), e.getCause().getMessage().contains("whether to keep"));
		}
	}

	/** 1.x drops the snapshot of an order it had open when another one takes the slot: nobody removed it, however 2.0 saw it end. */
	@Test
	public void anOrderThatWasOpenInTheFileAndEndedIn2Point0IsntMissed() throws Exception
	{
		String name = seed(99, 10, "8302");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.confirm("8302").join();
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order o = hub.place(1333, true, 10, 9_000, 4, now.addAndGet(60_000));
		hub.logout();
		w.rt.checkV1Soon();
		settle();
		String id = filled(w.rt, "8302").keySet().stream().filter(o.uuids::contains).findFirst().get();

		// it completes here
		w.rt.onLogin("8302", name, now.addAndGet(60_000));
		w.rt.observe("8302", trade(id, true, 10, 90_000, now.get()).toBuilder().slot(o.slot).build(), now.get(), now.get(),
			com.flippingutilities.v2.model.Quality.LIVE).join();
		w.rt.onLogout("8302");
		settle();
		assertEquals(Long.valueOf(10), filled(w.rt, "8302").get(id));

		// the same slot's next order in 1.x, twice (each save looks at the file anew)
		for (int i = 0; i < 2; i++)
		{
			hub.login(name);
			V1ClientSim.Order next = hub.found(o.slot, 1333, true, 7, 8_000, 0);
			hub.snapshot(next, 7, now.addAndGet(60_000));
			hub.logout();
			w.rt.checkV1Soon();
			settle();
			assertEquals("save " + i, java.util.Collections.emptyList(), w.rt.pendingDeletions("8302").join().getTrades());
			assertEquals(Long.valueOf(10), filled(w.rt, "8302").get(id));
		}
	}

	private java.util.Set<String> asked(Client w, String hash)
	{
		return w.rt.pendingDeletions(hash).join().getTrades().stream().map(com.flippingutilities.v2.model.TradeRecord::getId)
			.collect(java.util.stream.Collectors.toSet());
	}

	private void imported(Client w) throws Exception
	{
		w.rt.checkV1Soon();
		settle();
	}

	/**
	 * An old order that never finished in the file, closed by the upgrade because its slot went on with another one. 1.x drops
	 * such an order only when the next one of the same item, slot and side comes: here the next one was there all along.
	 */
	@Test
	public void anUnfinishedOrderTheUpgradeClosedIsAskedAboutWhenRemoved() throws Exception
	{
		for (boolean sameItem : new boolean[]{false, true})
		{
			String hash = sameItem ? "8303" : "8304";
			String name = seed(sameItem ? 100 : 101, 10, hash);
			java.nio.file.Path file = root.resolve(name + ".json");
			V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
			hub.login(name);
			V1ClientSim.Order old = hub.place(1333, true, 10, 9_000, 4, now.addAndGet(60_000));
			hub.logout();
			// the slot's next order; of the same item it was placed by a version that kept both
			hub.login(name);
			V1ClientSim.Order next = hub.found(old.slot, 4151, true, 5, 8_000, 0);
			hub.snapshot(next, 5, now.addAndGet(60_000));
			hub.logout();
			if (sameItem)
			{
				String text = new String(java.nio.file.Files.readAllBytes(file), java.nio.charset.StandardCharsets.UTF_8);
				com.google.gson.JsonObject o = new com.google.gson.JsonParser().parse(text).getAsJsonObject();
				com.google.gson.JsonObject later = null;
				com.google.gson.JsonArray into = null;
				for (com.google.gson.JsonElement i : o.getAsJsonArray("trades"))
				{
					com.google.gson.JsonArray h = i.getAsJsonObject().getAsJsonObject("h").getAsJsonArray("sO");
					for (com.google.gson.JsonElement e : h)
					{
						if (e.getAsJsonObject().has("uuid") && e.getAsJsonObject().get("uuid").getAsString().equals(old.uuids.iterator().next()))
						{
							into = h;
							later = e.getAsJsonObject().deepCopy();
						}
					}
				}
				later.addProperty("uuid", java.util.UUID.randomUUID().toString());
				later.addProperty("st", "BOUGHT");
				later.addProperty("cQIT", 10);
				later.addProperty("t", now.addAndGet(60_000));
				into.add(later);
				java.nio.file.Files.write(file, o.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
			}
			v1MayChange(file);
			Client w = client();
			w.rt.onLogin(hash, name, now.addAndGet(60_000)); // the release's file doesn't say whose it is
			awaitUpgraded(w, name);
			w.rt.onLogout(hash);
			settle();
			w.rt.confirm(hash).join();
			String id = old.uuids.iterator().next();
			assertEquals(Long.valueOf(4), filled(w.rt, hash).get(id));

			// removed in 1.x, which also records the slot's next order of the item
			removeFromV1(file, java.util.Collections.singleton(id));
			v1MayChange(file);
			hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
			hub.login(name);
			hub.snapshot(hub.found(old.slot, 4151, false, 5, 8_100, 0), 5, now.addAndGet(60_000));
			hub.logout();
			imported(w);
			assertEquals("same item " + sameItem, java.util.Collections.singleton(id), asked(w, hash));
			close(w);
		}
	}

	/** A trade 1.x made after the upgrade was in its file too, whatever 2.0 recorded meanwhile. */
	@Test
	public void aTrade1xMadeAndRemovedIsAskedAboutAlso() throws Exception
	{
		String name = seed(102, 10, "8305");
		Client w = client();
		awaitUpgraded(w, name);
		w.rt.confirm("8305").join();
		w.rt.onLogin("8305", name, now.get());
		w.rt.observe("8305", trade("made-in-2", true, 5, 45_000, now.addAndGet(60_000)), now.get(), now.get(),
			com.flippingutilities.v2.model.Quality.LIVE).join();
		w.rt.onLogout("8305");
		settle();
		V1ClientSim hub = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		hub.login(name);
		V1ClientSim.Order o = hub.place(1333, true, 7, 9_000, 7, now.addAndGet(60_000));
		hub.logout();
		imported(w);
		assertEquals(java.util.Collections.emptySet(), asked(w, "8305"));
		hub.login(name);
		hub.delete(o.uuids.iterator().next());
		hub.logout();
		imported(w);
		assertEquals(java.util.Collections.singleton(o.uuids.iterator().next()), asked(w, "8305"));
	}
}
