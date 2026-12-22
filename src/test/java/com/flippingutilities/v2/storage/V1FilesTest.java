package com.flippingutilities.v2.storage;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Files;
import java.nio.file.Files;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static com.flippingutilities.v2.storage.TestRecords.*;
import static org.junit.Assert.*;

public class V1FilesTest
{
	/** Deletes the temp folders each test creates. */
	@org.junit.Rule
	public final TempDirs tempDirs = new TempDirs();

	private final AtomicLong clock = new AtomicLong(T0 + 30 * DAY);

	private static AccountData account(String accountId, String... uuids)
	{
		AccountData d = new AccountData();
		FlippingItem item = new FlippingItem(100, "Item", 100, "x");
		d.getTrades().add(item);
		long t = T0;
		for (String u : uuids)
		{
			item.getHistory().getCompressedOfferEvents().add(new OfferEvent(u, true, 100, 5, 10, Instant.ofEpochMilli(t
				+= DAY), 1, GrandExchangeOfferState.BOUGHT, 1, 1, 5, null, false, "x", null, 10, 0, null));
		}
		d.setAccountId(accountId);
		return d;
	}

	private static void write(Filepath root, String name, AccountData d) throws Exception
	{
		new TradePersister(RuneLiteAPI.GSON, root).writeToFile(name, d);
	}

	private static Map<String, TradeRecord> trades(AccountStore s) throws Exception
	{
		Map<String, TradeRecord> m = new HashMap<>();
		s.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				m.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
			}
		});
		return m;
	}

	@Test
	public void scanListsAccountFilesLike1xWithTheirLinks() throws Exception
	{
		Filepath root = tempRoot("v1files");
		write(root, "Alpha", account("111", "a1", "a2"));
		write(root, "Beta", account(null, "b1"));
		Files.write(path(root).resolve("accountwide.json"), "{}".getBytes());
		Files.write(path(root).resolve("Alpha.backup.json"), "{}".getBytes());
		Files.write(path(root).resolve("backupcheckpoints.special.json"), "{}".getBytes());
		Files.write(path(root).resolve("notes.txt"), "x".getBytes());
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			List<V1Files.Candidate> c = V1Files.scan(p);
			assertEquals(2, c.size());
			assertEquals("Alpha.json", c.get(0).getFile());
			assertEquals("111", c.get(0).getAccountId());
			assertNull(c.get(1).getAccountId());
			assertFalse(c.get(0).isClaimed());

			assertEquals("Alpha.json", V1Files.unclaimedFor(p, "111", "Renamed").getFile());
			assertEquals("Beta.json", V1Files.unclaimedFor(p, "222", "beta").getFile());
			assertNull("Alpha records another account", V1Files.unclaimedFor(p, "222", "Alpha"));

			ConversionReport r = V1Files.attach(p, "Alpha.json", "111", "Alpha", "osrs", RuneLiteAPI.GSON);
			assertEquals(2, r.tradesWritten);
		}
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			V1Files.Candidate alpha = V1Files.scan(p).get(0);
			assertEquals("111", alpha.getLinkedTo());
			assertNull(V1Files.unclaimedFor(p, "111", "Alpha"));
			try
			{
				V1Files.attach(p, "Alpha.json", "333", "Alpha", "osrs", RuneLiteAPI.GSON);
				fail("linked to another account");
			}
			catch (java.io.IOException expected)
			{
			}
		}
		// listing never writes at the game root (1.x would take any new *.json there for an account)
		assertEquals(Arrays.asList("Alpha.backup.json", "Alpha.json", "Beta.json", "accounts", "accountwide.json",
			"backupcheckpoints.special.json", "notes.txt"), sortedNames(root));
	}

	/**
	 * 1.x lists every {@code *.json} at the game root as an account, so every file the plugin writes there must fail
	 * {@link V1Files#isAccountFile} (a {@code selfcheck.json} once showed up as a phantom account). A new game-root
	 * file belongs in this list.
	 */
	@Test
	public void noFileThePluginWritesAtTheGameRootLooksLikeAnAccount() throws Exception
	{
		Filepath root = tempRoot("gameroot");
		List<String> written = Arrays.asList(
			com.flippingutilities.v2.selfcheck.SelfCheckState.FILE,
			com.flippingutilities.v2.recipes.RecipeCatalogService.CACHE_FILE,
			com.flippingutilities.v2.recipes.RecipeCatalogService.META_FILE,
			com.flippingutilities.sync.SiteSession.FILE_NAME + ".json", // TradePersister.writeToFile adds .json
			"sync-state.special.json", // sync v1's pull cursor, left by older builds
			"backupcheckpoints.special.json", // TradePersister
			"accountwide.json", // TradePersister.writeAccountWideData
			"Zezima.backup.json"); // DataHandler's pre-change backups
		for (String name : written)
		{
			Files.write(path(root).resolve(name), "{}".getBytes());
			assertFalse(name, V1Files.isAccountFile(root.joinSegment(name), name));
		}
		// and v2's files live under accounts/, a folder
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			p.account("123").tryAcquireLease();
		}
		assertFalse(V1Files.isAccountFile(root.joinSegment(ProfileStore.ACCOUNTS_DIR), ProfileStore.ACCOUNTS_DIR));
		write(root, "Zezima", account(null, "z1"));
		assertTrue("the rule still finds real accounts", V1Files.isAccountFile(root.joinSegment("Zezima.json"), "Zezima.json"));
	}

	private static List<String> sortedNames(Filepath root) throws Exception
	{
		try (java.util.stream.Stream<java.nio.file.Path> s = Files.list(path(root)))
		{
			List<String> names = new java.util.ArrayList<>();
			s.forEach(x -> names.add(x.getFileName().toString()));
			names.sort(String::compareTo);
			return names;
		}
	}

	@Test
	public void attachToAnAccountWithAJournalImportsWithoutDeleting() throws Exception
	{
		Filepath root = tempRoot("v1files");
		write(root, "Main", account("111", "m1", "m2", "m3"));
		write(root, "OldName", account(null, "m2", "o1"));
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			V1Converter.convert(p, "Main.json", "111", "Main", "osrs", null);
		}
		String oldSha;
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			oldSha = V1Converter.sha256(root.joinSegment("OldName.json"));
			AccountStore s = p.account("111");
			assertTrue(s.tryAcquireLease());
			// Main.json is still dual-written: OldName.json is imported once, unlinked
			ConversionReport r = V1Files.attach(p, "OldName.json", "111", "Main", "osrs", RuneLiteAPI.GSON);
			assertEquals(1, r.newTrades);
			assertEquals(0, r.deletions);
			Map<String, TradeRecord> t = trades(s);
			assertEquals(4, t.size());
			assertTrue(t.values().stream().noneMatch(TradeRecord::isDeleted));
			assertEquals("Main.json", s.state().v1().get("file").getAsString());
			assertTrue(s.state().section("imports").has("OldName.json"));
			// the imported trade reaches the dual-written file
			assertTrue(new com.flippingutilities.v2.storage.v1.V1Sync(s, root, RuneLiteAPI.GSON).writeNow(false));
			assertTrue(new String(Files.readAllBytes(path(root).resolve("Main.json"))).contains("\"o1\""));
		}
		assertEquals("attaching never writes the attached file", oldSha,
			V1Converter.sha256(root.joinSegment("OldName.json")));
	}

	@Test
	public void attachAfterConfirmationLinksAndImports() throws Exception
	{
		Filepath root = tempRoot("v1files");
		write(root, "Main", account("111", "m1"));
		write(root, "Found", account("111", "f1", "f2"));
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			V1Converter.convert(p, "Main.json", "111", "Main", "osrs", null);
		}
		try (ProfileStore p = new ProfileStore(root, options(clock)))
		{
			AccountStore s = p.account("111");
			assertTrue(s.tryAcquireLease());
			new com.flippingutilities.v2.storage.v1.V1Sync(s, root, RuneLiteAPI.GSON).confirm();
			ConversionReport r = V1Files.attach(p, "Found.json", "111", "Main", "osrs", RuneLiteAPI.GSON);
			assertEquals(2, r.newTrades);
			assertEquals("Found.json", s.state().v1().get("file").getAsString());
			assertEquals(1, s.state().json().getAsJsonArray("v1History").size());
			assertEquals(3, trades(s).size());
		}
	}
}
