package com.flippingutilities.controller;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.*;

/**
 * A capitalisation-only RSN change used to write {@code Main Man.json} and then delete {@code main man.json}, which on
 * Windows/macOS is the same file. The data must survive on every file system.
 */
public class CaseOnlyRenameTest
{
	@Test
	public void caseOnlyRenameKeepsTheFile() throws Exception
	{
		Path dir = Files.createTempDirectory("rename-case-");
		FlippingPlugin plugin = new FlippingPlugin();
		plugin.tradePersister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		DataHandler data = new DataHandler(plugin);
		Map<String, AccountData> accounts = new HashMap<>();
		AccountData main = new AccountData();
		main.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "main man"));
		accounts.put("main man", main);
		Field f = DataHandler.class.getDeclaredField("accountSpecificData");
		f.setAccessible(true);
		f.set(data, accounts);
		plugin.tradePersister.writeToFile("main man", main);

		data.renameAccount("main man", "Main Man");

		// 2.0 owns the account files and the v1 file is frozen: a rename only changes 1.x's in-memory copy, so the
		// file keeps its old name and its data on every file system (case-sensitive or not)
		Path original = dir.resolve("main man.json");
		assertTrue("the history file survives a case-only rename", Files.exists(original));
		String json = new String(Files.readAllBytes(original), StandardCharsets.UTF_8);
		assertTrue("with its data", json.contains("4151"));
	}

	@Test
	public void sameFileTellsCaseInsensitiveNamesApart() throws Exception
	{
		Path dir = Files.createTempDirectory("rename-same-");
		Filepath root = Filepath.Unchecked.getRooted(dir);
		Files.write(dir.resolve("abc.json"), new byte[]{1});
		assertTrue(TradePersister.sameFile(root, "abc.json", "abc.json"));
		assertFalse(TradePersister.sameFile(root, "abc.json", "abd.json"));
		boolean caseInsensitive = Files.exists(dir.resolve("ABC.json"));
		assertEquals("one file under both names only where the file system ignores case", caseInsensitive,
			TradePersister.sameFile(root, "abc.json", "ABC.json"));
		if (!caseInsensitive)
		{
			Files.write(dir.resolve("ABC.json"), new byte[]{2});
			assertFalse("two real files", TradePersister.sameFile(root, "abc.json", "ABC.json"));
		}
	}
}
