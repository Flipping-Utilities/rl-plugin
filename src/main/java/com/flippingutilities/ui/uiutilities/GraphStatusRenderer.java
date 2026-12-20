package com.flippingutilities.ui.uiutilities;

import net.runelite.client.ui.FontManager;

import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;

/** Shared status presentation for the offer overlay and quick-look tooltip. */
public final class GraphStatusRenderer {
    private static final java.awt.Color SKELETON = new java.awt.Color(0x2c, 0x2c, 0x2c);
    private static final java.awt.Color SKELETON_GRID = new java.awt.Color(0x22, 0x22, 0x22);

    /** Grey placeholder: three grid lines, a gently waving line and a row of short bars at the bottom. */
    static void skeleton(Graphics2D g, Rectangle b) {
        int left = b.x + 34;
        int right = b.x + b.width - 6;
        int top = b.y + 10;
        int bars = Math.max(top + 20, b.y + b.height - 34);
        g.setColor(SKELETON_GRID);
        for (int i = 0; i < 3; i++) {
            int y = top + (bars - 8 - top) * i / 2;
            g.drawLine(left, y, right, y);
            g.fillRect(b.x + 6, y - 2, 20, 4);
        }
        g.setColor(SKELETON);
        g.setStroke(new java.awt.BasicStroke(3f, java.awt.BasicStroke.CAP_ROUND, java.awt.BasicStroke.JOIN_ROUND));
        int mid = top + (bars - 8 - top) / 2;
        int amp = Math.max(4, (bars - top) / 6);
        int px = left;
        int py = mid;
        for (int x = left + 8; x <= right; x += 8) {
            int y = mid + (int) Math.round(Math.sin((x - left) / 37.0) * amp + Math.sin((x - left) / 11.0) * amp / 4.0);
            g.drawLine(px, py, x, y);
            px = x;
            py = y;
        }
        g.setStroke(new java.awt.BasicStroke(1f));
        for (int x = left; x + 4 <= right; x += 7) {
            int h = 6 + (int) Math.round(8 * Math.abs(Math.sin((x - left) / 23.0)));
            g.fillRect(x, b.y + b.height - 6 - h, 4, h);
        }
    }

    public void render(Graphics2D original, Rectangle bounds, GraphLoadState state, boolean retryButton) {
        Graphics2D graphics = (Graphics2D) original.create();
        try {
            graphics.clip(bounds);
            if (state == GraphLoadState.READY) {
                return;
            }
            int centerY = bounds.y + bounds.height / 2;
            if (state == GraphLoadState.LOADING) {
                // Static on purpose: no animation, so no repaint loop while a request is pending. A greyed
                // skeleton (grid, a placeholder line and volume bars) shows the shape of what is coming.
                skeleton(graphics, bounds);
                graphics.setFont(FontManager.getRunescapeSmallFont());
                graphics.setColor(CustomColors.CHART_LABEL);
                centered(graphics, bounds, "Loading prices...", centerY + 4);
                return;
            }
            graphics.setFont(FontManager.getRunescapeBoldFont());
            graphics.setColor(CustomColors.OFF_WHITE);
            centered(graphics, bounds, state == GraphLoadState.EMPTY
                ? "No price history yet" : "Price history unavailable", centerY - 22);
            graphics.setFont(FontManager.getRunescapeSmallFont());
            graphics.setColor(CustomColors.CHART_LABEL);
            centered(graphics, bounds, state == GraphLoadState.EMPTY
                ? "No prices were reported for this interval."
                : "Prices could not be loaded.", centerY - 3);
            if (state == GraphLoadState.EMPTY) {
                centered(graphics, bounds, "Try another interval or item.", centerY + 16);
            } else if (!retryButton) {
                centered(graphics, bounds, "Click the magnifier to retry.", centerY + 20);
            } else {
                Rectangle button = retryBounds(bounds);
                graphics.setColor(CustomColors.CHART_BUTTON_UNSELECTED_BG);
                graphics.fillRoundRect(button.x, button.y, button.width, button.height, 6, 6);
                graphics.setColor(CustomColors.CHART_BUTTON_SELECTED_BORDER);
                graphics.drawRoundRect(button.x, button.y, button.width, button.height, 6, 6);
                graphics.setColor(CustomColors.CHART_BUTTON_SELECTED_TEXT);
                centered(graphics, button, "Retry", button.y + 16);
            }
        } finally {
            graphics.dispose();
        }
    }

    public static Rectangle retryBounds(Rectangle chartBounds) {
        return new Rectangle(chartBounds.x + (chartBounds.width - 84) / 2,
            chartBounds.y + chartBounds.height / 2 + 10, 84, 25);
    }

    private void centered(Graphics2D graphics, Rectangle bounds, String text, int baseline) {
        FontMetrics metrics = graphics.getFontMetrics();
        graphics.drawString(text, bounds.x + (bounds.width - metrics.stringWidth(text)) / 2, baseline);
    }
}
