package com.flippingutilities.controller;

import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.ingame.MissingBuyHint;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.unresolved.PassCache;
import com.flippingutilities.v2.unresolved.RecipeIndex;
import com.flippingutilities.v2.unresolved.UnresolvedService;
import com.flippingutilities.v2.unresolved.UnresolvedSidebar;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.ToLongFunction;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.config.ConfigManager;

/**
 * W4 (Unresolved) over the running ledger: one {@link UnresolvedService} per 2.0 runtime, started once its ledger
 * is open and closed with it. The sidebar's sources are built once, so they reach the current service through
 * {@link #ledger}, {@link #actions} and {@link #source} (the plain ledger source, and no suggestions, while 2.0 is
 * off or still opening). The detectors run on their own min-priority thread; nothing here touches the client thread.
 */
@Slf4j
final class UnresolvedWiring
{
	static final String LAST_SEEN_KEY = "unresolvedLastSeen";

	/** What the wiring needs from the plugin. */
	interface Deps
	{
		/** The recipe catalog in use, or null. */
		com.flippingutilities.v2.recipes.RecipeCatalog catalog();

		/** W11's hook for the [Flip] chat line ({@code LiveLoop.setMissingBuyHint}); null clears it. */
		void missingBuyHint(MissingBuyHint hint);

		/** GE buy limit, or null when unknown (any thread: the detectors call it on theirs). */
		Integer limit(int itemId);

		long lastSeen();

		void saveLastSeen(long at);

		static Deps of(FlippingPlugin plugin, ConfigManager config)
		{
			return new Deps()
			{
				@Override
				public com.flippingutilities.v2.recipes.RecipeCatalog catalog()
				{
					return plugin.getRecipeHandler().getCatalog();
				}

				@Override
				public void missingBuyHint(MissingBuyHint hint)
				{
					plugin.getLiveLoop().setMissingBuyHint(hint);
				}

				@Override
				public Integer limit(int itemId)
				{
					// the item manager needs the client thread; the live snapshot keeps the limits it learned
					com.flippingutilities.v2.live.LimitInfo l = plugin.getLiveLoop().snapshot().limit(itemId);
					return l == null || l.getLimit() <= 0 ? null : l.getLimit();
				}

				@Override
				public long lastSeen()
				{
					try
					{
						String v = config.getConfiguration(FlippingPlugin.CONFIG_GROUP, LAST_SEEN_KEY);
						return v == null ? 0 : Long.parseLong(v.trim());
					}
					catch (RuntimeException e)
					{
						return 0;
					}
				}

				@Override
				public void saveLastSeen(long at)
				{
					config.setConfiguration(FlippingPlugin.CONFIG_GROUP, LAST_SEEN_KEY, String.valueOf(at));
				}
			};
		}
	}

	private final Deps deps;
	private final IntFunction<String> itemNames;
	private final Function<String, String> accountNames;
	private final ToLongFunction<AccountScope> sessionStart;
	private final Function<AccountScope, Long> hiddenBefore;
	private final Object lock = new Object();
	private V2Runtime runtime;
	private volatile Bound bound;

	/** The service of one runtime and its sidebar seams over the base sources. */
	private static final class Bound
	{
		final V2Runtime runtime;
		final UnresolvedService service;
		final UnresolvedSidebar sidebar;
		final LedgerSource ledger;
		final SidebarActions actions;

		Bound(V2Runtime runtime, UnresolvedService service, UnresolvedSidebar sidebar, LedgerSource ledger, SidebarActions actions)
		{
			this.runtime = runtime;
			this.service = service;
			this.sidebar = sidebar;
			this.ledger = ledger;
			this.actions = actions;
		}
	}

	private LedgerSource baseLedger;
	private SidebarActions baseActions;

	UnresolvedWiring(Deps deps, IntFunction<String> itemNames,
		Function<String, String> accountNames, ToLongFunction<AccountScope> sessionStart, Function<AccountScope, Long> hiddenBefore)
	{
		this.deps = deps;
		this.itemNames = itemNames;
		this.accountNames = accountNames;
		this.sessionStart = sessionStart;
		this.hiddenBefore = hiddenBefore;
	}

	/** The ledger source with the Unresolved data (Profit tile counts, History inline fixes) on top of {@code base}. */
	LedgerSource ledger(LedgerSource base)
	{
		this.baseLedger = base;
		return Delegates.ledger(() ->
		{
			Bound b = bound;
			return b == null ? base : b.ledger;
		});
	}

	/** The resolve actions on top of {@code base} (which keeps everything else). */
	SidebarActions actions(SidebarActions base)
	{
		this.baseActions = base;
		return Delegates.actions(() ->
		{
			Bound b = bound;
			return b == null ? base : b.actions;
		});
	}

	UnresolvedSource source()
	{
		return Delegates.unresolved(() ->
		{
			Bound b = bound;
			return b == null ? UnresolvedSource.NONE : b.sidebar;
		});
	}

	/** Part of the sidebar's version (O(1)). */
	long version()
	{
		Bound b = bound;
		return b == null ? 0 : b.sidebar.version();
	}

	/** 2.0 started ({@code r}) or stopped (null). */
	void runtimeChanged(V2Runtime r)
	{
		synchronized (lock)
		{
			runtime = r;
			unbind();
		}
		if (r != null)
		{
			r.ready().thenRun(() -> bind(r));
		}
	}

	private void bind(V2Runtime r)
	{
		synchronized (lock)
		{
			if (runtime != r || bound != null)
			{
				return;
			}
			try
			{
				UnresolvedService service = new UnresolvedService(r.engine(), UnresolvedService.Options.builder()
					.recipes(new RecipeIndex(deps::catalog))
					.itemNames(id ->
					{
						String n = itemNames.apply(id);
						return n == null ? "Item " + id : n;
					})
					.accountNames(accountNames::apply)
					.limits(deps::limit)
					.lastSeen(deps::lastSeen)
					.saveLastSeen(deps::saveLastSeen)
					.passCache(passCache(r))
					.build());
				UnresolvedSidebar sidebar = new UnresolvedSidebar(service, r.engine(), UnresolvedSidebar.Options.builder()
					.accountNames(accountNames::apply)
					.sessionStart(sessionStart)
					.hiddenBefore(hiddenBefore)
					.build());
				bound = new Bound(r, service, sidebar, sidebar.ledger(baseLedger), sidebar.actions(baseActions));
				// W11's [Flip] chat line is keyed by display name; the engine by account hash
				deps.missingBuyHint(sale ->
				{
					String hash = r.upgradedHashOf(sale.getAccountId());
					return hash == null ? null : sidebar.chatHint(hash, sale.getItemId(), sale.getTradeId());
				});
				service.start();
				log.info("unresolved detectors started");
			}
			catch (RuntimeException e)
			{
				log.warn("unresolved detectors couldn't start; the sidebar shows no suggestions", e);
				bound = null;
			}
		}
	}

	/**
	 * W4's pass cache in each account's folder, next to its derived state: read by every client, written by the
	 * profile's writer only (the store refuses a follower's write: it holds no writer lease).
	 */
	static PassCache.Store passCache(V2Runtime r)
	{
		ProfileStore profile = r.profile();
		return PassCache.store(new JournalLedgerStore(profile), new PassCache.Files()
		{
			@Override
			public byte[] read(String account) throws java.io.IOException
			{
				return profile.account(account).readFile(PassCache.FILE);
			}

			@Override
			public void write(String account, byte[] data) throws java.io.IOException
			{
				// disposable: no fsync (a torn file fails its checks and the next start scans)
				profile.account(account).writeFile(PassCache.FILE, data, false);
			}
		}, () -> !r.engine().isReadOnly());
	}

	private void unbind()
	{
		Bound b = bound;
		bound = null;
		if (b != null)
		{
			deps.missingBuyHint(null);
			Safely.run("stopping the unresolved detectors", b.service::close);
		}
	}

	/** The catalog changed: every item is scanned again. */
	void recipesChanged()
	{
		Bound b = bound;
		if (b != null)
		{
			b.service.rescan();
		}
	}
}
