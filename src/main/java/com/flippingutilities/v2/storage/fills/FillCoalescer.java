package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.StorageHealth;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
	/** Format version of slots.json (a missing {@code v} is this one: every build wrote it). */
	static final int SLOTS_VERSION = 1;
	public static final long HOUR = 3600_000L;
	/** Extra key on a trade closed because the login snapshot showed its slot holding something else. */
	public static final String UNOBSERVED = "unobs";

	private final FactLog store;
	private final long flushIntervalMs;
	private final Map<String, Pending> pending = new LinkedHashMap<>();
	private FillListener listener;

	/** Told about new units as they are seen, long before their fill record is journaled (buy limits). */
	public interface FillListener
	{
		/** {@code seq}: the fill record of {@code trade} that will hold these units. */
		void filled(TradeRecord trade, int seq, long qty, long atMin, long atMax, Quality quality);
	}

	public void setListener(FillListener listener)
	{
		this.listener = listener;
	}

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
		/**
		 * The last append of this trade threw: it may have reached the journal or not, so what is covered (and the next
		 * fill seq) is read back from the journal before the next flush (review M8: a retry reusing the seq lost the
		 * difference to the engine's first-wins dedupe).
		 */
		boolean resync;

		boolean hasBufferedFill()
		{
			return trade.getFilledQty() > journaledQty;
		}
	}

	public FillCoalescer(AccountStore store)
	{
		this(FactLog.of(store), HOUR);
	}

	public FillCoalescer(AccountStore store, long flushIntervalMs)
	{
		this(FactLog.of(store), flushIntervalMs);
	}

	/** Over another fact log (the player's inbox in front of the journal, docs/v2/multi-client.md). */
	public FillCoalescer(FactLog log)
	{
		this(log, HOUR);
	}

	public FillCoalescer(FactLog log, long flushIntervalMs)
	{
		this.store = log;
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
		if (p != null && !sameOrder(p.trade, snapshot))
		{
			p = null;
		}
		if (p == null)
		{
			p = activeContinuation(snapshot);
			if (p != null)
			{
				snapshot = snapshot.toBuilder().id(p.trade.getId()).createdAt(Math.min(p.trade.getCreatedAt(),
					snapshot.getCreatedAt())).build();
			}
		}
		if (p == null)
		{
			// first seen: what the journal already holds under this id (an order placed before this session, or a
			// trade id 1.x gave again to a new order, review B4)
			Identity id = identify(snapshot);
			if (id.drop)
			{
				return Collections.emptyList();
			}
			snapshot = id.snapshot;
			if (pending.containsKey(snapshot.getId()))
			{
				// the id's buffered order is another one (not journaled yet): never replace it, record a new trade
				java.util.Set<String> taken = new HashSet<>(pending.keySet());
				taken.addAll(journaledFamily(snapshot.getId(), snapshot.getItemId(), true).keySet());
				String fresh = freshId(snapshot, taken);
				log.info("trade id {} belongs to an earlier buffered order; the new order is recorded as {}", snapshot.getId(), fresh);
				snapshot = snapshot.toBuilder().id(fresh).build();
				id.covered = new Journaled();
			}
			p = new Pending();
			p.journaledQty = id.covered.qty;
			p.journaledSpent = id.covered.spent;
			p.nextSeq = id.covered.nextSeq;
			p.journaledLine = id.covered.tradeLine;
			pending.put(snapshot.getId(), p);
		}
		if (quality == Quality.OFFLINE)
		{
			// fills while logged out happened after the order existed and after it was last seen (review M9: a stale
			// last logout put a0 before the order, so an offline buy could fund earlier sales)
			if (snapshot.getCreatedAt() > 0)
			{
				fillAtMin = Math.max(fillAtMin, Math.min(snapshot.getCreatedAt(), fillAtMax));
			}
			if (p.trade != null && p.trade.getUpdatedAt() > 0)
			{
				fillAtMin = Math.max(fillAtMin, Math.min(p.trade.getUpdatedAt(), fillAtMax));
			}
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
			if (listener != null)
			{
				listener.filled(snapshot, p.nextSeq, snapshot.getFilledQty() - prevQty, fillAtMin, fillAtMax, quality);
			}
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
		Failures failures = new Failures();
		for (String id : new ArrayList<>(pending.keySet()))
		{
			Pending p = pending.get(id);
			if (p.hasBufferedFill() && now - p.firstBufferedAt >= flushIntervalMs)
			{
				try
				{
					out.addAll(flush(id));
				}
				catch (IOException | RuntimeException e)
				{
					failures.add(id, e);
				}
			}
		}
		if (!out.isEmpty() || failures.first != null)
		{
			persist();
		}
		failures.rethrow();
		return out;
	}

	/** Logout / shutdown: flushes every trade with buffered fills or a changed trade line. */
	public List<LedgerRecord> flushAll() throws IOException
	{
		List<LedgerRecord> out = new ArrayList<>();
		Failures failures = new Failures();
		for (String id : new ArrayList<>(pending.keySet()))
		{
			try
			{
				out.addAll(flush(id));
			}
			catch (IOException | RuntimeException e)
			{
				failures.add(id, e);
			}
		}
		persist();
		failures.rethrow();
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
		if (p.resync)
		{
			Journaled covered = journaled(id, t.getItemId());
			p.journaledQty = covered.qty;
			p.journaledSpent = covered.spent;
			p.nextSeq = covered.nextSeq;
			p.journaledLine = covered.tradeLine;
			p.resync = false;
		}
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
			try
			{
				store.append(batch);
			}
			catch (IOException | RuntimeException e)
			{
				// nothing is dropped: the trade and its buffered fills stay in memory (and slots.json) for the next try
				p.resync = true;
				throw e;
			}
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

	/**
	 * An open trade of the journal that this player didn't record itself (a 1.x client's, saved into the v1 file and
	 * imported, or another PC's, synced) and that a GE slot continues: known from now on, with what the journal has of it.
	 */
	public void adopt(TradeRecord t) throws IOException
	{
		if (pending.containsKey(t.getId()))
		{
			return;
		}
		Journaled covered = journaled(t.getId(), t.getItemId());
		Pending p = new Pending();
		p.trade = t;
		p.journaledQty = covered.qty;
		p.journaledSpent = covered.spent;
		p.nextSeq = covered.nextSeq;
		p.journaledLine = covered.tradeLine;
		pending.put(t.getId(), p);
	}

	// ------------------------------------------------------------------ persistence and recovery

	private void persist() throws IOException
	{
		JsonObject o = new JsonObject();
		o.addProperty("v", SLOTS_VERSION);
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
				if (JournalLedgerStore.newerFormat(o, SLOTS_VERSION))
				{
					// a format this build doesn't know: the journal is the truth (as after a power loss); the file is
					// kept aside before persist() replaces it, so a newer build's buffered fills aren't destroyed
					log.info("slots.json of account {} was written in a newer format; rebuilding from the journal",
						store.accountHash());
					store.writeFile(FILE + ".newer", data, true);
				}
				else
				{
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
		Failures failures = new Failures();
		for (Pending p : new ArrayList<>(pending.values()))
		{
			try
			{
				Journaled covered = journaled(p.trade.getId(), p.trade.getItemId());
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
			catch (IOException | RuntimeException e)
			{
				// this trade stays buffered (and in slots.json); the others are still recovered
				p.resync = true;
				failures.add(p.trade.getId(), e);
			}
		}
		persist();
		failures.rethrow();
		return out;
	}

	/** What the journal holds of one trade: its fills' Σq, Σsp and next seq, and its last trade line. */
	private static final class Journaled
	{
		long qty;
		long spent;
		int nextSeq;
		String tradeLine;
		/** The last trade line under this id. */
		TradeRecord trade;
	}

	private Journaled journaled(String tradeId, int itemId) throws IOException
	{
		Journaled j = journaledFamily(tradeId, itemId, false).get(tradeId);
		return j == null ? new Journaled() : j;
	}

	/**
	 * What the journal holds of a trade id, and (with {@code family}) of the ids minted for new orders that 1.x gave
	 * this id ({@code <id>.<suffix>}, see {@link #identify}). Fills are counted once per seq, the first line winning,
	 * as the engine does (a retried append can't make them look larger, review M8). Reads the item's whole history:
	 * an id can be given again to an order years after its first one.
	 */
	private Map<String, Journaled> journaledFamily(String tradeId, int itemId, boolean family) throws IOException
	{
		Map<String, Journaled> out = new LinkedHashMap<>();
		Map<String, Set<Integer>> seqs = new HashMap<>();
		String prefix = tradeId + ALIAS_SEPARATOR;
		store.loadItem(itemId, e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) e.getRecord();
				if (t.getId().equals(tradeId) || (family && t.getId().startsWith(prefix)))
				{
					Journaled j = out.computeIfAbsent(t.getId(), k -> new Journaled());
					j.tradeLine = RecordCodec.encode(t);
					j.trade = t;
				}
			}
			else if (e.getRecord() instanceof FillRecord)
			{
				FillRecord f = (FillRecord) e.getRecord();
				if (f.getTradeId().equals(tradeId) || (family && f.getTradeId().startsWith(prefix)))
				{
					if (!seqs.computeIfAbsent(f.getTradeId(), k -> new HashSet<>()).add(f.getSeq()))
					{
						return; // the same (trade, seq) again: the first line is the fact
					}
					Journaled j = out.computeIfAbsent(f.getTradeId(), k -> new Journaled());
					j.qty += f.getQty();
					j.spent += f.getSpent();
					j.nextSeq = Math.max(j.nextSeq, f.getSeq() + 1);
				}
			}
		});
		return out;
	}

	/** Separates a 1.x trade id from the suffix minted when 1.x gave that id to a new order (review B4). */
	public static final String ALIAS_SEPARATOR = ".";

	/** How a snapshot seen for the first time maps onto the journal. */
	private static final class Identity
	{
		TradeRecord snapshot;
		Journaled covered = new Journaled();
		/** A finished trade observed again unchanged: nothing to record, and a finished trade is never rewritten. */
		boolean drop;
	}

	/**
	 * Same order as a trade known under this id: same item, side, slot and size, never less filled or spent. 1.x gives
	 * a new order the id of the latest incomplete offer of its slot (HistoryManager), so an id alone doesn't identify an
	 * order (review B4).
	 */
	static boolean sameOrder(TradeRecord known, TradeRecord s)
	{
		if (known == null)
		{
			return true;
		}
		if (known.getItemId() != s.getItemId() || known.isBuy() != s.isBuy() || known.getTotalQty() != s.getTotalQty()
			|| !Objects.equals(known.getSlot(), s.getSlot()))
		{
			return false;
		}
		// an order's fills never go down: lower fills are a new order 1.x gave the old id, unless the snapshot carries
		// the very same creation time (a glitched snapshot of this order: the larger fill is kept)
		return (s.getFilledQty() >= known.getFilledQty() && s.getSpent() >= known.getSpent())
			|| (known.getCreatedAt() > 0 && known.getCreatedAt() == s.getCreatedAt());
	}

	/** An active trade minted for a new order that 1.x keeps calling by this id ({@code <id>....}), continued by it. */
	private Pending activeContinuation(TradeRecord s)
	{
		String prefix = s.getId() + ALIAS_SEPARATOR;
		Pending match = null;
		for (Pending p : pending.values())
		{
			if (p.trade != null && p.trade.getId().startsWith(prefix) && sameOrder(p.trade, s))
			{
				match = p;
			}
		}
		return match;
	}

	/**
	 * First sight of a snapshot id: the journal's trades under this id (and the ids minted from it) decide.
	 * <ul>
	 * <li>none: a new order, recorded under its id;</li>
	 * <li>an active trade the snapshot continues: that trade (its journaled fills count once). So does one closed because
	 * its slot showed something else at a login ({@value #UNOBSERVED}): that was a guess, and here it is again;</li>
	 * <li>a finished trade with exactly the snapshot's fills: the same order seen again, ignored (a finished trade is
	 * never rewritten from a live snapshot);</li>
	 * <li>otherwise the id belonged to another order: a new trade under a fresh id {@code <id>.<base36 time>}
	 * (review B4: the new order used to be merged into the old finished one, and its fills were lost).</li>
	 * </ul>
	 */
	private Identity identify(TradeRecord s) throws IOException
	{
		Identity out = new Identity();
		out.snapshot = s;
		Map<String, Journaled> family = journaledFamily(s.getId(), s.getItemId(), true);
		if (family.isEmpty())
		{
			return out;
		}
		boolean used = false;
		for (Journaled j : family.values())
		{
			TradeRecord known = j.trade;
			if (known == null)
			{
				continue; // fills without a trade line: nothing to compare with
			}
			used = true;
			if (!sameOrder(known, s))
			{
				continue;
			}
			if (known.isDeleted())
			{
				if (s.getFilledQty() == known.getFilledQty() && s.getSpent() == known.getSpent())
				{
					out.drop = true; // removed in 2.0, seen again unchanged: it stays removed
					return out;
				}
				continue;
			}
			if (known.getState() == TradeState.ACTIVE || (known.getId().equals(s.getId()) && unobserved(known)))
			{
				out.snapshot = known.getId().equals(s.getId()) ? s
					: s.toBuilder().id(known.getId()).createdAt(Math.min(known.getCreatedAt(), s.getCreatedAt())).build();
				out.covered = j;
				return out;
			}
			if (s.getFilledQty() == known.getFilledQty() && s.getSpent() == known.getSpent())
			{
				log.debug("trade {} is finished and unchanged; snapshot ignored", known.getId());
				out.drop = true;
				return out;
			}
			if (known.getId().equals(s.getId()) && known.getCreatedAt() > 0 && known.getCreatedAt() == s.getCreatedAt()
				&& s.getFilledQty() <= known.getFilledQty() && s.getSpent() <= known.getSpent()
				&& s.getUpdatedAt() > 0 && s.getUpdatedAt() <= known.getUpdatedAt())
			{
				// an earlier snapshot of this finished order, seen again (offers recorded while the account wasn't open,
				// folded a second time after a crash): the same order, nothing new. A later snapshot is a new order:
				// 1.x reads its frozen file at each start, so a slot's last offer there can be one 2.0 finished since,
				// and 1.x gives the next order in that slot its id and start time
				log.debug("trade {} is finished; an earlier snapshot of it is ignored", known.getId());
				out.drop = true;
				return out;
			}
		}
		if (!used)
		{
			Journaled same = family.get(s.getId());
			out.covered = same == null ? new Journaled() : same;
			return out;
		}
		String fresh = freshId(s, family.keySet());
		log.info("trade id {} belongs to an earlier order; the new order in slot {} is recorded as {}", s.getId(),
			s.getSlot(), fresh);
		out.snapshot = s.toBuilder().id(fresh).build();
		return out;
	}

	/**
	 * The open trade can be an order listed at {@code price} (null or 0: not known). Listed at another price it was
	 * cancelled and listed again. 1.x doesn't keep the listed price: then what it paid tells, a buy never costs more than
	 * listed and a sale never brings less. Every match of a slot with an open trade asks this, so they all agree.
	 */
	public static boolean listedAt(TradeRecord open, Long price)
	{
		Long listed = open.getOfferPrice();
		if (price == null || price <= 0)
		{
			return true;
		}
		if (listed != null && listed > 0)
		{
			return listed.longValue() == price.longValue();
		}
		long atPrice = price * open.getFilledQty();
		return open.isBuy() ? open.getSpent() <= atPrice : open.getSpent() + open.getFilledQty() > atPrice;
	}

	private static boolean unobserved(TradeRecord t)
	{
		return t.getExtra() != null && t.getExtra().contains("\"" + UNOBSERVED + "\"");
	}

	private static String freshId(TradeRecord s, Set<String> taken)
	{
		long at = s.getCreatedAt() > 0 ? s.getCreatedAt() : s.getUpdatedAt();
		String base = s.getId() + ALIAS_SEPARATOR + Long.toString(Math.max(0, at), 36);
		String id = base;
		for (int i = 2; taken.contains(id); i++)
		{
			id = base + "-" + i;
		}
		return id;
	}

	/** Per-trade failures of a loop over every trade: the others still run; the first error is thrown at the end. */
	private static final class Failures
	{
		IOException first;
		int count;

		void add(String id, Exception e)
		{
			count++;
			log.warn("couldn't journal trade {}; it stays buffered for the next try", id, e);
			if (first == null)
			{
				first = e instanceof IOException ? (IOException) e : new IOException(e);
			}
		}

		void rethrow() throws IOException
		{
			if (first != null)
			{
				if (count > 1)
				{
					first.addSuppressed(new IOException(count + " trades couldn't be journaled"));
				}
				throw first;
			}
		}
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
			if (t.getSlot() == null || t.getUpdatedAt() > loginAt)
			{
				// recorded since that login: these slots are older than what is known (they waited for the player lease, or
				// in another client's pending file) and would end a running order
				continue;
			}
			SlotSnapshot s = bySlot.get(t.getSlot());
			boolean same = s != null && !s.isEmpty() && s.getItemId() == t.getItemId() && s.isBuy() == t.isBuy()
				&& s.getTotalQty() == t.getTotalQty() && s.getFilledQty() >= t.getFilledQty()
				&& s.getSpent() >= t.getSpent() && listedAt(t, s.getListedPrice());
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
