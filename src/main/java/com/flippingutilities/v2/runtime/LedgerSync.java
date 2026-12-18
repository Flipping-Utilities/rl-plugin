package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.sync.SyncLedger;
import com.flippingutilities.v2.sync.SyncResult;
import com.flippingutilities.v2.sync.SyncWire;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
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
import lombok.extern.slf4j.Slf4j;

/**
 * Sync v2's {@link SyncLedger} over the runtime's journals (called on the sync thread; the work runs on the ledger
 * thread). Only the profile's writer client syncs: every other client's calls find no account it may write.
 * <ul>
 * <li><b>Outbox.</b> Per account and journal month, a cursor (section {@code sync}, {@code pushed} of account.json,
 * offsets as {@link AccountStore#monthEnd}): every line before it is done. Positions are month-major, not in arrival
 * order, so a line appended to an older month (an inbox batch journaled after the month turned) is still found (review
 * M4). A line is done once the server accepted it, or when it was pulled ({@code @s}), dead, or not synced. A rejected
 * one is kept in {@code retry} and sent again later with backoff (it never leaves silently); a lease refusal leaves the
 * line pending as it is.</li>
 * <li><b>Remote records</b> are journaled verbatim by {@link LedgerEngine#appendRemote}, then {@link #pullDone}
 * recalculates what they touched. Exact copies of lines already in the journal (our own pushes coming back, or the
 * same v1 file converted on two computers) are skipped by content hash. Records of accounts this client can't write
 * (not upgraded here, read-only) are reported back as held: the sync client pulls them again later (blocker 2).</li>
 * <li><b>Writer flag</b> goes to the engine ({@link LedgerEngine#setSyncWriter}).</li>
 * <li><b>Dropped derived lines</b> ({@link #dropDerived}): marked dead in the store, then their items are rebuilt.</li>
 * </ul>
 */
@Slf4j
public final class LedgerSync implements SyncLedger
{
	static final String SECTION = JournalLedgerStore.SYNC_SECTION;
	static final String PUSHED = "pushed";
	static final String RETRY = "retry";
	/** The site accepted (or sent) the account's acct record: its other lines may go. */
	static final String REGISTERED = "registered";
	/** Retries of a rejected line: after 30 s, then doubling up to an hour. */
	static final long RETRY_FIRST_MS = 30_000;
	static final long RETRY_MAX_MS = 3_600_000;

	private final V2Runtime runtime;
	/** Per account (sync thread): positions sent and not answered yet. */
	private final Map<String, Set<Long>> inflight = new HashMap<>();
	/** Per account (ledger thread): positions answered past the saved cursors, this session. */
	private final Map<String, Set<Long>> answered = new HashMap<>();
	/** Per account (ledger thread): when each rejected line may go again, and how many times it went. */
	private final Map<String, Map<Long, long[]>> retryAt = new HashMap<>();
	/** Accounts whose last scan found derived lines not accepted yet (they need a writer, or must be dropped). */
	private final Set<String> derivedPending = ConcurrentHashMap.newKeySet();
	/** Per account (ledger thread): content hashes of journal lines, for skipping remote copies of what we have. */
	private final Map<String, Hashes> hashes = new HashMap<>();
	private final Map<String, Boolean> writer = new ConcurrentHashMap<>();
	private volatile long adopted;
	private volatile long skipped;
	private volatile long dropped;
	private volatile long rejected;

	public LedgerSync(V2Runtime runtime)
	{
		this.runtime = runtime;
	}

	// ------------------------------------------------------------------ outbox

	@Override
	public List<Outgoing> pending(int max, Set<String> derivedOf)
	{
		Map<String, Set<Long>> flying = new HashMap<>();
		synchronized (inflight)
		{
			for (Map.Entry<String, Set<Long>> e : inflight.entrySet())
			{
				flying.put(e.getKey(), new HashSet<>(e.getValue()));
			}
		}
		List<Outgoing> out = runtime.read(() ->
		{
			List<Outgoing> o = new ArrayList<>();
			long now = runtime.options().now();
			for (String hash : runtime.upgradedAccounts())
			{
				if (o.size() >= max)
				{
					break;
				}
				if (derivedOf != null && !derivedOf.contains(hash))
				{
					continue;
				}
				AccountRuntime a = writable(hash);
				if (a == null)
				{
					continue;
				}
				scanAccount(hash, a, derivedOf != null, flying.getOrDefault(hash, Collections.emptySet()), now, max, o);
			}
			return o;
		}).join();
		synchronized (inflight)
		{
			for (Outgoing g : out)
			{
				inflight.computeIfAbsent(g.getAccount(), k -> new HashSet<>()).add(g.getToken());
			}
		}
		return out;
	}

	/** An account this client may sync now (open, written by this client, not read-only), or null. Ledger thread. */
	private AccountRuntime writable(String hash) throws IOException
	{
		AccountRuntime a = runtime.accountRuntime(hash);
		if (a == null)
		{
			// played on another PC only, or a new install: its journal starts here
			a = runtime.openSynced(hash);
		}
		return a == null || !a.store.holdsLease() || a.store.isReadOnly() ? null : a;
	}

	/**
	 * Adds the account's pending lines of one phase to {@code o}, and moves its month cursors past what is done.
	 * Ledger thread.
	 */
	private void scanAccount(String hash, AccountRuntime a, boolean derivedPhase, Set<Long> flying, long now, int max,
		List<Outgoing> o) throws IOException
	{
		JsonObject section = a.store.state().section(SECTION);
		JsonObject pushed = section.has(PUSHED) && section.get(PUSHED).isJsonObject() ? section.getAsJsonObject(PUSHED)
			: new JsonObject();
		Set<Long> dead = runtime.ledgerStore().dead(hash);
		Set<Long> done = answered.computeIfAbsent(hash, k -> new HashSet<>());
		Map<Long, long[]> retries = retries(hash, section);
		boolean cursorsMoved = false;
		boolean[] sawDerived = {false};
		boolean complete = true;
		// rejected lines due again first (they are older than what the cursors hold back)
		if (!retries.isEmpty())
		{
			Map<YearMonth, Set<Long>> due = new TreeMap<>();
			for (Map.Entry<Long, long[]> e : retries.entrySet())
			{
				if (e.getValue()[0] <= now && !flying.contains(e.getKey()))
				{
					due.computeIfAbsent(JournalLines.monthOf(e.getKey()), k -> new HashSet<>()).add(e.getKey());
				}
			}
			for (Map.Entry<YearMonth, Set<Long>> e : due.entrySet())
			{
				long from = Collections.min(e.getValue()) & ((1L << 40) - 1);
				a.store.scanMonthFrom(e.getKey(), from, en ->
				{
					if (o.size() < max && e.getValue().contains(en.getPosition()) && derivedPhase == derived(en.getRecord()))
					{
						o.add(outgoing(hash, en));
					}
				});
			}
		}
		// the acct record registers the account: until the site has it, it goes first (it is journaled at the upgrade's
		// cutover, after the history it precedes on the site)
		Set<Long> first = new HashSet<>();
		if (!derivedPhase && !registered(section))
		{
			boolean[] seen = {false};
			for (YearMonth m : a.store.months())
			{
				a.store.scanMonthFrom(m, 0, en ->
				{
					long p = en.getPosition();
					if (en.getRecord() instanceof AccountRecord && !dead.contains(p))
					{
						if (en.isRemote() || done.contains(p))
						{
							seen[0] = true;
						}
						else if (!flying.contains(p) && o.size() < max)
						{
							o.add(outgoing(hash, en));
							first.add(p);
						}
					}
				});
			}
			if (seen[0])
			{
				section.addProperty(REGISTERED, true);
				a.store.saveState();
			}
			else if (first.isEmpty())
			{
				// nothing to register it with (yet): its lines would only be refused
				return;
			}
		}
		for (YearMonth m : a.store.months())
		{
			if (o.size() >= max)
			{
				complete = false;
				break;
			}
			String key = m.toString();
			long cursor = pushed.has(key) ? pushed.get(key).getAsLong() : 0;
			long end = a.store.monthEnd(m);
			if (end <= cursor)
			{
				continue;
			}
			long[] next = {-1};
			boolean[] blocked = {false};
			int[] room = {max - o.size()};
			a.store.scanMonthFrom(m, cursor, en ->
			{
				long p = en.getPosition();
				LedgerRecord r = en.getRecord();
				boolean isDone = en.isRemote() || dead.contains(p) || done.contains(p) || retries.containsKey(p) || !syncable(r);
				if (!isDone)
				{
					boolean d = derived(r);
					if (d)
					{
						sawDerived[0] = true;
						derivedPending.add(hash);
					}
					if (d == derivedPhase && !flying.contains(p) && !first.contains(p) && room[0] > 0)
					{
						o.add(outgoing(hash, en));
						room[0]--;
					}
					if (!blocked[0])
					{
						blocked[0] = true;
						next[0] = JournalLines.offsetOf(p);
					}
				}
			});
			long moved = blocked[0] ? next[0] : end;
			if (moved > cursor)
			{
				pushed.addProperty(key, moved);
				cursorsMoved = true;
				long monthStart = JournalLines.position(m, 0), monthEnd = JournalLines.position(m, moved);
				done.removeIf(p -> p >= monthStart && p < monthEnd);
			}
		}
		if (complete && !sawDerived[0] && o.size() < max)
		{
			derivedPending.remove(hash);
		}
		if (cursorsMoved)
		{
			section.add(PUSHED, pushed);
			a.store.saveState();
		}
	}

	private static boolean registered(JsonObject section)
	{
		return section.has(REGISTERED) && section.get(REGISTERED).getAsBoolean();
	}

	private static Outgoing outgoing(String hash, JournalEntry en)
	{
		return new Outgoing(hash, en.getRecord(), en.getPosition(), en.getArrivedAt(), en.getItems());
	}

	/** The account's rejected lines and when each may go again (read from account.json once per session). */
	private Map<Long, long[]> retries(String hash, JsonObject section)
	{
		return retryAt.computeIfAbsent(hash, k ->
		{
			Map<Long, long[]> m = new HashMap<>();
			if (section.has(RETRY) && section.get(RETRY).isJsonArray())
			{
				for (JsonElement e : section.getAsJsonArray(RETRY))
				{
					m.put(e.getAsLong(), new long[]{0, 0}); // a new session tries them again at once
				}
			}
			return m;
		});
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
		return (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() != com.flippingutilities.v2.model.Method.LEGACY)
			|| r instanceof VoidRecord || (r instanceof MovementRecord && ((MovementRecord) r).getOrigin() == Origin.ENGINE);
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
		runtime.read(() ->
		{
			long now = runtime.options().now();
			Set<String> retryChanged = new TreeSet<>();
			for (int i = 0; i < sent.size(); i++)
			{
				Outgoing g = sent.get(i);
				SyncResult r = results.get(i);
				AccountRuntime a = writable(g.getAccount());
				if (a == null)
				{
					continue;
				}
				Map<Long, long[]> retries = retries(g.getAccount(), a.store.state().section(SECTION));
				if (r.isAccepted())
				{
					answered.computeIfAbsent(g.getAccount(), k -> new HashSet<>()).add(g.getToken());
					if (g.getRecord() instanceof AccountRecord && !registered(a.store.state().section(SECTION)))
					{
						a.store.state().section(SECTION).addProperty(REGISTERED, true);
						a.store.saveState();
					}
					if (retries.remove(g.getToken()) != null)
					{
						retryChanged.add(g.getAccount());
					}
				}
				else if (!r.isLeaseProblem())
				{
					// kept: sent again later (a void before its transaction is answered UNKNOWN_TRANSACTION once)
					long[] prev = retries.get(g.getToken());
					long attempts = prev == null ? 0 : prev[1];
					long wait = Math.min(RETRY_MAX_MS, RETRY_FIRST_MS << Math.min(attempts, 20));
					retries.put(g.getToken(), new long[]{now + wait, attempts + 1});
					rejected++;
					if (prev == null)
					{
						retryChanged.add(g.getAccount());
					}
				}
			}
			for (String hash : retryChanged)
			{
				AccountRuntime a = writable(hash);
				if (a == null)
				{
					continue;
				}
				JsonArray arr = new JsonArray();
				for (long p : new TreeSet<>(retryAt.getOrDefault(hash, Collections.emptyMap()).keySet()))
				{
					arr.add(p);
				}
				a.store.state().section(SECTION).add(RETRY, arr);
				a.store.saveState();
			}
			return null;
		}).join();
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
			for (Map<Long, long[]> m : retryAt.values())
			{
				n += m.size();
			}
			return n;
		}).join();
	}

	@Override
	public void resendAll()
	{
		synchronized (inflight)
		{
			inflight.clear();
		}
		runtime.read(() ->
		{
			answered.clear();
			retryAt.clear();
			for (String hash : runtime.upgradedAccounts())
			{
				AccountRuntime a = writable(hash);
				if (a != null)
				{
					JsonObject s = a.store.state().section(SECTION);
					s.remove(PUSHED);
					s.remove(RETRY);
					s.remove(REGISTERED);
					a.store.saveState();
				}
			}
			return null;
		}).join();
	}

	// ------------------------------------------------------------------ remote

	@Override
	public boolean canApply(String account)
	{
		return runtime.read(() -> writable(account) != null).join();
	}

	@Override
	public Set<String> applyRemote(List<SyncWire.Remote> records, Set<String> only)
	{
		Map<String, List<SyncWire.Remote>> byAccount = new LinkedHashMap<>();
		Set<String> held = new TreeSet<>();
		for (SyncWire.Remote r : records)
		{
			String account = accountOf(r.getRecord());
			if (account == null)
			{
				// voids name no account: find the transaction's journal below
				account = "";
			}
			if (only != null && !only.contains(account) && !account.isEmpty())
			{
				continue;
			}
			byAccount.computeIfAbsent(account, k -> new ArrayList<>()).add(r);
		}
		List<SyncWire.Remote> voids = byAccount.remove("");
		Map<String, List<StoredRecord>> fresh = runtime.read(() ->
		{
			Map<String, List<StoredRecord>> out = new LinkedHashMap<>();
			for (Map.Entry<String, List<SyncWire.Remote>> e : byAccount.entrySet())
			{
				AccountRuntime a = writable(e.getKey());
				if (a == null)
				{
					held.add(e.getKey());
					continue;
				}
				Hashes known = hashesOf(e.getKey(), a);
				List<StoredRecord> lines = new ArrayList<>();
				for (SyncWire.Remote r : e.getValue())
				{
					long h = hash(r.getRecord());
					if (!known.add(h))
					{
						skipped++;
						continue;
					}
					lines.add(stored(r));
				}
				out.put(e.getKey(), lines);
			}
			if (voids != null)
			{
				placeVoids(voids, only, out, held);
			}
			return out;
		}).join();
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
			runtime.engine().appendRemote(e.getKey(), e.getValue()).join();
		}
		return held;
	}

	/**
	 * Voids carry no account: each goes to the journal of the account its transaction belongs to (a transaction of this
	 * pull, or one journaled here). A void whose transaction this PC doesn't have is held with no account: the sync
	 * client pulls it again later with the rest of what it held. Ledger thread.
	 */
	private void placeVoids(List<SyncWire.Remote> voids, Set<String> only, Map<String, List<StoredRecord>> out,
		Set<String> held) throws IOException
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
				Hashes h = hashesOf(hash, a);
				for (String id : missing)
				{
					if (h.txIds.contains(idHash(id)))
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
				// a void of a transaction of an account this PC doesn't take: nothing to apply it to
				continue;
			}
			if (only != null && !only.contains(account))
			{
				continue;
			}
			AccountRuntime a = writable(account);
			if (a == null)
			{
				held.add(account);
				continue;
			}
			if (hashesOf(account, a).add(hash(v.getRecord())))
			{
				out.computeIfAbsent(account, k -> new ArrayList<>()).add(stored(v));
			}
			else
			{
				skipped++;
			}
		}
	}


	private StoredRecord stored(SyncWire.Remote r)
	{
		LedgerRecord rec = r.getRecord();
		long at = r.getArrivedAt() != null ? r.getArrivedAt() : timeOf(rec);
		int[] items = r.getItems() != null ? r.getItems() : JournalLines.derivedItems(rec);
		return StoredRecord.of(at, items, rec);
	}

	@Override
	public void pullDone()
	{
		runtime.engine().settleRemote().join();
	}

	/** Content hashes and transaction ids of an account's journal, brought up to date with what was appended since. */
	private Hashes hashesOf(String account, AccountRuntime a) throws IOException
	{
		Hashes h = hashes.get(account);
		if (h == null || h.store != a.store)
		{
			h = new Hashes(a.store);
			hashes.put(account, h);
		}
		Set<Long> dead = runtime.ledgerStore().dead(account);
		for (YearMonth m : a.store.months())
		{
			long from = h.upTo.getOrDefault(m, 0L);
			long end = a.store.monthEnd(m);
			if (end <= from)
			{
				continue;
			}
			Hashes hh = h;
			a.store.scanMonthFrom(m, from, en ->
			{
				if (!dead.contains(en.getPosition()))
				{
					hh.add(hash(en.getRecord()));
					if (en.getRecord() instanceof TransactionRecord)
					{
						hh.txIds.add(idHash(((TransactionRecord) en.getRecord()).getId()));
					}
				}
			});
			h.upTo.put(m, end);
		}
		return h;
	}

	/** Content hashes of an account's lines, and hashes of its transaction ids. */
	private static final class Hashes
	{
		final AccountStore store;
		final Map<YearMonth, Long> upTo = new HashMap<>();
		final LongSet lines = new LongSet();
		final LongSet txIds = new LongSet();

		Hashes(AccountStore store)
		{
			this.store = store;
		}

		boolean add(long h)
		{
			return lines.add(h);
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

	static long idHash(String id)
	{
		return fnv("x|" + id);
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

	private static long fnv(String key)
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
		runtime.engine().setSyncWriter(account, value).join();
	}

	@Override
	public void setWriterAll(boolean value)
	{
		if (!value)
		{
			writer.clear();
		}
		runtime.engine().setSyncWriterAll(value).join();
	}

	public boolean isWriter(String account)
	{
		return Boolean.TRUE.equals(writer.get(account));
	}

	@Override
	public Set<String> needsWriter()
	{
		Set<String> out = new TreeSet<>(runtime.engine().waitingForWriter());
		out.addAll(derivedPending);
		return out;
	}

	@Override
	public void dropDerived(String account)
	{
		if (!derivedPending.contains(account))
		{
			return;
		}
		Set<Long> flying;
		synchronized (inflight)
		{
			flying = new HashSet<>(inflight.getOrDefault(account, Collections.emptySet()));
		}
		int n = runtime.read(() ->
		{
			AccountRuntime a = writable(account);
			if (a == null)
			{
				return 0;
			}
			JsonObject section = a.store.state().section(SECTION);
			JsonObject pushed = section.has(PUSHED) && section.get(PUSHED).isJsonObject() ? section.getAsJsonObject(PUSHED)
				: new JsonObject();
			Set<Long> dead = runtime.ledgerStore().dead(account);
			Set<Long> done = answered.getOrDefault(account, Collections.emptySet());
			Map<Long, long[]> retries = retries(account, section);
			List<Long> drop = new ArrayList<>();
			for (YearMonth m : a.store.months())
			{
				String key = m.toString();
				long cursor = pushed.has(key) ? pushed.get(key).getAsLong() : 0;
				if (a.store.monthEnd(m) <= cursor)
				{
					continue;
				}
				a.store.scanMonthFrom(m, cursor, en ->
				{
					long p = en.getPosition();
					if (!en.isRemote() && !dead.contains(p) && !done.contains(p) && !flying.contains(p) && derived(en.getRecord()))
					{
						drop.add(p);
					}
				});
			}
			if (drop.isEmpty())
			{
				return 0;
			}
			runtime.ledgerStore().markDead(account, drop);
			for (Long p : drop)
			{
				retries.remove(p);
			}
			// the hashes of dead lines are stale: rebuilt at the next pull
			hashes.remove(account);
			return drop.size();
		}).join();
		derivedPending.remove(account);
		if (n > 0)
		{
			dropped += n;
			log.info("sync v2: {} derived lines of {} dropped: another device writes this account", n, account);
			runtime.engine().reloadItems(account, Collections.emptySet(), true).join();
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

	/** Derived lines dropped because another device writes their account. */
	public long dropped()
	{
		return dropped;
	}

	/** Rejections answered by the server (each is retried). */
	public long rejected()
	{
		return rejected;
	}
}
