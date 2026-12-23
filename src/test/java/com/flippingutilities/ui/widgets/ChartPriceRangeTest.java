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

    /** "1.8M" at both 1.75M and 1.80M, or 1.46B called "1.5B", put a price at the wrong height. */
    @Test
    public void axisLabelsHaveTheDecimalsOfTheirSteps() {
        assertEquals("1.75M", TimeSeriesChart.axisLabel(1_750_000, 50_000));
        assertEquals("1.80M", TimeSeriesChart.axisLabel(1_800_000, 50_000));
        assertEquals("1.46B", TimeSeriesChart.axisLabel(1_460_000_000, 20_000_000));
        assertEquals("15.0M", TimeSeriesChart.axisLabel(15_000_000, 500_000));
        assertEquals("620K", TimeSeriesChart.axisLabel(620_000, 20_000));
        assertEquals("112", TimeSeriesChart.axisLabel(112, 2));
        assertEquals("9,500", TimeSeriesChart.axisLabel(9_500, 100));
    }

    @Test
    public void tinyPricesNeverGoBelowZero() {
        PriceRange adjusted = chart.adjustPriceRange(new PriceRange(1, 3));

        assertTrue(adjusted.min >= 0);
        assertTrue(adjusted.max > 3);
    }
}
