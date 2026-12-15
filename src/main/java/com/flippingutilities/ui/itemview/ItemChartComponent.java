package com.flippingutilities.ui.itemview;

import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import com.flippingutilities.ui.uiutilities.GraphStatusRenderer;
import com.flippingutilities.ui.widgets.ChartConfig;
import com.flippingutilities.ui.widgets.TimeSeriesChart;
import net.runelite.client.ui.FontManager;

import javax.swing.JComponent;
import javax.swing.Timer;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.function.Consumer;

/**
 * Swing host for the overlay's TimeSeriesChart (a LayoutableRenderableEntity, so it renders to
 * any Graphics2D). Paints load states with the shared GraphStatusRenderer. The loading animation
 * timer only runs while LOADING and on screen.
 */
public final class ItemChartComponent extends JComponent {
    private final TimeSeriesChart chart;
    private final GraphStatusRenderer status = new GraphStatusRenderer();
    private final Timer animation;
    private GraphLoadState state = GraphLoadState.LOADING;
    private Runnable onRetry = () -> { };
    private Consumer<TimeseriesPoint> onHover = p -> { };

    public ItemChartComponent(int height) {
        chart = new TimeSeriesChart(ChartConfig.builder()
            .labelFont(FontManager.getRunescapeSmallFont())
            .rightPadding(6)
            .topPadding(8)
            .bottomPadding(18)
            .build());
        setPreferredSize(new Dimension(0, height));
        setMinimumSize(new Dimension(0, height));
        animation = new Timer(40, e -> {
            if (state == GraphLoadState.LOADING && isShowing()) {
                repaint();
            } else {
                ((Timer) e.getSource()).stop();
            }
        });
        MouseAdapter mouse = new MouseAdapter() {
            @Override
            public void mouseMoved(MouseEvent e) {
                if (state != GraphLoadState.READY) {
                    setCursor(java.awt.Cursor.getPredefinedCursor(retryHit(e.getPoint())
                        ? java.awt.Cursor.HAND_CURSOR : java.awt.Cursor.DEFAULT_CURSOR));
                    return;
                }
                TimeseriesPoint p = chart.getHoveredDataPoint(e.getX(), e.getY());
                chart.setHoveredPoint(p);
                onHover.accept(p);
                repaint();
            }

            @Override
            public void mouseExited(MouseEvent e) {
                chart.setHoveredPoint(null);
                onHover.accept(null);
                repaint();
            }

            @Override
            public void mouseClicked(MouseEvent e) {
                if (retryHit(e.getPoint())) {
                    onRetry.run();
                }
            }
        };
        addMouseListener(mouse);
        addMouseMotionListener(mouse);
    }

    private boolean retryHit(Point p) {
        return state == GraphLoadState.FAILED
            && GraphStatusRenderer.retryBounds(new Rectangle(0, 0, getWidth(), getHeight())).contains(p);
    }

    public void setOnRetry(Runnable onRetry) {
        this.onRetry = onRetry;
    }

    public void setOnHover(Consumer<TimeseriesPoint> onHover) {
        this.onHover = onHover;
    }

    public void showLoading() {
        state = GraphLoadState.LOADING;
        chart.setHoveredPoint(null);
        animation.start();
        repaint();
    }

    public void showError() {
        state = GraphLoadState.FAILED;
        repaint();
    }

    public void showData(TimeseriesResponse response, Timestep timestep) {
        chart.setDataSeries(response, timestep, 0);
        chart.setHoveredPoint(null);
        state = chart.hasData() ? GraphLoadState.READY : GraphLoadState.EMPTY;
        repaint();
    }

    public GraphLoadState getState() {
        return state;
    }

    @Override
    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        try {
            g2.setColor(CustomColors.CHART_PANEL_BG);
            g2.fillRect(0, 0, getWidth(), getHeight());
            Rectangle bounds = new Rectangle(0, 0, getWidth(), getHeight());
            if (state == GraphLoadState.READY) {
                chart.setPreferredLocation(new Point(0, 0));
                chart.setPreferredSize(new Dimension(getWidth(), getHeight()));
                chart.render(g2);
            } else {
                status.render(g2, bounds, state, true);
            }
        } finally {
            g2.dispose();
        }
    }
}
