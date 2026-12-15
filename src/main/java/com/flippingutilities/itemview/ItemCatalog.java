package com.flippingutilities.itemview;

import java.util.List;

/**
 * Searchable list of tradeable items. Implementations must be safe to call off the EDT and
 * off the client thread (the RuneLite one only reads ItemManager's price/stat maps).
 */
public interface ItemCatalog {
    /** Best matches first, at most {@code max}. Empty for blank queries. */
    List<ItemRef> search(String query, int max);

    /** The item, or null when it is unknown / not tradeable. */
    ItemRef get(int itemId);
}
