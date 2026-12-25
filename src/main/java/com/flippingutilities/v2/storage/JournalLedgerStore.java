package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.ledger.DerivedState;
import com.flippingutilities.v2.ledger.LedgerStore;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.ledger.TimeSpan;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/**
 * W2's {@link LedgerStore} on the journal store. Positions are {@link JournalEntry#getPosition()} (month ordinal and
 * byte offset), so they are stable across restarts and sealing.
 *
 * <p>Derived state: open lots and the engine state go to {@link #LOTS_FILE}; the per-month totals to
 * {@link #TOTALS_FILE}, both compressed (they are rewritten every few minutes while someone trades). Both carry the
 * state's position; if they disagree (a crash between the two writes), don't parse or were written in a format version
 * this build doesn't know, {@link #loadDerived} returns empty and the engine rebuilds. Saving needs the account's writer
 * lease (the client where the account is logged in); without it the save is skipped.</p>
 */
@Slf4j
public final class JournalLedgerStore implements LedgerStore
{
	public static final String LOTS_FILE = "lots.json.gz";
	public static final String TOTALS_FILE = "totals.json.gz";
	/** Format version of both. */
	static final int DERIVED_VERSION = 1;

	private final ProfileStore profile;
	private java.util.function.BiConsumer<String, List<StoredRecord>> journaled;

	/** Called on the ledger thread with each batch written to an account's journal, whoever recorded it. */
	public void onJournaled(java.util.function.BiConsumer<String, List<StoredRecord>> listener)
	{
		this.journaled = listener;
	}

	private java.util.function.Predicate<String> away = account -> false;

	/**
	 * Accounts whose folder is out of the way, for another one to take its place: they read as empty. Opening one would create the
	 * folder again and hold its files, and the new one couldn't be put there.
	 */
	public void setAway(java.util.function.Predicate<String> away)
	{
		this.away = away;
	}

	@Override
	public boolean isAway(String account)
	{
		return away.test(account);
	}

	/** (Reading an account that has no folder would make an empty one: a deleted account couldn't come back.) */
	@Override
	public boolean isHere(String account)
	{
		return !away.test(account) && profile.has(account);
	}

	private volatile boolean foldersMade;

	/** Whoever owns the profile makes each account's folder before anything of the account is written: a choice never does. */
	public void setFoldersMade()
	{
		foldersMade = true;
	}

	@Override
	public boolean takesChoices(String account)
	{
		return !foldersMade || isHere(account);
	}

	public JournalLedgerStore(ProfileStore profile)
	{
		this.profile = profile;
	}

	public ProfileStore profile()
	{
		return profile;
	}

	@Override
	public List<String> accounts() throws IOException
	{
		return profile.accounts();
	}

	@Override
	public List<StoredRecord> append(String account, List<StoredRecord> batch) throws IOException
	{
		return append(account, batch, false);
	}

	@Override
	public List<StoredRecord> appendRemote(String account, List<StoredRecord> batch) throws IOException
	{
		return append(account, batch, true);
	}

	private List<StoredRecord> append(String account, List<StoredRecord> batch, boolean remote) throws IOException
	{
		List<AccountStore.Append> appends = new ArrayList<>(batch.size());
		for (StoredRecord r : batch)
		{
			appends.add(new AccountStore.Append(r.getRecord(), r.getArrivedAt(), r.getItems(), remote));
		}
		List<JournalEntry> written = profile.account(account).appendBatch(appends);
		List<StoredRecord> out = new ArrayList<>(written.size());
		for (int i = 0; i < written.size(); i++)
		{
			out.add(batch.get(i).withPosition(written.get(i).getPosition()));
		}
		if (journaled != null)
		{
			journaled.accept(account, out);
		}
		return out;
	}

	@Override
	public void loadHot(String account, YearMonth fromMonth, RecordSink sink) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadHot(fromMonth, live(account, sink));
	}

	@Override
	public void loadItem(String account, int itemId, RecordSink sink) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadItem(itemId, live(account, sink));
	}

	@Override
	public void loadItems(String account, java.util.Set<Integer> itemIds, RecordSink sink) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadItems(itemIds, live(account, sink));
	}

	@Override
	public void loadItemsMonth(String account, YearMonth month, java.util.Set<Integer> itemIds, RecordSink sink)
		throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadItemsMonth(month, itemIds, live(account, sink));
	}

	@Override
	public long countLines(String account, int itemId) throws IOException
	{
		return !isHere(account) ? 0 : profile.account(account).countLines(itemId);
	}

	@Override
	public void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadMonths(from, to, live(account, sink));
	}

	@Override
	public void loadSettling(String account, YearMonth from, YearMonth to, List<TimeSpan> closedIn, RecordSink sink)
		throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadSettling(from, to, closedIn, live(account, sink));
	}

	@Override
	public void loadAll(String account, RecordSink sink) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).loadAll(live(account, sink));
	}

	@Override
	public java.util.List<YearMonth> months(String account) throws IOException
	{
		return !isHere(account) ? java.util.Collections.<YearMonth>emptyList() : new java.util.ArrayList<>(profile.account(account).months());
	}

	@Override
	public void indexMonth(String account, YearMonth month) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		profile.account(account).indexMonth(month);
	}

	/**
	 * Sync v2: lines of the account's journal the server refused as automatic work of a device that no longer held the
	 * account's lease (records.md: they never reached the site, and the lease holder's results replace them). They stay
	 * in the file, but no read returns them. Kept in {@code account.json} (section {@code sync}, {@code dead}), many of them in a file.
	 */
	public static final String SYNC_SECTION = "sync";
	public static final String DEAD = "dead";
	/**
	 * The number of the file with the account's earlier dead lines ({@link #deadFile}), missing when there is none. A rebuild with sync on
	 * can leave a line for every result of the history, and {@code account.json} is written after almost every trade.
	 */
	public static final String DEAD_FILE = "deadFile";
	/** Dead lines {@code account.json} holds itself; with more of them, all go to a new file. */
	static final int DEAD_IN_STATE = 1_000;
	/** In {@link #LOTS_FILE}: how far each month was when the state was saved ({@link #sameLines}). */
	private static final String ENDS = "ends";
	/**
	 * How far sync has the site's history of this folder ({@code LedgerSync}): missing for a folder it hasn't seen. It goes
	 * with the folder's lines, so whoever puts other lines in a folder, or sets one aside, removes it ({@link #forgetPull}).
	 */
	public static final String PULL = "pull";
	/** Whether sync compared this PC's own history with the site's since the folder was made ({@code LedgerSync.reconcile}). */
	public static final String RECONCILED = "reconciled";

	/**
	 * Per account: dead positions, read from the account state once per opened store (a Redo or Restore opens a new
	 * one), then kept up to date by {@link #markDead}.
	 */
	private final java.util.Map<String, Object[]> dead = new java.util.concurrent.ConcurrentHashMap<>();

	/** The account's folder doesn't hold what sync gave it, or won't for long: its history is pulled again from the start. */
	public static void forgetPull(AccountState state)
	{
		if (state.json().has(SYNC_SECTION) && state.json().get(SYNC_SECTION).isJsonObject())
		{
			state.json().getAsJsonObject(SYNC_SECTION).remove(PULL);
		}
	}

	/** {@link #DEAD} as an account's state has it, with those in its file. */
	public static java.util.Set<Long> deadIn(AccountStore store)
	{
		return deadIn(store, 0);
	}

	/** @param known the file whose lines the caller has already ({@link #DEAD_FILE}), or 0 */
	private static java.util.Set<Long> deadIn(AccountStore store, int known)
	{
		java.util.Set<Long> out = new java.util.HashSet<>();
		JsonObject state = store.state().json();
		if (state.has(SYNC_SECTION) && state.get(SYNC_SECTION).isJsonObject())
		{
			JsonObject sync = state.getAsJsonObject(SYNC_SECTION);
			if (sync.has(DEAD) && sync.get(DEAD).isJsonArray())
			{
				sync.getAsJsonArray(DEAD).forEach(e -> out.add(e.getAsLong()));
			}
			if (sync.has(DEAD_FILE) && sync.get(DEAD_FILE).getAsInt() != known)
			{
				String name = deadFile(sync.get(DEAD_FILE).getAsInt());
				try
				{
					parse(java.util.Objects.requireNonNull(store.readFile(name), "missing")).getAsJsonArray(DEAD).forEach(e -> out.add(e.getAsLong()));
				}
				catch (IOException | RuntimeException e)
				{
					log.warn("{} of account {} can't be read: its history is compared with the site's again", name, store.accountHash(), e);
					if (store.holdsLease())
					{
						sync.remove(DEAD_FILE);
						sync.addProperty(RECONCILED, false);
						forgetPull(store.state());
					}
				}
			}
		}
		return out;
	}

	private static String deadFile(int number)
	{
		return "dead-" + number + ".json.gz";
	}

	/** Positions of the account's journal no read returns any more (see {@link #DEAD}). */
	@SuppressWarnings("unchecked")
	public java.util.Set<Long> dead(String account) throws IOException
	{
		AccountStore store = profile.account(account);
		Object[] d = dead.get(account);
		if (d != null && d[0] == store)
		{
			return (java.util.Set<Long>) d[1];
		}
		java.util.Set<Long> loaded = java.util.concurrent.ConcurrentHashMap.newKeySet();
		int file = fileOf(store); // (before it is read: one that can't be is forgotten)
		loaded.addAll(deadIn(store));
		dead.put(account, new Object[]{store, loaded, file});
		return loaded;
	}

	private static int fileOf(AccountStore store)
	{
		JsonObject sync = store.state().section(SYNC_SECTION);
		return sync.has(DEAD_FILE) ? sync.get(DEAD_FILE).getAsInt() : 0;
	}

	/** Marks lines dead (saved in the account state at once). Ledger thread; the engine reloads their items. */
	public void markDead(String account, java.util.Collection<Long> positions) throws IOException
	{
		noteDead(account, positions);
		profile.account(account).saveState();
	}

	/** {@link #markDead} for a caller that saves the account state itself, right after. */
	public void noteDead(String account, java.util.Collection<Long> positions) throws IOException
	{
		AccountStore store = profile.account(account);
		java.util.Set<Long> d = dead(account);
		d.addAll(positions);
		JsonObject sync = store.state().section(SYNC_SECTION);
		java.util.Set<Long> few = new java.util.TreeSet<>(positions);
		if (sync.has(DEAD))
		{
			sync.getAsJsonArray(DEAD).forEach(e -> few.add(e.getAsLong()));
		}
		if (few.size() <= DEAD_IN_STATE)
		{
			sync.add(DEAD, array(few));
			return;
		}
		// a new file each time: until the state that names it is saved, and after a fall back to the state before that, the earlier
		// one counts
		int number = fileOf(store) + 1;
		JsonObject o = new JsonObject();
		o.addProperty("v", DERIVED_VERSION);
		o.add(DEAD, array(new java.util.TreeSet<>(d)));
		store.writeFile(deadFile(number), encode(o));
		sync.addProperty(DEAD_FILE, number);
		sync.remove(DEAD);
		store.deleteFile(deadFile(number - 3));
	}

	private static JsonArray array(java.util.Collection<Long> positions)
	{
		JsonArray a = new JsonArray();
		positions.forEach(a::add);
		return a;
	}

	/**
	 * The items of the fills another client marked dead since: it replaced them (a price put right, the site's fill for the same units), so
	 * what this client calculated from them is wrong. For a client that follows, after its state was read again.
	 */
	public java.util.Set<Integer> replacedElsewhere(String account) throws IOException
	{
		AccountStore store = profile.account(account);
		Object[] d = dead.get(account);
		if (d == null || d[0] != store)
		{
			return java.util.Collections.emptySet(); // nothing of it was read yet
		}
		java.util.Map<YearMonth, java.util.Set<Long>> added = new java.util.TreeMap<>();
		java.util.Set<Long> now = deadIn(store, (int) d[2]);
		d[2] = fileOf(store);
		for (long p : now)
		{
			if (dead(account).add(p))
			{
				added.computeIfAbsent(JournalLines.monthOf(p), k -> new java.util.TreeSet<>()).add(p);
			}
		}
		java.util.Set<Integer> items = new java.util.TreeSet<>();
		for (java.util.Map.Entry<YearMonth, java.util.Set<Long>> e : added.entrySet())
		{
			int[] left = {e.getValue().size()};
			store.scanMonthFrom(e.getKey(), JournalLines.offsetOf(e.getValue().iterator().next()), en ->
			{
				if (e.getValue().contains(en.getPosition()))
				{
					if (en.getRecord() instanceof FillRecord)
					{
						items.add(((FillRecord) en.getRecord()).getItemId());
					}
					if (--left[0] == 0)
					{
						throw AccountStore.StopScan.INSTANCE;
					}
				}
			});
		}
		return items;
	}

	private AccountStore.Sink live(String account, RecordSink sink) throws IOException
	{
		java.util.Set<Long> d = dead(account);
		if (d.isEmpty())
		{
			return e -> sink.accept(toStored(e));
		}
		return e ->
		{
			if (!d.contains(e.getPosition()))
			{
				sink.accept(toStored(e));
			}
		};
	}

	static StoredRecord toStored(JournalEntry e)
	{
		return new StoredRecord(e.getPosition(), e.getArrivedAt(), e.getItems(), e.getRecord());
	}

	// ------------------------------------------------------------------ derived state

	@Override
	@SuppressWarnings("deprecation")
	public Optional<DerivedState> loadDerived(String account) throws IOException
	{
		if (!isHere(account))
		{
			return Optional.empty();
		}
		AccountStore store = profile.account(account);
		byte[] lots = store.readFile(LOTS_FILE);
		byte[] rows = store.readFile(TOTALS_FILE);
		if (lots == null || rows == null)
		{
			return Optional.empty();
		}
		try
		{
			JsonObject o = parse(lots);
			JsonObject totals = parse(rows);
			if (newer(o) || newer(totals))
			{
				// derived files are rebuilt, never trusted in a format this build doesn't know
				log.info("derived state of account {} was written in a newer format; the engine rebuilds it", account);
				return Optional.empty();
			}
			long position = o.get("pos").getAsLong();
			if (totals.get("pos").getAsLong() != position)
			{
				return Optional.empty();
			}
			if (!sameLines(account, store, position, o))
			{
				log.info("account {} got older lines after its derived state was saved; the engine rebuilds it", account);
				return Optional.empty();
			}
			DerivedState.DerivedStateBuilder b = DerivedState.builder()
				.engineVersion(o.get("engine").getAsInt())
				.position(position)
				.savedAt(o.get("at").getAsLong())
				.engineState(o.has("state") && !o.get("state").isJsonNull() ? o.get("state").getAsString() : null);
			for (JsonElement e : o.getAsJsonArray("lots"))
			{
				b.lot(lotFromJson(e.getAsJsonObject()));
			}
			for (JsonElement e : totals.getAsJsonArray("rows"))
			{
				b.total(totalsFromJson(e.getAsJsonObject()));
			}
			return Optional.of(b.build());
		}
		catch (IOException | RuntimeException e)
		{
			store.health().count(StorageHealth.Event.LOTS_UNREADABLE);
			log.warn("derived state of account {} is unreadable; the engine rebuilds it", account, e);
			return Optional.empty();
		}
	}

	/**
	 * Whether the lines behind {@code position} are still those the state was made from. Another PC's lines go to the months they
	 * were recorded in, so a pull adds some to months before the position, where the engine doesn't look for new ones; and a line
	 * can die. A crash (or a client that only reads) then finds a state that never heard of them. New lines after the position are
	 * read in the hot months only: when its own month is over, the state is only good if that month ends where it did, too.
	 */
	private boolean sameLines(String account, AccountStore store, long position, JsonObject o) throws IOException
	{
		if (!o.has(ENDS) || !o.has(DEAD) || o.get(DEAD).getAsInt() != deadIn(store).size())
		{
			return false;
		}
		JsonObject ends = o.getAsJsonObject(ENDS);
		YearMonth last = JournalLines.monthOf(position);
		boolean over = last.isBefore(Months.of(store.options().now()));
		for (YearMonth m : store.months())
		{
			if ((m.isBefore(last) || (over && m.equals(last))) && (!ends.has(m.toString()) || ends.get(m.toString()).getAsLong() != store.monthEnd(m)))
			{
				return false;
			}
		}
		return true;
	}

	@SuppressWarnings("deprecation")
	private static JsonObject parse(byte[] file) throws IOException
	{
		return new JsonParser().parse(new String(AtomicFiles.gunzip(file), StandardCharsets.UTF_8)).getAsJsonObject();
	}

	private static byte[] encode(JsonObject o)
	{
		return AtomicFiles.gzip(o.toString().getBytes(StandardCharsets.UTF_8));
	}

	/** A derived file in a format version above this build's (a missing {@code v}: the first format). */
	static boolean newer(JsonObject o)
	{
		return newerFormat(o, DERIVED_VERSION);
	}

	/**
	 * True when a whole-file state's {@code v} is above {@code known} (or not a number): written by a newer build, so
	 * its content can't be trusted. A missing {@code v} reads as the first format.
	 */
	public static boolean newerFormat(JsonObject o, int known)
	{
		JsonElement v = o.get("v");
		return v != null && !v.isJsonNull() && (!v.isJsonPrimitive() || !v.getAsJsonPrimitive().isNumber()
			|| v.getAsInt() > known);
	}

	@Override
	public void saveDerived(String account, DerivedState state) throws IOException
	{
		if (!isHere(account))
		{
			return;
		}
		AccountStore store = profile.account(account);
		if (!store.holdsLease() && (store.isFollowing() || !store.tryAcquireLease()))
		{
			log.debug("not saving derived state of {}: another client holds its lease", account);
			return;
		}
		JsonObject o = new JsonObject();
		o.addProperty("v", DERIVED_VERSION);
		o.addProperty("engine", state.getEngineVersion());
		o.addProperty("pos", state.getPosition());
		o.addProperty("at", state.getSavedAt());
		JsonObject ends = new JsonObject();
		for (YearMonth m : store.months())
		{
			ends.addProperty(m.toString(), store.monthEnd(m));
		}
		o.add(ENDS, ends);
		o.addProperty(DEAD, dead(account).size());
		if (state.getEngineState() != null)
		{
			o.addProperty("state", state.getEngineState());
		}
		JsonArray lots = new JsonArray();
		for (DerivedState.OpenLot l : state.getLots())
		{
			lots.add(lotToJson(l));
		}
		o.add("lots", lots);
		store.writeFile(LOTS_FILE, encode(o));

		JsonObject totals = new JsonObject();
		totals.addProperty("v", DERIVED_VERSION);
		totals.addProperty("pos", state.getPosition());
		JsonArray rows = new JsonArray();
		for (DerivedState.MonthItemTotals t : state.getIndex())
		{
			rows.add(totalsToJson(t));
		}
		totals.add("rows", rows);
		store.writeFile(TOTALS_FILE, encode(totals));
	}

	private static JsonObject lotToJson(DerivedState.OpenLot l)
	{
		JsonObject j = new JsonObject();
		putStr(j, "ac", l.getAccount());
		j.addProperty("it", l.getItemId());
		j.addProperty("r", l.getRef());
		j.addProperty("u0", l.getFrom());
		j.addProperty("u1", l.getTo());
		putStr(j, "pl", l.getPool());
		j.addProperty("av", l.getAvailableAt());
		j.addProperty("ot", l.getOrderTime());
		j.addProperty("q", l.getSourceQty());
		if (l.getSourceTotal() != null)
		{
			j.addProperty("c", l.getSourceTotal());
		}
		j.addProperty("tc", l.getTieCreatedAt());
		putStr(j, "pr", l.getProducer());
		return j;
	}

	private static DerivedState.OpenLot lotFromJson(JsonObject j)
	{
		return DerivedState.OpenLot.builder()
			.account(str(j, "ac"))
			.itemId(j.get("it").getAsInt())
			.ref(j.get("r").getAsString())
			.from(j.get("u0").getAsLong())
			.to(j.get("u1").getAsLong())
			.pool(str(j, "pl"))
			.availableAt(j.get("av").getAsLong())
			.orderTime(j.get("ot").getAsLong())
			.sourceQty(j.get("q").getAsLong())
			.sourceTotal(j.has("c") ? j.get("c").getAsLong() : null)
			.tieCreatedAt(j.get("tc").getAsLong())
			.producer(str(j, "pr"))
			.build();
	}

	private static JsonObject totalsToJson(DerivedState.MonthItemTotals t)
	{
		JsonObject j = new JsonObject();
		j.addProperty("mo", t.getMonth());
		putStr(j, "ac", t.getAccount());
		j.addProperty("it", t.getItemId());
		putStr(j, "ty", t.getKind());
		putStr(j, "pl", t.getPool());
		j.addProperty("n", t.getCount());
		j.addProperty("q", t.getQty());
		j.addProperty("pr", t.getProceeds());
		j.addProperty("tx", t.getTax());
		j.addProperty("c", t.getCost());
		j.addProperty("pf", t.getProfit());
		j.addProperty("un", t.getUnknownCount());
		j.addProperty("mq", t.getMissingQty());
		j.addProperty("mp", t.getMissingProceeds());
		if (t.getParts() != 0)
		{
			j.addProperty("sp", t.getParts());
		}
		if (!t.getAcross().isEmpty())
		{
			JsonArray across = new JsonArray();
			t.getAcross().forEach(across::add);
			j.add("sm", across);
		}
		return j;
	}

	private static DerivedState.MonthItemTotals totalsFromJson(JsonObject j)
	{
		List<String> across = new ArrayList<>(0);
		if (j.has("sm"))
		{
			j.getAsJsonArray("sm").forEach(e -> across.add(e.getAsString()));
		}
		return DerivedState.MonthItemTotals.builder()
			.month(j.get("mo").getAsString())
			.account(str(j, "ac"))
			.itemId(j.get("it").getAsInt())
			.kind(str(j, "ty"))
			.pool(str(j, "pl"))
			.count(j.get("n").getAsInt())
			.qty(j.get("q").getAsLong())
			.proceeds(j.get("pr").getAsLong())
			.tax(j.get("tx").getAsLong())
			.cost(j.get("c").getAsLong())
			.profit(j.get("pf").getAsLong())
			.unknownCount(j.get("un").getAsInt())
			.missingQty(j.get("mq").getAsLong())
			.missingProceeds(j.get("mp").getAsLong())
			.parts(j.has("sp") ? j.get("sp").getAsInt() : 0)
			.across(across)
			.build();
	}

	private static void putStr(JsonObject j, String k, String v)
	{
		if (v != null)
		{
			j.addProperty(k, v);
		}
	}

	private static String str(JsonObject j, String k)
	{
		return j.has(k) && !j.get(k).isJsonNull() ? j.get(k).getAsString() : null;
	}

	// ------------------------------------------------------------------ profile

	@Override
	public List<StoredRecord> appendProfile(List<StoredRecord> batch) throws IOException
	{
		List<LedgerRecord> records = new ArrayList<>(batch.size());
		long[] arrivals = new long[batch.size()];
		for (int i = 0; i < batch.size(); i++)
		{
			records.add(batch.get(i).getRecord());
			arrivals[i] = batch.get(i).getArrivedAt();
		}
		long[] positions = profile.appendProfile(records, arrivals);
		List<StoredRecord> out = new ArrayList<>(batch.size());
		for (int i = 0; i < batch.size(); i++)
		{
			out.add(batch.get(i).withPosition(positions[i]));
		}
		return out;
	}

	@Override
	public void loadProfile(RecordSink sink) throws IOException
	{
		profile.loadProfile((position, arrivedAt, record) ->
			sink.accept(new StoredRecord(position, arrivedAt, new int[0], record)));
	}
}
