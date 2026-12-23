package com.flippingutilities.controller;

import java.lang.reflect.Field;
import org.junit.Test;

import static org.junit.Assert.*;

/** What must not survive a plugin off/on (RuneLite keeps the plugin instance). */
public class PluginSessionTest
{
	@Test
	public void turningThePluginOffForgetsTheLogin() throws Exception
	{
		FlippingPlugin plugin = new FlippingPlugin();
		set(plugin, "currentlyLoggedInAccount", "Main");
		set(plugin, "previouslyLoggedIn", true);
		set(plugin, "started", true);
		set(plugin, "hardcoreFolder", true);
		set(plugin, "ironmanLoggedIn", true);

		plugin.resetSessionState();

		// a stale account would make the next start skip handleLogin, so 2.0 would never see the login and record nothing
		assertNull(plugin.getCurrentlyLoggedInAccount());
		assertFalse((boolean) get(plugin, "previouslyLoggedIn"));
		assertFalse("the next start runs its jobs before a login is handled", (boolean) get(plugin, "started"));
		assertFalse("the next start opens the folder of the world it is on", (boolean) get(plugin, "hardcoreFolder"));
		assertFalse((boolean) get(plugin, "ironmanLoggedIn"));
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
