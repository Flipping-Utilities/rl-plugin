package com.flippingutilities.model;

import lombok.Data;

import java.util.*;

/**
 * Represents one of the sections in the FlippingItemPanel. Since a user can heavily customize what a FlippingItemPanel
 * looks like (its sections), we have to store what their customizations are. This stores the customizations to a section.
 */
@Data
public class Section {
    String name;
    public static final String WIKI_BUY_PRICE = "wiki buy price";
    public static final String WIKI_SELL_PRICE = "wiki sell price";
    public static final String LAST_BUY_PRICE = "latest buy price";
    public static final String LAST_SELL_PRICE = "latest sell price";
    public static final String WIKI_PROFIT_EACH = "profit each";
    public static final String POTENTIAL_PROFIT = "potential profit";
    public static final String ROI = "roi";
    public static final String REMAINING_GE_LIMIT = "remaining ge limit";
    public static final String GE_LIMIT_REFRESH_TIMER = "ge limit refresh timer";
    /**
     * Labels of 1.x margin-check card sections (removed in 2.0 with margin checks). Saved layouts that still carry
     * them are cleaned on load, see {@link #dropRetiredLabels()}.
     */
    public static final Set<String> RETIRED_LABELS = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        "price check buy price", "price check sell price", "margin check profit each")));
    public static final List<String> possibleLabels = Arrays.asList(WIKI_BUY_PRICE, WIKI_SELL_PRICE, LAST_BUY_PRICE,
        LAST_SELL_PRICE, WIKI_PROFIT_EACH, POTENTIAL_PROFIT, ROI, REMAINING_GE_LIMIT, GE_LIMIT_REFRESH_TIMER);
    Map<String, Boolean> labels;
    boolean defaultExpanded;

    public Section(String name) {
        this.name = name;
        this.labels = new LinkedHashMap<>();
        for (String label:Section.possibleLabels) {
            this.labels.put(label, false);
        }
    }

    public boolean isShowingLabel(String labelName) {
        if (labels.containsKey(labelName)) {
            return labels.get(labelName);
        }
        return false;
    }

    /** Removes retired labels from a saved layout. Returns true if anything was removed. */
    public boolean dropRetiredLabels() {
        return labels != null && labels.keySet().removeIf(RETIRED_LABELS::contains);
    }

    public void showLabel(String labelName, boolean shouldShow) {
            labels.put(labelName, shouldShow);
    }
}
