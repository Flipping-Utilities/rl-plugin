package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.AccountStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/**
 * What an account had left at its upgrade, where the past isn't recalculated: the items the player ticked in the upgrade's window. No
 * record says so. All else that was bought before the upgrade is in a result 1.x showed, or closed as older than 2.0.
 */
final class StillHeld
{
	private StillHeld()
	{
	}

	/**
	 * By item, with the purchases the units are of.
	 *
	 * @param then what came of orders that ran at the upgrade; one that 1.x only saved later never was asked about
	 * @param dead lines that osrs.cloud refused
	 */
	static Map<Integer, MigrationBuild.CarryIn> of(AccountStore store, long cutover, Map<String, MigrationBuild.Then> then, Set<Long> dead)
		throws IOException
	{
		Map<String, FillRecord> bought = new HashMap<>();
		Map<String, TradeRecord> trades = new HashMap<>();
		Map<String, TransactionRecord> results = new HashMap<>();
		Map<String, Pool> pools = new HashMap<>();
		store.loadAll(e ->
		{
			LedgerRecord r = e.getRecord();
			if (dead.contains(e.getPosition()))
			{
				return;
			}
			if (r instanceof TradeRecord)
			{
				trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
			}
			else if (r instanceof FillRecord)
			{
				FillRecord f = (FillRecord) r;
				if (f.getSeq() == 0 && f.isBuy() && f.getAtMin() < cutover)
				{
					bought.put(f.getTradeId(), f);
				}
			}
			else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY)
			{
				results.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
			}
			else if (r instanceof DecisionRecord)
			{
				DecisionRecord d = (DecisionRecord) r;
				if (d.getOrigin() == Origin.MIGRATION && d.getOp() == DecisionOp.MOVE && d.getRef() != null)
				{
					pools.put(d.getRef(), d.getPool());
				}
			}
		});
		Map<String, Long> open = new HashMap<>();
		bought.forEach((id, f) ->
		{
			TradeRecord t = trades.get(id);
			if (t != null && !t.isDeleted() && !t.isExcluded() && then.get(id) != MigrationBuild.Then.NOT_YET)
			{
				open.put(Refs.fill(id, 0), f.getQty());
			}
		});
		for (TransactionRecord x : results.values())
		{
			for (Leg l : x.getInputs())
			{
				open.computeIfPresent(l.getRef(), (ref, n) -> n - (l.getTo() - l.getFrom()));
			}
		}
		Map<Integer, Map<String, Long>> byItem = new HashMap<>();
		Map<Integer, Pool> pool = new HashMap<>();
		open.forEach((ref, n) ->
		{
			if (n > 0)
			{
				int item = bought.get(Refs.id(ref)).getItemId();
				byItem.computeIfAbsent(item, k -> new HashMap<>()).put(Refs.id(ref), n);
				pool.putIfAbsent(item, pools.get(ref));
			}
		});
		Map<Integer, MigrationBuild.CarryIn> out = new HashMap<>();
		byItem.forEach((item, of) -> out.put(item,
			new MigrationBuild.CarryIn(of.values().stream().mapToLong(Long::longValue).sum(), pool.get(item), of)));
		return out;
	}
}
