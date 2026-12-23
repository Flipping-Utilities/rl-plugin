package com.flippingutilities.v2.runtime;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.junit.Test;
import static org.junit.Assert.*;

/** A player starts the client with one closed month damaged: 2.0 opens, records, and loses nothing once the month is back. */
public class DamagedMonthStartTest extends MultiClientFixture
{
	@Test
	public void aStartWithADamagedMonth() throws Exception
	{
		String name = seed(714, 60, "9501");
		Client w = client();
		awaitUpgraded(w, name);
		int before = view(w.rt).length();
		int trades = filled(w.rt, "9501").size();
		close(w);
		Path dir = root.resolve("accounts").resolve("9501");
		List<Path> months;
		try (Stream<Path> s = Files.list(dir))
		{
			months = s.filter(p -> p.getFileName().toString().endsWith(".col")).sorted().collect(Collectors.toList());
		}
		List<String> failed = new ArrayList<>();
		for (boolean derived : new boolean[]{true, false})
		{
			for (String damage : new String[]{"flip", "cut", "garbage", "zero", "zerohead"})
			{
				for (Path month : new Path[]{months.get(0), months.get(months.size() - 1)})
				{
					byte[] good = Files.readAllBytes(month);
					byte[] lots = Files.readAllBytes(dir.resolve("lots.json.gz"));
					byte[] b = good.clone();
					switch (damage)
					{
						case "flip": b[b.length / 2] ^= 1; break;
						case "cut": b = Arrays.copyOf(b, b.length / 2); break;
						case "garbage": Arrays.fill(b, (byte) 0x55); break;
						case "zero": Arrays.fill(b, (byte) 0); break;
						default: Arrays.fill(b, 0, Math.min(b.length, b.length / 2), (byte) 0);
					}
					Files.write(month, b);
					if (!derived)
					{
						Files.delete(dir.resolve("lots.json.gz"));
					}
					String what = damage + " " + month.getFileName() + " derived=" + derived;
					String got;
					Client c = null;
					try
					{
						c = client();
						Client d = c;
						got = "open=" + c.rt.upgraded("9501") + " accounts=" + c.rt.upgradedAccounts() + " view=" + view(c.rt).length() + "/" + before;
						try
						{
							got += " trades=" + filled(d.rt, "9501").size() + "/" + trades;
						}
						catch (RuntimeException e)
						{
							got += " reading the history THROWS " + root(e);
						}
						d.rt.observe("9501", trade("new-" + damage + derived + month.getFileName(), true, 3, 300, now.get()), now.get(), now.get(),
							com.flippingutilities.v2.model.Quality.LIVE);
						d.rt.read(() -> null).join();
					}
					catch (Throwable e)
					{
						got = "START THROWS " + root(e);
					}
					if (got.contains("THROWS") || got.contains("open=false"))
					{
						failed.add(what);
					}
					if (c != null)
					{
						try
						{
							close(c);
						}
						catch (RuntimeException e)
						{
							c.gone = true;
						}
					}
					Files.write(month, good);
					Files.write(dir.resolve("lots.json.gz"), lots);
				}
			}
		}
		assertEquals(new ArrayList<>(), failed);
	}

	/** What the engine writes into the history while a month is damaged, and whether it matters once the month is back. */
	@Test
	public void whatADamagedMonthMakesTheEngineWrite() throws Exception
	{
		String name = seed(714, 60, "9501");
		Client w = client();
		awaitUpgraded(w, name);
		String before = view(w.rt);
		close(w);
		Path dir = root.resolve("accounts").resolve("9501");
		Path month;
		try (Stream<Path> s = Files.list(dir))
		{
			month = s.filter(p -> p.getFileName().toString().endsWith(".col")).sorted().skip(6).findFirst().get();
		}
		byte[] good = Files.readAllBytes(month);
		byte[] b = good.clone();
		b[b.length / 2] ^= 1;
		long[] n0 = kinds(dir);
		Files.write(month, b);
		Files.delete(dir.resolve("lots.json.gz"));
		Client c = client();
		c.rt.read(() -> null).join();
		close(c);
		long[] n1 = kinds(dir);
		assertTrue("no transaction is written over again", n1[0] <= n0[0]);
		assertEquals("and none is voided", n0[1], n1[1]);
		Files.write(month, good);
		Files.delete(dir.resolve("lots.json.gz"));
		Client d = client();
		d.rt.read(() -> null).join();
		assertEquals("nothing is lost once the month is back", before, view(d.rt));
	}

	private long[] kinds(Path dir) throws Exception
	{
		long[] n = {0, 0};
		try (com.flippingutilities.v2.storage.ProfileStore p = new com.flippingutilities.v2.storage.ProfileStore(
			net.runelite.client.util.Filepath.Unchecked.getRooted(root), com.flippingutilities.v2.storage.StoreOptions.builder().fsync(false).clock(now::get).build()))
		{
			p.account("9501").loadAll(e ->
			{
				n[0] += e.getRecord() instanceof com.flippingutilities.v2.model.TransactionRecord ? 1 : 0;
				n[1] += e.getRecord() instanceof com.flippingutilities.v2.model.VoidRecord ? 1 : 0;
			});
		}
		return n;
	}

	private static String root(Throwable e)
	{
		while (e.getCause() != null)
		{
			e = e.getCause();
		}
		return e.toString();
	}
}
