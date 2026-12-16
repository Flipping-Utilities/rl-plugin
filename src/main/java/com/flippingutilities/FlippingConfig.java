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
		keyName = "marginCheckLoss",
		name = "Account for margin check loss",
		description = "Subtract the loss from margin checking the item when calculating the total profit"
	)
	default boolean marginCheckLoss()
	{
		return true;
	}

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
