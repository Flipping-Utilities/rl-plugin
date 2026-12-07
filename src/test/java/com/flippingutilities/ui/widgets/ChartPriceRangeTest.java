package com.flippingutilities.ui.widgets;

import com.flippingutilities.ui.widgets.chart.PriceRange;
import org.junit.Test;

import java.awt.Font;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ChartPriceRangeTest {

    private final TimeSeriesChart chart = new TimeSeriesChart(
            ChartConfig.builder().labelFont(new Font(Font.DIALOG, Font.PLAIN, 12)).build());

    @Test
    public void narrowSpreadOnCheapItemIsNotAnchoredAtZero() {
        // e.g. steam runes trading between 96 and 103
        PriceRange adjusted = chart.adjustPriceRange(new PriceRange(96, 103));

        assertTrue("axis should not start at 0, was " + adjusted.min, adjusted.min > 80);
        assertTrue("data should fill most of the chart", (103 - 96) * 100 / adjusted.getRange() >= 50);
    }

    @Test
    public void marginIsSymmetricSoDataIsCentered() {
        PriceRange adjusted = chart.adjustPriceRange(new PriceRange(1_000, 2_000));

        assertEquals(1_000 - adjusted.min, adjusted.max - 2_000);
    }

    @Test
    public void flatLineStillHasNonZeroRange() {
        PriceRange adjusted = chart.adjustPriceRange(new PriceRange(10_000_000, 10_000_000));

        assertTrue(adjusted.getRange() > 0);
        assertEquals(10_000_000 - adjusted.min, adjusted.max - 10_000_000);
    }

    @Test
    public void tinyPricesNeverGoBelowZero() {
        PriceRange adjusted = chart.adjustPriceRange(new PriceRange(1, 3));

        assertTrue(adjusted.min >= 0);
        assertTrue(adjusted.max > 3);
    }
}
