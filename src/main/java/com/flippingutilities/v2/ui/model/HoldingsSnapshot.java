package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;
import lombok.Value;

/**
 * Everything held. The totals of "everything" (type null) leave out what is kept: it isn't for sale. A row whose cost isn't
 * known is in no total, one without a price adds its cost and no gain; {@link #unknownCost} and {@link #withoutPrice} count
 * them.
 */
@Value
public class HoldingsSnapshot
{
	/** Nothing is known: the account isn't upgraded yet, or its history is being read. */
	public static final HoldingsSnapshot NOT_READY = new HoldingsSnapshot(false, Collections.emptyList());

	boolean ready;
	List<HoldingRow> rows;

	public static HoldingsSnapshot of(List<HoldingRow> rows)
	{
		return new HoldingsSnapshot(true, rows);
	}

	public long atCost()
	{
		return atCost(null);
	}

	public long atCost(MoveTarget type)
	{
		return counted(type).filter(r -> r.getCostTotal() != null).mapToLong(HoldingRow::getCostTotal).sum();
	}

	/** What selling it all now makes, or null when nothing of it has both a price and a cost. */
	public Long ifSoldNow(MoveTarget type)
	{
		return priced(type).findAny().isPresent() ? Long.valueOf(priced(type).mapToLong(HoldingRow::gain).sum()) : null;
	}

	public Long ifSoldNow()
	{
		return ifSoldNow(null);
	}

	/** {@link #ifSoldNow} over what those cost. */
	public Double roi(MoveTarget type)
	{
		long cost = priced(type).mapToLong(HoldingRow::getCostTotal).sum();
		return cost > 0 ? Double.valueOf((double) ifSoldNow(type) / cost) : null;
	}

	public long count(MoveTarget type)
	{
		return type == null ? rows.size() : counted(type).count();
	}

	public long unknownCost(MoveTarget type)
	{
		return counted(type).filter(r -> r.getCostTotal() == null).count();
	}

	/** Those with a cost, so the totals say too little of them. */
	public long withoutPrice(MoveTarget type)
	{
		return counted(type).filter(r -> r.getCostTotal() != null && r.getWorthNow() == null).count();
	}

	private Stream<HoldingRow> priced(MoveTarget type)
	{
		return counted(type).filter(r -> r.gain() != null);
	}

	private Stream<HoldingRow> counted(MoveTarget type)
	{
		return rows.stream().filter(r -> type == null ? r.getType() != MoveTarget.KEPT : r.getType() == type);
	}
}
