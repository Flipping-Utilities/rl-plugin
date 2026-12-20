package com.flippingutilities.ui.uiutilities;

import java.awt.*;

public class CustomColors {
    public static final Color OUTDATED_COLOR = new Color(250, 74, 75);
    public static final Color PROFIT_COLOR = new Color(255, 175, 55);
    public static final Color DARK_GRAY = new Color(27, 27, 27);
    public static final Color TOMATO = new Color(255,99,71);
    public static final Color DARK_GRAY_LIGHTER = new Color(32, 32, 32);
    public static final Color OFF_WHITE = new Color(207, 201, 201);
    public static final Color CHEESE = new Color(255, 197, 0);
    public static final Color DISCORD_BLURPLE = new Color(88, 101, 242);
    public static final Color SOFT_ALCH = new Color(202, 186, 153);
    public static final Color IN_RANGE = new Color(53, 109, 169);
    public static final Color DMM = new Color(172, 55, 55);
    public static final Color IN_RANGE_SLOTS_TAB = new Color(55, 70, 70);
    public static final Color BETTER_THAN_WIKI_SLOTS_TAB = new Color(55, 70, 50);
    public static final Color OUT_OF_RANGE_SLOTS_TAB = new Color(67, 50, 50);

    public static final Color BUTTON_HIGHLIGHT = new Color(255, 215, 0, 80);
    public static final Color BUTTON_BORDER_HIGHLIGHT = new Color(255, 215, 0, 200);

    public static final Color CHART_BACKGROUND = new Color(0, 0, 0, 180);
    public static final Color CHART_GRID = new Color(50, 50, 50, 200);
    public static final Color CHART_FILL = new Color(80, 80, 80, 100);
    // Price series (docs/v2/sidebar.md, "Chart series"): never green/red (those mean a gain or a loss), never the
    // selection orange or the attention amber. Sell price (instant buy, the high line): light grey-white; buy price
    // (instant sell, the low line): violet.
    public static final Color CHART_INSTABUY = new Color(0xdc, 0xdc, 0xdc);
    public static final Color CHART_INSTASELL = new Color(0xa9, 0x8b, 0xff);
    // Text is a bit brighter than line for readability
    public static final Color CHART_INSTABUY_TEXT = new Color(0xf0, 0xf0, 0xf0);
    public static final Color CHART_INSTASELL_TEXT = new Color(0xc4, 0xae, 0xff);
    /** Break-even (dashed): pink, a chart-only hue, so it is never read as a warning or the selection. */
    public static final Color CHART_BREAK_EVEN = new Color(0xff, 0x8f, 0xc8);
    /** Your fills: neutral white triangles (up = you bought, down = you sold), the shape carries the side. */
    public static final Color CHART_FILL_MARK = new Color(0xf4, 0xf4, 0xf4);
    // Color for conditional display like hovered axis lines and data
    public static final Color CHART_ACCENT = new Color(0, 200, 255);
    public static final Color CHART_LABEL = new Color(200, 200, 200);
    public static final Color CHART_PANEL_BG = new Color(23, 23, 23, 240);
    public static final Color CHART_PANEL_BORDER = new Color(80, 80, 80);
    public static final Color CHART_BUTTON_SELECTED_BG = new Color(70, 70, 70);
    public static final Color CHART_BUTTON_SELECTED_BORDER = new Color(255, 215, 0);
    public static final Color CHART_BUTTON_SELECTED_TEXT = Color.WHITE;
    public static final Color CHART_BUTTON_UNSELECTED_BG = new Color(40, 40, 40);
    public static final Color CHART_BUTTON_UNSELECTED_BORDER = new Color(100, 100, 100);
    public static final Color CHART_BUTTON_UNSELECTED_TEXT = new Color(180, 180, 180);

}
