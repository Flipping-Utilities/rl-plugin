package com.flippingutilities.model;

import lombok.AllArgsConstructor;
import lombok.Data;

import java.time.Instant;
import java.util.*;

/**
 * This is the structure that represents a flip made out of various different items, either because
 * those items were combined to make some other one, or were the result of breaking some other item.
 * Ex: guthan set bought then broken up into pieces and sold.
 * The "parent" in these recipeFlips is not necessarily the output item (of combining or breaking stuff), it is
 * the item that I have arbitrarily chosen to own the profits of the recipe flips. This is because profits cannot
 * be divided over all the items in the recipe flip. What decides how much profit each item gets? For that reason
 * I've decided that each recipe has a parent item (the parent item that will end up in the recipeFlip) and that
 * parent item shall own the profits, revenue, expense, etc for the recipe flip.
 */
@Data
@AllArgsConstructor
public class RecipeFlip {
    Instant timeOfCreation;
    Map<Integer, Map<String, PartialOffer>> outputs;
    //item id to a map of offer id to offer
    Map<Integer, Map<String, PartialOffer>> inputs;
    long coinCost;

    public long getProfit() {
        return getRevenue() - getExpense();
    }

    private long getIngredientsValue(boolean isBuyOffer) {
        return getPartialOffers().stream()
            .filter(po -> po.getOffer() != null && po.getOffer().isBuy() == isBuyOffer)
            .mapToLong(po -> po.getOffer().getValueOf(po.amountConsumed))
            .sum();
    }

    /** Bought inputs plus coins paid; a negative {@link #coinCost} is coins the recipe made (alching, #80). */
    public long getExpense() {
        return getIngredientsValue(true) + Math.max(0, coinCost);
    }

    /** Sold outputs plus coins the recipe made. */
    public long getRevenue() {
        return getIngredientsValue(false) + Math.max(0, -coinCost);
    }

    /**
     * Gets all the partial offers contained in this recipe flip.
     */
    public List<PartialOffer> getPartialOffers() {
        List<PartialOffer> offers = new ArrayList<>();
        inputs.values().forEach(map -> offers.addAll(map.values()));
        outputs.values().forEach(map -> offers.addAll(map.values()));
        return offers;
    }
    
    
}
