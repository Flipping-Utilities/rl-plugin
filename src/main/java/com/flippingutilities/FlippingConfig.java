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

package com.flippingutilities;

import com.flippingutilities.controller.FlippingPlugin;
import com.flippingutilities.flips.FlipAlgorithm;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.uiutilities.CustomColors;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import com.flippingutilities.v2.privacy.OsrsCloudAccess;
import net.runelite.client.config.Range;
import net.runelite.client.config.Units;
import net.runelite.client.ui.ColorScheme;

import java.awt.*;

@ConfigGroup(FlippingPlugin.CONFIG_GROUP)
public interface FlippingConfig extends Config
{
	@ConfigItem(
		keyName = "roiGradientMax",
		name = "Set ROI gradient range limit",
		description = "Set the limit of the range before the gradient is bright green"
	)
	@Units(Units.PERCENT)
	default int roiGradientMax()
	{
		return 2;
	}

	@ConfigItem(
		keyName = "classicSidebar",
		name = "Classic sidebar",
		description = "Show the 1.x sidebar instead of the 2.0 one (Trade and Profit tabs)"
	)
	default boolean classicSidebar()
	{
		return false;
	}

	@ConfigItem(
		keyName = "sidebarState",
		name = "",
		description = "2.0 sidebar view state: tab, period, expanded rows, hidden history",
		hidden = true
	)
	default String sidebarState()
	{
		return "";
	}

	// ------------------------------------------------------------------ 2.0 in-game (W11)

	@ConfigSection(
		name = "Hotkeys & offer setup",
		description = "The price/quantity chips on the GE offer screen and their hotkeys (keys are set in the sidebar's offer editor)",
		position = 10
	)
	String hotkeysSection = "hotkeysSection";

	@ConfigItem(
		keyName = "offerStripEnabled",
		name = "Show chips on the offer screen",
		description = "Price and quantity chips (undercut, wiki, break-even, held...) with the result after tax. Click one or press its key to type the value; you still confirm the offer",
		section = hotkeysSection,
		position = 1
	)
	default boolean offerStripEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "undercutGp",
		name = "Undercut by (gp)",
		description = "How far the undercut chip and Re-price go past the wiki price, in gp (used when the percent is 0)",
		section = hotkeysSection,
		position = 2
	)
	@Range(min = 0)
	default int undercutGp()
	{
		return 1;
	}

	@ConfigItem(
		keyName = "undercutPercent",
		name = "Undercut by (%)",
		description = "Undercut by a percent of the wiki price instead; 0 uses the gp amount",
		section = hotkeysSection,
		position = 3
	)
	@Units(Units.PERCENT)
	default double undercutPercent()
	{
		return 0;
	}

	@ConfigItem(
		keyName = "targetMarginPercent",
		name = "Cost + target (%)",
		description = "Profit after tax the \"cost +\" chip aims for, as a percent of what you paid",
		section = hotkeysSection,
		position = 4
	)
	@Units(Units.PERCENT)
	default double targetMarginPercent()
	{
		return 3;
	}

	@ConfigSection(
		name = "In-game",
		description = "What Flipping Utilities draws in the game",
		position = 20
	)
	String inGameSection = "inGameSection";

	@ConfigItem(
		keyName = "slotStatusEnabled",
		name = "Slot status",
		description = "Shape and colour per GE slot: competitive, outbid, idle, done (colour-blind safe), with a tooltip",
		section = inGameSection,
		position = 1
	)
	default boolean slotStatusEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "slotFooterEnabled",
		name = "Slot footer",
		description = "Profit if the offer fills and time since its last fill, under each GE slot",
		section = inGameSection,
		position = 2
	)
	default boolean slotFooterEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "repriceEnabled",
		name = "Re-price tag",
		description = "A Re-price tag on outbid slots: click it, then Modify the offer and the undercut price is ready",
		section = inGameSection,
		position = 3
	)
	default boolean repriceEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "sessionHudEnabled",
		name = "Session HUD",
		description = "Session profit, gp/h and slot states, shown only while you're at the Grand Exchange",
		section = inGameSection,
		position = 4
	)
	default boolean sessionHudEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "floatingProfitEnabled",
		name = "Floating profit",
		description = "Show the profit of a flip above your head when it completes",
		section = inGameSection,
		position = 5
	)
	default boolean floatingProfitEnabled()
	{
		return false;
	}

	@ConfigItem(
		keyName = "geSearchLineEnabled",
		name = "GE search line",
		description = "Margin after tax, GE limit left and your last flip under each GE search result",
		section = inGameSection,
		position = 6
	)
	default boolean geSearchLineEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "chartLinesEnabled",
		name = "Chart lines",
		description = "Your offer, average cost and break-even on the offer screen's price chart, with your fills; click a line to use its price",
		section = inGameSection,
		position = 7
	)
	default boolean chartLinesEnabled()
	{
		return true;
	}

	@ConfigSection(
		name = "Notifications",
		description = "Chat lines and RuneLite notifications",
		position = 30
	)
	String notificationsSection = "notificationsSection";

	@ConfigItem(
		keyName = "chatFlipLines",
		name = "[Flip] chat line per flip",
		description = "A chat line with the profit after tax when a sell completes (and when a sale has no matching buy)",
		section = notificationsSection,
		position = 1
	)
	default boolean chatFlipLines()
	{
		return true;
	}

	@ConfigItem(
		keyName = "chatIdleLines",
		name = "Chat line when a slot goes idle",
		description = "A chat line when an offer has had no fill for the stagnation time",
		section = notificationsSection,
		position = 2
	)
	default boolean chatIdleLines()
	{
		return true;
	}

	@ConfigItem(
		keyName = "chatLimitResetLines",
		name = "Chat line when a GE limit resets",
		description = "A chat line when the buy limit of an item you bought resets",
		section = notificationsSection,
		position = 3
	)
	default boolean chatLimitResetLines()
	{
		return true;
	}

	@ConfigItem(
		keyName = "notifyOfferCompleted",
		name = "Notify: offer completed",
		description = "RuneLite notification when a GE offer completes",
		section = notificationsSection,
		position = 4
	)
	default boolean notifyOfferCompleted()
	{
		return false;
	}

	@ConfigItem(
		keyName = "notifySlotIdle",
		name = "Notify: slot idle",
		description = "RuneLite notification when an offer goes idle",
		section = notificationsSection,
		position = 5
	)
	default boolean notifySlotIdle()
	{
		return false;
	}

	@ConfigItem(
		keyName = "notifyOutbid",
		name = "Notify: outbid",
		description = "RuneLite notification when the wiki price moves past your offer",
		section = notificationsSection,
		position = 6
	)
	default boolean notifyOutbid()
	{
		return false;
	}

	// ------------------------------------------------------------------ 1.x settings

	@ConfigItem(
		keyName = "twelveHourFormat",
		name = "12 hour format",
		description = "Shows times in a 12 hour format (AM/PM)"
	)
	default boolean twelveHourFormat()
	{
		return true;
	}

	@ConfigItem(
		keyName = "remainingGELimitProfit",
		name = "Calculate potential profit from remaining GE limit",
		description = "If unchecked, the potential profit will be calculated from total GE limit"
	)
	default boolean geLimitProfit()
	{
		return false;
	}

	@ConfigItem(
		keyName = "tradeStagnationTime",
		name = "Set trade stagnation time",
		description = "Set how long before the offer slot activity timer indicates that a trade has become stagnant"
	)
	@Units(Units.MINUTES)
	default int tradeStagnationTime()
	{
		return 15;
	}

	@ConfigItem(
		keyName = "slotTimersEnabled",
		name = "toggle slot timers",
		description = "Have a timer on active GE slots that will show the last time an offer came for the slot. This is useful" +
			"for knowing whether you should change your offer's price"
	)
	default boolean slotTimersEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "slotBordersEnabled",
		name = "toggle colored slot borders",
		description = "Color the border of GE offer slots red/green/blue based on the offer's predicted state"
	)
	default boolean slotBordersEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "verboseView",
		name = "toggle verbose view",
		description = "show items in the flipping tab with all their tracked info like buy/sell price, roi, potential" +
			"profit, etc"
	)
	default boolean verboseViewEnabled() { return true; }

	@ConfigItem(
			keyName = "slotTimerBuyTextColor",
			name = "slot timer buy text color",
			description = "the color of the buy text on the slot timers"
	)
	default Color slotTimerBuyColor() {
		return ColorScheme.GRAND_EXCHANGE_LIMIT;
	}

	@ConfigItem(
			keyName = "slotTimerSellTextColor",
			name = "slot timer sell text color",
			description = "the color of the sell text on the slot timers"
	)
	default Color slotTimerSellColor() {
		return ColorScheme.GRAND_EXCHANGE_ALCH;
	}

        @ConfigSection(
                        name = "Charts",
                        description = "Configure price charts",
                        position = 50
        )
        String chartsSection = "chartsSection";

        @ConfigItem(
                        keyName = "quickLookupEnabled",
                        name = "Quick lookup",
                        description = "Show price history graph in quick lookup tooltips on GE slots",
                        section = chartsSection,
                        position = 1
        )
        default boolean quickLookupEnabled() {
                return true;
        }

        @ConfigItem(
                        keyName = "offerPageChartEnabled",
                        name = "Offer page charts",
                        description = "Show price history graph on the GE offer page",
                        section = chartsSection,
                        position = 2
        )
        default boolean offerPageChartEnabled() {
                return true;
        }

        @ConfigItem(
                        keyName = "priceGraphTimestep",
                        name = "Time range",
                        description = "Select the default time range for price graphs",
                        section = chartsSection,
                        position = 3
        )
        default Timestep priceGraphTimestep() {
                return Timestep.FIVE_MINUTES;
        }

        @ConfigItem(
                        keyName = "priceGraphFitToData",
                        name = "Fit to prices",
                        description = "Scale price graphs to the price data only, so an offer price far from the market<br>"
                                + "doesn't flatten the lines. An offer outside the view is shown as an arrow at the edge.<br>"
                                + "Can also be toggled with the 'Fit' button on the offer page graph.",
                        section = chartsSection,
                        position = 4
        )
        default boolean priceGraphFitToData() {
                return false;
        }

	@ConfigSection(
			name = "Auto-Save",
			description = "Configure automatic saving of trade data",
			position = 100
	)
	String autoSaveSection = "autoSaveSection";

	@ConfigItem(
			keyName = "autoSaveEnabled",
			name = "Enable auto-save",
			description = "Automatically save trade data at regular intervals to prevent data loss on crashes",
			section = autoSaveSection,
			position = 1
	)
	default boolean autoSaveEnabled() {
		return false;
	}

	@ConfigItem(
			keyName = "autoSaveInterval",
			name = "Auto-save interval",
			description = "How often to automatically save trade data (in minutes)",
			section = autoSaveSection,
			position = 2
	)
	@Units(Units.MINUTES)
	@Range(min = 1)
	default int autoSaveInterval() {
		return 10;
	}

	@ConfigItem(
			keyName = "showAutoSaveDisplay",
			name = "Show countdown timer",
			description = "Display the countdown timer in the stats panel",
			section = autoSaveSection,
			position = 3
	)
	default boolean showAutoSaveDisplay() {
		return true;
	}

	@ConfigSection(
			name = "Custom Recipes",
			description = "Settings for custom recipe search",
			position = 110
	)
	String customRecipesSection = "customRecipesSection";

	@ConfigItem(
			keyName = "includeNotedItems",
			name = "Include noted items",
			description = "Show noted versions of items when searching for recipe ingredients",
			section = customRecipesSection,
			position = 1
	)
	default boolean includeNotedItems() {
		return false;
	}

	@ConfigItem(
			keyName = "includeUntradeableItems",
			name = "Include untradeable items",
			description = "Show items that cannot be traded on the Grand Exchange",
			section = customRecipesSection,
			position = 2
	)
	default boolean includeUntradeableItems() {
		return false;
	}

	@ConfigItem(
			keyName = "defaultRecipeSort",
			name = "Default sort option",
			description = "How your custom recipes are sorted when you open the manager",
			section = customRecipesSection,
			position = 3
	)
	default RecipeSortOption defaultRecipeSort() {
		return RecipeSortOption.INPUT_COUNT;
	}

	@ConfigItem(
			keyName = "defaultRecipeSortDirection",
			name = "Default sort direction",
			description = "Sort order for custom recipes (ascending or descending)",
			section = customRecipesSection,
			position = 4
	)
	default SortDirection defaultRecipeSortDirection() {
		return SortDirection.ASCENDING;
	}

	@ConfigSection(
			name = "Privacy & sync",
			description = "Which optional requests the plugin makes to osrs.cloud",
			position = 115
	)
	String privacySection = "privacySection";

	@ConfigItem(
			keyName = OsrsCloudAccess.CONFIG_KEY,
			name = "Allow osrs.cloud requests without login",
			description = "Let the plugin download data from osrs.cloud, such as recipe updates from assets.osrs.cloud, even when"
				+ " you are not logged in to osrs.cloud. Off: only logged-in users make these requests; everyone else uses the"
				+ " data built into the plugin",
			section = privacySection,
			position = 1
	)
	default boolean allowOsrsCloudWithoutLogin() {
		return false;
	}

	@ConfigSection(
			name = "osrs.cloud",
			description = "Syncing your trades with osrs.cloud and how flips are calculated",
			position = 120
	)
	String osrsCloudSection = "osrsCloudSection";

	@ConfigItem(
			keyName = "syncTrades",
			name = "Sync trades with osrs.cloud",
			description = "When you are logged in to osrs.cloud (Flipping Utilities tab > Discord login), upload your trade history"
				+ " and keep it in sync with the site and your other devices",
			section = osrsCloudSection,
			position = 1
	)
	default boolean syncTrades() {
		return true;
	}

	@ConfigItem(
			keyName = "flipAlgorithm",
			name = "Flip calculation",
			description = "Keep current: the original calculation. Recalculate all history: sells are only matched with earlier buys."
				+ " Old until now, new from now on: the original calculation for flips before you updated, the new one after."
				+ " Synced with osrs.cloud when you are logged in",
			section = osrsCloudSection,
			position = 2
	)
	default FlipAlgorithm flipAlgorithm() {
		return FlipAlgorithm.HYBRID;
	}

	@ConfigItem(
			keyName = "hybridCutoverAt",
			name = "",
			description = "Epoch ms from which the hybrid flip calculation uses the new algorithm (set the first time this version runs)",
			hidden = true
	)
	default long hybridCutoverAt() {
		return 0;
	}

	@ConfigSection(
			name = "osrs.cloud (advanced)",
			description = "Server addresses, only change these for development",
			position = 130,
			closedByDefault = true
	)
	String osrsCloudAdvancedSection = "osrsCloudAdvancedSection";

	@ConfigItem(
			keyName = "siteUrl",
			name = "Site URL",
			description = "Base URL of the osrs.cloud site used for logging in and syncing trades",
			section = osrsCloudAdvancedSection,
			position = 1
	)
	default String siteUrl() {
		return "https://beta.osrs.cloud";
	}

	@ConfigItem(
			keyName = "convexUrl",
			name = "Live data URL",
			description = "Base URL of the osrs.cloud Convex deployment that receives your live GE slots",
			section = osrsCloudAdvancedSection,
			position = 2
	)
	default String convexUrl() {
		return "https://c.osrs.cloud";
	}
}
