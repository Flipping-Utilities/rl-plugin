package com.flippingutilities.ui.widgets;

import lombok.Builder;
import lombok.Getter;

import java.awt.Color;
import java.awt.Font;

import com.flippingutilities.ui.uiutilities.CustomColors;

@Getter
@Builder
public final class ChartConfig {

    @Builder.Default
    private final int width = 320;

    @Builder.Default
    private final int height = 200;

    @Builder.Default
    private final int topPadding = 15;

    @Builder.Default
    private final int bottomPadding = 25;

    @Builder.Default
    private final int rightPadding = 15;


    @Builder.Default
    private final Color backgroundColor = CustomColors.CHART_BACKGROUND;

    @Builder.Default
    private final Color gridColor = CustomColors.CHART_GRID;
    @Builder.Default
    private final Color fillColor = CustomColors.CHART_FILL;

    @Builder.Default
    private final Color highLineColor = CustomColors.CHART_INSTABUY;

    @Builder.Default
    private final Color lowLineColor = CustomColors.CHART_INSTASELL;

    @Builder.Default
    private final Color referenceLineColor = CustomColors.CHART_ACCENT;

    @Builder.Default
    private final Color labelColor = CustomColors.CHART_LABEL;

    @Builder.Default
    private final float lineStroke = 1.3f;

    @Builder.Default
    private final float gridStroke = 0.5f;

    @Builder.Default
    private final float referenceStroke = 1.3f;

    private final Font labelFont;

    /** Draw per-point volume bars in a band under the price lines (needs volumes in the series). */
    @Builder.Default
    private final boolean volumeBars = false;

    /** Share of the plot height given to the volume band. */
    @Builder.Default
    private final double volumeBandRatio = 0.26;

    /** Target bar pitch in px; points are summed into one bar per pitch so bars stay visible. */
    @Builder.Default
    private final int volumeBarPitch = 3;

    @Builder.Default
    private final Color volumeBuyColor = new Color(0, 200, 0, 110);

    @Builder.Default
    private final Color volumeSellColor = new Color(200, 0, 0, 110);

    /** Hatch the stretches of the time axis with no price data (before the first / after the last point). */
    @Builder.Default
    private final boolean markNoData = false;

    /**
     * Dash pattern for the low (buy price) line, or null for a solid line: tells the two price lines apart without
     * their colours (green and red are the pair colour-blind users can't separate).
     */
    private final float[] lowLineDash;
}
