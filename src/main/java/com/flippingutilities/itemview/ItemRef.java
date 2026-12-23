package com.flippingutilities.itemview;

import lombok.Value;

/** A tradeable item as the search finds it. */
@Value
public class ItemRef {
    int id;
    String name;
}
