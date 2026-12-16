package com.flippingutilities.v2.runtime;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.google.gson.Gson;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Two RuneLite clients on one profile, each with its own runtime (review B1), and a restart overlapping the old
 * process. A client that doesn't hold an account's lease leaves its v1 file with 1.x (the safety net), takes the
 * account over when the holder lets it go, and the holder lets it go when asked by the client playing it.
 */
public class TwoClientsTest extends RuntimeFixture
{
	final List<String> calls2 = Collections.synchronizedList(new ArrayList<>());
	V2Runtime other;

	@After
	public void closeOther()
	{
		if (other != null)
		{
			other.close();
		}
	}

	/** A second client on the same root; its "1.x" records offers into the v1 file like the real one. */
	V2Runtime second()
	{
		V2Runtime.Host host = new V2Runtime.Host()
		{
			final SelfCheckMetrics metrics = new SelfCheckMetrics();

			@Override
			public Gson gson()
			{
				return GSON;
			}

			@Override
			public String game()
			{
				return "osrs";
			}

			@Override
			public Filepath gameRoot()
			{
				return Filepath.Unchecked.getRooted(root);
			}

			@Override
			public void handOver(String displayName)
			{
				calls2.add("handOver " + displayName);
			}

			@Override
			public void giveBack(String displayName, boolean reload)
			{
				calls2.add("giveBack " + displayName + " " + reload);
			}

			@Override
			public void beforeV1Write(String displayName)
			{
				calls2.add("write " + displayName);
			}

			@Override
			public void v1Fields(String displayName, AccountData target)
			{
			}

			@Override
			public SelfCheckMetrics metrics()
			{
				return metrics;
			}
		};
		try
		{
			other = new V2Runtime(host, scheduler, StoreOptions.builder().fsync(false).clock(() -> now).build());
		}
		catch (java.io.IOException e)
		{
			throw new RuntimeException(e);
		}
		other.start().join();
		return other;
	}

	/** Units filled under a trade id (and ids minted from it), as journaled. */
	static long filled(V2Runtime r, String hash, String id)
	{
		long[] n = {0};
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					String t = ((FillRecord) e.getRecord()).getTradeId();
					if (t.equals(id) || t.startsWith(id + FillCoalescer.ALIAS_SEPARATOR))
					{
						n[0] += ((FillRecord) e.getRecord()).getQty();
					}
				}
			});
			return null;
		}).join();
		return n[0];
	}

	static boolean journaled(V2Runtime r, String hash, String id)
	{
		boolean[] found = {false};
		r.read(() ->
		{
			r.profile().account(hash).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getId().equals(id))
				{
					found[0] = true;
				}
			});
			return null;
		}).join();
		return found[0];
	}

	static boolean notice(V2Runtime r, String hash, V2Runtime.Notice.Kind kind)
	{
		return r.notices().stream().anyMatch(n -> n.getAccountHash().equals(hash) && n.getKind() == kind);
	}

	/** Upgrades Pak hem as {@code hash} in the first client (left running, logged out). */
	void upgraded(String hash) throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin(hash, "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		rt.onLogout(hash);
		rt.read(() -> null).join();
	}

	@Test
	public void theClientPlayingAnAccountGetsItFromTheOtherAndLosesNothing() throws Exception
	{
		upgraded("111");
		V2Runtime b = second();
		// B follows: its 1.x keeps the file (never handed over), the sidebar says why
		assertFalse("a follower never takes the file from 1.x", calls2.contains("handOver Pak hem"));
		assertTrue(notice(b, "111", V2Runtime.Notice.Kind.FOLLOWER));

		// B logs into the account and trades before A let it go: 1.x records the trade in the v1 file
		b.onLogin("111", "Pak hem", now);
		now += 60_000;
		b.observe("111", trade("client-b-buy", true, 10, 150_000, now), now, now, Quality.LIVE);
		b.read(() -> null).join();
		addV1Offer(root.resolve("Pak hem.json"), "client-b-buy", 1333, true, 10, 15_000, now);

		// A isn't playing it and sees B's request: it saves and lets go
		rt.checkLeases().join();
		assertTrue("A gives the file back to its 1.x", calls.contains("giveBack Pak hem true"));
		assertTrue(notice(rt, "111", V2Runtime.Notice.Kind.FOLLOWER));

		// B takes over: its 1.x hands the file over, the trade it recorded is journaled, once
		b.checkLeases().join();
		assertTrue(calls2.contains("handOver Pak hem"));
		assertFalse(notice(b, "111", V2Runtime.Notice.Kind.FOLLOWER));
		assertTrue("B's trade reached the journal", journaled(b, "111", "client-b-buy"));
		assertEquals(10, filled(b, "111", "client-b-buy"));

		// and B records live from now on
		now += 60_000;
		b.observe("111", trade("client-b-live", true, 4, 60_000, now), now, now, Quality.LIVE);
		b.onLogout("111");
		b.read(() -> null).join();
		assertEquals(4, filled(b, "111", "client-b-live"));
		AccountData v1 = com.flippingutilities.v2.migration.V1Baseline.load(Filepath.Unchecked.getRooted(
			root.resolve("Pak hem.json")), GSON);
		assertTrue("dual-written by the new holder", hasOffer(v1, "client-b-live"));

		// A, now a follower, doesn't take the lease back through the engine's periodic save
		rt.engine().flush().join();
		rt.checkLeases().join();
		assertTrue(notice(rt, "111", V2Runtime.Notice.Kind.FOLLOWER));
	}

	@Test
	public void aRestartOverlappingTheOldProcessTakesOverOnceItExits() throws Exception
	{
		upgraded("222");
		// the new process starts while the old one is still saving
		V2Runtime b = second();
		assertTrue(notice(b, "222", V2Runtime.Notice.Kind.FOLLOWER));
		b.onLogin("222", "Pak hem", now);
		b.read(() -> null).join();
		// GE slots read at login on a follower are left to 1.x (used to throw on the missing coalescer)
		b.onLoginSlots("222", Collections.singletonList(new SlotSnapshot(0, 1333, true, 10, 0, 0, false, false)), now);
		b.read(() -> null).join();

		rt.close(); // the old process exits
		rt = null;
		b.checkLeases().join();
		assertTrue(calls2.contains("handOver Pak hem"));
		assertFalse(notice(b, "222", V2Runtime.Notice.Kind.FOLLOWER));
		now += 60_000;
		b.observe("222", trade("after-restart", true, 3, 45_000, now), now, now, Quality.LIVE);
		b.onLogout("222");
		b.read(() -> null).join();
		assertEquals(3, filled(b, "222", "after-restart"));
	}

	@Test
	public void aHolderPlayingTheAccountKeepsIt() throws Exception
	{
		upgraded("333");
		rt.onLogin("333", "Pak hem", now);
		V2Runtime b = second();
		b.onLogin("333", "Pak hem", now); // a stale login on the other client: it asks
		b.read(() -> null).join();
		rt.checkLeases().join();
		assertFalse("the client playing the account keeps writing it", notice(rt, "333", V2Runtime.Notice.Kind.FOLLOWER));
		assertFalse(calls.contains("giveBack Pak hem true"));
		now += 60_000;
		rt.observe("333", trade("still-mine", true, 2, 30_000, now), now, now, Quality.LIVE);
		rt.onLogout("333");
		rt.read(() -> null).join();
		assertEquals(2, filled(rt, "333", "still-mine"));
	}
}
