package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.storage.StarStore.Star;
import com.flippingutilities.v2.storage.v1.V1Favourites;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Stars over a running 2.0: each account's 1.x favourites and their GE search codes are taken over from its file once,
 * and what any client stars afterwards is there after a restart ({@code StarStoreTest} covers the file itself).
 */
public class StarsTest extends MultiClientFixture
{
	static final String A = "9801", B = "9802";
	static final Set<String> BOTH = new HashSet<>(Arrays.asList(A, B));

	private int item;

	/** A v1 file whose only favourite is its first item, under {@code code} (null: no favourite). */
	private String seedStarred(long seed, String hash, String code) throws Exception
	{
		String name = seed(seed, 10, hash);
		Path f = root.resolve(name + ".json");
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(f), StandardCharsets.UTF_8)).getAsJsonObject();
		JsonObject first = o.getAsJsonArray("trades").get(0).getAsJsonObject();
		item = first.get("id").getAsInt();
		o.getAsJsonArray("trades").forEach(i -> i.getAsJsonObject().remove("favorite"));
		first.addProperty("favorite", code != null);
		first.addProperty("favoriteCode", code == null ? "1" : code);
		Files.write(f, o.toString().getBytes(StandardCharsets.UTF_8));
		v1MayChange(f);
		return name;
	}

	private static Stars over(Client c)
	{
		Stars s = new Stars(() -> c.rt, Runnable::run);
		s.runtimeChanged();
		return s;
	}

	@Test
	public void theFavouritesOfA1xFileAreRead() throws Exception
	{
		Map<Integer, Star> fav = new LinkedHashMap<>();
		V1Favourites.read(new StringReader("{\"accountId\":\"1\",\"trades\":[{\"id\":4151,\"name\":\"Abyssal whip\",\"h\":{\"sO\":[{\"p\":1}]},"
			+ "\"favorite\":true,\"favoriteCode\":\"w\"},{\"id\":560,\"favorite\":false},{\"id\":561,\"favorite\":true},"
			+ "{\"id\":11802,\"favorite\":true,\"favoriteCode\":\"\"}],\"sessionStartTime\":1}"), fav);
		assertEquals(new HashSet<>(Arrays.asList(4151, 561, 11802)), fav.keySet());
		assertEquals(new Star("Abyssal whip", "w"), fav.get(4151));
		assertEquals("no code, or an empty one: the default", StarStore.DEFAULT_CODE, fav.get(561).getCode());
		assertEquals(StarStore.DEFAULT_CODE, fav.get(11802).getCode());
	}

	@Test
	public void favouritesAndCodesComeFrom1xOnceAndSurviveARestart() throws Exception
	{
		String a = seedStarred(801, A, "w");
		int starredIn1x = item;
		String b = seedStarred(802, B, null);
		Client c = client();
		awaitUpgraded(c, a);
		awaitUpgraded(c, b);
		Stars s = over(c);
		assertEquals(Collections.singleton(starredIn1x), s.starred(Collections.singleton(A)));
		assertEquals("its quick-search code", Collections.singleton(starredIn1x), s.withCode(A, "w"));
		assertTrue(s.withCode(A, "1").isEmpty());
		assertTrue("each account has its own", s.starred(Collections.singleton(B)).isEmpty());

		// a new star on both accounts, and the 1.x one removed
		s.set(BOTH, 30_001, "New one", true);
		s.set(Collections.singleton(A), starredIn1x, null, false);
		assertEquals(Collections.singleton(30_001), s.starred(BOTH));
		assertEquals(Collections.singleton(30_001), s.withCode(B, "1"));
		close(c);

		Client again = client();
		again.rt.read(() -> null).join();
		Stars t = over(again);
		assertEquals("a removed star stays removed, whatever the 1.x file says", Collections.singleton(30_001), t.starred(Collections.singleton(A)));
		assertEquals(Collections.singleton(30_001), t.starred(Collections.singleton(B)));
	}

	@Test
	public void anUndoPutsTheCodeBack() throws Exception
	{
		String a = seedStarred(803, A, "w");
		Client c = client();
		awaitUpgraded(c, a);
		Stars s = over(c);
		s.set(Collections.singleton(A), item, null, false).run();
		assertEquals(Collections.singleton(item), s.withCode(A, "w"));
		s.set(Collections.singleton(A), 30_001, "New one", true).run();
		assertEquals(Collections.singleton(item), s.starred(Collections.singleton(A)));
	}

	@Test
	public void twoClientsSeeEachOthersStars() throws Exception
	{
		String a = seedStarred(804, A, null);
		Client one = client();
		awaitUpgraded(one, a);
		Client two = client();
		settle();
		Stars s = over(one);
		Stars t = over(two);
		s.set(Collections.singleton(A), 1, "one", true);
		t.set(Collections.singleton(A), 2, "two", true);
		long before = s.version();
		s.refresh();
		assertTrue(s.version() != before);
		assertEquals(new HashSet<>(Arrays.asList(1, 2)), s.starred(Collections.singleton(A)));
		assertEquals("what one starred wasn't written over", new HashSet<>(Arrays.asList(1, 2)), t.starred(Collections.singleton(A)));
	}
}
