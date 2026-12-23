package com.flippingutilities.v2.settings;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Migrates the saved RuneLite settings (config group {@code flipping}) to the current layout, once per profile, before
 * anything reads them. Pure apart from the {@link Store} it is given, so it is tested on its own.
 *
 * <ul>
 *     <li><b>Removed keys</b> are unset, so nobody keeps stray values: leftovers of older releases that were never
 *     cleaned up. The 2.0 removals (margin checks, Auto-Save, the 1.x screens) stay while the Plugin Hub release, which reads them, may
 *     share the profile.</li>
 *     <li><b>Renamed keys</b> carry their value to the new key, so no saved setting silently stops working. RuneLite
 *     writes every default to the profile on first run, so a new key holding its default counts as never chosen and
 *     takes the old value.</li>
 * </ul>
 *
 * <p>Add an entry here whenever a {@code FlippingConfig} key is renamed or removed, and bump {@link #CURRENT_VERSION}.
 */
public final class ConfigMigration
{
	/** Hidden FlippingConfig key holding the version of the saved settings. */
	public static final String VERSION_KEY = "configVersion";
	public static final int CURRENT_VERSION = 6;
	static final String SLOT_SWITCH_SPLIT = "slotSwitchSplit";

	/** Where the settings live: RuneLite's ConfigManager in the plugin, a map in tests. */
	public interface Store
	{
		/** The saved string value, or null when unset. */
		String get(String key);

		void set(String key, String value);

		void unset(String key);
	}

	/** A renamed key: {@code from}'s value moves to {@code to} unless {@code to} was chosen by the user. */
	public static final class Rename
	{
		public final String from;
		public final String to;
		/** {@code to}'s default, as RuneLite stores it ("true", "15"...). */
		public final String toDefault;

		Rename(String from, String to, String toDefault)
		{
			this.from = from;
			this.to = to;
			this.toDefault = toDefault;
		}
	}

	/**
	 * Keys 2.0 no longer reads (W9 A2: margin checks are gone, journals save on every event; the 1.x screens are gone) and
	 * leaves in place: the Plugin Hub release (1.4.x) reads them from the same profile, and unsetting them would reset it
	 * (docs/v2/multi-client.md, "Other plugin versions on the profile"). Removed once 2.0 is the release.
	 */
	public static final List<String> REMOVED_IN_2_0 = Collections.unmodifiableList(Arrays.asList(
		"marginCheckLoss",
		"autoSaveEnabled",
		"autoSaveInterval",
		"showAutoSaveDisplay",
		// 1.x's sidebar, slot timers and recipe screens
		"verboseView",
		"remainingGELimitProfit",
		"roiGradientMax",
		"slotTimersEnabled",
		"slotTimerBuyTextColor",
		"slotTimerSellTextColor",
		"includeNotedItems",
		"includeUntradeableItems",
		"defaultRecipeSort",
		"defaultRecipeSortDirection"
	));

	/**
	 * Versions 3 to 6: keys of the 2.0 betas that the release no longer has. None was ever in a Plugin Hub release, so they are
	 * unset. {@code syncV2}: sync v2 runs whenever "Sync trades" is on and the user is signed in. {@code classicSidebar},
	 * {@code flipAlgorithm} and {@code hybridCutoverAt}: the 1.x sidebar and its flip calculations are gone; an account's
	 * own cutover is in its history. {@code convexUrl}: the live slots go to the site ({@code siteUrl}) like the trades; the
	 * Convex host they went to is gone. {@code allowOsrsCloudWithoutLogin}: every request it was about needs a login anyway.
	 */
	public static final List<String> REMOVED_IN_2_0_BETAS = Collections.unmodifiableList(Arrays.asList(
		"syncV2",
		"classicSidebar",
		"flipAlgorithm",
		"hybridCutoverAt",
		"convexUrl",
		"allowOsrsCloudWithoutLogin"
	));

	/** Keys removed by earlier releases without a cleanup (from the FlippingConfig history on master). */
	public static final List<String> REMOVED_EARLIER = Collections.unmodifiableList(Arrays.asList(
		"autoFreezeMargin",
		"outOfDateWarning",
		"storeTradeHistory",
		"favoriteSearchCode",
		"multiAccTracking",
		"showTax",
		"subInfoFont",
		"test",
		"wikiAutoRefresh",
		"dataSource",
		"storageType",
		"sqliteMaintenance"
	));

	/**
	 * Renamed keys. {@code priceGraphEnabled} became {@code quickLookupEnabled} when the offer page charts arrived
	 * (a004b289) without a migration, so users who had turned the quick look chart off got it back.
	 */
	public static final List<Rename> RENAMED = Collections.unmodifiableList(Collections.singletonList(
		new Rename("priceGraphEnabled", "quickLookupEnabled", "true")
	));

	/**
	 * Version 2: the osrs.cloud host setting defaults to empty (resolved by {@code OsrsCloudHosts}); a profile holding
	 * exactly the old default (RuneLite wrote it on first run) is unset, so a later host change reaches it. A value the
	 * user typed is kept.
	 */
	public static final Map<String, String> PERSISTED_HOST_DEFAULTS;

	static
	{
		Map<String, String> m = new LinkedHashMap<>();
		m.put("siteUrl", "https://beta.osrs.cloud");
		PERSISTED_HOST_DEFAULTS = Collections.unmodifiableMap(m);
	}

	/** What a run changed, for the log and tests. */
	public static final class Result
	{
		public final Map<String, String> renamed = new LinkedHashMap<>();
		public final Set<String> removed = new LinkedHashSet<>();
		public boolean ran;

		@Override
		public String toString()
		{
			return ran ? "renamed " + renamed + ", removed " + removed : "up to date";
		}
	}

	private ConfigMigration()
	{
	}

	/** Every key the migration unsets (earlier releases' leftovers plus the old names of renamed ones). */
	public static List<String> retiredKeys()
	{
		List<String> keys = new ArrayList<>(REMOVED_EARLIER);
		keys.addAll(REMOVED_IN_2_0_BETAS);
		for (Rename r : RENAMED)
		{
			keys.add(r.from);
		}
		return keys;
	}

	/** Runs the migration if the saved settings are older than {@link #CURRENT_VERSION}. Idempotent. */
	public static Result migrate(Store store)
	{
		Result result = new Result();
		if (savedVersion(store) >= CURRENT_VERSION)
		{
			return result;
		}
		result.ran = true;
		for (Rename r : RENAMED)
		{
			String old = store.get(r.from);
			if (old == null)
			{
				continue;
			}
			String current = store.get(r.to);
			if (current == null || Objects.equals(current, r.toDefault))
			{
				if (!Objects.equals(old, current))
				{
					store.set(r.to, old);
				}
				result.renamed.put(r.from, r.to);
			}
		}
		for (String key : retiredKeys())
		{
			if (store.get(key) != null)
			{
				store.unset(key);
				result.removed.add(key);
			}
		}
		for (Map.Entry<String, String> e : PERSISTED_HOST_DEFAULTS.entrySet())
		{
			String v = store.get(e.getKey());
			if (v != null && (v.trim().isEmpty() || trimSlash(v.trim()).equals(e.getValue())))
			{
				store.unset(e.getKey());
				result.removed.add(e.getKey());
			}
		}
		store.set(VERSION_KEY, String.valueOf(CURRENT_VERSION));
		return result;
	}

	/**
	 * 1.x turned the borders and the chart of the GE slots off with one switch, kept with the profile's options instead of the
	 * settings. They have a setting each now: whoever had them off keeps them off. Once per profile; the switch itself stays, a
	 * 1.x client may read it.
	 *
	 * @param enhancedSlots the switch, null when it was never touched
	 */
	public static void splitSlotSwitch(Store store, Boolean enhancedSlots)
	{
		if (store.get(SLOT_SWITCH_SPLIT) != null)
		{
			return;
		}
		store.set(SLOT_SWITCH_SPLIT, "true");
		if (Boolean.FALSE.equals(enhancedSlots))
		{
			store.set("slotBordersEnabled", "false");
			store.set("quickLookupEnabled", "false");
		}
	}

	private static String trimSlash(String s)
	{
		return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
	}

	static int savedVersion(Store store)
	{
		String v = store.get(VERSION_KEY);
		if (v == null)
		{
			return 0;
		}
		try
		{
			return Integer.parseInt(v.trim());
		}
		catch (NumberFormatException e)
		{
			return 0;
		}
	}
}
