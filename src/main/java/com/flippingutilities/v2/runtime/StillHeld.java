package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationBuild;
import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.Migrator;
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
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What an account had left at its upgrade, where the past isn't recalculated: the items the player ticked in the upgrade's window. No
 * record says so. All else that was bought before the upgrade is in a result 1.x showed, or closed as older than 2.0. (The units of a
 * result that names only its sale are in no record either, but 1.x had sold those: the build doesn't take them for unsold.)
 */
final class StillHeld
{
	private StillHeld()
	{
	}

	/** Of the folder an account had before it took a file over, for when it gives that back. Null: all was open then. */
	static Map<Integer, MigrationBuild.CarryIn> before(AccountStore store) throws IOException
	{
		JsonObject m = store.state().section("migration");
		String at = m.has(Migrator.CUTOVER) ? Migrator.CUTOVER : "convertedAt";
		if (!m.has(Migrator.MODE) || !m.has(at) || MigrationMode.fromWire(m.get(Migrator.MODE).getAsString()) == MigrationMode.RECALC)
		{
			return null;
		}
		long cutover = m.get(at).getAsLong();
		Map<String, MigrationBuild.Then> cameLater = new HashMap<>();
		if (m.has(Migrator.CAME_LATER))
		{
			m.getAsJsonArray(Migrator.CAME_LATER).forEach(id -> cameLater.put(id.getAsString(), MigrationBuild.Then.NOT_YET));
		}
		store.loadAll(e ->
		{
			if (e.getRecord() instanceof FillRecord && ((FillRecord) e.getRecord()).getSeq() == 0 && e.getArrivedAt() >= cutover)
			{
				cameLater.put(((FillRecord) e.getRecord()).getTradeId(), MigrationBuild.Then.NOT_YET);
			}
		});
		return of(store, cutover, cameLater, Collections.emptySet());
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
				if (f.getSeq() == 0 && f.isBuy() && f.getAtMax() < cutover)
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
		Map<String, List<long[]>> open = new HashMap<>();
		bought.forEach((id, f) ->
		{
			TradeRecord t = trades.get(id);
			if (t != null && !t.isDeleted() && !t.isExcluded() && then.get(id) != MigrationBuild.Then.NOT_YET)
			{
				open.put(Refs.fill(id, 0), Collections.singletonList(new long[]{0, f.getQty()}));
			}
		});
		for (TransactionRecord x : results.values())
		{
			for (Leg l : x.getInputs())
			{
				open.computeIfPresent(l.getRef(), (ref, free) -> without(free, l.getFrom(), l.getTo()));
			}
		}
		Map<Integer, Map<String, List<long[]>>> byItem = new HashMap<>();
		Map<Integer, Pool> pool = new HashMap<>();
		open.forEach((ref, free) ->
		{
			if (!free.isEmpty())
			{
				int item = bought.get(Refs.id(ref)).getItemId();
				byItem.computeIfAbsent(item, k -> new HashMap<>()).put(Refs.id(ref), free);
				pool.putIfAbsent(item, pools.get(ref));
			}
		});
		Map<Integer, MigrationBuild.CarryIn> out = new HashMap<>();
		byItem.forEach((item, of) -> out.put(item,
			new MigrationBuild.CarryIn(of.values().stream().flatMap(List::stream).mapToLong(u -> u[1] - u[0]).sum(), pool.get(item), of)));
		return out;
	}

	/** What is left of ranges of units. */
	static List<long[]> without(List<long[]> free, long from, long to)
	{
		List<long[]> out = new ArrayList<>();
		for (long[] u : free)
		{
			if (u[0] < Math.min(u[1], from))
			{
				out.add(new long[]{u[0], Math.min(u[1], from)});
			}
			if (Math.max(u[0], to) < u[1])
			{
				out.add(new long[]{Math.max(u[0], to), u[1]});
			}
		}
		return out;
	}
}
