package com.flippingutilities.utilities;

import com.flippingutilities.v2.recipes.CatalogRecipe;
import lombok.Data;

import java.util.*;
import java.util.stream.Collectors;

/**
 * v1 recipe (integer quantities), used by the recipe flip screens and stored in v1 files. Since 2.0 every v1 recipe the
 * plugin builds is a view of a v2 {@link CatalogRecipe} ({@link #getSource()}), scaled to whole numbers.
 */
@Data
public class Recipe {
    List<RecipeItem> inputs;
    List<RecipeItem> outputs;
    String name;
    /** The v2 recipe this view was made from; null for recipes read from a v1 file. Never serialized. */
    transient CatalogRecipe source;

    public Recipe(List<RecipeItem> inputs, List<RecipeItem> outputs, String name) {
        this.inputs = inputs;
        this.outputs = outputs;
        this.name = name;
    }

    public Recipe(List<RecipeItem> inputs, List<RecipeItem> outputs, String name, CatalogRecipe source) {
        this(inputs, outputs, name);
        this.source = source;
    }

    /**
     * Gets the item ids for all the items in the outputs and inputs of the recipe
     */
    public Set<Integer> getIds() {
        Set<Integer> ids = new HashSet<>();
        inputs.forEach(r -> ids.add(r.id));
        outputs.forEach(r -> ids.add(r.id));
        return ids;
    }

    public boolean isInRecipe(int itemId) {
        return getIds().contains(itemId);
    }

    /**
     * Gets a mapping of item id in the recipe to desired quantity of that item
     */
    public Map<Integer, Integer> getItemIdToQuantity() {
        Map<Integer, Integer> itemIdToQuantity = new HashMap<>();
        inputs.forEach(r -> itemIdToQuantity.put(r.id, r.quantity));
        outputs.forEach(r -> itemIdToQuantity.put(r.id, r.quantity));
        return itemIdToQuantity;
    }

    /**
     * Checks whether the given item is an input for this recipe
     */
    public boolean isInput(int itemId) {
        return inputs.stream().anyMatch(ri -> ri.id == itemId);
    }

    public Set<Integer> getInputIds() {
        return inputs.stream().map(ri -> ri.id).collect(Collectors.toSet());
    }

    public Set<Integer> getOutputIds() {
        return outputs.stream().map(ri -> ri.id).collect(Collectors.toSet());
    }
}
