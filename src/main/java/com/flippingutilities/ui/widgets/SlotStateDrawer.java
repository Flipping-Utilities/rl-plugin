package com.flippingutilities.ui.widgets;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.uiutilities.GraphDataLoader;
import com.flippingutilities.utilities.SlotInfo;
import com.flippingutilities.utilities.SlotPredictedState;
import com.flippingutilities.utilities.WikiItemMargins;
import com.flippingutilities.utilities.WikiRequest;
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

    private WikiRequest wikiRequest;
    private Widget[] slotWidgets;
    private List<Optional<SlotInfo>> slotInfos = new ArrayList<>();
    private final Map<Integer, Widget> slotIdxToQuickLookWidget = new HashMap<>();

    private Integer hoveredSlotIndex = null;
    private QuickLookTooltip currentTooltip = null;
    private Integer currentlyFetchedItemId = null;
    /**
     * 2.0 slot states (competitive, outbid, idle, done) from the live snapshot, by slot index and item id; null
     * when the snapshot doesn't know the offer, then the 1.x wiki comparison below is used.
     */
    public interface LiveStates {
        com.flippingutilities.v2.live.SlotView.State get(int slot, int itemId);
    }

    @lombok.Setter
    private volatile LiveStates liveStates;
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
        if (!plugin.shouldEnhanceSlots() || !plugin.getConfig().quickLookupEnabled()) {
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
     * Gatekeeper method to ensure all necessary conditions are met before drawing.
     */
    public void refreshSlotVisuals() {
        if (
                slotWidgets == null ||
                        plugin.getCurrentlyLoggedInAccount() == null ||
                        !plugin.shouldEnhanceSlots()
        ) {
            return;
        }
        this.slotInfos = createSlotRepresentation();
        plugin.getClientThread().invokeLater(() -> draw(slotInfos));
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
                ? spriteMapFor(slot)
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
     * The border colour of a slot: the 2.0 state when known (green competitive, red outbid, yellow idle, blue
     * done; the overlay adds a shape per state so colour is never the only cue), else the 1.x wiki comparison.
     */
    private Map<Integer, Integer> spriteMapFor(SlotInfo slot) {
        LiveStates states = liveStates;
        com.flippingutilities.v2.live.SlotView.State s = states == null ? null : states.get(slot.getIndex(), slot.getItemId());
        if (s != null) {
            switch (s) {
                case COMPETITIVE:
                    return GeSpriteLoader.CHILDREN_IDX_TO_GREEN_SPRITE_ID;
                case OUTBID:
                    return GeSpriteLoader.CHILDREN_IDX_TO_RED_SPRITE_ID;
                case IDLE:
                    return GeSpriteLoader.CHILDREN_IDX_TO_YELLOW_SPRITE_ID;
                case DONE:
                    return GeSpriteLoader.CHILDREN_IDX_TO_BLUE_SPRITE_ID;
                default:
                    break;
            }
        }
        return getSpriteMapForState(slot.getPredictedState());
    }

    /** True while the quick-look (magnifier) tooltip is showing. */
    public boolean isQuickLookHovered() {
        return hoveredSlotIndex != null;
    }

    /**
     * Gets the appropriate color-coded sprite map for the slot's predicted state.
     */
    private Map<Integer, Integer> getSpriteMapForState(
            SlotPredictedState state
    ) {
        switch (state) {
            case IN_RANGE:
                return GeSpriteLoader.CHILDREN_IDX_TO_BLUE_SPRITE_ID;
            case BETTER_THAN_WIKI:
                return GeSpriteLoader.CHILDREN_IDX_TO_GREEN_SPRITE_ID;
            case OUT_OF_RANGE:
            default:
                return GeSpriteLoader.CHILDREN_IDX_TO_RED_SPRITE_ID;
        }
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

    /**
     * Creates a list of SlotInfo objects, which represent the state of each GE slot.
     * This abstracts the raw client and wiki data into a unified model for drawing.
     */
    private List<Optional<SlotInfo>> createSlotRepresentation() {
        List<Optional<SlotInfo>> slots = new ArrayList<>();
        GrandExchangeOffer[] currentOffers = client.getGrandExchangeOffers();

        for (int i = 0; i < currentOffers.length; i++) {
            GrandExchangeOffer localSlot = currentOffers[i];
            if (localSlot.getState() == GrandExchangeOfferState.EMPTY) {
                slots.add(Optional.empty());
            } else {
                slots.add(clientGeOfferToSlotInfo(i, localSlot));
            }
        }
        return slots;
    }

    /**
     * Converts a GrandExchangeOffer into a SlotInfo object using wiki margin data.
     */
    private Optional<SlotInfo> clientGeOfferToSlotInfo(
            int index,
            GrandExchangeOffer offer
    ) {
        if (wikiRequest == null || wikiRequest.getData() == null) {
            return Optional.empty();
        }

        int itemId = offer.getItemId();
        WikiItemMargins margins = this.wikiRequest.getData().get(itemId);
        if (margins == null) {
            return Optional.empty();
        }

        long listedPrice = offer.getPrice();
        GrandExchangeOfferState offerState = offer.getState();
        boolean isBuy = offerState == GrandExchangeOfferState.BUYING || offerState == GrandExchangeOfferState.BOUGHT;
        boolean isCompleted = offerState == GrandExchangeOfferState.BOUGHT || offerState == GrandExchangeOfferState.SOLD;
        SlotPredictedState predictedState = SlotPredictedState.getPredictedState(
                isBuy,
                listedPrice,
                margins.getLow(),
                margins.getHigh()
        );

        return Optional.of(
                new SlotInfo(index, predictedState, itemId, listedPrice, isBuy, isCompleted)
        );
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
        currentTooltip.update(slotInfo, margins);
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
