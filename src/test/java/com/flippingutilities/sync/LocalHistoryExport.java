package com.flippingutilities.sync;

import com.flippingutilities.db.TradePersister;
import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.model.OfferEvent;
import com.google.gson.Gson;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.HashMap;
import java.util.Map;

/**
 * Opt-in one-off export of a local plugin data folder to contract trades (JSON lines), exactly as the sync backfill
 * would push them ({@link SyncEngine} collectOutbox + {@link TradeMapper#toTrade}). Skipped unless set:
 * <pre>
 * OSRSCLOUD_EXPORT_DIR=~/.runelite/plugin-data/flipping-utilities OSRSCLOUD_EXPORT_OUT=trades.jsonl
 * OSRSCLOUD_EXPORT_ACCOUNTS="A big flip=9272512625769451662;Pak hem=001" ./gradlew exportHistory
 * </pre>
 * Accounts missing from OSRSCLOUD_EXPORT_ACCOUNTS are not exported.
 */
public class LocalHistoryExport
{
	@Test
	public void export() throws Exception
	{
		String dir = System.getenv("OSRSCLOUD_EXPORT_DIR");
		String out = System.getenv("OSRSCLOUD_EXPORT_OUT");
		String accounts = System.getenv("OSRSCLOUD_EXPORT_ACCOUNTS");
		Assume.assumeTrue("set OSRSCLOUD_EXPORT_DIR, OSRSCLOUD_EXPORT_OUT and OSRSCLOUD_EXPORT_ACCOUNTS",
			dir != null && out != null && accounts != null);
		String game = System.getenv().getOrDefault("OSRSCLOUD_EXPORT_GAME", "osrs");

		Map<String, String> ids = new HashMap<>();
		for (String pair : accounts.split(";"))
		{
			int eq = pair.lastIndexOf('=');
			ids.put(pair.substring(0, eq), pair.substring(eq + 1));
		}

		Gson gson = RuneLiteAPI.GSON;
		Gson wire = gson.newBuilder().serializeNulls().create();
		TradePersister persister = new TradePersister(gson, Filepath.Unchecked.getRooted(Paths.get(dir)));
		Map<String, AccountData> all = persister.loadAllAccounts();
		Path outPath = Paths.get(out);
		try (BufferedWriter w = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8))
		{
			for (Map.Entry<String, AccountData> e : all.entrySet())
			{
				String accountId = ids.get(e.getKey());
				int exported = 0;
				int skipped = 0;
				for (FlippingItem item : e.getValue().getTrades())
				{
					item.hydrate(0);
					for (OfferEvent o : item.getHistory().getCompressedOfferEvents())
					{
						if (accountId == null || o.getUuid() == null
							|| (o.getCurrentQuantityInTrade() <= 0 && !o.isComplete()))
						{
							skipped++;
							continue;
						}
						Trade t = TradeMapper.toTrade(o, accountId, game);
						Map<String, Object> line = new HashMap<>();
						line.put("rsn", e.getKey());
						line.put("trade", t);
						w.write(wire.toJson(line));
						w.newLine();
						exported++;
					}
				}
				System.out.println(e.getKey() + " -> " + accountId + ": exported " + exported + ", skipped " + skipped);
			}
		}
	}
}
