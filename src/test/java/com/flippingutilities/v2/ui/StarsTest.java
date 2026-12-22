package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.storage.v1.V1Favourites;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** Stars live in the sidebar state now: seeded once from the 1.x favourites, found by the GE search by their code. */
public class StarsTest
{
	private Path dir;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("stars-");
	}

	@After
	public void tearDown() throws Exception
	{
		try (Stream<Path> files = Files.walk(dir))
		{
			files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
		}
	}

	private void write(String name, String json) throws Exception
	{
		Files.write(dir.resolve(name), json.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	public void theFavouritesOfEvery1xFileAreRead() throws Exception
	{
		write("Main.json", "{\"accountId\":\"1\",\"trades\":[{\"id\":4151,\"name\":\"Abyssal whip\",\"h\":{\"sO\":[{\"p\":1}]},"
			+ "\"favorite\":true,\"favoriteCode\":\"w\"},{\"id\":560,\"favorite\":false},{\"id\":561,\"favorite\":true}],"
			+ "\"sessionStartTime\":1}");
		write("Alt.json", "{\"trades\":[{\"id\":4151,\"favorite\":true,\"favoriteCode\":\"other\"},{\"id\":11802,\"favorite\":true,"
			+ "\"favoriteCode\":\"\"}]}");
		// not accounts: never read
		write("accountwide.json", "{\"trades\":[{\"id\":1,\"favorite\":true}]}");
		write("x.special.json", "{\"trades\":[{\"id\":2,\"favorite\":true}]}");
		write("Main.backup.json", "{\"trades\":[{\"id\":3,\"favorite\":true}]}");
		write("broken.json", "{\"trades\":[{\"id\":");

		Map<Integer, String> fav = V1Favourites.read(Filepath.Unchecked.getRooted(dir));
		assertEquals(new HashSet<>(Arrays.asList(4151, 561, 11802)), fav.keySet());
		assertEquals("1", fav.get(561));
		assertEquals("an empty code is the default one", "1", fav.get(11802));
		assertTrue(fav.get(4151).equals("w") || fav.get(4151).equals("other"));
	}

	@Test
	public void starsAreSeededOnceAndSurviveTheSavedState()
	{
		SidebarViewState s = new SidebarViewState();
		Map<Integer, String> fav = new LinkedHashMap<>();
		fav.put(4151, "w");
		fav.put(561, "1");
		assertTrue(s.seedStars(fav));
		s.star(561, false);
		assertFalse("once: an unstar isn't undone by a second seed", s.seedStars(fav));
		assertFalse(s.getStarred().contains(561));
		assertEquals(new HashSet<>(Arrays.asList(4151)), s.starredWithCode("w"));
		assertTrue(s.starredWithCode("1").isEmpty());
		s.star(560, true);
		assertEquals("no code: the default one", new HashSet<>(Arrays.asList(560)), s.starredWithCode("1"));

		SidebarViewState back = SidebarViewState.fromJson(RuneLiteAPI.GSON, s.toJson(RuneLiteAPI.GSON));
		assertTrue(back.isStarsSeeded());
		assertEquals(s.getStarred(), back.getStarred());
		assertEquals("w", back.getStarCodes().get(4151));
		// read on the EDT and the client thread while the worker writes
		assertTrue(back.getStarred() instanceof ConcurrentHashMap.KeySetView);
		assertTrue(back.getStarCodes() instanceof ConcurrentHashMap);
		assertFalse(back.seedStars(fav));
	}

	@Test
	public void oldSavedStatesLoadWithoutStars()
	{
		SidebarViewState s = SidebarViewState.fromJson(RuneLiteAPI.GSON, "{\"tab\":\"profit\",\"starred\":null}");
		assertTrue(s.getStarred().isEmpty());
		assertFalse(s.isStarsSeeded());
		s.star(1, true);
		assertTrue(s.getStarred().contains(1));
	}

	@Test
	public void aSeedThatCouldntListThe1xFilesIsTriedAgain() throws Exception
	{
		assertNull("the folder couldn't be listed", V1Favourites.read(Filepath.Unchecked.getRooted(dir.resolve("missing"))));
		SidebarViewState state = new SidebarViewState();
		assertFalse(state.seedStars(null));
		assertFalse("not marked done", state.isStarsSeeded());

		write("Main.json", "{\"trades\":[{\"id\":4151,\"favorite\":true}]}");
		assertTrue(state.seedStars(V1Favourites.read(Filepath.Unchecked.getRooted(dir))));
		assertTrue(state.isStarsSeeded());
		assertTrue(state.getStarred().contains(4151));
	}
}
