package com.flippingutilities.v2.storage;

import com.google.gson.JsonObject;
import java.nio.file.Paths;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.runelite.client.util.Filepath;

/**
 * Cold-start read timings in a fresh JVM (for {@link StorageTimingsTest}): open, the last 3 months holding trade data,
 * the most traded item's whole history, the whole journal. Args: gameRoot accountHash. Prints one JSON line.
 */
public final class TimingProbe
{
	private TimingProbe()
	{
	}

	public static void main(String[] args) throws Exception
	{
		Filepath root = Filepath.Unchecked.getRooted(Paths.get(args[0]));
		String hash = args[1];
		JsonObject out = new JsonObject();
		long t0 = System.nanoTime();
		try (ProfileStore p = new ProfileStore(root, StoreOptions.builder().fsync(false).build()))
		{
			AccountStore s = p.account(hash);
			s.tryAcquireLease();
			out.addProperty("openMs", ms(t0));

			// sealed months answer from index.json; the plain current month is scanned
			List<YearMonth> months = s.months();
			Map<Integer, Integer> perItem = new HashMap<>();
			List<YearMonth> data = new ArrayList<>();
			for (YearMonth m : months)
			{
				MonthIndex idx = s.indexOf(m);
				int lines = 0;
				for (Map.Entry<Integer, MonthIndex.ItemEntry> e : idx.items().entrySet())
				{
					if (e.getKey() != 0)
					{
						lines += e.getValue().lines();
						perItem.merge(e.getKey(), e.getValue().lines(), Integer::sum);
					}
				}
				if (lines > 0)
				{
					data.add(m);
				}
			}
			YearMonth to = data.get(data.size() - 1);
			YearMonth from = data.get(Math.max(0, data.size() - 3));
			int top = perItem.entrySet().stream().max(Map.Entry.comparingByValue()).get().getKey();

			long t1 = System.nanoTime();
			int[] n = {0};
			s.loadMonths(from, to, e -> n[0]++);
			out.addProperty("last3From", from.toString());
			out.addProperty("last3To", to.toString());
			out.addProperty("last3Lines", n[0]);
			out.addProperty("last3Ms", ms(t1));

			long t2 = System.nanoTime();
			int[] k = {0};
			s.loadItem(top, e -> k[0]++);
			out.addProperty("topItem", top);
			out.addProperty("topItemLines", k[0]);
			out.addProperty("topItemMs", ms(t2));

			long t3 = System.nanoTime();
			int[] all = {0};
			s.loadAll(e -> all[0]++);
			out.addProperty("allLines", all[0]);
			out.addProperty("allMs", ms(t3));
			out.addProperty("corruption", s.health().corruptionEvents());
		}
		System.out.println("PROBE " + out);
	}

	private static long ms(long since)
	{
		return (System.nanoTime() - since) / 1_000_000;
	}
}
