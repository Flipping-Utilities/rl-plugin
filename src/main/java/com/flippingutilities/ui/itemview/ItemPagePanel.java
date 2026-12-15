package com.flippingutilities.ui.itemview;

import com.flippingutilities.itemview.GeLimitSource;
import com.flippingutilities.itemview.GeLimitState;
import com.flippingutilities.itemview.ItemHistorySource;
import com.flippingutilities.itemview.ItemHistorySummary;
import com.flippingutilities.itemview.ItemMetrics;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.CustomColors;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.util.QuantityFormatter;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextArea;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridBagConstraints;
import java.awt.GridBagLayout;
import java.awt.Insets;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Item page: header, price chart with timestep switch, market stats, GE limit and the
 * "your history" block. All loads are asynchronous; results are applied on the EDT executor and
 * dropped when the user has moved to another item or timestep meanwhile (generation counters).
 */
public final class ItemPagePanel extends JPanel {
    static final String DASH = "–";
    private static final Color LABEL = ColorScheme.LIGHT_GRAY_COLOR;
    private static final Color VALUE = Color.WHITE;
    private static final Color GOOD = ColorScheme.PROGRESS_COMPLETE_COLOR;
    private static final Color BAD = CustomColors.TOMATO;
    private static final Color WARN = CustomColors.CHEESE;

    private final MarketDataSource market;
    private final GeLimitSource limits;
    private final ItemHistorySource history;
    private final ItemIcons icons;
    private final Executor background;
    private final Executor edt;
    private final Clock clock;

    private final JLabel icon = new JLabel();
    private final JTextArea name = new JTextArea();
    private final JLabel subtitle = new JLabel();
    private final ItemChartComponent chart = new ItemChartComponent(150);
    private final JLabel chartCaption = new JLabel(" ");
    private final Map<Timestep, JLabel> timestepButtons = new EnumMap<>(Timestep.class);

    private final StatsGrid market_ = new StatsGrid();
    private final JLabel instaBuy;
    private final JLabel instaSell;
    private final JLabel margin;
    private final JLabel tax;
    private final JLabel roi;
    private final JLabel volume;
    private final JLabel limit;
    private final JLabel potential;
    private final JLabel quoteError = new JLabel();

    private final StatsGrid history_ = new StatsGrid();
    private final JLabel realized;
    private final JLabel flips;
    private final JLabel openLots;
    private final JLabel unknownCost;
    private final JLabel merch;
    private final JLabel lastTrade;
    private final JLabel noHistory = new JLabel();

    private ItemRef item;
    private Timestep timestep = Timestep.FIVE_MINUTES;
    private MarketQuote quote;
    private GeLimitState limitState;
    private long itemGeneration;
    private long chartGeneration;
    private Runnable onBack = () -> { };

    public ItemPagePanel(MarketDataSource market, GeLimitSource limits, ItemHistorySource history,
                         ItemIcons icons, Executor background, Executor edt, Clock clock) {
        this.market = market;
        this.limits = limits;
        this.history = history;
        this.icons = icons;
        this.background = background;
        this.edt = edt;
        this.clock = clock;

        setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        setBackground(ColorScheme.DARK_GRAY_COLOR);

        add(header());
        add(chartSection());

        instaBuy = market_.row("Insta buy");
        instaSell = market_.row("Insta sell");
        margin = market_.row("Margin after tax");
        tax = market_.row("Tax");
        roi = market_.row("ROI");
        volume = market_.row("24h volume");
        limit = market_.row("GE limit");
        potential = market_.row("Potential profit");
        quoteError.setFont(FontManager.getRunescapeSmallFont());
        quoteError.setForeground(BAD);
        quoteError.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        quoteError.setVisible(false);
        quoteError.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                loadQuote(itemGeneration);
            }
        });
        add(section("Market", market_, quoteError));

        realized = history_.row("Realized profit");
        flips = history_.row("Flips");
        openLots = history_.row("Open lots");
        unknownCost = history_.row("Unknown cost");
        merch = history_.row("Merch holdings");
        lastTrade = history_.row("Last trade");
        noHistory.setFont(FontManager.getRunescapeSmallFont());
        noHistory.setForeground(LABEL);
        noHistory.setText("You have not traded this item.");
        noHistory.setVisible(false);
        add(section("Your history", history_, noHistory));

        chart.setOnRetry(this::loadChart);
        chart.setOnHover(this::updateCaption);
    }

    public void setOnBack(Runnable onBack) {
        this.onBack = onBack;
    }

    /** Must run on the EDT. */
    public void showItem(ItemRef item) {
        this.item = item;
        long gen = ++itemGeneration;
        name.setText(item.getName() == null ? "Item " + item.getId() : item.getName());
        String members = item.getMembers() == null ? "" : item.getMembers() ? "Members" : "Free-to-play";
        String lim = item.getGeLimit() > 0 ? "limit " + QuantityFormatter.formatNumber(item.getGeLimit()) : "";
        subtitle.setText(members.isEmpty() || lim.isEmpty() ? members + lim : members + " · " + lim);
        icons.apply(item.getId(), icon);
        quote = null;
        limitState = GeLimitState.untracked(item.getGeLimit());
        market_.setAll("…", LABEL);
        history_.setAll("…", LABEL);
        quoteError.setVisible(false);
        noHistory.setVisible(false);
        history_.setVisible(true);
        loadQuote(gen);
        loadChart();
        loadSideData(gen);
        revalidate();
        repaint();
    }

    /** Re-read prices, e.g. after the 60 s live price feed ticked. Must run on the EDT. */
    public void refreshQuote() {
        if (item != null) {
            loadQuote(itemGeneration);
        }
    }

    public void selectTimestep(Timestep t) {
        timestep = t;
        timestepButtons.forEach((k, b) -> styleButton(b, k == t));
        loadChart();
    }

    ItemChartComponent chart() {
        return chart;
    }

    private void loadQuote(long gen) {
        int id = item.getId();
        quoteError.setVisible(false);
        market.quote(id).whenComplete((q, e) -> edt.execute(() -> {
            if (gen != itemGeneration) {
                return;
            }
            if (e != null) {
                if (quote == null) {
                    market_.setAll(DASH, LABEL);
                }
                quoteError.setText("Prices unavailable · click to retry");
                quoteError.setVisible(true);
                applyLimit();
                return;
            }
            quote = q;
            applyQuote();
        }));
    }

    private void loadChart() {
        if (item == null) {
            return;
        }
        long gen = ++chartGeneration;
        Timestep t = timestep;
        chart.showLoading();
        chartCaption.setText(" ");
        market.series(item.getId(), t).whenComplete((r, e) -> edt.execute(() -> {
            if (gen != chartGeneration) {
                return;
            }
            if (e != null) {
                chart.showError();
            } else {
                chart.showData(r, t);
            }
            updateCaption(null);
        }));
    }

    private void loadSideData(long gen) {
        int id = item.getId();
        int catalogLimit = item.getGeLimit();
        background.execute(() -> {
            GeLimitState l;
            ItemHistorySummary h;
            try {
                l = limits.limitFor(id, catalogLimit);
            } catch (RuntimeException e) {
                l = GeLimitState.untracked(catalogLimit);
            }
            try {
                h = history.summarize(id);
            } catch (RuntimeException e) {
                h = null;
            }
            GeLimitState limitResult = l;
            ItemHistorySummary historyResult = h;
            edt.execute(() -> {
                if (gen != itemGeneration) {
                    return;
                }
                limitState = limitResult;
                applyLimit();
                applyHistory(historyResult);
            });
        });
    }

    private void applyQuote() {
        MarketQuote q = quote;
        instaBuy.setText(price(q.getInstaBuy(), q.getInstaBuyTime()));
        instaBuy.setForeground(priceColor(q.getInstaBuy(), q.getInstaBuyTime()));
        instaSell.setText(price(q.getInstaSell(), q.getInstaSellTime()));
        instaSell.setForeground(priceColor(q.getInstaSell(), q.getInstaSellTime()));
        volume.setText(q.getDailyVolume() == null ? DASH : QuantityFormatter.formatNumber(q.getDailyVolume()));
        volume.setForeground(q.getDailyVolume() == null ? LABEL : VALUE);
        applyLimit();
    }

    private void applyLimit() {
        GeLimitState l = limitState;
        if (l == null || l.getTotal() <= 0) {
            limit.setText("unknown");
            limit.setForeground(LABEL);
        } else if (l.getResetAt() == null) {
            limit.setText(QuantityFormatter.formatNumber(l.getTotal()));
            limit.setForeground(VALUE);
        } else {
            limit.setText(QuantityFormatter.formatNumber(l.getRemaining()) + " / "
                + QuantityFormatter.formatNumber(l.getTotal()) + " · " + until(l.getResetAt()));
            limit.setForeground(l.getRemaining() == 0 ? BAD : VALUE);
        }
        if (quote == null) {
            return;
        }
        ItemMetrics m = ItemMetrics.of(item.getId(), quote, l);
        tax.setText(m.getTaxEach() == null ? DASH : QuantityFormatter.formatNumber(m.getTaxEach()));
        tax.setForeground(m.getTaxEach() == null ? LABEL : VALUE);
        signed(margin, m.getMarginAfterTax());
        if (m.getRoi() == null) {
            roi.setText(DASH);
            roi.setForeground(LABEL);
        } else {
            roi.setText(String.format("%.2f%%", m.getRoi() * 100));
            roi.setForeground(m.getRoi() >= 0 ? GOOD : BAD);
        }
        signed(potential, m.getPotentialProfit());
    }

    private void applyHistory(ItemHistorySummary h) {
        if (h == null) {
            history_.setAll(DASH, LABEL);
            noHistory.setText("History unavailable.");
            noHistory.setVisible(true);
            return;
        }
        if (h.isEmpty()) {
            history_.setVisible(false);
            noHistory.setText("You have not traded this item.");
            noHistory.setVisible(true);
            return;
        }
        history_.setVisible(true);
        noHistory.setVisible(false);
        signed(realized, h.getRealizedProfit());
        flips.setText(QuantityFormatter.formatNumber(h.getFlips()));
        flips.setForeground(VALUE);
        if (h.getOpenLotQty() > 0) {
            openLots.setText(QuantityFormatter.formatNumber(h.getOpenLotQty()) + " @ "
                + QuantityFormatter.quantityToStackSize(h.getOpenLotCost() / h.getOpenLotQty()));
            openLots.setForeground(VALUE);
        } else {
            openLots.setText("none");
            openLots.setForeground(LABEL);
        }
        if (h.getUnknownCostQty() > 0) {
            unknownCost.setText(QuantityFormatter.formatNumber(h.getUnknownCostQty()) + " sold");
            unknownCost.setForeground(WARN);
            unknownCost.setToolTipText("Sold units with no matching buy: not counted in profit. Review them.");
        } else {
            unknownCost.setText("none");
            unknownCost.setForeground(LABEL);
        }
        if (h.getMerchQty() > 0) {
            String text = QuantityFormatter.formatNumber(h.getMerchQty()) + " · cost "
                + QuantityFormatter.quantityToStackSize(h.getMerchCost());
            merch.setForeground(VALUE);
            if (quote != null && quote.getInstaSell() != null) {
                long now = quote.getInstaSell() * h.getMerchQty();
                merch.setToolTipText("Worth " + QuantityFormatter.formatNumber(now) + " gp at insta sell ("
                    + (now >= h.getMerchCost() ? "+" : "") + QuantityFormatter.formatNumber(now - h.getMerchCost())
                    + " unrealized)");
            }
            merch.setText(text);
        } else {
            merch.setText("none");
            merch.setForeground(LABEL);
        }
        lastTrade.setText(h.getLastTradeAt() == null ? DASH : ago(h.getLastTradeAt()));
        lastTrade.setForeground(VALUE);
    }

    private void updateCaption(TimeseriesPoint p) {
        if (p == null) {
            chartCaption.setForeground(LABEL);
            chartCaption.setText(market.attribution());
            return;
        }
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern(
            timestep == Timestep.FIVE_MINUTES ? "HH:mm" : "MMM d HH:mm").withZone(ZoneId.systemDefault());
        String hi = p.getAvgHighPrice() == null ? DASH : QuantityFormatter.quantityToStackSize(p.getAvgHighPrice());
        String lo = p.getAvgLowPrice() == null ? DASH : QuantityFormatter.quantityToStackSize(p.getAvgLowPrice());
        long vol = (p.getHighPriceVolume() == null ? 0 : p.getHighPriceVolume())
            + (p.getLowPriceVolume() == null ? 0 : p.getLowPriceVolume());
        chartCaption.setForeground(VALUE);
        chartCaption.setText(String.format("<html>%s <font color='#00dc64'>%s</font> "
                + "<font color='#ff5050'>%s</font> vol %s</html>",
            fmt.format(Instant.ofEpochSecond(p.getTimestamp())), hi, lo, QuantityFormatter.formatNumber(vol)));
    }

    private String price(Long value, Long time) {
        if (value == null) {
            return "no data";
        }
        String s = QuantityFormatter.formatNumber(value);
        return time == null ? s : s + " · " + ago(Instant.ofEpochSecond(time));
    }

    /** Amber when the last trade on that side is over an hour old: margins built on it are guesses. */
    private Color priceColor(Long value, Long time) {
        if (value == null) {
            return LABEL;
        }
        return time != null && clock.instant().getEpochSecond() - time > 3600 ? WARN : VALUE;
    }

    private static void signed(JLabel label, Long v) {
        if (v == null) {
            label.setText(DASH);
            label.setForeground(LABEL);
            return;
        }
        label.setText((v > 0 ? "+" : "") + QuantityFormatter.formatNumber(v));
        label.setForeground(v >= 0 ? GOOD : BAD);
    }

    private String ago(Instant at) {
        long s = Math.max(0, Duration.between(at, clock.instant()).getSeconds());
        if (s < 60) {
            return s + "s";
        }
        if (s < 3600) {
            return s / 60 + "m";
        }
        if (s < 86400) {
            return s / 3600 + "h";
        }
        return s / 86400 + "d";
    }

    private String until(Instant at) {
        long s = Math.max(0, Duration.between(clock.instant(), at).getSeconds());
        return s >= 3600 ? (s / 3600) + "h" + String.format("%02d", (s % 3600) / 60) : (s / 60) + "m";
    }

    // ---- layout ----

    private JPanel header() {
        JPanel p = new JPanel(new BorderLayout(6, 0));
        p.setBackground(ColorScheme.DARKER_GRAY_COLOR);
        p.setBorder(new EmptyBorder(6, 4, 6, 6));
        JLabel back = new JLabel("‹");
        back.setFont(FontManager.getRunescapeBoldFont().deriveFont(20f));
        back.setForeground(LABEL);
        back.setToolTipText("Back to results");
        back.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        back.setBorder(new EmptyBorder(0, 2, 0, 2));
        back.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                onBack.run();
            }
        });
        icon.setPreferredSize(new Dimension(36, 32));
        icon.setHorizontalAlignment(JLabel.CENTER);
        JPanel west = new JPanel(new BorderLayout(2, 0));
        west.setOpaque(false);
        west.add(back, BorderLayout.WEST);
        west.add(icon, BorderLayout.CENTER);

        name.setEditable(false);
        name.setFocusable(false);
        name.setLineWrap(true);
        name.setWrapStyleWord(true);
        name.setOpaque(false);
        name.setFont(FontManager.getRunescapeBoldFont());
        name.setForeground(VALUE);
        name.setBorder(null);
        subtitle.setFont(FontManager.getRunescapeSmallFont());
        subtitle.setForeground(LABEL);
        JPanel text = new JPanel(new BorderLayout());
        text.setOpaque(false);
        text.add(name, BorderLayout.CENTER);
        text.add(subtitle, BorderLayout.SOUTH);

        p.add(west, BorderLayout.WEST);
        p.add(text, BorderLayout.CENTER);
        // A wrapping JTextArea only knows its height once it has a width: re-layout on resize
        // when the wrapped height changed (long names such as the Trailblazer armour sets).
        name.addComponentListener(new java.awt.event.ComponentAdapter() {
            private int lastHeight = -1;

            @Override
            public void componentResized(java.awt.event.ComponentEvent e) {
                int h = name.getPreferredSize().height;
                if (h != lastHeight) {
                    lastHeight = h;
                    p.revalidate();
                }
            }
        });
        return full(p);
    }

    private JPanel chartSection() {
        JPanel p = new JPanel(new BorderLayout(0, 2));
        p.setBackground(ColorScheme.DARK_GRAY_COLOR);
        p.setBorder(new EmptyBorder(6, 0, 4, 0));

        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 0));
        buttons.setOpaque(false);
        String[] labels = {"1d", "1w", "1m", "1y"};
        Timestep[] steps = {Timestep.FIVE_MINUTES, Timestep.ONE_HOUR, Timestep.SIX_HOURS, Timestep.TWENTY_FOUR_HOURS};
        for (int i = 0; i < steps.length; i++) {
            Timestep t = steps[i];
            JLabel b = new JLabel(labels[i], JLabel.CENTER);
            b.setFont(FontManager.getRunescapeSmallFont());
            b.setOpaque(true);
            b.setPreferredSize(new Dimension(34, 18));
            b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            b.setToolTipText(t.getDisplayName());
            b.addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    selectTimestep(t);
                }
            });
            styleButton(b, t == timestep);
            timestepButtons.put(t, b);
            buttons.add(b);
        }
        chartCaption.setFont(FontManager.getRunescapeSmallFont());
        chartCaption.setForeground(LABEL);
        chartCaption.setHorizontalAlignment(JLabel.CENTER);

        p.add(buttons, BorderLayout.NORTH);
        p.add(chart, BorderLayout.CENTER);
        p.add(chartCaption, BorderLayout.SOUTH);
        return full(p);
    }

    private static void styleButton(JLabel b, boolean selected) {
        b.setBackground(selected ? CustomColors.CHART_BUTTON_SELECTED_BG : CustomColors.CHART_BUTTON_UNSELECTED_BG);
        b.setForeground(selected ? CustomColors.CHART_BUTTON_SELECTED_TEXT : CustomColors.CHART_BUTTON_UNSELECTED_TEXT);
        b.setBorder(BorderFactory.createLineBorder(selected
            ? CustomColors.CHART_BUTTON_SELECTED_BORDER : CustomColors.CHART_BUTTON_UNSELECTED_BORDER));
    }

    private static JPanel section(String title, JPanel grid, JLabel footer) {
        JPanel p = new JPanel(new BorderLayout(0, 4));
        p.setBackground(ColorScheme.DARKER_GRAY_COLOR);
        p.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(4, 0, 0, 0, ColorScheme.DARK_GRAY_COLOR),
            new EmptyBorder(6, 8, 6, 8)));
        JLabel t = new JLabel(title);
        t.setFont(FontManager.getRunescapeBoldFont());
        t.setForeground(ColorScheme.GRAND_EXCHANGE_PRICE);
        p.add(t, BorderLayout.NORTH);
        p.add(grid, BorderLayout.CENTER);
        p.add(footer, BorderLayout.SOUTH);
        return full(p);
    }

    private static JPanel full(JPanel p) {
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setMaximumSize(new Dimension(Integer.MAX_VALUE, Integer.MAX_VALUE));
        return p;
    }

    /** Two-column label/value grid; values right-aligned and allowed to shrink with ellipsis. */
    static final class StatsGrid extends JPanel {
        private final java.util.List<JLabel> values = new java.util.ArrayList<>();
        private int rows;

        StatsGrid() {
            super(new GridBagLayout());
            setOpaque(false);
        }

        JLabel row(String label) {
            JLabel l = new JLabel(label);
            l.setFont(FontManager.getRunescapeSmallFont());
            l.setForeground(LABEL);
            JLabel v = new JLabel(DASH, JLabel.RIGHT);
            v.setFont(FontManager.getRunescapeSmallFont());
            v.setForeground(LABEL);
            v.setMinimumSize(new Dimension(0, v.getPreferredSize().height));
            GridBagConstraints c = new GridBagConstraints();
            c.gridy = rows++;
            c.insets = new Insets(1, 0, 1, 0);
            c.anchor = GridBagConstraints.WEST;
            c.gridx = 0;
            c.weightx = 0;
            add(l, c);
            c.gridx = 1;
            c.weightx = 1;
            c.fill = GridBagConstraints.HORIZONTAL;
            c.anchor = GridBagConstraints.EAST;
            c.insets = new Insets(1, 6, 1, 0);
            add(v, c);
            values.add(v);
            return v;
        }

        void setAll(String text, Color color) {
            for (JLabel v : values) {
                v.setText(text);
                v.setForeground(color);
                v.setToolTipText(null);
            }
        }
    }
}
