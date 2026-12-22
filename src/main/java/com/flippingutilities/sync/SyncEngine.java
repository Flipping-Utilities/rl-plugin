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
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * Trade sync with osrs.cloud, per the player sync contract (prices.osrs.cloud docs/player-sync.md, "Client
 * algorithm"). One {@link #syncOnce()} pass: register accounts, sync the flip calculation preference, push the
 * outbox in chunks, apply the push results, pull until there is nothing more (at most {@link #MAX_PULL_PAGES} pages),
 * apply the pulled trades and save the cursor. Network calls are made on the calling (sync) thread; every read or
 * write of the history goes through {@link SyncHost#onDataThread}.
 */
@Slf4j
public class SyncEngine
{
	public static final int PUSH_CHUNK = 2000;
	public static final int PULL_LIMIT = 1000;
	/** Pull pages per pass: a large download goes on in the next pass ({@link #isBehind()}), not in one long one. */
	public static final int MAX_PULL_PAGES = 20;
	/** Waits of the periodic sync after failures ({@link RetryBackoff}): from one period to 15 minutes. */
	static final long MIN_BACKOFF_MS = 30_000;
	static final long MAX_BACKOFF_MS = 900_000;
	/** Items created by a pull only show in the flipping panel if they were traded recently. */
	private static final long RECENT_MS = Duration.ofDays(1).toMillis();

	private final SiteAuth auth;
	private final SiteApi api;
	private final SyncHost host;
	private final LongSupplier clock;
	private final Random jitter;

	/** Failed passes in a row, and when {@link #syncIfDue()} may try again. */
	private int failures;
	@Getter
	private volatile long backoffUntil;
	/** The site's prefs are read at start, after a sign-in or account login, and after a failed pass. */
	private volatile boolean prefsDue = true;
	/** The last pass stopped pulling at {@link #MAX_PULL_PAGES} with more to come. */
	private volatile boolean behind;

	/** accountId|game|rsn registered with PUT /accounts for the current user. */
	private final Set<String> registered = new HashSet<>();
	/** accountIds owned by another site user: never pushed. */
	private final Set<String> blockedAccounts = new HashSet<>();
	private String registeredFor;

	@Getter
	private volatile SyncStatus status = SyncStatus.idle();

	public SyncEngine(SiteAuth auth, SiteApi api, SyncHost host, LongSupplier clock)
	{
		this(auth, api, host, clock, new Random());
	}

	SyncEngine(SiteAuth auth, SiteApi api, SyncHost host, LongSupplier clock, Random jitter)
	{
		this.auth = auth;
		this.api = api;
		this.host = host;
		this.clock = clock;
		this.jitter = jitter;
	}

	/** The next pass reads the site's flip calculation preference again. */
	public void refreshPrefs()
	{
		prefsDue = true;
	}

	/** The last pass pulled {@link #MAX_PULL_PAGES} pages and the site has more: run another one soon. */
	public boolean isBehind()
	{
		return behind;
	}

	/**
	 * The periodic pass: {@link #syncOnce()} unless the last failures asked to wait (doubling backoff with jitter, and
	 * never before the site's Retry-After).
	 */
	public synchronized SyncStatus syncIfDue()
	{
		if (clock.getAsLong() < backoffUntil)
		{
			return status;
		}
		return syncOnce();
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
		behind = false;
		try
		{
			String userId = auth.getUserId();
			if (!userId.equals(registeredFor))
			{
				registered.clear();
				blockedAccounts.clear();
				registeredFor = userId;
				prefsDue = true;
			}
			registerAccounts(generation, game, result);
			syncPrefs();
			push(generation, game, userId, result);
			pull(generation, game, userId, result);
			status = result.success();
			failures = 0;
			backoffUntil = 0;
		}
		catch (StaleDataException e)
		{
			// the history was switched or reloaded: nothing to wait for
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
			failed(e.getRetryAfterSeconds() * 1000, !e.isRetryable());
		}
		catch (IOException e)
		{
			log.debug("osrs.cloud sync failed", e);
			status = result.failure("Can't reach osrs.cloud");
			failed(0, false);
		}
		catch (Exception e)
		{
			log.warn("osrs.cloud sync failed", e);
			status = result.failure(e.toString());
			failed(0, false);
		}
		return status;
	}

	private void failed(long retryAfterMs, boolean permanent)
	{
		failures++;
		backoffUntil = clock.getAsLong()
			+ RetryBackoff.delayMs(MIN_BACKOFF_MS, MAX_BACKOFF_MS, failures, retryAfterMs, permanent, jitter.nextDouble());
		// the prefs may have changed on the site meanwhile: read them again once it answers
		prefsDue = true;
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
			prefsDue = false;
			return;
		}
		if (!prefsDue)
		{
			// read at start, sign-in, account login and after a failure, not on every pass
			return;
		}
		SiteApi.Prefs remote = auth.withJwt(api::getPrefs);
		prefsDue = false;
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
			boolean backfill = sync.needsBackfill(userId);
			// indexing walks the whole history (client thread): only for accounts with something to send
			Map<String, OfferEvent> byId = backfill || !sync.getDirty().isEmpty() ? index(account) : Collections.emptyMap();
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
		SyncCursor held = cursor;
		// accounts 1.x has back since their trades were held: pull again from where the first one was held
		Long again = data(generation, () -> released(held));
		if (again != null && again < cursor.getCursor())
		{
			log.info("pulling again from rev {}: trades held while 2.0 wrote an account can be stored now", again);
			cursor.setCursor(again);
		}
		for (int pages = 1; ; pages++)
		{
			long since = cursor.getCursor();
			SiteApi.PullResponse page = auth.withJwt(jwt -> api.pull(jwt, game, since, PULL_LIMIT));
			if (page == null)
			{
				break;
			}
			List<Trade> all = page.getTrades() == null ? new ArrayList<>() : page.getTrades();
			Set<String> owned = all.isEmpty() ? Collections.emptySet() : data(generation, () -> ownedBy2(all));
			if (!owned.isEmpty())
			{
				// 1.x's copy of those accounts is never saved (2.0 writes their file): their trades are held back and
				// pulled again once 1.x has the file back; the other accounts' trades are applied (review M12, m4)
				if (cursor.getHeldFrom() == null)
				{
					cursor.setHeldFrom(new HashMap<>());
				}
				for (String id : owned)
				{
					if (cursor.getHeldFrom().putIfAbsent(id, since) == null)
					{
						log.info("pulled trades of an account 2.0 writes are held back until 1.x has its file again");
					}
				}
			}
			List<Trade> trades = owned.isEmpty() ? all
				: all.stream().filter(t -> !owned.contains(t.getAccountId())).collect(Collectors.toList());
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
			if (pages >= MAX_PULL_PAGES)
			{
				// the cursor is saved: the next pass goes on from here
				behind = true;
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

	/** Where a local trade lives. */
	private static final class Located
	{
		FlippingItem item;
		final OfferEvent offer;

		Located(FlippingItem item, OfferEvent offer)
		{
			this.item = item;
			this.offer = offer;
		}
	}

	private enum Applied
	{
		NOTHING, REV_ONLY, HISTORY
	}

	/**
	 * Data thread. Upserts pulled trades into the history: new trades become offers, existing ones are merged with
	 * the client rules, tombstones remove the offer. Returns the account ids that have no local account.
	 * Touched items are re-sorted and re-hydrated once at the end, so large pulls stay linear.
	 */
	/** The account ids of {@code trades} whose file 2.0 writes. Data thread. */
	private Set<String> ownedBy2(List<Trade> trades)
	{
		Map<String, String> nameByAccountId = nameByAccountId();
		Set<String> out = new HashSet<>();
		for (Trade t : trades)
		{
			String name = nameByAccountId.get(t.getAccountId());
			if (name != null && host.ownedBy2(name))
			{
				out.add(t.getAccountId());
			}
		}
		return out;
	}

	/**
	 * Data thread: forgets the held accounts 1.x has back and returns the earliest rev to pull again from for them, or
	 * null.
	 */
	private Long released(SyncCursor cursor)
	{
		if (cursor.getHeldFrom() == null || cursor.getHeldFrom().isEmpty())
		{
			return null;
		}
		Map<String, String> nameByAccountId = nameByAccountId();
		Long from = null;
		for (java.util.Iterator<Map.Entry<String, Long>> it = cursor.getHeldFrom().entrySet().iterator(); it.hasNext(); )
		{
			Map.Entry<String, Long> e = it.next();
			String name = nameByAccountId.get(e.getKey());
			if (name == null || !host.ownedBy2(name))
			{
				from = from == null ? e.getValue() : Math.min(from, e.getValue());
				it.remove();
			}
		}
		return from;
	}

	private Map<String, String> nameByAccountId()
	{
		Map<String, String> out = new HashMap<>();
		host.accounts().forEach((name, data) -> {
			if (data.getAccountId() != null)
			{
				out.put(data.getAccountId(), name);
			}
		});
		return out;
	}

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
		Set<String> saved = new HashSet<>();
		Set<String> historyChanged = new HashSet<>();
		Map<String, Map<String, Located>> indexes = new HashMap<>();
		Set<FlippingItem> touched = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
		for (Trade t : trades)
		{
			String name = nameByAccountId.get(t.getAccountId());
			if (name == null)
			{
				unknown.add(t.getAccountId());
				continue;
			}
			AccountData account = host.accounts().get(name);
			Map<String, Located> index = indexes.computeIfAbsent(name, n -> locate(account));
			Applied applied = applyRemote(name, account, index, t, touched);
			if (applied != Applied.NOTHING)
			{
				saved.add(name);
			}
			if (applied == Applied.HISTORY)
			{
				historyChanged.add(name);
			}
		}
		for (FlippingItem item : touched)
		{
			item.getHistory().getCompressedOfferEvents().sort(java.util.Comparator.comparing(OfferEvent::getTime));
			//recomputes the latest buy/sell, names and madeBy from the history
			item.hydrate(item.getTotalGELimit());
		}
		if (!saved.isEmpty())
		{
			host.dataChanged(saved, !historyChanged.isEmpty());
		}
		return unknown;
	}

	private Applied applyRemote(String name, AccountData account, Map<String, Located> index, Trade t, Set<FlippingItem> touched)
	{
		AccountSyncState sync = account.getSync();
		Located found = index.get(t.getId());

		if (t.isDeleted())
		{
			boolean removedTombstone = sync.getTombstones().removeIf(x -> x.getUuid().equals(t.getId())
				&& TradeMerge.modifiedAt(TradeMapper.toTrade(x, null, null)) <= TradeMerge.modifiedAt(t));
			if (found == null)
			{
				return removedTombstone ? Applied.REV_ONLY : Applied.NOTHING;
			}
			Trade current = TradeMapper.toTrade(found.offer, t.getAccountId(), t.getGame());
			if (!TradeMerge.incomingUserFieldsWin(current, t) && TradeMerge.modifiedAt(current) > 0)
			{
				//edited here after the deletion: our newer edit is pushed next time
				return removedTombstone ? Applied.REV_ONLY : Applied.NOTHING;
			}
			found.item.getHistory().getCompressedOfferEvents().remove(found.offer);
			index.remove(t.getId());
			sync.getDirty().remove(t.getId());
			touched.add(found.item);
			return Applied.HISTORY;
		}

		if (found == null)
		{
			if (sync.getTombstones().stream().anyMatch(x -> x.getUuid().equals(t.getId())))
			{
				//deleted here and not pushed yet; the tombstone is pushed next time
				return Applied.NOTHING;
			}
			OfferEvent offer = TradeMapper.toOfferEvent(t, name);
			FlippingItem item = itemFor(name, account, t.getItemId(), t.getUpdatedAt());
			item.getHistory().getCompressedOfferEvents().add(offer);
			index.put(t.getId(), new Located(item, offer));
			touched.add(item);
			return Applied.HISTORY;
		}

		OfferEvent local = found.offer;
		Trade current = TradeMapper.toTrade(local, t.getAccountId(), t.getGame());
		Applied applied = Applied.NOTHING;
		if (TradeMerge.incomingFactsWin(current, t))
		{
			boolean moved = t.getItemId() != local.getItemId();
			TradeMapper.applyFillFacts(t, local);
			if (Trade.SOURCE_SITE.equals(t.getSource()))
			{
				local.setSource(Trade.SOURCE_SITE);
			}
			if (moved)
			{
				found.item.getHistory().getCompressedOfferEvents().remove(local);
				touched.add(found.item);
				found.item = itemFor(name, account, t.getItemId(), t.getUpdatedAt());
				found.item.getHistory().getCompressedOfferEvents().add(local);
			}
			touched.add(found.item);
			applied = Applied.HISTORY;
		}
		if (TradeMerge.incomingUserFieldsWin(current, t))
		{
			TradeMapper.applyUserFields(t, local);
			touched.add(found.item);
			applied = Applied.HISTORY;
		}
		if (t.getRev() != null && !t.getRev().equals(local.getRev()))
		{
			local.setRev(t.getRev());
			if (applied == Applied.NOTHING)
			{
				applied = Applied.REV_ONLY;
			}
		}
		return applied;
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

	private static Map<String, Located> locate(AccountData account)
	{
		Map<String, Located> located = new HashMap<>();
		for (FlippingItem item : account.getTrades())
		{
			for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
			{
				if (o.getUuid() != null)
				{
					located.put(o.getUuid(), new Located(item, o));
				}
			}
		}
		return located;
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
