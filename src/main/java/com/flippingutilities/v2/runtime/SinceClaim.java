package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.UnknownRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.v1.V1BackupFile;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an account that took over a 1.x file has that neither the file nor its history from before the claim has: it stays with the
 * account when the claim is undone ({@link V2Runtime#unclaim}). Told by comparing, not by when a line was written: the PC's clock can
 * have been set right since the claim.
 */
final class SinceClaim
{
	/** Trades with their fills, and changes of the inventory. */
	final List<StoredRecord> facts = new ArrayList<>();
	/** Choices, to be applied again. */
	final List<LedgerRecord> choices = new ArrayList<>();
	/** Choices about the file's own trades: they mean nothing without them. */
	int withTheFile;

	private final V1BackupFile.Content file;
	/** Lines of the history from before. */
	private final Set<Long> had = new HashSet<>();
	/** Orders the account keeps. */
	private final Set<String> orders = new HashSet<>();

	/** @param before the history from before the claim, or null: the account had none here */
	SinceClaim(AccountStore before, V1BackupFile.Content file) throws IOException
	{
		this.file = file;
		if (before != null)
		{
			before.loadAll(e ->
			{
				if (fact(e.getRecord()) || choice(e.getRecord()))
				{
					had.add(LedgerSync.lineHash(e.getRecord()));
				}
			});
		}
	}

	/** @param dead lines that don't count any more */
	void collect(AccountStore now, Set<Long> dead) throws IOException
	{
		facts.clear();
		choices.clear();
		orders.clear();
		withTheFile = 0;
		// an order is kept or not as a whole, by its last line: the claim gave its fills other numbers when the file had some of them
		Set<String> seenByUs = new HashSet<>();
		Map<String, Long> further = new HashMap<>();
		now.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (dead.contains(e.getPosition()))
			{
				return;
			}
			if (r instanceof FillRecord && ((FillRecord) r).getQuality() != Quality.LEGACY && file.has(((FillRecord) r).getTradeId()))
			{
				seenByUs.add(((FillRecord) r).getTradeId());
			}
			else if (r instanceof TradeRecord)
			{
				TradeRecord t = (TradeRecord) r;
				boolean mine = !had.contains(LedgerSync.lineHash(t));
				if (file.has(t.getId()))
				{
					// the file's, unless 2.0 saw more of it than 1.x saved: those units are nowhere else
					if (mine && t.getFilledQty() > file.filled(t.getId()))
					{
						further.put(t.getId(), t.getFilledQty());
					}
					else
					{
						further.remove(t.getId());
					}
				}
				else if (mine && !(t.getFilledQty() > 0
					&& file.has(t.getId(), t.getItemId(), t.isBuy(), t.getUpdatedAt(), t.getFilledQty(), t.getSpent() / t.getFilledQty())))
				{
					orders.add(t.getId());
				}
				else
				{
					orders.remove(t.getId());
				}
			}
		});
		further.keySet().retainAll(seenByUs);
		orders.addAll(further.keySet());
		now.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (dead.contains(e.getPosition()))
			{
				return;
			}
			if (r instanceof UnknownRecord)
			{
				withTheFile++;
			}
			else if (fact(r))
			{
				String order = r instanceof TradeRecord ? ((TradeRecord) r).getId() : r instanceof FillRecord ? ((FillRecord) r).getTradeId() : null;
				if ((order == null || orders.contains(order)) && !had.contains(LedgerSync.lineHash(r)))
				{
					facts.add(StoredRecord.of(e.getArrivedAt(), e.getItems(), r));
				}
			}
			else if (choice(r) && !had.contains(LedgerSync.lineHash(r)))
			{
				if (r instanceof DecisionRecord && goesWithTheFile((DecisionRecord) r))
				{
					withTheFile++;
				}
				else
				{
					choices.add(r);
				}
			}
		});
	}

	private boolean goesWithTheFile(DecisionRecord d)
	{
		String order = d.getTradeId() != null ? d.getTradeId()
			: d.getRef() != null && d.getRef().startsWith("f:") ? d.getRef().substring(2, d.getRef().lastIndexOf(':')) : null;
		return order != null && file.has(order) && !orders.contains(order);
	}

	private static boolean fact(LedgerRecord r)
	{
		return r instanceof TradeRecord || r instanceof FillRecord || r instanceof MovementRecord && !remade((MovementRecord) r);
	}

	/** Lots the ledger makes again from the choices and trades (a recipe's), unlike what another account sent. */
	private static boolean remade(MovementRecord m)
	{
		return m.getOrigin() == Origin.ENGINE && !m.getId().endsWith(".in");
	}

	private static boolean choice(LedgerRecord r)
	{
		return r instanceof PolicyRecord || r instanceof DecisionRecord && ((DecisionRecord) r).getOrigin() != Origin.MIGRATION;
	}
}
