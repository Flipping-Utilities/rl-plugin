package com.flippingutilities.itemview;

import lombok.Value;

/**
 * Latest market snapshot of one item. Null = the source has no data for that field
 * (never 0, so "no data" and "worthless" stay distinct).
 */
@Value
public class MarketQuote {
    /** Latest insta-buy (high) price. */
    Long instaBuy;
    /** Latest insta-sell (low) price. */
    Long instaSell;
    /** Epoch seconds of the insta-buy / insta-sell trades. */
    Long instaBuyTime;
    Long instaSellTime;
    /** Units traded over the last 24h (both sides). */
    Long dailyVolume;

    public static MarketQuote empty() {
        return new MarketQuote(null, null, null, null, null);
    }

    public MarketQuote withDailyVolume(Long volume) {
        return new MarketQuote(instaBuy, instaSell, instaBuyTime, instaSellTime, volume);
    }
}
