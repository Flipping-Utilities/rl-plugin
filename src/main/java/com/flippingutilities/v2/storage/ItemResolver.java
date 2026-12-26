package com.flippingutilities.v2.storage;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;

/**
 * Finds the item a journal line belongs to, for the per-item index. Trades, fills, movements and most decisions
 * carry {@code it}; a transaction takes the item of its first output (else input) source and a void the item of its
 * transaction, as far as the sources were seen. A line that names no item and that it can't place either is filed under
 * {@link #UNKNOWN} (0): reads of a single item leave it out, reads of whole months have it.
 * <p>
 * Optionally bounded ({@link #ItemResolver(int, int)}): past that many known trades it forgets everything and learns
 * again from the next lines. Nearly every line carries its items ({@code @i}), so the resolver is a fallback; unbounded,
 * the account store's copy grew to every trade of the account (~7 MB on the largest corpus history, perf follow-up).
 * Don't lower the bound to save memory: a void it can no longer place would be missing from its item's history, which
 * would then show the voided transaction.
 */
public final class ItemResolver
{
	public static final int UNKNOWN = 0;

	private final int expectedTrades;
	private final int maxTrades;
	private LongIntMap trades;
	private LongIntMap movements;
	private LongIntMap transactions;

	public ItemResolver()
	{
		this(1024);
	}

	public ItemResolver(int expectedTrades)
	{
		this(expectedTrades, Integer.MAX_VALUE);
	}

	public ItemResolver(int expectedTrades, int maxTrades)
	{
		this.expectedTrades = expectedTrades;
		this.maxTrades = maxTrades;
		reset();
	}

	private void reset()
	{
		trades = new LongIntMap(expectedTrades);
		movements = new LongIntMap(64);
		transactions = new LongIntMap(Math.max(64, expectedTrades / 2));
	}

	private void bound()
	{
		if (trades.size() + movements.size() + transactions.size() >= maxTrades)
		{
			reset();
		}
	}

	public boolean knowsTrade(String id)
	{
		return trades.get(id, UNKNOWN) != UNKNOWN;
	}

	/** Learns from a record and returns its item (or {@link #UNKNOWN}). */
	public int resolve(LedgerRecord r)
	{
		bound();
		if (r instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) r;
			trades.put(t.getId(), t.getItemId());
			return t.getItemId();
		}
		if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			trades.put(f.getTradeId(), f.getItemId());
			return f.getItemId();
		}
		if (r instanceof MovementRecord)
		{
			MovementRecord m = (MovementRecord) r;
			movements.put(m.getId(), m.getItemId());
			return m.getItemId();
		}
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			int item = UNKNOWN;
			for (Leg l : x.getOutputs())
			{
				item = itemOfRef(l.getRef());
				if (item != UNKNOWN)
				{
					break;
				}
			}
			if (item == UNKNOWN)
			{
				for (Leg l : x.getInputs())
				{
					item = itemOfRef(l.getRef());
					if (item != UNKNOWN)
					{
						break;
					}
				}
			}
			if (item != UNKNOWN && x.getId() != null)
			{
				transactions.put(x.getId(), item);
			}
			return item;
		}
		if (r instanceof VoidRecord)
		{
			String id = ((VoidRecord) r).getTransactionId();
			return id == null ? UNKNOWN : transactions.get(id, UNKNOWN);
		}
		if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (d.getItemId() != null)
			{
				return d.getItemId();
			}
			if (d.getRef() != null)
			{
				return itemOfRef(d.getRef());
			}
			if (d.getTradeId() != null)
			{
				return trades.get(d.getTradeId(), UNKNOWN);
			}
			return UNKNOWN;
		}
		if (r instanceof SuggestionRecord)
		{
			return ((SuggestionRecord) r).getItemId();
		}
		return UNKNOWN;
	}

	public int itemOfRef(String ref)
	{
		if (ref == null)
		{
			return UNKNOWN;
		}
		try
		{
			if (Refs.isFill(ref))
			{
				return trades.get(Refs.id(ref), UNKNOWN);
			}
			if (Refs.isMovement(ref))
			{
				return movements.get(Refs.id(ref), UNKNOWN);
			}
		}
		catch (RuntimeException e)
		{
			return UNKNOWN;
		}
		return UNKNOWN;
	}
}
