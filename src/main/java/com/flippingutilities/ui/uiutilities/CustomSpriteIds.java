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

    public static final int RED_GE_SLOT_BOTTOM = 189546140;
    public static final int RED_GE_SLOT_BOTTOM_LEFT = 189546141;
    public static final int RED_GE_SLOT_BOTTOM_RIGHT = 189546142;
    public static final int RED_GE_SLOT_TOP_LEFT = 189546143;
    public static final int RED_GE_SLOT_TOP_RIGHT = 189546144;
    public static final int RED_GE_SLOT_HORIZONTAL = 189546145;
    public static final int RED_GE_SLOT_INTERSECTION_LEFT = 189546146;
    public static final int RED_GE_SLOT_INTERSECTION_RIGHT = 189546147;
    public static final int RED_GE_SLOT_LEFT = 189546148;
    public static final int RED_GE_SLOT_RIGHT = 189546149;
    public static final int RED_GE_SLOT_TOP = 189546150;
    public static final int RED_GE_SLOT_ITEM_BOX = 189546151;
    public static List<Integer> RED_SLOT_SPRITES = Arrays.asList(
        RED_GE_SLOT_BOTTOM, RED_GE_SLOT_BOTTOM_LEFT, RED_GE_SLOT_BOTTOM_RIGHT,
        RED_GE_SLOT_TOP_LEFT, RED_GE_SLOT_TOP_RIGHT, RED_GE_SLOT_HORIZONTAL,
        RED_GE_SLOT_INTERSECTION_LEFT, RED_GE_SLOT_INTERSECTION_RIGHT, RED_GE_SLOT_LEFT,
        RED_GE_SLOT_RIGHT, RED_GE_SLOT_TOP, RED_GE_SLOT_ITEM_BOX);

    public static final int BLUE_GE_SLOT_BOTTOM = 189546152;
    public static final int BLUE_GE_SLOT_BOTTOM_LEFT = 189546153;
    public static final int BLUE_GE_SLOT_BOTTOM_RIGHT = 189546154;
    public static final int BLUE_GE_SLOT_TOP_LEFT = 189546155;
    public static final int BLUE_GE_SLOT_TOP_RIGHT = 189546156;
    public static final int BLUE_GE_SLOT_HORIZONTAL = 189546157;
    public static final int BLUE_GE_SLOT_INTERSECTION_LEFT = 189546158;
    public static final int BLUE_GE_SLOT_INTERSECTION_RIGHT = 189546159;
    public static final int BLUE_GE_SLOT_LEFT = 189546160;
    public static final int BLUE_GE_SLOT_RIGHT = 189546161;
    public static final int BLUE_GE_SLOT_TOP = 189546162;
    public static final int BLUE_GE_SLOT_ITEM_BOX = 189546163;
    public static List<Integer> BLUE_SLOT_SPRITES = Arrays.asList(
        BLUE_GE_SLOT_BOTTOM, BLUE_GE_SLOT_BOTTOM_LEFT, BLUE_GE_SLOT_BOTTOM_RIGHT,
        BLUE_GE_SLOT_TOP_LEFT, BLUE_GE_SLOT_TOP_RIGHT, BLUE_GE_SLOT_HORIZONTAL,
        BLUE_GE_SLOT_INTERSECTION_LEFT, BLUE_GE_SLOT_INTERSECTION_RIGHT, BLUE_GE_SLOT_LEFT,
        BLUE_GE_SLOT_RIGHT, BLUE_GE_SLOT_TOP, BLUE_GE_SLOT_ITEM_BOX);

    public static final int GREEN_GE_SLOT_BOTTOM = 189546164;
    public static final int GREEN_GE_SLOT_BOTTOM_LEFT = 189546165;
    public static final int GREEN_GE_SLOT_BOTTOM_RIGHT = 189546166;
    public static final int GREEN_GE_SLOT_TOP_LEFT = 189546167;
    public static final int GREEN_GE_SLOT_TOP_RIGHT = 189546168;
    public static final int GREEN_GE_SLOT_HORIZONTAL = 189546169;
    public static final int GREEN_GE_SLOT_INTERSECTION_LEFT = 189546170;
    public static final int GREEN_GE_SLOT_INTERSECTION_RIGHT = 189546171;
    public static final int GREEN_GE_SLOT_LEFT = 189546172;
    public static final int GREEN_GE_SLOT_RIGHT = 189546173;
    public static final int GREEN_GE_SLOT_TOP = 189546174;
    public static final int GREEN_GE_SLOT_ITEM_BOX = 189546175;
    public static List<Integer> GREEN_SLOT_SPRITES = Arrays.asList(
        GREEN_GE_SLOT_BOTTOM, GREEN_GE_SLOT_BOTTOM_LEFT, GREEN_GE_SLOT_BOTTOM_RIGHT,
        GREEN_GE_SLOT_TOP_LEFT, GREEN_GE_SLOT_TOP_RIGHT, GREEN_GE_SLOT_HORIZONTAL,
        GREEN_GE_SLOT_INTERSECTION_LEFT, GREEN_GE_SLOT_INTERSECTION_RIGHT, GREEN_GE_SLOT_LEFT,
        GREEN_GE_SLOT_RIGHT, GREEN_GE_SLOT_TOP, GREEN_GE_SLOT_ITEM_BOX);

    // idle slots (2.0 slot states), tinted from the green set; same order as the other sets
    public static final int YELLOW_GE_SLOT_BASE = 189546176;
    public static List<Integer> YELLOW_SLOT_SPRITES = Arrays.asList(
        YELLOW_GE_SLOT_BASE, YELLOW_GE_SLOT_BASE + 1, YELLOW_GE_SLOT_BASE + 2, YELLOW_GE_SLOT_BASE + 3,
        YELLOW_GE_SLOT_BASE + 4, YELLOW_GE_SLOT_BASE + 5, YELLOW_GE_SLOT_BASE + 6, YELLOW_GE_SLOT_BASE + 7,
        YELLOW_GE_SLOT_BASE + 8, YELLOW_GE_SLOT_BASE + 9, YELLOW_GE_SLOT_BASE + 10, YELLOW_GE_SLOT_BASE + 11);
}
