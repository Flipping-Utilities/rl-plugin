package com.flippingutilities.v2.storage.fills;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.SameOrder;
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
import java.util.Set;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import lombok.extern.slf4j.Slf4j;

/**
 * Fill coalescing (records.md §8, owner decision): no journal line per partial fill. Per trade, the fills observed
 * since the last flush stay in memory for a while, and one fill record (the deltas, {@code [a0, a1]} of the fills covered, the
 * worst quality) is journaled together with the trade line:
 * <ul>
 * <li>when the offer completes or is cancelled;</li>
 * <li>a buy, when a sell order of its item, or of one made from it, is first seen: what is offered was bought before, and collected
 * ({@link #sellSeen});</li>
 * <li>a buy that filled while logged out, when a sell order of its item was seen first: it can be of those units;</li>
 * <li>on logout and plugin shutdown ({@link #flushAll});</li>
 * <li>while the offer is active, {@link #SOON} after a fill if its last record is long enough ago ({@link #flushDue}): its
 * first four come soon after each other, the later ones once an hour. What the player sees comes from the records, so a fill shows
 * within seconds, or minutes when many follow each other; an order that fills at once is one record all the same.</li>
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
	/** How long a fill waits for the ones that follow it. */
	static final long SOON = 10_000;
	/**
	 * How long after an order's 1st, 2nd and 3rd record its next one may come; after the others, {@link #HOUR}. So an order has
	 * at most four more than one an hour, however long it runs and however often it is seen again.
	 */
	private static final long[] GAPS = {60_000, 5 * 60_000, 20 * 60_000};
	/** A record that couldn't be written is tried again after this. */
	static final long RETRY = 60_000;
	/** Extra key on a trade closed because the login snapshot showed its slot holding something else. */
	public static final String UNOBSERVED = SameOrder.UNOBSERVED;

	private final FactLog store;
	private final long flushIntervalMs;
	private final Map<String, Pending> pending = new LinkedHashMap<>();
	private FillListener listener;
	/** Orders seen in this session: their slots are watched, so their ids are right. */
	private final Set<String> watched = new HashSet<>();
	/** Sell orders seen in this session ({@link #sellSeen}), and the items they needed bought. */
	private final Set<String> sells = new HashSet<>();
	private final Set<Integer> sold = new HashSet<>();
	private IntFunction<? extends java.util.Collection<Integer>> partsOf = item -> Collections.emptyList();
	private Synced synced = new Synced()
	{
	};
	/** Sights of recorded orders that lack units while their fills are coming, by order: looked at again after that ({@link #complete}). */
	private final Map<String, OfferSeen> torn = new LinkedHashMap<>();
	/** What {@link #knows} read of an id, for the {@link #observe} that follows. */
	private String lookedUpId;
	private Map<String, Journaled> lookedUp;

	/** Told about new units as they are seen, long before their fill record is journaled (buy limits). */
	public interface FillListener
	{
		/** {@code seq}: the fill record of {@code trade} that will hold these units. */
		void filled(TradeRecord trade, int seq, long qty, long atMin, long atMax, Quality quality);

		/** Units announced before go to the journal, or to the inbox of the client that writes it, now. */
		default void handedOn(FillRecord fill)
		{
		}

		/** The order recorded under this id goes on under another one: another PC had recorded it before ({@link TradeRecord#copyOf}). */
		default void goesOnAs(String id, String as) throws IOException
		{
		}
	}

	public void setListener(FillListener listener)
	{
		this.listener = listener;
	}

	/** The items an item is made from, by any recipe. */
	public void setPartsOf(IntFunction<? extends java.util.Collection<Integer>> partsOf)
	{
		this.partsOf = partsOf;
	}

	/** What sync says about the orders that are open here. Another client of this PC can be the one that syncs. */
	public interface Synced
	{
		/**
		 * It brings the fills of an order page by page, at this moment or since it was cut off: what its fills lack can be on the next page.
		 * {@link #catchUp} looks at it again after that.
		 */
		default boolean fillsComing(String id)
		{
			return false;
		}

		/** Fills of this order made way for the site's, and not all of those are here: what the journal has of it now says nothing. */
		default boolean madeWay(String id)
		{
			return false;
		}

		/** Another PC's order has this id: the one recorded here under it is another, the one this gives. Else null. */
		default String otherOrder(String id)
		{
			return null;
		}

		/** The answers changed each time an order was looked at: it is to be looked at again soon ({@link #catchUp}). */
		default void keepsChanging()
		{
		}

		/** Looks again. The same object as the last time: the answers are the same ones, and no lines came that go with others. */
		default Object look()
		{
			return this;
		}
	}

	public void setSynced(Synced synced)
	{
		this.synced = synced;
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
		/** When its last fill record was written, 0: none was. */
		long recordedAt;
		/** The last try to write failed: not before then. */
		long retryAt;
		/**
		 * The last append of this trade threw: it may have reached the journal or not, so what is covered (and the next
		 * fill seq) is read back from the journal before the next flush (review M8: a retry reusing the seq lost the
		 * difference to the engine's first-wins dedupe). Or lines of it came from elsewhere, or are still coming.
		 */
		boolean resync;

		boolean hasBufferedFill()
		{
			return trade.getFilledQty() > journaledQty;
		}

		void covers(Journaled j)
		{
			journaledQty = j.qty;
			journaledSpent = j.spent;
			nextSeq = j.nextSeq;
			recordedAt = j.recordedAt;
			journaledLine = j.tradeLine;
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
		return observe(snapshot, fillAtMin, fillAtMax, quality, true);
	}

	/**
	 * @param waited the snapshot may be older than what is journaled (it waited in a file); else everything journaled is from
	 *               before it, whatever another PC's clock says
	 */
	public List<LedgerRecord> observe(TradeRecord snapshot, long fillAtMin, long fillAtMax, Quality quality, boolean waited)
		throws IOException
	{
		if (!snapshot.getId().equals(lookedUpId))
		{
			lookedUpId = null; // another order came in between
			lookedUp = null;
		}
		Pending p = pending.get(snapshot.getId());
		if (p != null && !isOpenOrder(p, snapshot, fillAtMax, waited))
		{
			p = null;
		}
		if (p == null)
		{
			p = activeContinuation(snapshot);
			if (p != null)
			{
				// the tracker still has the start of the order it takes this one for
				snapshot = snapshot.toBuilder().id(p.trade.getId()).createdAt(p.trade.getCreatedAt()).build();
			}
		}
		if (p == null)
		{
			// first seen: what the journal already holds under this id (an order placed before this session)
			Identity id = identify(snapshot, fillAtMax, quality, waited);
			if (id.drop)
			{
				return id.torn == null ? Collections.emptyList() : complete(id.torn, snapshot, fillAtMin, fillAtMax, quality);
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
			p.covers(id.covered);
			pending.put(snapshot.getId(), p);
		}
		if (p.trade != null)
		{
			snapshot = createdNoLater(snapshot, p.trade);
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
		List<LedgerRecord> found = Collections.emptyList();
		if (quality == Quality.LIVE && p.bufQuality == Quality.OFFLINE && p.trade != null)
		{
			// how a login found the order is a record of its own: when another PC has the order too, it tells that they are one
			found = flush(snapshot.getId());
			if (!p.trade.getId().equals(snapshot.getId()))
			{
				snapshot = snapshot.toBuilder().id(p.trade.getId()).createdAt(p.trade.getCreatedAt()).build();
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
			if (listener != null)
			{
				listener.filled(snapshot, p.nextSeq, snapshot.getFilledQty() - prevQty, fillAtMin, fillAtMax, quality);
			}
		}
		p.trade = snapshot;
		watched.add(snapshot.getId());
		List<LedgerRecord> out = Collections.emptyList();
		if (snapshot.getState() != TradeState.ACTIVE || snapshot.isBuy() && quality == Quality.OFFLINE && sold.contains(snapshot.getItemId()))
		{
			if (p.hasBufferedFill())
			{
				persist(); // killed between the trade's line and its fill's, the next start has the units from here (recover)
			}
			out = flush(snapshot.getId());
		}
		persist();
		if (!found.isEmpty())
		{
			List<LedgerRecord> all = new ArrayList<>(found);
			all.addAll(out);
			return all;
		}
		return out;
	}

	/**
	 * A recorded order says it has more units than its fills do: the client was killed between the two lines, or the second one was cut off
	 * when the PC went down. An offer that shows the order again is what is left of them: they are recorded, up to when the order's line
	 * was. Without this the offer would be taken for recorded, and they would never come.
	 */
	private List<LedgerRecord> complete(Journaled torn, TradeRecord seen, long atMin, long atMax, Quality quality) throws IOException
	{
		String id = torn.trade.getId();
		if (pending.containsKey(id))
		{
			return Collections.emptyList(); // open here: its next record has them
		}
		OfferSeen sight = new OfferSeen(seen.toBuilder().id(id).build(), atMin, atMax, quality, OfferSeen.Start.RUNNING);
		if (synced.fillsComing(id))
		{
			// (they can be on the next page, or are what the site's fills replaced, which sync records itself when it has them all)
			later(id, sight);
			return Collections.emptyList();
		}
		log.warn("trade {} was recorded with {} units and {} of them in its fills: the others are recorded now", id, torn.trade.getFilledQty(),
			torn.qty);
		store.health().count(StorageHealth.Event.FILLS_RECOVERED);
		Pending p = new Pending();
		p.trade = torn.trade;
		p.covers(torn);
		p.bufMax = torn.trade.getUpdatedAt();
		// (an offer with fewer units than that says when they weren't there yet)
		long from = Math.max(seen.getFilledQty() > torn.qty ? atMin : atMax, Math.max(torn.filledTo, torn.trade.getCreatedAt()));
		p.bufMin = Math.min(from, p.bufMax);
		p.bufQuality = quality;
		p.resync = true; // (sync can have brought them since that was read)
		pending.put(id, p);
		try
		{
			List<LedgerRecord> out = flush(id);
			if (p.resync)
			{
				later(id, sight);
			}
			else
			{
				this.torn.remove(id);
			}
			return out;
		}
		finally
		{
			pending.values().remove(p); // (it isn't what the slot shows now; a failed write is tried again with the offer)
		}
	}

	private void later(String id, OfferSeen sight) throws IOException
	{
		if (torn.putIfAbsent(id, sight) == null)
		{
			persist();
		}
	}

	/** {@link #observe} for an offer that is one of a recorded order under another id: only units its fills lack are new. */
	public void seenAgain(TradeRecord known, OfferSeen seen) throws IOException
	{
		Journaled j = journaled(known.getId(), known.getItemId());
		if (j.isTorn())
		{
			complete(j, seen.getTrade(), seen.getAtMin(), seen.getAtMax(), seen.getQuality());
		}
	}

	/**
	 * A sell order is there. The first time, every buy still buffered of the item, and of what it is made from, is journaled:
	 * units of a running buy can be collected and sold long before it ends, and their sale would find no buy until then. Later buys
	 * can't be in this order, so this is once per sell order, whatever fills.
	 *
	 * @param sell under the id the tracker gives it
	 */
	public void sellSeen(TradeRecord sell) throws IOException
	{
		if (sell.isBuy() || sells.contains(sell.getId()))
		{
			return;
		}
		Set<Integer> needed = new HashSet<>(partsOf.apply(sell.getItemId()));
		needed.add(sell.getItemId());
		boolean any = false;
		for (Pending p : new ArrayList<>(pending.values()))
		{
			if (p.trade.isBuy() && needed.contains(p.trade.getItemId()) && p.hasBufferedFill())
			{
				flush(p.trade.getId());
				any = true;
			}
		}
		if (any)
		{
			persist();
		}
		sells.add(sell.getId());
		sold.addAll(needed);
	}

	/** When the fills buffered of a trade are recorded: soon, but its records keep their distance. */
	private long dueAt(Pending p)
	{
		// its records are counted by their seq: a restart, or another PC, doesn't start over
		long gap = p.nextSeq == 0 ? 0 : p.nextSeq <= GAPS.length ? GAPS[p.nextSeq - 1] : flushIntervalMs;
		// (a record later than the fill after it: the clock was set back, or another PC's is ahead)
		long recordedAt = Math.min(p.recordedAt, p.firstBufferedAt);
		return Math.max(Math.max(p.firstBufferedAt + SOON, recordedAt + gap), p.retryAt);
	}

	/** Fills that were due couldn't be recorded, and are tried again. */
	public boolean failing()
	{
		return pending.values().stream().anyMatch(p -> p.retryAt > 0);
	}

	/** Flushes trades whose buffered fills are due ({@link #dueAt}). Often: nothing is read or written while none is. */
	public List<LedgerRecord> flushDue(long now) throws IOException
	{
		List<LedgerRecord> out = new ArrayList<>();
		Failures failures = new Failures();
		for (String id : new ArrayList<>(pending.keySet()))
		{
			Pending p = pending.get(id);
			if (p.hasBufferedFill() && now >= dueAt(p))
			{
				try
				{
					out.addAll(flush(id));
					p.recordedAt = now;
				}
				catch (IOException | RuntimeException e)
				{
					p.retryAt = now + RETRY;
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

	/**
	 * Lines of the order came with this pull, or the journal has fewer units of it than were written there: what is missing comes with the
	 * next pages, or after them.
	 */
	private boolean waits(Pending p, Journaled covered)
	{
		String id = p.trade.getId();
		boolean waits = synced.madeWay(id) || (p.resync || covered.isTorn() || covered.qty < p.journaledQty) && synced.fillsComing(id);
		// (whatever comes until then takes numbers)
		p.resync |= waits;
		return waits;
	}

	/** Lines of an order that is open here come from elsewhere: its next record goes after what the journal has by then. */
	public void journalChanges(String id)
	{
		Pending p = pending.get(id);
		if (p != null)
		{
			p.resync = true;
		}
	}

	/**
	 * Goes on with an open order from what the journal has of it now.
	 *
	 * @return false: there is nothing to record of it, or not yet
	 */
	private boolean follow(Pending p) throws IOException
	{
		TradeRecord other = null;
		Journaled covered = null;
		// (the other client can finish with the order in the middle of this: lines from after that, with an answer from before it, are another
		// order's)
		for (int i = 0; covered == null; i++)
		{
			Object asOf = synced.look();
			String as = synced.otherOrder(p.trade.getId());
			TradeRecord to = as == null ? null : journaled(as, p.trade.getItemId()).trade;
			if (to != null)
			{
				goesOnAs(p, to);
				persist(); // (killed after its first line under that id, which ends the note that says so, it would go on under the old one)
				other = to;
			}
			if (waits(p, journaled(p.trade.getId(), p.trade.getItemId())))
			{
				return false;
			}
			covered = goOnAsTheFirst(p);
			if (waits(p, covered))
			{
				return false;
			}
			if (synced.look() != asOf)
			{
				covered = null;
				p.resync = true;
				if (i == 8)
				{
					synced.keepsChanging();
					return false; // the next time
				}
			}
		}
		if (p.trade.getState() == TradeState.ACTIVE && covered.trade != null && covered.trade.getState() != TradeState.ACTIVE
			&& covered.qty >= p.trade.getFilledQty() && !covered.isTorn())
		{
			// it ended since this file was written (another PC finished it): the file's older state isn't put back
			pending.remove(p.trade.getId());
			return false;
		}
		if (covered.trade != null && covered.trade.getFilledQty() > p.trade.getFilledQty())
		{
			// it went on elsewhere since (a 1.x client's save was imported), or this client was killed before the fill's line
			if (covered.isTorn() && !p.hasBufferedFill())
			{
				p.bufMin = Math.min(Math.max(p.trade.getUpdatedAt(), covered.filledTo), covered.trade.getUpdatedAt());
				p.bufMax = covered.trade.getUpdatedAt();
				p.bufQuality = Quality.OFFLINE;
			}
			p.trade = covered.trade;
		}
		p.covers(covered); // (an unchanged trade isn't journaled again)
		if (other != null)
		{
			p.journaledLine = null; // (but this one is: it tells that nothing more comes under the first id)
		}
		p.resync = false;
		return true;
	}

	/** There is nothing to record of an order now. */
	private boolean holdsBack(Pending p) throws IOException
	{
		String id = p.trade.getId();
		boolean changed = synced.madeWay(id) || synced.otherOrder(id) != null;
		if (!changed && !p.resync && synced.fillsComing(id) && waits(p, journaled(id, p.trade.getItemId())))
		{
			return true;
		}
		// (that read what the client that syncs saved since)
		p.resync |= changed || synced.madeWay(id) || synced.otherOrder(id) != null;
		return p.resync && !follow(p);
	}

	private List<LedgerRecord> flush(String id) throws IOException
	{
		Pending p = pending.get(id);
		if (p == null || p.trade == null || holdsBack(p))
		{
			return Collections.emptyList();
		}
		id = p.trade.getId();
		TradeRecord t = p.trade;
		FillRecord fill = null;
		if (p.hasBufferedFill())
		{
			long a0 = p.bufMin == Long.MAX_VALUE ? t.getUpdatedAt() : p.bufMin;
			long a1 = p.bufMax == Long.MIN_VALUE ? t.getUpdatedAt() : p.bufMax;
			// (the money 1.x or another PC recorded can be an estimate, and more than the order has cost so far: a fill below 0
			// is no record, and the order would never be recorded again)
			fill = FillRecord.builder().tradeId(id).seq(p.nextSeq).account(t.getAccount()).itemId(t.getItemId())
				.buy(t.isBuy()).qty(t.getFilledQty() - p.journaledQty).spent(Math.max(0, t.getSpent() - p.journaledSpent))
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
				if (fill != null && listener != null)
				{
					listener.handedOn(fill);
				}
				store.append(batch);
			}
			catch (IOException | RuntimeException e)
			{
				// nothing is dropped: the trade and its buffered fills stay in memory (and slots.json) for the next try
				p.resync = true;
				throw e;
			}
			catch (Error e)
			{
				// the same, and an ordinary failure for whoever tries again
				p.resync = true;
				throw new IOException("writing trade " + id, e);
			}
		}
		if (fill != null)
		{
			p.nextSeq++;
			p.recordedAt = Math.max(p.recordedAt, fill.getAtMax());
		}
		p.retryAt = 0;
		p.journaledQty = t.getFilledQty();
		p.journaledSpent = Math.max(p.journaledSpent, t.getSpent());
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

	/** {@code slots.json} holds fills that never reached the journal (its player crashed). */
	public static boolean leftBuffered(FactLog log)
	{
		byte[] data;
		try
		{
			data = log.readFile(FILE);
		}
		catch (IOException e)
		{
			return false;
		}
		return data != null && new String(data, StandardCharsets.UTF_8).contains("\"a0\"");
	}

	/** Units of running buys that aren't journaled yet, by item. */
	public Map<Integer, Long> bufferedBuys()
	{
		Map<Integer, Long> out = new HashMap<>();
		for (Pending p : pending.values())
		{
			if (p.trade.isBuy() && p.hasBufferedFill())
			{
				out.merge(p.trade.getItemId(), p.trade.getFilledQty() - p.journaledQty, Long::sum);
			}
		}
		return out;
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
	 * What the offer shows is the order its id was given to ({@link SameOrder#underItsId}), or something known of it: open, or
	 * recorded before. False for an id nothing was recorded under, and for one whose order had ended
	 * ({@link #hasRecorded} tells them apart).
	 */
	public boolean knows(OfferSeen seen, Supplier<List<TradeRecord>> elsewhere, boolean waited) throws IOException
	{
		TradeRecord t = seen.getTrade();
		// (not the first look after a login: what an earlier session left in a file was recorded in this one too)
		boolean here = watched.contains(t.getId()) && seen.getQuality() != Quality.OFFLINE;
		if (seen.getUnfilledAt() != null && !here)
		{
			// a 1.x client went on with the order the tracker saw start, and the import recorded that under its id; then the same
			// offer was placed again, and the tracker, which saw both with nothing filled, took it for the first
			long filled = journaled(t.getId(), t.getItemId()).filledAt;
			if (filled > 0 && SameOrder.placedAfter(seen.getUnfilledAt(), filled))
			{
				return false;
			}
		}
		Pending p = pending.get(t.getId());
		if (p != null && isOpenOrder(p, t, seen.getAtMax(), waited))
		{
			return here || after(p.trade, seen, elsewhere.get(), waited) == null;
		}
		if (activeContinuation(t) != null)
		{
			return true;
		}
		lookedUp = journaledFamily(t.getId(), t.getItemId(), true);
		lookedUpId = t.getId();
		TradeRecord known = null;
		for (Journaled j : lookedUp.values())
		{
			if (j.trade != null && is(j, t, seen.getAtMax(), seen.getQuality(), waited) != SameOrder.Is.ANOTHER)
			{
				known = j.trade;
			}
		}
		if (known == null)
		{
			return false;
		}
		return waited && seen.getAtMax() <= known.getUpdatedAt() || after(known, seen, elsewhere.get(), waited) == null;
	}

	/**
	 * A slot holds one order at a time: the newest order recorded in it after {@code known} was there, or null. The slot can't
	 * show {@code known} any more then. {@code slots}: the journal's orders by slot, finished ones too.
	 */
	private TradeRecord after(TradeRecord known, OfferSeen seen, List<TradeRecord> slots, boolean waited) throws IOException
	{
		// an open one was still there when it was last seen; when it ended the next one can have been there already (but not when its
		// first units were seen, and this PC can have placed it long before that)
		long since = known.getState() == TradeState.ACTIVE ? known.getUpdatedAt() : Math.max(known.getCreatedAt(), filledAt(known));
		return since(seen.getTrade().getSlot(), known.getId(), since, slots, waited ? seen.getAtMax() : Long.MAX_VALUE);
	}

	/** {@link #newest}; else one this PC placed before that, whose first units were seen after it: another PC had one there in between. */
	private TradeRecord since(Integer slot, String except, long since, List<TradeRecord> slots, long until) throws IOException
	{
		TradeRecord out = newest(slot, except, since, slots, until);
		Map<Integer, Map<String, Long>> filled = new HashMap<>(); // (each item read once: a slot can have had hundreds of its orders)
		for (int i = 0; out == null && i < slots.size(); i++)
		{
			TradeRecord t = slots.get(i);
			if (slot != null && slot.equals(t.getSlot()) && !t.isDeleted() && !t.getId().equals(except) && t.getCreatedAt() <= since
				&& t.getUpdatedAt() > since)
			{
				if (!filled.containsKey(t.getItemId()))
				{
					filled.put(t.getItemId(), firstFills(t.getItemId()));
				}
				long at = filledAt(t, filled.get(t.getItemId()).getOrDefault(t.getId(), 0L));
				out = at > since && at <= until ? t : null;
			}
		}
		return out;
	}

	/** When the first fill of an order was known at the latest; when it was created, if nothing says. */
	private long filledAt(TradeRecord t) throws IOException
	{
		return filledAt(t, journaled(t.getId(), t.getItemId()).filledAt);
	}

	private long filledAt(TradeRecord t, long journaled)
	{
		long at = journaled;
		Pending p = pending.get(t.getId());
		if (at == 0 && p != null && p.hasBufferedFill())
		{
			at = p.bufMax;
		}
		return at == 0 ? t.getCreatedAt() : at;
	}

	/**
	 * The order a login a moment ago took for over because its slot looked empty, when the slot shows it after all: an offer nobody
	 * saw start in front of the client was there at the login, and only came late, or at the next login. Else null.
	 */
	public TradeRecord endedByLogin(OfferSeen seen, List<TradeRecord> slots) throws IOException
	{
		TradeRecord s = seen.getTrade();
		if (seen.getStart() != OfferSeen.Start.RUNNING || seen.placedAt() != null)
		{
			return null;
		}
		Map<String, TradeRecord> trades = null;
		for (TradeRecord t : slots)
		{
			if (s.getSlot().equals(t.getSlot()) && SameOrder.fits(SameOrder.of(t), SameOrder.of(s)))
			{
				if (trades == null)
				{
					trades = tradesOf(s.getItemId()); // (read once: who flips one item at one price has hundreds of equal orders in a slot)
				}
				TradeRecord now = trades.get(t.getId());
				// (ended unseen: updated at the login that found the slot without it)
				if (now != null && !now.isDeleted() && unobserved(now) && SameOrder.cameLate(now.getUpdatedAt(), seen.getAtMax())
					&& SameOrder.fits(SameOrder.of(now), SameOrder.of(s))
					&& after(now, seen, slots, false) == null)
				{
					return now;
				}
			}
		}
		return null;
	}

	private static TradeRecord newest(Integer slot, String except, long since, List<TradeRecord> slots, long until)
	{
		TradeRecord out = null;
		for (TradeRecord t : slots)
		{
			if (slot != null && slot.equals(t.getSlot()) && !t.isDeleted() && !t.getId().equals(except) && t.getCreatedAt() > since
				&& t.getCreatedAt() <= until && (out == null || t.getCreatedAt() > out.getCreatedAt()))
			{
				out = t;
			}
		}
		return out;
	}

	/**
	 * The finished order that is recorded last in the slot, when the offer is its end shown again until it is collected; else
	 * null. For an offer whose id tells nothing.
	 */
	public TradeRecord finishedAlready(OfferSeen seen, List<TradeRecord> slots, boolean waited) throws IOException
	{
		TradeRecord t = newest(seen.getTrade().getSlot(), null, 0, slots, waited ? seen.getAtMax() : Long.MAX_VALUE);
		if (t == null || SameOrder.placedAfter(seen.placedAt(), filledAt(t)))
		{
			return null;
		}
		Journaled j = journaled(t.getId(), t.getItemId());
		TradeRecord now = j.trade;
		return now != null && now.getState() != TradeState.ACTIVE
			&& is(j, seen.getTrade(), seen.getAtMax(), seen.getQuality(), waited) == SameOrder.Is.KNOWN ? now : null;
	}

	/**
	 * A sight that waited in a file while somebody went on with the order: the one that was in the slot then, as far as is recorded,
	 * or the next one after it, when nobody saw that one start (it had fills when it was first seen); and it can be it further along.
	 * Else null.
	 */
	public TradeRecord recordedSince(OfferSeen seen, List<TradeRecord> slots) throws IOException
	{
		TradeRecord s = seen.getTrade();
		TradeRecord next = null;
		for (TradeRecord t : slots)
		{
			if (!s.getSlot().equals(t.getSlot()) || t.isDeleted())
			{
				continue;
			}
			if (t.getCreatedAt() <= seen.getAtMax() && t.getUpdatedAt() > seen.getAtMax() && SameOrder.fits(SameOrder.of(s), SameOrder.of(t))
				&& SameOrder.endsOnce(SameOrder.of(s), s.getState() != TradeState.ACTIVE, seen.getAtMax(), SameOrder.of(t),
					t.getState() == TradeState.ACTIVE, t.getUpdatedAt()))
			{
				return t;
			}
			if (t.getCreatedAt() > seen.getAtMax() && (next == null || t.getCreatedAt() < next.getCreatedAt()))
			{
				next = t;
			}
		}
		if (next == null)
		{
			return null;
		}
		Journaled j = journaled(next.getId(), next.getItemId());
		return j.trade != null && j.filledAt > 0 && j.filledFrom <= next.getCreatedAt() && SameOrder.fits(SameOrder.of(s), SameOrder.of(j.trade)) ? j.trade : null;
	}

	/** The open order of this id shows nothing new. */
	public boolean unchanged(TradeRecord t)
	{
		Pending p = pending.get(t.getId());
		return p != null && p.trade.getFilledQty() == t.getFilledQty() && p.trade.getSpent() == t.getSpent()
			&& p.trade.getState() == t.getState();
	}

	/** When the last order recorded under this id, or under one made from it, was last seen. */
	public long lastSeen(TradeRecord t) throws IOException
	{
		Map<String, Journaled> family = t.getId().equals(lookedUpId) ? lookedUp : journaledFamily(t.getId(), t.getItemId(), true);
		return family.values().stream().filter(j -> j.trade != null).mapToLong(j -> j.trade.getUpdatedAt()).max().orElse(0);
	}

	/** Something is recorded under this id, or under one made from it. */
	public boolean hasRecorded(TradeRecord t) throws IOException
	{
		Map<String, Journaled> family = t.getId().equals(lookedUpId) ? lookedUp : journaledFamily(t.getId(), t.getItemId(), true);
		return pending.containsKey(t.getId()) || family.values().stream().anyMatch(j -> j.trade != null && !takenForOver(j.trade));
	}

	/**
	 * Nothing is recorded under this id, but the journal has an order that came into the slot after the tracker last saw this one:
	 * that was this one, gone on elsewhere under another id, or what followed it. Either way the slot doesn't show it any more
	 * once that one ended.
	 */
	public static boolean isPast(OfferSeen seen, List<TradeRecord> slots, boolean waited)
	{
		TradeRecord t = seen.getTrade();
		long since = seen.placedAt() == null ? t.getCreatedAt() : seen.placedAt();
		return newest(t.getSlot(), t.getId(), since, slots, waited ? seen.getAtMax() : Long.MAX_VALUE) != null;
	}

	/** An id of its own for another order that came under a recorded order's id. */
	public String anotherId(TradeRecord t) throws IOException
	{
		Set<String> taken = new HashSet<>(pending.keySet());
		taken.addAll(journaledFamily(t.getId(), t.getItemId(), true).keySet());
		String fresh = freshId(t, taken);
		log.info("account {}: the order of id {} had ended; the one in slot {} now is recorded as {}", store.accountHash(),
			t.getId(), t.getSlot(), fresh);
		return fresh;
	}

	private SameOrder.Is is(Journaled j, TradeRecord s, long at, Quality q, boolean waited) throws IOException
	{
		TradeRecord known = j.trade;
		if (known.copyOf() != null)
		{
			// (deleted for the other PC's record of it: what the player thinks of the order is said there)
			TradeRecord first = journaled(known.copyOf(), known.getItemId()).trade;
			if (first != null && first.isDeleted() && first.copyOf() == null && first.getState() == TradeState.ACTIVE)
			{
				return SameOrder.Is.KNOWN;
			}
		}
		boolean later = waited ? at > known.getUpdatedAt() : at != known.getUpdatedAt();
		// (the site keeps the mark of an end that was guessed; one that came with units was seen)
		return SameOrder.underItsId(known, unobserved(known) && j.filledTo < known.getUpdatedAt(), s, at, later, q != Quality.OFFLINE);
	}

	/** An open order and a sight under its id: further along, or an older one that waited. */
	private static boolean isOpenOrder(Pending p, TradeRecord s, long at, boolean waited)
	{
		SameOrder.Seen open = SameOrder.of(p.trade), seen = SameOrder.of(s);
		boolean older = waited && at < p.trade.getUpdatedAt();
		return (SameOrder.fits(open, seen) || SameOrder.fits(seen, open)) && (!older || SameOrder.endsOnce(seen, s.getState() != TradeState.ACTIVE, at,
			open, p.trade.getState() == TradeState.ACTIVE, p.trade.getUpdatedAt()));
	}

	/**
	 * The open order of the offer's slot that it can be ({@link SameOrder}), known from now on, or null. {@code elsewhere}:
	 * what the journal has by slot, also what this player didn't record itself (a 1.x client's orders, saved into the v1 file
	 * and imported, or another PC's, synced). It can be behind what is recorded, so the journal is read again: an order that
	 * ended is never taken up.
	 */
	public TradeRecord openOrder(OfferSeen seen, List<TradeRecord> elsewhere, boolean waited) throws IOException
	{
		TradeRecord match = fitting(seen, elsewhere, waited);
		if (match != null && !pending.containsKey(match.getId()))
		{
			adopt(match);
		}
		return match;
	}

	private TradeRecord fitting(OfferSeen seen, List<TradeRecord> elsewhere, boolean waited) throws IOException
	{
		TradeRecord offer = seen.getTrade();
		if (offer.getSlot() == null)
		{
			return null;
		}
		SameOrder.Seen now = SameOrder.of(offer);
		TradeRecord match = null;
		for (TradeRecord t : openIn(offer.getSlot(), elsewhere))
		{
			// (one recorded before its first fill, from a 1.x file, holds no units: whatever fits goes on with it)
			if (SameOrder.fits(SameOrder.of(t), now)
				&& (t.getFilledQty() == 0 || !SameOrder.placedAfter(seen.placedAt(), filledAt(t)))
				&& !(waited && t.getCreatedAt() > seen.getAtMax()) && after(t, seen, elsewhere, waited) == null
				&& (match == null || t.getUpdatedAt() > match.getUpdatedAt()))
			{
				match = t;
			}
		}
		return match;
	}

	/** The orders open in a slot as far as is recorded: this player's, and the journal's others, as they are now. */
	private List<TradeRecord> openIn(int slot, List<TradeRecord> elsewhere) throws IOException
	{
		List<TradeRecord> out = new ArrayList<>();
		for (Pending p : pending.values())
		{
			if (p.trade.getSlot() != null && p.trade.getSlot() == slot && p.trade.getState() == TradeState.ACTIVE && !p.trade.isDeleted())
			{
				out.add(p.trade);
			}
		}
		for (TradeRecord t : elsewhere)
		{
			if (t.getState() == TradeState.ACTIVE && t.getSlot() != null && t.getSlot() == slot && !pending.containsKey(t.getId()))
			{
				Journaled j = journaled(t.getId(), t.getItemId());
				if (j.trade != null && j.trade.getState() == TradeState.ACTIVE && !j.trade.isDeleted())
				{
					out.add(j.trade);
				}
			}
		}
		return out;
	}

	private void adopt(TradeRecord t) throws IOException
	{
		Pending p = new Pending();
		p.trade = t;
		p.covers(journaled(t.getId(), t.getItemId()));
		pending.put(t.getId(), p);
	}

	/**
	 * Another order is in the slot now ({@code except}, null: none): what was open there ended while nobody watched. It is
	 * closed with what is known of it, flagged {@value #UNOBSERVED} (it opens again if it shows after all).
	 *
	 * @param waited the other order was seen at {@code at} but waited since: what is known from after that came later in the slot
	 */
	public void endOthers(int slot, String except, List<TradeRecord> elsewhere, long at, boolean waited) throws IOException
	{
		for (TradeRecord t : openIn(slot, elsewhere))
		{
			if (!t.getId().equals(except) && !(waited && t.getUpdatedAt() > at))
			{
				endUnseen(t, at, at);
			}
		}
	}

	/**
	 * An order that a login ended with nothing filled: whether another one was in the slot, and which PC saw this one run, it doesn't say. It
	 * is as if it hadn't been recorded, until the PC that has it sees more of it.
	 */
	private static boolean takenForOver(TradeRecord t)
	{
		return t.getFilledQty() == 0 && t.getState() != TradeState.ACTIVE && SameOrder.guessed(t);
	}

	/** The orders of the slots that tell which one an offer is. */
	public static List<TradeRecord> withoutTakenForOver(List<TradeRecord> slots)
	{
		return slots.stream().filter(t -> !takenForOver(t)).collect(java.util.stream.Collectors.toList());
	}

	/**
	 * The player leaves a slot with an order that has nothing filled ({@code running}), or without one (null): it is recorded, unless one
	 * that can be it is, and the others with nothing filled that are open there ended.
	 */
	public void unfilled(int slot, TradeRecord running, List<TradeRecord> elsewhere, long at) throws IOException
	{
		boolean known = false;
		for (TradeRecord t : openIn(slot, elsewhere))
		{
			if (running != null && SameOrder.fits(SameOrder.of(t), SameOrder.of(running)))
			{
				known = true;
			}
			else if (t.getFilledQty() == 0)
			{
				endUnseen(t, at, at);
			}
		}
		// (a login takes one for over when its slot loads late. The site keeps an end, and whoever has it goes on with it once it shows more: one
		// more line of it, under this id or another, would be one more order)
		TradeRecord last = running == null ? null : newest(slot, null, 0, elsewhere, Long.MAX_VALUE);
		if (running != null && !known && !(last != null && takenForOver(last) && SameOrder.alike(last, running)) && !hasRecorded(running))
		{
			observe(running, at, at, Quality.LIVE, false);
			flush(running.getId());
		}
	}

	private List<LedgerRecord> endUnseen(TradeRecord t, long lastWatched, long at) throws IOException
	{
		Journaled j = journaled(t.getId(), t.getItemId());
		if (j.trade != null && j.trade.getState() != TradeState.ACTIVE)
		{
			// it ended, and somebody saw how (another PC, whose lines came since): nothing to guess
			pending.remove(t.getId());
			return Collections.emptyList();
		}
		if (!pending.containsKey(t.getId()))
		{
			adopt(t);
		}
		log.info("account {}: the order open in slot {} (trade {}) ended unseen", store.accountHash(), t.getSlot(), t.getId());
		com.google.gson.JsonObject extra = t.getExtra() == null ? new com.google.gson.JsonObject()
			: new JsonParser().parse(t.getExtra()).getAsJsonObject();
		extra.addProperty(UNOBSERVED, 1);
		return observe(t.toBuilder().state(TradeState.CANCELLED).updatedAt(Math.max(t.getUpdatedAt(), at)).extra(extra.toString()).build(),
			lastWatched, at, Quality.OFFLINE);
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
		if (!torn.isEmpty())
		{
			o.add("torn", OfferSeen.toJson(new ArrayList<>(torn.values())));
		}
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
	public List<LedgerRecord> recover() throws IOException
	{
		load();
		return catchUp();
	}

	@SuppressWarnings("deprecation")
	private void load() throws IOException
	{
		pending.clear();
		torn.clear();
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
						p.resync = true; // (some of its lines can have come from elsewhere since this was written, and more be on their way)
						if (j.has("a0"))
						{
							p.bufMin = j.get("a0").getAsLong();
							p.bufMax = j.get("a1").getAsLong();
							p.bufQuality = Quality.fromWire(j.get("ql").getAsString());
							p.firstBufferedAt = j.get("fb").getAsLong();
						}
						pending.put(p.trade.getId(), p);
					}
					if (o.has("torn"))
					{
						OfferSeen.fromJson(o.getAsJsonArray("torn")).forEach(s -> torn.put(s.getTrade().getId(), s));
					}
					fromFile = true;
				}
			}
			catch (RuntimeException e)
			{
				log.warn("slots.json of account {} is unreadable; rebuilding from the journal", store.accountHash(), e);
				store.health().count(StorageHealth.Event.STATE_UNREADABLE);
				pending.clear();
				torn.clear();
			}
		}
		if (!fromFile)
		{
			rebuildFromJournal();
		}
	}

	/** {@link #goesOnAs} for an order that nobody has open: in what the last session left. */
	public void leftGoesOnAs(String id, TradeRecord as) throws IOException
	{
		load();
		if (!pending.containsKey(as.getId())) // (its file was lost: this is what the journal has open)
		{
			goesOnAs(id, as);
		}
	}

	/**
	 * The open orders as the journal has them now: at the start of a session, and when lines of the same orders came from
	 * elsewhere since (another PC's, by sync). What is buffered beyond that is journaled.
	 *
	 * @return the records journaled
	 */
	public List<LedgerRecord> catchUp() throws IOException
	{
		// the journal is the truth for what is covered: a crash between the append and slots.json can't double-count
		List<LedgerRecord> out = new ArrayList<>();
		Failures failures = new Failures();
		for (Pending p : new ArrayList<>(pending.values()))
		{
			try
			{
				if (!follow(p))
				{
					continue;
				}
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
		for (OfferSeen s : new ArrayList<>(torn.values()))
		{
			String id = s.getTrade().getId();
			try
			{
				if (!synced.fillsComing(id))
				{
					Journaled j = journaled(id, s.getTrade().getItemId());
					if (j.isTorn() && !pending.containsKey(id))
					{
						out.addAll(complete(j, s.getTrade(), s.getAtMin(), s.getAtMax(), s.getQuality())); // (it can have to wait again)
					}
					else
					{
						torn.remove(id);
					}
				}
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

	/** A line of the journal that this player's open orders have to know of: it didn't write it. */
	public boolean isNews(LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			return ((TradeRecord) r).copyOf() != null && pending.containsKey(((TradeRecord) r).getId());
		}
		Pending p = r instanceof FillRecord ? pending.get(((FillRecord) r).getTradeId()) : null;
		return p != null && ((FillRecord) r).getSeq() >= p.nextSeq;
	}

	/** What the journal has of an open order. Two PCs can have recorded it: then it goes on as the trade that has its units. */
	private Journaled goOnAsTheFirst(Pending p) throws IOException
	{
		Journaled j = journaled(p.trade.getId(), p.trade.getItemId());
		for (int i = 0; i < 16 && j.trade != null && j.trade.copyOf() != null; i++)
		{
			Journaled first = journaled(j.trade.copyOf(), p.trade.getItemId());
			if (first.trade == null)
			{
				break;
			}
			if (SameOrder.ended(first.trade) && p.trade.getFilledQty() > Math.max(first.qty, first.trade.getFilledQty()))
			{
				// that one is over, and a login just found more in the slot: another order just like it
				long at = p.bufMax == Long.MIN_VALUE ? p.trade.getUpdatedAt() : p.bufMax;
				goesOnAs(p, p.trade.toBuilder().id(anotherId(p.trade.getId(), at)).createdAt(at).ticksToFirstFill(null).build());
				return new Journaled();
			}
			goesOnAs(p, first.trade);
			j = first;
		}
		return j;
	}

	/** The order open here under this id is recorded as another trade from now on. */
	public void goesOnAs(String id, TradeRecord as) throws IOException
	{
		Pending p = pending.get(id);
		if (p != null)
		{
			goesOnAs(p, as);
			persist();
		}
	}

	private void goesOnAs(Pending p, TradeRecord t) throws IOException
	{
		String id = p.trade.getId(), as = t.getId();
		log.info("account {}: trade {} goes on as {}", store.accountHash(), id, as);
		if (listener != null)
		{
			listener.goesOnAs(id, as);
		}
		pending.remove(id);
		p.trade = p.trade.toBuilder().id(as).createdAt(t.getCreatedAt()).ticksToFirstFill(t.getTicksToFirstFill()).build();
		pending.put(as, p);
		watched.add(as);
	}

	/** What the journal holds of one trade: its fills' Σq, Σsp and next seq, and its last trade line. */
	private static final class Journaled
	{
		long qty;
		long spent;
		int nextSeq;
		/** When the first fill was known at the latest, 0: none. */
		long filledAt;
		/** {@link SameOrder#filledFrom} of that fill. */
		long filledFrom;
		/** When the last fill record came in, 0: none. */
		long recordedAt;
		String tradeLine;
		/** The last trade line under this id. */
		TradeRecord trade;
		/** The most units a trade line written here says. */
		long own;
		/** When the last fill was known. */
		long filledTo;

		/** The trade's line has units that none of its fills has. Not when another PC's line says so: the site sends its fills too. */
		boolean isTorn()
		{
			return trade != null && own >= trade.getFilledQty() && own > qty;
		}
	}

	/** The item's trades as last recorded, by id. */
	private Map<String, TradeRecord> tradesOf(int itemId) throws IOException
	{
		Map<String, TradeRecord> out = new HashMap<>();
		store.loadItem(itemId, e ->
		{
			if (e.getRecord() instanceof TradeRecord)
			{
				out.put(((TradeRecord) e.getRecord()).getId(), (TradeRecord) e.getRecord());
			}
		});
		return out;
	}

	/** When the first fill of each of the item's trades was known at the latest, by trade id. */
	private Map<String, Long> firstFills(int itemId) throws IOException
	{
		Map<String, Long> out = new HashMap<>();
		store.loadItem(itemId, e ->
		{
			if (e.getRecord() instanceof FillRecord)
			{
				out.merge(((FillRecord) e.getRecord()).getTradeId(), ((FillRecord) e.getRecord()).getAtMax(), Math::min);
			}
		});
		return out;
	}

	private Journaled journaled(String tradeId, int itemId) throws IOException
	{
		Journaled j = journaledFamily(tradeId, itemId, false).get(tradeId);
		return j == null ? new Journaled() : j;
	}

	/**
	 * What the journal holds of a trade id, and (with {@code family}) of the ids made from it
	 * ({@code <id>.<suffix>}, see {@link #identify}). Fills are counted once per seq, the first line winning,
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
					j.own = e.isRemote() ? j.own : Math.max(j.own, t.getFilledQty());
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
					j.recordedAt = Math.max(j.recordedAt, e.getArrivedAt());
					j.filledTo = Math.max(j.filledTo, f.getAtMax());
					if (j.filledAt == 0 || f.getAtMax() < j.filledAt)
					{
						j.filledAt = f.getAtMax();
						j.filledFrom = SameOrder.filledFrom(f);
					}
				}
			}
		});
		// (the order one of them was goes on under the other id)
		if (out.values().stream().anyMatch(j -> j.trade != null && !takenForOver(j.trade)))
		{
			out.values().removeIf(j -> j.trade != null && takenForOver(j.trade));
		}
		return out;
	}

	/** Separates a trade id from the suffix of the ids made from it. */
	public static final String ALIAS_SEPARATOR = ".";

	/** How a snapshot seen for the first time maps onto the journal. */
	private static final class Identity
	{
		TradeRecord snapshot;
		Journaled covered = new Journaled();
		/** A finished trade observed again: nothing to record, and a finished trade is never rewritten. */
		boolean drop;
		/** That trade, when fills of it are missing ({@link #complete}). */
		Journaled torn;
	}

	/** An order keeps when it was created: a later sight of it may only know when it was seen again. */
	private static TradeRecord createdNoLater(TradeRecord s, TradeRecord known)
	{
		return known.getCreatedAt() > 0 && known.getCreatedAt() < s.getCreatedAt()
			? s.toBuilder().createdAt(known.getCreatedAt()).build() : s;
	}

	/** An active trade recorded under an id made from this one ({@code <id>....}, see {@link #identify}), continued by it. */
	private Pending activeContinuation(TradeRecord s)
	{
		String prefix = s.getId() + ALIAS_SEPARATOR;
		Pending match = null;
		for (Pending p : pending.values())
		{
			if (p.trade != null && p.trade.getId().startsWith(prefix) && SameOrder.fits(SameOrder.of(p.trade), SameOrder.of(s)))
			{
				match = p;
			}
		}
		return match;
	}

	/**
	 * First sight of an id in this session: what the journal has under it (and the ids made from it) decides, by
	 * {@link SameOrder#underItsId}. Nothing: a new order, recorded under its id. The order itself: what it has journaled
	 * counts once. Something known of it: nothing new. Another order: a trade of its own, {@code <id>.<base36 time>}.
	 */
	private Identity identify(TradeRecord s, long at, Quality quality, boolean waited) throws IOException
	{
		Identity out = new Identity();
		out.snapshot = s;
		// asked just before (knows): the item's whole history is read once per new order
		Map<String, Journaled> family = s.getId().equals(lookedUpId) ? lookedUp : journaledFamily(s.getId(), s.getItemId(), true);
		lookedUpId = null;
		lookedUp = null;
		boolean used = false;
		for (Journaled j : family.values())
		{
			TradeRecord known = j.trade;
			if (known == null)
			{
				continue; // fills without a trade line: nothing to compare with
			}
			used = true;
			SameOrder.Is is = is(j, s, at, quality, waited);
			if (is == SameOrder.Is.IT)
			{
				out.snapshot = createdNoLater(s.toBuilder().id(known.getId()).build(), known);
				out.covered = j;
				out.drop = false;
				return out;
			}
			if (is == SameOrder.Is.KNOWN)
			{
				out.drop = true;
				out.torn = j.isTorn() ? j : null;
			}
		}
		if (out.drop)
		{
			return out;
		}
		if (!used)
		{
			Journaled same = family.get(s.getId());
			out.covered = same == null ? new Journaled() : same;
			return out;
		}
		String fresh = freshId(s, family.keySet());
		log.info("trade id {} can't be used for the order in slot {}: recorded as {}", s.getId(), s.getSlot(), fresh);
		out.snapshot = s.toBuilder().id(fresh).build();
		return out;
	}

	private static boolean unobserved(TradeRecord t)
	{
		return SameOrder.guessed(t);
	}

	/** The id of another order that came under this one. */
	public static String anotherId(String id, long at)
	{
		return id + ALIAS_SEPARATOR + Long.toString(Math.max(0, at), 36);
	}

	private static String freshId(TradeRecord s, Set<String> taken)
	{
		String base = anotherId(s.getId(), s.getCreatedAt() > 0 ? s.getCreatedAt() : s.getUpdatedAt());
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

	public List<LedgerRecord> reconcileLogin(List<SlotSnapshot> slots, long lastLogoutAt, long loginAt) throws IOException
	{
		return reconcileLogin(slots, Collections.emptyList(), lastLogoutAt, loginAt);
	}

	/**
	 * Applies what the GE shows after a login to the open orders (this player's, and {@code elsewhere}'s:
	 * {@link #openOrder}). An order its slot still shows has what filled meanwhile as an {@code offline} fill
	 * {@code [lastLogoutAt, loginAt]}, finished ones flushed at once; one whose slot shows another order, or nothing, ended
	 * unseen ({@link #endOthers}).
	 *
	 * @return the records journaled
	 */
	public List<LedgerRecord> reconcileLogin(List<SlotSnapshot> slots, List<TradeRecord> elsewhere, long lastLogoutAt, long loginAt)
		throws IOException
	{
		List<LedgerRecord> out = new ArrayList<>();
		Set<Integer> read = new HashSet<>();
		for (SlotSnapshot s : slots)
		{
			read.add(s.getSlot());
			List<TradeRecord> open = openIn(s.getSlot(), elsewhere);
			// recorded since that login: these slots are older than what is known (they waited for the player lease, or in
			// another client's pending file) and would end a running order
			open.removeIf(t -> t.getUpdatedAt() > loginAt);
			TradeRecord shown = null;
			for (TradeRecord t : open)
			{
				if (!s.isEmpty() && SameOrder.fits(SameOrder.of(t), s.seen())
					&& since(s.getSlot(), t.getId(), t.getUpdatedAt(), elsewhere, loginAt) == null
					&& (shown == null || t.getUpdatedAt() > shown.getUpdatedAt()))
				{
					shown = t;
				}
			}
			for (TradeRecord t : open)
			{
				if (t != shown)
				{
					out.addAll(endUnseen(t, lastLogoutAt, loginAt));
				}
			}
			if (shown != null && (s.getFilledQty() > shown.getFilledQty() || s.isFinished()))
			{
				if (!pending.containsKey(shown.getId()))
				{
					adopt(shown);
				}
				TradeState st = !s.isFinished() ? TradeState.ACTIVE : s.isCancelled() ? TradeState.CANCELLED : TradeState.COMPLETE;
				TradeRecord updated = shown.toBuilder().filledQty(s.getFilledQty()).spent(s.getSpent()).state(st)
					.updatedAt(Math.max(shown.getUpdatedAt(), loginAt))
					.ticksToFirstFill(shown.getFilledQty() == 0 ? null : shown.getTicksToFirstFill()).build();
				out.addAll(observe(updated, Math.min(lastLogoutAt, loginAt), loginAt, Quality.OFFLINE));
				// journal the offline part now, so live fills after login keep their own exact range and quality
				out.addAll(flush(shown.getId()));
			}
		}
		for (Pending p : new ArrayList<>(pending.values()))
		{
			// a slot the GE didn't show at all
			if (p.trade.getSlot() != null && !read.contains(p.trade.getSlot()) && p.trade.getUpdatedAt() <= loginAt)
			{
				out.addAll(endUnseen(p.trade, lastLogoutAt, loginAt));
			}
		}
		persist();
		return out;
	}
}
