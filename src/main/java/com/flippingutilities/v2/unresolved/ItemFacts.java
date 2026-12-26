package com.flippingutilities.v2.unresolved;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One item's history for one account's cluster (its group), as the detectors read it: trades, buy and sell fills in
 * order, which sold units no transaction covers (missing buys), and which transaction covers the rest. Built from
 * {@link LedgerEngine#itemHistory} and dropped after the item is scanned: detectors never hold the whole ledger.
 */
final class ItemFacts
{
	final int itemId;
	final Map<String, TradeRecord> trades = new LinkedHashMap<>();
	/** Trades a delete/include decision overrides: trade id -> usable (the ledger honours the latest active one). */
	private final Map<String, Boolean> tradeOverride = new HashMap<>();
	/** Usable buy fills (trade neither deleted nor excluded), by order time. */
	final List<Fill> buys = new ArrayList<>();
	/** Usable sell fills, by order time. */
	final List<Fill> sells = new ArrayList<>();
	final Map<String, Fill> fills = new HashMap<>();
	/** Everything recorded of the item's orders that were in a slot, also of deleted ones and copies: fills by number. */
	final Map<String, java.util.TreeMap<Integer, FillRecord>> recorded = new LinkedHashMap<>();
	/** The accounts that share their lots with the one loaded (its group). */
	Set<String> group = java.util.Collections.emptySet();
	/** Sales that are as 1.x had them. */
	private final java.util.Set<String> keptSales;
	/** A purchase was deleted: the item isn't one that was made. */
	private boolean deletedPurchase;
	/** Inflow movements that aren't the engine's (opening stock, produced, gifts...). */
	int userInflows;
	/** When units first came in other than by a buy, also the engine's (made, or from another account), per account. */
	private final Map<String, Long> firstInflow = new HashMap<>();
	/** Units of buys the user keeps or invests, by fill: {from, to, since when}. */
	private final Map<String, List<long[]>> aside = new HashMap<>();
	/** Some units went to a pool in a way {@link #aside} doesn't tell: back to Flip stock, or by a reverse flip. */
	private boolean poolsUnclear;
	/** Active transactions covering units of a source of this item: ref -> [from, to, tx index]. */
	private final Map<String, List<Cover>> covers = new HashMap<>();
	final List<TransactionRecord> transactions;
	private List<BuyOrder> buyOrders;
	private long[] buyTimes = new long[0];
	private long[] buyQtyPrefix = new long[]{0};
	private long[] buySpentPrefix = new long[]{0};

	static final class Fill
	{
		final FillRecord f;
		final TradeRecord trade;
		final long orderTime;

		Fill(FillRecord f, TradeRecord trade)
		{
			this.f = f;
			this.trade = trade;
			this.orderTime = f.orderTime();
		}

		String ref()
		{
			return f.ref();
		}

		String account()
		{
			return f.getAccount();
		}

		long unit()
		{
			return f.getQty() == 0 ? 0 : f.getSpent() / f.getQty();
		}

		boolean legacy()
		{
			return f.getQuality() == Quality.LEGACY;
		}

		/** When the order was placed: the trade's createdAt, else the fill's first time. */
		long placedAt()
		{
			return trade != null && trade.getCreatedAt() > 0 ? trade.getCreatedAt() : f.getAtMin();
		}
	}

	/** A buy order, with every part it was recorded in, oldest first. */
	static final class BuyOrder
	{
		final List<Fill> parts = new ArrayList<>(1);
		long qty;
		long spent;

		TradeRecord trade()
		{
			return parts.get(0).trade;
		}

		/** When it had bought everything it has. */
		long orderTime()
		{
			return parts.get(parts.size() - 1).orderTime;
		}

		long unit()
		{
			return qty == 0 ? 0 : spent / qty;
		}

		List<String> refs()
		{
			List<String> out = new ArrayList<>(parts.size());
			parts.forEach(p -> out.add(p.ref()));
			return out;
		}
	}

	static final class Cover
	{
		final long from;
		final long to;
		final TransactionRecord tx;

		Cover(long from, long to, TransactionRecord tx)
		{
			this.from = from;
			this.to = to;
			this.tx = tx;
		}
	}

	/** A run of sold units of one fill: missing (no transaction) or covered by {@link #tx}. */
	static final class Run
	{
		final Fill sale;
		final long from;
		final long to;
		final TransactionRecord tx;

		Run(Fill sale, long from, long to, TransactionRecord tx)
		{
			this.sale = sale;
			this.from = from;
			this.to = to;
			this.tx = tx;
		}

		long qty()
		{
			return to - from;
		}

		/** Pre-tax proceeds of these units (conserving share of the fill's spent). */
		long proceeds()
		{
			return com.flippingutilities.v2.model.Shares.share(sale.f.getSpent(), from, to, sale.f.getQty());
		}

		long tax()
		{
			return com.flippingutilities.v2.model.Shares.share(sale.f.tax(), from, to, sale.f.getQty());
		}
	}

	/**
	 * Whether a trade's fills count, like the ledger decides it: a "Remove the extra order" (delete) or include decision
	 * overrides the trade's own deleted/excluded flags (review M25).
	 */
	boolean usable(String tradeId, TradeRecord t)
	{
		Boolean o = tradeOverride.get(tradeId);
		if (o != null)
		{
			return o;
		}
		return t == null || (!t.isDeleted() && !t.isExcluded());
	}

	ItemFacts(int itemId, LedgerEngine.ItemHistory h)
	{
		this.itemId = itemId;
		this.keptSales = h.getKeptSales();
		List<FillRecord> raw = new ArrayList<>();
		Map<String, DecisionRecord> tradeDecisions = new LinkedHashMap<>();
		Map<String, DecisionRecord> poolChoices = new LinkedHashMap<>();
		for (StoredRecord s : h.getFacts())
		{
			LedgerRecord r = s.getRecord();
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				if (t.getItemId() == itemId)
				{
					trades.put(t.getId(), t);
				}
			}
			else if (r instanceof FillRecord)
			{
				if (((FillRecord) r).getItemId() == itemId)
				{
					raw.add((FillRecord) r);
				}
			}
			else if (r instanceof MovementRecord)
			{
				MovementRecord m = (MovementRecord) r;
				if (m.getItemId() == itemId && m.isInflow() && !m.isDeleted())
				{
					userInflows += m.getOrigin() != Origin.ENGINE ? 1 : 0;
					firstInflow.merge(m.getAccount(), m.getAt(), Math::min);
				}
			}
			else if (r instanceof DecisionRecord && ofPools((DecisionRecord) r))
			{
				poolChoices.put(((DecisionRecord) r).getId(), (DecisionRecord) r);
			}
			else if (r instanceof DecisionRecord && ((DecisionRecord) r).getTradeId() != null
				&& (((DecisionRecord) r).getOp() == DecisionOp.DELETE_TRADE || ((DecisionRecord) r).getOp() == DecisionOp.INCLUDE_TRADE))
			{
				// the latest line of a decision wins; keep the decisions in the order they were last written
				DecisionRecord d = (DecisionRecord) r;
				tradeDecisions.remove(d.getId());
				tradeDecisions.put(d.getId(), d);
			}
		}
		for (DecisionRecord d : tradeDecisions.values())
		{
			if (d.isActive())
			{
				tradeOverride.put(d.getTradeId(), d.getOp() == DecisionOp.INCLUDE_TRADE);
			}
		}
		for (FillRecord f : raw)
		{
			TradeRecord t = trades.get(f.getTradeId());
			if (t != null && t.getSlot() != null && t.getSlot() >= 0)
			{
				recorded.computeIfAbsent(f.getTradeId(), k -> new java.util.TreeMap<>()).putIfAbsent(f.getSeq(), f);
			}
			if (!usable(f.getTradeId(), t))
			{
				deletedPurchase |= f.isBuy() && !(t != null && t.isExcluded() && com.flippingutilities.v2.storage.v1.V1Mapping.repeats(t));
				continue;
			}
			Fill x = new Fill(f, t);
			fills.put(x.ref(), x);
			(f.isBuy() ? buys : sells).add(x);
		}
		poolChoices.values().stream().filter(DecisionRecord::isActive).forEach(this::poolChoice);
		Comparator<Fill> order = Comparator.comparingLong((Fill x) -> x.orderTime).thenComparing(Fill::ref);
		buys.sort(order);
		sells.sort(order);
		this.transactions = h.getTransactions();
		for (TransactionRecord x : transactions)
		{
			for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs()))
			{
				for (Leg l : legs)
				{
					if (fills.containsKey(l.getRef()))
					{
						covers.computeIfAbsent(l.getRef(), k -> new ArrayList<>()).add(new Cover(l.getFrom(), l.getTo(), x));
					}
				}
			}
		}
		for (List<Cover> c : covers.values())
		{
			c.sort(Comparator.comparingLong(v -> v.from));
		}
		index();
	}

	private static boolean ofPools(DecisionRecord d)
	{
		return d.getOp() == DecisionOp.MOVE || d.getOp() == DecisionOp.POOL_TRADE || d.getOp() == DecisionOp.SWAP_REVERSE;
	}

	private void poolChoice(DecisionRecord d)
	{
		if (d.getOp() == DecisionOp.SWAP_REVERSE || d.getPool() == null || d.getPool() == Pool.FLIP)
		{
			poolsUnclear = true;
		}
		else if (d.getOp() == DecisionOp.MOVE)
		{
			aside.computeIfAbsent(d.getRef(), k -> new ArrayList<>(1)).add(new long[]{d.getFrom(), d.getTo(), d.getMadeAt()});
		}
		else
		{
			// a whole trade, from its start
			buys.stream().filter(b -> b.f.getTradeId().equals(d.getTradeId())).forEach(b -> aside.computeIfAbsent(b.ref(), k -> new ArrayList<>(1))
				.add(new long[]{0, b.f.getQty(), Long.MIN_VALUE}));
		}
	}

	private void index()
	{
		buyTimes = new long[buys.size()];
		buyQtyPrefix = new long[buys.size() + 1];
		buySpentPrefix = new long[buys.size() + 1];
		for (int i = 0; i < buys.size(); i++)
		{
			Fill b = buys.get(i);
			buyTimes[i] = b.orderTime;
			buyQtyPrefix[i + 1] = buyQtyPrefix[i] + b.f.getQty();
			buySpentPrefix[i + 1] = buySpentPrefix[i] + b.f.getSpent();
		}
	}

	/** The buys by order, in the order they ended (or got to where they are). */
	List<BuyOrder> buyOrders()
	{
		if (buyOrders == null)
		{
			Map<String, BuyOrder> out = new LinkedHashMap<>();
			for (Fill b : buys)
			{
				BuyOrder o = out.computeIfAbsent(b.f.getTradeId(), k -> new BuyOrder());
				o.parts.add(b);
				o.qty += b.f.getQty();
				o.spent += b.f.getSpent();
			}
			buyOrders = new ArrayList<>(out.values());
			buyOrders.sort(Comparator.comparingLong(BuyOrder::orderTime));
		}
		return buyOrders;
	}

	/** Units bought (by the cluster's accounts) with order time in [from, to]. */
	long boughtUnits(long from, long to)
	{
		int a = lower(from);
		int b = upper(to);
		return b > a ? buyQtyPrefix[b] - buyQtyPrefix[a] : 0;
	}

	/** {units, spent} bought in [from, to]. */
	long[] bought(long from, long to)
	{
		int a = lower(from);
		int b = upper(to);
		return b > a ? new long[]{buyQtyPrefix[b] - buyQtyPrefix[a], buySpentPrefix[b] - buySpentPrefix[a]} : new long[]{0, 0};
	}

	private int lower(long t)
	{
		int lo = 0, hi = buyTimes.length;
		while (lo < hi)
		{
			int m = (lo + hi) >>> 1;
			if (buyTimes[m] < t)
			{
				lo = m + 1;
			}
			else
			{
				hi = m;
			}
		}
		return lo;
	}

	private int upper(long t)
	{
		int lo = 0, hi = buyTimes.length;
		while (lo < hi)
		{
			int m = (lo + hi) >>> 1;
			if (buyTimes[m] <= t)
			{
				lo = m + 1;
			}
			else
			{
				hi = m;
			}
		}
		return lo;
	}

	boolean everBought()
	{
		return !buys.isEmpty() || deletedPurchase || userInflows > 0;
	}

	/** Trades of the item on an account (for the low-frequency rule). */
	int tradeCount(String account)
	{
		int n = 0;
		for (TradeRecord t : trades.values())
		{
			if (!t.isDeleted() && !t.isExcluded() && t.getFilledQty() > 0 && (account == null || account.equals(t.getAccount())))
			{
				n++;
			}
		}
		return n;
	}

	/** Sold units in runs: missing (tx null) or covered, in unit order. */
	List<Run> runs(Fill sale)
	{
		List<Run> out = new ArrayList<>();
		long q = sale.f.getQty();
		long at = 0;
		for (Cover c : covers.getOrDefault(sale.ref(), Collections.emptyList()))
		{
			if (c.from > at)
			{
				out.add(new Run(sale, at, c.from, null));
			}
			out.add(new Run(sale, c.from, c.to, c.tx));
			at = Math.max(at, c.to);
		}
		if (at < q)
		{
			out.add(new Run(sale, at, q, null));
		}
		return out;
	}

	/** Whether the units of a sale that nothing covers are asked about: not those 1.x had no purchase for, where its results were kept. */
	boolean asksAbout(Fill sale)
	{
		return !keptSales.contains(sale.ref());
	}

	/** Missing-buy runs of every sale, in sale order. */
	List<Run> missing()
	{
		List<Run> out = new ArrayList<>();
		for (Fill s : sells)
		{
			for (Run r : runs(s))
			{
				if (r.tx == null && asksAbout(s))
				{
					out.add(r);
				}
			}
		}
		return out;
	}

	/**
	 * What the engine's FIFO would take for a recipe input at {@code t}: the oldest units of the account's buys before
	 * {@code t} not used by a transaction closed before {@code t}, and not kept or invested by then. Returns {units, cost, oldest order time}.
	 */
	long[] fifoAt(String account, long t, long need)
	{
		long units = 0, cost = 0, oldest = Long.MAX_VALUE;
		for (Fill b : buys)
		{
			if (units >= need || b.orderTime >= t)
			{
				break;
			}
			if (!b.account().equals(account) || b.f.getQty() <= 0)
			{
				continue;
			}
			long free = Math.max(0, b.f.getQty() - goneOf(b.ref(), t));
			if (free == 0)
			{
				continue;
			}
			long take = Math.min(free, need - units);
			units += take;
			cost += b.f.getSpent() * take / b.f.getQty();
			oldest = Math.min(oldest, b.orderTime);
		}
		return new long[]{units, cost, oldest};
	}

	/** Units of a buy used, kept or invested before {@code t}, each counted once (kept ones can be sold later). */
	private long goneOf(String ref, long t)
	{
		List<long[]> gone = new ArrayList<>();
		for (Cover c : covers.getOrDefault(ref, Collections.emptyList()))
		{
			if (c.tx.getClosedAt() < t)
			{
				gone.add(new long[]{c.from, c.to});
			}
		}
		for (long[] a : aside.getOrDefault(ref, Collections.emptyList()))
		{
			if (a[2] < t)
			{
				gone.add(a);
			}
		}
		gone.sort(Comparator.comparingLong(g -> g[0]));
		long out = 0, end = 0;
		for (long[] g : gone)
		{
			out += Math.max(0, g[1] - Math.max(end, g[0]));
			end = Math.max(end, g[1]);
		}
		return out;
	}

	/** Whether {@link #fifoAt} can miss units, or take ones that aren't free: some didn't come from a buy, or changed pools. */
	boolean unclearAt(String account, long t)
	{
		return poolsUnclear || cameOtherwise(account, t);
	}

	/** Whether units came in other than by a buy at or before {@code t}: {@link #fifoAt} doesn't see them. */
	boolean cameOtherwise(String account, long t)
	{
		Long first = firstInflow.get(account);
		return first != null && first <= t;
	}

	/** Whether units came (bought) or went (sold on their own, used, kept) from {@code from} on and before {@code to}. */
	boolean movedBetween(String account, long from, long to)
	{
		for (Fill b : buys)
		{
			if (b.orderTime >= to)
			{
				break;
			}
			if (!b.account().equals(account))
			{
				continue;
			}
			if (b.orderTime >= from)
			{
				return true;
			}
			if (goneOf(b.ref(), from) != goneOf(b.ref(), to))
			{
				return true;
			}
		}
		return false;
	}

	/** Transactions using units of a buy fill. */
	List<TransactionRecord> usersOf(String buyRef)
	{
		List<TransactionRecord> out = new ArrayList<>();
		for (Cover c : covers.getOrDefault(buyRef, Collections.emptyList()))
		{
			out.add(c.tx);
		}
		return out;
	}

	/** Earliest order time of a transaction's inputs of this item, or null (none known). */
	Long oldestInput(TransactionRecord x)
	{
		Long t = null;
		for (Leg l : x.getInputs())
		{
			Fill f = fills.get(l.getRef());
			if (f != null && (t == null || f.orderTime < t))
			{
				t = f.orderTime;
			}
		}
		return t;
	}

	static boolean isRegularFlip(TransactionRecord x)
	{
		return x.getType() == TxKind.FLIP && x.getMethod() == com.flippingutilities.v2.model.Method.V2;
	}

	static String tradeIdOf(String ref)
	{
		return Refs.id(ref);
	}
}
