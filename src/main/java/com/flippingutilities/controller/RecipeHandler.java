package com.flippingutilities.controller;

import java.time.Instant;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.AccountWideData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.flippingutilities.model.PartialOffer;
import com.flippingutilities.model.RecipeFlip;
import com.flippingutilities.model.RecipeFlipGroup;
import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.utilities.RecipeItem;
import com.flippingutilities.utilities.SORT;
import com.flippingutilities.utilities.TimeRange;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import com.flippingutilities.v2.recipes.RecipeCatalog;
import com.flippingutilities.v2.recipes.RecipeService;
import com.flippingutilities.v2.recipes.RecipeConsumption;
import com.flippingutilities.v2.recipes.V1Recipes;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.gameval.ItemID;

/**
 * Recipes for the 1.x recipe flip screens: the v2 recipe catalog and the user's custom recipes, both owned by 2.0's
 * {@link RecipeService}, exposed as v1 {@link Recipe} views (integer quantities) whose {@link Recipe#getSource()} is the
 * v2 recipe. Only the recipe-flip parts are 1.x's (deleted with 1.x).
 */
@Slf4j
public class RecipeHandler {

    private final RecipeService service;
    /** The catalog the views below were built from. */
    private RecipeCatalog catalog;
    /** v1 views of the catalog recipes, decants first. */
    private volatile List<Recipe> catalogRecipes = new ArrayList<>();
    /** The custom recipes the views below were built from (the service's list). */
    private List<CatalogRecipe> customRecipes = new ArrayList<>();
    private List<Recipe> localRecipes = new ArrayList<>();
    private volatile Map<Integer, List<Recipe>> idToRecipes = new HashMap<>();
    private volatile Map<String, Recipe> keyToRecipe = new HashMap<>();

    /** A handler over its own service, without a profile to save to (tests). */
    public RecipeHandler(RecipeCatalog catalog) {
        this(new RecipeService(catalog, null));
    }

    public RecipeHandler(RecipeService service) {
        this.service = service;
        refresh();
        service.addListener(this::refresh);
    }

    /** Rebuilds the views when the service's catalog or custom recipes changed. */
    private synchronized void refresh() {
        if (service.catalog() != catalog) {
            buildCatalogViews(service.catalog());
        }
        if (!service.customRecipes().equals(customRecipes)) {
            buildCustomViews(service.customRecipes());
        }
    }

    /** Swaps the catalog (a newer remote one, or back to the compiled-in one). */
    public void setCatalog(RecipeCatalog catalog) {
        service.setCatalog(catalog);
    }

    private void buildCatalogViews(RecipeCatalog catalog) {
        this.catalog = catalog;
        List<Recipe> views = new ArrayList<>();
        for (CatalogRecipe r : catalog.getRecipes()) {
            Recipe v = V1Recipes.toV1(r);
            if (v != null) {
                views.add(v);
            }
        }
        // decants were listed before the other recipes in 1.x
        views.sort(Comparator.comparing((Recipe r) -> !"decant".equals(r.getSource().getFamily())));
        this.catalogRecipes = views;
        refreshRecipeMappings();
    }

    public RecipeCatalog getCatalog() {
        return service.catalog();
    }

    public Optional<RecipeFlipGroup> findRecipeFlipGroup(List<RecipeFlipGroup> recipeFlipGroups, Recipe recipe) {
        return recipeFlipGroups.stream().filter(group -> group.getRecipe().equals(recipe)).findFirst();
    }

    // TODO this is pretty inefficient, i don't think it really matters, but might
    // be worth looking into.
    // TODO We could either cache it in the plugin or make the lookups faster
    // somehow.
    /**
     * Gets a map of offer id to partial offer. Since an offer can be referenced by
     * multiple partial offers (each
     * consuming part of the offer) from recipe flips in different recipe flip
     * groups, we need to sum up the amount
     * consumed by each of the partial offers referencing that one offer to get the
     * final partial offer corresponding
     * to that offer id.
     */
    public Map<String, PartialOffer> getOfferIdToPartialOffer(List<RecipeFlipGroup> recipeFlipGroups, int itemId) {
        Map<String, PartialOffer> offerIdToPartialOffer = new HashMap<>();
        for (RecipeFlipGroup recipeFlipGroup : recipeFlipGroups) {
            if (!recipeFlipGroup.isInGroup(itemId)) {
                continue;
            }
            recipeFlipGroup.getOfferIdToPartialOffer(itemId).forEach((offerId, partialOffer) -> {
                if (offerIdToPartialOffer.containsKey(offerId)) {
                    PartialOffer otherPartialOffer = offerIdToPartialOffer.get(offerId);
                    PartialOffer cumulativePartialOffer = otherPartialOffer.clone();
                    cumulativePartialOffer.amountConsumed += partialOffer.amountConsumed;
                    offerIdToPartialOffer.put(offerId, cumulativePartialOffer);
                } else {
                    offerIdToPartialOffer.put(offerId, partialOffer);
                }
            });
        }
        return offerIdToPartialOffer;
    }

    public List<RecipeFlipGroup> createAccountWideRecipeFlipGroupList(Collection<AccountData> allAccountData) {
        Map<String, List<RecipeFlipGroup>> groupedItems = allAccountData.stream()
                .flatMap(accountData -> accountData.getRecipeFlipGroups().stream())
                .filter(rfg -> rfg.getRecipeKey() != null) // Filter out groups without recipeKey
                .map(RecipeFlipGroup::clone)
                .collect(Collectors.groupingBy(RecipeFlipGroup::getRecipeKey));

        List<RecipeFlipGroup> mergedRecipeFlipGroups = groupedItems.values().stream()
                .map(list -> list.stream().reduce(RecipeFlipGroup::merge))
                .filter(Optional::isPresent).map(Optional::get)
                .sorted(Collections.reverseOrder(Comparator.comparing(RecipeFlipGroup::getLatestActivityTime)))
                .collect(Collectors.toList());

        return mergedRecipeFlipGroups;
    }

    /**
     * @return The items in the recipe
     */
    public Map<Integer, Optional<FlippingItem>> getItemsInRecipe(Recipe recipe, List<FlippingItem> items) {
        Set<Integer> ids = recipe.getIds();

        Map<Integer, Optional<FlippingItem>> itemIdToItems = new HashMap<>();
        for (FlippingItem item : items) {
            if (ids.contains(item.getItemId())) {
                itemIdToItems.put(item.getItemId(), Optional.of(item));
            }
        }

        ids.forEach(id -> {
            if (!itemIdToItems.containsKey(id)) {
                itemIdToItems.put(id, Optional.empty());
            }
        });

        return itemIdToItems;
    }

    /**
     * Gets the applicable recipes given an item id and whether you are buying/selling the item.
     * For example, if you are buying a guthan warspear, the applicable recipe is the one where the
     * warspear in the inputs and the guthan set is in the outputs. However, if you were selling the
     * warspear, the applicable recipe would be the one where the guthan set was in the inputs and the
     * warspear was in the outputs. Decants come first, then catalog recipes, then custom recipes.
     */
    public List<Recipe> getApplicableRecipes(int itemId, boolean isBuy) {
        List<Recipe> applicable = new ArrayList<>();
        for (Recipe recipe : idToRecipes.getOrDefault(itemId, Collections.emptyList())) {
            boolean isItemInInputs = recipe.isInput(itemId);
            if (isBuy == isItemInInputs) {
                applicable.add(recipe);
            }
        }
        return applicable;
    }

    /**
     * Whether the amounts picked for each item fit the recipe: exact multiples for fixed recipes (the 1.x rule),
     * within rounding for fractional ones (#78), any positive amounts for flexible ones (#61); by-product outputs
     * may be 0. Null when the recipe can't be judged in the v2 model.
     */
    public static Boolean amountsFitRecipe(Recipe recipe, Map<Integer, Long> consumed) {
        CatalogRecipe source = recipe.getSource();
        if (source == null) {
            source = V1Recipes.fromV1(recipe);
            if (source == null) {
                return null; // not a valid v2 recipe (a synthetic or broken v1 one): the caller keeps the 1.x rule
            }
        }
        return RecipeConsumption.fits(source, consumed);
    }

    private synchronized void refreshRecipeMappings() {
        Map<Integer, List<Recipe>> byItem = new HashMap<>();
        Map<String, Recipe> byKey = new HashMap<>();
        List<Recipe> all = new ArrayList<>(catalogRecipes);
        all.addAll(localRecipes);
        for (Recipe r : all) {
            byKey.putIfAbsent(createRecipeKey(r), r);
            for (Integer id : r.getIds()) {
                byItem.computeIfAbsent(id, k -> new ArrayList<>()).add(r);
            }
        }
        this.idToRecipes = byItem;
        this.keyToRecipe = byKey;
    }

    /**
     * Creates a unique key for a recipe based on its inputs and outputs.
     * Used for identifying duplicate recipes and for recipe references in RecipeFlipGroup.
     */
    public static String createRecipeKey(Recipe recipe) {
        return V1Recipes.key(recipe);
    }

    /**
     * Finds a recipe by its v1 key: a catalog or custom recipe with that key, else (when the catalog fixed the recipe
     * since, e.g. thread per item, #35) a recipe with exactly the old quantities but the fixed recipe's name and rules,
     * so old recipe flips keep their counts.
     */
    public Optional<Recipe> findRecipeByKey(String key) {
        Recipe r = keyToRecipe.get(key);
        if (r != null) {
            return Optional.of(r);
        }
        Optional<CatalogRecipe> fixed = service.catalog().byLegacyKey(key);
        if (fixed.isPresent()) {
            Recipe old = createRecipeFromKey(key);
            if (old != null) {
                return Optional.of(new Recipe(old.getInputs(), old.getOutputs(), fixed.get().getName(), fixed.get()));
            }
        }
        return Optional.empty();
    }

    /**
     * Creates a synthetic Recipe from a recipeKey when the original recipe is not found.
     * RecipeKey format: "inputId:qty,inputId:qty|outputId:qty,outputId:qty"
     */
    public static Recipe createRecipeFromKey(String recipeKey) {
        if (recipeKey == null || recipeKey.isEmpty()) {
            return null;
        }

        try {
            String[] parts = recipeKey.split("\\|");
            if (parts.length != 2) {
                return null;
            }

            List<RecipeItem> inputs = parseRecipeItems(parts[0]);
            List<RecipeItem> outputs = parseRecipeItems(parts[1]);

            if (inputs.isEmpty() && outputs.isEmpty()) {
                return null;
            }

            return new Recipe(inputs, outputs, "Custom Recipe");
        } catch (Exception e) {
            log.warn("Failed to create recipe from key: {}", recipeKey, e);
            return null;
        }
    }

    private static List<RecipeItem> parseRecipeItems(String itemsStr) {
        List<RecipeItem> items = new ArrayList<>();
        if (itemsStr.isEmpty()) {
            return items;
        }

        for (String itemStr : itemsStr.split(",")) {
            String[] idQty = itemStr.split(":");
            if (idQty.length == 2) {
                int id = Integer.parseInt(idQty[0]);
                int quantity = Integer.parseInt(idQty[1]);
                items.add(new RecipeItem(id, quantity));
            }
        }
        return items;
    }

    /**
     * This method computes the initial target values for each of the items when the
     * panel
     * first shows up. This is so that the user doesn't have to manually input them
     * (tho they can still
     * adjust them if they want). The target values are selected such that the max
     * amount of
     * recipes can be made. Here is an example:
     *
     * Lets say there is a recipe where for every item C you need 3 of item A and 5
     * of item B. We
     * can shorten it by saying the recipe is 1C, 3A, and 5B. Now, lets say we have
     * a quantity of 5 for item C,
     * quantity of 9 for item A and a quantity of 25 for item B. What is the max
     * amount of this recipe you can make?
     * The max amount is only 3 because it is limited by that fact you only have 9 A
     * items, even though the amount
     * of C and B items you have can support more recipes.
     *
     * Once we know the max amount of recipes the offers can support, we can
     * multiply the max amount by the
     * amount the recipe needs of each item to know how much of each item we will
     * need to make the max amount of
     * recipes. Continuing with the example above, our max recipes is 3. To get the
     * amount of C items, we would do
     * 1 * 3. To get the amount of B items, we would do 5 * 3. To get the amount of
     * A items, we would do 3 * 3.
     *
     * In short:
     * recipe = 3A, 5B, 1C
     * quantities = 9A 25B 5C
     * max # of this recipe supported per item: A=3, B=5, C=5
     * # of recipe supported in actuality: 3, cause A is constraining it.
     * target values: A = 9(3 * 3), B = 15(3 * 5), C = 3(3 * 1)
     *
     * @param itemIdToPartialOffers all the suitable partial offers for each item
     */
    public Map<Integer, Integer> getTargetValuesForMaxRecipeCount(
            Recipe recipe,
            Map<Integer, List<PartialOffer>> itemIdToPartialOffers,
            boolean useRemainingOffer) {
        Map<Integer, Integer> itemIdToQuantity = recipe.getItemIdToQuantity();
        CatalogRecipe source = recipe.getSource();
        if (source != null && source.isFlexible()) {
            return flexibleTargets(recipe, source, itemIdToPartialOffers, useRemainingOffer);
        }
        Map<Integer, Integer> itemIdToMaxRecipesThatCanBeMade = getItemIdToMaxRecipesThatCanBeMade(recipe,
                itemIdToPartialOffers, useRemainingOffer);
        int lowestRecipeCountThatCanBeMade = itemIdToMaxRecipesThatCanBeMade.values().stream()
                .min(Comparator.comparingInt(i -> i)).orElse(0);
        // if there are items with such few buys/sells that a recipe can't be made,
        // avoid returning target values of 0
        // as we still want to make it clear what the min amount needed for at least one
        // recipe creation is
        if (lowestRecipeCountThatCanBeMade == 0 || lowestRecipeCountThatCanBeMade == Integer.MAX_VALUE) {
            return itemIdToQuantity;
        }
        Map<Integer, Integer> targets = new HashMap<>();
        for (Map.Entry<Integer, Integer> e : itemIdToQuantity.entrySet()) {
            if (isByproduct(source, e.getKey()) && itemIdToPartialOffers.containsKey(e.getKey())) {
                // a by-product takes whatever was sold of it
                targets.put(e.getKey(), (int) Math.min(Integer.MAX_VALUE, total(itemIdToPartialOffers.get(e.getKey()), useRemainingOffer)));
            } else {
                targets.put(e.getKey(), (int) Math.min(Integer.MAX_VALUE, (long) e.getValue() * lowestRecipeCountThatCanBeMade));
            }
        }
        return targets;
    }

    /** Flexible recipes (#61) take every selected unit; coins follow the number of batches made. */
    private Map<Integer, Integer> flexibleTargets(Recipe recipe, CatalogRecipe source,
            Map<Integer, List<PartialOffer>> itemIdToPartialOffers, boolean useRemainingOffer) {
        Map<Integer, Long> amounts = new HashMap<>();
        Map<Integer, Integer> targets = new HashMap<>();
        for (Map.Entry<Integer, Integer> e : recipe.getItemIdToQuantity().entrySet()) {
            if (e.getKey() == ItemID.COINS) {
                continue;
            }
            List<PartialOffer> offers = itemIdToPartialOffers.get(e.getKey());
            long total = offers == null ? 0 : total(offers, useRemainingOffer);
            amounts.put(e.getKey(), total);
            targets.put(e.getKey(), (int) Math.min(Integer.MAX_VALUE, total > 0 ? total : e.getValue()));
        }
        if (recipe.getItemIdToQuantity().containsKey(ItemID.COINS)) {
            long coins = Math.abs(RecipeConsumption.netCoins(source, amounts));
            targets.put(ItemID.COINS, (int) Math.min(Integer.MAX_VALUE, coins));
        }
        return targets;
    }

    private static long total(List<PartialOffer> offers, boolean useRemainingOffer) {
        return offers.stream().mapToLong(
                po -> useRemainingOffer ? po.getOffer().getCurrentQuantityInTrade() - po.amountConsumed
                        : po.amountConsumed)
                .sum();
    }

    private static boolean isByproduct(CatalogRecipe source, int itemId) {
        return source != null && source.getOutputs().stream().anyMatch(c -> c.getItemId() == itemId && c.isByproduct());
    }

    /**
     * Gets a mapping of item id to the max amount of recipes that can be
     * contributed to for each item in the given
     * partial offers
     */
    public Map<Integer, Integer> getItemIdToMaxRecipesThatCanBeMade(
            Recipe recipe,
            Map<Integer, List<PartialOffer>> itemIdToPartialOffers,
            boolean useRemainingOffer) {
        Map<Integer, Integer> itemIdToQuantity = recipe.getItemIdToQuantity();
        CatalogRecipe source = recipe.getSource();
        boolean flexible = source != null && source.isFlexible();
        return itemIdToPartialOffers.entrySet().stream().map(e -> {
            int itemId = e.getKey();
            //make sure that coins and by-products are never a limiting factor in how many recipes can be made: coins
            //are automatically accounted for, by-products may be missing
            if (itemId == ItemID.COINS || isByproduct(source, itemId)) {
                return new AbstractMap.SimpleEntry<>(itemId, Integer.MAX_VALUE);
            }
            long totalQuantity = total(e.getValue(), useRemainingOffer);
            if (flexible) {
                return new AbstractMap.SimpleEntry<>(itemId, totalQuantity > 0 ? Integer.MAX_VALUE : 0);
            }
            long quantityNeededForRecipe = itemIdToQuantity.get(itemId);
            int maxRecipesThatCanBeMade = (int) Math.min(Integer.MAX_VALUE, totalQuantity / quantityNeededForRecipe);
            return new AbstractMap.SimpleEntry<>(itemId, maxRecipesThatCanBeMade);
        }).collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
    }

    public void addRecipeFlip(List<RecipeFlipGroup> recipeFlipGroups, RecipeFlip recipeFlip, Recipe recipe) {
        for (RecipeFlipGroup recipeFlipGroup : recipeFlipGroups) {
            if (recipe.equals(recipeFlipGroup.getRecipe())) {
                recipeFlipGroup.addRecipeFlip(recipeFlip);
                return;
            }
        }
        RecipeFlipGroup recipeFlipGroup = new RecipeFlipGroup(recipe);
        recipeFlipGroup.addRecipeFlip(recipeFlip);
        recipeFlipGroups.add(recipeFlipGroup);
    }

    public List<RecipeFlipGroup> sortRecipeFlipGroups(List<RecipeFlipGroup> items, SORT selectedSort,
            Instant startOfInterval) {
        return sortRecipeFlipGroups(items, selectedSort, TimeRange.from(startOfInterval));
    }

    public List<RecipeFlipGroup> sortRecipeFlipGroups(List<RecipeFlipGroup> items, SORT selectedSort,
            TimeRange range) {
        List<RecipeFlipGroup> result = new ArrayList<>(items);

        if (selectedSort == null || result.isEmpty()) {
            return result;
        }

        switch (selectedSort) {
            case TIME:
                result.sort(Comparator.comparing(group -> latestFlipInRange(group, range)));
                break;
            case FLIP_COUNT:
                result.sort(Comparator.comparing(group -> {
                    List<RecipeFlip> flips = group.getFlipsInInterval(range);
                    return flips.stream().mapToInt(rf -> rf.getRecipeCountMade(group.getRecipe())).sum();
                }));
                break;
            case TOTAL_PROFIT:
                result.sort(Comparator.comparing(group -> {
                    List<RecipeFlip> flips = group.getFlipsInInterval(range);
                    return flips.stream().mapToLong(RecipeFlip::getProfit).sum();
                }));
                break;
            case PROFIT_EACH:
                result.sort(Comparator.comparing(group -> {
                    List<RecipeFlip> flips = group.getFlipsInInterval(range);
                    long totalProfit = flips.stream().mapToLong(RecipeFlip::getProfit).sum();
                    long totalRecipesMade = flips.stream().mapToInt(rf -> rf.getRecipeCountMade(group.getRecipe()))
                            .sum();
                    return totalRecipesMade == 0 ? -Double.MAX_VALUE : (double) totalProfit / totalRecipesMade;
                }));
                break;
            case ROI:
                result.sort(Comparator.comparing(group -> {
                    List<RecipeFlip> flips = group.getFlipsInInterval(range);
                    long totalProfit = flips.stream().mapToLong(RecipeFlip::getProfit).sum();
                    long totalExpense = flips.stream().mapToLong(RecipeFlip::getExpense).sum();
                    return (float) totalProfit / totalExpense * 100;
                }));
                break;
        }
        Collections.reverse(result);
        return result;
    }

    /**
     * Sorts by the newest flip the user can actually see, so flips outside the range do not make a
     * group look more recent.
     */
    private static Instant latestFlipInRange(RecipeFlipGroup group, TimeRange range) {
        return group.getFlipsInInterval(range).stream()
            .map(RecipeFlip::getTimeOfCreation)
            .max(Instant::compareTo)
            .orElse(Instant.MIN);
    }

    public void deleteInvalidRecipeFlips(List<OfferEvent> offers, List<RecipeFlipGroup> recipeFlipGroups) {
        deleteInvalidRecipeFlips(offers, recipeFlipGroups, TimeRange.ALL);
    }

    /**
     * Deleting inside a range must not cascade into flips created outside it, so the range also
     * bounds which dependent flips are removed.
     */
    public void deleteInvalidRecipeFlips(List<OfferEvent> offers, List<RecipeFlipGroup> recipeFlipGroups,
                                         TimeRange range) {
        if (offers.isEmpty()) {
            return;
        }
        int itemId = offers.get(0).getItemId();
        // get all the rfgs containing recipe flips that the offers could possibly be
        // referenced in
        recipeFlipGroups.stream().filter(rfg -> rfg.isInGroup(itemId))
                .forEach(rfg -> rfg.deleteFlipsWithDeletedOffers(offers, range));
    }

    /**
     * Loads the custom recipes from the account-wide data: the v2 list, plus v1 recipes not in it (all of them on the
     * first 2.0 run, or recipes a 1.x install added since). Writes the result back (v2 list + v1 mirror).
     *
     * @return true when the account-wide data changed and should be saved
     */
    public boolean loadCustomRecipes(AccountWideData data) {
        List<CatalogRecipe> before = data.getCustomRecipes() == null ? new ArrayList<>() : data.getCustomRecipes();
        List<CatalogRecipe> merged = V1Recipes.migrate(data.getLocalRecipes(), before);
        service.replaceInMemory(merged);
        boolean changed = !merged.equals(before);
        if (changed) {
            log.info("migrated {} custom recipes to the v2 recipe model", merged.size() - before.size());
            storeCustomRecipes(data);
        }
        return changed;
    }

    /** Writes the custom recipes (v2) and their v1 mirror, so a 1.x install still sees them. */
    public void storeCustomRecipes(AccountWideData data) {
        List<CatalogRecipe> list = service.customRecipes();
        data.setCustomRecipes(new ArrayList<>(list));
        data.setLocalRecipes(V1Recipes.v1Mirror(list));
    }

    public List<CatalogRecipe> getCustomRecipes() {
        return new ArrayList<>(service.customRecipes());
    }

    private void buildCustomViews(List<CatalogRecipe> recipes) {
        this.customRecipes = recipes;
        List<Recipe> views = new ArrayList<>();
        for (CatalogRecipe r : customRecipes) {
            Recipe v = V1Recipes.toV1(r);
            if (v != null) {
                views.add(v);
            }
        }
        this.localRecipes = views;
        refreshRecipeMappings();
    }

    /** Adds a custom recipe, or replaces the one with the same id (an edit keeps the id). Saved by the service. */
    public void addCustomRecipe(CatalogRecipe recipe) {
        if (recipe == null || !recipe.problems().isEmpty()) {
            return;
        }
        service.save(recipe);
    }

    public boolean removeCustomRecipe(String id) {
        return service.remove(id);
    }

    /** v1 views of the custom recipes (each with its v2 {@link Recipe#getSource()}). */
    public synchronized List<Recipe> getLocalRecipes() {
        return new ArrayList<>(localRecipes);
    }
}
