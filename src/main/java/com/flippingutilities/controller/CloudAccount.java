package com.flippingutilities.controller;

import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SiteAuth;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * The sidebar's osrs.cloud page over the sign-in ({@link OsrsCloudSession}), sync v2's status, and the settings.
 * {@link #cloud} is put together from what those keep in memory each time it is asked for, so it never lags and never
 * blocks.
 */
final class CloudAccount implements CloudSource
{
	/** After "Sync now", how long the page says it is syncing while no round answered. */
	private static final long SYNC_ASKED_MS = 15_000;

	/** The options, as the settings keep them. */
	interface Settings
	{
		boolean get(Option option);

		void set(Option option, boolean on);

		/** The player switched "Trades" off: signing in leaves it off. */
		boolean tradesTurnedOff();
	}

	/** The accounts of this computer. Nothing here waits. */
	interface Accounts
	{
		List<V2Runtime.Synced> all();

		void keepHere(String accountId, boolean here);
	}

	private final OsrsCloudSession session;
	private final Settings settings;
	private final Accounts accounts;
	private final Function<String, String> accountNames;
	private final Consumer<String> browser;
	private final LongSupplier clock;

	private volatile long syncAskedAt;
	private CloudSnapshot counted;
	private long version;

	CloudAccount(OsrsCloudSession session, Settings settings, Accounts accounts, Function<String, String> accountNames,
		Consumer<String> browser, LongSupplier clock)
	{
		this.session = session;
		this.settings = settings;
		this.accounts = accounts;
		this.accountNames = accountNames;
		this.browser = browser;
		this.clock = clock;
	}

	// ------------------------------------------------------------------ what shows

	@Override
	public CloudSnapshot cloud()
	{
		CloudSnapshot.CloudSnapshotBuilder b = CloudSnapshot.builder().syncTrades(settings.get(Option.SYNC_TRADES))
			.shareOffers(settings.get(Option.SHARE_OFFERS)).cloudPrices(settings.get(Option.CLOUD_PRICES))
			.healthReport(settings.get(Option.HEALTH_REPORT)).tradesTurnedOff(settings.tradesTurnedOff());
		List<V2Runtime.Synced> all = accounts.all();
		b.accounts(all.stream().filter(a -> a.getHash() != null)
			.map(a -> new CloudSnapshot.Account(a.getHash(), a.getName(), !a.isLeftOut(), null, a.getSameAs())).collect(Collectors.toList()))
			.unknownFiles(all.stream().filter(a -> a.getHash() == null).map(V2Runtime.Synced::getName).collect(Collectors.toList()));
		OsrsCloudSession.SignIn s = session.signIn();
		if (session.isLoggedIn())
		{
			b.signIn(CloudSnapshot.SignIn.SIGNED_IN).userName(session.userName());
			SyncV2Status status = session.syncStatus();
			sync(b, status);
			if (settings.get(Option.SYNC_TRADES) && status != null)
			{
				b.accounts(withGone(b.build().getAccounts(), status));
				Map<String, CloudSnapshot.Shared> shares = new TreeMap<>();
				status.getShares().forEach((hash, x) -> shares.put(hash, new CloudSnapshot.Shared(x.getWhy() == SyncV2Status.Shared.Why.FILE
					? x.getWith().replaceFirst("\\.json$", "") : accountNames.apply(x.getWith()), x.getWhy())));
				b.sharedWith(shares);
			}
		}
		else if (s.isPending())
		{
			b.signIn(s.getCode() == null ? CloudSnapshot.SignIn.STARTING : CloudSnapshot.SignIn.CODE).code(s.getCode())
				.codeExpiresAt(s.getExpiresAt());
		}
		else
		{
			b.problem(problem(s.getProblem(), session.signedOut()));
		}
		return b.build();
	}

	/** With what the site doesn't have any more. An account of another computer is among them too, or it would have no way back. */
	private List<CloudSnapshot.Account> withGone(List<CloudSnapshot.Account> here, SyncV2Status s)
	{
		if (asked(s))
		{
			return here; // being sent again, maybe
		}
		Map<String, CloudSnapshot.Gone> gone = new TreeMap<>();
		s.getAccounts().forEach((hash, state) ->
		{
			if (state == SyncV2Status.AccountState.REMOVED || state == SyncV2Status.AccountState.VANISHED)
			{
				gone.put(hash, state == SyncV2Status.AccountState.REMOVED ? CloudSnapshot.Gone.REMOVED : CloudSnapshot.Gone.VANISHED);
			}
		});
		List<CloudSnapshot.Account> out = new ArrayList<>();
		for (CloudSnapshot.Account a : here)
		{
			CloudSnapshot.Gone why = gone.remove(a.getId());
			out.add(new CloudSnapshot.Account(a.getId(), a.getName(), a.isSynced(), a.isSynced() ? why : null, a.getSameAs()));
		}
		gone.forEach((hash, why) -> out.add(new CloudSnapshot.Account(hash, accountNames.apply(hash), true, why)));
		return out;
	}

	/** The player asked for a sync that didn't answer yet. */
	private boolean asked(SyncV2Status s)
	{
		return s.getSyncedAt() < syncAskedAt && clock.getAsLong() - syncAskedAt < SYNC_ASKED_MS;
	}

	private static CloudSnapshot.Problem problem(OsrsCloudSession.SignIn.Problem signIn, SiteAuth.SignedOut out)
	{
		if (signIn != null)
		{
			return CloudSnapshot.Problem.valueOf(signIn.name());
		}
		return out == SiteAuth.SignedOut.EXPIRED ? CloudSnapshot.Problem.SESSION_EXPIRED
			: out == SiteAuth.SignedOut.ELSEWHERE ? CloudSnapshot.Problem.SIGNED_OUT_ELSEWHERE : null;
	}

	private void sync(CloudSnapshot.CloudSnapshotBuilder b, SyncV2Status s)
	{
		if (!settings.get(Option.SYNC_TRADES))
		{
			b.sync(CloudSnapshot.Sync.OFF);
			return;
		}
		b.sync(syncState(s));
		if (s != null)
		{
			b.linkedWaiting(s.getLinkedWaiting()).syncedAt(s.getSyncedAt()).nextAt(s.getNextAttemptAt())
				.othersAccounts(accounts(s, SyncV2Status.AccountState.OTHER_USER));
		}
	}

	private List<String> accounts(SyncV2Status s, SyncV2Status.AccountState in)
	{
		return s.getAccounts().entrySet().stream().filter(e -> e.getValue() == in).map(e -> accountNames.apply(e.getKey())).sorted()
			.collect(Collectors.toList());
	}

	private CloudSnapshot.Sync syncState(SyncV2Status s)
	{
		if (s == null)
		{
			return CloudSnapshot.Sync.STARTING;
		}
		if (s.getReason() == null)
		{
			boolean ok = s.getState() == SyncV2Status.State.WRITER || s.getState() == SyncV2Status.State.FOLLOWER
				|| s.getState() == SyncV2Status.State.SYNCED;
			boolean pulling = s.getAccounts().values().stream().anyMatch(a -> a == SyncV2Status.AccountState.MERGING
				|| a == SyncV2Status.AccountState.CATCHING_UP);
			return ok && !asked(s) && !pulling && s.getSending().isEmpty() ? CloudSnapshot.Sync.SYNCED : CloudSnapshot.Sync.STARTING;
		}
		switch (s.getReason())
		{
			case OTHER_CLIENT:
				return CloudSnapshot.Sync.OTHER_WINDOW;
			case FIRST_SYNC_LATER:
				return CloudSnapshot.Sync.LATER;
			case NO_CONNECTION:
				return CloudSnapshot.Sync.OFFLINE;
			case PLUGIN_TOO_OLD:
				return CloudSnapshot.Sync.PLUGIN_TOO_OLD;
			case SIGNED_OUT:
				// the next request ends the session, and the page says so
				return CloudSnapshot.Sync.STARTING;
			default:
				return CloudSnapshot.Sync.SITE_ERROR;
		}
	}

	/** The times move with every sync round: they don't count as a change. */
	@Override
	public synchronized long version()
	{
		CloudSnapshot now = cloud().toBuilder().syncedAt(0).nextAt(0).build();
		if (!now.equals(counted))
		{
			counted = now;
			version++;
		}
		return version;
	}

	// ------------------------------------------------------------------ what the user does

	@Override
	public void signIn()
	{
		// what is sent stands next to the button: signing in is the consent, once the site approved it
		session.startDeviceLogin(browser).thenRun(() ->
		{
			if (!settings.tradesTurnedOff())
			{
				settings.set(Option.SYNC_TRADES, true);
			}
			session.syncNow();
		});
	}

	@Override
	public void openSignInPage()
	{
		String url = session.signIn().getUrl();
		if (url != null)
		{
			browser.accept(url);
		}
	}

	@Override
	public void cancelSignIn()
	{
		session.cancelDeviceLogin();
	}

	@Override
	public void signOut()
	{
		session.logout();
	}

	@Override
	public void syncNow()
	{
		syncAskedAt = clock.getAsLong();
		session.syncNow();
	}

	@Override
	public void sync(String accountId, boolean on)
	{
		accounts.keepHere(accountId, !on);
		if (settings.get(Option.SYNC_TRADES))
		{
			session.syncNow();
		}
	}

	@Override
	public void sendAgain(String accountId)
	{
		syncAskedAt = clock.getAsLong();
		session.sendAgain(accountId);
	}

	@Override
	public void set(Option option, boolean on)
	{
		settings.set(option, on);
		if (option == Option.SYNC_TRADES && on)
		{
			session.syncNow();
		}
	}
}
