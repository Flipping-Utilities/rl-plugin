package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.storage.StarStore.Star;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class StarStoreTest
{
	private static final String MAIN = "111";
	private static final int WHIP = 4151;
	private static final int RUNE = 561;
	private static final Star WHIP_STAR = new Star("Abyssal whip", "w");

	@Rule
	public TemporaryFolder tmp = new TemporaryFolder();
	private Path root;

	@Before
	public void setUp()
	{
		root = tmp.getRoot().toPath();
	}

	/** A client starting on the profile. */
	private StarStore open() throws IOException
	{
		return open(root);
	}

	private static StarStore open(Path root) throws IOException
	{
		StarStore s = new StarStore(Filepath.Unchecked.getRooted(root));
		s.refresh();
		return s;
	}

	private static void set(StarStore s, String account, int item, Star star) throws IOException
	{
		s.set(Collections.singletonList(account), item, id -> star, id -> Collections.emptyMap());
	}

	@Test
	public void starsAndCodesSurviveARestart() throws Exception
	{
		StarStore s = open();
		assertNull("not taken over from 1.x yet", s.of(MAIN));
		s.fill(MAIN, null, Collections.singletonMap(WHIP, WHIP_STAR));
		set(s, MAIN, RUNE, new Star("Nature rune", "1"));
		Map<Integer, Star> again = open().of(MAIN);
		assertEquals(WHIP_STAR, again.get(WHIP));
		assertEquals(new Star("Nature rune", "1"), again.get(RUNE));
		try (Stream<Path> files = Files.list(root))
		{
			assertEquals("nothing 1.x would take for an account", Collections.singletonList("accounts"),
				files.map(f -> f.getFileName().toString()).collect(Collectors.toList()));
		}
	}

	@Test
	public void anAccountIsFilledOnceSoARemovedStarStaysRemoved() throws Exception
	{
		StarStore s = open();
		s.fill(MAIN, null, Collections.singletonMap(WHIP, WHIP_STAR));
		set(s, MAIN, WHIP, null);
		StarStore again = open();
		again.fill(MAIN, null, Collections.singletonMap(WHIP, WHIP_STAR));
		assertTrue(again.of(MAIN).isEmpty());
		// also when 1.x had no star at all at the first fill
		again.fill("222", null, Collections.emptyMap());
		StarStore third = open();
		third.fill("222", null, Collections.singletonMap(WHIP, WHIP_STAR));
		assertTrue(third.of("222").isEmpty());
	}

	@Test
	public void anEditBeforeTheFillKeepsThe1xStars() throws Exception
	{
		StarStore s = open();
		s.set(Collections.singletonList(MAIN), RUNE, id -> new Star("Nature rune", "1"), id -> Collections.singletonMap(WHIP, WHIP_STAR));
		assertEquals(2, open().of(MAIN).size());
	}

	@Test
	public void starsSetUnderANameMoveToTheAccountAtItsLogin() throws Exception
	{
		StarStore s = open();
		set(s, "Pak hem", RUNE, new Star("Nature rune", "1"));
		s.fill(MAIN, "Pak hem", Collections.singletonMap(WHIP, WHIP_STAR));
		assertEquals(Collections.singleton(RUNE), open().of(MAIN).keySet());
		assertNull(open().of("Pak hem"));
	}

	@Test
	public void clientsOnOneProfileKeepEachOthersStars() throws Exception
	{
		StarStore a = open();
		StarStore b = open();
		set(a, MAIN, WHIP, WHIP_STAR);
		set(b, MAIN, RUNE, new Star("Nature rune", "1"));
		assertEquals("b edited what a had written", 2, b.of(MAIN).size());
		long before = a.version();
		a.refresh();
		assertEquals(2, a.of(MAIN).size());
		assertTrue(a.version() != before);
		before = a.version();
		a.refresh();
		assertEquals("unchanged", before, a.version());

		List<StarStore> clients = Arrays.asList(open(), open(), open(), open());
		CompletableFuture<?>[] edits = new CompletableFuture<?>[clients.size()];
		for (int c = 0; c < edits.length; c++)
		{
			int n = c;
			edits[c] = CompletableFuture.runAsync(() ->
			{
				try
				{
					for (int i = 0; i < 10; i++)
					{
						set(clients.get(n), "333", 1000 * n + i, new Star(null, "1"));
					}
				}
				catch (IOException e)
				{
					throw new java.io.UncheckedIOException(e);
				}
			});
		}
		CompletableFuture.allOf(edits).join();
		assertEquals(40, open().of("333").size());
	}

	@Test
	public void theHardcoreFolderHasItsOwnStars() throws Exception
	{
		set(open(), MAIN, WHIP, WHIP_STAR);
		assertNull(open(Files.createDirectories(root.resolve("hc"))).of(MAIN));
	}

	@Test
	public void aBrokenFileIsKeptAside() throws Exception
	{
		set(open(), MAIN, WHIP, WHIP_STAR);
		Path file = root.resolve("accounts").resolve(StarStore.FILE);
		Files.write(file, "{\"v\":1,\"accounts\":{\"111\":[".getBytes(StandardCharsets.UTF_8));
		StarStore s = open();
		assertNull(s.of(MAIN));
		assertFalse(Files.exists(file));
		try (Stream<Path> files = Files.list(root.resolve("accounts")))
		{
			assertEquals(1, files.filter(f -> f.getFileName().toString().startsWith(StarStore.FILE + ".unreadable-")).count());
		}
		set(s, MAIN, RUNE, new Star(null, "1"));
		assertEquals(Collections.singletonMap(RUNE, new Star(null, "1")), open().of(MAIN));
	}

	@Test
	public void aNewerBuildsFileIsNeverOverwritten() throws Exception
	{
		Path file = Files.createDirectories(root.resolve("accounts")).resolve(StarStore.FILE);
		byte[] newer = "{\"v\":2,\"stars\":[]}".getBytes(StandardCharsets.UTF_8);
		Files.write(file, newer);
		StarStore s = new StarStore(Filepath.Unchecked.getRooted(root));
		try
		{
			set(s, MAIN, WHIP, WHIP_STAR);
			throw new AssertionError("written");
		}
		catch (IOException e)
		{
			assertTrue(e.getMessage(), e.getMessage().contains("newer version"));
		}
		assertTrue(Arrays.equals(newer, Files.readAllBytes(file)));
	}
}
