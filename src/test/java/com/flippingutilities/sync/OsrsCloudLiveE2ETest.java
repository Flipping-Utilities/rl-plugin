package com.flippingutilities.sync;

import com.flippingutilities.Utils;
import com.flippingutilities.controller.OsrsCloudHandler;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.utilities.SlotState;
import com.google.gson.Gson;
import okhttp3.OkHttpClient;
import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.junit.Assert.*;

/**
 * Opt-in live end-to-end test of the osrs.cloud sync against a REAL site. Skipped unless OSRSCLOUD_E2E_SITE and
 * OSRSCLOUD_E2E_SESSION are set:
 * <pre>
 * OSRSCLOUD_E2E_SITE=https://beta.osrs.cloud OSRSCLOUD_E2E_SESSION=&lt;better-auth session token&gt; ./gradlew e2eTest
 * </pre>
 * Optional: OSRSCLOUD_E2E_ACCOUNT (synthetic account id, default 999000000000000001),
 * OSRSCLOUD_E2E_CONVEX (default https://c.osrs.cloud). OSRSCLOUD_E2E_SITE=fake OSRSCLOUD_E2E_SESSION=session-1 runs it
 * against the in-memory {@link FakeSiteServer} instead (checks the test itself, no network).
 * <p>
 * It uses the plugin's own classes: {@link SiteAuth} (session token to Convex JWT, the exchange OsrsCloudHandler
 * uses), {@link SiteApi}, {@link SyncEngine} (with an in-memory host instead of the client thread), the real
 * {@code HistoryManager.updateHistory} for GE offer snapshots (what the offer pipeline calls, followed by marking
 * the trade dirty), and {@link OsrsCloudHandler#slotArgs} + {@code slots:pushFromPlugin} (the body of
 * OsrsCloudHandler.pushSlots). Every trade it creates is deleted (tombstoned) at the end.
 */
public class OsrsCloudLiveE2ETest
{
	private static final String RSN = "E2E Tester";
	private static final String GAME = "osrs";
	private static final int WHIP = 4151;
	private static final int DEATH_RUNE = 560;

	private String site;
	private String convex;
	private String accountId;
	private SiteApi api;
	private SiteAuth auth;
	private SiteSession session;
	private TestSyncHost host;
	private SyncEngine engine;
	private final Set<String> createdIds = new HashSet<>();

	@Before
	public void setUp()
	{
		site = System.getenv("OSRSCLOUD_E2E_SITE");
		String token = System.getenv("OSRSCLOUD_E2E_SESSION");
		Assume.assumeTrue("set OSRSCLOUD_E2E_SITE and OSRSCLOUD_E2E_SESSION to run the live e2e test",
			site != null && !site.isEmpty() && token != null && !token.isEmpty());
		convex = envOr("OSRSCLOUD_E2E_CONVEX", "https://c.osrs.cloud");
		accountId = envOr("OSRSCLOUD_E2E_ACCOUNT", "999000000000000001");

		OkHttpClient http = new OkHttpClient.Builder()
			.connectTimeout(15, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS)
			.build();
		if ("fake".equals(site))
		{
			//self-check of this test against the in-memory server (OSRSCLOUD_E2E_SESSION=session-1)
			FakeSiteServer fake = new FakeSiteServer();
			fake.now = System.currentTimeMillis();
			http = fake.client();
			site = FakeSiteServer.SITE;
			convex = FakeSiteServer.CONVEX;
		}
		api = new SiteApi(http, new Gson(), () -> site, () -> convex);
		session = new SiteSession();
		session.setSessionToken(token);
		auth = new SiteAuth(api, new SiteAuth.SessionStore()
		{
			@Override
			public SiteSession load()
			{
				return session;
			}

			@Override
			public void save(SiteSession s)
			{
				session = s;
			}
		}, System::currentTimeMillis);
		host = new TestSyncHost();
		host.game = GAME;
		host.cutover = null;
		engine = new SyncEngine(auth, api, host, System::currentTimeMillis);
	}

	private static String envOr(String name, String fallback)
	{
		String v = System.getenv(name);
		return v == null || v.isEmpty() ? fallback : v;
	}

	@Test
	public void liveSyncRoundTrip() throws Exception
	{
		// 0. session -> convex jwt
		String userId = auth.getUserId();
		log("logged in as site user " + userId);

		// 1. account
		auth.withJwt(jwt -> {
			api.putAccount(jwt, accountId, GAME, RSN);
			return null;
		});
		log("registered account " + accountId + " as " + RSN);

		// 2. GE offer snapshots through the history (stable ids), then a sync pass
		AccountData account = new AccountData();
		account.setAccountId(accountId);
		host.accounts.put(RSN, account);
		Instant t = Instant.now().minus(10, ChronoUnit.MINUTES).truncatedTo(ChronoUnit.SECONDS);

		OfferEvent buyFirst = record(account, offer(true, 40, 1000, t, 0, "BUYING", 100, WHIP, 0, 5));
		record(account, offer(true, 100, 1000, t.plusSeconds(30), 0, "BOUGHT", 100, WHIP, 50, 55));
		OfferEvent sell = record(account, offer(false, 100, 1100, t.plusSeconds(120), 1, "SOLD", 100, WHIP, 200, 40));
		OfferEvent mcBuy = record(account, offer(true, 1, 200, t.plusSeconds(200), 2, "BOUGHT", 1, DEATH_RUNE, 330, 1));
		OfferEvent mcSell = record(account, offer(false, 1, 190, t.plusSeconds(220), 3, "SOLD", 1, DEATH_RUNE, 370, 2));
		String buyId = buyFirst.getUuid();

		List<OfferEvent> whipOffers = item(account, WHIP).getHistory().getCompressedOfferEvents();
		assertEquals("the buy order is one trade across its two snapshots", 2, whipOffers.size());
		assertEquals(buyId, whipOffers.get(0).getUuid());
		assertEquals(100, whipOffers.get(0).getCurrentQuantityInTrade());
		List<String> ids = List.of(buyId, sell.getUuid(), mcBuy.getUuid(), mcSell.getUuid());
		createdIds.addAll(ids);

		SyncStatus status = engine.syncOnce();
		assertTrue("sync pass failed: " + status.getError(), status.isOk());
		assertEquals(0, status.getRejected());
		assertTrue(status.getBlockedAccounts().isEmpty());
		assertTrue("outbox drained", account.getSync().getDirty().isEmpty());
		assertEquals(userId, account.getSync().getBackfilledFor());
		log("first pass: pushed " + status.getPushed() + ", pulled " + status.getPulled());

		// pushing the same trades again is a no-op: every result must be ok
		List<Trade> local = ids.stream().map(id -> TradeMapper.toTrade(find(account, id), accountId, GAME)).collect(Collectors.toList());
		SiteApi.PushResponse again = auth.withJwt(jwt -> api.push(jwt, session.getDeviceId(), local));
		for (SiteApi.PushResult r : again.getResults())
		{
			assertEquals("re-push of " + r.getId() + ": " + r.getReason(), "ok", r.getStatus());
			assertNotNull(r.getRev());
		}

		Map<String, Trade> remote = pullAll();
		for (String id : ids)
		{
			Trade r = remote.get(id);
			assertNotNull("pull returns " + id, r);
			assertNotNull("pulled with a rev", r.getRev());
			assertEquals(accountId, r.getAccountId());
		}
		Trade buy = remote.get(buyId);
		assertEquals(100, buy.getFilledQty());
		assertEquals(100_000, buy.getSpent());
		assertEquals(Trade.COMPLETE, buy.getState());
		assertEquals(Integer.valueOf(0), buy.getSlot());
		assertEquals(110_000, remote.get(sell.getUuid()).getSpent());
		assertTrue("margin check sell keeps its ticks", remote.get(mcSell.getUuid()).isMarginCheck());
		assertNotNull("local offers carry the server rev", find(account, buyId).getRev());

		// 3. a site-side edit and a site-created trade, pushed as another device
		long later = System.currentTimeMillis() + 1000;
		Trade edit = buy.copy();
		edit.setNote("e2e note");
		edit.setExcluded(true);
		edit.setModifiedAt(later);
		edit.setRev(null);
		Trade siteTrade = new Trade();
		siteTrade.setId(UUID.randomUUID().toString());
		siteTrade.setAccountId(accountId);
		siteTrade.setGame(GAME);
		siteTrade.setItemId(WHIP);
		siteTrade.setBuy(true);
		siteTrade.setTotalQty(5);
		siteTrade.setFilledQty(5);
		siteTrade.setSpent(5000);
		siteTrade.setState(Trade.COMPLETE);
		siteTrade.setCreatedAt(t.toEpochMilli());
		siteTrade.setUpdatedAt(t.toEpochMilli());
		siteTrade.setSource(Trade.SOURCE_SITE);
		siteTrade.setModifiedAt(later);
		createdIds.add(siteTrade.getId());
		SiteApi.PushResponse siteSide = auth.withJwt(jwt -> api.push(jwt, "e2e-other-device", List.of(edit, siteTrade)));
		for (SiteApi.PushResult r : siteSide.getResults())
		{
			assertNotEquals("site-side push of " + r.getId() + ": " + r.getReason(), "rejected", r.getStatus());
		}

		status = engine.syncOnce();
		assertTrue("sync pass failed: " + status.getError(), status.isOk());
		OfferEvent edited = find(account, buyId);
		assertEquals("e2e note", edited.getNote());
		assertTrue(edited.isExcluded());
		assertEquals("fill facts untouched", 100, edited.getCurrentQuantityInTrade());
		OfferEvent pulled = find(account, siteTrade.getId());
		assertNotNull("the site trade is in the local history", pulled);
		assertEquals(5000, pulled.getExactSpent());
		assertEquals("site", pulled.getSource());
		log("second pass: pulled " + status.getPulled() + " (edit + site trade applied)");

		// 4. live slots to convex
		List<SlotState> slots = new ArrayList<>();
		slots.add(new SlotState(true, WHIP, 40, new Date(), 0, "ACTIVE", 100, 1000L, 40_000L, Date.from(t)));
		for (int i = 1; i < 8; i++)
		{
			slots.add(SlotState.createEmptySlot(i));
		}
		Map<String, Object> args = OsrsCloudHandler.slotArgs(RSN, accountId, GAME, slots);
		auth.withJwt(jwt -> api.convexMutation(jwt, "slots:pushFromPlugin", args));
		log("slots:pushFromPlugin succeeded");
	}

	/** 5. cleanup: tombstone every trade this run created, even when an assertion failed. */
	@After
	public void cleanUp() throws Exception
	{
		if (api == null || createdIds.isEmpty())
		{
			return;
		}
		Map<String, Trade> remote = pullAll();
		long now = System.currentTimeMillis() + 5000;
		List<Trade> tombstones = new ArrayList<>();
		for (String id : createdIds)
		{
			Trade r = remote.get(id);
			if (r == null)
			{
				continue;
			}
			Trade tomb = r.copy();
			tomb.setDeleted(true);
			tomb.setModifiedAt(now);
			tomb.setRev(null);
			tombstones.add(tomb);
		}
		if (tombstones.isEmpty())
		{
			return;
		}
		SiteApi.PushResponse response = auth.withJwt(jwt -> api.push(jwt, "e2e-cleanup", tombstones));
		for (SiteApi.PushResult r : response.getResults())
		{
			assertNotEquals("tombstone of " + r.getId() + ": " + r.getReason(), "rejected", r.getStatus());
		}
		Map<String, Trade> after = pullAll();
		for (Trade tomb : tombstones)
		{
			assertTrue("deleted on the site: " + tomb.getId(), after.get(tomb.getId()).isDeleted());
		}
		log("cleaned up " + tombstones.size() + " trades");
	}

	private Map<String, Trade> pullAll() throws Exception
	{
		Map<String, Trade> byId = new HashMap<>();
		long since = 0;
		while (true)
		{
			long from = since;
			SiteApi.PullResponse page = auth.withJwt(jwt -> api.pull(jwt, GAME, from, SyncEngine.PULL_LIMIT));
			if (page.getTrades() != null)
			{
				page.getTrades().stream().filter(tr -> accountId.equals(tr.getAccountId())).forEach(tr -> byId.put(tr.getId(), tr));
			}
			if (!page.isHasMore() || page.getCursor() <= since)
			{
				return byId;
			}
			since = page.getCursor();
		}
	}

	/** What NewOfferEventPipelineHandler does with a screened offer: update the history, then mark it dirty. */
	private static OfferEvent record(AccountData account, OfferEvent offer)
	{
		offer.setMadeBy(RSN);
		item(account, offer.getItemId()).updateHistory(offer);
		account.getSync().markDirty(offer.getUuid());
		return offer;
	}

	private static OfferEvent offer(boolean buy, int filled, int price, Instant at, int slot, String state, int total,
									int itemId, int tick, int ticksSinceFirst)
	{
		OfferEvent o = Utils.offer(buy, filled, price, at, slot, net.runelite.api.GrandExchangeOfferState.valueOf(state),
			tick, ticksSinceFirst, total);
		o.setItemId(itemId);
		o.setSpent((long) filled * price);
		return o;
	}

	private static FlippingItem item(AccountData account, int itemId)
	{
		for (FlippingItem item : account.getTrades())
		{
			if (item.getItemId() == itemId)
			{
				return item;
			}
		}
		FlippingItem item = new FlippingItem(itemId, "Item " + itemId, 100, RSN);
		item.setValidFlippingPanelItem(true);
		account.getTrades().add(item);
		return item;
	}

	private static OfferEvent find(AccountData account, String id)
	{
		for (FlippingItem item : account.getTrades())
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (id.equals(o.getUuid()))
				{
					return o;
				}
			}
		}
		return null;
	}

	private static void log(String message)
	{
		System.out.println("[osrs.cloud e2e] " + message);
	}
}
