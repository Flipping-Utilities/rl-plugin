package com.flippingutilities.itemview;

import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;
import net.runelite.http.api.item.ItemPrice;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * ItemManager.search covers every tradeable item (RuneLite's price list) and only reads an
 * in-memory map, so it runs off the client thread; no 30k ItemComposition scan as in the recipe
 * ItemSearchBox. Ranking: exact name, then prefix, then substring, shorter names first.
 */
public final class RuneLiteItemCatalog implements ItemCatalog {
    private final ItemManager itemManager;

    public RuneLiteItemCatalog(ItemManager itemManager) {
        this.itemManager = itemManager;
    }

    @Override
    public List<ItemRef> search(String query, int max) {
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<ItemRef> out = new ArrayList<>();
        if (q.length() < 2) {
            return out;
        }
        List<ItemPrice> matches = new ArrayList<>(itemManager.search(q));
        matches.sort(rank(q));
        for (ItemPrice p : matches) {
            out.add(ref(p.getId(), p.getName()));
            if (out.size() >= max) {
                break;
            }
        }
        return out;
    }

    @Override
    public ItemRef get(int itemId) {
        // getItemComposition needs the client thread; the name is taken from the search index
        // by callers instead, so this only resolves limit metadata.
        return ref(itemId, null);
    }

    private ItemRef ref(int id, String name) {
        ItemStats stats = itemManager.getItemStats(id);
        int limit = stats == null ? 0 : stats.getGeLimit();
        Boolean members = null;
        return new ItemRef(id, name, members, limit);
    }

    static Comparator<ItemPrice> rank(String q) {
        return Comparator.<ItemPrice>comparingInt(p -> score(p.getName().toLowerCase(Locale.ROOT), q))
            .thenComparingInt(p -> p.getName().length())
            .thenComparing(ItemPrice::getName);
    }

    static int score(String name, String q) {
        if (name.equals(q)) {
            return 0;
        }
        if (name.startsWith(q)) {
            return 1;
        }
        return name.contains(" " + q) ? 2 : 3;
    }
}
