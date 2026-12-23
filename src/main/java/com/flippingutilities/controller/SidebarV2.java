package com.flippingutilities.controller;

import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.itemview.MarketSourceSelector;
import com.flippingutilities.itemview.PapiMarketSource;
import com.flippingutilities.itemview.RuneLiteItemCatalog;
import com.flippingutilities.itemview.WikiMarketSource;
import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.ui.login.LoginPanel;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.data.ui.DataScreen;
import com.flippingutilities.v2.live.LiveSnapshotProvider;
import com.flippingutilities.v2.runtime.AccountDirectory;
import com.flippingutilities.v2.runtime.ItemNames;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.ui.SidebarController;
import com.flippingutilities.v2.ui.SidebarHost;
import com.flippingutilities.v2.ui.SidebarPanel;
import com.flippingutilities.v2.ui.SidebarSources;
import com.flippingutilities.v2.ui.SidebarViewState;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.runtime.LedgerDataModel;
import com.flippingutilities.v2.recipes.RecipeEditor;
import com.flippingutilities.v2.runtime.GeHistoryImporter;
import com.flippingutilities.v2.runtime.GeRecorder;
import com.flippingutilities.v2.runtime.LedgerSidebarSource;
import com.flippingutilities.v2.runtime.Stars;
import com.flippingutilities.v2.settings.ProfileOfferSetup;
import com.flippingutilities.v2.runtime.V2Runtime;
import com.flippingutilities.v2.ui.MigrationWizard;
import com.flippingutilities.v2.ui.model.FirstRunState;
import java.awt.Dimension;
import java.time.Clock;
import java.time.ZoneId;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import javax.swing.JDialog;
import javax.swing.SwingUtilities;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.ui.PluginPanel;

/**
 * Builds the 2.0 sidebar for the plugin: the ledger ({@link LedgerSidebarSource}) and the live snapshot as sources,
 * accounts from the runtime ({@link AccountDirectory}), the item catalog, names and prices (wiki by default, papi when
 * logged in to osrs.cloud), and the plugin-side host (profile, settings). Kept out of
 * {@link FlippingPlugin} so its wiring stays a few lines.
 */
@Slf4j
final class SidebarV2
{
	private final FlippingPlugin plugin;
	private final ConfigManager configManager;
	private final ExecutorService worker;
	/** Sidebar reads: two threads, so a slow query (a long range, the W4 first pass) doesn't hold up the next screen. */
	private final ExecutorService loads;
	private final SidebarPanel panel;
	private final SidebarViewState state;
	/** W4 over the running ledger (suggestions, resolve actions, the [Flip] chat hint). */
	private final UnresolvedWiring unresolved;
	private JDialog loginModal;
	private JDialog dataModal;
	private DataScreen dataScreen;
	private JDialog migrationModal;
	private MigrationWizard wizard;
	/** Item names: the tradeable items list, and the client thread for the rest. */
	private final ItemNames names;
	private final AccountDirectory directory;
	private final Stars stars;
	/** Another client's stars show within this time. */
	private static final long STARS_POLL_S = 10;
	private final java.util.concurrent.ScheduledFuture<?> starsPoll;
	/** The live snapshot the Trade tab reads. */
	private final LiveSnapshotProvider live;
	/** Other accounts' saved session starts (session.json), dropped when the logged-in account changes. */
	private final Map<String, Long> savedSessionStarts = new java.util.concurrent.ConcurrentHashMap<>();
	private volatile String sessionsLoggedIn;
	/** The GE history tab's entries, for the untracked trades screen. */
	private final GeHistoryImporter geImport;

	SidebarV2(FlippingPlugin plugin, ConfigManager configManager, LoginPanel loginPanel)
	{
		this.plugin = plugin;
		this.configManager = configManager;
		this.worker = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "flipping-sidebar");
			t.setDaemon(true);
			return t;
		});
		java.util.concurrent.atomic.AtomicInteger loadThreads = new java.util.concurrent.atomic.AtomicInteger();
		this.loads = Executors.newFixedThreadPool(2, r ->
		{
			Thread t = new Thread(r, "flipping-sidebar-read-" + loadThreads.incrementAndGet());
			t.setDaemon(true);
			return t;
		});
		this.state = SidebarViewState.fromJson(plugin.gson, plugin.getConfig().sidebarState());

		this.names = new ItemNames(this::tradeableNames, r -> plugin.getClientThread().invokeLater(r), id ->
		{
			net.runelite.api.ItemComposition c = plugin.getItemManager().getItemComposition(id);
			return c == null ? null : c.getName();
		});
		this.directory = new AccountDirectory(this::runtime);
		this.stars = new Stars(this::runtime, worker);
		this.geImport = new GeHistoryImporter(this::runtime, names);
		// WP2's LedgerLiveProvider (the ledger and the GE tracker, keyed by account hash), through the live loop so a
		// game switch's new provider is followed
		this.live = plugin.getLiveLoop().snapshots();
		Function<Integer, MarketQuote> liveQuotes = id ->
		{
			MarketPrices m = plugin.getLiveLoop().snapshot().market(id);
			return m == null ? null : new MarketQuote(m.hasHigh() ? m.getHigh() : null, m.hasLow() ? m.getLow() : null,
				m.hasHigh() ? m.getHighTime() : null, m.hasLow() ? m.getLowTime() : null, null);
		};
		WikiMarketSource wiki = new WikiMarketSource(plugin.getTimeseriesFetcher(), liveQuotes);
		MarketSourceSelector market = new MarketSourceSelector(
			() -> plugin.getOsrsCloud() != null && plugin.getOsrsCloud().isLoggedIn(),
			// papi consent is its own setting (Privacy & sync > Prices from osrs.cloud, off by default); being logged in
			// alone makes OsrsCloudAccess.isAllowed() true, so it is not consent
			() -> plugin.getConfig().pricesFromOsrsCloud()
				&& plugin.getOsrsCloudAccess() != null && plugin.getOsrsCloudAccess().isAllowed(),
			plugin::getCurrentWikiDataSource, wiki,
			base -> new PapiMarketSource(plugin.getHttpClient(), plugin.gson, base, Clock.systemUTC(), liveQuotes));

		LedgerSidebarSource ledger = new LedgerSidebarSource(this::runtime, new LedgerHost(), live, directory, names);
		unresolved = new UnresolvedWiring(UnresolvedWiring.Deps.of(plugin, configManager), names::apply, directory::displayName);
		SidebarSources sources = SidebarSources.builder()
			.live(ledger).ledger(unresolved.ledger(ledger)).actions(unresolved.actions(ledger)).migration(ledger)
			.unresolved(unresolved.source())
			.offerSetup(new ProfileOfferSetup(plugin::getProfileOptions))
			.recipes(new RecipeEditor(plugin.getRecipeService(), names))
			.geImport(geImport)
			.catalog(new RuneLiteItemCatalog(plugin.getItemManager(), this::tradedADay))
			.market(market)
			.icons(ItemIcons.of(plugin.getItemManager()))
			.version(() -> ledger.version() * 31 + unresolved.version())
			.build();
		plugin.v2().addListener(unresolved::runtimeChanged);
		// each account's 1.x favourites become stars once; other clients' stars are looked for every few seconds
		plugin.v2().addListener(r ->
		{
			stars.runtimeChanged();
			if (r != null)
			{
				r.addListener(x -> stars.runtimeChanged());
			}
		});
		stars.runtimeChanged();
		starsPoll = plugin.getExecutor().scheduleWithFixedDelay(stars::refresh, STARS_POLL_S, STARS_POLL_S, java.util.concurrent.TimeUnit.SECONDS);
		plugin.getRecipeCatalogService().addListener(c -> unresolved.recipesChanged());
		SidebarController ctl = new SidebarController(sources, state, this::save, worker, loads, SwingUtilities::invokeLater);
		// another history folder (or 2.0 switched on/off): results read from the old runtime are dropped
		plugin.v2().addListener(r -> ctl.invalidate());
		panel = new SidebarPanel(ctl, new Host(loginPanel));
	}

	private V2Runtime runtime()
	{
		V2Integration v2 = plugin.v2();
		return v2 == null ? null : v2.runtime();
	}

	private String itemName(int itemId)
	{
		return names.apply(itemId);
	}

	/** Every tradeable item's name (RuneLite's price list: any thread). */
	private Map<Integer, String> tradeableNames()
	{
		Map<Integer, String> out = new java.util.HashMap<>();
		for (net.runelite.http.api.item.ItemPrice p : plugin.getItemManager().search(""))
		{
			out.put(p.getId(), p.getName());
		}
		return out;
	}

	/** The logged-in account's starred items the GE search lists under {@code code} (client thread). */
	java.util.Set<Integer> starredWithCode(String code)
	{
		V2Runtime r = runtime();
		return stars.withCode(r == null ? null : r.loggedIn(), code);
	}

	/**
	 * The in-game GE history opened (client thread): its entries go to the untracked trades screen, which opens.
	 *
	 * @param accountName the logged-in account's display name
	 */
	void showGeHistory(String accountName, List<GeHistoryImporter.Entry> entries)
	{
		V2Runtime r = runtime();
		geImport.captured(r == null ? null : r.loggedIn(), accountName, entries);
		SwingUtilities.invokeLater(panel::openGeImport);
	}

	PluginPanel panel()
	{
		return panel;
	}

	/** #54: the item looked at in the GE search / offer setup. Called on the client thread. */
	void focusGeItem(int itemId, String name)
	{
		SwingUtilities.invokeLater(() -> panel.focusGeItem(itemId, name));
	}

	void clearGeItem()
	{
		SwingUtilities.invokeLater(panel::clearGeItem);
	}

	void shutDown()
	{
		starsPoll.cancel(false);
		panel.stop();
		worker.shutdownNow();
		loads.shutdownNow();
	}

	private void save(SidebarViewState s)
	{
		String json = s.toJson(plugin.gson);
		worker.execute(() -> configManager.setConfiguration(FlippingPlugin.CONFIG_GROUP, "sidebarState", json));
	}

	/** What the ledger-backed source needs from the plugin: the sidebar state (stars, hidden history) and sessions. */
	/** Gp of an item traded on the Grand Exchange in 24 hours, 0 while unknown: which of two names people mean. */
	private double tradedADay(int itemId)
	{
		MarketPrices m = live.current().market(itemId);
		Long volume = m == null ? null : m.volume24h();
		return volume == null ? 0 : (double) volume * Math.max(m.getHigh(), m.getLow());
	}

	private final class LedgerHost implements LedgerSidebarSource.Host
	{
		@Override
		public Long hiddenBefore(String accountId)
		{
			return state.getHiddenBefore().get(accountId);
		}

		@Override
		public void setHiddenBefore(String accountId, Long ms)
		{
			if (ms == null)
			{
				state.getHiddenBefore().remove(accountId);
			}
			else
			{
				state.getHiddenBefore().put(accountId, ms);
			}
			save(state);
		}

		@Override
		public ZoneId zone()
		{
			return ZoneId.systemDefault();
		}

		@Override
		public boolean whatsNewSeen()
		{
			return SidebarViewState.WHATS_NEW_VERSION.equals(state.getWhatsNewSeen());
		}

		@Override
		public FirstRunState.Sends sends()
		{
			boolean in = plugin.getOsrsCloud() != null && plugin.getOsrsCloud().isLoggedIn();
			boolean trades = in && plugin.getConfig().syncTrades();
			boolean offers = in && plugin.getConfig().shareLiveSlots();
			return trades || offers ? new FirstRunState.Sends(trades, offers) : null;
		}

		@Override
		public long idleMs()
		{
			return plugin.getLiveLoop().idleMs();
		}

		@Override
		public int buyLimit(int itemId)
		{
			return plugin.v2().buyLimit(itemId);
		}

		@Override
		public List<com.flippingutilities.v2.recipes.CatalogRecipe> recipesFor(int itemId)
		{
			List<com.flippingutilities.v2.recipes.CatalogRecipe> out = new java.util.ArrayList<>();
			for (com.flippingutilities.v2.recipes.CatalogRecipe r : plugin.getRecipeService().customRecipes())
			{
				if (r.getOutputs().stream().anyMatch(o -> o.getItemId() == itemId && !o.isByproduct()))
				{
					out.add(r);
				}
			}
			out.addAll(plugin.getRecipeService().catalog().producersOf(itemId));
			return out;
		}

		@Override
		public java.util.Set<Integer> starred(java.util.Set<String> accounts)
		{
			return stars.starred(accounts);
		}

		@Override
		public Runnable setStarred(java.util.Set<String> accounts, int itemId, String name, boolean starred)
		{
			return stars.set(accounts, itemId, name, starred);
		}

		@Override
		public String searchCode(java.util.Set<String> accounts, int itemId)
		{
			return stars.codeOf(accounts, itemId);
		}

		@Override
		public Runnable setSearchCode(java.util.Set<String> accounts, int itemId, String name, String code)
		{
			return stars.setCode(accounts, itemId, name, code);
		}

		@Override
		public long starsVersion()
		{
			return stars.version();
		}

		/**
		 * The logged-in account's session is the GE tracker's (session.json), the one the HUD shows: the sidebar reads
		 * it from the live snapshot. Another account's is the start its session.json keeps (read once per login
		 * change; it only changes while that account plays).
		 */
		@Override
		public Long sessionStartMs(String accountId)
		{
			V2Runtime r = runtime();
			if (r == null || accountId == null || accountId.equals(r.loggedIn()))
			{
				return null;
			}
			String loggedIn = r.loggedIn();
			if (!java.util.Objects.equals(loggedIn, sessionsLoggedIn))
			{
				savedSessionStarts.clear();
				sessionsLoggedIn = loggedIn;
			}
			return savedSessionStarts.computeIfAbsent(accountId, id ->
			{
				Long start = r.loadSession(id).join().getSessionStart();
				return start == null ? 0L : start;
			});
		}

		/**
		 * "Reset session": the logged-in account's GE tracker starts a new session (client thread, waited for here on
		 * the sidebar worker); undo puts the previous start and counted time back while it is still logged in. Other
		 * accounts' sessions are theirs to reset when they play (session.json is written by the playing client).
		 */
		@Override
		public Runnable resetSession(com.flippingutilities.v2.ui.model.AccountScope scope)
		{
			V2Runtime r = runtime();
			V2Integration v2 = plugin.v2();
			String loggedIn = r == null ? null : r.loggedIn();
			if (v2 == null || loggedIn == null || !scope.covers(loggedIn))
			{
				return null;
			}
			GeRecorder.SessionUndo before = onClientThread(v2.recorder()::resetSession);
			if (before == null)
			{
				return null;
			}
			return sessionUndo(() -> onClientThread(() -> v2.recorder().restoreSession(before)));
		}
	}

	/**
	 * The undo of a session reset: {@code restore} answers whether the previous session was put back. After a logout or
	 * another account's login there is nothing to put it back on: it fails, so the toast never says "Undone".
	 */
	static Runnable sessionUndo(java.util.function.Supplier<Boolean> restore)
	{
		return () ->
		{
			if (!Boolean.TRUE.equals(restore.get()))
			{
				throw new IllegalStateException("Log in on that account to undo");
			}
		};
	}

	/** Runs {@code work} on the client thread and waits for it (sidebar worker only; never the EDT). */
	private <T> T onClientThread(java.util.function.Supplier<T> work)
	{
		java.util.concurrent.CompletableFuture<T> f = new java.util.concurrent.CompletableFuture<>();
		plugin.getClientThread().invoke(() ->
		{
			try
			{
				f.complete(work.get());
			}
			catch (RuntimeException e)
			{
				f.completeExceptionally(e);
			}
		});
		try
		{
			return f.get(5, java.util.concurrent.TimeUnit.SECONDS);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			throw new IllegalStateException("interrupted", e);
		}
		catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e)
		{
			throw new IllegalStateException("the game didn't answer", e);
		}
	}

	/** The wizard over the running runtime (the window polls it). */
	private final class WizardModel implements MigrationWizard.Model
	{
		@Override
		public Map<String, MigrationStatus> statuses()
		{
			V2Runtime r = runtime();
			return r == null ? Collections.emptyMap() : new java.util.LinkedHashMap<>(r.statuses());
		}

		@Override
		public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn)
		{
			apply(file, mode, carryIn, com.flippingutilities.v2.migration.OldStock.Answer.LATER);
		}

		@Override
		public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn,
			com.flippingutilities.v2.migration.OldStock.Answer oldStock)
		{
			V2Runtime r = runtime();
			if (r != null)
			{
				r.apply(file, mode, carryIn, oldStock);
			}
		}

		@Override
		public void retry(String file)
		{
			V2Runtime r = runtime();
			if (r != null)
			{
				r.retry(file);
			}
		}

		@Override
		public void keep(String file)
		{
			V2Runtime r = runtime();
			MigrationStatus s = r == null ? null : r.statuses().get(file);
			if (s != null && s.getAccountHash() != null)
			{
				r.confirm(s.getAccountHash());
			}
		}

		@Override
		public void closed(String file)
		{
			V2Runtime r = runtime();
			MigrationStatus s = r == null ? null : r.statuses().get(file);
			if (s != null && s.isOpen() && (s.getState() == MigrationStatus.State.REVIEW || s.getState() == MigrationStatus.State.RUNNING))
			{
				r.cancelReview(s.getAccountHash());
			}
		}

		@Override
		public long version()
		{
			V2Runtime r = runtime();
			return r == null ? 0 : r.version();
		}
	}

	/** The profile button and the windows around the sidebar. */
	private final class Host implements SidebarHost
	{
		private final LoginPanel loginPanel;

		Host(LoginPanel loginPanel)
		{
			this.loginPanel = loginPanel;
		}

		@Override
		public String version()
		{
			return "2.0";
		}

		@Override
		public boolean signedIn()
		{
			return plugin.getApiAuthHandler() != null && plugin.getApiAuthHandler().isHasValidJWT();
		}

		@Override
		public void openProfile()
		{
			if (loginPanel == null)
			{
				return;
			}
			if (loginModal == null)
			{
				loginModal = UIUtilities.createModalFromPanel(panel, loginPanel);
			}
			loginModal.pack();
			loginModal.setLocationRelativeTo(panel);
			loginModal.setVisible(true);
		}

		@Override
		public void openData()
		{
			if (dataModal == null)
			{
				// backup, restore, confirm, review and the 1.x copy wait on the ledger (join): they run on the sidebar's own worker,
				// never on RuneLite's scheduler, which every plugin shares
				dataScreen = new DataScreen(new LedgerDataModel(SidebarV2.this::runtime, directory,
					hash -> runtime() == null ? java.util.concurrent.CompletableFuture.completedFuture(false) : runtime().review(hash),
					hash -> SwingUtilities.invokeLater(() -> openMigration(hash))), worker, null);
				dataScreen.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH + 17, 640));
				dataModal = UIUtilities.createModalFromPanel(panel, dataScreen);
				dataModal.setTitle("Flipping Utilities: data");
			}
			dataScreen.rebuild();
			dataModal.pack();
			dataModal.setLocationRelativeTo(panel);
			dataModal.setVisible(true);
		}

		@Override
		public void openMigration(String accountId)
		{
			V2Runtime r = runtime();
			if (r == null)
			{
				return;
			}
			MigrationStatus s = accountId == null ? null : r.statusOf(accountId);
			if (s != null && s.getAccountHash() != null && s.getV1File() != null
				&& (s.getState() == MigrationStatus.State.MIGRATED || s.getState() == MigrationStatus.State.CONFIRMED))
			{
				// "Review…" of an upgraded account: its numbers are computed in the background (the window shows progress)
				r.review(s.getAccountHash());
			}
			if (migrationModal == null)
			{
				wizard = new MigrationWizard(new WizardModel(), SidebarV2.this::itemName);
				wizard.setPreferredSize(new Dimension(420, 640));
				migrationModal = UIUtilities.createModalFromPanel(panel, wizard);
				migrationModal.setTitle("Flipping Utilities: 1.x and 2.0");
			}
			wizard.open(s == null ? null : s.getV1File());
			migrationModal.pack();
			migrationModal.setLocationRelativeTo(panel);
			migrationModal.setVisible(true);
		}
	}
}
