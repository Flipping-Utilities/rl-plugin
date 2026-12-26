package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LiveTransactions;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.sync.SyncLedger;
import com.flippingutilities.v2.sync.SyncResult;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.sync.SyncWire;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.flippingutilities.v2.storage.v1.LeftOutTrades;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Callable;
import lombok.extern.slf4j.Slf4j;

/**
 * Sync v2's {@link SyncLedger} over the runtime's journals (called on the sync thread; the work runs on the ledger
 * thread, in slices of at most {@link #SLICE_NS}, so a live trade never waits long behind a large upload or pull).
 * Only the profile's writer client syncs: every other client's calls find no account it may write.
 * <ul>
 * <li><b>Outbox.</b> Per account, journal month and phase, a cursor (section {@code sync} of account.json:
 * {@code pushed} for facts and choices, {@code pushedD} for derived lines; offsets as {@link AccountStore#monthEnd}):
 * every line of that phase before it is done. Positions are month-major, so a line appended to an older month is still
 * found (review M4). A phase's cursor passes the other phase's lines, so neither phase rescans what the other holds
 * back. A line is done once the server accepted it, or when it was pulled ({@code @s}), dead, not synced, or refused for
 * good. Derived lines accepted past their cursor are kept in {@code acked} (they must never be dropped as unsent).</li>
 * <li><b>Rejections</b> ({@link #acknowledged}): retried later with backoff ({@code retry}); given up after
 * {@link #GIVE_UP_AFTER} tries ({@code refused}, counted in the status). A void of a transaction the site never
 * accepted resolves here (nothing to void there). A derived line the site refuses (another result holds its units) is
 * dropped and the account repaired: pulled again from the start ({@link #takeRepairs}), then recalculated. A 1.x
 * result another PC's 1.x result already covers is dropped (M2).</li>
 * <li><b>Remote records</b> are journaled verbatim by {@link LedgerEngine#appendRemote}, then {@link #pullDone}
 * recalculates what they touched. Exact copies of lines already in the journal (our own pushes coming back, or the
 * same v1 file converted on two computers) are skipped by content hash; a copy of one of our derived lines acknowledges
 * it (B1: its push's answer may have been lost). Records of accounts this client can't write (not upgraded here,
 * read-only) are reported back as held: the sync client pulls them again later (blocker 2).</li>
 * <li><b>First sync of an account</b> ({@code reconciled}): nothing of it goes up before a complete pull. If the site
 * already has the account (another PC uploaded it), {@link #reconcile} drops what this PC's own 1.x upgrade wrote that
 * would contradict it: its account record (the site's freeze cutover stays) and 1.x results the site's history
 * already covers. The facts all go up; nothing is counted twice (M2).</li>
 * <li><b>A new folder</b> ({@link #newFolders}): the account's history is pulled again from the start, and nothing of it goes up
 * or is written before ({@link #PULL}).</li>
 * <li><b>A fill the site has otherwise</b> ({@link #overtaken}): this PC recorded units of an order without knowing what another
 * PC, or itself before a restore, had sent of it. The site's fills stand, and what this PC saw beyond them is one more fill.</li>
 * <li><b>The player's word</b> ({@link LatestEdits}): marks and choices of the site that are older than this PC's, or cut short,
 * don't replace them ({@link #keepLatestEdits}). What the site's format can't hold stays here until it can ({@link #siteSchema}).</li>
 * <li><b>Writer flag</b> goes to the engine ({@link LedgerEngine#setSyncWriter}).</li>
 * <li><b>Dropped derived lines</b> ({@link #dropDerived}): marked dead in the store, then their items are rebuilt. This PC asks for the
 * lease until the site has what they said ({@link #waitsForItsWriter}).</li>
 * </ul>
 */
@Slf4j
public final class LedgerSync implements SyncLedger
{
	static final String SECTION = JournalLedgerStore.SYNC_SECTION;
	/** Facts and choices cursor per month. */
	static final String PUSHED = "pushed";
	/** Derived lines cursor per month. */
	static final String PUSHED_DERIVED = "pushedD";
	/** Derived lines accepted (or pulled back) past their cursor. */
	static final String ACKED = "acked";
	static final String RETRY = "retry";
	/** Lines the site refused for good, and results of 1.x that ended before they went up: never sent (again) (status). */
	static final String REFUSED = "refused";
	/** After a resync: per month, derived lines before this offset reached the site once and are never dropped. */
	static final String KEEP = "keep";
	static final String KEEP_SET = "keepSet";
	/** After a resync: lines under {@link #KEEP} the site had refused (retry or refused then): not kept. */
	static final String KEEP_NOT = "keepNot";
	/** Repairs of the account: {@code n} done, {@code at} the last one, {@code next} the earliest next one. */
	static final String REPAIRS = "repairs";
	/** The site accepted (or sent) the account's acct record: its other lines may go. */
	static final String REGISTERED = "registered";
	/**
	 * The site was asked for the account's lease once. Until then it takes the account for one without a plugin and matches its trades
	 * itself at the next look at the site. An account nobody plays may have no results of 2.0 to send, and so no other reason to ask.
	 */
	static final String LEASED = "leased";
	/** The player removed the account on the site: only its acct record is sent, now and then, until the site takes that ({@link #removed}). */
	static final String REMOVED = "removedThere";
	/** The site had the account and doesn't know it any more: not even its acct record is sent ({@link #vanished}). */
	static final String VANISHED = "vanishedThere";
	/** Everything of the account is to go up again, and the site hasn't taken its acct record since ({@link #sendAgain}). */
	static final String SEND_AGAIN = "sendAgain";
	/** The first complete pull of the account was compared with this PC's own upgrade ({@link #reconcile}). */
	static final String RECONCILED = JournalLedgerStore.RECONCILED;
	/** This PC has orders from before 1.x gave them ids that aren't on the site yet: they wait while it is {@link #behind}. */
	static final String OLD_UNSENT = "oldUnsent";
	/** The site has orders from before 1.x gave them ids that came there later: they are looked for in all months ({@link OldOrders}). */
	static final String OLD_LATE = "oldLate";
	/**
	 * Another PC that is still sending its old orders sends them one push after the other: when none came for so long, and the site says
	 * that nobody wrote since, this one sends its own.
	 */
	static final long STILL_SENDING_MS = 30_000;
	/**
	 * This PC plays the account (logged in here, or an offer recorded here): only then may it hold the account's lease
	 * and push its results ({@link #playedHere}). Set once, never cleared.
	 */
	static final String PLAYED = "played";
	/** Per month, how far the journal was read for an offer recorded here (an account not played here yet). */
	static final String PLAYED_SCAN = "playedScan";
	/** {@link JournalLedgerStore#PULL}: covered by the profile's own pull from rev 0, by a held pull, or whole. */
	static final String PULL = JournalLedgerStore.PULL;
	private static final String BY_CURSOR = "cursor";
	private static final String HELD = "held";
	private static final String WHOLE = "whole";
	/** {@code {<trade id>: what this PC had seen of the order}} until the pull is complete ({@link #settleOvertaken}). */
	static final String OVERTAKEN = "overtaken";
	/**
	 * {@code {<trade id>: units}} of a folder made anew: the first fill of an order as it was sent, where the 1.x file has more of the
	 * order in one fill by now. The site has the rest apart, so its fills stand ({@link #known}).
	 */
	static final String FIRST_PARTS = "firstParts";
	/** The account gave a 1.x file back ({@link V2Runtime#unclaim}), and the site doesn't know all of that yet. */
	static final String GIVES_BACK = "givesBack";
	/**
	 * With {@link #GIVES_BACK}: the site had the account when the file went, so how its past counts there can come from the claim, and this
	 * PC says how it counts without. A PC that never heard from the site takes the site's way, as at any first sync.
	 */
	private static final String OWN_PAST = "ownPast";
	/** Lines that wait for a site that reads their format ({@link #needsProducts}). */
	static final String LATER = "later";
	/** The site's format when this folder's lines were last looked over for it ({@link #siteSchema}). */
	static final String SCHEMA = "schema";
	/** The journal was looked over for marks and choices an older line of the site had replaced ({@link #keepLatestEdits}). */
	static final String EDITS = "edits";
	/** What is still to do about pulled lines in the journal: {@link #KEEP_EDITS}, {@link #CHECK}, {@link #HELD_UNITS}. */
	static final String LOOK = "look";
	/** {@link #keepLatestEdits}. */
	private static final int KEEP_EDITS = 1;
	/** {@link #verify}: there were voids, or a refused result was dropped. */
	private static final int CHECK = 2;
	/** Whether a closing has units the player still has ({@link #openHeld}). */
	private static final int HELD_UNITS = 4;
	/** The whole history was looked over for orders that two PCs recorded ({@link #oneOfTwoCopies}). */
	static final String SAME = "same";
	/** The results were compared with what they are made from, once ({@link #verify}). */
	static final String VERIFIED = "verified";
	/** The format that knows recipes with several products. */
	static final int PRODUCTS_SCHEMA = 2;
	/**
	 * {@link #OUT}: the player keeps the account on this computer. {@link #BACK}: not any more, and what waits for it in other
	 * accounts ({@link #LINKED}) goes once all of it is on the site.
	 */
	static final String LEFT_OUT = "leftOut";
	private static final String OUT = "out";
	private static final String BACK = "back";
	/** Results and lots that use units of an account that is left out: the site doesn't have them. They count here meanwhile. */
	static final String LINKED = "linked";
	/** Counts of what reconcile and refusals dropped (status, support). */
	static final String MERGE = "merge";
	/** Retries of a rejected line: after 30 s, then doubling up to an hour. */
	static final long RETRY_FIRST_MS = 30_000;
	static final long RETRY_MAX_MS = 3_600_000;
	/** Lines on a trade the site has under another account: tried this often for as long as that is so. */
	static final long RETRY_ELSEWHERE_MS = 24 * 3_600_000L;
	/** Tries before a refused line is given up (about 4 hours of retries). */
	static final int GIVE_UP_AFTER = 10;
	/** An acct record is never given up, or nothing of the account would ever go up: tried again after this, and at every start. */
	static final long REGISTER_AGAIN_MS = 24 * 3_600_000L;
	/** How long the site's word holds that it has an account ({@link #isThere}). */
	private static final long THERE_MS = 60_000;
	/**
	 * In {@link Acct#retry}: the line waits for the account it is about, which isn't this journal's ({@link #waitsForItsAccount}). Without
	 * an end when that account is on this PC ({@link #askAgain}).
	 */
	private static final int WAITS = 2;
	/** Longest stretch of ledger-thread work per call: a live trade waits at most about this long. */
	static final long SLICE_NS = 40_000_000L;
	/** A repair (pull the account again) at most this often per account, then 4 times longer each time. */
	static final long REPAIR_FIRST_MS = 30_000;
	/**
	 * Repairs of one account before they stop (30 s, 2 min, 8 min, 32 min, about 2 h and 8.5 h apart): a refusal that
	 * comes back after that is the same rule mismatch every time, so its line is refused for good instead (status).
	 */
	static final int REPAIR_MAX = 6;
	/** A refusal this long after the last repair starts the count again. */
	static final long REPAIR_FORGET_MS = 7L * 24 * 3_600_000;

	private final V2Runtime runtime;
	/** Per account (sync thread): positions sent and not answered yet. */
	private final Map<String, Set<Long>> inflight = new HashMap<>();
	/** Per account (ledger thread): outbox state. */
	private final Map<String, Acct> accts = new HashMap<>();
	/** Per account (ledger thread): content hashes of journal lines, for skipping remote copies of what we have. */
	private final Map<String, Hashes> hashes = new HashMap<>();
	/** Those of the running ledger task, up to date ({@link #hashesNow}); null outside of one. */
	private Map<String, Hashes> current;
	private final Map<String, Boolean> writer = new ConcurrentHashMap<>();
	/** Accounts whose derived lines were refused: to be pulled again from the start (sync engine). */
	private final Set<String> repairs = ConcurrentHashMap.newKeySet();
	/** Accounts the site says belong to another osrs.cloud user. */
	private final Set<String> foreign = ConcurrentHashMap.newKeySet();
	/** Accounts the player keeps here, as the round has them. */
	private volatile Set<String> leftOut = Collections.emptySet();
	/** Per account that is left out, or comes back: the lots it gave to other accounts. Ledger thread. */
	private final Map<String, Given> given = new HashMap<>();
	/** Lines that wait for one of those ({@link #LINKED}). */
	private volatile int linkedWaiting;
	/** Lines of accounts nobody plays now that a round offers: about 20 minutes for the largest history there is. */
	static final int LANE = 2_000;
	private int lane = LANE;
	private boolean laneFull;
	/** The accounts it was full for. */
	private final Set<String> laneLeft = new HashSet<>();
	/** Ledger thread. */
	private final SharedTrades shared;
	/** Files in it, as they were read. Sync thread. */
	private final Map<String, String> comingRead = new HashMap<>();
	/** Files that wait for a login and weren't there in the last round. */
	private final Set<String> missing = new HashSet<>();
	/** Accounts with a trade that waits until another one with it is upgraded. */
	private final Set<String> waitsForAnother = ConcurrentHashMap.newKeySet();
	/** Accounts nobody plays whose facts were all offered this round: their results may go. Sync thread. */
	private final Set<String> factsOffered = ConcurrentHashMap.newKeySet();
	/** Accounts the player removed on the site ({@link #REMOVED}). */
	private final Set<String> removed = ConcurrentHashMap.newKeySet();
	/** Those of them that somebody deleted on the site by hand ({@link #VANISHED}): it would take their acct record as a new account's. */
	private final Set<String> vanished = ConcurrentHashMap.newKeySet();
	/** Accounts to put back in the outbox at the next round ({@link #SEND_AGAIN}). */
	private final Set<String> again = ConcurrentHashMap.newKeySet();
	/** Accounts with a new acct record that waits for the site to say it still has them, and when it said so ({@link #isThere}). */
	private final Set<String> unsure = ConcurrentHashMap.newKeySet();
	private final Map<String, Long> there = new ConcurrentHashMap<>();
	/** The site lost data in this session: an account it doesn't know goes up again. */
	private volatile boolean siteLostData;
	/** Accounts not reconciled yet (they wait for a complete pull). */
	private final Set<String> unreconciled = ConcurrentHashMap.newKeySet();
	/** Accounts this PC plays ({@link #playedHere}; only ever added). */
	private final Set<String> played = ConcurrentHashMap.newKeySet();
	/** Accounts whose repairs stopped ({@link #REPAIR_MAX}): refused results stay refused (status). */
	private final Set<String> repairsStopped = ConcurrentHashMap.newKeySet();
	/** The profile's pull runs from rev 0, and the accounts it has seen: a folder it creates for another one misses nothing. */
	private boolean pullsEverything;
	private final Set<String> seen = new HashSet<>();
	/** An account's pull became whole since {@link #pulledAll}. */
	private boolean becameWhole;
	/** Accounts that got fills of an order open here: the next one recorded goes after them. */
	private final Set<String> openOrders = ConcurrentHashMap.newKeySet();
	/** Accounts with {@link #OVERTAKEN} orders. */
	private final Set<String> overtaken = ConcurrentHashMap.newKeySet();
	/** Accounts whose journals got pulled lines since the last {@link #pullDone}. */
	private final Set<String> pulledInto = ConcurrentHashMap.newKeySet();
	/** Trades of 1.x files this pull brought for an account (the value) though another one here has them: see {@link #leaveMoved}. */
	private final Map<String, String> moved = new ConcurrentHashMap<>();
	/** Accounts that got a void since their results were last checked ({@link #verify}), and when each may be checked again. */
	private final Set<String> toVerify = ConcurrentHashMap.newKeySet();
	private final Map<String, Long> verifyAfter = new ConcurrentHashMap<>();
	/** Accounts whose orders were compared since they got lines, in this session ({@link #oneOfTwoCopies}). */
	private final Set<String> compared = ConcurrentHashMap.newKeySet();
	/** Items that got lines about a copy, by account: the trade that has its units follows. Ledger thread. */
	private final Map<String, Set<Integer>> aboutCopies = new HashMap<>();
	/** Accounts this PC plays, doesn't write now, and has orders of that count twice: work for a writer ({@link #needsWriter}). */
	private final Set<String> copiesWait = ConcurrentHashMap.newKeySet();
	/** The lines being journaled are those {@link #oneOfTwoCopies} writes. Ledger thread. */
	private boolean writingCopies;
	/** What the last hello said; 1 again once an answer contradicts it, until the next hello ({@link #oldSiteAnswered}). */
	private volatile int siteSchema = 1;
	/** The site can give a trade to another account of the user ({@code trade-moves}). One that can't would delete it for good. */
	private volatile boolean tradeMoves;
	/** When to ask for another hello because of that, 0: no need. */
	private volatile long askSchemaAt;
	/** How often that happened. A site that keeps answering so is left alone until the next start: the lines wait, they aren't given up. */
	private volatile int schemaDoubts;
	private static final int SCHEMA_DOUBTS_MAX = 8;
	private static final long ASK_SCHEMA_FIRST_MS = 30_000;
	private volatile long adopted;
	private volatile long skipped;
	private volatile long dropped;
	private volatile long rejected;
	private volatile long acknowledgedByPull;
	private volatile long settledVoids;
	private volatile long orphanVoids;

	public LedgerSync(V2Runtime runtime)
	{
		this.runtime = runtime;
		this.shared = new SharedTrades(runtime, renaming::contains);
		runtime.onLines(this::saw);
	}

	/** Outbox state of one account (ledger thread). */
	private static final class Acct
	{
		final AccountStore store;
		/** Facts and choices accepted this session past the facts cursors. */
		final Set<Long> answered = new HashSet<>();
		/** Derived lines accepted past the derived cursors (saved). */
		final Set<Long> acked = new HashSet<>();
		/** Rejected lines: when each may go again, how many times it went, and 1 for a derived one or {@link #WAITS} (positions saved). */
		final Map<Long, long[]> retry = new HashMap<>();
		final Set<Long> refused = new HashSet<>();
		final Set<Long> later = new HashSet<>();
		/** Trades the site has under another account of the player: it gives them back, or both were given the same 1.x file. */
		final Set<String> elsewhere = new HashSet<>();
		final Set<Long> linked = new HashSet<>();
		/** Lots made by results that don't go, as they are of another account's trades. */
		final Set<String> othersLots = new HashSet<>();
		/** The accounts that were left out or coming back when {@link #linked} was last looked over; null: not yet. */
		Set<String> linkedFor;
		final Set<Long> keepSet = new HashSet<>();
		final Set<Long> keepNot = new HashSet<>();
		/**
		 * Nothing of the folder is known to have gone up (a new one), and the site has these of its facts (hashes): they needn't.
		 * Null once they were passed over, or when the cursors know.
		 */
		LongSet onSite;
		/** With {@link #onSite}: the fills the site has with other numbers (made up of what 1.x had told it), which go up. */
		LongSet onSiteOtherwise;
		/** Position of the newest local account record, -1 when none, null when not looked for yet. */
		Long acctLine;
		/** Derived lines not accepted yet exist (null: not known yet this session). */
		Boolean derivedWaiting;
		/** Repairs (saved): how many, the last one, the earliest next one. */
		int repairCount;
		long lastRepair;
		long repairAfter;
		boolean dirty;

		Acct(AccountStore store)
		{
			this.store = store;
		}
	}

	/** The account's outbox state, read from account.json once per opened store. Ledger thread. */
	private Acct acct(String hash, AccountRuntime a)
	{
		Acct s = accts.get(hash);
		if (s != null && s.store == a.store)
		{
			return s;
		}
		s = new Acct(a.store);
		JsonObject section = a.store.state().section(SECTION);
		readPositions(section, ACKED, s.acked);
		readPositions(section, REFUSED, s.refused);
		readPositions(section, LATER, s.later);
		readPositions(section, LINKED, s.linked);
		readPositions(section, KEEP_SET, s.keepSet);
		readPositions(section, KEEP_NOT, s.keepNot);
		if (section.has(REPAIRS) && section.get(REPAIRS).isJsonObject())
		{
			JsonObject r = section.getAsJsonObject(REPAIRS);
			s.repairCount = r.has("n") ? r.get("n").getAsInt() : 0;
			s.lastRepair = r.has("at") ? r.get("at").getAsLong() : 0;
			s.repairAfter = r.has("next") ? r.get("next").getAsLong() : 0;
			if (s.repairCount >= REPAIR_MAX)
			{
				repairsStopped.add(hash);
			}
		}
		Set<Long> retry = new HashSet<>();
		readPositions(section, RETRY, retry);
		for (Long p : retry)
		{
			s.retry.put(p, new long[]{0, 0, 1}); // a new session tries them again at once (kind unknown: as if derived)
		}
		if (!section.has(PUSHED_DERIVED) && section.has(PUSHED) && section.get(PUSHED).isJsonObject())
		{
			// one cursor for both phases before: a lower bound of each
			section.add(PUSHED_DERIVED, section.getAsJsonObject(PUSHED).deepCopy());
		}
		if (!section.has(RECONCILED) && registered(section))
		{
			// synced before reconciling existed: its own lines are on the site already
			section.addProperty(RECONCILED, true);
		}
		if (!reconciled(section))
		{
			unreconciled.add(hash);
		}
		if (section.has(REMOVED))
		{
			removed.add(hash);
		}
		if (section.has(VANISHED))
		{
			vanished.add(hash);
		}
		if (section.has(SEND_AGAIN))
		{
			again.add(hash);
		}
		if (section.has(OVERTAKEN))
		{
			overtaken.add(hash);
		}
		if (!whole(section) && cursors(section, PUSHED).size() == 0)
		{
			s.onSite = new LongSet();
			s.onSiteOtherwise = new LongSet();
		}
		accts.put(hash, s);
		return s;
	}

	private static void readPositions(JsonObject section, String key, Set<Long> into)
	{
		if (section.has(key) && section.get(key).isJsonArray())
		{
			for (JsonElement e : section.getAsJsonArray(key))
			{
				into.add(e.getAsLong());
			}
		}
	}

	private static JsonArray positions(Collection<Long> ps)
	{
		JsonArray arr = new JsonArray();
		for (long p : new TreeSet<>(ps))
		{
			arr.add(p);
		}
		return arr;
	}

	/** Writes the account's outbox state when it changed. Ledger thread. */
	private void save(AccountRuntime a, Acct s) throws IOException
	{
		if (!s.dirty)
		{
			return;
		}
		JsonObject section = a.store.state().section(SECTION);
		section.add(ACKED, positions(s.acked));
		section.add(RETRY, positions(s.retry.keySet()));
		section.add(REFUSED, positions(s.refused));
		putOrRemove(section, LATER, s.later);
		putOrRemove(section, LINKED, s.linked);
		pruneKeep(section, s);
		putOrRemove(section, KEEP_SET, s.keepSet);
		putOrRemove(section, KEEP_NOT, s.keepNot);
		if (s.repairCount > 0)
		{
			JsonObject r = new JsonObject();
			r.addProperty("n", s.repairCount);
			r.addProperty("at", s.lastRepair);
			r.addProperty("next", s.repairAfter);
			section.add(REPAIRS, r);
		}
		else
		{
			section.remove(REPAIRS);
		}
		a.store.saveState();
		s.dirty = false;
	}

	private static void putOrRemove(JsonObject section, String key, Set<Long> ps)
	{
		if (ps.isEmpty())
		{
			section.remove(key);
		}
		else
		{
			section.add(key, positions(ps));
		}
	}

	/**
	 * Forgets what a resync kept once the derived cursor passed it again: {@link #dropDerived} reads from that cursor,
	 * so nothing under it needs protecting (the keep lists were never pruned before).
	 */
	private static void pruneKeep(JsonObject section, Acct s)
	{
		if (!section.has(KEEP) && s.keepSet.isEmpty() && s.keepNot.isEmpty())
		{
			return;
		}
		JsonObject derivedCursors = cursors(section, PUSHED_DERIVED);
		if (section.has(KEEP) && section.get(KEEP).isJsonObject())
		{
			JsonObject keep = section.getAsJsonObject(KEEP);
			for (String m : new ArrayList<>(keep.keySet()))
			{
				if (derivedCursors.has(m) && derivedCursors.get(m).getAsLong() >= keep.get(m).getAsLong())
				{
					keep.remove(m);
				}
			}
			if (keep.size() == 0)
			{
				section.remove(KEEP);
			}
		}
		java.util.function.Predicate<Long> passed = p -> JournalLines.offsetOf(p) < cursorOf(derivedCursors, JournalLines.monthOf(p));
		s.keepSet.removeIf(passed);
		s.keepNot.removeIf(passed);
	}

	private static JsonObject cursors(JsonObject section, String key)
	{
		if (!section.has(key) || !section.get(key).isJsonObject())
		{
			section.add(key, new JsonObject());
		}
		return section.getAsJsonObject(key);
	}

	private static long cursorOf(JsonObject cursors, YearMonth m)
	{
		String key = m.toString();
		return cursors.has(key) ? cursors.get(key).getAsLong() : 0;
	}

	// ------------------------------------------------------------------ slices

	/** Runs {@code step} on the ledger thread until it says it is done, one slice at a time. Sync thread. */
	private void sliced(Callable<Boolean> step)
	{
		while (true)
		{
			Boolean more = runtime.read(step).join();
			if (more == null || !more)
			{
				return;
			}
		}
	}

	private static long deadline()
	{
		return System.nanoTime() + SLICE_NS;
	}

	// ------------------------------------------------------------------ outbox

	/** The lots an account gave to others ({@code <choice>.in}, by the {@code .out} of its own journal). */
	private static final class Given
	{
		final AccountStore store;
		final Map<YearMonth, Long> upTo = new HashMap<>();
		final Set<String> lots = new HashSet<>();

		Given(AccountStore store)
		{
			this.store = store;
		}
	}

	private static final String GIVEN = ".out", GOT = ".in";

	@Override
	public void round(Set<String> out)
	{
		lane = LANE;
		laneFull = false;
		laneLeft.clear();
		waitsForAnother.clear();
		readComing();
		if (runtime.read(this::whenTheOtherIsGone).join())
		{
			runtime.engine().settleRemote().join();
		}
		runtime.read(() ->
		{
			if (shared.filesChanged())
			{
				askAgain();
			}
			return null;
		}).join();
		factsOffered.clear();
		leaveOut(out);
	}

	@Override
	public void leaveOut(Set<String> out)
	{
		boolean back = !out.containsAll(leftOut);
		leftOut = new TreeSet<>(out);
		Set<String> away = runtime.read(() ->
		{
			if (back)
			{
				askAgain();
			}
			Set<String> is = new TreeSet<>();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || a.store.isReadOnly())
				{
					continue;
				}
				JsonObject section = a.store.state().section(SECTION);
				String was = section.has(LEFT_OUT) ? section.get(LEFT_OUT).getAsString() : null;
				String now = out.contains(hash) ? OUT : was == null || (BACK.equals(was) && settled(hash, a, section)) ? null : BACK;
				if (now == null)
				{
					section.remove(LEFT_OUT);
				}
				else
				{
					is.add(hash);
					section.addProperty(LEFT_OUT, now);
				}
				boolean changed = !java.util.Objects.equals(was, now);
				if (OUT.equals(was) && changed)
				{
					// the player switched it on: what it shares with an account that is gone from here is tried once more
					sharedWith(section).stream().filter(b -> !shared.isHere(b))
						.forEach(b -> section.getAsJsonObject(SharedTrades.WITH).addProperty(b, SharedTrades.THEIRS));
				}
				if (OUT.equals(now) && section.has(PULL))
				{
					section.remove(PULL); // what the site gets from now on passes it by
					changed = true;
				}
				if (changed)
				{
					acct(hash, a).derivedWaiting = null;
					a.store.saveState();
				}
			}
			given.keySet().retainAll(is);
			return is;
		}).join();
		for (String hash : away)
		{
			sliced(() -> readGiven(hash));
		}
		runtime.read(() ->
		{
			int waiting = 0;
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || a.store.isReadOnly())
				{
					continue;
				}
				Acct s = acct(hash, a);
				if (!s.linked.isEmpty() && !away.equals(s.linkedFor))
				{
					release(hash, a, s, away.isEmpty() ? Collections.emptySet() : stillLinked(a, s.linked));
				}
				s.linkedFor = away;
				waiting += s.linked.size();
			}
			linkedWaiting = waiting;
			return null;
		}).join();
	}

	/** Everything these results are made of is there now, but for {@code still}: they go. Ledger thread. */
	private void release(String hash, AccountRuntime a, Acct s, Set<Long> still) throws IOException
	{
		if (still.containsAll(s.linked))
		{
			return;
		}
		Set<Long> dead = runtime.ledgerStore().dead(hash);
		s.linked.stream().filter(p -> !still.contains(p) && !dead.contains(p)).forEach(p -> s.retry.put(p, new long[]{0, 0, 1}));
		s.linked.retainAll(still);
		s.derivedWaiting = true;
		s.dirty = true;
		save(a, s);
	}

	/**
	 * Of lines that waited for accounts that weren't synced, those that still do: they use units one of these gave, or what another line
	 * that still waits made. Ledger thread.
	 */
	private Set<Long> stillLinked(AccountRuntime a, Set<Long> lines) throws IOException
	{
		Map<YearMonth, Set<Long>> in = new TreeMap<>();
		lines.forEach(p -> in.computeIfAbsent(JournalLines.monthOf(p), k -> new HashSet<>()).add(p));
		Map<Long, LedgerRecord> all = new HashMap<>();
		for (Map.Entry<YearMonth, Set<Long>> e : in.entrySet())
		{
			int[] left = {e.getValue().size()};
			a.store.scanMonthFrom(e.getKey(), JournalLines.offsetOf(Collections.min(e.getValue())), en ->
			{
				if (e.getValue().contains(en.getPosition()))
				{
					all.put(en.getPosition(), en.getRecord());
					if (--left[0] == 0)
					{
						throw AccountStore.StopScan.INSTANCE;
					}
				}
			});
		}
		Set<Long> still = new HashSet<>();
		Set<String> lots = new HashSet<>();
		boolean more = true;
		while (more)
		{
			more = false;
			for (Map.Entry<Long, LedgerRecord> e : all.entrySet())
			{
				LedgerRecord r = e.getValue();
				if (still.contains(e.getKey()) || !linked(r) && !uses(r, lots))
				{
					continue;
				}
				more = true;
				still.add(e.getKey());
				if (r instanceof MovementRecord)
				{
					lots.add(((MovementRecord) r).ref());
				}
				else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMakes() != null)
				{
					((TransactionRecord) r).getMakes().forEach(l -> lots.add(l.getRef()));
				}
			}
		}
		return still;
	}

	private static boolean uses(LedgerRecord r, Set<String> lots)
	{
		return r instanceof MovementRecord ? lots.contains(((MovementRecord) r).ref())
			: r instanceof TransactionRecord && ((TransactionRecord) r).getInputs().stream().anyMatch(l -> lots.contains(l.getRef()));
	}

	/** An account that was left out has everything on the site again. Ledger thread. */
	private boolean settled(String hash, AccountRuntime a, JsonObject section) throws IOException
	{
		if (!whole(section) || !reconciled(section) || !registered(section) || !Boolean.FALSE.equals(acct(hash, a).derivedWaiting))
		{
			return false;
		}
		JsonObject facts = cursors(section, PUSHED);
		for (YearMonth m : a.store.months())
		{
			if (cursorOf(facts, m) < a.store.monthEnd(m))
			{
				return false;
			}
		}
		return acct(hash, a).retry.values().stream().allMatch(r -> r[2] == WAITS); // (for another account)
	}

	/** One slice: true when there is more to read. Ledger thread. */
	private boolean readGiven(String hash) throws IOException
	{
		AccountRuntime a = runtime.accountRuntime(hash);
		if (a == null)
		{
			return false;
		}
		Given g = given.get(hash);
		if (g == null || g.store != a.store)
		{
			g = new Given(a.store);
			given.put(hash, g);
		}
		Given to = g;
		long deadline = deadline();
		boolean[] progressed = {false};
		for (YearMonth m : a.store.months())
		{
			long from = to.upTo.getOrDefault(m, 0L), end = a.store.monthEnd(m);
			long[] stoppedAt = {-1};
			if (end > from)
			{
				a.store.scanMonthFrom(m, from, en ->
				{
					if (progressed[0] && System.nanoTime() > deadline)
					{
						stoppedAt[0] = JournalLines.offsetOf(en.getPosition());
						throw AccountStore.StopScan.INSTANCE;
					}
					progressed[0] = true;
					if (engineLot(en.getRecord()) && ((MovementRecord) en.getRecord()).getId().endsWith(GIVEN))
					{
						String id = ((MovementRecord) en.getRecord()).getId();
						to.lots.add(id.substring(0, id.length() - GIVEN.length()) + GOT);
					}
				});
				to.upTo.put(m, stoppedAt[0] >= 0 ? stoppedAt[0] : end);
				if (stoppedAt[0] >= 0)
				{
					return true;
				}
			}
		}
		return false;
	}

	/** Whether the line uses units another account gave that the site doesn't have (yet). Ledger thread. */
	private boolean linked(LedgerRecord r)
	{
		if (given.isEmpty())
		{
			return false;
		}
		if (r instanceof MovementRecord)
		{
			return isGiven(((MovementRecord) r).getId());
		}
		return r instanceof TransactionRecord && ((TransactionRecord) r).getInputs().stream()
			.anyMatch(l -> l.getRef().startsWith("m:") && isGiven(l.getRef().substring(2)));
	}

	private boolean isGiven(String lot)
	{
		return lot.endsWith(GOT) && given.values().stream().anyMatch(g -> g.lots.contains(lot));
	}

	@Override
	public int linkedWaiting()
	{
		return linkedWaiting;
	}

	@Override
	public boolean laneFull()
	{
		return laneFull;
	}

	@Override
	public Set<String> sending()
	{
		return runtime.read(() ->
		{
			long now = runtime.options().now();
			boolean oneIsOff = given.keySet().stream().anyMatch(leftOut::contains);
			Set<String> out = new TreeSet<>();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || a.store.isReadOnly() || leftOut.contains(hash) || foreign.contains(hash)
					|| removed.contains(hash) || vanished.contains(hash))
				{
					continue;
				}
				Acct s = acct(hash, a);
				if (laneLeft.contains(hash) || waitsForAnother.contains(hash) || a.store.state().section(SECTION).has(LEFT_OUT) || !s.linked.isEmpty() && !oneIsOff
					|| s.retry.values().stream().anyMatch(r -> r[2] != WAITS && r[0] <= now))
				{
					out.add(hash);
				}
			}
			return out;
		}).join();
	}

	/** Where a scan over several slices stands. */
	private static final class Scan
	{
		/** The accounts played now: the others share {@link #LANE}. Null: no limit (nothing is offered). */
		Set<String> played;
		final boolean derivedPhase;
		final Set<String> only;
		List<String> accounts;
		int account;
		int month;
		/** Offset to resume the current month at (-1: from its cursor). */
		long resume = -1;
		/** Offset of the current month's first line not done (-1: none yet). */
		long blocked = -1;
		boolean full;
		/** The current account has lines of this phase not done. */
		boolean accountBlocked;
		/** The current account has results or lots to send: which are voided or have a newer version has to be known ({@link #scanMonths}). */
		boolean needsHashes;

		Scan(boolean derivedPhase, Set<String> only)
		{
			this.derivedPhase = derivedPhase;
			this.only = only;
		}

		void nextMonth()
		{
			month++;
			resume = -1;
			blocked = -1;
		}

		void nextAccount()
		{
			account++;
			accountBlocked = false;
			needsHashes = false;
			month = 0;
			resume = -1;
			blocked = -1;
		}
	}

	@Override
	public List<Outgoing> pending(int max, Set<String> derivedOf)
	{
		Map<String, Set<Long>> flying = flying();
		List<Outgoing> out = new ArrayList<>();
		Scan scan = new Scan(derivedOf != null, derivedOf);
		scan.played = runtime.read(runtime::playedAccounts).join();
		sliced(() -> !shared.read(this::linesOf, deadline()));
		sliced(() -> slice(scan, flying, max, out));
		synchronized (inflight)
		{
			for (Outgoing g : out)
			{
				inflight.computeIfAbsent(g.getAccount(), k -> new HashSet<>()).add(g.getToken());
			}
		}
		return out;
	}

	private Map<String, Set<Long>> flying()
	{
		Map<String, Set<Long>> flying = new HashMap<>();
		synchronized (inflight)
		{
			for (Map.Entry<String, Set<Long>> e : inflight.entrySet())
			{
				flying.put(e.getKey(), new HashSet<>(e.getValue()));
			}
		}
		return flying;
	}

	/** One slice of {@link #pending}: true when there is more to scan. Ledger thread. */
	private boolean slice(Scan scan, Map<String, Set<Long>> flying, int max, List<Outgoing> out) throws IOException
	{
		long deadline = deadline();
		long now = runtime.options().now();
		if (scan.accounts == null)
		{
			scan.accounts = new ArrayList<>();
			for (String hash : runtime.upgradedAccounts())
			{
				if (scan.only == null || scan.only.contains(hash))
				{
					scan.accounts.add(hash);
				}
			}
			if (scan.played != null)
			{
				scan.accounts.sort(java.util.Comparator.comparing(hash -> !scan.played.contains(hash)));
			}
		}
		while (scan.account < scan.accounts.size())
		{
			if (scan.full || (max > 0 && out.size() >= max))
			{
				return false;
			}
			if (System.nanoTime() > deadline)
			{
				return true;
			}
			String hash = scan.accounts.get(scan.account);
			AccountRuntime a = writable(hash);
			boolean inLane = scan.played != null && !scan.played.contains(hash);
			if (a == null || runtime.leftOut().contains(hash) || (inLane && scan.derivedPhase && !factsOffered.contains(hash)))
			{
				scan.nextAccount(); // (the site refuses a result before its fills)
				continue;
			}
			if (inLane && lane <= 0)
			{
				laneFull = true;
				laneLeft.add(hash);
				return false; // the accounts after it aren't played either
			}
			int before = out.size();
			int most = inLane ? Math.min(max, before + lane) : max;
			Acct s = acct(hash, a);
			Set<Long> fly = flying.getOrDefault(hash, Collections.emptySet());
			JsonObject section = a.store.state().section(SECTION);
			if (!whole(section))
			{
				// a new folder (also one that came in the middle of this scan): what the site has of it first
				scan.nextAccount();
				continue;
			}
			if (flag(section, GIVES_BACK) ? !tradeMoves : isGivenBackFirst(hash, a))
			{
				scan.nextAccount();
				continue;
			}
			if (scan.needsHashes && !hashesOf(hash, a, deadline).complete)
			{
				return true; // read on in the next slice
			}
			if (scan.month == 0 && scan.resume < 0)
			{
				// the start of this account: what goes before its lines
				if (!reconciled(section))
				{
					// its first complete pull decides what of this PC's upgrade goes up (reconcile), derived lines included
					// (N2: they may have been computed on this PC's own 1.x results)
					unreconciled.add(hash);
					scan.nextAccount();
					continue;
				}
				if (!runtime.isItsOwn(a))
				{
					scan.nextAccount(); // another account took the file over
					continue;
				}
				if (!registered(section))
				{
					if (scan.derivedPhase)
					{
						// its trades and fills go first. An account 1.x synced has made-up fills on the site under the same names: it
						// would take the results on those, and void every one of them once the real fills come
						s.derivedWaiting = true;
					}
					else
					{
						// the acct record registers the account: alone, until the site has it (another user's account
						// would refuse every line)
						registerFirst(hash, a, s, fly, now, most, out);
						lane -= inLane ? out.size() - before : 0;
					}
					scan.nextAccount();
					continue;
				}
				if (othersWrote && section.has(OLD_UNSENT))
				{
					scan.nextAccount(); // another PC can have sent the same orders: looked at after the pull (takesTheirIds)
					continue;
				}
				if (siteSchema >= PRODUCTS_SCHEMA && !s.later.isEmpty() && section.has(SCHEMA))
				{
					// put off before the first hello of this start said the format, in a folder that was looked over for it
					// long ago ({@link #sendForProducts}): they never went up, so they do now
					s.later.forEach(p -> s.retry.put(p, new long[]{0, 0, 1}));
					s.later.clear();
					s.dirty = true;
				}
				dueRetries(hash, a, s, scan.derivedPhase, fly, now, most, out);
			}
			boolean through = scanMonths(hash, a, s, scan, fly, most, out, deadline);
			if (inLane)
			{
				lane -= out.size() - before;
				if (scan.full && lane <= 0)
				{
					laneFull = true;
					laneLeft.add(hash);
				}
			}
			if (!through)
			{
				return true; // out of time in this account
			}
			if (inLane && !scan.derivedPhase && !scan.full)
			{
				factsOffered.add(hash);
			}
			if (scan.derivedPhase && !scan.full)
			{
				s.derivedWaiting = scan.accountBlocked || derivedRetries(s);
			}
			if (!scan.derivedPhase && !scan.full && !scan.accountBlocked)
			{
				s.onSite = s.onSiteOtherwise = null; // the cursors passed them
				if (flag(section, GIVES_BACK) && s.retry.values().stream().allMatch(r -> r[2] != 0))
				{
					section.remove(GIVES_BACK); // the site knows
					section.remove(OWN_PAST);
					s.dirty = true;
				}
				if (section.remove(OLD_UNSENT) != null)
				{
					s.dirty = true;
				}
			}
			save(a, s);
			scan.nextAccount();
		}
		return false;
	}

	private static boolean flag(JsonObject section, String key)
	{
		return section.has(key) && section.get(key).getAsBoolean();
	}

	/**
	 * The account took over a 1.x file that another one here gives back: the site has to hear that first. Not when it hears nothing of that
	 * one for now (it was removed or deleted there, is another user's, or stays on this computer): this one goes up then, and the file's
	 * trades follow ({@link #isElsewhere}). Ledger thread.
	 */
	private boolean isGivenBackFirst(String hash, AccountRuntime a) throws IOException
	{
		JsonObject claim = a.store.state().claim();
		if (claim == null)
		{
			return false;
		}
		for (String other : runtime.upgradedAccounts())
		{
			AccountRuntime o = other.equals(hash) || foreign.contains(other) || removed.contains(other) || vanished.contains(other)
				|| leftOut.contains(other) ? null : writable(other);
			if (o != null && flag(o.store.state().section(SECTION), GIVES_BACK) && GivenBack.has(o.store.state(), claim.get("file").getAsString()))
			{
				return true;
			}
		}
		return false;
	}

	/**
	 * Scans the account's months of the scan's phase from where it stands; false when the slice ran out of time (the
	 * scan resumes there). Ledger thread.
	 */
	private boolean scanMonths(String hash, AccountRuntime a, Acct s, Scan scan, Set<Long> fly, int max,
		List<Outgoing> out, long deadline) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		JsonObject cursors = cursors(section, scan.derivedPhase ? PUSHED_DERIVED : PUSHED);
		JsonObject derivedCursors = cursors(section, PUSHED_DERIVED);
		Set<Long> dead = runtime.ledgerStore().dead(hash);
		Set<Long> done = scan.derivedPhase ? s.acked : s.answered;
		Hashes h = scan.needsHashes ? hashes.get(hash) : null;
		List<Long> gone = new ArrayList<>();
		List<JournalEntry> ended = new ArrayList<>();
		List<YearMonth> months = a.store.months();
		for (; scan.month < months.size(); scan.nextMonth())
		{
			if (scan.month > 0 && System.nanoTime() > deadline)
			{
				return false; // (asking a month for its size takes a moment too, and there can be a hundred)
			}
			YearMonth m = months.get(scan.month);
			long cursor = cursorOf(cursors, m);
			long end = a.store.monthEnd(m);
			long from = scan.resume >= 0 ? scan.resume : cursor;
			if (end <= from)
			{
				scan.accountBlocked |= scan.blocked >= 0;
				moveCursor(s, cursors, m, cursor, scan.blocked >= 0 ? scan.blocked : end, done);
				continue;
			}
			long derivedCursor = cursorOf(derivedCursors, m);
			long[] stoppedAt = {-1};
			a.store.scanMonthFrom(m, from, en ->
			{
				long p = en.getPosition();
				long off = JournalLines.offsetOf(p);
				if (System.nanoTime() > deadline)
				{
					stoppedAt[0] = off;
					throw AccountStore.StopScan.INSTANCE;
				}
				LedgerRecord r = en.getRecord();
				if (en.isRemote() || dead.contains(p) || !syncable(r))
				{
					return;
				}
				boolean d = derived(r);
				if (d != scan.derivedPhase)
				{
					if (d && off >= derivedCursor && !s.acked.contains(p) && !s.refused.contains(p) && !s.later.contains(p)
						&& !s.linked.contains(p))
					{
						// derived lines wait for a writer (or to be dropped)
						s.derivedWaiting = true;
					}
					return;
				}
				if (done.contains(p) || s.retry.containsKey(p) || s.refused.contains(p) || s.later.contains(p) || s.linked.contains(p)
					|| (!d && s.onSite != null && s.onSite.contains(hash(r))))
				{
					return;
				}
				boolean result = r instanceof TransactionRecord && !fly.contains(p);
				if ((result || (engineLot(r) && !fly.contains(p))) && h == null)
				{
					scan.needsHashes = true;
					stoppedAt[0] = off;
					throw AccountStore.StopScan.INSTANCE;
				}
				End why = result && legacy(r) ? h.edits.ends((TransactionRecord) r) : End.NO;
				if (result && (why != End.NO || voidedHere(hash, h, (TransactionRecord) r)))
				{
					if (why == End.BY_CHOICE)
					{
						gone.add(p);
						return;
					}
					if (why == End.BY_TRADE && staysWhenEnded(r))
					{
						ended.add(en);
					}
					// made and voided before it went up, or ended with a trade: it would only be in the way of what came after it. The void goes, in case an
					// answer was lost and the site has it
					notSent(r, p, s, gone);
					return;
				}
				JournalEntry up = newest(en, h);
				if (up == null)
				{
					return;
				}
				if (linked(r))
				{
					s.linked.add(p);
					s.dirty = true;
					return;
				}
				if (!fly.contains(p) && waitsForItsAccount(hash, r))
				{
					s.retry.put(p, new long[]{Long.MAX_VALUE, 0, WAITS});
					s.dirty = true;
					return;
				}
				if (siteSchema < PRODUCTS_SCHEMA && needsProducts(r))
				{
					s.later.add(p);
					s.dirty = true;
					return;
				}
				SharedTrades.Whose whose = fly.contains(p) ? SharedTrades.Whose.ITS : whose(hash, a, s, r);
				if (whose == SharedTrades.Whose.OTHERS)
				{
					s.refused.add(p);
					s.dirty = true;
					return;
				}
				if (whose == SharedTrades.Whose.LATER)
				{
					s.retry.put(p, new long[]{Long.MAX_VALUE, 0, WAITS});
					s.dirty = true;
					return;
				}
				if (scan.blocked < 0)
				{
					scan.blocked = off;
				}
				if (whose == SharedTrades.Whose.WAITS)
				{
					waitsForAnother.add(hash);
					return;
				}
				if (result && saysTheRest(h, section, s, (TransactionRecord) r))
				{
					return; // (after the void, or the site finds its units taken)
				}
				if (fly.contains(p) || r instanceof AccountRecord && !isThere(hash))
				{
					return;
				}
				if (out.size() >= max)
				{
					scan.full = true;
					stoppedAt[0] = off;
					throw AccountStore.StopScan.INSTANCE;
				}
				out.add(outgoing(hash, up, p));
			});
			for (JournalEntry en : ended)
			{
				voidsIt(hash, a, en.getItems(), en.getRecord());
			}
			ended.clear();
			if (!gone.isEmpty())
			{
				runtime.ledgerStore().markDead(hash, gone);
				gone.clear();
			}
			if (stoppedAt[0] >= 0)
			{
				// everything before the stop is done, unless something was blocked
				moveCursor(s, cursors, m, cursor, scan.blocked >= 0 ? scan.blocked : stoppedAt[0], done);
				if (scan.full)
				{
					return true;
				}
				scan.resume = stoppedAt[0];
				return false;
			}
			scan.accountBlocked |= scan.blocked >= 0;
			moveCursor(s, cursors, m, cursor, scan.blocked >= 0 ? scan.blocked : end, done);
		}
		return true;
	}

	/** Whether this closing is what is left of one that ended ({@link MigrationBuild.Closings#next}), and the site doesn't know that yet. */
	private static boolean saysTheRest(Hashes h, JsonObject section, Acct s, TransactionRecord x)
	{
		int dot = x.getId().lastIndexOf('.');
		if (!legacy(x) || !closed(x) || dot < 0 || !x.getId().substring(dot + 1).matches("[0-9]{1,6}"))
		{
			return false;
		}
		JsonObject cursors = cursors(section, PUSHED_DERIVED);
		for (String id = x.getId().substring(0, dot); !id.equals(x.getId()); id = MigrationBuild.Closings.after(id))
		{
			long p = h.voidPos.get(voidHash(id));
			if (p != LongLongMap.MISSING && p >= 0 && JournalLines.offsetOf(p) >= cursorOf(cursors, JournalLines.monthOf(p)) && !s.acked.contains(p)
				&& !s.refused.contains(p))
			{
				return true;
			}
		}
		return false;
	}

	/** Moves a month's cursor forward and forgets the acknowledgements it passed. */
	private static void moveCursor(Acct s, JsonObject cursors, YearMonth m, long cursor, long to, Set<Long> done)
	{
		if (to <= cursor)
		{
			return;
		}
		cursors.addProperty(m.toString(), to);
		long monthStart = JournalLines.position(m, 0), passed = JournalLines.position(m, to);
		if (!done.isEmpty())
		{
			if (done.removeIf(p -> p >= monthStart && p < passed) && done == s.acked)
			{
				s.dirty = true;
			}
		}
		s.dirty = true;
	}

	private static boolean derivedRetries(Acct s)
	{
		for (long[] r : s.retry.values())
		{
			if (r[2] == 1 || r[2] == WAITS && r[0] < Long.MAX_VALUE)
			{
				return true;
			}
		}
		return false;
	}

	/** Rejected lines of this phase whose wait is over, read back from the journal. Ledger thread. */
	private void dueRetries(String hash, AccountRuntime a, Acct s, boolean derivedPhase, Set<Long> fly, long now, int max,
		List<Outgoing> out) throws IOException
	{
		if (s.retry.isEmpty())
		{
			return;
		}
		Hashes h = derivedPhase ? hashesOf(hash, a, Long.MAX_VALUE) : null;
		List<Long> gone = new ArrayList<>();
		List<Long> off = new ArrayList<>();
		List<Long> done = new ArrayList<>();
		List<Long> waits = new ArrayList<>();
		List<Long> away = new ArrayList<>();
		Map<YearMonth, Set<Long>> due = new TreeMap<>();
		for (Map.Entry<Long, long[]> e : s.retry.entrySet())
		{
			if (e.getValue()[0] <= now && !fly.contains(e.getKey()))
			{
				due.computeIfAbsent(JournalLines.monthOf(e.getKey()), k -> new HashSet<>()).add(e.getKey());
			}
		}
		for (Map.Entry<YearMonth, Set<Long>> e : due.entrySet())
		{
			Set<Long> want = e.getValue();
			long from = JournalLines.offsetOf(Collections.min(want));
			int[] left = {want.size()};
			a.store.scanMonthFrom(e.getKey(), from, en ->
			{
				if (want.contains(en.getPosition()))
				{
					if (derivedPhase && en.getRecord() instanceof TransactionRecord
						&& voidedHere(hash, h, (TransactionRecord) en.getRecord()))
					{
						notSent(en.getRecord(), en.getPosition(), s, gone); // the site refused it, and it was voided here since: only the void still matters
						off.add(en.getPosition());
					}
					else if (derivedPhase && newest(en, h) == null)
					{
						done.add(en.getPosition());
					}
					else if (derivedPhase && linked(en.getRecord()))
					{
						away.add(en.getPosition()); // the other account was switched off (again)
					}
					else if (derivedPhase == derived(en.getRecord()) && waitsForItsAccount(hash, en.getRecord()))
					{
						waits.add(en.getPosition());
					}
					else if (en.getRecord() instanceof AccountRecord && !isThere(hash))
					{
						return; // the next round
					}
					else if (derivedPhase == derived(en.getRecord()))
					{
						SharedTrades.Whose whose = whose(hash, a, s, en.getRecord());
						if (whose == SharedTrades.Whose.OTHERS)
						{
							s.refused.add(en.getPosition());
							off.add(en.getPosition());
						}
						else if (whose == SharedTrades.Whose.LATER)
						{
							waits.add(en.getPosition());
						}
						else if (whose == SharedTrades.Whose.WAITS)
						{
							waitsForAnother.add(hash); // (it stays due)
						}
						else if (out.size() < max)
						{
							out.add(outgoing(hash, derivedPhase ? newest(en, h) : en, en.getPosition()));
						}
					}
					if (--left[0] == 0)
					{
						throw AccountStore.StopScan.INSTANCE;
					}
				}
			});
		}
		if (!gone.isEmpty())
		{
			runtime.ledgerStore().markDead(hash, gone);
		}
		for (long p : off)
		{
			s.retry.remove(p);
			s.dirty = true;
		}
		for (long p : away)
		{
			s.retry.remove(p);
			s.linked.add(p);
			s.dirty = true;
		}
		for (long p : waits)
		{
			s.retry.put(p, new long[]{Long.MAX_VALUE, 0, WAITS});
			s.dirty = true;
		}
		for (long p : done)
		{
			s.retry.remove(p);
			s.acked.add(p);
			s.dirty = true;
		}
	}

	/**
	 * A recipe flip of 1.x, and what an upgrade closed: only that line says what was made of what, or what wasn't there any more, when a trade
	 * of it comes back (TradeEdits). Any other result is calculated again then.
	 */
	private static boolean staysWhenEnded(LedgerRecord r)
	{
		return legacy(r) && ((TransactionRecord) r).getType() != TxKind.FLIP;
	}

	/** A result that isn't sent, as it ended here: it dies, unless {@link #staysWhenEnded}. */
	private static void notSent(LedgerRecord r, long position, Acct s, List<Long> dies)
	{
		if (staysWhenEnded(r))
		{
			s.refused.add(position);
			s.dirty = true;
		}
		else
		{
			dies.add(position);
		}
	}

	/**
	 * Whether a result of this journal was voided. That of another account (made without sync, it is in the journal of the choice) is
	 * voided in that one's journal: sent after its void, it would count on the site. Ledger thread.
	 */
	private boolean voidedHere(String journal, Hashes h, TransactionRecord x) throws IOException
	{
		long id = voidHash(x.getId());
		AccountRuntime of = x.getAccount() == null || x.getAccount().equals(journal) ? null : runtime.accountRuntime(x.getAccount());
		return h.voidPos.get(id) != LongLongMap.MISSING || of != null && hashesNow(of.hash, of).voidPos.get(id) != LongLongMap.MISSING;
	}

	/**
	 * Whether a line of this journal is about another account that the player keeps on this computer, or that the site doesn't have now:
	 * it doesn't know it yet, it was removed there, or another user has it. The site judges a line by the account it names, so this one
	 * waits for that account, and the journal's own goes on. {@link #askAgain} ends it. Ledger thread.
	 */
	private boolean waitsForItsAccount(String journal, LedgerRecord r) throws IOException
	{
		String of = accountOf(r);
		if (of == null || of.equals(journal))
		{
			return false;
		}
		AccountRuntime a = runtime.accountRuntime(of);
		return leftOut.contains(of) || foreign.contains(of) || removed.contains(of) || a != null && !registered(a.store.state().section(SECTION));
	}

	/**
	 * The site takes the acct record of an account it doesn't have as a new account's. So a new one, after a rename or a rebuild, waits
	 * until the site says that it still has the account ({@link #confirmed}): one that was deleted there must not come back that way.
	 */
	private boolean isThere(String hash)
	{
		Long at = there.get(hash);
		if (at != null && Math.abs(runtime.options().now() - at) <= THERE_MS)
		{
			return true;
		}
		unsure.add(hash);
		return false;
	}

	@Override
	public Set<String> unconfirmed()
	{
		return new HashSet<>(unsure);
	}

	@Override
	public void confirmed(String account)
	{
		if (unsure.remove(account))
		{
			there.put(account, runtime.options().now());
		}
	}

	/** The account's newest acct record alone, unless it waits (in flight, retry not due). Ledger thread. */
	private void registerFirst(String hash, AccountRuntime a, Acct s, Set<Long> fly, long now, int max, List<Outgoing> out)
		throws IOException
	{
		if (vanished.contains(hash))
		{
			return;
		}
		if (s.acctLine == null || s.acctLine < 0 && runtime.engine().account(hash).join() != null) // it got one since
		{
			s.acctLine = findAcctLine(hash, a);
		}
		long p = s.acctLine;
		if (p < 0 || fly.contains(p) || out.size() >= max)
		{
			return;
		}
		if (s.refused.remove(p))
		{
			s.dirty = true; // an earlier version gave it up
		}
		long[] r = s.retry.get(p);
		if (r != null && r[0] > now)
		{
			return;
		}
		YearMonth m = JournalLines.monthOf(p);
		a.store.scanMonthFrom(m, JournalLines.offsetOf(p), en ->
		{
			if (en.getPosition() == p)
			{
				out.add(outgoing(hash, en));
			}
			throw AccountStore.StopScan.INSTANCE;
		});
	}

	/**
	 * The newest local acct record (it is journaled at the upgrade's cutover or later: the newest months first), -1
	 * when none. A remote one registers the account instead, unless it was removed there since, or everything is sent again: then it is as
	 * good as an own one to ask with. Ledger thread.
	 */
	private long findAcctLine(String hash, AccountRuntime a) throws IOException
	{
		Set<Long> dead = runtime.ledgerStore().dead(hash);
		List<YearMonth> months = new ArrayList<>(a.store.months());
		Collections.reverse(months);
		long[] found = {-1};
		boolean[] remote = {false};
		boolean gone = removed.contains(hash) || a.store.state().section(SECTION).has(SEND_AGAIN);
		for (YearMonth m : months)
		{
			a.store.scanMonthFrom(m, 0, en ->
			{
				if (en.getRecord() instanceof AccountRecord && !dead.contains(en.getPosition()))
				{
					if (en.isRemote() && !gone)
					{
						remote[0] = true;
					}
					else
					{
						found[0] = Math.max(found[0], en.getPosition());
					}
				}
			});
			if (found[0] >= 0 || remote[0])
			{
				break;
			}
		}
		if (remote[0])
		{
			setRegistered(a);
		}
		return found[0];
	}

	/** The site has this account, with the way its past counts: a rebuild in another mode is undone by the next pull. */
	static boolean siteHas(com.flippingutilities.v2.storage.AccountState state)
	{
		return registered(state.section(SECTION));
	}

	/** The site has the account, or had it until the player removed it there: it comes back the way it was. */
	static boolean hadIt(JsonObject section)
	{
		return registered(section) || section.has(REMOVED);
	}

	private static boolean registered(JsonObject section)
	{
		return section.has(REGISTERED) && section.get(REGISTERED).getAsBoolean();
	}

	/** The site has something of the account of this state. */
	static boolean isRegistered(com.flippingutilities.v2.storage.AccountState state)
	{
		return state.json().has(SECTION) && state.json().get(SECTION).isJsonObject() && registered(state.json().getAsJsonObject(SECTION));
	}

	/** {@link #playedHere}, as far as it was found out. */
	static boolean isPlayed(com.flippingutilities.v2.storage.AccountState state)
	{
		return state.json().has(SECTION) && state.json().get(SECTION).isJsonObject() && state.json().getAsJsonObject(SECTION).has(PLAYED);
	}

	private static boolean reconciled(JsonObject section)
	{
		return section.has(RECONCILED) && section.get(RECONCILED).getAsBoolean();
	}

	/** Everything the site has of the account up to the pull position is in this folder. */
	private static boolean whole(JsonObject section)
	{
		return section.has(PULL) && WHOLE.equals(section.get(PULL).getAsString());
	}

	/** Whether the folder of this state has everything the site has of its account, up to the pull position. */
	static boolean isWhole(com.flippingutilities.v2.storage.AccountState state)
	{
		return state.json().has(SECTION) && state.json().get(SECTION).isJsonObject() && whole(state.json().getAsJsonObject(SECTION));
	}

	private void setRegistered(AccountRuntime a) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		if (!registered(section))
		{
			section.addProperty(REGISTERED, true);
			section.remove(REMOVED);
			section.remove(VANISHED);
			section.remove(SEND_AGAIN);
			if (!section.has(RECONCILED))
			{
				section.addProperty(RECONCILED, false); // (a client that stops here isn't one from before there was a reconcile)
			}
			a.store.saveState();
			runtime.showInReview(a);
		}
		foreign.remove(a.hash);
		vanished.remove(a.hash);
		askAgain();
		if (removed.remove(a.hash))
		{
			log.info("sync v2: account {} is allowed on osrs.cloud again: everything that waited goes up", a.hash);
		}
	}

	/** The site has one more account, or one is switched on again: lines that waited for theirs go, or are put off again. Ledger thread. */
	private void askAgain()
	{
		for (Acct s : accts.values())
		{
			for (long[] r : s.retry.values())
			{
				if (r[2] == WAITS)
				{
					r[0] = 0;
					r[2] = 1;
					s.derivedWaiting = true;
				}
			}
		}
	}

	/** The player removed it on the site. What it has here stays, and nothing of it goes up but its acct record. Ledger thread. */
	private void setRemoved(String hash, AccountRuntime a) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		if (removed.add(hash) | !section.has(REMOVED))
		{
			log.warn("sync v2: account {} was removed on osrs.cloud; nothing of it is sent until it is allowed there again", hash);
			section.addProperty(REMOVED, true);
			section.addProperty(REGISTERED, false);
			acct(hash, a).acctLine = null;
			a.store.saveState();
		}
	}

	/**
	 * The site answered that it doesn't know an account it had. After it lost data everything goes up again. Otherwise somebody deleted the
	 * account there, and it stays away until the player asks for it ({@link #resend(String)}). Ledger thread.
	 */
	private void notThere(String hash, AccountRuntime a) throws IOException
	{
		if (siteLostData)
		{
			resend(hash, a, isPlayed(a.store.state())); // it wasn't open when the others were put back
			return;
		}
		if (vanished.add(hash))
		{
			log.warn("sync v2: account {} isn't on osrs.cloud any more; nothing of it is sent until the player asks for it", hash);
			a.store.state().section(SECTION).addProperty(VANISHED, true);
			a.store.saveState();
		}
		setRemoved(hash, a);
	}

	@Override
	public void notRegistered(String account)
	{
		unsure.remove(account);
		runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a != null && registered(a.store.state().section(SECTION)))
			{
				notThere(account, a);
			}
			return null;
		}).join();
	}

	@Override
	public Set<String> vanishedAccounts()
	{
		return new HashSet<>(vanished);
	}

	@Override
	public void removedThere(String account)
	{
		unsure.remove(account);
		runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a != null)
			{
				setRemoved(account, a);
			}
			return null;
		}).join();
	}

	@Override
	public Set<String> removedAccounts()
	{
		return new HashSet<>(removed);
	}

	private static Outgoing outgoing(String hash, JournalEntry en)
	{
		return outgoing(hash, en, en.getPosition());
	}

	/** @param token the position the answer is for: that of an older version of the same lot, or the line's own */
	private static Outgoing outgoing(String hash, JournalEntry en, long token)
	{
		return new Outgoing(hash, LatestEdits.dated(en.getRecord()), token, en.getArrivedAt(), en.getItems());
	}

	/** A lot the engine made (a recipe's, the leg of a transfer): written again under its id when it changes. */
	private static boolean engineLot(LedgerRecord r)
	{
		return r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE;
	}

	/**
	 * What goes up for a line: the line, but the newest version of a lot in place of an older one, null when that came from the site.
	 * The site keeps the version its writer sent last, whatever its time of edit. After a push whose answer was lost, the pull brings
	 * the newest only: an older one that then went up alone would replace it. The newest is the one the engine goes by ({@link
	 * com.flippingutilities.v2.ledger.LedgerEngine#newerLot}): the pull can also bring an older one than this PC calculated meanwhile.
	 */
	private static JournalEntry newest(JournalEntry en, Hashes h)
	{
		if (h == null || !engineLot(en.getRecord()))
		{
			return en;
		}
		JournalEntry n = h.lots.get(((MovementRecord) en.getRecord()).getId());
		return n == null || n.getPosition() == en.getPosition() ? en : n.isRemote() ? null : n;
	}

	/** A recipe that makes several items: a site of an older format cuts them out of the choice, and refuses its result. */
	static boolean needsProducts(LedgerRecord r)
	{
		return r instanceof DecisionRecord ? products(((DecisionRecord) r).getTree())
			: r instanceof MovementRecord ? ((MovementRecord) r).getOrigin() == Origin.ENGINE && PRODUCT_LOT.matcher(((MovementRecord) r).getId()).matches()
			: r instanceof TransactionRecord && products(((TransactionRecord) r).getTree());
	}

	/** Ids of the lots {@code co} makes ({@code RecipeCatalog}, {@code MigrationBuild}). */
	private static final java.util.regex.Pattern PRODUCT_LOT = java.util.regex.Pattern.compile(".*\\.co\\d+");

	private static boolean products(com.flippingutilities.v2.model.RecipeNode n)
	{
		if (n == null)
		{
			return false;
		}
		if (!n.getCoProducts().isEmpty())
		{
			return true;
		}
		for (com.flippingutilities.v2.model.RecipeNode c : n.getChildren())
		{
			if (products(c))
			{
				return true;
			}
		}
		return false;
	}

	/** An account this client may sync now (open, written by this client, not read-only), or null. Ledger thread. */
	private AccountRuntime writable(String hash) throws IOException
	{
		AccountRuntime a = runtime.accountRuntime(hash);
		if (a == null)
		{
			// played on another PC only, or a new install: its journal starts here
			a = runtime.openSynced(hash);
			if (a != null)
			{
				// nothing of this PC to compare with the site's history
				JsonObject section = a.store.state().section(SECTION);
				if (!section.has(RECONCILED) && !a.store.hasJournal())
				{
					section.addProperty(RECONCILED, true);
					if (pullsEverything && seen.add(hash))
					{
						section.addProperty(PULL, BY_CURSOR); // the first line of it that this pull met
					}
					a.store.saveState();
				}
			}
		}
		return a == null || !a.store.holdsLease() || a.store.isReadOnly() ? null : a;
	}

	static boolean syncable(LedgerRecord r)
	{
		return r instanceof TradeRecord || r instanceof FillRecord || r instanceof TransactionRecord || r instanceof VoidRecord
			|| r instanceof DecisionRecord || r instanceof PolicyRecord || r instanceof MovementRecord
			|| r instanceof AccountRecord || r instanceof SuggestionRecord;
	}

	/** What the engine derives (pushed only by a writer); legacy results are journal input. */
	static boolean derived(LedgerRecord r)
	{
		return (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() != Method.LEGACY)
			|| r instanceof VoidRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE);
	}

	static boolean legacy(LedgerRecord r)
	{
		return r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY;
	}

	@Override
	public void acknowledged(List<Outgoing> sent, List<SyncResult> results)
	{
		synchronized (inflight)
		{
			for (Outgoing g : sent)
			{
				Set<Long> f = inflight.get(g.getAccount());
				if (f != null)
				{
					f.remove(g.getToken());
				}
			}
		}
		// per account: items to recalculate (null: the whole account)
		Map<String, Set<Integer>> reload = new TreeMap<>();
		runtime.read(() -> inOneTask(() ->
		{
			long now = runtime.options().now();
			Map<String, AccountRuntime> touched = new LinkedHashMap<>();
			// (not those this very push registered)
			Set<String> had = new HashSet<>();
			Set<String> notThere = new TreeSet<>();
			for (Outgoing g : sent)
			{
				AccountRuntime a = had.contains(about(g)) ? null : writable(about(g));
				if (a != null && registered(a.store.state().section(SECTION)))
				{
					had.add(about(g));
				}
			}
			try
			{
				answers(sent, results, now, touched, reload, had, notThere);
			}
			finally
			{
				for (String hash : reload.keySet())
				{
					// in the same save as the lines that die: a client killed before the items are calculated again, or a folder that can't be
					// written just then, compares after its next pull
					JsonObject section = touched.get(hash).store.state().section(SECTION);
					section.addProperty(LOOK, look(section) | CHECK);
					acct(hash, touched.get(hash)).dirty = true;
				}
				for (Map.Entry<String, Set<Long>> e : dying.entrySet())
				{
					runtime.ledgerStore().noteDead(e.getKey(), e.getValue());
				}
				dying.clear();
				for (Map.Entry<String, AccountRuntime> e : touched.entrySet())
				{
					save(e.getValue(), acct(e.getKey(), e.getValue()));
				}
			}
			for (String hash : notThere)
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					notThere(hash, a);
				}
			}
			return null;
		})).join();
		Runnable hook = reload.isEmpty() ? null : beforeReloadForTest;
		if (hook != null)
		{
			hook.run();
		}
		for (Map.Entry<String, Set<Integer>> e : reload.entrySet())
		{
			reload(e.getKey(), e.getValue() == null ? Collections.emptySet() : e.getValue());
		}
		if (!reload.isEmpty())
		{
			// lines journaled by a refusal (a 1.x result kept for its numbers) are taken in like pulled ones
			runtime.engine().settleRemote().join();
		}
	}

	/**
	 * What the site said about each line it got. Ledger thread.
	 *
	 * @param had the accounts the site had before this push
	 * @param notThere gets those of them it says it doesn't have
	 */
	private void answers(List<Outgoing> sent, List<SyncResult> results, long now, Map<String, AccountRuntime> touched,
		Map<String, Set<Integer>> reload, Set<String> had, Set<String> notThere) throws IOException
	{
		for (int i = 0; i < sent.size(); i++)
		{
			Outgoing g = sent.get(i);
			SyncResult r = results.get(i);
			AccountRuntime a = writable(g.getAccount());
			if (a == null || !whole(a.store.state().section(SECTION)))
			{
				continue; // the lines were another folder's: these positions mean nothing in this one
			}
			Acct s = acct(g.getAccount(), a);
			touched.put(g.getAccount(), a);
			long p = g.getToken();
			if (r.isAccepted())
			{
				if (foreign.remove(about(g)))
				{
					// (its account record went up long ago: any line tells.) What was refused goes now, not in an hour: its results need it there
					log.info("sync v2: account {} is this osrs.cloud user's again", about(g));
					AccountRuntime of = writable(about(g));
					if (of != null)
					{
						acct(of.hash, of).retry.values().stream().filter(w -> w[2] == 0).forEach(w -> w[0] = Math.min(w[0], now));
					}
				}
				if (derived(g.getRecord()))
				{
					s.acked.add(p);
					s.dirty = true;
				}
				else
				{
					s.answered.add(p);
				}
				if (g.getRecord() instanceof TradeRecord && !((TradeRecord) g.getRecord()).isGivenBack())
				{
					shared.sent(g.getAccount(), ((TradeRecord) g.getRecord()).getId());
				}
				if (g.getRecord() instanceof AccountRecord)
				{
					there.remove(g.getAccount());
					setRegistered(a);
				}
				if (g.getRecord() instanceof TradeRecord)
				{
					s.elsewhere.remove(((TradeRecord) g.getRecord()).getId());
				}
				if (s.retry.remove(p) != null)
				{
					s.dirty = true;
				}
			}
			else if (SyncResult.LEASE_NOT_HELD.equals(r.code()) && derived(g.getRecord()) && ofAnother(g, a))
			{
				leaveToItsWriter(g, s, reload);
			}
			else if (!r.isLeaseProblem())
			{
				rejected++;
				if ("ACCOUNT_NOT_REGISTERED".equals(r.code()) && had.contains(about(g)))
				{
					notThere.add(about(g));
					// (it goes as soon as the site has the account again)
					long[] before = s.retry.get(p);
					s.retry.put(p, new long[]{now, before == null ? 0 : before[1], derived(g.getRecord()) ? 1 : 0});
					s.dirty = true;
					continue;
				}
				refusedLine(g.getAccount(), a, s, g, r, now, reload);
			}
		}
	}

	private boolean hasResult(String hash, int[] items, String id) throws IOException
	{
		boolean[] here = {false};
		for (int item : items == null ? new int[0] : items)
		{
			runtime.ledgerStore().loadItem(hash, item, l -> here[0] |= l.getRecord() instanceof TransactionRecord
				&& id.equals(((TransactionRecord) l.getRecord()).getId()));
		}
		return here[0];
	}

	enum End
	{
		/** It counts. */
		NO,
		/** Voided, or one of its trades is deleted or left out: the line may be needed when that is back ({@link #staysWhenEnded}). */
		BY_TRADE,
		/** A choice stands for it ({@link Edits#takesOver}): nothing needs it any more. */
		BY_CHOICE
	}

	/** Whether a 1.x result has ended here. Ledger thread. */
	private End ended(String hash, AccountRuntime a, TransactionRecord x) throws IOException
	{
		if (ownVoid(hash, a, x.getId()) >= 0)
		{
			return End.BY_TRADE;
		}
		return hashesNow(hash, a).edits.ends(x);
	}

	/**
	 * It ended with a trade, and this PC said so nowhere: from here on it has, or the result would count again on this PC alone once the
	 * trade is back. (The account's writer voids it by itself, but any PC sends its 1.x results.) Ledger thread.
	 */
	private void voidsIt(String hash, AccountRuntime a, int[] items, LedgerRecord x) throws IOException
	{
		if (ownVoid(hash, a, ((TransactionRecord) x).getId()) < 0)
		{
			long now = runtime.options().now();
			runtime.engine().appendImported(hash, Collections.singletonList(StoredRecord.of(now, items,
				VoidRecord.builder().transactionId(((TransactionRecord) x).getId()).at(now).reason("delete").build()))).join();
		}
	}

	/** The account the site judges a line by: the one it names, or that of its journal (a void names none). */
	private static String about(Outgoing g)
	{
		String of = accountOf(g.getRecord());
		return of == null ? g.getAccount() : of;
	}

	/** Lines that die with the answers being gone through: no read returns them any more, and they are saved with the rest. Ledger thread. */
	private final Map<String, Set<Long>> dying = new TreeMap<>();

	/**
	 * A refused line dies. The account's state is saved once for all of an answer: after a rebuild the site can refuse over a thousand
	 * voids, and a save for each kept the ledger thread busy for a minute.
	 */
	private void dies(String hash, long position) throws IOException
	{
		runtime.ledgerStore().dead(hash).add(position);
		dying.computeIfAbsent(hash, k -> new HashSet<>()).add(position);
	}

	/**
	 * Whether a line is another account's result that this PC doesn't write. Without sync, what follows from a trade or a choice is in
	 * the journal of the account it was made in, also when it is the result of one linked with it. Ledger thread.
	 */
	private boolean ofAnother(Outgoing g, AccountRuntime a) throws IOException
	{
		LedgerRecord r = g.getRecord();
		if (r instanceof VoidRecord)
		{
			return hashesNow(g.getAccount(), a).txPos.get(idHash(((VoidRecord) r).getTransactionId())) == LongLongMap.MISSING;
		}
		String owner = accountOf(r);
		return owner != null && !owner.equals(g.getAccount()) && !runtime.engine().writes(owner);
	}

	/**
	 * The site refused such a line because another PC writes that account, and would refuse it every round. It goes here too. Its items
	 * are calculated again: whoever writes the account writes what it said, this PC if it gets the lease ({@link
	 * LedgerEngine#waitForWriter}). Never a line the site has: that one it answers with "unchanged". Ledger thread.
	 */
	private void leaveToItsWriter(Outgoing g, Acct s, Map<String, Set<Integer>> reload) throws IOException
	{
		long p = g.getToken();
		dies(g.getAccount(), p);
		s.retry.remove(p);
		s.dirty = true;
		dropped++;
		hashes.remove(g.getAccount());
		waitsForItsWriter(g.getAccount(), g.getRecord(), g.getItems());
		reloadItems(reload, g.getAccount(), g.getItems());
	}

	/**
	 * A result goes from this journal: it is still work for its account's writer. The PC that writes the account now may have given the
	 * lease back before it pulls the trades of this one, and then leaves their results to it, so this PC asks for the lease until its
	 * account needs nothing any more ({@link SyncRoles#waitDone}: the site's results are what it calculates). Ledger thread.
	 */
	private void waitsForItsWriter(String journal, LedgerRecord r, int[] items)
	{
		String owner = r instanceof VoidRecord ? null : accountOf(r);
		runtime.engine().waitForWriter(owner != null ? owner : journal, items == null ? new int[0] : items).join();
	}

	private static void reloadWide(Map<String, Set<Integer>> reload, String hash)
	{
		reload.put(hash, null);
	}

	private static void reloadItems(Map<String, Set<Integer>> reload, String hash, int[] items)
	{
		if (reload.containsKey(hash) && reload.get(hash) == null)
		{
			return;
		}
		Set<Integer> s = reload.computeIfAbsent(hash, k -> new TreeSet<>());
		if (items == null || items.length == 0)
		{
			reload.put(hash, null);
			return;
		}
		for (int i : items)
		{
			s.add(i);
		}
	}

	/** What a refusal does to a line (see the class comment). Ledger thread. */
	private void refusedLine(String hash, AccountRuntime a, Acct s, Outgoing g, SyncResult r, long now,
		Map<String, Set<Integer>> reload) throws IOException
	{
		String code = r.code();
		LedgerRecord rec = g.getRecord();
		long p = g.getToken();
		if ("ACCOUNT_OWNED_BY_OTHER_USER".equals(code))
		{
			// another osrs.cloud user synced this account: nothing of it goes up from here (the acct record is tried
			// again hourly, in case it is released)
			if (foreign.add(about(g)))
			{
				log.warn("sync v2: account {} belongs to another osrs.cloud user; it isn't synced here", about(g));
			}
			s.retry.put(p, new long[]{now + RETRY_MAX_MS, 1, 0});
			s.dirty = true;
			return;
		}
		if (!about(g).equals(hash) && runtime.accountRuntime(about(g)) == null
			&& ("ACCOUNT_REMOVED".equals(code) || "ACCOUNT_NOT_REGISTERED".equals(code)))
		{
			// that account isn't on this PC, so nothing here hears when the site has it again: tried as seldom as a removed account's own
			// record, and at every start
			s.retry.put(p, new long[]{now + REGISTER_AGAIN_MS, 0, WAITS});
			s.dirty = true;
			return;
		}
		if ("ACCOUNT_REMOVED".equals(code))
		{
			AccountRuntime of = about(g).equals(hash) ? a : writable(about(g));
			if (of != null)
			{
				setRemoved(of.hash, of);
			}
			// (any other line goes as soon as the site takes the acct record)
			long[] before = s.retry.get(p);
			s.retry.put(p, rec instanceof AccountRecord ? new long[]{now + REGISTER_AGAIN_MS, 1, 0}
				: new long[]{now, before == null ? 0 : before[1], derived(rec) ? 1 : 0});
			s.dirty = true;
			return;
		}
		if (rec instanceof TradeRecord && ((TradeRecord) rec).isGivenBack() && isElsewhere(s, rec, r))
		{
			// another account has it already: that it left this one is no news
			s.answered.add(p);
			s.dirty |= s.retry.remove(p) != null;
			return;
		}
		if (isAnothers(hash, a, s, g, r))
		{
			// the site has the trade as that of another account here, with the same 1.x file: that stays so, unless that one gives the file
			// back (whenTheOtherIsGone)
			s.retry.remove(p);
			s.refused.add(p);
			s.dirty = true;
			return;
		}
		if (isElsewhere(s, rec, r))
		{
			// it goes up once the other account's trades are given back there. No repair, and never given up
			long[] tried = s.retry.get(p);
			long attempts = tried == null ? 0 : tried[1];
			s.retry.put(p, new long[]{now + Math.min(RETRY_ELSEWHERE_MS, RETRY_FIRST_MS << Math.min(attempts, 20)), attempts + 1, derived(rec) ? 1 : 0});
			s.dirty = true;
			return;
		}
		if (rec instanceof VoidRecord && "UNKNOWN_TRANSACTION".equals(code) && !txMayReachSite(hash, a, s,
			((VoidRecord) rec).getTransactionId()))
		{
			// the site never had the transaction: nothing to void there. Nor here, when the result itself is dead
			s.retry.remove(p);
			long of = hashesNow(hash, a).txPos.get(idHash(((VoidRecord) rec).getTransactionId()));
			if (of == LongLongMap.MISSING || runtime.ledgerStore().dead(hash).contains(of))
			{
				dies(hash, p);
			}
			else
			{
				s.acked.add(p);
			}
			s.dirty = true;
			settledVoids++;
			return;
		}
		if (!s.linked.isEmpty() && derived(rec) && r.getReason() != null
			&& (r.getReason().startsWith("UNKNOWN_REF m:") || r.getReason().startsWith("CRAFT_WITHOUT_PRODUCER")))
		{
			// made of one that waits for an account the player keeps here
			s.retry.remove(p);
			s.linked.add(p);
			s.dirty = true;
			return;
		}
		boolean ofProducts = needsProducts(rec)
			|| (!s.later.isEmpty() && r.getReason() != null && r.getReason().startsWith("UNKNOWN_REF m:"));
		if (ofProducts && siteSchema >= PRODUCTS_SCHEMA && "INVALID".equals(code))
		{
			oldSiteAnswered(a, r.getReason());
		}
		if (ofProducts && siteSchema < PRODUCTS_SCHEMA)
		{
			// a recipe with several products, or the sale of one of them: counted here, sent once the site reads their format
			s.retry.remove(p);
			s.later.add(p);
			s.dirty = true;
			return;
		}
		// (IMMUTABLE: the site has the result, so its void still has to go there)
		long voidedAt = rec instanceof TransactionRecord && derived(rec) && !SyncResult.IMMUTABLE.equals(code) ? ownVoid(hash, a, ((TransactionRecord) rec).getId()) : -1;
		if (voidedAt >= 0)
		{
			// made from a fill the site's version replaced since, and voided for it: the site doesn't have it and needn't. Sending
			// it again would end in a repair, a pull of the whole history
			if (staysWhenEnded(rec))
			{
				s.refused.add(p); // (and its void)
				s.acked.add(voidedAt);
			}
			else
			{
				dies(hash, p);
				dies(hash, voidedAt);
			}
			s.retry.remove(p);
			s.retry.remove(voidedAt);
			s.dirty = true;
			dropped++;
			return;
		}
		if (rec instanceof TransactionRecord && "INVALID".equals(code))
		{
			// the site's rules don't allow it, whatever else happens there: it counts here, and trying again changes nothing
			log.warn("sync v2: {} {} of {} refused ({}); it stays on this computer only", rec.kind(), r.getId(), hash, r.getReason());
			s.retry.remove(p);
			s.refused.add(p);
			s.dirty = true;
			return;
		}
		long[] prev = s.retry.get(p);
		long attempts = prev == null ? 0 : prev[1];
		// results in the way that this PC voided go with their voids, in the next round (the site takes a push's voids first, so
		// one that went up in the same push as its void is still there): no reason to pull the whole history
		boolean inTheWay = SyncResult.OVER_ALLOCATED.equals(code) && !allVoidedHere(hash, a, r.getConflicts());
		if (derived(rec) && (inTheWay || attempts >= 2))
		{
			if (s.repairCount > 0 && now - s.lastRepair >= REPAIR_FORGET_MS)
			{
				// quiet for long: a new problem, not the one that stopped the repairs
				s.repairCount = 0;
				s.repairAfter = 0;
				repairsStopped.remove(hash);
			}
			if (s.repairCount >= REPAIR_MAX)
			{
				// the repairs didn't help: the same rule refuses what this PC derives (a plugin/site mismatch). Pulling
				// the whole account again every few hours wouldn't either: refused for good, shown in the status
				if (repairsStopped.add(hash))
				{
					log.warn("sync v2: results of {} still refused after {} repairs ({}); repairs stopped", hash,
						s.repairCount, r.getReason());
				}
				s.retry.remove(p);
				s.refused.add(p);
				s.dirty = true;
				return;
			}
			if (now >= s.repairAfter)
			{
				// another result holds these units on the site: drop this one, pull the account again and recalculate
				log.info("sync v2: {} {} of {} refused ({}); repairing the account", rec.kind(), r.getId(), hash, r.getReason());
				dies(hash, p);
				s.retry.remove(p);
				s.dirty = true;
				s.repairAfter = now + REPAIR_FIRST_MS * (1L << (2 * Math.min(s.repairCount, 10)));
				s.lastRepair = now;
				s.repairCount++;
				repairs.add(hash);
				hashes.remove(hash);
				reloadWide(reload, hash);
				dropped++;
				mergeCount(a, "repairs", 1);
				return;
			}
		}
		End end = legacy(rec) && (SyncResult.IMMUTABLE.equals(code) || SyncResult.OVER_ALLOCATED.equals(code))
			? ended(hash, a, (TransactionRecord) rec) : End.NO;
		if (end != End.NO)
		{
			// it doesn't count here either, so a copy of its numbers would be all that does
			s.retry.remove(p);
			if (end == End.BY_TRADE && staysWhenEnded(rec))
			{
				voidsIt(hash, a, g.getItems(), rec);
				s.refused.add(p);
			}
			else
			{
				dies(hash, p);
			}
			s.dirty = true;
			return;
		}
		if (legacy(rec) && SyncResult.IMMUTABLE.equals(code))
		{
			// the site has this 1.x result already, from another PC's upgrade of the same file (its conversion time
			// differs): the site's copy counts, and it comes with the pull (N1)
			dies(hash, p);
			s.retry.remove(p);
			s.dirty = true;
			hashes.remove(hash);
			reloadItems(reload, hash, g.getItems());
			dropped++;
			mergeCount(a, "legacyAdopted", 1);
			return;
		}
		Map<String, List<long[]>> taken = new HashMap<>();
		if (legacy(rec) && SyncResult.OVER_ALLOCATED.equals(code) && !hasNumbers((TransactionRecord) rec))
		{
			claimedOnSite(hash, g.getItems(), (TransactionRecord) rec, taken);
		}
		// (a closing of old stock waits for the result that holds its units: it comes with this round's pull)
		if (legacy(rec) && SyncResult.OVER_ALLOCATED.equals(code)
			&& (hasNumbers((TransactionRecord) rec) || overlaps((TransactionRecord) rec, taken)))
		{
			// another result on the site holds these units (another PC's 1.x sale of the same stock, or a 2.0 result on
			// units that looked free): its numbers stay, on no lot, as 1.x does with a sale it can't match (N1). Never
			// dropped: that lost the sale's profit on every PC and on the site.
			// 1.x's closing of old stock has no numbers to keep: it closes what the other result left of its units
			TransactionRecord x = hasNumbers((TransactionRecord) rec) ? numbersOnly((TransactionRecord) rec, ".n")
				: withoutTaken((TransactionRecord) rec, taken, ".n");
			if (x != null && !hasResult(hash, g.getItems(), x.getId()))
			{
				// before the refused line dies: a client killed between them has both, and gets this answer again
				runtime.engine().appendImported(hash, Collections.singletonList(StoredRecord.of(g.getArrivedAt(), g.getItems(), x)))
					.join();
			}
			dies(hash, p);
			s.retry.remove(p);
			s.dirty = true;
			hashes.remove(hash);
			reloadItems(reload, hash, g.getItems());
			mergeCount(a, "legacyNumbersOnly", 1);
			return;
		}
		if (attempts + 1 >= GIVE_UP_AFTER && rec instanceof AccountRecord)
		{
			s.retry.put(p, new long[]{now + REGISTER_AGAIN_MS, attempts, 0});
			s.dirty = true;
			return;
		}
		if (attempts + 1 >= GIVE_UP_AFTER)
		{
			log.warn("sync v2: {} {} of {} refused {} times ({}); not sent again", rec.kind(), r.getId(), hash,
				attempts + 1, r.getReason());
			s.retry.remove(p);
			s.refused.add(p);
			s.dirty = true;
			return;
		}
		// sent again later (a void before its transaction is answered UNKNOWN_TRANSACTION once)
		long wait = Math.min(RETRY_MAX_MS, RETRY_FIRST_MS << Math.min(attempts, 20));
		s.retry.put(p, new long[]{now + wait, attempts + 1, derived(rec) ? 1 : 0});
		s.dirty = true;
	}

	/** The site has the trade this line is about, or one it uses, under another account of the player. */
	private static boolean isElsewhere(Acct s, LedgerRecord rec, SyncResult r)
	{
		if (rec instanceof TradeRecord && String.valueOf(r.getReason()).startsWith("accountId and game"))
		{
			s.elsewhere.add(((TradeRecord) rec).getId());
			return true;
		}
		if (rec instanceof FillRecord)
		{
			return s.elsewhere.contains(((FillRecord) rec).getTradeId());
		}
		if (!(rec instanceof TransactionRecord) || s.elsewhere.isEmpty() || "INVALID".equals(r.code()))
		{
			return false;
		}
		return uses((TransactionRecord) rec, s.elsewhere::contains);
	}

	private static boolean uses(TransactionRecord x, java.util.function.Predicate<String> trade)
	{
		for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			for (Leg l : legs)
			{
				if (Refs.isFill(l.getRef()) && trade.test(Refs.id(l.getRef())))
				{
					return true;
				}
			}
		}
		return false;
	}

	/** Whether the site refused a line because it has the trade it is, or is made of, as another account's. */
	private boolean isAnothers(String hash, AccountRuntime a, Acct s, Outgoing g, SyncResult r) throws IOException
	{
		LedgerRecord rec = g.getRecord();
		String code = String.valueOf(r.code());
		String trade = rec instanceof TradeRecord && code.equals("accountId") ? ((TradeRecord) rec).getId() // "... of a trade cannot change"
			: rec instanceof FillRecord && code.equals("FILL_TRADE_MISMATCH") ? ((FillRecord) rec).getTradeId() : null;
		if (trade != null)
		{
			if (!shared.isShared(hash, trade) && (!SharedTrades.shares(a) || shared.isGivenBack(trade)))
			{
				return false;
			}
			shared.refused(hash, trade);
			whose(hash, a, s, rec); // notes whose it is: that one can give it back
			return true;
		}
		if (!(rec instanceof TransactionRecord) || !REFUSED_LOT.contains(code))
		{
			return false;
		}
		// (what is made of a purchase that is still to go up, of another account maybe, is sent again)
		return whose(hash, a, s, rec) == SharedTrades.Whose.OTHERS;
	}

	/** Ledger thread. */
	private SharedTrades.Lines linesOf(AccountRuntime a)
	{
		Acct s = acct(a.hash, a);
		JsonObject section = a.store.state().section(SECTION), cursors = cursors(section, PUSHED), derived = cursors(section, PUSHED_DERIVED);
		boolean there = registered(section);
		return new SharedTrades.Lines()
		{
			@Override
			public boolean isRefused(long p)
			{
				return s.refused.contains(p);
			}

			@Override
			public boolean isSent(long p, TradeRecord t)
			{
				return s.answered.contains(p) || s.onSite != null && s.onSite.contains(hash(t)) || there && JournalLines.offsetOf(p) < cursorOf(cursors, JournalLines.monthOf(p))
					&& !s.retry.containsKey(p) && !s.refused.contains(p) && !s.later.contains(p);
			}

			@Override
			public boolean isResultSent(long p)
			{
				return s.acked.contains(p) || there && JournalLines.offsetOf(p) < cursorOf(derived, JournalLines.monthOf(p))
					&& !s.retry.containsKey(p) && !s.refused.contains(p) && !s.later.contains(p) && !s.linked.contains(p);
			}

			@Override
			public void refusedResult(TransactionRecord r)
			{
				if (SharedTrades.shares(a))
				{
					r.getMakes().forEach(l -> s.othersLots.add(l.getRef()));
				}
			}
		};
	}

	private static final Set<String> REFUSED_LOT = new HashSet<>(java.util.Arrays.asList("WRONG_ACCOUNT", "UNKNOWN_REF",
		"CRAFT_WITHOUT_PRODUCER", SyncResult.OVER_ALLOCATED));

	/**
	 * Whether a line goes as this account's, by the trade it is of, or those it is made of ({@link SharedTrades}). Notes the account whose
	 * they are instead. Ledger thread.
	 */
	private SharedTrades.Whose whose(String hash, AccountRuntime a, Acct s, LedgerRecord r)
	{
		boolean of = r instanceof TransactionRecord;
		if (!of && !(r instanceof TradeRecord) && !(r instanceof FillRecord) && !(r instanceof MovementRecord))
		{
			return SharedTrades.Whose.ITS;
		}
		if (r instanceof TradeRecord && ((TradeRecord) r).isGivenBack())
		{
			return SharedTrades.Whose.ITS; // it says that the trade isn't
		}
		JsonObject section = a.store.state().section(SECTION);
		Set<String> with = sharedWith(section);
		Map<String, String> note = new HashMap<>();
		String account = of && accountOf(r) != null ? accountOf(r) : hash;
		SharedTrades.Whose out = SharedTrades.Whose.ITS;
		if (r instanceof TradeRecord)
		{
			out = shared.whose(account, ((TradeRecord) r).getId(), with, note);
		}
		else if (r instanceof FillRecord)
		{
			out = shared.whose(account, ((FillRecord) r).getTradeId(), with, note);
		}
		else if (r instanceof MovementRecord)
		{
			out = s.othersLots.contains(((MovementRecord) r).ref()) ? SharedTrades.Whose.OTHERS : out;
		}
		else
		{
			TransactionRecord x = (TransactionRecord) r;
			if (legacy(x) && x.getInputs().isEmpty() && x.getOutputs().isEmpty())
			{
				SharedTrades.Whose files = shared.numbers(account);
				out = waitsForAnother.contains(hash) ? SharedTrades.Whose.WAITS
					: files != SharedTrades.Whose.ITS ? files : shared.whose(account, SharedTrades.numbersOf(x), with, note);
			}
			for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
			{
				for (Leg l : legs)
				{
					SharedTrades.Whose w = Refs.isFill(l.getRef()) ? shared.whose(account, Refs.id(l.getRef()), with, note)
						: s.othersLots.contains(l.getRef()) ? SharedTrades.Whose.OTHERS : SharedTrades.Whose.ITS;
					out = w == SharedTrades.Whose.OTHERS || out == SharedTrades.Whose.ITS ? w : out;
				}
			}
			if (out == SharedTrades.Whose.OTHERS && x.getMakes() != null)
			{
				x.getMakes().forEach(l -> s.othersLots.add(l.getRef()));
			}
		}
		if (!note.isEmpty())
		{
			JsonObject w = section.has(SharedTrades.WITH) ? section.getAsJsonObject(SharedTrades.WITH) : new JsonObject();
			note.forEach((b, is) ->
			{
				String was = w.has(b) ? w.get(b).getAsString() : null;
				// (one that was in doubt is settled between the rounds, as its lines have to go again then)
				if (!b.equals(hash) && !is.equals(was) && (was == null || is.equals(SharedTrades.DOUBT)
					|| is.equals(SharedTrades.THEIRS) && was.equals(SharedTrades.MINE)))
				{
					w.addProperty(b, is);
					section.add(SharedTrades.WITH, w);
					s.dirty = true;
					log.info("sync v2: {} and {} have the same trades: {}", hash, b, is.equals(SharedTrades.DOUBT) ? "nothing tells whose they are"
						: is.equals(SharedTrades.MINE) ? "they go as the first one's, the other one is off" : "they don't go as the first one's");
				}
			});
		}
		return out;
	}

	/** The accounts of this computer whose trades this one has too and doesn't send. */
	private static Set<String> sharedWith(JsonObject section)
	{
		if (!section.has(SharedTrades.WITH))
		{
			return Collections.emptySet();
		}
		Set<String> out = new TreeSet<>();
		section.getAsJsonObject(SharedTrades.WITH).entrySet().forEach(e ->
		{
			if (!e.getValue().getAsString().equals(SharedTrades.MINE))
			{
				out.add(e.getKey());
			}
		});
		return out;
	}

	/**
	 * An account with the same trades isn't here any more, and the site didn't have it; or the player switched it off, and nothing else told
	 * whose they are; or it gave them back; or the site has them as this one's: they go as this one's. Ledger thread, between rounds.
	 *
	 * @return whether an account is to be loaded again
	 */
	private boolean whenTheOtherIsGone() throws IOException
	{
		boolean loads = false;
		for (String hash : runtime.upgradedAccounts())
		{
			AccountRuntime a = runtime.accountRuntime(hash);
			if (a == null || !a.store.holdsLease() || a.store.isReadOnly())
			{
				continue;
			}
			JsonObject section = a.store.state().section(SECTION);
			boolean go = false, changed = false, again = whole(section) && section.remove(SharedTrades.AGAIN) != null;
			for (String b : section.has(SharedTrades.WITH) ? shared.freedBy(hash) : Collections.<String>emptySet())
			{
				go |= section.getAsJsonObject(SharedTrades.WITH).remove(b) != null; // (what they share still is noted again)
			}
			if (go)
			{
				// the ledger has a trade once: what this one holds of them was the other one's
				runtime.engine().reloadLater(hash, Collections.emptySet(), true).join();
				loads = true;
			}
			go |= again;
			for (String b : sharedWith(section))
			{
				JsonObject w = section.getAsJsonObject(SharedTrades.WITH);
				String is = w.get(b).getAsString(), now = is;
				AccountRuntime other = runtime.accountRuntime(b);
				if (!shared.isHere(b))
				{
					now = is.equals(SharedTrades.THERE) ? is : SharedTrades.MINE;
				}
				else if (is.equals(SharedTrades.DOUBT))
				{
					int clear = shared.clear(hash, b);
					now = clear > 0 ? SharedTrades.MINE : clear < 0 ? SharedTrades.THEIRS : is;
				}
				else if (is.equals(SharedTrades.TOLD))
				{
					now = SharedTrades.MINE;
				}
				else if (other != null)
				{
					JsonObject its = other.store.state().section(SECTION);
					now = registered(its) && !its.has(REMOVED) && !its.has(VANISHED) ? SharedTrades.THERE : SharedTrades.THEIRS;
				}
				w.addProperty(b, now);
				changed |= !now.equals(is);
				go |= now.equals(SharedTrades.MINE);
			}
			Acct s = acct(hash, a);
			if (!go)
			{
				if (changed)
				{
					s.dirty = true;
					save(a, s);
				}
				continue;
			}
			log.info("sync v2: the trades that {} shared with another account go up now", hash);
			fromTheStart(a, s, section);
			shared.again(hash);
			section.addProperty(OLD_UNSENT, true); // (they weren't among those that wait)
			s.dirty = true;
			save(a, s);
		}
		return shared.allFreed() && runtime.namesCountAgain() || loads;
	}

	@Override
	public Map<String, SyncV2Status.Shared> shares()
	{
		return runtime.read(() ->
		{
			Map<String, SyncV2Status.Shared> out = new TreeMap<>();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				JsonObject section = a == null ? new JsonObject() : a.store.state().section(SECTION);
				SyncV2Status.Shared why = shared.why(hash, sharedWith(section), section.has(SharedTrades.WITH));
				if (why != null)
				{
					out.put(hash, why);
				}
			}
			return out;
		}).join();
	}

	/** Reads the 1.x files that aren't upgraded: an account with a copy of one must not send its trades first. Sync thread. */
	private void readComing()
	{
		List<V2Runtime.Coming> coming = runtime.read(runtime::coming).join();
		Set<String> now = new HashSet<>(), unread = new HashSet<>();
		for (V2Runtime.Coming c : coming)
		{
			String stamp = runtime.stampOf(c.getFile()), key = stamp == null ? null : stamp + " " + c;
			// (looked for twice: 1.x can be saving it)
			if (key == null && c.getAccount() == null && !missing.add(c.getFile()))
			{
				continue; // gone
			}
			now.add(c.getFile());
			if (key != null)
			{
				missing.remove(c.getFile());
			}
			if (key == null || key.equals(comingRead.get(c.getFile())))
			{
				continue;
			}
			Set<String> names = new HashSet<>(), trades = new HashSet<>();
			try
			{
				boolean whole = true;
				try
				{
					runtime.tradesOf(c.getFile(), trades, names);
				}
				catch (IOException | RuntimeException e)
				{
					if (trades.isEmpty())
					{
						throw e;
					}
					whole = false; // (damaged, most likely: what could be read tells of an account with the same trades)
				}
				boolean all = whole;
				boolean named = c.getAccount() != null && runtime.names(c.getFile(), c.getAccount());
				runtime.read(() ->
				{
					shared.file(c, named, trades, names, all);
					return null;
				}).join();
				comingRead.put(c.getFile(), key);
			}
			catch (IOException | RuntimeException e)
			{
				unread.add(c.getFile());
				log.debug("{} can't be read now: looked at again in the next round", c.getFile(), e);
			}
		}
		comingRead.keySet().retainAll(now);
		missing.removeIf(f -> coming.stream().noneMatch(c -> c.getFile().equals(f)));
		runtime.read(() ->
		{
			shared.onlyFiles(now, unread);
			return null;
		}).join();
	}

	/**
	 * Trades of this account that osrs.cloud doesn't have, without those another account has there. Or -1: it has nothing of the account.
	 * Ledger thread.
	 */
	static int unsentTrades(AccountRuntime a) throws IOException
	{
		if (!isRegistered(a.store.state()))
		{
			return -1;
		}
		JsonObject section = a.store.state().section(SECTION);
		Set<Long> retry = new HashSet<>(), refused = new HashSet<>();
		readPositions(section, RETRY, retry);
		readPositions(section, REFUSED, refused);
		Map<YearMonth, Long> waits = new HashMap<>();
		retry.forEach(p -> waits.merge(JournalLines.monthOf(p), JournalLines.offsetOf(p), Math::min));
		JsonObject cursors = cursors(section, PUSHED);
		Set<String> out = new HashSet<>();
		for (YearMonth m : a.store.months())
		{
			long cursor = cursorOf(cursors, m);
			a.store.scanMonthFrom(m, Math.min(cursor, waits.getOrDefault(m, cursor)), en ->
			{
				if (en.getRecord() instanceof TradeRecord && !en.isRemote() && !refused.contains(en.getPosition())
					&& (JournalLines.offsetOf(en.getPosition()) >= cursor || retry.contains(en.getPosition())))
				{
					out.add(((TradeRecord) en.getRecord()).getId());
				}
			});
		}
		return out.size();
	}

	/**
	 * The hello said the site reads recipes with several products, and this answer is one of a site that doesn't: during a deploy a
	 * request can still reach the old one. What it cut or refused goes up again after the next hello. Ledger thread.
	 */
	private void oldSiteAnswered(AccountRuntime a, String what) throws IOException
	{
		if (siteSchema >= PRODUCTS_SCHEMA)
		{
			schemaDoubts++;
			log.info("sync v2: the site said it reads format {}, but answered like an older one ({}); asked again", siteSchema, what);
			siteSchema = 1;
			askSchemaAt = schemaDoubts >= SCHEMA_DOUBTS_MAX ? 0 : runtime.options().now() + (ASK_SCHEMA_FIRST_MS << (schemaDoubts - 1));
		}
		a.store.state().section(SECTION).remove(SCHEMA);
		a.store.saveState();
	}

	@Override
	public boolean schemaInDoubt()
	{
		if (askSchemaAt == 0 || runtime.options().now() < askSchemaAt)
		{
			return false;
		}
		askSchemaAt = 0;
		return true;
	}

	/** Whether a 1.x result says something without its lots: the closing of old stock doesn't (no proceeds, profit 0). */
	private static boolean hasNumbers(TransactionRecord x)
	{
		return x.getType() != com.flippingutilities.v2.model.TxKind.WRITEOFF;
	}

	/** Units of {@code x}'s lots that pulled results hold. Ledger thread. */
	private void claimedOnSite(String hash, int[] items, TransactionRecord x, Map<String, List<long[]>> taken) throws IOException
	{
		Set<String> refs = new HashSet<>();
		x.getInputs().forEach(l -> refs.add(l.getRef()));
		LiveTransactions<TransactionRecord> live = new LiveTransactions<>();
		for (String journal : runtime.engine().journalsOf(hash))
		{
			for (int item : items)
			{
				runtime.ledgerStore().loadItem(journal, item, e -> live.add(e.getRecord(), e.getRecord() instanceof TransactionRecord
					&& !((TransactionRecord) e.getRecord()).getId().equals(x.getId()) ? (TransactionRecord) e.getRecord() : null));
			}
		}
		live.all().forEach(o -> claim(o, taken));
		taken.keySet().retainAll(refs);
	}

	/** A closing of old stock on the units nobody else holds, null when there are none left. */
	static TransactionRecord withoutTaken(TransactionRecord x, Map<String, List<long[]>> taken, String suffix)
	{
		TransactionRecord.TransactionRecordBuilder b = x.toBuilder().clearInputs();
		long units = 0;
		for (Leg l : x.getInputs())
		{
			long at = l.getFrom();
			List<long[]> used = new ArrayList<>(taken.getOrDefault(l.getRef(), Collections.emptyList()));
			used.sort((p, q) -> Long.compare(p[0], q[0]));
			for (long[] u : used)
			{
				if (u[1] <= at || u[0] >= l.getTo())
				{
					continue;
				}
				if (u[0] > at)
				{
					b.input(Leg.of(l.getRef(), at, u[0]));
					units += u[0] - at;
				}
				at = Math.max(at, u[1]);
			}
			if (at < l.getTo())
			{
				b.input(Leg.of(l.getRef(), at, l.getTo()));
				units += l.getTo() - at;
			}
		}
		if (units == 0)
		{
			return null;
		}
		String id = x.getId() + suffix;
		// (its cost is told, not counted: a closing has profit 0)
		Long cost = x.getCost() == null ? null : com.flippingutilities.v2.model.Shares.share(x.getCost(), 0, units, x.inputQty());
		return b.id(id.length() <= 64 ? id : x.getId().substring(0, 64 - suffix.length()) + suffix).cost(cost).build();
	}

	/**
	 * Whether the transaction a void names may be (or come to be) on the site: a live line of this journal that was
	 * pulled, accepted, or is still waiting to go. Ledger thread.
	 */
	private boolean txMayReachSite(String hash, AccountRuntime a, Acct s, String txId) throws IOException
	{
		Hashes h = hashesNow(hash, a);
		long p = h.txPos.get(idHash(txId));
		if (p == LongLongMap.MISSING)
		{
			return false;
		}
		if (p < 0)
		{
			return true; // pulled: the site has it
		}
		return !runtime.ledgerStore().dead(hash).contains(p) && !s.refused.contains(p) && !s.later.contains(p)
			&& !s.linked.contains(p);
	}

	private boolean allVoidedHere(String hash, AccountRuntime a, List<String> txIds) throws IOException
	{
		for (String id : txIds)
		{
			if (ownVoid(hash, a, id) < 0)
			{
				return false;
			}
		}
		return !txIds.isEmpty();
	}

	/** Where this PC voided the transaction itself, or -1. Ledger thread. */
	private long ownVoid(String hash, AccountRuntime a, String txId) throws IOException
	{
		long p = hashesNow(hash, a).voidPos.get(voidHash(txId));
		return p == LongLongMap.MISSING ? -1 : p;
	}

	private static void mergeCount(AccountRuntime a, String key, long n) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		JsonObject m = section.has(MERGE) && section.get(MERGE).isJsonObject() ? section.getAsJsonObject(MERGE) : new JsonObject();
		m.addProperty(key, (m.has(key) ? m.get(key).getAsLong() : 0) + n);
		section.add(MERGE, m);
		a.store.saveState();
	}

	@Override
	public void unsent(List<Outgoing> sent)
	{
		synchronized (inflight)
		{
			for (Outgoing g : sent)
			{
				Set<Long> f = inflight.get(g.getAccount());
				if (f != null)
				{
					f.remove(g.getToken());
				}
			}
		}
	}

	/** Lines the server rejected, waiting to be sent again (status). */
	public int rejectedWaiting()
	{
		return runtime.read(() ->
		{
			int n = 0;
			for (Map.Entry<String, Acct> e : accts.entrySet())
			{
				// another user's account, or one removed there: its record is tried again, nothing else waits
				if (!foreign.contains(e.getKey()) && !removed.contains(e.getKey()))
				{
					n += (int) e.getValue().retry.values().stream().filter(r -> r[2] != WAITS).count();
				}
			}
			return n;
		}).join();
	}

	/** Lines the server refused for good (status: they never reach the site). */
	@Override
	public int refusedForGood()
	{
		return runtime.read(() ->
		{
			int n = 0;
			for (Acct s : accts.values())
			{
				n += s.refused.size();
			}
			return n;
		}).join();
	}

	@Override
	public void resendAll()
	{
		siteLostData = true;
		synchronized (inflight)
		{
			inflight.clear();
		}
		Set<String> own = new HashSet<>(runtime.read(runtime::upgradedAccounts).join());
		own.removeIf(hash -> !playedHere(hash));
		runtime.read(() ->
		{
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					resend(hash, a, own.contains(hash));
				}
			}
			return null;
		}).join();
	}

	@Override
	public void sendAgain(String account)
	{
		again.add(account);
		runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a != null)
			{
				a.store.state().section(SECTION).addProperty(SEND_AGAIN, true);
				a.store.saveState();
			}
			return null;
		}).whenComplete((x, e) ->
		{
			if (e != null)
			{
				log.warn("sync v2: couldn't save that {} is to be sent again", account, e);
			}
		});
	}

	@Override
	public Set<String> toSendAgain()
	{
		runtime.read(() ->
		{
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null)
				{
					acct(hash, a);
				}
			}
			return null;
		}).join();
		return new HashSet<>(again);
	}

	@Override
	public void resend(String account)
	{
		again.remove(account);
		runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a != null)
			{
				log.info("sync v2: everything of {} goes up again", account);
				resend(account, a, true);
			}
			return null;
		}).join();
	}

	/** Every line is looked at again, and goes unless there is a reason why not: the site says of what it has that it has it. Ledger thread. */
	private static void fromTheStart(AccountRuntime a, Acct s, JsonObject section)
	{
		// derived lines that reached the site once are never dropped as unsent: they go again when this PC writes
		JsonObject keep = cursors(section, KEEP);
		JsonObject derivedCursors = cursors(section, PUSHED_DERIVED);
		for (Map.Entry<String, JsonElement> e : derivedCursors.entrySet())
		{
			long was = keep.has(e.getKey()) ? keep.get(e.getKey()).getAsLong() : 0;
			keep.addProperty(e.getKey(), Math.max(was, e.getValue().getAsLong()));
		}
		s.keepSet.addAll(s.acked);
		// lines the cursor passed without the site taking them (waiting for a retry, or refused): not kept (m-new-3)
		s.keepNot.addAll(s.retry.keySet());
		s.keepNot.addAll(s.refused);
		s.keepNot.removeAll(s.keepSet);
		s.acked.clear();
		s.answered.clear();
		s.retry.clear();
		s.refused.clear();
		s.later.clear();
		s.linked.clear();
		s.othersLots.clear();
		s.acctLine = null;
		s.derivedWaiting = null;
		section.remove(PUSHED);
		section.remove(PUSHED_DERIVED);
	}

	/**
	 * Ledger thread; nothing of the account is on its way.
	 *
	 * @param ask with its acct record, whoever wrote that: the site gets the account back. One that was only pulled is another PC's to
	 *            send, or was deleted on purpose, unless the player asks for it
	 */
	private void resend(String hash, AccountRuntime a, boolean ask) throws IOException
	{
		Acct s = acct(hash, a);
		JsonObject section = a.store.state().section(SECTION);
		fromTheStart(a, s, section);
		shared.forget(hash);
		section.remove(REGISTERED);
		section.remove(LEASED);
		section.remove(REMOVED);
		section.remove(VANISHED);
		if (ask)
		{
			section.addProperty(SEND_AGAIN, true); // until the site takes the acct record
		}
		removed.remove(hash);
		vanished.remove(hash);
		foreign.remove(hash);
		s.dirty = true;
		save(a, s);
	}

	// ------------------------------------------------------------------ remote

	@Override
	public boolean canApply(String account)
	{
		return runtime.read(() -> writable(account) != null).join();
	}

	/** Test hook: runs on the sync thread between the look at pulled lines and their journaling. */
	volatile Runnable beforeJournalForTest;
	/** Test hook: the orders whose fills had made way are settled, and that is saved. Ledger thread. */
	volatile Runnable settledForTest;
	/** Test hook: runs after a refused result was dropped, before anything is calculated again. */
	volatile Runnable beforeReloadForTest;

	/**
	 * Journals an account's pulled lines, in one ledger task with the look whether it is open here. Since the lines were read it can
	 * have been deleted (then they aren't wanted: should it be here again later, its history is pulled from the start, {@link
	 * #newFolders}). Closed for any other reason (2.0 stops, its folder is being replaced), this throws: the pull stays where it is
	 * and gets the page again. Lines that are skipped here while the position moves on would never come again.
	 */
	private void journal(String hash, List<StoredRecord> lines)
	{
		runtime.read(() ->
		{
			AccountRuntime a = runtime.accountRuntime(hash);
			if (a == null)
			{
				if (runtime.isDeletedHere(hash))
				{
					return null;
				}
				throw new IllegalStateException("account " + hash + " was closed while lines of it arrived; they are pulled again");
			}
			Map<YearMonth, Long> before = ends(a, lines);
			try
			{
				runtime.engine().appendRemote(hash, lines).join();
			}
			catch (RuntimeException e)
			{
				if (!ends(a, lines).equals(before))
				{
					// some of the lines are on disk, and the engine doesn't have them: the next pull finds them there and skips them
					runtime.engine().open().join();
				}
				throw e;
			}
			return null;
		}).join();
	}

	/** How long the months are that these lines go to. */
	private static Map<YearMonth, Long> ends(AccountRuntime a, List<StoredRecord> lines) throws IOException
	{
		Map<YearMonth, Long> out = new TreeMap<>();
		for (StoredRecord s : lines)
		{
			YearMonth m = Months.of(s.getArrivedAt());
			if (!out.containsKey(m))
			{
				out.put(m, a.store.monthEnd(m));
			}
		}
		return out;
	}

	/**
	 * Reads an account's items again (none: all of them), if it is still open here: otherwise there is nothing in memory to renew, and
	 * the lines are read when it is opened.
	 */
	private void reload(String hash, Set<Integer> items)
	{
		runtime.read(() ->
		{
			if (runtime.accountRuntime(hash) != null)
			{
				runtime.engine().reloadLater(hash, items, items.isEmpty()).join();
			}
			return null;
		}).join();
	}

	/** The account's pulled lines can't be taken now: later, unless it was deleted here (then they aren't wanted). Ledger thread. */
	private void hold(String account, Set<String> held) throws IOException
	{
		if (!runtime.isDeletedHere(account))
		{
			held.add(account);
		}
	}

	@Override
	public Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only)
	{
		try
		{
			return apply(records, only);
		}
		catch (RuntimeException e)
		{
			// the look noted the page's lines as here, and not all of them are: the journals are read again for the next one
			try
			{
				runtime.read(() ->
				{
					hashes.clear();
					return null;
				}).join();
			}
			catch (RuntimeException closed)
			{
				e.addSuppressed(closed);
			}
			throw e;
		}
	}

	private Set<String> apply(List<SyncWire.Remote> records, Set<String> only)
	{
		Map<String, List<SyncWire.Remote>> byAccount = new LinkedHashMap<>();
		for (SyncWire.Remote r : records)
		{
			String account = accountOf(r.getRecord());
			if (account == null)
			{
				// voids name no account: find the transaction's journal below
				account = "";
			}
			if ((only != null && !only.contains(account) && !account.isEmpty()) || leftOut.contains(account))
			{
				continue;
			}
			byAccount.computeIfAbsent(account, k -> new ArrayList<>()).add(r);
		}
		List<SyncWire.Remote> voids = byAccount.remove("");
		// the content hashes of the journals involved, built in slices (a large journal takes seconds to read once)
		Set<String> involved = new TreeSet<>(byAccount.keySet());
		if (voids != null || records.stream().anyMatch(r -> isOf1x(r.getRecord())))
		{
			involved.addAll(runtime.read(runtime::upgradedAccounts).join());
		}
		for (String account : involved)
		{
			sliced(() ->
			{
				AccountRuntime a = runtime.accountRuntime(account) != null ? runtime.accountRuntime(account)
					: byAccount.containsKey(account) ? writable(account) : null;
				return a != null && !hashesOf(account, a, deadline()).complete;
			});
		}
		Set<String> held = new TreeSet<>();
		// per account: this PC's lines the site holds another version of (same id)
		Map<String, List<Long>> replaced = new TreeMap<>();
		Map<String, List<StoredRecord>> fresh = runtime.read(() -> inOneTask(() ->
		{
			if (runtime.isClosed())
			{
				// no account is open any more: a void in this page would look like one of a result this PC never had
				throw new IllegalStateException("2.0 stops; the page is pulled again");
			}
			Map<String, List<StoredRecord>> out = new LinkedHashMap<>();
			for (Map.Entry<String, List<SyncWire.Remote>> e : byAccount.entrySet())
			{
				AccountRuntime a = writable(e.getKey());
				if (a == null)
				{
					hold(e.getKey(), held);
					continue;
				}
				Acct s = acct(e.getKey(), a);
				Hashes known = hashesNow(e.getKey(), a);
				Set<Long> dead = runtime.ledgerStore().dead(e.getKey());
				List<Long> gone = replaced.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
				List<StoredRecord> lines = new ArrayList<>();
				Set<String> open = runtime.openOrders(a);
				boolean givesBack = flag(a.store.state().section(SECTION), GIVES_BACK);
				for (SyncWire.Remote pulled : e.getValue())
				{
					SyncWire.Remote r = givesBack ? pulled : takenSince(pulled, known.edits);
					if (givesBack && r.getRecord() instanceof TransactionRecord && ((TransactionRecord) r.getRecord()).getMethod() == Method.LEGACY
						&& uses((TransactionRecord) r.getRecord(), t -> known.givenBack.contains(idHash(t))))
					{
						continue; // 1.x's result on a trade that went from here: the site voids it once it hears of that
					}
					if (r.getRecord() instanceof TradeRecord && known.edits.gaveBack((TradeRecord) r.getRecord()))
					{
						continue; // as the site has it until it hears of that: whoever takes a trade's last line would have it here again
					}
					if (r.getRecord() instanceof AccountRecord)
					{
						if (othersWrote && !registered(a.store.state().section(SECTION)))
						{
							// another PC registered it, maybe this moment, and its orders can follow. (Two PCs that upgraded the same file have
							// the same record of it, so it isn't among the lines this PC didn't have)
							theirs(e.getKey(), false);
						}
						setRegistered(a);
					}
					if (!known(a, known, s, r.getRecord(), dead, gone))
					{
						lines.add(stored(r, known));
						if (isOf1x(r.getRecord()))
						{
							String trade = ((FillRecord) r.getRecord()).getTradeId();
							if (hashes.entrySet().stream().anyMatch(h -> !h.getKey().equals(e.getKey()) && h.getValue().items.knowsTrade(trade)))
							{
								moved.put(trade, e.getKey());
							}
						}
						if (r.getRecord() instanceof FillRecord ? open.contains(((FillRecord) r.getRecord()).getTradeId())
							: r.getRecord() instanceof TradeRecord && ((TradeRecord) r.getRecord()).copyOf() != null
							&& open.contains(((TradeRecord) r.getRecord()).getId()))
						{
							openOrders.add(e.getKey());
							runtime.openOrderChanges(a, r.getRecord() instanceof FillRecord ? ((FillRecord) r.getRecord()).getTradeId()
								: ((TradeRecord) r.getRecord()).getId());
						}
					}
				}
				out.put(e.getKey(), lines);
			}
			if (voids != null)
			{
				placeVoids(voids, only, out, held, replaced);
			}
			for (Map.Entry<String, List<Long>> e : replaced.entrySet())
			{
				AccountRuntime a = writable(e.getKey());
				if (a != null && !e.getValue().isEmpty())
				{
					// the site's version of these lines is journaled with this page
					runtime.ledgerStore().markDead(e.getKey(), e.getValue());
					mergeCount(a, "siteVersion", e.getValue().size());
					log.info("sync v2: {} lines of {} replaced by the site's version under the same id", e.getValue().size(),
						e.getKey());
				}
			}
			for (String hash : out.keySet())
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					Acct s = acct(hash, a);
					boolean notes = usedHere(hash, a, out.get(hash));
					// (on disk before the lines: a client killed in between looks at nothing new, one killed after them at all of them)
					JsonObject section = a.store.state().section(SECTION);
					int look = look(section) | (out.get(hash).isEmpty() ? 0 : KEEP_EDITS)
						| (out.get(hash).stream().anyMatch(x -> x.getRecord() instanceof VoidRecord) ? CHECK : 0)
						| (out.get(hash).stream().anyMatch(x -> Edits.isStillHeld(x.getRecord())
							|| notes && x.getRecord() instanceof TransactionRecord && ((TransactionRecord) x.getRecord()).getMethod() == Method.LEGACY
							&& closed((TransactionRecord) x.getRecord())) ? HELD_UNITS : 0);
					if (look != look(section))
					{
						section.addProperty(LOOK, look);
						s.dirty = true;
					}
					if (!section.has(OLD_LATE) && out.get(hash).stream().anyMatch(x -> x.getRecord() instanceof TradeRecord
						&& OldOrders.isOld((TradeRecord) x.getRecord()) && OldOrders.isLate(x.getArrivedAt())))
					{
						section.addProperty(OLD_LATE, true);
						s.dirty = true;
					}
					save(a, s);
				}
			}
			return out;
		})).join();
		for (Map.Entry<String, List<StoredRecord>> e : fresh.entrySet())
		{
			if (e.getValue().isEmpty())
			{
				continue;
			}
			for (StoredRecord s : e.getValue())
			{
				if (s.getRecord() instanceof TransactionRecord)
				{
					adopted++;
				}
			}
			Runnable hook = beforeJournalForTest;
			if (hook != null)
			{
				hook.run();
			}
			journal(e.getKey(), e.getValue());
			pulledInto.add(e.getKey());
			noteTheirs(e.getKey(), e.getValue());
			if (e.getValue().stream().anyMatch(s -> s.getRecord() instanceof VoidRecord))
			{
				heldClosed.remove(e.getKey());
				toVerify.add(e.getKey());
			}
		}
		if (fresh.values().stream().flatMap(List::stream).anyMatch(s -> s.getRecord() instanceof AccountRecord))
		{
			runtime.read(() ->
			{
				runtime.nameAccounts();
				return null;
			}).join();
		}
		return held;
	}

	/**
	 * A trade the account gave back, as the site has it: its own again. The site knew that it was given back, and it has one line a trade:
	 * another account had it since, gave it back too, and this one took it again where nobody could know of the first time. Marked later
	 * than that here, or the older mark would count.
	 */
	private static SyncWire.Remote takenSince(SyncWire.Remote r, LatestEdits edits)
	{
		TradeRecord t = r.getRecord() instanceof TradeRecord ? (TradeRecord) r.getRecord() : null;
		return t == null || t.isDeleted() || !edits.gaveBack(t) ? r
			: new SyncWire.Remote(t.taken(edits.markedAt(t.getId()) + 1), r.getArrivedAt(), r.getItems());
	}

	/**
	 * Before another PC's lines come in: what they say isn't there any more, and was used here, stays noted ({@link StillHeld#usedHere}). Its
	 * closing yields to that note ({@link #openHeld}), or the sale would have no purchase. Ledger thread.
	 *
	 * @return whether the player still has old stock here
	 */
	private boolean usedHere(String hash, AccountRuntime a, List<StoredRecord> pulled) throws IOException
	{
		List<LedgerRecord> now = runtime.engine().stillHeld(hash);
		if (now.isEmpty() || pulled.isEmpty())
		{
			return false;
		}
		long at = runtime.options().now();
		List<StoredRecord> lines = new ArrayList<>();
		for (DecisionRecord d : StillHeld.usedHere(now, StillHeld.records(pulled), a.store, runtime.ledgerStore().dead(hash), at))
		{
			lines.add(StoredRecord.of(at, new int[]{d.getItemId()}, d));
		}
		if (!lines.isEmpty())
		{
			log.info("sync v2: {}: {} pieces of old stock were used here while another PC closed them", hash, lines.size());
			runtime.engine().appendImported(hash, lines).join();
		}
		return !StillHeld.notes(now).isEmpty();
	}

	/**
	 * Whether the journal already holds this pulled record (skipped then). A copy of one of this PC's own derived lines
	 * acknowledges it: the site has it, whatever happened to the push's answer (B1). Ledger thread.
	 */
	private boolean known(AccountRuntime a, Hashes h, Acct s, LedgerRecord r, Set<Long> dead, List<Long> replaced) throws IOException
	{
		long hash = hash(r);
		if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == com.flippingutilities.v2.model.Method.LEGACY
			&& flag(a.store.state().section(SECTION), GIVES_BACK) && isVoidedHere(h, ((TransactionRecord) r).getId()))
		{
			// went with the file the account gave back, and the site hasn't heard so yet: it would count here again until the next start
			h.txPos.put(idHash(((TransactionRecord) r).getId()), -1);
			h.add(hash);
			skipped++;
			return true;
		}
		long mine = r instanceof FillRecord ? h.ownFills.get(hash) : LongLongMap.MISSING;
		if (mine != LongLongMap.MISSING && ((FillRecord) r).getQuality() == com.flippingutilities.v2.model.Quality.LEGACY)
		{
			// the site made this one up of what 1.x had told it of the order; this PC saw the order fill, and sends that
			skipped++;
			return true;
		}
		if (r instanceof FillRecord && sentFirst(a, (FillRecord) r))
		{
			overtake(a, s, h, (FillRecord) r, dead, replaced);
			return false;
		}
		if (mine != LongLongMap.MISSING)
		{
			h.ownFills.put(hash, LongLongMap.MISSING); // once
		}
		if (mine != LongLongMap.MISSING && (dead.contains(mine) || replaced.contains(mine) || !h.ownUnits.contains(units((FillRecord) r))))
		{
			overtake(a, s, h, (FillRecord) r, dead, replaced);
			return false;
		}
		if (h.add(hash))
		{
			long key = r instanceof TransactionRecord ? idHash(((TransactionRecord) r).getId())
				: r instanceof VoidRecord ? voidHash(((VoidRecord) r).getTransactionId()) : 0;
			if (key != 0)
			{
				LongLongMap byId = r instanceof TransactionRecord ? h.txPos : h.voidPos;
				long own = byId.get(key);
				if (own != LongLongMap.MISSING && own >= 0 && !dead.contains(own) && !isDecidedLater(a, r))
				{
					// this PC's line under the same id, with other content: the site's version stands. Either the site
					// stored this PC's push differently (its answer lost: acknowledged by identity, m-new-4), or another
					// PC's upgrade of the same 1.x file sent it first (N1). Never both counted.
					replaced.add(own);
					s.acked.remove(own);
					s.retry.remove(own);
					s.refused.remove(own);
					s.dirty = true;
				}
				byId.put(key, -1);
			}
			return false;
		}
		skipped++;
		JsonObject section = a.store.state().section(SECTION);
		if (r instanceof TradeRecord)
		{
			if (section.has(SharedTrades.WITH) && shared.told(a.hash, ((TradeRecord) r).getId(), section))
			{
				log.info("sync v2: the site has the trades of {} that another account here has too, from another PC: they are its",
					a.hash);
				s.dirty = true; // (on disk before the pull's cursor)
			}
			shared.sent(a.hash, ((TradeRecord) r).getId());
		}
		// (a fill the site has otherwise, one it made up for a 1.x trade: ours goes up and replaces it)
		if (s.onSite != null)
		{
			(!(r instanceof FillRecord) || h.ownUnits.contains(units((FillRecord) r)) ? s.onSite : s.onSiteOtherwise).add(hash);
		}
		long p = h.ownDerived.get(hash);
		if (p != LongLongMap.MISSING && JournalLines.offsetOf(p) >= cursorOf(cursors(a.store.state().section(SECTION), PUSHED_DERIVED),
		JournalLines.monthOf(p)) && s.acked.add(p))
		{
			s.retry.remove(p);
			s.dirty = true;
			acknowledgedByPull++;
		}
		return true;
	}

	/**
	 * A 1.x result of an account that took over a file: the site may have voided its version when the file was given back, and then this
	 * PC's is made again. {@link #reconcile} knows at the end of the pull.
	 */
	private static boolean isDecidedLater(AccountRuntime a, LedgerRecord r)
	{
		return r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY && a.store.state().claim() != null
			&& !flag(a.store.state().section(SECTION), RECONCILED);
	}

	private static boolean isVoidedHere(Hashes h, String txId)
	{
		long p = h.voidPos.get(voidHash(txId));
		return p != LongLongMap.MISSING && p >= 0;
	}

	/** Whether it is the first fill of an order as this PC had sent it, before its folder was made anew ({@link #FIRST_PARTS}). */
	private static boolean sentFirst(AccountRuntime a, FillRecord f)
	{
		JsonObject section = a.store.state().section(SECTION);
		if (f.getSeq() != 0 || !section.has(FIRST_PARTS)
			|| (section.has(OVERTAKEN) && section.getAsJsonObject(OVERTAKEN).has(f.getTradeId()))) // it came already
		{
			return false;
		}
		JsonElement units = section.getAsJsonObject(FIRST_PARTS).get(f.getTradeId());
		return units != null && units.getAsLong() == f.getQty();
	}

	/** A fill and what it says: another under its number, with other units or times, gives another value. */
	private static long units(FillRecord f)
	{
		return fnv(f.getTradeId() + "|" + f.getSeq() + "|" + f.getQty() + "|" + f.getSpent() + "|" + f.getAtMin() + "|" + f.getAtMax());
	}

	/**
	 * The site has another fill under the number of one recorded here and not sent: units of the same order, seen by another PC,
	 * or by this one before a restore. The site's fills stand. This PC's from there on are dropped, and what they add up to is
	 * kept until every fill of the order is here ({@link #settleOvertaken}). One the site took all the same is the site's by now: the
	 * other PC's fill arrived there between this PC's pull and its push, which was refused that number only. Ledger thread.
	 */
	private void overtake(AccountRuntime a, Acct s, Hashes h, FillRecord site, Set<Long> dead, List<Long> replaced) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		JsonObject orders = cursors(section, OVERTAKEN);
		long[] units = {0, 0, Long.MAX_VALUE, 0, 0};
		com.flippingutilities.v2.model.Quality[] quality = {com.flippingutilities.v2.model.Quality.LIVE};
		Set<Integer> seqs = new HashSet<>();
		JsonObject sent = cursors(section, PUSHED);
		TwoUnderOneId own = new TwoUnderOneId();
		Set<Long> gone = new HashSet<>(replaced);
		int before = replaced.size();
		a.store.loadItem(site.getItemId(), e ->
		{
			if (!dead.contains(e.getPosition()) && site.getTradeId().equals(e.getRecord() instanceof FillRecord ? ((FillRecord) e.getRecord()).getTradeId()
				: e.getRecord() instanceof TradeRecord ? ((TradeRecord) e.getRecord()).getId() : null))
			{
				own.line(e);
			}
			if (dead.contains(e.getPosition()) || gone.contains(e.getPosition()) || !(e.getRecord() instanceof FillRecord) || !((FillRecord) e.getRecord()).getTradeId().equals(site.getTradeId())
				|| !seqs.add(((FillRecord) e.getRecord()).getSeq()))
			{
				return;
			}
			FillRecord f = (FillRecord) e.getRecord();
			units[0] += f.getQty();
			units[1] += f.getSpent();
			long p = e.getPosition();
			boolean there = e.isRemote() || isSent(s, sent, p);
			if (f.getSeq() == site.getSeq() || f.getSeq() > site.getSeq() && !there)
			{
				replaced.add(e.getPosition());
				s.retry.remove(e.getPosition());
				s.refused.remove(e.getPosition());
				units[2] = Math.min(units[2], f.getAtMin());
				units[3] = Math.max(units[3], f.getAtMax());
				units[4] = Math.max(units[4], e.getArrivedAt());
				quality[0] = f.getQuality().ordinal() > quality[0].ordinal() ? f.getQuality() : quality[0];
			}
		});
		JsonObject o = orders.getAsJsonObject(site.getTradeId());
		if (o != null && replaced.size() == before)
		{
			return; // they are dropped already
		}
		s.dirty = true;
		if (o != null)
		{
			// (the order went on here while the site's fills came: after those that were here by then)
			if (units[0] > o.get("q").getAsLong())
			{
				o.addProperty("q", units[0]);
				o.addProperty("sp", units[1]);
				o.addProperty("a1", Math.max(units[3], o.get("a1").getAsLong()));
				o.addProperty("at", Math.max(units[4], o.get("at").getAsLong()));
			}
			return;
		}
		o = new JsonObject();
		o.addProperty("it", site.getItemId());
		o.addProperty("b", site.isBuy());
		o.addProperty("q", units[0]);
		o.addProperty("sp", units[1]);
		o.addProperty("a0", units[2]);
		o.addProperty("a1", units[3]);
		o.addProperty("at", units[4]);
		o.addProperty("ql", quality[0].wire());
		if (whole(section))
		{
			own.save(o);
		} // else a backup was restored: the site has what this PC saw since, and its own lines go from one sight to a much later one
		orders.add(site.getTradeId(), o);
		overtaken.add(a.hash);
		log.info("sync v2: {}: the site has other fills of trade {}: they stand", a.hash, site.getTradeId());
	}

	/**
	 * The same for a fill of another client of this PC that comes after the site's one with its number ({@link LateUnits}).
	 *
	 * @param seen the order's lines as that client had them, with those that come now
	 * @return the order's entry; its lines aren't kept when they don't add up to what the client had seen
	 */
	static JsonObject overtaken(com.flippingutilities.v2.storage.AccountState state, FillRecord fill, List<JournalEntry> seen)
	{
		TwoUnderOneId own = new TwoUnderOneId();
		long[] units = {0, 0, 0, 0};
		long says = 0, cost = 0;
		Set<Integer> seqs = new HashSet<>();
		for (JournalEntry e : seen)
		{
			own.line(e);
			units[3] = Math.max(units[3], e.getArrivedAt());
			if (e.getRecord() instanceof TradeRecord)
			{
				says = ((TradeRecord) e.getRecord()).getFilledQty();
				cost = ((TradeRecord) e.getRecord()).getSpent();
			}
			else if (seqs.add(((FillRecord) e.getRecord()).getSeq()))
			{
				FillRecord f = (FillRecord) e.getRecord();
				units[0] += f.getQty();
				units[1] += f.getSpent();
				units[2] = Math.max(units[2], f.getAtMax());
			}
		}
		boolean adds = says == units[0];
		if (says > 0 && says < units[0])
		{
			units[0] = says; // (some of them were counted from fills that aren't here any more)
			units[1] = cost;
		}
		JsonObject o = new JsonObject();
		o.addProperty("it", fill.getItemId());
		o.addProperty("b", fill.isBuy());
		o.addProperty("q", units[0]);
		o.addProperty("sp", units[1]);
		o.addProperty("a0", fill.getAtMin());
		o.addProperty("a1", units[2]);
		o.addProperty("at", units[3]);
		o.addProperty("ql", fill.getQuality().wire());
		JsonObject section = state.section(SECTION);
		if (whole(section) && adds)
		{
			own.save(o);
		}
		cursors(section, OVERTAKEN).add(fill.getTradeId(), o);
		log.info("sync v2: the site has other fills of trade {} than another client of this PC: they stand", fill.getTradeId());
		return o;
	}

	/** Fills of this order made way for the site's, and not all of those are here yet. */
	static boolean fillsComing(com.flippingutilities.v2.storage.AccountState state, String trade)
	{
		JsonObject section = state.section(SECTION);
		return section.has(OVERTAKEN) && section.getAsJsonObject(OVERTAKEN).has(trade);
	}

	@Override
	public void pulling(boolean on)
	{
		runtime.pulling(on);
	}

	/** Whether the site has this line of a journal. */
	private static boolean isSent(Acct s, JsonObject sent, long p)
	{
		return s.answered.contains(p) || JournalLines.offsetOf(p) < cursorOf(sent, JournalLines.monthOf(p)) && !s.retry.containsKey(p)
			&& !s.refused.contains(p);
	}

	/**
	 * What this PC saw under the id can't be the order the site has there ({@link TwoUnderOneId}): the one it is. Null: it is that order.
	 * Ledger thread.
	 *
	 * @param out gets the lines that make it an order of its own, unless they are written already
	 */
	private TradeRecord anotherOrder(AccountRuntime a, String trade, int item, JsonObject seen, List<StoredRecord> out, List<Long> replaced) throws IOException
	{
		Set<Long> dead = runtime.ledgerStore().dead(a.hash);
		Acct s = acct(a.hash, a);
		JsonObject sent = cursors(a.store.state().section(SECTION), PUSHED);
		List<Long> unsent = new ArrayList<>();
		List<JournalEntry> lines = new ArrayList<>(), decisions = new ArrayList<>();
		Map<String, TradeRecord> trades = new HashMap<>();
		a.store.loadItem(item, e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			if (r instanceof DecisionRecord)
			{
				decisions.add(e);
			}
			else if (!dead.contains(e.getPosition()) && trade.equals(r instanceof FillRecord ? ((FillRecord) r).getTradeId()
				: r instanceof TradeRecord ? ((TradeRecord) r).getId() : null))
			{
				lines.add(e);
				if (r instanceof TradeRecord && !e.isRemote() && !isSent(s, sent, e.getPosition()))
				{
					unsent.add(e.getPosition()); // (what it says of the other order would stand on the site: units only grow there)
				}
			}
		});
		String id = TwoUnderOneId.otherId(seen, lines);
		if (id == null)
		{
			return null;
		}
		log.info("sync v2: {}: this PC saw another order under the id of trade {}: it is {}", a.hash, trade, id);
		if (trades.containsKey(id))
		{
			return trades.get(id);
		}
		List<StoredRecord> split = TwoUnderOneId.split(seen, id, lines, decisions, runtime.options().now());
		out.addAll(split);
		replaced.addAll(unsent);
		return (TradeRecord) split.get(0).getRecord();
	}

	/** Every fill the site has of the {@link #OVERTAKEN} orders is here: what this PC saw beyond them is a fill of its own. */
	private boolean settleOvertaken(String hash)
	{
		boolean any = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null || !whole(a.store.state().section(SECTION)))
			{
				return false;
			}
			overtaken.remove(hash);
			runtime.consumeUnlessSettling(a); // (what another client recorded of them so far)
			JsonObject section = a.store.state().section(SECTION);
			if (!section.has(OVERTAKEN))
			{
				return false;
			}
			List<StoredRecord> lines = new ArrayList<>();
			List<Long> replaced = new ArrayList<>();
			Map<String, TradeRecord> others = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> e : section.getAsJsonObject(OVERTAKEN).entrySet())
			{
				JsonObject o = e.getValue().getAsJsonObject();
				int item = o.get("it").getAsInt();
				TradeRecord another = anotherOrder(a, e.getKey(), item, o, lines, replaced);
				if (another != null)
				{
					others.put(e.getKey(), another);
					continue;
				}
				long[] have = {0, 0, 0, o.get("a0").getAsLong()};
				Set<Integer> seqs = new HashSet<>();
				runtime.ledgerStore().loadItem(hash, item, l ->
				{
					if (l.getRecord() instanceof FillRecord && ((FillRecord) l.getRecord()).getTradeId().equals(e.getKey())
						&& seqs.add(((FillRecord) l.getRecord()).getSeq()))
					{
						FillRecord f = (FillRecord) l.getRecord();
						have[0] += f.getQty();
						have[1] += f.getSpent();
						have[2] = Math.max(have[2], f.getSeq() + 1);
						have[3] = Math.max(have[3], f.getAtMax());
					}
				});
				long more = o.get("q").getAsLong() - have[0];
				if (more <= 0)
				{
					continue;
				}
				long spent = o.get("sp").getAsLong() - have[1];
				long to = o.get("a1").getAsLong();
				FillRecord f = FillRecord.builder().tradeId(e.getKey()).seq((int) have[2]).account(hash).itemId(item)
					.buy(o.get("b").getAsBoolean()).qty(more)
					.spent(spent > 0 ? spent : more * (o.get("sp").getAsLong() / o.get("q").getAsLong()))
					.atMin(Math.min(have[3], to)).atMax(to)
					.quality(com.flippingutilities.v2.model.Quality.fromWire(o.get("ql").getAsString())).build();
				lines.add(StoredRecord.of(o.get("at").getAsLong(), new int[]{item}, f));
			}
			if (!lines.isEmpty())
			{
				runtime.engine().appendImported(hash, lines).join();
			}
			// (before anything is recorded of what waited, and once more when RuneLite is killed in between)
			Map<String, String> elsewhere = new LinkedHashMap<>();
			for (Map.Entry<String, TradeRecord> e : others.entrySet())
			{
				if (!a.goesOnAs(e.getKey(), e.getValue()))
				{
					elsewhere.put(e.getKey(), e.getValue().getId());
				}
			}
			if (!replaced.isEmpty())
			{
				runtime.ledgerStore().markDead(hash, replaced);
			}
			List<StoredRecord> waited = new ArrayList<>();
			for (Map.Entry<String, JsonElement> e : section.getAsJsonObject(OVERTAKEN).entrySet())
			{
				waited.addAll(LateUnits.under(a, runtime.ledgerStore().dead(hash), others.containsKey(e.getKey()) ? others.get(e.getKey()).getId() : e.getKey(),
					LateUnits.waiting(e.getValue().getAsJsonObject())));
			}
			if (!waited.isEmpty())
			{
				runtime.engine().appendImported(hash, waited).join();
				lines.addAll(waited);
			}
			elsewhere.forEach((id, as) -> LateUnits.note(a.store.state(), id, as));
			section.getAsJsonObject(OVERTAKEN).keySet().forEach(id -> runtime.openOrderChanges(a, id));
			a.fillsWait = true; // (RuneLite can have been closed since: what waited is in slots.json, and the account may not be played here again)
			// after the lines: a stop in between finds nothing more to add
			section.remove(OVERTAKEN);
			section.remove(FIRST_PARTS);
			mergeCount(a, "overtaken", 1);
			Runnable hook = settledForTest;
			if (hook != null)
			{
				hook.run();
			}
			openOrders.add(hash);
			return !lines.isEmpty();
		}).join();
		if (any)
		{
			runtime.engine().settleRemote().join();
			runtime.engine().askForWriter(hash).join();
		}
		return any;
	}

	/**
	 * Voids carry no account: each goes to the journal of the account its transaction belongs to (a transaction of this
	 * pull, or one journaled here). A void of a transaction of an account held here is pulled again with the rest of
	 * that account's history; one whose transaction this PC has nowhere has nothing to apply to (counted). Ledger thread.
	 */
	private void placeVoids(List<SyncWire.Remote> voids, Set<String> only, Map<String, List<StoredRecord>> out,
		Set<String> held, Map<String, List<Long>> replaced) throws IOException
	{
		Map<String, String> txAccount = new HashMap<>();
		for (Map.Entry<String, List<StoredRecord>> e : out.entrySet())
		{
			for (StoredRecord s : e.getValue())
			{
				if (s.getRecord() instanceof TransactionRecord)
				{
					txAccount.put(((TransactionRecord) s.getRecord()).getId(), e.getKey());
				}
			}
		}
		Set<String> missing = new HashSet<>();
		for (SyncWire.Remote v : voids)
		{
			String id = ((VoidRecord) v.getRecord()).getTransactionId();
			if (!txAccount.containsKey(id))
			{
				missing.add(id);
			}
		}
		if (!missing.isEmpty())
		{
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null)
				{
					continue;
				}
				Hashes h = hashesNow(hash, a);
				for (String id : missing)
				{
					if (h.txPos.get(idHash(id)) != LongLongMap.MISSING)
					{
						txAccount.putIfAbsent(id, hash);
					}
				}
			}
		}
		for (SyncWire.Remote v : voids)
		{
			String account = txAccount.get(((VoidRecord) v.getRecord()).getTransactionId());
			if (account == null)
			{
				// nothing here to void: a transaction this PC never saw counts nowhere here. Reported (m4, status)
				if (orphanVoids++ == 0)
				{
					log.info("sync v2: a pulled void names a transaction this PC doesn't have ({}); ignored",
						((VoidRecord) v.getRecord()).getTransactionId());
				}
				continue;
			}
			if ((only != null && !only.contains(account)) || leftOut.contains(account))
			{
				continue;
			}
			AccountRuntime a = writable(account);
			if (a == null)
			{
				hold(account, held);
				continue;
			}
			if (!known(a, hashesNow(account, a), acct(account, a), v.getRecord(),
				runtime.ledgerStore().dead(account), replaced.computeIfAbsent(account, k -> new ArrayList<>())))
			{
				out.computeIfAbsent(account, k -> new ArrayList<>()).add(stored(v, hashesNow(account, a)));
			}
		}
	}

	/** Why the site voids a result itself (push.ts, voids.ts). */
	private static final Set<String> SITE_REASONS = new HashSet<>(java.util.Arrays.asList("sync", "delete", "cascade"));

	private StoredRecord stored(SyncWire.Remote r, Hashes h)
	{
		LedgerRecord rec = r.getRecord();
		long at = r.getArrivedAt() != null ? r.getArrivedAt() : timeOf(rec);
		int[] items = r.getItems() != null ? r.getItems() : JournalLines.derivedItems(rec);
		if (items.length == 0 && (rec instanceof TransactionRecord || rec instanceof VoidRecord))
		{
			items = h.itemsOf(rec);
		}
		// (the lines after it in this page can name it)
		int item = h.items.resolve(rec);
		if (rec instanceof TransactionRecord && (items.length > 1 || items.length == 1 && items[0] != item))
		{
			h.severalItems.put(idHash(((TransactionRecord) rec).getId()), items);
		}
		return StoredRecord.of(at, items, rec);
	}

	@Override
	public void pullDone()
	{
		leaveMoved();
		Set<String> look = new TreeSet<>(pulledInto);
		pulledInto.removeAll(look);
		look.addAll(runtime.read(() ->
		{
			Set<String> out = withoutFlag(EDITS);
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				JsonObject section = a == null || !a.store.holdsLease() || a.store.isReadOnly() ? null : a.store.state().section(SECTION);
				int left = section == null ? 0 : look(section);
				if ((left & KEEP_EDITS) != 0)
				{
					out.add(hash);
				}
				if ((left & CHECK) != 0)
				{
					toVerify.add(hash);
				}
			}
			return out;
		}).join());
		for (String hash : look)
		{
			keepLatestEdits(hash);
		}
		oneOfTwoCopies();
		Set<String> asked = runtime.engine().waitingForWriter();
		runtime.engine().settleRemote().join();
		asked.removeAll(runtime.engine().waitingForWriter());
		takenAgain.forEach(hash -> runtime.engine().askForWriter(hash).join());
		takenAgain.clear();
		for (String hash : asked)
		{
			// a new folder without all of the site's lines has nothing to repair yet: whether something waits shows with the rest of them
			if (runtime.read(() ->
			{
				AccountRuntime a = writable(hash);
				return a != null && !whole(a.store.state().section(SECTION));
			}).join())
			{
				runtime.engine().askForWriter(hash).join();
			}
		}
		for (String hash : look)
		{
			looked(hash, KEEP_EDITS);
		}
		for (String hash : new ArrayList<>(toVerify))
		{
			if (isWriter(hash))
			{
				verify(hash);
			}
		}
	}

	private static boolean isOf1x(LedgerRecord r)
	{
		return r instanceof FillRecord && ((FillRecord) r).getQuality() == com.flippingutilities.v2.model.Quality.LEGACY;
	}

	/** What an account's journal says of a trade. */
	private static final class Copy
	{
		TradeRecord latest;
		long arrivedAt;
		int[] items;
		boolean onSite;
	}

	/**
	 * An account gave a 1.x file back on another PC and another one took it, before this PC heard of either: the site has each trade once,
	 * so it says only whose they are now, or who gave them back last. The account they left gives them back here too. Not one whose trades
	 * never got to the site: it was given the file here, and keeps trying. Sync thread.
	 */
	private void leaveMoved()
	{
		if (moved.isEmpty())
		{
			return;
		}
		Map<String, String> to = new HashMap<>(moved);
		moved.clear();
		Map<String, Map<String, Copy>> copies = new TreeMap<>();
		for (String hash : runtime.read(runtime::upgradedAccounts).join())
		{
			Map<String, Copy> of = new HashMap<>();
			copies.put(hash, of);
			int[] month = {0};
			sliced(() ->
			{
				AccountRuntime a = writable(hash);
				List<YearMonth> months = a == null ? Collections.emptyList() : a.store.months();
				if (month[0] >= months.size())
				{
					return false;
				}
				YearMonth m = months.get(month[0]++);
				Acct s = acct(hash, a);
				long cursor = cursorOf(cursors(a.store.state().section(SECTION), PUSHED), m);
				a.store.scanMonth(m, e ->
				{
					TradeRecord t = e.getRecord() instanceof TradeRecord ? (TradeRecord) e.getRecord() : null;
					if (t == null || !to.containsKey(t.getId()))
					{
						return;
					}
					Copy c = of.computeIfAbsent(t.getId(), k -> new Copy());
					long p = e.getPosition();
					c.onSite |= e.isRemote() || JournalLines.offsetOf(p) < cursor && !s.retry.containsKey(p) && !s.refused.contains(p);
					if (c.latest == null || Edits.markedAt(t) >= Edits.markedAt(c.latest))
					{
						c.latest = t;
						c.arrivedAt = e.getArrivedAt();
						c.items = e.getItems();
					}
				});
				return true;
			});
		}
		long now = runtime.options().now();
		for (Map.Entry<String, Map<String, Copy>> e : copies.entrySet())
		{
			List<StoredRecord> lines = new ArrayList<>();
			e.getValue().forEach((trade, c) ->
			{
				Copy other = copies.getOrDefault(to.get(trade), Collections.emptyMap()).get(trade);
				if (c != other && other != null && (!other.latest.isDeleted() || other.latest.isGivenBack()) && !c.latest.isDeleted() && c.onSite)
				{
					// (as if it had been pulled: it isn't the account's to say any more. No later than the other one gave it back: this one can
					// have been given the file again here since)
					long at = other.latest.isGivenBack() ? Edits.markedAt(other.latest) : now;
					lines.add(StoredRecord.of(c.arrivedAt + 1, c.items, c.latest.givenBack(Math.max(at, Edits.markedAt(c.latest) + 1))));
				}
			});
			if (!lines.isEmpty())
			{
				runtime.engine().appendRemote(e.getKey(), lines).join();
				pulledInto.add(e.getKey());
				log.info("sync v2: {}: {} trades of a 1.x file went to another account on another PC", e.getKey(), lines.size());
			}
		}
	}

	// ------------------------------------------------------------------ one order, two PCs

	/** Lines were journaled, whoever wrote them. Ledger thread. */
	private void saw(String hash, List<StoredRecord> lines)
	{
		if (writingCopies)
		{
			return;
		}
		com.flippingutilities.v2.ledger.LedgerEngine engine = runtime.engine();
		for (StoredRecord s : lines)
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof TradeRecord && SameOrders.hasSlot((TradeRecord) r))
			{
				compared.remove(hash);
				AccountRuntime a = ((TradeRecord) r).getUpdatedAt() < engine.hotStart() ? runtime.accountRuntime(hash) : null;
				if (a != null)
				{
					a.store.state().section(SECTION).remove(SAME); // the orders around it aren't in memory
				}
			}
			if (r instanceof DecisionRecord ? namesACopy((DecisionRecord) r) : r instanceof TransactionRecord ? isOf1x((TransactionRecord) r)
				: r instanceof FillRecord ? isCopy(((FillRecord) r).getTradeId())
				: r instanceof TradeRecord && isCopy(((TradeRecord) r).getId()))
			{
				compared.remove(hash);
				for (int i : s.getItems())
				{
					aboutCopies.computeIfAbsent(hash, k -> new TreeSet<>()).add(i);
				}
			}
		}
	}

	private boolean isCopy(String trade)
	{
		TradeRecord t = trade == null ? null : runtime.engine().hotTrade(trade);
		return t != null && t.copyOf() != null;
	}

	/** A result of 1.x with an order that ran on: it can come after its order was found to be another record's too ({@link Copied1x}). */
	private boolean isOf1x(TransactionRecord x)
	{
		return Copied1x.isStuffOf1x(x) && TradeEdits.tradesOf(x).stream().anyMatch(this::hasSlot);
	}

	private boolean hasSlot(String trade)
	{
		TradeRecord t = trade == null ? null : runtime.engine().hotTrade(trade);
		return t != null && SameOrders.hasSlot(t);
	}

	private boolean isOfACopy(String ref)
	{
		return ref != null && com.flippingutilities.v2.model.Refs.isFill(ref) && isCopy(com.flippingutilities.v2.model.Refs.id(ref));
	}

	private boolean namesACopy(DecisionRecord d)
	{
		return isCopy(d.getTradeId()) || isOfACopy(d.getRef()) || d.getRefs().stream().anyMatch(this::isOfACopy)
			// (the player says it is one, or takes that back; or had deleted one of the two before)
			|| d.getOp() == DecisionOp.DELETE_TRADE && (d.getKey() != null || hasSlot(d.getTradeId()));
	}

	/** Whether some account's orders changed ({@link SameOrders}). Sync thread. */
	private boolean oneOfTwoCopies()
	{
		boolean any = false;
		for (String hash : runtime.read(runtime::upgradedAccounts).join())
		{
			any |= (isWriter(hash) ? !compared.contains(hash) || copiesWait.contains(hash) : !compared.contains(hash) && playedHere(hash))
				&& oneOfTwoCopies(hash);
		}
		return any;
	}

	/** Items whose lines are read in one ledger task. */
	private static final int ITEMS_AT_ONCE = 4;

	/**
	 * Two PCs can have recorded one order before either had the other's lines: the account's writer makes one of them
	 * ({@link SameOrders}), once every line the site has is here. Another PC that plays the account asks for the lease when it finds
	 * some: both can have been offline, and nobody plays it now. Sync thread.
	 */
	private boolean oneOfTwoCopies(String hash)
	{
		Map<Long, SameOrders.Sight> sights = new HashMap<>();
		Set<Integer> items = new TreeSet<>();
		boolean[] all = {false};
		boolean ready = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null || !whole(a.store.state().section(SECTION)) || unreconciled.contains(hash))
			{
				return false; // (what its own upgrade made isn't compared with the site's yet)
			}
			compared.add(hash);
			all[0] = !a.store.state().section(SECTION).has(SAME);
			Set<Integer> about = aboutCopies.put(hash, new TreeSet<>());
			if (!all[0])
			{
				runtime.engine().everInSlots(hash).forEach(t -> sights.put(SameOrders.idHash(t.getId()), new SameOrders.Sight(t)));
				if (about != null)
				{
					items.addAll(about);
				}
				else
				{
					// (the last session can have ended in the middle of it)
					items.addAll(runtime.engine().itemsWithCopies(hash));
				}
			}
			return true;
		}).join();
		if (!ready)
		{
			return false;
		}
		if (all[0])
		{
			lookOver(hash, sights);
			sights.values().stream().filter(s -> s.copy).forEach(s -> items.add(s.itemId));
		}
		items.addAll(SameOrders.suspects(sights.values()));
		boolean any = false, writes = isWriter(hash);
		List<Integer> left = new ArrayList<>(items);
		for (int i = 0; i < left.size(); i += ITEMS_AT_ONCE)
		{
			Set<Integer> some = new TreeSet<>(left.subList(i, Math.min(left.size(), i + ITEMS_AT_ONCE)));
			any |= runtime.read(() -> inOneTask(() -> mergeCopies(hash, some, sights.values(), writes))).join();
		}
		if (any && !writes)
		{
			copiesWait.add(hash);
			return false;
		}
		copiesWait.remove(hash);
		if (all[0])
		{
			setFlag(hash, SAME, 1);
		}
		return any;
	}

	/** Every order of the account that was in a slot. */
	private void lookOver(String hash, Map<Long, SameOrders.Sight> sights)
	{
		Map<YearMonth, Long> upTo = new HashMap<>();
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null)
			{
				return false;
			}
			Set<Long> dead = runtime.ledgerStore().dead(hash);
			long deadline = deadline();
			boolean[] progressed = {false};
			for (YearMonth m : a.store.months())
			{
				long from = upTo.getOrDefault(m, 0L), end = a.store.monthEnd(m);
				if (end <= from)
				{
					continue;
				}
				long[] stoppedAt = {-1};
				a.store.scanMonthFrom(m, from, en ->
				{
					if (progressed[0] && System.nanoTime() > deadline)
					{
						stoppedAt[0] = JournalLines.offsetOf(en.getPosition());
						throw AccountStore.StopScan.INSTANCE;
					}
					progressed[0] = true;
					if (en.getRecord() instanceof TradeRecord && SameOrders.hasSlot((TradeRecord) en.getRecord()) && !dead.contains(en.getPosition()))
					{
						SameOrders.Sight s = new SameOrders.Sight((TradeRecord) en.getRecord());
						sights.put(s.id, s);
					}
				});
				if (stoppedAt[0] >= 0)
				{
					upTo.put(m, stoppedAt[0]);
					return true;
				}
				upTo.put(m, end);
			}
			return false;
		});
	}

	/**
	 * Whether there was something to write. Ledger thread.
	 *
	 * @param write false: it stays to be done
	 */
	private boolean mergeCopies(String hash, Set<Integer> items, Collection<SameOrders.Sight> sights, boolean write) throws IOException
	{
		AccountRuntime a = writable(hash);
		if (a == null || !whole(a.store.state().section(SECTION)))
		{
			compared.remove(hash);
			return false;
		}
		SameOrders orders = new SameOrders(hash, runtime.options().now());
		runtime.ledgerStore().loadItems(hash, items, orders::line);
		Set<Integer> more = orders.itemsOf1x();
		if (!items.containsAll(more))
		{
			more.addAll(items);
			return mergeCopies(hash, more, sights, write);
		}
		for (String journal : runtime.engine().journalsOf(hash))
		{
			AccountRuntime linked = journal.equals(hash) ? null : runtime.accountRuntime(journal);
			if (linked != null && linked.store.holdsLease() && !linked.store.isReadOnly())
			{
				runtime.ledgerStore().loadItems(journal, items, s -> orders.choice(journal, s));
			}
		}
		Map<String, List<StoredRecord>> lines = orders.merge(sights);
		if (lines.isEmpty())
		{
			return false;
		}
		if (!write)
		{
			aboutCopies.computeIfAbsent(hash, k -> new TreeSet<>()).addAll(items);
			return true;
		}
		writingCopies = true;
		try
		{
			for (Map.Entry<String, List<StoredRecord>> e : lines.entrySet())
			{
				runtime.engine().appendImported(e.getKey(), e.getValue()).join();
			}
		}
		catch (RuntimeException e)
		{
			compared.remove(hash); // whatever is written already, the next round does the rest
			aboutCopies.computeIfAbsent(hash, k -> new TreeSet<>()).addAll(items);
			throw e;
		}
		finally
		{
			writingCopies = false;
		}
		if (orders.heldMoved())
		{
			// (the first record's upgrade can have closed those)
			a.store.state().section(SECTION).addProperty(LOOK, look(a.store.state().section(SECTION)) | HELD_UNITS);
			a.store.saveState();
		}
		// (the next fill of an order that is open here goes to the trade that has its units)
		runtime.openOrdersChanged(a);
		if (orders.found() > 0)
		{
			mergeCount(a, "recordedTwice", orders.found());
			a.store.saveState();
			log.info("sync v2: {}: {} orders were recorded on two PCs, each under its own id: they count once", hash, orders.found());
		}
		return true;
	}

	/** The accounts synced here whose folder doesn't have this flag yet. Ledger thread. */
	private Set<String> withoutFlag(String flag)
	{
		Set<String> out = new TreeSet<>();
		for (String hash : runtime.upgradedAccounts())
		{
			AccountRuntime a = runtime.accountRuntime(hash);
			if (a != null && a.store.holdsLease() && !a.store.isReadOnly() && !a.store.state().section(SECTION).has(flag))
			{
				out.add(hash);
			}
		}
		return out;
	}

	private static int look(JsonObject section)
	{
		return section.has(LOOK) ? section.get(LOOK).getAsInt() : 0;
	}

	/** This was done about the pulled lines ({@link #LOOK}). */
	private void looked(String hash, int what)
	{
		runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			JsonObject section = a == null ? null : a.store.state().section(SECTION);
			if (section != null && (look(section) & what) != 0)
			{
				section.addProperty(LOOK, look(section) & ~what);
				a.store.saveState();
			}
			return null;
		}).join();
	}

	private void setFlag(String hash, String flag, int value)
	{
		runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a != null)
			{
				a.store.state().section(SECTION).addProperty(flag, value);
				a.store.saveState();
			}
			return null;
		}).join();
	}

	/**
	 * What the player set stands until a later edit, whatever the pull brought: an older or poorer line of the site is followed
	 * by ours again ({@link LatestEdits}), which also goes up. Before the pulled lines are counted. Sync thread.
	 */
	private void keepLatestEdits(String hash)
	{
		boolean[] here = {false};
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			here[0] = a != null;
			return a != null && !hashesOf(hash, a, deadline()).complete;
		});
		if (!here[0])
		{
			return;
		}
		takeAgain(hash);
		List<StoredRecord> voids = new ArrayList<>();
		List<StoredRecord> looked = new ArrayList<>();
		List<StoredRecord> again = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null)
			{
				return Collections.<StoredRecord>emptyList();
			}
			Hashes h = hashesOf(hash, a, Long.MAX_VALUE);
			if (!a.store.state().section(SECTION).has(EDITS) && cursors(a.store.state().section(SECTION), PUSHED).size() > 0)
			{
				// synced by a plugin that journaled them as they came
				looked.addAll(h.siteVoids);
				for (StoredRecord v : looked)
				{
					int[] items = h.itemsOf(v.getRecord());
					if (items.length > 0)
					{
						voids.add(StoredRecord.of(v.getArrivedAt(), items, v.getRecord()));
					}
				}
			}
			else
			{
				h.siteVoids.clear();
			}
			List<LatestEdits.Again> over = h.edits.overruled();
			if (a.store.state().section(SECTION).has(SCHEMA) && over.stream().anyMatch(x -> x.cut && needsProducts(x.record)))
			{
				if (cursors(a.store.state().section(SECTION), PUSHED).size() > 0)
				{
					oldSiteAnswered(a, "a recipe came back cut");
				}
				else
				{
					// nothing went up from here yet: an older plugin left them so. As edited now, or the site keeps the one it has, and
					// refuses the results that sell what they make
					over.replaceAll(x -> x.cut && needsProducts(x.record) ? editedNow(x) : x);
				}
			}
			return lines(over);
		}).join();
		if (!voids.isEmpty())
		{
			runtime.engine().appendRemote(hash, voids).join();
			log.info("sync v2: {}: {} voids of the site filed under their items", hash, voids.size());
		}
		if (!again.isEmpty())
		{
			runtime.engine().appendImported(hash, again).join();
			runtime.read(() ->
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					mergeCount(a, "editsKept", again.size());
					a.store.saveState();
				}
				return null;
			}).join();
			log.info("sync v2: {}: the site had {} marks or choices older than the player's, or cut short; they stay as they were", hash,
				again.size());
		}
		if (!looked.isEmpty())
		{
			// (once they are written: after a failure the next round finds them again)
			runtime.read(() ->
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					hashesOf(hash, a, Long.MAX_VALUE).siteVoids.removeAll(looked);
				}
				return null;
			}).join();
		}
		setFlag(hash, EDITS, 1);
	}

	/** Accounts {@link #takeAgain} brought trades back to: their results are this PC's to write, whether somebody plays them or not. Sync thread. */
	private final Set<String> takenAgain = new TreeSet<>();

	/**
	 * The account took over a 1.x file here that it had given back on another PC, which this one didn't know then: the claim is later, so
	 * the trades are its own again. Sync thread.
	 */
	private void takeAgain(String hash)
	{
		JsonObject[] claim = {null};
		List<LatestEdits.Again> back = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			claim[0] = a == null || a.store.state().claim() == null ? null : a.store.state().claim().deepCopy();
			if (claim[0] == null)
			{
				return Collections.<LatestEdits.Again>emptyList();
			}
			List<LatestEdits.Again> out = hashesOf(hash, a, Long.MAX_VALUE).edits.givenBack(claim[0].get("at").getAsLong());
			out.addAll(hashesOf(hash, a, Long.MAX_VALUE).edits.choicesTakenAgain(claim[0].get("at").getAsLong()));
			return out;
		}).join();
		if (back.isEmpty())
		{
			return;
		}
		Set<String> file;
		Map<String, String> ids;
		try
		{
			ids = runtime.read(() ->
			{
				AccountRuntime a = writable(hash);
				return a == null ? Collections.<String, String>emptyMap() : a.v1.takenIds();
			}).join();
			file = new HashSet<>(com.flippingutilities.v2.storage.v1.V1Archive.originalSource(runtime.profile().gameRoot(),
				claim[0].get("file").getAsString(), claim[0].get("original").getAsString()).orders().keySet());
		}
		catch (IOException e)
		{
			log.warn("sync v2: {}: the 1.x file it took over can't be read", hash, e);
			return;
		}
		if (claim[0].has(LeftOutTrades.IDS))
		{
			file.removeAll(LeftOutTrades.ids(claim[0].getAsJsonArray(LeftOutTrades.IDS)));
		}
		new ArrayList<>(file).stream().map(ids::get).filter(java.util.Objects::nonNull).forEach(file::add);
		List<LatestEdits.Again> taken = new ArrayList<>();
		for (LatestEdits.Again x : back)
		{
			if (x.record instanceof DecisionRecord)
			{
				if (CarriedChoices.trades(x.record).stream().anyMatch(file::contains))
				{
					taken.add(x);
				}
				continue;
			}
			TradeRecord t = (TradeRecord) x.record;
			if (file.contains(t.getId()))
			{
				taken.add(new LatestEdits.Again(t.taken(Edits.markedAt(t) + 1), x.items, false, x.after));
			}
		}
		if (!taken.isEmpty())
		{
			runtime.engine().appendImported(hash, lines(taken)).join();
			takenAgain.add(hash);
			log.info("sync v2: {}: {} trades and recipes of the 1.x file it took over had been given back before", hash, taken.size());
		}
	}

	/** The choice, newer than every copy of this version of it. */
	private static LatestEdits.Again editedNow(LatestEdits.Again x)
	{
		return new LatestEdits.Again(((DecisionRecord) x.record).toBuilder()
			.modifiedAt(Edits.changedAt(x.record) + 1).build(), x.items, true, x.after);
	}

	private List<StoredRecord> lines(List<LatestEdits.Again> again)
	{
		List<StoredRecord> out = new ArrayList<>();
		long now = runtime.options().now();
		for (LatestEdits.Again x : again)
		{
			out.add(StoredRecord.of(Math.max(now, x.after), x.items, x.record));
		}
		return out;
	}

	@Override
	public void tradeMoves(boolean can)
	{
		tradeMoves = can;
	}

	@Override
	public void siteSchema(int schema)
	{
		siteSchema = schemaDoubts >= SCHEMA_DOUBTS_MAX ? 1 : Math.max(1, schema);
		if (siteSchema < PRODUCTS_SCHEMA)
		{
			return;
		}
		for (String hash : runtime.read(() -> withoutFlag(SCHEMA)).join())
		{
			sendForProducts(hash);
		}
	}

	/**
	 * The site reads recipes with several products now. What waited for that goes up, and so does what an older plugin had sent:
	 * the choices once more, as edited now (the site has them cut), and the results it refused. Once per folder. Sync thread.
	 */
	private void sendForProducts(String hash)
	{
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			return a != null && !hashesOf(hash, a, deadline()).complete;
		});
		List<StoredRecord> choices = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null)
			{
				return null;
			}
			Acct s = acct(hash, a);
			JsonObject section = a.store.state().section(SECTION);
			List<LatestEdits.Again> out = new ArrayList<>();
			if (!s.later.isEmpty() || cursors(section, PUSHED).size() > 0)
			{
				Hashes h = hashesOf(hash, a, Long.MAX_VALUE);
				for (LatestEdits.Again x : h.edits.choices(LedgerSync::needsProducts))
				{
					out.add(editedNow(x));
				}
				Set<Long> results = new HashSet<>(s.refused);
				results.addAll(s.later);
				results.addAll(h.ownProducts);
				Set<Long> dead = runtime.ledgerStore().dead(hash);
				for (long p : results)
				{
					if (!dead.contains(p) && !h.ownChoices.contains(p) && !s.acked.contains(p))
					{
						s.retry.put(p, new long[]{0, 0, 1});
					}
				}
				s.refused.clear();
				s.later.clear();
				s.repairCount = 0;
				s.dirty = true;
				save(a, s);
			}
			return lines(out);
		}).join();
		if (choices == null)
		{
			return;
		}
		if (!choices.isEmpty())
		{
			runtime.engine().appendImported(hash, choices).join();
			runtime.engine().settleRemote().join();
			log.info("sync v2: {}: {} recipes with several products go to osrs.cloud, which reads them now", hash, choices.size());
		}
		setFlag(hash, SCHEMA, PRODUCTS_SCHEMA);
	}

	/**
	 * When this PC writes the account and its history is whole, once per folder and after a pull that brought voids: its results in the
	 * journals (some can be in those of accounts it is or was linked with) are those the engine has, and cover every unit sold but the ones it lists as missing a purchase. Otherwise the account is
	 * calculated again from its trades, fills and choices. A refused, dropped or voided result must not leave a hole. It reads the
	 * whole journal (in slices), so not more often than takes a twentieth of the time. Sync thread.
	 */
	private void verify(String hash)
	{
		long t0 = System.nanoTime();
		if (System.nanoTime() - verifyAfter.getOrDefault(hash, t0) < 0)
		{
			return; // still in toVerify
		}
		boolean again = toVerify.remove(hash);
		LiveTransactions<long[]> live = new LiveTransactions<>();
		Map<String, Long> sold = new HashMap<>();
		// the last word on each sale: when it was marked, and 1 when it doesn't count; the choices that delete it or let it count again
		Map<String, long[]> marks = new HashMap<>();
		Map<String, JournalEntry> toggles = new HashMap<>();
		List<String> journals = new ArrayList<>();
		int[] journal = {0};
		int[] month = {0};
		long[] resume = {0};
		boolean[] here = {false};
		boolean[] v1 = {false};
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			here[0] = a != null && whole(a.store.state().section(SECTION)) && (again || !a.store.state().section(SECTION).has(VERIFIED));
			if (!here[0])
			{
				return false;
			}
			if (journals.isEmpty())
			{
				journals.addAll(runtime.engine().journalsOf(hash));
			}
			long deadline = deadline();
			while (journal[0] < journals.size())
			{
				String of = journals.get(journal[0]);
				List<YearMonth> months = runtime.ledgerStore().months(of);
				if (month[0] >= months.size())
				{
					journal[0]++;
					month[0] = 0;
					continue;
				}
				boolean own = of.equals(hash);
				Set<Long> dead = runtime.ledgerStore().dead(of);
				long[] stoppedAt = {-1};
				runtime.ledgerStore().profile().account(of).scanMonthFrom(months.get(month[0]), resume[0], en ->
				{
					if (System.nanoTime() > deadline)
					{
						stoppedAt[0] = JournalLines.offsetOf(en.getPosition());
						throw AccountStore.StopScan.INSTANCE;
					}
					LedgerRecord r = en.getRecord();
					if (dead.contains(en.getPosition()))
					{
						return;
					}
					if (r instanceof VoidRecord)
					{
						live.add(r, null);
					}
					else if (r instanceof TransactionRecord)
					{
						TransactionRecord x = (TransactionRecord) r;
						if (!hash.equals(x.getAccount() == null ? of : x.getAccount()))
						{
							return;
						}
						v1[0] |= x.getMethod() == Method.LEGACY;
						long units = 0;
						for (Leg l : x.getOutputs())
						{
							units += l.getRef().startsWith("f:") ? l.qty() : 0;
						}
						live.add(x, new long[]{x.getProfit() == null ? 0 : x.getProfit(), units});
					}
					else if (!own)
					{
						return; // the other account's own trades
					}
					else if (r instanceof FillRecord && !((FillRecord) r).isBuy())
					{
						sold.merge(((FillRecord) r).getTradeId(), ((FillRecord) r).getQty(), Long::sum);
					}
					else if (r instanceof TradeRecord && !((TradeRecord) r).isBuy())
					{
						TradeRecord t = (TradeRecord) r;
						long at = Edits.markedAt(t);
						if (at > 0 && at >= marks.getOrDefault(t.getId(), new long[2])[0])
						{
							marks.put(t.getId(), new long[]{at, t.isExcluded() || t.isDeleted() ? 1 : 0});
						}
					}
					else if (r instanceof DecisionRecord && (((DecisionRecord) r).getOp() == DecisionOp.DELETE_TRADE
						|| ((DecisionRecord) r).getOp() == DecisionOp.INCLUDE_TRADE))
					{
						toggles.merge(((DecisionRecord) r).getId(), en, (x, y) -> Edits.changedAt(x.getRecord()) > Edits.changedAt(y.getRecord()) ? x : y);
					}
				});
				if (stoppedAt[0] >= 0)
				{
					resume[0] = stoppedAt[0];
					return true;
				}
				month[0]++;
				resume[0] = 0;
			}
			return false;
		});
		if (!here[0])
		{
			return;
		}
		long profit = 0, covered = 0, units = 0;
		for (long[] x : live.all())
		{
			profit += x[0];
			covered += x[1];
		}
		Map<String, Boolean> chosen = new HashMap<>(); // as Policies.tradeUsable: the last one that wasn't taken back
		toggles.values().stream().filter(x -> ((DecisionRecord) x.getRecord()).isActive()).sorted((x, y) -> Edits.compare(x.getRecord(),
			x.getArrivedAt(), ((DecisionRecord) x.getRecord()).getId(), y.getRecord(), y.getArrivedAt(), ((DecisionRecord) y.getRecord()).getId()))
			.forEach(x -> chosen.put(((DecisionRecord) x.getRecord()).getTradeId(), ((DecisionRecord) x.getRecord()).getOp() == DecisionOp.INCLUDE_TRADE));
		for (Map.Entry<String, Long> e : sold.entrySet())
		{
			units += chosen.getOrDefault(e.getKey(), !marks.containsKey(e.getKey()) || marks.get(e.getKey())[1] == 0) ? e.getValue() : 0;
		}
		long shown = runtime.engine().totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
		long[] missing = runtime.engine().snapshot().getUnresolved().get(hash);
		// (1.x results kept as they were can be on no lot: their sales aren't covered by design)
		boolean same = profit == shown && (v1[0] || units - covered == (missing == null ? 0 : missing[0]));
		if (!same)
		{
			log.warn("sync v2: {}: the saved results don't match its trades (profit {} and {}, {} of {} units sold covered, {} without a"
				+ " purchase); calculated again", hash, profit, shown, covered, units, missing == null ? 0 : missing[0]);
			runtime.engine().reloadLater(hash, Collections.emptySet(), true).join();
			runtime.engine().settleRemote().join();
		}
		setFlag(hash, VERIFIED, same ? 1 : 2);
		looked(hash, CHECK);
		verifyAfter.put(hash, System.nanoTime() + 20 * (System.nanoTime() - t0));
	}

	@Override
	public boolean pulledAll()
	{
		boolean any = runtime.read(() ->
		{
			boolean more = becameWhole;
			becameWhole = false;
			for (String hash : runtime.upgradedAccounts())
			{
				more |= becomesWhole(hash, BY_CURSOR);
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null && a.store.state().section(SECTION).has(OVERTAKEN))
				{
					overtaken.add(hash); // (also one that came through the inbox)
				}
			}
			return more;
		}).join();
		for (String hash : new ArrayList<>(overtaken))
		{
			any |= settleOvertaken(hash);
		}
		runtime.read(() ->
		{
			for (String hash : openOrders)
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null)
				{
					runtime.openOrdersChanged(a);
				}
			}
			openOrders.clear();
			return null;
		}).join();
		for (String hash : new ArrayList<>(oldOrders))
		{
			if (leftOut.contains(hash))
			{
				continue; // once it is on again
			}
			oldOrders.remove(hash);
			if (!unreconciled.contains(hash))
			{
				takesTheirIds(hash);
			}
		}
		boolean waits = false;
		for (String hash : new ArrayList<>(unreconciled))
		{
			if (leftOut.contains(hash))
			{
				continue;
			}
			if (takesTheirIds(hash))
			{
				waits |= comparedSoFar.contains(hash);
			}
			else if (!runtime.leftOut().contains(hash)) // (it can have been switched off by that, as a copy: compared once it is on again)
			{
				any |= reconcile(hash);
			}
		}
		waitsForOthers = waits;
		if (oneOfTwoCopies())
		{
			runtime.engine().settleRemote().join();
			any = true;
		}
		for (String hash : runtime.read(runtime::upgradedAccounts).join())
		{
			any |= openHeld(hash);
		}
		runtime.countTheSitesWay(renaming);
		return any;
	}

	// ------------------------------------------------------------------ new folders

	@Override
	public Set<String> newFolders(Set<String> stillHeld)
	{
		return runtime.read(() ->
		{
			Set<String> out = new TreeSet<>();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || a.store.isReadOnly() || leftOut.contains(hash))
				{
					continue;
				}
				JsonObject section = a.store.state().section(SECTION);
				String pull = section.has(PULL) ? section.get(PULL).getAsString() : null;
				if (pull == null || (HELD.equals(pull) && !stillHeld.contains(hash)))
				{
					out.add(hash);
				}
			}
			return out;
		}).join();
	}

	@Override
	public void pullsAgain(Set<String> accounts, boolean byCursor)
	{
		runtime.read(() ->
		{
			for (String hash : accounts)
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null && a.store.holdsLease() && !a.store.isReadOnly())
				{
					a.store.state().section(SECTION).addProperty(PULL, byCursor ? BY_CURSOR : HELD);
					a.store.saveState();
				}
			}
			return null;
		}).join();
		log.info("sync v2: {} new here: the site's history of them is pulled from the start", accounts);
	}

	@Override
	public void pullsEverything(boolean on)
	{
		runtime.read(() ->
		{
			pullsEverything = on;
			seen.clear();
			seen.addAll(runtime.upgradedAccounts());
			return null;
		}).join();
	}

	@Override
	public void pulledAgain(Set<String> accounts)
	{
		runtime.read(() ->
		{
			for (String hash : accounts)
			{
				becameWhole |= becomesWhole(hash, HELD);
			}
			return null;
		}).join();
	}

	/** Its pull of this kind is over, unless its folder was replaced meanwhile. Ledger thread. */
	private boolean becomesWhole(String hash, String kind) throws IOException
	{
		AccountRuntime a = runtime.accountRuntime(hash);
		if (a == null || !a.store.holdsLease() || a.store.isReadOnly())
		{
			return false;
		}
		JsonObject section = a.store.state().section(SECTION);
		if (!section.has(PULL) || !kind.equals(section.get(PULL).getAsString()))
		{
			return false;
		}
		section.addProperty(PULL, WHOLE);
		a.store.saveState();
		return true;
	}

	/** The account gave a file back, and the site hears of it. {@code onSite}: it had the account then. */
	static void givesBack(JsonObject section, boolean onSite)
	{
		section.addProperty(GIVES_BACK, true);
		if (onSite)
		{
			section.addProperty(OWN_PAST, true);
		}
	}

	/**
	 * An account's sync state in a folder made anew from its 1.x file and what 2.0 recorded: without what names a place in the old
	 * journal. What was sent, refused or replaced there is found out again: the lines are others, at other places.
	 */
	static JsonObject forNewFolder(JsonObject section)
	{
		JsonObject out = section.deepCopy();
		for (String key : new String[]{PULL, OVERTAKEN, PUSHED, PUSHED_DERIVED, ACKED, RETRY, REFUSED, KEEP, KEEP_SET, KEEP_NOT, PLAYED_SCAN,
			REPAIRS, LATER, LINKED, SCHEMA, EDITS, LOOK, SAME, VERIFIED,
			JournalLedgerStore.DEAD, JournalLedgerStore.DEAD_FILE})
		{
			out.remove(key);
		}
		return out;
	}

	@Override
	public Set<String> takeRepairs()
	{
		Set<String> out = new TreeSet<>(repairs);
		repairs.removeAll(out);
		return out;
	}

	@Override
	public Set<String> foreignAccounts()
	{
		return new TreeSet<>(foreign);
	}

	@Override
	public Set<String> unreconciled()
	{
		return runtime.read(() ->
		{
			Set<String> out = new TreeSet<>(unreconciled);
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a != null && !whole(a.store.state().section(SECTION)))
				{
					out.add(hash);
				}
			}
			return out;
		}).join();
	}

	@Override
	public Set<String> repairsStopped()
	{
		return new TreeSet<>(repairsStopped);
	}

	@Override
	public long orphanVoids()
	{
		return orphanVoids;
	}

	// ------------------------------------------------------------------ reconcile (M2)

	/** What {@link #reconcile} gathers over the journal. */
	private static final class Survey
	{
		int month;
		long resume = -1;
		/** The site's account records, and its freeze cutover. */
		boolean remoteAcct;
		Long siteFz;
		/** It gives a 1.x file back: its own record, the newest of all, says from when 2.0 counts again. */
		boolean ownPast;
		AccountRecord own;
		/** Units of the site's live results, per source ref (then of this PC's results that stay too). */
		final Map<String, List<long[]>> claimed = new HashMap<>();
		final Set<String> remoteTxIds = new HashSet<>();
		/** The cutover of this PC's own upgrade. */
		Long ownFz;
		/** The site has flips or recipes as 1.x counted them; old stock an upgrade closed. */
		boolean remoteKept;
		boolean remoteClosed;
		boolean remoteFresh;
		/** What 2.0 calculated here, by what it says ({@link #result}): the site can have the same under another id. */
		final LongLongMap ownDerived = new LongLongMap();
		/** The site's results not voided (so far): every one holds its units, 2.0 ones included (N1). */
		final Map<String, TransactionRecord> remoteLive = new HashMap<>();
		final Set<String> remoteVoided = new HashSet<>();
		/** What an upgrade closed of the old stock, and those of them that ended because the player had it still ({@link #openHeld}). */
		final Map<String, TransactionRecord> closings = new HashMap<>();
		final Set<String> opened = new HashSet<>();
		final List<Long> ownAcct = new ArrayList<>();
		final Map<Long, JournalEntry> ownLegacy = new LinkedHashMap<>();
		/** The items 2.0 saw trades of on this PC. */
		final Set<Integer> tradedHere = new HashSet<>();
		/** Old stock the player still has, by what was said on this PC or another one ({@link StillHeld}). */
		final List<LedgerRecord> held = new ArrayList<>();
		/** When the first sale was that only this PC has; not looked for when both have 1.x's results. */
		long firstOnlyHere = Long.MAX_VALUE;
		/** This PC's upgrade counted "The 2.0 way". */
		boolean recalculated;
		/** The sales a choice says what they were made of. */
		final Set<String> recipes = new HashSet<>();

		/** One of this PC's 1.x results says what a sale was made of, and nothing of the site does. */
		boolean hasRecipeOnlyHere()
		{
			return ownLegacy.values().stream().map(e -> (TransactionRecord) e.getRecord()).filter(x -> x.getType() == TxKind.RECIPE)
				.flatMap(x -> x.getOutputs().stream()).anyMatch(l -> !recipes.contains(l.getRef()) && !claimed.containsKey(l.getRef()));
		}
		/** Units of the fills some of this PC's results must move on (second pass). */
		final Map<String, Long> fillQty = new HashMap<>();
		/** It took over the history of a 1.x file. */
		boolean claims;
		/** The trades of its results that the site voided (second pass), each with its last marks. */
		final Map<String, TradeRecord> marks = new HashMap<>();
	}

	/**
	 * The first complete pull of an account that this PC upgraded from its own 1.x file. If the site already has the
	 * account (another PC uploaded it first), what this PC's upgrade wrote that would contradict it never goes up (M2):
	 * <ul>
	 * <li>What 2.0 calculated here and the site has with the same content (a rebuild, or another PC with the same file): dropped, the
	 * site's stays. What differs is voided and sent: a rebuild is how a wrong result is put right.</li>
	 * <li>Its account record: dropped, the site's stands (its freeze cutover above all: a later one would freeze the other
	 * PC's 2.0 results).</li>
	 * <li>Its 1.x results sold at or after the site's cutover, or all of them when the site has none: dropped, 2.0 matches
	 * those sales (they aren't frozen). Not those of the upgrade the site has, made again by a rebuild (the same cutover): the pull
	 * skipped the site's copies of them, and old stock is closed at that very moment. Old stock whose trade was deleted meanwhile stays
	 * as an ended result: "Bring it back" may need it, and the site may have none. (Old stock that was opened for the player, who doesn't
	 * have it any more, is closed by {@link #openHeld}.)</li>
	 * <li>Its 1.x flips and recipes when the past counts from zero on the site ({@link MigrationBuild#STARTS_AT_ZERO}): dropped. The old
	 * stock it closed by starting at zero while sync was off, when the site has the same upgrade in another way: dropped too.</li>
	 * <li>A 1.x result under an id the site has (the same sale, from the shared part of both files): dropped, the site's
	 * counts.</li>
	 * <li>A 1.x result on units the site's results already use (both files sold the same stock after they diverged, or a
	 * 2.0 result of the other PC sold what this PC's 1.x sold):
	 * moved onto units of the same buys nobody uses, keeping 1.x's numbers; when there are none left (the two
	 * files sold more of those buys than they hold), kept as a numbers-only result on no lot ({@code merge.legacyNumbersOnly}).</li>
	 * <li>A 1.x result the site voided when the account gave the 1.x file back, and that has the file again now: under another id
	 * ({@link #madeAgain}), because a voided one stays so for good.</li>
	 * </ul>
	 * Trades and fills all go up: the same 1.x offer has the same trade id on both PCs, so a shared one is one trade.
	 * An upgrade "The 2.0 way" made no 1.x results. When the site counts as 1.x did, and this PC's file has sales from then that the site
	 * doesn't have, nobody has a result of them: the account is calculated once more the site's way ({@link Migrator#SITE_WAY}). Not for a
	 * sale the site has without a result: 1.x had no purchase for it.
	 * The other way round, the site has no cutover and this PC's upgrade kept 1.x's figures or started at zero: its results are dropped, and
	 * with them what 1.x's recipes made of what. When the site lacks one of those sales, or what one was made of, that is calculated once more
	 * too, as "The 2.0 way" reads the recipes as choices. (It has all of it when the player only chose another way for the same history.)
	 * Sync thread.
	 */
	private boolean reconcile(String hash)
	{
		Survey sv = new Survey();
		boolean[] ok = {true};
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null || !whole(a.store.state().section(SECTION)))
			{
				ok[0] = false;
				return false;
			}
			sv.ownPast = flag(a.store.state().section(SECTION), GIVES_BACK) && flag(a.store.state().section(SECTION), OWN_PAST);
			sv.claims = a.store.state().claim() != null;
			return survey(hash, a, sv, deadline(), null);
		});
		if (!ok[0])
		{
			return false;
		}
		// the units the site's live results hold: its 1.x results, and its 2.0 ones (a 1.x result moved onto units a 2.0
		// sale uses would be refused, N1)
		List<Long> drop = new ArrayList<>();
		for (TransactionRecord x : sv.remoteLive.values())
		{
			claim(x, sv.claimed);
			long own = sv.ownDerived.size == 0 ? LongLongMap.MISSING : sv.ownDerived.get(result(x));
			if (own != LongLongMap.MISSING)
			{
				drop.add(own);
			}
		}
		Set<String> liveThere = new HashSet<>(sv.remoteLive.keySet()), there = new HashSet<>(sv.remoteTxIds);
		there.addAll(sv.remoteVoided); // (what the site voided when a file was given back isn't pulled any more)
		sv.remoteLive.clear();
		Map<String, List<long[]>> held = StillHeld.units(StillHeld.notes(sv.held));
		// what has to move, and the sizes of the fills it could move on
		Map<Long, TransactionRecord> overlapping = new LinkedHashMap<>();
		Set<Long> closedLater = new HashSet<>();
		int onNoLot = 0;
		if (sv.ownPast && sv.own != null)
		{
			sv.ownAcct.clear();
			sv.siteFz = sv.own.getFrozenBefore() == null || sv.own.getFrozenBefore() == 0 ? null : sv.own.getFrozenBefore();
		}
		boolean fresh = false;
		Map<Long, TransactionRecord> once = new LinkedHashMap<>(); // made again
		if (sv.remoteAcct)
		{
			if (sv.claims)
			{
				tradesOfVoided(sv).forEach(t -> sv.marks.put(t, null));
			}
			if (!sv.marks.isEmpty())
			{
				Survey trades = new Survey();
				trades.marks.putAll(sv.marks);
				sliced(() ->
				{
					AccountRuntime a = writable(hash);
					return a != null && survey(hash, a, trades, deadline(), Collections.emptySet());
				});
				sv.marks.putAll(trades.marks);
			}
			drop.addAll(sv.ownAcct);
			Set<String> ids = new HashSet<>();
			sv.ownLegacy.values().forEach(e -> ids.add(((TransactionRecord) e.getRecord()).getId()));
			// the same upgrade once more, by a rebuild: what it made then is what it made now
			boolean again = sv.siteFz != null && sv.siteFz.equals(sv.ownFz);
			fresh = sv.siteFz != null && sv.remoteFresh && !sv.remoteKept;
			for (Map.Entry<Long, JournalEntry> e : sv.ownLegacy.entrySet())
			{
				TransactionRecord x = (TransactionRecord) e.getValue().getRecord();
				if (!upgradeId(x.getId()).equals(x.getId()) && ids.contains(upgradeId(x.getId())))
				{
					drop.add(e.getKey()); // moved, and stopped before the one it was moved from died: once more
				}
				else if (sv.siteFz == null || !again && x.getClosedAt() >= sv.siteFz || fresh && !closed(x) || again && !fresh && fresh(x) && (sv.remoteKept || sv.remoteClosed)
					|| there.contains(x.getId()) && !(closed(x) ? !liveThere.contains(x.getId()) : sv.claims && sv.remoteVoided.contains(x.getId())))
				{
					drop.add(e.getKey());
					if (closed(x) && !again && !fresh && sv.siteFz != null && !sv.remoteTxIds.contains(x.getId()))
					{
						closedLater.add(e.getKey());
					}
				}
				// (closed there once and opened again, as the player had it still, or voided when a file was given back: under another id, if that
				// was taken back since)
				else if (closed(x) && (overlaps(x, sv.claimed) || overlaps(x, held) || there.contains(x.getId())))
				{
					overlapping.put(e.getKey(), x);
				}
				else
				{
					TransactionRecord y = sv.claims && sv.remoteVoided.contains(x.getId()) ? madeAgain(x, sv) : x;
					if (y == null || y == x && there.contains(x.getId()))
					{
						drop.add(e.getKey());
					}
					else if (overlaps(y, sv.claimed))
					{
						overlapping.put(e.getKey(), y);
					}
					else
					{
						claim(y, sv.claimed);
						if (y != x)
						{
							once.put(e.getKey(), y);
						}
					}
				}
			}
		}
		if (!overlapping.isEmpty())
		{
			Set<String> refs = new HashSet<>();
			for (TransactionRecord x : overlapping.values())
			{
				for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
				{
					legs.forEach(l -> refs.add(l.getRef()));
				}
			}
			Survey fills = new Survey();
			sliced(() ->
			{
				AccountRuntime a = writable(hash);
				return a != null && survey(hash, a, fills, deadline(), refs);
			});
			sv.fillQty.putAll(fills.fillQty);
		}
		// one that ended here takes no units, nothing of it goes elsewhere, and the site would refuse it
		Set<Long> canEnd = new HashSet<>(overlapping.keySet());
		canEnd.addAll(closedLater);
		Map<Long, End> ended = endedOf(hash, canEnd, sv.ownLegacy);
		// (it doesn't count, as it is later than the site's upgrade. That its order is another record's doesn't change that: Copied1x would
		// say it again)
		Set<Long> ofCopies = closedLater.isEmpty() ? closedLater : runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			Set<Long> out = new HashSet<>();
			for (long p : closedLater)
			{
				if (a != null && ended.containsKey(p) && hashesNow(hash, a).edits.namesACopy((TransactionRecord) sv.ownLegacy.get(p).getRecord()))
				{
					out.add(p);
				}
			}
			return out;
		}).join();
		overlapping.keySet().removeAll(ended.keySet());
		// (old stock both PCs closed, and then a trade of it was deleted before the site got the other one's line: this one says it now)
		drop.removeAll(ended.keySet());
		ended.forEach((p, end) ->
		{
			if (end == End.BY_CHOICE || ofCopies.contains(p) || !staysWhenEnded(sv.ownLegacy.get(p).getRecord()))
			{
				drop.add(p);
			}
		});
		ended.keySet().removeAll(drop);
		List<StoredRecord> moved = new ArrayList<>(), instead = new ArrayList<>();
		once.forEach((p, x) ->
		{
			drop.add(p);
			instead.add(StoredRecord.of(sv.ownLegacy.get(p).getArrivedAt(), sv.ownLegacy.get(p).getItems(), x));
		});
		for (Map.Entry<Long, TransactionRecord> e : overlapping.entrySet())
		{
			boolean numbers = hasNumbers(e.getValue());
			TransactionRecord open = numbers ? null : withoutTaken(e.getValue(), held, "");
			TransactionRecord x = numbers ? moveOnFreeUnits(e.getValue(), sv) : open == null ? null : withoutTaken(open, sv.claimed, "");
			if (x != null && !numbers)
			{
				x = x.toBuilder().id(MigrationBuild.Closings.next(x.getId(), there)).build();
			}
			drop.add(e.getKey());
			if (x == null && !numbers || soldThere(e.getValue(), sv.claimed))
			{
				continue; // other results hold all it closed, or count this sale
			}
			if (x == null)
			{
				// no room left (both 1.x files sold more of these buys than they hold): its numbers stay, on no lot
				onNoLot++;
				x = numbersOnly(e.getValue());
			}
			claim(x, sv.claimed);
			JournalEntry en = sv.ownLegacy.get(e.getKey());
			moved.add(StoredRecord.of(en.getArrivedAt(), en.getItems(), x));
		}
		instead.addAll(moved);
		int noLots = onNoLot;
		boolean startsAtZero = fresh;
		boolean onlyHere = sv.siteFz != null ? sv.recalculated && !fresh && sv.firstOnlyHere < sv.siteFz
			: sv.ownFz != null && (sv.firstOnlyHere < sv.ownFz || sv.hasRecipeOnlyHere());
		int[] counts = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null || !whole(a.store.state().section(SECTION)))
			{
				return null; // its folder was replaced meanwhile: what was read isn't its own
			}
			if (!drop.isEmpty())
			{
				if (!instead.isEmpty())
				{
					// in the task the old lines die in, and before them: a failed write, or a stop in between, can't lose a result
					runtime.engine().appendImported(hash, instead).join();
				}
				runtime.ledgerStore().markDead(hash, drop);
				hashes.remove(hash);
				acct(hash, a).acctLine = null;
				if (noLots > 0)
				{
					mergeCount(a, "legacyNumbersOnly", noLots);
				}
				if (!moved.isEmpty())
				{
					mergeCount(a, "legacyMoved", moved.size());
				}
				if (!sv.ownAcct.isEmpty())
				{
					mergeCount(a, "acctReplaced", sv.ownAcct.size());
				}
			}
			if (!ended.isEmpty())
			{
				Acct s = acct(hash, a);
				for (long p : ended.keySet())
				{
					voidsIt(hash, a, sv.ownLegacy.get(p).getItems(), sv.ownLegacy.get(p).getRecord());
				}
				s.refused.addAll(ended.keySet());
				s.dirty = true;
			}
			a.store.state().section(SECTION).addProperty(RECONCILED, true);
			if (!sv.held.isEmpty())
			{
				a.store.state().section(SECTION).addProperty(LOOK, look(a.store.state().section(SECTION)) | HELD_UNITS);
			}
			if (sv.remoteAcct)
			{
				// the past counts as the site has it, whatever this PC's upgrade chose
				MigrationMode own = V2Runtime.modeOf(a);
				runtime.countsLike(a, sv.siteFz == null ? MigrationMode.RECALC : startsAtZero ? MigrationMode.FRESH
					: sv.remoteKept || sv.remoteClosed || own != MigrationMode.FRESH ? MigrationMode.HYBRID : own);
				if (onlyHere)
				{
					a.store.state().section("migration").addProperty(Migrator.SITE_WAY, true);
				}
			}
			a.store.saveState();
			return new int[]{drop.size()};
		}).join();
		if (counts == null)
		{
			return false;
		}
		unreconciled.remove(hash);
		if (counts[0] > 0)
		{
			dropped += counts[0];
			log.info("sync v2: {} was on osrs.cloud already: {} lines of this PC's upgrade replaced ({} 1.x results moved onto"
				+ " free units, {} of them on no lot)", hash, counts[0], moved.size(), noLots);
			reload(hash, Collections.emptySet());
			runtime.engine().settleRemote().join();
		}
		if (isWriter(hash))
		{
			// a merge (V2Runtime.mergeInto) stopped the engine writing while it held the lease: it writes again
			startWriting(hash);
		}
		return true;
	}

	private static Set<String> tradesOfVoided(Survey sv)
	{
		Set<String> out = new HashSet<>();
		for (JournalEntry e : sv.ownLegacy.values())
		{
			TransactionRecord x = (TransactionRecord) e.getRecord();
			for (List<Leg> legs : sv.remoteVoided.contains(x.getId()) ? java.util.Arrays.asList(x.getInputs(), x.getOutputs())
				: Collections.<List<Leg>>emptyList())
			{
				legs.stream().filter(l -> Refs.isFill(l.getRef())).forEach(l -> out.add(Refs.id(l.getRef())));
			}
		}
		return out;
	}

	/**
	 * A 1.x result the site voided, under an id it doesn't know: the account gave the file back and has it again. Null when the site has
	 * that one already, from before a rebuild. {@code x} itself when a trade of it is deleted or excluded: it stays voided.
	 */
	private static TransactionRecord madeAgain(TransactionRecord x, Survey sv)
	{
		if (uses(x, id ->
		{
			TradeRecord t = sv.marks.get(id);
			return t == null || t.isDeleted() || t.isGivenBack() || t.isExcluded();
		}))
		{
			return x;
		}
		for (int n = 1; ; n++)
		{
			String suffix = ".r" + n;
			String id = x.getId().substring(0, Math.min(x.getId().length(), 62 - suffix.length())) + suffix; // (62: ".m" can follow)
			if (!sv.remoteVoided.contains(id) && !sv.remoteVoided.contains(id + ".m"))
			{
				return sv.remoteTxIds.contains(id) || sv.remoteTxIds.contains(id + ".m") ? null : x.toBuilder().id(id).build();
			}
		}
	}

	/** The id an upgrade gave a 1.x result that was made again ({@link #madeAgain}) or moved ({@code <id>.m}, {@code <id>.n}) since. */
	static String upgradeId(String id)
	{
		return MADE_SINCE.matcher(id).replaceFirst("");
	}

	/** A 1.x result that was made again after the account had given its file back ({@link #madeAgain}). */
	static boolean isMadeAgain(String id)
	{
		return MADE_AGAIN.matcher(id).find();
	}

	private static final java.util.regex.Pattern MADE_AGAIN = java.util.regex.Pattern.compile("\\.r\\d+(\\.[mn])?$");
	private static final java.util.regex.Pattern MADE_SINCE = java.util.regex.Pattern.compile("(\\.r\\d+)?(\\.[mn])?$");

	/** Whether the first pull brought this fill of ours. False too when that isn't known any more (2.0 stopped right after it). */
	private static boolean hasSite(Acct s, LedgerRecord fill)
	{
		return s.onSite != null && (s.onSite.contains(hash(fill)) || s.onSiteOtherwise.contains(hash(fill)));
	}

	/**
	 * What the player still has of the old stock ({@link StillHeld}) is open, also where the site has it closed: another PC upgraded the
	 * same file and nobody ticked it there, or it was ticked after the first sync. That closing ends, and one of its other units takes its
	 * place. And what the player said to have and doesn't have any more is closed, whichever PC it was said on and whatever that one's file has
	 * ({@link StillHeld#closings}). The account's writer does that; a PC that isn't it asks for the lease as long as there is something to do.
	 * Sync thread.
	 */
	private boolean openHeld(String hash)
	{
		if (leftOut.contains(hash) || heldClosed.contains(hash) && !isWriter(hash))
		{
			return false; // (once it is on again; or looked at already)
		}
		Survey sv = new Survey();
		boolean[] here = {false};
		sliced(() ->
		{
			AccountRuntime a = writable(hash);
			JsonObject section = a == null ? null : a.store.state().section(SECTION);
			here[0] = a != null && whole(section) && !unreconciled.contains(hash) && (look(section) & HELD_UNITS) != 0
				&& V2Runtime.modeOf(a) != MigrationMode.RECALC;
			return here[0] && survey(hash, a, sv, deadline(), null);
		});
		if (!here[0])
		{
			return false;
		}
		java.util.Collection<DecisionRecord> notes = StillHeld.notes(sv.held);
		Map<String, List<long[]>> held = StillHeld.units(notes);
		List<TransactionRecord> closings = new ArrayList<>(sv.remoteLive.values());
		sv.ownLegacy.values().forEach(e -> closings.add((TransactionRecord) e.getRecord()));
		closings.removeIf(x -> x.getMethod() != Method.LEGACY || !closed(x) || !overlaps(x, held) || sv.remoteVoided.contains(x.getId()));
		Set<String> ids = new HashSet<>(sv.remoteTxIds);
		sv.ownLegacy.values().forEach(e -> ids.add(((TransactionRecord) e.getRecord()).getId()));
		int[] items = sv.held.stream().mapToInt(d -> ((DecisionRecord) d).getItemId()).distinct().toArray();
		Map<String, List<long[]>> closed = new HashMap<>();
		sv.closings.values().stream().filter(x -> !sv.opened.contains(x.getId())).forEach(x -> claim(x, closed));
		sv.ownLegacy.values().stream().map(e -> (TransactionRecord) e.getRecord()).filter(x -> closed(x) && !sv.opened.contains(x.getId()))
			.forEach(x -> claim(x, closed));
		boolean opened = java.util.stream.Stream.concat(sv.closings.values().stream(), sv.ownLegacy.values().stream().map(e -> (TransactionRecord) e.getRecord()))
			.anyMatch(x -> closed(x) && sv.opened.contains(x.getId()) && overlaps(x, held));
		int[] traded = opened ? java.util.Arrays.stream(items).filter(sv.tradedHere::contains).toArray() : new int[0];
		if (traded.length > 0)
		{
			// (the PC that opened it can have done so before it knew of a sale made here, and may not write the account any more)
			runtime.read(() -> runtime.engine().writesResults(hash, traded)).join();
		}
		List<StoredRecord> again = runtime.read(() -> closedAgain(hash, sv, closed, ids)).join();
		if (!(closings.isEmpty() && again.isEmpty()) && !runtime.read(() -> runtime.engine().writesResults(hash, items)).join())
		{
			heldClosed.add(hash);
			return false;
		}
		heldClosed.remove(hash);
		boolean any = !(closings.isEmpty() && again.isEmpty()) && runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			boolean ends = a != null && !again.isEmpty();
			if (ends)
			{
				runtime.engine().appendImported(hash, again).join();
			}
			for (TransactionRecord x : a == null ? Collections.<TransactionRecord>emptyList() : closings)
			{
				if (ended(hash, a, x) != End.NO)
				{
					continue;
				}
				// (a closing is of one item)
				int[] item = notes.stream().filter(d -> x.getInputs().stream().anyMatch(l -> l.getRef().equals(d.getRefs().get(0))))
					.mapToInt(DecisionRecord::getItemId).distinct().toArray();
				long now = runtime.options().now();
				List<StoredRecord> lines = new ArrayList<>();
				lines.add(StoredRecord.of(now, item, VoidRecord.builder().transactionId(x.getId()).at(now).reason(STILL_HELD).build()));
				TransactionRecord left = withoutTaken(x, held, "");
				if (left != null)
				{
					String id = MigrationBuild.Closings.next(x.getId(), ids);
					ids.add(id);
					lines.add(StoredRecord.of(now, item, left.toBuilder().id(id).build()));
				}
				runtime.engine().appendImported(hash, lines).join();
				ends = true;
			}
			return ends;
		}).join();
		if (any)
		{
			log.info("sync v2: {}: old stock is open again, or closed, as the player said", hash);
			hashes.remove(hash);
			reload(hash, Collections.emptySet());
			runtime.engine().settleRemote().join();
		}
		looked(hash, HELD_UNITS);
		return any;
	}

	/** What is to close of the units the player doesn't have any more. Not of a purchase that doesn't count now. Ledger thread. */
	private List<StoredRecord> closedAgain(String hash, Survey sv, Map<String, List<long[]>> closed, Set<String> ids) throws IOException
	{
		AccountRuntime a = writable(hash);
		Long at = sv.siteFz != null ? sv.siteFz : sv.ownFz;
		if (a == null || at == null)
		{
			return Collections.emptyList();
		}
		TransactionRecord like = MigrationBuild.closing(hash, V2Runtime.modeOf(a), at);
		List<StoredRecord> out = new ArrayList<>();
		for (StoredRecord s : StillHeld.closings(sv.held, closed, a.store, runtime.ledgerStore().dead(hash), ids, like, runtime.options().now()))
		{
			if (hashesNow(hash, a).edits.ends((TransactionRecord) s.getRecord()) == End.NO)
			{
				out.add(s);
			}
		}
		return out;
	}

	/** Why a closing ended: the player has the stock still. */
	private static final String STILL_HELD = "held";

	/** Accounts whose site has units closed that the player still has, or open that the player doesn't, and which another PC writes. */
	private final Set<String> heldClosed = ConcurrentHashMap.newKeySet();

	/** Closed by an upgrade that starts at zero. */
	private static boolean fresh(TransactionRecord x)
	{
		return MigrationBuild.STARTS_AT_ZERO.equals(x.getProvenance());
	}

	/** What a result says, whoever calculated it and when. */
	private static long result(TransactionRecord x)
	{
		return hash(x.toBuilder().id(null).account(null).createdAt(null).supersedes(null).build());
	}

	/** Old stock an upgrade closed, not a sale or recipe as 1.x counted it. */
	private static boolean closed(TransactionRecord x)
	{
		return x.getType() == TxKind.WRITEOFF;
	}

	/**
	 * One slice of a survey; true when there is more. {@code fillsOf} null: the site's account records and results and
	 * this PC's own; otherwise only the sizes of these fills. Ledger thread.
	 */
	private boolean survey(String hash, AccountRuntime a, Survey sv, long deadline, Set<String> fillsOf) throws IOException
	{
		Set<Long> dead = runtime.ledgerStore().dead(hash);
		List<YearMonth> months = a.store.months();
		sv.recalculated = V2Runtime.modeOf(a) == MigrationMode.RECALC;
		for (; sv.month < months.size(); sv.month++, sv.resume = -1)
		{
			YearMonth m = months.get(sv.month);
			long[] stoppedAt = {-1};
			a.store.scanMonthFrom(m, Math.max(0, sv.resume), en ->
			{
				if (System.nanoTime() > deadline)
				{
					stoppedAt[0] = JournalLines.offsetOf(en.getPosition());
					throw AccountStore.StopScan.INSTANCE;
				}
				long p = en.getPosition();
				LedgerRecord r = en.getRecord();
				if (dead.contains(p))
				{
					return;
				}
				if (fillsOf != null)
				{
					if (r instanceof FillRecord && fillsOf.contains(((FillRecord) r).ref()))
					{
						sv.fillQty.merge(((FillRecord) r).ref(), ((FillRecord) r).getQty(), Long::sum); // fills are deltas
					}
					else if (r instanceof TradeRecord && sv.marks.containsKey(((TradeRecord) r).getId()))
					{
						sv.marks.merge(((TradeRecord) r).getId(), (TradeRecord) r, (x, y) -> Edits.markedAt(x) > Edits.markedAt(y) ? x : y);
					}
				}
				else if (r instanceof FillRecord)
				{
					if (!en.isRemote() && ((FillRecord) r).getQuality() != com.flippingutilities.v2.model.Quality.LEGACY)
					{
						sv.tradedHere.add(((FillRecord) r).getItemId());
					}
					if (!en.isRemote() && !((FillRecord) r).isBuy() && (sv.recalculated || sv.siteFz == null) && !hasSite(acct(hash, a), r))
					{
						sv.firstOnlyHere = Math.min(sv.firstOnlyHere, ((FillRecord) r).getAtMin());
					}
				}
				else if (Edits.isStillHeld(r))
				{
					sv.held.add(r);
				}
				else if (r instanceof DecisionRecord)
				{
					if (((DecisionRecord) r).getOp() == DecisionOp.RECIPE && ((DecisionRecord) r).getRef() != null)
					{
						sv.recipes.add(((DecisionRecord) r).getRef());
					}
				}
				else if (r instanceof VoidRecord)
				{
					if (STILL_HELD.equals(((VoidRecord) r).getReason()))
					{
						sv.opened.add(((VoidRecord) r).getTransactionId());
					}
					if (en.isRemote())
					{
						sv.remoteVoided.add(((VoidRecord) r).getTransactionId());
						sv.remoteLive.remove(((VoidRecord) r).getTransactionId());
					}
				}
				else if (r instanceof AccountRecord)
				{
					if (en.isRemote())
					{
						AccountRecord ar = (AccountRecord) r;
						sv.remoteAcct = true;
						if (ar.getFrozenBefore() != null)
						{
							sv.siteFz = ar.getFrozenBefore() == 0 ? null : ar.getFrozenBefore();
						}
					}
					else
					{
						sv.ownAcct.add(p);
						AccountRecord ar = (AccountRecord) r;
						sv.own = sv.own == null || editedAt(ar) >= editedAt(sv.own) ? ar : sv.own;
						sv.ownFz = ar.getFrozenBefore();
					}
				}
				else if (r instanceof TransactionRecord)
				{
					TransactionRecord x = (TransactionRecord) r;
					if (en.isRemote())
					{
						sv.remoteTxIds.add(x.getId());
						sv.remoteKept |= x.getMethod() == Method.LEGACY && !closed(x);
						sv.remoteClosed |= x.getMethod() == Method.LEGACY && closed(x);
						sv.remoteFresh |= x.getMethod() == Method.LEGACY && fresh(x);
						if (x.getMethod() == Method.LEGACY && closed(x))
						{
							sv.closings.put(x.getId(), x);
						}
						if (!sv.remoteVoided.contains(x.getId()))
						{
							sv.remoteLive.put(x.getId(), x);
						}
					}
					else if (x.getMethod() == Method.LEGACY)
					{
						sv.ownLegacy.put(p, en);
					}
					else
					{
						sv.ownDerived.put(result(x), p);
					}
				}
			});
			if (stoppedAt[0] >= 0)
			{
				sv.resume = stoppedAt[0];
				return true;
			}
		}
		return false;
	}

	private static long editedAt(AccountRecord r)
	{
		return r.getModifiedAt() == null ? 0 : r.getModifiedAt();
	}

	/**
	 * A 1.x result whose legs collide with units already used, moved onto free units of the same fills (the lowest free
	 * range of each leg's size); null when a fill has no such room (or a leg is on a movement). 1.x's numbers stay.
	 */
	private static TransactionRecord moveOnFreeUnits(TransactionRecord x, Survey sv)
	{
		Map<String, List<long[]>> taken = new HashMap<>();
		sv.claimed.forEach((k, v) -> taken.put(k, new ArrayList<>(v)));
		List<List<Leg>> sides = new ArrayList<>();
		for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			List<Leg> out = new ArrayList<>();
			for (Leg l : legs)
			{
				List<long[]> used = taken.computeIfAbsent(l.getRef(), k -> new ArrayList<>());
				if (!overlapsAny(l.getFrom(), l.getTo(), used))
				{
					used.add(new long[]{l.getFrom(), l.getTo()});
					out.add(l);
					continue;
				}
				Long size = sv.fillQty.get(l.getRef());
				if (size == null)
				{
					return null;
				}
				long at = freeRange(used, l.qty(), size);
				if (at < 0)
				{
					return null;
				}
				used.add(new long[]{at, at + l.qty()});
				out.add(Leg.of(l.getRef(), at, at + l.qty()));
			}
			sides.add(out);
		}
		String id = x.getId() + ".m";
		return x.toBuilder().id(id.length() <= 64 ? id : x.getId().substring(0, 62) + ".m").clearInputs().inputs(sides.get(0))
			.clearOutputs().outputs(sides.get(1)).build();
	}

	/** A 1.x result kept for its numbers only (reports), on no lot: what 1.x did with a sale it couldn't match. */
	private static TransactionRecord numbersOnly(TransactionRecord x)
	{
		return numbersOnly(x, ".m");
	}

	/** {@link #numbersOnly(TransactionRecord)} under {@code <id><suffix>} (a moved result's own suffix replaced). */
	static TransactionRecord numbersOnly(TransactionRecord x, String suffix)
	{
		String base = x.getId().endsWith(".m") ? x.getId().substring(0, x.getId().length() - 2) : x.getId();
		String id = base + suffix;
		return x.toBuilder().id(id.length() <= 64 ? id : base.substring(0, 64 - suffix.length()) + suffix).clearInputs()
			.clearOutputs().clearMakes().build();
	}

	/** Those of the lines whose 1.x result has {@link #ended} here. */
	private Map<Long, End> endedOf(String hash, Set<Long> lines, Map<Long, JournalEntry> ownLegacy)
	{
		return lines.isEmpty() ? new HashMap<>() : runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			Map<Long, End> out = new HashMap<>();
			for (long p : lines)
			{
				End end = a == null ? End.NO : ended(hash, a, (TransactionRecord) ownLegacy.get(p).getRecord());
				if (end != End.NO)
				{
					out.put(p, end);
				}
			}
			return out;
		}).join();
	}

	/** The lowest start of {@code qty} free units in {@code [0, size)}, or -1. */
	private static long freeRange(List<long[]> used, long qty, long size)
	{
		List<long[]> sorted = new ArrayList<>(used);
		sorted.sort((p, q) -> Long.compare(p[0], q[0]));
		long at = 0;
		for (long[] u : sorted)
		{
			if (u[0] - at >= qty)
			{
				break;
			}
			at = Math.max(at, u[1]);
		}
		return at + qty <= size ? at : -1;
	}

	private static boolean overlaps(TransactionRecord x, Map<String, List<long[]>> claimed)
	{
		for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			for (Leg l : legs)
			{
				if (overlapsAny(l.getFrom(), l.getTo(), claimed.getOrDefault(l.getRef(), Collections.emptyList())))
				{
					return true;
				}
			}
		}
		return false;
	}

	/** Whether another result counts what this one sold: the sale itself, not only the stock it came from. */
	private static boolean soldThere(TransactionRecord x, Map<String, List<long[]>> claimed)
	{
		return x.getOutputs().stream().anyMatch(l -> overlapsAny(l.getFrom(), l.getTo(), claimed.getOrDefault(l.getRef(), Collections.emptyList())));
	}

	private static boolean overlapsAny(long from, long to, List<long[]> used)
	{
		for (long[] u : used)
		{
			if (from < u[1] && u[0] < to)
			{
				return true;
			}
		}
		return false;
	}

	private static void claim(TransactionRecord x, Map<String, List<long[]>> units)
	{
		for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
		{
			for (Leg l : legs)
			{
				units.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new long[]{l.getFrom(), l.getTo()});
			}
		}
	}

	// ------------------------------------------------------------------ old orders under two ids

	/** Accounts another PC sent old orders of since this one compared its own with them. */
	private final Set<String> oldOrders = ConcurrentHashMap.newKeySet();
	/** Accounts another PC sends right now, perhaps: the round ({@link #rounds}) the last such line came in, and when the last old order did (or 0). */
	private final Map<String, long[]> theirLines = new ConcurrentHashMap<>();
	/** Accounts that wait for more of them, and were compared with all that came so far. */
	private final Set<String> comparedSoFar = ConcurrentHashMap.newKeySet();
	/** Accounts being made again with the site's ids; how often that failed. */
	private final Set<String> renaming = ConcurrentHashMap.newKeySet();
	private final Map<String, Integer> notRenamed = new ConcurrentHashMap<>();
	/** The orders this client gave the site's ids (account, how often it was restored, own id and the site's), and how often: not for ever. */
	private final Map<String, Integer> madeAgain = new ConcurrentHashMap<>();

	private volatile boolean waitsForOthers;

	@Override
	public boolean waitsForOthers()
	{
		return waitsForOthers;
	}

	private volatile boolean othersWrote;
	/** How often the site said that this PC has everything, or this PC pulled what was missing: once in a round. */
	private volatile long rounds;

	@Override
	public void behind(boolean others)
	{
		othersWrote = others;
		if (!others)
		{
			rounds++;
		}
	}

	/** Pulled lines of the account that this PC didn't have. */
	private void noteTheirs(String hash, List<StoredRecord> lines)
	{
		boolean old = lines.stream().anyMatch(l -> l.getRecord() instanceof TradeRecord && OldOrders.isOld((TradeRecord) l.getRecord()));
		if (old)
		{
			oldOrders.add(hash);
			comparedSoFar.remove(hash);
		}
		// (what this PC sent itself comes back too, after a rebuild: nobody else sends then)
		if (othersWrote && (old || lines.stream().anyMatch(l -> l.getRecord() instanceof AccountRecord)))
		{
			theirs(hash, old);
		}
	}

	/** Another PC sent lines of the account in this round. */
	private void theirs(String hash, boolean old)
	{
		long[] last = theirLines.get(hash);
		theirLines.put(hash, new long[]{rounds, old ? runtime.options().now() : last == null ? 0 : last[1]});
	}

	/** Whether more old orders of the account can be on their way from another PC. */
	private boolean stillSending(String hash)
	{
		long[] last = theirLines.get(hash);
		if (last == null)
		{
			return false;
		}
		// the round they came in counts itself, the next one says whether anything came after them
		if (rounds < last[0] + 2 || Math.abs(runtime.options().now() - last[1]) < STILL_SENDING_MS) // (the clock can be set back meanwhile)
		{
			return true;
		}
		theirLines.remove(hash);
		return false;
	}

	@Override
	public void sentBehind(List<Outgoing> sent)
	{
		othersWrote = true;
		runtime.read(() ->
		{
			for (Outgoing g : sent)
			{
				AccountRuntime a = g.getRecord() instanceof AccountRecord ? writable(g.getAccount()) : null;
				if (a != null && !registered(a.store.state().section(SECTION)))
				{
					// this PC found no such account there, and another one wrote since: it can have been first. Its lines come with the
					// next pull then; when none do, it wrote something else, and this PC goes on
					a.store.state().section(SECTION).addProperty(RECONCILED, false);
					a.store.saveState();
					unreconciled.add(g.getAccount());
				}
			}
			return null;
		}).join();
	}

	/**
	 * Orders of this PC's 1.x file that the site has under other ids ({@link OldOrders}) get the site's: the account is made again from
	 * the file with those. True while what is here can't go up: that runs, or another PC is still sending its orders.
	 */
	private boolean takesTheirIds(String hash)
	{
		if (renaming.contains(hash))
		{
			return true;
		}
		if (comparedSoFar.contains(hash) && stillSending(hash))
		{
			return true; // (not read again in every round: once more when the wait is over)
		}
		comparedSoFar.remove(hash);
		JsonObject[] claim = {null};
		String[] file = {null};
		Map<String, String> orderIds = new HashMap<>();
		Boolean late = runtime.read(() ->
		{
			AccountRuntime a = writable(hash);
			if (a == null || !runtime.isItsOwn(a))
			{
				return null;
			}
			if (a.store.state().claim() != null)
			{
				claim[0] = a.store.state().claim().deepCopy();
				file[0] = a.v1.fileName();
				orderIds.putAll(a.v1.orderIds());
			}
			return a.store.state().section(SECTION).has(OLD_LATE);
		}).join();
		if (late == null)
		{
			return false; // nothing of it goes up
		}
		Set<String> ofFiles = null;
		if (claim[0] != null)
		{
			try
			{
				ofFiles = Claims.orders(runtime.profile().gameRoot(), hash, file[0], orderIds, claim[0]);
			}
			catch (IOException e)
			{
				log.warn("sync v2: {}: the 1.x file it took over can't be read, so its old orders keep their ids", hash, e);
			}
		}
		OldOrders orders = new OldOrders(late || ofFiles != null, ofFiles); // (such a file can be much older than the day it came)
		sliced(() -> !shared.read(this::linesOf, deadline()));
		do
		{
			sliced(() ->
			{
				AccountRuntime a = writable(hash);
				return a != null && whole(a.store.state().section(SECTION))
					&& orders.read(a.store, runtime.ledgerStore().dead(hash), sentOf(hash, a),
					t -> isAnothersHere(hash, a, t), deadline());
			});
		}
		while (orders.readAgain());
		Map<String, String> ids = orders.ids();
		// (a backup from before that brings the ids it had back, as often as the player restores one)
		String since = hash + "|" + runtime.restores(hash) + "|";
		ids.entrySet().removeIf(e -> madeAgain.getOrDefault(since + e, 0) >= 3); // (and it has its own id again each time)
		if (ids.isEmpty() || notRenamed.getOrDefault(hash, 0) >= 3)
		{
			boolean unsent = orders.unmatched();
			runtime.read(() ->
			{
				AccountRuntime a = writable(hash);
				if (a != null && unsent && !a.store.state().section(SECTION).has(OLD_UNSENT))
				{
					a.store.state().section(SECTION).addProperty(OLD_UNSENT, true);
					a.store.saveState();
				}
				return null;
			}).join();
			boolean waits = unsent && stillSending(hash);
			if (waits)
			{
				comparedSoFar.add(hash);
			}
			return waits;
		}
		log.info("sync v2: {}: {} orders from before 1.x gave them ids are on the site under others; made again with the site's", hash,
			ids.size());
		renaming.add(hash);
		runtime.renameOrders(hash, ids).whenComplete((done, e) ->
		{
			if (e != null || !done)
			{
				notRenamed.merge(hash, 1, Integer::sum);
				log.warn("sync v2: {}: its old orders keep their ids for now", hash, e);
			}
			else
			{
				ids.entrySet().forEach(x -> madeAgain.merge(since + x, 1, Integer::sum));
			}
			renaming.remove(hash);
		});
		return true;
	}

	/** Whether the trade goes up as that of another account of this computer. What is known of that one isn't noted yet. Ledger thread. */
	private boolean isAnothersHere(String hash, AccountRuntime a, TradeRecord t)
	{
		return shared.whose(hash, t.getId(), sharedWith(a.store.state().section(SECTION)), new HashMap<>()) == SharedTrades.Whose.OTHERS;
	}

	/** Lines of the account that went up from this folder, or are on the site as they are here. Ledger thread. */
	private java.util.function.Predicate<JournalEntry> sentOf(String hash, AccountRuntime a) throws IOException
	{
		Acct s = acct(hash, a);
		JsonObject cursors = cursors(a.store.state().section(SECTION), PUSHED);
		return en -> s.answered.contains(en.getPosition()) || s.onSite != null && s.onSite.contains(hash(en.getRecord()))
			|| JournalLines.offsetOf(en.getPosition()) < cursorOf(cursors, JournalLines.monthOf(en.getPosition()));
	}

	/** Marks the account as needing a reconcile at its next complete pull (a 1.x history merged into it here). */
	void needsReconcile(String hash)
	{
		unreconciled.add(hash);
	}

	// ------------------------------------------------------------------ hashes

	/** Runs one ledger task in which {@link #hashesNow} looks at each journal once. */
	private <T> T inOneTask(Callable<T> task) throws Exception
	{
		current = new HashMap<>();
		try
		{
			return task.call();
		}
		finally
		{
			current = null;
		}
	}

	/**
	 * {@link #hashesOf}, whole. Finding out that nothing was appended asks every month's file for its size (50 ms and more with
	 * a few years of months), so a task that needs them for each of its lines looks once. Ledger thread.
	 */
	private Hashes hashesNow(String account, AccountRuntime a) throws IOException
	{
		Hashes h = current == null ? null : current.get(account);
		if (h != null && h == hashes.get(account) && h.store == a.store)
		{
			return h;
		}
		h = hashesOf(account, a, Long.MAX_VALUE);
		if (current != null)
		{
			current.put(account, h);
		}
		return h;
	}

	/**
	 * Content hashes and transaction ids of an account's journal, brought up to date with what was appended since; reads
	 * until {@code deadline} (then {@link Hashes#complete} is false and the next call goes on). Ledger thread.
	 */
	private Hashes hashesOf(String account, AccountRuntime a, long deadline) throws IOException
	{
		Hashes h = hashes.get(account);
		if (h == null || h.store != a.store)
		{
			h = new Hashes(a.store);
			hashes.put(account, h);
		}
		Set<Long> dead = runtime.ledgerStore().dead(account);
		JsonObject derivedCursors = cursors(a.store.state().section(SECTION), PUSHED_DERIVED);
		JsonObject factCursors = cursors(a.store.state().section(SECTION), PUSHED);
		Acct s = acct(account, a);
		h.complete = true;
		// every call reads one line at least: a slice whose budget went on finding where to resume still moves on
		boolean[] progressed = {false};
		for (YearMonth m : a.store.months())
		{
			long from = h.upTo.getOrDefault(m, 0L);
			long end = a.store.monthEnd(m);
			if (end <= from)
			{
				continue;
			}
			long derivedCursor = cursorOf(derivedCursors, m);
			long factCursor = cursorOf(factCursors, m);
			Hashes hh = h;
			long[] stoppedAt = {-1};
			a.store.scanMonthFrom(m, from, en ->
			{
				long p = en.getPosition();
				if (progressed[0] && System.nanoTime() > deadline)
				{
					stoppedAt[0] = JournalLines.offsetOf(p);
					throw AccountStore.StopScan.INSTANCE;
				}
				progressed[0] = true;
				if (dead.contains(p))
				{
					return;
				}
				LedgerRecord r = en.getRecord();
				long hash = hash(r);
				hh.add(hash);
				hh.edits.line(r, !en.isRemote(), en.getArrivedAt(), p, en.getItems());
				if (r instanceof TradeRecord && ((TradeRecord) r).isGivenBack())
				{
					hh.givenBack.add(idHash(((TradeRecord) r).getId()));
				}
				if (!en.isRemote())
				{
					LedgerRecord sent = LatestEdits.dated(r);
					if (sent != r)
					{
						hh.add(hash(sent)); // it comes back as it was sent
					}
					if (needsProducts(r))
					{
						(r instanceof DecisionRecord ? hh.ownChoices : hh.ownProducts).add(p);
					}
				}
				if (r instanceof FillRecord && !en.isRemote() && ((FillRecord) r).getQuality() != com.flippingutilities.v2.model.Quality.LEGACY
					&& (JournalLines.offsetOf(p) >= factCursor || s.retry.containsKey(p) || s.refused.contains(p)))
				{
					if (hh.ownFills.get(hash) == LongLongMap.MISSING)
					{
						hh.ownFills.put(hash, p);
						hh.ownUnits.add(units((FillRecord) r));
					}
				}
				else if (r instanceof FillRecord && !en.isRemote() && s.onSite != null)
				{
					hh.ownUnits.add(units((FillRecord) r));
				}
				if (r instanceof TransactionRecord)
				{
					long id = idHash(((TransactionRecord) r).getId());
					hh.txPos.put(id, en.isRemote() ? -1 : p);
					int[] items = en.getItems();
					if (items != null && (items.length > 1 || items.length == 1 && items[0] != hh.items.resolve(r)))
					{
						hh.severalItems.put(id, items);
					}
				}
				else if (r instanceof VoidRecord)
				{
					hh.voidPos.put(voidHash(((VoidRecord) r).getTransactionId()), en.isRemote() ? -1 : p);
					if (en.isRemote() && SITE_REASONS.contains(String.valueOf(((VoidRecord) r).getReason())))
					{
						hh.siteVoids.add(StoredRecord.of(en.getArrivedAt(), new int[0], r));
					}
				}
				if (engineLot(r))
				{
					hh.lots.merge(((MovementRecord) r).getId(), en, (x, y) ->
						com.flippingutilities.v2.ledger.LedgerEngine.newerLot(x.getArrivedAt(), x.getPosition(), y.getArrivedAt(), y.getPosition()) ? y : x);
				}
				hh.items.resolve(r);
				if (!en.isRemote() && derived(r) && JournalLines.offsetOf(p) >= derivedCursor)
				{
					hh.ownDerived.put(hash, p);
				}
			});
			if (stoppedAt[0] >= 0)
			{
				h.upTo.put(m, stoppedAt[0]);
				h.complete = false;
				return h;
			}
			h.upTo.put(m, end);
		}
		return h;
	}

	/** Content hashes of an account's lines, its transaction ids, and its own derived lines past their cursor. */
	private static final class Hashes
	{
		final AccountStore store;
		final Map<YearMonth, Long> upTo = new HashMap<>();
		final LongSet lines = new LongSet();
		/** Transaction id hash → position (-1 for a pulled one). */
		final LongLongMap txPos = new LongLongMap();
		/** Voided transaction id hash → position of the void (-1 for a pulled one). */
		final LongLongMap voidPos = new LongLongMap();
		/** Content hash → position of this PC's derived lines not acknowledged when read. */
		final LongLongMap ownDerived = new LongLongMap();
		/**
		 * Content hash → position of a fill 2.0 recorded on this PC that the site hadn't accepted when read. Few: they go up at once.
		 * But all of them after a rebuild, so only this and {@link #units} are kept.
		 */
		final LongLongMap ownFills = new LongLongMap();
		final LongSet ownUnits = new LongSet();
		/** The trades the account gave back (hashes of their ids). */
		final LongSet givenBack = new LongSet();
		final LatestEdits edits = new LatestEdits();
		/** The item of every trade, movement and result, and those of results on several, or on trades that aren't the account's any more. */
		final com.flippingutilities.v2.storage.ItemResolver items = new com.flippingutilities.v2.storage.ItemResolver();
		final Map<Long, int[]> severalItems = new HashMap<>();
		/** Voids the site made, until they were looked at ({@link #keepLatestEdits}). */
		final List<StoredRecord> siteVoids = new ArrayList<>();
		/** The line that counts of every lot the engine made ({@link LedgerSync#newest}). */
		final Map<String, JournalEntry> lots = new HashMap<>();
		/** This PC's choices, and results and lots, of recipes with several products ({@link LedgerSync#needsProducts}). */
		final Set<Long> ownChoices = new HashSet<>();
		final Set<Long> ownProducts = new HashSet<>();
		boolean complete;

		Hashes(AccountStore store)
		{
			this.store = store;
		}

		boolean add(long h)
		{
			return lines.add(h);
		}

		/**
		 * The items of a pulled result or void that came without: what the site makes itself doesn't say. They go into the
		 * journal, where an item's lines are read by item. A void missing there would let its result count again at the next
		 * recalculation, and have the one made instead of it voided.
		 */
		int[] itemsOf(LedgerRecord r)
		{
			if (r instanceof VoidRecord)
			{
				int[] several = severalItems.get(idHash(((VoidRecord) r).getTransactionId()));
				if (several != null)
				{
					return several;
				}
				int item = items.resolve(r);
				return item == com.flippingutilities.v2.storage.ItemResolver.UNKNOWN ? new int[0] : new int[]{item};
			}
			Set<Integer> out = new TreeSet<>();
			TransactionRecord x = (TransactionRecord) r;
			for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs(), x.getMakes()))
			{
				for (Leg l : legs)
				{
					int item = items.itemOfRef(l.getRef());
					if (item != com.flippingutilities.v2.storage.ItemResolver.UNKNOWN)
					{
						out.add(item);
					}
				}
			}
			return out.stream().mapToInt(Integer::intValue).toArray();
		}
	}

	/** A set of 64-bit values (open addressing, no boxing: a large history holds hundreds of thousands of lines). */
	static final class LongSet
	{
		private long[] table = new long[1 << 12];
		private boolean hasZero;
		private int size;

		/** Adds a value; false when it was there already. */
		boolean add(long h)
		{
			if (h == 0)
			{
				boolean had = hasZero;
				hasZero = true;
				return !had;
			}
			if ((size + 1) * 2 > table.length)
			{
				long[] old = table;
				table = new long[old.length * 2];
				size = 0;
				for (long x : old)
				{
					if (x != 0)
					{
						insert(x);
					}
				}
			}
			return insert(h);
		}

		boolean contains(long h)
		{
			if (h == 0)
			{
				return hasZero;
			}
			int mask = table.length - 1;
			int i = (int) (h ^ (h >>> 32)) & mask;
			while (table[i] != 0)
			{
				if (table[i] == h)
				{
					return true;
				}
				i = (i + 1) & mask;
			}
			return false;
		}

		private boolean insert(long h)
		{
			int mask = table.length - 1;
			int i = (int) (h ^ (h >>> 32)) & mask;
			while (table[i] != 0)
			{
				if (table[i] == h)
				{
					return false;
				}
				i = (i + 1) & mask;
			}
			table[i] = h;
			size++;
			return true;
		}
	}

	/** A map from 64-bit keys to longs (open addressing; key 0 is remapped). */
	static final class LongLongMap
	{
		static final long MISSING = Long.MIN_VALUE;
		private long[] keys = new long[1 << 10];
		private long[] values = new long[1 << 10];
		private int size;

		void put(long k, long v)
		{
			if (k == 0)
			{
				k = 1;
			}
			if ((size + 1) * 2 > keys.length)
			{
				long[] ok = keys, ov = values;
				keys = new long[ok.length * 2];
				values = new long[ok.length * 2];
				size = 0;
				for (int i = 0; i < ok.length; i++)
				{
					if (ok[i] != 0)
					{
						insert(ok[i], ov[i]);
					}
				}
			}
			insert(k, v);
		}

		long get(long k)
		{
			if (k == 0)
			{
				k = 1;
			}
			int mask = keys.length - 1;
			int i = (int) (k ^ (k >>> 32)) & mask;
			while (keys[i] != 0)
			{
				if (keys[i] == k)
				{
					return values[i];
				}
				i = (i + 1) & mask;
			}
			return MISSING;
		}

		private void insert(long k, long v)
		{
			int mask = keys.length - 1;
			int i = (int) (k ^ (k >>> 32)) & mask;
			while (keys[i] != 0)
			{
				if (keys[i] == k)
				{
					values[i] = v;
					return;
				}
				i = (i + 1) & mask;
			}
			keys[i] = k;
			values[i] = v;
			size++;
		}
	}

	static long idHash(String id)
	{
		return fnv("x|" + id);
	}

	static long voidHash(String txId)
	{
		return fnv("xv|" + txId);
	}

	/**
	 * 64-bit FNV-1a of what makes a line the same: a fill's trade id and sequence (a second copy would count its units
	 * twice, whatever the server added to it), otherwise the record's canonical line (a repeated trade line or choice
	 * is harmless).
	 */
	static long hash(LedgerRecord r)
	{
		String key;
		if (r instanceof FillRecord)
		{
			key = "f|" + ((FillRecord) r).getTradeId() + "|" + ((FillRecord) r).getSeq();
		}
		else
		{
			// a journal implies its account, the wire carries it: the same line either way
			JsonObject o = RecordCodec.toJson(r);
			o.remove("ac");
			key = o.toString();
		}
		return fnv(key);
	}

	static long fnv(String key)
	{
		long h = 0xcbf29ce484222325L;
		for (byte b : key.getBytes(StandardCharsets.UTF_8))
		{
			h ^= b & 0xff;
			h *= 0x100000001b3L;
		}
		return h;
	}

	static String accountOf(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).getAccount();
		}
		if (r instanceof FillRecord)
		{
			return ((FillRecord) r).getAccount();
		}
		if (r instanceof TransactionRecord)
		{
			return ((TransactionRecord) r).getAccount();
		}
		if (r instanceof DecisionRecord)
		{
			return ((DecisionRecord) r).getAccount();
		}
		if (r instanceof MovementRecord)
		{
			return ((MovementRecord) r).getAccount();
		}
		if (r instanceof AccountRecord)
		{
			return ((AccountRecord) r).getId();
		}
		if (r instanceof SuggestionRecord)
		{
			return ((SuggestionRecord) r).getAccount();
		}
		if (r instanceof PolicyRecord)
		{
			return ((PolicyRecord) r).getAccount();
		}
		return null;
	}

	private long timeOf(LedgerRecord r)
	{
		Long natural = JournalLines.naturalTime(r);
		return natural != null ? natural : runtime.options().now();
	}

	// ------------------------------------------------------------------ writer flag

	@Override
	public void setWriter(String account, boolean value)
	{
		writer.put(account, value);
		if (value)
		{
			startWriting(account);
		}
		else
		{
			runtime.engine().setSyncWriter(account, false).join();
		}
	}

	private void startWriting(String account)
	{
		if (!compared.contains(account) || copiesWait.contains(account))
		{
			oneOfTwoCopies(account); // before its results are calculated
		}
		runtime.engine().startSyncWriter(account).join();
		for (String hash : heldClosed)
		{
			openHeld(hash); // (it can have waited for the lease of an account it shares units with)
		}
		runtime.engine().settleRemote().join();
		verify(account);
	}

	@Override
	public boolean follows()
	{
		return runtime.engine().isSyncFollow();
	}

	@Override
	public void startFollowing()
	{
		com.flippingutilities.v2.ledger.LedgerEngine e = runtime.engine();
		e.submit(() ->
		{
			e.setSyncFollow(true);
			return null;
		}).join();
	}

	@Override
	public void setWriterAll(boolean value)
	{
		if (!value)
		{
			writer.clear();
			runtime.engine().setSyncWriterAll(false).join();
			return;
		}
		// only the accounts this PC plays: a pulled history is written by its own writer (or the site), offline too
		Set<String> mine = new TreeSet<>();
		for (String hash : runtime.read(runtime::upgradedAccounts).join())
		{
			if (playedHere(hash))
			{
				mine.add(hash);
			}
		}
		runtime.engine().setSyncWriterAll(true, mine).join();
	}

	/**
	 * Whether this PC plays the account: logged in here, or an offer (a trade or a fill) recorded in its journal by this
	 * PC (a 1.x history upgraded here counts). An account whose lines all came from the site or other devices is never
	 * leased nor written here: its writer, or the site for a site-only account, writes its results (beta: a PC that never
	 * logged in took the lease of an account it had only pulled, and pushed 50k transactions the site refused). The answer
	 * is kept in the account's sync state once true; until then each call reads only what was journaled since the last.
	 * Sync thread.
	 */
	@Override
	public boolean playedHere(String account)
	{
		if (played.contains(account))
		{
			return true;
		}
		Map<YearMonth, Long> upTo = new HashMap<>();
		boolean[] found = {false};
		sliced(() ->
		{
			AccountRuntime a = runtime.accountRuntime(account);
			if (a == null)
			{
				return false;
			}
			JsonObject section = a.store.state().section(SECTION);
			if ((section.has(PLAYED) && section.get(PLAYED).getAsBoolean()) || runtime.playedAccounts().contains(account))
			{
				found[0] = true;
				markPlayed(a, section);
				return false;
			}
			long deadline = deadline();
			JsonObject scanned = cursors(section, PLAYED_SCAN);
			Set<Long> dead = runtime.ledgerStore().dead(account);
			boolean[] progressed = {false};
			for (YearMonth m : a.store.months())
			{
				long from = upTo.containsKey(m) ? upTo.get(m) : cursorOf(scanned, m);
				long end = a.store.monthEnd(m);
				if (end <= from)
				{
					continue;
				}
				long[] stoppedAt = {-1};
				a.store.scanMonthFrom(m, from, en ->
				{
					long p = en.getPosition();
					if (progressed[0] && System.nanoTime() > deadline)
					{
						stoppedAt[0] = JournalLines.offsetOf(p);
						throw AccountStore.StopScan.INSTANCE;
					}
					progressed[0] = true;
					LedgerRecord r = en.getRecord();
					if (!en.isRemote() && !dead.contains(p) && (r instanceof TradeRecord || r instanceof FillRecord))
					{
						found[0] = true;
						throw AccountStore.StopScan.INSTANCE;
					}
				});
				if (found[0])
				{
					markPlayed(a, section);
					return false;
				}
				if (stoppedAt[0] >= 0)
				{
					upTo.put(m, stoppedAt[0]);
					return true;
				}
				upTo.put(m, end);
			}
			// nothing of this PC's: read up to here, the next call goes on from there
			upTo.forEach((m, at) -> scanned.addProperty(m.toString(), at));
			if (!upTo.isEmpty() && a.store.holdsLease() && !a.store.isReadOnly())
			{
				a.store.saveState();
			}
			return false;
		});
		return found[0];
	}

	/** Ledger thread. */
	private void markPlayed(AccountRuntime a, JsonObject section) throws IOException
	{
		played.add(a.hash);
		if (!section.has(PLAYED) || !section.get(PLAYED).getAsBoolean())
		{
			section.addProperty(PLAYED, true);
			section.remove(PLAYED_SCAN);
			if (a.store.holdsLease() && !a.store.isReadOnly())
			{
				a.store.saveState();
			}
		}
	}

	public boolean isWriter(String account)
	{
		return Boolean.TRUE.equals(writer.get(account));
	}

	@Override
	public Set<String> needsWriter()
	{
		Set<String> out = new TreeSet<>(runtime.engine().waitingForWriter());
		Set<String> unknown = new TreeSet<>();
		Set<String> neverLeased = new TreeSet<>();
		runtime.read(() ->
		{
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = runtime.accountRuntime(hash);
				if (a == null || !a.store.holdsLease() || a.store.isReadOnly() || leftOut.contains(hash))
				{
					continue;
				}
				Acct s = acct(hash, a);
				JsonObject section = a.store.state().section(SECTION);
				if (registered(section) && !section.has(LEASED))
				{
					neverLeased.add(hash);
				}
				if (s.derivedWaiting == null)
				{
					unknown.add(hash);
				}
				else if (s.derivedWaiting)
				{
					out.add(hash);
				}
			}
			return null;
		}).join();
		for (String hash : unknown)
		{
			if (derivedWaiting(hash))
			{
				out.add(hash);
			}
		}
		neverLeased.stream().filter(hash -> !out.contains(hash) && playedHere(hash)).forEach(out::add);
		out.addAll(copiesWait);
		out.addAll(heldClosed);
		out.removeAll(foreign);
		out.removeAll(leftOut);
		out.removeAll(removed);
		return out;
	}

	@Override
	public void leased(String account)
	{
		runtime.read(() ->
		{
			AccountRuntime a = runtime.accountRuntime(account);
			if (a != null && a.store.holdsLease() && !a.store.isReadOnly() && !a.store.state().section(SECTION).has(LEASED))
			{
				a.store.state().section(SECTION).addProperty(LEASED, true);
				a.store.saveState();
			}
			return null;
		}).join();
	}

	/**
	 * Scans the account's derived lines once (moving their cursor): whether some wait for a writer. An account that was passed over, as its
	 * history isn't complete yet, isn't known by that: it is asked again. Sync thread.
	 */
	private boolean derivedWaiting(String hash)
	{
		List<Outgoing> none = new ArrayList<>();
		Scan scan = new Scan(true, Collections.singleton(hash));
		Map<String, Set<Long>> flying = flying();
		// max 0: stops at the first line not done
		sliced(() -> slice(scan, flying, 0, none));
		return runtime.read(() ->
		{
			AccountRuntime a = runtime.accountRuntime(hash);
			if (a == null)
			{
				return false;
			}
			Acct s = acct(hash, a);
			if (scan.full)
			{
				s.derivedWaiting = true;
			}
			return Boolean.TRUE.equals(s.derivedWaiting);
		}).join();
	}

	@Override
	public void dropDerived(String account)
	{
		Boolean waiting = runtime.read(() ->
		{
			AccountRuntime a = runtime.accountRuntime(account);
			return a == null ? Boolean.FALSE : acct(account, a).derivedWaiting;
		}).join();
		if (Boolean.FALSE.equals(waiting) || (waiting == null && !derivedWaiting(account)))
		{
			return;
		}
		Set<Long> flying;
		synchronized (inflight)
		{
			flying = new HashSet<>(inflight.getOrDefault(account, Collections.emptySet()));
		}
		List<Long> drop = new ArrayList<>();
		int[] month = {0};
		long[] resume = {-1};
		sliced(() ->
		{
			AccountRuntime a = writable(account);
			if (a == null)
			{
				drop.clear();
				return false;
			}
			long deadline = deadline();
			Acct s = acct(account, a);
			JsonObject section = a.store.state().section(SECTION);
			JsonObject derivedCursors = cursors(section, PUSHED_DERIVED);
			JsonObject keep = cursors(section, KEEP);
			Set<Long> dead = runtime.ledgerStore().dead(account);
			List<YearMonth> months = a.store.months();
			for (; month[0] < months.size(); month[0]++, resume[0] = -1)
			{
				YearMonth m = months.get(month[0]);
				long cursor = cursorOf(derivedCursors, m);
				// (from the first one the site refused, which the cursor passed)
				long from = Math.max(resume[0], s.retry.entrySet().stream().filter(r -> r.getValue()[2] == 1 && JournalLines.monthOf(r.getKey()).equals(m))
					.mapToLong(r -> JournalLines.offsetOf(r.getKey())).filter(off -> off < cursor).min().orElse(cursor));
				long kept = cursorOf(keep, m);
				if (a.store.monthEnd(m) <= from)
				{
					continue;
				}
				long[] stoppedAt = {-1};
				a.store.scanMonthFrom(m, from, en ->
				{
					long p = en.getPosition();
					if (System.nanoTime() > deadline)
					{
						stoppedAt[0] = JournalLines.offsetOf(p);
						throw AccountStore.StopScan.INSTANCE;
					}
					if (JournalLines.offsetOf(p) < cursor && (!s.retry.containsKey(p) || s.retry.get(p)[2] != 1))
					{
						return;
					}
					// never a line the site holds: accepted, pulled back, or sent (and not refused) before a resync
					boolean sentBefore = (JournalLines.offsetOf(p) < kept && !s.keepNot.contains(p)) || s.keepSet.contains(p);
					if (!en.isRemote() && !dead.contains(p) && !s.acked.contains(p) && !sentBefore
						&& !flying.contains(p) && derived(en.getRecord()))
					{
						drop.add(p);
						waitsForItsWriter(account, en.getRecord(), en.getItems());
					}
				});
				if (stoppedAt[0] >= 0)
				{
					resume[0] = stoppedAt[0];
					return true;
				}
			}
			return false;
		});
		int n = runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a == null || !whole(a.store.state().section(SECTION)))
			{
				return 0;
			}
			Acct s = acct(account, a);
			s.derivedWaiting = false;
			if (drop.isEmpty())
			{
				return 0;
			}
			runtime.ledgerStore().markDead(account, drop);
			for (Long p : drop)
			{
				s.retry.remove(p);
				s.refused.remove(p);
				s.linked.remove(p);
				s.keepNot.remove(p);
			}
			s.dirty = true;
			save(a, s);
			// the hashes of dead lines are stale: rebuilt at the next pull
			hashes.remove(account);
			return drop.size();
		}).join();
		if (n > 0)
		{
			dropped += n;
			log.info("sync v2: {} derived lines of {} dropped: another device writes this account", n, account);
			reload(account, Collections.emptySet());
			runtime.engine().settleRemote().join();
		}
	}

	/** Remote transactions journaled here (stats). */
	public long adopted()
	{
		return adopted;
	}

	/** Remote lines skipped because the journal already holds them. */
	public long skipped()
	{
		return skipped;
	}

	/** Derived lines dropped because another device writes their account (or the site refused them). */
	public long dropped()
	{
		return dropped;
	}

	/** Rejections answered by the server. */
	public long rejected()
	{
		return rejected;
	}

	/** Own derived lines a pull showed the site has (their push's answer was lost). */
	public long acknowledgedByPull()
	{
		return acknowledgedByPull;
	}

	/** Voids of transactions the site never had, resolved here. */
	public long settledVoids()
	{
		return settledVoids;
	}
}
