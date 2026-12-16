package com.flippingutilities.itemview;

import com.flippingutilities.model.FlippingItem;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

/**
 * Remaining GE limit from the existing v1 tracking (FlippingItem history of the logged-in
 * account). The v2 ledger can replace this with a query over buy fills of the last 4h.
 */
public final class FlippingItemLimitSource implements GeLimitSource {
    private final Supplier<List<FlippingItem>> loggedInAccountItems;

    public FlippingItemLimitSource(Supplier<List<FlippingItem>> loggedInAccountItems) {
        this.loggedInAccountItems = loggedInAccountItems;
    }

    @Override
    public GeLimitState limitFor(int itemId, int catalogLimit) {
        List<FlippingItem> items = loggedInAccountItems.get();
        if (items == null) {
            return GeLimitState.untracked(catalogLimit);
        }
        for (FlippingItem item : items) {
            if (item.getItemId() != itemId) {
                continue;
            }
            item.validateGeProperties();
            int total = item.getTotalGELimit() > 0 ? item.getTotalGELimit() : catalogLimit;
            Instant reset = item.getGeLimitResetTime();
            boolean windowOpen = reset != null && reset.isAfter(Instant.now());
            int remaining = windowOpen ? Math.max(0, total - item.getItemsBoughtThisLimitWindow()) : total;
            return new GeLimitState(total, remaining, windowOpen ? reset : null);
        }
        return GeLimitState.untracked(catalogLimit);
    }
}
