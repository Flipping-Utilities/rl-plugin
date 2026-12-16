package com.flippingutilities.itemview;

/** Remaining GE limit; the plugin adapter reads FlippingItem's existing limit tracking. */
public interface GeLimitSource {
    GeLimitState limitFor(int itemId, int catalogLimit);
}
