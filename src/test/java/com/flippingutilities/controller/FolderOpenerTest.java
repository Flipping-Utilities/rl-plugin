package com.flippingutilities.controller;

import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import net.runelite.client.util.Filepath;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** 2.0 starts over a folder only once its options and the recipe catalog are read, and never over one left meanwhile. */
public class FolderOpenerTest
{
	private final ArrayDeque<Runnable> io = new ArrayDeque<>();
	private final ArrayDeque<Runnable> client = new ArrayDeque<>();
	private final List<String> steps = new ArrayList<>();
	private Filepath regular;
	private Filepath hardcore;
	private boolean broken;
	private FolderOpener opener;

	@Before
	public void setUp() throws Exception
	{
		regular = Filepath.Unchecked.getRooted(Files.createTempDirectory("regular-"));
		hardcore = Filepath.Unchecked.getRooted(Files.createTempDirectory("hardcore-"));
		opener = new FolderOpener(io::add, client::add, f ->
		{
			steps.add("options");
			if (broken)
			{
				throw new IllegalStateException("unreadable");
			}
			return null;
		}, () ->
		{
			steps.add("catalog");
			if (broken)
			{
				throw new IllegalStateException("broken");
			}
		});
	}

	private void open(Filepath folder)
	{
		opener.open(folder, (f, options) ->
		{
			assertNull(options);
			steps.add(f == regular ? "2.0 regular" : "2.0 hardcore");
		});
	}

	private static void run(ArrayDeque<Runnable> thread)
	{
		while (!thread.isEmpty())
		{
			thread.poll().run();
		}
	}

	@Test
	public void theCatalogIsReadBefore2Starts()
	{
		open(regular);
		assertEquals("nothing on the caller's thread", Collections.emptyList(), steps);
		run(io);
		assertEquals(Arrays.asList("options", "catalog"), steps);
		run(client);
		assertEquals(Arrays.asList("options", "catalog", "2.0 regular"), steps);
	}

	/** At the plugin's start the regular folder opens; a login on a hardcore world comes before it is read, or after. */
	@Test
	public void theLastFolderAskedForIsTheOneOpened()
	{
		open(regular);
		open(hardcore);
		run(io);
		run(client);
		assertEquals("2.0 hardcore", steps.get(steps.size() - 1));
		assertTrue(!steps.contains("2.0 regular"));

		steps.clear();
		open(regular);
		run(io);
		open(hardcore);
		run(client);
		assertTrue("read, but left before the client thread got to it", !steps.contains("2.0 regular"));
		run(io);
		run(client);
		assertEquals("2.0 hardcore", steps.get(steps.size() - 1));
	}

	@Test
	public void turnedOffMeanwhileNothingStarts()
	{
		open(regular);
		run(io);
		opener.cancel();
		run(client);
		assertEquals(Arrays.asList("options", "catalog"), steps);
	}

	@Test
	public void offersAreRecordedWithoutOptionsOrACatalog()
	{
		broken = true;
		open(regular);
		run(io);
		run(client);
		assertEquals("2.0 regular", steps.get(steps.size() - 1));
	}

	/** A folder whose options couldn't be read gets them later, unless another one was opened meanwhile. */
	@Test
	public void theOptionsAreReadAgain() throws Exception
	{
		boolean[] readable = {false};
		com.google.gson.Gson gson = net.runelite.http.api.RuneLiteAPI.GSON;
		FolderOpener o = new FolderOpener(io::add, client::add, f ->
		{
			if (!readable[0])
			{
				throw new IllegalStateException("held by another program");
			}
			return com.flippingutilities.v2.settings.ProfileOptions.load(f, gson, null);
		}, () -> { });
		List<Object> used = new ArrayList<>();
		o.open(regular, (f, options) -> used.add(options));
		run(io);
		run(client);
		assertEquals("without options", Collections.singletonList(null), used);
		o.retryOptions(used::add);
		run(client);
		assertEquals("still unreadable", 1, used.size());
		readable[0] = true;
		o.retryOptions(used::add);
		o.open(hardcore, (f, options) -> used.add("hardcore " + (options != null)));
		run(client);
		run(io);
		run(client);
		assertEquals("the regular folder's aren't the hardcore one's", Arrays.asList(null, "hardcore true"), used);

		readable[0] = false;
		o.open(regular, (f, options) -> used.add(options));
		run(io);
		run(client);
		readable[0] = true;
		o.retryOptions(used::add);
		run(client);
		assertTrue(used.get(used.size() - 1) instanceof com.flippingutilities.v2.settings.ProfileOptions);
		o.retryOptions(used::add);
		run(client);
		assertEquals("once", 4, used.size());
	}
}
