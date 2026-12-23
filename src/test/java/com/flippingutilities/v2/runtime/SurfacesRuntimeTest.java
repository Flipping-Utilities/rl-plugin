package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.ui.model.AccountRef;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * WP3's runtime surfaces: the GE history import (journaled once per trade, deduped by content against the recent
 * trades), deleting an account (moved aside; its kept 1.x file isn't upgraded again) and the account directory.
 */
public class SurfacesRuntimeTest extends MultiClientFixture
{
	private static TradeRecord imported(String id, int item, boolean buy, long qty, long priceEach)
	{
		return TradeRecord.builder().id(id).itemId(item).buy(buy).totalQty(qty).filledQty(qty).spent(qty * priceEach)
			.offerPrice(priceEach).state(TradeState.COMPLETE).build();
	}

	private static GeHistoryDedup.Key key(TradeRecord t)
	{
		return new GeHistoryDedup.Key(t.getItemId(), t.isBuy(), t.getFilledQty(), t.getSpent() / Math.max(1, t.getFilledQty()));
	}

	private List<TradeRecord> imports(Client c, String hash)
	{
		return c.rt.recentTrades(hash, 0).join().stream().filter(t -> V2Runtime.SOURCE_IMPORT.equals(t.getSource()))
			.collect(Collectors.toList());
	}

	@Test
	public void importedTradesAreJournaledOnceAndDedupedByContent() throws Exception
	{
		String name = seed(301, 6, "9301");
		Client c = client();
		awaitUpgraded(c, name);

		assertEquals(2, (int) c.rt.importTrades("9301", Arrays.asList(imported("imp-a", 4151, true, 1, 1_500_000),
			imported("imp-b", 4151, true, 1, 1_500_000))).join());
		assertEquals("the same ids again add nothing", 1, (int) c.rt.importTrades("9301", Arrays.asList(
			imported("imp-a", 4151, true, 1, 1_500_000), imported("imp-c", 560, false, 100, 200))).join());
		List<TradeRecord> in = imports(c, "9301");
		assertEquals(3, in.size());
		assertTrue(in.stream().allMatch(t -> t.getState() == TradeState.COMPLETE && "9301".equals(t.getAccount())));

		// the GE tab shows the whip three times: two are tracked now, so only one of the three can be added
		List<GeHistoryDedup.Key> tab = Arrays.asList(key(imported("x", 4151, true, 1, 1_500_000)),
			key(imported("y", 4151, true, 1, 1_500_000)), key(imported("z", 4151, true, 1, 1_500_000)));
		List<GeHistoryDedup.Key> existing = c.rt.recentTrades("9301", 0).join().stream()
			.filter(t -> !t.isDeleted() && t.getFilledQty() > 0).map(SurfacesRuntimeTest::key).collect(Collectors.toList());
		assertEquals(Collections.singletonList(0), GeHistoryDedup.toImport(tab, Arrays.asList(0, 1, 2), existing));

		// the fills are matched like any trade: the ledger sees the bought whips
		c.rt.read(() -> null).join();
		assertNotNull(c.rt.snapshot().position("9301", 4151));
	}

	@Test
	public void importingIntoAnAccountNotRecordedHereFails() throws Exception
	{
		Client c = client();
		c.rt.ready().join();
		try
		{
			c.rt.importTrades("nobody", Collections.singletonList(imported("imp-z", 4151, true, 1, 1))).join();
			fail("not open here");
		}
		catch (CompletionException expected)
		{
			assertTrue(expected.getCause() instanceof IllegalStateException);
		}
	}

	@Test
	public void aDeletedAccountIsMovedAsideAndItsKeptFileIsntUpgradedAgain() throws Exception
	{
		String a = seed(311, 5, "9311");
		String b = seed(312, 5, "9312");
		Client c = client();
		awaitUpgraded(c, a);
		awaitUpgraded(c, b);
		Path accounts = root.resolve("accounts");

		c.rt.onLogin("9311", a, now.get());
		c.rt.read(() -> null).join();
		try
		{
			c.rt.deleteAccount("9311", false).join();
			fail("the logged-in account");
		}
		catch (CompletionException expected)
		{
			assertTrue(expected.getCause().getMessage(), expected.getCause().getMessage().contains("Log out"));
		}

		c.rt.deleteAccount("9312", false).join();
		assertFalse(Files.exists(accounts.resolve("9312")));
		try (Stream<Path> s = Files.list(accounts.resolve(V2Runtime.DELETED_DIR)))
		{
			assertTrue("kept aside, not erased", s.anyMatch(p -> p.getFileName().toString().startsWith("9312-")));
		}
		assertTrue("the 1.x file stays for a 1.x client", Files.exists(root.resolve(b + ".json")));
		assertFalse(c.rt.upgraded("9312"));
		assertFalse(c.rt.statuses().containsKey(b + ".json"));
		c.rt.tickNow().join();
		c.rt.read(() -> null).join();
		assertFalse("not upgraded again", c.rt.statuses().containsKey(b + ".json"));
		assertTrue("the other account is untouched", c.rt.upgraded("9311"));

		c.rt.onLogout("9311");
		c.rt.deleteAccount("9311", true).join();
		assertFalse("its 1.x file went with it", Files.exists(root.resolve(a + ".json")));
		v1Seen.remove(root.resolve(a + ".json"));
		assertTrue(c.rt.statuses().isEmpty());
	}

	/** Names change hands: a name means the account that has it now, and the export asks for the account itself. */
	@Test
	public void aNameTakenByAnotherAccountIsThatAccounts() throws Exception
	{
		String name = seed(392, 3, "9101");
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.onLogin("9101", name, now.get());
		c.rt.onLogout("9101");
		assertEquals(Boolean.TRUE, c.rt.renamed("9101", name, "AAA").join());
		c.rt.onLogin("7777", name, now.get());
		c.rt.read(() -> null).join();
		assertEquals(1, (int) c.rt.importTrades("7777", Collections.singletonList(imported("imp-new", 4151, true, 1, 1_500_000))).join());
		c.rt.onLogout("7777");
		c.rt.read(() -> null).join();
		AccountDirectory d = new AccountDirectory(() -> c.rt);
		d.accounts();
		c.rt.read(() -> null).join();
		assertTrue("it had the name", d.accounts().stream().anyMatch(a -> a.getId().equals("9101") && a.getFormerNames().contains(name)));
		assertEquals("7777", d.hashOf(name));
		assertEquals("9101", d.hashOf("aaa"));
		assertEquals("9101", d.hashOf("9101"));

		LedgerDataSource data = new LedgerDataSource(() -> c.rt, d, id -> id == 4151 ? "Abyssal whip" : null);
		Path folder = Files.createTempDirectory("csv");
		net.runelite.client.util.Filepath csv = net.runelite.client.util.Filepath.Unchecked.getRooted(folder).joinSegment("out.csv");
		com.flippingutilities.v2.ui.model.ActionResult r = data.spreadsheet(com.flippingutilities.v2.ui.model.AccountScope.of("7777"),
			com.flippingutilities.v2.storage.export.CsvExporter.Kind.TRADES, com.flippingutilities.v2.data.DataPeriod.ALL_TIME, csv);
		assertTrue(r.getMessage(), r.isOk());
		String text = new String(Files.readAllBytes(folder.resolve("out.csv")), StandardCharsets.UTF_8);
		assertTrue(text, text.contains("imp-new"));
		assertEquals("only its own trade", 2, text.trim().split("\r?\n").length);
	}

	@Test
	public void theDirectoryListsRecordedAccountsAndFilesWaitingForTheirLogin() throws Exception
	{
		String recorded = seed(321, 5, "9321");
		// a 1.x file of the Plugin Hub release: no account id, it waits for its account's login
		com.flippingutilities.v2.fixtures.V1FuzzGenerator.Result r = com.flippingutilities.v2.fixtures.V1FuzzGenerator.generate(322, 5);
		Path waitingFile = root.resolve(r.accountName + ".json");
		Files.write(waitingFile, r.json.getBytes(StandardCharsets.UTF_8));
		v1MayChange(waitingFile);
		Client c = client();
		awaitUpgraded(c, recorded);
		await("waiting", () ->
		{
			MigrationStatus s = c.rt.statuses().get(r.accountName + ".json");
			return s != null && s.getState() == MigrationStatus.State.WAITING;
		});

		AccountDirectory dir = new AccountDirectory(() -> c.rt);
		List<AccountRef> all = dir.accounts();
		assertEquals(2, all.size());
		AccountRef rec = all.stream().filter(x -> x.getId().equals("9321")).findFirst().orElseThrow(AssertionError::new);
		assertEquals(recorded, rec.getDisplayName());
		assertNull(rec.getNote());
		AccountRef wait = all.stream().filter(x -> x.getId().equals(r.accountName)).findFirst().orElseThrow(AssertionError::new);
		assertTrue(wait.getNote(), wait.getNote().startsWith("Its 1.x history is safe") && wait.getNote().endsWith("Log in to load it"));

		assertEquals("9321", dir.hashOf(recorded.toUpperCase()));
		assertNull("no hash before its login", dir.hashOf(r.accountName));
		assertEquals(recorded, dir.displayName("9321"));
		assertEquals("unknown ids stay as they are", "1234", dir.displayName("1234"));

		c.rt.onLogin("9321", recorded, now.get());
		c.rt.read(() -> null).join();
		assertTrue("the logged-in account first", dir.accounts().get(0).isLoggedIn());
		assertEquals("9321", dir.accounts().get(0).getId());
		assertTrue(new AccountDirectory(() -> null).accounts().isEmpty());
	}

	@Test
	public void theTradeTabReadsTheLedgerAndTheStars() throws Exception
	{
		String name = seed(341, 5, "9341");
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.importTrades("9341", Collections.singletonList(imported("imp-w", 4151, true, 1, 1_500_000))).join();
		java.util.Set<Integer> stars = java.util.concurrent.ConcurrentHashMap.newKeySet();
		stars.add(11802);
		LedgerSidebarSource src = new LedgerSidebarSource(() -> c.rt, new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			@Override
			public java.time.ZoneId zone()
			{
				return java.time.ZoneOffset.UTC;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}

			@Override
			public java.util.Set<Integer> starred(java.util.Set<String> accounts)
			{
				return stars;
			}

			@Override
			public Runnable setStarred(java.util.Set<String> accounts, int itemId, String name, boolean starred)
			{
				boolean was = starred ? !stars.add(itemId) : stars.remove(itemId);
				return () ->
				{
					if (was)
					{
						stars.add(itemId);
					}
					else
					{
						stars.remove(itemId);
					}
				};
			}
		}, LedgerSidebarSource.NO_LIVE, new AccountDirectory(() -> c.rt), id -> "Item " + id);
		com.flippingutilities.v2.ui.model.AccountScope scope = com.flippingutilities.v2.ui.model.AccountScope.of("9341");

		com.flippingutilities.v2.ui.model.TradeSnapshot t = src.trade(scope, now.get());
		assertFalse("logged out: no live slots", t.isLive());
		List<Integer> watched = t.getWatchlist().stream().map(com.flippingutilities.v2.ui.model.WatchRow::getItemId)
			.collect(Collectors.toList());
		assertTrue("recently traded: " + watched, watched.contains(4151));
		assertTrue("starred: " + watched, watched.contains(11802));
		assertTrue("held per the ledger", t.getWatchlist().stream().filter(w -> w.getItemId() == 4151).findFirst().get().getHeld() >= 1);

		com.flippingutilities.v2.ui.model.ActionResult star = src.setStarred(scope, 4151, "Abyssal whip", true);
		assertTrue(star.isOk());
		assertTrue(stars.contains(4151));
		star.getUndo().run();
		assertFalse(stars.contains(4151));
		assertEquals(src.accounts(), new AccountDirectory(() -> c.rt).accounts());
		assertTrue(src.traded(scope).stream().anyMatch(h -> h.getItemId() == 4151));
	}

	/** A live provider publishing one fixed snapshot. */
	private static com.flippingutilities.v2.live.LiveSnapshotProvider liveOf(java.util.concurrent.atomic.AtomicReference<
		com.flippingutilities.v2.live.LiveSnapshot> snap)
	{
		return new com.flippingutilities.v2.live.LiveSnapshotProvider()
		{
			@Override
			public com.flippingutilities.v2.live.LiveSnapshot current()
			{
				return snap.get();
			}

			@Override
			public void addListener(Listener listener)
			{
			}

			@Override
			public void removeListener(Listener listener)
			{
			}
		};
	}

	private static com.flippingutilities.v2.live.LiveSnapshot loggedIn(String hash, long sessionStart)
	{
		com.flippingutilities.v2.live.LiveSnapshot e = com.flippingutilities.v2.live.LiveSnapshot.EMPTY;
		return new com.flippingutilities.v2.live.LiveSnapshot(1, sessionStart, hash, Collections.emptyMap(), e.getSlots(),
			new com.flippingutilities.v2.live.SessionTotals(sessionStart, 0, 0, 0, 0), Collections.emptyMap(),
			Collections.emptyMap(), Collections.emptyList());
	}

	@Test
	public void theSessionPeriodIsTheLiveSessionWhereverItIsCovered() throws Exception
	{
		String main = seed(351, 5, "9351");
		String alt = seed(352, 5, "9352");
		Client c = client();
		awaitUpgraded(c, main);
		awaitUpgraded(c, alt);
		long t = now.get();
		java.util.Map<String, Long> saved = new java.util.HashMap<>();
		saved.put("9352", t - 21L * 86_400_000L); // the alt last played three weeks ago
		java.util.concurrent.atomic.AtomicReference<com.flippingutilities.v2.live.LiveSnapshot> live =
			new java.util.concurrent.atomic.AtomicReference<>(loggedIn("9351", t - 4 * 3_600_000L));
		LedgerSidebarSource src = new LedgerSidebarSource(() -> c.rt, new LedgerSidebarSource.Host()
		{
			@Override
			public Long hiddenBefore(String accountId)
			{
				return null;
			}

			@Override
			public java.time.ZoneId zone()
			{
				return java.time.ZoneOffset.UTC;
			}

			@Override
			public boolean whatsNewSeen()
			{
				return true;
			}

			@Override
			public Long sessionStartMs(String accountId)
			{
				return saved.get(accountId);
			}
		}, liveOf(live), new AccountDirectory(() -> c.rt), id -> "Item " + id);
		com.flippingutilities.v2.ui.model.AccountScope all = com.flippingutilities.v2.ui.model.AccountScope.ALL;

		assertEquals("All: the logged-in account's live session, as the HUD shows it, not the alt's old one",
			t - 4 * 3_600_000L, src.sessionStartMs(all));
		assertEquals(t - 4 * 3_600_000L, src.sessionStartMs(com.flippingutilities.v2.ui.model.AccountScope.of("9351")));
		assertEquals("one other account: its saved session", t - 21L * 86_400_000L,
			src.sessionStartMs(com.flippingutilities.v2.ui.model.AccountScope.of("9352")));

		// a reset moves the live start: All follows it
		live.set(loggedIn("9351", t - 60_000L));
		assertEquals(t - 60_000L, src.sessionStartMs(all));

		// nobody logged in: the last session played
		live.set(com.flippingutilities.v2.live.LiveSnapshot.EMPTY);
		saved.put("9351", t - 2 * 3_600_000L);
		assertEquals(t - 2 * 3_600_000L, src.sessionStartMs(all));
	}

	@Test
	public void recentTradesAreTheLatestVersionOfEach() throws Exception
	{
		String name = seed(331, 5, "9331");
		Client c = client();
		awaitUpgraded(c, name);
		c.rt.importTrades("9331", Collections.singletonList(imported("imp-r", 4151, true, 2, 10))).join();
		List<TradeRecord> all = c.rt.recentTrades("9331", 0).join();
		assertEquals(1, all.stream().filter(t -> t.getId().equals("imp-r")).count());
		assertTrue("nothing that old", c.rt.recentTrades("9331", now.get() + 86_400_000L * 400).join().isEmpty());
		assertTrue("not open here", c.rt.recentTrades("nobody", 0).join().isEmpty());
		List<String> ids = new ArrayList<>();
		all.forEach(t -> ids.add(t.getId()));
		assertEquals("one line per trade", ids.size(), new java.util.HashSet<>(ids).size());
	}
}
