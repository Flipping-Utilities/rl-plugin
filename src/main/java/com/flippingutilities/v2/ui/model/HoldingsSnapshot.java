package com.flippingutilities.v2.ui.model;

import java.util.Collections;
import java.util.List;
import lombok.Value;

/** Everything held, by type. Totals exclude Kept (items you use aren't counted). */
@Value
public class HoldingsSnapshot
{
	public static final HoldingsSnapshot EMPTY = new HoldingsSnapshot(Collections.emptyList());

	List<HoldingRow> rows;

	public long atCost()
	{
		return atCost(null);
	}

	/** Cost of one type, or of everything counted (Flip stock + Investments) when type is null. */
	public long atCost(MoveTarget type)
	{
		return rows.stream().filter(r -> counted(r, type)).mapToLong(HoldingRow::getCostTotal).sum();
	}

	/** Worth now after tax, or null when no counted row has a price. Rows without a price count at cost. */
	public Long worthNow(MoveTarget type)
	{
		boolean any = false;
		long sum = 0;
		for (HoldingRow r : rows)
		{
			if (!counted(r, type))
			{
				continue;
			}
			if (r.getWorthNow() != null)
			{
				any = true;
				sum += r.getWorthNow();
			}
			else
			{
				sum += r.getCostTotal();
			}
		}
		return any ? sum : null;
	}

	public Long worthNow()
	{
		return worthNow(null);
	}

	public Long ifSoldNow(MoveTarget type)
	{
		Long worth = worthNow(type);
		return worth == null ? null : worth - atCost(type);
	}

	public Long ifSoldNow()
	{
		return ifSoldNow(null);
	}

	public long count(MoveTarget type)
	{
		return type == null ? rows.size() : rows.stream().filter(r -> r.getType() == type).count();
	}

	public long longHeldCount()
	{
		return rows.stream().filter(HoldingRow::isLongHeld).count();
	}

	private static boolean counted(HoldingRow r, MoveTarget type)
	{
		return type == null ? r.getType() != MoveTarget.KEPT : r.getType() == type;
	}
}
