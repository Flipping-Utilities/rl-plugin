package com.flippingutilities.ui.statistics.recipes.customrecipes;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.v2.recipes.Qty;
import net.runelite.api.ItemComposition;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.util.AsyncBufferedImage;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Item picker of the custom recipe editor: searches every item (#69), best matches first, in a scrollable list of up to
 * {@link #MAX_RESULTS} results; "id:4151" or "4151" finds an item by id. The quantity may be a fraction ("0.2", "1/3").
 */
public class ItemSearchBox extends JPanel {
    static final int MAX_RESULTS = 50;
    /** All item names, built once on the client thread the first time someone searches. */
    private static volatile List<ItemSearch.Entry> index;

    private final FlippingPlugin plugin;
    private final JTextField searchField;
    private final JTextField quantityField;
    private final JPopupMenu suggestionPopup;
    private final DefaultListModel<SuggestionData> listModel = new DefaultListModel<>();
    private final JList<SuggestionData> list = new JList<>(listModel);
    private final BiConsumer<Integer, Qty> onItemSelected;
    private int searchGeneration;

    public ItemSearchBox(FlippingPlugin plugin, BiConsumer<Integer, Qty> onItemSelected) {
        this.plugin = plugin;
        this.onItemSelected = onItemSelected;

        setLayout(new FlowLayout(FlowLayout.LEFT, 5, 0));
        setBackground(ColorScheme.DARKER_GRAY_COLOR);
        setBorder(new EmptyBorder(5, 5, 5, 5));
        setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));

        add(new JLabel("Search:"));

        searchField = new JTextField(15);
        searchField.setToolTipText("Item name, or id:1234");
        add(searchField);

        add(new JLabel("Qty:"));

        quantityField = new JTextField("1", 5);
        quantityField.setToolTipText("A whole number, a decimal (0.2) or a fraction (1/3)");
        add(quantityField);

        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        list.setVisibleRowCount(10);
        list.setCellRenderer(new SuggestionRenderer());
        list.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                int i = list.locationToIndex(e.getPoint());
                if (i >= 0) {
                    select(listModel.get(i));
                }
            }
        });
        JScrollPane scroll = new JScrollPane(list);
        scroll.setPreferredSize(new Dimension(320, 300));
        suggestionPopup = new JPopupMenu();
        suggestionPopup.setFocusable(false);
        suggestionPopup.setLayout(new BorderLayout());
        suggestionPopup.add(scroll, BorderLayout.CENTER);

        searchField.getDocument().addDocumentListener(new DocumentListener() {
            @Override
            public void insertUpdate(DocumentEvent e) {
                updateSuggestions();
            }

            @Override
            public void removeUpdate(DocumentEvent e) {
                updateSuggestions();
            }

            @Override
            public void changedUpdate(DocumentEvent e) {
                updateSuggestions();
            }
        });
        searchField.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (!suggestionPopup.isVisible() || listModel.isEmpty()) {
                    return;
                }
                int i = list.getSelectedIndex();
                if (e.getKeyCode() == KeyEvent.VK_DOWN) {
                    list.setSelectedIndex(Math.min(listModel.size() - 1, i + 1));
                    list.ensureIndexIsVisible(list.getSelectedIndex());
                    e.consume();
                } else if (e.getKeyCode() == KeyEvent.VK_UP) {
                    list.setSelectedIndex(Math.max(0, i - 1));
                    list.ensureIndexIsVisible(list.getSelectedIndex());
                    e.consume();
                } else if (e.getKeyCode() == KeyEvent.VK_ENTER) {
                    select(listModel.get(Math.max(0, i)));
                    e.consume();
                } else if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                    suggestionPopup.setVisible(false);
                }
            }
        });
    }

    private void select(SuggestionData data) {
        Qty quantity;
        try {
            quantity = Qty.parse(quantityField.getText());
        } catch (RuntimeException ex) {
            quantity = null;
        }
        if (quantity == null || !quantity.isPositive()) {
            quantityField.setForeground(Color.RED);
            return;
        }
        quantityField.setForeground(UIManager.getColor("TextField.foreground"));
        onItemSelected.accept(data.itemId, quantity);
        searchField.setText("");
        quantityField.setText("1");
        suggestionPopup.setVisible(false);
    }

    private void updateSuggestions() {
        String query = searchField.getText().trim();
        int generation = ++searchGeneration;
        if (query.isEmpty()) {
            suggestionPopup.setVisible(false);
            return;
        }
        FlippingConfig config = plugin.getConfig();
        boolean includeNoted = config.includeNotedItems();
        boolean includeUntradeable = config.includeUntradeableItems();

        plugin.getClientThread().invoke(() -> {
            List<ItemSearch.Entry> matches = ItemSearch.search(index(), query, MAX_RESULTS, includeUntradeable, includeNoted);
            ItemManager itemManager = plugin.getItemManager();
            List<SuggestionData> suggestionData = new ArrayList<>();
            for (ItemSearch.Entry item : matches) {
                // getItemPrice is 64-bit since the max cash update; keep the full value for display
                long price = itemManager.getItemPrice(item.getId());
                AsyncBufferedImage image = itemManager.getImage(item.getId());
                image.onLoaded(list::repaint);
                suggestionData.add(new SuggestionData(item.getId(), item.getName(), price, image));
            }

            SwingUtilities.invokeLater(() -> {
                if (generation != searchGeneration) {
                    return;
                }
                listModel.clear();
                if (suggestionData.isEmpty()) {
                    suggestionPopup.setVisible(false);
                    return;
                }
                suggestionData.forEach(listModel::addElement);
                list.setSelectedIndex(0);
                list.ensureIndexIsVisible(0);
                if (!suggestionPopup.isVisible()) {
                    suggestionPopup.show(searchField, 0, searchField.getHeight());
                }
                searchField.requestFocusInWindow();
            });
        });
    }

    /** Every item with a real name; client thread only. */
    private List<ItemSearch.Entry> index() {
        List<ItemSearch.Entry> idx = index;
        if (idx != null) {
            return idx;
        }
        ItemManager itemManager = plugin.getItemManager();
        int count = plugin.getClient().getItemCount();
        List<ItemSearch.Entry> built = new ArrayList<>(count / 2);
        for (int i = 0; i < count; i++) {
            ItemComposition item = itemManager.getItemComposition(i);
            if (item == null || item.getName() == null || item.getName().isEmpty() || item.getName().equals("null")) {
                continue;
            }
            if (item.getPlaceholderTemplateId() != -1) {
                continue; // bank placeholders
            }
            boolean noted = item.getNote() != -1;
            built.add(new ItemSearch.Entry(i, item.getName(), item.isTradeable() || noted, noted));
        }
        index = Collections.unmodifiableList(built);
        return index;
    }

    private static class SuggestionRenderer extends DefaultListCellRenderer {
        @Override
        public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean isSelected, boolean cellHasFocus) {
            JLabel label = (JLabel) super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
            SuggestionData data = (SuggestionData) value;
            String priceText = data.price > 0 ? String.format(" (%,d gp)", data.price) : "";
            label.setText(data.name + priceText);
            label.setToolTipText("Item id " + data.itemId);
            label.setIcon(new ImageIcon(data.image));
            label.setBorder(new EmptyBorder(2, 4, 2, 4));
            return label;
        }
    }
}
