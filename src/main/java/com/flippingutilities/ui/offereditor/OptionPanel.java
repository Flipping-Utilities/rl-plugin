package com.flippingutilities.ui.offereditor;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.model.Option;
import com.flippingutilities.v2.ingame.Hotkey;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.Icons;
import com.flippingutilities.utilities.InvalidOptionException;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;
import net.runelite.client.util.ColorUtil;

import javax.swing.Icon;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.text.NumberFormat;
import java.util.Locale;

@Slf4j
public class OptionPanel extends JPanel {
    private FlippingPlugin plugin;
    @Getter
    private Option option;
    private JLabel resultingValueLabel;
    private JLabel dotIcon;
    private boolean isHighlighted;
    private Icon lastIcon;

    public OptionPanel(Option option, FlippingPlugin plugin) {
        this.option = option;
        this.plugin = plugin;

        setLayout(new BorderLayout());
        setBackground(CustomColors.DARK_GRAY);
        setBorder(new EmptyBorder(5, 0, 5, 5));

        resultingValueLabel = new JLabel("", JLabel.CENTER);
        resultingValueLabel.setFont(FontManager.getRunescapeSmallFont());

        dotIcon = createDotIcon();

        add(resultingValueLabel, BorderLayout.SOUTH);
        add(createBodyPanel(), BorderLayout.CENTER);
        add(dotIcon, BorderLayout.WEST);
        setResultingValue();
    }

    public JPanel createBodyPanel() {
        JPanel body = new JPanel();
        body.setBackground(CustomColors.DARK_GRAY);

        // Hotkey capture: the next key press (with Ctrl/Alt/Shift if held) becomes the hotkey, matched by key
        // code so it works on every keyboard layout. Backspace or Delete clears it.
        JTextField keyInputField = new JTextField(4);
        keyInputField.setEditable(false);
        keyInputField.setHorizontalAlignment(JTextField.CENTER);
        keyInputField.setText(option.hotkey() == null ? "" : option.hotkey().label());
        keyInputField.addKeyListener(new java.awt.event.KeyAdapter() {
            @Override
            public void keyPressed(java.awt.event.KeyEvent e) {
                int code = e.getKeyCode();
                if (code == java.awt.event.KeyEvent.VK_TAB) {
                    return;
                }
                e.consume();
                Hotkey hotkey = (code == java.awt.event.KeyEvent.VK_BACK_SPACE || code == java.awt.event.KeyEvent.VK_DELETE)
                    && e.getModifiersEx() == 0 ? null : Hotkey.of(e);
                if (hotkey == null && code != java.awt.event.KeyEvent.VK_BACK_SPACE && code != java.awt.event.KeyEvent.VK_DELETE) {
                    return; // a lone modifier: wait for the key
                }
                option.setHotkey(hotkey);
                keyInputField.setText(hotkey == null ? "" : hotkey.label());
                plugin.markAccountTradesAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
                setResultingValue();
            }
        });
        keyInputField.setToolTipText("Click, then press the key to use (Ctrl/Alt/Shift allowed). Backspace clears it.");

        JComboBox propertiesSelector = new JComboBox(option.isQuantityOption()? Option.QUANTITY_OPTIONS: Option.PRICE_OPTIONS);
        propertiesSelector.setRenderer(new javax.swing.DefaultListCellRenderer() {
            @Override
            public java.awt.Component getListCellRendererComponent(javax.swing.JList<?> list, Object value, int index,
                                                                   boolean isSelected, boolean cellHasFocus) {
                return super.getListCellRendererComponent(list, Option.displayName((String) value), index, isSelected, cellHasFocus);
            }
        });
        propertiesSelector.setPreferredSize(new Dimension(88, 25));
        propertiesSelector.setSelectedItem(option.getProperty());
        propertiesSelector.addActionListener(e -> {
            if (propertiesSelector.getSelectedItem() != null) {
                plugin.markAccountTradesAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
                option.setProperty((String) propertiesSelector.getSelectedItem());
                setResultingValue();
            }
        });

        JTextField optionalEditor = new JTextField(5);
        //optionalEditor.setPreferredSize(new Dimension(30, 25));
        optionalEditor.setText(option.getModifier());
        optionalEditor.addActionListener(e -> {
            plugin.markAccountTradesAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
            option.setModifier(optionalEditor.getText());
            setResultingValue();
        });
        optionalEditor.setToolTipText("press enter after inputting something to save your changes");

        body.add(keyInputField);
        body.add(propertiesSelector);
        body.add(optionalEditor);

        return body;
    }

    private String createResultingValueText(long resultingValue) {
        String keyText = String.format("<span style='color:%s;'>%s</span>",ColorUtil.colorToHexCode(ColorScheme.GRAND_EXCHANGE_ALCH), option.hotkey() == null ? "(no key)" : option.hotkey().label());
        String typeText = option.isQuantityOption()? "quantity":"price";
        String value = NumberFormat.getInstance(Locale.getDefault()).format(resultingValue);
        String valueText = String.format("<span style='color:%s;'>%s</span>", ColorUtil.colorToHexCode(ColorScheme.GRAND_EXCHANGE_PRICE), value);
        return String.format("<html><body width='170' style='text-align:center;'>Press %s to set %s to %s</body></html>",keyText,typeText,valueText);
    }

    private JLabel createDotIcon() {
        dotIcon = new JLabel(Icons.GRAY_DOT);
        lastIcon = dotIcon.getIcon();
        dotIcon.setBorder(new EmptyBorder(8, 12, 0, 0));
        dotIcon.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                if (dotIcon.getIcon().equals(Icons.DELETE_ICON)) {
                    plugin.getFlippingPanel().getOfferEditorContainerPanel().deleteOption(option);
                }
            }

            @Override
            public void mouseEntered(MouseEvent e) {
                lastIcon = dotIcon.getIcon();
                dotIcon.setIcon(Icons.DELETE_ICON);
            }

            @Override
            public void mouseExited(MouseEvent e) {
                dotIcon.setIcon(lastIcon);
            }
        });
        return dotIcon;
    }

    private void setResultingValue() {
        plugin.getClientThread().invokeLater(() -> {
            String errorMessage = null;
            long val = 0;
            try {
                val = plugin.calculateOptionValue(option);
            } catch (InvalidOptionException e) {
                errorMessage = e.getMessage();
            }
            String finalErrorMessage = errorMessage;
            long finalVal = val;
            SwingUtilities.invokeLater(() -> {
                dotIcon.setIcon(Icons.GRAY_DOT);
                if (finalErrorMessage != null) {
                    showError(finalErrorMessage);
                } else {
                    resultingValueLabel.setText(createResultingValueText(finalVal));
                }
                revalidate();
                repaint();
            });
        });
    }

    private void showError(String msg) {
        String color = ColorUtil.colorToHexCode(CustomColors.TOMATO);
        resultingValueLabel.setText(String.format("<html><body width='170'style='text-align:center;color:%s'>%s</body></html>", color,msg));
        dotIcon.setIcon(Icons.RED_DOT);
    }

    public void highlight() {
        isHighlighted = true;
        dotIcon.setIcon(Icons.GREEN_DOT);
    }

    public void deHighlight() {
        if (isHighlighted) {
            dotIcon.setIcon(Icons.GRAY_DOT);
            isHighlighted = false;
        }
    }
}
