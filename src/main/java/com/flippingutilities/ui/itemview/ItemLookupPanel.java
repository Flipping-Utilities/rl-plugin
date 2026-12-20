package com.flippingutilities.ui.itemview;

import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.components.IconTextField;
import net.runelite.client.util.QuantityFormatter;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.Function;

/**
 * Sidebar item lookup: search bar, result list, item page. Search runs on the plugin executor
 * (debounced 250 ms by UIUtilities.createSearchBar); only the result rows are built on the EDT.
 */
public final class ItemLookupPanel extends JPanel {
    static final int MAX_RESULTS = 12;
    private static final String RESULTS = "results";
    private static final String PAGE = "page";

    private final ItemCatalog catalog;
    private final ItemIcons icons;
    private final Function<Integer, MarketQuote> quickQuotes;
    private final Executor edt;
    private final IconTextField searchBar;
    private final JPanel results = new JPanel();
    private final JLabel hint = new JLabel();
    private final CardLayout cards = new CardLayout();
    private final JPanel body = new JPanel(cards);
    private final ItemPagePanel page;
    private volatile long searchGeneration;

    public ItemLookupPanel(ItemCatalog catalog, ItemPagePanel page, ItemIcons icons,
                           Function<Integer, MarketQuote> quickQuotes,
                           ScheduledExecutorService background, Executor edt) {
        super(new BorderLayout(0, 6));
        this.catalog = catalog;
        this.page = page;
        this.icons = icons;
        this.quickQuotes = quickQuotes;
        this.edt = edt;
        setBackground(ColorScheme.DARK_GRAY_COLOR);

        searchBar = UIUtilities.createSearchBar(background, bar -> runSearch(bar.getText()));
        searchBar.setPreferredSize(new Dimension(0, 30));
        searchBar.setBorder(BorderFactory.createMatteBorder(1, 1, 1, 1, ColorScheme.DARKER_GRAY_COLOR.darker()));
        add(searchBar, BorderLayout.NORTH);

        results.setLayout(new BoxLayout(results, BoxLayout.Y_AXIS));
        results.setBackground(ColorScheme.DARK_GRAY_COLOR);
        hint.setFont(FontManager.getRunescapeSmallFont());
        hint.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
        hint.setBorder(new EmptyBorder(8, 4, 8, 4));
        hint.setAlignmentX(Component.LEFT_ALIGNMENT);
        showHint("Search any tradeable item.");

        JPanel resultsWrap = new JPanel(new BorderLayout());
        resultsWrap.setOpaque(false);
        resultsWrap.add(results, BorderLayout.NORTH);
        body.setOpaque(false);
        body.add(resultsWrap, RESULTS);
        body.add(page, PAGE);
        add(body, BorderLayout.CENTER);

        page.setOnBack(() -> cards.show(body, RESULTS));
    }

    /** Deep link (flipping card, slot, GE search): show an item page directly. EDT only. */
    public void openItem(ItemRef item) {
        page.showItem(item);
        cards.show(body, PAGE);
    }

    IconTextField searchBar() {
        return searchBar;
    }

    /** Called on the background executor. */
    void runSearch(String query) {
        long gen = ++searchGeneration;
        List<ItemRef> found = catalog.search(query, MAX_RESULTS);
        edt.execute(() -> {
            if (gen != searchGeneration) {
                return;
            }
            showResults(query, found);
        });
    }

    void showResults(String query, List<ItemRef> found) {
        results.removeAll();
        if (query != null && !query.equals(searchBar.getText())) {
            searchBar.setText(query); // results always show the query they answer
        }
        if (query == null || query.trim().length() < 2) {
            showHint("Search any tradeable item.");
        } else if (found.isEmpty()) {
            showHint("No tradeable item matches \"" + query.trim() + "\".");
        } else {
            for (ItemRef ref : found) {
                results.add(row(ref));
            }
        }
        cards.show(body, RESULTS);
        results.revalidate();
        results.repaint();
    }

    private void showHint(String text) {
        results.removeAll();
        hint.setText(text);
        results.add(hint);
    }

    private JPanel row(ItemRef ref) {
        JPanel row = new JPanel(new BorderLayout(6, 0));
        row.setBackground(ColorScheme.DARKER_GRAY_COLOR);
        row.setBorder(BorderFactory.createCompoundBorder(
            BorderFactory.createMatteBorder(0, 0, 1, 0, ColorScheme.DARK_GRAY_COLOR),
            new EmptyBorder(3, 4, 3, 6)));
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));
        row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

        JLabel icon = new JLabel();
        icon.setPreferredSize(new Dimension(36, 32));
        icons.apply(ref.getId(), icon);
        JLabel name = new JLabel(ref.getName());
        name.setFont(FontManager.getRunescapeSmallFont());
        name.setForeground(java.awt.Color.WHITE);
        name.setMinimumSize(new Dimension(0, 0));
        JLabel detail = new JLabel(detail(ref));
        detail.setFont(FontManager.getRunescapeSmallFont());
        detail.setForeground(ColorScheme.LIGHT_GRAY_COLOR);
        JPanel text = new JPanel(new BorderLayout());
        text.setOpaque(false);
        text.add(name, BorderLayout.NORTH);
        text.add(detail, BorderLayout.SOUTH);
        row.add(icon, BorderLayout.WEST);
        row.add(text, BorderLayout.CENTER);

        row.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                openItem(ref);
            }

            @Override
            public void mouseEntered(MouseEvent e) {
                row.setBackground(ColorScheme.DARKER_GRAY_HOVER_COLOR);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                row.setBackground(ColorScheme.DARKER_GRAY_COLOR);
            }
        });
        return row;
    }

    private String detail(ItemRef ref) {
        MarketQuote q = quickQuotes == null ? null : quickQuotes.apply(ref.getId());
        StringBuilder s = new StringBuilder();
        if (q != null && q.getInstaBuy() != null && q.getInstaSell() != null) {
            s.append(QuantityFormatter.quantityToStackSize(q.getInstaBuy())).append(" / ")
                .append(QuantityFormatter.quantityToStackSize(q.getInstaSell()));
        }
        if (ref.getGeLimit() > 0) {
            if (s.length() > 0) {
                s.append(" · ");
            }
            s.append("limit ").append(QuantityFormatter.formatNumber(ref.getGeLimit()));
        }
        return s.length() == 0 ? " " : s.toString();
    }
}
