package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.ledger.DerivedState;
import com.flippingutilities.v2.ledger.LedgerStore;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.ledger.TimeSpan;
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
 * <p>Derived state: open lots and the engine state go to {@code lots.json}; the per-month totals to
 * {@code totals.json}. Both carry the state's position; if they disagree (a crash between the two writes), don't parse
 * or were written in a format version this build doesn't know, {@link #loadDerived} returns empty and the engine
 * rebuilds. Saving needs the account's writer lease (the client where the account is logged in); without it the save
 * is skipped.</p>
 *
 * <p>Builds before totals.json kept the totals in a {@code totals} section of {@code index.json}, rewritten (and
 * fsync'd, several MB on a large account) on every engine flush. They are still read from there when totals.json is
 * missing; the first save moves them out (index.json drops the section at its next write, a seal). An older build
 * then finds no totals in index.json and rebuilds its derived state, which is always safe.</p>
 */
@Slf4j
public final class JournalLedgerStore implements LedgerStore
{
	public static final String LOTS_FILE = "lots.json";
	public static final String TOTALS_FILE = "totals.json";
	/** The index.json section older builds kept the totals in. */
	static final String LEGACY_TOTALS = "totals";
	/** Format version of lots.json and totals.json. */
	static final int DERIVED_VERSION = 1;

	private final ProfileStore profile;
	private java.util.function.BiConsumer<String, List<StoredRecord>> journaled;

	/** Called on the ledger thread with each batch written to an account's journal, whoever recorded it. */
	public void onJournaled(java.util.function.BiConsumer<String, List<StoredRecord>> listener)
	{
		this.journaled = listener;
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
		profile.account(account).loadHot(fromMonth, live(account, sink));
	}

	@Override
	public void loadItem(String account, int itemId, RecordSink sink) throws IOException
	{
		profile.account(account).loadItem(itemId, live(account, sink));
	}

	@Override
	public void loadItems(String account, java.util.Set<Integer> itemIds, RecordSink sink) throws IOException
	{
		profile.account(account).loadItems(itemIds, live(account, sink));
	}

	@Override
	public void loadItemsMonth(String account, YearMonth month, java.util.Set<Integer> itemIds, RecordSink sink)
		throws IOException
	{
		profile.account(account).loadItemsMonth(month, itemIds, live(account, sink));
	}

	@Override
	public void loadMonths(String account, YearMonth from, YearMonth to, RecordSink sink) throws IOException
	{
		profile.account(account).loadMonths(from, to, live(account, sink));
	}

	@Override
	public void loadSettling(String account, YearMonth from, YearMonth to, List<TimeSpan> closedIn, RecordSink sink)
		throws IOException
	{
		profile.account(account).loadSettling(from, to, closedIn, live(account, sink));
	}

	@Override
	public void loadAll(String account, RecordSink sink) throws IOException
	{
		profile.account(account).loadAll(live(account, sink));
	}

	@Override
	public java.util.List<YearMonth> months(String account) throws IOException
	{
		return new java.util.ArrayList<>(profile.account(account).months());
	}

	@Override
	public void indexMonth(String account, YearMonth month) throws IOException
	{
		profile.account(account).indexMonth(month);
	}

	/**
	 * Sync v2: lines of the account's journal the server refused as automatic work of a device that no longer held the
	 * account's lease (records.md: they never reached the site, and the lease holder's results replace them). They stay
	 * in the file, but no read returns them. Kept in {@code account.json} (section {@code sync}, {@code dead}).
	 */
	public static final String SYNC_SECTION = "sync";
	public static final String DEAD = "dead";

	/**
	 * Per account: dead positions, read from the account state once per opened store (a Redo or Restore opens a new
	 * one), then kept up to date by {@link #markDead}.
	 */
	private final java.util.Map<String, Object[]> dead = new java.util.concurrent.ConcurrentHashMap<>();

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
		JsonObject section = store.state().section(SYNC_SECTION);
		if (section.has(DEAD) && section.get(DEAD).isJsonArray())
		{
			for (JsonElement e : section.getAsJsonArray(DEAD))
			{
				loaded.add(e.getAsLong());
			}
		}
		dead.put(account, new Object[]{store, loaded});
		return loaded;
	}

	/** Marks lines dead (saved in the account state at once). Ledger thread; the engine reloads their items. */
	public void markDead(String account, java.util.Collection<Long> positions) throws IOException
	{
		java.util.Set<Long> d = dead(account);
		d.addAll(positions);
		AccountStore store = profile.account(account);
		JsonArray a = new JsonArray();
		for (long p : new java.util.TreeSet<>(d))
		{
			a.add(p);
		}
		store.state().section(SYNC_SECTION).add(DEAD, a);
		store.saveState();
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
		AccountStore store = profile.account(account);
		byte[] lots = store.readFile(LOTS_FILE);
		if (lots == null)
		{
			return Optional.empty();
		}
		try
		{
			JsonObject o = new JsonParser().parse(new String(lots, StandardCharsets.UTF_8)).getAsJsonObject();
			JsonObject totals = totals(store);
			if (newer(o) || (totals != null && newer(totals)))
			{
				// derived files are rebuilt, never trusted in a format this build doesn't know
				log.info("derived state of account {} was written in a newer format; the engine rebuilds it", account);
				return Optional.empty();
			}
			long position = o.get("pos").getAsLong();
			if (totals == null || totals.get("pos").getAsLong() != position)
			{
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
		catch (RuntimeException e)
		{
			store.health().count(StorageHealth.Event.LOTS_UNREADABLE);
			log.warn("derived state of account {} is unreadable; the engine rebuilds it", account, e);
			return Optional.empty();
		}
	}

	/** totals.json, or the totals section of an older build's index.json; null when neither is there. */
	@SuppressWarnings("deprecation")
	private static JsonObject totals(AccountStore store) throws IOException
	{
		byte[] data = store.readFile(TOTALS_FILE);
		JsonElement saved = data != null ? new JsonParser().parse(new String(data, StandardCharsets.UTF_8))
			: store.indexExtra(LEGACY_TOTALS);
		return saved != null && saved.isJsonObject() ? saved.getAsJsonObject() : null;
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
		store.writeFile(LOTS_FILE, o.toString().getBytes(StandardCharsets.UTF_8));

		JsonObject totals = new JsonObject();
		totals.addProperty("v", DERIVED_VERSION);
		totals.addProperty("pos", state.getPosition());
		JsonArray rows = new JsonArray();
		for (DerivedState.MonthItemTotals t : state.getIndex())
		{
			rows.add(totalsToJson(t));
		}
		totals.add("rows", rows);
		store.writeFile(TOTALS_FILE, totals.toString().getBytes(StandardCharsets.UTF_8));
		// index.json keeps an older build's totals until its next write; this build no longer reads them
		store.removeIndexExtra(LEGACY_TOTALS);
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
		return j;
	}

	private static DerivedState.MonthItemTotals totalsFromJson(JsonObject j)
	{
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
