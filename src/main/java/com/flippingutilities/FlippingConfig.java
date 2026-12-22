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
import com.flippingutilities.v2.privacy.OsrsCloudAccess;
import com.flippingutilities.v2.selfcheck.SelfCheckMode;
import com.flippingutilities.v2.settings.ConfigMigration;
import net.runelite.client.config.Config;
import net.runelite.client.config.ConfigGroup;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import net.runelite.client.config.Range;
import net.runelite.client.config.Units;

/**
 * The RuneLite config panel, grouped as Slots, Charts, Hotkeys &amp; offer setup, In-game,
 * Notifications and Privacy &amp; sync (2.0, W9 A2). Per-account things (migration, the 1.x file, groups,
 * standing rules, export/import, delete) live in the sidebar's Data screen instead.
 *
 * <p>Keys are never renamed or removed without an entry in {@link ConfigMigration}, so no saved setting silently stops
 * working and no stray value is left behind.
 */
@ConfigGroup(FlippingPlugin.CONFIG_GROUP)
public interface FlippingConfig extends Config
{
	// ------------------------------------------------------------------ Slots

	@ConfigSection(
		name = "Slots",
		description = "The borders of the GE slots and when an offer counts as idle",
		position = 10
	)
	String slotsSection = "slotsSection";

	@ConfigItem(
		keyName = "tradeStagnationTime",
		name = "Idle after",
		description = "How long an offer can go without a fill before its slot counts as idle (slot status, idle chat line and notification)",
		section = slotsSection,
		position = 1
	)
	@Units(Units.MINUTES)
	default int tradeStagnationTime()
	{
		return 15;
	}

	@ConfigItem(
		keyName = "slotBordersEnabled",
		name = "Coloured slot borders",
		description = "Colour the border of GE offer slots based on how the offer compares with the wiki price",
		section = slotsSection,
		position = 3
	)
	default boolean slotBordersEnabled()
	{
		return true;
	}

	// ------------------------------------------------------------------ Sidebar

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

	// ------------------------------------------------------------------ Charts

	@ConfigSection(
		name = "Charts",
		description = "Price charts",
		position = 40
	)
	String chartsSection = "chartsSection";

	@ConfigItem(
		keyName = "quickLookupEnabled",
		name = "Quick lookup",
		description = "Show price history graph in quick lookup tooltips on GE slots",
		section = chartsSection,
		position = 1
	)
	default boolean quickLookupEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "offerPageChartEnabled",
		name = "Offer page charts",
		description = "Show price history graph on the GE offer page",
		section = chartsSection,
		position = 2
	)
	default boolean offerPageChartEnabled()
	{
		return true;
	}

	@ConfigItem(
		keyName = "priceGraphTimestep",
		name = "Time range",
		description = "Select the default time range for price graphs",
		section = chartsSection,
		position = 3
	)
	default Timestep priceGraphTimestep()
	{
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
	default boolean priceGraphFitToData()
	{
		return false;
	}

	// ------------------------------------------------------------------ Hotkeys & offer setup, In-game, Notifications (W11)

	@ConfigSection(
		name = "Hotkeys & offer setup",
		description = "The price/quantity chips on the GE offer screen and their hotkeys (keys are set in the sidebar's offer editor)",
		position = 50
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
		position = 60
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
		position = 70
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

	// ------------------------------------------------------------------ Privacy & sync

	@ConfigSection(
		name = "Privacy & sync",
		description = "Everything the plugin may send to or fetch from osrs.cloud. All off by default",
		position = 90
	)
	String privacySection = "privacySection";

	@ConfigItem(
		keyName = "syncTrades",
		name = "Sync trades with osrs.cloud",
		description = "While you are logged in to osrs.cloud, upload your trade history and keep it in sync with the site and"
			+ " your other computers. Turned on when you log in to osrs.cloud and agree to it",
		section = privacySection,
		position = 1
	)
	default boolean syncTrades()
	{
		return false;
	}

	@ConfigItem(
		keyName = PRICES_FROM_OSRS_CLOUD_KEY,
		name = "Prices from osrs.cloud",
		description = "While you are logged in to osrs.cloud, the item page reads prices and charts from osrs.cloud instead of"
			+ " the wiki. Off: the wiki only",
		section = privacySection,
		position = 2
	)
	default boolean pricesFromOsrsCloud()
	{
		return false;
	}

	@ConfigItem(
		keyName = OsrsCloudAccess.CONFIG_KEY,
		name = "Allow osrs.cloud requests without login",
		description = "Let the plugin make optional requests to osrs.cloud even when you are not logged in to osrs.cloud."
			+ " Off: only logged-in users make these requests; everyone else uses the data built into the plugin. (Recipe"
			+ " updates come from GitHub and don't depend on this setting)",
		section = privacySection,
		position = 3
	)
	default boolean allowOsrsCloudWithoutLogin()
	{
		return false;
	}

	@ConfigItem(
		keyName = SELF_CHECK_KEY,
		name = "Self-check report",
		description = "Once a day (and when a file problem is found), send an anonymous health report to osrs.cloud: checks"
			+ " passed/failed, load and save times, memory use and file repair counts. Never account names, items, prices"
			+ " or trades. \"Beta builds only\" sends it only from beta test builds",
		section = privacySection,
		position = 4
	)
	default SelfCheckMode selfCheckReport()
	{
		return SelfCheckMode.BETA_ONLY;
	}

	@ConfigItem(
		keyName = "donateHistory",
		name = "Donate anonymised history",
		description = "Allow sharing an anonymised copy of your history (no names, a random id instead of your account) to"
			+ " test new versions against. Nothing is uploaded automatically: use Data > Export my history and send the file",
		section = privacySection,
		position = 5
	)
	default boolean donateHistory()
	{
		return false;
	}

	@ConfigItem(
		keyName = "shareLiveSlots",
		name = "Share live GE slots with osrs.cloud",
		description = "While you are logged in to osrs.cloud, send your current Grand Exchange slots to osrs.cloud every few"
			+ " seconds so the site can show them live. Off: your slots are never sent to osrs.cloud",
		section = privacySection,
		position = 6
	)
	default boolean shareLiveSlots()
	{
		// on by default: live slots were sent to every logged-in osrs.cloud user before this setting existed
		return true;
	}

	// ------------------------------------------------------------------ osrs.cloud (advanced)

	@ConfigSection(
		name = "osrs.cloud (advanced)",
		description = "Server addresses, only change these for development",
		position = 100,
		closedByDefault = true
	)
	String osrsCloudAdvancedSection = "osrsCloudAdvancedSection";

	@ConfigItem(
		keyName = "siteUrl",
		name = "Site URL",
		description = "Base URL of the osrs.cloud site used for logging in, syncing trades and self-check reports."
			+ " Empty = the plugin's built-in address",
		section = osrsCloudAdvancedSection,
		position = 1
	)
	default String siteUrl()
	{
		// empty: RuneLite persists defaults, so the real host is resolved in code (OsrsCloudHosts, review M29)
		return "";
	}

	@ConfigItem(
		keyName = "convexUrl",
		name = "Live data URL",
		description = "Base URL of the osrs.cloud Convex deployment that receives your live GE slots."
			+ " Empty = the plugin's built-in address",
		section = osrsCloudAdvancedSection,
		position = 2
	)
	default String convexUrl()
	{
		return "";
	}

	/** FlippingConfig key of "Prices from osrs.cloud" (papi consent, read by the item page's price source selector). */
	String PRICES_FROM_OSRS_CLOUD_KEY = "pricesFromOsrsCloud";
	/** FlippingConfig key of "Self-check report". */
	String SELF_CHECK_KEY = "selfCheckReport";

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
