package com.flippingutilities.sync;

import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.AccountSyncState;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Trade sync with osrs.cloud, per the player sync contract (prices.osrs.cloud docs/player-sync.md, "Client
 * algorithm"). One {@link #syncOnce()} pass: register accounts, sync the flip calculation preference, push the
 * outbox in chunks, apply the push results, pull until there is nothing more, apply the pulled trades and save the
 * cursor. Network calls are made on the calling (sync) thread; every read or write of the history goes through
 * {@link SyncHost#onDataThread}.
 */
@Slf4j
public class SyncEngine
{
	public static final int PUSH_CHUNK = 2000;
	public static final int PULL_LIMIT = 1000;
	/** Items created by a pull only show in the flipping panel if they were traded recently. */
	private static final long RECENT_MS = Duration.ofDays(1).toMillis();

	private final SiteAuth auth;
	private final SiteApi api;
	private final SyncHost host;
	private final LongSupplier clock;

	/** accountId|game|rsn registered with PUT /accounts for the current user. */
	private final Set<String> registered = new HashSet<>();
	/** accountIds owned by another site user: never pushed. */
	private final Set<String> blockedAccounts = new HashSet<>();
	private String registeredFor;

	@Getter
	private volatile SyncStatus status = SyncStatus.idle();

	public SyncEngine(SiteAuth auth, SiteApi api, SyncHost host, LongSupplier clock)
	{
		this.auth = auth;
		this.api = api;
		this.host = host;
		this.clock = clock;
	}

	static final class StaleDataException extends Exception
	{
		StaleDataException()
		{
			super("the loaded history changed during the sync");
		}
	}

	/** A trade on its way to the server. */
	static final class Outgoing
	{
		final String account;
		final Trade trade;
		final String fingerprint;
		final boolean tombstone;

		Outgoing(String account, Trade trade, boolean tombstone)
		{
			this.account = account;
			this.trade = trade;
			this.fingerprint = TradeMerge.fingerprint(trade);
			this.tombstone = tombstone;
		}
	}

	/**
	 * Runs one full sync pass. Never throws; the outcome is in {@link #getStatus()}.
	 */
	public synchronized SyncStatus syncOnce()
	{
		if (!host.syncEnabled() || !auth.isLoggedIn())
		{
			return status;
		}
		long generation = host.dataGeneration();
		String game = host.game();
		SyncStatus.Builder result = new SyncStatus.Builder(clock.getAsLong(), status.getLastSuccessAt());
		try
		{
			String userId = auth.getUserId();
			if (!userId.equals(registeredFor))
			{
				registered.clear();
				blockedAccounts.clear();
				registeredFor = userId;
			}
			registerAccounts(generation, game, result);
			syncPrefs();
			push(generation, game, userId, result);
			pull(generation, game, userId, result);
			status = result.success();
		}
		catch (StaleDataException e)
		{
			log.debug("sync pass abandoned: {}", e.getMessage());
			status = result.failure("Interrupted, retrying");
		}
		catch (SiteAuth.NotLoggedInException e)
		{
			status = result.failure("Not logged in");
		}
		catch (SiteApiException e)
		{
			log.warn("osrs.cloud sync failed: {}", e.getMessage());
			status = result.failure(e.getMessage());
		}
		catch (IOException e)
		{
			log.debug("osrs.cloud sync failed", e);
			status = result.failure("Can't reach osrs.cloud");
		}
		catch (Exception e)
		{
			log.warn("osrs.cloud sync failed", e);
			status = result.failure(e.toString());
		}
		return status;
	}

	private <T> T data(long generation, java.util.concurrent.Callable<T> op) throws Exception
	{
		return host.onDataThread(() -> {
			if (host.dataGeneration() != generation)
			{
				throw new StaleDataException();
			}
			return op.call();
		});
	}

	// ------------------------------------------------------------------ accounts

	private void registerAccounts(long generation, String game, SyncStatus.Builder result) throws Exception
	{
		Map<String, String> rsnByAccountId = data(generation, () -> {
			Map<String, String> ids = new HashMap<>();
			host.accounts().forEach((name, data) -> {
				if (data.getAccountId() != null)
				{
					ids.put(data.getAccountId(), name);
				}
			});
			return ids;
		});
		for (Map.Entry<String, String> account : rsnByAccountId.entrySet())
		{
			String key = account.getKey() + "|" + game + "|" + account.getValue();
			if (registered.contains(key) || blockedAccounts.contains(account.getKey()))
			{
				continue;
			}
			try
			{
				auth.withJwt(jwt -> {
					api.putAccount(jwt, account.getKey(), game, account.getValue());
					return null;
				});
				registered.add(key);
			}
			catch (SiteApiException e)
			{
				if (e.getStatus() == 409 || SiteApiException.ACCOUNT_OWNED_BY_OTHER_USER.equals(e.getCode()))
				{
					log.warn("{} belongs to another osrs.cloud user, not syncing it", account.getValue());
					blockedAccounts.add(account.getKey());
					result.blocked(account.getValue());
				}
				else
				{
					throw e;
				}
			}
		}
	}

	// ------------------------------------------------------------------ prefs

	private void syncPrefs() throws Exception
	{
		SiteApi.Prefs local = new SiteApi.Prefs();
		local.setFlipAlgorithm(host.localFlipAlgorithm().wireName());
		local.setHybridCutoverAt(host.localHybridCutoverAt());
		if (auth.getSession().isPrefsDirty())
		{
			auth.withJwt(jwt -> {
				api.putPrefs(jwt, local);
				return null;
			});
			auth.updateSession(s -> s.setPrefsDirty(false));
			return;
		}
		SiteApi.Prefs remote = auth.withJwt(api::getPrefs);
		if (remote == null)
		{
			return;
		}
		FlipAlgorithm remoteAlgorithm = FlipAlgorithm.fromWire(remote.getFlipAlgorithm());
		if (remote.getHybridCutoverAt() == null && local.getHybridCutoverAt() != null)
		{
			//the site never received this install's cutover (the moment the new version first ran): send ours
			auth.withJwt(jwt -> {
				api.putPrefs(jwt, local);
				return null;
			});
			return;
		}
		if (remoteAlgorithm != null && (remoteAlgorithm != host.localFlipAlgorithm()
			|| !Objects.equals(remote.getHybridCutoverAt(), local.getHybridCutoverAt())))
		{
			host.applyRemotePrefs(remoteAlgorithm, remote.getHybridCutoverAt());
		}
	}

	// ------------------------------------------------------------------ push

	private void push(long generation, String game, String userId, SyncStatus.Builder result) throws Exception
	{
		Set<String> backfilling = new HashSet<>();
		List<Outgoing> outbox = data(generation, () -> collectOutbox(game, userId, backfilling));
		if (outbox.isEmpty())
		{
			if (!backfilling.isEmpty())
			{
				data(generation, () -> markBackfilled(backfilling, userId));
			}
			return;
		}
		String deviceId = auth.getSession().getDeviceId();
		for (int from = 0; from < outbox.size(); from += PUSH_CHUNK)
		{
			List<Outgoing> chunk = outbox.subList(from, Math.min(outbox.size(), from + PUSH_CHUNK));
			List<Trade> trades = chunk.stream().map(o -> o.trade).collect(Collectors.toList());
			SiteApi.PushResponse response = auth.withJwt(jwt -> api.push(jwt, deviceId, trades));
			Map<String, SiteApi.PushResult> results = new HashMap<>();
			if (response != null && response.getResults() != null)
			{
				response.getResults().forEach(r -> results.put(r.getId(), r));
			}
			List<Outgoing> unacknowledged = data(generation, () -> acknowledge(chunk, results));
			unacknowledged.forEach(o -> backfilling.remove(o.account));
			result.pushed(chunk.size() - unacknowledged.size());
			result.rejected((int) results.values().stream().filter(r -> "rejected".equals(r.getStatus())).count());
		}
		if (!backfilling.isEmpty())
		{
			data(generation, () -> markBackfilled(backfilling, userId));
		}
	}

	/** Data thread. */
	private List<Outgoing> collectOutbox(String game, String userId, Set<String> backfilling)
	{
		List<Outgoing> outbox = new ArrayList<>();
		for (Map.Entry<String, AccountData> entry : host.accounts().entrySet())
		{
			AccountData account = entry.getValue();
			String accountId = account.getAccountId();
			if (accountId == null || blockedAccounts.contains(accountId))
			{
				continue;
			}
			AccountSyncState sync = account.getSync();
			Map<String, OfferEvent> byId = index(account);
			boolean backfill = sync.needsBackfill(userId);
			Collection<String> ids = backfill ? byId.keySet() : new ArrayList<>(sync.getDirty());
			for (String id : ids)
			{
				OfferEvent offer = byId.get(id);
				if (offer == null)
				{
					//replaced or deleted since it was marked
					sync.getDirty().remove(id);
					continue;
				}
				if (offer.getCurrentQuantityInTrade() <= 0 && !offer.isComplete())
				{
					//an order with nothing filled yet: pushed once it fills
					continue;
				}
				outbox.add(new Outgoing(entry.getKey(), TradeMapper.toTrade(offer, accountId, game), false));
			}
			for (OfferEvent tombstone : sync.getTombstones())
			{
				outbox.add(new Outgoing(entry.getKey(), TradeMapper.toTrade(tombstone, accountId, game), true));
			}
			if (backfill)
			{
				backfilling.add(entry.getKey());
			}
		}
		return outbox;
	}

	/** Data thread. Applies push results; returns the trades the server didn't answer for. */
	private List<Outgoing> acknowledge(List<Outgoing> sent, Map<String, SiteApi.PushResult> results)
	{
		List<Outgoing> unacknowledged = new ArrayList<>();
		Map<String, Map<String, OfferEvent>> indexes = new HashMap<>();
		Set<String> changed = new HashSet<>();
		for (Outgoing o : sent)
		{
			SiteApi.PushResult r = results.get(o.trade.getId());
			AccountData account = host.accounts().get(o.account);
			if (r == null || account == null)
			{
				unacknowledged.add(o);
				continue;
			}
			if ("rejected".equals(r.getStatus()))
			{
				log.warn("osrs.cloud rejected trade {}: {}", o.trade.getId(), r.getReason());
			}
			AccountSyncState sync = account.getSync();
			if (o.tombstone)
			{
				sync.getTombstones().removeIf(t -> t.getUuid().equals(o.trade.getId())
					&& TradeMerge.fingerprint(TradeMapper.toTrade(t, o.trade.getAccountId(), o.trade.getGame())).equals(o.fingerprint));
				changed.add(o.account);
				continue;
			}
			OfferEvent offer = indexes.computeIfAbsent(o.account, n -> index(account)).get(o.trade.getId());
			if (offer == null)
			{
				sync.getDirty().remove(o.trade.getId());
				continue;
			}
			if (r.getRev() != null && !r.getRev().equals(offer.getRev()))
			{
				offer.setRev(r.getRev());
				changed.add(o.account);
			}
			boolean unchangedSinceSent = TradeMerge.fingerprint(TradeMapper.toTrade(offer, o.trade.getAccountId(), o.trade.getGame()))
				.equals(o.fingerprint);
			if ((unchangedSinceSent || "rejected".equals(r.getStatus())) && sync.getDirty().remove(o.trade.getId()))
			{
				changed.add(o.account);
			}
		}
		if (!changed.isEmpty())
		{
			host.dataChanged(changed, false);
		}
		return unacknowledged;
	}

	/** Data thread. */
	private Void markBackfilled(Set<String> accounts, String userId)
	{
		for (String name : accounts)
		{
			AccountData account = host.accounts().get(name);
			if (account != null)
			{
				account.getSync().setBackfilledFor(userId);
			}
		}
		host.dataChanged(accounts, false);
		return null;
	}

	// ------------------------------------------------------------------ pull

	private void pull(long generation, String game, String userId, SyncStatus.Builder result) throws Exception
	{
		//the cursor lives next to the loaded history, so it is read and written on the data thread too
		SyncCursor cursor = data(generation, host::loadCursor);
		if (cursor == null || !userId.equals(cursor.getUserId()))
		{
			cursor = new SyncCursor();
			cursor.setUserId(userId);
			cursor.setCursor(0);
		}
		Map<String, String> knownRemoteRsns = null;
		while (true)
		{
			long since = cursor.getCursor();
			SiteApi.PullResponse page = auth.withJwt(jwt -> api.pull(jwt, game, since, PULL_LIMIT));
			if (page == null)
			{
				break;
			}
			List<Trade> trades = page.getTrades() == null ? new ArrayList<>() : page.getTrades();
			if (!trades.isEmpty())
			{
				Set<String> unknown = data(generation, () -> applyRemote(trades));
				if (!unknown.isEmpty())
				{
					if (knownRemoteRsns == null)
					{
						knownRemoteRsns = new HashMap<>();
						for (SiteApi.AccountInfo info : auth.withJwt(api::getAccounts))
						{
							if (game.equals(info.getGame()) || info.getGame() == null)
							{
								knownRemoteRsns.put(info.getAccountId(), info.getRsn());
							}
						}
					}
					Map<String, String> rsns = knownRemoteRsns;
					List<Trade> retry = trades.stream().filter(t -> unknown.contains(t.getAccountId())).collect(Collectors.toList());
					data(generation, () -> {
						createAccounts(unknown, rsns);
						return applyRemote(retry);
					});
				}
				result.pulled(trades.size());
			}
			cursor.setCursor(Math.max(cursor.getCursor(), page.getCursor()));
			SyncCursor save = cursor;
			data(generation, () -> {
				host.saveCursor(save);
				return null;
			});
			if (!page.isHasMore() || page.getCursor() <= since)
			{
				break;
			}
		}
	}

	/** Data thread. Creates local accounts for site accounts that have trades but no local history yet. */
	private Void createAccounts(Set<String> accountIds, Map<String, String> rsns)
	{
		for (String accountId : accountIds)
		{
			String rsn = rsns.get(accountId);
			if (rsn == null || rsn.isEmpty())
			{
				continue;
			}
			AccountData existing = host.accounts().get(rsn);
			if (existing != null)
			{
				if (existing.getAccountId() == null)
				{
					existing.setAccountId(accountId);
				}
				continue;
			}
			AccountData created = host.createAccount(rsn);
			if (created != null)
			{
				created.setAccountId(accountId);
			}
		}
		return null;
	}

	/**
	 * Data thread. Upserts pulled trades into the history: new trades become offers, existing ones are merged with
	 * the client rules, tombstones remove the offer. Returns the account ids that have no local account.
	 */
	Set<String> applyRemote(List<Trade> trades)
	{
		Map<String, String> nameByAccountId = new HashMap<>();
		host.accounts().forEach((name, data) -> {
			if (data.getAccountId() != null)
			{
				nameByAccountId.put(data.getAccountId(), name);
			}
		});
		Set<String> unknown = new HashSet<>();
		Set<String> changed = new HashSet<>();
		Map<String, Map<String, FlippingItem>> itemByOfferId = new HashMap<>();
		for (Trade t : trades)
		{
			String name = nameByAccountId.get(t.getAccountId());
			if (name == null)
			{
				unknown.add(t.getAccountId());
				continue;
			}
			AccountData account = host.accounts().get(name);
			Map<String, FlippingItem> owners = itemByOfferId.computeIfAbsent(name, n -> itemIndex(account));
			if (applyRemote(name, account, owners, t))
			{
				changed.add(name);
			}
		}
		if (!changed.isEmpty())
		{
			host.dataChanged(changed, true);
		}
		return unknown;
	}

	private boolean applyRemote(String name, AccountData account, Map<String, FlippingItem> owners, Trade t)
	{
		AccountSyncState sync = account.getSync();
		FlippingItem owner = owners.get(t.getId());
		OfferEvent local = owner == null ? null : find(owner, t.getId());

		if (t.isDeleted())
		{
			boolean removedTombstone = sync.getTombstones().removeIf(x -> x.getUuid().equals(t.getId())
				&& TradeMerge.modifiedAt(TradeMapper.toTrade(x, null, null)) <= TradeMerge.modifiedAt(t));
			if (local == null)
			{
				return removedTombstone;
			}
			Trade current = TradeMapper.toTrade(local, t.getAccountId(), t.getGame());
			if (!TradeMerge.incomingUserFieldsWin(current, t) && TradeMerge.modifiedAt(current) > 0)
			{
				//un-deleted locally after the deletion: our newer edit is pushed next time
				return removedTombstone;
			}
			owner.getHistory().getCompressedOfferEvents().remove(local);
			owners.remove(t.getId());
			sync.getDirty().remove(t.getId());
			rehydrate(owner);
			return true;
		}

		if (local == null)
		{
			if (sync.getTombstones().stream().anyMatch(x -> x.getUuid().equals(t.getId())))
			{
				//deleted here and not pushed yet; the tombstone wins when it is (newer modifiedAt)
				return false;
			}
			OfferEvent offer = TradeMapper.toOfferEvent(t, name);
			FlippingItem item = itemFor(name, account, t.getItemId(), t.getUpdatedAt());
			insertChronologically(item, offer);
			owners.put(t.getId(), item);
			rehydrate(item);
			return true;
		}

		Trade current = TradeMapper.toTrade(local, t.getAccountId(), t.getGame());
		boolean changed = false;
		if (TradeMerge.incomingFactsWin(current, t))
		{
			boolean moved = t.getItemId() != local.getItemId();
			boolean retimed = t.getUpdatedAt() != current.getUpdatedAt();
			TradeMapper.applyFillFacts(t, local);
			if (Trade.SOURCE_SITE.equals(t.getSource()))
			{
				local.setSource(Trade.SOURCE_SITE);
			}
			if (moved || retimed)
			{
				owner.getHistory().getCompressedOfferEvents().remove(local);
				FlippingItem target = moved ? itemFor(name, account, t.getItemId(), t.getUpdatedAt()) : owner;
				insertChronologically(target, local);
				owners.put(t.getId(), target);
				if (moved)
				{
					rehydrate(owner);
				}
				owner = target;
			}
			changed = true;
		}
		if (TradeMerge.incomingUserFieldsWin(current, t))
		{
			TradeMapper.applyUserFields(t, local);
			changed = true;
		}
		if (t.getRev() != null && !t.getRev().equals(local.getRev()))
		{
			local.setRev(t.getRev());
			changed = true;
		}
		if (changed)
		{
			rehydrate(owner);
		}
		return changed;
	}

	private FlippingItem itemFor(String accountName, AccountData account, int itemId, long tradeTime)
	{
		for (FlippingItem item : account.getTrades())
		{
			if (item.getItemId() == itemId)
			{
				return item;
			}
		}
		FlippingItem item = new FlippingItem(itemId, host.itemName(itemId), host.geLimit(itemId), accountName);
		item.setValidFlippingPanelItem(clock.getAsLong() - tradeTime < RECENT_MS);
		account.getTrades().add(0, item);
		return item;
	}

	private static void insertChronologically(FlippingItem item, OfferEvent offer)
	{
		List<OfferEvent> offers = item.getHistory().getCompressedOfferEvents();
		int i = offers.size();
		while (i > 0 && offers.get(i - 1).getTime().isAfter(offer.getTime()))
		{
			i--;
		}
		offers.add(i, offer);
	}

	private static void rehydrate(FlippingItem item)
	{
		//recomputes the latest buy/sell, names and madeBy from the history
		item.hydrate(item.getTotalGELimit());
	}

	private static OfferEvent find(FlippingItem item, String id)
	{
		for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
		{
			if (id.equals(o.getUuid()))
			{
				return o;
			}
		}
		return null;
	}

	private static Map<String, OfferEvent> index(AccountData account)
	{
		Map<String, OfferEvent> byId = new HashMap<>();
		for (FlippingItem item : account.getTrades())
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (o.getUuid() != null)
				{
					byId.put(o.getUuid(), o);
				}
			}
		}
		return byId;
	}

	private static Map<String, FlippingItem> itemIndex(AccountData account)
	{
		Map<String, FlippingItem> owners = new HashMap<>();
		for (FlippingItem item : account.getTrades())
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (o.getUuid() != null)
				{
					owners.put(o.getUuid(), item);
				}
			}
		}
		return owners;
	}

	/** Number of trades waiting to be pushed (approximate when a backfill is pending). Data thread. */
	public int pendingCount(String userId)
	{
		int count = 0;
		for (AccountData account : host.accounts().values())
		{
			if (account.getAccountId() == null)
			{
				continue;
			}
			AccountSyncState sync = account.getSync();
			if (userId != null && sync.needsBackfill(userId))
			{
				count += account.getTrades().stream().mapToInt(i -> i.getHistory().getCompressedOfferEvents().size()).sum();
			}
			else
			{
				count += sync.getDirty().size();
			}
			count += sync.getTombstones().size();
		}
		return count;
	}
}
