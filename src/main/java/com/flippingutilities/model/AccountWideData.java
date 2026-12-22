package com.flippingutilities.model;

import com.flippingutilities.utilities.Recipe;
import com.flippingutilities.v2.ingame.OptionMigration;
import com.flippingutilities.v2.recipes.CatalogRecipe;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

@Data
@Slf4j
public class AccountWideData {
    /**
     * Edited on the EDT (offer editor) and read on the client thread (offer strip) and the AWT thread (hotkeys), so
     * it is a copy-on-write list. Gson fills a declared {@code List} with an ArrayList: {@link #setDefaults()}, which
     * runs after every load, and the setter switch it back.
     */
    List<Option> options = new CopyOnWriteArrayList<>();
    List<Section> sections = new ArrayList<>();
    /** v1 custom recipes: since 2.0 a mirror of {@link #customRecipes} (whole numbers) kept for 1.x installs. */
    List<Recipe> localRecipes = new ArrayList<>();
    /** Custom recipes in the v2 model (fractions, coins out, by-products, flexible), the source of truth since 2.0. */
    List<CatalogRecipe> customRecipes = new ArrayList<>();
    boolean shouldMakeNewAdditions = true;
    /** True until the 2.0 option sources were added to this profile once (see OptionMigration). */
    boolean shouldAddV2Options = true;
    /** Set when 1.x insta buy/sell options were migrated; the plugin shows a one-time notice and clears it. */
    boolean pendingInstaMigrationNotice;
    String instaMigrationNotice;
    boolean enhancedSlots = true;
    String jwt;

    public void setOptions(List<Option> options) {
        this.options = concurrent(options);
    }

    private static List<Option> concurrent(List<Option> options) {
        if (options instanceof CopyOnWriteArrayList) {
            return options;
        }
        return options == null ? new CopyOnWriteArrayList<>() : new CopyOnWriteArrayList<>(options);
    }

    public boolean setDefaults() {
        boolean didChangeData = false;
        options = concurrent(options);

        if (options.isEmpty()) {
            options.addAll(OptionMigration.defaults());
            shouldMakeNewAdditions = false;
            shouldAddV2Options = false;
            didChangeData = true;
        }

        OptionMigration.Result migration = OptionMigration.migrate(options, shouldAddV2Options);
        if (shouldAddV2Options) {
            shouldAddV2Options = false;
            didChangeData = true;
        }
        if (!migration.migratedInsta.isEmpty()) {
            pendingInstaMigrationNotice = true;
            instaMigrationNotice = OptionMigration.noticeFor(migration.migratedInsta);
        }
        didChangeData |= migration.changed;
        //adding wiki options to users' existing options only once and making sure that its not added again by setting shouldMakeNewAdditions.
        //i need to use that flag so i don't add it multiple times in case a user deletes those options.
        boolean alreadyHasWikiOptions = options.stream().anyMatch(o -> o.getProperty().equals(Option.WIKI_BUY) || o.getProperty().equals(Option.WIKI_SELL));
        if (shouldMakeNewAdditions && !alreadyHasWikiOptions) {
            options.add(0, new Option("n", Option.WIKI_SELL, "+0", false));
            options.add(0, new Option("j", Option.WIKI_BUY, "+0", false));
            shouldMakeNewAdditions = false;
            didChangeData = true;
        }

        if (sections.isEmpty()) {
            didChangeData = true;
            setDefaultFlippingItemPanelSections();
        }

        //1.x margin-check sections are gone in 2.0; saved layouts carrying them drop them on load
        for (Section section : sections) {
            if (section.dropRetiredLabels()) {
                didChangeData = true;
            }
        }
        return didChangeData;
    }

    private void setDefaultFlippingItemPanelSections() {
        Section importantSection = new Section("Important");
        Section otherSection = new Section("Other");

        importantSection.defaultExpanded = true;
        importantSection.showLabel(Section.WIKI_BUY_PRICE, true);
        importantSection.showLabel(Section.WIKI_SELL_PRICE, true);
        importantSection.showLabel(Section.LAST_BUY_PRICE, true);
        importantSection.showLabel(Section.LAST_SELL_PRICE, true);

        otherSection.showLabel(Section.WIKI_PROFIT_EACH, true);
        otherSection.showLabel(Section.POTENTIAL_PROFIT, true);
        otherSection.showLabel(Section.REMAINING_GE_LIMIT, true);
        otherSection.showLabel(Section.ROI, true);
        otherSection.showLabel(Section.GE_LIMIT_REFRESH_TIMER, true);

        sections.add(importantSection);
        sections.add(otherSection);
    }

}
