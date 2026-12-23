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
import com.flippingutilities.model.Timestep;
import com.flippingutilities.v2.selfcheck.SelfCheckMode;
import com.flippingutilities.v2.settings.ConfigMigration;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Range;
import net.runelite.client.config.Units;

/**
 * The plugin's page in RuneLite's settings: everything about what shows in the game, by where it shows. The osrs.cloud
 * switches are on the sidebar's osrs.cloud page next to the sign-in, and what is per account (backup, delete, the 1.x file)
 * on its "Backup and data" page: their keys are hidden here, so every option has one place.
 *
 * <p>Keys are never renamed or removed without an entry in {@link ConfigMigration}, so no saved setting silently stops
 * working and no stray value is left behind.
 */
@ConfigGroup(FlippingPlugin.CONFIG_GROUP)
public interface FlippingConfig extends Config
{
	// ------------------------------------------------------------------ GE slots

	@ConfigSection(
		name = "GE slots",
		description = "The eight slots of the Grand Exchange",
		position = 10
	)
	String slotsSection = "slotsSection";

	@ConfigItem(
		keyName = "slotStatusEnabled",
		name = "Status icon",
		description = "A shape on each slot: best price, outbid or undercut, idle, finished. Point at it for the details",
		section = slotsSection,
		position = 1
	)
	default boolean slotStatusEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "slotFooterEnabled",
		name = "Profit and time",
		description = "What the offer makes, or how far it is outbid or undercut, and the time since its last fill",
		section = slotsSection,
		position = 2
	)
	default boolean slotFooterEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "slotBordersEnabled",
		name = "Coloured borders",
		description = "Bright yellow: outbid or undercut. Dull yellow: idle. White: finished",
		section = slotsSection,
		position = 3
	)
	default boolean slotBordersEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "tradeStagnationTime",
		name = "Idle after",
		description = "An offer without a fill for this long counts as idle: slot, sidebar, chat message and notification",
		section = slotsSection,
		position = 4
	)
	@Units(Units.MINUTES)
	default int tradeStagnationTime()
	{
		return 15;
	}

	@ConfigItem(
		keyName = "repriceEnabled",
		name = "Re-price button",
		description = "On slots that are outbid or undercut: press it, then modify the offer yourself and the new price is ready in the"
			+ " price box",
		section = slotsSection,
		position = 5
	)
	default boolean repriceEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "quickLookupEnabled",
		name = "Price chart on hover",
		description = "The price history of the item when you point at a slot",
		section = slotsSection,
		position = 6
	)
	default boolean quickLookupEnabled()
	{
		return true;
	}

	// ------------------------------------------------------------------ Offer screen

	@ConfigSection(
		name = "Offer screen",
		description = "Where you set up a buy or sell offer",
		position = 20
	)
	String offerSection = "offerSection";

	@ConfigItem(
		keyName = "offerStripEnabled",
		name = "Price and quantity chips",
		description = "Prices and quantities to pick, and what the offer makes after tax. A pick is typed into the game's box for you; you"
			+ " still confirm the offer. Their keys: sidebar > Settings > Offer hotkeys",
		section = offerSection,
		position = 1
	)
	default boolean offerStripEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "undercutGp",
		name = "Undercut by (gp)",
		description = "How far the Undercut and Outbid chips and Re-price go past the wiki price. Used when the percentage is 0",
		section = offerSection,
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
		description = "The same as a percentage of the price. 0: use the gp amount",
		section = offerSection,
		position = 3
	)
	@Units(Units.PERCENT)
	default double undercutPercent()
	{
		return 0;
	}

	@ConfigItem(
		keyName = "targetMarginPercent",
		name = "Profit target (%)",
		description = "The profit after tax the \"cost +\" chip aims for, as a percentage of what you paid",
		section = offerSection,
		position = 4
	)
	@Units(Units.PERCENT)
	default double targetMarginPercent()
	{
		return 3;
	}

	@ConfigItem(
		keyName = "offerPageChartEnabled",
		name = "Price chart",
		description = "The price history of the item next to the offer",
		section = offerSection,
		position = 5
	)
	default boolean offerPageChartEnabled()
	{
		return true;
	}

	// ------------------------------------------------------------------ Charts and clock

	@ConfigSection(
		name = "Charts and clock",
		description = "The price charts in the game, and how times are written",
		position = 30
	)
	String chartsSection = "chartsSection";

	@ConfigItem(
		keyName = "priceGraphTimestep",
		name = "Time range",
		description = "The range a price chart opens with",
		section = chartsSection,
		position = 1
	)
	default Timestep priceGraphTimestep()
	{
		return Timestep.FIVE_MINUTES;
	}

	@ConfigItem(
		keyName = "priceGraphFitToData",
		name = "Fit to prices",
		description = "Scale the chart to the prices only, so an offer far from the market doesn't flatten the lines: it becomes an arrow at"
			+ " the edge. The chart's Fit button does the same",
		section = chartsSection,
		position = 2
	)
	default boolean priceGraphFitToData()
	{
		return false;
	}

	@ConfigItem(
		keyName = "chartLinesEnabled",
		name = "Your prices on the chart",
		description = "Your offer, average cost, break-even and fills on the offer screen's chart. Click a line to use its price",
		section = chartsSection,
		position = 3
	)
	default boolean chartLinesEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "twelveHourFormat",
		name = "12-hour clock",
		description = "2:30 PM instead of 14:30, in the charts and the sidebar",
		section = chartsSection,
		position = 4
	)
	default boolean twelveHourFormat()
	{
		return true;
	}

	// ------------------------------------------------------------------ Also in the game

	@ConfigSection(
		name = "Also in the game",
		description = "Other things shown while you play",
		position = 40
	)
	String inGameSection = "inGameSection";

	@ConfigItem(
		keyName = "sessionHudEnabled",
		name = "Session box",
		description = "Session profit, gp per hour and how your offers do, while you are at the Grand Exchange",
		section = inGameSection,
		position = 1
	)
	default boolean sessionHudEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "geSearchLineEnabled",
		name = "GE search results",
		description = "Margin after tax, GE limit left and your last flip under each result",
		section = inGameSection,
		position = 2
	)
	default boolean geSearchLineEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "floatingProfitEnabled",
		name = "Floating profit",
		description = "The profit of a flip above your head when it completes",
		section = inGameSection,
		position = 3
	)
	default boolean floatingProfitEnabled()
	{
		return false;
	}

	// ------------------------------------------------------------------ Chat messages

	@ConfigSection(
		name = "Chat messages",
		description = "Lines in the chat box, only you see them",
		position = 50
	)
	String chatSection = "chatSection";

	@ConfigItem(
		keyName = "chatFlipLines",
		name = "Each flip",
		description = "The profit after tax when a sell offer completes, or that its buy is missing",
		section = chatSection,
		position = 1
	)
	default boolean chatFlipLines()
	{
		return true;
	}

	@ConfigItem(
		keyName = "chatLimitResetLines",
		name = "GE limit resets",
		description = "When you can buy an item again after its limit",
		section = chatSection,
		position = 2
	)
	default boolean chatLimitResetLines()
	{
		return true;
	}

	@ConfigItem(
		keyName = "chatIdleLines",
		name = "Offer goes idle",
		description = "When an offer goes idle (see GE slots > Idle after)",
		section = chatSection,
		position = 3
	)
	default boolean chatIdleLines()
	{
		return false;
	}

	// ------------------------------------------------------------------ Notifications

	@ConfigSection(
		name = "Notifications",
		description = "RuneLite notifications, set up in RuneLite's own settings",
		position = 60
	)
	String notificationsSection = "notificationsSection";

	@ConfigItem(
		keyName = "notifyOfferCompleted",
		name = "Offer completed",
		description = "When an offer is bought or sold completely",
		section = notificationsSection,
		position = 1
	)
	default boolean notifyOfferCompleted()
	{
		return false;
	}

	@ConfigItem(
		keyName = "notifyOutbid",
		name = "Outbid or undercut",
		description = "When the wiki price moves past your offer",
		section = notificationsSection,
		position = 2
	)
	default boolean notifyOutbid()
	{
		return false;
	}

	@ConfigItem(
		keyName = "notifySlotIdle",
		name = "Offer goes idle",
		description = "When an offer goes idle (see GE slots > Idle after)",
		section = notificationsSection,
		position = 3
	)
	default boolean notifySlotIdle()
	{
		return false;
	}

	// ------------------------------------------------------------------ osrs.cloud: on the sidebar's osrs.cloud page

	@ConfigItem(
		keyName = "syncTrades",
		name = "Sync trades",
		description = "While signed in to osrs.cloud, sync the trade history with it. Turned on by signing in",
		hidden = true
	)
	default boolean syncTrades()
	{
		return false;
	}

	@ConfigItem(
		keyName = "shareLiveSlots",
		name = "Live offers",
		description = "While signed in to osrs.cloud, send it the GE slots every few seconds",
		hidden = true
	)
	default boolean shareLiveSlots()
	{
		// on by default: live slots were sent to every logged-in osrs.cloud user before this setting existed
		return true;
	}

	@ConfigItem(
		keyName = "pricesFromOsrsCloud",
		name = "Prices from osrs.cloud",
		description = "While signed in to osrs.cloud, item pages read prices from it instead of the wiki",
		hidden = true
	)
	default boolean pricesFromOsrsCloud()
	{
		return false;
	}

	@ConfigItem(
		keyName = "selfCheckReport",
		name = "Health report",
		description = "Once a day, and when a file problem is found, an anonymous report to osrs.cloud. Never names, items, prices or trades",
		hidden = true
	)
	default SelfCheckMode selfCheckReport()
	{
		return SelfCheckMode.BETA_ONLY;
	}

	// ------------------------------------------------------------------ not for players

	@ConfigItem(
		keyName = "siteUrl",
		name = "",
		description = "For development: the osrs.cloud site to use. Empty: the plugin's own address",
		hidden = true
	)
	default String siteUrl()
	{
		// empty: RuneLite persists defaults, so the real host is resolved in code (OsrsCloudHosts, review M29)
		return "";
	}

	@ConfigItem(
		keyName = "convexUrl",
		name = "",
		description = "For development: the osrs.cloud Convex deployment that gets the live GE slots. Empty: the plugin's own address",
		hidden = true
	)
	default String convexUrl()
	{
		return "";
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

	@ConfigItem(
		keyName = ConfigMigration.VERSION_KEY,
		name = "",
		description = "Version of the saved settings, see ConfigMigration",
		hidden = true
	)
	default int configVersion()
	{
		return 0;
	}
}
