package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.model.FlippingItem;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * The 1.x saves (WP1: the accountwide file only; account files are never written): copied on the client thread,
 * written on the plugin's IO thread, retried after a failure.
 */
public class DataHandlerSaveTest
{
	private Path dir;
	private FlippingPlugin plugin;
	private DataHandler data;
	private AccountWideData wide;
	private PluginIo io;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("v1-saves-");
		plugin = new FlippingPlugin();
		plugin.tradePersister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		data = new DataHandler(plugin);
		Map<String, AccountData> accounts = new HashMap<>();
		AccountData main = new AccountData();
		main.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "Main"));
		accounts.put("Main", main);
		AccountData alt = new AccountData();
		alt.getTrades().add(new FlippingItem(11802, "Armadyl godsword", 8, "Alt"));
		accounts.put("Alt", alt);
		set(data, "accountSpecificData", accounts);
		wide = new AccountWideData();
		wide.setDefaults();
		set(data, "accountWideData", wide);
		io = new PluginIo();
		set(plugin, "io", io);
	}

	@After
	public void tearDown() throws Exception
	{
		io.close().get(10, TimeUnit.SECONDS);
		try (Stream<Path> files = Files.walk(dir))
		{
			files.sorted((a, b) -> b.getNameCount() - a.getNameCount()).forEach(p -> p.toFile().delete());
		}
	}

	private String file(String name) throws Exception
	{
		Path p = dir.resolve(name + ".json");
		return Files.exists(p) ? new String(Files.readAllBytes(p), StandardCharsets.UTF_8) : "";
	}

	private boolean anyTmp() throws Exception
	{
		try (Stream<Path> files = Files.list(dir))
		{
			return files.anyMatch(p -> p.getFileName().toString().endsWith(".tmp"));
		}
	}

	@Test
	public void theSaveWritesTheCopyTakenWhenItWasQueued() throws Exception
	{
		CountDownLatch release = blockIo();
		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		data.markDataAsHavingChanged("Main");
		data.storeDataLater();
		String before = RuneLiteAPI.GSON.toJson(wide);
		// the client thread goes on changing the data while the write waits
		wide.getSections().add(new com.flippingutilities.model.Section("later"));
		release.countDown();
		io.close().get(10, TimeUnit.SECONDS);

		assertEquals("written as copied, not as changed later",
			RuneLiteAPI.GSON.toJsonTree(RuneLiteAPI.GSON.fromJson(before, AccountWideData.class)),
			RuneLiteAPI.GSON.toJsonTree(RuneLiteAPI.GSON.fromJson(file("accountwide"), AccountWideData.class)));
		assertEquals("an account file is never written", "", file("Main"));
		assertEquals("", file("Alt"));
	}

	@Test
	public void aFailedWriteIsRetriedAndLeavesNoTemporaryFile() throws Exception
	{
		// a directory where the file should go makes the replace fail
		Path blocker = dir.resolve("accountwide.json");
		Files.createDirectories(blocker);
		Files.write(blocker.resolve("keep"), new byte[]{1});

		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		data.storeData();
		assertFalse("no temporary file stays behind", anyTmp());

		Files.delete(blocker.resolve("keep"));
		Files.delete(blocker);
		data.storeData();
		assertFalse("still marked changed, so the next save wrote it", file("accountwide").isEmpty());
	}

	@Test
	public void ownWritesAreRecognisedOnce() throws Exception
	{
		data.markDataAsHavingChanged("Main");
		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		data.storeData();

		assertTrue(data.wasWrittenByThisClient("accountwide"));
		assertFalse("once", data.wasWrittenByThisClient("accountwide"));
		assertFalse("an account file isn't written, so it isn't this client's write", data.wasWrittenByThisClient("Main"));
		assertFalse("another client's write", data.wasWrittenByThisClient("Other"));
	}

	@Test
	public void readersKeepTheAccountsTheyWereGiven()
	{
		Map<String, AccountData> seen = data.accountsForSync();
		data.deleteAccount("Alt");
		assertTrue("a reader's map isn't changed under it", seen.containsKey("Alt"));
		assertFalse(data.accountsForSync().containsKey("Alt"));
		try
		{
			data.accountsForSync().put("x", new AccountData());
			fail("readers can't change the loaded accounts");
		}
		catch (UnsupportedOperationException expected)
		{
		}
	}

	/** Holds the IO thread until the returned latch is released. */
	private CountDownLatch blockIo() throws InterruptedException
	{
		CountDownLatch started = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		io.submit("blocking", () ->
		{
			started.countDown();
			try
			{
				release.await(10, TimeUnit.SECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
		});
		assertTrue(started.await(10, TimeUnit.SECONDS));
		return release;
	}

	private static void set(Object target, String name, Object value) throws Exception
	{
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}
}
