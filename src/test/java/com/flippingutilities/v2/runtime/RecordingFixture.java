package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.TradeRecord;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import static org.junit.Assert.assertEquals;

/** An account played in the simulated game ({@link GameSim}) over a running 2.0, and what its journal has of it. */
abstract class RecordingFixture extends MultiClientFixture
{
	static final String A = "9701";
	String name;
	GameSim game;
	Client c;
	int plugins;

	void begin(long seed) throws Exception
	{
		name = seed(seed, 0, A);
		game = new GameSim(A, now);
		c = client();
		awaitUpgraded(c, name);
		plugIn(c);
	}

	void plugIn(Client on)
	{
		game.plugIn(over(on), "p" + (++plugins) + "-");
	}

	static GeRecorder.Records over(Client on)
	{
		return over(() -> on.rt);
	}

	static GeRecorder.Records over(java.util.function.Supplier<V2Runtime> rt)
	{
		return new GeRecorder.Records()
		{
			@Override
			public V2Runtime runtime()
			{
				return rt.get();
			}

			@Override
			public PendingRecorder kept()
			{
				return null;
			}

			@Override
			public boolean starting()
			{
				return false;
			}
		};
	}

	/** Everything asked of the runtimes and of the client thread is done; a few seconds pass. */
	void rest() throws Exception
	{
		for (int i = 0; i < 3; i++)
		{
			for (Client x : live())
			{
				x.rt.read(() -> null).join();
			}
			game.pump();
			game.ticks(3);
		}
		settle();
	}

	void logout() throws Exception
	{
		game.logout();
		rest();
	}

	void login() throws Exception
	{
		game.login(name, true);
		rest();
	}

	/** Units in the journal, by item (tests give each order its own item unless they say otherwise). */
	Map<Integer, Long> recorded(Client from) throws Exception
	{
		Map<Integer, Long> out = new LinkedHashMap<>();
		List<String> seen = new ArrayList<>();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord)
				{
					FillRecord f = (FillRecord) e.getRecord();
					if (!seen.contains(f.ref()))
					{
						seen.add(f.ref());
						out.merge(f.getItemId(), f.getQty(), Long::sum);
					}
				}
			});
			return null;
		}).join();
		return out;
	}

	List<TradeRecord> trades(Client from, int item) throws Exception
	{
		Map<String, TradeRecord> out = new LinkedHashMap<>();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == item)
				{
					out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
			return null;
		}).join();
		return new ArrayList<>(out.values());
	}

	/** The journal's lines about an item, for a failure's message. */
	String lines(Client from, int item)
	{
		StringBuilder b = new StringBuilder();
		from.rt.read(() ->
		{
			from.rt.profile().account(A).loadAll(e ->
			{
				if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getItemId() == item
					|| e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getItemId() == item)
				{
					b.append("\n  ").append(e.getArrivedAt()).append(' ').append(e.getRecord());
				}
			});
			return null;
		}).join();
		return b.toString();
	}

	long units(int item) throws Exception
	{
		return recorded(c).getOrDefault(item, 0L);
	}
	/** Units in the journal of an item, seen by the client playing. */
	void assertUnits(String what, long expected, int item) throws Exception
	{
		long got = units(item);
		assertEquals(what + (got == expected ? "" : lines(c, item)), expected, got);
	}

	/** The ledger thread of a client has something long to do (an upgrade, a big history opening) until the latch opens. */
	static java.util.concurrent.CountDownLatch busy(Client on)
	{
		java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
		on.rt.engine().submit(() ->
		{
			done.await();
			return null;
		});
		return done;
	}
}
