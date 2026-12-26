package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlipGroup;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.SameOrder;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.recipes.V1Recipes;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.AtomicFiles;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.StorageHealth;
import com.flippingutilities.v2.storage.fills.FillCoalescer;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * An account's link to its v1 file ({@code <rsn>.json}) once 2.0 owns the account. The file is <b>frozen</b> at the
 * upgrade: 2.0 never writes it on its own (docs/v2/storage.md, "The v1 file after the upgrade").
 * <ul>
 * <li><b>Re-import</b> ({@link #checkForExternalChanges}): when the file's size/mtime/SHA-256 moved since 2.0 last read
 * or wrote it, a 1.x client (the Plugin Hub release, Classic mode of an older build) saved it. Its new orders, extra
 * fills, cancels, notes and exclusions are journaled, so 2.0 → 1.x → 2.0 loses nothing. Fields an older 1.x doesn't
 * know are never cleared by their absence; trades deleted in 2.0 stay deleted. Trades missing from the file are never
 * deleted by the re-import: they are held ({@link #pendingDeletions}, persisted) until the user applies or keeps them.
 * Nothing is written back automatically.</li>
 * <li><b>Escape hatch</b> ({@link #writeNow}): on demand only, the trades 2.0 journaled since the last write (and those
 * the user kept, or an older 1.x copy lacked) are written into the file, through the same {@link TradePersister} 1.x
 * uses. It imports what 1.x changed first, can create the file of an account 1.x never had, and is never called while
 * a 1.x client may be playing the account (the runtime checks).</li>
 * </ul>
 * State lives in the {@code v1} and {@code migration} sections of account.json. Lease holder only.
 */
@Slf4j
public final class V1Sync
{
	private static final int BATCH = 2000;

	private final AccountStore store;
	private final Filepath gameRoot;
	private final Gson gson;
	/** Positions appended by the last re-import: they came from the file, so they aren't written back to it. */
	private final Set<Long> fromFile = new HashSet<>();

	/** Whose a file name is, as far as the profile's other accounts know. */
	public interface Names
	{
		/** Another account is linked to it. */
		boolean taken(String file) throws IOException;

		/** The file there is another account's ({@link V1Files#isAnothers}). */
		boolean anothers(String file) throws IOException;
	}

	/**
	 * The offers this profile's live tracker saw with nothing filled last (as trades without fills, created when that was): 2.0 has
	 * nothing of them in the journal, and another order of the slot can't be older than them.
	 */
	private java.util.function.Supplier<List<TradeRecord>> unfilled = Collections::emptyList;

	/** When 2.0 last saw an offer being placed in a slot, 0: not known. Of one that never filled, that is all it keeps. */
	private java.util.function.IntToLongFunction placedAt = slot -> 0;

	public void setPlacedAt(java.util.function.IntToLongFunction placedAt)
	{
		this.placedAt = placedAt;
	}

	public void setUnfilled(java.util.function.Supplier<List<TradeRecord>> unfilled)
	{
		this.unfilled = unfilled;
	}

	private Names names = new Names()
	{
		@Override
		public boolean taken(String file)
		{
			return false;
		}

		@Override
		public boolean anothers(String file)
		{
			return false;
		}
	};

	public void setNames(Names names)
	{
		this.names = names;
	}

	/**
	 * @param gameRoot folder holding the v1 file (the plugin directory, or its hardcore folder)
	 * @param gson the client's injected Gson (plugins may not create their own)
	 */
	public V1Sync(AccountStore store, Filepath gameRoot, Gson gson)
	{
		this.store = store;
		this.gameRoot = gameRoot;
		this.gson = gson;
	}

	/** Points the link at a renamed file ({@code <rsn>.json}, the same content under the account's new name). */
	public void relink(String newFileName) throws IOException
	{
		JsonObject v1 = store.state().v1();
		v1.addProperty("file", newFileName);
		store.saveState();
	}

	/** True while a v1 file is linked (it is re-imported when 1.x saves it). */
	public boolean isLinked()
	{
		JsonObject v1 = store.state().v1();
		return v1 != null && v1.has("file");
	}

	/** The linked v1 file name ({@code <rsn>.json}), or null. */
	public String fileName()
	{
		JsonObject v1 = store.state().v1();
		return v1 == null || !v1.has("file") ? null : v1.get("file").getAsString();
	}

	/** When the account was frozen ({@link #freeze}), when the user confirmed it ("Looks right"); 0 = not yet. */
	public static final String FROZEN_AT = "frozenAt";
	public static final String CONFIRMED_AT = "confirmedAt";
	/** {@code migration} key: 2.0 noted the confirmation itself, there was nothing to ask (a new account, a merged history). */
	public static final String CONFIRMED_BY_2 = "confirmedBy2";
	/** In the claim of an account with a file of its own: a copy of the claimed one stands in ({@link V1Archive#standFor}). */
	public static final String CLAIMED_COPY = "copy";
	/** {@code v1} key: when a 1.x client saved a shorter copy over the file that was put back. */
	public static final String SHRANK_AT = "shrankAt";

	/**
	 * "Looks right": the user saw the new numbers. Only recorded (the file is frozen anyway). The state is
	 * {@code confirmed} too, which every older 2.0 build reads as "don't write the v1 file".
	 */
	public void confirm() throws IOException
	{
		JsonObject m = store.state().section("migration");
		m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
		if (!m.has(CONFIRMED_AT))
		{
			m.addProperty(CONFIRMED_AT, store.options().now());
		}
		store.saveState();
	}

	/**
	 * The v1 file is frozen from now on: the migration state becomes {@code confirmed} (no confirmation time, so the
	 * banner still asks), which older 2.0 betas on the same profile read as "stop dual-writing". Returns true when the
	 * state changed (saved).
	 */
	public boolean freeze() throws IOException
	{
		JsonObject m = store.state().section("migration");
		if (store.state().isMigrationConfirmed() && m.has(FROZEN_AT))
		{
			return false;
		}
		if (!store.state().isMigrationConfirmed())
		{
			m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
		}
		m.addProperty(FROZEN_AT, store.options().now());
		store.saveState();
		return true;
	}

	/** True once the user confirmed the upgrade ("Looks right"). */
	public boolean isConfirmedByUser()
	{
		JsonObject m = store.state().section("migration");
		return m.has(CONFIRMED_AT);
	}

	/** When the user confirmed the upgrade; 0 when only 2.0 did ({@link #CONFIRMED_BY_2}), or nobody. */
	public long confirmedByUserAt()
	{
		JsonObject m = store.state().section("migration");
		return !m.has(CONFIRMED_AT) || m.has(CONFIRMED_BY_2) ? 0 : m.get(CONFIRMED_AT).getAsLong();
	}

	/** Key of the per-month mirror cursor in the {@code v1} section: month → stream offset mirrored up to. */
	static final String MIRRORED = "mirrored";
	/** Trade ids a re-import found missing from the file, waiting for the user (apply or keep). */
	public static final String PENDING_DELETIONS = "pendingDeletions";
	/** Trade ids to write back into the file at the next flush (the user kept trades 1.x had dropped). */
	public static final String REMIRROR = "remirror";
	/**
	 * Trade ids the file held at its last import though the mirror cursor doesn't say so: what 1.x recorded while 2.0 had trades of
	 * its own the file doesn't have (the cursor can't move past them), and orders of 2.0's that 1.x was shown too. The newest
	 * {@link #MAX_IMPORTED}.
	 */
	public static final String IMPORTED = "imported";
	static final int MAX_IMPORTED = 2_000;
	/** Of a file that was imported ({@link AccountState#IMPORTS}): {@link V1Marks}. */
	private static final String MARKS = "marks";
	/** {@code {"<trade id>": <time>}}: the offers the file held unfinished at its last import, and as of when. */
	public static final String OPEN_THERE = "openThere";
	/** When 1.x last saw an offer change, in any of its files that was imported. */
	private static final String LAST_LOOK = "lastLook";
	/**
	 * Trade ids the file lacks that the user chose to keep, or that 1.x dropped by itself: not asked about again until the file has
	 * had them again.
	 */
	public static final String KEPT = "kept";
	/**
	 * The stamps of 2.0's last writes, each with the mirror cursor it wrote ({@code [{"at": stamp, "m": {month: end}}]}).
	 * 2.0 puts a unique {@code lastModifiedAt} in every file it writes, and 1.x carries it unchanged into its saves
	 * (no 1.x version sets it), so a re-import knows which write the saving copy was loaded from: a trade that write
	 * held and the file lacks is a deletion, one 2.0 wrote after it is only missing from an older copy.
	 */
	static final String BASES = "bases";
	/** The file's {@code lastModifiedAt} when it was linked (the conversion read that file). */
	public static final String STAMP0 = "stamp0";
	/** Ids of 1.x snapshots that continue an order under another id: {@code {"<file id>": ["<trade id>", at]}}. */
	public static final String ALIASES = "aliases";
	/**
	 * The file with the ids of orders from before 1.x gave them any, that another PC sent first: {@code {"<file id>": "<trade id>"}}. Said
	 * by {@link #TAKEN} in the state. There can be one for every order of a history, and {@code account.json} is written after almost
	 * every trade.
	 */
	static final String TAKEN_FILE = "order-ids.json.gz";
	static final String TAKEN = "orderIds";
	static final int MAX_BASES = 8;
	/** An alias whose snapshot left the file is forgotten after this long (a stale copy may still bring it back). */
	static final long ALIAS_TTL_MS = 30L * 24 * 3600_000L;

	/**
	 * How far each journal month has been mirrored into the v1 file (stream offsets). One cursor per month because
	 * positions are month-major, not in arrival order: a single position let every line appended to a month below it
	 * slip through, and one future-dated offer put it above every live append (review M1, M4).
	 * <p>
	 * Before the first flush only {@code mirroredPos} exists (the end of the conversion, or 0 for a fresh link): months
	 * below its month count as mirrored up to their current end, its month up to its offset, later months not at all.
	 * A {@code mirroredPos} in a month after today (written before the converter capped arrivals at the conversion)
	 * can't be trusted: every month from the upgrade on is mirrored again (an upsert by trade id, so harmless).
	 */
	private Map<YearMonth, Long> cursor() throws IOException
	{
		JsonObject v1 = store.state().v1();
		Map<YearMonth, Long> ends = new java.util.TreeMap<>();
		if (v1.has(MIRRORED) && v1.get(MIRRORED).isJsonObject())
		{
			for (Map.Entry<String, com.google.gson.JsonElement> e : v1.getAsJsonObject(MIRRORED).entrySet())
			{
				ends.put(YearMonth.parse(e.getKey()), e.getValue().getAsLong());
			}
			return ends;
		}
		long legacy = v1.has("mirroredPos") ? v1.get("mirroredPos").getAsLong() : 0;
		if (legacy <= 0)
		{
			return ends;
		}
		YearMonth at = JournalLines.monthOf(legacy);
		YearMonth today = com.flippingutilities.v2.storage.Months.of(store.options().now());
		JsonObject m = store.state().section("migration");
		YearMonth upgrade = m.has("cutover") ? com.flippingutilities.v2.storage.Months.of(m.get("cutover").getAsLong())
			: m.has("convertedAt") ? com.flippingutilities.v2.storage.Months.of(m.get("convertedAt").getAsLong()) : today;
		boolean future = at.isAfter(today);
		for (YearMonth month : store.months())
		{
			if (future)
			{
				if (month.isBefore(upgrade))
				{
					ends.put(month, store.monthEnd(month));
				}
			}
			else if (month.isBefore(at))
			{
				ends.put(month, store.monthEnd(month));
			}
			else if (month.equals(at))
			{
				ends.put(month, JournalLines.offsetOf(legacy));
			}
		}
		if (future)
		{
			log.warn("{}: the mirror point was in a future month ({}); every month since the upgrade is mirrored again",
				fileName(), at);
		}
		return ends;
	}

	private void saveCursor(Map<YearMonth, Long> ends)
	{
		JsonObject o = new JsonObject();
		for (Map.Entry<YearMonth, Long> e : ends.entrySet())
		{
			o.addProperty(e.getKey().toString(), e.getValue());
		}
		store.state().v1().add(MIRRORED, o);
	}

	/**
	 * Right after a conversion: the v1 file holds what is journaled so far, and nothing that comes from now on, however old it is
	 * (what 2.0 recorded before a rebuild is journaled again in its own months).
	 */
	public void fileHoldsWhatIsHere() throws IOException
	{
		Map<YearMonth, Long> ends = new java.util.TreeMap<>();
		for (YearMonth m : store.months())
		{
			ends.put(m, store.monthEnd(m));
		}
		saveCursor(ends);
		store.saveState();
	}

	/** True when the line at {@code position} was already in the v1 file at the last write. */
	private static boolean mirrored(Map<YearMonth, Long> ends, long position)
	{
		Long end = ends.get(JournalLines.monthOf(position));
		return end != null && JournalLines.offsetOf(position) < end;
	}

	// ------------------------------------------------------------------ the escape hatch

	/**
	 * True when the v1 file holds everything the journal has: it exists, every month is mirrored to its end, nothing
	 * waits to be written back and no deletion waits for the user (tests, and the escape hatch's checks).
	 */
	public boolean isCurrent() throws IOException
	{
		String file = fileName();
		if (file == null || !gameRoot.joinSegment(file).exists())
		{
			return false;
		}
		JsonObject v1 = store.state().v1();
		if (!idSet(v1, REMIRROR).isEmpty() || !idSet(v1, PENDING_DELETIONS).isEmpty())
		{
			return false;
		}
		Map<YearMonth, Long> ends = cursor();
		for (YearMonth m : store.months())
		{
			if (store.monthEnd(m) > ends.getOrDefault(m, 0L))
			{
				return false;
			}
		}
		return true;
	}

	/**
	 * "Write my 2.0 trades into the 1.x file" (Data screen; never automatic): imports what 1.x changed first, then writes
	 * the trades journaled since the last write (and those kept or written back) into the file. An account without a
	 * file (2.0 only, or the user deleted it) gets one when {@code createIfMissing}: every trade of its journal, under its
	 * current name. The caller makes sure no 1.x client plays the account (it would reload the file and drop what it
	 * hasn't saved).
	 *
	 * @return true if the file was written (false: nothing new, or no file and not creating one)
	 * @throws IOException when the file can't be read completely (it is never written over then), or a file of that
	 *                     name belongs to something else
	 */
	public boolean writeNow(boolean createIfMissing) throws IOException
	{
		boolean created = false;
		if (fileName() == null)
		{
			if (!createIfMissing)
			{
				return false;
			}
			linkNew();
			created = true;
		}
		if (archived())
		{
			throw new IOException(fileName() + " is kept compressed; put it back first");
		}
		Filepath file = gameRoot.joinSegment(fileName());
		if (!file.exists())
		{
			if (!createIfMissing)
			{
				log.info("v1 file {} is gone; not recreating it", fileName());
				return false;
			}
			created = true;
		}
		else
		{
			checkForExternalChanges();
		}
		// a new file gets the whole journal; an existing one what was journaled past the mirror cursor
		boolean whole = created;
		Map<YearMonth, Long> ends = whole ? new java.util.TreeMap<>() : cursor();
		Map<YearMonth, Long> next = new java.util.TreeMap<>(ends);
		Map<String, TradeRecord> changed = new LinkedHashMap<>();
		for (YearMonth m : store.months())
		{
			long from = ends.getOrDefault(m, 0L);
			long end = store.monthEnd(m);
			if (end <= from)
			{
				continue;
			}
			long[] reached = {from};
			// only the lines past the cursor are decoded (sealed blocks before it aren't even decompressed)
			store.scanMonthFrom(m, from, e ->
			{
				reached[0] = Math.max(reached[0], JournalLines.offsetOf(e.getPosition()) + 1);
				if (e.getRecord() instanceof TradeRecord && (whole || !fromFile.contains(e.getPosition())))
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					changed.remove(t.getId());
					changed.put(t.getId(), t);
				}
			});
			next.put(m, Math.max(reached[0], end));
		}
		JsonObject v1 = store.state().v1();
		Set<String> remirror = idSet(v1, REMIRROR);
		if (!remirror.isEmpty())
		{
			for (TradeRecord t : latestTrades(remirror).values())
			{
				changed.remove(t.getId());
				changed.put(t.getId(), t);
			}
		}
		if (changed.isEmpty() && !created)
		{
			if (!next.equals(ends) || !v1.has(MIRRORED))
			{
				saveCursor(next);
				store.saveState();
			}
			fromFile.clear();
			return false;
		}
		AccountData data;
		if (created)
		{
			data = new AccountData();
			data.setAccountId(store.accountHash());
		}
		else
		{
			data = readComplete(file);
			if (data == null)
			{
				throw new IOException(fileName() + " can't be read completely; it isn't written over");
			}
		}
		if (data.getAccountId() == null)
		{
			data.setAccountId(store.accountHash()); // the released 1.x doesn't know it, and drops it at each save
		}
		if (!nameTheNameless(data, new V1Source(fileName(), file)))
		{
			throw new IOException(fileName() + " reads differently twice; it isn't written over");
		}
		renameAliases(data, orderIds());
		apply(data, new ArrayList<>(changed.values()), displayName());
		data.setLastStoredAt(Instant.now());
		long stamp = nextStamp(v1);
		data.setLastModifiedAt(Instant.ofEpochMilli(stamp));
		new TradePersister(gson, gameRoot).writeToFile(baseName(), data);
		fromFile.clear();
		recordFile(v1, Seen.of(file));
		addBase(v1, stamp, ends, next);
		saveCursor(next);
		v1.remove(REMIRROR);
		v1.remove(KEPT);
		v1.remove(IMPORTED);
		v1.remove(OPEN_THERE);
		v1.addProperty("writtenAt", store.options().now());
		store.saveState();
		log.info("wrote {} trades into {} on request{}", changed.size(), fileName(), created ? " (a new file)" : "");
		return true;
	}

	/**
	 * An offer without an id (old versions wrote none) gets the one its trade has in the journal, made from what it holds:
	 * otherwise the trade would be written next to it, and what 1.x made of the offer would have other ids at every load. False when
	 * the file can't be read the same way twice: then nothing is named.
	 */
	public static boolean nameTheNameless(AccountData data, V1Source file) throws IOException
	{
		if (data.getTrades().stream().allMatch(i -> i.getHistory().getCompressedOfferEvents().stream().allMatch(o -> o.getUuid() != null)))
		{
			return true;
		}
		// both read the file in its order
		List<List<V1Offer>> read = new ArrayList<>();
		List<Integer> items = new ArrayList<>();
		try (InputStream in = file.open())
		{
			V1Reader.read(in, (itemId, name, by, offers) ->
			{
				read.add(offers);
				items.add(itemId);
			});
		}
		for (int i = 0; i < data.getTrades().size(); i++)
		{
			if (i >= read.size() || items.get(i) != data.getTrades().get(i).getItemId()
				|| data.getTrades().get(i).getHistory().getCompressedOfferEvents().size() != read.get(i).size())
			{
				return false;
			}
		}
		for (int i = 0; i < data.getTrades().size(); i++)
		{
			List<OfferEvent> offers = data.getTrades().get(i).getHistory().getCompressedOfferEvents();
			for (int k = 0; k < offers.size(); k++)
			{
				V1Offer o = read.get(i).get(k);
				if (offers.get(k).getUuid() == null)
				{
					offers.get(k).setUuid(V1Mapping.tradeId(o, o.itemId == 0 ? items.get(i) : o.itemId));
				}
			}
		}
		return true;
	}

	/** The v1 file is kept compressed ({@link V1Archive}): one under its name was started by a 1.x client since. */
	public boolean archived()
	{
		return isLinked() && V1Archive.standsIn(gameRoot, store.accountHash());
	}

	/**
	 * Writes the v1 file again from its compressed copy ("Restore the 1.x file"). What a 1.x client saved under its name
	 * since is imported first and kept compressed.
	 */
	public void putBack() throws IOException
	{
		if (!archived())
		{
			throw new IOException("the 1.x file isn't kept compressed");
		}
		if (names.anothers(fileName()))
		{
			throw new IOException(fileName() + " is another account's file. Log in on this account once, so 2.0 knows its name, then"
				+ " restore its file");
		}
		String hash = store.accountHash();
		JsonObject v1 = store.state().v1();
		String sha = null;
		for (int i = 0; sha == null; i++)
		{
			if (i == 3)
			{
				throw new IOException("a 1.x client keeps saving " + fileName() + ": close it and try again");
			}
			checkForExternalChanges();
			boolean there = gameRoot.joinSegment(fileName()).exists();
			sha = V1Archive.putBack(gameRoot, hash, fileName(), there ? num(v1, "size") : -1, there ? num(v1, "mtime") : -1, store.options(),
				this::importAside);
		}
		if (!v1.has("sha256") || !sha.equals(v1.get("sha256").getAsString()))
		{
			// what was mirrored speaks of a file 1.x started since: nothing counts as in this one (V1Files.attach)
			v1.remove(MIRRORED);
			v1.remove(BASES);
			v1.addProperty("mirroredPos", 0L);
			// a 1.x client carries it along: a save with it is of one that loaded this file
			Long stamp = stampOf(new V1Source(fileName(), gameRoot.joinSegment(fileName())));
			v1.remove(STAMP0);
			if (stamp != null)
			{
				v1.addProperty(STAMP0, stamp);
			}
			fromFile.clear();
		}
		Filepath file = gameRoot.joinSegment(fileName());
		recordFile(v1, new Seen(file.size(), file.getLastModifiedTime().toMillis(), sha));
		v1.remove(SHRANK_AT);
		v1.remove(KEPT);
		v1.remove(IMPORTED);
		v1.remove(OPEN_THERE);
		store.saveState();
		// last: until then, what the file lacks doesn't look deleted
		V1Archive.retire(gameRoot, hash, store.options());
		log.info("{} is back from its compressed copy", fileName());
	}

	private static Long stampOf(V1Source file) throws IOException
	{
		try (InputStream in = file.open())
		{
			return V1Reader.read(in, (itemId, name, by, offers) -> { }).lastModifiedAt;
		}
	}

	/** Takes in a file a 1.x client saved that lost its name to another save (nothing it lacks was deleted). */
	public void importAside(Filepath file) throws IOException
	{
		reimport(file, null, true, null);
	}

	/**
	 * The file of a name one was imported under is that one, saved again since: it has an order that one had, or a trade of this account.
	 * A finished one, or one that was open and can have gone on.
	 */
	public boolean hasSomeOf(V1Source file) throws IOException
	{
		JsonObject was = store.state().tookIn().get(file.getName());
		if (was != null && was.has(MARKS) && V1Marks.in(was.getAsJsonObject(MARKS), file))
		{
			return true;
		}
		V1BackupFile.Content in = new V1BackupFile.Content(file.withOrderIds(orderIds()));
		List<LedgerRecord> trades = new ArrayList<>();
		boolean[] any = {false};
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				any[0] |= in.has(((TradeRecord) e.getRecord()).getId());
				trades.add(e.getRecord());
			}
		});
		return any[0] || !V1OpenOrders.continued(file, trades, orderIds()).isEmpty();
	}

	/**
	 * How many finished trades that came from the 1.x file {@code now} lacks: a rebuild from it would drop them. Trades deleted
	 * in 2.0 don't count, nor those from the upgrade ({@code after}) on, which a rebuild carries over. One that was removed in 1.x and
	 * brought back in 2.0 is one of these: after a rebuild it has the upgrade's line and the last one, and no deletion in between.
	 */
	public int missingFrom(V1BackupFile.Content now, long after) throws IOException
	{
		Set<String> missing = new HashSet<>();
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord && !e.isRemote()) // the site's come back from there
			{
				TradeRecord t = (TradeRecord) e.getRecord();
				if (t.isDeleted() || e.getArrivedAt() >= after)
				{
					missing.remove(t.getId());
				}
				else if (t.getState() != TradeState.ACTIVE && t.getFilledQty() > 0
					&& !now.has(t.getId(), t.getItemId(), t.isBuy(), t.getUpdatedAt(), t.getFilledQty(), t.getSpent() / t.getFilledQty()))
				{
					missing.add(t.getId());
				}
			}
		});
		return missing.size();
	}

	/**
	 * Whether {@code copy} can stand for the account's own 1.x file next to {@code claimed}, the one it took over: the two have every trade
	 * that came from them, with all the units recorded here. And at least one of these only the copy has whole: else nothing says that
	 * it is this account's, as another one can have the name by now.
	 */
	public boolean isOwnCopy(V1BackupFile.Content copy, V1BackupFile.Content claimed, long after) throws IOException
	{
		if (copy.isAnothers(store.accountHash()))
		{
			return false;
		}
		Map<String, TradeRecord> was = new HashMap<>();
		Set<String> deleted = new HashSet<>(), since = new HashSet<>();
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) e.getRecord();
				if (e.getArrivedAt() < after)
				{
					was.put(t.getId(), t);
				}
				else
				{
					since.add(t.getId());
				}
				if (t.isDeleted())
				{
					deleted.add(t.getId());
				}
				else
				{
					deleted.remove(t.getId());
				}
			}
		});
		boolean says = false;
		for (TradeRecord t : was.values())
		{
			if (t.getFilledQty() <= 0 || deleted.contains(t.getId()))
			{
				continue;
			}
			boolean finished = t.getState() != TradeState.ACTIVE;
			if (claimed.hasUnitsOf(t))
			{
				continue;
			}
			if (copy.hasUnitsOf(t))
			{
				says |= finished;
			}
			else if (finished && !since.contains(t.getId()) || copy.has(t.getId()) || claimed.has(t.getId()))
			{
				return false; // (what neither has is carried over: an open order, which 1.x can have under another id, or one 2.0 brought back)
			}
		}
		return says;
	}

	/** Links an account that has no v1 file to a new one under its current name (the escape hatch creates it). */
	private void linkNew() throws IOException
	{
		AccountRecord a = store.state().account();
		String name = a == null ? null : a.currentName();
		if (name == null || name.isEmpty())
		{
			throw new IOException("the account's name isn't known yet: log in on it once first");
		}
		String file = name + ".json";
		if (names.taken(file))
		{
			throw new IOException(file + " is the 1.x file of another account that had this name; log in on that one once first");
		}
		if (gameRoot.joinSegment(file).exists())
		{
			throw new IOException(file + " already exists and belongs to another history; rename it first");
		}
		JsonObject link = new JsonObject();
		link.addProperty("file", file);
		link.addProperty("linkedAt", store.options().now());
		store.state().json().add("v1", link);
	}

	private static Set<String> idSet(JsonObject section, String key)
	{
		Set<String> out = new java.util.LinkedHashSet<>();
		if (section != null && section.has(key) && section.get(key).isJsonArray())
		{
			for (com.google.gson.JsonElement e : section.getAsJsonArray(key))
			{
				out.add(e.getAsString());
			}
		}
		return out;
	}

	/** Ids ({@link #KEPT} and the like, or the names in {@link #OPEN_THERE}) with these for those of them that are here. Null when there is none. */
	public static com.google.gson.JsonElement renamed(com.google.gson.JsonElement set, Map<String, String> ids)
	{
		if (set != null && set.isJsonObject() && !ids.isEmpty())
		{
			JsonObject out = new JsonObject();
			set.getAsJsonObject().entrySet().forEach(e -> out.add(ids.getOrDefault(e.getKey(), e.getKey()), e.getValue()));
			return out;
		}
		if (set == null || !set.isJsonArray() || ids.isEmpty())
		{
			return set;
		}
		com.google.gson.JsonArray out = new com.google.gson.JsonArray();
		set.getAsJsonArray().forEach(id -> out.add(ids.getOrDefault(id.getAsString(), id.getAsString())));
		return out;
	}

	private static void putIdSet(JsonObject section, String key, Set<String> ids)
	{
		if (ids.isEmpty())
		{
			section.remove(key);
			return;
		}
		com.google.gson.JsonArray a = new com.google.gson.JsonArray();
		ids.forEach(a::add);
		section.add(key, a);
	}

	/** The latest trade line of each id (a full read: only for the rare decisions below). */
	private Map<String, TradeRecord> latestTrades(Set<String> ids) throws IOException
	{
		Map<String, TradeRecord> out = new LinkedHashMap<>();
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord && ids.contains(((TradeRecord) e.getRecord()).getId()))
			{
				out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
			}
		});
		return out;
	}

	// ------------------------------------------------------------------ which write a 1.x copy comes from

	/** A stamp no earlier write had (the file's {@code lastModifiedAt}). */
	private long nextStamp(JsonObject v1)
	{
		long last = v1.has(STAMP0) ? v1.get(STAMP0).getAsLong() : 0;
		if (v1.has(BASES) && v1.get(BASES).isJsonArray())
		{
			for (com.google.gson.JsonElement e : v1.getAsJsonArray(BASES))
			{
				last = Math.max(last, e.getAsJsonObject().get("at").getAsLong());
			}
		}
		return Math.max(store.options().now(), last + 1);
	}

	/**
	 * Remembers what this write holds. The first write also keeps the link's base (a copy loaded before the upgrade
	 * holds what the conversion read: the cursor before this write).
	 */
	private void addBase(JsonObject v1, long stamp, Map<YearMonth, Long> before, Map<YearMonth, Long> written)
	{
		com.google.gson.JsonArray bases = v1.has(BASES) && v1.get(BASES).isJsonArray() ? v1.getAsJsonArray(BASES)
			: new com.google.gson.JsonArray();
		if (!v1.has(BASES) && v1.has(STAMP0))
		{
			bases.add(base(v1.get(STAMP0).getAsLong(), before));
		}
		bases.add(base(stamp, written));
		while (bases.size() > MAX_BASES)
		{
			bases.remove(0);
		}
		v1.add(BASES, bases);
	}

	private static JsonObject base(long at, Map<YearMonth, Long> ends)
	{
		JsonObject b = new JsonObject();
		b.addProperty("at", at);
		JsonObject m = new JsonObject();
		ends.forEach((k, v) -> m.addProperty(k.toString(), v));
		b.add("m", m);
		return b;
	}

	/**
	 * What 2.0 had written into the file a 1.x copy with this stamp was loaded from (month → mirrored end), or null
	 * when the stamp is unknown (a file 2.0 never wrote that way, a restored copy, a 1.x fresh start).
	 */
	private Map<YearMonth, Long> baseFor(Long stamp) throws IOException
	{
		if (stamp == null)
		{
			return null;
		}
		JsonObject v1 = store.state().v1();
		if (v1.has(BASES) && v1.get(BASES).isJsonArray())
		{
			for (com.google.gson.JsonElement e : v1.getAsJsonArray(BASES))
			{
				JsonObject b = e.getAsJsonObject();
				if (b.get("at").getAsLong() == stamp)
				{
					Map<YearMonth, Long> out = new java.util.TreeMap<>();
					for (Map.Entry<String, com.google.gson.JsonElement> m : b.getAsJsonObject("m").entrySet())
					{
						out.put(YearMonth.parse(m.getKey()), m.getValue().getAsLong());
					}
					return out;
				}
			}
			return null;
		}
		JsonObject claim = store.state().claim();
		if (claim != null && claim.has(CLAIMED_COPY))
		{
			return null; // the conversion read another file, which can have the same stamp: 1.x loaded both in one millisecond
		}
		// not written by 2.0 yet: the linked file is the one the conversion read
		return v1.has(STAMP0) && v1.get(STAMP0).getAsLong() == stamp ? cursor() : null;
	}

	/** The 1.x file's ids of orders that 2.0 has under another one, for a rebuild from that file. */
	public Map<String, String> orderIds() throws IOException
	{
		JsonObject v1 = store.state().v1();
		return targets(v1 == null ? null : v1.get(ALIASES), takenIds());
	}

	/** {@link #TAKEN_FILE}, empty when there is none. */
	public Map<String, String> takenIds() throws IOException
	{
		JsonObject v1 = store.state().v1();
		Map<String, String> out = new HashMap<>();
		if (v1 != null && v1.has(TAKEN))
		{
			byte[] file = store.readFile(TAKEN_FILE);
			if (file == null)
			{
				throw new IOException(TAKEN_FILE + " of account " + store.accountHash() + " is missing");
			}
			new com.google.gson.JsonParser().parse(new String(AtomicFiles.gunzip(file), StandardCharsets.UTF_8)).getAsJsonObject().entrySet()
				.forEach(e -> out.put(e.getKey(), e.getValue().getAsString()));
		}
		return out;
	}

	/** Keeps these in {@link #TAKEN_FILE}; the caller saves the state. */
	public void setTakenIds(Map<String, String> ids) throws IOException
	{
		if (ids.isEmpty())
		{
			return;
		}
		JsonObject o = new JsonObject();
		new java.util.TreeMap<>(ids).forEach(o::addProperty);
		store.writeFile(TAKEN_FILE, AtomicFiles.gzip(o.toString().getBytes(StandardCharsets.UTF_8)));
		store.state().v1().addProperty(TAKEN, ids.size());
	}

	/** 1.x snapshot id -> the trade it continues, by {@link #ALIASES} and these. */
	public static Map<String, String> targets(com.google.gson.JsonElement aliases, Map<String, String> taken)
	{
		Map<String, String> out = new HashMap<>(taken);
		if (aliases != null && aliases.isJsonObject())
		{
			for (Map.Entry<String, com.google.gson.JsonElement> e : aliases.getAsJsonObject().entrySet())
			{
				out.put(e.getKey(), e.getValue().getAsJsonArray().get(0).getAsString());
			}
		}
		// a snapshot whose id was that of one order can go on as another one (an earlier beta gives the next offer the same id): what
		// it is now counts
		for (Map.Entry<String, String> e : out.entrySet())
		{
			String to = e.getValue();
			for (int i = 0; i < out.size() && out.containsKey(to) && !out.get(to).equals(e.getKey()); i++)
			{
				to = out.get(to);
			}
			e.setValue(to);
		}
		return out;
	}

	/**
	 * A 1.x snapshot that continues a trade under another id takes the trade's id in the file 2.0 writes, so a 1.x
	 * client reloading it shows the order once (the trade itself is upserted by its id). Snapshots the file has twice under one id stay:
	 * 1.x counts them both, and so do its results that 2.0 kept.
	 */
	public static void renameAliases(AccountData data, Map<String, String> aliases)
	{
		if (aliases.isEmpty())
		{
			return;
		}
		for (FlippingItem item : data.getTrades())
		{
			List<OfferEvent> offers = item.getHistory().getCompressedOfferEvents();
			// of a trade under several ids the most advanced snapshot stays (the trade's own and its continuations')
			Map<String, OfferEvent> best = new HashMap<>();
			Map<String, String> oneId = new HashMap<>();
			Set<String> several = new HashSet<>();
			for (OfferEvent o : offers)
			{
				if (o.getUuid() == null)
				{
					continue;
				}
				String id = aliases.getOrDefault(o.getUuid(), o.getUuid());
				String before = oneId.putIfAbsent(id, o.getUuid());
				if (before != null && !before.equals(o.getUuid()))
				{
					several.add(id);
				}
				OfferEvent b = best.get(id);
				if (b == null || o.getCurrentQuantityInTrade() > b.getCurrentQuantityInTrade()
					|| (o.getCurrentQuantityInTrade() == b.getCurrentQuantityInTrade() && o.getTime() != null
					&& b.getTime() != null && o.getTime().isAfter(b.getTime())))
				{
					best.put(id, o);
				}
			}
			offers.removeIf(o ->
			{
				String id = o.getUuid() == null ? null : aliases.getOrDefault(o.getUuid(), o.getUuid());
				return several.contains(id) && best.get(id) != o && !(id.startsWith("v1-") && sameSnapshot(best.get(id), o));
			});
			for (OfferEvent o : offers)
			{
				String to = aliases.get(o.getUuid());
				if (to != null)
				{
					o.setUuid(to);
				}
			}
		}
		for (OfferEvent o : data.getLastOffers().values())
		{
			String to = o == null ? null : aliases.get(o.getUuid());
			if (to != null)
			{
				o.setUuid(to);
			}
		}
		for (RecipeFlipGroup g : data.getRecipeFlipGroups())
		{
			for (PartialOffer part : g.getPartialOffers())
			{
				String to = aliases.get(part.getOfferUuid());
				if (to != null)
				{
					part.setOfferUuid(to);
				}
			}
		}
	}

	/** Copies of one snapshot without an id, that 1.x gave an id each since. */
	private static boolean sameSnapshot(OfferEvent a, OfferEvent b)
	{
		return a.getCurrentQuantityInTrade() == b.getCurrentQuantityInTrade() && java.util.Objects.equals(a.getTime(), b.getTime());
	}

	/** The file as it is now counts as read (a confirmed account's broken copy that can't be imported). */
	public void markSeen() throws IOException
	{
		String name = fileName();
		Filepath file = name == null ? null : gameRoot.joinSegment(name);
		if (file != null && file.exists())
		{
			store.state().v1().remove(UNREAD);
			markSeen(file.size(), file.getLastModifiedTime().toMillis());
		}
	}

	private void markSeen(long size, long mtime) throws IOException
	{
		JsonObject v1 = store.state().v1();
		v1.addProperty("size", size);
		v1.addProperty("mtime", mtime);
		store.saveState();
	}

	/** {@code v1} key: SHA-256 of the file that couldn't be imported as it is; empty when another program held it. */
	private static final String UNREAD = "unread";
	private long unreadAt;
	private String readingSha;

	private void unread(String sha)
	{
		store.state().v1().addProperty(UNREAD, sha == null ? "" : sha);
		unreadAt = store.options().now();
	}

	/**
	 * The file that couldn't be imported has another content by now, though its size and time are the same (the good one was put back like
	 * that), or it can be read by now: then it counts as changed. Looked at once a minute; only the bytes, as long as it is the damaged one.
	 */
	public void lookAgain()
	{
		JsonObject v1 = store.state().v1();
		if (v1 == null || !v1.has(UNREAD) || fileName() == null || Math.abs(store.options().now() - unreadAt) < V1BackupFile.LOOKS_MS)
		{
			return;
		}
		unreadAt = store.options().now();
		try
		{
			if (!V1Converter.sha256(gameRoot.joinSegment(fileName())).equals(v1.get(UNREAD).getAsString()))
			{
				v1.remove(UNREAD);
				v1.addProperty("mtime", -1);
			}
		}
		catch (IOException e)
		{
			log.debug("{} can't be read now", fileName(), e); // another program holds it, or it is gone
		}
	}

	/** Size and mtime of the file when {@link #checkForExternalChanges} began to read it. */
	private long[] reading;

	/**
	 * The file couldn't be imported, and counts as read as it was then. Not as it is now: 1.x can have been writing it, and be done with it
	 * by now.
	 */
	public void markFailed() throws IOException
	{
		if (reading == null)
		{
			markSeen();
			return;
		}
		unread(readingSha);
		markSeen(reading[0], reading[1]);
	}

	/** Trades the escape hatch writes back besides the new ones (kept by the user, or missing from an older 1.x copy). */
	public int writeBackCount()
	{
		return idSet(store.state().v1(), REMIRROR).size();
	}

	// ------------------------------------------------------------------ deletions held for the user

	/**
	 * Trades the v1 file lost while 1.x ran on it (deleted there, or a file older than what 2.0 mirrored: a 1.x
	 * fallback to its .backup.json, a hand-restored copy, a second client saving its stale copy). A re-import never
	 * applies these: they wait here, across restarts, until the user picks {@link #applyPendingDeletions} or
	 * {@link #keepPendingDeletions} (review M2, M3).
	 */
	public List<String> pendingDeletions()
	{
		return new ArrayList<>(idSet(store.state().v1(), PENDING_DELETIONS));
	}

	/** The held trades as last journaled (for the review list), by id. */
	public Map<String, TradeRecord> pendingDeletionTrades() throws IOException
	{
		Set<String> ids = idSet(store.state().v1(), PENDING_DELETIONS);
		return ids.isEmpty() ? new LinkedHashMap<>() : latestTrades(ids);
	}

	/**
	 * The user decided trade by trade: those in {@code delete} are deleted in the journal too, the others are kept (the
	 * escape hatch writes them back). Returns {deleted, kept}.
	 */
	public int[] resolvePendingDeletions(Set<String> delete) throws IOException
	{
		JsonObject v1 = store.state().v1();
		Set<String> ids = idSet(v1, PENDING_DELETIONS);
		Set<String> del = new java.util.HashSet<>(ids);
		del.retainAll(delete);
		Set<String> keep = new java.util.HashSet<>(ids);
		keep.removeAll(del);
		int deleted = del.isEmpty() ? 0 : deletePending(v1, del);
		if (!keep.isEmpty())
		{
			Set<String> remirror = idSet(v1, REMIRROR);
			remirror.addAll(keep);
			putIdSet(v1, REMIRROR, remirror);
			rememberKept(v1, keep);
		}
		v1.remove(PENDING_DELETIONS);
		store.saveState();
		log.info("{}: of the trades 1.x removed, {} deleted in 2.0 too, {} kept (the escape hatch writes them back)", fileName(),
			deleted, keep.size());
		return new int[]{deleted, keep.size()};
	}

	/** The user confirmed: the held trades are deleted in the journal too. Returns how many were deleted. */
	public int applyPendingDeletions() throws IOException
	{
		JsonObject v1 = store.state().v1();
		Set<String> ids = idSet(v1, PENDING_DELETIONS);
		if (ids.isEmpty())
		{
			return 0;
		}
		int n = deletePending(v1, ids);
		v1.remove(PENDING_DELETIONS);
		store.saveState();
		log.info("{}: {} trades removed by 1.x are now deleted in 2.0 too", fileName(), n);
		return n;
	}

	private static void rememberKept(JsonObject v1, Set<String> ids)
	{
		Set<String> kept = idSet(v1, KEPT);
		kept.addAll(ids);
		putIdSet(v1, KEPT, kept);
	}

	private int deletePending(JsonObject v1, Set<String> ids) throws IOException
	{
		long now = store.options().now();
		List<LedgerRecord> out = new ArrayList<>();
		for (TradeRecord t : latestTrades(ids).values())
		{
			if (!t.isDeleted())
			{
				out.add(t.toBuilder().deleted(true).modifiedAt(now).build());
			}
		}
		for (int i = 0; i < out.size(); i += BATCH)
		{
			for (JournalEntry e : store.append(out.subList(i, Math.min(out.size(), i + BATCH))))
			{
				fromFile.add(e.getPosition()); // the file already lacks them: not written back
			}
		}
		return out.size();
	}

	/**
	 * The user kept the trades: nothing is deleted. The file stays frozen; a later "write my 2.0 trades into the 1.x
	 * file" writes them back too. Returns how many were kept.
	 */
	public int keepPendingDeletions() throws IOException
	{
		JsonObject v1 = store.state().v1();
		Set<String> ids = idSet(v1, PENDING_DELETIONS);
		if (ids.isEmpty())
		{
			return 0;
		}
		Set<String> remirror = idSet(v1, REMIRROR);
		remirror.addAll(ids);
		putIdSet(v1, REMIRROR, remirror);
		rememberKept(v1, ids);
		v1.remove(PENDING_DELETIONS);
		store.saveState();
		log.info("{}: kept {} trades 1.x had removed", fileName(), ids.size());
		return ids.size();
	}

	/** The whole v1 file through the client's Gson, or null (counted) when it isn't completely readable. */
	AccountData readComplete(Filepath file) throws IOException
	{
		AccountData data;
		try (BufferedReader r = file.openBufferedReader())
		{
			data = gson.fromJson(r, AccountData.class);
		}
		catch (RuntimeException | IOException e)
		{
			store.health().count(StorageHealth.Event.V1_UNREADABLE);
			log.warn("v1 file {} can't be read completely; not writing it", fileName(), e);
			return null;
		}
		if (data == null || data.getTrades() == null || (data.getTrades().isEmpty() && file.size() > 4096))
		{
			store.health().count(StorageHealth.Event.V1_UNREADABLE);
			log.warn("v1 file {} read as empty; not writing it", fileName());
			return null;
		}
		for (RecipeFlipGroup g : data.getRecipeFlipGroups())
		{
			// an older 1.x wrote the whole recipe, which is not written any more: its key takes its place, as 1.x does
			if (g.getRecipeKey() == null && g.getRecipe() != null)
			{
				g.setRecipeKey(V1Recipes.key(g.getRecipe()));
			}
			for (PartialOffer part : g.getPartialOffers())
			{
				// nor is the whole offer it kept in each part: only its id is
				part.hydrateOffer(Collections.emptyMap());
				if (part.getOfferUuid() == null)
				{
					throw new IOException("a recipe flip in " + fileName() + " names no offer: it would be lost. The file isn't written");
				}
			}
		}
		return data;
	}

	private String baseName()
	{
		return fileName().substring(0, fileName().length() - ".json".length());
	}

	private String displayName()
	{
		AccountRecord a = store.state().account();
		return a != null && a.currentName() != null ? a.currentName() : baseName();
	}

	/**
	 * Applies v2 trades to a v1 account: upsert by uuid, removal of deleted trades. A new offer goes where its time belongs. One that is
	 * there keeps its place while its time is the same: 1.x pairs sales with purchases in the file's order, which isn't always that of
	 * the times, so another place would change its profit.
	 */
	static void apply(AccountData data, List<TradeRecord> trades, String flippedBy)
	{
		Map<Integer, FlippingItem> items = new HashMap<>();
		for (FlippingItem item : data.getTrades())
		{
			items.putIfAbsent(item.getItemId(), item);
		}
		for (TradeRecord t : trades)
		{
			FlippingItem item = items.get(t.getItemId());
			if (item == null)
			{
				if (t.isDeleted() || t.getFilledQty() == 0)
				{
					continue;
				}
				// 1.x fills the name and GE limit in from the item manager when it loads the item
				item = new FlippingItem(t.getItemId(), "", -1, flippedBy);
				item.setValidFlippingPanelItem(true);
				data.getTrades().add(0, item);
				items.put(t.getItemId(), item);
			}
			List<OfferEvent> offers = item.getHistory().getCompressedOfferEvents();
			int at = -1;
			for (int i = 0; i < offers.size(); i++)
			{
				if (t.getId().equals(offers.get(i).getUuid()))
				{
					at = i;
					break;
				}
			}
			if (t.isDeleted())
			{
				if (at >= 0)
				{
					offers.remove(at);
				}
				continue;
			}
			if (at < 0 && t.getFilledQty() == 0)
			{
				continue; // (a line for the other PCs: FillCoalescer.unfilled)
			}
			OfferEvent o;
			Instant was = null;
			if (at >= 0)
			{
				o = offers.remove(at);
				was = o.getTime();
			}
			else
			{
				o = new OfferEvent();
				o.setUuid(t.getId());
			}
			fill(o, t, flippedBy);
			boolean stays = was != null && was.toEpochMilli() == o.getTime().toEpochMilli();
			int pos = stays ? at : offers.size();
			while (!stays && pos > 0 && offers.get(pos - 1).getTime() != null && offers.get(pos - 1).getTime().isAfter(o.getTime()))
			{
				pos--;
			}
			offers.add(pos, o);
			if (t.getSlot() != null && t.getSlot() >= 0)
			{
				OfferEvent last = data.getLastOffers().get(t.getSlot());
				if (last == null || last.getTime() == null || !last.getTime().isAfter(o.getTime()))
				{
					data.getLastOffers().put(t.getSlot(), o);
				}
			}
		}
	}

	/** v2 trade → v1 snapshot fields. Keeps what v2 doesn't own (tick bookkeeping, slot timer start). */
	static void fill(OfferEvent o, TradeRecord t, String madeBy)
	{
		long filled = Math.max(0, t.getFilledQty());
		o.setBuy(t.isBuy());
		o.setItemId(t.getItemId());
		o.setCurrentQuantityInTrade((int) Math.min(Integer.MAX_VALUE, filled));
		o.setTotalQuantityInTrade((int) Math.min(Integer.MAX_VALUE, Math.max(t.getTotalQty(), filled)));
		o.setPrice(filled > 0 ? t.getSpent() / filled : (t.getOfferPrice() == null ? 0 : t.getOfferPrice()));
		o.setExactPreTaxPrice(OfferEvent.exactAveragePrice(t.getSpent(), filled));
		o.setTime(Instant.ofEpochMilli(t.getUpdatedAt()));
		o.setSlot(t.getSlot() == null ? -1 : t.getSlot());
		o.setState(V1Mapping.gameStateOf(t.getState(), t.isBuy()));
		if (o.getTradeStartedAt() == null && o.getFirstSeenAt() == null && t.getCreatedAt() != t.getUpdatedAt())
		{
			o.setFirstSeenAt(t.getCreatedAt());
		}
		int ticks = t.getTicksToFirstFill() == null ? OfferEvent.UNKNOWN_TICKS : t.getTicksToFirstFill();
		if (ticks != o.getTicksToFirstFill())
		{
			o.setTicksToFirstFillOverride(ticks);
		}
		o.setNote(t.getNote());
		o.setExcluded(t.isExcluded());
		o.setModifiedAt(t.getModifiedAt());
		o.setSource("plugin".equals(t.getSource()) ? null : t.getSource());
		o.setMadeBy(madeBy);
		if (t.getOfferPrice() != null)
		{
			o.setListedPrice(t.getOfferPrice());
		}
	}

	// ------------------------------------------------------------------ re-import

	/**
	 * Re-imports the v1 file if it changed since 2.0 last read or wrote it (1.x ran on it).
	 *
	 * @return the re-import report, or null when nothing changed
	 */
	public ConversionReport checkForExternalChanges() throws IOException
	{
		if (!isLinked())
		{
			return null;
		}
		Filepath file = gameRoot.joinSegment(fileName());
		if (!file.exists())
		{
			return null;
		}
		lookAgain();
		JsonObject v1 = store.state().v1();
		long size = file.size();
		long mtime = file.getLastModifiedTime().toMillis();
		if (size == num(v1, "size") && mtime == num(v1, "mtime"))
		{
			return null;
		}
		reading = new long[]{size, mtime};
		readingSha = null;
		if (archived() && names.anothers(fileName()))
		{
			// the account's own file is the copy; whoever has the name now started this one
			log.info("{} is another account's: it isn't imported into {}", fileName(), store.accountHash());
			markSeen();
			return null;
		}
		String sha = readingSha = V1Converter.sha256(file);
		if (v1.has("sha256") && sha.equals(v1.get("sha256").getAsString()))
		{
			v1.addProperty("size", size);
			v1.addProperty("mtime", mtime);
			v1.remove(UNREAD);
			store.saveState();
			return null;
		}
		// the re-import records this hash rather than hashing the file a second time; taken before the import reads
		// the file, it can only be older than what was imported, and an older one only makes the next check import again
		// a file 1.x started after this one was compressed never held the older trades: they aren't deletions
		try
		{
			return reimport(file, archived() ? null : cursor(), true, new Seen(size, mtime, sha));
		}
		catch (IOException | RuntimeException e)
		{
			if (!archived() || !V1BackupFile.isDamaged(file))
			{
				throw e;
			}
			// its history came from the copy that stands in; the file is looked at again once 1.x has saved it
			log.info("{} is damaged: nothing is imported from it", fileName());
			unread(sha);
			markSeen(size, mtime);
			return null;
		}
	}

	private static long num(JsonObject o, String key)
	{
		return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsLong() : -1;
	}

	/** Size, mtime and SHA-256 of the v1 file, as recorded in {@code v1}. */
	private static final class Seen
	{
		final long size;
		final long mtime;
		final String sha256;

		Seen(long size, long mtime, String sha256)
		{
			this.size = size;
			this.mtime = mtime;
			this.sha256 = sha256;
		}

		static Seen of(Filepath file) throws IOException
		{
			return new Seen(file.size(), file.getLastModifiedTime().toMillis(), V1Converter.sha256(file));
		}
	}

	/**
	 * Imports the linked file now, even after confirmation (attaching an old file to an account that already has a
	 * journal). Nothing is deleted unless the file holds explicit tombstones: the journal never mirrored this file.
	 */
	public ConversionReport importNow() throws IOException
	{
		Filepath file = fileName() == null ? null : gameRoot.joinSegment(fileName());
		if (file == null || !file.exists())
		{
			throw new IOException("no linked v1 file to import");
		}
		return reimport(file, cursor(), true, null);
	}

	/**
	 * Imports another v1 file of this account once, without linking it (a file left under an old name): new trades,
	 * extra fills, closes and edits; never deletions (nothing of the journal was mirrored to it). {@link V1Files#attach}
	 * calls it for a file 1.x saved under another name of a linked account.
	 */
	public ConversionReport importOnce(String otherFile) throws IOException
	{
		Filepath file = gameRoot.joinSegment(otherFile);
		if (!file.exists())
		{
			throw new IOException("no v1 file " + otherFile);
		}
		return reimport(file, null, false, null);
	}

	private static long newest(long[] slots)
	{
		return Arrays.stream(slots).max().getAsLong();
	}

	/** When 1.x last saw an offer change, as far as its files that were imported say; 0: not known. */
	public long lastLook()
	{
		JsonObject v1 = store.state().v1();
		long at = v1 != null && v1.has(LAST_LOOK) ? v1.get(LAST_LOOK).getAsLong() : 0;
		return at > store.options().now() ? 0 : at; // (the PC's clock was ahead once)
	}

	/** What the file holds that the mirror cursor doesn't say it does ({@link #IMPORTED}). */
	private void rememberHeld(Map<String, V1Offer> offers, Map<String, Known> known) throws IOException
	{
		Map<YearMonth, Long> ends = cursor();
		List<String> held = new ArrayList<>();
		for (String id : offers.keySet())
		{
			Known k = known.get(id);
			if (k == null || k.first < 0 || !mirrored(ends, k.first))
			{
				held.add(id);
			}
		}
		held.sort(java.util.Comparator.comparingLong(id -> offers.get(id).time));
		putIdSet(store.state().v1(), IMPORTED, new java.util.LinkedHashSet<>(held.subList(Math.max(0, held.size() - MAX_IMPORTED), held.size())));
		JsonObject open = new JsonObject();
		offers.forEach((id, o) ->
		{
			if (o.isActive())
			{
				open.addProperty(id, o.time);
			}
		});
		store.state().v1().add(OPEN_THERE, open);
	}

	private static boolean flagged(TradeRecord t, String flag)
	{
		return t.getExtra() != null && t.getExtra().contains("\"" + flag + "\"");
	}

	/** Compact latest state of one journaled trade. */
	private static final class Known
	{
		String id;
		long position = -1;
		/** First trade line (the trade was in every file written after it). */
		long first = -1;
		int itemId;
		boolean buy;
		Integer slot;
		long total;
		long createdAt;
		Long modifiedAt;
		long filled;
		long spent;
		Long price;
		TradeState state;
		/** The v1 file has, or had, it as an open order; and as of when. */
		boolean openInFile;
		long inFileAt;
		/** Its end is a guess: its slot showed something else once. */
		boolean guessed;
		boolean excluded;
		boolean deleted;
		/** Another PC's record has its units ({@link TradeRecord#copyOf}): the order is that one. */
		boolean copy;
		String note;
		long updatedAt;
		/** When its first fill was known at the latest, 0: it has none; {@link SameOrder#filledFrom} of it, and its units. */
		long filledAt;
		long filledFrom;
		long firstQty;
		int nextSeq;

		SameOrder.Seen seen()
		{
			boolean exact = price != null && price > 0; // a trade without a listed price came from 1.x: a rounded average
			return SameOrder.Seen.builder().slot(slot == null ? -1 : slot).itemId(itemId).buy(buy).total(total).filled(filled)
				.spent(spent).spentMax(exact ? spent : spent + Math.max(0, filled - 1)).price(exact ? price : 0).build();
		}

		TradeRecord trade(String id)
		{
			return TradeRecord.builder().id(id).itemId(itemId).buy(buy).slot(slot).offerPrice(price).totalQty(total).filledQty(filled)
				.spent(spent).state(state).createdAt(createdAt).updatedAt(updatedAt).deleted(deleted).build();
		}
	}

	/**
	 * @param mirrored what was mirrored into this file (null: nothing, a file never linked); trades it held then and lacks
	 * now are deletions, held for the user ({@link #pendingDeletions})
	 */
	private ConversionReport reimport(Filepath file, Map<YearMonth, Long> mirrored, boolean linked, Seen seen)
		throws IOException
	{
		long started = System.currentTimeMillis();
		// else a file saved before the last one that was read, or the compressed one put back by hand
		boolean latest = linked && !(archived() && V1Archive.isCopied(gameRoot, store.accountHash(), file));
		ConversionReport report = new ConversionReport();
		report.file = file.getFileName();
		report.fileBytes = file.size();
		long mtime = file.getLastModifiedTime().toMillis();
		if (seen == null)
		{
			seen = Seen.of(file); // (before it is read: 1.x can save it again meanwhile)
		}

		Map<String, Known> known = new HashMap<>();
		Map<YearMonth, Long> held = mirrored == null ? Collections.emptyMap() : mirrored;
		store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				Known k = known.computeIfAbsent(t.getId(), x -> new Known());
				if (k.first < 0)
				{
					k.first = e.getPosition();
				}
				k.position = e.getPosition();
				k.itemId = t.getItemId();
				k.buy = t.isBuy();
				k.slot = t.getSlot();
				k.total = t.getTotalQty();
				k.createdAt = t.getCreatedAt();
				k.modifiedAt = t.getModifiedAt();
				k.filled = t.getFilledQty();
				k.spent = t.getSpent();
				k.price = t.getOfferPrice();
				k.state = t.getState();
				if (mirrored(held, e.getPosition()) || fromFile.contains(e.getPosition()))
				{
					k.openInFile = t.getState() == TradeState.ACTIVE || flagged(t, V1Mapping.STUCK);
					k.inFileAt = t.getUpdatedAt();
				}
				k.guessed = t.getState() == TradeState.CANCELLED && flagged(t, FillCoalescer.UNOBSERVED);
				k.excluded = t.isExcluded();
				k.deleted = t.isDeleted();
				k.copy = t.copyOf() != null;
				k.note = t.getNote();
				k.updatedAt = t.getUpdatedAt();
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				Known k = known.computeIfAbsent(f.getTradeId(), x -> new Known());
				k.nextSeq = Math.max(k.nextSeq, f.getSeq() + 1);
				if (k.filledAt == 0 || f.getAtMax() < k.filledAt)
				{
					k.filledAt = f.getAtMax();
					k.filledFrom = SameOrder.filledFrom(f);
					k.firstQty = f.getQty();
				}
			}
		});

		JsonObject openThere = linked && store.state().v1().has(OPEN_THERE) ? store.state().v1().getAsJsonObject(OPEN_THERE) : null;
		if (openThere != null)
		{
			known.forEach((id, k) ->
			{
				k.openInFile = openThere.has(id);
				k.inFileAt = k.openInFile ? openThere.get(id).getAsLong() : 0;
			});
		}

		// best snapshot per id, as the converter keeps it; explicit tombstones (deleted: true) noted apart. A snapshot
		// known to continue a trade under another id counts under that trade's id
		Map<String, String> aliases = orderIds();
		Set<String> fileIds = new HashSet<>();
		Map<String, String> named = new LinkedHashMap<>();
		Map<String, V1Offer> offers = new LinkedHashMap<>();
		Set<String> tombstones = new HashSet<>();
		Set<String> leftOut = LeftOutTrades.of(store.state(), gameRoot);
		Long[] stamp = {null};
		// newest snapshot time in each GE slot: an order 1.x dropped from a slot a newer order took ended there
		long[] slotNewest = new long[8];
		V1Reader.Summary summary;
		try (InputStream in = file.openInputStream())
		{
			V1Reader.Summary s = summary = V1Reader.read(in, (itemId, name, by, list) ->
			{
				report.items++;
				for (V1Offer o : list)
				{
					report.offersRead++;
					if (o.itemId == 0)
					{
						o.itemId = itemId;
					}
					String problem = V1Converter.problem(o);
					if (problem != null)
					{
						report.skip(problem);
						continue;
					}
					if (o.slot >= 0 && o.slot < 8 && o.time != null)
					{
						slotNewest[o.slot] = Math.max(slotNewest[o.slot], o.time);
					}
					String fileId = V1Mapping.tradeId(o, o.itemId);
					fileIds.add(fileId);
					if (leftOut.contains(fileId))
					{
						continue;
					}
					String id = aliases.getOrDefault(fileId, fileId);
					if (!known.containsKey(id))
					{
						String made = V1Mapping.madeId(o, o.itemId);
						made = aliases.getOrDefault(made, made);
						if (known.containsKey(made))
						{
							id = made; // read here before 1.x gave it an id
							named.put(fileId, id);
						}
					}
					if (Boolean.TRUE.equals(o.deleted))
					{
						tombstones.add(id);
						continue;
					}
					V1Offer prev = offers.get(id);
					if (prev == null || o.filled > prev.filled || (o.filled == prev.filled && o.time > prev.time))
					{
						offers.put(id, o);
					}
				}
			});
			report.fileVersion = s.version;
			report.newestRecipe = s.newestRecipe;
			stamp[0] = s.lastModifiedAt;
			String of = linked ? "" : file.getFileName();
			if ((latest || !linked) && V1LastOffers.isNewest(store.state().v1(), of, Math.max(newest(slotNewest), V1LastOffers.newest(s.lastOffers)),
				lastLook()))
			{
				V1LastOffers.keep(store.state().v1(), of, s.lastOffers, fileIds::contains);
			}
		}
		store.state().v1().addProperty(LAST_LOOK, Math.max(lastLook(), newest(slotNewest)));
		if (linked)
		{
			named.forEach((id, trade) -> alias(store.state().v1(), id, trade));
		}
		aliases.putAll(named);
		JsonObject marks = linked ? null : V1Marks.of(offers.values()); // (as the file has them: a start can be taken from one below)
		Map<YearMonth, Long> base = linked ? baseFor(stamp[0]) : null;
		Set<String> gone = new HashSet<>();
		V1Archive.Fuller fuller = !linked || archived() ? null : V1Archive.fuller(gameRoot, store.accountHash(), file, id ->
		{
			Known k = known.get(id);
			return k != null && k.deleted;
		});
		if (fuller != null && base == null)
		{
			// the client that saved it never loaded the file that was put back: nothing it lacks was deleted
			V1Archive.standInAgain(gameRoot, store.accountHash(), fuller);
			mirrored = null;
			fromFile.clear();
			store.state().v1().addProperty(SHRANK_AT, store.options().now());
		}
		else if (fuller != null)
		{
			// it did load it: those were removed in 1.x
			fuller.getMissing().forEach(id -> gone.add(aliases.getOrDefault(id, id)));
		}
		Set<String> news = new HashSet<>();
		// (also in a file that isn't linked: a 1.x client still open under the name a claimed file had saves the order it had open there)
		known.forEach((id, k) -> k.id = id);
		Slots slots = new Slots(offers.values(), known.values());
		forgetForeignStarts(offers, known, slots);
		for (Map.Entry<String, V1Offer> en : offers.entrySet())
		{
			Known k = known.get(en.getKey());
			if (k == null || k.state == null || en.getValue().filled > k.filled || en.getValue().time > k.updatedAt)
			{
				news.add(en.getKey());
			}
		}
		continueOrders(offers, known, slots, summary, report, news);

		Map<String, String> duplicates = V1Converter.duplicatesOf(offers, id -> !known.containsKey(id) || known.get(id).state == null);
		Set<String> stuck = V1Converter.stuck(offers);
		List<LedgerRecord> out = new ArrayList<>();
		Set<String> editable = new HashSet<>();
		Map<String, V1Offer> changed = new LinkedHashMap<>();
		for (Map.Entry<String, V1Offer> en : offers.entrySet())
		{
			String id = en.getKey();
			V1Offer o = en.getValue();
			Known k = known.get(id);
			if (k == null || k.state == null)
			{
				// an order 1.x recorded while it ran: judged as an upgrade does (a repeated one, one that ended unseen)
				out.add(V1Mapping.trade(o, id, o.itemId, stuck.contains(id), duplicates.get(id)));
				FillRecord f = V1Mapping.fill(o, id, o.itemId, k == null ? 0 : k.nextSeq);
				if (f != null)
				{
					out.add(f);
				}
				report.newTrades++;
				continue;
			}
			if (k.deleted)
			{
				continue; // deleted in 2.0: an older copy in the file doesn't bring it back
			}
			boolean more = o.filled > k.filled;
			// an edit counts when the file's is the newer one: by edit time when both have one, else unless this copy
			// is older than what 2.0 last wrote of the trade (a stale copy brings old values back)
			boolean staleTrade = base != null && mirrored != null && !mirrored(base, k.position) && mirrored(mirrored, k.position);
			boolean newer = o.modifiedAt != null && k.modifiedAt != null ? o.modifiedAt > k.modifiedAt : !staleTrade;
			boolean noteEdited = newer && o.note != null && !o.note.equals(k.note);
			boolean exclusionEdited = newer && o.excluded != null && o.excluded != k.excluded;
			if (noteEdited || exclusionEdited)
			{
				editable.add(id);
			}
			boolean closed = otherState(k, o);
			if (more || noteEdited || exclusionEdited || closed)
			{
				changed.put(id, o);
			}
		}
		// deletions: trades the file held when 2.0 last mirrored it (journal line already mirrored), now gone, or
		// tombstoned by 1.x. Never applied here: an empty, older or restored file looks exactly like this (review M2),
		// so they wait for the user's decision, persisted until then (review M3)
		if (linked)
		{
			JsonObject v1 = store.state().v1();
			Set<String> pending = idSet(v1, PENDING_DELETIONS);
			Set<String> remirror = idSet(v1, REMIRROR);
			List<String> superseded = new ArrayList<>();
			Set<String> dropped = new HashSet<>();
			Set<String> imported = idSet(v1, IMPORTED);
			for (String id : offers.keySet())
			{
				// known from elsewhere (recorded in 2.0, or sent by another PC), and new in this file all the same
				Known k = known.get(id);
				if (k != null && k.state != null && !imported.contains(id) && !fromFile.contains(k.position)
					&& !(mirrored != null && mirrored(mirrored, k.position)))
				{
					news.add(id);
				}
			}
			Timeline<Map.Entry<String, V1Offer>> sameItem = new Timeline<>(offers.entrySet(), e -> itemKey(e.getValue()), e -> e.getValue().time);
			for (Map.Entry<String, Known> en : known.entrySet())
			{
				Known k = en.getValue();
				String id = en.getKey();
				if (k.state == null || k.deleted || offers.containsKey(id) || fileIds.contains(id) && !tombstones.contains(id))
				{
					pending.remove(id); // back in the file, or already deleted: nothing to decide any more
					continue;
				}
				// in the file before this save: written there by 2.0, or imported from an earlier save
				boolean loadedWithIt = base != null && (mirrored(base, k.first) || imported.contains(id));
				boolean wasInFile = (mirrored != null && mirrored(mirrored, k.position)) || fromFile.contains(k.position)
					|| imported.contains(id);
				if (tombstones.contains(id))
				{
					pending.add(id);
				}
				else if ((wasInFile || loadedWithIt) && droppedBy1x(k, sameItem, news))
				{
					// nobody removed it: 1.x did, when the next order of the item came (whichever copy saved this file)
					superseded.add(id);
					dropped.add(id);
				}
				else if (base != null)
				{
					// the copy that saved this file was loaded from a known 2.0 write: what that write held and the
					// file lacks was removed in 1.x; what 2.0 wrote after it is only missing from an older copy
					if (loadedWithIt)
					{
						pending.add(id);
						if (endedInFile(k, slotNewest))
						{
							superseded.add(id);
						}
					}
					else if (wasInFile)
					{
						if (remirror.add(id))
						{
							report.writtenBack++;
						}
					}
				}
				else if (mirrored != null && (mirrored(mirrored, k.position) || imported.contains(id)))
				{
					pending.add(id);
					if (endedInFile(k, slotNewest))
					{
						superseded.add(id);
					}
				}
			}
			if (!superseded.isEmpty())
			{
				// 1.x drops an open order's snapshot when a newer order takes its slot (HistoryManager
				// .deletePreviousOffersForTrade): the order ended, its fills happened. Closed as cancelled, like the
				// converter's stuck orders, and written back; never a deletion
				for (TradeRecord t : latestTrades(new HashSet<>(superseded)).values())
				{
					if (dropped.contains(t.getId()))
					{
						pending.remove(t.getId());
						remirror.add(t.getId());
					}
					if (t.getState() != TradeState.ACTIVE)
					{
						continue; // 2.0 saw how it ended
					}
					JsonObject extra = t.getExtra() == null ? new JsonObject()
						: new com.google.gson.JsonParser().parse(t.getExtra()).getAsJsonObject();
					extra.addProperty(V1Mapping.STUCK, 1);
					out.add(t.toBuilder().state(TradeState.CANCELLED).extra(extra.toString()).build());
					report.stateChanges++;
				}
				rememberKept(v1, dropped);
				log.info("{}: {} orders open there were replaced in their GE slot by 1.x; they ended", report.file,
					superseded.size());
			}
			gone.removeIf(offers::containsKey);
			pending.addAll(gone);
			Set<String> kept = idSet(v1, KEPT);
			kept.removeIf(id -> offers.containsKey(id) || !known.containsKey(id));
			putIdSet(v1, KEPT, kept);
			pending.removeAll(kept);
			pending.removeIf(id -> !known.containsKey(id));
			remirror.removeAll(pending);
			report.deletionsHeld = pending.size();
			putIdSet(v1, PENDING_DELETIONS, pending);
			putIdSet(v1, REMIRROR, remirror);
			saveAliases(v1, fileIds);
			if (!pending.isEmpty())
			{
				log.warn("{} no longer holds {} of {} trades; held for the user to apply or keep", report.file,
					pending.size(), known.size());
			}
		}

		Map<String, TradeRecord> full = new HashMap<>();
		if (!changed.isEmpty())
		{
			Set<String> want = new HashSet<>(changed.keySet());
			store.loadAll(e ->
			{
				if (e.getRecord() instanceof TradeRecord && want.contains(((TradeRecord) e.getRecord()).getId()))
				{
					full.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
				}
			});
		}
		for (Map.Entry<String, V1Offer> en : changed.entrySet())
		{
			String id = en.getKey();
			V1Offer o = en.getValue();
			Known k = known.get(id);
			TradeRecord prev = full.get(id);
			long oTime = o.time == null ? prev.getUpdatedAt() : o.time;
			TradeRecord.TradeRecordBuilder b = prev.toBuilder().updatedAt(Math.max(prev.getUpdatedAt(), oTime));
			boolean edited = false;
			if (editable.contains(id) && o.note != null && !o.note.equals(k.note))
			{
				b.note(o.note);
				edited = true;
			}
			if (editable.contains(id) && o.excluded != null && o.excluded != k.excluded)
			{
				b.excluded(o.excluded);
				edited = true;
			}
			if (edited)
			{
				b.modifiedAt(o.modifiedAt != null ? o.modifiedAt : mtime);
				report.userEdits++;
			}
			if (otherState(k, o))
			{
				b.state(V1Mapping.state(o.state));
				if (k.guessed)
				{
					b.extra(without(prev.getExtra(), FillCoalescer.UNOBSERVED));
				}
				report.stateChanges++;
			}
			if (o.filled > k.filled)
			{
				long dq = o.filled - k.filled;
				boolean exact = o.exactPrice != null;
				long ds = o.spent() - k.spent;
				// (below zero is the average rounded down: no more than what is known. An estimate on top made the total higher than what
				// the GE says, and 2.0 took the order for another one)
				if (!exact && ds > (o.price + 1) * dq)
				{
					// a floored average can't be differenced reliably: the delta at the average is the best estimate
					ds = o.price * dq;
				}
				ds = Math.max(0, ds);
				JsonObject extra = new JsonObject();
				if (!exact && dq > 1)
				{
					extra.addProperty(V1Mapping.EST, 1);
					report.estimates++;
				}
				out.add(FillRecord.builder().tradeId(id).seq(k.nextSeq).account(prev.getAccount())
					.itemId(prev.getItemId()).buy(prev.isBuy()).qty(dq).spent(ds)
					.atMin(Math.min(k.updatedAt, oTime)).atMax(oTime).quality(Quality.LEGACY)
					.extra(extra.size() == 0 ? null : extra.toString()).build());
				b.filledQty(o.filled).spent(k.spent + ds).totalQty(Math.max(prev.getTotalQty(), o.filled));
				report.filledMore++;
			}
			out.add(b.build());
		}
		// what this appends came from the file: when nothing else waited to be mirrored, the cursor moves past it, so a
		// writer that takes over before the next flush doesn't write it back (1.x would reload the file for nothing)
		Map<YearMonth, Long> cursorBefore = linked && !out.isEmpty() ? cursor() : null;
		Map<YearMonth, Long> endsBefore = new HashMap<>();
		if (cursorBefore != null)
		{
			for (YearMonth m : store.months())
			{
				endsBefore.put(m, store.monthEnd(m));
			}
		}
		for (int i = 0; i < out.size(); i += BATCH)
		{
			for (JournalEntry e : store.append(out.subList(i, Math.min(out.size(), i + BATCH))))
			{
				if (linked)
				{
					fromFile.add(e.getPosition()); // already in the linked file
				}
			}
		}
		if (cursorBefore != null)
		{
			boolean moved = false;
			for (YearMonth m : store.months())
			{
				long before = endsBefore.getOrDefault(m, 0L);
				if (cursorBefore.getOrDefault(m, 0L) >= before && store.monthEnd(m) > before)
				{
					cursorBefore.put(m, store.monthEnd(m));
					moved = true;
				}
			}
			if (moved)
			{
				saveCursor(cursorBefore);
			}
		}
		for (LedgerRecord r : out)
		{
			if (r instanceof TradeRecord)
			{
				report.tradesWritten++;
			}
			else if (r instanceof FillRecord)
			{
				report.fillsWritten++;
			}
		}
		if (linked)
		{
			rememberHeld(offers, known);
		}
		if (linked)
		{
			JsonObject v1 = store.state().v1();
			recordFile(v1, seen);
			v1.addProperty("importedAt", store.options().now());
			store.state().section("migration").add("lastReimport", report.toJson());
		}
		else
		{
			JsonObject imports = store.state().section(AccountState.IMPORTS);
			JsonObject one = report.toJson();
			one.addProperty("size", seen.size);
			one.addProperty("mtime", seen.mtime);
			one.addProperty("sha256", seen.sha256);
			one.addProperty("at", store.options().now());
			one.add(MARKS, marks);
			imports.add(file.getFileName(), one);
		}
		store.saveState();
		report.millis = System.currentTimeMillis() - started;
		log.info("imported 1.x changes from {}: {}", report.file, report);
		return report;
	}

	/**
	 * The Plugin Hub release gives every snapshot of an order a fresh uuid and drops the earlier one from the file, so
	 * a growing order comes back under a new id at each save. And an order placed in 2.0 (or on mobile) can go on in a 1.x
	 * client, which gives it an id of its own. A snapshot with an unknown id that can be the order 2.0 has open in its slot
	 * ({@link SameOrder}, {@link #startedLater}), and that the file doesn't hold, continues that order: its fills go to it, not
	 * to a new trade (counted twice otherwise), and the old id isn't a deletion. The new id is remembered ({@link #ALIASES})
	 * for the next saves.
	 * <p>
	 * So does one under the id of an order that had ended when another was placed after it in the slot: a slot holds one order,
	 * and a client that found the same offer there again took it for the first.
	 */
	private void continueOrders(Map<String, V1Offer> offers, Map<String, Known> known, Slots slots, V1Reader.Summary file, ConversionReport report,
		Set<String> news) throws IOException
	{
		// a slot holds one order at a time: one that another was recorded in its slot after isn't there any more
		Known[] newest = new Known[8];
		for (Known k : known.values())
		{
			if (k.state != null && !k.deleted && k.slot != null && k.slot >= 0 && k.slot < 8
				&& (newest[k.slot] == null || k.createdAt > newest[k.slot].createdAt))
			{
				newest[k.slot] = k;
			}
		}
		List<String> open = new ArrayList<>();
		for (Map.Entry<String, Known> e : known.entrySet())
		{
			Known k = e.getValue();
			if (k.state == TradeState.ACTIVE && !k.deleted && k.slot != null && k.slot >= 0 && k.slot < 8
				&& !offers.containsKey(e.getKey()) && newest[k.slot].createdAt <= Math.max(k.createdAt, k.updatedAt))
			{
				open.add(e.getKey());
			}
		}
		Map<String, String> found = new LinkedHashMap<>();
		Set<String> taken = new HashSet<>();
		List<TradeRecord> starts = unfilled.get();
		for (Map.Entry<String, V1Offer> en : offers.entrySet())
		{
			Known self = known.get(en.getKey());
			V1Offer o = en.getValue();
			boolean recorded = self != null && self.state != null;
			if (o.slot < 0 || o.slot > 7 || o.isGeHistoryImport()
				|| recorded && (self.state == TradeState.ACTIVE || o.filled <= self.filled || o.time == null || o.time <= self.updatedAt))
			{
				continue;
			}
			String best = recorded ? null : seenStarting(o, starts, known, slots);
			if (best != null)
			{
				if (taken.add(best))
				{
					found.put(en.getKey(), best);
				}
				continue;
			}
			for (String id : open)
			{
				Known k = known.get(id);
				if (taken.contains(id) || !recorded && (isLaterThan(k, o, slots) || !endsOnce(o, k)) || recorded && k.createdAt <= self.createdAt
					|| !SameOrder.fits(k.seen(), seen(o)))
				{
					continue;
				}
				Known b = best == null ? null : known.get(best);
				boolean same = k.createdAt == o.createdAt();
				if (b == null || (same && b.createdAt != o.createdAt())
					|| (same == (b.createdAt == o.createdAt()) && k.filled > b.filled))
				{
					best = id;
				}
			}
			if (best == null && !recorded)
			{
				best = endedBefore(en.getKey(), o, offers, slots);
			}
			if (best == null && !recorded)
			{
				best = wentOn(o, offers, slots, file);
			}
			if (best != null)
			{
				taken.add(best);
				found.put(en.getKey(), best);
			}
		}
		JsonObject v1 = store.state().v1();
		for (Map.Entry<String, String> f : found.entrySet())
		{
			V1Offer o = offers.remove(f.getKey());
			V1Offer other = offers.get(f.getValue());
			if (other == null || o.filled > other.filled || o.filled == other.filled && o.time > other.time)
			{
				offers.put(f.getValue(), o); // an end shown twice is there twice
			}
			if (news.remove(f.getKey()))
			{
				news.add(f.getValue());
			}
			alias(v1, f.getKey(), f.getValue());
			report.continued++;
			log.info("{}: snapshot {} continues trade {} (a new id for the same order)", report.file, f.getKey(), f.getValue());
		}
	}

	/**
	 * 2.0 saw the order start, and nothing of it filled in front of it: only its tracker knows of it, and under which id. It is
	 * recorded under that one, so the tracker finds it. Null: the slot's offer isn't one of those, or another came since.
	 */
	private static String seenStarting(V1Offer o, List<TradeRecord> starts, Map<String, Known> known, Slots slots)
	{
		for (TradeRecord s : starts)
		{
			Known self = known.get(s.getId());
			if (s.getSlot() == null || s.getSlot() != o.slot || o.time < s.getCreatedAt() || self != null && self.state != null
				|| !SameOrder.fits(SameOrder.of(s), seen(o)))
			{
				continue;
			}
			if (slots.started.between(o.slot, s.getCreatedAt() + 1, o.time).isEmpty()
				&& slots.offers.between(o.slot, s.getCreatedAt() + 1, o.time).isEmpty())
			{
				o.tradeStartedAt = s.getCreatedAt();
				return s.getId();
			}
		}
		return null;
	}

	/**
	 * 2.0 knows the end of the order already, and the 1.x client was shown it too: an offer stays in its slot until it is
	 * collected, and 1.x records whatever a login shows that isn't the last thing it saw there. So the last order of the slot is
	 * asked whether it is this one ({@link SameOrder#underItsId}, as for a login in 2.0). Null: another order.
	 */
	private String endedBefore(String fileId, V1Offer o, Map<String, V1Offer> offers, Slots slots) throws IOException
	{
		Known l = slots.lastEnded(o.slot, o.time);
		if (l == null || isLaterThan(l, o, slots) || l.updatedAt > o.time && !o.isActive() && !unitsAt(l, o.time).fit(o.filled))
		{
			return null;
		}
		if (l.guessed && o.time > l.updatedAt)
		{
			return null; // the slot was found without it at that time: what is there later is another order, however alike
		}
		String last = l.id;
		V1Offer own = offers.get(last);
		if (own != null && own.isComplete())
		{
			return null; // 1.x has its end under its own id, and wouldn't record that twice
		}
		for (V1Offer f : slots.offers.between(o.slot, l.updatedAt + 1, o.time))
		{
			if (f != own)
			{
				return null; // another order was there in between
			}
		}
		SameOrder.Is is = SameOrder.underItsId(l.trade(last), l.guessed, V1Mapping.trade(o, fileId, o.itemId, false, null), o.time,
			o.time > l.updatedAt, !o.beforeLogin);
		return is == SameOrder.Is.ANOTHER ? null : last;
	}

	/**
	 * The file is read after 2.0 went on with the order (it was locked, or it has another name and waited for a login): what it has is an
	 * earlier sight. Of the order 2.0 had in the slot at that time; or, when 1.x saw nothing in the slot after it, of the first one 2.0
	 * saw there since ({@link V1OpenOrders#goesOn}), unless somebody saw something else in the slot in between. Null: another order.
	 */
	private String wentOn(V1Offer o, Map<String, V1Offer> offers, Slots slots, V1Reader.Summary file) throws IOException
	{
		List<Known> started = slots.started.of(o.slot);
		int next = slots.started.firstAt(started, o.time + 1);
		Known there = next == 0 ? null : started.get(next - 1);
		if (there != null && there.updatedAt > o.time && !offers.containsKey(there.id) && !isLaterThan(there, o, slots) && SameOrder.fits(seen(o), there.seen()) && endsOnce(o, there)
			&& (o.isActive() ? unitsAt(there, o.time).then <= o.filled : unitsAt(there, o.time).fit(o.filled)))
		{
			return there.id;
		}
		Known since = next == started.size() ? null : started.get(next);
		return since != null && since.filledAt > 0 && o.isActive() && !offers.containsKey(since.id) && slots.offers.next(o.slot, o.time) == null
			&& V1OpenOrders.goesOn(seen(o), since.seen(), since.createdAt, since.filledFrom, since.firstQty) && file.stillThere(o)
			&& !(placedAt.applyAsLong(o.slot) > o.time && placedAt.applyAsLong(o.slot) < since.createdAt) ? since.id : null;
	}

	/** {@code o} was placed after 2.0's order had fills ({@link #startedLater}), and that isn't the next one by now ({@link #wentPast}). */
	private boolean isLaterThan(Known k, V1Offer o, Slots slots) throws IOException
	{
		return startedLater(o, k) && !(o.time >= k.createdAt && wentPast(k, o, slots));
	}

	/**
	 * The file has an end of 2.0's order from before {@code o}, and that went on: 2.0 didn't see it end, and what it has of it since is
	 * the next one like it. It goes on with more units than the end had, or it is open later; or 2.0 looked next when the next one had
	 * fewer or more than that.
	 */
	private boolean wentPast(Known there, V1Offer o, Slots slots) throws IOException
	{
		for (V1Offer f : slots.offers.between(o.slot, there.createdAt, o.time))
		{
			if (f.isActive())
			{
				continue;
			}
			if (SameOrder.fits(seen(f), there.seen()) && !endsOnce(f, there))
			{
				return true;
			}
			if (there.updatedAt > f.time && (SameOrder.fits(seen(f), there.seen()) || SameOrder.fits(there.seen(), seen(f))))
			{
				Units u = unitsAt(there, f.time);
				if (u.then <= f.filled && !u.fit(f.filled))
				{
					return true;
				}
			}
		}
		return false;
	}

	/** 2.0's order can be the file's as far as that ended, see {@link SameOrder#endsOnce}. */
	private static boolean endsOnce(V1Offer o, Known k)
	{
		return SameOrder.endsOnce(seen(o), !o.isActive(), o.time, k.seen(), k.state == TradeState.ACTIVE, k.updatedAt);
	}

	/** The units 2.0 knew of an order at some time, and with the first ones it saw after that. */
	private static final class Units
	{
		long then;
		/** 0: it saw none. */
		long next;

		/** An order that had ended with so many units: 2.0 can have known fewer then, and all of them when it looked next. */
		boolean fit(long ended)
		{
			return then <= ended && (next == 0 || next == ended);
		}
	}

	private Units unitsAt(Known k, long at) throws IOException
	{
		Map<String, FillRecord> fills = new HashMap<>();
		store.loadItem(k.itemId, e ->
		{
			if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getTradeId().equals(k.id))
			{
				fills.put(((FillRecord) e.getRecord()).ref(), (FillRecord) e.getRecord());
			}
		});
		Units u = new Units();
		List<FillRecord> inOrder = new ArrayList<>(fills.values());
		inOrder.sort(java.util.Comparator.comparingInt(FillRecord::getSeq));
		for (FillRecord f : inOrder)
		{
			if (f.getAtMax() <= at)
			{
				u.then += f.getQty();
			}
			else if (u.next == 0)
			{
				u.next = u.then + f.getQty();
			}
		}
		return u;
	}

	/**
	 * 1.x gives an offer that a login shows in a slot the start of the offer it last saw there, whichever order that was. Another
	 * order seen in the slot since that start, in the file or by 2.0 (the user can have removed it from the file), shows it: such a
	 * start says nothing about this order.
	 */
	private static void forgetForeignStarts(Map<String, V1Offer> offers, Map<String, Known> known, Slots slots)
	{
		List<V1Offer> foreign = new ArrayList<>();
		for (Map.Entry<String, V1Offer> en : offers.entrySet())
		{
			V1Offer o = en.getValue();
			Known self = known.get(en.getKey());
			if (self != null && self.state != null && o.filled <= self.filled)
			{
				continue; // recorded with its start: nobody asks
			}
			if (o.tradeStartedAt != null && o.tradeStartedAt < o.time && (!slots.offers.between(o.slot, o.tradeStartedAt, o.time).isEmpty()
				|| slots.seen.between(o.slot, o.tradeStartedAt, o.time).stream().anyMatch(k -> !SameOrder.fits(k.seen(), seen(o)))))
			{
				foreign.add(o);
			}
		}
		foreign.forEach(o -> o.tradeStartedAt = null);
	}

	/** What the file and 2.0 have of each GE slot, by time. */
	private static final class Slots
	{
		/** The file's offers, by their snapshot's time. */
		final Timeline<V1Offer> offers;
		/** The recorded orders, by when they were last seen, and by when they started. */
		final Timeline<Known> seen;
		final Timeline<Known> started;
		/** For each of {@link #started} that ended: the one last seen of those up to it. */
		private final Timeline<Known> ended;
		private final Map<Integer, Known[]> lastOfThem = new HashMap<>();

		Slots(java.util.Collection<V1Offer> offers, java.util.Collection<Known> known)
		{
			this.offers = new Timeline<>(offers, o -> o.slot, o -> o.time);
			List<Known> there = new ArrayList<>();
			List<Known> over = new ArrayList<>();
			for (Known k : known)
			{
				if (k.state != null && k.slot != null && !k.copy)
				{
					there.add(k);
					if (k.state != TradeState.ACTIVE)
					{
						over.add(k);
					}
				}
			}
			seen = new Timeline<>(there, k -> k.slot, k -> k.updatedAt);
			started = new Timeline<>(there, k -> k.slot, k -> k.createdAt);
			ended = new Timeline<>(over, k -> k.slot, k -> k.createdAt);
		}

		/** Of the orders of a slot that ended and had started by {@code at}, the one last seen; or null. */
		Known lastEnded(int slot, long at)
		{
			List<Known> l = ended.of(slot);
			Known[] last = lastOfThem.computeIfAbsent(slot, x ->
			{
				Known[] out = new Known[l.size()];
				for (int i = 0; i < out.length; i++)
				{
					Known k = l.get(i);
					Known b = i == 0 ? null : out[i - 1];
					// (by start: of two last seen at once, the later one. An end nobody saw is dated when the slot was found without the
					// order: one that started later was there by then)
					out[i] = b == null || b.guessed || k.updatedAt >= b.updatedAt ? k : b;
				}
				return out;
			});
			int n = ended.firstAt(l, at + 1);
			return n == 0 ? null : last[n - 1];
		}
	}

	/**
	 * The 1.x client saw the order with nothing filled after 2.0 knew of fills of the other: two orders, however alike. It sets
	 * {@code tradeStartedAt} when it first sees an offer with nothing filled in a slot it knows no offer of (placed in front of it, or
	 * waiting there at its login), and carries it over the order's snapshots.
	 */
	private static boolean startedLater(V1Offer o, Known k)
	{
		return k.filledAt > 0 && SameOrder.placedAfter(o.tradeStartedAt, k.filledAt) || (o.time != null && o.time < k.createdAt);
	}

	static SameOrder.Seen seen(V1Offer o)
	{
		return SameOrder.Seen.builder().slot(o.slot).itemId(o.itemId).buy(o.buy).total(Math.max(o.total, o.filled)).filled(o.filled)
			.spent(o.spent()).spentMax(o.spentIsEstimate() ? o.spent() + o.filled - 1 : o.spent()).build();
	}

	/** An open order whose GE slot holds a snapshot newer than its last update in the file: it ended. */
	private static boolean endedInFile(Known k, long[] slotNewest)
	{
		return k.state == TradeState.ACTIVE && k.slot != null && k.slot >= 0 && k.slot < 8 && slotNewest[k.slot] > k.updatedAt;
	}

	/**
	 * 1.x took the order out of the file itself. When an offer of the same item, slot and side comes, it goes back over the item's
	 * offers and removes those that were unfinished, up to the last finished one ({@code HistoryManager
	 * .deletePreviousOffersForTrade}). So one that was open in the file is gone with the next such offer, and only with that: when
	 * the next one was there already, somebody removed it.
	 */
	private static boolean droppedBy1x(Known k, Timeline<Map.Entry<String, V1Offer>> offers, Set<String> news)
	{
		if (k.state != TradeState.ACTIVE && !k.openInFile || k.slot == null)
		{
			return false;
		}
		long since = k.openInFile ? k.inFileAt : k.updatedAt;
		Map.Entry<String, V1Offer> next = offers.next(itemKey(k.slot, k.itemId, k.buy), since);
		return next != null && news.contains(next.getKey());
	}

	private static long itemKey(V1Offer o)
	{
		return itemKey(o.slot, o.itemId, o.buy);
	}

	/** An item's offers of one side in one slot. */
	private static long itemKey(int slot, int itemId, boolean buy)
	{
		return ((long) itemId << 8 | slot & 0x7f) << 1 | (buy ? 1 : 0);
	}

	/** The file knows better how it stands: an order open here ended there, or one whose end was a guess shows again. */
	private static boolean otherState(Known k, V1Offer o)
	{
		TradeState there = V1Mapping.state(o.state);
		return k.state != there && (k.state == TradeState.ACTIVE || k.guessed && o.time > k.updatedAt);
	}

	private static String without(String extra, String flag)
	{
		JsonObject o = new com.google.gson.JsonParser().parse(extra).getAsJsonObject();
		o.remove(flag);
		return o.size() == 0 ? null : o.toString();
	}

	private void alias(JsonObject v1, String snapshot, String trade)
	{
		JsonObject a = v1.has(ALIASES) && v1.get(ALIASES).isJsonObject() ? v1.getAsJsonObject(ALIASES) : new JsonObject();
		com.google.gson.JsonArray to = new com.google.gson.JsonArray();
		to.add(trade);
		to.add(store.options().now());
		a.add(snapshot, to);
		v1.add(ALIASES, a);
	}

	/** Aliases of snapshots still in the file stay; the others are forgotten after {@link #ALIAS_TTL_MS}. */
	private void saveAliases(JsonObject v1, Set<String> fileIds) throws IOException
	{
		if (!v1.has(ALIASES) || !v1.get(ALIASES).isJsonObject())
		{
			return;
		}
		if (V1Archive.hasCopies(gameRoot, store.accountHash()))
		{
			return; // a copy has snapshots this file doesn't, and is what a rebuild reads
		}
		long now = store.options().now();
		JsonObject a = v1.getAsJsonObject(ALIASES);
		for (String id : new ArrayList<>(a.keySet()))
		{
			com.google.gson.JsonArray e = a.getAsJsonArray(id);
			if (fileIds.contains(id))
			{
				e.set(1, new com.google.gson.JsonPrimitive(now));
			}
			else if (now - e.get(1).getAsLong() > ALIAS_TTL_MS)
			{
				a.remove(id);
			}
		}
		if (a.size() == 0)
		{
			v1.remove(ALIASES);
		}
	}

	private void recordFile(JsonObject v1, Seen seen)
	{
		v1.addProperty("size", seen.size);
		v1.addProperty("mtime", seen.mtime);
		v1.addProperty("sha256", seen.sha256);
		v1.remove(UNREAD);
		v1.addProperty("syncedAt", store.options().now());
	}
}
