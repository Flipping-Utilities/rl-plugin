package com.flippingutilities.ui.statistics.recipes.customrecipes;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.v2.recipes.Qty;
import net.runelite.api.ItemComposition;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.util.AsyncBufferedImage;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.util.function.Consumer;

/** One item of a custom recipe in the editor: quantity (whole, decimal or fraction) and, for outputs, a by-product flag. */
public class SelectedItemRow extends JPanel {
    private final int itemId;
    private final JTextField quantityField;
    private final JCheckBox byproductBox;

    public SelectedItemRow(FlippingPlugin plugin, int itemId, Qty quantity, boolean output, boolean byproduct,
                           Consumer<SelectedItemRow> onRemove) {
        this.itemId = itemId;

        setLayout(new BorderLayout(5, 0));
        setBackground(ColorScheme.DARKER_GRAY_COLOR);
        setBorder(new EmptyBorder(3, 5, 3, 5));
        setMaximumSize(new Dimension(Integer.MAX_VALUE, 40));

        JPanel itemInfoPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 0));
        itemInfoPanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);

        JLabel iconLabel = new JLabel();
        iconLabel.setPreferredSize(new Dimension(32, 32));

        JLabel nameLabel = new JLabel();
        nameLabel.setPreferredSize(new Dimension(150, 25));

        JLabel priceLabel = new JLabel();
        priceLabel.setForeground(Color.YELLOW);

        plugin.getClientThread().invoke(() -> {
            ItemManager itemManager = plugin.getItemManager();
            ItemComposition item = itemManager.getItemComposition(itemId);
            // 64-bit since the max cash update; %,d formats longs fine
            long price = itemManager.getItemPrice(itemId);
            SwingUtilities.invokeLater(() -> {
                AsyncBufferedImage itemImage = itemManager.getImage(itemId);
                itemImage.addTo(iconLabel);
                nameLabel.setText(item.getName());
                nameLabel.setToolTipText(item.getName() + " (id " + itemId + ")");
                if (price > 0) {
                    priceLabel.setText(String.format("%,d gp", price));
                }
            });
        });

        itemInfoPanel.add(iconLabel);
        itemInfoPanel.add(nameLabel);
        itemInfoPanel.add(priceLabel);

        JPanel controlPanel = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 0));
        controlPanel.setBackground(ColorScheme.DARKER_GRAY_COLOR);

        quantityField = new JTextField(quantity.toString(), 6);
        quantityField.setToolTipText("A whole number, a decimal (0.2, 1.075) or a fraction (1/3)");

        byproductBox = new JCheckBox("by-product", byproduct);
        byproductBox.setBackground(ColorScheme.DARKER_GRAY_COLOR);
        byproductBox.setToolTipText("A by-product may be sold in any amount, or not at all (fish offcuts, roe...)");
        byproductBox.setVisible(output);

        JButton removeButton = new JButton("×");
        removeButton.setPreferredSize(new Dimension(30, 25));
        removeButton.setMargin(new Insets(0, 0, 0, 0));
        removeButton.addActionListener(e -> onRemove.accept(this));

        controlPanel.add(byproductBox);
        controlPanel.add(new JLabel("Qty:"));
        controlPanel.add(quantityField);
        controlPanel.add(removeButton);

        add(itemInfoPanel, BorderLayout.WEST);
        add(controlPanel, BorderLayout.EAST);
    }

    public int getItemId() {
        return itemId;
    }

    /** The quantity typed, or null when it isn't a positive number. */
    public Qty getQuantity() {
        try {
            Qty q = Qty.parse(quantityField.getText());
            return q.isPositive() ? q : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public boolean isByproduct() {
        return byproductBox.isVisible() && byproductBox.isSelected();
    }
}
