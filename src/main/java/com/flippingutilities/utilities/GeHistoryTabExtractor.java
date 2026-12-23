package com.flippingutilities.utilities;

import com.flippingutilities.v2.runtime.GeHistoryImporter;
import com.google.common.collect.Lists;
import net.runelite.api.widgets.Widget;

import java.util.Arrays;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Reads the in-game GE history: its list is made of groups of 6 widgets, one per finished offer.
 */
public final class GeHistoryTabExtractor {
    private static final Pattern MULTI_ITEM_PATTERN = Pattern.compile(">= (.*) each");
    private static final Pattern SINGLE_ITEM_PATTERN = Pattern.compile(">(.*) coin");
    private static final Pattern ORIGINAL_PRICE_PATTERN = Pattern.compile("\\((.*) -");

    private GeHistoryTabExtractor() {
    }

    public static List<GeHistoryImporter.Entry> entries(Widget[] widgets) {
        return Lists.partition(Arrays.asList(widgets), 6).stream().map(GeHistoryTabExtractor::entry).collect(Collectors.toList());
    }

    public static GeHistoryImporter.Entry entry(List<Widget> group) {
        boolean buy = group.get(2).getText().startsWith("Bought");
        long quantity = group.get(4).getItemQuantity();
        String priceText = group.get(5).getText();
        long price = parsePrice(priceText);
        //taxed offers show the pre-tax total rather than the price of each item
        boolean total = isTaxedTotal(priceText);
        return new GeHistoryImporter.Entry(group.get(4).getItemId(), buy, quantity, total ? price / quantity : price,
            total ? price : price * quantity);
    }

    /**
     * The price before the GE tax: 2.0 takes the tax off itself.
     *
     * @return the price of each item, or the total when {@link #isTaxedTotal(String)}
     */
    private static long parsePrice(String text) {
        String numString;
        Matcher m;
        // This will trigger anytime there is the ge tax text on an offer in the history
        // For example when you have that text with the format "({original price} - {ge_tax})
        // Whenever that text is present, we want to get the original price (NOT THE PRICE
        // AFTER THE TAX). However, the original price displayed is the total, not the price of each item,
        // so the caller has to divide it by the quantity.
        if (isTaxedTotal(text)) {
            m = ORIGINAL_PRICE_PATTERN.matcher(text);
        }
        //if the case above doesn't trigger that means there is no tax on the item, so we check if "each"
        //is present which allows us to use the regex for getting the price of each item when multiple
        //have been traded.
        else if (text.contains("each")) {
            m = MULTI_ITEM_PATTERN.matcher(text);
        }
        //if this case triggers than it is an offer for a single item that is untaxed
        else {
            m = SINGLE_ITEM_PATTERN.matcher(text);
        }
        m.find();
        numString = m.group(1);
        StringBuilder s = new StringBuilder();
        for (char c : numString.toCharArray()) {
            if (Character.isDigit(c)) {
                s.append(c);
            }
        }

        return Long.parseLong(s.toString());
    }

    private static boolean isTaxedTotal(String text) {
        return text.contains(")</col>");
    }
}
