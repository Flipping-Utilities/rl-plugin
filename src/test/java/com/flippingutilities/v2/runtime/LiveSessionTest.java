package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.live.LimitWindow;
import com.flippingutilities.v2.live.SessionState;
import com.flippingutilities.v2.live.TrackedSlot;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * The live tracker's {@code session.json} through the runtime: seeded once from the v1 file at the upgrade, saved under
 * the player lease, written with the logout time, read back by the next client; a crash mid-write keeps the previous
 * file.
 */
public class LiveSessionTest extends MultiClientFixture
{
	static final String A = "9411";

	/** A v1 file whose first item has a limit window running until an hour from now, and a session. */
	private String seedWithLimits(long seed, int[] itemOut) throws Exception
	{
		String name = seed(seed, 10, A);
		Path f = root.resolve(name + ".json");
		@SuppressWarnings("deprecation")
		JsonObject file = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject item = file.getAsJsonArray("trades").get(0).getAsJsonObject();
		itemOut[0] = item.get("id").getAsInt();
		JsonObject h = item.getAsJsonObject("h");
		h.addProperty("nGLR", now.get() + 3_600_000L);
		h.addProperty("iBTLW", 7);
		file.addProperty("sessionStartTime", now.get() - 7_200_000L);
		file.addProperty("accumulatedSessionTimeMillis", 1_234L);
		Files.write(f, file.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
		return name;
	}

	private static SessionState withSlot(SessionState s, int item)
	{
		List<TrackedSlot> slots = new ArrayList<>(s.getSlots());
		slots.set(2, TrackedSlot.builder().index(2).id("t-live-1").itemId(item).buy(true).totalQty(10).listedPrice(100)
			.createdAt(1_797_000_000_000L).firstSeenAt(1_797_000_000_000L).filledQty(4).spent(400)
			.state(GrandExchangeOfferState.BUYING).lastActivityAt(1_797_000_001_000L).ticksToFirstFill(3).build());
		Map<Integer, LimitWindow> limits = new TreeMap<>(s.getLimits());
		limits.put(item, new LimitWindow(11, s.getLimits().get(item).getResetAt()));
		return s.toBuilder().slots(Collections.unmodifiableList(slots)).limits(Collections.unmodifiableMap(limits))
			.sessionMs(5_000).build();
	}

	private Path sessionFile() throws Exception
	{
		try (Stream<Path> s = Files.walk(root))
		{
			return s.filter(p -> p.getFileName().toString().equals("session.json") && p.getParent().getFileName().toString().equals(A))
				.findFirst().orElse(null);
		}
	}

	@Test
	public void seededOnceSavedWithTheLogoutAndReadBack() throws Exception
	{
		int[] item = new int[1];
		String name = seedWithLimits(501, item);
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(A, name, now.get());
		SessionState s = c.rt.loadSession(A).join();
		assertTrue(s.isSeeded());
		assertEquals(new LimitWindow(7, now.get() + 3_600_000L), s.getLimits().get(item[0]));
		assertEquals(Long.valueOf(now.get() - 7_200_000L), s.getSessionStart());
		assertEquals(1_234L, s.getSessionMs());

		SessionState changed = withSlot(s, item[0]);
		c.rt.saveSession(A, changed);
		now.addAndGet(60_000);
		long logout = now.get();
		c.rt.onLogout(A);
		c.rt.read(() -> null).join();
		Path f = sessionFile();
		assertNotNull("session.json written", f);
		@SuppressWarnings("deprecation")
		JsonObject j = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		assertEquals("the logout time kept beside the tracker's keys", logout, j.get(AccountRuntime.LAST_LOGOUT).getAsLong());
		assertEquals(logout, (long) c.rt.read(() -> c.rt.accountRuntime(A).lastLogoutAt()).join());
		close(c);

		Client d = client();
		settle();
		d.rt.onLogin(A, name, now.get());
		SessionState back = d.rt.loadSession(A).join();
		assertEquals(changed.getSlots(), back.getSlots());
		assertEquals("the seed isn't applied again", changed.getLimits(), back.getLimits());
		assertEquals(5_000L, back.getSessionMs());
		assertTrue(back.isSeeded());
		d.rt.onLogout(A);
		d.rt.read(() -> null).join();
	}

	/** A crash after a save: the file has the last state; a temp left by a write cut short never replaces it. */
	@Test
	public void crashKeepsTheLastSavedStateAndIgnoresALeftoverTemp() throws Exception
	{
		int[] item = new int[1];
		String name = seedWithLimits(502, item);
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(A, name, now.get());
		SessionState s = withSlot(c.rt.loadSession(A).join(), item[0]);
		await("session.json written under the player lease", () ->
		{
			c.rt.saveSession(A, s);
			c.rt.read(() -> null).join();
			try
			{
				Path f = sessionFile();
				return f != null && new String(Files.readAllBytes(f), StandardCharsets.UTF_8).contains("t-live-1");
			}
			catch (Exception e)
			{
				return false;
			}
		});
		Path f = sessionFile();
		// a write cut short by the crash: its temp file holds half a document, the real file is untouched
		Files.write(f.resolveSibling("session.json.5f3a.tmp"), "{\"slots\":[{\"id\":\"half".getBytes(StandardCharsets.UTF_8));
		crash(c);

		Client d = client();
		settle();
		d.rt.onLogin(A, name, now.get());
		SessionState back = d.rt.loadSession(A).join();
		assertEquals(s.getSlots(), back.getSlots());
		assertEquals(s.getLimits(), back.getLimits());
		d.rt.onLogout(A);
		d.rt.read(() -> null).join();
		assertFalse("the leftover temp was cleaned or ignored", new String(Files.readAllBytes(f), StandardCharsets.UTF_8).contains("half"));
	}

	/** An unreadable session.json never blocks the login: the tracker starts from what could be read. */
	@Test
	public void unreadableSessionStartsEmpty() throws Exception
	{
		int[] item = new int[1];
		String name = seedWithLimits(503, item);
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin(A, name, now.get());
		c.rt.onLogout(A);
		c.rt.read(() -> null).join();
		Path f = sessionFile();
		assertNotNull(f);
		Files.write(f, "{not json".getBytes(StandardCharsets.UTF_8));
		c.rt.onLogin(A, name, now.get());
		SessionState s = c.rt.loadSession(A).join();
		assertNotNull(s);
		assertEquals(8, s.getSlots().size());
		close(c);
	}
}
