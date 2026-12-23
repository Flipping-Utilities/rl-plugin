package com.flippingutilities.ui.uiutilities;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.v2.ui.components.SlotLook;
import net.runelite.api.Client;
import net.runelite.client.util.ImageUtil;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

/**
 * Loads the sprite images into memory and then sets them in the
 * client sprite overrides. Also maintains a mapping of the dynamic
 * children indices and the custom sprite ids they map to.
 */
public class GeSpriteLoader {
    //the indexes of the widgets in the dynamic child list of the slot widget
    public static final int TOP_CHILD_IDX = 5;
    public static final int BOTTOM_CHILD_IDX = 6;
    public static final int LEFT_CHILD_IDX = 7;
    public static final int RIGHT_CHILD_IDX = 8;
    public static final int TOP_LEFT_CHILD_IDX = 9;
    public static final int TOP_RIGHT_CHILD_IDX = 10;
    public static final int BOTTOM_LEFT_CHILD_IDX = 11;
    public static final int BOTTOM_RIGHT_CHILD_IDX = 12;
    public static final int HORIZONTAL_CHILD_IDX = 13;
    public static final int LEFT_INTERSECTION_CHILD_IDX = 14;
    public static final int RIGHT_INTERSECTION_CHILD_IDX = 15;
    public static final int ITEM_BOX_CHILD_IDX = 17;

    public static final List<Integer> DYNAMIC_CHILDREN_IDXS = Arrays.asList(
        BOTTOM_CHILD_IDX, BOTTOM_LEFT_CHILD_IDX,BOTTOM_RIGHT_CHILD_IDX,
        TOP_LEFT_CHILD_IDX, TOP_RIGHT_CHILD_IDX, HORIZONTAL_CHILD_IDX,
        LEFT_INTERSECTION_CHILD_IDX, RIGHT_INTERSECTION_CHILD_IDX,
        LEFT_CHILD_IDX, RIGHT_CHILD_IDX, TOP_CHILD_IDX, ITEM_BOX_CHILD_IDX);

    public static Map<Integer, Integer> CHILDREN_IDX_TO_DEFAULT_SPRITE_ID = createChildIdxToSpriteIdMap(CustomSpriteIds.DEFAULT_SLOT_SPRITES);
    /** The plugin's own slot borders, one per state, made from one set of images in the colours of {@link SlotLook}. */
    public enum Border {
        OUTBID(189546176, SlotLook.OUTBID),
        IDLE(189546188, SlotLook.IDLE),
        DONE(189546200, SlotLook.DONE),
        COMPETITIVE(189546212, SlotLook.COMPETITIVE),
        OVERCUT(189546224, SlotLook.OVERCUT);

        /** The images are grey stone, about half as bright as they can be. */
        private static final double BRIGHTNESS = 1.9;
        /** The box behind the item: the state's colour half way to the stone's, light enough for a dark item to stand out. */
        private static final Color STONE = new Color(0x8C, 0x7C, 0x68);
        private static final double BOX_BRIGHTNESS = 2;
        private final int firstId;
        private final Color tint;
        /** The sprite of each child of the slot widget. */
        public final Map<Integer, Integer> childToSpriteId;

        Border(int firstId, SlotLook look) {
            this.firstId = firstId;
            this.tint = look.getColor();
            childToSpriteId = createChildIdxToSpriteIdMap(
                IntStream.range(firstId, firstId + 12).boxed().collect(Collectors.toList()));
        }

        /** One of the border's images, e.g. "border_offer_top.png". */
        public BufferedImage image(String filename) {
            BufferedImage image = ImageUtil.loadImageResource(FlippingPlugin.class, "/ge-sprites/yellow/" + filename);
            boolean box = filename.equals(ITEM_BOX);
            double gain = box ? BOX_BRIGHTNESS : BRIGHTNESS;
            Color c = box ? SlotLook.mix(tint, STONE, 0.4) : tint;
            BufferedImage out = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_ARGB);
            for (int y = 0; y < image.getHeight(); y++) {
                for (int x = 0; x < image.getWidth(); x++) {
                    int p = image.getRGB(x, y);
                    double v = (p >> 16 & 0xFF) / 255.0 * gain;
                    out.setRGB(x, y, p & 0xFF000000 | channel(c.getRed(), v) << 16 | channel(c.getGreen(), v) << 8
                        | channel(c.getBlue(), v));
                }
            }
            return out;
        }

        private static int channel(int c, double v) {
            return Math.min(255, (int) Math.round(c * v));
        }
    }

    private static final String ITEM_BOX = "selected_item_box.png";

    private static List<String> FILE_NAMES = Arrays.asList(
        "border_offer_bottom.png",
        "border_offer_corner_bottom_left.png",
        "border_offer_corner_bottom_right.png",
        "border_offer_corner_top_left.png",
        "border_offer_corner_top_right.png",
        "border_offer_horizontal.png",
        "border_offer_intersection_left.png",
        "border_offer_intersection_right.png",
        "border_offer_left.png",
        "border_offer_right.png",
        "border_offer_top.png",
        ITEM_BOX
    );

    /** Gives the client the borders' images: a widget shows one once its sprite id is set to the border's. */
    public static void setClientSpriteOverrides(Client client) {
        for (Border border : Border.values()) {
            for (int i = 0; i < FILE_NAMES.size(); i++) {
                client.getSpriteOverrides().put(border.firstId + i, ImageUtil.getImageSpritePixels(border.image(FILE_NAMES.get(i)), client));
            }
        }
    }

    /**
     * Removes the custom sprites from the client's sprite overrides. Called when the plugin is
     * disabled so no trace of the custom slot border sprites is left in the client.
     */
    public static void clearClientSpriteOverrides(Client client) {
        for (Border border : Border.values()) {
            border.childToSpriteId.values().forEach(id -> client.getSpriteOverrides().remove(id));
        }
    }

    private static Map<Integer, Integer> createChildIdxToSpriteIdMap(List<Integer> spriteIds) {
        Map<Integer, Integer> childIdToSpriteIdMap = new HashMap<>();
        for (int i = 0; i < spriteIds.size(); i++) {
            childIdToSpriteIdMap.put(DYNAMIC_CHILDREN_IDXS.get(i), spriteIds.get(i));
        }

        return childIdToSpriteIdMap;
    }

}

