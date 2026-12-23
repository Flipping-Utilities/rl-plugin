package com.flippingutilities.ui.uiutilities;

import net.runelite.api.gameval.SpriteID;

import java.util.Arrays;
import java.util.List;

public class CustomSpriteIds {
    public static List<Integer> DEFAULT_SLOT_SPRITES = Arrays.asList(
        SpriteID.V2BordersSlim.HORIZONTAL_B,           // Default GE slot bottom
        SpriteID.V2BordersSlim.BOTTOM_LEFT,            // Default GE slot bottom left
        SpriteID.V2BordersSlim.BOTTOM_RIGHT,           // Default GE slot bottom right
        SpriteID.V2BordersSlim.TOP_LEFT,               // Default GE slot top left
        SpriteID.V2BordersSlim.TOP_RIGHT,              // Default GE slot top right
        SpriteID.V2BordersSlim.HORIZONTAL_C,           // Default GE slot horizontal
        SpriteID.V2BordersSlim.INTERSECTION_LEFT,      // Default GE slot intersection left
        SpriteID.V2BordersSlim.INTERSECTION_RIGHT,     // Default GE slot intersection right
        SpriteID.V2BordersSlim.VERTICAL_A,             // Default GE slot left
        SpriteID.V2BordersSlim.VERTICAL_B,             // Default GE slot right
        SpriteID.V2BordersSlim.HORIZONTAL_A,           // Default GE slot top
        SpriteID.GeItembackdrop.BOX                    // Default GE slot item box
    );
}
