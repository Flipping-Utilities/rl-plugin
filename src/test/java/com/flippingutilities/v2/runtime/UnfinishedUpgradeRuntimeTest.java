package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.Migrator;
import com.flippingutilities.v2.storage.AccountStore;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import org.junit.Test;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Review recheck N3 at start: the journal an unfinished upgrade left is set aside, never adopted as an upgraded
 * account (its v1 file is upgraded again), and a folder an interrupted repartition left aside is put back.
 */
public class UnfinishedUpgradeRuntimeTest extends RuntimeFixture
{
	void upgraded(String hash) throws Exception
	{
		seed("Pak hem");
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		rt.onLogin(hash, "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
	}

	void stop()
	{
		rt.close();
		rt = null;
	}

	List<String> accounts()
	{
		File[] files = root.resolve("accounts").toFile().listFiles();
		return files == null ? Arrays.asList()
			: Arrays.stream(files).map(File::getName).filter(n -> !n.endsWith(".lock")).sorted().collect(Collectors.toList());
	}

	@SuppressWarnings("deprecation")
	@Test
	public void anUnfinishedUpgradeIsSetAsideAtStart() throws Exception
	{
		upgraded("777");
		Path state = root.resolve("accounts").resolve("777").resolve(AccountStore.STATE_FILE);
		JsonObject o = new JsonParser().parse(new String(Files.readAllBytes(state), StandardCharsets.UTF_8)).getAsJsonObject();
		assertFalse("a finished upgrade isn't pending", o.getAsJsonObject("migration").has(Migrator.PENDING));
		stop();

		// as if the client had stopped between the conversion and the runtime taking the account in
		o.getAsJsonObject("migration").addProperty(Migrator.PENDING, true);
		for (String name : new String[]{AccountStore.STATE_FILE, AccountStore.STATE_BACKUP})
		{
			Files.write(state.resolveSibling(name), o.toString().getBytes(StandardCharsets.UTF_8));
		}
		start();
		await("Pak hem.json", x -> x.getState() == MigrationStatus.State.WAITING);
		List<String> names = accounts();
		assertFalse(names.toString(), names.contains("777"));
		assertTrue(names.toString(), names.stream().anyMatch(n -> n.startsWith("777.failed-")));
		rt.onLogin("777", "Pak hem", now);
		await("Pak hem.json", MigrationStatus::isUpgraded);
		assertTrue(accounts().contains("777"));
	}

	@Test
	public void aFolderLeftAsideByARepartitionIsPutBack() throws Exception
	{
		upgraded("778");
		stop();
		Path accounts = root.resolve("accounts");
		Files.move(accounts.resolve("778"), accounts.resolve("778.repartitioned-1"));
		start();
		await("Pak hem.json", MigrationStatus::isUpgraded);
		List<String> names = accounts();
		assertTrue(names.toString(), names.contains("778"));
		assertFalse(names.toString(), names.stream().anyMatch(n -> n.contains(".repartitioned-")));
	}
}
