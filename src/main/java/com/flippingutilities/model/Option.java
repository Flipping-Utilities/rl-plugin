package com.flippingutilities.model;

import com.flippingutilities.v2.ingame.Hotkey;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * A price/quantity option of the offer setup: a source (property), a modifier and a hotkey. Saved in
 * accountwide.json.
 * <p>
 * Hotkeys are matched by key code + modifiers ({@link #keyCode}, {@link #modifiers}). {@link #key} is the legacy
 * single-letter key of 1.x, kept (and still written when the hotkey is a plain letter) so going back to 1.x keeps
 * working; options saved by 1.x get their key code from it on load (see {@code OptionMigration}).
 */
@Data
@AllArgsConstructor
//need a no args constructor if you want field defaults to be respected when json is turned into object and its missing the field (when the field is
//newly added for example).
@NoArgsConstructor
public class Option {
    public static final String GE_LIMIT = "ge limit";
    public static final String REMAINING_LIMIT = "rem limit";
    public static final String CASHSTACK = "cashstack";
    public static final String LAST_BUY = "last buy";
    public static final String LAST_SELL = "last sell";
    /** Removed in 2.0 (they came from margin checks); saved options are migrated to {@link #WIKI_BUY}/{@link #WIKI_SELL}. */
    public static final String INSTA_SELL = "insta sell";
    public static final String INSTA_BUY = "insta buy";
    /** The wiki instant-buy price (high). Shown as "Wiki sell (high)": it is what a sell offer fetches. */
    public static final String WIKI_BUY = "wiki buy";
    /** The wiki instant-sell price (low). Shown as "Wiki buy (low)": it is what a buy offer pays. */
    public static final String WIKI_SELL = "wiki sell";
    /** Side-aware: the wiki high minus the undercut on a sell offer, the wiki low plus it on a buy offer. */
    public static final String UNDERCUT = "undercut";
    /** Lowest sell price that gets your average cost back after tax. */
    public static final String BREAK_EVEN = "break even";
    /** Your average cost plus the target margin setting (after tax). */
    public static final String COST_PLUS = "cost plus";
    /** Every unit you hold of the item (sell what you hold). */
    public static final String HELD = "held";
    /** Coins in the inventory divided by the offer price, capped at the remaining GE limit. */
    public static final String MAX_AFFORDABLE = "max affordable";

    public static final String[] QUANTITY_OPTIONS = new String[]{Option.HELD, Option.REMAINING_LIMIT, Option.MAX_AFFORDABLE, Option.GE_LIMIT, Option.CASHSTACK};
    public static final String[] PRICE_OPTIONS = new String[]{Option.UNDERCUT, Option.WIKI_BUY, Option.WIKI_SELL, Option.BREAK_EVEN, Option.COST_PLUS, Option.LAST_BUY, Option.LAST_SELL};

    String key;
    String property;
    String modifier;
    boolean isQuantityOption = true;
    /** Extended key code of the hotkey (KeyEvent.getExtendedKeyCode), 0 when unset. */
    int keyCode;
    /** Modifier mask of the hotkey (KeyEvent SHIFT/CTRL/ALT/META_DOWN_MASK bits). */
    int modifiers;

    public Option(String key, String property, String modifier, boolean isQuantityOption) {
        this.key = key;
        this.property = property;
        this.modifier = modifier;
        this.isQuantityOption = isQuantityOption;
        Hotkey legacy = Hotkey.fromLegacyKey(key);
        if (legacy != null) {
            this.keyCode = legacy.getKeyCode();
            this.modifiers = legacy.getModifiers();
        }
    }

    public static Option defaultQuantityOption() {
        return new Option("", Option.GE_LIMIT, "+0", true);
    }

    public static Option defaultPriceOption() {
        return new Option("", Option.UNDERCUT, "+0", false);
    }

    /** The hotkey, or null when none is set. */
    public Hotkey hotkey() {
        return keyCode == 0 ? null : new Hotkey(keyCode, modifiers);
    }

    /** Sets the hotkey (null clears it) and keeps the legacy key in sync for 1.x. */
    public void setHotkey(Hotkey hotkey) {
        if (hotkey == null) {
            keyCode = 0;
            modifiers = 0;
            key = "";
            return;
        }
        keyCode = hotkey.getKeyCode();
        modifiers = hotkey.getModifiers();
        key = hotkey.legacyKey();
    }

    /** How a source is named in the UI (2.0 vocabulary: "wiki buy" is the price a buy offer pays). */
    public static String displayName(String property) {
        if (property == null) {
            return "";
        }
        switch (property) {
            case WIKI_BUY: return "Wiki sell (high)";
            case WIKI_SELL: return "Wiki buy (low)";
            case UNDERCUT: return "Undercut";
            case BREAK_EVEN: return "Break-even";
            case COST_PLUS: return "Cost + target %";
            case LAST_BUY: return "Last buy";
            case LAST_SELL: return "Last sell";
            case HELD: return "Held";
            case MAX_AFFORDABLE: return "Max affordable";
            case REMAINING_LIMIT: return "Limit left";
            case GE_LIMIT: return "GE limit";
            case CASHSTACK: return "Coins / price";
            default: return property;
        }
    }
}
