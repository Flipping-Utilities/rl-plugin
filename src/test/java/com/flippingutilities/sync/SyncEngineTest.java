package com.flippingutilities.sync;

import com.flippingutilities.Utils;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.google.gson.Gson;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Before;
import org.junit.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

/**
 * The sync engine against an in-memory osrs.cloud (see {@link FakeSiteServer}); no game client, no network.
 */
public class SyncEngineTest
{
	static final String ACCOUNT_ID = "18446744073709551615";
	static final String RSN = "Zezima";
	static final Instant T = Instant.parse("2026-01-01T00:00:00Z");

	FakeSiteServer server;
	SiteApi api;
	SiteAuth auth;
	TestSyncHost host;
	SyncEngine engine;
	SiteSession stored;

	@Before
	public void setUp()
	{
		server = new FakeSiteServer();
		api = new SiteApi(server.client(), new Gson(), () -> FakeSiteServer.SITE, () -> FakeSiteServer.CONVEX);
		stored = new SiteSession();
		stored.setSessionToken(server.validSession);
		auth = new SiteAuth(api, memoryStore(), () -> server.now);
		host = new TestSyncHost();
		engine = new SyncEngine(auth, api, host, () -> server.now);
	}

	SiteAuth.SessionStore memoryStore()
	{
		return new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return stored;
			}

			@Override
			public void save(SiteSession session)
			{
				stored = session;
			}
		};
	}

	AccountData account(String rsn, String accountId)
	{
		AccountData data = new AccountData();
		data.setAccountId(accountId);
		host.accounts.put(rsn, data);
		return data;
	}

	static FlippingItem item(AccountData data, int itemId)
	{
		for (FlippingItem item : data.getTrades())
		{
			if (item.getItemId() == itemId)
			{
				return item;
			}
		}
		FlippingItem item = new FlippingItem(itemId, "Item " + itemId, 100, RSN);
		item.setValidFlippingPanelItem(true);
		data.getTrades().add(item);
		return item;
	}

	/** Simulates the offer pipeline: history update + outbox. */
	static OfferEvent record(AccountData data, OfferEvent offer)
	{
		offer.setMadeBy(RSN);
		item(data, offer.getItemId()).updateHistory(offer);
		data.getSync().markDirty(offer.getUuid());
		return offer;
	}

	static List<OfferEvent> offers(AccountData data)
	{
		List<OfferEvent> all = new ArrayList<>();
		data.getTrades().forEach(i -> all.addAll(i.getHistory().getCompressedOfferEvents()));
		return all;
	}

	static Trade siteTrade(String id, boolean buy, long qty, long spent, long at)
	{
		Trade t = new Trade();
		t.setId(id);
		t.setAccountId(ACCOUNT_ID);
		t.setGame("osrs");
		t.setItemId(4151);
		t.setBuy(buy);
		t.setTotalQty(qty);
		t.setFilledQty(qty);
		t.setSpent(spent);
		t.setState(Trade.COMPLETE);
		t.setCreatedAt(at);
		t.setUpdatedAt(at);
		t.setSource(Trade.SOURCE_SITE);
		t.setModifiedAt(at);
		return t;
	}

	@Test
	public void firstSyncBackportsAllHistoryAndRegistersTheAccount()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		//history from before syncing existed: not in the outbox
		item(data, 1).getHistory().getCompressedOfferEvents().add(withMadeBy(Utils.offer(true, 10, 100, T, 1, GrandExchangeOfferState.BOUGHT, 10)));
		item(data, 1).getHistory().getCompressedOfferEvents().add(withMadeBy(Utils.offer(false, 10, 120, T.plusSeconds(60), 2, GrandExchangeOfferState.SOLD, 10)));
		record(data, Utils.offer(true, 3, 100, T.plusSeconds(120), 3, GrandExchangeOfferState.BUYING, 10));

		SyncStatus status = engine.syncOnce();

		assertTrue(status.getError(), status.isOk());
		assertEquals(3, server.rows.size());
		assertTrue(server.accounts.containsKey(ACCOUNT_ID + "|osrs"));
		assertEquals("user-1", data.getSync().getBackfilledFor());
		assertTrue(data.getSync().getDirty().isEmpty());
		assertEquals(server.rev, host.cursor.getCursor());
		offers(data).forEach(o -> assertNotNull("rev recorded", o.getRev()));

		//idempotent: a second pass sends nothing and changes nothing
		long rev = server.rev;
		int pushes = server.pushSizes.size();
		assertTrue(engine.syncOnce().isOk());
		assertEquals(rev, server.rev);
		assertEquals(pushes, server.pushSizes.size());
	}

	@Test
	public void backfillIsChunked()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		for (int i = 0; i < 4500; i++)
		{
			item(data, 1).getHistory().getCompressedOfferEvents().add(withMadeBy(
				Utils.offer(i % 2 == 0, 1, 100, T.plusSeconds(i), -1, i % 2 == 0 ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD, 1)));
		}
		assertTrue(engine.syncOnce().isOk());
		assertEquals(4500, server.rows.size());
		assertEquals(java.util.Arrays.asList(2000, 2000, 500), server.pushSizes);
		assertEquals("user-1", data.getSync().getBackfilledFor());
	}

	@Test
	public void aGeOrderIsOneTradeAcrossFills()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		OfferEvent first = record(data, Utils.offer(true, 5, 100, T, 2, GrandExchangeOfferState.BUYING, 20));
		assertTrue(engine.syncOnce().isOk());

		record(data, Utils.offer(true, 12, 100, T.plusSeconds(30), 2, GrandExchangeOfferState.BUYING, 20));
		assertTrue(engine.syncOnce().isOk());
		record(data, Utils.offer(true, 20, 100, T.plusSeconds(60), 2, GrandExchangeOfferState.BOUGHT, 20));
		assertTrue(engine.syncOnce().isOk());

		assertEquals(1, server.rows.size());
		Trade row = server.rows.get(first.getUuid());
		assertEquals(20, row.getFilledQty());
		assertEquals(2000, row.getSpent());
		assertEquals(Trade.COMPLETE, row.getState());
		assertEquals(Integer.valueOf(2), row.getSlot());
		assertEquals(1, offers(data).size());
		assertTrue(data.getSync().getDirty().isEmpty());
	}

	@Test
	public void tradesCreatedOnTheSiteArePulledIntoTheHistory()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		data.getSync().setBackfilledFor("user-1");
		server.put(siteTrade("site-1", true, 5, 500, T.toEpochMilli()));
		server.put(siteTrade("site-2", false, 5, 600, T.toEpochMilli() + 60_000));

		assertTrue(engine.syncOnce().isOk());

		List<OfferEvent> local = offers(data);
		assertEquals(2, local.size());
		FlippingItem whip = item(data, 4151);
		assertEquals("Item 4151", whip.getItemName());
		OfferEvent buy = whip.getHistory().getCompressedOfferEvents().get(0);
		assertEquals("site-1", buy.getUuid());
		assertEquals(GrandExchangeOfferState.BOUGHT, buy.getState());
		assertEquals(500, buy.getExactSpent());
		assertEquals("site", buy.getSource());
		assertEquals(RSN, buy.getMadeBy());
		assertFalse("a site trade is never a margin check", buy.isMarginCheck());
		//pulled trades are not pushed back
		assertTrue(data.getSync().getDirty().isEmpty());
		assertEquals(Collections.emptyList(), server.pushSizes);
	}

	/**
	 * Review M12 and m4: 1.x's copy of an account 2.0 writes is never saved, so its pulled trades are held back (pulled
	 * again once the file is 1.x's again) while every other account's trades keep coming.
	 */
	@Test
	public void pullsHoldBackOnlyTheAccounts2Writes()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		data.getSync().setBackfilledFor("user-1");
		AccountData other = account("Alt", "42");
		other.getSync().setBackfilledFor("user-1");
		server.put(siteTrade("site-1", true, 5, 500, T.toEpochMilli()));
		Trade alt = siteTrade("alt-1", true, 2, 200, T.toEpochMilli() + 1000);
		alt.setAccountId("42");
		server.put(alt);
		host.ownedBy2.add(RSN);

		assertTrue(engine.syncOnce().isOk());
		assertEquals("nothing applied to a copy nobody saves", 0, offers(data).size());
		assertEquals("the other account's trades still arrive", 1, offers(other).size());
		assertTrue("the cursor moved on", host.cursor.getCursor() > 0);
		assertEquals(Collections.singleton(ACCOUNT_ID), host.cursor.getHeldFrom().keySet());

		Trade alt2 = siteTrade("alt-2", false, 2, 300, T.toEpochMilli() + 2000);
		alt2.setAccountId("42");
		server.put(alt2);
		assertTrue(engine.syncOnce().isOk());
		assertEquals("pulls aren't stalled behind the held account", 2, offers(other).size());
		assertEquals(0, offers(data).size());

		host.ownedBy2.clear();
		assertTrue(engine.syncOnce().isOk());
		assertEquals("pulled again once 1.x has the file back", 1, offers(data).size());
		assertEquals(2, offers(other).size());
		assertTrue(host.cursor.getHeldFrom().isEmpty());
	}

	@Test(timeout = 20_000)
	public void aLargeFirstDownloadIsLinear()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		data.getSync().setBackfilledFor("user-1");
		for (int i = 0; i < 30_000; i++)
		{
			//out of order on purpose: the history must end up chronological
			server.put(siteTrade("bulk-" + i, i % 2 == 0, 1, 100, T.toEpochMilli() + ((i * 7919L) % 30_000) * 1000));
		}
		assertTrue(engine.syncOnce().isOk());
		for (int passes = 1; engine.isBehind(); passes++)
		{
			// at most MAX_PULL_PAGES pages a pass: the handler runs the next one right away
			assertTrue(passes < 30_000 / SyncEngine.PULL_LIMIT);
			assertTrue(engine.syncOnce().isOk());
		}
		List<OfferEvent> local = item(data, 4151).getHistory().getCompressedOfferEvents();
		assertEquals(30_000, local.size());
		for (int i = 1; i < local.size(); i++)
		{
			assertFalse(local.get(i).getTime().isBefore(local.get(i - 1).getTime()));
		}
		assertEquals(30_000, host.cursor.getCursor());
	}

	@Test
	public void siteEditsAndDeletionsAreApplied()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		OfferEvent buy = record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		OfferEvent sell = record(data, Utils.offer(false, 5, 120, T.plusSeconds(60), 2, GrandExchangeOfferState.SOLD, 5));
		assertTrue(engine.syncOnce().isOk());

		Trade edited = server.rows.get(buy.getUuid()).copy();
		edited.setNote("bought for my own use");
		edited.setExcluded(true);
		edited.setModifiedAt(server.now);
		server.put(edited);
		Trade deleted = server.rows.get(sell.getUuid()).copy();
		deleted.setDeleted(true);
		deleted.setModifiedAt(server.now);
		server.put(deleted);

		assertTrue(engine.syncOnce().isOk());

		List<OfferEvent> local = offers(data);
		assertEquals(1, local.size());
		assertEquals("bought for my own use", local.get(0).getNote());
		assertTrue(local.get(0).isExcluded());
	}

	@Test
	public void deletionsInThePluginArePushedAsTombstones()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		OfferEvent buy = record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		assertTrue(engine.syncOnce().isOk());

		//what FlippingPlugin.deleteOffers does
		OfferEvent tombstone = buy.clone();
		tombstone.setDeleted(true);
		tombstone.setModifiedAt(server.now);
		data.getSync().addTombstone(tombstone);
		item(data, 1).deleteOffers(Collections.singletonList(buy));

		assertTrue(engine.syncOnce().isOk());
		assertTrue(server.rows.get(buy.getUuid()).isDeleted());
		assertTrue(data.getSync().getTombstones().isEmpty());
		assertTrue(offers(data).isEmpty());
	}

	@Test
	public void pulledFillsNeverMoveBackwards()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		data.getSync().setBackfilledFor("user-1");
		OfferEvent local = withMadeBy(Utils.offer(true, 10, 100, T.plusSeconds(60), 2, GrandExchangeOfferState.BUYING, 20));
		item(data, 1).getHistory().getCompressedOfferEvents().add(local);

		//another device pushed an older snapshot of the same order
		Trade older = TradeMapper.toTrade(local, ACCOUNT_ID, "osrs");
		older.setFilledQty(5);
		older.setSpent(500);
		older.setUpdatedAt(T.toEpochMilli());
		server.put(older);

		assertTrue(engine.syncOnce().isOk());
		assertEquals(10, offers(data).get(0).getCurrentQuantityInTrade());

		//a newer snapshot from the other device wins
		Trade newer = older.copy();
		newer.setFilledQty(20);
		newer.setSpent(2000);
		newer.setState(Trade.COMPLETE);
		newer.setUpdatedAt(T.toEpochMilli() + 120_000);
		server.put(newer);
		assertTrue(engine.syncOnce().isOk());
		OfferEvent merged = offers(data).get(0);
		assertEquals(20, merged.getCurrentQuantityInTrade());
		assertEquals(GrandExchangeOfferState.BOUGHT, merged.getState());
	}

	@Test
	public void anExpiredJwtIsExchangedAgain()
	{
		account(RSN, ACCOUNT_ID);
		assertTrue(engine.syncOnce().isOk());
		int exchanges = server.tokenExchanges;
		server.unauthorizedSyncCalls = 1;
		assertTrue(engine.syncOnce().isOk());
		assertEquals(exchanges + 1, server.tokenExchanges);
		assertTrue(auth.isLoggedIn());
	}

	@Test
	public void theJwtIsRefreshedShortlyBeforeItExpires()
	{
		account(RSN, ACCOUNT_ID);
		assertTrue(engine.syncOnce().isOk());
		int exchanges = server.tokenExchanges;
		server.now += 12 * 60_000; //3 minutes left of the 15
		assertTrue(engine.syncOnce().isOk());
		assertEquals(exchanges, server.tokenExchanges);
		server.now += 2 * 60_000; //1 minute left
		assertTrue(engine.syncOnce().isOk());
		assertEquals(exchanges + 1, server.tokenExchanges);
	}

	@Test
	public void aRevokedSessionLogsOut()
	{
		account(RSN, ACCOUNT_ID);
		server.validSession = "another-session";
		SyncStatus status = engine.syncOnce();
		assertFalse(status.isOk());
		assertFalse(auth.isLoggedIn());
		assertNull(stored.getSessionToken());
		assertNotNull(auth.getLastLogoutReason());
	}

	@Test
	public void accountsOwnedByAnotherUserAreNotPushed()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		server.accountOwners.put(ACCOUNT_ID, "someone-else");

		SyncStatus status = engine.syncOnce();
		assertTrue(status.getError(), status.isOk());
		assertEquals(Collections.singletonList(RSN), status.getBlockedAccounts());
		assertTrue(server.rows.isEmpty());
		assertFalse(data.getSync().getDirty().isEmpty());
	}

	@Test
	public void accountsWithoutAnAccountIdAreNotSynced()
	{
		AccountData data = account(RSN, null);
		record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		assertTrue(engine.syncOnce().isOk());
		assertTrue(server.rows.isEmpty());
		assertTrue(server.accounts.isEmpty());
	}

	@Test
	public void unknownSiteAccountsAreCreatedLocally()
	{
		account(RSN, ACCOUNT_ID).getSync().setBackfilledFor("user-1");
		server.accountOwners.put("42", "user-1");
		com.google.gson.JsonObject alt = new com.google.gson.JsonObject();
		alt.addProperty("accountId", "42");
		alt.addProperty("game", "osrs");
		alt.addProperty("rsn", "Alt Account");
		server.accounts.put("42|osrs", alt);
		Trade t = siteTrade("alt-1", true, 5, 500, T.toEpochMilli());
		t.setAccountId("42");
		server.put(t);

		assertTrue(engine.syncOnce().isOk());
		AccountData created = host.accounts.get("Alt Account");
		assertNotNull(created);
		assertEquals("42", created.getAccountId());
		assertEquals("alt-1", offers(created).get(0).getUuid());
	}

	@Test
	public void gamesAreSeparate()
	{
		host.game = "osrs-hc";
		AccountData data = account(RSN, ACCOUNT_ID);
		record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		server.put(siteTrade("regular-world", true, 5, 500, T.toEpochMilli()));

		assertTrue(engine.syncOnce().isOk());
		assertTrue(server.accounts.containsKey(ACCOUNT_ID + "|osrs-hc"));
		assertEquals(1, offers(data).size());
		assertEquals("osrs-hc", server.rows.values().stream().filter(r -> !r.getId().equals("regular-world")).findFirst().get().getGame());
	}

	@Test
	public void prefsAreSentWhenChangedLocallyAndAdoptedFromTheSite()
	{
		account(RSN, ACCOUNT_ID);
		//first sync: the site never got a cutover, ours is sent
		assertTrue(engine.syncOnce().isOk());
		assertEquals(host.cutover, server.prefs.getHybridCutoverAt());

		host.algorithm = FlipAlgorithm.FIFO_V2;
		auth.updateSession(s -> s.setPrefsDirty(true));
		assertTrue(engine.syncOnce().isOk());
		assertEquals("fifo_v2", server.prefs.getFlipAlgorithm());
		assertFalse(stored.isPrefsDirty());

		server.prefs.setFlipAlgorithm("legacy");
		assertTrue(engine.syncOnce().isOk());
		assertEquals("read at start, sign-in and account login only", FlipAlgorithm.FIFO_V2, host.algorithm);
		engine.refreshPrefs();
		assertTrue(engine.syncOnce().isOk());
		assertEquals(FlipAlgorithm.LEGACY, host.algorithm);
	}

	long prefsReads()
	{
		return server.requests.stream().filter("GET /api/sync/v1/prefs"::equals).count();
	}

	@Test
	public void prefsAreReadAtStartAndAfterAFailureNotOnEveryPass()
	{
		account(RSN, ACCOUNT_ID);
		assertTrue(engine.syncOnce().isOk());
		assertTrue(engine.syncOnce().isOk());
		assertTrue(engine.syncOnce().isOk());
		assertEquals(1, prefsReads());

		server.failingSyncCalls = 1;
		assertFalse(engine.syncOnce().isOk());
		server.prefs.setFlipAlgorithm("legacy");
		assertTrue(engine.syncOnce().isOk());
		assertEquals("read again once the site answers", 2, prefsReads());
		assertEquals(FlipAlgorithm.LEGACY, host.algorithm);
	}

	@Test
	public void accountsWithNothingToSendAreNotIndexed()
	{
		java.util.concurrent.atomic.AtomicInteger walks = new java.util.concurrent.atomic.AtomicInteger();
		AccountData idle = new AccountData()
		{
			@Override
			public List<FlippingItem> getTrades()
			{
				walks.incrementAndGet();
				return super.getTrades();
			}
		};
		idle.setAccountId(ACCOUNT_ID);
		host.accounts.put(RSN, idle);
		record(idle, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		assertTrue(engine.syncOnce().isOk());
		assertEquals(1, server.rows.size());

		walks.set(0);
		assertTrue(engine.syncOnce().isOk());
		assertEquals("no dirty trade, no backfill: the history isn't walked", 0, walks.get());

		record(idle, Utils.offer(false, 5, 120, T.plusSeconds(60), 2, GrandExchangeOfferState.SOLD, 5));
		walks.set(0);
		assertTrue(engine.syncOnce().isOk());
		assertTrue(walks.get() > 0);
		assertEquals(2, server.rows.size());
	}

	@Test
	public void pullsAreCappedPerPassAndGoOnInTheNext()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		data.getSync().setBackfilledFor("user-1");
		int n = (SyncEngine.MAX_PULL_PAGES + 1) * SyncEngine.PULL_LIMIT + 1;
		for (int i = 0; i < n; i++)
		{
			server.put(siteTrade("bulk-" + i, true, 1, 100, T.toEpochMilli() + i));
		}
		assertTrue(engine.syncOnce().isOk());
		assertTrue(engine.isBehind());
		assertEquals(SyncEngine.MAX_PULL_PAGES * SyncEngine.PULL_LIMIT, host.cursor.getCursor());
		assertTrue(engine.syncOnce().isOk());
		assertFalse(engine.isBehind());
		assertEquals(n, host.cursor.getCursor());
		assertEquals(n, offers(data).size());
	}

	@Test
	public void thePeriodicSyncBacksOffAndHonoursRetryAfter()
	{
		account(RSN, ACCOUNT_ID);
		engine = new SyncEngine(auth, api, host, () -> server.now, new java.util.Random(7));
		server.failingSyncCalls = 3;
		server.failStatus = 503;
		assertFalse(engine.syncIfDue().isOk());
		long first = engine.getBackoffUntil() - server.now;
		assertTrue(first >= SyncEngine.MIN_BACKOFF_MS && first <= SyncEngine.MIN_BACKOFF_MS * 6 / 5);

		int calls = server.requests.size();
		server.now += first - 1;
		engine.syncIfDue();
		assertEquals("nothing sent while backing off", calls, server.requests.size());

		server.now += 1;
		assertFalse(engine.syncIfDue().isOk());
		long second = engine.getBackoffUntil() - server.now;
		assertTrue("doubles: " + second, second >= 2 * SyncEngine.MIN_BACKOFF_MS && second <= 2 * SyncEngine.MIN_BACKOFF_MS * 6 / 5);

		// a 429 with Retry-After: never earlier than the site asked
		server.now += second;
		server.failStatus = 429;
		server.retryAfter = "600";
		assertFalse(engine.syncIfDue().isOk());
		assertTrue(engine.getBackoffUntil() - server.now >= 600_000);

		// a pass asked for (login, Sync now) runs anyway; a success clears the backoff
		assertTrue(engine.syncOnce().isOk());
		assertEquals(0, engine.getBackoffUntil());
		calls = server.requests.size();
		assertTrue(engine.syncIfDue().isOk());
		assertTrue(server.requests.size() > calls);
	}

	@Test
	public void aRefusalWaitsTheLongestAndAnInterruptionNotAtAll()
	{
		assertEquals(SyncEngine.MAX_BACKOFF_MS, RetryBackoff.delayMs(SyncEngine.MIN_BACKOFF_MS, SyncEngine.MAX_BACKOFF_MS, 1, 0,
			true, 0));
		assertEquals(SyncEngine.MAX_BACKOFF_MS, RetryBackoff.delayMs(SyncEngine.MIN_BACKOFF_MS, SyncEngine.MAX_BACKOFF_MS, 40, 0,
			false, 0));
		assertEquals(33_000, RetryBackoff.delayMs(30_000, 900_000, 1, 0, false, 0.5));

		AccountData data = account(RSN, ACCOUNT_ID);
		record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		TestSyncHost switching = new TestSyncHost()
		{
			@Override
			public <T> T onDataThread(java.util.concurrent.Callable<T> op) throws Exception
			{
				generation++;
				return super.onDataThread(op);
			}
		};
		switching.accounts.putAll(host.accounts);
		SyncEngine e = new SyncEngine(auth, api, switching, () -> server.now);
		assertFalse(e.syncIfDue().isOk());
		assertEquals("a switched history is no reason to wait", 0, e.getBackoffUntil());
	}

	@Test
	public void aHistorySwitchMidSyncAbandonsThePass()
	{
		AccountData data = account(RSN, ACCOUNT_ID);
		record(data, Utils.offer(true, 5, 100, T, 1, GrandExchangeOfferState.BOUGHT, 5));
		TestSyncHost switching = new TestSyncHost()
		{
			@Override
			public <T> T onDataThread(java.util.concurrent.Callable<T> op) throws Exception
			{
				generation++;
				return super.onDataThread(op);
			}
		};
		switching.accounts.putAll(host.accounts);
		SyncStatus status = new SyncEngine(auth, api, switching, () -> server.now).syncOnce();
		assertFalse(status.isOk());
		assertTrue(server.rows.isEmpty());
	}

	@Test
	public void deviceLoginStoresTheSession() throws Exception
	{
		stored = new SiteSession();
		SiteAuth fresh = new SiteAuth(api, memoryStore(), () -> server.now);
		ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor();
		try
		{
			AtomicReference<SiteApi.DeviceCode> shown = new AtomicReference<>();
			CompletableFuture<Void> login = fresh.startDeviceLogin(executor, shown::set);
			login.get(10, TimeUnit.SECONDS);
			assertEquals("ABCD-1234", shown.get().getUser_code());
			assertTrue(shown.get().getVerification_uri_complete().endsWith("/plugin-login?code=ABCD-1234"));
			assertTrue(fresh.isLoggedIn());
			assertEquals(server.validSession, stored.getSessionToken());
			assertEquals("user-1", stored.getUserId());
			assertEquals("Tester", stored.getUserName());
			assertTrue(server.requests.contains("POST /api/auth/device/token"));
		}
		finally
		{
			executor.shutdownNow();
		}
	}

	@Test
	public void nothingHappensWhenLoggedOutOrDisabled()
	{
		account(RSN, ACCOUNT_ID);
		host.enabled = false;
		engine.syncOnce();
		assertTrue(server.requests.isEmpty());
		host.enabled = true;
		auth.logout("test");
		engine.syncOnce();
		assertTrue(server.requests.isEmpty());
	}

	static OfferEvent withMadeBy(OfferEvent o)
	{
		o.setMadeBy(RSN);
		return o;
	}
}
