package com.flippingutilities.v2.settings;

import com.flippingutilities.FlippingConfig;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import net.runelite.client.config.ConfigItem;
import net.runelite.client.config.ConfigSection;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class ConfigMigrationTest
{
	static class MapStore implements ConfigMigration.Store
	{
		final Map<String, String> values = new HashMap<>();
		int writes;

		@Override
		public String get(String key)
		{
			return values.get(key);
		}

		@Override
		public void set(String key, String value)
		{
			writes++;
			values.put(key, value);
		}

		@Override
		public void unset(String key)
		{
			writes++;
			values.remove(key);
		}
	}

	@Test
	public void theOldSlotSwitchBecomesTwoSettingsOnce()
	{
		MapStore off = new MapStore();
		ConfigMigration.splitSlotSwitch(off, false);
		assertEquals("false", off.get("slotBordersEnabled"));
		assertEquals("false", off.get("quickLookupEnabled"));

		off.values.put("slotBordersEnabled", "true"); // turned on again in 2.0: it stays on
		ConfigMigration.splitSlotSwitch(off, false);
		assertEquals("true", off.get("slotBordersEnabled"));

		MapStore untouched = new MapStore();
		untouched.values.put("quickLookupEnabled", "false");
		ConfigMigration.splitSlotSwitch(untouched, null);
		assertNull(untouched.get("slotBordersEnabled"));
		assertEquals("false", untouched.get("quickLookupEnabled"));
	}

	@Test
	public void keepsTheKeysThePluginHubReleaseReads()
	{
		MapStore store = new MapStore();
		store.values.put("marginCheckLoss", "true");
		store.values.put("autoSaveEnabled", "true");
		store.values.put("autoSaveInterval", "5");
		store.values.put("showAutoSaveDisplay", "false");
		for (String key : ConfigMigration.REMOVED_IN_2_0)
		{
			store.values.putIfAbsent(key, "x");
		}
		store.values.put("slotBordersEnabled", "false");

		ConfigMigration.Result result = ConfigMigration.migrate(store);

		assertTrue(result.ran);
		// a 1.4.x client on the same profile still reads them: unset, its Auto-Save would go back to off
		for (String key : ConfigMigration.REMOVED_IN_2_0)
		{
			assertTrue(key, store.values.containsKey(key));
		}
		assertEquals("true", store.get("autoSaveEnabled"));
		assertEquals("kept settings are untouched", "false", store.get("slotBordersEnabled"));
		assertEquals(String.valueOf(ConfigMigration.CURRENT_VERSION), store.get(ConfigMigration.VERSION_KEY));
	}

	@Test
	public void removesLeftoversOfOlderReleases()
	{
		MapStore store = new MapStore();
		for (String key : ConfigMigration.REMOVED_EARLIER)
		{
			store.values.put(key, "x");
		}
		ConfigMigration.migrate(store);
		for (String key : ConfigMigration.REMOVED_EARLIER)
		{
			assertNull(key, store.get(key));
		}
	}

	@Test
	public void unsetsTheBetaKeysOfAVersion3Profile()
	{
		// a 2.0 beta profile that turned the hidden ledger sync on, or went back to the 1.x sidebar
		MapStore store = new MapStore();
		store.values.put(ConfigMigration.VERSION_KEY, "3");
		store.values.put("syncV2", "true");
		store.values.put("classicSidebar", "true");
		store.values.put("flipAlgorithm", "LEGACY");
		store.values.put("hybridCutoverAt", "1700000000000");
		store.values.put("syncTrades", "true");
		store.values.put("siteUrl", "http://localhost:3000");
		ConfigMigration.Result result = ConfigMigration.migrate(store);
		assertTrue(result.ran);
		assertNull("sync v2 follows Sync trades and the sign-in now", store.get("syncV2"));
		assertNull(store.get("classicSidebar"));
		assertNull(store.get("flipAlgorithm"));
		assertNull(store.get("hybridCutoverAt"));
		assertEquals("true", store.get("syncTrades"));
		assertEquals("a host the user typed is kept", "http://localhost:3000", store.get("siteUrl"));
		assertEquals(String.valueOf(ConfigMigration.CURRENT_VERSION), store.get(ConfigMigration.VERSION_KEY));
	}

	@Test
	public void unsetsTheLiveDataUrlOfAVersion4Profile()
	{
		MapStore store = new MapStore();
		store.values.put(ConfigMigration.VERSION_KEY, "4");
		store.values.put("convexUrl", "https://c.example.test");
		store.values.put("shareLiveSlots", "false");
		assertTrue(ConfigMigration.migrate(store).ran);
		assertNull("live slots go to the site now", store.get("convexUrl"));
		assertEquals("false", store.get("shareLiveSlots"));
		assertEquals(String.valueOf(ConfigMigration.CURRENT_VERSION), store.get(ConfigMigration.VERSION_KEY));
	}

	@Test
	public void renamedKeyCarriesAChosenValueOver()
	{
		MapStore store = new MapStore();
		store.values.put("priceGraphEnabled", "false");
		// RuneLite wrote the new key's default on first run: it was never chosen
		store.values.put("quickLookupEnabled", "true");

		ConfigMigration.Result result = ConfigMigration.migrate(store);

		assertEquals("false", store.get("quickLookupEnabled"));
		assertNull(store.get("priceGraphEnabled"));
		assertEquals("quickLookupEnabled", result.renamed.get("priceGraphEnabled"));
	}

	@Test
	public void renamedKeyIsCopiedWhenTheNewKeyIsUnset()
	{
		MapStore store = new MapStore();
		store.values.put("priceGraphEnabled", "false");
		ConfigMigration.migrate(store);
		assertEquals("false", store.get("quickLookupEnabled"));
	}

	@Test
	public void renameNeverOverwritesAValueChosenUnderTheNewName()
	{
		MapStore store = new MapStore();
		store.values.put("priceGraphEnabled", "true");
		store.values.put("quickLookupEnabled", "false");
		ConfigMigration.migrate(store);
		assertEquals("false", store.get("quickLookupEnabled"));
		assertNull("the old name is still cleaned up", store.get("priceGraphEnabled"));
	}

	@Test
	public void runsOnceAndIsIdempotent()
	{
		MapStore store = new MapStore();
		store.values.put("storageType", "json");
		ConfigMigration.migrate(store);
		int writes = store.writes;

		ConfigMigration.Result second = ConfigMigration.migrate(store);

		assertFalse(second.ran);
		assertEquals(writes, store.writes);
	}

	@Test
	public void freshProfileOnlyGetsTheVersion()
	{
		MapStore store = new MapStore();
		ConfigMigration.Result result = ConfigMigration.migrate(store);
		assertTrue(result.removed.isEmpty());
		assertTrue(result.renamed.isEmpty());
		assertEquals(1, store.values.size());
	}

	@Test
	public void unreadableVersionMigratesAgain()
	{
		MapStore store = new MapStore();
		store.values.put(ConfigMigration.VERSION_KEY, "garbage");
		store.values.put("storageType", "json");
		assertTrue(ConfigMigration.migrate(store).ran);
		assertNull(store.get("storageType"));
	}

	/** No retired key may still be declared by FlippingConfig, and every rename target must exist. */
	@Test
	public void retiredKeysAreNotInTheConfigAndRenameTargetsAre()
	{
		Map<String, Method> items = configItems();
		for (String key : ConfigMigration.retiredKeys())
		{
			assertFalse(key + " is retired but still in FlippingConfig", items.containsKey(key));
		}
		for (ConfigMigration.Rename r : ConfigMigration.RENAMED)
		{
			assertTrue(r.to + " must exist", items.containsKey(r.to));
		}
		assertTrue(items.containsKey(ConfigMigration.VERSION_KEY));
		Set<String> unique = new HashSet<>(ConfigMigration.retiredKeys());
		assertEquals("no duplicates", ConfigMigration.retiredKeys().size(), unique.size());
	}

	/** Every visible item sits in one of the planned sections. */
	@Test
	public void everyVisibleSettingIsInAPlannedSection() throws Exception
	{
		Map<String, String> sectionNames = new HashMap<>();
		for (java.lang.reflect.Field f : FlippingConfig.class.getFields())
		{
			ConfigSection s = f.getAnnotation(ConfigSection.class);
			if (s != null)
			{
				sectionNames.put((String) f.get(null), s.name());
			}
		}
		Set<String> planned = new HashSet<>(java.util.Arrays.asList("GE slots", "Offer screen", "Charts and clock",
			"Also in the game", "Chat messages", "Notifications"));
		assertEquals(planned, new HashSet<>(sectionNames.values()));
		for (Method m : configItems().values())
		{
			ConfigItem item = m.getAnnotation(ConfigItem.class);
			if (!item.hidden())
			{
				assertTrue(item.keyName() + " has no section", sectionNames.containsKey(item.section()));
			}
		}
	}

	private static Map<String, Method> configItems()
	{
		Map<String, Method> items = new HashMap<>();
		for (Method m : FlippingConfig.class.getMethods())
		{
			ConfigItem item = m.getAnnotation(ConfigItem.class);
			if (item != null)
			{
				items.put(item.keyName(), m);
			}
		}
		return items;
	}
}
