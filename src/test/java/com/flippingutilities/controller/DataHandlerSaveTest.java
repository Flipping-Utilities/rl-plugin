package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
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
 * The 1.x saves: copied on the client thread, written on the plugin's IO thread, retried after a failure, and never
 * landing after 2.0 took a file.
 */
public class DataHandlerSaveTest
{
	private Path dir;
	private FlippingPlugin plugin;
	private DataHandler data;
	private AccountData main;
	private PluginIo io;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("v1-saves-");
		plugin = new FlippingPlugin();
		plugin.tradePersister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		data = new DataHandler(plugin);
		Map<String, AccountData> accounts = new HashMap<>();
		main = new AccountData();
		main.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "Main"));
		accounts.put("Main", main);
		AccountData alt = new AccountData();
		alt.getTrades().add(new FlippingItem(11802, "Armadyl godsword", 8, "Alt"));
		accounts.put("Alt", alt);
		set(data, "accountSpecificData", accounts);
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
		data.markDataAsHavingChanged("Main");
		data.storeDataLater();
		// the client thread goes on changing the account while the write waits
		main.getTrades().add(new FlippingItem(560, "Death rune", 25000, "Main"));
		release.countDown();
		io.close().get(10, TimeUnit.SECONDS);

		String saved = file("Main");
		assertTrue(saved.contains("4151"));
		assertFalse("written as copied, not as changed later", saved.contains("\"id\":560"));
		assertEquals("only the changed account is written", "", file("Alt"));
	}

	@Test
	public void aFailedWriteIsRetriedAndLeavesNoTemporaryFile() throws Exception
	{
		// a directory where the file should go makes the replace fail
		Path blocker = dir.resolve("Main.json");
		Files.createDirectories(blocker);
		Files.write(blocker.resolve("keep"), new byte[]{1});

		data.markDataAsHavingChanged("Main");
		data.storeData();
		assertFalse("no temporary file stays behind", anyTmp());

		Files.delete(blocker.resolve("keep"));
		Files.delete(blocker);
		data.storeData();
		assertTrue("the account was still marked changed, so the next save wrote it", file("Main").contains("4151"));
	}

	@Test
	public void aQueuedCopyIsWrittenBeforeTwoPointOTakesTheFileAndNeverAfter() throws Exception
	{
		CountDownLatch release = blockIo();
		data.markDataAsHavingChanged("Main");
		data.storeDataLater();

		data.handOver("Main");
		assertTrue("the hand-over wrote 1.x's queued copy", file("Main").contains("4151"));
		// 2.0 now writes the file
		Files.write(dir.resolve("Main.json"), "2.0".getBytes(StandardCharsets.UTF_8));

		release.countDown();
		io.close().get(10, TimeUnit.SECONDS);
		assertEquals("the queued write didn't land after the hand-over", "2.0", file("Main"));
	}

	@Test
	public void ownWritesAreRecognisedPerFileOnce() throws Exception
	{
		data.markDataAsHavingChanged("Main");
		data.markDataAsHavingChanged("Alt");
		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		set(data, "accountWideData", new com.flippingutilities.model.AccountWideData());
		data.storeData();

		assertTrue(data.wasWrittenByThisClient("Main"));
		assertTrue("both accounts saved at once are this client's", data.wasWrittenByThisClient("Alt"));
		assertTrue(data.wasWrittenByThisClient("accountwide"));
		assertFalse("once", data.wasWrittenByThisClient("Main"));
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

	@Test
	public void aDeletedAccountIsNotWrittenAgain() throws Exception
	{
		data.markDataAsHavingChanged("Alt");
		data.deleteAccount("Alt");
		data.storeData();
		assertEquals("", file("Alt"));
	}

	@Test
	public void theCopyHoldsEveryFieldTheFileHolds() throws Exception
	{
		AccountData live = fullAccount();
		for (Field f : AccountData.class.getDeclaredFields())
		{
			if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || java.lang.reflect.Modifier.isTransient(f.getModifiers()))
			{
				continue;
			}
			f.setAccessible(true);
			Object v = f.get(live);
			// a field added to AccountData must be set here, and copied by DataHandler.copyForSave
			assertNotNull("set " + f.getName() + " in fullAccount()", v);
			if (v instanceof Number)
			{
				assertNotEquals("set " + f.getName() + " in fullAccount()", 0L, ((Number) v).longValue());
			}
		}

		AccountData copy = DataHandler.copyForSave(live, plugin.tradePersister);
		plugin.tradePersister.writeToFile("Live", live);
		plugin.tradePersister.writeToFile("Copy", copy);
		String written = file("Live");
		assertEquals("the copy writes the same file", written, file("Copy"));

		// the client thread changes everything while the copy waits for the io thread
		live.getTrades().get(0).getHistory().getCompressedOfferEvents().get(0).setPrice(1);
		live.getTrades().add(new FlippingItem(560, "Death rune", 25000, "Main"));
		live.getLastOffers().put(3, offer("late"));
		live.getSync().markDirty("late");
		live.getSlotTimers().get(0).tradeStartTime = Instant.EPOCH;
		live.getRecipeFlipGroups().get(0).getRecipeFlips().clear();
		plugin.tradePersister.writeToFile("Copy", copy);
		assertEquals("nothing of the original is shared", written, file("Copy"));
	}

	private static AccountData fullAccount() throws Exception
	{
		Instant precise = Instant.ofEpochSecond(1_700_000_000L, 123_456_789);
		AccountData a = new AccountData();
		a.setVersion(AccountData.CURRENT_VERSION);
		a.getLastOffers().put(0, offer("slot0"));
		FlippingItem whip = new FlippingItem(4151, "Abyssal whip", 70, "Main");
		whip.getHistory().getCompressedOfferEvents().add(offer("buy1"));
		Field refresh = whip.getHistory().getClass().getDeclaredField("nextGeLimitRefresh");
		refresh.setAccessible(true);
		refresh.set(whip.getHistory(), precise);
		whip.setFavorite(true);
		a.getTrades().add(whip);
		a.setSessionStartTime(precise);
		a.setAccumulatedSessionTimeMillis(12345);
		a.setLastSessionTimeUpdate(precise);
		java.util.List<com.flippingutilities.ui.widgets.SlotActivityTimer> timers = new java.util.ArrayList<>();
		com.flippingutilities.ui.widgets.SlotActivityTimer timer = new com.flippingutilities.ui.widgets.SlotActivityTimer(null, null, 0);
		timer.tradeStartTime = precise;
		timer.currentOffer = offer("slot0");
		timers.add(timer);
		a.setSlotTimers(timers);
		com.flippingutilities.model.RecipeFlipGroup group = new com.flippingutilities.model.RecipeFlipGroup("decant");
		Map<Integer, Map<String, com.flippingutilities.model.PartialOffer>> inputs = new HashMap<>();
		inputs.put(4151, new HashMap<>(java.util.Collections.singletonMap("buy1",
			new com.flippingutilities.model.PartialOffer("buy1", 1))));
		group.getRecipeFlips().add(new com.flippingutilities.model.RecipeFlip(precise, new HashMap<>(), inputs, 5));
		a.getRecipeFlipGroups().add(group);
		a.setLastStoredAt(precise);
		a.setLastModifiedAt(precise);
		a.setAccountId("123");
		a.getSync().markDirty("buy1");
		a.getSync().setBackfilledFor("user");
		return a;
	}

	private static com.flippingutilities.model.OfferEvent offer(String id)
	{
		com.flippingutilities.model.OfferEvent o = new com.flippingutilities.model.OfferEvent();
		o.setUuid(id);
		o.setItemId(4151);
		o.setBuy(true);
		o.setPrice(1_500_000);
		o.setCurrentQuantityInTrade(1);
		o.setTotalQuantityInTrade(1);
		o.setTime(Instant.ofEpochSecond(1_700_000_000L, 987_654_321));
		o.setState(net.runelite.api.GrandExchangeOfferState.BOUGHT);
		o.setNote("note");
		return o;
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
