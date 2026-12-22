/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.controller;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.db.TradePersister;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.flips.ItemFlipStats;
import com.flippingutilities.jobs.SlotSenderJob;
import com.flippingutilities.v2.ingame.LiveLoop;
import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.model.*;
import com.flippingutilities.ui.MasterPanel;
import com.flippingutilities.ui.flipping.FlippingPanel;
import com.flippingutilities.ui.gehistorytab.GeHistoryTabPanel;
import com.flippingutilities.ui.login.LoginPanel;
import com.flippingutilities.ui.slots.SlotsPanel;
import com.flippingutilities.ui.statistics.StatsPanel;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import com.flippingutilities.jobs.CacheUpdaterJob;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.ui.widgets.OfferGraphChartOverlay;
import com.flippingutilities.utilities.*;
import com.flippingutilities.jobs.WikiDataFetcherJob;
import com.google.common.primitives.Shorts;
import com.google.gson.Gson;
import com.google.inject.Provides;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.*;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.RuneLiteProperties;
import net.runelite.client.config.ConfigItemDescriptor;
import net.runelite.client.config.ConfigManager;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.selfcheck.SelfCheckMode;
import com.flippingutilities.v2.selfcheck.SelfCheckReporter;
import com.flippingutilities.v2.selfcheck.SelfCheckState;
import com.flippingutilities.v2.selfcheck.StorageCounters;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.data.GeHistoryDedup;
import com.flippingutilities.v2.data.GeHistoryImport;
import com.flippingutilities.v2.runtime.GeHistoryImporter;
import com.flippingutilities.v2.settings.ConfigMigration;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;
import net.runelite.client.util.ImageUtil;
import net.runelite.client.util.Filepath;
import com.flippingutilities.v2.privacy.OsrsCloudAccess;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.flippingutilities.v2.recipes.RecipeService;
import com.flippingutilities.v2.settings.ProfileOptions;
import net.runelite.client.game.ItemStats;
import okhttp3.*;

import javax.inject.Inject;
import javax.swing.SwingUtilities;
import java.awt.*;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;


@Slf4j
@PluginDescriptor(
        name = "Flipping Utilities",
        internalName = "flipping-utilities",
        legacyDataDirectory = "flipping",
        description = "Provides utilities for GE flipping"
)
public class FlippingPlugin extends Plugin {
    public static final String CONFIG_GROUP = "flipping";
    public static final String ACCOUNT_WIDE = "Accountwide";

    /**
     * How often the 1.x files are saved while playing (only accounts with changes are written). 1.x made this an
     * opt-in "Auto-Save" setting; 2.0 journals append on every event, so there is no setting any more. Since WP1 the
     * 1.x layer saves only accountwide.json (DataHandler writes no account file).
     */
    static final long V1_SAVE_INTERVAL_MINUTES = 5;
    /**
     * How long a start waits for the previous session's stop (2.0's last writes, bounded at two minutes, and the last
     * 1.x save) before loading anyway.
     */
    static final long PREVIOUS_STOP_WAIT_MS = 2 * 60_000 + 30_000;
    /** Hidden, but the hybrid calculation's numbers depend on it, so the classic panels are rebuilt when it changes. */
    static final String HYBRID_CUTOVER_KEY = "hybridCutoverAt";
    /** Written by the plugin without a declared setting (storage): never a reason to rebuild panels. */
    private static final Set<String> UNDECLARED_STORAGE_KEYS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "sidebarState", "unresolvedLastSeen", "syncV2", ConfigMigration.VERSION_KEY)));

    @Inject
    @Getter
    private Client client;
    @Inject
    @Getter
    private ClientThread clientThread;
    @Inject
    @Getter
    private ScheduledExecutorService executor;
    private volatile ScheduledFuture generalRepeatingTasks;
    /** The plugin's own thread for file work (saves, reloads, the account-file poll); see {@link PluginIo}. */
    private volatile PluginIo io;
    /** The previous session's stop (2.0 and the last 1.x save); a start loads nothing before it is done. */
    private volatile CompletableFuture<Void> previousStop = CompletableFuture.completedFuture(null);
    /** The setting keys shown in the config panel; changes to anything else don't rebuild the classic panels. */
    private volatile Set<String> visibleConfigKeys;
    @Inject
    private ClientToolbar clientToolbar;
    private NavigationButton navButton;

    @Inject
    private TooltipManager tooltipManager;


    @Inject
    @Getter
    private FlippingConfig config;

    @Inject
    @Getter
    private ItemManager itemManager;

    @Inject
    @Getter
    private ConfigManager configManager;
    /** 2.0 in-game surfaces (offer strip, hotkeys, slot status, HUD, chat lines), fed by the live snapshot. */
    @Inject
    @Getter
    private LiveLoop liveLoop;

    @Inject
    @Getter
    private OkHttpClient httpClient;

    @Inject
    @Getter
    private TimeseriesFetcher timeseriesFetcher;

    @Getter
    private FlippingPanel flippingPanel;
    @Getter
    private StatsPanel statPanel;
    @Getter
    private SlotsPanel slotsPanel;
    @Getter
    private MasterPanel masterPanel;
    /** The 2.0 sidebar (W5); the nav button shows it unless "Classic sidebar" is on. */
    private SidebarV2 sidebarV2;
    /** 2.0's ledger and the upgrade of the v1 files (W3); off with the classic sidebar. */
    private V2Integration v2;
    @Getter
    private GeHistoryTabPanel geHistoryTabPanel;
    private LoginPanel loginPanel;

    //this flag is to know that when we see the login screen an account has actually logged out and its not just that the
    //client has started.
    private boolean previouslyLoggedIn;
    /** The loaded data is in place (startup loaded it); logins wait for it. Client thread. */
    private boolean dataReady;
    /** A login is switching trade histories (the other folder is read off the client thread). Client thread. */
    private boolean loginInProgress;
    /**
     * The logged-in account is an ironman: not tracked, and remembered until the next logout so the login handling (and
     * its wiki price fetch) doesn't run again on every loading screen. Client thread.
     */
    private boolean ironmanLoggedIn;
    /**
     * Bumped whenever the session ends (shutDown) or starts: work finishing on another thread (a history read, a
     * reload) drops its result when the session it started in is over.
     */
    private volatile int session;

    //the display name of the account whose trade list the user is currently looking at as selected
    //through the dropdown menu
    @Getter
    private String accountCurrentlyViewed = ACCOUNT_WIDE;

    //the display name of the currently logged in user. This is the only account that can actually receive offers
    //as this is the only account currently logged in.
    @Getter
    @Setter
    private String currentlyLoggedInAccount;

    //some events come before a display name has been retrieved and since a display name is crucial for figuring out
    //which account's trade list to add to, we queue the events here to be processed as soon as a display name is set.
    @Getter
    private List<OfferEvent> eventsReceivedBeforeFullLogin = new ArrayList<>();

    //building the account wide trade list is an expensive operation so we store it in this variable and only recompute
    //it if we have gotten an update since the last account wide trade list build.
    //set on the client thread (offers, reloads), read on the edt (panel rebuilds)
    @Setter
    volatile boolean updateSinceLastItemAccountWideBuild = true;
    @Setter
    volatile boolean updateSinceLastRecipeFlipGroupAccountWideBuild = true;
    volatile List<FlippingItem> prevBuiltAccountWideItemList;
    volatile List<RecipeFlipGroup> prevBuildAccountWideRecipeFlipGroup;

    //updates the cache by monitoring the directory and loading a file's contents into the cache if it has been changed
    private CacheUpdaterJob cacheUpdaterJob;
    private WikiDataFetcherJob wikiDataFetcherJob;
    private SlotSenderJob slotStateSenderJob;

    private volatile ScheduledFuture slotTimersTask;
    private volatile ScheduledFuture v1SaveTask;
    private volatile Instant startUpTime = Instant.now();

    @Getter
    private int loginTickCount;

    @Getter
    private DataHandler dataHandler;
    private GameUiChangesHandler gameUiChangesHandler;
    private NewOfferEventPipelineHandler newOfferEventPipelineHandler;
    @Getter
    private ApiAuthHandler apiAuthHandler;
    @Getter
    private ApiRequestHandler apiRequestHandler;
    @Getter
    private OsrsCloudHandler osrsCloud;
    /** Incremented whenever the loaded history is replaced (see switchTradeHistory); used by the osrs.cloud sync. */
    @Getter
    private volatile long dataGeneration;

    @Getter
    private volatile WikiRequestWrapper lastWikiRequestWrapper;
    @Getter
    private volatile Instant timeOfLastWikiRequest;

    @Inject
    public Gson gson;
    @Inject
    private EventBus eventBus;

    public TradePersister tradePersister;
    /**
     * Hardcore worlds have their own economy, so their trades are kept in a separate history folder
     * (HARDCORE_DATA_FOLDER inside the plugin directory). This tracks which folder is loaded.
     */
    private boolean hardcoreDataLoaded;
    static final String HARDCORE_DATA_FOLDER = "hc";
    /** The wiki market whose prices apply to the world the player is on (or was last on). */
    @Getter
    private volatile WikiDataSource currentWikiDataSource = WikiDataSource.REGULAR;
    @Getter
    private RecipeHandler recipeHandler;
    /** 2.0's recipes: the catalog in use and the custom recipes (saved in the profile options). */
    @Getter
    private RecipeService recipeService;
    /** The recipe catalog in use: compiled-in, or a newer one downloaded from GitHub (Flipping-Utilities/osrs-datasets). */
    @Getter
    private RecipeCatalogService recipeCatalogService;
    /** The gate for optional osrs.cloud requests (logged in, or allowed without login in Privacy &amp; sync). */
    @Getter
    private OsrsCloudAccess osrsCloudAccess;
    private FlippingItemHandler flippingItemHandler;
    @Getter
    private SlotStateDrawer slotStateDrawer;
    @Inject
    private OfferGraphChartOverlay offerGraphChartOverlay;
    /** Invariant counts and timings for the anonymous self-check report (W10); recorded whether or not it's on. */
    @Getter
    private final SelfCheckMetrics selfCheckMetrics = new SelfCheckMetrics();
    /** Sends the self-check report when Privacy &amp; sync allows it (on by default only in beta builds). */
    @Getter
    private SelfCheckReporter selfCheckReporter;

    @Override
    protected void startUp() throws IOException {
        //RuneLite keeps this instance across disable/enable: nothing of the previous session may linger (a stale
        //logged-in account would skip the login handling, and 2.0 would record nothing)
        resetSessionState();
        //first, so nothing reads a removed or renamed setting
        Safely.run("migrating settings", this::migrateConfig);
        ensureHybridCutover();
        io = new PluginIo();

        hardcoreDataLoaded = false;
        currentWikiDataSource = WikiDataSource.REGULAR;
        tradePersister = createTradePersister(false);
        osrsCloudAccess = new OsrsCloudAccess(() -> osrsCloud != null && osrsCloud.isLoggedIn(),
            () -> config.allowOsrsCloudWithoutLogin());
        RecipeCatalog catalog;
        try {
            recipeCatalogService = new RecipeCatalogService(gson, httpClient, getPluginDirectory(),
                System::currentTimeMillis, RecipeCatalogService.DEFAULT_URL);
            catalog = recipeCatalogService.current();
        } catch (IOException | RuntimeException e) {
            //a broken compiled-in catalog (a build error) turns recipes off instead of failing the whole plugin
            log.error("the recipe catalog couldn't be loaded; recipes are off", e);
            recipeCatalogService = null;
            catalog = RecipeCatalog.empty();
        }
        recipeService = new RecipeService(catalog, gson);
        recipeHandler = new RecipeHandler(recipeService);
        if (recipeCatalogService != null) {
            recipeCatalogService.addListener(recipeService::setCatalog);
        }
        flippingItemHandler = new FlippingItemHandler(this);

        dataHandler = new DataHandler(this);
        selfCheckReporter = new SelfCheckReporter(new SelfCheckHost(), httpClient, executor, selfCheckMetrics,
            () -> v2 != null && v2.runtime() != null ? v2.runtime().storageCounters() : StorageCounters.NONE.snapshot(),
            SelfCheckState.load(getPluginDirectory()), BuildInfo.get(), System::currentTimeMillis);
        gameUiChangesHandler = new GameUiChangesHandler(this, eventBus);
        newOfferEventPipelineHandler = new NewOfferEventPipelineHandler(this);
        apiAuthHandler = new ApiAuthHandler(this);
        apiRequestHandler = new ApiRequestHandler(this);
        osrsCloud = new OsrsCloudHandler(this, httpClient, gson, createRootPersister());
        slotStateDrawer = new SlotStateDrawer(this, this.tooltipManager, client, timeseriesFetcher);
        eventBus.register(slotStateDrawer);
        slotStateDrawer.setLiveStates(liveLoop::slotState);
        flippingPanel = new FlippingPanel(this);
        statPanel = new StatsPanel(this);
        geHistoryTabPanel = new GeHistoryTabPanel(this, new GeHistoryImport() {
            @Override
            public List<GeHistoryDedup.Key> recentTracked(int limit) {
                if (currentlyLoggedInAccount == null) {
                    return Collections.emptyList();
                }
                return GeHistoryImport.recentFinished(dataHandler.getAccountData(currentlyLoggedInAccount).getTrades(), limit);
            }

            @Override
            public void add(List<OfferEvent> offers) {
                addSelectedGeTabOffers(offers);
            }
        });
        slotsPanel = new SlotsPanel(this, itemManager);
        loginPanel = new LoginPanel(this);

        masterPanel = new MasterPanel(this, flippingPanel, statPanel, slotsPanel, loginPanel);
        masterPanel.addView(geHistoryTabPanel, "ge history");
        v2 = new V2Integration(this);
        sidebarV2 = new SidebarV2(this, configManager, loginPanel);
        navButton = buildNavButton();
        clientToolbar.addNavigation(navButton);
        //the chart overlay is a singleton, so it is registered here (and unregistered in
        //shutDown) instead of registering itself on injection; otherwise it would keep
        //rendering after the plugin is disabled
        offerGraphChartOverlay.activate();
        liveLoop.start(new LiveLoopHost(this));
        CompletableFuture<Void> previous = previousStop;
        long waitForPreviousUntil = System.currentTimeMillis() + PREVIOUS_STOP_WAIT_MS;
        int startSession = session;
        clientThread.invokeLater(() ->
        {
            if (session != startSession) {
                //turned off before it got this far
                return true;
            }
            switch (client.getGameState()) {
                case STARTING:
                case UNKNOWN:
                    return false;
            }
            //the previous session (plugin turned off and on) may still be writing its files: loading them now would
            //read the older copies, and the next save would write them back over the newer ones
            if (!previous.isDone()) {
                if (System.currentTimeMillis() < waitForPreviousUntil) {
                    return false;
                }
                log.warn("the previous session is still saving after {} ms; loading anyway", PREVIOUS_STOP_WAIT_MS);
            }

            //if the plugin is enabled while logged in on a hardcore world, load the hardcore history
            //right away instead of loading the regular one and switching on the login handling below
            if (client.getGameState() == GameState.LOGGED_IN && isOnHardcoreWorld()) {
                try {
                    tradePersister = createTradePersister(true);
                    hardcoreDataLoaded = true;
                } catch (IOException | RuntimeException e) {
                    //handleLogin retries the switch and won't track trades if it fails again
                    log.warn("couldn't set up the hardcore history folder on startup", e);
                }
            }

            //each step is guarded so a failure doesn't drop the invokeLater task, which would leave
            //the account selector empty (an empty selector crashes every paint of the panel)
            Safely.run("loading data on startup", () -> selfCheckMetrics.time(SelfCheckMetrics.V1_LOAD, dataHandler::loadData));
            dataReady = true;
            Safely.run("starting 2.0", () -> v2.start(currentDataDirectory(), currentGame()));
            Safely.run("feeding the live loop", liveLoop::reloadAll);
            Safely.run("setting up the account selector dropdown", () ->
                masterPanel.setupAccSelectorDropdown(dataHandler.getCurrentAccounts()));
            generalRepeatingTasks = setupRepeatingTasks(1000);
            v1SaveTask = startV1Saves();
            Safely.run("starting jobs", this::startJobs);
            Safely.run("starting the self-check report", selfCheckReporter::start);
            Safely.run("starting the osrs.cloud sync", osrsCloud::start);
            if (recipeCatalogService != null) {
                Safely.run("checking for recipe catalog updates", () -> recipeCatalogService.refresh(false));
            }
            Safely.run("checking the existing jwt", () ->
                apiAuthHandler.checkExistingJwt().thenRun(() -> apiAuthHandler.checkApiSession()));

            //this is only relevant if the user downloads/enables the plugin after they login.
            if (client.getGameState() == GameState.LOGGED_IN) {
                log.debug("user is already logged in when they downloaded/enabled the plugin");
                onLoggedInGameState();
            }

            GeSpriteLoader.setClientSpriteOverrides(client);
            return true;
        });
    }

    @Override
    protected void shutDown() {
        log.debug("shutdown running!");
        offerGraphChartOverlay.deactivate();
        liveLoop.stop();
        if (selfCheckReporter != null) {
            selfCheckReporter.stop();
        }

        if (gameUiChangesHandler != null) {
            gameUiChangesHandler.shutdown();
            gameUiChangesHandler = null;
        }

        //the drawer modifies the ge slot widgets themselves (colored borders and quick look
        //icons), and the game only resets those widgets when the ge interface is rebuilt, so
        //they must be reverted manually to not linger after the plugin is disabled
        if (slotStateDrawer != null) {
            //captured in a local so the deferred reset still sees it after the field is nulled
            SlotStateDrawer drawer = slotStateDrawer;
            eventBus.unregister(drawer);
            clientThread.invokeLater(Safely.safely("resetting ge slot visuals on shutdown", () -> {
                drawer.resetAllSlots();
                GeSpriteLoader.clearClientSpriteOverrides(client);
            }));
            slotStateDrawer = null;
        }

        if (cacheUpdaterJob != null) {
            cacheUpdaterJob.stop();
            cacheUpdaterJob = null;
        }
        if (wikiDataFetcherJob != null) {
            wikiDataFetcherJob.stop();
            wikiDataFetcherJob = null;
        }
        if (slotStateSenderJob != null) {
            slotStateSenderJob.stop();
            slotStateSenderJob = null;
        }
        if (osrsCloud != null) {
            //pushes what is left in the background; the thread is a daemon so it never holds up the client
            osrsCloud.shutdown();
        }
        if (generalRepeatingTasks != null) {
            generalRepeatingTasks.cancel(true);
            generalRepeatingTasks = null;
        }
        if (slotTimersTask != null) {
            slotTimersTask.cancel(true);
            slotTimersTask = null;
        }
        if (v1SaveTask != null) {
            v1SaveTask.cancel(true);
            v1SaveTask = null;
        }
        //runelite runs shutDown on the edt: nothing below waits for the disk or for 2.0. The next startUp waits for
        //all of it (previousStop) before loading the files again
        CompletableFuture<Void> v2Stopped = CompletableFuture.completedFuture(null);
        if (v2 != null) {
            //2.0 saves its buffered fills on its own thread; 1.x saves the accountwide file below
            v2Stopped = v2.stopAsync(2 * 60_000);
        }
        CompletableFuture<Void> v1Saved = CompletableFuture.completedFuture(null);
        PluginIo closing = io;
        io = null;
        if (closing != null) {
            if (dataHandler != null) {
                //the plugin is unregistered from the event bus when it is disabled, so onClientShutdown will no
                //longer fire for it; store unsaved trades now, on the io thread
                v1Saved = closing.submit("saving trades on shutdown", dataHandler::storeData);
            }
            //the io thread ends once the queued saves are written
            v1Saved = CompletableFuture.allOf(v1Saved, closing.close());
        }
        else if (dataHandler != null) {
            Safely.run("saving trades on shutdown", dataHandler::storeData);
        }
        previousStop = CompletableFuture.allOf(v2Stopped, v1Saved);
        if (loginPanel != null) {
            loginPanel.dispose();
        }
        if (masterPanel != null) {
            masterPanel.dispose();
        }

        if (navButton != null) {
            clientToolbar.removeNavigation(navButton);
            navButton = null;
        }
        if (sidebarV2 != null) {
            sidebarV2.shutDown();
        }
        resetSessionState();
    }

    /**
     * Forgets everything about the current session: the logged-in account, queued offers, view caches. RuneLite keeps
     * the plugin instance across disable/enable, so without this a re-enable while logged in would skip handleLogin
     * (and with it 2.0's login, slot timers and the live loop's login).
     */
    void resetSessionState() {
        session++;
        previouslyLoggedIn = false;
        currentlyLoggedInAccount = null;
        eventsReceivedBeforeFullLogin.clear();
        dataReady = false;
        loginInProgress = false;
        ironmanLoggedIn = false;
        loginTickCount = 0;
        accountCurrentlyViewed = ACCOUNT_WIDE;
        startUpTime = Instant.now();
        updateSinceLastItemAccountWideBuild = true;
        updateSinceLastRecipeFlipGroupAccountWideBuild = true;
        prevBuiltAccountWideItemList = null;
        prevBuildAccountWideRecipeFlipGroup = null;
        lastWikiRequestWrapper = null;
        timeOfLastWikiRequest = null;
        visibleConfigKeys = null;
    }

    /** The plugin's IO thread, or null when the plugin isn't running. */
    PluginIo io() {
        return io;
    }

    /** Whether the classic (1.x) sidebar is the one shown; otherwise its panels are hidden and never rebuilt. */
    public boolean classicUiActive() {
        return config != null && config.classicSidebar();
    }

    private NavigationButton buildNavButton() {
        return NavigationButton.builder()
                .tooltip("Flipping Utilities")
                .icon(ImageUtil.loadImageResource(getClass(), "/graph_icon_green.png"))
                .priority(3)
                .panel(config.classicSidebar() ? masterPanel : sidebarV2.panel())
                .build();
    }

    SidebarV2 sidebarV2() {
        return sidebarV2;
    }

    V2Integration v2() {
        return v2;
    }

    /** The loaded history folder: the plugin directory, or its hardcore folder. */
    Filepath currentDataDirectory() {
        try {
            Filepath directory = getPluginDirectory();
            return hardcoreDataLoaded ? directory.joinSegment(HARDCORE_DATA_FOLDER) : directory;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    //called when the X button on the client is pressed
    @Subscribe(priority = 101)
    public void onClientShutdown(ClientShutdown clientShutdownEvent) {
        if (generalRepeatingTasks != null) {
            generalRepeatingTasks.cancel(true);
        }
        if (slotTimersTask != null) {
            slotTimersTask.cancel(true);
            slotTimersTask = null;
        }
        if (v2 != null) {
            //2.0 saves buffered fills on its own thread; the client waits for it (bounded). 1.x saves only the
            //accountwide file below (account files are frozen: DataHandler never writes one)
            clientShutdownEvent.waitFor(v2.stopAsync(com.flippingutilities.v2.runtime.V2Runtime.EXIT_TIMEOUT_MS));
        }
        if (dataHandler != null) {
            //the last save goes behind the saves already queued on the io thread; the client waits for it (bounded)
            PluginIo current = io;
            if (current != null && !current.isClosed()) {
                clientShutdownEvent.waitFor(current.submit("saving trades at exit", dataHandler::storeData));
            }
            else {
                dataHandler.storeData();
            }
        }
        if (osrsCloud != null) {
            //a last push of the outbox; the client waits a little for it
            clientShutdownEvent.waitFor(osrsCloud.shutdown());
        }
        if (cacheUpdaterJob != null) cacheUpdaterJob.stop();
        if (wikiDataFetcherJob != null) wikiDataFetcherJob.stop();
        if (slotStateSenderJob != null) slotStateSenderJob.stop();
    }

    @Subscribe
    public void onGameStateChanged(GameStateChanged event) {
        if (event.getGameState() == GameState.LOGGED_IN) {
            onLoggedInGameState();
        } else if (event.getGameState() == GameState.LOGIN_SCREEN && previouslyLoggedIn) {
            ironmanLoggedIn = false;
            //this randomly fired at night hours after i had logged off...so i'm adding this guard here.
            if (currentlyLoggedInAccount != null && client.getGameState() != GameState.LOGGED_IN) {
                handleLogout();
            }
        }
    }

    /**
     * Hopping between a hardcore world and a regular one doesn't log the account out, but the two have
     * separate histories and markets. The client fires this when the hop starts, before the ge offers of
     * the new world come in, so the account is logged out of the old history here; those offers are then
     * queued until handleLogin has switched to the new world's history.
     */
    @Subscribe
    public void onWorldChanged(WorldChanged event) {
        if (currentlyLoggedInAccount == null) {
            //not logged in yet, handleLogin picks the history and market of the world logged into
            return;
        }
        if (isOnHardcoreWorld() != hardcoreDataLoaded) {
            log.debug("hopped between a hardcore and a regular world, switching trade histories");
            Safely.run("logging out before switching trade histories", this::handleLogout);
            return;
        }
        WikiDataSource source = WikiDataSource.fromWorldType(client.getWorldType());
        if (source != currentWikiDataSource) {
            currentWikiDataSource = source;
            if (wikiDataFetcherJob != null) {
                wikiDataFetcherJob.onWorldSwitch(client.getWorldType());
            }
        }
    }

    private boolean isOnHardcoreWorld() {
        return WikiDataSource.isHardcoreWorld(client.getWorldType());
    }

    private TradePersister createTradePersister(boolean hardcore) throws IOException {
        Filepath directory = getPluginDirectory();
        if (hardcore) {
            directory = directory.joinSegment(HARDCORE_DATA_FOLDER);
        }
        TradePersister persister = new TradePersister(gson, directory);
        persister.setupFlippingFolder();
        return persister;
    }

    /**
     * Stores the loaded history and replaces it with the one of the other folder (hardcore or regular),
     * including the directory watched for changes made by other clients. Called on the client thread; the other
     * folder is read on the io thread (a big history takes seconds to parse), then prepared (item manager) and put in
     * place on the client thread, which then runs {@code then}. Until then the folder being left stays loaded but
     * saves nothing more, and offers queue as before a login.
     */
    private void switchTradeHistory(boolean hardcore, Runnable then) throws IOException {
        log.info("switching to the {} trade history", hardcore ? "hardcore" : "regular");
        TradePersister newPersister = createTradePersister(hardcore);
        //2.0 runs over one folder: it saves its buffered fills there on its own thread (review M13: never on the
        //client thread). 1.x saves the accountwide file only. The new 2.0 starts once the old one let go
        //(V2Integration.start waits for it); the hardcore folder upgrades at that start (its first hardcore login)
        v2.stopAsync(com.flippingutilities.v2.runtime.V2Runtime.EXIT_TIMEOUT_MS * 3);
        DataHandler data = dataHandler;
        data.storeDataLater();
        data.holdSaves();

        boolean watchingDirectory = cacheUpdaterJob != null;
        if (watchingDirectory) {
            cacheUpdaterJob.stop();
            cacheUpdaterJob = null;
        }

        int switchSession = session;
        Runnable read = () -> {
            DataHandler.Loaded loaded = data.read(newPersister);
            clientThread.invokeLater(() -> {
                if (session != switchSession || dataHandler != data) {
                    //the plugin was turned off meanwhile
                    return;
                }
                tradePersister = newPersister;
                hardcoreDataLoaded = hardcore;
                dataGeneration++;
                data.forgetOwnWrites();
                Safely.run("loading the " + (hardcore ? "hardcore" : "regular") + " trade history", () -> data.install(loaded));
                updateSinceLastItemAccountWideBuild = true;
                updateSinceLastRecipeFlipGroupAccountWideBuild = true;
                accountCurrentlyViewed = ACCOUNT_WIDE;
                Safely.run("setting up the account selector dropdown", () ->
                    masterPanel.setupAccSelectorDropdown(new HashSet<>(data.getCurrentAccounts())));
                Safely.run("starting 2.0", () -> v2.start(currentDataDirectory(), currentGame()));
                if (watchingDirectory) {
                    Safely.run("watching the trade history folder", this::startCacheUpdaterJob);
                }
                then.run();
            });
        };
        PluginIo current = io;
        if (current != null && !current.isClosed()) {
            current.submit("reading the " + (hardcore ? "hardcore" : "regular") + " trade history", read);
        }
        else {
            read.run();
        }
    }

    private void onLoggedInGameState() {
        int loginSession = session;
        //keep scheduling this task until it returns true (when we have access to a display name)
        clientThread.invokeLater(() ->
        {
            if (session != loginSession) {
                //the plugin was turned off meanwhile
                return true;
            }
            //we return true in this case as something went wrong and somehow the state isn't logged in, so we don't
            //want to keep scheduling this task.
            if (client.getGameState() != GameState.LOGGED_IN) {
                return true;
            }

            final Player player = client.getLocalPlayer();

            //player is null, so we can't get the display name so, return false, which will schedule
            //the task on the client thread again.
            if (player == null) {
                return false;
            }

            final String name = player.getName();

            if (name == null) {
                return false;
            }

            if (name.equals("")) {
                return false;
            }
            //the data loads after startUp (it may wait for the previous session's last save): a login before that
            //would add the account to an empty history
            if (!dataReady) {
                return false;
            }
            previouslyLoggedIn = true;

            if (currentlyLoggedInAccount == null && !loginInProgress && !ironmanLoggedIn) {
                Safely.run("handling login for " + name, () -> handleLogin(name));
            }
            //stops scheduling this task
            return true;
        });
    }

    public void handleLogin(String displayName) {
        currentWikiDataSource = WikiDataSource.fromWorldType(client.getWorldType());
        if (client.getVarbitValue(VarbitID.IRONMAN) != 0) {
            //not tracked: remembered until logout, so loading screens don't run this again
            log.debug("account is an ironman, not adding it to the cache");
            ironmanLoggedIn = true;
            eventsReceivedBeforeFullLogin.clear();
            return;
        }
        boolean hardcore = isOnHardcoreWorld();
        if (hardcore != hardcoreDataLoaded) {
            loginInProgress = true;
            try {
                //the login carries on once the other history is loaded (offers queue meanwhile)
                switchTradeHistory(hardcore, () -> {
                    loginInProgress = false;
                    onLoggedInGameState();
                });
            } catch (IOException | RuntimeException e) {
                loginInProgress = false;
                //recording these trades into the other world's history would mix the two economies
                log.warn("couldn't switch to the {} trade history, not tracking this session",
                    hardcore ? "hardcore" : "regular", e);
                eventsReceivedBeforeFullLogin.clear();
            }
            return;
        }
        if (wikiDataFetcherJob != null) {
            wikiDataFetcherJob.onWorldSwitch(client.getWorldType());
        }

        log.debug("{} has just logged in!", displayName);
        String accountId = accountIdOf(client.getAccountHash());
        String previousName = dataHandler.findAccountNameById(accountId);
        if (previousName != null && !previousName.equals(displayName) && !dataHandler.getCurrentAccounts().contains(displayName)) {
            //same account (same account hash) under a new rsn: 2.0 moves its (frozen) file, 1.x its loaded copy
            v2.onRename(accountId, previousName, displayName);
            dataHandler.renameAccount(previousName, displayName);
            SwingUtilities.invokeLater(() -> {
                masterPanel.getAccountSelector().removeItem(previousName);
                masterPanel.getAccountSelector().addItem(displayName);
            });
        }
        if (!dataHandler.getCurrentAccounts().contains(displayName)) {
            log.debug("data handler does not contain data for {}", displayName);
            dataHandler.addAccount(displayName);
            SwingUtilities.invokeLater(() -> masterPanel.getAccountSelector().addItem(displayName));
        }
        //see documentation for AccountData.fixIncorrectItemNames
        if (client.getWorldType().contains(WorldType.MEMBERS)) {
            dataHandler.viewAccountData(displayName).fixIncorrectItemNames(itemManager);
        }

        recordAccountId(displayName, accountId);
        v2.onLogin(accountId, displayName);

        loginTickCount = client.getTickCount();
        currentlyLoggedInAccount = displayName;

        //now that we have a display name we can process any events that we received before the display name
        //was set.
        eventsReceivedBeforeFullLogin.forEach(newOfferEventPipelineHandler::onNewOfferEvent);
        eventsReceivedBeforeFullLogin.clear();

        //the login flow runs on the game client thread, so the swing mutations below are bounced
        //to the edt; setSelectedItem fires the listener that rebuilds the flipping/stats panels
        accountCurrentlyViewed = displayName;
        SwingUtilities.invokeLater(() ->
        {
            if (dataHandler.getCurrentAccounts().size() > 1) {
                masterPanel.getAccountSelector().setVisible(true);
            }
            //this will cause changeView to be invoked which will cause a rebuildItemsDisplay of
            //flipping and stats panel
            masterPanel.getAccountSelector().setSelectedItem(displayName);
        });

        if (slotTimersTask == null && config.slotTimersEnabled()) {
            log.debug("starting slot timers on login");
            slotTimersTask = startSlotTimers();
        }
        apiAuthHandler.checkRsn(displayName);
        slotStateSenderJob.onAccountLogin();
        osrsCloud.onAccountLogin();
        liveLoop.onLogin();
    }

    /**
     * @return the unsigned decimal form of a RuneLite account hash, or null when it isn't known (-1)
     */
    public static String accountIdOf(long accountHash) {
        return accountHash == -1 ? null : Long.toUnsignedString(accountHash);
    }

    private void recordAccountId(String displayName, String accountId) {
        if (accountId == null) {
            return;
        }
        AccountData accountData = dataHandler.viewAccountData(displayName);
        if (accountData == null || accountId.equals(accountData.getAccountId())) {
            return;
        }
        if (accountData.getAccountId() != null) {
            //the rsn moved to a different account (name change/transfer). Its file is keyed by rsn, so the history is
            //attributed to the account now using the name and uploaded again for it.
            log.warn("{} now belongs to a different account, re-attributing its history", displayName);
            accountData.getSync().setBackfilledFor(null);
        }
        accountData.setAccountId(accountId);
        dataHandler.markDataAsHavingChanged(displayName);
    }

    public void handleLogout() {
        log.debug("{} is logging out", currentlyLoggedInAccount);

        clearSessionTimeUpdate();
        //copied now, written on the io thread: a big history would freeze the game for seconds here
        dataHandler.storeDataLater();

        if (slotTimersTask != null && !slotTimersTask.isCancelled()) {
            log.debug("cancelling slot timers task on logout");
            slotTimersTask.cancel(true);
        }
        slotTimersTask = null;
        currentlyLoggedInAccount = null;
        v2.onLogout();
        masterPanel.revertToSafeDisplay();
        liveLoop.onLogout();
        osrsCloud.syncSoon();
    }

    /** "osrs-hc" while the hardcore history is loaded, "osrs" otherwise. */
    public String currentGame() {
        return hardcoreDataLoaded ? "osrs-hc" : "osrs";
    }

    private TradePersister createRootPersister() throws IOException {
        TradePersister persister = new TradePersister(gson, getPluginDirectory());
        persister.setupFlippingFolder();
        return persister;
    }

    /**
     * Rebuilds the stats and flipping panels on the edt, after data changed in the background (osrs.cloud sync).
     */
    public void rebuildViewsLater() {
        clientThread.invokeLater(() -> {
            if (liveLoop != null) {
                liveLoop.reloadAll();
            }
        });
        rebuildClassicPanelsLater();
    }

    /**
     * Rebuilds the classic stats and flipping panels on the edt, only while the classic sidebar is the one shown: the
     * account-wide view deep-copies every account's history, which 2.0 sidebar users would pay for nothing. Turning
     * the classic sidebar on rebuilds them once.
     */
    public void rebuildClassicPanelsLater() {
        if (!classicUiActive()) {
            return;
        }
        SwingUtilities.invokeLater(() -> {
            if (!classicUiActive() || statPanel == null || flippingPanel == null || dataHandler == null) {
                return;
            }
            List<FlippingItem> items = viewItemsForCurrentView();
            statPanel.rebuildItemsDisplay(items);
            statPanel.rebuildRecipesDisplay(viewRecipeFlipGroupsForCurrentView());
            flippingPanel.rebuild(items);
        });
    }

    /**
     * Adopts the flip calculation preference stored on osrs.cloud.
     */
    public void applyFlipPrefs(FlipAlgorithm algorithm, Long hybridCutoverAt) {
        if (hybridCutoverAt != null && hybridCutoverAt != config.hybridCutoverAt()) {
            configManager.setConfiguration(CONFIG_GROUP, "hybridCutoverAt", hybridCutoverAt);
        }
        if (algorithm != config.flipAlgorithm()) {
            configManager.setConfiguration(CONFIG_GROUP, "flipAlgorithm", algorithm);
        }
    }

    /**
     * Currently used for updating time sensitive displays such as the accumulated session time,
     * how long ago an item was flipped, etc.
     *
     * @return a future object that can be used to cancel the tasks
     */
    public ScheduledFuture setupRepeatingTasks(int msStartDelay) {
        //every step mutates swing components (labels, panels), so they must run on the edt. Mutating them from this
        //scheduler thread races against the edt painting and rebuilding those same components and has deadlocked the
        //client before, so they are batched into a single invokeLater per tick
        return executor.scheduleAtFixedRate(() -> SwingUtilities.invokeLater(this::runRepeatingTasks),
            msStartDelay, 1000, TimeUnit.MILLISECONDS);
    }

    /** Edt, every second. A failure restarts the task after a delay instead of logging every second. */
    private void runRepeatingTasks() {
        try {
            if (classicUiActive()) {
                flippingPanel.updateTimerDisplays();
                statPanel.updateTimeDisplay();
            }
            updateSessionTime();
        } catch (ConcurrentModificationException e) {
            log.warn("concurrent modification exception. This is fine, will just restart tasks after delay." +
                    " Cancelling general repeating tasks and starting it again after 5000 ms delay");
            restartRepeatingTasks();
        } catch (Exception e) {
            log.warn("unknown exception in repeating tasks, will cancel and restart them after 5 sec delay", e);
            restartRepeatingTasks();
        }
    }

    private void restartRepeatingTasks() {
        ScheduledFuture current = generalRepeatingTasks;
        if (current == null || current.isCancelled()) {
            //stopped (shutDown), or an earlier tick restarted it already
            return;
        }
        current.cancel(false);
        generalRepeatingTasks = setupRepeatingTasks(5000);
    }

    /**
     * This method is invoked every time the plugin receives a GrandExchangeOfferChanged event which is
     * when the user set an offer, cancelled an offer, or when an offer was updated (items bought/sold partially
     * or completely).
     *
     * @param offerChangedEvent the offer event that represents when an offer is updated
     *                          (buying, selling, bought, sold, cancelled sell, or cancelled buy)
     */
    @Subscribe
    public void onGrandExchangeOfferChanged(GrandExchangeOfferChanged offerChangedEvent) {
        //2.0's GE tracker records the offers and feeds the live surfaces; the 1.x pipeline keeps its in-memory copy
        //for the classic panels and sync v1
        if (v2 != null) {
            v2.onOfferChanged(offerChangedEvent);
        }
        newOfferEventPipelineHandler.onGrandExchangeOfferChanged(offerChangedEvent);
    }

    @Subscribe
    public void onGameTick(GameTick gameTick) {
        if (v2 != null) {
            v2.onGameTick();
        }
    }

    /** The logged-in account's GE tracker (slots, limit windows, session), or null. Client thread. */
    public com.flippingutilities.v2.live.GeOfferTracker geTracker() {
        return v2 == null ? null : v2.tracker();
    }

    public List<FlippingItem> getItemsForCurrentView() {
        return accountCurrentlyViewed.equals(ACCOUNT_WIDE) ? createAccountWideFlippingItemList() : dataHandler.getAccountData(accountCurrentlyViewed).getTrades();
    }

    public List<FlippingItem> viewItemsForCurrentView() {
        return accountCurrentlyViewed.equals(ACCOUNT_WIDE) ? createAccountWideFlippingItemList() : dataHandler.viewAccountData(accountCurrentlyViewed).getTrades();
    }

    public List<RecipeFlipGroup> viewRecipeFlipGroupsForCurrentView() {
        return accountCurrentlyViewed.equals(ACCOUNT_WIDE) ? createAccountWideRecipeFlipGroupList() : dataHandler.viewAccountData(accountCurrentlyViewed).getRecipeFlipGroups();
    }

    public Duration viewAccumulatedTimeForCurrentView() {
        if (accountCurrentlyViewed.equals(ACCOUNT_WIDE)) {
            long millis = dataHandler.viewAllAccountData().stream().map(AccountData::getAccumulatedSessionTimeMillis).reduce(0L, (d1, d2) -> d1 + d2);
            return Duration.of(millis, ChronoUnit.MILLIS);
        } else {
            long millis = dataHandler.viewAccountData(accountCurrentlyViewed).getAccumulatedSessionTimeMillis();
            return Duration.of(millis, ChronoUnit.MILLIS);
        }
    }

    public Instant viewStartOfSessionForCurrentView() {
        if (accountCurrentlyViewed.equals(ACCOUNT_WIDE)) {
            return startUpTime;
        } else {
            return dataHandler.viewAccountData(accountCurrentlyViewed).getSessionStartTime();
        }
    }

    @Provides
    FlippingConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(FlippingConfig.class);
    }

    public void truncateTradeList() {
        if (accountCurrentlyViewed.equals(ACCOUNT_WIDE)) {
            dataHandler.getAllAccountData().forEach(accountData -> flippingItemHandler.deleteRemovedItems(accountData.getTrades()));
        } else {
            flippingItemHandler.deleteRemovedItems(getItemsForCurrentView());
        }
    }

    /**
     * This method is invoked every time a user selects a username from the dropdown at the top of the
     * panel. If the username selected does not exist in the cache, it uses loadTradeHistory to load it from
     * disk and set the cache. Otherwise, it just reads what in the cache for that username. It updates the displays
     * with the trades it either found in the cache or from disk.
     *
     * @param selectedName the username the user selected from the dropdown menu.
     */
    public void changeView(String selectedName) {
        log.debug("changing view to {}", selectedName);
        accountCurrentlyViewed = selectedName;
        List<FlippingItem> itemsForCurrentView = viewItemsForCurrentView();
        statPanel.resetPaginators();
        flippingPanel.getPaginator().setPageNumber(1);
        statPanel.rebuildItemsDisplay(itemsForCurrentView);
        statPanel.rebuildRecipesDisplay(viewRecipeFlipGroupsForCurrentView());
        flippingPanel.rebuild(itemsForCurrentView);
    }

    private void startJobs() {
        startCacheUpdaterJob();

        wikiDataFetcherJob = new WikiDataFetcherJob(this, httpClient);
        wikiDataFetcherJob.subscribe(this::onWikiFetch);
        wikiDataFetcherJob.start();

        slotStateSenderJob = new SlotSenderJob(this, httpClient);
        slotStateSenderJob.subscribe((success) -> loginPanel.onSlotRequest(success));
        slotStateSenderJob.start();
    }

    private void startCacheUpdaterJob() {
        PluginIo current = io;
        if (current == null || current.isClosed()) {
            return;
        }
        //the poll lists the folder every second: file work, so on the plugin's io thread, not runelite's shared one
        cacheUpdaterJob = new CacheUpdaterJob(tradePersister.getDirectory(), current.scheduler());
        cacheUpdaterJob.subscribe(this::onDirectoryUpdate);
        cacheUpdaterJob.start();
    }

    private void onWikiFetch(WikiRequestWrapper wikiRequestWrapper, Instant timeOfRequestCompletion) {
        lastWikiRequestWrapper = wikiRequestWrapper;
        timeOfLastWikiRequest = timeOfRequestCompletion;
        flippingPanel.onWikiRequest(wikiRequestWrapper, timeOfRequestCompletion);
        slotStateDrawer.onWikiRequest(wikiRequestWrapper.getWikiRequest());
        slotsPanel.onWikiRequest(wikiRequestWrapper.getWikiRequest());
        liveLoop.onWikiLatest(wikiRequestWrapper.getWikiRequest().getData());
    }

    /**
     * This is a callback executed by the cacheUpdater when it notices the directory has changed. If the
     * file changed belonged to a different acc than the currently logged in one, it updates the cache of that
     * account to ensure this client has the most up to date data on each account. If the user is currently looking
     * at the account that had its cache updated, a rebuildItemsDisplay takes place to display the most recent trade list.
     *
     * @param fileName name of the file which was modified.
     */
    public void onDirectoryUpdate(String fileName) {
        if (!fileName.endsWith(".json") || fileName.endsWith(".backup.json") || fileName.endsWith(".special.json")) {
            return;
        }
        String displayNameOfChangedAcc = fileName.substring(0, fileName.length() - ".json".length());

        //a file 2.0 wrote on request (the escape hatch) or another client's 1.x saved is read back: the classic panels
        //show it (read-only copies, never saved here)
        if (dataHandler.wasWrittenByThisClient(displayNameOfChangedAcc)) {
            log.debug("not reloading data for {} into the cache as this client was the last one to store it", displayNameOfChangedAcc);
            return;
        }
        PluginIo current = io;
        if (current == null || current.isClosed()) {
            return;
        }
        //the file is parsed on the io thread (a big history takes seconds); only preparing it (item manager) and
        //putting it in place run on the client thread
        DataHandler data = dataHandler;
        TradePersister persister = tradePersister;
        int updateSession = session;

        if (fileName.equals("accountwide.json")) {
            //another client saved the profile options: taken in (this client's own saves change nothing)
            current.scheduler().schedule(Safely.safely("reloading the profile options after a directory update",
                data::reloadAccountWideData), 1000, TimeUnit.MILLISECONDS);
            return;
        }

        current.scheduler().schedule(Safely.safely("reloading data for " + displayNameOfChangedAcc, () -> {
            log.debug("second has passed, updating cache for {}", displayNameOfChangedAcc);
            AccountData read = data.readAccount(persister, displayNameOfChangedAcc);
            //has to run on client thread cause preparing the data uses the itemmanager
            clientThread.invokeLater(() -> {
                if (session != updateSession || dataHandler != data || tradePersister != persister) {
                    //turned off, or another history folder was loaded meanwhile
                    return;
                }
                Safely.run("loading data for " + displayNameOfChangedAcc, () -> data.installAccount(displayNameOfChangedAcc, read));
                Safely.run("feeding the live loop", liveLoop::reloadAll);
                updateSinceLastItemAccountWideBuild = true;
                updateSinceLastRecipeFlipGroupAccountWideBuild = true;

                int accountCount = data.getCurrentAccounts().size();
                SwingUtilities.invokeLater(() -> {
                    if (!masterPanel.getViewSelectorItems().contains(displayNameOfChangedAcc)) {
                        masterPanel.getAccountSelector().addItem(displayNameOfChangedAcc);
                    }
                    if (accountCount > 1) {
                        masterPanel.getAccountSelector().setVisible(true);
                    }
                });

                //rebuildItemsDisplay if you are currently looking at the account who's cache just got updated or the account wide view.
                if (accountCurrentlyViewed.equals(ACCOUNT_WIDE) || accountCurrentlyViewed.equals(displayNameOfChangedAcc)) {
                    rebuildClassicPanelsLater();
                }
            });
        }), 1000, TimeUnit.MILLISECONDS);
    }

    //TODO this caching logic can be generalized and put into another component. There are also a bunch of
    //other places where I want to cache things.
    private List<RecipeFlipGroup> createAccountWideRecipeFlipGroupList() {
        if (!updateSinceLastRecipeFlipGroupAccountWideBuild) {
            return prevBuildAccountWideRecipeFlipGroup;
        }
        if (dataHandler.getCurrentAccounts().size() == 0) {
            return new ArrayList<>();
        }
        updateSinceLastRecipeFlipGroupAccountWideBuild = false;
        prevBuildAccountWideRecipeFlipGroup = recipeHandler.createAccountWideRecipeFlipGroupList(dataHandler.viewAllAccountData());
        return prevBuildAccountWideRecipeFlipGroup;
    }

    private List<FlippingItem> createAccountWideFlippingItemList() {
        //since this is an expensive operation, cache its results and only recompute it if there has been an update
        //to one of the account's tradelists, (updateSinceLastAccountWideBuild is set in onGrandExchangeOfferChanged)
        if (!updateSinceLastItemAccountWideBuild) {
            return prevBuiltAccountWideItemList;
        }

        if (dataHandler.getCurrentAccounts().size() == 0) {
            return new ArrayList<>();
        }

        updateSinceLastItemAccountWideBuild = false;
        prevBuiltAccountWideItemList = flippingItemHandler.createAccountWideFlippingItemList(dataHandler.viewAllAccountData());;
        return prevBuiltAccountWideItemList;
    }

    public List<FlippingItem> sortItems(List<FlippingItem> items, SORT sort, Instant startOfInterval) {
        return sortItems(items, sort, TimeRange.from(startOfInterval));
    }

    public List<FlippingItem> sortItems(List<FlippingItem> items, SORT sort, TimeRange range) {
        return flippingItemHandler.sortItems(items, sort, range);
    }

    public List<RecipeFlipGroup> sortRecipeFlipGroups(List<RecipeFlipGroup> recipeFlipGroups, SORT sort,
                                                      Instant startOfInterval) {
        return sortRecipeFlipGroups(recipeFlipGroups, sort, TimeRange.from(startOfInterval));
    }

    public List<RecipeFlipGroup> sortRecipeFlipGroups(List<RecipeFlipGroup> recipeFlipGroups, SORT sort,
                                                      TimeRange range) {
        return recipeHandler.sortRecipeFlipGroups(recipeFlipGroups, sort, range);
    }

    /**
     * Decides whether the user is currently flipping or not. To be flipping a user has to be logged in
     * and have at least one incomplete offer in the GE
     *
     * @return whether the user if currently flipping or not
     */
    private boolean currentlyFlipping() {
        if (currentlyLoggedInAccount == null) {
            return false;
        }

        Collection<OfferEvent> lastOffers = dataHandler.viewAccountData(currentlyLoggedInAccount).getLastOffers().values();
        return lastOffers.stream().anyMatch(offerInfo -> !offerInfo.isComplete());
    }

    /**
     * Calculates and updates the session time display in the statistics tab when a user is viewing
     * the "Session" time interval.
     */
    private void updateSessionTime() {
        if (!currentlyFlipping()) {
            handleNotFlipping();
            return;
        }

        updateActiveFlippingSessionTime();
    }

    private void handleNotFlipping() {
        clearSessionTimeUpdate();
    }

    /**
     * Ends the active session-time interval of the logged-in account. A read first: marking the account changed every
     * second while nothing is flipped made the periodic save rewrite its whole file for nothing.
     */
    private void clearSessionTimeUpdate() {
        String account = currentlyLoggedInAccount;
        if (account == null) {
            return;
        }
        AccountData data = dataHandler.viewAccountData(account);
        if (data != null && data.getLastSessionTimeUpdate() != null) {
            data.setLastSessionTimeUpdate(null);
            dataHandler.markDataAsHavingChanged(account);
        }
    }

    private void updateActiveFlippingSessionTime() {
        AccountData account = dataHandler.viewAccountData(currentlyLoggedInAccount);
        Instant lastUpdate = account.getLastSessionTimeUpdate();

        if (lastUpdate == null) {
            lastUpdate = Instant.now();
        }

        long additionalTime = Duration.between(lastUpdate, Instant.now()).toMillis();
        long newTotalTime = account.getAccumulatedSessionTimeMillis() + additionalTime;

        dataHandler.getAccountData(currentlyLoggedInAccount).setAccumulatedSessionTimeMillis(newTotalTime);
        dataHandler.getAccountData(currentlyLoggedInAccount).setLastSessionTimeUpdate(Instant.now());

        if (classicUiActive() && shouldUpdateSessionTimeDisplay()) {
            statPanel.updateSessionTimeDisplay(viewAccumulatedTimeForCurrentView());
        }
    }

    private boolean shouldUpdateSessionTimeDisplay() {
        return accountCurrentlyViewed.equals(ACCOUNT_WIDE)
            || accountCurrentlyViewed.equals(currentlyLoggedInAccount);
    }

    /**
     * What hands the slot widgets on the screen to the SlotStateDrawer. This is called by
     * the GameUiChangesHandler in response to the appropriate UI changes that cause the
     * slot widgets to appear/get rebuilt.
     */
    public void setWidgetsOnSlotStateDrawer() {
        Widget slotWidgets = client.getWidget(InterfaceID.GeOffers.INDEX);
        if (slotWidgets != null) {
            slotStateDrawer.setSlotWidgets(slotWidgets.getStaticChildren());
        }
    }

    public void setWidgetsOnSlotTimers() {
        if (currentlyLoggedInAccount == null) {
            return;
        }
        AccountData accountData = dataHandler.viewAccountData(currentlyLoggedInAccount);
        if (accountData == null || accountData.getSlotTimers() == null) {
            return;
        }

        for (int slotIndex = 0; slotIndex < 8; slotIndex++) {
            SlotActivityTimer timer = accountData.getSlotTimers().get(slotIndex);
            if (timer == null) {
                continue;
            }

            Widget offerSlot = client.getWidget(InterfaceID.GeOffers.INDEX_0 + slotIndex);
            if (offerSlot == null) {
                continue;
            }

            timer.setWidget(offerSlot);
            clientThread.invokeLater(timer::updateTimerDisplay);
        }
    }

    public void setFavoriteOnAllAccounts(FlippingItem item, boolean favoriteStatus) {
        for (String accountName : dataHandler.getCurrentAccounts()) {
            AccountData account = dataHandler.viewAccountData(accountName);
            account.
                    getTrades().
                    stream().
                    filter(accountItem -> accountItem.getItemId() == item.getItemId()).
                    findFirst().
                    ifPresent(accountItem -> {
                        accountItem.setFavorite(favoriteStatus);
                        markAccountTradesAsHavingChanged(accountName);
                    });
        }
    }

    public void setFavoriteCodeOnAllAccounts(FlippingItem item, String favoriteCode) {
        for (String accountName : dataHandler.getCurrentAccounts()) {
            AccountData account = dataHandler.viewAccountData(accountName);
            account.
                    getTrades().
                    stream().
                    filter(accountItem -> accountItem.getItemId() == item.getItemId()).
                    findFirst().
                    ifPresent(accountItem -> {
                        accountItem.setFavoriteCode(favoriteCode);
                        markAccountTradesAsHavingChanged(accountName);
                    });
        }
    }

    public void addSelectedGeTabOffers(List<OfferEvent> selectedOffers) {
        for (OfferEvent offerEvent : selectedOffers) {
            addSelectedGeTabOffer(offerEvent);
        }

        //have to add a delay before rebuilding as item limit and name may not have been set yet in addSelectedGeTabOffer due to
        //clientThread being async and not offering a future to wait on when you submit a runnable...
        updateSinceLastItemAccountWideBuild = true;
        executor.schedule(this::rebuildClassicPanelsLater, 500, TimeUnit.MILLISECONDS);
    }

    private void addSelectedGeTabOffer(OfferEvent selectedOffer) {
        if (currentlyLoggedInAccount == null) {
            return;
        }
        dataHandler.getAccountData(currentlyLoggedInAccount).getSync().markDirty(selectedOffer.getUuid());
        int tradeItemId = selectedOffer.getItemId();
        FlippingItem newItem = new FlippingItem(tradeItemId, "", -1, currentlyLoggedInAccount);
        FlippingItem item = dataHandler.getAccountData(currentlyLoggedInAccount).findOrAddItem(tradeItemId, () -> newItem);
        item.updateHistory(selectedOffer);
        item.updateLatestProperties(selectedOffer);
        //incase it was set to false before
        item.setValidFlippingPanelItem(true);

        if (item == newItem) {
            //itemmanager can only be used on the client thread, so the name and limit are filled in later. The item
            //itself is added right away (atomically, see AccountData.findOrAddItem) so that multiple offers for the
            //same item, or a GE event arriving on the client thread meanwhile, don't create multiple of them.
            clientThread.invokeLater(() -> {
                String itemName = itemManager.getItemComposition(tradeItemId).getName();
                ItemStats itemStats = itemManager.getItemStats(tradeItemId);
                int geLimit = itemStats != null ? itemStats.getGeLimit() : 0;
                item.setItemName(itemName);
                item.setTotalGELimit(geLimit);
            });
        }
    }

    public void showGeHistoryTabPanel() {
        clientThread.invokeLater(() -> {
            Widget[] geHistoryTabWidgets = client.getWidget(InterfaceID.GeHistory.LIST).getDynamicChildren();
            List<OfferEvent> offerEvents = GeHistoryTabExtractor.convertWidgetsToOfferEvents(geHistoryTabWidgets);
            if (!classicUiActive() && sidebarV2 != null) {
                //2.0 sidebar: its untracked trades screen (writes through the ledger), not the 1.x panel
                sidebarV2.showGeHistory(getCurrentlyLoggedInAccount(), offerEvents.stream()
                        .map(GeHistoryImporter::entryOf).collect(Collectors.toList()));
                return;
            }
            List<List<OfferEvent>> matchingOffers = new ArrayList<>();
            offerEvents.forEach(o -> {
                o.setItemName(itemManager.getItemComposition(o.getItemId()).getName());
                o.setMadeBy(getCurrentlyLoggedInAccount());
                matchingOffers.add(findOfferMatches(o, 5));
            });
            geHistoryTabPanel.rebuild(offerEvents, matchingOffers, geHistoryTabWidgets, false);
            masterPanel.showView("ge history");
        });
    }

    public List<OfferEvent> findOfferMatches(OfferEvent offerEvent, int limit) {
        Optional<FlippingItem> flippingItem = dataHandler.getAccountData(currentlyLoggedInAccount).getTrades().stream().filter(item -> item.getItemId() == offerEvent.getItemId()).findFirst();
        if (!flippingItem.isPresent()) {
            return new ArrayList<>();
        }
        return flippingItem.get().getOfferMatches(offerEvent, limit);
    }

    public Font getFont() {
        return FontManager.getRunescapeSmallFont();
    }

    /**
     * Used by the stats panel to invalidate all offers for a certain interval when a user hits the reset button.
     */
    public void deleteOffers(Instant startOfInterval) {
        deleteOffers(TimeRange.from(startOfInterval));
    }

    /**
     * Used by the stats panel to invalidate all offers for a certain range when a user hits the reset button.
     */
    public void deleteOffers(TimeRange range) {
        if (accountCurrentlyViewed.equals(ACCOUNT_WIDE)) {
            for (AccountData accountData : dataHandler.getAllAccountData()) {
                accountData.getTrades().forEach(item -> {
                    deleteOffers(item.getIntervalHistory(range), item, range);
                });
            }
        } else {
            getItemsForCurrentView().forEach(item -> {
                deleteOffers(item.getIntervalHistory(range), item, range);
            });
        }

        updateSinceLastItemAccountWideBuild = true;
        updateSinceLastRecipeFlipGroupAccountWideBuild = true;
        truncateTradeList();
    }

    public void deleteOffers(List<OfferEvent> offers, FlippingItem item) {
        deleteOffers(offers, viewRecipeFlipGroupsForCurrentView(), item);
    }

    private void deleteOffers(List<OfferEvent> offers, FlippingItem item, TimeRange range) {
        deleteOffers(offers, viewRecipeFlipGroupsForCurrentView(), item, range);
    }

    private void deleteOffers(List<OfferEvent> offers, List<RecipeFlipGroup> recipeFlipGroups, FlippingItem item) {
        deleteOffers(offers, recipeFlipGroups, item, TimeRange.ALL);
    }

    private void deleteOffers(List<OfferEvent> offers, List<RecipeFlipGroup> recipeFlipGroups, FlippingItem item,
                              TimeRange range) {
        recordDeletionsForSync(offers);
        item.deleteOffers(offers);
        recipeHandler.deleteInvalidRecipeFlips(offers, recipeFlipGroups, range);
        markAccountTradesAsHavingChanged(accountCurrentlyViewed);
        updateSinceLastItemAccountWideBuild = true;
        updateSinceLastRecipeFlipGroupAccountWideBuild = true;
    }

    /**
     * Offers deleted in the plugin are deleted on osrs.cloud too: a tombstone of each is queued in its account's
     * sync outbox. Accounts that were never synced have nothing to delete remotely.
     */
    private void recordDeletionsForSync(List<OfferEvent> offers) {
        long now = System.currentTimeMillis();
        for (OfferEvent offer : offers) {
            if (offer.getMadeBy() == null) {
                continue;
            }
            AccountData accountData = dataHandler.viewAccountData(offer.getMadeBy());
            if (accountData == null || accountData.getAccountId() == null) {
                continue;
            }
            OfferEvent tombstone = offer.clone();
            tombstone.setDeleted(true);
            tombstone.setModifiedAt(now);
            accountData.getSync().addTombstone(tombstone);
            dataHandler.markDataAsHavingChanged(offer.getMadeBy());
        }
    }

    /**
     * Used by the flipping panel to hide all items (set the validfFippingItem property to false) when a user hits the
     * reset button
     */
    public void setAllFlippingItemsAsHidden() {
        if (accountCurrentlyViewed.equals(ACCOUNT_WIDE)) {
            for (AccountData accountData : dataHandler.getAllAccountData()) {
                accountData.getTrades().forEach(item -> item.setValidFlippingPanelItem(false));
            }
        } else {
            getItemsForCurrentView().forEach(flippingItem -> flippingItem.setValidFlippingPanelItem(false));
        }
        updateSinceLastItemAccountWideBuild = true;
        truncateTradeList();
    }

    public void exportToCsv(Filepath parentDirectory, Instant startOfInterval, String startOfIntervalName) throws IOException {
        exportToCsv(parentDirectory, TimeRange.from(startOfInterval), startOfIntervalName);
    }

    public void exportToCsv(Filepath parentDirectory, TimeRange range, String intervalName) throws IOException {
        if (parentDirectory.equals(tradePersister.getDirectory())) {
            throw new RuntimeException("Cannot save csv file in the flipping directory, pick another directory");
        }
        //create new flipping item list with only history from that interval
        List<FlippingItem> items = new ArrayList<>();
        for (FlippingItem item : viewItemsForCurrentView()) {
            List<OfferEvent> offersInInterval = item.getIntervalHistory(range);
            if (offersInInterval.isEmpty()) {
                continue;
            }
            FlippingItem itemWithOnlySelectedIntervalHistory = new FlippingItem(item.getItemId(), item.getItemName(), item.getTotalGELimit(), item.getFlippedBy());
            itemWithOnlySelectedIntervalHistory.getHistory().setCompressedOfferEvents(offersInInterval);
            items.add(itemWithOnlySelectedIntervalHistory);
        }

        TradePersister.exportToCsv(parentDirectory.joinSegment(accountCurrentlyViewed + ".csv"), items, intervalName);
    }

    public long calculateOptionValue(Option option) throws InvalidOptionException {
        return liveLoop.optionValue(option);
    }

    /** The item highlighted in the sidebar (from the GE), or -1. */
    public int highlightedItemId() {
        return gameUiChangesHandler == null ? -1 : gameUiChangesHandler.highlightedItemId;
    }

    public void markAccountTradesAsHavingChanged(String displayName) {
        dataHandler.markDataAsHavingChanged(displayName);
    }

    public Set<String> getCurrentDisplayNames() {
        return dataHandler.getCurrentAccounts();
    }

    public void deleteAccount(String displayName) {
        dataHandler.deleteAccount(displayName);
        if (accountCurrentlyViewed.equals(displayName)) {
            masterPanel.getAccountSelector().setSelectedItem(dataHandler.getCurrentAccounts().toArray()[0]);
        }
        if (dataHandler.getCurrentAccounts().size() < 2) {
            masterPanel.getAccountSelector().setVisible(false);
        }
        masterPanel.getAccountSelector().removeItem(displayName);
    }

    private ScheduledFuture startSlotTimers() {
        //wrapped so an exception doesn't silently cancel the timer task forever; scheduled tasks stop repeating when
        //they throw
        return executor.scheduleAtFixedRate(Safely.safely("updating slot timers", () -> {
            String account = currentlyLoggedInAccount;
            AccountData accountData = account == null ? null : dataHandler.viewAccountData(account);
            if (accountData == null || accountData.getSlotTimers() == null) {
                return;
            }
            accountData.getSlotTimers().forEach(slotWidgetTimer ->
                        clientThread.invokeLater(() -> {
                            try {
                                slotsPanel.updateTimerDisplays(slotWidgetTimer.getSlotIndex(), slotWidgetTimer.createFormattedTimeString());
                                slotWidgetTimer.updateTimerDisplay();
                            } catch (Exception e) {
                                log.error("exception when trying to update timer", e);
                            }
                        }));
        }), 1000, 1000, TimeUnit.MILLISECONDS);
    }

    /** Drops removed settings and carries renamed ones over (see ConfigMigration), once per profile. */
    private void migrateConfig() {
        ConfigMigration.Result result = ConfigMigration.migrate(new ConfigMigration.Store() {
            @Override
            public String get(String key) {
                return configManager.getConfiguration(CONFIG_GROUP, key);
            }

            @Override
            public void set(String key, String value) {
                configManager.setConfiguration(CONFIG_GROUP, key, value);
            }

            @Override
            public void unset(String key) {
                configManager.unsetConfiguration(CONFIG_GROUP, key);
            }
        });
        if (result.ran) {
            log.info("settings migrated to version {}: {}", ConfigMigration.CURRENT_VERSION, result);
        }
    }

    /** What the self-check reporter reads from the plugin: counts and versions only, never names. */
    private class SelfCheckHost implements SelfCheckReporter.Host {
        @Override
        public SelfCheckMode mode() {
            return config.selfCheckReport();
        }

        @Override
        public String siteUrl() {
            return com.flippingutilities.v2.settings.OsrsCloudHosts.site(config.siteUrl());
        }

        @Override
        public String game() {
            return hardcoreDataLoaded ? "osrs-hc" : "osrs";
        }

        @Override
        public int accountCount() {
            return dataHandler == null ? 0 : dataHandler.getCurrentAccounts().size();
        }

        @Override
        public String runeliteVersion() {
            return RuneLiteProperties.getVersion();
        }
    }

    private ScheduledFuture startV1Saves() {
        //the changed accounts are copied on the client thread (the thread that changes them) and written on the io
        //thread, so a save never walks a list the client thread is changing
        PluginIo current = io;
        DataHandler data = dataHandler;
        if (current == null || current.isClosed()) {
            return null;
        }
        return current.scheduler().scheduleWithFixedDelay(() -> clientThread.invokeLater(
                Safely.safely("saving trades", data::storeDataLater)),
            V1_SAVE_INTERVAL_MINUTES, V1_SAVE_INTERVAL_MINUTES, TimeUnit.MINUTES);
    }

    //see RecipeHandler.getItemsInRecipe
    public Map<Integer, Optional<FlippingItem>> getItemsInRecipe(Recipe recipe) {
        return recipeHandler.getItemsInRecipe(recipe, getItemsForCurrentView());
    }
    //see RecipeHandler.getApplicableRecipes
    public List<Recipe> getApplicableRecipes(int parentId, boolean isBuy) {
        return recipeHandler.getApplicableRecipes(parentId, isBuy);
    }
    //see RecipeHandler.getTargetValuesForMaxRecipeCount
    public Map<Integer, Integer> getTargetValuesForMaxRecipeCount(Recipe recipe, Map<Integer, List<PartialOffer>> itemIdToPartialOffers, boolean useRemainingOffer) {
        return recipeHandler.getTargetValuesForMaxRecipeCount(recipe, itemIdToPartialOffers, useRemainingOffer);
    }
    //see RecipeHandler.getItemIdToMaxRecipesThatCanBeMade
    public Map<Integer, Integer> getItemIdToMaxRecipesThatCanBeMade(Recipe recipe, Map<Integer, List<PartialOffer>> itemIdToPartialOffers, boolean useRemainingOffer) {
        return recipeHandler.getItemIdToMaxRecipesThatCanBeMade(recipe, itemIdToPartialOffers, useRemainingOffer);
    }
    /**
     * @return the selected flip calculation. Legacy when the config isn't available (it always is in the client).
     */
    public FlipAlgorithm getFlipAlgorithm() {
        return config == null || config.flipAlgorithm() == null ? FlipAlgorithm.LEGACY : config.flipAlgorithm();
    }

    /**
     * @return from when the hybrid calculation uses fifo_v2, or null if it hasn't been set yet
     */
    public Instant getHybridCutover() {
        long at = config == null ? 0 : config.hybridCutoverAt();
        return at <= 0 ? null : Instant.ofEpochMilli(at);
    }

    /**
     * The hybrid cutover is the first time this version runs (unless the site already has one, see the sync engine).
     */
    private void ensureHybridCutover() {
        if (config.hybridCutoverAt() <= 0) {
            configManager.setConfiguration(CONFIG_GROUP, "hybridCutoverAt", System.currentTimeMillis());
        }
    }

    /**
     * Flip numbers of an item over an interval with the selected flip calculation. The calculation runs over the
     * item's whole history (adjusted for recipe flips) as fifo_v2 needs the earlier buys.
     */
    public ItemFlipStats computeFlipStats(FlippingItem item, Instant startOfInterval) {
        return computeFlipStats(item, TimeRange.from(startOfInterval));
    }

    public ItemFlipStats computeFlipStats(FlippingItem item, TimeRange range) {
        Map<String, PartialOffer> offerIdToPartialOffer = getOfferIdToPartialOffer(item.getItemId());
        List<OfferEvent> history = FlippingItem.getPartialOfferAdjustedView(item.getHistory().getCompressedOfferEvents(), offerIdToPartialOffer);
        return ItemFlipStats.compute(getFlipAlgorithm(), getHybridCutover(), history, range);
    }

    public Map<String, PartialOffer> getOfferIdToPartialOffer(int itemId) {
        return recipeHandler.getOfferIdToPartialOffer(viewRecipeFlipGroupsForCurrentView(), itemId);
    }
    public void addRecipeFlip(RecipeFlip recipeFlip, Recipe recipe) {
        AccountData account = dataHandler.getAccountData(accountCurrentlyViewed);
        recipeHandler.addRecipeFlip(account.getRecipeFlipGroups(), recipeFlip, recipe);
        updateSinceLastRecipeFlipGroupAccountWideBuild = true;
    }

    /**
     * Adds the dummy item that was favorited to the trades list. Dummy items are created for display purposes
     * when items are searched for/highlighted but they don't actually exist in history. However, if a user then
     * favorites it, we need to add it to the history.
     */
    public void addFavoritedItem(FlippingItem flippingItem) {
        if (accountCurrentlyViewed.equals(FlippingPlugin.ACCOUNT_WIDE)) {
            for (String accountName : dataHandler.getCurrentAccounts()) {
                addFavoritedItem(flippingItem, accountName);
            }
        }
        else {
            addFavoritedItem(flippingItem, accountCurrentlyViewed);
        }
    }

    private void addFavoritedItem(FlippingItem flippingItem, String accountName) {
        List<FlippingItem> items = dataHandler.getAccountData(accountName).getTrades();
        Optional<FlippingItem> existingItem = items.stream().filter(item -> item.getItemId() == flippingItem.getItemId()).findFirst();
        if (existingItem.isPresent()) {
            existingItem.get().setFavorite(true);
        }
        else {
            flippingItem.setFlippedBy(accountName);
            items.add(0, flippingItem);
            markAccountTradesAsHavingChanged(accountName);
            updateSinceLastItemAccountWideBuild = true;
        }
    }

    public void toggleEnhancedSlots(boolean shouldEnhance) {
        dataHandler.getAccountWideData().setEnhancedSlots(shouldEnhance);
        dataHandler.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
        if (shouldEnhance) {
            slotStateDrawer.refreshSlotVisuals();
        }
        else {
            getClientThread().invokeLater(() -> slotStateDrawer.resetAllSlots());
        }
    }

    /** The profile options (accountwide.json) of the loaded history folder, or null before it is loaded. */
    public ProfileOptions getProfileOptions() {
        DataHandler data = dataHandler;
        return data == null ? null : data.profileOptions();
    }

    /** A history folder's profile options were loaded (startup or a switch): 2.0's recipes read theirs. Client thread. */
    void onProfileOptionsLoaded(ProfileOptions options) {
        if (recipeService != null) {
            recipeService.load(options);
        }
        if (liveLoop != null) {
            //the live loop's offer setup options (hotkeys, chips) are the profile's
            liveLoop.setOptions(options);
        }
    }

    public boolean shouldEnhanceSlots() {
        AccountWideData accountWideData = dataHandler.viewAccountWideData();
        return accountWideData != null && accountWideData.isEnhancedSlots();
    }

    /** The starred items listed under a GE search code (the 2.0 sidebar's stars); a seam for tests. */
    java.util.function.Function<String, Set<Integer>> starsByCode =
            code -> sidebarV2 == null ? Collections.emptySet() : sidebarV2.starredWithCode(code);

    @Subscribe
    public void onGrandExchangeSearched(GrandExchangeSearched event) {
        final String input = client.getVarcStrValue(VarClientID.MESLAYERINPUT);
        //accounts the plugin does not track (ironmen, seasonal worlds) have no logged in account, so the regular GE
        //search runs there; elsewhere the stars (every account) typed by their code are listed
        if (input == null || currentlyLoggedInAccount == null) {
            return;
        }
        Set<Integer> ids = starsByCode.apply(input);

        if (ids.isEmpty()) {
            return;
        }

        client.setGeSearchResultIndex(0);
        client.setGeSearchResultCount(ids.size());
        client.setGeSearchResultIds(Shorts.toArray(ids));
        event.consume();
    }
    @Subscribe
    public void onConfigChanged(ConfigChanged event) {
        if (!event.getGroup().equals(CONFIG_GROUP)) {
            return;
        }

        handleSlotTimersConfigChange(event);
        handleSlotBordersConfigChange(event);
        if (osrsCloud != null) {
            osrsCloud.onConfigChanged(event);
        }
        liveLoop.onConfigChanged();
        //the classic sidebar is a view only: 2.0 keeps recording every account either way (1.x never writes a file)
        if ("classicSidebar".equals(event.getKey()) && navButton != null) {
            SwingUtilities.invokeLater(() -> {
                clientToolbar.removeNavigation(navButton);
                navButton = buildNavButton();
                clientToolbar.addNavigation(navButton);
            });
        }

        //storage keys (the 2.0 sidebar writes its view state on every click) and anything while the classic panels
        //are hidden don't rebuild them; turning the classic sidebar on rebuilds them once
        if (rebuildsClassicPanels(event.getKey(), classicUiActive(), visibleConfigKeys())) {
            if ("classicSidebar".equals(event.getKey())) {
                updateSinceLastItemAccountWideBuild = true;
                updateSinceLastRecipeFlipGroupAccountWideBuild = true;
            }
            rebuildClassicPanelsLater();
        }
    }

    /**
     * Whether a change of this setting rebuilds the classic panels: only while they are shown, and only for settings
     * of the config panel (plus the hybrid cutover, which changes their numbers). Hidden and undeclared keys are
     * storage.
     *
     * @param visibleKeys the keys shown in the config panel, or null when they aren't known (then every key but the
     *                    known storage ones counts)
     */
    static boolean rebuildsClassicPanels(String key, boolean classicActive, Set<String> visibleKeys) {
        if (!classicActive || key == null) {
            return false;
        }
        if (HYBRID_CUTOVER_KEY.equals(key)) {
            return true;
        }
        return visibleKeys != null ? visibleKeys.contains(key) : !UNDECLARED_STORAGE_KEYS.contains(key);
    }

    private Set<String> visibleConfigKeys() {
        Set<String> keys = visibleConfigKeys;
        if (keys == null && configManager != null && config != null) {
            try {
                Set<String> visible = new HashSet<>();
                for (ConfigItemDescriptor item : configManager.getConfigDescriptor(config).getItems()) {
                    if (!item.getItem().hidden()) {
                        visible.add(item.key());
                    }
                }
                keys = Collections.unmodifiableSet(visible);
                visibleConfigKeys = keys;
            } catch (RuntimeException e) {
                log.warn("couldn't list the settings; treating every key but the storage ones as a setting", e);
            }
        }
        return keys;
    }

    private void handleSlotTimersConfigChange(ConfigChanged event) {
        if (!event.getKey().equals("slotTimersEnabled")) {
            return;
        }

        if (config.slotTimersEnabled()) {
            //logged out: the next login starts them. Running already: one task is enough
            ScheduledFuture running = slotTimersTask;
            if (currentlyLoggedInAccount != null && (running == null || running.isCancelled())) {
                slotTimersTask = startSlotTimers();
            }
            return;
        }

        ScheduledFuture running = slotTimersTask;
        slotTimersTask = null;
        if (running != null) {
            running.cancel(true);
        }
        String account = currentlyLoggedInAccount;
        AccountData accountData = account == null ? null : dataHandler.viewAccountData(account);
        if (accountData != null && accountData.getSlotTimers() != null) {
            accountData.getSlotTimers().forEach(SlotActivityTimer::resetToDefault);
        }
    }

    private void handleSlotBordersConfigChange(ConfigChanged event) {
        if (!event.getKey().equals("slotBordersEnabled")) {
            return;
        }

        //redraws every slot, reverting to the default border sprites when the toggle
        //is off and reapplying the state colors when it is on
        slotStateDrawer.refreshSlotVisuals();
    }
}
