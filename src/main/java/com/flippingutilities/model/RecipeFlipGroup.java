package com.flippingutilities.model;

import com.flippingutilities.utilities.Recipe;
import com.google.gson.annotations.Expose;
import com.google.gson.annotations.SerializedName;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * All the recipe flips a 1.x file has of one recipe. The file names the recipe by its key (its inputs and outputs, see
 * {@code V1Recipes.key}); older ones hold the whole recipe instead, which is read but not written.
 */
@Data
@NoArgsConstructor
public class RecipeFlipGroup {
    private String recipeKey;

    @SerializedName("recipe")
    @Expose(serialize = false, deserialize = true)
    private Recipe recipe;

    private List<RecipeFlip> recipeFlips = new ArrayList<>();

    public RecipeFlipGroup(String recipeKey, List<RecipeFlip> recipeFlips) {
        this.recipeKey = recipeKey;
        this.recipeFlips = recipeFlips;
    }

    public List<PartialOffer> getPartialOffers() {
        return recipeFlips.stream().flatMap(rf -> rf.getPartialOffers().stream()).collect(Collectors.toList());
    }
}
