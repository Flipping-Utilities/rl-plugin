package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TxKind;
import java.util.Map;
import lombok.Value;

/**
 * Totals of a period from saved transactions only (never re-matched): whole months come from the per-month index,
 * partial months from the transactions themselves. Missing buys are counted for whole months only.
 */
@Value
public class PeriodTotals
{
	long from;
	long to;
	Row total;
	Map<Integer, Row> byItem;
	Map<TxKind, Row> byKind;
	Map<Pool, Row> byPool;
	Map<String, Row> byAccount;
	/** Whether some partial month was outside the hot window and had to be read from disk. */
	boolean loadedFromDisk;

	@Value
	public static class Row
	{
		long count;
		long qty;
		long proceeds;
		long tax;
		long cost;
		long profit;
		long unknownCount;
		long missingQty;
		long missingProceeds;

		static Row of(long[] v)
		{
			return new Row(v[IndexMath.COUNT], v[IndexMath.QTY], v[IndexMath.PROCEEDS], v[IndexMath.TAX], v[IndexMath.COST],
				v[IndexMath.PROFIT], v[IndexMath.UNKNOWN], v[IndexMath.MISSING_QTY], v[IndexMath.MISSING_PROCEEDS]);
		}
	}
}
