package com.flippingutilities.ui.widgets;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.uiutilities.GraphDataLoader;
import com.flippingutilities.utilities.SlotInfo;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.utilities.WikiRequest;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.FontID;
import net.runelite.api.SpriteID;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.GrandExchangeOfferState;
import net.runelite.api.widgets.JavaScriptCallback;
import net.runelite.api.events.BeforeRender;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetPositionMode;
import net.runelite.api.widgets.WidgetSizeMode;
import net.runelite.api.widgets.WidgetTextAlignment;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.ui.overlay.tooltip.Tooltip;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * This class is responsible for enhancing slots in the GE interface by adding
 * color-coded borders and a "quick look" icon that displays a detailed tooltip on hover.
 * <p>
 * It is fed data (wiki margins, slot widgets) by the plugin. Upon receiving new data,
 * it builds a representation of what to draw and applies the visual enhancements.
 */
@Slf4j
public class SlotStateDrawer {

    private final FlippingPlugin plugin;
    private final Client client;
    private final TooltipManager tooltipManager;
    private final GraphDataLoader graphDataLoader;

    private volatile WikiRequest wikiRequest;
    private volatile Widget[] slotWidgets;
    private List<Optional<SlotInfo>> slotInfos = new ArrayList<>();
    private final Map<Integer, Widget> slotIdxToQuickLookWidget = new HashMap<>();

    private Integer hoveredSlotIndex = null;
    private QuickLookTooltip currentTooltip = null;
    private Integer currentlyFetchedItemId = null;
    /** The offers from the live snapshot, by slot index and item id; null when it doesn't know the offer yet. */
    public interface Offers {
        SlotRow get(int slot, int itemId);
    }

    @lombok.Setter
    private volatile Offers offers = (slot, itemId) -> null;
    private Timestep currentlyFetchedTimestep = null;

    public SlotStateDrawer(
            FlippingPlugin plugin,
            TooltipManager toolTipManager,
            Client client,
            TimeseriesFetcher timeseriesFetcher
    ) {
        this.plugin = plugin;
        this.client = client;
        this.tooltipManager = toolTipManager;
        this.graphDataLoader = new GraphDataLoader(timeseriesFetcher, plugin.getClientThread());
    }

    @Subscribe
    public void onBeforeRender(BeforeRender event) {
        if (hoveredSlotIndex == null) {
            return;
        }
        if (!plugin.getConfig().quickLookupEnabled()) {
            clearHover();
            return;
        }

        final Widget geWindow = client.getWidget(InterfaceID.GeOffers.UNIVERSE);
        if (geWindow == null || geWindow.isHidden()) {
            clearHover();
            return;
        }

        final Widget offerContainer = client.getWidget(
                InterfaceID.GeOffers.SETUP
        );
        if (offerContainer != null && !offerContainer.isHidden()) {
            clearHover();
            return;
        }

        buildAndShowTooltip();
    }

    /**
     * Receives updated wiki margins and triggers a refresh of the slot visuals.
     */
    public void onWikiRequest(WikiRequest wikiRequest) {
        this.wikiRequest = wikiRequest;
        refreshSlotVisuals();
    }

    /**
     * Receives the GE slot widgets from the client and triggers a refresh.
     */
    public void setSlotWidgets(Widget[] slotWidgets) {
        if (slotWidgets == null) {
            return;
        }
        this.slotWidgets = slotWidgets;
        refreshSlotVisuals();
    }

    /**
     * Reads the offers and draws, on the client thread. Any thread may ask (new prices come in on the network's, a
     * changed setting on the settings panel's).
     */
    public void refreshSlotVisuals() {
        if (
                slotWidgets == null ||
                        plugin.getCurrentlyLoggedInAccount() == null
        ) {
            return;
        }
        plugin.getClientThread().invokeLater(() -> {
            this.slotInfos = createSlotRepresentation();
            draw(slotInfos);
        });
    }

    /**
     * Draws the enhancements on all slots based on the generated SlotInfo.
     */
    private void draw(final List<Optional<SlotInfo>> slots) {
        for (int i = 0; i < slots.size(); i++) {
            final Optional<SlotInfo> slotOpt = slots.get(i);
            final Widget slotWidget = slotWidgets[i + 1];

            if (slotOpt.isPresent()) {
                drawOnSlot(slotOpt.get(), slotWidget);
            } else {
                resetSlot(i, slotWidget);
            }
        }
    }

    /**
     * Resets all visual enhancements on all slots. Safe to call when the ge interface has
     * been closed and the slot widgets are stale; failing slots are skipped.
     */
    public void resetAllSlots() {
        if (slotWidgets == null) {
            return;
        }
        for (int i = 0; i < 8; i++) {
            if (i + 1 >= slotWidgets.length) {
                break;
            }
            try {
                resetSlot(i, slotWidgets[i + 1]);
            } catch (Exception e) {
                log.debug("could not reset enhancements on slot {}", i, e);
            }
        }
        clearHover();
    }

    /**
     * Reverts a single slot to its default appearance, hiding any enhancements.
     */
    private void resetSlot(int slotIdx, final Widget slotWidget) {
        // Revert borders to default color
        Map<Integer, Integer> spriteIdMap = GeSpriteLoader.CHILDREN_IDX_TO_DEFAULT_SPRITE_ID;
        GeSpriteLoader.DYNAMIC_CHILDREN_IDXS.forEach(idx -> {
            Widget child = slotWidget.getChild(idx);
            int spriteId = spriteIdMap.get(idx);
            if (child != null) {
                child.setSpriteId(spriteId);
            }
        });

        // Hide and remove the quick look widget
        Widget quickLookWidget = slotIdxToQuickLookWidget.remove(slotIdx);
        if (quickLookWidget != null) {
            quickLookWidget.setHidden(true);
        }
    }

    /**
     * Applies visual enhancements (colored border, quick look icon) to a slot.
     */
    private void drawOnSlot(final SlotInfo slot, final Widget slotWidget) {
        if (slotWidget.isHidden()) {
            return;
        }

        final Map<Integer, Integer> spriteMap = plugin.getConfig().slotBordersEnabled()
                ? bordersOf(offers.get(slot.getIndex(), slot.getItemId()))
                : GeSpriteLoader.CHILDREN_IDX_TO_DEFAULT_SPRITE_ID;

        GeSpriteLoader.DYNAMIC_CHILDREN_IDXS.forEach(idx -> {
            Widget child = slotWidget.getChild(idx);
            if (child != null) {
                child.setSpriteId(spriteMap.get(idx));
            }
        });

        addQuickLookWidget(slotWidget, slot);
    }

    /**
     * The border of a slot, in the colour of the offer's state; the game's own while there is no wiki price to judge it by.
     * The overlay adds a shape per state, so colour is never the only cue.
     */
    static Map<Integer, Integer> bordersOf(SlotRow offer) {
        GeSpriteLoader.Border border = border(offer == null ? SlotState.UNKNOWN : offer.getState());
        return border == null ? GeSpriteLoader.CHILDREN_IDX_TO_DEFAULT_SPRITE_ID : border.childToSpriteId;
    }

    /** Null for the game's own border. */
    public static GeSpriteLoader.Border border(SlotState state) {
        switch (state) {
            case OUTBID:
                return GeSpriteLoader.Border.OUTBID;
            case COMPETITIVE:
                return GeSpriteLoader.Border.COMPETITIVE;
            case OVERCUT:
                return GeSpriteLoader.Border.OVERCUT;
            case IDLE:
                return GeSpriteLoader.Border.IDLE;
            case DONE:
                return GeSpriteLoader.Border.DONE;
            default:
                return null;
        }
    }

    /** True while the quick-look (magnifier) tooltip is showing. */
    public boolean isQuickLookHovered() {
        return hoveredSlotIndex != null;
    }

    /**
     * Adds or reveals the quick look (magnifying glass) icon on a slot.
     */
    private void addQuickLookWidget(Widget slotWidget, SlotInfo slot) {
        Widget existingWidget = slotIdxToQuickLookWidget.get(slot.getIndex());

        // Hide widget if quick lookup is disabled
        if (!plugin.getConfig().quickLookupEnabled()) {
            if (existingWidget != null) {
                existingWidget.setHidden(true);
            }
            return;
        }

        if (existingWidget == null || !isWidgetStillAttached(existingWidget)) {
            Widget newWidget = createQuickLookWidget(slotWidget, slot);
            slotIdxToQuickLookWidget.put(slot.getIndex(), newWidget);
        } else {
            existingWidget.setHidden(false);
        }
    }

    /**
     * Creates the quick look widget with its properties and mouse listeners.
     */
    private Widget createQuickLookWidget(Widget slotWidget, final SlotInfo slot) {
        Widget quickLookWidget = slotWidget.createChild(-1, WidgetType.GRAPHIC);
        quickLookWidget.setFontId(FontID.PLAIN_11);
        quickLookWidget.setOriginalX(90);
        quickLookWidget.setOriginalY(52);
        quickLookWidget.setSpriteId(SpriteID.BANK_SEARCH);
        quickLookWidget.setWidthMode(WidgetSizeMode.ABSOLUTE);
        quickLookWidget.setOriginalHeight(22);
        quickLookWidget.setOriginalWidth(22);
        quickLookWidget.setXPositionMode(WidgetPositionMode.ABSOLUTE_LEFT);
        quickLookWidget.setYPositionMode(WidgetPositionMode.ABSOLUTE_TOP);
        quickLookWidget.setXTextAlignment(WidgetTextAlignment.LEFT);
        quickLookWidget.setTextShadowed(true);
        quickLookWidget.setHasListener(true);

        // Widgets can be reused for a different offer. Resolve their current item
        // from slotInfos when rendering instead of capturing the creation-time offer.
        quickLookWidget.setOnMouseOverListener((JavaScriptCallback) ev -> {
            if (!Objects.equals(hoveredSlotIndex, slot.getIndex())) {
                clearHover();
                hoveredSlotIndex = slot.getIndex();
            }
        });
        quickLookWidget.setOnMouseLeaveListener((JavaScriptCallback) ev -> {
            if (Objects.equals(hoveredSlotIndex, slot.getIndex())) {
                clearHover();
            }
        });
        quickLookWidget.setOnClickListener((JavaScriptCallback) ev -> {
            if (Objects.equals(hoveredSlotIndex, slot.getIndex())
                    && currentTooltip != null && currentTooltip.canRetryGraph()) {
                // Show loading at once; the next frame sees no fetched item and requests again.
                currentlyFetchedItemId = null;
                currentTooltip.beginGraphLoad();
            } else {
                clearHover();
            }
        });

        quickLookWidget.revalidate();
        return quickLookWidget;
    }

    /**
     * Checks if a widget is still valid and attached to its parent. This is crucial
     * for deciding whether to reuse an old widget or create a new one, especially
     * after client operations that might recreate widgets (like closing/opening the GE).
     */
    private boolean isWidgetStillAttached(Widget widget) {
        Widget parent = widget.getParent();
        if (parent == null) {
            return false;
        }
        Widget[] siblings = parent.getDynamicChildren();
        return (
                siblings != null &&
                        widget.getIndex() < siblings.length &&
                        siblings[widget.getIndex()] == widget
        );
    }

    /** The offer in each GE slot, as the drawing needs it. */
    private List<Optional<SlotInfo>> createSlotRepresentation() {
        List<Optional<SlotInfo>> slots = new ArrayList<>();
        GrandExchangeOffer[] now = client.getGrandExchangeOffers();
        for (int i = 0; i < now.length; i++) {
            GrandExchangeOfferState state = now[i].getState();
            slots.add(state == GrandExchangeOfferState.EMPTY ? Optional.empty()
                : Optional.of(new SlotInfo(i, now[i].getItemId(), now[i].getPrice())));
        }
        return slots;
    }

    private void clearHover() {
        hoveredSlotIndex = null;
        currentTooltip = null;
        currentlyFetchedItemId = null;
        currentlyFetchedTimestep = null;
        graphDataLoader.clear();
    }

    private void buildAndShowTooltip() {
        if (hoveredSlotIndex < 0 || hoveredSlotIndex >= slotInfos.size()
                || wikiRequest == null || wikiRequest.getData() == null) {
            clearHover();
            return;
        }

        Optional<SlotInfo> slotInfoOpt = slotInfos.get(hoveredSlotIndex);
        if (!slotInfoOpt.isPresent()) {
            clearHover();
            return;
        }

        SlotInfo slotInfo = slotInfoOpt.get();
        WikiItemMargins margins = wikiRequest.getData().get(slotInfo.getItemId());
        Timestep timestep = plugin.getConfig().priceGraphTimestep();

        if (currentTooltip == null || !Objects.equals(currentlyFetchedItemId, slotInfo.getItemId())
                || currentlyFetchedTimestep != timestep) {
            final QuickLookTooltip tooltip = new QuickLookTooltip();
            currentTooltip = tooltip;
            currentlyFetchedItemId = slotInfo.getItemId();
            currentlyFetchedTimestep = timestep;
            final int slotIndex = hoveredSlotIndex;
            final int itemId = slotInfo.getItemId();
            // Offers can change before another render has requested the new graph, so
            // both outcomes re-check that the tooltip still shows this slot's item.
            graphDataLoader.load(itemId, timestep,
                response -> stillShowing(tooltip, slotIndex, itemId, timestep)
                    .ifPresent(current -> tooltip.setGraphData(response, timestep, current.getOfferPrice())),
                failure -> stillShowing(tooltip, slotIndex, itemId, timestep)
                    .ifPresent(current -> tooltip.showGraphFailure()));
        }
        currentTooltip.setFitToData(plugin.getConfig().priceGraphFitToData());
        currentTooltip.update(offers.get(slotInfo.getIndex(), slotInfo.getItemId()), margins, System.currentTimeMillis());
        tooltipManager.add(new Tooltip(currentTooltip));
    }

    /** The slot's current offer when the tooltip is still showing that item and interval. */
    private Optional<SlotInfo> stillShowing(QuickLookTooltip tooltip, int slotIndex, int itemId, Timestep timestep) {
        if (currentTooltip != tooltip || !Objects.equals(hoveredSlotIndex, slotIndex)
                || slotIndex >= slotInfos.size() || plugin.getConfig().priceGraphTimestep() != timestep) {
            return Optional.empty();
        }
        return slotInfos.get(slotIndex).filter(current -> current.getItemId() == itemId);
    }

}
