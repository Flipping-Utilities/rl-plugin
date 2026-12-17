package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.TransactionRecord;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Singular;
import lombok.Value;

/**
 * One account's position in one item, from the ledger's open lots (after reservations and causal FIFO). Field names
 * follow W11's {@code live.Position} so the live adapter is a field copy: {@code heldQty}, {@code costTotal},
 * {@code heldSince}, {@code breakEven}, {@code profitIfSoldNow}, {@code lastSale}, {@code openLots}.
 */
@Value
@Builder(toBuilder = true)
public class LedgerPosition
{
	String accountId;
	int itemId;
	/** Units held in every pool. */
	long heldQty;
	/** Units held per pool (flip / merch / personal). */
	@Singular("pool")
	Map<Pool, Long> byPool;
	/** Exact cost of the held units whose cost is known (shares of their sources' totals). */
	long costTotal;
	/** Held units without a known cost (e.g. a movement in without a value). */
	long unknownCostQty;
	/** Order time of the oldest held unit, or null when nothing is held. */
	Long heldSince;
	/** Lowest unit sell price that gets the average cost back after tax, or null when nothing is held. */
	Long breakEven;
	/** Unit value now (price source), or null without a price. */
	Long valueNow;
	/** heldQty × (valueNow − tax) − costTotal, or null when nothing is held or there's no price. */
	Long profitIfSoldNow;
	/** Latest transaction of this item in the hot window (newest closing time), or null. */
	TransactionRecord lastSale;
	/**
	 * Time of the item's last fact on this account (its last sale, or its newest open lot's buy): a write-off dated then
	 * changes nothing that came after it (old stock used up at the upgrade, W4). Null when unknown.
	 */
	Long lastFactAt;
	/**
	 * Open lots, FIFO order. Unmodifiable and kept as given (no copy): for books still in compact form it is a lazy
	 * list that makes each entry on read.
	 */
	@Builder.Default
	List<Ledger.OpenUnits> openLots = Collections.emptyList();

	/** Average cost of one held unit with a known cost (rounded down), or null. */
	public Long avgCost()
	{
		long known = heldQty - unknownCostQty;
		return known > 0 ? costTotal / known : null;
	}

	/** Held units in the flip pool (what the live surfaces show by default). */
	public long flipQty()
	{
		Long q = byPool.get(Pool.FLIP);
		return q == null ? 0 : q;
	}
}
