package com.flippingutilities.itemview;

import lombok.Builder;
import lombok.Value;

import java.time.Instant;

/**
 * "Your history" block for one item, for the selected account (or all accounts).
 * Filled by the v2 ledger: profit is recognised at sale and exact (long gp); unknown-cost
 * units are reported apart and never valued at zero.
 */
@Value
@Builder
public class ItemHistorySummary {
    /** Sum of locked transaction profit for this item; excludes unknown-cost outputs. */
    long realizedProfit;
    /** Number of flip/margin/reverse transactions. */
    int flips;
    /** Units sold whose cost basis is unknown (no matching buy). */
    long unknownCostQty;
    /** Open lots in the flip pool: units bought and not yet sold, and what they cost. */
    long openLotQty;
    long openLotCost;
    /** Long-term merch pool holdings and their cost basis. */
    long merchQty;
    long merchCost;
    /** Last fill for this item, null if never traded. */
    Instant lastTradeAt;

    public boolean isEmpty() {
        return flips == 0 && unknownCostQty == 0 && openLotQty == 0 && merchQty == 0 && lastTradeAt == null;
    }

    public static ItemHistorySummary none() {
        return ItemHistorySummary.builder().build();
    }
}
