package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Months;
import com.flippingutilities.v2.storage.StorageHealth;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;

/**
 * Fill coalescing (records.md §8, owner decision): no journal line per partial fill. Per trade, the fills observed
 * since the last flush stay in memory, and one fill record (the deltas, {@code [a0, a1]} of the fills covered, the
 * worst quality) is journaled together with the trade line:
 * <ul>
 * <li>when the offer completes or is cancelled;</li>
 * <li>on logout and plugin shutdown ({@link #flushAll});</li>
 * <li>at most hourly while the offer is active and something changed ({@link #flushDue}).</li>
 * </ul>
 * Crash safety (records.md §19 open item): every observation rewrites {@code slots.json} (a few hundred bytes, tmp +
 * atomic replace, not fsync'd: only journal appends are) with each active trade's cumulative state, what the journal already covers and the buffered time
 * range. On start, {@link #recover} compares it with the journal itself (the fills of each trade, not a counter that a
 * crash could leave stale) and flushes what is missing with the exact times; {@link #reconcileLogin} then applies the
 * login slot snapshot: fills that happened while logged out become an {@code offline} fill from the last logout to
 * the login, and active trades whose slot shows something else are closed (ended unobserved, flagged).
 *
 * <p>Threading: the ledger thread is the only caller (records.md §15). Needs the account's writer lease.</p>
 */
@Slf4j
public final class FillCoalescer
{
	public static final String FILE = "slots.json";
	public static final long HOUR = 3600_000L;
	/** Extra key on a trade closed because the login snapshot showed its slot holding something else. */
	public static final String UNOBSERVED = "unobs";

	private final AccountStore store;
	private final long flushIntervalMs;
	private final Map<String, Pending> pending = new LinkedHashMap<>();

	/** One active trade. */
	static final class Pending
	{
		TradeRecord trade;
		long journaledQty;
		long journaledSpent;
		int nextSeq;
		/** Encoded trade line last journaled, to know whether the trade line changed. */
		String journaledLine;
		long bufMin = Long.MAX_VALUE;
		long bufMax = Long.MIN_VALUE;
		Quality bufQuality;
		long firstBufferedAt = Long.MAX_VALUE;

		boolean hasBufferedFill()
		{
			return trade.getFilledQty() > journaledQty;
		}
	}

	public FillCoalescer(AccountStore store)
	{
		this(store, HOUR);
	}

	public FillCoalescer(AccountStore store, long flushIntervalMs)
	{
		this.store = store;
		this.flushIntervalMs = flushIntervalMs;
	}

	/**
	 * Records a GE snapshot of a trade (cumulative {@code f}/{@code sp}). New units since the previous snapshot are
	 * buffered with the time range {@code [fillAtMin, fillAtMax]} (live: both the event time; offline: last logout
	 * and login). A finished trade is flushed at once.
	 *
	 * @return the records journaled by this call (empty while buffering)
	 */
	public List<LedgerRecord> observe(TradeRecord snapshot, long fillAtMin, long fillAtMax, Quality quality)
		throws IOException
	{
		Pending p = pending.get(snapshot.getId());
		if (p == null)
		{
			p = new Pending();
			if (snapshot.getFilledQty() > 0)
			{
				// first seen already filled (placed before this session): never count journaled fills twice
				Journaled covered = journaled(snapshot);
				p.journaledQty = covered.qty;
				p.journaledSpent = covered.spent;
				p.nextSeq = covered.nextSeq;
				p.journaledLine = covered.tradeLine;
			}
			pending.put(snapshot.getId(), p);
		}
		long prevQty = p.trade == null ? p.journaledQty : p.trade.getFilledQty();
		if (snapshot.getFilledQty() < prevQty || snapshot.getSpent() < (p.trade == null ? p.journaledSpent
			: p.trade.getSpent()))
		{
			// fills never go backwards for one order id: keep what we have and journal the snapshot's other fields
			log.warn("trade {} went backwards ({} -> {} filled); keeping the larger fill", snapshot.getId(), prevQty,
				snapshot.getFilledQty());
			snapshot = snapshot.toBuilder().filledQty(Math.max(prevQty, snapshot.getFilledQty()))
				.spent(Math.max(p.trade == null ? p.journaledSpent : p.trade.getSpent(), snapshot.getSpent())).build();
		}
		if (snapshot.getFilledQty() > prevQty)
		{
			p.bufMin = Math.min(p.bufMin, fillAtMin);
			p.bufMax = Math.max(p.bufMax, fillAtMax);
			p.bufQuality = worst(p.bufQuality, quality);
			p.firstBufferedAt = Math.min(p.firstBufferedAt, fillAtMax);
		}
		p.trade = snapshot;
		List<LedgerRecord> out = Collections.emptyList();
		if (snapshot.getState() != TradeState.ACTIVE)
		{
			out = flush(snapshot.getId());
		}
		persist();
		return out;
	}

	/** Flushes trades whose oldest buffered fill is at least the flush interval old. */
	public List<LedgerRecord> flushDue(long now) throws IOException
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (String id : new ArrayList<>(pending.keySet()))
		{
			Pending p = pending.get(id);
			if (p.hasBufferedFill() && now - p.firstBufferedAt >= flushIntervalMs)
			{
				out.addAll(flush(id));
			}
		}
		if (!out.isEmpty())
		{
			persist();
		}
		return out;
	}

	/** Logout / shutdown: flushes every trade with buffered fills or a changed trade line. */
	public List<LedgerRecord> flushAll() throws IOException
	{
		List<LedgerRecord> out = new ArrayList<>();
		for (String id : new ArrayList<>(pending.keySet()))
		{
			out.addAll(flush(id));
		}
		persist();
		return out;
	}

	private List<LedgerRecord> flush(String id) throws IOException
	{
		Pending p = pending.get(id);
		if (p == null || p.trade == null)
		{
			return Collections.emptyList();
		}
		TradeRecord t = p.trade;
		FillRecord fill = null;
		if (p.hasBufferedFill())
		{
			long a0 = p.bufMin == Long.MAX_VALUE ? t.getUpdatedAt() : p.bufMin;
			long a1 = p.bufMax == Long.MIN_VALUE ? t.getUpdatedAt() : p.bufMax;
			fill = FillRecord.builder().tradeId(id).seq(p.nextSeq).account(t.getAccount()).itemId(t.getItemId())
				.buy(t.isBuy()).qty(t.getFilledQty() - p.journaledQty).spent(t.getSpent() - p.journaledSpent)
				.atMin(Math.min(a0, a1)).atMax(a1).quality(p.bufQuality == null ? Quality.LIVE : p.bufQuality).build();
		}
		String line = RecordCodec.encode(t);
		List<LedgerRecord> batch = new ArrayList<>(2);
		if (fill != null || !line.equals(p.journaledLine))
		{
			// trade line first, then its fill: one append, so both or neither reach the journal
			batch.add(t);
		}
		if (fill != null)
		{
			batch.add(fill);
		}
		if (!batch.isEmpty())
		{
			store.append(batch);
		}
		if (fill != null)
		{
			p.nextSeq++;
		}
		p.journaledQty = t.getFilledQty();
		p.journaledSpent = t.getSpent();
		p.journaledLine = line;
		p.bufMin = Long.MAX_VALUE;
		p.bufMax = Long.MIN_VALUE;
		p.bufQuality = null;
		p.firstBufferedAt = Long.MAX_VALUE;
		if (t.getState() != TradeState.ACTIVE || t.isDeleted())
		{
			pending.remove(id);
		}
		return batch;
	}

	static Quality worst(Quality a, Quality b)
	{
		if (a == null)
		{
			return b;
		}
		if (b == null)
		{
			return a;
		}
		return a.ordinal() >= b.ordinal() ? a : b;
	}

	/** Active trades known to the coalescer (live snapshots read memory, not the journal). */
	public List<TradeRecord> activeTrades()
	{
		List<TradeRecord> out = new ArrayList<>();
		for (Pending p : pending.values())
		{
			out.add(p.trade);
		}
		return out;
	}

	// ------------------------------------------------------------------ persistence and recovery

	private void persist() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", 1);
		JsonArray arr = new JsonArray();
		for (Pending p : pending.values())
		{
			JsonObject j = new JsonObject();
			j.add("t", RecordCodec.toJson(p.trade));
			j.addProperty("jq", p.journaledQty);
			j.addProperty("js", p.journaledSpent);
			j.addProperty("seq", p.nextSeq);
			if (p.bufMin != Long.MAX_VALUE)
			{
				j.addProperty("a0", p.bufMin);
				j.addProperty("a1", p.bufMax);
				j.addProperty("ql", (p.bufQuality == null ? Quality.LIVE : p.bufQuality).wire());
				j.addProperty("fb", p.firstBufferedAt);
			}
			arr.add(j);
		}
		o.add("trades", arr);
		// not fsync'd (it was half the ledger thread's time per offer event): what makes a fill saved is its journal
		// line, appended and fsync'd by the store. This file only carries fills still buffered; a process crash keeps it
		// (OS cache), and after a power loss recover() falls back to the journal and the login reconcile records the
		// buffered units as an offline fill
		store.writeFile(FILE, o.toString().getBytes(StandardCharsets.UTF_8), false);
	}

	/**
	 * Start of a session: loads {@code slots.json} (or, when it is missing or unreadable, the active trades from the
	 * journal), checks each trade against its fills in the journal and flushes fills a crash kept from being
	 * journaled.
	 *
	 * @return the records journaled
	 */
	@SuppressWarnings("deprecation")
	public List<LedgerRecord> recover() throws IOException
	{
		pending.clear();
		byte[] data = store.readFile(FILE);
		boolean fromFile = false;
		if (data != null)
		{
			try
			{
				JsonObject o = new JsonParser().parse(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
				for (JsonElement e : o.getAsJsonArray("trades"))
				{
					JsonObject j = e.getAsJsonObject();
					Pending p = new Pending();
					p.trade = (TradeRecord) RecordCodec.fromJson(j.getAsJsonObject("t"));
					p.journaledQty = j.get("jq").getAsLong();
					p.journaledSpent = j.get("js").getAsLong();
					p.nextSeq = j.get("seq").getAsInt();
					if (j.has("a0"))
					{
						p.bufMin = j.get("a0").getAsLong();
						p.bufMax = j.get("a1").getAsLong();
						p.bufQuality = Quality.fromWire(j.get("ql").getAsString());
						p.firstBufferedAt = j.get("fb").getAsLong();
					}
					pending.put(p.trade.getId(), p);
				}
				fromFile = true;
			}
			catch (RuntimeException e)
			{
				log.warn("slots.json of account {} is unreadable; rebuilding from the journal", store.accountHash(), e);
				store.health().count(StorageHealth.Event.STATE_UNREADABLE);
				pending.clear();
			}
		}
		if (!fromFile)
		{
			rebuildFromJournal();
		}
		// the journal is the truth for what is covered: a crash between the append and slots.json can't double-count
		List<LedgerRecord> out = new ArrayList<>();
		for (Pending p : new ArrayList<>(pending.values()))
		{
			Journaled covered = journaled(p.trade);
			p.journaledQty = covered.qty;
			p.journaledSpent = covered.spent;
			p.nextSeq = covered.nextSeq;
			// an unchanged trade isn't journaled again
			p.journaledLine = covered.tradeLine;
			if (p.hasBufferedFill())
			{
				store.health().count(StorageHealth.Event.FILLS_RECOVERED);
				out.addAll(flush(p.trade.getId()));
			}
			else if (p.trade.getState() != TradeState.ACTIVE)
			{
				out.addAll(flush(p.trade.getId()));
			}
		}
		persist();
		return out;
	}

	/** What the journal holds of one trade: its fills' Σq, Σsp and next seq, and its last trade line. */
	private static final class Journaled
	{
		long qty;
		long spent;
		int nextSeq;
		String tradeLine;
	}

	/**
	 * A trade's lines arrive after it was placed (live appends arrive now, converted and re-imported lines at their
	 * fill or update time, synced lines at their original arrival), so the months before the one it was placed in are
	 * skipped, with a month to spare for clock differences between devices. A trade without a creation time reads
	 * every month.
	 */
	static YearMonth firstMonthOf(TradeRecord t)
	{
		long placed = Math.min(t.getCreatedAt(), t.getUpdatedAt());
		return placed <= 0 ? null : Months.of(placed).minusMonths(1);
	}

	private Journaled journaled(TradeRecord t) throws IOException
	{
		String tradeId = t.getId();
		Journaled j = new Journaled();
		long[] r = new long[3];
		store.loadItem(t.getItemId(), firstMonthOf(t), e ->
		{
			if (e.getRecord() instanceof TradeRecord && ((TradeRecord) e.getRecord()).getId().equals(tradeId))
			{
				j.tradeLine = RecordCodec.encode(e.getRecord());
			}
			else if (e.getRecord() instanceof FillRecord)
			{
				FillRecord f = (FillRecord) e.getRecord();
				if (f.getTradeId().equals(tradeId))
				{
					r[0] += f.getQty();
					r[1] += f.getSpent();
					r[2] = Math.max(r[2], f.getSeq() + 1);
				}
			}
		});
		j.qty = r[0];
		j.spent = r[1];
		j.nextSeq = (int) r[2];
		return j;
	}

	/** Active trades (last trade line per id still ACTIVE, not deleted) from the whole journal. */
	private void rebuildFromJournal() throws IOException
	{
		Map<String, TradeRecord> last = new LinkedHashMap<>();
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) e.getRecord();
				last.put(t.getId(), t);
			}
		});
		for (TradeRecord t : last.values())
		{
			if (t.getState() == TradeState.ACTIVE && !t.isDeleted() && t.getSlot() != null)
			{
				Pending p = new Pending();
				p.trade = t;
				pending.put(t.getId(), p);
			}
		}
	}

	/**
	 * Applies the login slot snapshot to the active trades: more filled than known → an {@code offline} fill
	 * {@code [lastLogoutAt, loginAt]} (finished offers flushed at once); a slot showing another offer or nothing →
	 * the trade ended while logged out: closed as cancelled with what is known, flagged {@value #UNOBSERVED} for
	 * review.
	 *
	 * @return the records journaled
	 */
	public List<LedgerRecord> reconcileLogin(List<SlotSnapshot> slots, long lastLogoutAt, long loginAt)
		throws IOException
	{
		Map<Integer, SlotSnapshot> bySlot = new LinkedHashMap<>();
		for (SlotSnapshot s : slots)
		{
			bySlot.put(s.getSlot(), s);
		}
		List<LedgerRecord> out = new ArrayList<>();
		for (Pending p : new ArrayList<>(pending.values()))
		{
			TradeRecord t = p.trade;
			if (t.getSlot() == null)
			{
				continue;
			}
			SlotSnapshot s = bySlot.get(t.getSlot());
			boolean same = s != null && !s.isEmpty() && s.getItemId() == t.getItemId() && s.isBuy() == t.isBuy()
				&& s.getTotalQty() == t.getTotalQty() && s.getFilledQty() >= t.getFilledQty()
				&& s.getSpent() >= t.getSpent();
			if (same)
			{
				if (s.getFilledQty() > t.getFilledQty() || s.isFinished())
				{
					TradeState st = !s.isFinished() ? TradeState.ACTIVE
						: s.isCancelled() ? TradeState.CANCELLED : TradeState.COMPLETE;
					TradeRecord updated = t.toBuilder().filledQty(s.getFilledQty()).spent(s.getSpent()).state(st)
						.updatedAt(Math.max(t.getUpdatedAt(), loginAt)).ticksToFirstFill(
							t.getFilledQty() == 0 ? null : t.getTicksToFirstFill()).build();
					out.addAll(observe(updated, Math.min(lastLogoutAt, loginAt), loginAt, Quality.OFFLINE));
					// journal the offline part now, so live fills after login keep their own exact range and quality
					out.addAll(flush(t.getId()));
				}
				continue;
			}
			com.google.gson.JsonObject extra = t.getExtra() == null ? new com.google.gson.JsonObject()
				: new JsonParser().parse(t.getExtra()).getAsJsonObject();
			extra.addProperty(UNOBSERVED, 1);
			TradeRecord closed = t.toBuilder().state(TradeState.CANCELLED).updatedAt(Math.max(t.getUpdatedAt(), loginAt))
				.extra(extra.toString()).build();
			out.addAll(observe(closed, lastLogoutAt, loginAt, Quality.OFFLINE));
		}
		persist();
		return out;
	}
}
