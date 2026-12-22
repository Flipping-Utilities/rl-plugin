package com.flippingutilities.v2.settings;

import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.OptionMigration;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/** accountwide.json edited as a tree: unknown fields survive, clients sharing the folder merge their changes. */
public class ProfileOptionsTest
{
	private static final Gson GSON = new Gson();
	private Path dir;
	private Filepath root;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("profile-options-");
		root = Filepath.Unchecked.getRooted(dir);
	}

	@After
	public void tearDown() throws Exception
	{
		try (Stream<Path> files = Files.walk(dir))
		{
			files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
		}
	}

	private JsonObject file() throws Exception
	{
		return new JsonParser().parse(new String(Files.readAllBytes(dir.resolve("accountwide.json")), StandardCharsets.UTF_8))
			.getAsJsonObject();
	}

	private void write(String json) throws Exception
	{
		Files.write(dir.resolve("accountwide.json"), json.getBytes(StandardCharsets.UTF_8));
	}

	@Test
	public void aNewFolderGetsTheDefaultOptions() throws Exception
	{
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		assertEquals(OptionMigration.defaults().size(), p.options().size());
		assertTrue("the defaults are saved", file().has(ProfileOptions.OPTIONS));
		assertNull("no insta options to migrate", p.takeInstaMigrationNotice());
	}

	@Test
	public void editsKeepTheFieldsThisVersionDoesntKnow() throws Exception
	{
		write("{\"options\":[{\"key\":\"o\",\"property\":\"undercut\",\"modifier\":\"+0\",\"isQuantityOption\":false}],"
			+ "\"shouldAddV2Options\":false,\"shouldMakeNewAdditions\":false,"
			+ "\"jwt\":\"abc\",\"fromTheFuture\":{\"nested\":[1,2,3]},\"enhancedSlots\":false}");
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		assertEquals(1, p.options().size());
		assertFalse("nothing to fill in: nothing written", p.hasUnsavedChanges());

		List<Option> edited = new ArrayList<>(p.options());
		edited.add(new Option("x", Option.WIKI_BUY, "+5", false));
		p.setOptions(edited);
		p.put("customRecipes", new ArrayList<>());

		JsonObject f = file();
		assertEquals(2, f.getAsJsonArray("options").size());
		assertEquals("abc", f.get("jwt").getAsString());
		assertEquals(3, f.getAsJsonObject("fromTheFuture").getAsJsonArray("nested").size());
		assertFalse(f.get("enhancedSlots").getAsBoolean());

		ProfileOptions back = ProfileOptions.load(root, GSON, null);
		assertEquals(p.options(), back.options());
		assertEquals("+5", back.options().get(1).getModifier());
	}

	@Test
	public void optionsHandedOutAreCopies()
	{
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		try
		{
			p.options().add(new Option("z", Option.WIKI_BUY, "+0", false));
			fail("immutable");
		}
		catch (UnsupportedOperationException expected)
		{
		}
		String before = p.options().get(0).getModifier();
		p.options().get(0).setModifier("+999");
		assertEquals(before, ProfileOptions.load(root, GSON, null).options().get(0).getModifier());
	}

	@Test
	public void twoClientsKeepEachOthersChanges() throws Exception
	{
		ProfileOptions a = ProfileOptions.load(root, GSON, null);
		ProfileOptions b = ProfileOptions.load(root, GSON, null);
		a.put("fromA", 1);
		b.put("fromB", 2);
		JsonObject f = file();
		assertEquals(1, f.get("fromA").getAsInt());
		assertEquals("b's save kept a's change", 2, f.get("fromB").getAsInt());
		assertEquals("b took in a's change at its save", 1, b.raw("fromA").getAsInt());

		assertTrue(a.reloadIfChanged());
		assertEquals(2, a.raw("fromB").getAsInt());
		assertFalse("nothing new", a.reloadIfChanged());
	}

	@Test
	public void concurrentSavesFromManyClientsLoseNothing() throws Exception
	{
		int clients = 4;
		int each = 25;
		ExecutorService pool = Executors.newFixedThreadPool(clients);
		List<ProfileOptions> all = new ArrayList<>();
		for (int c = 0; c < clients; c++)
		{
			all.add(ProfileOptions.load(root, GSON, pool));
		}
		CountDownLatch go = new CountDownLatch(1);
		List<Future<?>> done = new ArrayList<>();
		for (int c = 0; c < clients; c++)
		{
			ProfileOptions p = all.get(c);
			int id = c;
			done.add(Executors.newSingleThreadExecutor().submit(() ->
			{
				go.await();
				for (int i = 0; i < each; i++)
				{
					p.put("k" + id + "_" + i, i);
				}
				return null;
			}));
		}
		go.countDown();
		for (Future<?> f : done)
		{
			f.get(30, TimeUnit.SECONDS);
		}
		pool.shutdown();
		assertTrue(pool.awaitTermination(30, TimeUnit.SECONDS));
		for (ProfileOptions p : all)
		{
			p.save(); // whatever a queued save left behind
		}

		JsonObject f = file();
		for (int c = 0; c < clients; c++)
		{
			for (int i = 0; i < each; i++)
			{
				assertTrue("k" + c + "_" + i, f.has("k" + c + "_" + i));
			}
		}
		assertEquals(OptionMigration.defaults().size(), f.getAsJsonArray("options").size());
	}

	@Test
	public void aStaleClassicViewDoesntUndo20sChanges()
	{
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		p.put("x", 1);
		p.put("y", 1);
		JsonObject base = p.tree();
		p.put("y", 2); // 2.0 changed y after the classic view was decoded
		JsonObject legacy = base.deepCopy();
		legacy.addProperty("x", 3); // the classic UI changed x
		assertTrue(p.absorb(legacy, base));
		assertEquals(3, p.raw("x").getAsInt());
		assertEquals("unchanged in the classic view: 2.0's value stays", 2, p.raw("y").getAsInt());
		assertFalse("nothing new the second time", p.absorb(legacy, legacy));
	}

	@Test
	public void theInstaNoticeIsShownOnce() throws Exception
	{
		write("{\"options\":[{\"key\":\"o\",\"property\":\"undercut\",\"modifier\":\"+0\",\"isQuantityOption\":false}],"
			+ "\"pendingInstaMigrationNotice\":true,\"instaMigrationNotice\":\"hello\"}");
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		assertEquals("hello", p.takeInstaMigrationNotice());
		assertNull(p.takeInstaMigrationNotice());
		assertNull("saved", ProfileOptions.load(root, GSON, null).takeInstaMigrationNotice());
	}

	@Test
	public void anUnreadableFileIsReplacedByEverythingKnown() throws Exception
	{
		ProfileOptions p = ProfileOptions.load(root, GSON, null);
		write("{not json");
		p.put("after", 1);
		JsonObject f = file();
		assertTrue(f.has("after"));
		assertTrue("not only the changed key", f.has(ProfileOptions.OPTIONS));
	}
}
