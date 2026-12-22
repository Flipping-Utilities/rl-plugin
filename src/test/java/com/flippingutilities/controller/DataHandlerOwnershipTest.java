package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * WP1: 1.x never writes, renames or deletes an account file (2.0 records every account; the files are frozen). Its
 * loaded copies change in memory only; the accountwide file is still saved.
 */
public class DataHandlerOwnershipTest
{
	private Path dir;
	private DataHandler data;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("w3-owned-");
		FlippingPlugin plugin = new FlippingPlugin();
		plugin.gson = RuneLiteAPI.GSON;
		plugin.tradePersister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		data = new DataHandler(plugin);
		Map<String, AccountData> accounts = new HashMap<>();
		AccountData main = new AccountData();
		main.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "Main"));
		accounts.put("Main", main);
		set(data, "accountSpecificData", accounts);
		// the profile options own accountwide.json; no IO thread here, so they save inline
		data.installAccountWideData(data.readAccountWideData(plugin.tradePersister));
	}

	private byte[] file(String name) throws Exception
	{
		Path p = dir.resolve(name + ".json");
		return Files.exists(p) ? Files.readAllBytes(p) : new byte[0];
	}

	@Test
	public void aChangedAccountIsNeverSaved() throws Exception
	{
		data.getAccountData("Main").getTrades().add(new FlippingItem(560, "Death rune", 25000, "Main"));
		data.markDataAsHavingChanged("Main");
		data.storeData();
		data.storeDataLater();
		assertArrayEquals(new byte[0], file("Main"));
	}

	@Test
	public void theAccountwideFileIsStillSaved() throws Exception
	{
		data.markDataAsHavingChanged(FlippingPlugin.ACCOUNT_WIDE);
		data.storeData();
		assertTrue(file("accountwide").length > 0);
		assertFalse("its own save isn't taken in again", data.profileOptions().reloadIfChanged());
	}

	@Test
	public void aRenameMovesTheLoadedCopyOnly() throws Exception
	{
		Files.write(dir.resolve("Main.json"), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		byte[] before = file("Main");
		data.renameAccount("Main", "Main2");
		assertTrue(data.getCurrentAccounts().contains("Main2"));
		assertFalse(data.getCurrentAccounts().contains("Main"));
		assertArrayEquals("2.0 moves the file, not 1.x", before, file("Main"));
		assertArrayEquals(new byte[0], file("Main2"));
	}

	@Test
	public void aDeletedAccountKeepsItsFile() throws Exception
	{
		Files.write(dir.resolve("Main.json"), "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8));
		data.deleteAccount("Main");
		assertFalse(data.getCurrentAccounts().contains("Main"));
		assertTrue(Files.exists(dir.resolve("Main.json")));
	}

	private static void set(Object target, String name, Object value) throws Exception
	{
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}
}
