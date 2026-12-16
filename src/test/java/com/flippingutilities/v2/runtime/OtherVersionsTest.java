package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * 2.0 clients next to RuneLite clients that don't run 2.0 on the same profile (docs/v2/multi-client.md, "Other
 * plugin versions"): the Plugin Hub release and a 2.0 build in Classic mode save the v1 files themselves, whole, from
 * the copy they loaded.
 */
public class OtherVersionsTest extends MultiClientFixture
{
	static final String A = "5001";

	/** Latest trade line of each id (deleted ones included). */
	static Map<String, TradeRecord> trades(V2Runtime r, String hash)
	{
		Map<String, TradeRecord> out = new HashMap<>();
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return out;
	}

	void importNow(Client w)
	{
		w.rt.checkV1Soon();
		w.rt.syncNow().join();
	}

	static boolean held(V2Runtime r)
	{
		return r.notices().stream().anyMatch(n -> n.getKind() == V2Runtime.Notice.Kind.DELETIONS_PENDING);
	}

	/** Units journaled for an order 1.x recorded, over every id its snapshots had. */
	static long units(Map<String, Long> filled, V1ClientSim.Order o)
	{
		long sum = 0;
		for (String id : o.uuids)
		{
			sum += filled.getOrDefault(id, 0L);
		}
		return sum;
	}

	/** Live trades (not deleted) among the ids of an order. */
	static int liveTrades(Map<String, TradeRecord> trades, V1ClientSim.Order o)
	{
		int n = 0;
		for (String id : o.uuids)
		{
			TradeRecord t = trades.get(id);
			if (t != null && !t.isDeleted())
			{
				n++;
			}
		}
		return n;
	}

	@Test
	public void anOrderTheReleaseSavesTwiceIsImportedOnce() throws Exception
	{
		String name = seed(31, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		V1ClientSim rel = new V1ClientSim("hub", V1ClientSim.Flavour.RELEASED, root, GSON);
		rel.login(name);
		now.addAndGet(10_000);
		V1ClientSim.Order o = rel.place(1333, true, 10, 9_000, 4, now.get());
		rel.save();
		importNow(w);
		now.addAndGet(10_000);
		rel.snapshot(o, 6, now.get());
		rel.logout();
		importNow(w);
		w.rt.tickNow().join();
		importNow(w);

		assertEquals("two snapshots, two uuids", 2, o.uuids.size());
		assertEquals("the order's units, once", 10, units(filled(w.rt, A), o));
		assertEquals("one trade", 1, liveTrades(trades(w.rt, A), o));
		assertFalse("the replaced snapshot isn't a deletion", held(w.rt));
	}

	@Test
	public void aStaleClassicCopyHoldsNoDeletions() throws Exception
	{
		String name = seed(32, 8, A);
		Client w = client();
		awaitUpgraded(w, name);
		Client f = client();
		// the Classic client loaded the files before the 2.0 follower's trade reached the v1 file
		V1ClientSim classic = new V1ClientSim("classic", V1ClientSim.Flavour.CLASSIC, root, GSON);
		f.rt.onLogin(A, name, now.get());
		settle();
		now.addAndGet(10_000);
		f.rt.observe(A, trade("x1", true, 5, 45_000, now.get()), now.get(), now.get(), Quality.LIVE);
		f.rt.onLogout(A);
		f.rt.read(() -> null).join();
		settle();
		w.rt.tickNow().join();
		assertTrue("dual-written", v1Offers(root.resolve(name + ".json")).contains("x1"));

		// its sidebar shows the account: 1.x saves the copy it loaded before x1, before its watcher reloads
		classic.view(name);
		classic.save();
		importNow(w);
		settle();
		assertFalse("a stale copy isn't a deletion", held(w.rt));
		w.rt.tickNow().join();
		assertTrue("x1 is back in the v1 file", v1Offers(root.resolve(name + ".json")).contains("x1"));
		assertEquals(Long.valueOf(5), filled(w.rt, A).get("x1"));
	}
}
