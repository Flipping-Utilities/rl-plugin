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

/** W3: once 2.0 holds an account's v1 file, 1.x never saves over it; giving it back restores 1.x's saves. */
public class DataHandlerOwnershipTest
{
	private Path dir;
	private DataHandler data;

	@Before
	public void setUp() throws Exception
	{
		dir = Files.createTempDirectory("w3-owned-");
		FlippingPlugin plugin = new FlippingPlugin();
		plugin.tradePersister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		data = new DataHandler(plugin);
		Map<String, AccountData> accounts = new HashMap<>();
		AccountData main = new AccountData();
		main.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "Main"));
		accounts.put("Main", main);
		set(data, "accountSpecificData", accounts);
	}

	private byte[] file(String name) throws Exception
	{
		Path p = dir.resolve(name + ".json");
		return Files.exists(p) ? Files.readAllBytes(p) : new byte[0];
	}

	@Test
	public void handOverSavesPendingChangesThenStopsSaving() throws Exception
	{
		data.markDataAsHavingChanged("Main");
		data.handOver("Main");
		byte[] handedOver = file("Main");
		assertTrue("1.x's unsaved change is saved before 2.0 takes the file", handedOver.length > 0);

		data.markDataAsHavingChanged("Main");
		data.storeData();
		assertArrayEquals("1.x doesn't save a file 2.0 holds", handedOver, file("Main"));
	}

	@Test
	public void handOverOfAnAccountNotLoadedWritesNothing() throws Exception
	{
		data.handOver("Ghost");
		assertArrayEquals(new byte[0], file("Ghost"));
		assertTrue(data.isOwnedBy2("Ghost"));
	}

	@Test
	public void aFailedUpgradeGivesBackAndOneSaveFollows() throws Exception
	{
		data.handOver("Main");
		data.giveBack("Main", true);
		assertFalse(data.isOwnedBy2("Main"));
		data.storeData();
		assertTrue("1.x's copy (the newest) is saved", file("Main").length > 0);
	}

	@Test
	public void givingBackForAReloadDropsThePendingSave() throws Exception
	{
		data.handOver("Main");
		data.markDataAsHavingChanged("Main");
		data.giveBackAll();
		data.storeData();
		assertArrayEquals("nothing older than 2.0's file is written", new byte[0], file("Main"));
	}

	@Test
	public void aRenameOfAHeldAccountLeavesTheFilesToTwoPointO() throws Exception
	{
		data.handOver("Main");
		assertTrue(data.renameOwnedAccount("Main", "Main2"));
		assertTrue(data.isOwnedBy2("Main") && data.isOwnedBy2("Main2"));
		data.markDataAsHavingChanged("Main2");
		data.storeData();
		assertArrayEquals(new byte[0], file("Main2"));

		// 2.0 couldn't move the file: 1.x saves its copy under the new name, the old file stays
		data.renameDone("Main", "Main2", false);
		data.storeData();
		assertTrue(file("Main2").length > 0);
		assertFalse(data.isOwnedBy2("Main"));
	}

	@Test
	public void twoPointOsOwnWriteIsNotReloaded()
	{
		data.expectWriteBy2("Main");
		assertTrue(data.wasWrittenBy2("Main"));
		assertFalse("once", data.wasWrittenBy2("Main"));
	}

	private static void set(Object target, String name, Object value) throws Exception
	{
		Field field = target.getClass().getDeclaredField(name);
		field.setAccessible(true);
		field.set(target, value);
	}
}
