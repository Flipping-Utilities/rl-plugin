package com.flippingutilities.v2.runtime;

import com.flippingutilities.utilities.Safely;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.PeriodTotals;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPolicy;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.migration.OldStock;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.selfcheck.SelfCheckMetrics;
import com.flippingutilities.v2.storage.AccountLock;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Asides;
import com.flippingutilities.v2.ledger.StoredRecord;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.Set;
import com.flippingutilities.v2.storage.fills.InboxFactLog;
import com.flippingutilities.v2.storage.fills.OfferSeen;
import com.flippingutilities.v2.storage.fills.RecordedAs;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.Inbox;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.storage.NotInPlaceException;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.Replaced;
import com.flippingutilities.v2.storage.StoreOptions;
import com.flippingutilities.v2.storage.fills.SlotSnapshot;
import com.flippingutilities.v2.storage.v1.LeftOutTrades;
import com.flippingutilities.v2.storage.v1.V1Archive;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import com.flippingutilities.v2.storage.v1.V1LastOffers;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Files;
import com.flippingutilities.v2.storage.v1.V1Source;
import com.flippingutilities.v2.storage.v1.V1Sync;
import com.flippingutilities.v2.unresolved.Det;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * 2.0 running over one game root (the plugin folder, or its hardcore folder): the profile's journals, the ledger
 * engine on its own thread, one {@link AccountRuntime} per account, and the upgrade of every v1 file.
 * <p>
 * <b>Threads.</b> Every storage and engine call runs on the ledger thread ({@link LedgerEngine#submit}); conversions
 * and previews run on a separate migration thread (they only touch folders the engine doesn't know yet). Public
 * methods are safe from the client thread and the EDT: they copy their arguments and return at once.
 * <p>
 * <b>2.0 owns every account.</b> No 1.x layer writes a v1 file any more. A v1 file is frozen at its upgrade: what a
 * 1.x client (the Plugin Hub release, another profile client) saves into it is imported within 2 s, and 2.0 writes it
 * only on request ({@link #writeV1Copy}, the escape hatch for going back to 1.x).
 * <p>
 * <b>Several clients</b> on one profile (docs/v2/multi-client.md): one client, the <i>writer</i>, holds
 * {@code accounts/primary.lock} and writes every journal and derived state. Every client records the account logged
 * in there into that account's inbox (player lease); the writer journals inboxes within a second. The other clients
 * follow the journals read-only, so every sidebar is live. A choice made in any client makes that client the writer
 * first (the writer lets go when asked).
 * <p>
 * <b>Upgrade</b> (all v1 files, the logged-in account's first, in the background): a file whose account id is known
 * converts at once; others wait for that account's login (the journal is keyed by the account hash). Small histories
 * (under {@link MigrationPolicy#ORDERS} orders) are recalculated; larger ones are recalculated on a throwaway copy first
 * and upgrade in the recommended mode ({@link MigrationPolicy#defaultMode}). "Review…" ({@link #review}) shows the
 * choices again and {@link #rebuild}s the account, keeping what was recorded since. A conversion that fails opens an
 * empty journal (state failed, v1 link kept) so offers still record; Retry rebuilds it.
 * <p>
 * <b>No offer is dropped</b>: offers of an account this client hasn't opened (converting, rebuilt, followed before the
 * writer upgraded it, written by a newer build) wait on disk in {@code accounts/.pending/<hash>/} ({@link PreAccountStore})
 * and are recorded once when the account opens.
 */
@Slf4j
public final class V2Runtime implements AutoCloseable
{
	/** What the runtime needs from the plugin. */
	public interface Host
	{
		/** The client's injected Gson (plugins may not create their own). */
		Gson gson();

		/** "osrs" / "osrs-hc". */
		String game();

		Filepath gameRoot();

		/** The recipe catalog in use (the wizard keeps old recipe parts for Unresolved's recipe guesses), or null. */
		default com.flippingutilities.v2.recipes.RecipeCatalog recipeCatalog()
		{
			return null;
		}

		SelfCheckMetrics metrics();

		/**
		 * The characters RuneLite knows on this computer: name (as {@link V2Runtime#nameKey}) to account hashes. Asked for on any
		 * thread but the client's.
		 */
		default Map<String, Set<String>> characters()
		{
			return Collections.emptyMap();
		}
	}

	public static final long FLUSH_TICK_MS = 60_000;
	/**
	 * How often the writer journals inboxes and the other clients follow the journals (docs/v2/multi-client.md). Both
	 * check a file or two first and read only when something moved.
	 */
	public static final long FAST_TICK_MS = 500;
	/**
	 * Followers look at the account list and account states (confirmation, v1 link) at least this often, even when
	 * {@link #JOURNAL_SEQ} didn't move: a few stats.
	 */
	public static final long FOLLOW_FULL_MS = 10_000;
	/**
	 * Followers read every journal at least this often even when {@link #JOURNAL_SEQ} didn't move (the writer bumps it
	 * after every change, best effort): a folder listing and a few stats per account.
	 */
	public static final long FOLLOW_JOURNALS_MS = 60_000;
	/** How long a request to become the writer stays valid (the asking client waits {@link #PROMOTE_WAIT_MS}). */
	public static final long PRIMARY_REQUEST_TTL_MS = 15_000;
	/** How long a choice waits for this client to become the writer before it fails ("try again"). */
	public static final long PROMOTE_WAIT_MS = 10_000;
	/** How long the exit paths (client shutdown, JVM shutdown hook) wait for the final save. */
	public static final long EXIT_TIMEOUT_MS = 20_000;
	/** Byte 0 of this file in {@code accounts/}: the profile's writer. */
	static final String PRIMARY_LOCK = "primary.lock";
	/** A client that wants to write (a choice made there) asks the writer to let go: {@code <client id> <time>}. */
	static final String PRIMARY_REQUEST = "primary-request";
	/** Counter the writer bumps after it journals: followers read the journals when it moves. */
	static final String JOURNAL_SEQ = "journal.seq";
	/** Per client: the account logged in there ({@code <client id>.json}), for upgrades waiting for a login. */
	static final String CLIENTS_DIR = ".clients";
	/** A player waiting this long for the account's player lease shows a notice. */
	static final long PLAYER_WAIT_NOTICE_MS = 10_000;
	/**
	 * The writer is about to move an account's folder (rebuild, Restore): {@code <hash> <client id> <time>}. The
	 * other clients close that account at their next tick, so Windows lets the folder move (review N1, N2).
	 */
	static final String FOLDER_OP = "folder-op";
	/** A folder operation older than this is a leftover (its writer crashed). */
	static final long FOLDER_OP_TTL_MS = 60_000;
	/** How long the writer gives the other clients to close the account before it moves the folder. */
	static final long FOLDER_OP_WAIT_MS = 1_500;
	/** Tests: another wait. */
	volatile long folderOpWaitMs = FOLDER_OP_WAIT_MS;
	/** How often the writer lists the game root for v1 files a 1.x client created or renamed meanwhile. */
	static final long FILE_SCAN_MS = 60_000;
	public static final long SEAL_MS = 24 * 3600_000L;
	/** Sealing per tick (at least one month); what is left waits for the next tick. */
	static final long SEAL_BUDGET_NANOS = 50_000_000L;
	public static final long ENGINE_FLUSH_MS = 5 * 60_000;
	static final long CLEANUP_MS = 24 * 3600_000L;
	/** How long a client that closes waits for the background work to stop. */
	static final long CLEANUP_STOPS_MS = 1_000;
	static final String PREVIEW_DIR = ".preview";
	static final String MERGE_DIR = ".merge";
	/**
	 * Migration state of an account whose conversion failed, as the first WP1 builds wrote it. Now the state is
	 * {@code confirmed} (frozen) with {@link #UPGRADE_FAILED}: older betas stop writing a v1 file only when the state is
	 * {@code confirmed}, and a failed account's file is frozen too. An empty journal records its offers until Retry.
	 */
	public static final String MIGRATION_FAILED = "failed";
	/** {@code migration} key: the conversion failed (see {@link #MIGRATION_FAILED}). */
	public static final String UPGRADE_FAILED = "upgradeFailed";
	/** {@code migration} key: it failed only because its folder couldn't take its place, so the next start tries again. */
	static final String RETRY_AT_START = "retryAtStart";
	/** {@code v1} keys of the one-time notice "1.x used this file" (when a 1.x save was imported; when dismissed). */
	static final String ONE_X_SAVED = "oneXSavedAt";
	static final String ONE_X_NOTICE_DONE = "oneXNoticeDone";
	/** {@code migration} key: how many choices don't fit the history a rebuild made ({@link CarriedChoices}), until the user has seen it. */
	static final String CHOICES_LOST = "choicesLost";
	/** {@code migration} key: which choices those are. It stays when the user has seen it: the same ones aren't told again. */
	private static final String CHOICES_LOST_ARE = "choicesLostAre";
	/** {@code v1} key: when 2.0 last took the 1.x file away, once its compressed copy stood in. One that is there again was put back. */
	static final String V1_COMPRESSED = "compressedAt";
	/** {@code v1} key: when 2.0 last removed 1.x's {@code <name>.backup.json} ({@link ProfileCleanup}). */
	static final String V1_BACKUP_REMOVED = "backupRemovedAt";
	/** Status key of an account without a v1 file (2.0 only): statuses are keyed by v1 file name otherwise. */
	static final String NO_FILE = "#";
	/** Self-check names (W10): observe latency on the ledger thread, v1 baseline, conversion, upgrade outcome. */
	public static final String M_OBSERVE = "ledger.observe";
	public static final String M_BASELINE = "migration.baseline";
	public static final String M_CONVERT = "migration.convert";
	public static final String M_UPGRADED = "migration.upgraded";
	/** A live write (fills, account state) failed / the import of a 1.x save failed. */
	public static final String M_WRITE = "storage.write";
	public static final String M_CATCH_UP = "migration.catchUp";

	private final Host host;
	private final StoreOptions options;
	private final ScheduledExecutorService scheduler;
	private final ExecutorService migrationThread;
	private final ProfileStore profile;
	private final JournalLedgerStore store;
	private final LedgerEngine engine;
	/** Ledger thread only. */
	private final Map<String, AccountRuntime> accounts = Collections.synchronizedMap(new LinkedHashMap<>());
	/** Upgrade state per v1 file name (read by the UI from any thread). */
	private final Map<String, MigrationStatus> statuses = new ConcurrentHashMap<>();
	/** How often a client that doesn't write looks which 1.x files its writer hasn't upgraded yet. */
	private static final long FOLLOW_FILES_MS = 60_000;
	/**
	 * The 1.x files no account has yet, as a client that doesn't write sees them (the writer upgrades them): only shown. Kept
	 * apart from {@link #statuses}, which would make this client skip them once it writes.
	 */
	private volatile Map<String, MigrationStatus> unclaimed = Collections.emptyMap();
	private long lastUnclaimed;
	/**
	 * The live tracker's state of accounts not open here yet (their upgrade runs) or whose player had no lease when it
	 * stopped: given to the account's player when it starts ({@link #saveSession}). Ledger thread.
	 */
	private final Map<String, com.flippingutilities.v2.live.SessionState> unsavedSessions = new HashMap<>();
	/**
	 * Accounts converting or rebuilt now (written by the migration and ledger threads, read by the ledger thread): their
	 * offers wait in {@link #pre}.
	 */
	private final java.util.Set<String> converting = ConcurrentHashMap.newKeySet();
	/** The accounts {@link #countTheSitesWay} asked for in this session, and that weren't calculated yet. Ledger thread. */
	private final java.util.Set<String> siteWayAsked = new HashSet<>();
	/** Accounts whose folder a rebuild that runs has set aside, until one is opened again ({@link #heldAside}: one that couldn't). */
	private final java.util.Set<String> away = ConcurrentHashMap.newKeySet();
	/** Files whose account was told by RuneLite's list of characters, not by the file ({@link V1Files.Candidate#isByName}). */
	private final Set<String> byName = ConcurrentHashMap.newKeySet();
	/** Of those, the ones whose trades another account has already ({@link #whoHas}): the name says nothing then. */
	private final Set<String> othersAlready = ConcurrentHashMap.newKeySet();
	/** 1.x files that wait for a login under their name, and the account that has all of their trades ({@link #whoseHistory}). */
	private final Map<String, String> othersHistory = new ConcurrentHashMap<>();
	/** The accounts the player keeps on this computer. */
	private final LeftOut leftOut;
	/** Accounts whose history came from osrs.cloud alone: nothing of them is this computer's to send. */
	private final Set<String> pulledOnly = ConcurrentHashMap.newKeySet();
	/** Whose a name is, as the logins of this session said ({@link #nameKey}): they say more than RuneLite's list. */
	private final Map<String, String> namesSeen = new ConcurrentHashMap<>();
	private static final long CHARACTERS_MS = 10_000;
	private Map<String, Set<String>> characters = Collections.emptyMap();
	private long charactersAt;
	/** Files without an account id, waiting for a login: display name (lower case) → file. */
	private final Map<String, String> waiting = new ConcurrentHashMap<>();
	private final Map<String, Migrator.Baseline> baselines = new ConcurrentHashMap<>();
	/** Files queued for their upgrade; the logged-in account's goes first ({@link #nextUpgrade}). */
	private final java.util.LinkedHashSet<String> upgradeQueue = new java.util.LinkedHashSet<>();
	/** Upgrades of files whose account just logged in: before the queue. */
	private final java.util.concurrent.ConcurrentLinkedQueue<Runnable> upgradesFirst = new java.util.concurrent.ConcurrentLinkedQueue<>();
	/** The file {@link #upgrade} works on (migration thread), and the login one made way for ({@link #makeWay}). */
	private volatile String upgrading;
	private volatile String madeWayFor;
	/** Why an upgrade failed (shown with "Copy details"), by v1 file. */
	private final Map<String, String[]> failures = new ConcurrentHashMap<>();
	/** Files whose upgrade failed at the swap ({@link NotInPlaceException}). */
	private final Set<String> notInPlace = ConcurrentHashMap.newKeySet();
	/** 1.x files an account is taking over now: offered to no other, whatever finds them meanwhile. */
	private final java.util.Set<String> beingClaimed = ConcurrentHashMap.newKeySet();
	/** Files of a name one was taken over under, that hold none of its trades ({@link #savedAgain}), as they were then ({@link #attachKey}). */
	private final java.util.Set<String> somebodyElses = ConcurrentHashMap.newKeySet();
	/** Accounts whose unfinished upgrade couldn't be moved aside yet ({@link #setAsideUnfinished}). */
	private final java.util.Set<String> leftUnfinished = ConcurrentHashMap.newKeySet();
	/** Files attached to an open account this session (a copy 1.x saved under another name): not upgraded again. */
	private final java.util.Set<String> attached = ConcurrentHashMap.newKeySet();
	/** Files that a login said whose they are, but that couldn't be read then; with the account. */
	private final Map<String, String> broughtIn = new ConcurrentHashMap<>();
	/** Accounts with a file that couldn't be read when they logged in: one of those, or one taken in before that 1.x saved since. */
	private final java.util.Set<String> unread = ConcurrentHashMap.newKeySet();
	private final AtomicLong version = new AtomicLong();
	private final CompletableFuture<Void> ready = new CompletableFuture<>();
	private final List<Consumer<V2Runtime>> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
	private volatile String loggedIn;
	private volatile String loggedInName;
	private volatile long loggedInAt;
	private volatile boolean closed;
	private ScheduledFuture<?> tick;
	private ScheduledFuture<?> fastTick;
	private Thread exitHook;
	/** This client's id in the profile (pending snapshots, requests to become the writer, logins). */
	private final String clientId;
	/** Offers of accounts not open here, on disk until the account opens ({@code accounts/.pending}). Ledger thread. */
	private final PreAccountStore pre;
	/** {@code accounts/primary.lock}: byte 0 held = this client writes the profile. */
	private AccountLock primaryLock;
	/** This client is the profile's writer. Written on the ledger thread. */
	private volatile boolean primary;
	/** The writer is letting go (guarded by roleLock): no upgrade may start. */
	private boolean demoting;
	/** A fast tick is queued or running on the ledger thread (they never pile up). */
	private final java.util.concurrent.atomic.AtomicBoolean fastQueued = new java.util.concurrent.atomic.AtomicBoolean();
	/** Followers: the last {@link #JOURNAL_SEQ} seen and when every journal was last read. Ledger thread. */
	private String seenSeq;
	private long lastFullFollow;
	private long lastJournalFollow;
	private long seq;
	private long lastProfileSize = -1;
	private long lastClientsScan;
	private long lastV1Check;
	private long lastFileScan;
	/** Times this client became the writer / let it go (status, tests). */
	private final AtomicLong promotions = new AtomicLong();
	private final AtomicLong demotions = new AtomicLong();
	/** Accounts closed here while the writer moves their folder (value: the closed runtime). Ledger thread. */
	private final Map<String, AccountRuntime> suspended = Collections.synchronizedMap(new HashMap<>());
	/** What the user should know about each account's storage (ledger thread writes, any thread reads). */
	private final Map<String, Notice> notices = new ConcurrentHashMap<>();
	/** {@link #recentBuys(String)} by account hash. */
	private final Map<String, Map<Integer, List<com.flippingutilities.v2.live.BuyWindow.Buy>>> recentBuys = new ConcurrentHashMap<>();
	private final OlderPrices olderPrices;
	final BuyWaits buyWaits;

	/** Something about an account's storage the sidebar shows until it clears (review B1, M2/M3, M5). */
	@lombok.Value
	public static class Notice
	{
		public enum Kind
		{
			/**
			 * The account logged in here still has its player lease in another client (it logs out or closes): trades
			 * made here wait (on disk too) and are recorded as soon as it lets go.
			 */
			FOLLOWER,
			/** Writes failed: kept in memory (and on disk when it can) and retried until they go through. */
			WRITE_FAILING,
			/** 1.x removed trades from the v1 file: held until the user applies or keeps them. */
			DELETIONS_PENDING,
			/**
			 * A newer version of the plugin wrote this account (another RuneLite client on the profile runs it): this
			 * build only shows it. Its offers wait in {@code accounts/.pending} for the newer version.
			 */
			NEWER_VERSION,
			/**
			 * Once: a 1.x client saved the account's v1 file and 2.0 imported it. "Write 2.0's trades into it?" (the
			 * escape hatch), or dismiss.
			 */
			ONE_X_SAVED,
			/** A 1.x client that was open when the 1.x file was restored saved its shorter copy over it. */
			ONE_X_FILE_SHRANK,
			/** Until it is dismissed: {@code count} of the user's choices don't fit the history a rebuild made. */
			CHOICES_LOST,
			/** Until it is dismissed: a review or a rebuild the player asked for couldn't be done. {@code detail} says why. */
			NOT_CALCULATED,
			/** The account {@code detail} has the history 1.x saved under this one's name: it took that file over. */
			HISTORY_ELSEWHERE
		}

		String accountHash;
		String displayName;
		Kind kind;
		/** FOLLOWER: offers waiting; WRITE_FAILING: failures in a row; DELETIONS_PENDING: trades. */
		long count;
		/** WRITE_FAILING: the last error; DELETIONS_PENDING and the 1.x ones: the file name. */
		String detail;
	}
	private long lastSeal;
	private long lastEngineFlush;
	private volatile long lastCleanup;
	private final ProfileCleanup cleanup;
	/** A cleanup waits on the migration thread (several upgrades in a row need one). */
	private final java.util.concurrent.atomic.AtomicBoolean cleanupQueued = new java.util.concurrent.atomic.AtomicBoolean();

	public V2Runtime(Host host, ScheduledExecutorService scheduler, StoreOptions options) throws IOException
	{
		this.host = host;
		this.options = options;
		this.scheduler = scheduler;
		this.profile = new ProfileStore(host.gameRoot(), options);
		this.profile.setCharacterIds(this::characterNamed);
		this.leftOut = new LeftOut(profile);
		this.store = new JournalLedgerStore(profile);
		// no prices on purpose: a PRODUCED lot in MARKET mode values itself at the price at its order time, so live prices
		// would make replayed (and locked) results depend on when they were computed; W4 reads them itself
		this.engine = new LedgerEngine(store, LedgerEngine.Options.builder().clock(options::now).build());
		// offers that waited while sync v2 settled their account in slices are recorded now
		this.engine.onSettled(this::recordHeld);
		this.olderPrices = new OlderPrices(engine::snapshot, (account, item) -> engine.itemHistory(account, item)
			.thenApply(h -> com.flippingutilities.v2.ledger.LastPrices.of(account, item, h)));
		this.store.onJournaled(this::journaled);
		this.store.setAway(this::folderAway);
		this.store.setFoldersMade();
		this.buyWaits = new BuyWaits(scheduler, this::changed);
		this.migrationThread = Executors.newSingleThreadExecutor(r ->
		{
			Thread t = new Thread(r, "flipping-migration");
			t.setDaemon(true);
			t.setPriority(Thread.MIN_PRIORITY);
			return t;
		});
		this.clientId = Long.toString(System.currentTimeMillis(), 36) + "-"
			+ Integer.toString(java.util.concurrent.ThreadLocalRandom.current().nextInt(1 << 30), 36);
		this.pre = new PreAccountStore(profile.accountsDir(), clientId, options);
		this.cleanup = new ProfileCleanup(profile, new CleanupOwner());
		engine.setWriteGate(this::acquirePrimary);
		engine.addListener(s ->
		{
			if (primary)
			{
				// written at the next fast tick: one write (~4 ms on Windows) per tick instead of one per engine
				// command, each on the ledger thread right after a trade was journaled (perf follow-up 2)
				seqDirty = true;
			}
			publishWaits();
			changed();
		});
	}

	// ================================================================== lifecycle

	/**
	 * Opens every account (the writer freezes their v1 files and imports what 1.x saved meanwhile), then queues the
	 * upgrade of the other v1 files. Returns at once.
	 */
	public CompletableFuture<Void> start()
	{
		engine.submit(() ->
		{
			long t0 = System.nanoTime();
			primaryLock = AccountLock.acquire(profile.accountsDir(), PRIMARY_LOCK);
			synchronized (roleLock)
			{
				primary = primaryLock.tryLease(this);
			}
			engine.setReadOnly(!primary);
			log.info(primary ? "2.0 writes this profile's history from this client"
				: "another RuneLite client writes this profile's history; following it");
			if (primary)
			{
				// an interrupted folder swap is put back first (recheck N3); only the writer may: in another client it
				// could be the writer's own swap in progress
				com.flippingutilities.v2.storage.Dirs.recoverLeftovers(profile.accountsDir(), null);
				recoverAside();
				// accounts a client brought back, and died before the rest of their files were back too
				profile.accounts().forEach(this::finishReturn);
			}
			for (String hash : profile.accounts())
			{
				if (heldAside.containsKey(hash))
				{
					continue; // what is there isn't its history
				}
				if (Migrator.unfinished(profile, hash))
				{
					if (primary)
					{
						setAsideUnfinished(hash);
					}
					// another client is upgrading it: followed once that's done
					continue; // its v1 file is upgraded again (scanFiles)
				}
				AccountRuntime a;
				try
				{
					a = LockedReads.retry(() -> open(hash));
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("couldn't open account {}: its journal stays as it is", hash, e);
					failedOpens.incrementAndGet();
					continue;
				}
				accounts.put(hash, a);
				if (primary)
				{
					LockedReads.retry(a::takeWriterLease);
					settleGivenBack(a);
					freeze(a);
					catchUpBeforeOpen(a);
				}
				else
				{
					a.store.setFollowing(true);
				}
				// where following starts, before the engine reads the journal (lines after it are followed once more)
				LockedReads.retry(a.store::poll);
				notice(a);
			}
			LockedReads.retry(() -> engine.open().join());
			for (AccountRuntime a : accounts.values())
			{
				if (primary)
				{
					a.attach(engine);
				}
				publishUpgraded(a);
			}
			host.metrics().timing(SelfCheckMetrics.LEDGER_LOAD, (System.nanoTime() - t0) / 1_000_000);
			lastProfileSize = profileJournalSize();
			if (primary)
			{
				nameAccounts();
				consumeInboxes();
				catchUpUnsettled();
				scanFiles();
				bumpSeq();
				retryNotInPlace();
				cleanUpLater();
			}
			else
			{
				seenSeq = readSeq();
				lastFullFollow = lastJournalFollow = System.currentTimeMillis();
				listUnclaimed();
			}
			return null;
		}).whenComplete((v, e) ->
		{
			if (e != null)
			{
				log.warn("2.0 couldn't start", e);
				ready.completeExceptionally(e);
			}
			else
			{
				ready.complete(null);
			}
			changed();
		});
		tick = scheduler.scheduleWithFixedDelay(this::tick, FLUSH_TICK_MS, FLUSH_TICK_MS, TimeUnit.MILLISECONDS);
		fastTick = scheduler.scheduleWithFixedDelay(this::fastTick, FAST_TICK_MS, FAST_TICK_MS, TimeUnit.MILLISECONDS);
		return ready;
	}

	/**
	 * Fallback for an exit that skips the plugin's shutdown (the client process told to stop): a JVM shutdown hook
	 * that saves fills, bounded by {@link #EXIT_TIMEOUT_MS}. Removed by {@link #close}.
	 */
	public void installExitHook()
	{
		Thread t = new Thread(() -> close(EXIT_TIMEOUT_MS), "flipping-v2-exit");
		try
		{
			Runtime.getRuntime().addShutdownHook(t);
			exitHook = t;
		}
		catch (IllegalStateException | SecurityException e)
		{
			log.debug("no exit hook for 2.0", e);
		}
	}

	/** What a failed upgrade left in the account's folder is never adopted (recheck N3). Writer only. */
	private void setAsideUnfinished(String hash)
	{
		try
		{
			Migrator.setAside(profile, hash, "failed");
			leftUnfinished.remove(hash);
		}
		catch (IOException | RuntimeException e)
		{
			leftUnfinished.add(hash); // its 1.x file counts as taken until then
			log.warn("account {}: an unfinished upgrade's journal stays (another client may be upgrading it)", hash, e);
		}
	}

	/**
	 * The v1 file is frozen (writer, when it opens an account): an account an older 2.0 build upgraded without a
	 * confirmation gets the {@code confirmed} state, which those builds read as "stop dual-writing", so they stop too
	 * when they run on the same profile. The user's "Looks right" is recorded apart ({@link V1Sync#isConfirmedByUser}).
	 */
	private void freeze(AccountRuntime a)
	{
		if (!a.store.holdsLease() || a.store.isReadOnly() || !a.v1.isLinked())
		{
			return;
		}
		try
		{
			if (a.failed())
			{
				// frozen too (an older beta writing as the writer would dual-write it otherwise); still failed
				a.store.state().section("migration").addProperty(UPGRADE_FAILED, true);
			}
			if (a.v1.freeze())
			{
				log.info("account {}: its 1.x file {} is frozen; 2.0 writes it only on request", a.hash, a.v1.fileName());
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't record that its 1.x file is frozen (tried again at the next start)", a.hash, e);
		}
	}

	/** Imports what 1.x saved into the v1 files since they were last read. Writer. */
	private void catchUpUnsettled()
	{
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			if (a.store.holdsLease() && !a.store.isReadOnly() && a.fileAtLogin != null)
			{
				if (leftWaits(a, a.fileAtLogin) && !leftMayBeRecorded(a))
				{
					askThenFold();
					continue;
				}
				String file = a.fileAtLogin;
				a.fileAtLogin = null;
				waiting.values().removeIf(file::equals);
				pendingChoices.remove(file);
				baselines.remove(file);
				MigrationStatus s = statuses.get(file);
				attachAgain(file, a, s == null ? a.displayName() : s.getDisplayName());
				if (a.player != null)
				{
					tryLeasePlayer(a);
				}
			}
			boolean writes = a.store.holdsLease() && !a.store.isReadOnly();
			if (writes)
			{
				a.v1.lookAgain();
			}
			if (writes && !a.v1Settled())
			{
				if (leftWaits(a) && !leftMayBeRecorded(a))
				{
					askThenFold(); // that comes first: the import goes on when it is done
					continue;
				}
				catchUp(a);
				notice(a);
				bumpSeq(); // a player waiting for the import sees it now
			}
		}
	}

	/** The other PCs' lines are here: what waited for them, imports of 1.x saves and what closed clients left, in that order. */
	private void foldPulled()
	{
		if (!primary || closed)
		{
			return;
		}
		pulledToFold = true;
		try
		{
			catchUpUnsettled();
			foldOthersNow();
		}
		finally
		{
			pulledToFold = false;
		}
	}

	private boolean pulledToFold;

	/** What another client left before 1.x saved the file that waits here goes into the journal in front of it. */
	private boolean leftWaits(AccountRuntime a)
	{
		return leftWaits(a, a.v1.fileName());
	}

	private boolean leftWaits(AccountRuntime a, String file)
	{
		if (a.player != null && a.player.leased || a.player == null && !a.store.playerFree())
		{
			return false; // the client that plays the account records it
		}
		try
		{
			return a.leftBefore1xSaved(clientId, file);
		}
		catch (IOException e)
		{
			return false;
		}
	}

	/** The other PCs' lines were asked for since, as for any offer that waited. Else that is done first. */
	private boolean leftMayBeRecorded(AccountRuntime a)
	{
		return mayFold(a.hash) && (otherPcs == null || a.player != null || pulledToFold);
	}

	private void recordLeft(AccountRuntime a, String v1File) throws IOException
	{
		AccountRuntime.Player p = a.player;
		if (p == null)
		{
			p = a.play(clientId, options.now());
			p.foldOnly = true;
		}
		try
		{
			p.recordLeft(v1File, () -> consumeInbox(a), null);
		}
		finally
		{
			if (p.foldOnly)
			{
				a.player = null;
			}
		}
	}

	/** {@link #catchUpLogged}, after what 2.0 recorded and hasn't journaled yet: 1.x can have gone on with those orders. */
	private void catchUp(AccountRuntime a)
	{
		if (!a.v1Settled())
		{
			recordBefore(a, a.v1.fileName());
		}
		catchUpLogged(a);
	}

	/** What 2.0 saw of the account before 1.x saved this file goes in front of its import. */
	private void recordBefore(AccountRuntime a, String file)
	{
		try
		{
			a.flushBuffered();
			if (leftWaits(a, file))
			{
				recordLeft(a, file);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: buffered fills couldn't be journaled before the import of 1.x's changes", a.hash, e);
		}
		consumeInbox(a);
	}

	/** Before the engine reads the journal, so it reads the import with it; later when 2.0's own facts have to go first. */
	private void catchUpBeforeOpen(AccountRuntime a)
	{
		if (a.v1Settled() || !a.factsWait() && !leftWaits(a))
		{
			catchUpLogged(a);
		}
	}

	/**
	 * A catch-up that fails (an unreadable v1 file) doesn't keep the account from recording live trades: the journal
	 * still takes them, the failure is logged and counted, and the file as it was then counts as read (a player waits
	 * for the import of a changed file: a broken one mustn't keep it waiting).
	 */
	private void catchUpLogged(AccountRuntime a)
	{
		try
		{
			oneXSaved(a, a.catchUp());
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't import 1.x changes ({}); live trades are still recorded", a.hash, a.v1.fileName(), e);
			host.metrics().invariant(M_CATCH_UP, false);
			try
			{
				a.v1.markFailed();
			}
			catch (IOException | RuntimeException x)
			{
				log.debug("couldn't note {} as seen", a.v1.fileName(), x);
			}
		}
	}

	/** {@code v1} key: when 1.x made the newest recipe flip that was imported ({@link #recipesOf1x}). */
	private static final String RECIPES_SEEN = "recipesSeen";

	/**
	 * A recipe flip the player made in a 1.x client since the upgrade is one here too: it becomes the decision that a recalculation of the
	 * file makes of it, whatever way the account counts. One that is here already, also changed or undone by the player, stays as it is.
	 * Ledger thread, once the trades of the file are in.
	 *
	 * @param newest when 1.x made the newest one of the file
	 */
	private void recipesOf1x(AccountRuntime a, long newest) throws IOException
	{
		JsonObject v1 = a.store.state().v1();
		JsonObject m = a.store.state().section("migration");
		if (!m.has("cutover") || newest < m.get("cutover").getAsLong() || v1.has(RECIPES_SEEN) && newest <= v1.get(RECIPES_SEEN).getAsLong())
		{
			return;
		}
		recipesOf1x(a, Migrator.shownNow(Claims.history(profile.gameRoot(), a.hash, a.v1.fileName(), a.v1.orderIds(), a.store.state().claim(),
			LeftOutTrades.of(a.store.state(), profile.gameRoot())), host.gson()), Collections.emptyMap());
		v1.addProperty(RECIPES_SEEN, newest);
		a.store.saveState();
	}

	/** @param again {@link Rebuild#choicesAgain} */
	private void recipesOf1x(AccountRuntime a, com.flippingutilities.v2.migration.V1Baseline.Result file, Map<String, Long> again) throws IOException
	{
		long cutover = a.store.state().section("migration").get("cutover").getAsLong();
		Set<String> orders = MigrationBuild.ordersOfRecipesSince(file, cutover);
		if (orders.isEmpty())
		{
			return;
		}
		Map<String, StoredRecord> facts = new LinkedHashMap<>();
		Set<String> had = new HashSet<>();
		Set<Long> dead = ledgerStore().dead(a.hash);
		a.store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof DecisionRecord)
			{
				had.add(((DecisionRecord) r).getId());
			}
			else if (!dead.contains(e.getPosition()) && (r instanceof TradeRecord && orders.contains(((TradeRecord) r).getId())
				|| r instanceof FillRecord && orders.contains(((FillRecord) r).getTradeId())))
			{
				facts.put(r instanceof FillRecord ? ((FillRecord) r).ref() : ((TradeRecord) r).getId(), StoredRecord.of(e.getArrivedAt(), e.getItems(), r));
			}
		});
		List<StoredRecord> made = MigrationBuild.recipesSince(modeOf(a), file, a.hash, cutover, options.now(), new ArrayList<>(facts.values()));
		made.removeIf(d -> had.contains(((DecisionRecord) d.getRecord()).getId()));
		made.replaceAll(d -> CarriedChoices.takenAgain(d, again));
		if (!made.isEmpty())
		{
			// (one whose ingredients aren't in stock, as the upgrade closed them, has no effect until they are: its sale counts as without it)
			Map<String, String> waiting = engine.carryChoices(a.hash, made).join();
			log.info("account {}: {} recipe flips made in 1.x since the upgrade, {} of them without their ingredients {}", a.hash, made.size(),
				waiting.size(), waiting.keySet());
		}
	}

	/**
	 * A 1.x save was imported: the first time it brought something, the sidebar asks once whether to write 2.0's trades
	 * into the file (the user may be going back to 1.x).
	 */
	private void oneXSaved(AccountRuntime a, com.flippingutilities.v2.storage.v1.ConversionReport r) throws IOException
	{
		if (r != null)
		{
			recipesOf1x(a, r.newestRecipe);
		}
		if (r == null || r.newTrades + r.filledMore + r.userEdits + r.stateChanges + r.deletionsHeld == 0)
		{
			return;
		}
		JsonObject v1 = a.store.state().v1();
		if (v1 == null || v1.has(ONE_X_NOTICE_DONE) || v1.has(ONE_X_SAVED))
		{
			return;
		}
		v1.addProperty(ONE_X_SAVED, options.now());
		a.store.saveState();
		log.info("account {}: a 1.x client saved {}; offering to write 2.0's trades into it", a.hash, a.v1.fileName());
	}

	// ================================================================== several clients (docs/v2/multi-client.md)

	/** Guards the writer role against a conversion starting on the migration thread while the role is let go. */
	private final Object roleLock = new Object();

	/** True while this client writes the profile (any thread). */
	public boolean isWriter()
	{
		return primary;
	}

	/** Times this client became the writer, and let it go (tests, status). */
	long[] roleChanges()
	{
		return new long[]{promotions.get(), demotions.get()};
	}

	/** This client's id in the profile. */
	String clientId()
	{
		return clientId;
	}

	/** Every {@link #FAST_TICK_MS}: queued on the ledger thread unless the previous one still waits or runs. */
	private void fastTick()
	{
		if (closed || !fastQueued.compareAndSet(false, true))
		{
			return;
		}
		try
		{
			engine.submit(() ->
			{
				try
				{
					fastWork();
				}
				finally
				{
					fastQueued.set(false);
				}
				return null;
			}).whenComplete((v, e) ->
			{
				if (e != null)
				{
					log.warn("multi-client tick failed", e);
				}
			});
		}
		catch (RuntimeException e)
		{
			fastQueued.set(false); // stopping
		}
	}

	/** Test hook: the migration thread (upgrades, reviews, rebuilds) runs nothing else until {@code gate} completes. */
	void holdMigrationForTest(CompletableFuture<?> gate)
	{
		migrationThread.execute(gate::join);
	}

	/** Test hook: this client asks to write, as a choice made here does. */
	CompletableFuture<Void> requestPrimaryForTest()
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			return null;
		});
	}

	/** One fast tick now (tests call it instead of waiting for the timer). */
	CompletableFuture<Void> syncNow()
	{
		return engine.submit(() ->
		{
			fastWork();
			return null;
		});
	}

	/**
	 * The writer journals inboxes (and lets go when another client asks); a follower takes the writer role when it is
	 * free (the writer closed or crashed), else reads what the writer journaled. Both retry the player lease of the
	 * account logged in here. Ledger thread.
	 */
	private void fastWork() throws IOException
	{
		if (closed)
		{
			return;
		}
		long wall = System.currentTimeMillis();
		if (primary && seqDirty)
		{
			bumpSeq(); // before a demote lets the role go: followers read up to here
		}
		String s = primary ? null : readSeq();
		if (!primary)
		{
			// the writer bumps journal.seq when it starts and ends a folder operation
			if (!suspended.isEmpty() || !java.util.Objects.equals(s, folderSeq) || wall - lastFolderCheck >= FOLLOW_FULL_MS)
			{
				folderSeq = s;
				lastFolderCheck = wall;
				checkFolderOp(wall);
			}
		}
		if (primary)
		{
			if (primaryRequestedByOther(wall) && demote("another RuneLite client asks to write"))
			{
				followWork(true);
			}
			else
			{
				writerWork(wall);
			}
		}
		else
		{
			if (olderWriter(s) && !primaryRequestedByOther(wall))
			{
				// an older build can't journal accounts a newer one wrote (they're read-only there): this client writes
				writePrimaryRequest();
			}
			if (primaryRequestedByOther(wall) || !promote())
			{
				followWork(false, s);
			}
		}
		checkNewer();
		playerWork();
		foldWaiting();
		if (primary && seqDirty)
		{
			bumpSeq();
		}
	}

	/**
	 * Offers this client kept for accounts it hadn't opened ({@link PreAccountStore}) are recorded once the account is
	 * open here: by its player when it is the account logged in here, otherwise by a short session that takes the
	 * account's player lease, records them and lets go (when another client plays the account, they go to that
	 * account's pending file, which that player folds). Ledger thread, every fast tick (nothing to do: one empty map).
	 */
	private void foldWaiting()
	{
		for (String hash : pre.hashes())
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null || converting.contains(hash) || suspended.containsKey(hash) || a.store.isReadOnly()
				|| holdsOffers(hash))
			{
				continue;
			}
			if (hash.equals(loggedIn))
			{
				if (a.player == null)
				{
					startPlaying(a, options.now());
				}
				else
				{
					adoptWaiting(a);
					if (!a.player.leased)
					{
						tryLeasePlayer(a);
					}
				}
				continue;
			}
			if (a.player != null)
			{
				continue;
			}
			// not played here: record them under the player lease for a moment
			a.play(clientId, options.now()).foldOnly = true;
			adoptWaiting(a);
			tryLeasePlayer(a);
			stopPlaying(a, options.now());
		}
	}

	/** What the offers that waited were recorded as, by their tracker's ids, until the recorder asks. */
	private final Map<String, Map<String, RecordedAs>> renamed = new ConcurrentHashMap<>();

	/** Orders of the account that the live tracker has under another id, once: they waited when they were seen. Any thread. */
	Map<String, RecordedAs> takeRenamed(String hash)
	{
		Map<String, RecordedAs> out = hash == null ? null : renamed.remove(hash);
		return out == null ? Collections.emptyMap() : out;
	}

	/** This client's offers kept before the account opened go to its player (saved there first, then dropped here). */
	private void adoptWaiting(AccountRuntime a)
	{
		if (a.player == null || holdsOffers(a.hash) || !pre.has(a.hash))
		{
			return;
		}
		boolean open = heldOpen.remove(a.hash);
		if (open && !a.player.leased)
		{
			tryLeasePlayer(a);
		}
		PreAccountStore.Waiting w = pre.take(a.hash);
		if (open && a.player.leased && a.player.queued.isEmpty())
		{
			try
			{
				a.player.record(w);
				writeOk(a);
			}
			catch (IOException | RuntimeException e)
			{
				writeFailed(a, "offers that waited", e, true); // they are queued in the account's own pending file
			}
			pre.forget(a.hash);
			renamed.put(a.hash, a.player.renamed());
			if (publishBuys(a))
			{
				changed();
			}
			log.debug("account {}: {} offers that waited are recorded", a.hash, w.snapshots.size());
			return;
		}
		a.player.adopt(w);
		pre.forget(a.hash);
		log.info("account {}: {} offers seen before it opened here are recorded now", a.hash, w.snapshots.size());
	}

	/**
	 * True when {@link #JOURNAL_SEQ} says the writer is a build of an older schema than this one (or one from before
	 * builds wrote it there).
	 */
	private boolean olderWriter(String seq)
	{
		if (seq == null)
		{
			return false;
		}
		String[] p = seq.trim().split(" ");
		if (p.length < 2 || p[0].equals(clientId))
		{
			return false;
		}
		try
		{
			return p.length < 3 || Integer.parseInt(p[2]) < options.getSchema();
		}
		catch (NumberFormatException e)
		{
			return false;
		}
	}

	/**
	 * An account a newer build wrote (read-only here, now or since it opened): 2.0 stops recording it here (what it
	 * recorded already is in the inbox, which a newer writer journals); its later offers wait in {@code .pending} for
	 * the newer build. Ledger thread.
	 */
	private void checkNewer()
	{
		for (AccountRuntime a : accounts.values())
		{
			if (a.newerHandled || !a.store.isReadOnly())
			{
				continue;
			}
			a.newerHandled = true;
			log.warn("account {}: a newer version of the plugin wrote it; this one only shows it and its offers wait for "
				+ "the newer version", a.hash);
			if (a.player != null)
			{
				stopPlaying(a, options.now());
			}
			notice(a);
		}
	}

	// ------------------------------------------------------------------ writer

	private void writerWork(long wall)
	{
		consumeInboxes();
		// a 1.x client (the Plugin Hub release, Classic mode of an older build) just saved a v1 file: import it now (a
		// player waits for this before recording, see AccountRuntime.v1Settled)
		boolean v1Check = wall - lastV1Check >= 2_000;
		if (v1Check)
		{
			lastV1Check = wall;
			catchUpUnsettled();
		}
		if (wall - lastClientsScan >= 2_000)
		{
			lastClientsScan = wall;
			scanClientLogins();
			foldOthersWaiting();
		}
	}

	/**
	 * Writer: offers other clients kept in {@code .pending} for an account nobody plays now (the client exited, or it
	 * runs a build too old to record the account) are recorded under the player lease for a moment. The owner folding
	 * them again later records nothing twice (the coalescer's identity rules). They can have waited for the other PCs' lines when that
	 * client closed, and this one may have asked for those long ago: it asks again first, like a login.
	 */
	private void foldOthersWaiting()
	{
		if (pre.waitingAccounts().stream().anyMatch(this::foldable))
		{
			askThenFold();
		}
	}

	private void askThenFold()
	{
		if (!mayFold(null) || pullsToFold)
		{
			return;
		}
		OtherPcs others = otherPcs;
		if (others == null)
		{
			foldOthersNow();
			return;
		}
		pullsToFold = true;
		awaitPull(others.pull(), why ->
		{
			pullsToFold = false;
			foldPulled();
		});
	}

	private boolean pullsToFold;

	/** Another client left offers of the account here, and nobody plays it. */
	private boolean foldable(String hash)
	{
		AccountRuntime a = accounts.get(hash);
		return !(a == null || a.player != null || converting.contains(hash) || suspended.containsKey(hash)
			|| a.store.isReadOnly() || !a.store.holdsLease() || !a.store.playerFree() || !pre.othersWaiting(hash));
	}

	private void foldOthersNow()
	{
		for (String hash : pre.waitingAccounts())
		{
			if (!foldable(hash))
			{
				continue;
			}
			AccountRuntime a = accounts.get(hash);
			long now = options.now();
			a.play(clientId, now).foldOnly = true;
			tryLeasePlayer(a);
			stopPlaying(a, now);
		}
	}

	/** What every few seconds does (tests). */
	CompletableFuture<Void> foldOthersNowForTest()
	{
		return engine.submit(() ->
		{
			foldOthersWaiting();
			return null;
		});
	}

	/** Before letting the writer role go: following resumes from the journals' current end (all applied here). */
	private void skipOwnLines()
	{
		for (AccountRuntime a : accounts.values())
		{
			try
			{
				a.store.skipToEnd();
			}
			catch (IOException | RuntimeException e)
			{
				log.debug("couldn't advance the follow position of {}", a.hash, e);
			}
		}
	}

	private void consumeInboxes()
	{
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			consumeUnlessSettling(a);
		}
		sendLetGo();
	}

	/** {@link #consumeInbox}, or {@link #recordHeld} does it: journaling would have to finish the account's recalculation first. */
	void consumeUnlessSettling(AccountRuntime a)
	{
		if (!engine.isSettling(a.hash))
		{
			consumeInbox(a);
		}
	}

	/** Accounts another client of this PC recorded lines of since they were last sent. Ledger thread. */
	private final java.util.Set<String> playedInAnother = new HashSet<>();

	/** Another client let an account go, and its last lines are journaled here: this one syncs, so it sends them now. */
	private void sendLetGo()
	{
		OtherPcs others = otherPcs;
		boolean gone = false;
		for (java.util.Iterator<String> it = playedInAnother.iterator(); it.hasNext(); )
		{
			AccountRuntime a = accounts.get(it.next());
			if (a == null || (a.player == null && a.store.playerFree()))
			{
				it.remove();
				gone = true;
			}
		}
		if (gone && others != null)
		{
			others.push();
		}
	}

	/**
	 * Journals what the account's players recorded in its inbox since the last time (writer only), through the engine
	 * with the arrival times the players gave them, then saves how far it got. A batch that fails with an IO error
	 * stays in the inbox and is retried; one the engine refuses (invalid) is logged, counted and skipped.
	 */
	private void consumeInbox(AccountRuntime a)
	{
		if (!primary || !a.store.holdsLease() || a.store.isReadOnly())
		{
			// read-only: a newer build wrote the account, this one would drop what it doesn't know. The lines wait in
			// the inbox for a newer writer (a follower of a newer build asks for the role, see olderWriter)
			return;
		}
		Inbox.Pos start = a.inboxPos;
		try
		{
			if (a.inboxPos == null)
			{
				a.inboxPos = a.inbox.readAck();
				start = a.inboxPos;
			}
			if (!a.inbox.hasMore(a.inboxPos))
			{
				return;
			}
			while (true)
			{
				List<Inbox.Batch> batches = a.inbox.read(a.inboxPos, 100);
				if (batches.isEmpty())
				{
					break;
				}
				for (Inbox.Batch b : batches)
				{
					if (!b.getRecords().isEmpty())
					{
						journalBatch(a, LateUnits.judged(a, ledgerStore().dead(a.hash), b.getRecords(), false));
						if (a.player == null)
						{
							playedInAnother.add(a.hash);
						}
					}
					a.inboxPos = b.getEnd();
				}
			}
			if (a.inboxFailing)
			{
				a.inboxFailing = false;
				writeOk(a);
			}
		}
		catch (IOException | RuntimeException e)
		{
			// nothing is lost: the batches stay in the inbox and are journaled at the next tick
			if (!a.inboxFailing)
			{
				a.inboxFailing = true;
				writeFailed(a, "journaling recorded trades", e, false);
			}
		}
		finally
		{
			if (a.inboxPos != null && !a.inboxPos.equals(start))
			{
				try
				{
					a.inbox.writeAck(a.inboxPos);
				}
				catch (IOException e)
				{
					// replayed from the old ack after a restart: journaling facts is idempotent
					log.debug("couldn't save inbox.ack of {}", a.hash, e);
				}
			}
		}
	}

	/**
	 * The player's facts straight into the journal when this client is the account's writer and its inbox holds
	 * nothing older (what an earlier player left is journaled first). Otherwise false: they go through the inbox. A
	 * journal write that fails leaves the batch to the inbox (journaling facts is idempotent).
	 */
	private boolean journalDirect(AccountRuntime a, List<AccountStore.Append> batch)
	{
		if (!primary || !a.store.holdsLease() || a.store.isReadOnly() || engine.isReadOnly() || engine.isSettling(a.hash))
		{
			// (settling: the engine would have to finish that first. The inbox has the fill now, the journal gets it at the end of
			// the settle, recordHeld)
			return false;
		}
		consumeInbox(a);
		try
		{
			if (a.inboxFailing || a.inboxPos == null || a.inbox.hasMore(a.inboxPos))
			{
				return false;
			}
			journalBatch(a, LateUnits.judged(a, ledgerStore().dead(a.hash), batch, true));
			return true;
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("account {}: journaling directly failed, the inbox takes the batch", a.hash, e);
			return false;
		}
	}

	/** Whether this client is the account's writer and journaled everything its inbox holds. */
	private boolean inboxDrained(AccountRuntime a)
	{
		try
		{
			return primary && a.store.holdsLease() && !a.store.isReadOnly() && !a.inboxFailing && a.inboxPos != null
				&& !a.inbox.hasMore(a.inboxPos);
		}
		catch (IOException e)
		{
			return false;
		}
	}

	private void journalBatch(AccountRuntime a, List<AccountStore.Append> batch) throws IOException
	{
		if (batch.isEmpty())
		{
			return;
		}
		List<LedgerRecord> recs = new ArrayList<>(batch.size());
		List<Long> arrivals = new ArrayList<>(batch.size());
		for (AccountStore.Append x : batch)
		{
			recs.add(x.getRecord());
			arrivals.add(x.getArrivedAt());
		}
		try
		{
			engine.appendAt(a.hash, recs, arrivals).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			Throwable c = e.getCause() == null ? e : e.getCause();
			if (c instanceof IOException)
			{
				throw (IOException) c;
			}
			if (c instanceof java.io.UncheckedIOException)
			{
				throw ((java.io.UncheckedIOException) c).getCause();
			}
			if (c instanceof IllegalStateException && (engine.isReadOnly() || a.store.isReadOnly()))
			{
				throw (IllegalStateException) c;
			}
			// refused for good (invalid record): skipping it is better than blocking every batch after it
			log.warn("account {}: an inbox batch of {} records couldn't be journaled and is skipped", a.hash, recs.size(), c);
			host.metrics().invariant(M_WRITE, false);
		}
	}

	/** An engine snapshot since the last {@link #bumpSeq} (writer): bumped at the next fast tick. */
	private volatile boolean seqDirty;

	/** Bumps {@link #JOURNAL_SEQ} so followers read the journals now (best effort: they also read every 10 s). */
	private void bumpSeq()
	{
		seqDirty = false;
		try
		{
			seq++;
			// the schema this build writes: a follower of a newer build asks for the writer role (olderWriter)
			AtomicFiles.write(profile.accountsDir(), JOURNAL_SEQ, (clientId + " " + seq + " " + options.getSchema())
				.getBytes(StandardCharsets.UTF_8), false);
		}
		catch (IOException e)
		{
			log.debug("couldn't write {}", JOURNAL_SEQ, e);
		}
	}

	private String readSeq()
	{
		try
		{
			// read every tick by every follower: one open, no stat first (a missing file just reads as null)
			return new String(AtomicFiles.read(accountsFile(JOURNAL_SEQ)), StandardCharsets.UTF_8);
		}
		catch (IOException e)
		{
			return null;
		}
	}

	/**
	 * Becomes the writer when nobody is (the writer closed, crashed, or let go): takes every account's writer lease
	 * (re-reading what the previous writer saved), imports what 1.x saved into v1 files, reopens the engine from the journals
	 * (journaling what a crashed writer left half done), then journals the inboxes and resumes the upgrades.
	 */
	private boolean promote() throws IOException
	{
		if (primary)
		{
			return true;
		}
		if (closed || primaryLock == null || !primaryLock.tryLease(this))
		{
			return false;
		}
		long t0 = System.nanoTime();
		synchronized (roleLock)
		{
			primary = true;
		}
		// the client that started a folder operation doesn't write any more: it finished or died
		deleteFolderOp(false);
		endSuspensions(profile.accounts());
		// what a writer that crashed mid-swap or mid-upgrade left (recheck N3)
		com.flippingutilities.v2.storage.Dirs.recoverLeftovers(profile.accountsDir(), null);
		recoverAside();
		profile.accounts().forEach(this::finishReturn);
		for (String hash : profile.accounts())
		{
			if (heldAside.containsKey(hash))
			{
				continue;
			}
			if (Migrator.unfinished(profile, hash))
			{
				AccountRuntime open = accounts.remove(hash);
				if (open != null)
				{
					open.close();
					profile.closeAccount(hash);
				}
				setAsideUnfinished(hash);
				continue;
			}
			if (!accounts.containsKey(hash))
			{
				try
				{
					AccountRuntime a = open(hash);
					accounts.put(hash, a);
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("couldn't open account {}: its journal stays as it is", hash, e);
					failedOpens.incrementAndGet();
				}
			}
		}
		for (AccountRuntime a : accounts.values())
		{
			if (!a.takeWriterLease())
			{
				log.warn("account {}: its writer lease is held by another process (an older plugin version?)", a.hash);
			}
		}
		engine.setReadOnly(false);
		try
		{
			for (AccountRuntime a : accounts.values())
			{
				// what the reopen reads isn't followed again
				try
				{
					a.store.skipToEnd();
				}
				catch (IOException e)
				{
					log.debug("couldn't advance the follow position of {}", a.hash, e);
				}
				if (a.player != null && a.player.leased)
				{
					// (so the player isn't told of them either, and they can have the numbers of its next fills)
					a.player.coalescer.activeTrades().forEach(t -> a.player.coalescer.journalChanges(t.getId()));
				}
				settleGivenBack(a);
				freeze(a);
				catchUpBeforeOpen(a);
			}
			engine.open().join();
		}
		catch (RuntimeException e)
		{
			// the engine couldn't read the journals: let the role go again (retried at the next tick, maybe elsewhere)
			log.warn("couldn't take over writing the profile's history", e);
			for (AccountRuntime a : accounts.values())
			{
				a.dropWriterLease();
			}
			engine.setReadOnly(true);
			synchronized (roleLock)
			{
				primary = false;
			}
			primaryLock.releaseLease(this);
			seenSeq = null;
			return false;
		}
		for (AccountRuntime a : accounts.values())
		{
			a.attach(engine);
			publishUpgraded(a);
			notice(a);
			if (a.recentBuys != null)
			{
				loadBuys(a);
			}
		}
		clearOwnPrimaryRequest();
		promotions.incrementAndGet();
		unclaimed = Collections.emptyMap();
		recordHeld();
		log.info("this client writes the profile's history now ({} ms)", (System.nanoTime() - t0) / 1_000_000);
		nameAccounts();
		consumeInboxes();
		catchUpUnsettled();
		scanFiles();
		bumpSeq();
		changed();
		return true;
	}

	/**
	 * Lets the writer role go (another client asked): inboxes journaled so far, derived state saved, every lease
	 * released, then the engine follows. Refused while an upgrade runs here. Returns true when let go.
	 */
	private boolean demote(String why)
	{
		synchronized (roleLock)
		{
			if (!converting.isEmpty() || !primary)
			{
				return false;
			}
			// no upgrade may start from here on (it checks under the same lock)
			demoting = true;
		}
		consumeInboxes();
		try
		{
			engine.flush().join();
		}
		catch (RuntimeException e)
		{
			log.warn("saving the ledger's state before letting go failed (the next writer rebuilds it)", e);
		}
		skipOwnLines();
		if (seqDirty)
		{
			bumpSeq();
		}
		synchronized (roleLock)
		{
			primary = false;
			demoting = false;
		}
		for (AccountRuntime a : accounts.values())
		{
			a.dropWriterLease();
		}
		engine.setReadOnly(true);
		primaryLock.releaseLease(this);
		seenSeq = null;
		demotions.incrementAndGet();
		log.info("this client follows the profile's history now ({})", why);
		changed();
		return true;
	}

	/**
	 * The write gate (ledger thread): a choice made here while another client writes asks that client to let go,
	 * then takes the role (bounded by {@link #PROMOTE_WAIT_MS}). Throws when the other client doesn't let go in time.
	 */
	private void acquirePrimary() throws IOException
	{
		if (primary)
		{
			return;
		}
		if (closed)
		{
			throw new IllegalStateException("2.0 is stopping");
		}
		long deadline = System.nanoTime() + PROMOTE_WAIT_MS * 1_000_000;
		writePrimaryRequest();
		long refreshed = System.nanoTime();
		while (!promote())
		{
			if (System.nanoTime() > deadline)
			{
				clearOwnPrimaryRequest();
				throw new IllegalStateException("Another RuneLite client is busy saving; try again in a moment");
			}
			try
			{
				Thread.sleep(25);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
				throw new java.io.InterruptedIOException("interrupted while waiting to write");
			}
			if (System.nanoTime() - refreshed > 2_000_000_000L)
			{
				// keep the request fresh while waiting
				writePrimaryRequest();
				refreshed = System.nanoTime();
			}
		}
	}

	private void writePrimaryRequest()
	{
		try
		{
			AtomicFiles.write(profile.accountsDir(), PRIMARY_REQUEST,
				(clientId + " " + System.currentTimeMillis()).getBytes(StandardCharsets.UTF_8), false);
		}
		catch (IOException e)
		{
			log.debug("couldn't ask to write", e);
		}
	}

	/** The id of the client asking to write and when, or null. */
	private String[] primaryRequest()
	{
		try
		{
			Filepath f = accountsFile(PRIMARY_REQUEST);
			if (!f.exists())
			{
				return null;
			}
			String[] p = new String(AtomicFiles.read(f), StandardCharsets.UTF_8).trim().split(" ");
			return p.length == 2 ? p : null;
		}
		catch (IOException e)
		{
			return null;
		}
	}

	private boolean primaryRequestedByOther(long wall)
	{
		String[] r = primaryRequest();
		if (r == null || r[0].equals(clientId))
		{
			return false;
		}
		try
		{
			return Math.abs(wall - Long.parseLong(r[1])) < PRIMARY_REQUEST_TTL_MS;
		}
		catch (NumberFormatException e)
		{
			return false;
		}
	}

	private void clearOwnPrimaryRequest()
	{
		String[] r = primaryRequest();
		if (r != null && r[0].equals(clientId))
		{
			try
			{
				profile.accountsDir().joinSegment(PRIMARY_REQUEST).deleteIfExists();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove the request to write", e);
			}
		}
	}

	// ------------------------------------------------------------------ logins seen by every client

	/** Tells the writer which account is logged in here (upgrades of files that wait for their account's login). */
	private void writeClientLogin(String hash, String name)
	{
		try
		{
			Filepath dir = profile.accountsDir().joinSegment(CLIENTS_DIR);
			dir.createDirectories();
			JsonObject o = new JsonObject();
			o.addProperty("hash", hash);
			if (name != null)
			{
				o.addProperty("name", name);
			}
			o.addProperty("at", options.now()); // the name counts from there (named)
			if (loginLock == null)
			{
				// held while this client runs: a record without its holder is one of a client that crashed
				loginLock = AccountLock.acquire(dir, clientId + LOGIN_LOCK);
				loginLock.tryLease(this);
			}
			AtomicFiles.write(dir, clientId + ".json", o.toString().getBytes(StandardCharsets.UTF_8), false);
		}
		catch (IOException e)
		{
			log.debug("couldn't record the login", e);
		}
	}

	private void deleteClientLogin()
	{
		Filepath dir = profile.accountsDir().joinSegment(CLIENTS_DIR);
		try
		{
			dir.joinSegment(clientId + ".json").deleteIfExists();
			if (loginLock != null)
			{
				loginLock.releaseLease(this);
				loginLock.close();
				loginLock = null;
				dir.joinSegment(clientId + LOGIN_LOCK).deleteIfExists();
			}
		}
		catch (IOException e)
		{
			log.debug("couldn't remove the login record", e);
		}
	}

	private static final String LOGIN_LOCK = ".lock";
	private AccountLock loginLock;

	/**
	 * The records of clients that crashed while they were logged in to an account: once it is deleted, they would start it anew. A
	 * client that still runs keeps its record, and so does one of an earlier build, which doesn't say whether it runs.
	 */
	private void forgetCrashedLogins(String hash)
	{
		Filepath dir = profile.accountsDir().joinSegment(CLIENTS_DIR);
		if (!dir.exists())
		{
			return;
		}
		try (java.util.stream.Stream<Filepath> files = Dirs.listing(dir))
		{
			for (Filepath f : files.collect(java.util.stream.Collectors.toList()))
			{
				String n = f.getFileName();
				String lock = n.replaceFirst("\\.json$", LOGIN_LOCK);
				if (!n.endsWith(".json") || n.equals(clientId + ".json") || !dir.joinSegment(lock).exists()
					|| !hash.equals(hashOf(f)) || runs(dir, lock))
				{
					continue;
				}
				f.deleteIfExists();
				dir.joinSegment(lock).deleteIfExists();
				log.info("account {}: removed the login record of a client that crashed", hash);
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("couldn't look for the login records of clients that crashed", e);
		}
	}

	@SuppressWarnings("deprecation")
	private static String hashOf(Filepath login) throws IOException
	{
		JsonObject o = new com.google.gson.JsonParser().parse(new String(AtomicFiles.read(login), StandardCharsets.UTF_8)).getAsJsonObject();
		return o.has("hash") ? o.get("hash").getAsString() : null;
	}

	/** The client that made this lock file still holds it. */
	private boolean runs(Filepath dir, String lock) throws IOException
	{
		Object me = new Object();
		try (AccountLock l = AccountLock.acquire(dir, lock))
		{
			boolean free = l.tryLease(me);
			l.releaseLease(me);
			return !free;
		}
	}

	/**
	 * Writer: logins in other clients ({@link #loginSeen}): a v1 file waiting for its account's login (no account id in
	 * the file) is upgraded, an account 2.0 has nothing of gets an empty history (its offers wait in that client's
	 * {@code .pending} until then). The record of a client that crashed stays; it doesn't say whose a name is any more.
	 */
	@SuppressWarnings("deprecation")
	private void scanClientLogins()
	{
		Filepath dir = profile.accountsDir().joinSegment(CLIENTS_DIR);
		if (!dir.exists())
		{
			return;
		}
		try (java.util.stream.Stream<Filepath> files = Dirs.listing(dir))
		{
			java.util.Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				if (!f.getFileName().endsWith(".json") || !f.isFile())
				{
					continue;
				}
				try
				{
					JsonObject o = new com.google.gson.JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8))
						.getAsJsonObject();
					if (o.has("hash") && o.has("name"))
					{
						String n = f.getFileName();
						String lock = n.replaceFirst("\\.json$", LOGIN_LOCK);
						boolean live = n.equals(clientId + ".json") || dir.joinSegment(lock).exists() && runs(dir, lock);
						loginSeen(o.get("hash").getAsString(), o.get("name").getAsString(), o.has("at") ? o.get("at").getAsLong() : 0,
							live ? Login.RUNS : Login.CRASHED);
					}
				}
				catch (IOException | RuntimeException e)
				{
					log.debug("unreadable login record {}", f.getFileName(), e);
				}
			}
		}
		catch (IOException e)
		{
			log.debug("couldn't list the login records", e);
		}
	}

	// ------------------------------------------------------------------ followers

	/**
	 * Reads what the writer journaled since the last time (when {@link #JOURNAL_SEQ} moved, or {@code force}): accounts
	 * it created, account state it changed (confirmation, v1 link), and every journal's new lines, applied by the engine
	 * without journaling anything. Without a bump, the accounts and their states every {@link #FOLLOW_FULL_MS}, the
	 * journals every {@link #FOLLOW_JOURNALS_MS}. Ledger thread.
	 */
	private void followWork(boolean force) throws IOException
	{
		followWork(force, readSeq());
	}

	/** @param s {@link #JOURNAL_SEQ} as just read */
	private void followWork(boolean force, String s) throws IOException
	{
		long wall = System.currentTimeMillis();
		if (!force && wall - lastFullFollow < FOLLOW_FULL_MS && java.util.Objects.equals(s, seenSeq))
		{
			return;
		}
		boolean journals = force || !java.util.Objects.equals(s, seenSeq) || wall - lastJournalFollow >= FOLLOW_JOURNALS_MS;
		seenSeq = s;
		lastFullFollow = wall;
		if (journals)
		{
			lastJournalFollow = wall;
		}
		List<String> onDisk = profile.accounts();
		boolean vanished = false;
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			if (!onDisk.contains(a.hash))
			{
				// moved aside by the writer (a rebuild) without this client seeing the folder operation in time: its
				// offers wait in .pending until the rebuilt account appears
				if (a.player != null)
				{
					stopPlaying(a, options.now());
				}
				accounts.remove(a.hash);
				a.close();
				profile.closeAccount(a.hash);
				vanished = true;
			}
		}
		// here, not where the folder is found gone: a folder operation seen in time let go of the account already
		for (MigrationStatus m : new ArrayList<>(statuses.values()))
		{
			String gone = m.getAccountHash();
			if (m.isUpgraded() && gone != null && !onDisk.contains(gone) && !accounts.containsKey(gone) && DeletedAccounts.isDeleted(profile, gone))
			{
				dropStatuses(gone, null);
			}
		}
		if (vanished)
		{
			engine.open().join();
		}
		int known = accounts.size();
		for (String hash : onDisk)
		{
			if (!accounts.containsKey(hash) && !Migrator.unfinishedOrAway(profile, hash))
			{
				openFollowed(hash);
			}
		}
		if (vanished || accounts.size() != known || wall - lastUnclaimed >= FOLLOW_FILES_MS)
		{
			listUnclaimed();
		}
		// groups first: an account line journaled after a group change must be matched within the group
		long size = profileJournalSize();
		if (size != lastProfileSize)
		{
			lastProfileSize = size;
			List<com.flippingutilities.v2.ledger.StoredRecord> groups = new ArrayList<>();
			store.loadProfile(groups::add);
			engine.followProfile(groups).join();
		}
		Map<String, List<com.flippingutilities.v2.ledger.StoredRecord>> round = new LinkedHashMap<>();
		Map<String, java.util.Set<Integer>> died = new LinkedHashMap<>();
		Set<AccountRuntime> wentOn = new java.util.LinkedHashSet<>();
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			try
			{
				if (a.store.refreshState())
				{
					a.relinkName();
					publishUpgraded(a);
					notice(a);
					java.util.Set<Integer> items = itemsOf(a, store.takeDied(a.hash));
					if (!items.isEmpty())
					{
						died.put(a.hash, items); // sync put the site's lines in their place
					}
				}
				List<com.flippingutilities.v2.storage.JournalEntry> lines = journals ? a.store.poll()
					: Collections.<com.flippingutilities.v2.storage.JournalEntry>emptyList();
				if (!lines.isEmpty())
				{
					List<com.flippingutilities.v2.ledger.StoredRecord> stored = new ArrayList<>(lines.size());
					for (com.flippingutilities.v2.storage.JournalEntry e : lines)
					{
						stored.add(new com.flippingutilities.v2.ledger.StoredRecord(e.getPosition(), e.getArrivedAt(),
							e.getItems(), e.getRecord()));
					}
					round.put(a.hash, stored);
					noteBuys(a.hash, stored);
					if (a.player != null && a.player.leased && lines.stream().anyMatch(e -> a.player.coalescer.isNews(e.getRecord())))
					{
						wentOn.add(a);
					}
				}
				if (a.looksAgain)
				{
					wentOn.add(a);
				}
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't follow account {}; retried", a.hash, e);
			}
		}
		if (!round.isEmpty())
		{
			// one engine call: a void and its transaction may be in two accounts' lines
			engine.followAll(round).join();
		}
		for (Map.Entry<String, java.util.Set<Integer>> e : died.entrySet())
		{
			if (accounts.containsKey(e.getKey()))
			{
				engine.reloadItems(e.getKey(), e.getValue(), false).join();
			}
		}
		for (AccountRuntime a : wentOn)
		{
			openOrdersChanged(a); // the writer pulled fills of an order that is open here: the next one goes after them
		}
	}

	/** The items of these lines of the journal. */
	private static java.util.Set<Integer> itemsOf(AccountRuntime a, java.util.Set<Long> positions) throws IOException
	{
		Map<YearMonth, Long> from = new java.util.TreeMap<>();
		positions.forEach(p -> from.merge(com.flippingutilities.v2.storage.JournalLines.monthOf(p),
			com.flippingutilities.v2.storage.JournalLines.offsetOf(p), Math::min));
		java.util.Set<Integer> out = new java.util.TreeSet<>();
		for (Map.Entry<YearMonth, Long> e : from.entrySet())
		{
			a.store.scanMonthFrom(e.getKey(), e.getValue(), l ->
			{
				if (positions.contains(l.getPosition()))
				{
					java.util.Arrays.stream(l.getItems()).forEach(out::add);
				}
			});
		}
		return out;
	}

	/** An account the writer created (an upgrade) while this client follows. */
	private void openFollowed(String hash)
	{
		try
		{
			AccountRuntime a = open(hash);
			if (Migrator.unfinishedOrAway(profile, hash))
			{
				// the writer moved the folder since it was looked at: let go of it at once, the next round looks again
				a.close();
				profile.closeAccount(hash);
				return;
			}
			accounts.put(hash, a);
			a.store.setFollowing(true);
			a.store.poll();
			engine.follow(hash, Collections.emptyList()).join();
			publishUpgraded(a);
			if (hash.equals(loggedIn))
			{
				startPlaying(a, options.now());
			}
			notice(a);
			log.info("account {} was upgraded by another RuneLite client; following it", hash);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't open account {}: retried", hash, e);
			accounts.remove(hash);
		}
	}

	private long profileJournalSize()
	{
		try
		{
			Filepath f = profile.accountsDir().joinSegment(ProfileStore.PROFILE_JOURNAL);
			return f.exists() ? f.size() : 0;
		}
		catch (IOException e)
		{
			return -1;
		}
	}

	// ------------------------------------------------------------------ folder operations (rebuild, Restore)

	private final Map<String, Filepath> accountsFiles = new ConcurrentHashMap<>();

	/** A file of {@code accounts/} checked every tick (the sandboxed path is built once). */
	private Filepath accountsFile(String name)
	{
		return accountsFiles.computeIfAbsent(name, n -> profile.accountsDir().joinSegment(n));
	}

	/** journal.seq when this client last looked for a folder operation, and when. */
	private String folderSeq;
	private long lastFolderCheck;

	private String[] readFolderOp()
	{
		try
		{
			Filepath f = accountsFile(FOLDER_OP);
			if (!f.exists())
			{
				return null;
			}
			String[] p = new String(AtomicFiles.read(f), StandardCharsets.UTF_8).trim().split(" ");
			return p.length == 3 ? p : null;
		}
		catch (IOException e)
		{
			return null;
		}
	}

	private void deleteFolderOp(boolean own)
	{
		String[] op = readFolderOp();
		if (op != null && (!own || op[1].equals(clientId)))
		{
			try
			{
				profile.accountsDir().joinSegment(FOLDER_OP).deleteIfExists();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove {}", FOLDER_OP, e);
			}
		}
	}

	/**
	 * Every client, every tick: while another client moves an account's folder, that account is closed here (its
	 * buffered fills go to its inbox first, offers seen meanwhile wait in memory); once the folder is back (or gone),
	 * it is opened again and the engine reads the profile afresh.
	 */
	private void checkFolderOp(long wall)
	{
		String[] op = readFolderOp();
		boolean active = false;
		if (op != null && !op[1].equals(clientId))
		{
			try
			{
				active = Math.abs(wall - Long.parseLong(op[2])) < FOLDER_OP_TTL_MS;
			}
			catch (NumberFormatException e)
			{
				active = false;
			}
		}
		if (active)
		{
			AccountRuntime a = accounts.get(op[0]);
			if (a != null)
			{
				suspend(a);
			}
		}
		else if (!suspended.isEmpty())
		{
			resume();
		}
	}

	private void suspend(AccountRuntime a)
	{
		stopPlaying(a, options.now()); // into the inbox, journaled by the writer before it moves the folder
		accounts.remove(a.hash);
		a.close();
		profile.closeAccount(a.hash);
		suspended.put(a.hash, a);
		// offers seen meanwhile wait in .pending (observe: the account isn't open here) and are recorded once it is again
		log.info("account {}: another RuneLite client moves its folder; closed here meanwhile", a.hash);
		changed();
	}

	private void resume()
	{
		List<String> onDisk;
		try
		{
			onDisk = profile.accounts();
		}
		catch (IOException e)
		{
			log.debug("couldn't list the accounts; retried", e);
			return;
		}
		for (String hash : suspended.keySet())
		{
			if (deletedMeanwhile(hash, onDisk))
			{
				continue; // it doesn't come back by itself: the others are read again without it
			}
			if (!accounts.containsKey(hash) && (!onDisk.contains(hash) || Migrator.unfinishedOrAway(profile, hash)))
			{
				// a rebuild converts the account's folder again: everything waits until the writer is done with it (the
				// engine's reopen below reads every account folder on disk, and held the one being built open: its
				// month repartition couldn't swap it in)
				return;
			}
		}
		for (String hash : suspended.keySet())
		{
			if (accounts.containsKey(hash) || deletedMeanwhile(hash, onDisk))
			{
				continue;
			}
			try
			{
				AccountRuntime a = open(hash);
				if (Migrator.unfinishedOrAway(profile, hash))
				{
					a.close(); // as in openFollowed
					profile.closeAccount(hash);
					return;
				}
				accounts.put(hash, a);
				if (primary)
				{
					a.takeWriterLease();
				}
				else
				{
					a.store.setFollowing(true);
				}
				a.store.poll();
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't open account {} again; retried", hash, e);
				return;
			}
		}
		endSuspensions(onDisk);
		engine.open().join();
		for (AccountRuntime a : accounts.values())
		{
			if (primary)
			{
				a.attach(engine);
			}
			publishUpgraded(a);
			notice(a);
		}
		seenSeq = null;
		lastProfileSize = profileJournalSize();
		AccountRuntime played = loggedIn == null ? null : accounts.get(loggedIn);
		if (played != null && played.player == null)
		{
			pullAgain(played); // the writer pulls: its folder can be a new one
			startPlaying(played, options.now());
		}
		changed();
	}

	/** The folder operation another client did was a delete. */
	private boolean deletedMeanwhile(String hash, List<String> onDisk)
	{
		try
		{
			return !onDisk.contains(hash) && DeletedAccounts.isDeleted(profile, hash);
		}
		catch (IOException e)
		{
			return false; // looked at again
		}
	}

	/**
	 * The folder operations are over (or this client became the writer). An account whose folder didn't come back (a
	 * rebuild moved it aside) stays closed here: its offers wait in .pending, and it is followed as a new account once
	 * the writer swapped the rebuilt one in. A follower doesn't get here while a rebuild runs ({@link #resume} waits).
	 */
	private void endSuspensions(List<String> onDisk)
	{
		for (String hash : suspended.keySet())
		{
			if (!onDisk.contains(hash) && !deletedMeanwhile(hash, onDisk))
			{
				log.info("account {} is being rebuilt by another RuneLite client; its offers wait until it is back", hash);
			}
		}
		suspended.clear();
	}

	/** Offers that waited while sync v2 settled their account in slices ({@link LedgerEngine#isSettling}) are recorded now. */
	private void recordHeld()
	{
		consumeInboxes();
		foldWaiting();
		playerWork();
		changed();
	}

	/** Something of the account isn't in its journal yet, and the operation would lose it. */
	private static final class NotAllJournaled extends IOException
	{
		NotAllJournaled()
		{
			super("Some fills of this account aren't saved yet: another RuneLite client may still be recording it; nothing changed."
				+ " Try again in a moment.");
		}
	}

	private static String folderOperationFailed(IOException e)
	{
		return e instanceof NotAllJournaled ? e.getMessage()
			: "Another program has a file of this account open; nothing changed. Try again in a moment.";
	}

	interface FolderMove
	{
		void run() throws IOException;
	}

	/**
	 * Writer, ledger thread: moves an account's folder with every other client's hands off it. Tells them
	 * ({@link #FOLDER_OP}), journals what their players flush meanwhile, then runs {@code move} (which closes this
	 * client's own handles and renames, with retries). The account isn't dropped here: the caller reopens it when
	 * {@code move} fails ({@link #reopenWriter}).
	 */
	private void folderOperation(AccountRuntime a, FolderMove move) throws IOException
	{
		folderOperation(a, false, move);
	}

	/** @param needsAll the folder is replaced by one made from its journal: what isn't journaled yet would be lost */
	private void folderOperation(AccountRuntime a, boolean needsAll, FolderMove move) throws IOException
	{
		try
		{
			AtomicFiles.write(profile.accountsDir(), FOLDER_OP, (a.hash + " " + clientId + " " + System.currentTimeMillis())
				.getBytes(StandardCharsets.UTF_8), false);
			bumpSeq();
			long until = System.nanoTime() + folderOpWaitMs * 1_000_000;
			while (System.nanoTime() < until)
			{
				consumeInbox(a);
				try
				{
					Thread.sleep(100);
				}
				catch (InterruptedException e)
				{
					Thread.currentThread().interrupt();
					throw new java.io.InterruptedIOException("interrupted while moving an account folder");
				}
			}
			// what a crashed client still buffered is in the folder too: nobody reads it there once it is moved
			a.flushBuffered();
			consumeInbox(a);
			if (needsAll && a.factsWait())
			{
				throw new NotAllJournaled();
			}
			// it misses what sync gets from now on: if it ever comes back, its history is pulled again
			com.flippingutilities.v2.storage.JournalLedgerStore.forgetPull(a.store.state());
			a.store.saveState();
			move.run();
		}
		finally
		{
			deleteFolderOp(true);
			bumpSeq();
		}
	}

	/**
	 * After a folder operation (done or failed): the account is opened again as written here. If even that fails, it
	 * stays closed for the session: its offers wait in .pending (recorded when it opens, at the latest at the next
	 * start), so no offer is lost (review N1).
	 */
	private AccountRuntime reopenWriter(AccountRuntime old, boolean wasPlaying)
	{
		return reopen(old.hash, wasPlaying, Collections.emptySet());
	}

	/** @param linked the accounts it was linked with, when another history can have come into its place ({@link #calculateLinked}) */
	private AccountRuntime reopen(String hash, boolean wasPlaying, Set<String> linked)
	{
		try
		{
			profile.closeAccount(hash);
			AccountRuntime b = open(hash);
			accounts.put(hash, b);
			b.takeWriterLease();
			b.store.poll();
			catchUpBeforeOpen(b);
			engine.rebuild(hash).join();
			if (!linked.isEmpty())
			{
				calculateLinked(hash, linked);
			}
			b.attach(engine);
			publishUpgraded(b);
			pullAgain(b);
			if (wasPlaying && hash.equals(loggedIn))
			{
				startPlaying(b, options.now());
			}
			notice(b);
			return b;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {} couldn't be opened again; its offers wait until it opens (next start at the latest)", hash, e);
			accounts.remove(hash);
			changed();
			return null;
		}
	}

	// ------------------------------------------------------------------ player (the account logged in here)

	/**
	 * What the account bought lately, per item (see {@link com.flippingutilities.v2.live.BuyWindow}), or null while
	 * 2.0 doesn't know (never logged in here, written by a newer build). Any thread.
	 */
	public Map<Integer, List<com.flippingutilities.v2.live.BuyWindow.Buy>> recentBuys(String hash)
	{
		return recentBuys.get(hash);
	}

	/**
	 * Reads the account's recent buys from its journal: at its first login here (then {@link #noteBuys} keeps them up), and
	 * when this client becomes the writer (it doesn't follow what the last writer journaled just before). Ledger thread.
	 */
	private void loadBuys(AccountRuntime a)
	{
		long now = options.now();
		RecentBuys buys = a.recentBuys == null ? new RecentBuys() : a.recentBuys;
		try
		{
			// a line arrives at or after its fill, so no buy of this range is in an earlier month
			java.time.ZoneOffset utc = java.time.ZoneOffset.UTC;
			a.store.relist();
			store.loadMonths(a.hash, java.time.YearMonth.from(java.time.Instant.ofEpochMilli(now - RecentBuys.KEEP_MS).atOffset(utc)),
				java.time.YearMonth.from(java.time.Instant.ofEpochMilli(now).atOffset(utc)), s ->
				{
					if (s.getRecord() instanceof FillRecord)
					{
						buys.journaled((FillRecord) s.getRecord(), now);
					}
					else if (s.getRecord() instanceof TradeRecord)
					{
						buys.trade((TradeRecord) s.getRecord(), now);
					}
				});
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't read its recent buys; its GE limits count this session only", a.hash, e);
			return;
		}
		a.recentBuys = buys;
		publishBuys(a);
	}

	private volatile java.util.function.BiConsumer<String, List<StoredRecord>> linesListener;

	/** Sync v2 looks at every line that is journaled here. On the ledger thread. */
	void onLines(java.util.function.BiConsumer<String, List<StoredRecord>> listener)
	{
		linesListener = listener;
	}

	private void journaled(String hash, List<StoredRecord> lines)
	{
		noteBuys(hash, lines);
		java.util.function.BiConsumer<String, List<StoredRecord>> l = linesListener;
		if (l != null)
		{
			l.accept(hash, lines);
		}
	}

	/** Lines written to an account's journal here, or followed from another client's writes. Ledger thread. */
	void noteBuys(String hash, List<com.flippingutilities.v2.ledger.StoredRecord> lines)
	{
		olderPrices.journaled(hash, lines, engine.hotStart());
		AccountRuntime a = accounts.get(hash);
		if (a == null || a.recentBuys == null)
		{
			return;
		}
		for (com.flippingutilities.v2.ledger.StoredRecord s : lines)
		{
			if (s.getRecord() instanceof FillRecord)
			{
				a.recentBuys.journaled((FillRecord) s.getRecord(), options.now());
			}
			else if (s.getRecord() instanceof TradeRecord)
			{
				a.recentBuys.trade((TradeRecord) s.getRecord(), options.now());
			}
		}
		// the engine publishes its snapshot after these lines, and that tells the readers
		publishBuys(a);
	}

	/** True when they changed. */
	private boolean publishBuys(AccountRuntime a)
	{
		return a.recentBuys != null && recentBuys.put(a.hash, a.recentBuys.view()) != a.recentBuys.view();
	}

	/** What of the account logged in here isn't in the ledger's last snapshot; true when that is news. Ledger thread. */
	private boolean publishWaits()
	{
		AccountRuntime a = loggedIn == null ? null : accounts.get(loggedIn);
		if (a == null || a.recentBuys == null)
		{
			return false;
		}
		Map<Integer, Long> onTheWay = a.recentBuys.handedOn();
		if (a.player != null)
		{
			// (they wait for the player lease, or for a write that failed)
			a.player.queued.stream().map(OfferSeen::getTrade).filter(t -> t.isBuy() && t.getFilledQty() > 0)
				.forEach(t -> onTheWay.merge(t.getItemId(), t.getUpdatedAt(), Math::max));
		}
		return buyWaits.recorded(a.hash, onTheWay, a.player != null && a.player.leased ? a.player.coalescer.bufferedBuys()
			: Collections.<Integer, Long>emptyMap());
	}

	/**
	 * Which buys of the account can still reach the ledger. Read before {@link #snapshot()}: a buy that lands in between then
	 * shows as both, never as neither. Any thread, cheap.
	 */
	public com.flippingutilities.v2.live.BuysOnTheWay buysOnTheWay(String hash)
	{
		return hash == null ? com.flippingutilities.v2.live.BuysOnTheWay.NONE : buyWaits.of(hash, waits(hash), options.now());
	}

	/** Whether a sale without a buy is young enough, and its buy can still come. Any thread. */
	public boolean buyMayCome(String hash, int itemId, long saleAt)
	{
		return hash != null && buyWaits.sinceLogin(hash, saleAt) && buysOnTheWay(hash).ofSale(itemId);
	}

	/** {@link LedgerEngine#salesMissingBuys}, without those whose buy can still come: every place says that of them ({@link #buyMayCome}). */
	CompletableFuture<Integer> salesMissingBuys(String hash, long fromMs, long toMs)
	{
		return engine.salesMissingBuys(hash, fromMs, toMs, (item, at) -> buyMayCome(hash, item, at));
	}

	/** The account's offers wait and will be recorded, all of them: nothing it trades is in the ledger until then. */
	private boolean waits(String hash)
	{
		if (holdsOffers(hash) || converting.contains(hash) || suspended.containsKey(hash))
		{
			return true;
		}
		if (accounts.containsKey(hash))
		{
			// what waited is recorded next (an account a newer build wrote records nothing here: never)
			Notice n = notices.get(hash);
			return pre.has(hash) && (n == null || n.getKind() != Notice.Kind.NEWER_VERSION);
		}
		for (MigrationStatus s : statuses.values())
		{
			if (hash.equals(s.getAccountHash()) && !s.isOpen()
				&& (s.getState() == MigrationStatus.State.QUEUED || s.getState() == MigrationStatus.State.RUNNING))
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * An item's last buy, sell and flip on an account, over its whole history: at once when it was traded in the last two
	 * months (or never), else its history is read once ({@link OlderPrices}). Any thread.
	 */
	public CompletableFuture<com.flippingutilities.v2.ledger.LastPrices> lastPrices(String hash, int itemId)
	{
		try
		{
			return olderPrices.of(hash, itemId);
		}
		catch (RuntimeException stopping)
		{
			log.debug("last prices of item {}", itemId, stopping);
			return CompletableFuture.completedFuture(com.flippingutilities.v2.ledger.LastPrices.NONE);
		}
	}

	/** {@link LedgerEngine#oldSales}; null when it can't be read now. Any thread. */
	public CompletableFuture<com.flippingutilities.v2.ledger.OldSales> oldSales(String hash, long fromMs)
	{
		try
		{
			return engine.oldSales(hash, fromMs);
		}
		catch (RuntimeException stopping)
		{
			log.debug("old sales", stopping);
			return CompletableFuture.completedFuture(null);
		}
	}

	/** Moves when {@link #lastPrices} read before may no longer hold. Any thread. */
	public long lastPricesChanges()
	{
		return olderPrices.changes();
	}

	/** The account logged in here starts recording (it may wait for its player lease). Ledger thread. */
	private void startPlaying(AccountRuntime a, long at)
	{
		for (AccountRuntime o : accounts.values())
		{
			if (o != a && o.player != null)
			{
				stopPlaying(o, at); // a switch without a logout event
			}
		}
		if (a.store.isReadOnly())
		{
			checkNewer();
			return; // a newer build wrote it: its offers wait in .pending for that build
		}
		if (a.recentBuys == null)
		{
			loadBuys(a);
		}
		a.play(clientId, at);
		com.flippingutilities.v2.live.SessionState unsaved = unsavedSessions.remove(a.hash);
		// kept while it couldn't be written: written now unless another client wrote a newer one meanwhile
		if (unsaved != null && a.player != null && a.player.live == null && a.fileSession().newerOf(unsaved) == unsaved)
		{
			a.player.live = unsaved;
		}
		adoptWaiting(a);
		tryLeasePlayer(a);
		publishBuys(a);
		changed();
	}

	private boolean tryLeasePlayer(AccountRuntime a)
	{
		if (a.player == null || a.fileAtLogin != null && primary)
		{
			return false;
		}
		try
		{
			boolean ok = a.player.tryLease(() -> consumeUnlessSettling(a), new InboxFactLog.Direct()
			{
				@Override
				public boolean journal(List<AccountStore.Append> batch)
				{
					return journalDirect(a, batch);
				}

				@Override
				public boolean drained()
				{
					return inboxDrained(a);
				}
			});
			if (ok)
			{
				writeOk(a);
			}
			notice(a);
			return ok;
		}
		catch (IOException | RuntimeException e)
		{
			writeFailed(a, "recording", e, true);
			return a.player != null && a.player.leased;
		}
	}

	/** Logout or switch: buffered fills go to the inbox, the lease goes; the writer journals it at once. */
	private void stopPlaying(AccountRuntime a, long now)
	{
		AccountRuntime.Player p = a.player;
		if (p == null)
		{
			return;
		}
		a.player = null;
		try
		{
			p.stop(now);
			writeOk(a);
		}
		catch (IOException | RuntimeException e)
		{
			writeFailed(a, "logout save", e, true);
		}
		if (p.live != null)
		{
			unsavedSessions.put(a.hash, p.live); // no lease, or the write failed: the next login here writes it
		}
		consumeUnlessSettling(a);
		notice(a);
	}

	/** Retries the player lease of the account logged in here; brings a degraded account back after a while. */
	private void playerWork()
	{
		String hash = loggedIn;
		AccountRuntime a = hash == null ? null : accounts.get(hash);
		if (a == null || engine.isSettling(hash))
		{
			return;
		}
		if (a.player != null && !a.player.leased)
		{
			tryLeasePlayer(a);
		}
		else if (a.player != null && !a.player.queued.isEmpty())
		{
			try
			{
				a.player.retryQueued(); // a write failed while recording: tried again until it goes through
				writeOk(a);
			}
			catch (IOException | RuntimeException e)
			{
				writeFailed(a, "recording", e, true);
			}
		}
		if (a.player != null)
		{
			try
			{
				a.player.flushDue(options.now());
			}
			catch (IOException | RuntimeException e)
			{
				writeFailed(a, "fills of a running order", e, true);
			}
		}
		if (publishWaits())
		{
			changed();
		}
	}

	/** Why the last review or rebuild of an account wasn't done ({@link Notice.Kind#NOT_CALCULATED}), by hash. */
	private final Map<String, String> notCalculated = new ConcurrentHashMap<>();

	/** What the player asked for wasn't done: nobody waits for the answer, so the sidebar says it. Null: it was done. */
	private void said(String hash, Throwable e)
	{
		Throwable why = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
		if (why == null)
		{
			notCalculated.remove(hash);
		}
		else
		{
			notCalculated.put(hash, why instanceof IllegalStateException && why.getMessage() != null ? why.getMessage() : NO_ACCESS);
		}
		engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a != null)
			{
				notice(a);
			}
			return null;
		});
	}

	/** Recomputes what the sidebar shows about an account's storage. Ledger thread. */
	private void notice(AccountRuntime a)
	{
		String name = a.displayName();
		Notice n = null;
		if (a.store.isReadOnly())
		{
			n = new Notice(a.hash, name, Notice.Kind.NEWER_VERSION, 0, null);
		}
		else if (a.writeFailures > 0)
		{
			n = new Notice(a.hash, name, Notice.Kind.WRITE_FAILING, a.writeFailures, a.lastWriteError);
		}
		else if (a.player != null && !a.player.leased && options.now() - a.player.loginAt >= PLAYER_WAIT_NOTICE_MS)
		{
			n = new Notice(a.hash, name, Notice.Kind.FOLLOWER, a.player.queued.size(), null);
		}
		else
		{
			int pending = a.v1.pendingDeletions().size();
			JsonObject v1 = a.store.state().v1();
			if (pending > 0)
			{
				n = new Notice(a.hash, name, Notice.Kind.DELETIONS_PENDING, pending, a.v1.fileName());
			}
			else if (notCalculated.containsKey(a.hash))
			{
				n = new Notice(a.hash, name, Notice.Kind.NOT_CALCULATED, 0, notCalculated.get(a.hash));
			}
			else if (v1 != null && v1.has(V1Sync.SHRANK_AT))
			{
				n = new Notice(a.hash, name, Notice.Kind.ONE_X_FILE_SHRANK, 0, a.v1.fileName());
			}
			else if (a.store.state().section("migration").has(CHOICES_LOST))
			{
				n = new Notice(a.hash, name, Notice.Kind.CHOICES_LOST, a.store.state().section("migration").get(CHOICES_LOST).getAsLong(), null);
			}
			else if (v1 != null && v1.has(ONE_X_SAVED) && !v1.has(ONE_X_NOTICE_DONE))
			{
				n = new Notice(a.hash, name, Notice.Kind.ONE_X_SAVED, 0, a.v1.fileName());
			}
			else if (!othersHistory.isEmpty() && hasItsHistory(a) != null)
			{
				n = new Notice(a.hash, name, Notice.Kind.HISTORY_ELSEWHERE, 0, hasItsHistory(a));
			}
		}
		Notice before = n == null ? notices.remove(a.hash) : notices.put(a.hash, n);
		if (!java.util.Objects.equals(before, n))
		{
			changed();
		}
	}

	/** The accounts open here with their 1.x file ("" without one). Any thread. */
	Map<String, String> v1FilesByAccount()
	{
		Map<String, String> out = new HashMap<>();
		for (MigrationStatus s : statuses.values())
		{
			if (s.isOpen() && s.getAccountHash() != null && s.getState() != MigrationStatus.State.FAILED)
			{
				out.put(s.getAccountHash(), s.getV1File() == null ? "" : s.getV1File());
			}
		}
		return out;
	}

	/** What the sidebar shows about storage, per account (any thread). */
	public List<Notice> notices()
	{
		return new ArrayList<>(notices.values());
	}

	/**
	 * A write failed (ledger thread): logged, counted and shown. Nothing is lost: player side, the offers stay queued
	 * in memory (and in the player's queue file when it can) and are retried every fast tick; writer side, the inbox
	 * keeps them and the writer retries. 1.x no longer takes an account over (its file is frozen).
	 */
	private void writeFailed(AccountRuntime a, String what, Throwable e, boolean playerSide)
	{
		log.warn("account {}: {} couldn't be saved; it stays where it is and is retried", a.hash, what, e);
		host.metrics().invariant(M_WRITE, false);
		if (a.writeFailed(e) && playerSide)
		{
			log.warn("account {}: saving failed {} times in a row; still retried", a.hash, a.writeFailures);
		}
		notice(a);
	}

	/** Something of the account was saved. What couldn't be is still said while it waits: that was another file, or another order. */
	private void writeOk(AccountRuntime a)
	{
		boolean waits = a.inboxFailing || a.player != null && a.player.leased && a.player.coalescer.failing();
		if (!waits && (a.writeFailures > 0 || a.lastWriteError != null))
		{
			a.writeOk();
			notice(a);
		}
	}

	// ================================================================== backups (review M14)

	/** An automatic backup of an account before something replaces its history (ledger thread; never blocks it). Null: it failed. */
	private Filepath backup(AccountRuntime a, String reason)
	{
		try
		{
			return com.flippingutilities.v2.storage.export.RollingBackups.journal(profile, a.hash, reason);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("automatic backup of {} ({}) failed", a.hash, reason, e);
			host.metrics().invariant(M_WRITE, false);
			return null;
		}
	}

	/**
	 * The backup of what a restore replaces. Refused when it can't be written. Null when that history can't be read: the
	 * restore is what helps then, and the folder it sets aside keeps every byte there is.
	 */
	private Filepath backupBeforeRestore(AccountRuntime a)
	{
		Filepath f = backup(a, com.flippingutilities.v2.storage.export.RollingBackups.BEFORE_RESTORE);
		if (f == null && reads(a))
		{
			throw new IllegalStateException("What you have now couldn't be backed up, so nothing changed. Is the disk full?");
		}
		return f;
	}

	/** Whether an account's whole history can be read, told by a backup that is written nowhere. */
	private boolean reads(AccountRuntime a)
	{
		try
		{
			com.flippingutilities.v2.storage.export.BackupService.backup(profile, Collections.singletonList(a.hash),
				java.io.OutputStream.nullOutputStream());
			return true;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: its history can't be read, it is restored without a backup of it", a.hash, e);
			return false;
		}
	}

	/** Data page "Back up…" of one account. */
	public CompletableFuture<com.flippingutilities.v2.storage.export.BackupService.Summary> backupTo(String hash, Filepath file)
	{
		return backupTo(Collections.singletonList(hash), file);
	}

	/** Every buffered fill is journaled first, then the accounts are written to one {@code file}. */
	public CompletableFuture<com.flippingutilities.v2.storage.export.BackupService.Summary> backupTo(List<String> hashes, Filepath file)
	{
		List<String> all = new ArrayList<>(hashes);
		return engine.submit(() ->
		{
			acquirePrimary();
			for (String hash : all)
			{
				AccountRuntime a = accounts.get(hash);
				if (a == null)
				{
					throw new IllegalStateException(NOT_OPEN);
				}
				if (a.player != null && a.player.leased)
				{
					a.player.coalescer.flushAll();
				}
				consumeInbox(a);
			}
			// written in place (a chosen file may sit at the root of what the chooser grants); an interrupted backup
			// has no end line, and the restore refuses it
			try (java.io.OutputStream out = file.openOutputStream())
			{
				return com.flippingutilities.v2.storage.export.BackupService.backup(profile, all, out);
			}
		});
	}

	/** A backup 2.0 took by itself before it replaced or removed an account's history. */
	@lombok.Value
	public static class AutomaticBackup
	{
		Filepath file;
		/** Why: "before-restore", "before-delete"... */
		String reason;
		long at;
	}

	/** Those of an account that can be restored, newest first. Reads the backups folder: any thread but the EDT. */
	public List<AutomaticBackup> automaticBackups(String hash) throws IOException
	{
		List<AutomaticBackup> out = new ArrayList<>();
		for (Filepath f : com.flippingutilities.v2.storage.export.RollingBackups.list(profile, hash))
		{
			String name = f.getFileName();
			int dash = name.lastIndexOf('-');
			// the copies of the 1.x file (.json.gz) aren't journals
			if (name.endsWith(".jsonl.gz") && dash > hash.length())
			{
				out.add(new AutomaticBackup(f, name.substring(hash.length() + 1, dash),
					com.flippingutilities.v2.storage.export.RollingBackups.stamp(name)));
			}
		}
		return out;
	}

	/** Reads and checks a backup without changing anything (restore preview; any thread but the EDT). */
	public static com.flippingutilities.v2.storage.export.BackupService.Summary inspectBackup(Filepath file) throws IOException
	{
		return com.flippingutilities.v2.storage.export.BackupService.inspect(
			() -> com.flippingutilities.v2.storage.export.RollingBackups.open(file));
	}

	/** How often a backup of the account was restored since the start. */
	private final Map<String, Integer> restores = new ConcurrentHashMap<>();

	int restores(String hash)
	{
		return restores.getOrDefault(hash, 0);
	}

	/**
	 * Data screen "Restore…" of an upgraded account held here: a backup of the current history is taken, the account
	 * is replaced by the backup's (the old folder is kept aside), then reopened: what 1.x saved into the (frozen) v1
	 * file since the backup is imported again (no deletions inferred). The v1 file itself isn't written.
	 */
	public CompletableFuture<com.flippingutilities.v2.storage.export.BackupService.Summary> restoreFrom(String hash, Filepath file)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				throw new IllegalStateException(NOT_OPEN);
			}
			acquirePrimary();
			com.flippingutilities.v2.storage.export.BackupService.StreamSource src =
				() -> com.flippingutilities.v2.storage.export.RollingBackups.open(file);
			com.flippingutilities.v2.storage.export.BackupService.Summary holds = com.flippingutilities.v2.storage.export.BackupService.inspect(src);
			if (!holds.accounts.contains(hash))
			{
				throw new IllegalStateException("This backup is of another account");
			}
			JsonObject claim = a.store.state().claim();
			if (claim != null && !claim.get("file").getAsString().equals(holds.claims.get(hash)))
			{
				// the file's trades would be imported again right away, and the restore would do nothing the player asked for
				throw new IllegalStateException("This backup is from before the history of " + withoutJson(claim.get("file").getAsString())
					+ " was added to this account. Nothing changed. Take that history out first, or restore a newer backup.");
			}
			if (claim == null && holds.claims.containsKey(hash))
			{
				// that file is offered to every account again, or another one has it by now: its trades would count twice
				String of = holds.claims.get(hash);
				throw new IllegalStateException("This backup contains the history of " + withoutJson(of) + (GivenBack.has(a.store.state(), of)
					? ", which was taken out of this account. Nothing changed. Add that history again first."
					: ", which this account doesn't have here. Nothing changed. Add that history first."));
			}
			boolean wasPlaying = a.player != null;
			stopPlaying(a, options.now());
			Set<String> linked = engine.journalsOf(hash);
			List<StoredRecord> owed = GivenBack.owed(a.store);
			boolean onSite = LedgerSync.hadIt(a.store.state().section(LedgerSync.SECTION));
			Filepath[] before = {null};
			com.flippingutilities.v2.storage.export.BackupService.Summary[] s = {null};
			try
			{
				before[0] = backupBeforeRestore(a);
				String backedUp = before[0] == null ? null : journalEnds(a);
				engine.flush().join();
				folderOperation(a, () ->
				{
					Filepath first = before[0];
					Filepath again = first == null || backedUp.equals(journalEnds(a)) ? null : backupBeforeRestore(a);
					if (again != null)
					{
						// another client handed over its last fills meanwhile: the way back has them too
						before[0] = again;
						if (!again.getFileName().equals(first.getFileName()))
						{
							try
							{
								first.deleteIfExists();
							}
							catch (IOException e)
							{
								log.info("the backup {} is in use and stays next to the one that replaces it", first.getFileName(), e);
							}
						}
					}
					a.close();
					s[0] = com.flippingutilities.v2.storage.export.BackupService.restore(profile, src, Collections.singleton(hash), (state, to) ->
					{
						for (StoredRecord o : owed)
						{
							to.add(o.getRecord(), o.getArrivedAt(), o.getItems());
						}
						if (!owed.isEmpty())
						{
							LedgerSync.givesBack(state.section(LedgerSync.SECTION), onSite);
						}
					});
					String aside = s[0].keptAside.get(hash);
					if (aside != null)
					{
						Filepath was = profile.accountsDir().joinSegment(aside);
						try
						{
							carrySession(was, profile.accountsDir().joinSegment(hash));
						}
						catch (IOException e)
						{
							// without it, an order that filled while logged out would look like one nobody ever saw
							inItsPlaceAgain(hash, was);
							throw e;
						}
					}
				});
			}
			catch (IOException e)
			{
				log.warn("restore of {} failed", hash, e);
				throw new IllegalStateException(asideOnly(hash) ? AWAY : HELD, e);
			}
			finally
			{
				if (asideOnly(hash))
				{
					goneAside(hash);
				}
				else
				{
					// restored or not (a failed restore puts the old folder back), the account is opened again, still
					// written here (review N2: no other client can take it meanwhile, only the writer holds account leases)
					reopen(hash, wasPlaying, linked);
					restores.merge(hash, 1, Integer::sum);
					// (the backup can lack trades of the files it took in: they are looked at again)
					a.store.state().tookIn().keySet().forEach(f -> attached.removeIf(k -> k.startsWith(f + "|")));
				}
			}
			cleanUpLater();
			s[0].before = before[0];
			return s[0];
		});
	}

	/**
	 * The trades 1.x removed from an account's v1 file, waiting for the user (review m3), with the transactions each
	 * one counts in (not voided).
	 */
	@lombok.Value
	public static class PendingDeletions
	{
		/** Oldest first. */
		List<TradeRecord> trades;
		/** trade id -> ids of the transactions it counts in. */
		Map<String, List<String>> uses;
		/** transaction id -> its profit (0 when unknown). */
		Map<String, Long> profit;
	}

	public CompletableFuture<PendingDeletions> pendingDeletions(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			Map<String, TradeRecord> trades = a == null ? Collections.emptyMap() : a.v1.pendingDeletionTrades();
			Map<String, List<String>> uses = new HashMap<>();
			Map<String, Long> profit = new HashMap<>();
			if (!trades.isEmpty())
			{
				// (another account's sale can use one of these buys)
				com.flippingutilities.v2.ledger.LiveTransactions<com.flippingutilities.v2.model.TransactionRecord> txs =
					new com.flippingutilities.v2.ledger.LiveTransactions<>();
				for (String journal : engine.journalsOf(hash))
				{
					ledgerStore().loadAll(journal, e -> txs.add(e.getRecord(), e.getRecord() instanceof com.flippingutilities.v2.model.TransactionRecord
						? (com.flippingutilities.v2.model.TransactionRecord) e.getRecord() : null));
				}
				for (com.flippingutilities.v2.model.TransactionRecord x : txs.all())
				{
					java.util.Set<String> mine = new java.util.HashSet<>();
					for (List<com.flippingutilities.v2.model.Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
					{
						for (com.flippingutilities.v2.model.Leg l : legs)
						{
							String id = tradeOfRef(l.getRef());
							if (id != null && trades.containsKey(id))
							{
								mine.add(id);
							}
						}
					}
					for (String id : mine)
					{
						uses.computeIfAbsent(id, k -> new ArrayList<>()).add(x.getId());
						profit.put(x.getId(), x.getProfit() == null ? 0L : x.getProfit());
					}
				}
			}
			List<TradeRecord> list = new ArrayList<>(trades.values());
			list.sort(java.util.Comparator.comparingLong(TradeRecord::getUpdatedAt));
			return new PendingDeletions(list, uses, profit);
		});
	}

	/** The trade id of a fill reference ({@code f:<trade>:<seq>}, aliases folded in), or null. */
	static String tradeOfRef(String ref)
	{
		if (ref == null || !ref.startsWith("f:"))
		{
			return null;
		}
		int end = ref.lastIndexOf(':');
		if (end <= 2)
		{
			return null;
		}
		String id = ref.substring(2, end);
		int alias = id.indexOf(com.flippingutilities.v2.storage.fills.FillCoalescer.ALIAS_SEPARATOR);
		return alias < 0 ? id : id.substring(0, alias);
	}

	/**
	 * The user's decision on the held deletions, trade by trade: those in {@code delete} are deleted in 2.0 too (a
	 * backup is taken first), the others are kept (in 2.0; the frozen v1 file gets them back only through
	 * {@link #writeV1Copy}). Returns {deleted, kept}.
	 */
	public CompletableFuture<int[]> resolvePendingDeletions(String hash, java.util.Set<String> delete)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				return new int[2];
			}
			acquirePrimary();
			if (!delete.isEmpty())
			{
				backup(a, "before-deletions");
			}
			int[] n = a.v1.resolvePendingDeletions(delete);
			notice(a);
			return n;
		});
	}

	/** All the held deletions of an account at once: deleted in 2.0 too ({@code apply}), or kept. */
	public CompletableFuture<Integer> resolvePendingDeletions(String hash, boolean apply)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				return 0;
			}
			acquirePrimary();
			if (apply)
			{
				backup(a, "before-deletions");
			}
			int n = apply ? a.v1.applyPendingDeletions() : a.v1.keepPendingDeletions();
			notice(a);
			return n;
		});
	}

	/** The account's folder isn't in its place, and opening it would make an empty one there. Any thread. */
	public boolean folderAway(String hash)
	{
		return away.contains(hash) || heldAside.containsKey(hash);
	}

	private AccountRuntime open(String hash) throws IOException
	{
		away.remove(hash);
		olderPrices.forget(hash);
		AccountRuntime a = new AccountRuntime(hash, profile.account(hash), profile.gameRoot(), host.gson());
		a.preAccount = pre;
		a.slotTrades = () -> engine.slotTrades(hash);
		a.siteHasMore = trade -> pulling || LedgerSync.fillsComing(a.store.state(), trade);
		a.partsOf = new com.flippingutilities.v2.unresolved.RecipeIndex(host::recipeCatalog)::inputsOf;
		a.mayFold = () -> mayFold(hash);
		a.fileWaits = () -> unread.contains(hash);
		a.v1.setNames(new V1Sync.Names()
		{
			@Override
			public boolean taken(String file) throws IOException
			{
				return V1Files.linkedToAnother(profile, hash, file) != null;
			}

			@Override
			public boolean anothers(String file) throws IOException
			{
				return V1Files.isAnothers(profile, hash, file);
			}
		});
		return a;
	}

	/** Ledger-thread time of the last observed offer (tests, benchmarks). */
	long lastObserveNanos()
	{
		return lastObserveNanos;
	}

	private volatile long lastObserveNanos;

	public CompletableFuture<Void> ready()
	{
		return ready;
	}

	/**
	 * Every v1 file not linked to an account yet is upgraded (the logged-in account's first), or waits for its
	 * account's login when it doesn't record its account id. A file of an account already upgraded here (1.x saved it
	 * under another name) is imported into it ({@link #attachNow}). Writer, ledger thread.
	 */
	private void scanFiles() throws IOException
	{
		boolean any = false;
		for (String hash : new ArrayList<>(leftUnfinished))
		{
			if (!converting.contains(hash) && !accounts.containsKey(hash))
			{
				setAsideUnfinished(hash);
			}
		}
		for (V1Files.Candidate c : V1Files.scan(profile))
		{
			String file = c.getFile();
			if (c.isClaimed() || beingClaimed.contains(file) || deletedV1(file) || c.getTakenBy() != null && savedAgain(c) || heldAside.containsValue(file) || c.getAccountId() != null && heldAside.containsKey(c.getAccountId()))
			{
				continue;
			}
			// (a login that brought it in says more than RuneLite's list of names)
			String in = c.getAccountId() == null || c.isByName() ? broughtIn.get(file) : null;
			String id = in == null ? ownerOf(c) : null, whose = in == null ? id : in;
			AccountRuntime owner = whose == null ? null : accounts.get(whose);
			if (owner != null && !GivenBack.has(owner.store.state(), file) && owner.v1.fileName() != null && !converting.contains(owner.hash))
			{
				MigrationStatus st = statuses.get(file);
				if ((st == null || st.getState() == MigrationStatus.State.FAILED) && !isAttached(file))
				{
					if (leftWaits(owner, file) && !leftMayBeRecorded(owner))
					{
						askThenFold(); // that comes first, as for its own file: looked at again when it is done
						continue;
					}
					attachNow(file, owner, c.getDisplayName());
					any = true;
				}
				continue;
			}
			MigrationStatus known = statuses.get(file);
			if (known != null)
			{
				if (id != null && known.getAccountHash() == null && known.getState() == MigrationStatus.State.WAITING)
				{
					// RuneLite got to know the character since
					waiting.values().remove(file);
					byName.add(file);
					upgradeFor(file, id, c.getDisplayName(), () ->
					{
						// (no login: one that comes does what is left)
					});
					any = true;
				}
				continue;
			}
			if (id != null && c.isByName())
			{
				byName.add(file);
			}
			MigrationStatus s = MigrationStatus.queued(id, c.getDisplayName(), file);
			statuses.put(file, s);
			if (id == null)
			{
				waiting.put(c.getDisplayName().toLowerCase(java.util.Locale.ROOT), file);
			}
			queueUpgrade(file);
			any = true;
		}
		if (any)
		{
			changed();
		}
	}

	private static Set<String> keysOf(Set<String> names)
	{
		return names.stream().map(V2Runtime::nameKey).collect(java.util.stream.Collectors.toCollection(java.util.TreeSet::new));
	}

	/** A name as {@link Host#characters} has it. */
	public static String nameKey(String name)
	{
		return name.replace('\u00A0', ' ').toLowerCase(java.util.Locale.ROOT);
	}

	/** The one character RuneLite knows by this name, unless a login said that somebody else has it now. Any thread. */
	private synchronized String characterNamed(String name)
	{
		long now = System.currentTimeMillis();
		if (now - charactersAt > CHARACTERS_MS || now < charactersAt)
		{
			charactersAt = now;
			try
			{
				characters = host.characters();
			}
			catch (RuntimeException e)
			{
				characters = Collections.emptyMap();
				log.debug("couldn't read RuneLite's characters", e);
			}
		}
		Set<String> ids = characters.getOrDefault(nameKey(name), Collections.emptySet());
		String seen = namesSeen.get(nameKey(name));
		return ids.size() == 1 && (seen == null || ids.contains(seen)) ? ids.iterator().next() : null;
	}

	/**
	 * Whose the file is, as far as that is known without its login. One known by its name alone doesn't bring a deleted account
	 * back, and joins one that has a 1.x file of its own only at the login, as any file without an account id. Ledger thread.
	 */
	private String ownerOf(V1Files.Candidate c) throws IOException
	{
		String id = c.getAccountId();
		if (id == null || !c.isByName())
		{
			return id;
		}
		if (othersAlready.contains(c.getFile()))
		{
			return null;
		}
		AccountRuntime a = accounts.get(id);
		return isDeletedHere(id) || heldAside.containsKey(id) || a != null && (a.v1.fileName() != null || GivenBack.has(a.store.state(), c.getFile()))
			? null : id;
	}

	/**
	 * A file of the name one was taken in under ({@link #claim}, {@link #attachNow}), saved since: by a 1.x client that had it open, usually.
	 * What is new in it is that account's too, and it is offered to no other, where its trades would count again. Without any trade of that
	 * account it is somebody else's, who has the name now.
	 *
	 * @return false: somebody else's
	 */
	private boolean savedAgain(V1Files.Candidate c)
	{
		String key = attachKey(c.getFile());
		if (somebodyElses.contains(key))
		{
			return false;
		}
		AccountRuntime a = accounts.get(c.getTakenBy());
		if (a == null || converting.contains(a.hash) || a.store.isReadOnly() || !a.store.holdsLease() || isAttached(c.getFile()))
		{
			return true;
		}
		try
		{
			if (!hasItsTrades(a, c.getFile()))
			{
				return false;
			}
			if (leftWaits(a, c.getFile()) && !leftMayBeRecorded(a))
			{
				askThenFold();
				return true;
			}
			attachAgain(c.getFile(), a, c.getDisplayName());
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("{} can't be read now (1.x may be saving it): looked at again in a minute", c.getFile(), e);
		}
		return true;
	}

	/** The file, of a name the account took one in under, is still the account's as it is now, and not of who has the name since. */
	private boolean hasItsTrades(AccountRuntime a, String file) throws IOException
	{
		String key = attachKey(file);
		if (somebodyElses.contains(key))
		{
			return false;
		}
		JsonObject claim = a.store.state().claim();
		boolean claimed = claim != null && file.equals(claim.get("file").getAsString());
		boolean its;
		try
		{
			its = claimed ? !V1Archive.has(profile.gameRoot(), a.hash, a.v1.fileName())
				|| V1BackupFile.share(V1Archive.source(profile.gameRoot(), a.hash, a.v1.fileName()), V1Source.file(profile, file))
				: a.v1.hasSomeOf(V1Source.file(profile, file));
		}
		catch (IOException | RuntimeException e)
		{
			isDamaged(file); // (looked at again when it changes, not every minute)
			throw e;
		}
		if (!its)
		{
			somebodyElses.add(key);
			return false;
		}
		return true;
	}

	/** {@link #attachNow}, also of a file the account took over with {@link #claim}: as it is now, that one is in its history. */
	private void attachAgain(String file, AccountRuntime a, String name)
	{
		try
		{
			JsonObject seen = new JsonObject();
			Claims.read(seen, profile.gameRoot().joinSegment(file));
			JsonObject claim = a.store.state().claim();
			if (attachNow(file, a, name) && claim != null && file.equals(claim.get("file").getAsString()))
			{
				seen.entrySet().forEach(e -> a.store.state().claim().add(e.getKey(), e.getValue()));
				a.store.saveState();
			}
		}
		catch (IOException e)
		{
			log.debug("{} can't be read now (1.x may be saving it): looked at again in a minute", file, e);
			broughtIn.put(file, a.hash);
			unread.add(a.hash);
		}
	}

	/** The 1.x files the writer hasn't upgraded, for {@link #statuses()} of a client that doesn't write. Ledger thread. */
	private void listUnclaimed()
	{
		lastUnclaimed = System.currentTimeMillis();
		Map<String, MigrationStatus> found = new LinkedHashMap<>();
		try
		{
			for (V1Files.Candidate c : V1Files.scan(profile))
			{
				String name = c.getDisplayName();
				// one whose account is here already is that account's, saved under another name
				if (!c.isClaimed() && c.getTakenBy() == null && !deletedV1(c.getFile()) && name.equals(V1Files.withoutEarlier(name))
					&& (c.getAccountId() == null || c.isByName() || !accounts.containsKey(c.getAccountId())))
				{
					found.put(c.getFile(), MigrationStatus.queued(ownerOf(c), name, c.getFile()).waiting().withElsewhere(true));
				}
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("couldn't list the 1.x files", e);
			return;
		}
		if (!found.equals(unclaimed))
		{
			unclaimed = found;
			changed();
		}
	}

	/**
	 * Minute timer: the player's buffered fills and heartbeat; the writer's scan for new v1 files (a 1.x client saved
	 * an account under another name), sealing (daily) and engine state.
	 */
	private void tick()
	{
		if (closed)
		{
			return;
		}
		try
		{
			tickWork().whenComplete((v, e) -> logged("the minute's saves", e));
		}
		catch (RuntimeException stopped)
		{
			log.debug("stopping: no more ticks", stopped);
		}
	}

	/** Work nobody waits for: without this its failure would be known to nobody. */
	private static void logged(String what, Throwable e)
	{
		if (e != null)
		{
			log.warn("{} failed", what, e);
		}
	}

	/** RuneLite's list is read again at the next look (tests change it). */
	synchronized void forgetCharactersForTest()
	{
		charactersAt = 0;
	}

	CompletableFuture<Void> scanFilesForTest()
	{
		return engine.submit(() ->
		{
			scanFiles();
			return null;
		});
	}

	/** One minute tick now (tests call it instead of waiting for the timer). */
	CompletableFuture<Void> tickNow()
	{
		return tickWork();
	}

	/** The next fast tick checks the v1 files at once instead of within 2 s (tests). */
	void checkV1Soon()
	{
		lastV1Check = 0;
	}

	private CompletableFuture<Void> tickWork()
	{
		return engine.submit(() ->
		{
			long now = options.now();
			String hash = loggedIn;
			AccountRuntime played = hash == null ? null : accounts.get(hash);
			if (played != null && played.player != null && played.player.leased)
			{
				try
				{
					// a hard exit (crash, killed) leaves no logout time: offline fills are bounded by this instead
					played.player.heartbeat(now);
					writeOk(played);
				}
				catch (IOException | RuntimeException e)
				{
					writeFailed(played, "periodic save", e, true);
				}
			}
			if (!primary)
			{
				return null;
			}
			if (now - lastFileScan >= FILE_SCAN_MS)
			{
				lastFileScan = now;
				new ArrayList<>(accounts.values()).forEach(this::settleGivenBack);
				try
				{
					scanFiles();
				}
				catch (IOException | RuntimeException e)
				{
					log.debug("couldn't look for new 1.x files; retried", e);
				}
			}
			boolean sealsLeft = false;
			for (AccountRuntime a : new ArrayList<>(accounts.values()))
			{
				try
				{
					if (now - lastSeal >= SEAL_MS && !sealsLeft && !a.sealDue(SEAL_BUDGET_NANOS))
					{
						sealsLeft = true; // the rest next tick: a trade doesn't wait for years of months at once
					}
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("sealing account {} failed; retried tomorrow", a.hash, e);
				}
			}
			if (now - lastSeal >= SEAL_MS && !sealsLeft)
			{
				lastSeal = now;
			}
			bringBackAside();
			nameAccounts();
			if (now - lastEngineFlush >= ENGINE_FLUSH_MS)
			{
				lastEngineFlush = now;
				engine.flush().join();
			}
			if (now - lastCleanup >= CLEANUP_MS)
			{
				cleanUpLater();
			}
			return null;
		});
	}

	/** Shutdown: fills and the engine's state are saved (the v1 files stay as they are: frozen). */
	@Override
	public void close()
	{
		close(2 * 60_000);
	}

	/** Tests: it lets go as soon as the ledger thread is free. */
	boolean isClosing()
	{
		return closed;
	}

	private final java.util.concurrent.atomic.AtomicBoolean closing = new java.util.concurrent.atomic.AtomicBoolean();
	private final CompletableFuture<Void> closedDone = new CompletableFuture<>();

	/**
	 * Saves and stops, waiting at most {@code timeoutMs} for the ledger thread (exit paths can't wait for ever: the
	 * client exits anyway). A second call (the exit hook while the plugin is stopping) waits for the first.
	 */
	public void close(long timeoutMs)
	{
		if (!closing.compareAndSet(false, true))
		{
			try
			{
				closedDone.get(timeoutMs, TimeUnit.MILLISECONDS);
			}
			catch (Exception e)
			{
				log.debug("waiting for 2.0 to stop", e);
			}
			return;
		}
		closed = true;
		try
		{
			removeExitHook();
			if (tick != null)
			{
				tick.cancel(false);
			}
			if (fastTick != null)
			{
				fastTick.cancel(false);
			}
			migrationThread.shutdownNow();
			try
			{
				engine.submit(() ->
				{
					long now = options.now();
					for (AccountRuntime a : accounts.values())
					{
						if (a.player != null)
						{
							a.player.close(now);
							a.player = null;
						}
					}
					deleteClientLogin();
					if (primary)
					{
						// what the players recorded, then the engine's state
						consumeInboxes();
						try
						{
							engine.flush().join();
						}
						catch (RuntimeException e)
						{
							log.warn("saving the ledger's state on shutdown failed (rebuilt at the next start)", e);
						}
						if (seqDirty)
						{
							bumpSeq();
						}
					}
					for (AccountRuntime a : accounts.values())
					{
						a.close();
					}
					synchronized (roleLock)
					{
						primary = false;
					}
					if (primaryLock != null)
					{
						primaryLock.releaseLease(this);
						primaryLock.close();
						primaryLock = null;
					}
					accounts.clear();
					return null;
				}).get(timeoutMs, TimeUnit.MILLISECONDS);
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
				log.warn("2.0 shutdown interrupted", e);
			}
			catch (Exception e)
			{
				log.warn("2.0 shutdown didn't finish cleanly", e);
			}
			engine.close();
			try
			{
				// a cleanup stops between two files: nothing moves here once this returns. What takes longer isn't waited for
				if (!migrationThread.awaitTermination(CLEANUP_STOPS_MS, TimeUnit.MILLISECONDS))
				{
					log.debug("the background work is still stopping");
				}
			}
			catch (InterruptedException e)
			{
				Thread.currentThread().interrupt();
			}
			profile.close();
		}
		finally
		{
			closedDone.complete(null);
		}
	}

	private void removeExitHook()
	{
		Thread t = exitHook;
		exitHook = null;
		if (t != null && t != Thread.currentThread())
		{
			try
			{
				Runtime.getRuntime().removeShutdownHook(t);
			}
			catch (IllegalStateException | SecurityException e)
			{
				// the JVM is exiting: the hook runs and waits for this close
			}
		}
	}

	/**
	 * Test hook: the process dies now. Leases go (the OS drops them), nothing is saved (no fills, v1 files or engine
	 * state), and the engine's thread stops.
	 */
	void crashForTest()
	{
		closed = true;
		closing.set(true);
		removeExitHook();
		if (tick != null)
		{
			tick.cancel(false);
		}
		if (fastTick != null)
		{
			fastTick.cancel(false);
		}
		migrationThread.shutdownNow();
		try
		{
			engine.submit(() ->
			{
				for (AccountRuntime a : accounts.values())
				{
					a.store.crashForTest();
				}
				accounts.clear();
				if (loginLock != null)
				{
					loginLock.dropForTest(this);
					loginLock.close();
					loginLock = null;
				}
				if (primaryLock != null)
				{
					primaryLock.dropForTest(this);
					primaryLock.close();
					primaryLock = null;
				}
				primary = false;
				return null;
			}).get(30, TimeUnit.SECONDS);
		}
		catch (Exception e)
		{
			log.warn("crash hook", e);
		}
		engine.abandonForTest();
		profile.close();
		closedDone.complete(null);
	}

	// ================================================================== live events

	/**
	 * Login (client thread): the account's history is opened and records here. A v1 file waiting for this login is
	 * upgraded; an account with neither a history nor a v1 file (a brand-new account) gets an empty one.
	 */
	public void onLogin(String hash, String displayName, long loginAt)
	{
		if (hash == null)
		{
			return;
		}
		loggedIn = hash;
		loggedInName = displayName;
		long at = options.now();
		loggedInAt = at;
		buyWaits.login(hash, loginAt);
		OtherPcs others = otherPcs;
		// one that isn't synced here has nothing to wait for
		CompletableFuture<?> pull = others == null || leftOut.contains(hash) ? null : others.pull();
		engine.submit(() ->
		{
			waitForOtherPcs(hash, pull);
			writeClientLogin(hash, displayName);
			// the account logged in here records here (into its inbox, once its player lease is free)
			AccountRuntime a = accounts.get(hash);
			if (a != null)
			{
				playAtLogin(a, displayName, loginAt);
			}
			loginSeen(hash, displayName, at, Login.NOW);
			return a == null ? null : a.v1Name;
		}).whenComplete((v1Name, e) ->
		{
			if (e != null)
			{
				log.warn("couldn't start recording account {} at login", hash, e);
			}
			else if (v1Name != null && displayName != null && !v1Name.equals(displayName))
			{
				renamed(hash, v1Name, displayName).whenComplete((moved, x) -> failed(hash, "rename of its 1.x file", x));
			}
		});
		changed();
	}

	/** The player's offers are recorded in this account from now on, after a 1.x file this login brings in. */
	private void playAtLogin(AccountRuntime a, String displayName, long loginAt)
	{
		takeFileAtLogin(a, displayName);
		startPlaying(a, loginAt);
		if (a.fileAtLogin != null)
		{
			catchUpUnsettled();
		}
	}

	/**
	 * {@link AccountRuntime#fileAtLogin}: one that waits for a login under its name, or one of that name the account took in before, that
	 * 1.x saved since. (One that is being read now takes the usual way.)
	 */
	private void takeFileAtLogin(AccountRuntime a, String displayName)
	{
		String name = displayName == null ? null : displayName.toLowerCase(java.util.Locale.ROOT);
		String file = name == null || !primary || closed ? null : waiting.get(name);
		if (file != null && (GivenBack.has(a.store.state(), file) || isOthersHistory(file, a.hash)))
		{
			return; // that one stays for the account it is of, or whose trades they are
		}
		MigrationStatus s = file == null ? null : statuses.get(file);
		boolean failed = s != null && s.getState() == MigrationStatus.State.FAILED; // when 2.0 looked into it, at its start
		if (failed && a.v1.fileName() != null && isDamaged(file))
		{
			// the login says whose it is: read when 1.x saves it again
			broughtIn.put(file, a.hash);
			unread.add(a.hash);
			return;
		}
		// (another program can have held it then)
		if (!failed && (s == null || s.getState() != MigrationStatus.State.WAITING))
		{
			file = name == null || !primary || closed ? null : savedSince(a, displayName + ".json");
		}
		if (file == null || a.v1.fileName() == null || a.player != null || GivenBack.has(a.store.state(), file)
			|| converting.contains(a.hash) || suspended.containsKey(a.hash) || a.store.isReadOnly() || !a.store.holdsLease())
		{
			return;
		}
		a.fileAtLogin = file;
	}

	/** The file of this name, when the account took one in and 1.x saved it since. A deleted account's, or another holder's, isn't that. */
	private String savedSince(AccountRuntime a, String name)
	{
		for (Map.Entry<String, JsonObject> e : a.store.state().tookIn().entrySet())
		{
			Filepath f = profile.gameRoot().joinSegment(e.getKey());
			try
			{
				if (name.equalsIgnoreCase(e.getKey()) && f.exists() && !V1Files.isAsTaken(f, e.getValue()) && !isAttached(e.getKey())
					&& !deletedV1(e.getKey()) && hasItsTrades(a, e.getKey()))
				{
					return e.getKey();
				}
			}
			catch (IOException | RuntimeException x)
			{
				log.debug("{} can't be read now: looked at again in a minute", e.getKey(), x);
				unread.add(a.hash);
			}
		}
		return null;
	}

	/**
	 * An account logged in (here, or in another client: {@link #scanClientLogins}). Ledger thread; only the writer acts:
	 * its v1 file, when it waits for this login (no account id in it), is upgraded now; a file without an account id
	 * whose upgrade failed opens an empty history; an account 2.0 has nothing of gets an empty history.
	 */
	private void loginSeen(String hash, String displayName, long at, Login login)
	{
		if (!primary || closed || hash == null)
		{
			return;
		}
		if (displayName != null && login != Login.CRASHED)
		{
			namesSeen.put(nameKey(displayName), hash);
			keepWrongName(hash, displayName);
			isItsName(hash, displayName);
			try
			{
				settleName(hash, displayName);
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("account {}: couldn't settle whose its name is", hash, e);
			}
		}
		AccountRuntime known = accounts.get(hash);
		String under = displayName == null ? null : waiting.get(displayName.toLowerCase(java.util.Locale.ROOT));
		// (one it gave back stays for the account it is of; one that is being made anew gets it once that is over: playAtLogin, or this
		// again in a minute)
		boolean others = under != null && isOthersHistory(under, hash);
		String file = under == null || others || converting.contains(hash)
			|| known != null && (under.equals(known.fileAtLogin) || GivenBack.has(known.store.state(), under)) ? null
			: waiting.remove(displayName.toLowerCase(java.util.Locale.ROOT));
		if (file != null && leftOut.files().contains(file))
		{
			leftOut.set(file, false);
			offWithItsName(hash);
			leftOut.saveSoon(); // (both at once)
		}
		if (file == null && displayName != null && login != Login.CRASHED)
		{
			file = takeBack(hash, displayName);
		}
		// (upgraded: its account logged in while it was read, and the read then put it on the list once more)
		if (file != null && (statuses.get(file) == null || !statuses.get(file).isUpgraded()))
		{
			String f = file;
			upgradeFor(f, hash, displayName, () -> readAlready(f, hash, displayName, at, login));
			return;
		}
		AccountRuntime open = accounts.get(hash);
		if (open != null && open.v1.fileName() != null && !converting.contains(hash) && !suspended.containsKey(hash))
		{
			attachUnclaimed(open, displayName);
		}
		if (open != null)
		{
			named(open, login == Login.CRASHED ? null : displayName, at, login == Login.NOW);
			if (others)
			{
				notice(open);
			}
		}
		if (accounts.containsKey(hash) || converting.contains(hash) || suspended.containsKey(hash))
		{
			return;
		}
		for (Map.Entry<String, MigrationStatus> e : statuses.entrySet())
		{
			MigrationStatus s = e.getValue();
			boolean mine = !(others && e.getKey().equals(under)) && hash.equals(s.getAccountHash())
				|| (s.getAccountHash() == null && displayName != null && !others && displayName.equalsIgnoreCase(s.getDisplayName()));
			if (mine)
			{
				if (s.getState() == MigrationStatus.State.FAILED && !s.isOpen())
				{
					publish(e.getKey(), s.withIds(hash, displayName));
					failOpen(e.getKey(), hash, displayName);
				}
				return; // its v1 file is being upgraded (or waits its turn)
			}
		}
		openNew(hash, displayName);
	}

	/** A file that waited for its account is upgraded: the account is known now. {@code already}: there was nothing to upgrade. Ledger thread. */
	private void upgradeFor(String file, String hash, String displayName, Runnable already)
	{
		MigrationStatus st = statuses.get(file);
		if (st != null)
		{
			publish(file, st.withIds(hash, displayName));
		}
		upgradesFirst.add(() ->
		{
			if (staysWithTheOther(file, hash, displayName))
			{
				already.run();
				return;
			}
			Object[] choice = pendingChoices.remove(file);
			if (choice == null)
			{
				if (!upgrade(file, new String[]{hash, displayName}))
				{
					already.run();
				}
				return;
			}
			try
			{
				@SuppressWarnings("unchecked")
				Map<Integer, MigrationBuild.CarryIn> carry = (Map<Integer, MigrationBuild.CarryIn>) choice[1];
				progress(file, hash, s -> s.withIds(hash, displayName).running(0, 0, 0));
				convert(file, hash, displayName, (MigrationMode) choice[0], carry, (OldStock.Plan) choice[2],
					baselines.computeIfAbsent(file, this::load), true);
			}
			catch (Throwable e)
			{
				fail(file, hash, displayName, e);
			}
		});
		migrationThread.execute(this::nextUpgrade);
	}

	/**
	 * The file isn't upgraded for the account that logged in under its name, as another one has all of it: it goes on waiting, and the
	 * account starts with its own history. Migration thread.
	 */
	private boolean staysWithTheOther(String file, String hash, String displayName)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || s.isUpgraded() || s.getState() == MigrationStatus.State.FAILED || accounts.isEmpty())
		{
			return false;
		}
		try
		{
			String has = whoseHistory(file, hash);
			if (has == null)
			{
				return false;
			}
			log.info("{}: account {} logged in under its name, but account {} has all of its trades: it isn't added", file, hash, has);
			othersHistory.put(file, has);
			publish(file, s.ofNobody());
			waitForLogin(file, displayName);
			return true;
		}
		catch (Exception e)
		{
			log.debug("whose trades {} has can't be told now", file, e); // (its upgrade says what is wrong with it)
			return false;
		}
	}

	/** A login under the file's name doesn't bring it in: another account here has its trades. */
	private boolean isOthersHistory(String file, String hash)
	{
		String has = othersHistory.get(file);
		return has != null && !has.equals(hash) && accounts.containsKey(has);
	}

	/** The 1.x file waits for its name, but another account has its history. Any thread. */
	boolean isOthersHistory(String file)
	{
		return file != null && othersHistory.containsKey(file);
	}

	/** The name of the account that has the history 1.x saved under this account's name, or null. Ledger thread. */
	private String hasItsHistory(AccountRuntime a)
	{
		String name = a.hash.equals(loggedIn) && loggedInName != null ? loggedInName : a.displayName();
		String file = name == null ? null : waiting.get(name.toLowerCase(java.util.Locale.ROOT));
		return file == null || !isOthersHistory(file, a.hash) ? null : V1Files.withoutEarlier(accounts.get(othersHistory.get(file)).displayName());
	}

	/** The player switched this name off, whoever's it is. An account that is synced already keeps its own switch. Ledger thread. */
	private void offWithItsName(String hash)
	{
		AccountRuntime a = accounts.get(hash);
		if (a == null || !LedgerSync.isRegistered(a.store.state()))
		{
			keep(hash, true);
		}
	}

	/** The file that was being upgraded for an account is another one's ({@link #takeBack}). */
	private static final class TakenBack extends RuntimeException
	{
	}

	/** The account that plays waits for its own file: this one goes on after it ({@link #makeWay}). */
	private static final class MakesWay extends RuntimeException
	{
	}

	/**
	 * A large file takes minutes, and the player who logs in to another account shouldn't wait for it: it is put back in the queue and
	 * begun anew after theirs. Once a login, so it always gets done. Only what nobody asked for makes way. Migration thread.
	 */
	private void makeWay(String file)
	{
		String h = loggedIn;
		if (h == null || h.equals(madeWayFor) || !file.equals(upgrading))
		{
			return;
		}
		boolean waits;
		synchronized (upgradeQueue)
		{
			String next = ofLoggedIn();
			waits = next != null && !next.equals(file);
		}
		waits |= !upgradesFirst.isEmpty() && statuses.entrySet().stream().anyMatch(e -> !e.getKey().equals(file)
			&& h.equals(e.getValue().getAccountHash()) && e.getValue().getState() == MigrationStatus.State.WAITING);
		if (waits)
		{
			madeWayFor = h;
			throw new MakesWay();
		}
	}

	/**
	 * RuneLite's list gave the file of this name to another account, whose name this was before: a login says whose it is. An
	 * upgrade that didn't start, or runs, stops ({@link #progress}); returns the file then. Writer, ledger thread.
	 */
	private String takeBack(String hash, String name)
	{
		for (Map.Entry<String, MigrationStatus> e : statuses.entrySet())
		{
			String file = e.getKey();
			MigrationStatus s = e.getValue();
			if (file.equalsIgnoreCase(name + ".json") && !s.isUpgraded() && s.getAccountHash() != null && !hash.equals(s.getAccountHash())
				&& byName.remove(file))
			{
				log.info("{}: RuneLite had it as account {}'s; {} logged in under that name", file, s.getAccountHash(), hash);
				if (leftOut.contains(s.getAccountHash()))
				{
					offWithItsName(hash);
				}
				publish(file, MigrationStatus.queued(hash, name, file).withFound(s.getFound()));
				return file;
			}
		}
		return null;
	}

	/**
	 * The same, too late: the file is the other account's history already. It had the name when RuneLite last saw it, so that may well
	 * be right, but nothing of it goes to osrs.cloud unless the player says so (what went, went). Ledger thread.
	 */
	private void keepWrongName(String hash, String name)
	{
		for (AccountRuntime o : accounts.values())
		{
			JsonObject m = o.store.state().section("migration");
			if (!o.hash.equals(hash) && (name + ".json").equalsIgnoreCase(o.v1.fileName()) && m.has(AccountState.BY_NAME)
				&& !LedgerSync.isRegistered(o.store.state()) && !leftOut.contains(o.hash))
			{
				log.info("{} was upgraded as account {}'s by RuneLite's list, but {} has that name: not synced unless the player wants it",
					o.v1.fileName(), o.hash, hash);
				keep(o.hash, true);
			}
		}
	}

	/**
	 * RuneLite's list gave the file of this name to the account, and it logs in under that name: the file is its own, as after a login that
	 * came before the upgrade. If it went off by itself, as another account has the same trades ({@link #isItsOwn}), it goes on again:
	 * those trades are looked at one by one ({@link SharedTrades}). Ledger thread.
	 */
	private void isItsName(String hash, String name)
	{
		statuses.forEach((file, s) ->
		{
			if (hash.equals(s.getAccountHash()) && file.equalsIgnoreCase(name + ".json"))
			{
				byName.remove(file); // (its upgrade can still be running)
			}
		});
		AccountRuntime a = accounts.get(hash);
		if (converting.contains(hash) || suspended.containsKey(hash))
		{
			loggedInUnder.put(hash, name); // it is being made again, with what was known of its file before
			return;
		}
		loggedInUnder.remove(hash);
		if (a == null || !a.store.holdsLease())
		{
			return;
		}
		JsonObject m = a.store.state().section("migration");
		// (the name it had then: a login under another one moves the file there)
		JsonObject as = m.has(AccountState.RECORDED_AS) ? m.getAsJsonObject(AccountState.RECORDED_AS) : null;
		if (as == null ? !(name + ".json").equalsIgnoreCase(a.v1.fileName()) : !as.get("file").getAsString().equals(nameKey(name)))
		{
			return;
		}
		String own = a.store.state().own();
		if (!m.has(AccountState.BY_NAME) || AccountState.KEPT_ON.equals(own))
		{
			return;
		}
		m.remove(AccountState.BY_NAME);
		m.remove(AccountState.OWN);
		if (AccountState.OTHERS_TOO.equals(own) && leftOut.contains(hash))
		{
			log.info("account {} went off by itself and logged in under the name of its 1.x file: it is synced again", hash);
			keep(hash, false);
		}
		try
		{
			leftOut.save(); // before the note is gone that it went off by itself
			a.store.saveState();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't save that its 1.x file is its own", hash, e);
		}
	}

	/** Accounts that logged in while they were made again, and the name. Ledger thread. */
	private final Map<String, String> loggedInUnder = new HashMap<>();

	private void loggedInMeanwhile(String hash)
	{
		String name = loggedInUnder.get(hash);
		if (name != null)
		{
			isItsName(hash, name);
		}
	}

	/** What an upgrade shows, unless the file turned out to be another account's meanwhile. */
	private void progress(String file, String hash, java.util.function.UnaryOperator<MigrationStatus> to)
	{
		statuses.compute(file, (f, s) ->
		{
			if (s == null || (hash != null && s.getAccountHash() != null && !hash.equals(s.getAccountHash())))
			{
				throw new TakenBack();
			}
			return to.apply(s);
		});
		changed();
	}

	/**
	 * A login came for a file that waited for one, or was being read, and there is nothing left to upgrade: that failed, without knowing
	 * whose the file is, or the file is an account's by now. Migration thread.
	 */
	private void readAlready(String file, String hash, String name, long at, Login login)
	{
		if (closed || !primary)
		{
			return; // the client that writes the profile now sees the login too
		}
		MigrationStatus s = statuses.get(file);
		if (s != null && s.getState() == MigrationStatus.State.FAILED && !s.isOpen())
		{
			publish(file, s.withIds(hash, name));
			failedFor(file, hash, name);
			return;
		}
		engine.submit(() ->
		{
			loginSeen(hash, name, at, login);
			return null;
		}).whenComplete((v, x) -> logged("the login of " + hash, x));
	}

	/**
	 * A login says whose a name is: the name and the 1.x file under it are this account's. Another account that had the name
	 * before, and whose file is kept compressed (under its id), gives it up until its own next login. One whose file isn't
	 * compressed keeps it: that file is its own. Writer, ledger thread.
	 */
	private void settleName(String hash, String name) throws IOException
	{
		String file = name + ".json";
		for (AccountRuntime o : accounts.values())
		{
			if (!o.hash.equals(hash) && file.equalsIgnoreCase(o.v1.fileName()) && o.v1.archived() && !converting.contains(o.hash)
				&& o.store.holdsLease() && !o.store.isReadOnly())
			{
				relink(o, V1Files.earlierName(profile, o.hash, o.v1.fileName()));
				log.info("account {}: {} is account {}'s now; its own copy is kept as {}", o.hash, file, hash, o.v1.fileName());
			}
		}
	}

	/** The account's 1.x file has another name now. */
	private void relink(AccountRuntime a, String newFile) throws IOException
	{
		String was = a.v1.fileName();
		a.v1.relink(newFile);
		a.relinkName();
		MigrationStatus s = statuses.remove(was);
		if (s != null)
		{
			statuses.put(newFile, s.withIds(a.hash, a.v1Name));
		}
		changed();
	}

	/**
	 * At login of an upgraded account: a v1 file 1.x saved for it under another name while 2.0 wasn't running (a
	 * rename: the file records the account id, or has the current name) is imported now rather than at the next file
	 * scan. Files already queued (no account id: upgraded, then merged at this login) are left to that path.
	 */
	private void attachUnclaimed(AccountRuntime a, String displayName)
	{
		try
		{
			V1Files.Candidate c = V1Files.unclaimedFor(profile, a.hash, displayName == null ? "" : displayName);
			if (c == null || beingClaimed.contains(c.getFile()) || statuses.containsKey(c.getFile())
				|| GivenBack.has(a.store.state(), c.getFile()) || isAttached(c.getFile()))
			{
				return;
			}
			attachNow(c.getFile(), a, c.getDisplayName());
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("account {}: couldn't look for a renamed v1 file", a.hash, e);
		}
	}

	/**
	 * An account with no history and no v1 file here (a brand-new account, or one 1.x never saved on this profile):
	 * an empty history, recorded from now on. Writer, ledger thread.
	 */
	private void openNew(String hash, String name)
	{
		AccountRuntime a = openEmpty(hash, name);
		if (a == null)
		{
			return;
		}
		try
		{
			long now = options.now();
			JsonObject m = a.store.state().section("migration");
			m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
			m.addProperty("from", "new");
			m.addProperty(Migrator.CUTOVER, now);
			m.addProperty(V1Sync.CONFIRMED_AT, now);
			m.addProperty(V1Sync.CONFIRMED_BY_2, true);
			a.store.saveState();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't record its state; it still records", hash, e);
		}
		log.info("account {} ({}) has no history here: 2.0 starts an empty one", hash, name);
		opened(a);
	}

	/**
	 * A failed upgrade of a known account: an empty history records from now on (state {@code failed}, the v1 file
	 * stays linked, frozen, for a Retry, which rebuilds the account from it). Writer, ledger thread.
	 */
	private void failOpen(String file, String hash, String name)
	{
		AccountRuntime a = openEmpty(hash, name);
		if (a == null)
		{
			return;
		}
		try
		{
			long now = options.now();
			JsonObject m = a.store.state().section("migration");
			// frozen like every linked file (older betas stop writing one only when the state is confirmed)
			m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
			m.addProperty(UPGRADE_FAILED, true);
			if (notInPlace.remove(file))
			{
				m.addProperty(RETRY_AT_START, true);
			}
			m.addProperty(V1Sync.FROZEN_AT, now);
			m.addProperty("from", "v1");
			m.addProperty(Migrator.CUTOVER, now);
			String[] err = failures.get(file);
			if (err != null && err[0] != null)
			{
				m.addProperty("error", err[0]);
			}
			JsonObject link = a.store.state().section("v1");
			link.addProperty("file", file);
			link.addProperty("linkedAt", now);
			a.store.saveState();
			a.relinkName();
			a.v1.markSeen();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't record its failed upgrade; it still records", hash, e);
		}
		log.info("account {}: the upgrade of {} failed; 2.0 records it from an empty history until a retry", hash, file);
		opened(a);
	}

	/** An empty account folder, written here (null when it can't be: not the writer, being upgraded, ...). */
	private AccountRuntime openEmpty(String hash, String name)
	{
		synchronized (roleLock)
		{
			if (!primary || demoting || closed || hash == null || !hash.matches("[A-Za-z0-9_-]{1,64}")
				|| accounts.containsKey(hash) || converting.contains(hash) || suspended.containsKey(hash))
			{
				return null;
			}
		}
		try
		{
			if (Migrator.unfinished(profile, hash))
			{
				setAsideUnfinished(hash);
			}
			AccountRuntime a = open(hash);
			if (!a.takeWriterLease())
			{
				a.close();
				profile.closeAccount(hash);
				return null;
			}
			AccountState st = a.store.state();
			if (st.account() == null && name != null)
			{
				long now = options.now();
				st.setAccount(com.flippingutilities.v2.model.AccountRecord.builder().id(hash).game(host.game())
					.name(new com.flippingutilities.v2.model.AccountRecord.NameSince(name, now)).modifiedAt(now).build());
			}
			return a;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't open an empty history for account {}; its offers wait in .pending", hash, e);
			return null;
		}
	}

	/** How a login is known. */
	private enum Login
	{
		/** It happens now, in this client. */
		NOW,
		/** Of a client that runs: it can be long ago. */
		RUNS,
		/** Of a client that crashed: nobody took its record away, and the account can have been renamed since. */
		CRASHED
	}

	/** Every open account has its record, and the one logged in here its name ({@link #named}). Ledger thread. */
	void nameAccounts()
	{
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			named(a);
		}
	}

	private void named(AccountRuntime a)
	{
		named(a, a.hash.equals(loggedIn) ? loggedInName : null, loggedInAt, false);
	}

	/**
	 * The account's record says what it is called, and osrs.cloud takes nothing of an account before it has that. An upgrade from 1.x
	 * writes it. An account 1.x never saved gets it here once its name is known, also one that an earlier build of 2.0 made without.
	 * And when the account logs in under another name than the record's last, that name is added. Writer, ledger thread.
	 * <p>
	 * Logins are looked at again and again, also ones from before a rename that another client or another PC saw. So a name counts only
	 * from a login that came after the record's last name: each login adds one name at most.
	 *
	 * @param name  null: not known, or nobody is logged in
	 * @param at    when it logged in under that name
	 * @param login it does so now. A name the record doesn't have is added then even if its last one is from a clock that is ahead
	 */
	private void named(AccountRuntime a, String name, long at, boolean login)
	{
		if (!primary || closed || converting.contains(a.hash) || suspended.containsKey(a.hash) || !a.store.holdsLease()
			|| a.store.isReadOnly())
		{
			return;
		}
		try
		{
			AccountRecord was = engine.account(a.hash).join();
			AccountRecord r = was;
			long now = options.now();
			if (r == null)
			{
				AccountRecord known = a.store.state().account();
				AccountRecord.NameSince first = known != null && !known.getNames().isEmpty() ? known.getNames().get(0)
					: name != null ? new AccountRecord.NameSince(name, now) : null;
				if (first == null)
				{
					return; // osrs.cloud would call it by its number
				}
				r = AccountRecord.builder().id(a.hash).game(host.game()).name(first).modifiedAt(AccountRecord.NEVER_EDITED).build();
			}
			long last = r.getNames().isEmpty() ? Long.MIN_VALUE : r.getNames().get(r.getNames().size() - 1).getSince();
			if (name != null && !name.equals(r.currentName())
				&& (at > last || login && (at == last || r.getNames().stream().noneMatch(n -> name.equals(n.getName())))))
			{
				r = r.toBuilder().name(new AccountRecord.NameSince(name, Math.max(Math.max(now, at), last)))
					.modifiedAt(Math.max(now, r.getModifiedAt() == null ? 0 : r.getModifiedAt() + 1)).build();
			}
			if (r != was)
			{
				engine.append(a.hash, Collections.singletonList(r)).join();
			}
			// what the account is called here follows the record, also one that another PC wrote
			AccountRecord shown = a.store.state().account();
			if (shown == null || !RecordCodec.toJson(shown).equals(RecordCodec.toJson(r)))
			{
				String before = a.displayName();
				a.store.state().setAccount(r);
				a.store.saveState();
				if (!java.util.Objects.equals(before, a.displayName()) && statusOf(a.hash) != null)
				{
					publishUpgraded(a);
				}
				bumpSeq();
				changed();
			}
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't write its name down; tried again every minute", a.hash, e);
		}
	}

	/** An account opened by the writer: followed by the engine, shown, and played when it is logged in here. */
	private void opened(AccountRuntime a)
	{
		try
		{
			a.store.poll();
		}
		catch (IOException e)
		{
			log.debug("account {}: following starts at its next change", a.hash, e);
		}
		accounts.put(a.hash, a);
		a.attach(engine);
		named(a);
		publishUpgraded(a);
		notice(a);
		bumpSeq();
		pullAgain(a);
		if (a.hash.equals(loggedIn))
		{
			startPlaying(a, options.now());
		}
	}

	/** The GE slots a few ticks after login (client thread, copied): fills while logged out, offers that ended. */
	public void onLoginSlots(String hash, List<SlotSnapshot> slots, long loginAt)
	{
		engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a != null && a.player == null && !converting.contains(hash))
			{
				startPlaying(a, loginAt);
			}
			if (a == null || a.player == null || converting.contains(hash))
			{
				// not open here yet (upgrading, a newer build writes it, ...): kept for when it is
				pre.slots(hash, slots, loginAt);
				return null;
			}
			if (holdsOffers(hash))
			{
				heldOpen.add(hash);
				pre.slots(hash, slots, loginAt);
				return null;
			}
			adoptWaiting(a); // what waits was seen before the GE was read
			a.player.loginSlots(slots, loginAt);
			writeOk(a);
			if (publishBuys(a))
			{
				changed();
			}
			return null;
		}).whenComplete((v, e) -> failed(hash, "login fills", e));
	}

	/** A live write that failed on the ledger thread (from a future's completion): logged, counted, surfaced. */
	private void failed(String hash, String what, Throwable e)
	{
		if (e == null)
		{
			return;
		}
		if (closed)
		{
			log.warn("{} of account {} couldn't be saved while stopping", what, hash, e);
			return;
		}
		try
		{
			engine.submit(() ->
			{
				AccountRuntime a = hash == null ? null : accounts.get(hash);
				if (a != null)
				{
					writeFailed(a, what, e, true);
				}
				else
				{
					log.warn("{} of account {} couldn't be saved", what, hash, e);
				}
				return null;
			});
		}
		catch (RuntimeException stopped)
		{
			log.warn("{} of account {} couldn't be saved while stopping", what, hash, e);
		}
	}

	/**
	 * The live tracker's state of an account ({@code session.json}: slots, limit windows, session), with the upgrade's
	 * v1 seed applied once. While the account isn't open here (its upgrade runs) it comes unseeded: ask
	 * {@link #liveSeed} again later. Never fails: an unreadable file gives what could be read (logged).
	 */
	public CompletableFuture<com.flippingutilities.v2.live.SessionState> loadSession(String hash)
	{
		return engine.submit(() -> session(hash));
	}

	/** Ledger thread; never fails. */
	private com.flippingutilities.v2.live.SessionState session(String hash)
	{
		try
		{
			com.flippingutilities.v2.live.SessionState unsaved = unsavedSessions.get(hash);
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			if (a == null || converting.contains(hash))
			{
				return unsaved != null ? unsaved : com.flippingutilities.v2.live.SessionState.EMPTY;
			}
			com.flippingutilities.v2.live.SessionState current = a.liveSession();
			if (unsaved != null && current.newerOf(unsaved) == unsaved)
			{
				return unsaved.isSeeded() ? unsaved : unsaved.seededFrom(a.liveSeed());
			}
			// the file is newer (another client played the account since this one kept its copy): the copy is stale
			unsavedSessions.remove(hash);
			return current;
		}
		catch (RuntimeException e)
		{
			log.warn("couldn't read the live session of {}", hash, e);
			return com.flippingutilities.v2.live.SessionState.EMPTY;
		}
	}

	/**
	 * The GE tracker of a login, starting from the account's {@code session.json}: {@link LoginTracking}. Client thread, before
	 * {@link #onLogin}.
	 */
	LoginTracking track(String hash, java.util.function.LongSupplier clock, java.util.function.Supplier<String> ids)
	{
		return new LoginTracking(hash, new LoginTracking.Ledger()
		{
			@Override
			public void run(Runnable r)
			{
				engine.submit(() ->
				{
					r.run();
					return null;
				}).whenComplete((v, e) -> failed(hash, "an offer at login", e));
			}

			@Override
			public com.flippingutilities.v2.live.SessionState session()
			{
				return V2Runtime.this.session(hash);
			}

			@Override
			public RecordedAs record(OfferSeen offer)
			{
				try
				{
					return V2Runtime.this.record(hash, offer, System.nanoTime());
				}
				catch (IOException | RuntimeException e)
				{
					failed(hash, "offer " + offer.getTrade().getId(), e);
					return null;
				}
			}

			@Override
			public void save(com.flippingutilities.v2.live.SessionState state)
			{
				saveSessionNow(hash, state);
			}
		}, clock, ids);
	}


	/**
	 * The v1 limits and session an upgrade wrote for the account: null while the account isn't open here yet (ask
	 * again after the next change), {@code SessionState.EMPTY} when it has none.
	 */
	public CompletableFuture<com.flippingutilities.v2.live.SessionState> liveSeed(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			if (a == null || converting.contains(hash))
			{
				return null;
			}
			com.flippingutilities.v2.live.SessionState seed = a.liveSeed();
			return seed == null ? com.flippingutilities.v2.live.SessionState.EMPTY : seed;
		});
	}

	/**
	 * Saves the live tracker's state into the account's {@code session.json} (player-owned: written under the player
	 * lease, tmp + rename). Ledger thread; while the account isn't open or its player has no lease the state waits in
	 * memory and is written when the lease comes, or with the logout time.
	 */
	public void saveSession(String hash, com.flippingutilities.v2.live.SessionState state)
	{
		if (hash == null || state == null)
		{
			return;
		}
		engine.submit(() ->
		{
			saveSessionNow(hash, state);
			return null;
		});
	}

	private void saveSessionNow(String hash, com.flippingutilities.v2.live.SessionState state)
	{
		AccountRuntime a = accounts.get(hash);
		if (a == null || a.player == null || converting.contains(hash))
		{
			unsavedSessions.put(hash, state);
			return;
		}
		unsavedSessions.remove(hash);
		try
		{
			a.player.saveLive(state);
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("account {}: session.json not written (kept for the next save)", hash, e);
		}
	}


	/**
	 * One GE offer snapshot of the logged-in account (client thread): copied, then observed on the ledger thread. An
	 * account not open here yet (being upgraded or rebuilt, moved by another client, written by a newer build, or not
	 * created yet) keeps its offers in {@code accounts/.pending}: recorded, exactly once, when it opens.
	 *
	 * @return what it was recorded as (another id than the snapshot's when it continues an order recorded before under that
	 * one, or isn't the order the tracker took it for), or null while it waits
	 */
	public CompletableFuture<RecordedAs> observe(String hash, OfferSeen offer)
	{
		if (hash == null || offer == null)
		{
			return CompletableFuture.completedFuture(null);
		}
		long t0 = System.nanoTime();
		CompletableFuture<RecordedAs> recorded = engine.submit(() -> record(hash, offer, t0));
		if (offer.getTrade().isBuy() && offer.getTrade().getFilledQty() > 0)
		{
			buyWaits.given(hash, offer.getTrade().getItemId(), recorded);
		}
		recorded.whenComplete((v, e) -> failed(hash, "offer " + offer.getTrade().getId(), e));
		return recorded;
	}

	/** Sync, as far as recording needs it: the same account played on another PC a moment ago ({@code docs/v2/sync.md}). */
	public interface OtherPcs
	{
		/**
		 * Completes once a pull that starts from now on is over, whatever came of it. Null when there is none to wait for:
		 * signed out, sync off, the site not reachable. Never waits. Any thread.
		 */
		CompletableFuture<?> pull();

		/** The last fills of an account that logged out are journaled: they go up now. Never waits. */
		void push();
	}

	/** How long a login's offers wait for the other PCs' lines at most. */
	static final long OTHER_PCS_MS = 15_000;
	private volatile OtherPcs otherPcs;
	/** Tests: another limit. */
	volatile long otherPcsMs = OTHER_PCS_MS;
	/** Accounts whose offers wait since their login here, each with that login's own mark. Ledger thread. */
	private final Map<String, Object> waitingForOtherPcs = new ConcurrentHashMap<>();
	/**
	 * Accounts with offers in {@link #pre} that this client saw while it had them open: nothing of them is journaled since
	 * but what the other PCs did before. Ledger thread.
	 */
	private final java.util.Set<String> heldOpen = new HashSet<>();

	public void setOtherPcs(OtherPcs o)
	{
		otherPcs = o;
		if (o != null && firstPullPending)
		{
			awaitPull(o.pull(), why -> firstPullOver());
		}
	}

	/**
	 * Before {@link #start}, when sync is on: offers an earlier session left in {@code .pending} (it stopped while they waited)
	 * wait again until this one has the other PCs' lines, for {@link #OTHER_PCS_MS} at most.
	 */
	public void expectOtherPcs()
	{
		firstPullPending = true;
		awaitPull(new CompletableFuture<>(), why -> firstPullOver());
	}

	private volatile boolean firstPullPending;

	private void firstPullOver()
	{
		if (firstPullPending && !leavesThemWaiting())
		{
			firstPullPending = false;
			foldPulled();
			foldEarlier();
		}
	}

	/** What an earlier session or another client left waiting may be recorded now. {@code hash}: for this account, null: any. */
	private boolean mayFold(String hash)
	{
		return !firstPullPending && (hash == null || !holdsOffers(hash));
	}

	/** The account played here has what was left waiting for it recorded, in front of what it holds itself. Ledger thread. */
	private void foldEarlier()
	{
		AccountRuntime a = loggedIn == null ? null : accounts.get(loggedIn);
		if (a == null || a.player == null || !a.player.leased || !mayFold(a.hash))
		{
			return;
		}
		try
		{
			a.player.foldEarlier();
			writeOk(a);
		}
		catch (IOException | RuntimeException e)
		{
			writeFailed(a, "offers an earlier session left", e, true);
		}
	}

	/**
	 * A login: what the GE shows can come from another PC, whose lines are still on their way. Recorded before they come, an
	 * order placed there would be a new one here, and count twice. Ledger thread, before anything of the login is recorded.
	 */
	private void waitForOtherPcs(String hash, CompletableFuture<?> pull)
	{
		if (pull == null)
		{
			waitingForOtherPcs.remove(hash);
			return;
		}
		// also when it is over already: a client that doesn't write the journal still has to read what the writer pulled
		Object login = new Object();
		waitingForOtherPcs.put(hash, login);
		buyWaits.pulling(hash, pull);
		awaitPull(pull, why -> otherPcsAnswered(hash, login, why));
	}

	/**
	 * The account's folder is new here, and the site can have more of it (sync pulls it again from the start,
	 * {@link LedgerSync#newFolders}). Its offers wait for that like a login's, and no results are written before: they would count
	 * a sale whose purchase is still on its way. When no pull is coming (sync off, the site not reachable) everything goes on at
	 * once, and what came out wrong is put right after the next one. Ledger thread, before it is played.
	 */
	private void pullAgain(AccountRuntime a)
	{
		String hash = a.hash;
		if (LedgerSync.isWhole(a.store.state()))
		{
			return; // nothing was replaced after all
		}
		OtherPcs others = otherPcs;
		CompletableFuture<?> pull = others == null || leftOut.contains(hash) ? null : others.pull();
		if (pull == null)
		{
			return;
		}
		if (engine.isSyncFollow())
		{
			engine.setSyncWriter(hash, false).join();
		}
		if (hash.equals(loggedIn))
		{
			waitForOtherPcs(hash, pull);
		}
	}

	/** The orders the account's player has open here. Ledger thread. */
	java.util.Set<String> openOrders(AccountRuntime a)
	{
		if (a.player == null || !a.player.leased)
		{
			return Collections.emptySet();
		}
		java.util.Set<String> out = new HashSet<>();
		a.player.coalescer.activeTrades().forEach(t -> out.add(t.getId()));
		return out;
	}

	/** Sync is between the pages of a pull. */
	private volatile boolean pulling;

	/** A pull starts, or it is over, also in the middle: what waited for its lines is looked at then. Any thread. */
	void pulling(boolean on)
	{
		pulling = on;
		if (on)
		{
			return;
		}
		read(() ->
		{
			for (AccountRuntime a : new ArrayList<>(accounts.values()))
			{
				if (a.fillsWait)
				{
					openOrdersChanged(a);
				}
			}
			return null;
		}).join();
	}

	/**
	 * Lines of this order come from sync: until {@link #openOrdersChanged} looks at them, what the player's client records of it goes after
	 * them. Ledger thread.
	 */
	void openOrderChanges(AccountRuntime a, String trade)
	{
		if (a.player != null)
		{
			a.player.coalescer.journalChanges(trade);
		}
	}

	/** Lines of orders the account's player has open came from sync, or replaced its own. Ledger thread. */
	void openOrdersChanged(AccountRuntime a)
	{
		boolean waited = a.fillsWait;
		a.fillsWait = false;
		a.looksAgain = false;
		if (a.player == null ? !waited : !a.player.leased)
		{
			return;
		}
		try
		{
			if (a.player == null)
			{
				a.flushBuffered(); // (it logged out since)
				return;
			}
			a.player.coalescer.catchUp();
			writeOk(a);
		}
		catch (IOException | RuntimeException e)
		{
			writeFailed(a, "open orders after a sync", e, true);
		}
	}

	private interface Answered
	{
		void now(String why) throws IOException;
	}

	/** Runs {@code then} once on the ledger thread: when the pull is over, or after {@link #OTHER_PCS_MS}. */
	private void awaitPull(CompletableFuture<?> pull, Answered then)
	{
		java.util.concurrent.atomic.AtomicBoolean over = new java.util.concurrent.atomic.AtomicBoolean();
		Consumer<String> end = why ->
		{
			if (over.compareAndSet(false, true))
			{
				try
				{
					engine.submit(() ->
					{
						then.now(why);
						return null;
					}).whenComplete((v, e) -> logged("what waited for the other PCs", e));
				}
				catch (RuntimeException stopped)
				{
					log.debug("stopping: what waits for the other PCs does until the next start", stopped);
				}
			}
		};
		if (pull == null)
		{
			end.accept("nothing to wait for");
			return;
		}
		pull.whenComplete((v, e) -> end.accept("pulled"));
		try
		{
			scheduler.schedule(() -> end.accept("no answer in time"), otherPcsMs, TimeUnit.MILLISECONDS);
		}
		catch (RuntimeException stopped)
		{
			end.accept("stopping");
		}
	}

	/**
	 * This client is closing, and another one writes the journal: the other PCs' lines in it aren't read here any more, so what waited
	 * for them goes on waiting, in its file, for the next client that has read them. Recorded now, an order of theirs would count twice.
	 */
	private boolean leavesThemWaiting()
	{
		return closed && !primary;
	}

	private void otherPcsAnswered(String hash, Object login, String why) throws IOException
	{
		if (leavesThemWaiting())
		{
			return;
		}
		if (!waitingForOtherPcs.remove(hash, login))
		{
			return; // another login since, with its own wait
		}
		log.debug("account {}: its offers are recorded now ({})", hash, why);
		if (!primary)
		{
			followWork(true); // the writer pulled: its journal lines are read first
		}
		firstPullOver();
		foldPulled();
		foldEarlier();
		recordHeld();
		OtherPcs others = otherPcs;
		if (!hash.equals(loggedIn) && others != null)
		{
			others.push(); // it logged out while they waited: that push went without them
		}
	}

	/** The offers of this account wait in {@link #pre} though it is open here: what it traded isn't all recorded. Any thread. */
	boolean holdsOffers(String hash)
	{
		return engine.isSettling(hash) || waitingForOtherPcs.containsKey(hash);
	}

	/** An offer whose start nobody is known to have seen. */
	public CompletableFuture<RecordedAs> observe(String hash, TradeRecord t, long atMin, long atMax, Quality quality)
	{
		return observe(hash, t == null ? null : new OfferSeen(t, atMin, atMax, quality, OfferSeen.Start.RUNNING));
	}

	/** {@link #observe}'s work. Ledger thread. */
	private RecordedAs record(String hash, OfferSeen offer, long t0) throws IOException
	{
		AccountRuntime a = accounts.get(hash);
		if (a != null && holdsOffers(hash) && (waitingForOtherPcs.containsKey(hash) || a.player == null || !a.player.leased || pre.has(hash)))
		{
			// another PC's lines are on their way: the offer waits for the end of it (otherPcsAnswered), in a file: this client can
			// stop before. Or sync recalculates the account between other work (a large pull), and its player isn't recording yet
			// (LedgerEngine.onSettled). One that is goes on: its fills go to the inbox (journalDirect)
			heldOpen.add(hash);
			pre.add(hash, a.player == null ? offer : a.player.watchedSince(offer));
			return null;
		}
		if (a != null && a.player == null && !converting.contains(hash))
		{
			startPlaying(a, options.now());
		}
		if (a == null || a.player == null || converting.contains(hash))
		{
			pre.add(hash, offer);
			return null;
		}
		if (!a.player.leased)
		{
			tryLeasePlayer(a);
		}
		adoptWaiting(a); // what waits was seen before this one
		long s0 = System.nanoTime();
		a.player.observe(offer);
		lastObserveNanos = System.nanoTime() - s0;
		writeOk(a);
		if (publishBuys(a) | publishWaits())
		{
			changed(); // units still buffered: no engine snapshot follows
		}
		if (!a.player.leased)
		{
			notice(a);
		}
		host.metrics().timing(M_OBSERVE, (System.nanoTime() - t0) / 1_000_000);
		return a.player.recordedAs(offer.getTrade().getId());
	}


	/**
	 * The account changed its name ({@link #onLogin} sees it). Its frozen v1 file is moved to the new name, byte for byte
	 * (a 1.x client finds it there), and the link follows; only the link when the file is kept compressed. False when 2.0 doesn't hold that file or it
	 * can't move (the file stays under the old name, linked as before).
	 */
	public CompletableFuture<Boolean> renamed(String hash, String oldName, String newName)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null || a.v1Name == null || !a.v1Name.equals(oldName))
			{
				return false;
			}
			String oldFile = oldName + ".json";
			String newFile = newName + ".json";
			Filepath from = profile.gameRoot().joinSegment(oldFile);
			Filepath to = profile.gameRoot().joinSegment(newFile);
			boolean archived = a.v1.archived();
			if (archived || V1Files.linkedToAnother(profile, hash, newFile) != null)
			{
				acquirePrimary();
				settleName(hash, newName);
			}
			if (V1Files.linkedToAnother(profile, hash, newFile) != null)
			{
				log.info("not moving {} to {}: that is another account's file; keeping the old name", oldFile, newFile);
				return false;
			}
			boolean sameFile = from.exists()
				&& V1Files.sameFile(profile.gameRoot(), oldFile, newFile);
			// kept compressed (under the account's hash): only the link has the name, and a file under the new one is its own
			boolean nothingToMove = archived && (!from.exists() || to.exists() || V1Files.isAnothers(profile, hash, oldFile));
			if (!sameFile && !nothingToMove && (!from.exists() || to.exists()))
			{
				log.info("not moving {} to {}: keeping the old name", oldFile, newFile);
				return false;
			}
			acquirePrimary();
			if (!sameFile && !nothingToMove)
			{
				from.moveTo(to);
			}
			// a capitalisation-only change on Windows/macOS: one file under both names, nothing moves
			relink(a, newFile);
			return true;
		});
	}

	public void onLogout(String hash)
	{
		onLogout(hash, 0);
	}

	/** @param at when it logged out; 0: now (when it is saved) */
	void onLogout(String hash, long at)
	{
		loggedIn = null;
		loggedInName = null;
		engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			deleteClientLogin();
			if (a != null)
			{
				boolean played = a.player != null && a.player.leased && a.player.geRead;
				stopPlaying(a, at > 0 ? at : options.now());
				if (played && a.player == null)
				{
					collected(a, at > 0 ? at : options.now());
				}
			}
			engine.flush().join();
			OtherPcs others = otherPcs;
			if (a != null && others != null)
			{
				others.push(); // the next login can be on another PC, in a moment
			}
			return null;
		}).whenComplete((v, e) -> failed(hash, "logout save", e));
		changed();
	}

	/**
	 * The last orders of the slots that are without them now, and ended: noted, for the next login can be on another PC, which would take
	 * a whole order just like one of them for it ({@link SameOrder#collectedAt}). Ledger thread.
	 */
	private void collected(AccountRuntime a, long now)
	{
		TradeRecord[] last = new TradeRecord[8];
		for (TradeRecord t : engine.everInSlots(a.hash))
		{
			int i = t.getSlot();
			if (i < 8 && (last[i] == null || t.getCreatedAt() > last[i].getCreatedAt()) && t.copyOf() == null)
			{
				last[i] = t;
			}
		}
		com.flippingutilities.v2.live.SessionState session = session(a.hash);
		List<LedgerRecord> out = new ArrayList<>();
		for (int i = 0; i < 8; i++)
		{
			com.flippingutilities.v2.live.TrackedSlot s = session.slot(i);
			if (last[i] != null && SameOrder.ended(last[i]) && SameOrder.collectedAt(last[i]) == null && !last[i].isDeleted()
				&& last[i].getOfferPrice() != null && (s == null || s.isActive() && s.getFilledQty() == 0))
			{
				out.add(SameOrder.collected(last[i], now));
			}
		}
		if (!out.isEmpty())
		{
			engine.append(a.hash, out).join();
		}
	}

	// ================================================================== upgrade

	/**
	 * Queues a v1 file's upgrade. The migration thread takes the logged-in account's file first
	 * ({@link #nextUpgrade}), then the others in order.
	 */
	private void queueUpgrade(String file)
	{
		synchronized (upgradeQueue)
		{
			upgradeQueue.add(file);
		}
		migrationThread.execute(this::nextUpgrade);
	}

	private void nextUpgrade()
	{
		Runnable first = upgradesFirst.poll();
		if (first != null)
		{
			first.run();
			return;
		}
		String file;
		synchronized (upgradeQueue)
		{
			if (upgradeQueue.isEmpty())
			{
				return;
			}
			file = ofLoggedIn();
			if (file == null)
			{
				file = upgradeQueue.iterator().next();
			}
			upgradeQueue.remove(file);
		}
		upgrade(file, null);
	}

	/** The queued file of the account that plays, or null. Holds {@link #upgradeQueue}. */
	private String ofLoggedIn()
	{
		String h = loggedIn;
		String n = loggedInName;
		for (String f : upgradeQueue)
		{
			MigrationStatus s = statuses.get(f);
			if (s != null && ((h != null && h.equals(s.getAccountHash()))
				|| (n != null && s.getAccountHash() == null && n.equalsIgnoreCase(s.getDisplayName()))))
			{
				return f;
			}
		}
		return null;
	}

	/**
	 * Upgrades one v1 file (migration thread) in the recommended mode, without asking
	 * ({@link MigrationPolicy#defaultMode}: a large history's dry run decides). {@code login}: the account hash and name
	 * learned at login, for files that don't record their account id; without it such a file waits for that login.
	 *
	 * @return false: there is nothing to upgrade, or not here
	 */
	private boolean upgrade(String file, String[] login)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || closed || !primary
			|| (s.getState() != MigrationStatus.State.QUEUED && s.getState() != MigrationStatus.State.WAITING))
		{
			return false; // done meanwhile (a login started it first), or another client writes the profile now
		}
		String hash = login != null ? login[0] : s.getAccountHash();
		String name = login != null ? login[1] : s.getDisplayName();
		upgrading = file;
		try
		{
			progress(file, hash, x -> x.withIds(hash, name).running(0, 0, 0));
			Migrator.Baseline base = baselines.computeIfAbsent(file, f -> load(f));
			if (hash != null && byName.contains(file) && !hash.equals(loggedIn) && (hasAFile(hash) || isOthersAlready(file, hash)))
			{
				byName.remove(file);
				othersAlready.add(file);
				if (leftOut.contains(hash))
				{
					leftOut.set(file, true); // (also after a restart)
					leftOut.saveSoon(); // (the file comes in whether this works or not)
				}
				publish(file, MigrationStatus.queued(null, name, file));
				queueUpgrade(file);
				return true; // its turn comes again, as nobody's: then it waits for a login
			}
			int orders = base.getResult().getOrders();
			long backupAt = backupAt(file);
			progress(file, hash, x -> x.running(0, 0, orders).withBackupAt(backupAt)
				.withFound(new MigrationStatus.Found(orders, base.getSince(), base.getUntil(), base.getResult().getAllTime())));
			makeWay(file);
			MigrationPreview preview = MigrationPolicy.small(orders) ? null : preview(file, base);
			makeWay(file);
			MigrationMode mode = MigrationPolicy.defaultMode(orders, preview);
			OldStock.Plan old = OldStock.Plan.of(OldStock.Answer.LATER);
			if (hash == null)
			{
				// the numbers are ready; the journal needs the account hash, known at login
				publish(file, statuses.get(file).chose(mode));
				pendingChoices.put(file, new Object[]{mode, Collections.emptyMap(), old});
				waitForLogin(file, name);
				return true;
			}
			convert(file, hash, name, mode, Collections.emptyMap(), old, base, true);
		}
		catch (Throwable e)
		{
			fail(file, hash, name, e);
		}
		finally
		{
			upgrading = null;
		}
		return true;
	}

	/**
	 * Another file of the same character was upgraded since this one was queued: a name alone joins none to that. One it took over
	 * ({@link #claim}) is no reason, whatever it is called since: this one can be its own beside it. Migration thread.
	 */
	private boolean hasAFile(String hash) throws Exception
	{
		return onLedger(() ->
		{
			AccountRuntime a = accounts.get(hash);
			return a != null && a.v1.fileName() != null && (a.store.state().claim() == null || V1Archive.standsIn(profile.gameRoot(), hash));
		});
	}

	/** How many trades tell that two histories are one: they have the same ids wherever a 1.x file is upgraded. */
	private static final int SAME_TRADES = 20;

	/**
	 * Another account has the file's trades: it took the file over on another PC ({@link #claim}), and they came from osrs.cloud. RuneLite's
	 * list still has the name as somebody's, but they aren't to count, or go up, a second time. Migration thread.
	 */
	private boolean isOthersAlready(String file, String hash) throws Exception
	{
		if (accounts.keySet().stream().allMatch(hash::equals))
		{
			return false;
		}
		Map<String, Integer> some = sourceOf(file).someTrades(SAME_TRADES);
		String has = onLedger(() -> whoHas(some, hash));
		if (has != null)
		{
			log.info("{} is account {}'s by RuneLite's list, but account {} has its trades: it waits for its login", file, hash, has);
		}
		return has != null;
	}

	/**
	 * The account that has every trade of a 1.x file, from osrs.cloud: it took the file over on another PC ({@link #claim}). Null: nobody
	 * has all of them, or it is an account with a copy of the file here ({@link SharedTrades} looks at those trades one by one). A trade
	 * it deleted is one it has. Migration thread.
	 */
	private String whoseHistory(String file, String hash) throws Exception
	{
		if (accounts.keySet().stream().allMatch(hash::equals))
		{
			return null;
		}
		V1Source source = sourceOf(file);
		Map<String, Integer> some = source.someTrades(SAME_TRADES);
		String has = onLedger(() -> whoHas(some, hash)); // (most files are nobody's: a few trades tell)
		if (has == null)
		{
			return null;
		}
		Set<String> orders = source.orders().keySet();
		Map<String, String> ids = idsAt(has);
		Map<String, TradeRecord> latest = new HashMap<>();
		orders.forEach(id -> latest.put(ids.getOrDefault(id, id), null));
		eachMonth(has, e ->
		{
			if (e.getRecord() instanceof TradeRecord && latest.containsKey(((TradeRecord) e.getRecord()).getId()))
			{
				latest.merge(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord(), (x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
			}
		});
		if (latest.values().stream().anyMatch(t -> t == null || t.isGivenBack()))
		{
			return null;
		}
		String[] own = {null};
		JsonObject claim = onLedger(() ->
		{
			AccountRuntime a = accounts.get(has);
			own[0] = a == null ? null : a.v1.fileName();
			return a == null || a.store.state().claim() == null ? null : a.store.state().claim().deepCopy();
		});
		V1Source its = claim != null && claim.has(Claims.OWN) ? new V1Source(own[0], V1Archive.ownCopy(profile.gameRoot(), claim.get(Claims.OWN).getAsString()))
			: claim != null || own[0] == null ? null : V1Archive.fullSource(profile.gameRoot(), has, own[0]);
		return its != null && !Collections.disjoint(its.orders().keySet(), orders) ? null : has;
	}

	/** The ids an account's orders have, by the ones their file has: those it took from osrs.cloud, also before it gave a file back. */
	private Map<String, String> idsAt(String hash) throws Exception
	{
		return onLedger(() ->
		{
			AccountRuntime a = accounts.get(hash);
			Map<String, String> out = a == null ? new HashMap<>() : a.v1.takenIds();
			for (com.google.gson.JsonElement g : a == null ? new com.google.gson.JsonArray() : a.store.state().gaveBack())
			{
				com.google.gson.JsonElement under = g.getAsJsonObject().get(LeftOutTrades.UNDER);
				if (under != null)
				{
					under.getAsJsonObject().entrySet().forEach(t -> out.put(t.getKey(), t.getValue().getAsString()));
				}
			}
			return out;
		});
	}

	/**
	 * Trades were given back: a file may be the account's its name says after all ({@link #isOthersAlready}), and one that was switched off
	 * as another account had them ({@link #isItsOwn}) goes to osrs.cloud. Ledger thread.
	 *
	 * @return whether an account is to be loaded again ({@link LedgerEngine#settleRemote})
	 */
	boolean namesCountAgain() throws IOException
	{
		boolean loads = false;
		othersAlready.clear();
		if (!othersHistory.isEmpty())
		{
			othersHistory.clear(); // (a login is looked at again every other second: scanClientLogins)
			new ArrayList<>(accounts.values()).forEach(this::notice);
		}
		for (AccountRuntime a : accounts.values())
		{
			if (AccountState.OTHERS_TOO.equals(a.store.state().own()) && leftOut.contains(a.hash) && !a.store.isReadOnly() && whoHas(byName(a), a.hash) == null)
			{
				log.info("account {}: no other account has the trades of its 1.x file any more, so it is synced", a.hash);
				keep(a.hash, false);
				leftOut.save(); // before the note: what is off with that stays off
				a.store.state().section("migration").addProperty(AccountState.OWN, true);
				a.store.saveState();
				engine.reloadLater(a.hash, Collections.emptySet(), true).join(); // (it holds what was the other one's)
				loads = true;
				showInReview(a);
				changed();
			}
		}
		return loads;
	}

	private static Map<String, Integer> byName(AccountRuntime a)
	{
		Map<String, Integer> some = new HashMap<>();
		a.store.state().section("migration").getAsJsonObject(AccountState.BY_NAME).entrySet().forEach(e -> some.put(e.getKey(), e.getValue().getAsInt()));
		return some;
	}

	/** An account other than this one that has one of these trades (id to item), or null. Ledger thread. */
	private String whoHas(Map<String, Integer> trades, String but) throws IOException
	{
		for (AccountRuntime a : accounts.values())
		{
			Map<String, String> ids = a.v1 == null || a.hash.equals(but) ? Collections.emptyMap() : a.v1.takenIds();
			for (Map.Entry<String, Integer> t : a.hash.equals(but) ? Collections.<Map.Entry<String, Integer>>emptySet() : trades.entrySet())
			{
				TradeRecord[] last = {null};
				a.store.loadItem(t.getValue(), en ->
				{
					if (en.getRecord() instanceof TradeRecord && ids.getOrDefault(t.getKey(), t.getKey()).equals(((TradeRecord) en.getRecord()).getId())
						&& (last[0] == null || Edits.markedAt((TradeRecord) en.getRecord()) >= Edits.markedAt(last[0])))
					{
						last[0] = (TradeRecord) en.getRecord();
					}
				});
				if (last[0] != null && !last[0].isGivenBack())
				{
					return a.hash;
				}
			}
		}
		return null;
	}

	/**
	 * Before anything of an account goes up whose 1.x file is its own by name only: the same, for a claim that came from the site after the
	 * upgrade. The account stays on this computer then, unless the player switched it on all the same and it has something of its own:
	 * that goes up, and the rest doesn't ({@link AccountState#KEPT_ON}, {@link SharedTrades}). Ledger thread.
	 *
	 * @return false: it doesn't go up
	 */
	boolean isItsOwn(AccountRuntime a) throws IOException
	{
		loggedInMeanwhile(a.hash);
		JsonObject m = a.store.state().section("migration");
		String known = a.store.state().own();
		if (!m.has(AccountState.BY_NAME) || known != null && !known.equals(AccountState.OTHERS_TOO))
		{
			return true;
		}
		String has = whoHas(byName(a), a.hash);
		if (has == null)
		{
			m.addProperty(AccountState.OWN, true);
			a.store.saveState();
			return true;
		}
		// (switched off for this before: only the player switches it on)
		// (the other one switched off, and this one on: the player says whose the file is)
		if ((AccountState.OTHERS_TOO.equals(known) || switchedOn.contains(a.hash)) && (hasItsOwn(a) || leftOut.contains(has)))
		{
			log.info("account {}: account {} has the trades of its 1.x file, but the player wants it synced", a.hash, has);
			m.addProperty(AccountState.OWN, AccountState.KEPT_ON);
			a.store.saveState();
			return true;
		}
		log.info("account {}: account {} has the trades of its 1.x file, so it isn't synced", a.hash, has);
		switchedOn.remove(a.hash);
		keep(a.hash, true);
		leftOut.save(); // before the note, which says that the player saw it off
		m.addProperty(AccountState.OWN, AccountState.OTHERS_TOO);
		a.store.saveState();
		return false;
	}

	/** Whether an account has anything but its 1.x file: osrs.cloud had it, or a trade was recorded since. Ledger thread. */
	private static boolean hasItsOwn(AccountRuntime a) throws IOException
	{
		if (LedgerSync.isRegistered(a.store.state()))
		{
			return true;
		}
		JsonObject m = a.store.state().section("migration");
		long since = m.has("convertedAt") ? m.get("convertedAt").getAsLong() : 0;
		YearMonth first = YearMonth.from(java.time.Instant.ofEpochMilli(since).atZone(java.time.ZoneOffset.UTC)).minusMonths(1);
		boolean[] own = {false};
		for (YearMonth month : a.store.months())
		{
			if (month.isBefore(first))
			{
				continue;
			}
			a.store.scanMonthFrom(month, 0, en ->
			{
				if (en.getRecord() instanceof TradeRecord && (en.isRemote() || ((TradeRecord) en.getRecord()).getCreatedAt() >= since))
				{
					own[0] = true;
					throw AccountStore.StopScan.INSTANCE;
				}
			});
			if (own[0])
			{
				return true;
			}
		}
		return false;
	}

	/** Accounts the player switched on since the start. */
	private final Set<String> switchedOn = ConcurrentHashMap.newKeySet();

	/** {@link AccountState#RECORDED_AS}. */
	private static JsonObject recordedAs(String file, Set<String> names)
	{
		JsonObject as = new JsonObject();
		com.google.gson.JsonArray all = new com.google.gson.JsonArray();
		keysOf(names).forEach(all::add);
		as.addProperty("file", SharedTrades.nameOf(file));
		as.add("names", all);
		return as;
	}

	/** What tells later whether a file is the account's, read before its upgrade. */
	@lombok.Value
	private static class Whose
	{
		/** A few of its trades when it is the account's by name only ({@link #isItsOwn}), else null. */
		Map<String, Integer> some;
		/** {@link V1Source#names}. */
		Set<String> names;
	}

	/** Migration thread. */
	private Whose whose(String file, V1Source source) throws IOException
	{
		return new Whose(byName.contains(file) ? source.someTrades(SAME_TRADES) : null, source.names());
	}

	/** Ledger thread. */
	private void noteWhose(AccountRuntime a, String file, Whose whose)
	{
		Map<String, Integer> some = whose.getSome();
		a.store.state().section("migration").add(AccountState.RECORDED_AS, recordedAs(file, whose.getNames()));
		if (names(file, a.hash))
		{
			a.store.state().section("migration").addProperty(AccountState.NAMED, true);
		}
		if (some != null && byName.contains(file)) // (else a login told meanwhile)
		{
			JsonObject trades = new JsonObject();
			some.forEach(trades::addProperty);
			a.store.state().section("migration").add(AccountState.BY_NAME, trades);
			a.store.state().section("migration").remove(AccountState.OWN);
		}
	}

	private void waitForLogin(String file, String name)
	{
		waiting.put(name.toLowerCase(java.util.Locale.ROOT), file);
		publish(file, statuses.get(file).waiting());
	}

	/** Files that are damaged, and 1.x's backup that is read instead ({@link V1BackupFile#insteadOf}). Migration thread. */
	private final Map<String, V1Source> readInstead = new ConcurrentHashMap<>();

	private V1Source sourceOf(String file)
	{
		V1Source backup = readInstead.get(file);
		return backup != null ? backup : ofFile(file);
	}

	/** A 1.x file at the game root, without what another account has of it while an account takes it over ({@link #heldElsewhere}). */
	private V1Source ofFile(String file)
	{
		return V1Source.file(profile, file).without(leavesOut.getOrDefault(file, Collections.emptySet()));
	}

	/** By file, while an account takes it over. */
	private final Map<String, Set<String>> leavesOut = new ConcurrentHashMap<>();

	private Migrator.Baseline load(String file)
	{
		readInstead.remove(file);
		try
		{
			return load(ofFile(file));
		}
		catch (RuntimeException e)
		{
			try
			{
				V1Source backup = V1BackupFile.insteadOf(profile, file);
				if (backup == null)
				{
					throw e;
				}
				Migrator.Baseline b = load(backup);
				readInstead.put(file, backup);
				log.warn("{} is damaged: {} is read instead", file, backup.getFile().getFileName(), e);
				return b;
			}
			catch (IOException x)
			{
				e.addSuppressed(x);
				throw e;
			}
		}
	}

	/** When the backup was saved that a damaged file's history is read from, 0: the file is fine. */
	private long backupAt(String file) throws IOException
	{
		V1Source backup = readInstead.get(file);
		return backup == null ? 0 : backup.getFile().getLastModifiedTime().toMillis();
	}

	private Migrator.Baseline load(V1Source source)
	{
		try
		{
			long t0 = System.nanoTime();
			Migrator.Baseline b = Migrator.baseline(profile, source, host.gson());
			host.metrics().timing(M_BASELINE, (System.nanoTime() - t0) / 1_000_000);
			return b;
		}
		catch (IOException e)
		{
			throw new java.io.UncheckedIOException(e);
		}
	}

	/** Recalculates a copy of the file in a throwaway folder (migration thread): the wizard's numbers. */
	private MigrationPreview preview(String file, Migrator.Baseline base) throws IOException
	{
		return preview(sourceOf(file), base);
	}

	/** Progress of a preview, unless it isn't waited for any more (its review was closed: the status is as before it). */
	private void previewed(String file, long n, long orders)
	{
		makeWay(file);
		statuses.computeIfPresent(file, (f, s) -> s.getState() == MigrationStatus.State.RUNNING ? s.running(-1, n, orders) : s);
		changed();
	}

	private MigrationPreview preview(V1Source source, Migrator.Baseline base) throws IOException
	{
		String file = source.getName();
		Filepath dir = profile.accountsDir().joinSegment(PREVIEW_DIR);
		if (dir.exists())
		{
			dir.deleteRecursively();
		}
		String scratch = "p" + Integer.toUnsignedString(file.hashCode());
		try (ProfileStore p = new ProfileStore(profile.gameRoot(), dir, options.toBuilder().fsync(false).build()))
		{
			Migrator.migrate(p, source, scratch, scratch, host.game(), MigrationMode.RECALC, Collections.emptyMap(),
				options.now(), host.gson(), base, true, n -> previewed(file, n, base.getResult().getOrders()), false, OldStock.Plan.of(OldStock.Answer.LATER));
			LedgerEngine e = new LedgerEngine(new JournalLedgerStore(p), LedgerEngine.Options.builder().inline(true)
				.clock(options::now).build());
			try
			{
				e.open().join();
				long at = base.getComputedAt();
				PeriodTotals all = e.totals(0, Long.MAX_VALUE, null).join();
				PeriodTotals d90 = e.totals(at - 90 * Migrator.DAY_MS, at + 1, null).join();
				PeriodTotals d30 = e.totals(at - 30 * Migrator.DAY_MS, at + 1, null).join();
				// old recipe parts of products sold without a buy stay out of the old-stock group (Unresolved links them)
				Map<Integer, Long> missing = new HashMap<>();
				all.getByItem().forEach((item, r) -> {
					if (r.getMissingQty() > 0)
					{
						missing.put(item, r.getMissingQty());
					}
				});
				Map<Integer, Long> reserved = OldStock.reserved(missing, host.recipeCatalog());
				return MigrationPreview.of(base, all, d90, d30, OldStock.summary(e.snapshot(), scratch, options.now(), reserved))
					.withLateTrades(lateTrades(e.snapshot(), scratch).size());
			}
			finally
			{
				e.close();
			}
		}
		finally
		{
			try
			{
				dir.deleteRecursively();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove the preview folder", e);
			}
		}
	}

	private void converted(String file, String hash, long n, long orders)
	{
		makeWay(file);
		progress(file, hash, s -> s.running(Math.min(0.9, 0.9 * n / Math.max(1, orders)), n, orders));
	}

	/**
	 * The upgrade of a 1.x file whose account this PC already has from osrs.cloud (migration thread): the file is
	 * converted in a throwaway folder as usual, then its lines this account's journal lacks (by sync identity: the same
	 * 1.x offer is the same trade on every PC) are appended as this PC's own. The account then waits for a complete pull
	 * to reconcile them with the site's history ({@link LedgerSync}: the site's account record and 1.x results stand,
	 * this file's results sold on the same units move onto free ones) before any of them goes up.
	 */
	private void mergeInto(String file, String hash, String name, MigrationMode mode,
		Map<Integer, MigrationBuild.CarryIn> carry, OldStock.Plan oldStock, Migrator.Baseline base, boolean auto) throws Exception
	{
		long orders = base.getResult().getOrders();
		try
		{
			com.flippingutilities.v2.storage.export.RollingBackups.v1File(profile, hash, profile.gameRoot().joinSegment(file),
				"before-upgrade");
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't back {} up before the upgrade", file, e);
		}
		Migrator.Baseline b = load(file);
		baselines.put(file, b);
		long backupAt = backupAt(file);
		V1Source source = readBackup(file, hash);
		Whose whose = whose(file, source);
		Filepath dir = profile.accountsDir().joinSegment(MERGE_DIR);
		if (dir.exists())
		{
			dir.deleteRecursively();
		}
		List<StoredRecord> lines = new ArrayList<>();
		long t0 = System.nanoTime();
		try (ProfileStore p = new ProfileStore(profile.gameRoot(), dir, options.toBuilder().fsync(false).build()))
		{
			Migrator.migrate(p, source, hash, name, host.game(), mode, carry, options.now(), host.gson(), b, auto,
				n -> converted(file, hash, n, orders), true, oldStock);
			AccountStore s = p.account(hash);
			for (YearMonth m : s.months())
			{
				s.scanMonth(m, en ->
				{
					// not its account record: the site's stands (N2: its newer freeze cutover would freeze the other PC's
					// 2.0 results until the reconcile dropped it)
					if (LedgerSync.syncable(en.getRecord()) && !LedgerSync.derived(en.getRecord())
						&& !(en.getRecord() instanceof com.flippingutilities.v2.model.AccountRecord))
					{
						lines.add(StoredRecord.of(en.getArrivedAt(), en.getItems(), en.getRecord()));
					}
				});
			}
		}
		finally
		{
			try
			{
				dir.deleteRecursively();
			}
			catch (IOException e)
			{
				log.debug("couldn't remove the merge folder", e);
			}
		}
		int added = onLedger(() ->
		{
			progress(file, hash, s -> s.running(0.95, orders, orders));
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				throw new IllegalStateException("The account closed during the upgrade; it runs again at the next start");
			}
			Set<Long> dead = ledgerStore().dead(hash);
			Set<Long> have = new HashSet<>();
			for (YearMonth m : a.store.months())
			{
				a.store.scanMonth(m, en ->
				{
					if (!dead.contains(en.getPosition()))
					{
						have.add(LedgerSync.hash(en.getRecord()));
					}
				});
			}
			List<StoredRecord> fresh = new ArrayList<>();
			for (StoredRecord r : lines)
			{
				if (have.add(LedgerSync.hash(r.getRecord())))
				{
					fresh.add(r);
				}
			}
			// nothing of it goes up before the next complete pull reconciles it with the site's history, and this PC
			// doesn't write the account's results until then (N2: they would count this file's 1.x results against the
			// other PC's 2.0 ones, and the voids that made would go up). Sync makes it a writer again once reconciled.
			a.store.state().section(LedgerSync.SECTION).addProperty(LedgerSync.RECONCILED, false);
			if (engine.isSyncFollow())
			{
				engine.setSyncWriter(hash, false).join();
			}
			if (!fresh.isEmpty())
			{
				engine.appendImported(hash, fresh).join();
				engine.settleRemote().join();
			}
			// linked like any upgraded account (frozen): 2.0 already wrote this account here, so there is nothing to
			// review; a later 1.x save of it is imported
			JsonObject v1 = a.store.state().section("v1");
			v1.addProperty("file", file);
			v1.addProperty("sha256", b.getSha()); // read in full above (the conversion checks it didn't change)
			JsonObject m = a.store.state().section("migration");
			m.addProperty(Migrator.MODE, mode.wire());
			m.addProperty(Migrator.V1_ALL_TIME, b.getResult().getAllTime());
			m.addProperty(Migrator.V2_ALL_TIME, engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal()
				.getProfit());
			m.addProperty(Migrator.LARGE, !MigrationPolicy.small((int) orders));
			m.addProperty(Migrator.AUTO, auto);
			m.addProperty(Migrator.CUTOVER, options.now());
			m.addProperty("merged", options.now());
			noteWhose(a, file, whose);
			if (backupAt > 0)
			{
				m.addProperty(Migrator.FROM_BACKUP, backupAt);
			}
			m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
			m.addProperty(V1Sync.FROZEN_AT, options.now());
			m.addProperty(V1Sync.CONFIRMED_AT, options.now());
			m.addProperty(V1Sync.CONFIRMED_BY_2, true);
			m.remove(Migrator.PENDING);
			a.store.saveState();
			a.v1.markSeen();
			a.relinkName();
			engine.flush().join();
			publishUpgraded(a);
			return fresh.size();
		});
		baselines.remove(file);
		host.metrics().timing(M_CONVERT, (System.nanoTime() - t0) / 1_000_000);
		host.metrics().invariant(M_UPGRADED, true);
		log.info("merged {} into {} (its history came from osrs.cloud): {} of its {} lines were new", file, hash, added,
			lines.size());
	}

	/**
	 * The real conversion (migration thread): the journal is built from the v1 file as it is (1.x no longer writes it
	 * from a client running 2.0), then the engine takes the account in (ledger thread). Offers seen meanwhile wait in
	 * {@code .pending} and are recorded when it opens. A file of an account this profile already has is imported into
	 * it instead ({@link #attachNow}, or {@link #mergeInto} for an account sync v2 opened).
	 */
	private void convert(String file, String hash, String name, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		OldStock.Plan oldStock, Migrator.Baseline base, boolean auto) throws Exception
	{
		convert(file, hash, name, mode, carry, oldStock, base, auto, null);
	}

	/** @param claim when the account takes the file over ({@link Claims#claim}), else null */
	private void convert(String file, String hash, String name, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		OldStock.Plan oldStock, Migrator.Baseline base, boolean auto, JsonObject claim) throws Exception
	{
		long orders = base.getResult().getOrders();
		boolean merge;
		synchronized (roleLock)
		{
			if (!primary || demoting)
			{
				// another client writes the profile now: it upgrades the file
				throw new IllegalStateException("Another RuneLite client writes this profile; the upgrade runs there");
			}
			merge = accounts.containsKey(hash);
			if (merge && claim != null)
			{
				throw new IllegalStateException(name + " was opened meanwhile, so nothing changed. Try again");
			}
			if (!merge && claim == null && converting.contains(hash)) // (claimStart puts it there itself)
			{
				// it is made anew just now: upgraded from this file it would lose its place. Its login is seen again in a moment
				waitForLogin(file, name);
				return;
			}
			if (!merge)
			{
				converting.add(hash);
			}
		}
		if (merge)
		{
			boolean linked = onLedger(() ->
			{
				AccountRuntime a = accounts.get(hash);
				if (a != null && a.v1.fileName() != null)
				{
					attachNow(file, a, name);
					return true;
				}
				return false;
			});
			if (!linked)
			{
				// sync v2 opened it from the site's history first: an upgrade would swap that folder out, so the file's
				// history is merged into it instead (M2)
				mergeInto(file, hash, name, mode, carry, oldStock, base, auto);
			}
			return;
		}
		try
		{
			try
			{
				// the file exactly as 1.x saved it (review M14)
				com.flippingutilities.v2.storage.export.RollingBackups.v1File(profile, hash, profile.gameRoot().joinSegment(file),
					"before-upgrade");
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("couldn't back {} up before the upgrade", file, e);
			}
			// a 1.x client may have saved it since the numbers were computed: they must be computed on exactly that file
			if (!V1Converter.sha256(profile.gameRoot().joinSegment(file)).equals(base.getSha()))
			{
				base = load(file);
				baselines.put(file, base);
			}
			long backupAt = backupAt(file);
			V1Source source = readBackup(file, hash);
			Whose whose = whose(file, source);
			Migrator.Baseline b = base;
			long cutover = options.now();
			// nothing of this client may hold a file in the account's folder when the conversion swaps it in
			onLedger(() ->
			{
				profile.closeAccount(hash);
				return null;
			});
			Migrator.Outcome o = Migrator.migrate(profile, source, hash, name, host.game(), mode, carry, cutover,
				host.gson(), b, auto, n -> converted(file, hash, n, orders), true, oldStock);
			onLedger(() ->
			{
				profile.closeAccount(hash);
				try
				{
					progress(file, hash, s -> s.running(0.95, orders, orders)); // (logins are seen on this thread too)
				}
				catch (TakenBack e)
				{
					Migrator.setAside(profile, hash, "failed");
					throw e;
				}
				AccountRuntime a = open(hash);
				a.takeWriterLease();
				a.store.poll();
				long t0 = System.nanoTime();
				// the upgrade kept its first derivation's state: seeded from it, not derived a second time
				engine.load(hash).join();
				host.metrics().timing(SelfCheckMetrics.LEDGER_REPLAY, (System.nanoTime() - t0) / 1_000_000);
				long v2 = engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
				a.store.state().section("migration").addProperty(Migrator.V2_ALL_TIME, v2);
				if (claim != null)
				{
					a.store.state().section("migration").add(AccountState.CLAIM, claim);
				}
				if (backupAt > 0)
				{
					a.store.state().section("migration").addProperty(Migrator.FROM_BACKUP, backupAt);
				}
				a.store.state().section("migration").remove(Migrator.PENDING); // the upgrade is complete
				noteWhose(a, file, whose);
				a.store.state().section("migration").addProperty(Migrator.LARGE, !MigrationPolicy.small((int) orders));
				if (claim != null)
				{
					V1Archive.originalStays(profile.gameRoot(), claim.get("original").getAsString());
				}
				a.store.saveState();
				onceItIsDone(hash, file, () ->
				{
					freeze(a);
					a.attach(engine);
					accounts.put(hash, a);
					converting.remove(hash);
					engine.flush().join();
					if (claim != null)
					{
						nameClaimed(a, file, name);
					}
					publishUpgraded(a);
					notice(a);
					bumpSeq();
					if (hash.equals(loggedIn))
					{
						pullAgain(a);
						startPlaying(a, options.now()); // with the offers seen during the upgrade (.pending)
					}
				});
				return null;
			});
			// the 1.x numbers (every item's slices and unsold parts: tens of MB for a large history) aren't needed once
			// the journal holds them; a review recomputes them from the file
			baselines.remove(file);
			failures.remove(file);
			host.metrics().timing(M_CONVERT, o.millis);
			host.metrics().invariant(M_UPGRADED, true);
			log.info("upgraded {} ({}) as {}: v1 {} in {} ms", file, hash, mode.wire(), b.getResult().getAllTime(), o.millis);
			cleanUpLater();
		}
		catch (Throwable e)
		{
			converting.remove(hash); // else its offers would wait for good
			throw e;
		}
	}

	/**
	 * Where the upgrade reads the file. A damaged one is as if 1.x had started it after the real one was compressed: its backup stands
	 * in for good ({@link V1Archive#standFor}), so nothing the file lacks was deleted, it is imported once 1.x saved it again, and a
	 * rebuild reads the backup. Both files stay. Migration thread.
	 */
	private V1Source readBackup(String file, String hash) throws IOException
	{
		Filepath root = profile.gameRoot();
		Filepath backup = root.joinSegment(V1BackupFile.nameOf(file));
		boolean copied = V1Archive.isCopied(root, hash, backup);
		if (!readInstead.containsKey(file))
		{
			if (copied)
			{
				V1Archive.standNoMore(root, hash, options); // an upgrade that was cut off, and the file is fine again
			}
			return ofFile(file);
		}
		if (!copied)
		{
			V1Archive.standFor(root, hash, backup, options);
		}
		return V1Archive.source(root, hash, file);
	}

	/**
	 * A v1 file of an account this profile already has an upgraded history of (1.x saved it under another name, or a
	 * file without an account id turned out to be this account's): imported into it once (new trades, extra fills,
	 * closes and edits; never deletions). When the linked file is gone (1.x renamed it), this one becomes the link.
	 * Writer, ledger thread. Failures are logged: the file is looked at again when it changes.
	 *
	 * @return whether it is imported
	 */
	private boolean attachNow(String file, AccountRuntime a, String name)
	{
		String key = attachKey(file);
		attached.add(key);
		boolean done = false;
		try
		{
			acquirePrimary();
			recordBefore(a, file);
			com.flippingutilities.v2.storage.v1.ConversionReport r;
			if (V1Archive.has(profile.gameRoot(), a.hash, a.v1.fileName()))
			{
				V1Files.mayTake(profile, file, a.hash);
				r = a.v1.importOnce(file);
			}
			else
			{
				r = V1Files.attach(profile, file, a.hash, name, host.game(), host.gson());
				a.relinkName();
				freeze(a);
			}
			statuses.remove(file);
			broughtIn.remove(file);
			unread.remove(a.hash);
			done = true;
			openOrdersChanged(a); // (a player that logged in before the file was found records already)
			overAgain(a);
			oneXSaved(a, r);
			log.info("account {}: imported {} (1.x saved it under another name): {}", a.hash, file, r);
		}
		catch (IOException | RuntimeException e)
		{
			boolean held = e instanceof IOException && !isDamaged(file);
			log.warn("account {}: couldn't import {}; tried again {}", a.hash, file, held ? "in a minute" : "when it changes", e);
			if (held)
			{
				attached.remove(key);
			}
			broughtIn.put(file, a.hash);
			unread.add(a.hash);
			statuses.remove(file);
		}
		publishUpgraded(a);
		notice(a);
		bumpSeq();
		return done;
	}

	private void overAgain(AccountRuntime a)
	{
		AccountRuntime.Player p = a.player;
		if (p == null)
		{
			p = a.play(clientId, options.now());
			p.foldOnly = true;
		}
		try
		{
			p.overAgain(() -> consumeInbox(a));
			consumeInbox(a);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: what a login showed before {} could be read couldn't be recorded", a.hash, a.v1.fileName(), e);
		}
		finally
		{
			if (p.foldOnly)
			{
				a.player = null;
			}
		}
	}

	/** One that is damaged isn't read again before it changes ({@link #isAttached}). */
	private boolean isDamaged(String file)
	{
		try
		{
			String key = attachKey(file), sha = V1Converter.sha256(profile.gameRoot().joinSegment(file));
			if (!V1BackupFile.isDamaged(profile.gameRoot().joinSegment(file)))
			{
				return false;
			}
			attached.add(key);
			damaged.put(key, new Damaged(sha, options.now()));
			return true;
		}
		catch (IOException e)
		{
			return false; // another program holds it
		}
	}

	/** By {@link #attachKey}: files of {@link #attached} that couldn't be imported as they are. Ledger thread. */
	private final Map<String, Damaged> damaged = new HashMap<>();

	private static final class Damaged
	{
		final String sha;
		long at;

		Damaged(String sha, long at)
		{
			this.sha = sha;
			this.at = at;
		}
	}

	/**
	 * Nothing is to do about this file as it is now. A damaged one can be put back whole with the same size and time: its bytes are looked
	 * at once a minute. Ledger thread.
	 */
	private boolean isAttached(String file)
	{
		String key = attachKey(file);
		Damaged d = attached.contains(key) ? damaged.get(key) : null;
		if (d == null || Math.abs(options.now() - d.at) < V1BackupFile.LOOKS_MS)
		{
			return attached.contains(key);
		}
		d.at = options.now();
		try
		{
			if (V1Converter.sha256(profile.gameRoot().joinSegment(file)).equals(d.sha))
			{
				return true;
			}
		}
		catch (IOException e)
		{
			return true; // another program holds it
		}
		attached.remove(key);
		damaged.remove(key);
		return false;
	}

	/** A v1 file as it is now (name, size, time): imported once per change. */
	private String attachKey(String file)
	{
		Filepath f = profile.gameRoot().joinSegment(file);
		try
		{
			return file + "|" + f.size() + "|" + f.getLastModifiedTime().toMillis();
		}
		catch (IOException e)
		{
			return file;
		}
	}

	private void fail(String file, String hash, String name, Throwable e)
	{
		for (Throwable c = e; c != null; c = c.getCause())
		{
			if (c instanceof TakenBack)
			{
				log.info("{} isn't account {}'s: another one logged in under its name", file, hash);
				return; // that one's upgrade is next
			}
			if (c instanceof MakesWay)
			{
				log.info("the upgrade of {} makes way for the account that logged in", file);
				MigrationStatus s = statuses.get(file);
				publish(file, MigrationStatus.queued(hash, name, file).withFound(s == null ? null : s.getFound()));
				queueUpgrade(file);
				return;
			}
		}
		log.warn("upgrade of {} failed", file, e);
		StringWriter w = new StringWriter();
		w.append("Flipping Utilities ").append(options.getApp()).append(" upgrade of ").append(file).append('\n');
		e.printStackTrace(new PrintWriter(w));
		MigrationStatus s = statuses.get(file);
		if (s == null)
		{
			s = MigrationStatus.queued(hash, name, file);
		}
		String msg = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause().getMessage()
			: e.getMessage();
		msg = msg == null ? e.getClass().getSimpleName() : msg;
		failures.put(file, new String[]{msg, w.toString()});
		for (Throwable c = e; c != null; c = c.getCause())
		{
			if (c instanceof NotInPlaceException)
			{
				notInPlace.add(file);
			}
		}
		publish(file, s.failed(msg, w.toString()).withIds(hash, name));
		host.metrics().invariant(M_UPGRADED, false);
		failedFor(file, hash, name);
	}

	/** The upgrade of this account's file failed. {@code hash} null: nobody knows whose it is, until a login says so. */
	private void failedFor(String file, String hash, String name)
	{
		AccountRuntime a = hash == null ? null : accounts.get(hash);
		if (a != null && a.v1.fileName() != null && !file.equals(a.v1.fileName()) && !byName.contains(file)) // (its name alone joins it to none)
		{
			broughtIn.put(file, hash); // it has a history here: this one goes into it when it can be read
			unread.add(hash);
		}
		if (hash != null && !closed)
		{
			// the account records from an empty history meanwhile (its offers aren't kept waiting until a retry)
			try
			{
				engine.submit(() ->
				{
					failOpen(file, hash, name);
					return null;
				}).whenComplete((v, x) -> logged("opening the account of " + file, x));
			}
			catch (RuntimeException stopped)
			{
				log.debug("stopping: {} stays failed", file, stopped);
			}
		}
	}

	/** Upgrades that failed at the last step in an earlier session: once per start, as if the user pressed Retry. */
	private void retryNotInPlace()
	{
		for (AccountRuntime a : new ArrayList<>(accounts.values()))
		{
			if (a.failed() && a.store.state().section("migration").has(RETRY_AT_START) && a.v1.fileName() != null)
			{
				log.info("account {}: its upgrade is tried again", a.hash);
				retry(a.v1.fileName());
			}
		}
	}

	/**
	 * "Retry" of the failed state: an account that opened an empty history is rebuilt from its v1 file in the
	 * recommended mode (what it recorded meanwhile is carried over); a file still waiting for its account is upgraded
	 * again.
	 */
	public void retry(String file)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null || s.getState() != MigrationStatus.State.FAILED)
		{
			return;
		}
		if (s.getAccountHash() != null && heldAside.containsKey(s.getAccountHash()))
		{
			engine.submit(() ->
			{
				bringBackAside();
				return null;
			});
			return;
		}
		baselines.remove(file);
		if (s.isOpen() && s.getAccountHash() != null)
		{
			rebuild(s.getAccountHash(), null, null, null, false, Collections.emptyMap()).whenComplete((v, e) ->
			{
				if (e != null)
				{
					log.warn("retry of {} failed", file, e);
				}
			});
			return;
		}
		publish(file, MigrationStatus.queued(s.getAccountHash(), s.getDisplayName(), file));
		queueUpgrade(file);
	}

	/**
	 * The wizard's Apply. An upgraded account's review ({@link MigrationStatus.State#REVIEW}) is rebuilt in the chosen
	 * mode ({@link #rebuild}); a file not upgraded yet is converted in it (the account must be known: logged in once,
	 * or the file records its id; otherwise the choice is kept and applied at its login).
	 */
	public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry)
	{
		apply(file, mode, carry, OldStock.Answer.LATER);
	}

	/** @param oldStock the answer for items bought over a year ago never sold (recalculate only; {@link OldStock}) */
	public void apply(String file, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry, OldStock.Answer oldStock)
	{
		MigrationStatus s = statuses.get(file);
		if (s == null)
		{
			return;
		}
		if (s.isOpen() && s.getAccountHash() != null
			&& (s.getState() == MigrationStatus.State.REVIEW || s.getState() == MigrationStatus.State.FAILED))
		{
			String of = s.getAccountHash();
			engine.submit(() ->
			{
				// another way would be undone by the next pull (it can have gone up since the window was drawn)
				AccountRuntime a = accounts.get(of);
				return a != null && engine.isSyncFollow() && LedgerSync.siteHas(a.store.state()) ? modeOf(a) : mode;
			}).thenCompose(m -> rebuild(of, m, carry, oldStock)).whenComplete((v, e) ->
			{
				said(s.getAccountHash(), e);
				if (e != null)
				{
					log.warn("rebuild of {} failed", file, e);
				}
			});
			return;
		}
		if (s.getState() != MigrationStatus.State.WIZARD && s.getState() != MigrationStatus.State.FAILED)
		{
			return;
		}
		OldStock.Plan old = oldStockPlan(s.getPreview(), oldStock);
		Map<Integer, MigrationBuild.CarryIn> c = carry == null ? Collections.emptyMap() : new HashMap<>(carry);
		String hash = s.getAccountHash();
		publish(file, s.chose(mode).running(0, 0, s.getPreview() == null ? 0 : s.getPreview().getOrders()));
		migrationThread.execute(() ->
		{
			try
			{
				if (hash == null)
				{
					pendingChoices.put(file, new Object[]{mode, c, old});
					waitForLogin(file, s.getDisplayName());
					return;
				}
				Migrator.Baseline base = baselines.computeIfAbsent(file, this::load);
				convert(file, hash, s.getDisplayName(), mode, c, old, base, false);
			}
			catch (Throwable e)
			{
				fail(file, hash, s.getDisplayName(), e);
			}
		});
	}

	/**
	 * The wizard's old-stock answer with what the dry run found: the units kept for recipes (the group the wizard showed),
	 * and never "used up" when that loss is out of scale for the account ({@link OldStock#lossOutOfScale}: the wizard
	 * doesn't offer it; an answer that still asks for it is taken as decide later).
	 */
	static OldStock.Plan oldStockPlan(MigrationPreview p, OldStock.Answer a)
	{
		OldStock.Summary s = p == null ? null : p.getOldStock();
		if (a == OldStock.Answer.USED && s != null && s.usedUpOutOfScale(p.getV2AllTime()))
		{
			log.info("old stock: used up would cost {} against an all-time profit of {}; left to Unresolved", s.getCost(), p.getV2AllTime());
			a = OldStock.Answer.LATER;
		}
		return OldStock.Plan.of(a, s);
	}

	private final Map<String, Object[]> pendingChoices = new ConcurrentHashMap<>();

	/** "Looks right": recorded for the scoped account (null = every upgraded account); the banner goes away. */
	public CompletableFuture<Integer> confirm(String hash)
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			int n = 0;
			for (AccountRuntime a : accounts.values())
			{
				if ((hash == null || hash.equals(a.hash)) && !a.confirmed() && !a.failed())
				{
					a.v1.confirm();
					publishUpgraded(a);
					n++;
				}
			}
			return n;
		});
	}

	// ------------------------------------------------------------------ review and rebuild

	/** An upgraded account's review numbers (the wizard), by hash, until applied or cancelled. */
	private final Map<String, MigrationPreview> reviews = new ConcurrentHashMap<>();
	/** The review each account waits for, by hash: one closed meanwhile isn't it any more, and its numbers are dropped. */
	private final Map<String, Object> reviewing = new ConcurrentHashMap<>();

	/**
	 * "Review…" (banner or Data screen): the wizard's numbers are recomputed from the account's frozen v1 file in the
	 * background, then its status turns {@link MigrationStatus.State#REVIEW}. The account keeps recording meanwhile.
	 * False when the account isn't upgraded from a v1 file here.
	 */
	public CompletableFuture<Boolean> review(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			String file = a == null ? null : a.v1.fileName();
			AccountState state = a == null ? null : a.store.state();
			if (file == null || converting.contains(hash) || !V1Archive.has(profile.gameRoot(), hash, file))
			{
				return false;
			}
			MigrationStatus cur = statuses.get(file);
			if (cur != null && (cur.getState() == MigrationStatus.State.REVIEW || cur.getState() == MigrationStatus.State.RUNNING))
			{
				return true;
			}
			// as a rebuild now would count them; what the player had recalculated counts in order there
			Map<String, Long> late = new HashMap<>();
			Set<String> waiting = lateTrades(engine.snapshot(), hash);
			if (!waiting.isEmpty())
			{
				noteLate(a, syncSection(a.store.state().json()), ledgerStore().dead(hash), late);
				late.keySet().retainAll(waiting);
			}
			Map<String, String> orderIds = a.v1.orderIds();
			publish(file, (cur == null ? MigrationStatus.queued(hash, a.displayName(), file).opened(true) : cur).running(-1, 0, 0));
			Object asked = new Object();
			reviewing.put(hash, asked);
			notCalculated.remove(hash);
			JsonObject claim = a.store.state().claim();
			migrationThread.execute(() ->
			{
				if (reviewing.get(hash) != asked)
				{
					return; // closed before it began
				}
				try
				{
					V1Source source;
					try
					{
						source = Claims.history(profile.gameRoot(), hash, file, orderIds, claim, LeftOutTrades.of(state, profile.gameRoot()));
						source.sha256();
					}
					catch (IOException | RuntimeException e)
					{
						log.warn("review of {}: its 1.x history can't be read as the claim kept it", hash, e);
						source = onLedger(() -> historySince(accounts.get(hash), file, null).source);
					}
					source = source.withArrivals(late);
					Migrator.Baseline base = load(source);
					MigrationPreview p = preview(source, base);
					onLedger(() ->
					{
						AccountRuntime b = accounts.get(hash);
						if (reviewing.remove(hash, asked) && b != null && !converting.contains(hash))
						{
							Map<Integer, com.flippingutilities.v2.model.Pool> held = new HashMap<>();
							StillHeld.of(StillHeld.notes(engine.stillHeld(hash))).forEach((item, in) -> held.put(item, in.pool));
							reviews.put(hash, p.withHeld(held));
							publishUpgraded(b);
						}
						return null;
					});
				}
				catch (Throwable e)
				{
					log.warn("review of {}: couldn't compute its numbers", hash, e);
					said(hash, plain(hash, e));
					try
					{
						onLedger(() ->
						{
							AccountRuntime b = accounts.get(hash);
							if (reviewing.remove(hash, asked) && b != null)
							{
								publishUpgraded(b);
							}
							return null;
						});
					}
					catch (Exception x)
					{
						log.debug("review of {}", hash, x);
					}
				}
			});
			return true;
		});
	}

	/** The review closed without applying: the account's status is as before. */
	public CompletableFuture<Void> cancelReview(String hash)
	{
		return engine.submit(() ->
		{
			reviewing.remove(hash);
			reviews.remove(hash);
			AccountRuntime a = accounts.get(hash);
			if (a != null && !converting.contains(hash))
			{
				publishUpgraded(a);
			}
			return null;
		});
	}

	/** One rebuild's state between its steps. */
	private static final class Rebuild
	{
		String hash;
		String file;
		String name;
		long cutover;
		/** The orders of the file that went on since, as the upgrade read them. */
		final Map<String, MigrationBuild.Then> then = new HashMap<>();
		/** {@link Migrator#DROPPED}. */
		final Set<String> dropped = new java.util.TreeSet<>();
		/** {@link Migrator.Baseline#exact}. */
		final Map<String, MigrationBuild.Then> exact = new HashMap<>();
		boolean wasPlaying;
		/** The accounts whose journals hold something of this one, or the other way round, before its folder went. */
		Set<String> linked = Collections.emptySet();
		boolean wasConfirmed;
		/** When the user did, 0: only 2.0 noted it. */
		long confirmedByUserAt;
		Filepath dir;
		Filepath aside;
		JsonObject sync;
		MigrationPreview preview;
		/** The 1.x file's own ids of orders 2.0 recorded the start of ({@link V1Sync#ALIASES}). */
		com.google.gson.JsonElement orderIds;
		Map<String, String> orderIdsByFile = Collections.emptyMap();
		/**
		 * Orders of the file that 2.0 heard of late, and when, if osrs.cloud has the account: it and the other PCs have them as that late,
		 * and a purchase that late funds no earlier sale. With its own time here, this PC would match the same trades otherwise.
		 */
		final Map<String, Long> late = new HashMap<>();
		/** Those of them another PC's orders gave ({@link V1Sync#takenIds}). */
		Map<String, String> takenIds = Collections.emptyMap();
		/** What the user chose to keep though the 1.x file lacks it ({@link V1Sync#KEPT}). */
		com.google.gson.JsonElement kept;
		/** Those of them, and others, to write into the file when the user asks ({@link V1Sync#REMIRROR}). */
		com.google.gson.JsonElement remirror;
		/** What 1.x removed from the file, and the user wasn't asked about yet or didn't answer ({@link V1Sync#PENDING_DELETIONS}). */
		com.google.gson.JsonElement pending;
		/** What 1.x saw in the GE slots last ({@link V1LastOffers}): the file read again can be an older copy. */
		com.google.gson.JsonElement lastOffers;
		com.google.gson.JsonElement lastOffersOf;
		final List<StoredRecord> facts = new ArrayList<>();
		final List<StoredRecord> choices = new ArrayList<>();
		/** The file the account takes over ({@link #claim}), or null. */
		String claims;
		/** What the account has of that, or of a claim before ({@link Claims#claim}). Null: none. */
		JsonObject claimed;
		/** What it had imported from other 1.x files ({@link AccountState#IMPORTS}). Null: nothing. */
		JsonObject imports;
		/** Its file is its own by name only ({@link AccountState#BY_NAME}), and what is known of that ({@link AccountState#OWN}). Or null. */
		com.google.gson.JsonElement byName;
		com.google.gson.JsonElement byNameOwn;
		com.google.gson.JsonElement named;
		com.google.gson.JsonElement recordedAs;
		/** It stands in as a compressed copy: the account has a file of its own. */
		boolean claimsCopy;
		/** The claimed file as it was, for a way back ({@link V1Archive#original}). */
		String original;
		/** The account's own file, when it takes over another, or 2.0's copy of it. */
		Filepath ownFile;
		/** What is kept of that ({@link V1Archive#own}). */
		String own;
		/** The account had a file of its own, but what 1.x made of it isn't known any more ({@link Claims#WITHOUT_OWN}). */
		boolean withoutOwn;
		/** What the claim kept of its own file can't be read any more: this has all of it too. */
		Filepath ownAgain;
		/** The units of old stock the player still has ({@link StillHeld}) that results use, and the pools the upgrade put them in. */
		Map<String, List<long[]>> heldUsed = Collections.emptyMap();
		final List<StoredRecord> heldMoves = new ArrayList<>();
		MigrationBuild.Closings closings;

		List<String> kept()
		{
			return java.util.stream.Stream.of(original, own).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toList());
		}

		/** The way the past counts when nobody asks for another one: osrs.cloud has it so, or the user picked it. Null: the recommended one. */
		MigrationMode stays;
		boolean picked;
		/** The copy of the claimed file, until it stands in. */
		Filepath copy;
		/** What the account gives back ({@link #unclaim}), or null. */
		GivenBack back;
		/** A claim of a file the account had given back: its trades. All that is left of them here is that they went. */
		final Set<String> takenAgain = new HashSet<>();
		/** The same for what an upgrade makes of the file's recipes and pools: when that has to be said, by id. */
		final Map<String, Long> choicesAgain = new HashMap<>();
		/** Every file it gave back: goes along ({@link AccountState#gaveBack}). */
		com.google.gson.JsonArray gaveBack;
		/** Orders of the file it is made from that aren't its own. */
		Set<String> leftOut = Collections.emptySet();
		/** The account's record, as it was. */
		AccountRecord record;
		/** The key of its {@link #statuses status}: the file, or {@link #NO_FILE}. */
		String key;
		/** {@link Migrator#FROM_BACKUP}, or 0. */
		long backupAt;
		/** The new history is the account's: whatever fails now, the old one doesn't come back. */
		boolean committed;
		/** The first fill of each order that has more of them, where the site has them too ({@link LedgerSync#FIRST_PARTS}): its units. */
		final Map<String, Long> firstParts = new HashMap<>();
		/** The choices without effect the user was told of and has dismissed ({@link #CHOICES_LOST_ARE}), or null. */
		String choicesSeen;
	}

	/**
	 * Rebuilds an upgraded account from its frozen v1 file in {@code mode} (the review's Apply; replaces 1.x-era
	 * "Redo setup"). The account's folder is moved aside (never deleted; a backup is taken first), the v1 file is
	 * converted again with the original cutover, then what 2.0 recorded since the cutover is carried over: trades,
	 * fills and movements (a trade the file has too gets only what it lacks), and the choices made in 2.0 (decisions,
	 * policies, groups) are applied again. Offers seen meanwhile wait in {@code .pending}. A failure puts the old
	 * folder back, until the new one is marked finished ({@link #rebuildFinish}).
	 *
	 * @param mode     null = as before when that is osrs.cloud's or the user's, else the recommended mode ({@link MigrationPolicy#defaultMode})
	 * @param carry    the items the player ticked or unticked ({@link MigrationBuild.CarryIn#NONE}) in the wizard; every other one stays as it
	 *                 was said before
	 * @param oldStock the old-stock answer (null = decide later)
	 */
	public CompletableFuture<Boolean> rebuild(String hash, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		OldStock.Answer oldStock)
	{
		return rebuild(hash, mode, carry, oldStock, true, Collections.emptyMap());
	}

	/**
	 * The account once more as it is, with other ids for some of its orders: the site has them under those ({@link OldOrders}). What the
	 * player chose about them goes along. False when there is no 1.x file to read them from.
	 *
	 * @param ids the ids the orders have here -> the site's
	 */
	CompletableFuture<Boolean> renameOrders(String hash, Map<String, String> ids)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			JsonObject m = a == null ? new JsonObject() : a.store.state().section("migration");
			return m.has(Migrator.MODE) ? MigrationMode.fromWire(m.get(Migrator.MODE).getAsString()) : MigrationMode.RECALC;
		}).thenCompose(mode -> rebuild(hash, mode, null, null, false, ids));
	}

	private CompletableFuture<Boolean> rebuild(String hash, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		OldStock.Answer oldStock, boolean reviewed, Map<String, String> ids)
	{
		CompletableFuture<Boolean> done = new CompletableFuture<>();
		engine.submit(() -> rebuildStart(hash, null, mode, ids, null)).whenComplete((r, e) ->
		{
			if (e != null)
			{
				done.completeExceptionally(e instanceof java.util.concurrent.CompletionException && e.getCause() != null
					? e.getCause() : e);
			}
			else if (r == null)
			{
				done.complete(false);
			}
			else
			{
				migrationThread.execute(() -> rebuildRun(r, mode, carry, oldStock, reviewed, done));
			}
		});
		return done;
	}

	/** The order a trade or fill is of, else null. */
	private static String orderOf(LedgerRecord r)
	{
		return r instanceof TradeRecord ? ((TradeRecord) r).getId() : r instanceof FillRecord ? ((FillRecord) r).getTradeId() : null;
	}

	/** Ledger thread: the account stops, what it holds is collected, its folder is moved aside. */
	private Rebuild rebuildStart(String hash, String claims, MigrationMode mode, Map<String, String> ids, GivenBack back)
		throws IOException
	{
		AccountRuntime a = accounts.get(hash);
		if (a == null || a.v1.fileName() == null && claims == null && back == null)
		{
			return null;
		}
		acquirePrimary();
		if (a.store.isReadOnly())
		{
			throw new IllegalStateException("A newer version of the plugin writes this account");
		}
		if (converting.contains(hash))
		{
			throw new IllegalStateException("This account is being rebuilt already");
		}
		if (!settleGivenBack(a))
		{
			throw new IllegalStateException(HELD);
		}
		Rebuild r = new Rebuild();
		r.hash = hash;
		r.file = a.v1.fileName();
		r.name = V1Files.withoutEarlier(a.displayName());
		r.claims = claims;
		if (claims != null)
		{
			String who = r.name == null ? "This account" : r.name;
			if (V1Archive.standsIn(profile.gameRoot(), hash) || a.store.state().claim() != null)
			{
				throw new IllegalStateException(who + " has a history from before 2.0 already");
			}
			if (V1Archive.hasCopies(profile.gameRoot(), hash))
			{
				// one of them would be read instead of the file as soon as that lacks some of its trades
				throw new IllegalStateException(who + " has a 1.x file that was compressed and written back since, so it can't take over another one");
			}
			r.ownFile = r.file == null ? null : profile.gameRoot().joinSegment(r.file);
			r.claimsCopy = r.ownFile != null && r.ownFile.exists();
			r.ownFile = r.claimsCopy ? r.ownFile : null;
			r.file = r.claimsCopy ? r.file : claims;
			r.leftOut = LeftOutTrades.of(a.store.state(), profile.gameRoot(), claims);
			r.leftOut.addAll(leavesOut.getOrDefault(claims, Collections.emptySet()));
		}
		else if (back != null)
		{
			r.back = back;
			r.file = back.own();
			r.leftOut = LeftOutTrades.of(a.store.state(), profile.gameRoot()); // (its own file can have trades of one it gave back before)
		}
		else if (!V1Archive.has(profile.gameRoot(), hash, r.file))
		{
			throw new IllegalStateException(r.file + " is gone: there is nothing to rebuild from");
		}
		else
		{
			r.leftOut = LeftOutTrades.of(a.store.state(), profile.gameRoot());
		}
		JsonObject m = a.store.state().section("migration");
		r.cutover = m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong()
			: m.has("convertedAt") ? m.get("convertedAt").getAsLong() : options.now();
		r.backupAt = m.has(Migrator.FROM_BACKUP) ? m.get(Migrator.FROM_BACKUP).getAsLong() : 0;
		r.choicesSeen = m.has(CHOICES_LOST_ARE) && !m.has(CHOICES_LOST) ? m.get(CHOICES_LOST_ARE).getAsString() : null;
		r.picked = m.has(Migrator.AUTO) && !m.get(Migrator.AUTO).getAsBoolean();
		boolean onSite = engine.isSyncFollow() && LedgerSync.siteHas(a.store.state());
		r.stays = r.picked || onSite ? modeOf(a) : null;
		if (claims != null && a.v1.fileName() != null)
		{
			catchUp(a); // (what 1.x removed from it since is asked about, and the refusal says so)
			r.ownFile = ownHistory(a, r, onSite, onSite || m.has("merged"));
			r.withoutOwn = r.ownFile == null;
			r.stays = r.withoutOwn ? modeOf(a) : r.stays;
		}
		if (back != null)
		{
			r.picked = !back.auto();
		}
		r.wasConfirmed = back != null ? back.confirmed() : a.confirmed();
		r.confirmedByUserAt = back != null ? back.confirmedByUserAt() : a.v1.confirmedByUserAt();
		r.record = back == null ? null : engine.account(hash).join(); // (the state's one doesn't have the claim's cutover before a login)
		if (r.record == null)
		{
			r.record = a.store.state().account();
		}
		r.gaveBack = a.store.state().gaveBack().deepCopy();
		MigrationPreview open = reviews.get(hash); // (refused, it stays open: another way can still do)
		r.preview = claims == null && back == null ? open : null; // (of another history than it gets now)
		JsonObject state = a.store.state().json();
		r.sync = syncSection(state);
		catchUp(a);
		r.claimed = back != null ? null : a.store.state().claim();
		V1BackupFile.Content file;
		if (claims != null)
		{
			// (what the rebuild will read: that file and the account's own)
			V1Source own = r.ownFile == null ? null : new V1Source(r.file, r.ownFile).withOrderIds(a.v1.orderIds()).without(r.leftOut);
			V1Source taken = V1Source.file(profile, claims).withOrderIds(a.v1.takenIds()).without(r.leftOut); // (it can have had the file before)
			file = new V1BackupFile.Content(own == null ? taken : taken.withOwn(own));
		}
		else if (back != null)
		{
			file = r.file == null ? null : new V1BackupFile.Content(back.source(profile).withOrderIds(a.v1.orderIds()).without(r.leftOut));
		}
		else
		{
			History h = historySince(a, r.file, r.claimed);
			file = h.content;
			if (h.own != null)
			{
				r.ownAgain = h.own;
			}
			else if (r.claimed != null && h.without)
			{
				MigrationMode way = mode != null ? mode : r.stays;
				if (!onSite && way == MigrationMode.HYBRID)
				{
					throw new IllegalStateException(withoutOwn(r.file, r.claimed));
				}
				r.claimed = Claims.withOwn(r.claimed, null);
			}
		}
		// a history the site has too comes back from there (and holds trades that never were in this file)
		// (nor does an account that took its file over hold only what came from it)
		r.byName = m.get(AccountState.BY_NAME);
		r.byNameOwn = m.get(AccountState.OWN);
		r.named = m.get(AccountState.NAMED);
		r.recordedAs = m.get(AccountState.RECORDED_AS);
		if (m.has(UPGRADE_FAILED) && r.file != null && names(r.file, hash))
		{
			r.named = new com.google.gson.JsonPrimitive(true);
		}
		if (back != null && r.recordedAs != null
			&& SharedTrades.nameOf(back.claim.get("file").getAsString()).equals(r.recordedAs.getAsJsonObject().get("file").getAsString()))
		{
			r.recordedAs = null; // (that file goes)
		}
		r.imports = state.has(AccountState.IMPORTS) ? state.getAsJsonObject(AccountState.IMPORTS).deepCopy() : null;
		if (back != null && r.imports != null)
		{
			r.imports.remove(back.claim.get("file").getAsString()); // (1.x saved it again since: that counted as an import)
		}
		// (nor does taking the site's ids lose anything: what 1.x removed from the file comes from the journal, as the upgrade read it)
		if (claims == null && back == null && ids.isEmpty() && r.claimed == null && !m.has("merged") && !(r.sync != null && r.sync.has(LedgerSync.RECONCILED) && r.sync.get(LedgerSync.RECONCILED).getAsBoolean()))
		{
			int missing = a.v1.missingFrom(file, r.cutover);
			if (missing > 0 && r.sync != null && r.sync.has(LedgerSync.RECONCILED))
			{
				// made again already, and what came from the site before isn't back yet
				throw new IllegalStateException(STILL_COMING);
			}
			if (missing > 0)
			{
				throw new IllegalStateException(lacking(a, r.file, missing));
			}
		}
		r.wasPlaying = a.player != null;
		r.linked = engine.journalsOf(hash);
		r.dir = profile.accountsDir().joinSegment(hash);
		r.aside = Asides.next(profile.accountsDir(), hash, claims != null ? Asides.CLAIM : back != null ? Asides.UNCLAIM : Asides.REBUILD,
			options.now());
		if (claims != null)
		{
			r.claimed = null; // copyClaimed, once there is a copy
		}
		reviews.remove(hash);
		converting.add(hash);
		try
		{
			stopPlaying(a, options.now());
			catchUp(a); // a 1.x save not imported yet: the rebuild reads the file, the facts must match it
			if (claims != null)
			{
				copyClaimed(r);
			}
			else if (r.ownAgain != null)
			{
				try
				{
					r.own = V1Archive.own(profile.gameRoot(), hash, r.ownAgain, options);
				}
				catch (IOException e)
				{
					throw notCopied(r.ownAgain.getFileName(), e);
				}
				r.claimed = Claims.withOwn(r.claimed, r.own);
			}
			if (back != null && back.isStale(profile))
			{
				throw new IllegalStateException("1.x is saving this account's file right now. Nothing changed. Try again in a moment.");
			}
			backupBefore(a, r);
			String backedUp = journalEnds(a);
			engine.flush().join();
			Set<Long> dead = ledgerStore().dead(hash);
			boolean all = claims != null || file == null;
			folderOperation(a, true, () ->
			{
				r.closings = new MigrationBuild.Closings();
				r.firstParts.clear();
				r.then.clear();
				r.dropped.clear();
				r.late.clear();
				r.exact.clear();
				r.takenAgain.clear();
				r.choicesAgain.clear();
				JsonObject v1 = a.store.state().v1() == null || back != null && r.file == null ? new JsonObject() : a.store.state().v1();
				r.orderIds = v1.get(V1Sync.ALIASES);
				r.takenIds = back != null && r.file == null ? new HashMap<>() : a.v1.takenIds(); // (they are about its files)
				OldOrders.take(r.takenIds, ids);
				r.orderIdsByFile = V1Sync.targets(r.orderIds, r.takenIds);
				r.kept = V1Sync.renamed(v1.get(V1Sync.KEPT), ids);
				r.remirror = V1Sync.renamed(v1.get(V1Sync.REMIRROR), ids);
				r.pending = claims == null ? V1Sync.renamed(v1.get(V1Sync.PENDING_DELETIONS), ids) : null;
				r.lastOffers = v1.get(V1LastOffers.KEY);
				r.lastOffersOf = v1.get(V1LastOffers.OF);
				if (back != null && (r.lastOffersOf == null || r.lastOffersOf.equals(back.claim.get("file"))))
				{
					// those the slots of the file that goes had: the account's own file says what it had
					r.lastOffers = r.lastOffersOf = null;
				}
				Map<String, StoredRecord> marks = new HashMap<>();
				Set<String> gone = new HashSet<>();
				collect(a, r, dead, ids, (rec, e) ->
				{
					if (!all && back == null && rec instanceof TradeRecord && Edits.markedAt((TradeRecord) rec) > 0)
					{
						marks.merge(((TradeRecord) rec).getId(), StoredRecord.of(e.getArrivedAt(), e.getItems(), rec),
							(x, y) -> Edits.markedAt((TradeRecord) x.getRecord()) > Edits.markedAt((TradeRecord) y.getRecord()) ? x : y);
						if (((TradeRecord) rec).isGivenBack())
						{
							gone.add(((TradeRecord) rec).getId());
						}
					}
					if ((rec instanceof DecisionRecord && CarriedChoices.isPlayers((DecisionRecord) rec))
						|| rec instanceof PolicyRecord
						|| (rec instanceof GroupRecord && com.flippingutilities.v2.sync.LatentFeatures.GROUPS_READY))
					{
						r.choices.add(StoredRecord.of(e.getArrivedAt(), e.getItems(), OldOrders.renamed(rec, ids)));
					}
					else if (e.isRemote() && ids.containsValue(orderOf(rec)))
					{
						return; // the site's copy of such an order: that comes back from there, and this PC's own one has its id now
					}
					else if (StillHeld.isMove(rec))
					{
						r.heldMoves.add(StoredRecord.of(e.getArrivedAt(), e.getItems(), OldOrders.renamed(rec, ids)));
					}
					// the first login's offers can come in the millisecond of the upgrade; and 1.x drops an order it had open once the
					// next one of the item comes: all of it is 2.0's then, what the upgrade read of it too
					// (of an account that takes a file over: all it has, none of it came from that file)
					// (of one that gives it back: all but its trades, and none of it is in a file when the account has no other)
					else if (rec instanceof TradeRecord && (all || e.getArrivedAt() >= r.cutover || !file.has(((TradeRecord) rec).getId()))
						|| rec instanceof com.flippingutilities.v2.model.FillRecord && (all || e.getArrivedAt() >= r.cutover
						|| !file.has(((com.flippingutilities.v2.model.FillRecord) rec).getTradeId()))
						|| rec instanceof com.flippingutilities.v2.model.MovementRecord && (claims != null || e.getArrivedAt() > r.cutover))
					{
						r.facts.add(StoredRecord.of(e.getArrivedAt(), e.getItems(), OldOrders.renamed(rec, ids)));
					}
				});
				// trades of its file that were given back on another PC: the site can have them under another account by now, and tells
				// this one nothing any more (before the other facts: what was recorded since counts more)
				gone.forEach(id -> r.facts.add(0, marks.get(id)));
				gone.removeIf(id -> !((TradeRecord) marks.get(id).getRecord()).isGivenBack()); // (taken again)
				if (!gone.isEmpty())
				{
					gone.addAll(r.leftOut);
					r.leftOut = gone;
				}
				if (back != null)
				{
					r.gaveBack = back.entry(r.gaveBack, r.aside, options.now());
				}
				if (claims != null)
				{
					takeAgain(r, file);
					oneOrderEach(r);
				}
				if (claims == null || r.ownFile != null)
				{
					Set<String> inFile = new HashSet<>();
					ids.forEach((id, to) ->
					{
						if (file != null && file.has(id))
						{
							inFile.add(to);
						}
					});
					noteThen(a, r, id -> file != null && file.has(id) || inFile.contains(id), ids, dead); // (else no upgrade read any of its orders here)
				}
				if (file != null) // (the account that gives a file back can have no other)
				{
					noteExact(a, r, file, dead);
				}
				r.heldUsed = StillHeld.used(a.store, dead, StillHeld.notes(StillHeld.records(r.choices)));
				noteFirstParts(a, r, dead);
				noteLate(a, r.sync, dead, r.late);
				ids.forEach((id, to) ->
				{
					Long arrived = r.late.remove(id);
					if (arrived != null)
					{
						r.late.put(to, arrived);
					}
				});
				r.late.keySet().removeAll(r.takenAgain);
				if (!backedUp.equals(journalEnds(a)))
				{
					// another client flushed its fills meanwhile: the folder goes once a backup holds all of it
					backupBefore(a, r);
				}
				a.close();
				profile.closeAccount(hash);
				movePendingOut(r.dir, hash);
				Dirs.move(r.dir, r.aside);
				if (r.claimsCopy)
				{
					V1Archive.standFor(profile.gameRoot(), hash, r.copy);
				}
			});
			accounts.remove(hash);
			away.add(hash); // the review or a page can still ask for it
			// the engine forgets the account (a rebuild would create an empty folder, in the way of the conversion's swap)
			engine.open().join();
			r.key = r.file == null ? NO_FILE + hash : r.file;
			MigrationStatus s = statuses.get(r.key);
			publish(r.key, (s == null ? MigrationStatus.queued(hash, r.name, r.file).opened(true) : s).running(0, 0, 0));
			log.info("rebuild of {}: {} moved aside; {} facts and {} choices since the upgrade are carried over", hash,
				r.aside.getFileName(), r.facts.size(), r.choices.size());
			return r;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("rebuild of {} couldn't start: its history stays as it was", hash, e);
			rebuildStopped(r);
			if (e instanceof IOException)
			{
				throw new IllegalStateException(heldAside.containsKey(hash) ? AWAY : folderOperationFailed((IOException) e), e);
			}
			throw e;
		}
	}

	/** What a rebuild looks at. */
	private interface Look
	{
		void at(LedgerRecord r, com.flippingutilities.v2.storage.JournalEntry e);
	}

	/** Reads the journal for what the new history gets of it: without what an account gives back. */
	private static void collect(AccountRuntime a, Rebuild r, Set<Long> dead, Map<String, String> ids, Look look) throws IOException
	{
		boolean[] again = {true};
		while (again[0])
		{
			again[0] = false;
			r.facts.clear();
			r.choices.clear();
			r.heldMoves.clear();
			a.store.loadAll(e ->
			{
				LedgerRecord rec = e.getRecord();
				if (dead.contains(e.getPosition()))
				{
					return;
				}
				r.closings.add(OldOrders.renamed(rec, ids)); // (made again of the same units, one keeps its id; those of what goes too: osrs.cloud has them)
				if (r.back != null)
				{
					// (an order that went on: what was read of it before belongs to it too)
					again[0] |= rec instanceof TradeRecord && r.back.stays((TradeRecord) rec);
					String trade = rec instanceof TradeRecord ? ((TradeRecord) rec).getId() : rec instanceof FillRecord ? ((FillRecord) rec).getTradeId() : null;
					if (again[0] || (trade != null ? r.back.goes(trade) : r.back.isAbout(rec)))
					{
						return;
					}
				}
				look.at(rec, e);
			});
		}
	}

	/** The account takes over a file it had given back: later than that, or the site and the other PCs would still go by it. */
	private void takeAgain(Rebuild r, V1BackupFile.Content file)
	{
		Map<String, DecisionRecord> said = new HashMap<>();
		for (StoredRecord s : r.choices)
		{
			if (s.getRecord() instanceof DecisionRecord)
			{
				said.merge(((DecisionRecord) s.getRecord()).getId(), (DecisionRecord) s.getRecord(), (x, y) -> Edits.changedAt(x) > Edits.changedAt(y) ? x : y);
			}
		}
		said.values().removeIf(d -> !d.isGivenBack() || !CarriedChoices.ofTheFile(d) || CarriedChoices.trades(d).stream().noneMatch(file::has));
		said.values().forEach(d -> r.choicesAgain.put(d.getId(), Math.max(options.now(), Edits.changedAt(d) + 1)));
		r.choices.removeIf(s -> s.getRecord() instanceof DecisionRecord && said.containsKey(((DecisionRecord) s.getRecord()).getId()));
		Map<String, StoredRecord> latest = new HashMap<>();
		for (StoredRecord s : r.facts)
		{
			if (s.getRecord() instanceof TradeRecord && file.has(((TradeRecord) s.getRecord()).getId()))
			{
				latest.merge(((TradeRecord) s.getRecord()).getId(), s,
					(x, y) -> Edits.markedAt((TradeRecord) x.getRecord()) > Edits.markedAt((TradeRecord) y.getRecord()) ? x : y);
			}
		}
		latest.values().removeIf(s -> !((TradeRecord) s.getRecord()).isGivenBack());
		if (latest.isEmpty())
		{
			return;
		}
		r.takenAgain.addAll(latest.keySet());
		r.facts.removeIf(s -> s.getRecord() instanceof TradeRecord && latest.containsKey(((TradeRecord) s.getRecord()).getId()));
		for (StoredRecord s : latest.values())
		{
			TradeRecord t = (TradeRecord) s.getRecord();
			r.facts.add(StoredRecord.of(s.getArrivedAt(), s.getItems(), t.taken(Math.max(options.now(), Edits.markedAt(t) + 1))));
		}
	}

	/**
	 * What says what 1.x made of the account's own trades, when it takes over another file: its own file, or a copy with more of the
	 * trades that came from it. It can be gone or damaged, 1.x can have started it anew, or offers were removed there and 2.0 asks about
	 * them still. What only the file has came after the copy: 2.0 recorded it as its own.
	 *
	 * @param onSite its results come back from osrs.cloud
	 * @param others it has trades from elsewhere too, that no file of its own ever had
	 * @return null: nothing says it, and nothing here needs it
	 */
	private Filepath ownHistory(AccountRuntime a, Rebuild r, boolean onSite, boolean others) throws IOException
	{
		String name = a.v1.fileName();
		int missing = r.ownFile == null ? UNREADABLE : lacks(a, r.ownFile, r.cutover);
		boolean read = missing != UNREADABLE;
		Filepath best = read ? r.ownFile : null;
		if (missing > 0)
		{
			List<Filepath> copies = new ArrayList<>(com.flippingutilities.v2.storage.export.RollingBackups.v1Copies(profile, a.hash));
			copies.add(profile.gameRoot().joinSegment(V1BackupFile.nameOf(name)));
			for (Filepath f : copies)
			{
				int n = missing == 0 || !f.exists() ? UNREADABLE : lacks(a, f, r.cutover);
				best = n < missing ? f : best;
				missing = Math.min(n, missing);
			}
		}
		if (missing == 0 || best != null && others)
		{
			return best;
		}
		if (read)
		{
			throw new IllegalStateException(lacking(a, name, missing));
		}
		if (r.ownFile != null && isHeld(r.ownFile))
		{
			throw notCopied(name, null);
		}
		MigrationMode mode = modeOf(a);
		if (!onSite && mode != MigrationMode.RECALC)
		{
			String folder = profile.gameRoot().toString().replace('\\', '/');
			throw new IllegalStateException(name + (r.ownFile == null ? " is gone" : " is damaged")
				+ (mode == MigrationMode.HYBRID ? ", and the profit 1.x showed is in it. " : ", and what you bought before 2.0 is in it. ")
				+ (r.ownFile == null ? "Put it" : "Put a good copy of it") + " back into "
				+ folder.substring(Math.max(0, folder.lastIndexOf(".runelite/"))) + " first");
		}
		return null;
	}

	/** An account's history from 1.x files. */
	@lombok.Value
	private static class History
	{
		V1Source source;
		V1BackupFile.Content content;
		/** Read instead of the claim's copy of the account's own file. Null: that copy was read, or nothing. */
		Filepath own;
		/** Its own file isn't in it: nothing readable has it. */
		boolean without;
	}

	/**
	 * What a rebuild or a review reads. When the copy a claim kept of the account's own file is gone or damaged, that file itself or
	 * another copy does, if it is surely this account's and has all that came from it ({@link V1Sync#isOwnCopy}).
	 *
	 * @param claim the account's, or null to look it up
	 */
	private History historySince(AccountRuntime a, String file, JsonObject claim) throws IOException
	{
		JsonObject c = claim != null ? claim : a.store.state().claim();
		boolean without = c != null && c.has(Claims.WITHOUT_OWN);
		Set<String> leftOut = LeftOutTrades.of(a.store.state(), profile.gameRoot()); // (a file it gave back isn't its own, whatever its name is)
		if (!without)
		{
			try
			{
				V1Source s = Claims.history(profile.gameRoot(), a.hash, file, a.v1.orderIds(), c, leftOut);
				return new History(s, new V1BackupFile.Content(s), null, false);
			}
			catch (IOException | RuntimeException e)
			{
				if (c == null || !c.has(Claims.OWN))
				{
					throw e;
				}
				log.warn("account {}: its 1.x history can't be read as the claim kept it", a.hash, e);
			}
		}
		V1Source claimed = Claims.history(profile.gameRoot(), a.hash, file, a.v1.orderIds(), Claims.withOwn(c, null), leftOut);
		V1BackupFile.Content alone = new V1BackupFile.Content(claimed); // (when this one can't be read, no other copy helps)
		JsonObject m = a.store.state().section("migration");
		long cutover = m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong() : options.now();
		List<Filepath> copies = new ArrayList<>(com.flippingutilities.v2.storage.export.RollingBackups.v1Copies(profile, a.hash));
		copies.add(0, profile.gameRoot().joinSegment(file));
		copies.add(profile.gameRoot().joinSegment(V1BackupFile.nameOf(file)));
		for (Filepath f : copies)
		{
			try
			{
				V1Source own = !f.exists() ? null : new V1Source(file, f).withOrderIds(a.v1.orderIds()).without(leftOut);
				if (own != null && a.v1.isOwnCopy(new V1BackupFile.Content(own), alone, cutover))
				{
					V1Source both = claimed.withOwn(own);
					return new History(both, new V1BackupFile.Content(both), f, false);
				}
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("{} can't be read", f.getFileName(), e);
			}
		}
		return new History(claimed, alone, null, true);
	}

	private static String withoutOwn(String file, JsonObject claim)
	{
		return "What 1.x showed for " + withoutJson(file) + " before it took over " + withoutJson(claim.get("file").getAsString())
			+ " isn't known any more: 2.0's copies of that file are gone or damaged. \"The 2.0 way\" and \"Start at zero\" still work, and nothing changed.";
	}

	/** It can't be read now; a damaged one can be, but isn't a 1.x file. */
	private static boolean isHeld(Filepath file)
	{
		try
		{
			V1BackupFile.isDamaged(file);
			return false;
		}
		catch (IOException e)
		{
			return true;
		}
	}

	private static final int UNREADABLE = Integer.MAX_VALUE;

	/** How many of the account's trades from its 1.x file aren't in this copy of it. */
	private static int lacks(AccountRuntime a, Filepath copy, long cutover) throws IOException
	{
		V1BackupFile.Content in;
		try
		{
			in = new V1BackupFile.Content(new V1Source(a.v1.fileName(), copy).withOrderIds(a.v1.orderIds()));
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("{} can't be read", copy.getFileName(), e);
			return UNREADABLE;
		}
		return a.v1.missingFrom(in, cutover);
	}

	private static String lacking(AccountRuntime a, String file, int missing)
	{
		return file + " lacks " + missing + (missing == 1 ? " trade" : " trades") + " 2.0 has from it, and there is no readable copy"
			+ " with " + (missing == 1 ? "it" : "them") + "; nothing changed. " + (a.v1.pendingDeletions().isEmpty()
			? "\"Add my 2.0 trades to it\" (Settings, Backup and data, Go back to 1.x) puts them back"
			: "First say whether to keep the trades that were removed outside 2.0 (the notice in the sidebar)");
	}

	/** Before anything moves: a full disk, or a file that can't be read, is known then. */
	private void copyClaimed(Rebuild r)
	{
		try
		{
			Filepath file = profile.gameRoot().joinSegment(r.claims);
			r.original = V1Archive.original(profile.gameRoot(), r.hash, file, options);
			if (r.ownFile != null)
			{
				try
				{
					r.own = V1Archive.own(profile.gameRoot(), r.hash, r.ownFile, options);
				}
				catch (IOException e)
				{
					throw notCopied(r.ownFile.getFileName(), e);
				}
			}
			r.claimed = Claims.claim(file, options.now(), r.original, r.aside, r.claimsCopy, r.own,
				leavesOut.getOrDefault(r.claims, Collections.emptySet()));
			if (r.withoutOwn)
			{
				r.claimed.addProperty(Claims.WITHOUT_OWN, true);
			}
			if (r.claimsCopy)
			{
				r.copy = V1Archive.copyToStand(profile.gameRoot(), r.hash, file, options);
			}
		}
		catch (IOException e)
		{
			throw notCopied(r.claims, e);
		}
	}

	private static IllegalStateException notCopied(String file, IOException e)
	{
		return new IllegalStateException(file + " couldn't be copied, so nothing changed. Is the disk full, or does another program"
			+ " have the file open?", e);
	}

	/** A claim, and the way back from one, only happen once there is a backup of what the account had. */
	private void backupBefore(AccountRuntime a, Rebuild r)
	{
		String why = r.claims != null ? Asides.CLAIM : r.back != null ? Asides.UNCLAIM : "before-rebuild";
		if (backup(a, why) == null && (r.claims != null || r.back != null))
		{
			throw new IllegalStateException("What this account has now couldn't be backed up, so nothing changed. Is the disk full?");
		}
	}

	/** A rebuild that couldn't start, whichever step failed: the account has its folder again, now or as soon as it can be moved. */
	private void rebuildStopped(Rebuild r)
	{
		for (String copy : r.kept())
		{
			V1Archive.originalGoes(profile.gameRoot(), copy);
		}
		if (r.copy != null)
		{
			try
			{
				r.copy.deleteIfExists();
			}
			catch (IOException e)
			{
				log.debug("{} stays until it is cleaned up", r.copy.getFileName(), e);
			}
		}
		if (!r.aside.exists())
		{
			converting.remove(r.hash);
			reopen(r.hash, r.wasPlaying, r.linked);
			return;
		}
		try
		{
			rebuildUndo(r);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("rebuild of {}: couldn't put its history back ({} stays aside; tried again every minute, and at the next start)",
				r.hash, r.aside.getFileName(), e);
		}
	}

	/** Offers that were open in the file an account takes over, and that 2.0 went on with: the file's part goes to 2.0's trade. */
	private void oneOrderEach(Rebuild r) throws IOException
	{
		Map<String, String> same = com.flippingutilities.v2.storage.v1.V1OpenOrders.continued(ofFile(r.claims),
			r.facts.stream().map(StoredRecord::getRecord).collect(java.util.stream.Collectors.toList()), r.orderIdsByFile);
		if (same.isEmpty())
		{
			return;
		}
		JsonObject ids = r.orderIds == null || !r.orderIds.isJsonObject() ? new JsonObject() : r.orderIds.getAsJsonObject().deepCopy();
		r.orderIdsByFile = new HashMap<>(r.orderIdsByFile);
		same.forEach((in1x, trade) ->
		{
			com.google.gson.JsonArray to = new com.google.gson.JsonArray();
			to.add(trade);
			to.add(options.now());
			ids.add(in1x, to);
			r.orderIdsByFile.put(in1x, trade);
		});
		r.orderIds = ids;
		log.info("account {}: {} orders were open in {} and went on in 2.0", r.hash, same.size(), r.claims);
	}

	private static void note(JsonObject migration, String key, Rebuild r, MigrationBuild.Then as)
	{
		com.google.gson.JsonArray ids = new com.google.gson.JsonArray();
		r.then.entrySet().stream().filter(e -> e.getValue() == as).map(Map.Entry::getKey).sorted().forEach(id -> ids.add(id));
		if (ids.size() > 0)
		{
			migration.add(key, ids);
		}
	}

	private static List<String> noted(AccountRuntime a, String key)
	{
		JsonElement ids = a.store.state().section("migration").get(key);
		List<String> out = new ArrayList<>();
		if (ids != null && ids.isJsonArray())
		{
			ids.getAsJsonArray().forEach(id -> out.add(id.getAsString()));
		}
		return out;
	}

	/**
	 * The lines the upgrade made of the orders that went on since ({@link Rebuild#then}), for those the file has; and the orders from before
	 * the upgrade that 1.x only saved after it. A rebuild can give those their own time in the journal, so their ids are kept.
	 *
	 * @param has by the id the rebuild gives it
	 * @param ids those that change with this rebuild ({@link OldOrders#ids})
	 */
	private static void noteThen(AccountRuntime a, Rebuild r, java.util.function.Predicate<String> has, Map<String, String> ids, Set<Long> dead)
		throws IOException
	{
		noted(a, Migrator.CAME_LATER).forEach(id -> r.then.put(id, MigrationBuild.Then.NOT_YET));
		Set<String> wentOn = new HashSet<>();
		for (StoredRecord s : r.facts)
		{
			if (s.getRecord() instanceof TradeRecord)
			{
				wentOn.add(((TradeRecord) s.getRecord()).getId());
			}
		}
		wentOn.removeAll(r.takenAgain); // (the file is read as at the first claim)
		wentOn.removeAll(r.leftOut); // (those are another file's)
		if (wentOn.isEmpty())
		{
			return;
		}
		Map<String, TradeRecord> trades = new HashMap<>();
		Map<String, FillRecord> fills = new HashMap<>();
		Map<String, Map<Integer, StoredRecord>> parts = new HashMap<>();
		Map<String, StoredRecord> last = new HashMap<>();
		Set<String> ofFile = new HashSet<>();
		noted(a, Migrator.DROPPED).forEach(id -> ofFile.add(ids.getOrDefault(id, id)));
		for (StoredRecord s : r.facts)
		{
			if (s.getRecord() instanceof TradeRecord)
			{
				last.put(((TradeRecord) s.getRecord()).getId(), s);
			}
			else if (s.getRecord() instanceof FillRecord && s.getArrivedAt() >= r.cutover)
			{
				// (after a kill a journal can have the same line twice)
				parts.computeIfAbsent(((FillRecord) s.getRecord()).getTradeId(), k -> new java.util.TreeMap<>())
					.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), s);
			}
		}
		a.store.loadAll(e ->
		{
			if (e.getArrivedAt() >= r.cutover || dead.contains(e.getPosition()))
			{
				return;
			}
			LedgerRecord rec = OldOrders.renamed(e.getRecord(), ids);
			// (given back is no trade an upgrade read: the site's line of it can stand here though it was taken again since)
			if (rec instanceof TradeRecord && wentOn.contains(((TradeRecord) rec).getId()) && !((TradeRecord) rec).isGivenBack())
			{
				trades.put(((TradeRecord) rec).getId(), (TradeRecord) rec);
				if (Migrator.isOfFile(a.store, e))
				{
					ofFile.add(((TradeRecord) rec).getId());
				}
			}
			else if (rec instanceof FillRecord && ((FillRecord) rec).getSeq() == 0 && wentOn.contains(((FillRecord) rec).getTradeId()))
			{
				fills.put(((FillRecord) rec).getTradeId(), (FillRecord) rec);
			}
		});
		trades.forEach((id, t) ->
		{
			if (r.then.get(id) == MigrationBuild.Then.NOT_YET)
			{
				return; // (what is here from before the upgrade is what a rebuild made of it, not the upgrade)
			}
			FillRecord f = fills.get(id);
			if (t.getFilledQty() == (f == null ? 0 : f.getQty()))
			{
				List<StoredRecord> since = new ArrayList<>(parts.getOrDefault(id, Collections.emptyMap()).values());
				since.removeIf(s -> f != null && ((FillRecord) s.getRecord()).getSeq() == 0);
				if (r.claims != null && since.isEmpty() && last.get(id).getRecord().equals(t))
				{
					return; // it didn't go on here; the file it takes over can know more of it
				}
				since.add(last.get(id));
				boolean gone = f != null && f.getQuality() == Quality.LEGACY && !has.test(id) && ofFile.contains(id);
				if (gone)
				{
					r.dropped.add(id);
				}
				r.then.put(id, new MigrationBuild.Then(t, f, since, gone && !((TradeRecord) last.get(id).getRecord()).isDeleted()));
			}
		});
		for (StoredRecord s : r.facts)
		{
			FillRecord f = s.getRecord() instanceof FillRecord ? (FillRecord) s.getRecord() : null;
			if (f != null && s.getArrivedAt() >= r.cutover && f.getAtMax() < r.cutover && !fills.containsKey(f.getTradeId())
				&& !trades.containsKey(f.getTradeId()))
			{
				r.then.put(f.getTradeId(), MigrationBuild.Then.NOT_YET);
			}
		}
		// (one that went on counts from after the upgrade: what it had then isn't known)
		noted(a, Migrator.AHEAD).stream().filter(id -> parts.getOrDefault(id, Collections.emptyMap()).size() < 2)
			.forEach(id -> r.then.put(id, MigrationBuild.Then.AHEAD));
	}

	/**
	 * The orders this journal has the exact price of, and the file only an estimate ({@link Rebuild#exact}). A released 1.x saves an average
	 * without its fraction, also of the trades 2.0 had written into the file. The site has the exact fills, and refuses others. And those 2.0
	 * recorded, which the file has as one fill that began when the order was placed: then it could go to a sale from before it came.
	 */
	private static void noteExact(AccountRuntime a, Rebuild r, V1BackupFile.Content file, Set<Long> dead) throws IOException
	{
		Map<String, TradeRecord> trades = new HashMap<>();
		a.store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord && !dead.contains(e.getPosition()) && (file.onlyEstimates((TradeRecord) e.getRecord())
				|| e.getArrivedAt() >= r.cutover && file.hasAllOf((TradeRecord) e.getRecord())))
			{
				TradeRecord t = (TradeRecord) e.getRecord();
				trades.put(t.getId(), t.isGivenBack() ? t.asBefore() : t);
			}
		});
		if (trades.isEmpty())
		{
			return;
		}
		Map<String, Map<Integer, StoredRecord>> fills = new HashMap<>();
		a.store.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord && !dead.contains(e.getPosition()) && trades.containsKey(((FillRecord) e.getRecord()).getTradeId()))
			{
				FillRecord f = (FillRecord) e.getRecord();
				fills.computeIfAbsent(f.getTradeId(), k -> new java.util.TreeMap<>()).putIfAbsent(f.getSeq(), StoredRecord.of(e.getArrivedAt(), e.getItems(), f));
			}
		});
		trades.forEach((id, t) ->
		{
			List<StoredRecord> parts = new ArrayList<>(fills.getOrDefault(id, Collections.emptyMap()).values());
			long units = parts.stream().mapToLong(s -> ((FillRecord) s.getRecord()).getQty()).sum();
			long spent = parts.stream().mapToLong(s -> ((FillRecord) s.getRecord()).getSpent()).sum();
			if (units == t.getFilledQty() && spent == t.getSpent() && ((FillRecord) parts.get(0).getRecord()).getSeq() == 0)
			{
				r.exact.put(id, new MigrationBuild.Then(t, (FillRecord) parts.get(0).getRecord(), new ArrayList<>(parts.subList(1, parts.size())), false));
			}
		});
	}

	/** The units of the first fill of every order 2.0 or a later import added to, in a folder the site has all of. */
	private static void noteFirstParts(AccountRuntime a, Rebuild r, Set<Long> dead) throws IOException
	{
		if (r.sync == null || !r.sync.has(LedgerSync.RECONCILED) || !r.sync.get(LedgerSync.RECONCILED).getAsBoolean())
		{
			return;
		}
		Set<String> inParts = new HashSet<>();
		for (StoredRecord s : r.facts)
		{
			if (s.getRecord() instanceof FillRecord && ((FillRecord) s.getRecord()).getSeq() > 0)
			{
				inParts.add(((FillRecord) s.getRecord()).getTradeId());
			}
		}
		if (inParts.isEmpty())
		{
			return;
		}
		a.store.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getSeq() == 0 && !dead.contains(e.getPosition())
				&& inParts.contains(((FillRecord) e.getRecord()).getTradeId()))
			{
				r.firstParts.putIfAbsent(((FillRecord) e.getRecord()).getTradeId(), ((FillRecord) e.getRecord()).getQty());
			}
		});
	}

	/** Trades that came too late to be matched in order, and that the player hasn't had recalculated. */
	private static Set<String> lateTrades(LedgerSnapshot s, String hash)
	{
		Set<String> ids = new HashSet<>();
		// (one of linked accounts names none of them)
		s.getSuggestions().stream().filter(x -> Det.REMATCH.equals(x.getDetector()) && (x.getAccount() == null || hash.equals(x.getAccount())))
			.forEach(x -> ids.addAll(x.getAnchors()));
		return ids;
	}

	/**
	 * {@link Rebuild#late}, with its time in {@code late}: orders with one fill, as the file has them (what else 2.0 recorded of an order is
	 * carried over as it is).
	 */
	private static void noteLate(AccountRuntime a, JsonObject sync, Set<Long> dead, Map<String, Long> late) throws IOException
	{
		if (sync == null || !sync.has(LedgerSync.REGISTERED))
		{
			return;
		}
		Set<String> inParts = new HashSet<>();
		a.store.loadAll(e ->
		{
			if (!(e.getRecord() instanceof FillRecord) || dead.contains(e.getPosition()))
			{
				return;
			}
			FillRecord f = (FillRecord) e.getRecord();
			if (f.getSeq() > 0)
			{
				inParts.add(f.getTradeId());
			}
			else if (e.getArrivedAt() > f.getAtMax())
			{
				late.putIfAbsent(f.getTradeId(), e.getArrivedAt());
			}
		});
		late.keySet().removeAll(inParts);
	}

	private static JsonObject syncSection(JsonObject state)
	{
		return state.has(LedgerSync.SECTION) && state.get(LedgerSync.SECTION).isJsonObject()
			? state.getAsJsonObject(LedgerSync.SECTION).deepCopy() : null;
	}

	/** How far each journal month reaches: a change means something was journaled since. */
	private static String journalEnds(AccountRuntime a) throws IOException
	{
		StringBuilder b = new StringBuilder();
		for (YearMonth m : a.store.months())
		{
			b.append(m).append('=').append(a.store.monthEnd(m)).append(' ');
		}
		return b.toString();
	}

	/**
	 * Snapshots that waited in the account's folder for the player lease ({@code pending-<client>.json}, and what a
	 * crashed fold left) go to {@code accounts/.pending/<hash>}, where the rebuilt account's player folds them; in the
	 * folder set aside nothing reads them again. Same format; named so no client takes them for its own.
	 */
	private void movePendingOut(Filepath dir, String hash) throws IOException
	{
		List<Filepath> found = new ArrayList<>();
		try (java.util.stream.Stream<Filepath> files = Dirs.listing(dir))
		{
			java.util.Iterator<Filepath> it = files.iterator();
			while (it.hasNext())
			{
				Filepath f = it.next();
				String n = f.getFileName();
				if (n.startsWith(AccountRuntime.PENDING_PREFIX) && n.endsWith(".json") && !n.contains(".tmp")
					&& !n.contains(".unreadable-"))
				{
					found.add(f);
				}
			}
		}
		if (found.isEmpty())
		{
			return;
		}
		Filepath to = profile.accountsDir().joinSegment(PreAccountStore.DIR).joinSegment(hash);
		to.createDirectories();
		for (Filepath f : found)
		{
			Dirs.move(f, to.joinSegment("rebuild-" + options.now() + "-" + f.getFileName()));
		}
		log.info("rebuild of {}: {} files of offers waiting for its player lease kept in {}", hash, found.size(),
			PreAccountStore.DIR);
	}

	/** Migration thread: the conversion. */
	private void rebuildRun(Rebuild r, MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carry,
		OldStock.Answer oldStock, boolean reviewed, CompletableFuture<Boolean> done)
	{
		try
		{
			if (r.back != null && r.file == null)
			{
				emptyFolder(r);
				onLedger(() ->
				{
					rebuildFinish(r, MigrationMode.RECALC, null, false);
					return null;
				});
				done.complete(true);
				cleanUpLater();
				return;
			}
			// cleanups run on this thread too: whichever of the two is read here stays while it is
			Set<String> goes = r.back == null ? r.leftOut : r.back.going();
			goes.addAll(r.leftOut);
			V1Source source = (r.back != null ? r.back.source(profile).without(goes).withOrderIds(r.orderIdsByFile)
				: Claims.history(profile.gameRoot(), r.hash, r.file, r.orderIdsByFile, r.claimed, r.leftOut)).withArrivals(r.late);
			r.recordedAs = r.recordedAs == null ? recordedAs(r.file, source.names()) : r.recordedAs;
			Migrator.Baseline base = Migrator.baselineAt(profile, source, host.gson(), r.cutover, r.then, r.exact).withClosings(r.closings);
			int orders = base.getResult().getOrders();
			MigrationPreview p = r.preview;
			MigrationMode m = mode != null ? mode : r.stays;
			if (m == null && r.claimed != null && r.claimed.has(Claims.WITHOUT_OWN))
			{
				m = MigrationMode.RECALC; // the only one that doesn't need what 1.x showed
			}
			if (m == null)
			{
				if (p == null && !MigrationPolicy.small(orders))
				{
					p = preview(source, base);
				}
				m = MigrationPolicy.defaultMode(orders, p);
			}
			OldStock.Plan old = oldStockPlan(p, oldStock == null ? OldStock.Answer.LATER : oldStock);
			if (old.getAnswer() != OldStock.Answer.LATER)
			{
				r.choices.removeIf(c -> CarriedChoices.isOldStock(c.getRecord())); // answered anew
			}
			if (m == MigrationMode.RECALC)
			{
				r.choices.removeIf(c -> Recipes1x.isClosing(c.getRecord())); // (nothing of 1.x's stock is closed then)
			}
			MigrationMode chosen = m;
			// (the player wasn't asked about the stock of a file the account takes over: none of that stays open)
			// ("The 2.0 way" closes nothing, and the window doesn't ask: what was ticked stays noted for the other two)
			Map<Integer, MigrationBuild.CarryIn> held = m == MigrationMode.RECALC ? Collections.emptyMap()
				: StillHeld.answered(r.choices, carry == null ? Collections.emptyMap() : carry, r.heldUsed, options.now());
			if (m == MigrationMode.RECALC && base.getClaimedAllTime() != null && !r.claimed.has(Claims.RECALCULATED))
			{
				V1Source alone = Claims.history(profile.gameRoot(), r.hash, r.file, r.orderIdsByFile, null, r.leftOut);
				r.claimed.addProperty(Claims.RECALCULATED, preview(alone, Migrator.baseline(profile, alone, host.gson())).getV2AllTime());
			}
			publish(r.key, statuses.get(r.key).chose(chosen).running(0, 0, orders));
			Migrator.Outcome o = Migrator.migrate(profile, source, r.hash, r.name, host.game(), chosen, held, r.cutover, host.gson(), base,
				(mode == null || r.back != null) && !r.picked,
				n -> publish(r.key, statuses.get(r.key).running(Math.min(0.9, 0.9 * n / Math.max(1, orders)), n, orders)),
				true, old, b -> writeGivenBack(r, b));
			onLedger(() ->
			{
				rebuildFinish(r, chosen, base, reviewed);
				return null;
			});
			host.metrics().timing(M_CONVERT, o.millis);
			done.complete(true);
			cleanUpLater();
		}
		catch (Throwable e)
		{
			if (r.committed)
			{
				log.warn("the rebuild of {} is done, but something after it failed", r.hash, e);
				done.complete(true);
				return;
			}
			log.warn("rebuild of {} failed; its history is put back as it was", r.hash, e);
			try
			{
				onLedger(() ->
				{
					rebuildUndo(r);
					return null;
				});
			}
			catch (Exception x)
			{
				log.warn("rebuild of {}: couldn't put its history back ({} stays aside; tried again every minute, and at the next start)",
					r.hash, r.aside.getFileName(), x);
			}
			done.completeExceptionally(plain(r.hash, e));
		}
	}

	/** The other PCs and the site hear which trades went. Without osrs.cloud there is nobody to tell. */
	private void writeGivenBack(Rebuild r, com.flippingutilities.v2.storage.JournalBuilder to) throws IOException
	{
		if (r.back != null && r.sync != null)
		{
			r.back.write(profile, r.aside, to, options.now());
		}
	}

	/** Migration thread: the new folder of an account that gives its 1.x file back and has no other. */
	private void emptyFolder(Rebuild r) throws IOException
	{
		long now = options.now();
		AccountState state = AccountState.fresh(r.hash, now);
		if (r.record != null)
		{
			state.setAccount(r.record);
		}
		JsonObject m = state.section("migration");
		m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
		m.addProperty("from", "new");
		m.addProperty(Migrator.CUTOVER, r.cutover);
		m.addProperty(V1Sync.CONFIRMED_AT, now);
		m.addProperty(V1Sync.CONFIRMED_BY_2, true);
		m.addProperty(Migrator.PENDING, true);
		try (com.flippingutilities.v2.storage.JournalBuilder b = new com.flippingutilities.v2.storage.JournalBuilder(profile.accountsDir(), r.hash,
			options, true))
		{
			writeGivenBack(r, b);
			b.finish(state, Months.of(now).minusMonths(1));
		}
	}

	/** Test hook: runs on the ledger thread when a rebuild has carried everything over, before it is marked finished. */
	volatile java.util.function.Consumer<String> beforeRebuildDoneForTest;

	/**
	 * Ledger thread: the rebuilt account opens, what 2.0 recorded since the cutover is carried over. The state saved without {@link
	 * Migrator#PENDING} is what decides: before that every failure and every crash brings the old folder back, and after it none does.
	 */
	private void rebuildFinish(Rebuild r, MigrationMode mode, Migrator.Baseline base, boolean reviewed) throws IOException
	{
		profile.closeAccount(r.hash);
		carrySession(r.aside, r.dir);
		AccountRuntime a = open(r.hash);
		a.takeWriterLease();
		a.store.poll();
		engine.load(r.hash).join();
		a.attach(engine);
		accounts.put(r.hash, a);
		JsonObject m = a.store.state().section("migration");
		long total = engine.totals(0, Long.MAX_VALUE, Collections.singleton(r.hash)).join().getTotal().getProfit();
		boolean ofBoth = base != null && base.getClaimedAllTime() != null;
		m.addProperty(Migrator.V2_ALL_TIME, !ofBoth ? total : mode == MigrationMode.RECALC ? r.claimed.get(Claims.RECALCULATED).getAsLong()
			: mode == MigrationMode.HYBRID ? base.getClaimedAllTime() : 0);
		if (ofBoth)
		{
			com.google.gson.JsonArray both = new com.google.gson.JsonArray();
			both.add(base.getResult().getAllTime());
			both.add(total);
			m.add(Migrator.BOTH, both);
		}
		// still unfinished (Migrator.PENDING) until what 2.0 recorded since the cutover is carried over: a crash before
		// then puts the history aside back at the next start (recoverRebuilds)
		m.addProperty(Migrator.LARGE, base != null && !MigrationPolicy.small(base.getResult().getOrders()));
		m.addProperty("rebuiltAt", options.now());
		if (r.named != null)
		{
			m.add(AccountState.NAMED, r.named);
		}
		if (r.recordedAs != null)
		{
			m.add(AccountState.RECORDED_AS, r.recordedAs);
		}
		if (r.byName != null)
		{
			m.add(AccountState.BY_NAME, r.byName);
			if (r.byNameOwn != null)
			{
				m.add(AccountState.OWN, r.byNameOwn);
			}
		}
		note(m, Migrator.CAME_LATER, r, MigrationBuild.Then.NOT_YET);
		note(m, Migrator.AHEAD, r, MigrationBuild.Then.AHEAD);
		if (!r.dropped.isEmpty())
		{
			com.google.gson.JsonArray gone = new com.google.gson.JsonArray();
			r.dropped.forEach(id -> gone.add(id));
			m.add(Migrator.DROPPED, gone);
		}
		if (r.sync != null)
		{
			// the rebuilt history waits for a complete pull to be reconciled with the site's before anything goes up
			JsonObject s = LedgerSync.forNewFolder(r.sync);
			s.addProperty(LedgerSync.RECONCILED, false);
			if (r.back != null)
			{
				LedgerSync.givesBack(s, LedgerSync.hadIt(r.sync));
			}
			a.store.state().json().add(LedgerSync.SECTION, s);
		}
		a.store.saveState();
		if (r.sync != null && engine.isSyncFollow())
		{
			engine.setSyncWriter(r.hash, false).join();
		}
		if (r.kept != null)
		{
			a.store.state().v1().add(V1Sync.KEPT, r.kept);
		}
		if (r.remirror != null)
		{
			a.store.state().v1().add(V1Sync.REMIRROR, r.remirror);
		}
		if (r.pending != null)
		{
			a.store.state().v1().add(V1Sync.PENDING_DELETIONS, r.pending);
		}
		if (r.lastOffers != null)
		{
			a.store.state().v1().add(V1LastOffers.KEY, r.lastOffers);
		}
		else if (r.claims == null && r.back == null && r.file != null)
		{
			a.store.state().v1().remove(V1LastOffers.KEY);
		}
		if (r.lastOffersOf != null)
		{
			a.store.state().v1().add(V1LastOffers.OF, r.lastOffersOf);
		}
		if (r.orderIds != null || !r.takenIds.isEmpty())
		{
			// the file has them under its ids still: its next import
			if (r.orderIds != null)
			{
				a.store.state().v1().add(V1Sync.ALIASES, r.orderIds);
			}
			a.v1.setTakenIds(r.takenIds);
			a.store.saveState();
		}
		if (r.file != null)
		{
			a.v1.fileHoldsWhatIsHere();
		}
		if (r.back != null && r.record != null)
		{
			// the claim's freeze cutover would keep the sales from before it out of 2.0's hands, and without its own the account would lose
			// 1.x's results (0: the site forgets the one it has)
			Long frozen = r.back.frozenBefore() > 0 || r.record.getFrozenBefore() != null ? (Long) r.back.frozenBefore() : null;
			engine.append(r.hash, Collections.singletonList(r.record.toBuilder().frozenBefore(frozen).modifiedAt(Math.max(options.now(),
				r.record.getModifiedAt() == null ? 0 : r.record.getModifiedAt() + 1)).build())).join();
		}
		int facts = carryFacts(a, r.facts);
		r.choices.addAll(CarriedChoices.takenAgain(a.store, r.choicesAgain));
		r.choices.addAll(StillHeld.takenBack(a.store, r.heldMoves, options.now()));
		Set<String> lost = CarriedChoices.apply(engine, a.store, r.hash, r.choices);
		if (base != null) // (else it gave its only 1.x file back)
		{
			recipesOf1x(a, base.getResult(), r.choicesAgain);
		}
		if (!lost.isEmpty())
		{
			String are = Long.toHexString(LedgerSync.fnv(String.join(" ", lost)));
			m.addProperty(CHOICES_LOST_ARE, are);
			if (!are.equals(r.choicesSeen))
			{
				m.addProperty(CHOICES_LOST, lost.size());
			}
		}
		calculateLinked(r.hash, r.linked);
		if (r.sync != null)
		{
			sentApart(a, r);
			engine.askForWriter(r.hash).join();
		}
		freeze(a);
		if (reviewed || r.wasConfirmed && r.claims == null) // nobody has looked at what a file it took over became
		{
			if (!reviewed)
			{
				// a rebuild nobody reviewed confirms nothing by itself
				m.addProperty(V1Sync.CONFIRMED_AT, r.confirmedByUserAt > 0 ? r.confirmedByUserAt : options.now());
				if (r.confirmedByUserAt == 0)
				{
					m.addProperty(V1Sync.CONFIRMED_BY_2, true);
				}
			}
			a.v1.confirm();
		}
		java.util.function.Consumer<String> hook = beforeRebuildDoneForTest;
		if (hook != null)
		{
			hook.accept(r.hash);
		}
		if (r.backupAt > 0)
		{
			a.store.state().section("migration").addProperty(Migrator.FROM_BACKUP, r.backupAt);
		}
		if (r.claimed != null)
		{
			a.store.state().section("migration").add(AccountState.CLAIM, r.claimed);
		}
		a.store.state().setGaveBack(r.gaveBack);
		if (r.imports != null && r.imports.size() > 0)
		{
			a.store.state().json().add(AccountState.IMPORTS, r.imports);
		}
		engine.flush().join();
		a.store.state().section("migration").remove(Migrator.PENDING);
		for (String copy : r.kept())
		{
			V1Archive.originalStays(profile.gameRoot(), copy);
		}
		a.store.saveState();
		r.committed = true;
		onceItIsDone(r.hash, r.file, () ->
		{
			converting.remove(r.hash);
			loggedInMeanwhile(r.hash);
			failures.remove(r.key);
			if (r.back != null)
			{
				settleGivenBack(a);
				tellLinked(r);
			}
			if (r.claims != null)
			{
				nameClaimed(a, r.claims, r.name);
			}
			if (r.claims != null ? r.claimsCopy : r.claimed != null || r.back != null && r.file != null)
			{
				// its own file is read as one 1.x started since: before the account records anything, which would wait for that
				catchUp(a);
			}
			if (loggedIn != null && loggedInName != null)
			{
				settleName(loggedIn, loggedInName); // its name can have changed hands meanwhile
			}
			engine.flush().join();
			publishUpgraded(a);
			notice(a);
			bumpSeq();
			pullAgain(a);
			if (r.hash.equals(loggedIn))
			{
				playAtLogin(a, loggedInName, options.now());
			}
			if (r.back != null)
			{
				scanFiles(); // it waits for its account again
			}
		});
		log.info("rebuilt {} as {}: {} lines and {} lines of choices carried over, {} choices without effect now", r.hash, mode.wire(), facts,
			r.choices.size(), lost.size());
	}

	/**
	 * What follows once an account's new history is in place and marked finished. Nothing takes that back any more: when a step fails, the
	 * account is opened anew as at a start, now or every minute until it works.
	 */
	private void onceItIsDone(String hash, String v1File, FolderMove steps)
	{
		try
		{
			steps.run();
			return;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {} has its new history, but couldn't go on with it: it is opened again", hash, e);
		}
		converting.remove(hash);
		try
		{
			openAgain(hash);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {} couldn't be opened again; tried every minute", hash, e);
			Safely.run("closing an account for now", () -> goneAside(hash, v1File));
		}
	}

	/**
	 * The live tracker's state (slots, GE limits, session, last logout) isn't part of the history: another history of the account
	 * goes on with it. Without the slots, an order that filled while logged out looks like one nobody ever saw.
	 */
	private void carrySession(Filepath from, Filepath to) throws IOException
	{
		Replaced.session(from, to);
	}

	static final String HELD = "Another program has a file of this account open; nothing changed. Try again in a moment.";
	static final String AWAY = "Another program has files of this account open, so it is closed for now. Its history is safe and comes"
		+ " back by itself once they are free, at the latest when RuneLite starts again.";

	/** A file another program locked a part of, a full disk. */
	private static final String NO_ACCESS = "A file of this account couldn't be read or written. Nothing changed. Try again in a moment.";

	/** What a failed rebuild tells the player: a file that is held open comes as a path and a Java name. */
	private Throwable plain(String hash, Throwable e)
	{
		for (Throwable c = e; c != null; c = c.getCause())
		{
			if (c instanceof NotInPlaceException || c instanceof java.nio.file.FileSystemException)
			{
				return new IllegalStateException(heldAside.containsKey(hash) ? AWAY : HELD, e);
			}
		}
		return e;
	}

	private static final String NO_MEMORY = "RuneLite ran out of memory. Nothing changed. Restart RuneLite and try again,"
		+ " with fewer other plugins on if it happens again.";

	/** The same of a claim, and of the way back from one. */
	private Throwable forAPlayer(String hash, Throwable e)
	{
		if (java.util.stream.Stream.iterate(e, x -> x != null, Throwable::getCause).anyMatch(x -> x instanceof OutOfMemoryError))
		{
			return new IllegalStateException(NO_MEMORY, e);
		}
		Throwable said = plain(hash, e);
		boolean ofFiles = java.util.stream.Stream.iterate(said, x -> x != null, Throwable::getCause).anyMatch(x -> x instanceof IOException);
		return said instanceof IllegalStateException || !ofFiles ? said : new IllegalStateException(NO_ACCESS, said);
	}

	/**
	 * Accounts whose folder a rebuild or a restore moved aside and couldn't move back, and their 1.x files ("": none): nothing opens
	 * them, or upgrades the file again, until it is there again.
	 */
	private final Map<String, String> heldAside = new ConcurrentHashMap<>();

	/** The folders rebuilds and restores of an account left beside it. */
	private List<String> asides(String hash) throws IOException
	{
		return Asides.of(profile.accountsDir(), hash).stream().map(a -> a.getDir().getFileName()).collect(java.util.stream.Collectors.toList());
	}

	/** Neither the new folder nor the old one is in the account's place. */
	private boolean asideOnly(String hash)
	{
		if (profile.accountsDir().joinSegment(hash).exists())
		{
			return false;
		}
		try
		{
			return !asides(hash).isEmpty();
		}
		catch (IOException e)
		{
			return true; // nothing can be opened there now either
		}
	}

	private void goneAside(String hash)
	{
		AccountRuntime a = accounts.get(hash);
		goneAside(hash, a == null ? null : a.v1.fileName());
	}

	/** @param v1File the account's own 1.x file, or null: nothing is upgraded from it meanwhile */
	private void goneAside(String hash, String v1File)
	{
		heldAside.put(hash, v1File == null ? "" : v1File);
		converting.add(hash); // its offers wait in .pending
		accounts.remove(hash);
		profile.closeAccount(hash);
		engine.open().join();
		for (Map.Entry<String, MigrationStatus> e : statuses.entrySet())
		{
			if (hash.equals(e.getValue().getAccountHash()))
			{
				publish(e.getKey(), e.getValue().failed(AWAY, null).opened(false));
			}
		}
		changed();
	}

	/** Writer, every minute: moves such a folder back, and opens the account. */
	private void bringBackAside()
	{
		if (heldAside.isEmpty() || !primary)
		{
			return;
		}
		Set<String> held = recoverAside(new HashSet<>(heldAside.keySet()));
		for (String hash : new ArrayList<>(heldAside.keySet()))
		{
			// what stands there while its history is aside still can be a half-made one
			if (held.contains(hash) || !profile.accountsDir().joinSegment(hash).exists() || Migrator.unfinished(profile, hash))
			{
				continue;
			}
			String v1File = heldAside.remove(hash);
			converting.remove(hash);
			try
			{
				openAgain(hash);
			}
			catch (IOException | RuntimeException e)
			{
				log.warn("account {} couldn't be opened again; tried every minute", hash, e);
				goneAside(hash, v1File.isEmpty() ? null : v1File);
			}
		}
	}

	/** Ledger thread: a failed rebuild puts the account's folder back and reopens it. */
	private void rebuildUndo(Rebuild r) throws IOException
	{
		for (String copy : r.kept())
		{
			V1Archive.originalGoes(profile.gameRoot(), copy);
		}
		try
		{
			putBackAside(r);
		}
		catch (IOException | RuntimeException e)
		{
			if (r.aside.exists())
			{
				// (a file it was taking over isn't its own)
				goneAside(r.hash, r.claims != null && !r.claimsCopy ? null : r.file);
			}
			throw e;
		}
	}

	private void putBackAside(Rebuild r) throws IOException
	{
		if (r.claimsCopy)
		{
			V1Archive.standNoMore(profile.gameRoot(), r.hash, options);
		}
		inItsPlaceAgain(r.hash, r.aside);
		converting.remove(r.hash);
		reopen(r.hash, r.wasPlaying, r.linked);
	}

	/** Moves an account's folder back over what a rebuild or a restore made in its place. */
	private void inItsPlaceAgain(String hash, Filepath aside) throws IOException
	{
		Filepath dir = profile.accountsDir().joinSegment(hash);
		profile.closeAccount(hash);
		Filepath failed = null;
		if (dir.exists() && Dirs.hasMonth(dir))
		{
			failed = Asides.next(profile.accountsDir(), hash, Asides.FAILED, options.now());
			Dirs.move(dir, failed);
		}
		Dirs.putBack(aside, dir);
		if (failed != null)
		{
			try
			{
				Replaced.carry(failed, dir);
			}
			catch (IOException e)
			{
				log.warn("account {}: what was recorded meanwhile stays in {}", hash, failed.getFileName(), e);
			}
		}
	}

	// ------------------------------------------------------------------ copies nothing needs any more

	/**
	 * Queues a {@link ProfileCleanup} behind the upgrades and rebuilds that wait (any thread): at the writer's start,
	 * after an upgrade, a rebuild or a restore, and daily.
	 */
	private void cleanUpLater()
	{
		lastCleanup = options.now();
		if (closed || !cleanupQueued.compareAndSet(false, true))
		{
			return;
		}
		try
		{
			migrationThread.execute(() ->
			{
				cleanupQueued.set(false);
				Safely.run("removing copies nothing needs any more", cleanup::run);
			});
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			cleanupQueued.set(false); // stopping: the next start does it
		}
	}

	ProfileCleanup cleanupForTest()
	{
		return cleanup;
	}

	/** One cleanup now, behind what waits on the migration thread (tests). */
	CompletableFuture<Void> cleanUpNow()
	{
		return CompletableFuture.runAsync(cleanup::run, migrationThread);
	}

	private final class CleanupOwner implements ProfileCleanup.Owner
	{
		@Override
		public boolean writing()
		{
			return primary && !demoting && !closed;
		}

		@Override
		public List<ProfileCleanup.Account> accounts() throws Exception
		{
			return onLedger(() ->
			{
				List<ProfileCleanup.Account> out = new ArrayList<>();
				for (AccountRuntime a : accounts.values())
				{
					if (!settled(a))
					{
						continue;
					}
					JsonObject v1 = a.store.state().v1();
					out.add(new ProfileCleanup.Account(a.hash, a.v1.fileName(),
						v1 != null && v1.has("sha256") ? v1.get("sha256").getAsString() : null,
						v1 != null && v1.has(V1_BACKUP_REMOVED) ? v1.get(V1_BACKUP_REMOVED).getAsLong() : 0, v1 != null && v1.has(V1_COMPRESSED),
						v1Unused(a)));
				}
				return out;
			});
		}

		/** Open and written here, upgraded in full, and not being rebuilt. Ledger thread. */
		private boolean settled(AccountRuntime a)
		{
			return a != null && a.store.holdsLease() && !a.store.isReadOnly() && !a.failed() && !converting.contains(a.hash)
				&& !a.store.state().section("migration").has(Migrator.PENDING);
		}

		/**
		 * Nothing needs the account's v1 file as it is any more: the user confirmed the upgrade, long enough ago, nothing of
		 * the file waits (an unread save, deletions the user hasn't decided on, a review), and no other client plays it.
		 */
		private boolean v1Unused(AccountRuntime a)
		{
			JsonObject m = a.store.state().section("migration");
			long upgraded = m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong() : Long.MAX_VALUE;
			long confirmed = a.v1.confirmedByUserAt();
			return confirmed > 0 && options.now() - V1Archive.AFTER_MS >= Math.max(upgraded, confirmed) && a.v1Settled()
				&& a.v1.pendingDeletions().isEmpty() && !reviews.containsKey(a.hash) && (a.player != null || a.store.playerFree());
		}

		@Override
		public boolean move(String hash, ProfileCleanup.Move move) throws Exception
		{
			return onLedger(() -> writing() && settled(accounts.get(hash)) && run(move));
		}

		@Override
		public boolean replaceV1(String hash, String v1File, ProfileCleanup.Move move) throws Exception
		{
			return onLedger(() ->
			{
				AccountRuntime a = accounts.get(hash);
				boolean done = writing() && settled(a) && v1Unused(a) && v1File.equals(a.v1.fileName()) && run(move);
				if (done && !profile.gameRoot().joinSegment(v1File).exists())
				{
					a.store.state().v1().addProperty(V1_COMPRESSED, options.now());
					a.store.saveState();
				}
				return done;
			});
		}

		private boolean run(ProfileCleanup.Move move) throws IOException
		{
			move.run();
			return true;
		}

		@Override
		public V1Archive.Importer importer(String hash)
		{
			return f -> accounts.get(hash).v1.importAside(f);
		}

		@Override
		public void v1PutBack(String hash) throws Exception
		{
			onLedger(() ->
			{
				AccountRuntime a = accounts.get(hash);
				if (a != null && a.store.holdsLease() && a.store.state().v1() != null)
				{
					a.store.state().v1().remove(V1_COMPRESSED);
					a.store.saveState();
				}
				return null;
			});
		}

		@Override
		public void v1BackupRemoved(String hash) throws Exception
		{
			onLedger(() ->
			{
				AccountRuntime a = accounts.get(hash);
				JsonObject v1 = a == null ? null : a.store.state().v1();
				if (v1 != null && a.store.holdsLease())
				{
					v1.addProperty(V1_BACKUP_REMOVED, options.now());
					a.store.saveState();
				}
				return null;
			});
		}
	}

	/**
	 * Start (writer): a rebuild or a restore interrupted by a crash left the account's folder aside, and no (finished) folder in its
	 * place: it is put back, so the next start doesn't upgrade the v1 file again without what 2.0 recorded.
	 */
	private void recoverAside()
	{
		recoverAside(null);
	}

	/**
	 * @param only these accounts, null: all (nothing else runs)
	 * @return those whose history couldn't be put back now
	 */
	private Set<String> recoverAside(Set<String> only)
	{
		Set<String> held = new HashSet<>();
		Map<String, Asides.Aside> latest = new HashMap<>();
		try
		{
			for (Asides.Aside a : Asides.of(profile.accountsDir(), null))
			{
				if (only == null || only.contains(a.getHash()))
				{
					latest.put(a.getHash(), a);
				}
			}
		}
		catch (IOException e)
		{
			log.debug("couldn't look for interrupted rebuilds and restores", e);
			return only == null ? held : only;
		}
		for (Asides.Aside e : latest.values())
		{
			String hash = e.getHash();
			Filepath dir = profile.accountsDir().joinSegment(hash);
			try
			{
				// (what was restored, or was made of a claimed file, can be an empty history)
				boolean there = Dirs.isThere(dir, e.getDir()) || e.is(Asides.RESTORE) && Dirs.hasState(dir) || e.is(Asides.CLAIM) && hasClaim(dir)
					|| e.is(Asides.UNCLAIM) && Dirs.hasState(dir) && GivenBack.madeAfter(stateIn(dir), e.getDir().getFileName());
				if (there && !Migrator.unfinished(profile, hash))
				{
					continue; // it finished: what is aside is its backup
				}
				if (DeletedAccounts.wasDeletedWith(profile, hash, e.getDir().getFileName()))
				{
					continue; // of an account the user deleted since: whatever is in its place now, it isn't this one's
				}
				if (e.is(Asides.CLAIM))
				{
					V1Archive.standNoMore(profile.gameRoot(), hash, options); // the file it was taking over
				}
				Filepath failed = dir.exists() ? Migrator.setAside(profile, hash, "failed") : null;
				Dirs.move(e.getDir(), dir);
				if (failed != null)
				{
					Replaced.carry(failed, dir); // what a client recorded in it meanwhile
				}
				log.info("account {}: put back the history an interrupted rebuild or restore left aside ({})", hash,
					e.getDir().getFileName());
			}
			catch (IOException | RuntimeException x)
			{
				log.warn("account {}: couldn't put back {}", hash, e.getDir().getFileName(), x);
				held.add(hash);
				if (only == null)
				{
					closedForNow(hash, e.getDir());
				}
			}
		}
		return held;
	}

	private static boolean hasClaim(Filepath dir) throws IOException
	{
		return Dirs.hasState(dir) && stateIn(dir).claim() != null;
	}

	private static AccountState stateIn(Filepath dir) throws IOException
	{
		return AccountState.parse(AtomicFiles.read(dir.joinSegment(AccountStore.STATE_FILE)));
	}

	/** At a start: nothing is upgraded or started anew in the place of a history that couldn't be moved back. */
	private void closedForNow(String hash, Filepath aside)
	{
		String file = null;
		String name = null;
		try
		{
			AccountState s = AccountState.parse(
				AtomicFiles.read(aside.joinSegment(AccountStore.STATE_FILE)));
			file = s.v1() != null && s.v1().has("file") ? s.v1().get("file").getAsString() : null;
			name = s.account() == null ? null : s.account().currentName();
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("the state in {} can't be read", aside.getFileName(), e);
		}
		heldAside.put(hash, file == null ? "" : file);
		converting.add(hash);
		String of = name != null ? name : file != null ? file.replaceFirst("\\.json$", "") : "Account " + hash;
		publish(file == null ? NO_FILE + hash : file, MigrationStatus.queued(hash, of, file).failed(AWAY, null));
	}

	// ------------------------------------------------------------------ a 1.x file under an old name

	/** 1.x files that wait for their account's login: one of them can be this player's under an earlier name. Any thread, no I/O to speak of. */
	public List<Claims.Claimable> claimable()
	{
		return Claims.of(statuses().values(), gaveBack);
	}

	/** {@link #claim(String, String, String)} under the name 1.x saved the file with, or the account's own when it is known here. */
	public CompletableFuture<Void> claim(String file, String hash)
	{
		return claim(file, hash, null);
	}

	/**
	 * The account takes over a 1.x file that waits ({@link #claimable}): it becomes the account's history from before 2.0, next to a
	 * file of its own, and everything the account has already stays (its trades from 1.x, from 2.0, or pulled from the site). So does the
	 * way its past counts when osrs.cloud has it or the user picked it; else that is the recommended one for both files together. The
	 * account needn't be logged in, nor known here. {@link #unclaim} takes it back.
	 *
	 * @param name the account's name now, null: not known
	 * @return fails with an {@link IllegalStateException} whose message can be shown; nothing changed then
	 */
	public CompletableFuture<Void> claim(String file, String hash, String name)
	{
		CompletableFuture<Void> done = new CompletableFuture<>();
		// where 1.x files are read: one that is being read now is done before, and none is read meanwhile
		migrationThread.execute(() ->
		{
			try
			{
				onLedger(() -> mayClaim(file, hash)); // refused for what it is, not for the trades in it
				Set<String> elsewhere = heldElsewhere(file, hash);
				if (!elsewhere.isEmpty())
				{
					leavesOut.put(file, elsewhere);
					baselines.remove(file); // computed on all of it
				}
				Rebuild r = onLedger(() -> claimStart(file, hash));
				if (r == null)
				{
					claimNew(file, hash, name);
				}
				else
				{
					CompletableFuture<Boolean> rebuilt = new CompletableFuture<>();
					rebuildRun(r, null, null, null, false, rebuilt);
					rebuilt.join();
				}
				beingClaimed.remove(file);
				done.complete(null);
			}
			catch (Throwable e)
			{
				Throwable why = e instanceof java.util.concurrent.CompletionException && e.getCause() != null ? e.getCause() : e;
				if (beingClaimed.contains(file)) // by this one: they run one after another
				{
					waitsAgain(file);
				}
				done.completeExceptionally(forAPlayer(hash, why));
			}
			finally
			{
				if (file != null && leavesOut.remove(file) != null)
				{
					baselines.remove(file);
				}
			}
		});
		return done;
	}

	/**
	 * The orders of a 1.x file that another account of this profile has: they would count twice here, and osrs.cloud keeps a trade under
	 * one account. Migration thread.
	 */
	private Set<String> heldElsewhere(String file, String hash) throws Exception
	{
		if (file == null || !profile.gameRoot().joinSegment(file).exists())
		{
			return Collections.emptySet(); // (gone since: claimStart says so)
		}
		Set<String> orders;
		try
		{
			orders = V1Source.file(profile, file).orders().keySet();
		}
		catch (IOException e)
		{
			log.debug("{} can't be read", file, e);
			return Collections.emptySet();
		}
		Set<String> out = new HashSet<>();
		String has = null;
		for (String other : onLedger(() -> new ArrayList<>(accounts.keySet())))
		{
			if (other.equals(hash))
			{
				continue;
			}
			LiveTrades live = new LiveTrades();
			Set<String> there = new HashSet<>();
			Map<String, String> taken = idsAt(other);
			com.google.gson.JsonArray gave = onLedger(() -> accounts.containsKey(other) ? accounts.get(other).store.state().gaveBack().deepCopy()
				: new com.google.gson.JsonArray());
			Map<String, List<String>> as = new HashMap<>(); // the ids the other one can have them under
			orders.forEach(id ->
			{
				as.computeIfAbsent(id, k -> new ArrayList<>(1)).add(id);
				if (taken.containsKey(id))
				{
					as.computeIfAbsent(taken.get(id), k -> new ArrayList<>(1)).add(id);
				}
			});
			eachMonth(other, e ->
			{
				if (e.getRecord() instanceof TradeRecord && as.containsKey(((TradeRecord) e.getRecord()).getId()))
				{
					live.add((TradeRecord) e.getRecord());
					there.addAll(as.get(((TradeRecord) e.getRecord()).getId()));
				}
			});
			Set<String> its = new HashSet<>();
			live.ids().forEach(id -> its.addAll(as.get(id)));
			if (out.addAll(its) && has == null)
			{
				has = onLedger(() -> accounts.containsKey(other) ? accounts.get(other).displayName() : null);
			}
			for (com.google.gson.JsonElement g : gave)
			{
				// (what went on in 2.0 has another id there)
				Set<String> kept = LeftOutTrades.ids(g.getAsJsonObject().getAsJsonArray(LeftOutTrades.KEPT));
				kept.retainAll(orders);
				kept.removeAll(there); // (its line says it: another PC can have given it back since)
				out.addAll(kept);
			}
		}
		if (!out.isEmpty())
		{
			log.info("{}: {} of its {} orders are another account's here", file, out.size(), orders.size());
		}
		if (!orders.isEmpty() && out.containsAll(orders))
		{
			String name = has == null ? "Another account" : V1Files.withoutEarlier(has);
			throw new IllegalStateException(name + " already has every trade of " + withoutJson(file) + ". If that's wrong, take them out of "
				+ (has == null ? "it" : name) + " first, on the computer where they were added.");
		}
		return out;
	}

	/** The trades of a history that aren't deleted, by their latest edit. */
	private static final class LiveTrades
	{
		/** By trade: when it was marked last, and 1 when it is deleted since. */
		private final Map<String, long[]> marks = new HashMap<>();

		void add(TradeRecord t)
		{
			long[] m = marks.computeIfAbsent(t.getId(), k -> new long[]{-1, 0});
			if (Edits.markedAt(t) >= m[0])
			{
				m[0] = Edits.markedAt(t);
				m[1] = t.isDeleted() ? 1 : 0;
			}
		}

		Set<String> ids()
		{
			Set<String> out = new HashSet<>();
			marks.forEach((id, m) ->
			{
				if (m[1] == 0)
				{
					out.add(id);
				}
			});
			return out;
		}
	}

	/** An account's journal, a month at a time: trades are recorded meanwhile. Not on the ledger thread. */
	private void eachMonth(String hash, AccountStore.Sink sink) throws Exception
	{
		List<YearMonth> months = onLedger(() ->
		{
			AccountRuntime a = accounts.get(hash);
			return a == null ? Collections.<YearMonth>emptyList() : a.store.months();
		});
		for (YearMonth m : months)
		{
			onLedger(() ->
			{
				AccountRuntime a = accounts.get(hash);
				if (a != null)
				{
					a.store.scanMonth(m, sink);
				}
				return null;
			});
		}
	}

	/** By file: the accounts that gave it back ({@link Claims.Claimable#getNotOf}). */
	private volatile Map<String, Set<String>> gaveBack = Collections.emptyMap();

	/**
	 * What an account took over with {@link #claim} is taken out of it again, and the file waits for its account as before. The trades
	 * the account had before stay, and everything recorded since: also an order of the file that went on in 2.0.
	 *
	 * @return fails with an {@link IllegalStateException} whose message can be shown; nothing changed then
	 */
	public CompletableFuture<Void> unclaim(String hash)
	{
		return onMigrationThread(hash, () ->
		{
			GivenBack back = readGivenBack(hash);
			Rebuild r = onLedger(() -> rebuildStart(hash, null, null, Collections.emptyMap(), back));
			if (r == null)
			{
				throw notOpen(hash);
			}
			CompletableFuture<Boolean> rebuilt = new CompletableFuture<>();
			rebuildRun(r, back.mode(), null, null, false, rebuilt);
			rebuilt.join();
			if (onLedger(this::namesCountAgain))
			{
				engine.settleRemote().join();
			}
			return null;
		});
	}

	/** What {@link #unclaim} would do. Reads the whole history. */
	public CompletableFuture<Claims.Back> unclaimPreview(String hash)
	{
		return onMigrationThread(hash, () ->
		{
			GivenBack back = readGivenBack(hash);
			LiveTrades trades = new LiveTrades();
			Map<String, LedgerRecord> choices = new HashMap<>();
			eachMonth(hash, e ->
			{
				LedgerRecord rec = e.getRecord();
				if (rec instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) rec;
					back.stays(t);
					trades.add(t);
				}
				else if (rec instanceof DecisionRecord && CarriedChoices.isPlayers((DecisionRecord) rec))
				{
					choices.put(((DecisionRecord) rec).getId(), rec);
				}
			});
			Set<String> live = trades.ids();
			int go = (int) live.stream().filter(back::goes).count();
			return new Claims.Back(withoutJson(back.claim.get("file").getAsString()), go, live.size() - go,
				(int) choices.values().stream().filter(c -> ((DecisionRecord) c).isActive() && !((DecisionRecord) c).isTaken()
					&& back.isAbout(c)).count(), (int) live.stream().filter(back::wasSentBefore).count());
		});
	}

	private <T> CompletableFuture<T> onMigrationThread(String hash, Callable<T> work)
	{
		CompletableFuture<T> done = new CompletableFuture<>();
		migrationThread.execute(() ->
		{
			try
			{
				done.complete(work.call());
			}
			catch (Throwable e)
			{
				done.completeExceptionally(forAPlayer(hash, e instanceof java.util.concurrent.CompletionException && e.getCause() != null
					? e.getCause() : e));
			}
		});
		return done;
	}

	private static final String NOT_OPEN = "This account isn't open in 2.0 on this computer.";
	private static final String BEING_MADE = "This account is being calculated again right now. Try again once that is done.";

	/** Why an account can't give its file back: it isn't open. Any thread. */
	private IllegalStateException notOpen(String hash)
	{
		return new IllegalStateException(hash != null && (converting.contains(hash) || suspended.containsKey(hash)) ? BEING_MADE : NOT_OPEN);
	}

	/** Migration thread. */
	private GivenBack readGivenBack(String hash) throws Exception
	{
		JsonObject[] claim = {null};
		String[] link = {null};
		Set<String> under2 = new HashSet<>();
		Map<String, String> taken = onLedger(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			if (hash != null && heldAside.containsKey(hash))
			{
				throw new IllegalStateException(AWAY);
			}
			if (a == null)
			{
				throw notOpen(hash);
			}
			if (a.store.state().claim() == null)
			{
				throw new IllegalStateException("This account took over no history from before 2.0");
			}
			acquirePrimary();
			if (a.player == null && !a.store.playerFree())
			{
				throw new IllegalStateException("Log out of " + (a.displayName() == null ? "this account" : a.displayName())
					+ " in the other RuneLite client first");
			}
			catchUp(a); // what 1.x saved since is the account's
			engine.flush().join();
			claim[0] = a.store.state().claim().deepCopy();
			link[0] = a.v1.fileName();
			JsonObject v1 = a.store.state().v1();
			under2.addAll(V1Sync.targets(v1 == null ? null : v1.get(V1Sync.ALIASES), Collections.emptyMap()).keySet());
			return a.v1.takenIds();
		});
		GivenBack back = GivenBack.read(profile, claim[0], link[0], under2, taken);
		if (back.hadSome())
		{
			Set<String> once = new HashSet<>();
			eachMonth(hash, e ->
			{
				if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).wasGivenBack())
				{
					once.add(((TradeRecord) e.getRecord()).getId());
				}
			});
			back.notItsOwn(once);
		}
		return back;
	}

	/** What is left to do with a file the account gave back; done again every minute until it works. False: it isn't done yet. */
	private boolean settleGivenBack(AccountRuntime a)
	{
		if (!a.store.holdsLease() || a.store.isReadOnly())
		{
			return true; // the client that writes it does it
		}
		try
		{
			if (GivenBack.isOpen(a.store.state()))
			{
				GivenBack.settle(profile, a.store);
			}
			for (com.google.gson.JsonElement e : a.store.state().gaveBack())
			{
				String file = GivenBack.nameOf(e.getAsJsonObject());
				if (!gaveBack.getOrDefault(file, Collections.emptySet()).contains(a.hash))
				{
					Map<String, Set<String>> all = new HashMap<>(gaveBack);
					Set<String> of = new java.util.TreeSet<>(all.getOrDefault(file, Collections.emptySet()));
					of.add(a.hash);
					all.put(file, of);
					gaveBack = all;
				}
			}
			return true;
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: a file it gave back isn't in its place yet; tried again in a minute", a.hash, e);
			return false;
		}
	}

	/** Answers of other accounts about units that went ("Bought on ..."): they count no more, and the player hears it. */
	private void tellLinked(Rebuild r) throws IOException
	{
		for (String other : r.linked)
		{
			AccountRuntime b = other.equals(r.hash) ? null : accounts.get(other);
			if (b == null || !b.store.holdsLease())
			{
				continue;
			}
			Map<String, DecisionRecord> last = new HashMap<>();
			b.store.loadAll(e ->
			{
				if (e.getRecord() instanceof DecisionRecord)
				{
					last.put(((DecisionRecord) e.getRecord()).getId(), (DecisionRecord) e.getRecord());
				}
			});
			long lost = last.values().stream().filter(d -> d.isActive() && CarriedChoices.isPlayers(d) && r.back.isAbout(d)).count();
			if (lost > 0)
			{
				JsonObject m = b.store.state().section("migration");
				m.addProperty(CHOICES_LOST, lost + (m.has(CHOICES_LOST) ? m.get(CHOICES_LOST).getAsLong() : 0));
				b.store.saveState();
				notice(b);
			}
		}
	}

	/** The file, when the account may take it over now; else that fails with why not. Ledger thread. */
	private MigrationStatus mayClaim(String file, String hash) throws IOException
	{
		if (file == null || hash == null || !hash.matches("[0-9]{1,20}"))
		{
			throw new IllegalStateException("There is no such account");
		}
		acquirePrimary();
		scanFiles();
		MigrationStatus s = statuses.get(file);
		String name = withoutJson(file);
		if (V1Files.linkedToAnother(profile, "", file) != null || s != null && s.getAccountHash() != null && !s.getAccountHash().equals(hash))
		{
			throw new IllegalStateException(name + " belongs to another account");
		}
		if (s == null || !profile.gameRoot().joinSegment(file).exists())
		{
			throw new IllegalStateException("There is no history of " + name + " here that waits for its account");
		}
		if (s.getBackupAt() > 0)
		{
			throw new IllegalStateException(file + " is damaged. 1.x's backup of it can be read: rename " + V1BackupFile.nameOf(file) + " to " + file
				+ " first");
		}
		if (heldAside.containsKey(hash))
		{
			throw new IllegalStateException(AWAY);
		}
		if (!Claims.waits(s) || converting.contains(hash))
		{
			throw new IllegalStateException(name + " is being set up; try again once it is done");
		}
		AccountRuntime a = accounts.get(hash);
		if (a == null)
		{
			if (DeletedAccounts.isDeleted(profile, hash))
			{
				throw new IllegalStateException("This account was deleted here. Bring it back first");
			}
			if (profile.accountsDir().joinSegment(hash).exists())
			{
				throw new IllegalStateException("This account can't be opened now; try again in a moment");
			}
		}
		else if (a.player == null && !a.store.playerFree())
		{
			throw new IllegalStateException("Log out of " + (a.displayName() == null ? "this account" : a.displayName()) + " in the other RuneLite client"
				+ " first");
		}
		return s;
	}

	/** Ledger thread. Null: the account has nothing here yet. */
	private Rebuild claimStart(String file, String hash) throws IOException
	{
		MigrationStatus s = mayClaim(file, hash);
		taken(s);
		if (!accounts.containsKey(hash))
		{
			converting.add(hash);
			return null;
		}
		return rebuildStart(hash, file, null, Collections.emptyMap(), null);
	}

	private static String withoutJson(String file)
	{
		return file.replaceFirst("\\.json$", "");
	}

	/** Neither a login nor another account gets the file any more. */
	private void taken(MigrationStatus s)
	{
		beingClaimed.add(s.getV1File());
		waiting.values().removeIf(s.getV1File()::equals);
		pendingChoices.remove(s.getV1File());
		statuses.remove(s.getV1File());
	}

	/** Its claim failed: it is found again, as at a start. */
	private void waitsAgain(String file)
	{
		beingClaimed.remove(file);
		try
		{
			onLedger(() ->
			{
				statuses.remove(file);
				scanFiles();
				return null;
			});
		}
		catch (Exception e)
		{
			log.debug("{} is found again in a minute", file, e);
		}
	}

	/** Migration thread: an account that has nothing here is upgraded from the file, as at its first login. */
	private void claimNew(String file, String hash, String name) throws Exception
	{
		String as = name != null ? name : withoutJson(file);
		String original = null;
		try
		{
			publish(file, MigrationStatus.queued(hash, as, file).running(0, 0, 0));
			JsonObject claim;
			try
			{
				original = V1Archive.original(profile.gameRoot(), hash, profile.gameRoot().joinSegment(file), options);
				claim = Claims.claim(profile.gameRoot().joinSegment(file), options.now(), original, null, false, null,
					leavesOut.getOrDefault(file, Collections.emptySet()));
			}
			catch (IOException e)
			{
				throw notCopied(file, e);
			}
			Migrator.Baseline base = baselines.computeIfAbsent(file, f -> load(f));
			int orders = base.getResult().getOrders();
			MigrationMode mode = MigrationPolicy.defaultMode(orders, MigrationPolicy.small(orders) ? null : preview(file, base));
			convert(file, hash, as, mode, Collections.emptyMap(), OldStock.Plan.of(OldStock.Answer.LATER), base, true, claim);
			if (!Dirs.hasState(profile.accountsDir().joinSegment(hash)))
			{
				// whatever the reason: "it worked" is only said of a history that is there
				throw new IllegalStateException(withoutJson(file) + " couldn't be added, so nothing changed. Try again in a moment");
			}
		}
		catch (Throwable e)
		{
			log.warn("{} couldn't be given to account {}; it waits again", file, hash, e);
			onLedger(() ->
			{
				converting.remove(hash);
				if (Migrator.unfinished(profile, hash))
				{
					setAsideUnfinished(hash);
				}
				return null;
			});
			if (original != null && !profile.accountsDir().joinSegment(hash).exists())
			{
				V1Archive.originalGoes(profile.gameRoot(), original);
			}
			throw e;
		}
	}

	/** The account's file gets the account's name, if no other file has it: a 1.x client opened under that name goes on with it. */
	private void nameClaimed(AccountRuntime a, String claimed, String name) throws IOException
	{
		String now = V1Files.withoutEarlier(name) + ".json";
		if (now.equals(claimed) || !claimed.equals(a.v1.fileName()) || profile.gameRoot().joinSegment(now).exists()
			|| V1Files.linkedToAnother(profile, a.hash, now) != null)
		{
			return;
		}
		try
		{
			Dirs.move(profile.gameRoot().joinSegment(claimed), profile.gameRoot().joinSegment(now));
		}
		catch (IOException e)
		{
			log.info("{} keeps its name for now", claimed, e);
			return;
		}
		try
		{
			relink(a, now);
		}
		catch (IOException | RuntimeException e)
		{
			Dirs.move(profile.gameRoot().joinSegment(now), profile.gameRoot().joinSegment(claimed)); // the name the account knows
			throw e;
		}
		engine.flush().join();
	}

	/** The history an account took over ({@link #claim}); null: none. Any thread, logged in or not. */
	public CompletableFuture<Claims.Taken> takenOver(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			return a == null ? null : Claims.taken(a.store.state());
		});
	}

	/** How many orders of the file it took over another account here had already: they stay there. Any thread. */
	public CompletableFuture<Integer> leftOutOfClaim(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			JsonObject c = a == null ? null : a.store.state().claim();
			return c == null || !c.has(LeftOutTrades.IDS) ? 0 : c.getAsJsonArray(LeftOutTrades.IDS).size();
		});
	}

	/** The orders whose first fill holds more units now than the one the site has: its fills stand once they are pulled. */
	private static void sentApart(AccountRuntime a, Rebuild r) throws IOException
	{
		if (r.firstParts.isEmpty())
		{
			return;
		}
		JsonObject section = a.store.state().section(LedgerSync.SECTION);
		JsonObject first = section.has(LedgerSync.FIRST_PARTS) ? section.getAsJsonObject(LedgerSync.FIRST_PARTS) : new JsonObject();
		a.store.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getSeq() == 0)
			{
				FillRecord f = (FillRecord) e.getRecord();
				Long sent = r.firstParts.get(f.getTradeId());
				// (one that is noted already: the site's fills weren't pulled since the last rebuild)
				if (sent != null && sent != f.getQty() && !first.has(f.getTradeId()))
				{
					first.addProperty(f.getTradeId(), sent);
				}
			}
		});
		if (first.size() > 0)
		{
			section.add(LedgerSync.FIRST_PARTS, first);
		}
	}

	/**
	 * What 2.0 recorded since the cutover, appended to the rebuilt journal. A trade the rebuilt journal lacks comes with
	 * its fills as recorded; a trade it has (1.x saved it into the file too) gets its last record and one fill for the
	 * quantity the file lacks; movements it doesn't have by identity are added. What the site has of trades the account gave back stays the
	 * site's: another account can have them by now. Returns the lines appended.
	 */
	private int carryFacts(AccountRuntime a, List<StoredRecord> facts) throws IOException
	{
		if (facts.isEmpty())
		{
			return 0;
		}
		Map<String, TradeRecord> trades = new HashMap<>();
		Map<String, Integer> freeSeq = new HashMap<>();
		Set<Long> have = new HashSet<>();
		a.store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			else if (r instanceof com.flippingutilities.v2.model.FillRecord)
			{
				com.flippingutilities.v2.model.FillRecord f = (com.flippingutilities.v2.model.FillRecord) r;
				freeSeq.merge(f.getTradeId(), f.getSeq() + 1, Math::max);
			}
			else
			{
				have.add(LedgerSync.hash(r));
			}
		});
		Map<String, StoredRecord> lastCarried = new LinkedHashMap<>();
		Map<String, List<StoredRecord>> parts = new HashMap<>();
		List<StoredRecord> out = new ArrayList<>();
		for (StoredRecord s : facts)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				if (!trades.containsKey(t.getId()))
				{
					out.add(s);
				}
				else
				{
					lastCarried.put(t.getId(), s);
				}
			}
			else if (r instanceof com.flippingutilities.v2.model.FillRecord)
			{
				com.flippingutilities.v2.model.FillRecord f = (com.flippingutilities.v2.model.FillRecord) r;
				if (!trades.containsKey(f.getTradeId()))
				{
					out.add(s);
				}
				else
				{
					parts.computeIfAbsent(f.getTradeId(), k -> new ArrayList<>()).add(s);
					freeSeq.merge(f.getTradeId(), f.getSeq() + 1, Math::max);
				}
			}
			else if (have.add(LedgerSync.hash(r)))
			{
				out.add(s);
			}
		}
		for (StoredRecord line : lastCarried.values())
		{
			TradeRecord c = (TradeRecord) line.getRecord();
			TradeRecord b = trades.get(c.getId());
			if (c.getFilledQty() < b.getFilledQty() || c.equals(b))
			{
				continue; // the file knows as much (1.x saved it there too)
			}
			// as they came in: what was chosen since came after them
			out.add(line);
			long qty = c.getFilledQty() - b.getFilledQty();
			if (qty > 0)
			{
				out.addAll(missingParts(line, qty, Math.max(0, c.getSpent() - b.getSpent()), parts.getOrDefault(c.getId(), Collections.emptyList()),
					freeSeq.getOrDefault(c.getId(), 0)));
			}
		}
		if (!out.isEmpty())
		{
			Map<String, TradeRecord> marks = new HashMap<>();
			out.stream().map(StoredRecord::getRecord).filter(TradeRecord.class::isInstance).map(TradeRecord.class::cast)
				.forEach(t -> marks.merge(t.getId(), t, (x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y));
			Map<Boolean, List<StoredRecord>> theirs = out.stream().collect(java.util.stream.Collectors.partitioningBy(s ->
			{
				LedgerRecord r = s.getRecord();
				TradeRecord t = r instanceof TradeRecord ? (TradeRecord) r : null;
				String id = t != null ? t.getId() : r instanceof FillRecord ? ((FillRecord) r).getTradeId() : null;
				return id != null && marks.containsKey(id) && marks.get(id).isGivenBack() && (t == null || !t.isGivenBack());
			}));
			engine.appendRemote(a.hash, theirs.get(true)).join();
			engine.appendImported(a.hash, theirs.get(false)).join();
			engine.settleRemote().join();
		}
		return out.size();
	}

	/**
	 * The units the 1.x file lacks of an order that went on in 2.0: its last fills, each with its own time, arrival and number, so
	 * that a sale of several days stays on its days, a choice made since still comes after them and is about the same units, and
	 * osrs.cloud has the same lines. The first of them is cut when the file has some of its units. One fill for all when they don't
	 * add up.
	 *
	 * @param trade the order's last line
	 * @param free  a number no fill of the order had: for one with other units than it had, so that no choice is about them by mistake
	 */
	static List<StoredRecord> missingParts(StoredRecord trade, long qty, long spent, List<StoredRecord> parts, int free)
	{
		TradeRecord c = (TradeRecord) trade.getRecord();
		// (after a kill a journal can have the same line twice)
		Map<Integer, StoredRecord> once = new java.util.TreeMap<>();
		parts.forEach(s -> once.putIfAbsent(((FillRecord) s.getRecord()).getSeq(), s));
		List<StoredRecord> byNumber = new ArrayList<>(once.values());
		java.util.LinkedList<StoredRecord> last = new java.util.LinkedList<>();
		long units = qty;
		long paid = spent;
		for (int i = byNumber.size() - 1; i >= 0 && units > 0 && paid >= 0; i--)
		{
			FillRecord f = (FillRecord) byNumber.get(i).getRecord();
			last.addFirst(byNumber.get(i));
			if (f.getQty() >= units)
			{
				List<StoredRecord> out = new ArrayList<>();
				for (StoredRecord s : last)
				{
					FillRecord p = (FillRecord) s.getRecord();
					out.add(!out.isEmpty() || p.getQty() == units && p.getSpent() == paid ? s
						: StoredRecord.of(s.getArrivedAt(), s.getItems(), p.toBuilder().seq(free).qty(units).spent(paid).build()));
				}
				return out;
			}
			units -= f.getQty();
			paid -= f.getSpent();
		}
		FillRecord.FillRecordBuilder one = FillRecord.builder().tradeId(c.getId()).seq(free).account(c.getAccount()).itemId(c.getItemId()).buy(c.isBuy())
			.qty(qty).spent(spent).atMin(c.getUpdatedAt()).atMax(c.getUpdatedAt()).quality(Quality.LIVE);
		StoredRecord at = trade;
		if (!byNumber.isEmpty())
		{
			at = byNumber.get(byNumber.size() - 1);
			one.atMin(byNumber.stream().mapToLong(s -> ((FillRecord) s.getRecord()).getAtMin()).min().getAsLong())
				.atMax(byNumber.stream().mapToLong(s -> ((FillRecord) s.getRecord()).getAtMax()).max().getAsLong())
				.quality(((FillRecord) at.getRecord()).getQuality());
		}
		return Collections.singletonList(StoredRecord.of(at.getArrivedAt(), at.getItems(), one.build()));
	}

	// ------------------------------------------------------------------ escape hatch

	/** What {@link #writeV1Copy} did. */
	@lombok.Value
	public static class V1CopyResult
	{
		/** Accounts whose 1.x file was written (or created). */
		int written;
		/** "name: why" for each account it refused or couldn't write. */
		List<String> skipped;
	}

	/**
	 * The escape hatch, on request only (Data screen, the one-time notice after a 1.x save): writes 2.0's trades into
	 * the account's 1.x file (created when it has none), so a 1.x client shows them. Per account: what 1.x saved since
	 * the last import is imported first (V1Sync.writeNow); refused while another RuneLite client plays it in 2.0 (its
	 * fills would be missing), or when a newer build writes it. Close 1.x clients first: one still running keeps its own
	 * copy and overwrites the file at its next save.
	 *
	 * @param hash one account, or null for every account open here
	 */
	public CompletableFuture<V1CopyResult> writeV1Copy(String hash)
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			int n = 0;
			List<String> skipped = new ArrayList<>();
			for (AccountRuntime a : new ArrayList<>(accounts.values()))
			{
				if (hash != null && !hash.equals(a.hash))
				{
					continue;
				}
				String name = a.displayName() == null ? a.hash : a.displayName();
				if (a.store.isReadOnly())
				{
					skipped.add(name + ": a newer version of the plugin writes it");
					continue;
				}
				boolean mine = a.player != null && a.player.leased;
				if (!mine && !a.store.playerFree())
				{
					skipped.add(name + ": another RuneLite client is playing it; log out there first");
					continue;
				}
				try
				{
					if (mine)
					{
						a.player.coalescer.flushAll();
					}
					consumeInbox(a);
					if (a.v1.archived())
					{
						catchUp(a); // what a 1.x client started since: imported before the file it lacks is put back
					}
					a.writeV1Copy(true);
					JsonObject v1 = a.store.state().v1();
					if (v1 != null)
					{
						v1.addProperty(ONE_X_NOTICE_DONE, options.now());
						a.store.saveState();
					}
					n++;
					log.info("account {}: 2.0's trades written into {} on request", a.hash, a.v1.fileName());
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("account {}: couldn't write its 1.x file", a.hash, e);
					skipped.add(name + ": " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
				}
				publishUpgraded(a);
				notice(a);
			}
			if (n > 0)
			{
				bumpSeq();
			}
			return new V1CopyResult(n, skipped);
		});
	}

	/**
	 * "Restore the 1.x file" (Data screen): the account's v1 file is written again from the compressed copy 2.0 kept
	 * ({@link V1Archive}), so a 1.x client finds it. It stays uncompressed for another {@link V1Archive#AFTER_MS}.
	 */
	public CompletableFuture<Void> putV1Back(String hash)
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			AccountRuntime a = accounts.get(hash);
			if (a == null || converting.contains(hash))
			{
				throw new IllegalStateException("This account is being set up; try again once it is done");
			}
			catchUp(a); // what a 1.x client saved under its name since
			try
			{
				a.putV1Back();
			}
			catch (IOException e)
			{
				log.warn("account {}: couldn't restore its 1.x file", hash, e);
				throw new IllegalStateException(e.getMessage(), e);
			}
			publishUpgraded(a);
			notice(a);
			bumpSeq();
			return null;
		});
	}

	/** The notice an account shows about its history ("a 1.x client saved it", "some choices have no effect"), dismissed. */
	public CompletableFuture<Void> dismissV1Notice(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			JsonObject v1 = a == null ? null : a.store.state().v1();
			if (notCalculated.remove(hash) != null)
			{
				log.debug("account {}: the player read why it wasn't calculated", hash);
			}
			else if (a != null && !a.store.isReadOnly() && (v1 != null || a.store.state().section("migration").has(CHOICES_LOST)))
			{
				acquirePrimary();
				// the one that shows (notice)
				if ((v1 == null || v1.remove(V1Sync.SHRANK_AT) == null) && a.store.state().section("migration").remove(CHOICES_LOST) == null)
				{
					v1.addProperty(ONE_X_NOTICE_DONE, options.now());
				}
				a.store.saveState();
				bumpSeq();
			}
			if (a != null)
			{
				notice(a);
			}
			return null;
		});
	}

	private <T> T onLedger(Callable<T> c) throws Exception
	{
		try
		{
			return engine.submit(c).join();
		}
		catch (java.util.concurrent.CompletionException e)
		{
			if (e.getCause() instanceof Exception)
			{
				throw (Exception) e.getCause();
			}
			throw e;
		}
	}

	// ================================================================== read side

	/**
	 * Publishes an open account's status: keyed by its v1 file, or {@link #NO_FILE} + hash for an account 1.x never had
	 * here (shown as confirmed: nothing to review). A failed upgrade's account shows FAILED (open), a review in progress
	 * REVIEW. Older rows of the account (a file it was linked to before) are dropped.
	 */
	private void publishUpgraded(AccountRuntime a)
	{
		JsonObject m = a.store.state().section("migration");
		String file = a.v1.fileName();
		String key = file == null ? NO_FILE + a.hash : file;
		String name = a.displayName();
		MigrationMode mode = modeOf(a);
		MigrationStatus s = MigrationStatus.migrated(a.hash, name, file, file == null || a.confirmed(), mode,
			m.has(Migrator.V1_ALL_TIME) ? m.get(Migrator.V1_ALL_TIME).getAsLong() : 0,
			m.has(Migrator.V2_ALL_TIME) ? m.get(Migrator.V2_ALL_TIME).getAsLong() : 0,
			m.has(Migrator.LARGE) && m.get(Migrator.LARGE).getAsBoolean(),
			m.has(Migrator.AUTO) && m.get(Migrator.AUTO).getAsBoolean(),
			m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong() : 0);
		if (a.failed())
		{
			String[] err = file == null ? null : failures.get(file);
			String msg = err != null ? err[0] : m.has("error") ? m.get("error").getAsString() : "The upgrade couldn't finish";
			s = s.failed(msg, err == null ? null : err[1]);
		}
		else
		{
			MigrationPreview p = reviews.get(a.hash);
			if (p != null)
			{
				s = s.review(p);
			}
		}
		if (file == null && !m.has("from") && a.player == null && !LedgerSync.isPlayed(a.store.state()))
		{
			pulledOnly.add(a.hash);
		}
		else
		{
			pulledOnly.remove(a.hash);
		}
		MigrationStatus was = statuses.get(key);
		if (was != null)
		{
			s = s.withFound(was.getFound());
		}
		Claims.Taken taken = Claims.taken(a.store.state());
		s = s.withTakenFrom(taken == null ? null : taken.getOldName());
		boolean there = LedgerSync.siteHas(a.store.state());
		s = s.withOnSite(engine.isSyncFollow() && there).withGoesUp(engine.isSyncFollow() && !there && !leftOut.contains(a.hash));
		if (m.has(Migrator.BOTH))
		{
			com.google.gson.JsonArray both = m.getAsJsonArray(Migrator.BOTH);
			s = s.withBoth(new MigrationStatus.Both(both.get(0).getAsLong(), both.get(1).getAsLong()));
		}
		s = s.withBackupAt(m.has(Migrator.FROM_BACKUP) ? m.get(Migrator.FROM_BACKUP).getAsLong() : 0);
		statuses.entrySet().removeIf(e -> !e.getKey().equals(key) && a.hash.equals(e.getValue().getAccountHash())
			&& e.getValue().isOpen());
		statuses.put(key, s);
		changed();
	}

	/** How the account's past counts here: the choice of its upgrade, or what the site had when it synced first. */
	static MigrationMode modeOf(AccountRuntime a)
	{
		JsonObject m = a.store.state().section("migration");
		return m.has(Migrator.MODE) ? MigrationMode.fromWire(m.get(Migrator.MODE).getAsString()) : MigrationMode.RECALC;
	}

	/** osrs.cloud has the account now, or it goes there or stays here from now on: an open window about how its past counts says so. Ledger thread. */
	void showInReview(AccountRuntime a)
	{
		if (reviews.containsKey(a.hash))
		{
			publishUpgraded(a);
		}
	}

	/**
	 * Calculates the accounts with {@link Migrator#SITE_WAY} again. One that can't be now is tried at the next start. Any thread.
	 *
	 * @param madeAnew accounts whose folder is being made anew already: that reads the 1.x file the site's way too
	 */
	void countTheSitesWay(java.util.Set<String> madeAnew)
	{
		engine.submit(() ->
		{
			for (AccountRuntime a : new ArrayList<>(accounts.values()))
			{
				if (a.store.state().section("migration").has(Migrator.SITE_WAY) && !converting.contains(a.hash) && !madeAnew.contains(a.hash)
					&& a.store.holdsLease() && !a.store.isReadOnly() && siteWayAsked.add(a.hash))
				{
					log.info("account {}: osrs.cloud counts it another way ({}), so its 1.x file is read once more that way", a.hash,
						modeOf(a).wire());
					rebuild(a.hash, null, null, null, false, Collections.emptyMap()).whenComplete((v, e) ->
					{
						if (e != null)
						{
							log.warn("account {} couldn't be calculated the way osrs.cloud has it", a.hash, e);
							return;
						}
						engine.submit(() ->
						{
							if (!v && a.store.holdsLease())
							{
								a.store.state().section("migration").remove(Migrator.SITE_WAY); // there is no 1.x file here to read
								a.store.saveState();
							}
							siteWayAsked.remove(a.hash); // (another rebuild can choose another way again)
							return null;
						});
					});
				}
			}
			return null;
		});
	}

	/** Sync: the account's past counts the way the site has it, not the way its upgrade here chose. Ledger thread. */
	void countsLike(AccountRuntime a, MigrationMode mode)
	{
		a.store.state().section("migration").addProperty(Migrator.MODE, mode.wire());
		publishUpgraded(a);
	}

	void publish(String file, MigrationStatus s)
	{
		if (s != null)
		{
			statuses.put(file, s);
			changed();
		}
	}

	private void changed()
	{
		version.incrementAndGet();
		for (Consumer<V2Runtime> l : listeners)
		{
			// on the ledger thread mostly: what a surface can't draw must not stop an offer from being recorded
			Safely.run("telling what 2.0 changed", () -> l.accept(this));
		}
	}

	public void addListener(Consumer<V2Runtime> l)
	{
		listeners.add(l);
	}

	/** Changes whenever the ledger or an upgrade moved (O(1), any thread). */
	public long version()
	{
		return version.get() * 31 + engine.snapshot().getGeneration();
	}

	/** Every 1.x file's upgrade by file name, and the accounts 1.x never had here. */
	public Map<String, MigrationStatus> statuses()
	{
		Map<String, MigrationStatus> all = new LinkedHashMap<>(unclaimed);
		all.putAll(statuses);
		return Collections.unmodifiableMap(all);
	}

	/**
	 * The status of an account's upgrade, by hash, or by display name for a file that never recorded its account
	 * (the 1.x adapter keys those accounts by name); null when unknown.
	 */
	/**
	 * When 2.0 last wrote the account's v1 file (the escape hatch, or an older build's dual-write) and when the file
	 * was frozen (0 = never), for the Data screen; then whether it is kept compressed, whether a 1.x client has a file under its
	 * name since, and whether that one is a short copy saved over the restored file. Null when the account isn't open here.
	 */
	public CompletableFuture<long[]> v1Times(String hash)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				return null;
			}
			JsonObject v1 = a.store.state().v1();
			JsonObject m = a.store.state().section("migration");
			long written = v1 != null && v1.has("writtenAt") ? v1.get("writtenAt").getAsLong() : 0;
			long frozen = m.has(V1Sync.FROZEN_AT) ? m.get(V1Sync.FROZEN_AT).getAsLong()
				: m.has(Migrator.CUTOVER) ? m.get(Migrator.CUTOVER).getAsLong() : 0;
			boolean archived = a.v1.archived();
			boolean started = archived && profile.gameRoot().joinSegment(a.v1.fileName()).exists();
			return new long[]{written, frozen, archived ? 1 : 0, started ? 1 : 0, v1 != null && v1.has(V1Sync.SHRANK_AT) ? 1 : 0};
		});
	}

	/** Accounts that couldn't be opened at start (their journal is left as it is). */
	private final java.util.concurrent.atomic.AtomicLong failedOpens = new java.util.concurrent.atomic.AtomicLong();

	/**
	 * W10's storage counters over every open account (any thread; waits briefly for the ledger thread, zeros if busy).
	 */
	public com.flippingutilities.v2.selfcheck.StorageCounters.Snapshot storageCounters()
	{
		try
		{
			return engine.submit(() ->
			{
				long corrupt = 0;
				long repaired = 0;
				long failed = failedOpens.get();
				java.util.List<com.flippingutilities.v2.storage.StorageHealth> all = new ArrayList<>();
				all.add(profile.profileHealth());
				for (AccountRuntime a : accounts.values())
				{
					all.add(a.store.health());
					failed += a.writeFailuresTotal;
				}
				for (com.flippingutilities.v2.storage.StorageHealth h : all)
				{
					corrupt += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.MALFORMED_LINE)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.INVALID_RECORD)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.MONTH_DAMAGED);
					repaired += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.TORN_TAIL_REPAIRED);
					failed += h.get(com.flippingutilities.v2.storage.StorageHealth.Event.STATE_UNREADABLE)
						+ h.get(com.flippingutilities.v2.storage.StorageHealth.Event.LOTS_UNREADABLE);
				}
				return new com.flippingutilities.v2.selfcheck.StorageCounters.Snapshot(corrupt, repaired, failed, 0);
			}).get(2, TimeUnit.SECONDS);
		}
		catch (InterruptedException e)
		{
			Thread.currentThread().interrupt();
			return com.flippingutilities.v2.selfcheck.StorageCounters.NONE.snapshot();
		}
		catch (Exception e)
		{
			return com.flippingutilities.v2.selfcheck.StorageCounters.NONE.snapshot();
		}
	}

	/** A 1.x file that is still to be upgraded, or couldn't be, or waits for its account's login. */
	@lombok.Value
	static class Coming
	{
		String file;
		/** Null: not known. */
		String account;
		Is is;
		/** The player keeps the account of its name on this computer. */
		boolean off;
		/** The one RuneLite knows by its name, while that doesn't say whose the file is. Or null. */
		String character;

		enum Is
		{
			QUEUED, FAILED, WAITING
		}
	}

	/** Ledger thread. */
	List<Coming> coming()
	{
		List<Coming> out = new ArrayList<>();
		statuses.forEach((file, s) ->
		{
			MigrationStatus.State st = s.getState();
			String account = st == MigrationStatus.State.WAITING ? null : s.getAccountHash();
			Coming.Is is = st == MigrationStatus.State.QUEUED || st == MigrationStatus.State.RUNNING || st == MigrationStatus.State.WIZARD ? Coming.Is.QUEUED
				: st == MigrationStatus.State.WAITING || st == MigrationStatus.State.FAILED && account == null ? Coming.Is.WAITING
				: st == MigrationStatus.State.FAILED ? Coming.Is.FAILED : null;
			if (is != null)
			{
				out.add(new Coming(file, account, is, leftOut.files().contains(file), account == null ? characterNamed(withoutJson(file)) : null));
			}
		});
		return out;
	}

	/** Changes when the file does. Null: it isn't there. Any thread. */
	String stampOf(String file)
	{
		try
		{
			Filepath f = profile.gameRoot().joinSegment(file);
			return f.exists() ? f.size() + " " + f.getLastModifiedTime().toMillis() : null;
		}
		catch (IOException e)
		{
			return null;
		}
	}

	/** Whether a 1.x file says that it is this account's. Any thread. */
	boolean names(String file, String hash)
	{
		return hash.equals(V1Files.accountIdOf(profile.gameRoot().joinSegment(file)));
	}

	/**
	 * The ids that the trades of a 1.x file get. {@code trades} and {@code names}, those 1.x wrote to its items, have what was read of a
	 * damaged file. Any thread.
	 */
	void tradesOf(String file, Set<String> trades, Set<String> names) throws IOException
	{
		Set<String> all = new HashSet<>();
		try
		{
			sourceOf(file).allTrades(trades, all);
		}
		finally
		{
			names.addAll(keysOf(all));
		}
	}

	/** The account is on this computer and couldn't be opened, or its folder couldn't be put back after a recalculation. Ledger thread. */
	boolean cantOpen(String hash)
	{
		return heldAside.containsKey(hash) || !accounts.containsKey(hash) && !converting.contains(hash) && !suspended.containsKey(hash)
			&& profile.accountsDir().joinSegment(hash).exists();
	}

	/** Whether the account is on this computer, opened or not. Ledger thread. */
	boolean isHere(String hash)
	{
		return accounts.containsKey(hash) || converting.contains(hash) || suspended.containsKey(hash) || heldAside.containsKey(hash)
			|| profile.accountsDir().joinSegment(hash).exists();
	}

	/** Accounts open here (ledger thread). */
	java.util.Set<String> upgradedAccounts()
	{
		return new java.util.LinkedHashSet<>(accounts.keySet());
	}

	/**
	 * Sync v2 runs over this runtime: every account follows (no automatic results journaled) until sync makes it a
	 * writer (docs/v2/sync.md). Call before {@link #start}.
	 */
	public void enableSyncFollow()
	{
		engine.setSyncFollow(true);
	}

	/**
	 * Accounts logged in on this PC: in this client or another one of the profile (each holds the account's player
	 * lease). Ledger thread. Sync v2 holds their leases.
	 */
	public java.util.Set<String> playedAccounts()
	{
		java.util.Set<String> out = new java.util.TreeSet<>();
		for (AccountRuntime a : accounts.values())
		{
			if (a.player != null || !a.store.playerFree() || a.hash.equals(loggedIn))
			{
				out.add(a.hash);
			}
		}
		return out;
	}

	/** The engine's store (sync v2 marks dead lines there). */
	com.flippingutilities.v2.storage.JournalLedgerStore ledgerStore()
	{
		return store;
	}

	/** An open account (ledger thread), or null. */
	AccountRuntime accountRuntime(String hash)
	{
		return accounts.get(hash);
	}

	/** 2.0 stops, or has stopped: its accounts are closed, or about to be. */
	boolean isClosed()
	{
		return closed;
	}

	/** The account was deleted on this computer, and nothing of it is here since. Ledger thread, where accounts are deleted too. */
	boolean isDeletedHere(String hash) throws IOException
	{
		return !accounts.containsKey(hash) && !profile.accountsDir().joinSegment(hash).exists() && DeletedAccounts.isDeleted(profile, hash);
	}

	/**
	 * Sync v2: an account this PC has no history of (no 1.x file upgraded here: played on another PC, or a brand-new
	 * install) gets its journal here, so what is pulled for it is kept and shown. Only the client that writes the
	 * profile opens one; null while the account is being upgraded here or another client writes. Ledger thread.
	 * <p>
	 * Also null for an account that was deleted here: it stays deleted, however much another PC plays it. It is opened again when it
	 * is brought back, or logs in here.
	 */
	AccountRuntime openSynced(String hash) throws IOException
	{
		AccountRuntime a = accounts.get(hash);
		if (a != null)
		{
			return a;
		}
		synchronized (roleLock)
		{
			if (!primary || demoting || closed || converting.contains(hash) || hash == null
				|| !hash.matches("[A-Za-z0-9_-]{1,64}") || Migrator.unfinished(profile, hash) || isDeletedHere(hash))
			{
				return null;
			}
			a = open(hash);
			if (!a.takeWriterLease())
			{
				return null;
			}
			a.store.poll();
			accounts.put(hash, a);
			a.attach(engine);
		}
		log.info("sync v2: account {} opened from the site's history", hash);
		publishUpgraded(a); // shown from now on, by its name once the record is here (named)
		return a;
	}

	/**
	 * The hash of an upgraded account known under this 1.x display name, or null (on 1.x, unknown). Given an upgraded
	 * account's hash (the live snapshot's key), returns it.
	 */
	public String upgradedHashOf(String displayName)
	{
		if (displayName == null)
		{
			return null;
		}
		for (MigrationStatus s : statuses.values())
		{
			if (s.isUpgraded() && s.getAccountHash() != null && (displayName.equalsIgnoreCase(s.getDisplayName())
				|| displayName.equals(s.getAccountHash())))
			{
				return s.getAccountHash();
			}
		}
		return null;
	}

	public MigrationStatus statusOf(String id)
	{
		return statusOf(id, statuses().values());
	}

	/** An account of this computer, or a 1.x file that waits for its account, as the osrs.cloud page lists them. */
	@lombok.Value
	public static class Synced
	{
		/** Null: a file nobody knows the account of. It is never sent. */
		String hash;
		String name;
		/** The player keeps it on this computer. */
		boolean leftOut;
	}

	/**
	 * What goes to osrs.cloud when the player signs in, by name; the files that wait for their account last. Without the accounts
	 * whose history only came from there. Any thread, never waits.
	 */
	public List<Synced> synced()
	{
		List<Synced> out = new ArrayList<>();
		for (MigrationStatus s : statuses().values())
		{
			String hash = s.getAccountHash();
			boolean out1 = hash != null && leftOut.contains(hash);
			if ((hash == null || out1 || !pulledOnly.contains(hash)) && out.stream().noneMatch(x -> hash != null && hash.equals(x.hash)))
			{
				out.add(new Synced(hash, s.getDisplayName() == null ? hash : s.getDisplayName(), out1));
			}
		}
		out.sort(java.util.Comparator.comparing((Synced x) -> x.hash == null).thenComparing(x -> nameKey(x.name)));
		return out;
	}

	/** See {@link LeftOut}. Never waits. */
	public LeftOut leftOut()
	{
		return leftOut;
	}

	/** Whether the account stays on this computer, or is synced with osrs.cloud. Shown at once, saved behind it. Never waits. */
	public CompletableFuture<Void> keepHere(String hash, boolean here)
	{
		if (!here)
		{
			switchedOn.add(hash);
		}
		return keep(hash, here, true);
	}

	private void keep(String hash, boolean here)
	{
		keep(hash, here, false);
	}

	private CompletableFuture<Void> keep(String hash, boolean here, boolean player)
	{
		leftOut.set(hash, here);
		changed();
		try
		{
			scheduler.execute(leftOut::saveSoon);
		}
		catch (java.util.concurrent.RejectedExecutionException e)
		{
			log.debug("stopping: the ledger thread saves it");
		}
		return engine.submit(() ->
		{
			leftOut.save();
			AccountRuntime a = accounts.get(hash);
			if (player && here && a != null && AccountState.OTHERS_TOO.equals(a.store.state().own()) && a.store.holdsLease())
			{
				a.store.state().section("migration").remove(AccountState.OWN); // it isn't off by itself any more: a login leaves it off
				a.store.saveState();
			}
			if (a != null)
			{
				showInReview(a);
			}
			return (Void) null;
		}).whenComplete((v, e) ->
		{
			if (e != null)
			{
				log.warn("account {}: couldn't save whether it is synced", hash, e);
			}
			changed();
		});
	}

	/** The same in a list taken before: an upgrade that runs has another status at every look. */
	static MigrationStatus statusOf(String id, java.util.Collection<MigrationStatus> of)
	{
		if (id == null)
		{
			return null;
		}
		MigrationStatus byName = null;
		for (MigrationStatus s : of)
		{
			if (id.equals(s.getAccountHash()))
			{
				return s;
			}
			if (s.getAccountHash() == null && id.equalsIgnoreCase(s.getDisplayName()))
			{
				byName = s;
			}
		}
		return byName;
	}

	/** True when the account's stats come from the ledger (upgraded). */
	public boolean upgraded(String hash)
	{
		MigrationStatus s = statusOf(hash);
		return s != null && s.isUpgraded();
	}

	public String loggedIn()
	{
		return loggedIn;
	}

	/** The name of the account logged in here, or null. */
	public String loggedInName()
	{
		return loggedInName;
	}

	public LedgerEngine engine()
	{
		return engine;
	}

	public LedgerSnapshot snapshot()
	{
		return engine.snapshot();
	}

	public ProfileStore profile()
	{
		return profile;
	}

	public StoreOptions options()
	{
		return options;
	}

	public Host host()
	{
		return host;
	}

	/** Runs a read on the ledger thread (sidebar sources, Data screen). */
	public <T> CompletableFuture<T> read(Callable<T> c)
	{
		return engine.submit(c);
	}

	/** Display names of upgraded accounts by hash (ledger thread). */
	Map<String, String> names()
	{
		Map<String, String> out = new LinkedHashMap<>();
		for (AccountRuntime a : accounts.values())
		{
			out.put(a.hash, a.displayName());
		}
		return out;
	}

	// ================================================================== surfaces (WP3): import, delete, CSV, recent trades

	/** Where deleted accounts (and 1.x files deleted with them) are kept, under the accounts folder. */
	public static final String DELETED_DIR = ".deleted";
	/** 1.x files whose account was deleted but which the user kept: never upgraded again while unchanged. */
	static final String V1_SKIP_FILE = "v1-skip.json";
	/** Its last offers wait for the other PCs' lines: they look untracked until they are recorded. */
	static final String STILL_COMING = "This account's history isn't back from osrs.cloud yet; nothing changed. Try again after the next sync";
	static final String STILL_SYNCING = "Still syncing, try again in a moment";
	/** Source of trades written from the GE history tab. */
	public static final String SOURCE_IMPORT = "import";

	/**
	 * The latest version of each trade of an account journaled since {@code sinceMs} (arrival months from then on),
	 * deleted ones included, oldest first. Empty when the account isn't open here. Ledger thread; reads only the
	 * months asked for (the GE import's dedupe, the watchlist's recent items).
	 */
	public CompletableFuture<List<TradeRecord>> recentTrades(String hash, long sinceMs)
	{
		return engine.submit(() -> recentTradesNow(hash, sinceMs));
	}

	private List<TradeRecord> recentTradesNow(String hash, long sinceMs) throws IOException
	{
		AccountRuntime a = hash == null ? null : accounts.get(hash);
		if (a == null)
		{
			return Collections.emptyList();
		}
		java.time.YearMonth from = java.time.YearMonth.from(java.time.Instant.ofEpochMilli(Math.max(0, sinceMs))
			.atZone(java.time.ZoneOffset.UTC));
		Map<String, TradeRecord> latest = new LinkedHashMap<>();
		for (java.time.YearMonth m : a.store.months())
		{
			if (m.isBefore(from))
			{
				continue;
			}
			a.store.scanMonth(m, e ->
			{
				if (e.getRecord() instanceof TradeRecord)
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					latest.remove(t.getId());
					latest.put(t.getId(), t);
				}
			});
		}
		List<TradeRecord> out = new ArrayList<>();
		for (TradeRecord t : latest.values())
		{
			if (t.getUpdatedAt() >= sinceMs)
			{
				out.add(t);
			}
		}
		return out;
	}

	/** The account's latest finished trades with fills (complete, or cancelled after a fill), newest first. Any thread. */
	public CompletableFuture<List<TradeRecord>> latestTrades(String hash, int limit)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			Map<String, TradeRecord> latest = new HashMap<>();
			List<java.time.YearMonth> months = a == null ? Collections.emptyList() : new ArrayList<>(a.store.months());
			for (int i = months.size() - 1; i >= 0; i--)
			{
				// a trade's last line decides, and that is in its newest month
				Map<String, TradeRecord> month = new HashMap<>();
				a.store.scanMonth(months.get(i), e ->
				{
					if (e.getRecord() instanceof TradeRecord)
					{
						month.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
					}
				});
				month.forEach(latest::putIfAbsent);
				if (latest.values().stream().filter(V2Runtime::finished).count() >= limit)
				{
					break;
				}
			}
			return latest.values().stream().filter(V2Runtime::finished)
				.sorted(java.util.Comparator.comparingLong(TradeRecord::getUpdatedAt).reversed()).limit(limit)
				.collect(java.util.stream.Collectors.toList());
		});
	}

	private static boolean finished(TradeRecord t)
	{
		return !t.isDeleted() && t.getFilledQty() > 0 && t.getState() != TradeState.ACTIVE;
	}

	/** A finished trade the plugin didn't see. */
	@lombok.Value
	public static class Imported
	{
		/** Its updated time is when it finished, its created time the earliest that can have been (0: not known). */
		TradeRecord trade;
		/** The trade 2.0 recorded a part of and closed without seeing its end, completed by this one; null: a new trade. */
		String completes;
	}

	/** {@link #importGeHistory} of new trades. */
	CompletableFuture<Integer> importTrades(String hash, List<TradeRecord> trades)
	{
		return importGeHistory(hash, trades.stream().map(t -> new Imported(t, null)).collect(java.util.stream.Collectors.toList()));
	}

	/**
	 * Writes finished trades the plugin didn't see (the GE history tab's "add untracked trades") into an account open
	 * here: each as a completed trade (source {@value #SOURCE_IMPORT}) with one offline fill, journaled on the ledger
	 * thread and matched like any trade. A trade whose id the journal has already is skipped, so a repeated call writes
	 * nothing twice (the caller drops what is tracked already: {@link com.flippingutilities.v2.data.GeHistoryDedup}).
	 *
	 * @return the number of trades written
	 */
	public CompletableFuture<Integer> importGeHistory(String hash, List<Imported> trades)
	{
		List<Imported> copy = new ArrayList<>(trades);
		return engine.submit(() ->
		{
			AccountRuntime a = hash == null ? null : accounts.get(hash);
			if (a == null)
			{
				throw new IllegalStateException("This account isn't recorded by 2.0 here yet");
			}
			if (converting.contains(hash))
			{
				throw new IllegalStateException("This account is being rebuilt; try again in a moment");
			}
			if (holdsOffers(hash))
			{
				throw new IllegalStateException(STILL_SYNCING);
			}
			acquirePrimary();
			List<LedgerRecord> records = new ArrayList<>();
			int n = 0;
			Set<String> written = new HashSet<>();
			for (Imported i : copy)
			{
				TradeRecord t = i.getTrade();
				if (t != null && t.getId() != null && Refs.isValidId(t.getId()) && t.getItemId() > 0 && t.getFilledQty() > 0
					&& written.add(t.getId()) && importOne(a, t, i.getCompletes(), records))
				{
					n++;
				}
			}
			if (!records.isEmpty())
			{
				engine.append(hash, records).join();
				log.info("account {}: {} trades imported from the GE history", hash, n);
			}
			return n;
		});
	}

	/** The lines of one imported trade. False when the journal has it already. */
	private boolean importOne(AccountRuntime a, TradeRecord t, String completes, List<LedgerRecord> out) throws IOException
	{
		TradeRecord[] known = {null, null};
		Map<Integer, FillRecord> fills = new HashMap<>();
		a.store.loadItem(t.getItemId(), e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				TradeRecord k = (TradeRecord) e.getRecord();
				known[0] = k.getId().equals(t.getId()) ? k : known[0];
				known[1] = k.getId().equals(completes) ? k : known[1];
			}
			else if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals(completes))
			{
				fills.putIfAbsent(((FillRecord) e.getRecord()).getSeq(), (FillRecord) e.getRecord());
			}
		});
		if (known[0] != null)
		{
			return false;
		}
		long at = t.getUpdatedAt() > 0 ? t.getUpdatedAt() : options.now();
		long from = t.getCreatedAt() > 0 ? Math.min(t.getCreatedAt(), at) : at;
		long qty = t.getFilledQty();
		long spent = t.getSpent();
		int seq = 0;
		TradeRecord r;
		TradeRecord part = known[1];
		long had = fills.values().stream().mapToLong(FillRecord::getQty).sum();
		if (part != null && !part.isDeleted() && had < qty)
		{
			JsonObject extra = part.getExtra() == null ? new JsonObject() : new com.google.gson.JsonParser().parse(part.getExtra())
				.getAsJsonObject();
			extra.remove(com.flippingutilities.v2.storage.fills.FillCoalescer.UNOBSERVED);
			// when it was last seen filling: the rest came after
			long last = fills.values().stream().mapToLong(FillRecord::getAtMax).max().orElse(part.getCreatedAt());
			at = Math.max(at, last);
			from = Math.min(Math.max(from, last), at);
			seq = fills.keySet().stream().mapToInt(x -> x + 1).max().orElse(0);
			long paid = fills.values().stream().mapToLong(FillRecord::getSpent).sum();
			r = part.toBuilder().filledQty(qty).spent(Math.max(spent, paid)).updatedAt(at).extra(extra.size() == 0 ? null : extra.toString())
				.state(qty >= part.getTotalQty() ? TradeState.COMPLETE : TradeState.CANCELLED)
				.build();
			spent = r.getSpent() - paid;
			qty -= had;
		}
		else
		{
			r = t.toBuilder().account(a.hash).state(TradeState.COMPLETE)
				.totalQty(Math.max(t.getTotalQty(), qty)).createdAt(from).updatedAt(at).source(SOURCE_IMPORT).build();
		}
		out.add(r);
		out.add(FillRecord.builder().tradeId(r.getId()).seq(seq).account(a.hash).itemId(r.getItemId()).buy(r.isBuy()).qty(qty)
			.spent(spent).atMin(from).atMax(at).quality(Quality.OFFLINE).build());
		return true;
	}


	/**
	 * Data screen "Delete": the account's 2.0 history leaves this computer. It is backed up first, then its folder is
	 * moved to {@code accounts/.deleted} (kept, not erased). Its 1.x file is moved there too when {@code alsoV1File},
	 * otherwise it stays where it is and isn't upgraded again (while 1.x doesn't change it); a compressed copy goes along. An account not upgraded
	 * yet only has its 1.x file: it is moved. Refused while the account is played here or in another client.
	 *
	 * @param id the account hash, or the 1.x file name of an account not upgraded yet
	 * @return what {@link #bringBack} takes it back by
	 */
	public CompletableFuture<String> deleteAccount(String id, boolean alsoV1File)
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			AccountRuntime a = id == null ? null : accounts.get(id);
			String stamp = String.valueOf(options.now());
			Filepath deleted = profile.accountsDir().joinSegment(DELETED_DIR);
			if (a == null)
			{
				MigrationStatus s = id == null ? null : statuses.get(id);
				if (s == null)
				{
					s = statusOf(id);
				}
				if (s == null || s.getV1File() == null)
				{
					throw new IllegalStateException("Nothing of this account is stored here");
				}
				if (s.getState() == MigrationStatus.State.RUNNING || converting.contains(String.valueOf(s.getAccountHash())))
				{
					throw new IllegalStateException("This account is being set up; try again once it is done");
				}
				String key = moveV1Aside(s.getV1File(), deleted, stamp);
				dropStatuses(s.getAccountHash(), s.getV1File());
				changed();
				return key;
			}
			if (id.equals(loggedIn) || (a.player == null && !a.store.playerFree()))
			{
				throw new IllegalStateException("Log out of this account first (here and in any other RuneLite client)");
			}
			if (converting.contains(id))
			{
				throw new IllegalStateException("This account is being rebuilt; try again in a moment");
			}
			String v1File = a.v1.fileName();
			boolean anothers = v1File != null && a.v1.archived() && V1Files.isAnothers(profile, id, v1File);
			// files it took in that stayed under their names: this account's too
			List<String> taken = new ArrayList<>();
			for (V1Files.Candidate c : V1Files.scan(profile))
			{
				if (!c.getFile().equals(v1File) && (id.equals(c.getLinkedTo())
					|| id.equals(c.getTakenBy()) && !somebodyElses.contains(attachKey(c.getFile()))))
				{
					taken.add(c.getFile());
				}
			}
			boolean wasPlaying = a.player != null;
			stopPlaying(a, options.now());
			backup(a, "before-delete");
			engine.flush().join();
			Filepath dir = profile.accountsDir().joinSegment(id);
			Filepath to = deleted.joinSegment(id + "-" + stamp);
			boolean hasV1 = v1File != null && !anothers && profile.gameRoot().joinSegment(v1File).exists();
			boolean moved = false;
			try
			{
				if (hasV1)
				{
					// before the folder goes: whatever happens next, the account is never upgraded from this file again
					skipV1(v1File);
				}
				for (String file : taken)
				{
					skipV1(file);
				}
				folderOperation(a, () ->
				{
					a.close();
					profile.closeAccount(id);
					DeletedAccounts.noteAside(profile, id, asides(id), options.isFsync());
					deleted.createDirectories();
					Dirs.move(dir, to);
				});
				moved = true;
			}
			catch (IOException e)
			{
				log.warn("delete of {}: its folder couldn't be moved; nothing changed", id, e);
				throw new IllegalStateException("Another program has a file of this account open; nothing changed. "
					+ "Try again in a moment.", e);
			}
			finally
			{
				if (!moved)
				{
					reopenWriter(a, wasPlaying);
					if (hasV1)
					{
						unskipV1(v1File);
					}
					taken.forEach(this::unskipV1);
				}
			}
			accounts.remove(id);
			forgetCrashedLogins(id);
			engine.open().join(); // (calculates those that were linked with it, too)
			// the account is deleted from here on: what can't go along with it stays, and is never upgraded again
			if (hasV1 && alsoV1File)
			{
				try
				{
					moveV1Aside(v1File, to, "");
					unskipV1(v1File);
				}
				catch (IOException e)
				{
					log.warn("delete of {}: its 1.x file couldn't go along and stays", id, e);
				}
			}
			try
			{
				V1Archive.moveAll(profile.gameRoot(), id, to);
			}
			catch (IOException e)
			{
				log.warn("delete of {}: a copy of its 1.x file couldn't go along and stays", id, e);
			}
			dropStatuses(id, v1File);
			log.info("account {} deleted: kept in {}", id, to.getFileName());
			changed();
			return to.getFileName();
		});
	}

	/** The accounts deleted on this computer that can come back, newest first. Any thread but the EDT. */
	public List<DeletedAccounts.Deleted> deletedAccounts() throws IOException
	{
		return DeletedAccounts.list(profile);
	}

	/**
	 * Takes a deleted account back as it was ({@code key}: {@link #deleteAccount}'s answer). Its folder moves back first,
	 * then what went along with it; a crash in between is finished at the next start ({@link DeletedAccounts#finish}).
	 * Refused when the account has a history here again: nothing is merged, and nothing is overwritten.
	 */
	public CompletableFuture<Void> bringBack(String key)
	{
		return engine.submit(() ->
		{
			acquirePrimary();
			DeletedAccounts.Deleted d = DeletedAccounts.list(profile).stream().filter(x -> x.getKey().equals(key)).findFirst()
				.orElseThrow(() -> new IllegalStateException("It isn't kept here any more"));
			if (d.getHash() == null)
			{
				DeletedAccounts.v1Back(profile, d);
				scanFiles();
				changed();
				return null;
			}
			String hash = d.getHash();
			if (accounts.containsKey(hash) || profile.accountsDir().joinSegment(hash).exists() || suspended.containsKey(hash)
				|| converting.contains(hash))
			{
				throw new IllegalStateException(d.getName() + " has a new history here. To replace it with the old one, restore its"
					+ " backup from before the delete");
			}
			if (d.getV1File() != null && converting(d.getV1File()))
			{
				throw new IllegalStateException(d.getName() + " is being set up; try again once it is done");
			}
			try
			{
				DeletedAccounts.folderBack(profile, d);
			}
			catch (IOException e)
			{
				log.warn("{} couldn't be brought back; nothing changed", d.getKey(), e);
				throw new IllegalStateException("Another program has a file of this account open; nothing changed. "
					+ "Try again in a moment.", e);
			}
			finishReturn(hash);
			if (d.getV1File() != null && V1Files.linkedToAnother(profile, hash, d.getV1File()) == null)
			{
				unskipV1(d.getV1File());
				dropStatuses(null, d.getV1File());
			}
			openAgain(hash);
			AccountRuntime back = accounts.get(hash);
			if (back != null)
			{
				// (files it took in: whose they are says its state again, and one it took over has to be found once that is taken back)
				back.store.state().tookIn().keySet().stream().filter(f -> isStillIts(back, f)).forEach(this::unskipV1);
			}
			log.info("account {} is back from {}", hash, d.getKey());
			return null;
		});
	}

	/** What went along with a deleted account goes back where it was. Its folder is back already: that part never waits for it. */
	private void finishReturn(String hash)
	{
		try
		{
			DeletedAccounts.finish(profile, hash);
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: its 1.x file couldn't be put back yet; tried again at the next start", hash, e);
		}
	}

	/**
	 * An account's folder went or came back, and with it what of the accounts linked with it is written there (flips of units
	 * bought on it, {@link LedgerEngine#journalsOf}): their saved figures are of the journals as they were. Ledger thread.
	 *
	 * @param before the accounts it was linked with; those it is linked with now are added
	 */
	private void calculateLinked(String hash, Set<String> before)
	{
		Set<String> linked = new java.util.LinkedHashSet<>(before);
		linked.addAll(engine.journalsOf(hash));
		for (String other : linked)
		{
			if (!other.equals(hash) && accounts.containsKey(other))
			{
				engine.rebuild(other).join();
			}
		}
	}

	/** An account whose folder came back: opened as {@link #start} opens it. */
	private void openAgain(String hash) throws IOException
	{
		profile.closeAccount(hash);
		AccountRuntime a = open(hash);
		accounts.put(hash, a);
		a.takeWriterLease();
		freeze(a);
		catchUpBeforeOpen(a);
		a.store.poll();
		// the whole ledger: groups and transfers name the other accounts too, and those are calculated again with it
		engine.open().join();
		a.attach(engine);
		publishUpgraded(a);
		pullAgain(a); // what the site got since it was set aside
		if (hash.equals(loggedIn))
		{
			startPlaying(a, options.now());
		}
		notice(a);
		bumpSeq();
		changed();
	}

	/** Whether a 1.x file is being upgraded now. */
	private boolean converting(String v1File)
	{
		MigrationStatus s = statuses.get(v1File);
		return s != null && (s.getState() == MigrationStatus.State.RUNNING
			|| (s.getAccountHash() != null && converting.contains(s.getAccountHash())));
	}

	private void dropStatuses(String hash, String v1File)
	{
		statuses.entrySet().removeIf(e -> (hash != null && hash.equals(e.getValue().getAccountHash()))
			|| (v1File != null && v1File.equals(e.getKey())));
		if (v1File != null)
		{
			waiting.values().removeIf(v1File::equals);
		}
	}

	/**
	 * Moves a 1.x file into {@code dir} (created) as {@code <name>[-stamp].json.deleted}: never loaded as an account.
	 * Returns its new name, null without a file.
	 */
	private String moveV1Aside(String v1File, Filepath dir, String stamp) throws IOException
	{
		Filepath from = profile.gameRoot().joinSegment(v1File);
		if (!from.exists())
		{
			return null;
		}
		dir.createDirectories();
		String base = v1File.endsWith(".json") ? v1File.substring(0, v1File.length() - 5) : v1File;
		String name = base + (stamp.isEmpty() ? "" : "-" + stamp) + DeletedAccounts.V1_SUFFIX;
		Dirs.move(from, dir.joinSegment(name));
		return name;
	}

	/** The 1.x files kept after their account was deleted: name → [size, mtime] when deleted. */
	private JsonObject v1Skips()
	{
		Filepath f = profile.accountsDir().joinSegment(DELETED_DIR).joinSegment(V1_SKIP_FILE);
		if (!f.exists())
		{
			return new JsonObject();
		}
		try
		{
			com.google.gson.JsonElement e = new com.google.gson.JsonParser().parse(new String(AtomicFiles.read(f), StandardCharsets.UTF_8));
			return e != null && e.isJsonObject() ? e.getAsJsonObject() : new JsonObject();
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("couldn't read {}", V1_SKIP_FILE, e);
			return new JsonObject();
		}
	}

	/** A file of a name the account took one in under isn't one of another account by now, which can be deleted too. */
	private boolean isStillIts(AccountRuntime a, String file)
	{
		JsonObject claim = a.store.state().claim();
		if (claim != null && file.equals(claim.get("file").getAsString()) || !profile.gameRoot().joinSegment(file).exists())
		{
			return true;
		}
		try
		{
			return a.v1.hasSomeOf(V1Source.file(profile, file));
		}
		catch (IOException | RuntimeException e)
		{
			log.debug("{} can't be read now", file, e);
			return true; // (whose it is is asked again when it is looked at)
		}
	}

	private void skipV1(String v1File) throws IOException
	{
		Filepath f = profile.gameRoot().joinSegment(v1File);
		JsonObject skips = v1Skips();
		com.google.gson.JsonArray at = new com.google.gson.JsonArray();
		at.add(f.size());
		at.add(f.getLastModifiedTime().toMillis());
		skips.add(v1File, at);
		Filepath dir = profile.accountsDir().joinSegment(DELETED_DIR);
		dir.createDirectories();
		AtomicFiles.write(dir, V1_SKIP_FILE, skips.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** One that can't be removed does no harm: the file of an account that is here is never looked up. */
	private void unskipV1(String v1File)
	{
		JsonObject skips = v1Skips();
		if (skips.remove(v1File) == null)
		{
			return;
		}
		try
		{
			AtomicFiles.write(profile.accountsDir().joinSegment(DELETED_DIR), V1_SKIP_FILE, skips.toString().getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException e)
		{
			log.warn("couldn't write {}; {} stays in it", V1_SKIP_FILE, v1File, e);
		}
	}

	/** Whether {@code v1File} belongs to a deleted account and is unchanged since (scanFiles leaves it alone). */
	private boolean deletedV1(String v1File)
	{
		JsonObject skips = v1Skips();
		if (!skips.has(v1File))
		{
			return false;
		}
		try
		{
			com.google.gson.JsonArray at = skips.getAsJsonArray(v1File);
			Filepath f = profile.gameRoot().joinSegment(v1File);
			return f.exists() && f.size() == at.get(0).getAsLong() && f.getLastModifiedTime().toMillis() == at.get(1).getAsLong();
		}
		catch (IOException | RuntimeException e)
		{
			return false;
		}
	}

	/**
	 * CSV export of what is an account's own, of one open here ({@link com.flippingutilities.v2.storage.export.CsvExporter}), written to
	 * {@code out} on the ledger thread after the buffered fills are journaled.
	 */
	public CompletableFuture<Integer> exportCsv(String hash, com.flippingutilities.v2.storage.export.CsvExporter.Kind kind,
		Long fromMs, Long toMs, com.flippingutilities.v2.storage.export.CsvExporter.Extra extra, java.io.OutputStream out)
	{
		return engine.submit(() ->
		{
			AccountRuntime a = accounts.get(hash);
			if (a == null)
			{
				throw new IllegalStateException("This account isn't recorded by 2.0 here");
			}
			if (a.player != null && a.player.leased)
			{
				a.player.coalescer.flushAll();
			}
			return com.flippingutilities.v2.storage.export.CsvExporter.export(ledgerStore(), hash, engine.journalsOf(hash), kind, fromMs, toMs,
				false, extra, out);
		});
	}

	/** Every name of each account open here, oldest first (ledger thread). For {@link AccountDirectory}. */
	Map<String, List<String>> nameHistory()
	{
		Map<String, List<String>> out = new LinkedHashMap<>();
		for (AccountRuntime a : accounts.values())
		{
			List<String> names = new ArrayList<>();
			com.flippingutilities.v2.model.AccountRecord r = a.store.state().account();
			if (r != null)
			{
				for (com.flippingutilities.v2.model.AccountRecord.NameSince n : r.getNames())
				{
					if (n.getName() != null && !names.contains(n.getName()))
					{
						names.add(n.getName());
					}
				}
			}
			String current = a.displayName();
			if (current != null)
			{
				names.remove(current);
				names.add(current);
			}
			out.put(a.hash, names);
		}
		return out;
	}
}
