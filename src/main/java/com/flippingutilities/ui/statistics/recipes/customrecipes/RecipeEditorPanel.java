package com.flippingutilities.ui.statistics.recipes.customrecipes;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.Qty;
import com.flippingutilities.v2.recipes.RecipeComponent;
import com.flippingutilities.v2.recipes.V1Recipes;
import net.runelite.client.ui.ColorScheme;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Edits a custom recipe in the v2 model: several inputs and outputs, coins on either side (a fee, or alching
 * proceeds), fractional quantities (#78), by-product outputs (#70) and "amounts vary" (flexible, #61).
 */
public class RecipeEditorPanel extends JPanel {
    private static final String PLACEHOLDER = "Look for an item in the input field and click on it to add it here";

    private final FlippingPlugin plugin;
    private final CatalogRecipe existing;
    private final JTextField nameField;
    private final JCheckBox flexibleBox;
    private final List<SelectedItemRow> inputRows = new ArrayList<>();
    private final List<SelectedItemRow> outputRows = new ArrayList<>();

    public RecipeEditorPanel(CatalogRecipe existingRecipe, FlippingPlugin plugin) {
        this.plugin = plugin;
        this.existing = existingRecipe;
        setLayout(new BorderLayout(10, 10));
        setBorder(new EmptyBorder(10, 10, 10, 10));

        JPanel mainPanel = new JPanel();
        mainPanel.setLayout(new BoxLayout(mainPanel, BoxLayout.Y_AXIS));

        JPanel namePanel = new JPanel(new BorderLayout(5, 0));
        namePanel.add(new JLabel("Recipe Name:"), BorderLayout.WEST);
        nameField = new JTextField(existingRecipe != null ? existingRecipe.getName() : "");
        nameField.setPreferredSize(new Dimension(300, 25));
        namePanel.add(nameField, BorderLayout.CENTER);
        mainPanel.add(namePanel);

        JLabel hint = new JLabel("<html>Quantities can be fractions (0.2, 1.075 or 1/3). Coins can be an input (a fee)"
            + " or an output (alching).</html>");
        hint.setForeground(Color.GRAY);
        hint.setBorder(new EmptyBorder(6, 0, 0, 0));
        mainPanel.add(hint);

        mainPanel.add(Box.createVerticalStrut(10));

        JPanel inputItemsContainer = new JPanel();
        inputItemsContainer.setLayout(new BoxLayout(inputItemsContainer, BoxLayout.Y_AXIS));
        mainPanel.add(createItemSection("Inputs", inputItemsContainer, inputRows, false,
            existingRecipe != null ? existingRecipe.getInputs() : null));

        mainPanel.add(Box.createVerticalStrut(15));

        JPanel outputItemsContainer = new JPanel();
        outputItemsContainer.setLayout(new BoxLayout(outputItemsContainer, BoxLayout.Y_AXIS));
        mainPanel.add(createItemSection("Outputs", outputItemsContainer, outputRows, true,
            existingRecipe != null ? existingRecipe.getOutputs() : null));

        flexibleBox = new JCheckBox("Amounts vary (allow any ratio when combining)",
            existingRecipe != null && existingRecipe.isFlexible());
        flexibleBox.setToolTipText("For recipes whose yield or usage changes, such as runes crafted with Raiments of the Eye");
        mainPanel.add(Box.createVerticalStrut(8));
        mainPanel.add(flexibleBox);

        add(mainPanel, BorderLayout.CENTER);
    }

    private JPanel createItemSection(String title, JPanel itemsContainer, List<SelectedItemRow> rows, boolean output,
                                     List<RecipeComponent> existingItems) {
        JPanel section = new JPanel();
        section.setLayout(new BoxLayout(section, BoxLayout.Y_AXIS));
        section.setBorder(BorderFactory.createTitledBorder(title));
        section.setBackground(ColorScheme.DARK_GRAY_COLOR);

        JLabel placeholderLabel = placeholder();
        itemsContainer.add(placeholderLabel);

        if (existingItems != null && !existingItems.isEmpty()) {
            itemsContainer.remove(placeholderLabel);
            existingItems.forEach(item -> addItemRow(itemsContainer, rows, item.getItemId(), item.getQty(), output, item.isByproduct()));
        }

        JScrollPane scrollPane = new JScrollPane(itemsContainer);
        scrollPane.setPreferredSize(new Dimension(520, 120));
        scrollPane.setBorder(new EmptyBorder(5, 5, 5, 5));
        section.add(scrollPane);

        ItemSearchBox searchBox = new ItemSearchBox(plugin, (itemId, quantity) -> {
            if (itemsContainer.getComponentCount() > 0 && itemsContainer.getComponent(0) instanceof JLabel) {
                itemsContainer.remove(0);
            }
            addItemRow(itemsContainer, rows, itemId, quantity, output, false);
        });
        section.add(searchBox);

        return section;
    }

    private static JLabel placeholder() {
        JLabel placeholderLabel = new JLabel(PLACEHOLDER);
        placeholderLabel.setForeground(Color.GRAY);
        placeholderLabel.setBorder(new EmptyBorder(10, 10, 10, 10));
        return placeholderLabel;
    }

    private void addItemRow(JPanel container, List<SelectedItemRow> rows, int itemId, Qty quantity, boolean output, boolean byproduct) {
        SelectedItemRow row = new SelectedItemRow(plugin, itemId, quantity, output, byproduct, r -> removeItemRow(container, rows, r));
        rows.add(row);
        container.add(row);
        container.revalidate();
        container.repaint();
    }

    private void removeItemRow(JPanel container, List<SelectedItemRow> rows, SelectedItemRow row) {
        rows.remove(row);
        container.remove(row);

        if (container.getComponentCount() == 0) {
            container.add(placeholder());
        }

        container.revalidate();
        container.repaint();
    }

    /** What is wrong with the recipe as entered, or null when it can be saved. */
    public String validateRecipe() {
        if (nameField.getText().trim().isEmpty()) {
            return "Please give the recipe a name.";
        }
        if (inputRows.isEmpty() || outputRows.isEmpty()) {
            return "A recipe needs at least one input and one output.";
        }
        for (SelectedItemRow row : inputRows) {
            if (row.getQuantity() == null) {
                return "Every quantity must be a positive number, like 3, 0.2 or 1/3.";
            }
        }
        for (SelectedItemRow row : outputRows) {
            if (row.getQuantity() == null) {
                return "Every quantity must be a positive number, like 3, 0.2 or 1/3.";
            }
        }
        CatalogRecipe r = build();
        List<String> problems = r.problems();
        if (!problems.isEmpty()) {
            String p = problems.get(0);
            if (p.contains("both an input and an output")) {
                return "An item can't be both an input and an output.";
            }
            if (p.contains("only by-product")) {
                return "At least one output must not be a by-product.";
            }
            return "This recipe can't be saved: " + p;
        }
        if (V1Recipes.toV1(r) == null) {
            return "These quantities are too precise; use simpler fractions.";
        }
        return null;
    }

    /** The recipe as entered (an edit keeps the recipe's id); call {@link #validateRecipe()} first. */
    public CatalogRecipe buildRecipe() {
        return validateRecipe() == null ? build() : null;
    }

    private CatalogRecipe build() {
        List<RecipeComponent> inputs = new ArrayList<>();
        for (SelectedItemRow row : inputRows) {
            inputs.add(RecipeComponent.of(row.getItemId(), row.getQuantity()));
        }
        List<RecipeComponent> outputs = new ArrayList<>();
        for (SelectedItemRow row : outputRows) {
            outputs.add(new RecipeComponent(row.getItemId(), row.getQuantity(), row.isByproduct()));
        }
        String id = existing != null && existing.isCustom() ? existing.getId() : V1Recipes.newCustomId();
        return new CatalogRecipe(id, nameField.getText().trim(), "custom", inputs, outputs, flexibleBox.isSelected(),
            existing != null ? existing.getNote() : null, null);
    }
}
