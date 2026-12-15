package com.flippingutilities.itemview;

/**
 * Seam for the v2 ledger. Called on a background executor, never on the EDT: an implementation
 * may read journals or aggregate indexes. Must not re-match trades (reports only read locked
 * transactions), so repeated calls are cheap and stable.
 */
public interface ItemHistorySource {
    ItemHistorySummary summarize(int itemId);

    ItemHistorySource NONE = itemId -> ItemHistorySummary.none();
}
