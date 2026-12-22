package com.flippingutilities.ui.widgets;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.jobs.TimeseriesFetcher;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.ui.uiutilities.GraphLoadState;
import com.flippingutilities.ui.uiutilities.GraphStatusRenderer;
import com.flippingutilities.ui.uiutilities.GraphDataLoader;
import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.ui.uiutilities.TimeFormatters;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.ingame.GeClient;

import lombok.extern.slf4j.Slf4j;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import net.runelite.api.Client;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.ScriptID;
import net.runelite.api.events.GameTick;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.events.WidgetClosed;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.ClientShutdown;
import net.runelite.client.events.ConfigChanged;
import net.runelite.client.input.MouseListener;
import net.runelite.client.input.MouseManager;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayManager;
import net.runelite.client.ui.overlay.OverlayPosition;

import javax.inject.Inject;
import javax.inject.Singleton;

import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Shape;
import java.awt.event.MouseEvent;
import java.util.Arrays;

/**
 * Overlay that renders a price history graph over the chatbox area.
 * Will eat the clicks so it can handle the time buttons and set a price on new offers.
 */
@Slf4j
@Singleton
public class OfferGraphChartOverlay extends Overlay implements MouseListener {
    private static final int BUTTON_ROW_HEIGHT = 20;
    private static final int BUTTON_WIDTH = 28;
    private static final int BUTTON_GAP = 4;
    private static final int PADDING = 5;
    private static final int FIT_BUTTON_GAP = 10;
    private static final String FIT_BUTTON_LABEL = "Fit";
    private static final String OFFER_CREATION_TITLE = "Grand Exchange: Set up offer";
    private static final String OFFER_STATUS_TITLE = "Grand Exchange: Offer status";
    private static final String ITEM_SEARCH_PROMPT = "What would you like to buy?";

    private final Client client;
    private final ClientThread clientThread;
    private final GraphDataLoader graphDataLoader;
    private final FlippingConfig config;
    private final FlippingPlugin plugin;

    private final EventBus eventBus;
    private final OverlayManager overlayManager;
    private final MouseManager mouseManager;
    // written by render (client thread), read by the mouse listener (AWT thread)
    private volatile Rectangle graphBounds = new Rectangle();
    private volatile Rectangle chartBounds = new Rectangle();
    private final int[] intervalButtonStartPosition = new int[4];
    private volatile int fitButtonStartPosition = -1;
    /** A price clicked on the chart, typed into the price prompt when the user opens it; -1 for none. */
    private volatile long priceToSet = -1;
    private int currentItemId = -1;
    /**
     * Whether the chart shows, read from the GE widgets on the client thread when they change (GE scripts, varbits,
     * the prompt mode) and each tick. Render and the mouse listener (AWT thread) only read this.
     */
    private volatile Visibility visibility = Visibility.HIDDEN;

    /** What the chart's visibility depends on, read together. */
    static final class Visibility {
        static final Visibility HIDDEN = new Visibility(false, false, false);

        final boolean render;
        /** The GE shows "Set up offer" (a chart click can queue a price). */
        final boolean offerCreation;
        /** A numeric chatbox prompt is open. */
        final boolean inputModeOpen;

        Visibility(boolean render, boolean offerCreation, boolean inputModeOpen) {
            this.render = render;
            this.offerCreation = offerCreation;
            this.inputModeOpen = inputModeOpen;
        }

        static Visibility of(int itemId, boolean inputModeOpen, boolean selectingItem, boolean offerCreation, boolean offerStatus) {
            boolean render = itemId > 0 && !inputModeOpen && !selectingItem && (offerCreation || offerStatus);
            return render || offerCreation || inputModeOpen ? new Visibility(render, offerCreation, inputModeOpen) : HIDDEN;
        }
    }
    /**
     * 2.0 chart lines (average cost, break-even) and your fills for an item, from the live snapshot; set by the
     * live loop, null when the "Chart lines" setting is off.
     */
    @lombok.Setter
    private volatile java.util.function.IntFunction<com.flippingutilities.v2.ingame.ChartLines> liveLines;
    private long currentOfferPrice = 0;
    private GraphDuration selectedDuration;

    private String instabuyText = "Sell price: -";
    private String instasellText = "Buy price: -";

    private GraphLoadState graphLoadState = GraphLoadState.LOADING;
    private final GraphStatusRenderer graphStatusRenderer = new GraphStatusRenderer();
    private TimeSeriesChart chart;

    /**
     * Duration options for the graph.
     */
    public enum GraphDuration {
        ONE_DAY("1d", Timestep.FIVE_MINUTES, 24 * 60 * 60),
        ONE_WEEK("1w", Timestep.ONE_HOUR, 7 * 24 * 60 * 60),
        ONE_MONTH("1m", Timestep.SIX_HOURS, 30 * 24 * 60 * 60),
        ONE_YEAR("1y", Timestep.TWENTY_FOUR_HOURS, 365 * 24 * 60 * 60);

        private final String label;
        private final Timestep timestep;
        private final long maxTimeRangeSeconds;

        GraphDuration(String label, Timestep timestep, long maxTimeRangeSeconds) {
            this.label = label;
            this.timestep = timestep;
            this.maxTimeRangeSeconds = maxTimeRangeSeconds;
        }

        public Timestep getTimestep() {
            return this.timestep;
        }

        public String getLabel() {
            return this.label;
        }

        public long getMaxTimeRangeSeconds() {
            return this.maxTimeRangeSeconds;
        }

        /**
         * Converts a Timestep to the corresponding GraphDuration.
         * (Wiki API format granular format to total chart length)
         */
        public static GraphDuration fromTimestep(Timestep timestep) {
            if (timestep == null) {
                return ONE_DAY;
            }
            switch (timestep) {
                case ONE_HOUR:
                    return ONE_WEEK;
                case SIX_HOURS:
                    return ONE_MONTH;
                case TWENTY_FOUR_HOURS:
                    return ONE_YEAR;
                case FIVE_MINUTES:
                default:
                    return ONE_DAY;
            }
        }
    }

    @Inject
    public OfferGraphChartOverlay(Client client, ClientThread clientThread, 
                                   TimeseriesFetcher timeseriesFetcher, EventBus eventBus,
                                   FlippingConfig config, FlippingPlugin plugin,
                                   OverlayManager overlayManager, MouseManager mouseManager) {
        this.client = client;
        this.clientThread = clientThread;
        this.graphDataLoader = new GraphDataLoader(timeseriesFetcher, clientThread);
        this.eventBus = eventBus;
        this.overlayManager = overlayManager;
        this.mouseManager = mouseManager;
        this.config = config;
        this.plugin = plugin;
        this.selectedDuration = GraphDuration.fromTimestep(config.priceGraphTimestep());
        setPosition(OverlayPosition.DYNAMIC);
        setLayer(OverlayLayer.ABOVE_WIDGETS);
        setPriority(PRIORITY_LOW);
        initChart();
    }
    private void initChart() {
        ChartConfig chartConfig = ChartConfig.builder()
                .labelFont(FontManager.getRunescapeSmallFont())
                .build();
        this.chart = new TimeSeriesChart(chartConfig);
        this.chart.setFitToData(config.priceGraphFitToData());
    }

    /**
     * Registers the overlay with the event bus, overlay manager, and mouse manager so it starts
     * rendering and reacting to game state. Called from the plugin's startUp. The overlay is a
     * singleton that outlives plugin enable/disable cycles, so it must not register itself at
     * injection time; otherwise it would keep rendering after the plugin is disabled.
     */
    public void activate() {
        // The setting may have changed while the overlay was unregistered from the event bus.
        if (chart != null) {
            chart.setFitToData(config.priceGraphFitToData());
        }
        eventBus.register(this);
        overlayManager.add(this);
        mouseManager.registerMouseListener(this);
    }

    /**
     * Unregisters the overlay so it stops rendering and reacting to game state. Called from the
     * plugin's shutDown, which runs when the plugin is disabled, so no part of the chart
     * outlives the plugin being enabled.
     */
    public void deactivate() {
        hide();
        eventBus.unregister(this);
        overlayManager.remove(this);
        mouseManager.unregisterMouseListener(this);
    }

    @Subscribe
    public void onClientShutdown(ClientShutdown event) {
        eventBus.unregister(this);
        if (overlayManager != null) {
            overlayManager.remove(this);
        }
        if (mouseManager != null) {
            mouseManager.unregisterMouseListener(this);
        }
    }

    @Subscribe
    public void onConfigChanged(ConfigChanged event) {
        if (chart != null && FlippingPlugin.CONFIG_GROUP.equals(event.getGroup())
                && "priceGraphFitToData".equals(event.getKey())) {
            chart.setFitToData(config.priceGraphFitToData());
        }
    }

    @Subscribe
    public void onVarbitChanged(VarbitChanged event) {
        // Handle GE slot selection changes
        if (event.getVarbitId() == VarbitID.GE_SELECTEDSLOT) {
            handleSlotSelectionChange();
            updateVisibility();
            return;
        }

        // Handle offer price changes
        if (event.getVarpId() == VarPlayerID.GE_NEWOFFER_PRICE) {
            handleOfferPriceChange();
            return;
        }

        // Handle item search changes
        if (event.getVarpId() == VarPlayerID.TRADINGPOST_SEARCH) {
            int varpValue = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
            if (varpValue != -1 && varpValue != 0) {
                // Item selected in search
                showGraphForItem(varpValue);
            } else {
                hide();
            }
            updateVisibility();
        }
    }

    @Subscribe
    public void onGameTick(GameTick event) {
        updateVisibility();
    }

    @Subscribe
    public void onWidgetLoaded(WidgetLoaded event) {
        if (event.getGroupId() == InterfaceID.GE_OFFERS) {
            updateVisibility();
        }
    }

    @Subscribe
    public void onWidgetClosed(WidgetClosed event) {
        if (event.getGroupId() == InterfaceID.GE_OFFERS) {
            updateVisibility();
        }
    }

    /** Reads whether the chart shows from the GE widgets (client thread). */
    private void updateVisibility() {
        boolean creation = false;
        boolean status = false;
        Widget geBox = client.getWidget(InterfaceID.GeOffers.FRAME);
        Widget[] children = geBox == null ? null : geBox.getDynamicChildren();
        if (children != null) {
            for (Widget w : children) {
                String text = w == null ? null : w.getText();
                if (text != null) {
                    creation |= text.contains(OFFER_CREATION_TITLE);
                    status |= text.contains(OFFER_STATUS_TITLE);
                }
            }
        }
        Widget chatBox = client.getWidget(InterfaceID.Chatbox.MES_TEXT2);
        String chatText = chatBox == null ? null : chatBox.getText();
        boolean selectingItem = chatText != null && chatText.contains(ITEM_SEARCH_PROMPT);
        boolean inputModeOpen = OfferEditor.isNumericInputMode(client.getVarcIntValue(VarClientID.MESLAYERMODE));
        visibility = Visibility.of(currentItemId, inputModeOpen, selectingItem, creation, status);
    }

    private void handleOfferPriceChange() {
        if (currentItemId <= 0) {
            return;
        }
        long newPrice = client.getVarpLongValue(VarPlayerID.GE_NEWOFFER_PRICE);
        if (newPrice > 0 && newPrice != currentOfferPrice) {
            currentOfferPrice = newPrice;
            if (chart != null) {
                chart.setOfferPrice(newPrice);
            }
        }
    }

    private void handleSlotSelectionChange() {
        int slot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        
        if (slot == -1) {
            hide();
            return;
        }
        
        // Get item from selected slot
        GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
        if (slot >= 0 && slot < offers.length) {
            GrandExchangeOffer offer = offers[slot];
            if (offer != null && offer.getItemId() > 0) {
                showGraphForItem(offer.getItemId());
            } else {
                hide();
            }
        }
    }

    private void showGraphForItem(int itemId) {
        if (!config.offerPageChartEnabled()) {
            return;
        }
        
        long offerPrice = getOfferPriceFromClient(itemId);
        show(itemId, offerPrice);
    }

    private long getOfferPriceFromClient(int itemId) {
        long offerPrice = 0;
        
        // Get the price from the existing offer
        int selectedSlot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        if (selectedSlot >= 0 && selectedSlot < client.getGrandExchangeOffers().length) {
            GrandExchangeOffer offer = client.getGrandExchangeOffers()[selectedSlot];
            if (offer != null && offer.getItemId() == itemId) {
                offerPrice = offer.getPrice();
            }
        }
        
        // For new offers, get the long setup price.
        if (offerPrice == 0) {
            offerPrice = client.getVarpLongValue(VarPlayerID.GE_NEWOFFER_PRICE);
        }
        
        return offerPrice;
    }

    /*
     * Enable the chart for the specified item & offer price
     */
    private void show(int itemId, long offerPrice) {
        // The same item can be re-selected while its graph is shown, e.g. when a GE varp is
        // re-sent. Keep the loaded graph and any pending chart price (it may be about to be
        // entered into the price prompt) and only refetch when the item changes or has no data.
        boolean sameItemLoaded = itemId == currentItemId && chart != null && chart.hasData();
        this.currentItemId = itemId;
        this.currentOfferPrice = offerPrice;
        if (chart != null) {
            chart.setOfferPrice(offerPrice);
        }
        if (!sameItemLoaded) {
            fetchGraphData();
        }
    }

    /**
     * Hide the chart
     */
    public void hide() {
        clientThread.invoke(() -> {
            graphDataLoader.clear();
            this.currentItemId = -1;
            clearGraphData();
            updateVisibility();
        });
    }

    public void setSelectedDuration(GraphDuration duration) {
        clientThread.invoke(() -> {
            if (duration == null || duration == selectedDuration) {
                return;
            }
            selectedDuration = duration;
            fetchGraphData();
        });
    }

    private void clearGraphData() {
        graphLoadState = GraphLoadState.LOADING;
        priceToSet = -1;
        clearPriceInfo();
        if (chart != null) {
            chart.setDataSeries(null, selectedDuration.getTimestep(), currentOfferPrice);
            chart.setHoveredPoint(null);
            chart.setHoveredPriceY(null);
        }
    }

    private void fetchGraphData() {
        if (currentItemId <= 0 || chart == null) {
            return;
        }
        clearGraphData();
        final int itemId = currentItemId;
        final GraphDuration duration = selectedDuration;
        graphDataLoader.load(itemId, duration.getTimestep(), response -> {
            chart.setDataSeries(response, duration.getTimestep(),
                currentOfferPrice, duration.getMaxTimeRangeSeconds());
            graphLoadState = chart.hasData() ? GraphLoadState.READY : GraphLoadState.EMPTY;
        }, failure -> graphLoadState = GraphLoadState.FAILED);
    }

    @Override
    public Dimension render(Graphics2D graphics) {
        Visibility shown = visibility;
        if (!shown.render) {
            //keep the pending price while a numeric prompt is open; it is about to be entered
            //into that prompt and the GE frame state during the prompt is unreliable.
            if (!shown.inputModeOpen && !shown.offerCreation) {
                priceToSet = -1;
            }
            return null;
        }

        Widget chatbox = client.getWidget(InterfaceID.Chatbox.UNIVERSE);
        if (chatbox == null) {
            return null;
        }

        Rectangle chatboxBounds = chatbox.getBounds();
        if (chatboxBounds == null || chatboxBounds.isEmpty()) {
            return null;
        }

        if (chart == null) {
            return null;
        }

        int graphX = chatboxBounds.x + PADDING;
        int graphY = chatboxBounds.y + PADDING;
        int graphWidth = chatboxBounds.width - PADDING * 2;

        int availableHeight = chatboxBounds.height - PADDING * 2;
        int chartHeight = Math.min(availableHeight - BUTTON_ROW_HEIGHT, 180);
        if (chartHeight < 80) {
            chartHeight = 80; // Minimum height
        }

        int totalHeight = BUTTON_ROW_HEIGHT + chartHeight + PADDING * 2;

        // Store bounds for click detection
        graphBounds = new Rectangle(graphX, graphY, graphWidth, totalHeight);

        // Draw semi-transparent background
        graphics.setColor(CustomColors.CHART_PANEL_BG);
        graphics.fillRect(graphX, graphY, graphWidth, totalHeight);

        // Draw border
        graphics.setColor(CustomColors.CHART_PANEL_BORDER);
        graphics.drawRect(graphX, graphY, graphWidth, totalHeight);

        drawDurationButtons(graphics, graphX, graphY);

        if (graphLoadState == GraphLoadState.READY && !chart.hasData()) {
            graphLoadState = GraphLoadState.EMPTY;
            priceToSet = -1;
            clearPriceInfo();
        }
        drawPriceInfo(graphics, graphX, graphY, graphWidth);

        int chartY = graphY + BUTTON_ROW_HEIGHT + 2;
        int chartWidth = graphWidth - PADDING * 2;
        chartBounds = new Rectangle(graphX + PADDING, chartY, chartWidth, chartHeight);

        Shape originalClip = graphics.getClip();
        graphics.setClip(chartBounds);
        if (graphLoadState == GraphLoadState.READY) {
            chart.setPreferredLocation(new Point(chartBounds.x, chartBounds.y));
            chart.setPreferredSize(new Dimension(chartBounds.width, chartBounds.height));

            // Update hover state and price info using the same chart bounds
            java.util.function.IntFunction<com.flippingutilities.v2.ingame.ChartLines> lineSource = liveLines;
            com.flippingutilities.v2.ingame.ChartLines lines = lineSource == null ? null : lineSource.apply(currentItemId);
            chart.setReferenceLines(lines == null ? null : lines.getLines());
            chart.setFillDots(lines == null ? null : lines.getDots());

            updateHoverStateAndPriceInfo(chart, chartBounds);

            chart.render(graphics);
        } else {
            graphStatusRenderer.render(graphics, chartBounds, graphLoadState, true);
        }

        graphics.setClip(originalClip);

        if (priceToSet != -1 && shown.offerCreation) {
            drawChangePriceHighlight(graphics);
        }

        return new Dimension(graphWidth, totalHeight);
    }

    private void drawChangePriceHighlight(Graphics2D graphics) {
        Widget geContainer = client.getWidget(InterfaceID.GeOffers.SETUP);
        if (geContainer == null) {
            return;
        }
        Widget[] children = geContainer.getDynamicChildren();
        if (children == null) {
            return;
        }

        Widget enterPriceButton = null;
        for (Widget btn : children) {
            String[] actions = btn == null ? null : btn.getActions();
            if (actions != null && Arrays.asList(actions).contains("Enter price")) {
                enterPriceButton = btn;
                break;
            }
        }

        if (enterPriceButton == null) {
            return;
        }

        Rectangle bounds = enterPriceButton.getBounds();
        if (bounds == null || bounds.isEmpty()) {
            return;
        }

        graphics.setColor(CustomColors.BUTTON_HIGHLIGHT);
        graphics.fillRect(bounds.x, bounds.y, bounds.width, bounds.height);
        graphics.setColor(CustomColors.BUTTON_BORDER_HIGHLIGHT);
        graphics.drawRect(bounds.x, bounds.y, bounds.width, bounds.height);
    }

    private void drawDurationButtons(Graphics2D graphics, int graphX, int graphY) {
        graphics.setFont(FontManager.getRunescapeSmallFont());
        GraphDuration[] durations = GraphDuration.values();

        int buttonX = graphX + PADDING;

        for (int i = 0; i < durations.length; i++) {
            GraphDuration duration = durations[i];
            boolean selected = duration == this.selectedDuration;

            intervalButtonStartPosition[i] = buttonX;

            // Button background
            graphics.setColor(
                    selected ? CustomColors.CHART_BUTTON_SELECTED_BG : CustomColors.CHART_BUTTON_UNSELECTED_BG);
            graphics.fillRect(buttonX, graphY + 2, BUTTON_WIDTH, BUTTON_ROW_HEIGHT - 4);

            // Button border
            graphics.setColor(
                    selected ? CustomColors.CHART_BUTTON_SELECTED_BORDER : CustomColors.CHART_BUTTON_UNSELECTED_BORDER);
            graphics.drawRect(buttonX, graphY + 2, BUTTON_WIDTH, BUTTON_ROW_HEIGHT - 4);

            // Button text
            graphics.setColor(
                    selected ? CustomColors.CHART_BUTTON_SELECTED_TEXT : CustomColors.CHART_BUTTON_UNSELECTED_TEXT);
            FontMetrics fm = graphics.getFontMetrics();
            int textWidth = fm.stringWidth(duration.getLabel());
            graphics.drawString(duration.getLabel(), buttonX + (BUTTON_WIDTH - textWidth) / 2,
                    graphY + BUTTON_ROW_HEIGHT / 2 + 6);

            buttonX += BUTTON_WIDTH + BUTTON_GAP;
        }

        fitButtonStartPosition = buttonX - BUTTON_GAP + FIT_BUTTON_GAP;
        drawButton(graphics, fitButtonStartPosition, graphY, FIT_BUTTON_LABEL, chart != null && chart.isFitToData());
    }

    private void drawButton(Graphics2D graphics, int buttonX, int graphY, String label, boolean selected) {
        graphics.setColor(
                selected ? CustomColors.CHART_BUTTON_SELECTED_BG : CustomColors.CHART_BUTTON_UNSELECTED_BG);
        graphics.fillRect(buttonX, graphY + 2, BUTTON_WIDTH, BUTTON_ROW_HEIGHT - 4);

        graphics.setColor(
                selected ? CustomColors.CHART_BUTTON_SELECTED_BORDER : CustomColors.CHART_BUTTON_UNSELECTED_BORDER);
        graphics.drawRect(buttonX, graphY + 2, BUTTON_WIDTH, BUTTON_ROW_HEIGHT - 4);

        graphics.setColor(
                selected ? CustomColors.CHART_BUTTON_SELECTED_TEXT : CustomColors.CHART_BUTTON_UNSELECTED_TEXT);
        FontMetrics fm = graphics.getFontMetrics();
        int textWidth = fm.stringWidth(label);
        graphics.drawString(label, buttonX + (BUTTON_WIDTH - textWidth) / 2,
                graphY + BUTTON_ROW_HEIGHT / 2 + 6);
    }

    /**
     * Draws the currently hovered or latest price information
     */
    private void drawPriceInfo(Graphics2D graphics, int graphX, int graphY, int graphWidth) {
        graphics.setFont(FontManager.getRunescapeSmallFont());
        FontMetrics fm = graphics.getFontMetrics();

        int textHeight = fm.getHeight();
        int y = graphY + textHeight;

        // Calculate width needed for price info
        int buyWidth = fm.stringWidth(instabuyText);
        int sellWidth = fm.stringWidth(instasellText);
        int maxWidth = Math.max(buyWidth, sellWidth);

        int rightX = graphX + graphWidth - maxWidth - PADDING - 10;

        // each line starts with a swatch of its series, so the two readouts double as the chart's legend
        legendEntry(graphics, instabuyText, CustomColors.CHART_INSTABUY, CustomColors.CHART_INSTABUY_TEXT, rightX, y);
        y += textHeight;
        legendEntry(graphics, instasellText, CustomColors.CHART_INSTASELL, CustomColors.CHART_INSTASELL_TEXT, rightX, y);
    }

    /** A legend entry: a short line in the series colour, then the text, at baseline {@code y}. */
    public static void legendEntry(Graphics2D graphics, String text, java.awt.Color line, java.awt.Color textColor, int x, int y) {
        FontMetrics fm = graphics.getFontMetrics();
        int mid = y - fm.getAscent() / 2 + 1;
        graphics.setColor(line);
        graphics.fillRect(x - LEGEND_SWATCH - 4, mid - 1, LEGEND_SWATCH, 2);
        graphics.setColor(textColor);
        graphics.drawString(text, x, y);
    }

    static final int LEGEND_SWATCH = 10;

    @Override
    public MouseEvent mouseClicked(MouseEvent e) {
        return e;
    }

    @Override
    public MouseEvent mousePressed(MouseEvent e) {
        return handleMouseEvent(e, true);
    }

    @Override
    public MouseEvent mouseReleased(MouseEvent e) {
        return e;
    }

    @Override
    public MouseEvent mouseEntered(MouseEvent e) {
        return e;
    }

    @Override
    public MouseEvent mouseExited(MouseEvent e) {
        return e;
    }

    @Override
    public MouseEvent mouseDragged(MouseEvent e) {
        return e;
    }

    @Override
    public MouseEvent mouseMoved(MouseEvent e) {
        return handleMouseEvent(e, false);
    }

    private MouseEvent handleMouseEvent(MouseEvent e, boolean checkButtonClick) {
        // AWT thread: only the state render and the client-thread events published, never the client itself
        Visibility shown = visibility;
        if (!shown.render) {
            return e;
        }
        Point p = e.getPoint();
        Rectangle graphBounds = this.graphBounds;
        Rectangle chartBounds = this.chartBounds;
        if (graphBounds == null || graphBounds.isEmpty() || !graphBounds.contains(p)) {
            return e;
        }

        if (checkButtonClick) {
            int buttonY = graphBounds.y + 2;

            // Check if click is on duration buttons
            if (p.y >= buttonY && p.y <= buttonY + BUTTON_ROW_HEIGHT - 4) {
                GraphDuration[] durations = GraphDuration.values();
                for (int i = 0; i < durations.length; i++) {
                    if (p.x >= intervalButtonStartPosition[i] && p.x <= intervalButtonStartPosition[i] + BUTTON_WIDTH) {
                        setSelectedDuration(durations[i]);
                        e.consume();
                        return e;
                    }
                }
                if (chart != null && fitButtonStartPosition >= 0
                        && p.x >= fitButtonStartPosition && p.x <= fitButtonStartPosition + BUTTON_WIDTH) {
                    chart.setFitToData(!chart.isFitToData());
                    e.consume();
                    return e;
                }
            }
            else if (graphLoadState == GraphLoadState.FAILED
                    && GraphStatusRenderer.retryBounds(chartBounds).contains(p)) {
                e.consume();
                clientThread.invoke(this::fetchGraphData);
            }
            // Check if click is in chart area - set price
            else if (chartBounds != null && chartBounds.contains(p) && chart != null
                    && graphLoadState == GraphLoadState.READY && chart.hasData() && shown.offerCreation) {
                e.consume();
                // a click on (or within 4px of) a line uses that line's exact price; this only queues the price, it is
                // typed into the price prompt when the user opens it (see GeClient for the automation boundary)
                Long snapped = chart.snapToLine(p.y, chartBounds, 4);
                long price = snapped != null ? snapped : Math.max(chart.calculatePriceFromY(p.y, chartBounds), 0);
                this.priceToSet = price;
            }
        }
        return e;
    }

    private void updateHoverStateAndPriceInfo(TimeSeriesChart chart, Rectangle chartBounds) {
        if (!hasChartData()) {
            chart.setHoveredPoint(null);
            chart.setHoveredPriceY(null);
            clearPriceInfo();
            return;
        }

        net.runelite.api.Point mousePosition = client.getMouseCanvasPosition();
        if (mousePosition == null) {
            chart.setHoveredPriceY(null);
            showLatestPrices(chart);
            return;
        }

        int mouseX = mousePosition.getX();
        int mouseY = mousePosition.getY();

        if (!chartBounds.contains(mouseX, mouseY)) {
            chart.setHoveredPriceY(null);
            showLatestPrices(chart);
            return;
        }

        chart.setHoveredPriceY(mouseY);

        TimeseriesPoint hoveredPoint = chart.getHoveredDataPoint(mouseX, mouseY);
        if (hoveredPoint == null) {
            showLatestPrices(chart);
            return;
        }
        chart.setHoveredPoint(hoveredPoint);

        // Update price info based on hovered point
        String buyPrice = hoveredPoint.getAvgHighPrice() != null
                ? UIUtilities.quantityToRSDecimalStack(hoveredPoint.getAvgHighPrice(), false)
                : null;
        String sellPrice = hoveredPoint.getAvgLowPrice() != null
                ? UIUtilities.quantityToRSDecimalStack(hoveredPoint.getAvgLowPrice(), false)
                : null;
        String timeAgo = TimeFormatters.formatTimeAgo(hoveredPoint.getTimestamp());

        setPriceInfo(buyPrice, sellPrice, timeAgo, timeAgo);
    }

    private void showLatestPrices(TimeSeriesChart chart) {
        // Clear hover state when showing latest prices
        chart.setHoveredPoint(null);
        chart.setHoveredPriceY(null);

        TimeseriesPoint lastIB = chart.getLatestInstabuyDataPoint();
        TimeseriesPoint lastIS = chart.getLatestInstasellDataPoint();
        if (lastIS == null && lastIB == null) {
            clearPriceInfo();
            return;
        }

        String instabuyPrice = lastIB != null && lastIB.getAvgHighPrice() != null
                ? UIUtilities.quantityToRSDecimalStack(lastIB.getAvgHighPrice(), false)
                : null;
        String ibTimeAgo = lastIB != null ? TimeFormatters.formatTimeAgo(lastIB.getTimestamp()) : "-";
        String instasellPrice = lastIS != null && lastIS.getAvgLowPrice() != null
                ? UIUtilities.quantityToRSDecimalStack(lastIS.getAvgLowPrice(), false)
                : null;
        String isTimeAgo = lastIS != null ? TimeFormatters.formatTimeAgo(lastIS.getTimestamp()) : "-";

        setPriceInfo(instabuyPrice, instasellPrice, ibTimeAgo, isTimeAgo);
    }

    @Subscribe
    public void onScriptPostFired(ScriptPostFired event) {
        int script = event.getScriptId();
        // When we want to set the price of the item, we first open the chatbox via "Enter price", then set the price
        // This is setting the price: It must wait until the chatbox is open
        if (this.priceToSet != -1 && script == GeWidgets.SCRIPT_CHATBOX_PROMPT_OPENED) {
            applyPendingPriceToInput();
        }
        // the GE panel switched (setup, status, overview) or the chatbox prompt changed
        if (script == ScriptID.GE_OFFERS_SETUP_BUILD || script == GeWidgets.SCRIPT_GE_OFFERS_SWITCHPANEL
                || script == ScriptID.MESSAGE_LAYER_OPEN || script == ScriptID.MESSAGE_LAYER_CLOSE) {
            updateVisibility();
        }
    }

    /**
     * Price prompts moved to the long input mode in the 2026-09-30 update and no longer reliably run
     * script 108 when opened via the "..." button. Entering the price as soon as the price input mode
     * opens keeps the click-chart-then-"..." flow working regardless of which script opens the prompt.
     */
    @Subscribe
    public void onVarClientIntChanged(VarClientIntChanged event) {
        if (event.getIndex() != VarClientID.MESLAYERMODE) {
            return;
        }
        updateVisibility();
        // the prompt's text (the item search's question) is set by the script right after the mode changes
        clientThread.invokeLater(this::updateVisibility);
        int inputMode = client.getVarcIntValue(VarClientID.MESLAYERMODE);
        //prices use the long input mode; the int input mode is for quantities
        if (this.priceToSet != -1 && inputMode == Constants.MESLAYER_MODE_LONG_INPUT) {
            applyPendingPriceToInput();
        }
    }

    /**
     * Types the clicked price into the price prompt the user opened, through the same write as the 2.0 chips and
     * hotkeys ({@link GeClient#setPromptValue}): only into a price prompt, so a chart price can never land in a
     * quantity prompt. It stays queued until a price prompt opens.
     */
    private void applyPendingPriceToInput() {
        clientThread.invokeLater(() -> {
            long price = this.priceToSet;
            if (price == -1) {
                return;
            }
            if (GeClient.setPromptValue(client, price, GeClient.Prompt.PRICE)) {
                this.priceToSet = -1;
            } else {
                log.debug("no price prompt open; keeping the chart price {} queued", price);
            }
        });
    }

    private void clearPriceInfo() {
        instabuyText = "Sell price: -";
        instasellText = "Buy price: -";
    }

    /**
     * Sets the price info text for instabuy and instasell.
     */
    private void setPriceInfo(String buyPrice, String sellPrice, String buyTimeAgo, String sellTimeAgo) {
        // the sidebar chart's words for the two lines (its legend says "sell price" / "buy price")
        instabuyText = "Sell price: " + (buyPrice != null ? buyPrice : "-") + " | " + buyTimeAgo;
        instasellText = "Buy price: " + (sellPrice != null ? sellPrice : "-") + " | " + sellTimeAgo;
    }

    /**
     * Checks if the chart instance is valid and has data available.
     */
    private boolean hasChartData() {
        return graphLoadState == GraphLoadState.READY && chart != null && chart.hasData();
    }

}
