package com.flippingutilities.controller;

import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SiteAuth;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

/**
 * The sidebar's osrs.cloud page over the sign-in ({@link OsrsCloudSession}), sync v2's status, the settings, and the
 * Flopper Discord bot's older login. {@link #cloud} is put together from what those keep in memory each time it is asked
 * for, so it never lags and never blocks.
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

	/** The Flopper Discord bot's login. */
	interface BotLogin
	{
		boolean signedIn();

		/** Its login ran out. */
		boolean expired();

		/** It doesn't work at the moment. */
		boolean troubled();

		/** An account is logged in to the game. */
		boolean playing();

		CompletableFuture<?> signIn(String token);

		void signOut();

		/** Offers were sent: it isn't troubled any more. */
		void worked();
	}

	private final OsrsCloudSession session;
	private final Settings settings;
	private final BotLogin bot;
	private final Function<String, String> accountNames;
	private final Consumer<String> browser;
	private final LongSupplier clock;

	private volatile long syncAskedAt;
	private volatile boolean botSigningIn;
	private volatile boolean botRefused;
	/** The last offers for the bot couldn't be sent. */
	private volatile boolean botSendFailed;
	private CloudSnapshot counted;
	private long version;

	CloudAccount(OsrsCloudSession session, Settings settings, BotLogin bot, Function<String, String> accountNames,
		Consumer<String> browser, LongSupplier clock)
	{
		this.session = session;
		this.settings = settings;
		this.bot = bot;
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
			.healthReport(settings.get(Option.HEALTH_REPORT)).tradesTurnedOff(settings.tradesTurnedOff()).bot(botState());
		OsrsCloudSession.SignIn s = session.signIn();
		if (session.isLoggedIn())
		{
			b.signIn(CloudSnapshot.SignIn.SIGNED_IN).userName(session.userName());
			sync(b, session.syncStatus());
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
			List<String> others = s.getAccounts().entrySet().stream()
				.filter(e -> e.getValue() == SyncV2Status.AccountState.OTHER_USER).map(e -> accountNames.apply(e.getKey())).sorted()
				.collect(Collectors.toList());
			b.syncedAt(s.getSyncedAt()).nextAt(s.getNextAttemptAt()).othersAccounts(others);
		}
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
			boolean asked = s.getSyncedAt() < syncAskedAt && clock.getAsLong() - syncAskedAt < SYNC_ASKED_MS;
			boolean pulling = s.getAccounts().values().stream().anyMatch(a -> a == SyncV2Status.AccountState.MERGING
				|| a == SyncV2Status.AccountState.CATCHING_UP);
			return ok && !asked && !pulling ? CloudSnapshot.Sync.SYNCED : CloudSnapshot.Sync.STARTING;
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

	private CloudSnapshot.Bot botState()
	{
		if (botSigningIn)
		{
			return CloudSnapshot.Bot.SIGNING_IN;
		}
		if (botRefused)
		{
			return CloudSnapshot.Bot.FAILED;
		}
		if (bot.expired())
		{
			return CloudSnapshot.Bot.EXPIRED;
		}
		if (bot.troubled())
		{
			return CloudSnapshot.Bot.TROUBLE;
		}
		return !bot.signedIn() ? CloudSnapshot.Bot.SIGNED_OUT : !bot.playing() ? CloudSnapshot.Bot.WAITING
			: botSendFailed ? CloudSnapshot.Bot.TROUBLE : CloudSnapshot.Bot.SENDING;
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
	public void set(Option option, boolean on)
	{
		settings.set(option, on);
		if (option == Option.SYNC_TRADES && on)
		{
			session.syncNow();
		}
	}

	@Override
	public void signInBot(String token)
	{
		botRefused = false;
		botSendFailed = false;
		botSigningIn = true;
		bot.signIn(token).whenComplete((ok, e) ->
		{
			botRefused = e != null;
			botSigningIn = false;
		});
	}

	@Override
	public void signOutBot()
	{
		botRefused = false;
		bot.signOut();
	}

	/** Every run of the slot sender for the bot. 0: nothing changed, 1: sent, 2: failed. Any thread. */
	void botSent(int result)
	{
		if (result != 0)
		{
			botSendFailed = result == 2;
		}
		if (result == 1)
		{
			bot.worked();
		}
	}
}
