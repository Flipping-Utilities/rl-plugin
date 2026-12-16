package com.flippingutilities.itemview;

import lombok.Value;

import java.time.Instant;

/** GE buy limit for the logged-in account. total 0 = unknown limit. */
@Value
public class GeLimitState {
    int total;
    /** Units still buyable in this 4h window; equals total when nothing was bought. */
    int remaining;
    /** When the window resets; null when no buy started a window. */
    Instant resetAt;

    public static GeLimitState untracked(int total) {
        return new GeLimitState(total, total, null);
    }
}
