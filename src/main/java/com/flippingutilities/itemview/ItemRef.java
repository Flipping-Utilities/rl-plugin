package com.flippingutilities.itemview;

import lombok.Value;

/** A tradeable item as the lookup knows it. geLimit 0 = unknown. */
@Value
public class ItemRef {
    int id;
    String name;
    /** null = unknown (ItemManager only knows it from ItemComposition, client thread only). */
    Boolean members;
    int geLimit;
}
