package com.flippingutilities.controller;

import com.flippingutilities.model.OfferEvent;
import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import org.junit.Test;

import static org.junit.Assert.*;

/** What must not survive a plugin off/on (RuneLite keeps the plugin instance), and which settings rebuild the classic panels. */
public class PluginSessionTest
{
	@Test
	public void turningThePluginOffForgetsTheLogin() throws Exception
	{
		FlippingPlugin plugin = new FlippingPlugin();
		set(plugin, "currentlyLoggedInAccount", "Main");
		set(plugin, "previouslyLoggedIn", true);
		set(plugin, "dataReady", true);
		set(plugin, "loginInProgress", true);
		set(plugin, "ironmanLoggedIn", true);
		set(plugin, "accountCurrentlyViewed", "Main");
		plugin.getEventsReceivedBeforeFullLogin().add(new OfferEvent());

		plugin.resetSessionState();

		// a stale account would make the next start skip handleLogin, so 2.0 would never see the login and record nothing
		assertNull(plugin.getCurrentlyLoggedInAccount());
		assertFalse((boolean) get(plugin, "previouslyLoggedIn"));
		assertFalse("the next start loads its data before a login is handled", (boolean) get(plugin, "dataReady"));
		assertFalse((boolean) get(plugin, "loginInProgress"));
		assertFalse((boolean) get(plugin, "ironmanLoggedIn"));
		assertTrue(plugin.getEventsReceivedBeforeFullLogin().isEmpty());
		assertEquals(FlippingPlugin.ACCOUNT_WIDE, plugin.getAccountCurrentlyViewed());
	}

	@Test
	public void storageKeysAndHiddenPanelsDontRebuild()
	{
		Set<String> visible = new HashSet<>(Arrays.asList("classicSidebar", "flipAlgorithm", "slotTimersEnabled"));
		assertTrue(FlippingPlugin.rebuildsClassicPanels("flipAlgorithm", true, visible));
		assertTrue("turning the classic sidebar on rebuilds it once", FlippingPlugin.rebuildsClassicPanels("classicSidebar", true, visible));
		assertTrue("the hybrid cutover changes the numbers shown", FlippingPlugin.rebuildsClassicPanels("hybridCutoverAt", true, visible));
		assertFalse("hidden storage", FlippingPlugin.rebuildsClassicPanels("sidebarState", true, visible));
		assertFalse("undeclared storage", FlippingPlugin.rebuildsClassicPanels("unresolvedLastSeen", true, visible));
		assertFalse("2.0 sidebar users never rebuild the hidden panels", FlippingPlugin.rebuildsClassicPanels("flipAlgorithm", false, visible));
		assertFalse("the settings unknown, storage keys still don't",
			FlippingPlugin.rebuildsClassicPanels("sidebarState", true, null));
		assertTrue(FlippingPlugin.rebuildsClassicPanels("flipAlgorithm", true, null));
		assertFalse(FlippingPlugin.rebuildsClassicPanels("anything", true, Collections.emptySet()));
	}

	private static void set(Object target, String name, Object value) throws Exception
	{
		Field field = FlippingPlugin.class.getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}

	private static Object get(Object target, String name) throws Exception
	{
		Field field = FlippingPlugin.class.getDeclaredField(name);
		field.setAccessible(true);
		return field.get(target);
	}
}
