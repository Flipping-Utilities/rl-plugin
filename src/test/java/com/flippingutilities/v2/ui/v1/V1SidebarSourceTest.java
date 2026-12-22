package com.flippingutilities.v2.ui.v1;

import com.flippingutilities.v2.ui.model.WatchRow;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import java.util.Collections;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.HistoryManager;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.storage.StarStore;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.SearchHit;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.runelite.api.GrandExchangeOfferState;
import org.junit.Before;
import org.junit.Test;

public class V1SidebarSourceTest
{
	private static final ZoneId ZONE = ZoneId.of("UTC");
	private static final Instant NOW = Instant.parse("2026-12-15T12:00:00Z");
	private static final int WHIP = 4151;
	private static final int RUNE = 561;

	private final Map<String, AccountData> accounts = new LinkedHashMap<>();
	private final Map<String, Long> hidden = new HashMap<>();
	private final List<String> changed = new ArrayList<>();
	/** While true, the host's map throws like a HashMap the client thread is changing mid-copy. */
	private boolean writing;
	private V1SidebarSource source;
	@org.junit.Rule
	public org.junit.rules.TemporaryFolder folder = new org.junit.rules.TemporaryFolder();
	private StarStore stars;

	@Before
	public void setUp()
	{
		start();
	}

	/** A start of the plugin: 1.x reads its frozen files, 2.0 its own. */
	private void start()
	{
		accounts.clear();
		stars = new StarStore(net.runelite.client.util.Filepath.Unchecked.getRooted(folder.getRoot().toPath()));
		try
		{
			stars.refresh();
		}
		catch (java.io.IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
		AccountData main = account("111", NOW.minus(2, ChronoUnit.HOURS));
		// a buy and a sale two days ago: one flip
		main.getTrades().add(item(WHIP, "Abyssal whip", "Novitas",
			offer(true, WHIP, 2, 1_700_000, NOW.minus(50, ChronoUnit.HOURS)),
			offer(false, WHIP, 2, 1_800_000, NOW.minus(48, ChronoUnit.HOURS))));
		// a sale with no buy: missing buy
		main.getTrades().add(item(RUNE, "Nature rune", "Novitas",
			offer(false, RUNE, 1_000, 120, NOW.minus(3, ChronoUnit.HOURS))));
		accounts.put("Novitas", main);
		// the same account under its old name: a former name, not a second account
		AccountData old = account("111", NOW.minus(30, ChronoUnit.DAYS));
		old.setLastModifiedAt(NOW.minus(30, ChronoUnit.DAYS));
		accounts.put("Novi", old);
		accounts.put("Pak hem", account("222", NOW.minus(1, ChronoUnit.DAYS)));
		source = new V1SidebarSource(new Host(), NOW::toEpochMilli);
	}

	private final class Host implements V1SidebarSource.Host
	{
		@Override
		public Map<String, AccountData> accounts()
		{
			if (!writing)
			{
				return accounts;
			}
			return new java.util.AbstractMap<String, AccountData>()
			{
				@Override
				public java.util.Set<Map.Entry<String, AccountData>> entrySet()
				{
					throw new java.util.ConcurrentModificationException();
				}
			};
		}

		@Override
		public String loggedInAccount()
		{
			return "Novitas";
		}

		@Override
		public LiveSnapshot live()
		{
			return LiveSnapshot.EMPTY;
		}

		@Override
		public long idleMs()
		{
			return 600_000;
		}

		@Override
		public void markChanged(String displayName)
		{
			changed.add(displayName);
		}

		@Override
		public StarStore stars()
		{
			return stars;
		}

		@Override
		public String starAccount(String accountId)
		{
			return accountId;
		}

		@Override
		public void starsChanged()
		{
		}

		@Override
		public Long hiddenBefore(String accountId)
		{
			return hidden.get(accountId);
		}

		@Override
		public void setHiddenBefore(String accountId, Long ms)
		{
			if (ms == null)
			{
				hidden.remove(accountId);
			}
			else
			{
				hidden.put(accountId, ms);
			}
		}

		@Override
		public String game()
		{
			return null;
		}

		@Override
		public ZoneId zone()
		{
			return ZONE;
		}
	}

	private static AccountData account(String id, Instant sessionStart)
	{
		AccountData d = new AccountData();
		d.setAccountId(id);
		d.setSessionStartTime(sessionStart);
		d.setLastModifiedAt(NOW);
		return d;
	}

	private static FlippingItem item(int id, String name, String account, OfferEvent... offers)
	{
		FlippingItem item = new FlippingItem(id, name, 70, account);
		item.setHistory(new HistoryManager(new ArrayList<>(Arrays.asList(offers)), null, 0, 0));
		item.hydrate(70);
		return item;
	}

	private static OfferEvent offer(boolean buy, int itemId, int qty, long price, Instant at)
	{
		return new OfferEvent(UUID.randomUUID().toString(), buy, itemId, qty, price, at, 0,
			buy ? GrandExchangeOfferState.BOUGHT : GrandExchangeOfferState.SOLD, 0, 100, qty, null, false, null, null, 0, 0, null);
	}

	@Test
	public void watchlistItemWithoutAKnownLimitHasNoLimit()
	{
		// logged out (no live limits) and an item 1.x never learned a GE limit for: no limit, not a crash
		FlippingItem noLimit = new FlippingItem(RUNE + 1, "Law rune", 0, "Novitas");
		noLimit.setHistory(new HistoryManager(new ArrayList<>(Collections.singletonList(
			offer(true, RUNE + 1, 10, 200, NOW.minus(1, ChronoUnit.HOURS)))), null, 0, 0));
		noLimit.hydrate(0);
		accounts.get("Novitas").getTrades().add(noLimit);
		TradeSnapshot t = source.trade(AccountScope.of("111"), NOW.toEpochMilli());
		WatchRow row = t.getWatchlist().stream().filter(r -> r.getItemId() == RUNE + 1).findFirst().orElse(null);
		assertNotNull(row);
		assertNull(row.getLimit());
	}

	@Test
	public void accountsAreKeyedByHashWithFormerNames()
	{
		List<AccountRef> refs = source.accounts();
		assertEquals(2, refs.size());
		AccountRef novitas = refs.get(0);
		assertEquals("111", novitas.getId());
		assertEquals("Novitas", novitas.getDisplayName());
		assertEquals(Arrays.asList("Novi"), novitas.getFormerNames());
		assertTrue(novitas.isLoggedIn());
		assertFalse(refs.get(1).isLoggedIn());
	}

	@Test
	public void profitCountsFlipsInThePeriodOnly()
	{
		ProfitSnapshot all = source.profit(AccountScope.of("111"), Period.ALL, NOW.toEpochMilli());
		assertTrue(all.isHasHistory());
		assertEquals(1, all.getFlips());
		assertTrue(all.getProfit() > 100_000 && all.getProfit() < 200_000);
		assertEquals(1, all.getItems().size());
		assertEquals(WHIP, all.getItems().get(0).getItemId());
		assertFalse(all.getBars().isEmpty());
		assertEquals(all.getProfit(), all.getBars().stream().mapToLong(b -> b.getFlips()).sum());

		ProfitSnapshot today = source.profit(AccountScope.of("111"), Period.TODAY, NOW.toEpochMilli());
		assertEquals(0, today.getFlips());
		assertTrue(today.isHasHistory());
	}

	@Test
	public void hideHistoryIsAViewFilterWithUndo()
	{
		ActionResult r = source.hideHistoryBefore(AccountScope.of("111"), LocalDate.of(2026, 12, 14));
		assertTrue(r.isOk());
		ProfitSnapshot all = source.profit(AccountScope.of("111"), Period.ALL, NOW.toEpochMilli());
		assertEquals(0, all.getFlips());
		assertEquals(hidden.get("111"), all.getHiddenBeforeMs());
		r.getUndo().run();
		assertNull(hidden.get("111"));
		assertEquals(1, source.profit(AccountScope.of("111"), Period.ALL, NOW.toEpochMilli()).getFlips());
	}

	@Test
	public void itemPageListsFlipsAndMissingBuys()
	{
		ItemPageSnapshot whip = source.item(AccountScope.of("111"), WHIP, new ItemQuery(Period.ALL, null, 1), NOW.toEpochMilli());
		assertEquals("Abyssal whip", whip.getItemName());
		assertEquals(1, whip.getHistory().size());
		assertEquals(HistoryKind.FLIP, whip.getHistory().get(0).getKind());
		assertEquals(2, whip.getFills().size());

		ItemPageSnapshot rune = source.item(AccountScope.of("111"), RUNE, new ItemQuery(Period.ALL, null, 1), NOW.toEpochMilli());
		assertEquals(HistoryKind.MISSING_BUY, rune.getHistory().get(0).getKind());
		assertNull(rune.getHistory().get(0).getProfit());
	}

	@Test
	public void searchFindsYourItemsWithProfit()
	{
		List<SearchHit> hits = source.searchMine(AccountScope.ALL, "whip", 5);
		assertEquals(1, hits.size());
		assertTrue(hits.get(0).isMine());
		assertTrue(hits.get(0).getProfit() > 0);
		assertTrue(source.searchMine(AccountScope.ALL, " ", 5).isEmpty());
	}

	@Test
	public void resetSessionCanBeUndone()
	{
		AccountData main = accounts.get("Novitas");
		Instant before = main.getSessionStartTime();
		ActionResult r = source.resetSession(AccountScope.of("222"));
		assertTrue(r.isOk());
		assertEquals(before, main.getSessionStartTime());
		r = source.resetSession(AccountScope.of("111"));
		assertTrue(main.getSessionStartTime().isAfter(before));
		assertTrue(changed.contains("Novitas"));
		r.getUndo().run();
		assertEquals(before, main.getSessionStartTime());
	}

	private WatchRow watched(int itemId)
	{
		return source.trade(AccountScope.of("111"), NOW.toEpochMilli()).getWatchlist().stream()
			.filter(r -> r.getItemId() == itemId).findFirst().orElse(null);
	}

	@Test
	public void starsAndUnstarsSurviveARestart()
	{
		assertTrue(source.setStarred(AccountScope.of("111"), WHIP, "Abyssal whip", true).isOk());
		assertTrue(watched(WHIP).isStarred());
		start();
		assertTrue("starred after a restart", watched(WHIP).isStarred());
		assertTrue(source.starred(AccountScope.of("111"), WHIP));
		assertFalse("per account", source.starred(AccountScope.of("222"), WHIP));

		assertTrue(source.setStarred(AccountScope.of("111"), WHIP, "Abyssal whip", false).isOk());
		start();
		assertFalse("the removal too", watched(WHIP).isStarred());
	}

	@Test
	public void the1xStarsAreTheStartAndTheirRemovalStays()
	{
		accounts.get("Novitas").getTrades().get(0).setFavorite(true);
		accounts.get("Novitas").getTrades().get(1).setFavorite(true);
		assertTrue("before they are taken over", watched(WHIP).isStarred());
		source.setStarred(AccountScope.of("111"), WHIP, "Abyssal whip", false);
		start();
		accounts.get("Novitas").getTrades().get(0).setFavorite(true); // the frozen file still says so
		assertFalse(watched(WHIP).isStarred());
		assertTrue("the other one came along", watched(RUNE).isStarred());
	}

	@Test
	public void anItemThe1xCopyDoesntKnowCanBeStarred()
	{
		int bolt = 9_144;
		long version = source.version();
		ActionResult r = source.setStarred(AccountScope.of("111"), bolt, "Runite bolts", true);
		assertTrue(r.isOk());
		assertTrue(source.version() != version);
		start();
		WatchRow row = watched(bolt);
		assertNotNull(row);
		assertEquals("Runite bolts", row.getItemName());
		assertTrue(row.isStarred());
		assertNull(row.getLimit());

		// an account with no 1.x copy at all
		assertTrue(source.setStarred(AccountScope.of("333"), bolt, "Runite bolts", true).isOk());
		assertTrue(source.starred(AccountScope.of("333"), bolt));
	}

	@Test
	public void starringCanBeUndone()
	{
		stars1x(stars, "222");
		ActionResult r = source.setStarred(AccountScope.ALL, WHIP, "Abyssal whip", true);
		assertTrue(source.starred(AccountScope.of("111"), WHIP));
		r.getUndo().run();
		assertFalse(source.starred(AccountScope.of("111"), WHIP));
		assertEquals("starred before, with its code", "w", stars.of("222").get(WHIP).getCode());
	}

	private static void stars1x(StarStore stars, String account)
	{
		try
		{
			stars.fill(account, null, Collections.singletonMap(WHIP, new StarStore.Star("Abyssal whip", "w")));
		}
		catch (java.io.IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	@Test
	public void onlyWhatThe1xDataCanDoIsOffered()
	{
		assertTrue(source.supports(SidebarActions.Kind.RESET_SESSION));
		assertTrue(source.supports(SidebarActions.Kind.STAR));
		assertFalse(source.supports(SidebarActions.Kind.MOVE));
		assertFalse(source.supports(SidebarActions.Kind.SWAP));
		assertFalse(source.supports(SidebarActions.Kind.RESOLVE));
	}

	@Test
	public void versionChangesWhenTradesArrive()
	{
		long v = source.version();
		accounts.get("Pak hem").getTrades().add(item(RUNE, "Nature rune", "Pak hem", offer(true, RUNE, 10, 110, NOW)));
		assertTrue(v != source.version());
	}

	/** A copy that keeps colliding with a client-thread write shows the last accounts, never none. */
	@Test
	public void aConcurrentWriteKeepsTheLastAccounts()
	{
		List<com.flippingutilities.v2.ui.model.AccountRef> before = source.accounts();
		long version = source.version();
		assertEquals(2, before.size());
		writing = true;
		assertEquals(before, source.accounts());
		assertEquals(version, source.version());
	}
}
