package com.flippingutilities.controller;

import com.flippingutilities.ui.widgets.GeWidgets;
import com.flippingutilities.utilities.Constants;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.api.FontID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.events.ScriptPostFired;
import net.runelite.api.events.VarClientIntChanged;
import net.runelite.api.events.VarbitChanged;
import net.runelite.api.events.WidgetLoaded;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarPlayerID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetPositionMode;
import net.runelite.api.widgets.WidgetSizeMode;
import net.runelite.api.widgets.WidgetTextAlignment;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.eventbus.EventBus;
import net.runelite.client.eventbus.Subscribe;


/**
 * This class is responsible for handling all the logic that should trigger when the main game ui changes. For example,
 * this class should detect when the chatbox gets opened, when the ge history box opens, when the user is in the
 * ge offer setupFlippingFolder screen, etc and trigger appropriate logic in those cases.
 */
@Slf4j
public class GameUiChangesHandler {
    private final FlippingPlugin plugin;
    private final EventBus eventBus;
    boolean quantityOrPriceChatboxOpen;
    /** The item looked at in the GE (an offer being set up, or a slot's), shown in the sidebar; 0 without one. */
    private int shownItem;

    GameUiChangesHandler(FlippingPlugin plugin, EventBus eventBus) {
        this.plugin = plugin;
        this.eventBus = eventBus;
        eventBus.register(this);
    }

    /**
     * Unregisters this handler from the event bus. Must be called when the plugin is disabled so
     * it stops reacting to game ui changes (chatbox editors, ge screen changes, etc.).
     */
    void shutdown() {
        eventBus.unregister(this);
    }

    @Subscribe
    public void onVarClientIntChanged(VarClientIntChanged event) {
        Client client = plugin.getClient();

        if (event.getIndex() == VarClientID.MESLAYERMODE
                && client.getVarcIntValue(VarClientID.MESLAYERMODE) == Constants.MESLAYER_MODE_GE_SEARCH
                && client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS) != null) {
            plugin.getClientThread().invokeLater(() -> {
                Widget geSearchResultBox = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS);
                Widget child = geSearchResultBox.createChild(-1, WidgetType.TEXT);
                child.setTextColor(0x800000);
                child.setFontId(FontID.VERDANA_13_BOLD);
                child.setXPositionMode(WidgetPositionMode.ABSOLUTE_CENTER);
                child.setOriginalX(0);
                child.setYPositionMode(WidgetPositionMode.ABSOLUTE_CENTER);
                child.setOriginalY(-15);
                child.setOriginalHeight(20);
                child.setXTextAlignment(WidgetTextAlignment.CENTER);
                child.setYTextAlignment(WidgetTextAlignment.CENTER);
                child.setWidthMode(WidgetSizeMode.MINUS);
                child.setText("Type a quick search code to see all favorited items with that code!");
                child.revalidate();
            });
        }

        if (quantityOrPriceChatboxOpen
                && event.getIndex() == VarClientID.MESLAYERMODE
                && client.getVarcIntValue(VarClientID.MESLAYERMODE) == Constants.MESLAYER_MODE_NONE
        ) {
            quantityOrPriceChatboxOpen = false;
        }

        //Check that it was the chat input that got enabled.
        int inputMode = client.getVarcIntValue(VarClientID.MESLAYERMODE);
        if (event.getIndex() != VarClientID.MESLAYERMODE
                || client.getWidget(InterfaceID.Chatbox.MES_TEXT) == null
                || !GeWidgets.isNumericInputMode(inputMode)
                || client.getWidget(InterfaceID.GeOffers.SETUP_DESC) == null) {
            return;
        }
        quantityOrPriceChatboxOpen = true;
    }

    @Subscribe
    public void onVarbitChanged(VarbitChanged event) {
        Client client = plugin.getClient();
        int varpId = event.getVarpId();

        //when a user clicks on a slot or leaves one, this event triggers
        if (event.getVarbitId() == VarbitID.GE_SELECTEDSLOT) {
            handleClickOrLeaveOffer();
            return;
        }

        if (varpId == VarPlayerID.TRADINGPOST_SEARCH) {
            int varpValue = client.getVarpValue(VarPlayerID.TRADINGPOST_SEARCH);
            if (varpValue != -1 && varpValue != 0) {
                showItem(varpValue);
            } else {
                hideItem();
            }
        }
    }

    /**
     * Is triggered when a user clicks on an offer or leaves one
     */
    private void handleClickOrLeaveOffer() {
        Client client = plugin.getClient();
        int slot = client.getVarbitValue(VarbitID.GE_SELECTEDSLOT) - 1;
        if (slot == -1) {
            hideItem();
            return;
        }
        if (shownItem == 0) {
            int itemId = plugin.getClient().getGrandExchangeOffers()[slot].getItemId();
            if (itemId == 0) {
                return;
            }
            showItem(itemId);
        }
    }

    /**
     * Can't use this for resetting the widgets on the slot widget handlers bc no WidgetLoaded
     * events are fired when the widgets are redrawn (?).
     */
    @Subscribe
    public void onWidgetLoaded(WidgetLoaded event) {
        int groupId = event.getGroupId();
        switch (groupId) {
            case InterfaceID.GE_HISTORY:
                //ge history widget loaded
                //GE_HISTORY_TAB_WIDGET_ID does not load when history tab is opened from the banker right click. It only
                // loads when the "history" button is clicked for the ge interface. However, 383 loads in both situations.
                plugin.showGeHistory();
                break;
            // This is the last widget loaded when opening an offer
            // Needs to be called as when updating an offer, the inventory widget is loaded, which hides the item
            // So we need to show it again
            case InterfaceID.INVENTORY: //this is the same as what GE_HISTORY_TAB_WIDGET_ID was, probably a repurposed config name
                //The player opens the trade history tab from the ge interface. Necessary since the back button isn't
                // considered hidden here.
                //this (id 149 and not id 383) will also trigger when the player just exits out of the ge interface
                // offer window screen, which is good as then the item won't linger in that case.
                hideItem();
                break;
            case InterfaceID.GE_OFFERS_SIDE:
                handleClickOrLeaveOffer();
                break;
        }
    }


    /**
     * script 804 is Fired after every GE offer slot redraw
     * This seems to happen after any offer updates or if buttons are pressed inside the interface
     * https://github.com/RuneStar/cs2-scripts/blob/a144f1dceb84c3efa2f9e90648419a11ee48e7a2/scripts/%5Bclientscript%2Cge_offers_switchpanel%5D.cs2
     * need to redraw stuff when this happens as all widgets get reset
     * <p>
     * script 782 fires at most of the times 804 is fired but also when the collect button is pressed
     * which is important bc that resets the widgets too
     */
    @Subscribe
    public void onScriptPostFired(ScriptPostFired event) {
        if (event.getScriptId() == GeWidgets.SCRIPT_GE_OFFERS_REDRAW || event.getScriptId() == GeWidgets.SCRIPT_GE_OFFERS_SWITCHPANEL) {
            plugin.setWidgetsOnSlotStateDrawer();
        }
    }

    private void showItem(int itemId) {
        shownItem = itemId;
        if (plugin.sidebarV2() != null) {
            plugin.sidebarV2().focusGeItem(itemId, plugin.getItemManager().getItemComposition(itemId).getName());
        }
    }

    /** Only when one is shown: the current ge item is -1 or 0 too when the ge interface is opened again. */
    private void hideItem() {
        if (shownItem == 0) {
            return;
        }
        shownItem = 0;
        if (plugin.sidebarV2() != null) {
            plugin.sidebarV2().clearGeItem();
        }
    }
}
