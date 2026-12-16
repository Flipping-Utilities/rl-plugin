package com.flippingutilities.ui.itemview;

import net.runelite.client.game.ItemManager;
import net.runelite.client.util.AsyncBufferedImage;

import javax.swing.JLabel;

/** Sets an item icon on a label; the RuneLite version loads asynchronously (AsyncBufferedImage). */
public interface ItemIcons {
    void apply(int itemId, JLabel target);

    static ItemIcons of(ItemManager itemManager) {
        return (itemId, target) -> {
            AsyncBufferedImage image = itemManager.getImage(itemId);
            image.addTo(target);
        };
    }
}
