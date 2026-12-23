package com.flippingutilities.v2.runtime;

import com.flippingutilities.SlowTests;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.junit.Test;
import org.junit.experimental.categories.Category;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * What an import of a 1.x save costs grows with the history, not with its square: comparing every offer with every other took
 * minutes of the ledger thread on a history of 180,000, where 10,000 took a second. Measured as this thread's CPU time for a history
 * and for one four times as large.
 */
@Category(SlowTests.class)
public class LargeImportTest extends MultiClientFixture
{
	private static final String A = "9702";
	private static final String NAME = "large";
	private static final int SMALL = 5_000;
	private static final int TIMES = 4;
	/** Sixteen when every offer is compared with every other. */
	private static final double MOST = 8;
	private static final long START = 1_600_000_000_000L;

	/** One offer of the file. */
	private static final class Offer
	{
		final int item;
		final JsonObject json = new JsonObject();

		/** {@code n}: the n-th offer of the account, in slot n % 8, a minute after the one before. */
		Offer(int n, Random r)
		{
			item = 1 + r.nextInt(400);
			boolean buy = r.nextBoolean();
			int total = 1 + r.nextInt(50);
			boolean open = r.nextInt(20) == 0; // 1.x keeps some of the unfinished ones
			int filled = open ? Math.max(1, total / 2) : total;
			json.addProperty("uuid", new UUID(7, n).toString());
			json.addProperty("b", buy);
			json.addProperty("id", item);
			json.addProperty("cQIT", filled);
			json.addProperty("p", 100 + r.nextInt(20));
			json.addProperty("t", START + n * 60_000L);
			json.addProperty("s", n % 8);
			json.addProperty("st", open ? buy ? "BUYING" : "SELLING" : buy ? "BOUGHT" : "SOLD");
			json.addProperty("tAA", 5);
			json.addProperty("tSFO", 3);
			json.addProperty("tQIT", open ? total + 1 : total);
			// half of them have the start of the offer that was in the slot before, as 1.x gives it to what a login shows
			json.addProperty("tradeStartedAt", START + n * 60_000L - (r.nextBoolean() ? 30_000 : 500_000));
			json.addProperty("beforeLogin", false);
		}

		boolean open()
		{
			return json.get("st").getAsString().endsWith("ING");
		}
	}

	private static List<Offer> offers(int n)
	{
		Random r = new Random(5);
		List<Offer> out = new ArrayList<>();
		for (int i = 0; i < n; i++)
		{
			out.add(new Offer(i, r));
		}
		return out;
	}

	private void write(String name, List<Offer> offers) throws IOException
	{
		Map<Integer, JsonArray> items = new LinkedHashMap<>();
		offers.forEach(o -> items.computeIfAbsent(o.item, k -> new JsonArray()).add(o.json));
		JsonArray trades = new JsonArray();
		items.forEach((id, list) ->
		{
			JsonObject h = new JsonObject();
			h.add("sO", list);
			JsonObject item = new JsonObject();
			item.addProperty("id", id);
			item.addProperty("name", "Item " + id);
			item.addProperty("tGL", 100);
			item.addProperty("fB", name);
			item.add("h", h);
			trades.add(item);
		});
		JsonObject file = new JsonObject();
		file.addProperty("version", 1);
		file.addProperty("lastModifiedAt", 1_700_000_000_000L);
		file.add("lastOffers", new JsonObject());
		file.add("trades", trades);
		file.add("recipeFlipGroups", new JsonArray());
		file.addProperty("accountId", A); // looked for at the end of the file
		Path f = root.resolve(name + ".json");
		Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
		Files.setLastModifiedTime(f, java.nio.file.attribute.FileTime.fromMillis(now.addAndGet(60_000)));
		v1MayChange(f);
	}

	/** CPU time of the import on the ledger thread (ms), of the save that was just written. */
	private static double importMs(Client c)
	{
		return c.rt.read(() ->
		{
			ThreadMXBean t = ManagementFactory.getThreadMXBean();
			long before = t.getCurrentThreadCpuTime();
			c.rt.accountRuntime(A).v1.checkForExternalChanges();
			return (t.getCurrentThreadCpuTime() - before) / 1e6;
		}).join();
	}

	/** The upgrade read {@code n} offers. */
	private Client upgraded(List<Offer> all, int n) throws Exception
	{
		tearDownClients();
		clients.clear();
		setUpClients();
		write(NAME, all.subList(0, n));
		Client c = client();
		awaitUpgraded(c, NAME);
		return c;
	}

	/** 1.x saves one offer more, three times: the fastest. */
	private double oneMore(int n) throws Exception
	{
		List<Offer> all = offers(n + 3);
		Client c = upgraded(all, n);
		double ms = Double.MAX_VALUE;
		for (int i = 1; i <= 3; i++)
		{
			write(NAME, all.subList(0, n + i));
			ms = Math.min(ms, importMs(c));
		}
		assertEquals(n + 3, filled(c.rt, A).size());
		return ms;
	}

	/** 1.x saves as many again as there are, and the earlier unfinished ones are gone. */
	private double asManyAgain(int n) throws Exception
	{
		List<Offer> all = offers(2 * n);
		Client c = upgraded(all, n);
		List<Offer> later = new ArrayList<>(all);
		later.subList(0, n).removeIf(Offer::open);
		write(NAME, later);
		double ms = importMs(c);
		assertEquals(2 * n, filled(c.rt, A).size());
		return ms;
	}

	private static void assertGrows(String what, double small, double large)
	{
		String times = String.format("%s: %,d offers %.0f ms, %,d offers %.0f ms", what, SMALL, small, TIMES * SMALL, large);
		System.out.println("LARGE IMPORT " + times);
		assertTrue(times, large < MOST * Math.max(20, small));
	}

	@Test
	public void oneMoreOffer() throws Exception
	{
		oneMore(SMALL); // warm
		assertGrows("one more offer", oneMore(SMALL), oneMore(TIMES * SMALL));
	}

	@Test
	public void asManyAgainAsThereAre() throws Exception
	{
		asManyAgain(SMALL); // warm
		assertGrows("as many again", asManyAgain(SMALL), asManyAgain(TIMES * SMALL));
	}
}
