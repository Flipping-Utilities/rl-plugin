package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerPosition;
import com.flippingutilities.v2.ledger.LedgerSnapshot;
import com.flippingutilities.v2.ledger.Preview;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.Stock;
import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.unresolved.Guesses;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

/** What is held, from the ledger's open units, and the edits of it. Runs on the sidebar's threads, never on Swing's. */
@Slf4j
final class Holdings
{
	private final Supplier<V2Runtime> runtimes;
	private final IntFunction<String> names;

	Holdings(Supplier<V2Runtime> runtimes, IntFunction<String> names)
	{
		this.runtimes = runtimes;
		this.names = names;
	}

	/** What a row's key names: what one account holds of an item in one pool. */
	@Value
	private static class Key
	{
		String account;
		int item;
		Pool pool;

		static Key of(String key)
		{
			String[] k = key.split(":");
			return new Key(k[0], Integer.parseInt(k[1]), Pool.fromWire(k[2]));
		}

		@Override
		public String toString()
		{
			return account + ":" + item + ":" + pool.wire();
		}
	}

	HoldingsSnapshot of(Collection<String> accounts, Map<String, String> accountNames, LiveSnapshot live, long nowMs)
	{
		LedgerSnapshot ledger = runtimes.get().snapshot();
		List<HoldingRow> rows = new ArrayList<>();
		for (String a : accounts)
		{
			for (LedgerPosition p : ledger.getPositions().getOrDefault(a, Collections.emptyMap()).values())
			{
				Map<Pool, List<Ledger.OpenUnits>> byPool = new EnumMap<>(Pool.class);
				for (Ledger.OpenUnits u : p.getOpenLots())
				{
					if (u.qty() > 0)
					{
						byPool.computeIfAbsent(Stock.poolOf(u), k -> new ArrayList<>()).add(u);
					}
				}
				byPool.forEach((pool, units) ->
					rows.add(row(new Key(a, p.getItemId(), pool), units, live, nowMs).accountName(accountNames.get(a)).build()));
			}
		}
		return HoldingsSnapshot.of(rows);
	}

	private HoldingRow.HoldingRowBuilder row(Key key, List<Ledger.OpenUnits> units, LiveSnapshot live, long nowMs)
	{
		int item = key.getItem();
		Stock s = Stock.of(units);
		MoveTarget type = typeOf(key.getPool());
		long since = units.stream().mapToLong(u -> u.orderTime).min().orElse(nowMs);
		MarketPrices m = live == null ? null : live.market(item);
		return HoldingRow.builder().key(key.toString()).accountId(key.getAccount()).itemId(item).itemName(names.apply(item)).type(type)
			.qty(s.getQty()).costTotal(s.getCost()).worthNow(s.worth(live, item, nowMs)).wikiSell(Stock.price(live, item))
			.priceAt(m == null || !m.hasHigh() || m.getHighTime() <= 0 ? null : Long.valueOf(m.getHighTime() * 1000))
			.breakEven(s.breakEven(item, nowMs)).heldSinceMs(since)
			.longHeld(nowMs - since >= HoldingRow.LONG_MS).buys(buys(units));
	}

	/** What is left of each buy, newest first: an offer that filled in parts is one buy. */
	private static List<HoldingBuy> buys(List<Ledger.OpenUnits> units)
	{
		Map<String, List<Ledger.OpenUnits>> byTrade = new LinkedHashMap<>();
		for (Ledger.OpenUnits u : units)
		{
			byTrade.computeIfAbsent(Refs.id(u.ref), k -> new ArrayList<>()).add(u);
		}
		List<HoldingBuy> out = new ArrayList<>();
		for (List<Ledger.OpenUnits> of : byTrade.values())
		{
			Stock s = Stock.of(of);
			out.add(new HoldingBuy(s.getQty(), of.stream().mapToLong(u -> u.orderTime).max().orElse(0), s.average()));
		}
		out.sort(Comparator.comparingLong(HoldingBuy::getAtMs).reversed());
		return out;
	}

	static MoveTarget typeOf(Pool pool)
	{
		return pool == Pool.MERCH ? MoveTarget.INVEST : pool == Pool.PERSONAL ? MoveTarget.KEPT : MoveTarget.FLIP;
	}

	private static Pool poolOf(MoveTarget t)
	{
		return t == MoveTarget.INVEST ? Pool.MERCH : t == MoveTarget.KEPT ? Pool.PERSONAL : Pool.FLIP;
	}

	// ---- edits ------------------------------------------------------------------------------------------------------

	/** @param future also has what is bought of the item from now on go there */
	ActionResult move(String holdingKey, MoveTarget target, long qty, boolean future)
	{
		if (target == MoveTarget.USED)
		{
			return gone(holdingKey, qty, WriteoffMode.LOSS);
		}
		Key key = Key.of(holdingKey);
		Pool pool = poolOf(target);
		List<LedgerRecord> edits = perLot(key, qty, d -> d.op(DecisionOp.MOVE).pool(pool));
		String message = "Moved " + UiFormat.qty(units(edits)) + " to " + target.label;
		if (future && !edits.isEmpty())
		{
			Rule rule = Rule.builder().when(Rule.Predicate.builder().item(key.getItem()).buy(true).account(key.getAccount()).build())
				.policy(PolicyType.POOL).pool(pool).build();
			long now = now();
			edits.add(Guesses.rule(key.getAccount(), rule, ApplyTo.FUTURE, now).toBuilder().id(UUID.randomUUID().toString()).madeAt(now)
				.origin(Origin.USER).build());
			message += ", new buys too";
		}
		return apply(key, edits, message);
	}

	/** Dropped, used or sold where nobody saw it: closed at a loss of what it cost, or without a profit change. */
	ActionResult gone(String holdingKey, long qty, WriteoffMode mode)
	{
		Key key = Key.of(holdingKey);
		List<LedgerRecord> edits = perLot(key, qty, d -> d.op(DecisionOp.WRITEOFF).writeoffMode(mode));
		return apply(key, edits, "Marked " + UiFormat.qty(units(edits)) + " as gone");
	}

	private long now()
	{
		return runtimes.get().options().now();
	}

	private static long units(List<LedgerRecord> edits)
	{
		return edits.stream().map(DecisionRecord.class::cast).mapToLong(d -> d.getTo() - d.getFrom()).sum();
	}

	/** One decision per lot, the oldest units first (the order they sell in), until {@code qty} units are covered. */
	private List<LedgerRecord> perLot(Key key, long qty, UnaryOperator<DecisionRecord.DecisionRecordBuilder> what)
	{
		LedgerPosition p = runtimes.get().snapshot().position(key.getAccount(), key.getItem());
		List<LedgerRecord> out = new ArrayList<>();
		long left = qty;
		long now = now();
		for (Ledger.OpenUnits u : p == null ? Collections.<Ledger.OpenUnits>emptyList() : p.getOpenLots())
		{
			if (left <= 0 || Stock.poolOf(u) != key.getPool())
			{
				continue;
			}
			long n = Math.min(left, u.qty());
			out.add(what.apply(DecisionRecord.builder().id(UUID.randomUUID().toString()).account(key.getAccount()).itemId(key.getItem())
				.type(DecisionType.EDIT).ref(u.ref).from(u.from).to(u.from + n).madeAt(now).origin(Origin.USER)).build());
			left -= n;
		}
		return out;
	}

	/** All of it in one step, or nothing; so is the undo. */
	private ActionResult apply(Key key, List<LedgerRecord> edits, String message)
	{
		if (edits.isEmpty())
		{
			return ActionResult.failed("They aren't there anymore");
		}
		Preview p;
		try
		{
			p = runtimes.get().engine().applyAll(key.getAccount(), edits, key.getItem()).join();
		}
		catch (RuntimeException e)
		{
			log.warn("edit of a holding failed", e);
			return ActionResult.failed("Couldn't do that: " + why(e));
		}
		long delta = p.getProfitDelta();
		return ActionResult.done(message + (delta == 0 ? "" : UiFormat.DOT + "profit " + UiFormat.signedGp(delta)), () -> undo(key, edits));
	}

	private void undo(Key key, List<LedgerRecord> edits)
	{
		try
		{
			runtimes.get().engine().applyAll(key.getAccount(), Guesses.revert(edits, now()), key.getItem()).join();
		}
		catch (RuntimeException e)
		{
			// the toast says so: it must not read "Undone"
			throw new IllegalStateException(why(e), e);
		}
	}

	private static String why(Throwable e)
	{
		Throwable t = e;
		while (t.getCause() != null)
		{
			t = t.getCause();
		}
		return t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
	}
}
