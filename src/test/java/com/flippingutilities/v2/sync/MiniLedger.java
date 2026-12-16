package com.flippingutilities.v2.sync;

import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * A small {@link SyncLedger} for the two-instance tests: a journal (the outbox), the book, and a causal FIFO matcher
 * that writes {@code v2} flips with exact shares and tax. It keeps the seam's contract the real W1/W2 ledger must keep:
 * no matching unless it is the writer, remote transactions adopted as they are, idempotent remote apply, refused
 * automatic records dropped.
 */
final class MiniLedger implements SyncLedger
{
	private static final class Line
	{
		final long token;
		final String account;
		final LedgerRecord record;
		boolean acked;

		Line(long token, String account, LedgerRecord record)
		{
			this.token = token;
			this.account = account;
			this.record = record;
		}
	}

	final String name;
	private final List<Line> journal = new ArrayList<>();
	private long nextToken = 1;
	private final Map<String, TradeRecord> trades = new HashMap<>();
	private final Map<String, FillRecord> fills = new HashMap<>();
	private final Map<String, TransactionRecord> txns = new HashMap<>();
	private final Set<String> voided = new HashSet<>();
	private final Set<String> writerOf = new HashSet<>();
	/** Rejections the server sent back (should stay empty). */
	final List<SyncResult> rejections = new ArrayList<>();
	int dropped;

	MiniLedger(String name)
	{
		this.name = name;
	}

	// ------------------------------------------------------------------ local play

	synchronized void login(String account, String rsn, long now)
	{
		journal(account, AccountRecord.builder().id(account).name(new AccountRecord.NameSince(rsn, now)).build());
	}

	/** A completed GE order of {@code qty} units at {@code price} each, filled over {@code [from, to]}. */
	synchronized void trade(String account, String id, boolean buy, int itemId, long qty, long price, long from, long to)
	{
		TradeRecord t = TradeRecord.builder().id(id).account(account).itemId(itemId).buy(buy).totalQty(qty).filledQty(qty)
			.spent(qty * price).state(TradeState.COMPLETE).createdAt(from).updatedAt(to).build();
		FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(account).itemId(itemId).buy(buy).qty(qty)
			.spent(qty * price).atMin(from).atMax(to).quality(Quality.LIVE).build();
		journal(account, t);
		journal(account, f);
		trades.put(id, t);
		fills.put(f.ref(), f);
		if (writerOf.contains(account))
		{
			match(account);
		}
	}

	// ------------------------------------------------------------------ SyncLedger

	@Override
	public synchronized List<Outgoing> pending(int max)
	{
		List<Outgoing> out = new ArrayList<>();
		for (Line l : journal)
		{
			if (!l.acked)
			{
				out.add(new Outgoing(l.account, l.record, l.token));
				if (out.size() == max)
				{
					break;
				}
			}
		}
		return out;
	}

	@Override
	public synchronized void acknowledged(List<Outgoing> sent, List<SyncResult> results)
	{
		Set<Long> tokens = new HashSet<>();
		for (Outgoing o : sent)
		{
			tokens.add(o.getToken());
		}
		for (Line l : journal)
		{
			if (tokens.contains(l.token))
			{
				l.acked = true;
			}
		}
		for (SyncResult r : results)
		{
			if (!r.isAccepted())
			{
				rejections.add(r);
			}
		}
	}

	@Override
	public synchronized void applyRemote(List<LedgerRecord> records)
	{
		Set<String> touched = new HashSet<>();
		for (LedgerRecord r : records)
		{
			if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				TradeRecord old = trades.get(t.getId());
				if (old == null || old.getFilledQty() <= t.getFilledQty())
				{
					trades.put(t.getId(), t);
				}
				touched.add(t.getAccount());
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				fills.putIfAbsent(f.ref(), f);
				touched.add(f.getAccount());
			}
			else if (r instanceof TransactionRecord)
			{
				txns.putIfAbsent(((TransactionRecord) r).getId(), (TransactionRecord) r);
			}
			else if (r instanceof VoidRecord)
			{
				voided.add(((VoidRecord) r).getTransactionId());
			}
		}
		// remote facts go through the engine like local ones: the writer matches them
		for (String account : touched)
		{
			if (writerOf.contains(account))
			{
				match(account);
			}
		}
	}

	@Override
	public synchronized void setWriter(String account, boolean writer)
	{
		if (writer)
		{
			writerOf.add(account);
			match(account);
		}
		else
		{
			writerOf.remove(account);
		}
	}

	@Override
	public synchronized void dropAutomatic(String account, List<Outgoing> refused)
	{
		Set<Long> tokens = new HashSet<>();
		for (Outgoing o : refused)
		{
			tokens.add(o.getToken());
			if (o.getRecord() instanceof TransactionRecord)
			{
				txns.remove(((TransactionRecord) o.getRecord()).getId());
			}
		}
		journal.removeIf(l -> tokens.contains(l.token));
		dropped += refused.size();
	}

	@Override
	public synchronized void resendAll()
	{
		journal.forEach(l -> l.acked = false);
	}

	// ------------------------------------------------------------------ book

	synchronized Map<String, TransactionRecord> activeTransactions()
	{
		Map<String, TransactionRecord> out = new TreeMap<>();
		txns.forEach((id, x) -> {
			if (!voided.contains(id))
			{
				out.put(id, x);
			}
		});
		return out;
	}

	/** Sold units no live transaction funds. */
	synchronized long unfundedUnits(String account)
	{
		long total = 0;
		for (FillRecord f : fills.values())
		{
			if (!f.isBuy() && account.equals(f.getAccount()))
			{
				total += f.getQty() - usedUnits(f.ref());
			}
		}
		return total;
	}

	private long usedUnits(String ref)
	{
		long used = 0;
		for (long[] r : usedRanges(ref))
		{
			used += r[1] - r[0];
		}
		return used;
	}

	private List<long[]> usedRanges(String ref)
	{
		List<long[]> out = new ArrayList<>();
		for (TransactionRecord x : txns.values())
		{
			if (voided.contains(x.getId()))
			{
				continue;
			}
			for (Leg l : x.getInputs())
			{
				if (l.getRef().equals(ref))
				{
					out.add(new long[]{l.getFrom(), l.getTo()});
				}
			}
			for (Leg l : x.getOutputs())
			{
				if (l.getRef().equals(ref))
				{
					out.add(new long[]{l.getFrom(), l.getTo()});
				}
			}
		}
		out.sort(Comparator.comparingLong(r -> r[0]));
		return out;
	}

	/** Free unit ranges of a source, in order. */
	private List<long[]> freeRanges(FillRecord f)
	{
		List<long[]> free = new ArrayList<>();
		long at = 0;
		for (long[] r : usedRanges(f.ref()))
		{
			if (r[0] > at)
			{
				free.add(new long[]{at, r[0]});
			}
			at = Math.max(at, r[1]);
		}
		if (at < f.getQty())
		{
			free.add(new long[]{at, f.getQty()});
		}
		return free;
	}

	/** Causal FIFO per item: each sale's free units from the earliest buys available at its order time. */
	private void match(String account)
	{
		List<FillRecord> mine = new ArrayList<>();
		for (FillRecord f : fills.values())
		{
			TradeRecord t = trades.get(f.getTradeId());
			if (account.equals(f.getAccount()) && t != null && !t.isExcluded() && !t.isDeleted())
			{
				mine.add(f);
			}
		}
		mine.sort(Comparator.comparingLong(FillRecord::orderTime).thenComparing(FillRecord::ref));
		for (FillRecord sell : mine)
		{
			if (sell.isBuy())
			{
				continue;
			}
			for (long[] out : freeRanges(sell))
			{
				long from = out[0];
				for (FillRecord buy : mine)
				{
					if (from >= out[1])
					{
						break;
					}
					if (!buy.isBuy() || buy.getItemId() != sell.getItemId() || buy.orderTime() > sell.orderTime())
					{
						continue;
					}
					for (long[] in : freeRanges(buy))
					{
						long n = Math.min(in[1] - in[0], out[1] - from);
						if (n <= 0)
						{
							continue;
						}
						writeFlip(account, buy, in[0], sell, from, n);
						from += n;
						if (from >= out[1])
						{
							break;
						}
					}
				}
			}
		}
	}

	private void writeFlip(String account, FillRecord buy, long inFrom, FillRecord sell, long outFrom, long n)
	{
		Leg in = Leg.of(buy.ref(), inFrom, inFrom + n);
		Leg out = Leg.of(sell.ref(), outFrom, outFrom + n);
		long cost = Shares.of(buy.getSpent(), buy.getQty(), in);
		long proceeds = Shares.of(sell.getSpent(), sell.getQty(), out);
		long tax = Shares.of(sell.tax(), sell.getQty(), out);
		TransactionRecord x = TransactionRecord.builder()
			.id(name + "-" + UUID.randomUUID().toString().substring(0, 18))
			.account(account)
			.type(TxKind.FLIP)
			.method(Method.V2)
			.input(in)
			.output(out)
			.cost(cost)
			.proceeds(proceeds)
			.tax(tax)
			.profit(proceeds - tax - cost)
			.openedAt(buy.orderTime())
			.closedAt(sell.orderTime())
			.build();
		txns.put(x.getId(), x);
		journal(account, x);
	}

	private void journal(String account, LedgerRecord r)
	{
		journal.add(new Line(nextToken++, account, r));
	}

}
