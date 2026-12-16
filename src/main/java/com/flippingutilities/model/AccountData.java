/*
 * Copyright (c) 2020, Belieal <https://github.com/Belieal>
 * All rights reserved.
 *
 * Redistribution and use in source and binary forms, with or without
 * modification, are permitted provided that the following conditions are met:
 *
 * 1. Redistributions of source code must retain the above copyright notice, this
 *    list of conditions and the following disclaimer.
 *
 * 2. Redistributions in binary form must reproduce the above copyright notice,
 *    this list of conditions and the following disclaimer in the documentation
 *    and/or other materials provided with the distribution.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
 * AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
 * IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
 * DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
 * FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
 * DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
 * SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
 * CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
 * OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package com.flippingutilities.model;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.ui.widgets.SlotActivityTimer;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;
@Slf4j
@Data
public class AccountData {
    /**
     * Current version of the AccountData format.
     * Increment this when making breaking changes to the data format.
     */
    public static final int CURRENT_VERSION = 1;

    /**
     * Names the game gives members items on free-to-play worlds: "Members object" in older clients,
     * "<real name> (Members)" in newer ones.
     */
    private static final String MEMBERS_OBJECT_NAME = "Members object";
    private static final String MEMBERS_NAME_SUFFIX = " (Members)";
    
    private Integer version;
    private Map<Integer, OfferEvent> lastOffers = new HashMap<>();
    private List<FlippingItem> trades = new ArrayList<>();
    private Instant sessionStartTime = Instant.now();
    private long accumulatedSessionTimeMillis = 0;
    private Instant lastSessionTimeUpdate;
    private List<SlotActivityTimer> slotTimers;
    private List<RecipeFlipGroup> recipeFlipGroups = new ArrayList<>();
    private Instant lastStoredAt = Instant.EPOCH;
    private Instant lastModifiedAt = Instant.now();
    /**
     * Unsigned decimal string of the RuneLite account hash ({@code client.getAccountHash()}), the stable id of
     * the OSRS account. Files stay named after the RSN; this is null until the account logs in with a version of
     * the plugin that records it.
     */
    private String accountId;
    /** Sync outbox. Null in files written before syncing existed, see {@link #getSync()}. */
    private AccountSyncState sync;

    public AccountSyncState getSync() {
        if (sync == null) {
            sync = new AccountSyncState();
        }
        return sync;
    }
    /**
     * Returns true if this AccountData needs to be migrated.
     * Old files don't have a version field (null), or have an older version.
     * Only migrates if there's actual data to migrate (fails silently for empty/failed loads).
     */
    public boolean needsMigration() {
        // Don't migrate if no data - could be a failed load (e.g., file too large)
        // This prevents overwriting large files with empty data
        if (trades.isEmpty() && recipeFlipGroups.isEmpty()) {
            log.debug("No migration needed: no data (trades={}, recipeFlips={})", trades.size(), recipeFlipGroups.size());
            return false;
        }
        boolean needed = version == null || version < CURRENT_VERSION;
        log.debug("Migration check: version={}, CURRENT_VERSION={}, needed={}", version, CURRENT_VERSION, needed);
        return needed;
    }
    
    /**
     * Marks this AccountData as migrated by setting the version to current.
     * Also cleans up any redundant data.
     */
    public void markMigrated() {
        version = CURRENT_VERSION;
        cleanup();
    }
    
    /**
     * Cleans up redundant data to reduce file size.
     * Removes PartialOffers with amountConsumed == 0.
     */
    public void cleanup() {
        recipeFlipGroups.forEach(RecipeFlipGroup::cleanup);
    }

    /**
     * Resets all session related data associated with an account. This is called when the plugin first starts
     * as that's when a new session is "started" and when a user wants to start a new session for an account.
     */
    public void startNewSession() {
        sessionStartTime = Instant.now();
        accumulatedSessionTimeMillis = 0;
        lastSessionTimeUpdate = null;
    }

    /**
     * Over time as we delete/add fields, we need to make sure the fields are set properly the first time the user
     * loads their trades after the new update. This method serves as a way to sanitize the data. It also ensures
     * that the FlippingItems have their non persisted fields set from history.
     */
    public void prepareForUse(FlippingPlugin plugin) {
        fixIncorrectItemNames(plugin.getItemManager());

        Map<String, OfferEvent> hydratedOffers = new HashMap<>();

        for (FlippingItem item : trades) {
            //in case ge limits have been updated
            int tradeItemId = item.getItemId();
            ItemStats itemStats = plugin.getItemManager().getItemStats(tradeItemId);
            int geLimit = itemStats != null ? itemStats.getGeLimit() : 0;

            item.hydrate(geLimit);
        }

        int merged = mergeDuplicateItems();
        if (merged > 0) {
            log.info("merged {} duplicate flipping items", merged);
        }

        for (FlippingItem item : trades) {
            item.getHistory().getCompressedOfferEvents().forEach(o -> hydratedOffers.put(o.getUuid(), o));
        }

        hydrateRecipeFlipGroups(plugin);
        hydratePartialOffers(hydratedOffers);
        hydrateSlotTimers(plugin);
    }

    private void hydrateRecipeFlipGroups(FlippingPlugin plugin) {
        for (RecipeFlipGroup group : recipeFlipGroups) {
            group.hydrateRecipe(plugin.getRecipeHandler());
        }
    }

    private void hydrateSlotTimers(FlippingPlugin plugin) {
        if (slotTimers == null) {
            slotTimers = setupSlotTimers(plugin);
        } else {
            slotTimers.forEach(timer -> {
                timer.setClient(plugin.getClient());
                timer.setPlugin(plugin);
            });
        }
    }

    private void hydratePartialOffers(Map<String, OfferEvent> hydratedOffers) {
        List<PartialOffer> partialOffers = recipeFlipGroups.stream()
            .flatMap(rfg -> rfg.getPartialOffers().stream())
            .collect(Collectors.toList());
        partialOffers.forEach(po -> {
            po.hydrateOffer(hydratedOffers);
            if (po.getOffer() == null) {
                log.warn("partial offer references deleted offer event with uuid: {}", po.getOfferUuid());
                return;
            }
            OfferEvent o = hydratedOffers.get(po.getOfferUuid());
            if (o != null) {
                po.hydrateUnderlyingOfferEvent(o.getMadeBy(), o.getItemName());
            }
        });
    }

    /**
     * When a user is on an f2p world and receives events for members items (cause they were already in the GE),
     * the item manager doesn't return the item's real name: older clients return "Members object", newer ones
     * "<real name> (Members)". The item manager returns the correct name when the user is on a member's world or
     * logged out. As such, this method is called when the plugin starts and whenever the user logs into a members
     * world to clean up those placeholder item names.
     */
    public void fixIncorrectItemNames(ItemManager itemManager) {
        trades.forEach(item -> {
            if (isPlaceholderItemName(item.getItemName())) {
                String actualName = itemManager.getItemComposition(item.getItemId()).getName();
                if (actualName != null && !actualName.equals(item.getItemName())) {
                    item.setItemName(actualName);
                    item.getHistory().setOfferNames(actualName);
                }
            }
        });
    }

    static boolean isPlaceholderItemName(String name) {
        return name == null || name.isEmpty() || name.equals(MEMBERS_OBJECT_NAME) || name.endsWith(MEMBERS_NAME_SUFFIX);
    }

    /**
     * Returns the flipping item for the given item id, adding the one built by the factory if there is none yet.
     * The lookup and the add are atomic, so offers coming in from different threads (client thread for live GE
     * events, Swing thread for the GE history tab) can't both add an item for the same id.
     */
    public synchronized FlippingItem findOrAddItem(int itemId, Supplier<FlippingItem> factory) {
        for (FlippingItem item : trades) {
            if (item.getItemId() == itemId) {
                return item;
            }
        }
        FlippingItem item = factory.get();
        trades.add(0, item);
        return item;
    }

    /**
     * There should only be one flipping item per item id, but a race between threads adding the same item used to
     * be able to create two (showing as two rows, often one with a placeholder members name). This folds such
     * duplicates back into one item, keeping the position of the first one. Must be called after the items are
     * hydrated, as {@link FlippingItem#merge} relies on the latest activity time.
     *
     * @return the number of duplicate items that were merged away
     */
    synchronized int mergeDuplicateItems() {
        Map<Integer, FlippingItem> byId = new LinkedHashMap<>();
        int duplicates = 0;
        for (FlippingItem item : trades) {
            FlippingItem existing = byId.get(item.getItemId());
            if (existing == null) {
                byId.put(item.getItemId(), item);
                continue;
            }
            duplicates++;
            FlippingItem kept = FlippingItem.merge(existing, item);
            FlippingItem dropped = kept == existing ? item : existing;
            if (isPlaceholderItemName(kept.getItemName()) && !isPlaceholderItemName(dropped.getItemName())) {
                kept.setItemName(dropped.getItemName());
            }
            kept.setValidFlippingPanelItem(Boolean.TRUE.equals(kept.getValidFlippingPanelItem())
                || Boolean.TRUE.equals(dropped.getValidFlippingPanelItem()));
            Set<String> seen = new HashSet<>();
            kept.getHistory().getCompressedOfferEvents().removeIf(o -> o.getUuid() != null && !seen.add(o.getUuid()));
            kept.hydrate(kept.getTotalGELimit());
            // LinkedHashMap keeps the insertion order of the key, so the merged item takes the first one's spot
            byId.put(item.getItemId(), kept);
        }
        if (duplicates > 0) {
            trades.clear();
            trades.addAll(byId.values());
        }
        return duplicates;
    }

    private List<SlotActivityTimer> setupSlotTimers(FlippingPlugin plugin) {
        ArrayList<SlotActivityTimer> slotTimers = new ArrayList<>();
        for (int slotIndex = 0; slotIndex < 8; slotIndex++) {
            slotTimers.add(new SlotActivityTimer(plugin, plugin.getClient(), slotIndex));
        }
        return slotTimers;
    }
}
