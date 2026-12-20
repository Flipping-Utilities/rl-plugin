package com.flippingutilities.ui.itemview;

import com.flippingutilities.itemview.GeLimitSource;
import com.flippingutilities.itemview.GeLimitState;
import com.flippingutilities.itemview.ItemHistorySource;
import com.flippingutilities.itemview.ItemHistorySummary;
import com.flippingutilities.itemview.ItemMetrics;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.Disclosure;
import com.flippingutilities.v2.ui.components.ItemHeader;
import com.flippingutilities.v2.ui.components.MetricGrid;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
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
    private static final Color LABEL = Theme.LIGHT;
    private static final Color VALUE = Theme.TEXT;
    private static final Color GOOD = Theme.GREEN;
    private static final Color BAD = Theme.RED;
    private static final Color WARN = Theme.YELLOW;

    private final MarketDataSource market;
    private final GeLimitSource limits;
    private final ItemHistorySource history;
    private final ItemIcons icons;
    private final Executor background;
    private final Executor edt;
    private final Clock clock;

    private final ItemHeader header = new ItemHeader(() -> this.onBack.run());
    private final ItemChartComponent chart = new ItemChartComponent(170);
    private final JLabel chartCaption = new JLabel(" ");
    private final ChipBar<Timestep> timesteps = new ChipBar<>();

    private final StatsGrid market_ = new StatsGrid();
    private final JLabel instaBuy = value();
    private final JLabel instaSell = value();
    private final JLabel margin = value();
    private final JLabel volume = value();
    private final WrapText staleNote = WrapText.small("", Theme.YELLOW);
    private final JLabel buyAge;
    private final JLabel sellAge;
    private final JLabel tax;
    private final JLabel roi;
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
        setBackground(Theme.BG);

        // Same layout as the 2.0 item page (ItemScreen): header, Market (2 x 2 grid, details folded),
        // range chips above the chart, then Your history.
        add(full(header));
        tax = market_.row("Tax each");
        roi = market_.row("ROI after tax");
        limit = market_.row("GE limit");
        potential = market_.row("Potential profit");
        buyAge = market_.row("Buy price last traded");
        sellAge = market_.row("Sell price last traded");
        quoteError.setFont(FontManager.getRunescapeSmallFont());
        quoteError.setForeground(Theme.RED);
        quoteError.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        quoteError.setVisible(false);
        quoteError.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                loadQuote(itemGeneration);
            }
        });
        Stack marketCard = Ui.card(Theme.CARD, null, 4, 6);
        marketCard.add(new MetricGrid().cell("Buy", instaSell).cell("Sell", instaBuy).cell("Margin", margin).cell("Vol", volume));
        marketCard.add(staleNote);
        staleNote.setVisible(false);
        marketCard.add(quoteError);
        marketCard.add(new Disclosure("Market details", market_));
        marketCard.setToolTipText("Buy = what you pay (instant-sell price), Sell = what you get (instant-buy price). Margin is after tax");
        add(full(block(new SectionHeader("Market"), 6)));
        add(full(block(marketCard, 0)));
        add(full(chartSection()));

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
        add(full(block(new SectionHeader("Your history"), 6)));
        Stack hist = Ui.card(Theme.CARD, null, 4, 6);
        hist.add(history_);
        hist.add(noHistory);
        add(full(block(hist, 0)));

        chart.setOnRetry(this::loadChart);
    }

    public void setOnBack(Runnable onBack) {
        this.onBack = onBack;
    }

    /** Must run on the EDT. */
    public void showItem(ItemRef item) {
        this.item = item;
        long gen = ++itemGeneration;
        header.setName(item.getName() == null ? "Item " + item.getId() : item.getName());
        String members = item.getMembers() == null ? "" : item.getMembers() ? "Members" : "Free-to-play";
        String lim = item.getGeLimit() > 0 ? "limit " + QuantityFormatter.formatNumber(item.getGeLimit()) : "";
        header.setSubtitle(members.isEmpty() || lim.isEmpty() ? members + lim : members + " · " + lim);
        icons.apply(item.getId(), header.icon());
        quote = null;
        limitState = GeLimitState.untracked(item.getGeLimit());
        market_.setAll("…", LABEL);
        for (JLabel v : new JLabel[]{instaBuy, instaSell, margin, volume}) {
            v.setText("…");
            v.setForeground(LABEL);
        }
        staleNote.setVisible(false);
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
        timesteps.setSelected(t);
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
                    for (JLabel v : new JLabel[]{instaBuy, instaSell, margin, volume}) {
                        v.setText(DASH);
                        v.setForeground(LABEL);
                    }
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
        market.series(item.getId(), t).whenComplete((r, e) -> edt.execute(() -> {
            if (gen != chartGeneration) {
                return;
            }
            chartCaption.setText(market.attribution());
            if (e != null) {
                chart.showError();
            } else {
                chart.showData(r, t);
            }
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
        instaBuy.setText(q.getInstaBuy() == null ? "no data" : UiFormat.price(q.getInstaBuy()));
        instaBuy.setForeground(priceColor(q.getInstaBuy(), q.getInstaBuyTime()));
        instaSell.setText(q.getInstaSell() == null ? "no data" : UiFormat.price(q.getInstaSell()));
        instaSell.setForeground(priceColor(q.getInstaSell(), q.getInstaSellTime()));
        buyAge.setText(q.getInstaSellTime() == null ? DASH : ago(Instant.ofEpochSecond(q.getInstaSellTime())));
        buyAge.setForeground(priceColor(q.getInstaSell(), q.getInstaSellTime()));
        sellAge.setText(q.getInstaBuyTime() == null ? DASH : ago(Instant.ofEpochSecond(q.getInstaBuyTime())));
        sellAge.setForeground(priceColor(q.getInstaBuy(), q.getInstaBuyTime()));
        String buyOld = stale(q.getInstaSell(), q.getInstaSellTime()) ? ago(Instant.ofEpochSecond(q.getInstaSellTime())) : null;
        String sellOld = stale(q.getInstaBuy(), q.getInstaBuyTime()) ? ago(Instant.ofEpochSecond(q.getInstaBuyTime())) : null;
        String note = staleNote(buyOld, sellOld);
        staleNote.setVisible(note != null);
        staleNote.rich(note == null ? "" : note);
        volume.setText(q.getDailyVolume() == null ? DASH : UiFormat.qty(q.getDailyVolume()) + "/d");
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
        if (m.getMarginAfterTax() != null) {
            margin.setText(UiFormat.signedGp(m.getMarginAfterTax()));
        }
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
        return stale(value, time) ? WARN : VALUE;
    }

    private boolean stale(Long value, Long time) {
        return value != null && time != null && clock.instant().getEpochSecond() - time > 3600;
    }

    /** Yellow prices always come with this line, so colour is never the only cue (same text as the 2.0 item page). */
    static String staleNote(String buyAge, String sellAge) {
        if (buyAge == null && sellAge == null) {
            return null;
        }
        String what = buyAge != null && sellAge != null ? "Buy and sell prices are " + buyAge + " and " + sellAge
            : buyAge != null ? "Buy price is " + buyAge : "Sell price is " + sellAge;
        return what + " old: the margin may be off.";
    }

    private static JLabel value() {
        JLabel v = new JLabel(DASH, JLabel.RIGHT);
        v.setFont(FontManager.getRunescapeSmallFont());
        v.setForeground(LABEL);
        return v;
    }

    private static JPanel block(java.awt.Component c, int top) {
        JPanel p = new JPanel(new BorderLayout());
        p.setOpaque(false);
        p.setBorder(new EmptyBorder(top, 0, 4, 0));
        p.add(c, BorderLayout.CENTER);
        return p;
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

    private JPanel chartSection() {
        JPanel p = new JPanel(new BorderLayout(0, 3));
        p.setOpaque(false);
        p.setBorder(new EmptyBorder(2, 0, 6, 0));
        String[] labels = {"1d", "1w", "1m", "1y"};
        Timestep[] steps = {Timestep.FIVE_MINUTES, Timestep.ONE_HOUR, Timestep.SIX_HOURS, Timestep.TWENTY_FOUR_HOURS};
        for (int i = 0; i < steps.length; i++) {
            timesteps.add(steps[i], labels[i]);
        }
        timesteps.fill(true);
        timesteps.setSelected(timestep);
        timesteps.onSelect(this::selectTimestep);
        timesteps.setToolTipText("Chart range");
        chartCaption.setText(market.attribution());
        chartCaption.setFont(FontManager.getRunescapeSmallFont());
        chartCaption.setForeground(Theme.DIM);
        chartCaption.setHorizontalAlignment(JLabel.RIGHT);

        p.add(timesteps, BorderLayout.NORTH);
        p.add(chart, BorderLayout.CENTER);
        p.add(chartCaption, BorderLayout.SOUTH);
        return p;
    }

    private static <T extends javax.swing.JComponent> T full(T p) {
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
