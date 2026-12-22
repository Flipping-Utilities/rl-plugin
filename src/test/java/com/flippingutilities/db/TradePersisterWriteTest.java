package com.flippingutilities.db;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Test;

import static org.junit.Assert.*;

/** Account file writes: atomic, and a failure never leaves a temporary file or a half-written account. */
public class TradePersisterWriteTest
{
	@Test
	public void aWrittenAccountLoadsBack() throws Exception
	{
		Path dir = Files.createTempDirectory("persister-write-");
		TradePersister persister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		AccountData data = new AccountData();
		data.getTrades().add(new FlippingItem(4151, "Abyssal whip", 70, "Main"));

		persister.writeToFile("Main", data);
		persister.writeToFile("Main", data);

		assertEquals(1, persister.loadAccount("Main").getTrades().size());
		try (Stream<Path> files = Files.list(dir))
		{
			assertFalse(files.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
		}
	}

	@Test
	public void aFailedWriteKeepsTheOldFileAndNoTemporaryFile() throws Exception
	{
		Path dir = Files.createTempDirectory("persister-fail-");
		TradePersister persister = new TradePersister(RuneLiteAPI.GSON, Filepath.Unchecked.getRooted(dir));
		Files.write(dir.resolve("Main.json"), "old".getBytes(StandardCharsets.UTF_8));
		try
		{
			// NaN isn't valid json: the serializer throws half way through the write
			persister.writeToFile("Main", new Broken());
			fail();
		}
		catch (RuntimeException expected)
		{
		}
		assertEquals("old", new String(Files.readAllBytes(dir.resolve("Main.json")), StandardCharsets.UTF_8));
		try (Stream<Path> files = Files.list(dir))
		{
			assertFalse(files.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
		}
	}

	@SuppressWarnings("unused")
	private static final class Broken
	{
		String before = "x";
		double value = Double.NaN;
	}
}
