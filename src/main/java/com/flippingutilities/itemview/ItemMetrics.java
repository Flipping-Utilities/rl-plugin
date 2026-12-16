package com.flippingutilities.itemview;

import com.flippingutilities.utilities.Constants;
import com.flippingutilities.utilities.GeTax;
import lombok.Value;

/**
 * Derived numbers for the item page. Pure and cheap: computed on the EDT from a quote.
 * Flip convention: buy at the insta-sell (low) price, sell at the insta-buy (high) price.
 */
@Value
public class ItemMetrics {
    /** Tax paid selling one unit at insta-buy; null when there is no insta-buy price. */
    Long taxEach;
    /** Insta-buy after tax minus insta-sell; null unless both prices are known. */
    Long marginAfterTax;
    /** marginAfterTax / insta-sell, as a fraction; null when the margin is unknown. */
    Double roi;
    /** marginAfterTax x remaining limit; null when either is unknown. */
    Long potentialProfit;

    public static ItemMetrics of(int itemId, MarketQuote quote, GeLimitState limit) {
        Long tax = null;
        Long margin = null;
        Double roi = null;
        Long potential = null;
        if (quote.getInstaBuy() != null && quote.getInstaBuy() > 0) {
            long high = quote.getInstaBuy();
            tax = high - postTax(itemId, high);
            if (quote.getInstaSell() != null && quote.getInstaSell() > 0) {
                long low = quote.getInstaSell();
                margin = postTax(itemId, high) - low;
                roi = (double) margin / low;
                if (limit != null && limit.getTotal() > 0) {
                    potential = margin * Math.max(0, limit.getRemaining());
                }
            }
        }
        return new ItemMetrics(tax, margin, roi, potential);
    }

    /** Current tax rules, including the exempt items (GeTax alone ignores exemptions). */
    static long postTax(int itemId, long price) {
        if (Constants.TAX_EXEMPT_ITEMS.contains(itemId) || Constants.NEW_TAX_EXEMPT_ITEMS.contains(itemId)) {
            return price;
        }
        return GeTax.getPostTaxPrice(price);
    }
}
