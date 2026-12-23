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
import com.flippingutilities.jobs.SlotSenderJob;
import com.flippingutilities.v2.ingame.LiveLoop;
import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.ui.widgets.OfferGraphChartOverlay;
import com.flippingutilities.utilities.*;
import com.flippingutilities.jobs.WikiDataFetcherJob;
import com.google.common.primitives.Shorts;
import com.google.gson.Gson;
import com.google.inject.Provides;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.*;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.RuneLiteProperties;
import net.runelite.client.config.ConfigManager;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.selfcheck.SelfCheckMode;
import com.flippingutilities.v2.selfcheck.SelfCheckReporter;
import com.flippingutilities.v2.selfcheck.SelfCheckState;
import com.flippingutilities.v2.selfcheck.StorageCounters;
import com.flippingutilities.v2.settings.BuildInfo;
import com.flippingutilities.v2.settings.ConfigMigration;
import com.flippingutilities.v2.settings.OsrsCloudHosts;
import com.flippingutilities.osrscloud.OsrsCloudSession;
import com.flippingutilities.osrscloud.SessionFile;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.events.OverlayMenuClicked;
import net.runelite.client.game.ItemManager;
import net.runelite.client.plugins.Plugin;
import net.runelite.client.plugins.PluginDescriptor;
import net.runelite.client.ui.ClientToolbar;
import net.runelite.client.ui.NavigationButton;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayMenuEntry;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;
import net.runelite.client.util.ImageUtil;
import net.runelite.client.util.LinkBrowser;
import net.runelite.client.util.Filepath;
import com.flippingutilities.v2.recipes.RecipeCatalogService;
import com.flippingutilities.v2.recipes.RecipeService;
import com.flippingutilities.v2.settings.ProfileOptions;
import com.flippingutilities.v2.ui.model.CloudSource;
import okhttp3.*;

import javax.inject.Inject;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.io.IOException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;


@Slf4j
@PluginDescriptor(
        name = "Flipping Utilities",
        internalName = "flipping-utilities",
        legacyDataDirectory = "flipping",
        description = "Provides utilities for GE flipping"
)
public class FlippingPlugin extends Plugin {
    public static final String CONFIG_GROUP = "flipping";

    /**
     * How often another client's save of the profile options (accountwide.json) is looked for, and a save of ours that
     * failed is tried again.
     */
    static final long OPTIONS_POLL_S = 2;
    /** How long a start waits for the previous session's stop (2.0's last writes, bounded at two minutes) before starting anyway. */
    static final long PREVIOUS_STOP_WAIT_MS = 2 * 60_000 + 30_000;

    @Inject
    @Getter
    private Client client;
    @Inject
    @Getter
    private ClientThread clientThread;
    @Inject
    @Getter
    private ScheduledExecutorService executor;
    /** The plugin's own thread for file work (the profile options, the recipe catalog); see {@link PluginIo}. */
    private volatile PluginIo io;
    /** The previous session's stop (2.0 and the profile options); a start loads nothing before it is done. */
    private volatile CompletableFuture<Void> previousStop = CompletableFuture.completedFuture(null);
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

    /** The 2.0 sidebar (W5). */
    private SidebarV2 sidebarV2;
    /** 2.0's ledger, the upgrade of the 1.x files, and the GE recorder (W3). */
    private V2Integration v2;
    /** osrs.cloud and the Discord bot's login, for the sidebar. */
    private CloudAccount cloudAccount;

    //this flag is to know that when we see the login screen an account has actually logged out and its not just that the
    //client has started.
    private boolean previouslyLoggedIn;
    /** The game is past its loading and the jobs run: logins are handled from here on. Client thread. */
    private boolean started;
    /**
     * The logged-in account is an ironman: not tracked, and remembered until the next logout so the login handling (and
     * its wiki price fetch) doesn't run again on every loading screen. Client thread.
     */
    private boolean ironmanLoggedIn;
    /** The account logged in on a seasonal world, where nothing is tracked. Client thread. */
    private boolean onSeasonalWorld;
    /**
     * Bumped whenever the session ends (shutDown) or starts: work finishing on another thread drops its result when the
     * session it started in is over.
     */
    private volatile int session;

    //the display name of the currently logged in user. This is the only account that can actually receive offers
    //as this is the only account currently logged in.
    @Getter
    private volatile String currentlyLoggedInAccount;

    private WikiDataFetcherJob wikiDataFetcherJob;
    private SlotSenderJob slotStateSenderJob;

    private GameUiChangesHandler gameUiChangesHandler;
    @Getter
    private ApiAuthHandler apiAuthHandler;
    @Getter
    private ApiRequestHandler apiRequestHandler;
    @Getter
    private OsrsCloudSession osrsCloud;

    @Getter
    private volatile WikiRequestWrapper lastWikiRequestWrapper;

    @Inject
    public Gson gson;
    @Inject
    private EventBus eventBus;

    /**
     * Hardcore worlds have their own economy, so their trades are kept in a separate history folder
     * (HARDCORE_DATA_FOLDER inside the plugin directory): whether that one is open (or being opened). Client thread.
     */
    private volatile boolean hardcoreFolder;
    private FolderOpener folders;
    /** The open folder's options (accountwide.json), or null before the first one is read. */
    @Getter
    private volatile ProfileOptions profileOptions;
    //once per session (from the plugin turning on to it turning off)
    private boolean pollsOptions;
    private boolean checkedJwt;
    static final String HARDCORE_DATA_FOLDER = "hc";
    /** The wiki market whose prices apply to the world the player is on (or was last on). */
    @Getter
    private volatile WikiDataSource currentWikiDataSource = WikiDataSource.REGULAR;
    /** 2.0's recipes: the catalog in use and the custom recipes (saved in the profile options). */
    @Getter
    private RecipeService recipeService;
    /** The recipe catalog in use: compiled-in, or a newer one downloaded from GitHub (Flipping-Utilities/osrs-datasets). */
    @Getter
    private RecipeCatalogService recipeCatalogService;
    @Getter
    private SlotStateDrawer slotStateDrawer;
    @Inject
    private OfferGraphChartOverlay offerGraphChartOverlay;
    /** Invariant counts and timings for the anonymous self-check report (W10); recorded whether or not it's on. */
    @Getter
    private final SelfCheckMetrics selfCheckMetrics = new SelfCheckMetrics();
    /** Sends the self-check report when the osrs.cloud page allows it (on by default only in beta builds). */
    @Getter
    private SelfCheckReporter selfCheckReporter;

    @Override
    protected void startUp() throws IOException {
        //RuneLite keeps this instance across disable/enable: nothing of the previous session may linger (a stale
        //logged-in account would skip the login handling, and 2.0 would record nothing)
        resetSessionState();
        //first, so nothing reads a removed or renamed setting
        Safely.run("migrating settings", this::migrateConfig);
        io = new PluginIo();

        currentWikiDataSource = WikiDataSource.REGULAR;
        ClockTime.setTwelveHour(config.twelveHourFormat());
        //the catalog is parsed on the io thread, before 2.0 starts (openFolder)
        recipeCatalogService = new RecipeCatalogService(gson, httpClient, getPluginDirectory(),
            System::currentTimeMillis, RecipeCatalogService.DEFAULT_URL);
        recipeService = new RecipeService(recipeCatalogService.current(), gson);
        recipeCatalogService.addListener(recipeService::setCatalog);
        PluginIo files = io;
        folders = new FolderOpener(read -> files.submit("opening the trade history", read), clientThread::invokeLater,
            directory -> readOptions(directory, files), recipeCatalogService::load);

        selfCheckReporter = new SelfCheckReporter(new SelfCheckHost(), httpClient, executor, selfCheckMetrics,
            () -> v2 != null && v2.runtime() != null ? v2.runtime().storageCounters() : StorageCounters.NONE.snapshot(),
            SelfCheckState.load(getPluginDirectory()), BuildInfo.get(), System::currentTimeMillis);
        gameUiChangesHandler = new GameUiChangesHandler(this, eventBus);
        apiAuthHandler = new ApiAuthHandler(this);
        apiRequestHandler = new ApiRequestHandler(this);
        osrsCloud = new OsrsCloudSession(httpClient, gson, () -> OsrsCloudHosts.site(config.siteUrl()),
            this::currentGame, new SessionFile(gson, getPluginDirectory()));
        slotStateDrawer = new SlotStateDrawer(this, this.tooltipManager, client, timeseriesFetcher);
        eventBus.register(slotStateDrawer);
        slotStateDrawer.setOffers(liveLoop::slotRow);
        v2 = new V2Integration(this);
        cloudAccount = new CloudAccount(osrsCloud, new CloudSettings(), new FlopperLogin(), id -> sidebarV2.accountName(id),
            LinkBrowser::browse, System::currentTimeMillis);
        sidebarV2 = new SidebarV2(this, configManager, cloudAccount);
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

            //each step is guarded so a failure doesn't drop the rest of the task
            Safely.run("starting jobs", this::startJobs);
            started = true;
            //if the plugin is enabled while logged in on a hardcore world, its history is the one to open
            openFolder(client.getGameState() == GameState.LOGGED_IN && isOnHardcoreWorld());
            Safely.run("starting the self-check report", selfCheckReporter::start);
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
        if (folders != null) {
            folders.cancel();
        }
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

        if (wikiDataFetcherJob != null) {
            wikiDataFetcherJob.stop();
            wikiDataFetcherJob = null;
        }
        if (slotStateSenderJob != null) {
            slotStateSenderJob.stop();
            slotStateSenderJob = null;
        }
        if (osrsCloud != null) {
            osrsCloud.shutdown();
        }
        //runelite runs shutDown on the edt: nothing below waits for the disk or for 2.0. The next startUp waits for
        //all of it (previousStop) before loading the files again
        CompletableFuture<Void> v2Stopped = CompletableFuture.completedFuture(null);
        if (v2 != null) {
            //2.0 saves its buffered fills on its own thread
            v2Stopped = v2.stopAsync(2 * 60_000);
        }
        previousStop = CompletableFuture.allOf(v2Stopped, saveOptionsAndCloseIo());
        if (navButton != null) {
            clientToolbar.removeNavigation(navButton);
            navButton = null;
        }
        if (sidebarV2 != null) {
            sidebarV2.shutDown();
        }
        resetSessionState();
    }

    /** The options' last save goes behind the saves already queued; the io thread ends once they are written. */
    private CompletableFuture<Void> saveOptionsAndCloseIo() {
        PluginIo closing = io;
        io = null;
        if (closing == null) {
            return CompletableFuture.completedFuture(null);
        }
        ProfileOptions options = profileOptions;
        closing.submit("saving the profile options", () -> save(options));
        return closing.close();
    }

    /** Io thread. */
    private static void save(ProfileOptions options) {
        if (options == null || !options.hasUnsavedChanges()) {
            return;
        }
        try {
            options.save();
        } catch (IOException | RuntimeException e) {
            log.warn("couldn't save the profile options; trying again at the next save", e);
        }
    }

    /**
     * Forgets everything about the current session: the logged-in account, the open folder. RuneLite keeps the plugin
     * instance across disable/enable, so without this a re-enable while logged in would skip handleLogin (and with it
     * 2.0's login and the live loop's).
     */
    void resetSessionState() {
        session++;
        previouslyLoggedIn = false;
        currentlyLoggedInAccount = null;
        started = false;
        ironmanLoggedIn = false;
        onSeasonalWorld = false;
        hardcoreFolder = false;
        profileOptions = null;
        pollsOptions = false;
        checkedJwt = false;
        lastWikiRequestWrapper = null;
    }

    private NavigationButton buildNavButton() {
        return NavigationButton.builder()
                .tooltip("Flipping Utilities")
                .icon(ImageUtil.loadImageResource(getClass(), "/graph_icon_green.png"))
                .priority(3)
                .panel(sidebarV2.panel())
                .build();
    }

    SidebarV2 sidebarV2() {
        return sidebarV2;
    }

    V2Integration v2() {
        return v2;
    }

    /** A history folder: the plugin directory, or its hardcore folder. */
    private Filepath folderOf(boolean hardcore) {
        try {
            Filepath directory = getPluginDirectory();
            return hardcore ? directory.joinSegment(HARDCORE_DATA_FOLDER) : directory;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    //called when the X button on the client is pressed
    @Subscribe(priority = 101)
    public void onClientShutdown(ClientShutdown clientShutdownEvent) {
        if (folders != null) {
            //2.0 doesn't start any more over a folder that is still being read
            folders.cancel();
        }
        if (v2 != null) {
            //2.0 saves buffered fills on its own thread; the client waits for it (bounded)
            clientShutdownEvent.waitFor(v2.stopAsync(com.flippingutilities.v2.runtime.V2Runtime.EXIT_TIMEOUT_MS));
        }
        PluginIo current = io;
        if (current != null && !current.isClosed()) {
            //behind the saves already queued on the io thread; the client waits for it (bounded)
            clientShutdownEvent.waitFor(current.submit("saving the profile options at exit", () -> save(profileOptions)));
        }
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
        if (event.getGameState() == GameState.LOGIN_SCREEN && v2 != null) {
            v2.onLoginScreen();
        }
    }

    /**
     * Hopping between a hardcore world and a regular one doesn't log the account out, but the two have
     * separate histories and markets. The client fires this when the hop starts, before the ge offers of
     * the new world come in, so the account is logged out of the old history here; those offers then wait
     * until handleLogin has opened the new world's history.
     */
    @Subscribe
    public void onWorldChanged(WorldChanged event) {
        if (currentlyLoggedInAccount == null) {
            //not logged in yet, handleLogin picks the history and market of the world logged into
            return;
        }
        if (client.getWorldType().contains(WorldType.SEASONAL) != onSeasonalWorld) {
            //a seasonal world has its own ge under the same account: the login handling runs again there (nothing is
            //tracked on it) and back
            Safely.run("logging out before a seasonal world hop", this::handleLogout);
            return;
        }
        if (isOnHardcoreWorld() != hardcoreFolder) {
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

    /**
     * Opens a history folder (regular or hardcore) in place of the one that is open. Nothing waits for it: a login and
     * its offers wait in the GE recorder until 2.0 runs over it (once the previous one let go: {@link
     * V2Integration#start}). The hardcore folder's accounts are upgraded the first time it is opened. Client thread.
     */
    private void openFolder(boolean hardcore) {
        log.info("opening the {} trade history", hardcore ? "hardcore" : "regular");
        Filepath folder = folderOf(hardcore);
        hardcoreFolder = hardcore;
        v2.stopAsync(com.flippingutilities.v2.runtime.V2Runtime.EXIT_TIMEOUT_MS * 3);
        v2.expectStart(folder);
        folders.open(folder, (directory, options) -> {
            Safely.run("using the profile options", () -> useOptions(options));
            Safely.run("starting 2.0", () -> v2.start(directory, currentGame()));
            Safely.run("feeding the live loop", liveLoop::reloadAll);
            recipeCatalogService.refresh(false);
        });
    }

    /** Io thread; the options save there too (refused once it is closed: they save inline then). */
    private ProfileOptions readOptions(Filepath directory, PluginIo io) {
        try {
            directory.createDirectories();
        } catch (IOException e) {
            log.warn("couldn't create {}", directory, e);
        }
        return ProfileOptions.load(directory, gson, save -> io.scheduler().execute(save));
    }

    /**
     * The open folder's options are in place: 2.0's recipes and the live loop read theirs. Null: they couldn't be read. Those
     * of the folder before it aren't used for this one; the poll tries again. Client thread.
     */
    private void useOptions(ProfileOptions options) {
        profileOptions = options;
        if (options != null) {
            Boolean enhanced = options.get(ProfileOptions.ENHANCED_SLOTS, Boolean.class);
            //each folder has its own: the hardcore one, opened first, mustn't stand in for the regular one
            if (!hardcoreFolder || Boolean.FALSE.equals(enhanced)) {
                Safely.run("splitting the old slot switch", () -> ConfigMigration.splitSlotSwitch(settings(), enhanced));
            }
        }
        recipeService.load(options);
        //the offer setup options (hotkeys, chips) are the profile's
        liveLoop.setOptions(options);
        if (!pollsOptions) {
            pollsOptions = true;
            io.scheduler().scheduleWithFixedDelay(Safely.safely("looking for changed profile options", this::pollOptions),
                OPTIONS_POLL_S, OPTIONS_POLL_S, TimeUnit.SECONDS);
        }
        if (options != null && !checkedJwt) {
            checkedJwt = true;
            Safely.run("checking the existing jwt", () -> apiAuthHandler.checkExistingJwt().thenRun(() -> {
                apiAuthHandler.checkApiSession();
                String name = currentlyLoggedInAccount;
                if (name != null) {
                    //logged in before the token was read
                    apiAuthHandler.checkRsn(name);
                }
            }));
        }
    }

    /** Another client's save of the options is taken in, and one of ours that failed tried again. Io thread. */
    private void pollOptions() {
        ProfileOptions options = profileOptions;
        if (options != null) {
            options.reloadIfChanged();
            save(options);
        } else {
            folders.retryOptions(this::useOptions);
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
            //the jobs start once the game is past its loading (and the previous session let go)
            if (!started) {
                return false;
            }
            previouslyLoggedIn = true;

            if (currentlyLoggedInAccount == null && !ironmanLoggedIn) {
                Safely.run("handling login for " + name, () -> handleLogin(name));
            }
            //stops scheduling this task
            return true;
        });
    }

    private void handleLogin(String displayName) {
        currentWikiDataSource = WikiDataSource.fromWorldType(client.getWorldType());
        if (client.getVarbitValue(VarbitID.IRONMAN) != 0) {
            //not tracked: remembered until logout, so loading screens don't run this again
            log.debug("account is an ironman, not tracking it");
            ironmanLoggedIn = true;
            return;
        }
        boolean hardcore = isOnHardcoreWorld();
        if (hardcore != hardcoreFolder) {
            openFolder(hardcore);
        }
        if (wikiDataFetcherJob != null) {
            wikiDataFetcherJob.onWorldSwitch(client.getWorldType());
        }

        log.debug("{} has just logged in!", displayName);
        onSeasonalWorld = client.getWorldType().contains(WorldType.SEASONAL);
        currentlyLoggedInAccount = displayName;
        v2.onLogin(accountIdOf(client.getAccountHash()), displayName);
        apiAuthHandler.checkRsn(displayName);
        slotStateSenderJob.onAccountLogin();
        liveLoop.onLogin();
    }

    /**
     * @return the unsigned decimal form of a RuneLite account hash, or null when it isn't known (-1)
     */
    public static String accountIdOf(long accountHash) {
        return accountHash == -1 ? null : Long.toUnsignedString(accountHash);
    }

    private void handleLogout() {
        log.debug("{} is logging out", currentlyLoggedInAccount);
        currentlyLoggedInAccount = null;
        v2.onLogout();
        liveLoop.onLogout();
    }

    /** "osrs-hc" while the hardcore history is open, "osrs" otherwise. */
    public String currentGame() {
        return hardcoreFolder ? "osrs-hc" : "osrs";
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
        //2.0's GE tracker records the offers and feeds the live surfaces
        if (v2 != null) {
            v2.onOfferChanged(offerChangedEvent);
        }
    }

    @Subscribe
    public void onGameTick(GameTick gameTick) {
        if (v2 != null) {
            v2.onGameTick();
        }
    }

    /** The logged-in account's GE tracker (slots, session), or null. Client thread. */
    public com.flippingutilities.v2.live.GeOfferTracker geTracker() {
        return v2 == null ? null : v2.recorder().tracker();
    }

    @Provides
    FlippingConfig provideConfig(ConfigManager configManager) {
        return configManager.getConfig(FlippingConfig.class);
    }

    private void startJobs() {
        wikiDataFetcherJob = new WikiDataFetcherJob(this, httpClient);
        wikiDataFetcherJob.subscribe(this::onWikiFetch);
        wikiDataFetcherJob.start();

        slotStateSenderJob = new SlotSenderJob(this, httpClient);
        slotStateSenderJob.subscribe(cloudAccount::botSent);
        slotStateSenderJob.start();
    }

    private void onWikiFetch(WikiRequestWrapper wikiRequestWrapper, Instant timeOfRequestCompletion) {
        lastWikiRequestWrapper = wikiRequestWrapper;
        slotStateDrawer.onWikiRequest(wikiRequestWrapper.getWikiRequest());
        liveLoop.onWikiLatest(wikiRequestWrapper.getWikiRequest().getData());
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

    /** The in-game GE history opened: what it lists goes to the sidebar's untracked trades screen. */
    void showGeHistory() {
        clientThread.invokeLater(() -> {
            Widget list = client.getWidget(InterfaceID.GeHistory.LIST);
            if (list != null && list.getDynamicChildren() != null && sidebarV2 != null) {
                sidebarV2.showGeHistory(currentlyLoggedInAccount, GeHistoryTabExtractor.entries(list.getDynamicChildren()));
            }
        });
    }

    /** Drops removed settings and carries renamed ones over (see ConfigMigration), once per profile. */
    private void migrateConfig() {
        ConfigMigration.Result result = ConfigMigration.migrate(settings());
        if (result.ran) {
            log.info("settings migrated to version {}: {}", ConfigMigration.CURRENT_VERSION, result);
        }
    }

    private ConfigMigration.Store settings() {
        return new ConfigMigration.Store() {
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
        };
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
            return hardcoreFolder ? "osrs-hc" : "osrs";
        }

        @Override
        public int accountCount() {
            com.flippingutilities.v2.runtime.V2Runtime r = v2 == null ? null : v2.runtime();
            return r == null ? 0 : r.statuses().size();
        }

        @Override
        public String runeliteVersion() {
            return RuneLiteProperties.getVersion();
        }
    }

    /** RuneLite's own settings page of this plugin, as "Configure" in the menu of one of its overlays opens it. */
    void openPluginSettings() {
        Overlay ours = new Overlay(this) {
            @Override
            public Dimension render(Graphics2D graphics) {
                return null;
            }
        };
        clientThread.invokeLater(() ->
            eventBus.post(new OverlayMenuClicked(new OverlayMenuEntry(MenuAction.RUNELITE_OVERLAY_CONFIG, "", ""), ours)));
    }

    /** The osrs.cloud page's switches, in the settings. */
    private class CloudSettings implements CloudAccount.Settings {
        private static final String TRADES_TURNED_OFF = "syncTradesTurnedOff";

        @Override
        public boolean tradesTurnedOff() {
            return !config.syncTrades() && "true".equals(configManager.getConfiguration(CONFIG_GROUP, TRADES_TURNED_OFF));
        }

        @Override
        public boolean get(CloudSource.Option option) {
            switch (option) {
                case SYNC_TRADES:
                    return config.syncTrades();
                case SHARE_OFFERS:
                    return config.shareLiveSlots();
                case CLOUD_PRICES:
                    return config.pricesFromOsrsCloud();
                default:
                    return config.selfCheckReport().enabled(BuildInfo.get());
            }
        }

        @Override
        public void set(CloudSource.Option option, boolean on) {
            switch (option) {
                case SYNC_TRADES:
                    configManager.setConfiguration(CONFIG_GROUP, "syncTrades", on);
                    //its default is off too: only this tells that the player chose it
                    if (on) {
                        configManager.unsetConfiguration(CONFIG_GROUP, TRADES_TURNED_OFF);
                    } else {
                        configManager.setConfiguration(CONFIG_GROUP, TRADES_TURNED_OFF, true);
                    }
                    break;
                case SHARE_OFFERS:
                    configManager.setConfiguration(CONFIG_GROUP, "shareLiveSlots", on);
                    break;
                case CLOUD_PRICES:
                    configManager.setConfiguration(CONFIG_GROUP, "pricesFromOsrsCloud", on);
                    break;
                default:
                    configManager.setConfiguration(CONFIG_GROUP, "selfCheckReport", on ? SelfCheckMode.ON : SelfCheckMode.OFF);
                    break;
            }
        }
    }

    /** The Flopper Discord bot's login, for the osrs.cloud page. */
    private class FlopperLogin implements CloudAccount.BotLogin {
        @Override
        public boolean signedIn() {
            return apiAuthHandler.isHasValidJWT();
        }

        @Override
        public boolean expired() {
            return apiAuthHandler.isExpired();
        }

        @Override
        public boolean troubled() {
            return apiAuthHandler.isTroubled();
        }

        @Override
        public boolean playing() {
            return currentlyLoggedInAccount != null;
        }

        @Override
        public CompletableFuture<?> signIn(String token) {
            return apiAuthHandler.loginWithToken(token);
        }

        @Override
        public void signOut() {
            apiAuthHandler.signOut();
        }

        @Override
        public void worked() {
            apiAuthHandler.worked();
        }
    }

    /** Someone may look at prices: an account is logged in, or the sidebar shows. */
    public boolean pricesWanted() {
        return currentlyLoggedInAccount != null || (sidebarV2 != null && sidebarV2.panel().isShowing());
    }

    /** The starred items listed under a GE search code (the 2.0 sidebar's stars); a seam for tests. */
    java.util.function.Function<String, Set<Integer>> starsByCode =
            code -> sidebarV2 == null ? Collections.emptySet() : sidebarV2.starredWithCode(code);

    @Subscribe
    public void onGrandExchangeSearched(GrandExchangeSearched event) {
        final String input = client.getVarcStrValue(VarClientID.MESLAYERINPUT);
        //accounts the plugin does not track (ironmen) have no logged in account, so the regular GE search runs there;
        //elsewhere the account's stars typed by their code are listed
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

        if (event.getKey().equals("twelveHourFormat")) {
            ClockTime.setTwelveHour(config.twelveHourFormat());
        }
        handleSlotBordersConfigChange(event);
        liveLoop.onConfigChanged();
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
