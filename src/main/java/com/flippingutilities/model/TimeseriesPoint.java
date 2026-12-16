package com.flippingutilities.model;

import com.flippingutilities.utilities.LenientLongAdapter;
import com.google.gson.annotations.JsonAdapter;
import lombok.Getter;

/**
 * One point of a wiki v2 timeseries. Prices may exceed 32 bit integers and averages may
 * include decimal points (see LenientLongAdapter); null means no trades of that side in
 * the interval.
 */
@Getter
public final class TimeseriesPoint {
    private final long timestamp;

    @JsonAdapter(LenientLongAdapter.class)
    private final Long avgHighPrice;

    @JsonAdapter(LenientLongAdapter.class)
    private final Long avgLowPrice;

    /** Units traded at the high (insta-buy) side in the interval; null when the source omits it. */
    @JsonAdapter(LenientLongAdapter.class)
    private final Long highPriceVolume;

    /** Units traded at the low (insta-sell) side in the interval; null when the source omits it. */
    @JsonAdapter(LenientLongAdapter.class)
    private final Long lowPriceVolume;

    public TimeseriesPoint(long timestamp, Long avgHighPrice, Long avgLowPrice) {
        this(timestamp, avgHighPrice, avgLowPrice, null, null);
    }

    public TimeseriesPoint(long timestamp, Long avgHighPrice, Long avgLowPrice,
                           Long highPriceVolume, Long lowPriceVolume) {
        this.timestamp = timestamp;
        this.avgHighPrice = avgHighPrice;
        this.avgLowPrice = avgLowPrice;
        this.highPriceVolume = highPriceVolume;
        this.lowPriceVolume = lowPriceVolume;
    }
}
