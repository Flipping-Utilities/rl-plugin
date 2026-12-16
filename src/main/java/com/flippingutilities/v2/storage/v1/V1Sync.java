package com.flippingutilities.v2.storage.v1;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.sync.TradeMapper;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.StorageHealth;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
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
 * Keeps an account's v1 file and its journal in step until the account confirms its migration (PLAN decision 9).
 * <ul>
 * <li><b>Dual-write</b> ({@link #flush}): trades whose journal lines come after {@code v1.mirroredPos} are written
 * into {@code <rsn>.json} in the 1.x format, through the same {@link TradePersister#writeToFile} 1.x uses (same
 * rewrite cost; call it off the client thread, debounced, like 1.x saves). The mirror point is persisted, so a crash
 * loses nothing: the next flush picks the same lines up again. Nothing new means no write, so the file stays
 * byte-identical. The file is never written when it can't be read completely, and never recreated once deleted.</li>
 * <li><b>Re-import</b> ({@link #checkForExternalChanges}, also run first by every flush): when the file's
 * size/mtime/SHA-256 moved since 2.0 last read or wrote it, 1.x ran on it (a rollback). Its new orders, extra fills,
 * cancels, notes/exclusions and deletions are journaled, so 2.0 → 1.x → 2.0 loses nothing. Fields an older 1.x
 * doesn't know (note, excluded, exact average) are never cleared by their absence; trades deleted in 2.0 stay deleted;
 * a re-import that would delete more than max(10, 5%) of the trades is held (reported, not applied).</li>
 * <li><b>Confirmation</b> ({@link #confirm}) ends both for good.</li>
 * </ul>
 * State lives in the {@code v1} and {@code migration} sections of account.json. Lease holder only.
 */
@Slf4j
public final class V1Sync
{
	static final double MAX_DELETION_SHARE = 0.05;
	static final int MIN_DELETIONS_HELD = 10;
	private static final int BATCH = 2000;

	private final AccountStore store;
	private final Filepath gameRoot;
	private final Gson gson;
	/** Positions appended by the last re-import: they came from the file, so they aren't written back to it. */
	private final Set<Long> fromFile = new HashSet<>();
	/** Copies what only the running 1.x holds (slot timers, session time, sync marks) into the file being written. */
	private java.util.function.Consumer<AccountData> overlay;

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

	/**
	 * While 2.0 writes the file, 1.x doesn't: what 1.x alone keeps up to date (slot timers, session time, its
	 * osrs.cloud sync marks) is copied in before each write so it isn't frozen at the upgrade.
	 */
	public void setOverlay(java.util.function.Consumer<AccountData> overlay)
	{
		this.overlay = overlay;
	}

	/** Points the link at a renamed file ({@code <rsn>.json}, the same content under the account's new name). */
	public void relink(String newFileName) throws IOException
	{
		JsonObject v1 = store.state().v1();
		v1.addProperty("file", newFileName);
		store.saveState();
	}

	/** True while a v1 file is linked and the migration isn't confirmed. */
	public boolean isActive()
	{
		JsonObject v1 = store.state().v1();
		return v1 != null && v1.has("file") && !store.state().isMigrationConfirmed();
	}

	/** The linked v1 file name ({@code <rsn>.json}), or null. */
	public String fileName()
	{
		JsonObject v1 = store.state().v1();
		return v1 == null || !v1.has("file") ? null : v1.get("file").getAsString();
	}

	/** Ends dual-write and re-import for this account (the user confirmed the migration). */
	public void confirm() throws IOException
	{
		JsonObject m = store.state().section("migration");
		m.addProperty("state", AccountState.MIGRATION_CONFIRMED);
		m.addProperty("confirmedAt", store.options().now());
		store.saveState();
	}

	private long mirroredPos()
	{
		JsonObject v1 = store.state().v1();
		return v1.has("mirroredPos") ? v1.get("mirroredPos").getAsLong() : 0;
	}

	// ------------------------------------------------------------------ dual-write

	/**
	 * Re-imports 1.x changes if any, then writes the trades changed in 2.0 since the last flush into the v1 file.
	 *
	 * @return true if the file was written
	 */
	public boolean flush() throws IOException
	{
		if (!isActive())
		{
			return false;
		}
		checkForExternalChanges();
		long from = mirroredPos();
		Map<String, TradeRecord> changed = new LinkedHashMap<>();
		long[] end = {from};
		List<YearMonth> months = store.months();
		if (!months.isEmpty())
		{
			YearMonth first = JournalLines.monthOf(from);
			YearMonth last = months.get(months.size() - 1);
			store.loadMonths(first.isAfter(last) ? last : first, last, e ->
			{
				if (e.getPosition() < from)
				{
					return;
				}
				end[0] = Math.max(end[0], e.getPosition() + 1);
				if (e.getRecord() instanceof TradeRecord && !fromFile.contains(e.getPosition()))
				{
					TradeRecord t = (TradeRecord) e.getRecord();
					changed.remove(t.getId());
					changed.put(t.getId(), t);
				}
			});
		}
		JsonObject v1 = store.state().v1();
		if (changed.isEmpty())
		{
			if (end[0] != from)
			{
				v1.addProperty("mirroredPos", end[0]);
				store.saveState();
			}
			fromFile.clear();
			return false;
		}
		Filepath file = gameRoot.joinSegment(fileName());
		if (!file.exists())
		{
			// the user removed it: never recreate it behind their back (the journal keeps everything)
			log.warn("v1 file {} is gone; dual-write skipped", fileName());
			return false;
		}
		AccountData data = readComplete(file);
		if (data == null)
		{
			return false;
		}
		apply(data, new ArrayList<>(changed.values()), displayName());
		if (overlay != null)
		{
			try
			{
				overlay.accept(data);
			}
			catch (RuntimeException e)
			{
				log.warn("couldn't copy 1.x session fields into {}", fileName(), e);
			}
		}
		data.setLastStoredAt(Instant.now());
		new TradePersister(gson, gameRoot).writeToFile(baseName(), data);
		fromFile.clear();
		recordFile(v1, file);
		v1.addProperty("mirroredPos", end[0]);
		v1.addProperty("writtenAt", store.options().now());
		store.saveState();
		return true;
	}

	/** The whole v1 file through the client's Gson, or null (counted) when it isn't completely readable. */
	private AccountData readComplete(Filepath file) throws IOException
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

	/** Applies v2 trades to a v1 account: upsert by uuid (kept in time order), removal of deleted trades. */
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
				if (t.isDeleted())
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
			OfferEvent o;
			if (at >= 0)
			{
				o = offers.remove(at);
			}
			else
			{
				o = new OfferEvent();
				o.setUuid(t.getId());
			}
			fill(o, t, flippedBy);
			int pos = offers.size();
			while (pos > 0 && offers.get(pos - 1).getTime() != null && offers.get(pos - 1).getTime().isAfter(o.getTime()))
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
		o.setState(TradeMapper.gameStateOf(t.getState().wire(), t.isBuy()));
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
		if (!isActive())
		{
			return null;
		}
		Filepath file = gameRoot.joinSegment(fileName());
		if (!file.exists())
		{
			return null;
		}
		JsonObject v1 = store.state().v1();
		long size = file.size();
		long mtime = file.getLastModifiedTime().toMillis();
		if (size == v1.get("size").getAsLong() && mtime == v1.get("mtime").getAsLong())
		{
			return null;
		}
		String sha = V1Converter.sha256(file);
		if (sha.equals(v1.get("sha256").getAsString()))
		{
			v1.addProperty("size", size);
			v1.addProperty("mtime", mtime);
			store.saveState();
			return null;
		}
		return reimport(file, mirroredPos(), true);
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
		return reimport(file, mirroredPos(), true);
	}

	/**
	 * Imports another v1 file of this account once, without linking it (a file left under an old name): new trades,
	 * extra fills, closes and edits; never deletions (nothing of the journal was mirrored to it).
	 */
	public ConversionReport importOnce(String otherFile) throws IOException
	{
		Filepath file = gameRoot.joinSegment(otherFile);
		if (!file.exists())
		{
			throw new IOException("no v1 file " + otherFile);
		}
		return reimport(file, Long.MIN_VALUE, false);
	}

	/** Compact latest state of one journaled trade. */
	private static final class Known
	{
		long position = -1;
		long filled;
		long spent;
		TradeState state;
		boolean excluded;
		boolean deleted;
		String note;
		long updatedAt;
		int nextSeq;
	}

	private ConversionReport reimport(Filepath file, long mirrored, boolean linked) throws IOException
	{
		long started = System.currentTimeMillis();
		ConversionReport report = new ConversionReport();
		report.file = file.getFileName();
		report.fileBytes = file.size();
		long mtime = file.getLastModifiedTime().toMillis();

		Map<String, Known> known = new HashMap<>();
		store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				Known k = known.computeIfAbsent(t.getId(), x -> new Known());
				k.position = e.getPosition();
				k.filled = t.getFilledQty();
				k.spent = t.getSpent();
				k.state = t.getState();
				k.excluded = t.isExcluded();
				k.deleted = t.isDeleted();
				k.note = t.getNote();
				k.updatedAt = t.getUpdatedAt();
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				Known k = known.computeIfAbsent(f.getTradeId(), x -> new Known());
				k.nextSeq = Math.max(k.nextSeq, f.getSeq() + 1);
			}
		});

		// best snapshot per id, as the converter keeps it; explicit tombstones (deleted: true) noted apart
		Map<String, V1Offer> offers = new LinkedHashMap<>();
		Set<String> tombstones = new HashSet<>();
		try (InputStream in = file.openInputStream())
		{
			V1Reader.Summary s = V1Reader.read(in, (itemId, name, by, list) ->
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
					String id = V1Mapping.tradeId(o, o.itemId);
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
		}

		List<LedgerRecord> out = new ArrayList<>();
		Map<String, V1Offer> changed = new LinkedHashMap<>();
		for (Map.Entry<String, V1Offer> en : offers.entrySet())
		{
			String id = en.getKey();
			V1Offer o = en.getValue();
			Known k = known.get(id);
			if (k == null || k.state == null)
			{
				// an order 1.x recorded while it ran
				out.add(V1Mapping.trade(o, id, o.itemId, false, null));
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
			boolean noteEdited = o.note != null && !o.note.equals(k.note);
			boolean exclusionEdited = o.excluded != null && o.excluded != k.excluded;
			boolean closed = k.state == TradeState.ACTIVE && V1Mapping.state(o.state) != TradeState.ACTIVE;
			if (more || noteEdited || exclusionEdited || closed)
			{
				changed.put(id, o);
			}
		}
		// deletions: trades the file held when 2.0 last mirrored it (journal line before the mirror point), now gone
		List<String> deletions = new ArrayList<>();
		for (Map.Entry<String, Known> en : known.entrySet())
		{
			Known k = en.getValue();
			if (k.state == null || k.deleted || offers.containsKey(en.getKey()))
			{
				continue;
			}
			if (k.position < mirrored || tombstones.contains(en.getKey()))
			{
				deletions.add(en.getKey());
			}
		}
		Collections.sort(deletions);
		if (deletions.size() > Math.max(MIN_DELETIONS_HELD, known.size() * MAX_DELETION_SHARE))
		{
			report.deletionsHeld = deletions.size();
			log.warn("re-import of {} would delete {} of {} trades; held for the user", report.file, deletions.size(),
				known.size());
			deletions.clear();
		}

		Map<String, TradeRecord> full = new HashMap<>();
		if (!changed.isEmpty() || !deletions.isEmpty())
		{
			Set<String> want = new HashSet<>(changed.keySet());
			want.addAll(deletions);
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
			if (o.note != null && !o.note.equals(k.note))
			{
				b.note(o.note);
				edited = true;
			}
			if (o.excluded != null && o.excluded != k.excluded)
			{
				b.excluded(o.excluded);
				edited = true;
			}
			if (edited)
			{
				b.modifiedAt(o.modifiedAt != null ? o.modifiedAt : mtime);
				report.userEdits++;
			}
			TradeState st = V1Mapping.state(o.state);
			if (k.state == TradeState.ACTIVE && st != TradeState.ACTIVE)
			{
				b.state(st);
				report.stateChanges++;
			}
			if (o.filled > k.filled)
			{
				long dq = o.filled - k.filled;
				boolean exact = o.exactPrice != null;
				long ds = o.spent() - k.spent;
				if (!exact && (ds < 0 || ds > (o.price + 1) * dq))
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
		for (String id : deletions)
		{
			TradeRecord prev = full.get(id);
			if (prev != null)
			{
				out.add(prev.toBuilder().deleted(true).modifiedAt(mtime).build());
				report.deletions++;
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
			JsonObject v1 = store.state().v1();
			recordFile(v1, file);
			v1.addProperty("importedAt", store.options().now());
			store.state().section("migration").add("lastReimport", report.toJson());
		}
		else
		{
			JsonObject imports = store.state().section("imports");
			JsonObject one = report.toJson();
			one.addProperty("sha256", V1Converter.sha256(file));
			one.addProperty("at", store.options().now());
			imports.add(file.getFileName(), one);
		}
		store.saveState();
		report.millis = System.currentTimeMillis() - started;
		log.info("imported 1.x changes from {}: {}", report.file, report);
		return report;
	}

	private void recordFile(JsonObject v1, Filepath file) throws IOException
	{
		v1.addProperty("size", file.size());
		v1.addProperty("mtime", file.getLastModifiedTime().toMillis());
		v1.addProperty("sha256", V1Converter.sha256(file));
		v1.addProperty("syncedAt", store.options().now());
	}
}
