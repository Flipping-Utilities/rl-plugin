package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import net.runelite.client.util.Filepath;
import net.runelite.http.api.RuneLiteAPI;

/**
 * Child-JVM probe for {@link MigrationMemoryTest}: converts one corpus file (baseline, build, engine rebuild) in the
 * heap the parent gave it (with the old-stock answer when a 4th argument names one), then opens the engine again from the
 * journal. Prints one PROBE line.
 */
public final class MigrationProbe
{
	public static void main(String[] args) throws Exception
	{
		Path corpus = Paths.get(args[0]);
		String name = args[1];
		MigrationMode mode = MigrationMode.valueOf(args[2]);
		OldStock.Answer oldStock = args.length > 3 ? OldStock.Answer.valueOf(args[3]) : OldStock.Answer.LATER;
		Path root = Files.createTempDirectory("w3-probe-");
		Files.copy(corpus.resolve(name + ".json"), root.resolve(name + ".json"), StandardCopyOption.COPY_ATTRIBUTES);
		String hash = "4242";
		long t0 = System.currentTimeMillis();
		try (ProfileStore profile = new ProfileStore(Filepath.Unchecked.getRooted(root), StoreOptions.defaults()))
		{
			Migrator.Baseline base = Migrator.baseline(profile, name + ".json", RuneLiteAPI.GSON);
			long baseMs = System.currentTimeMillis() - t0;
			Migrator.migrate(profile, name + ".json", hash, name, "osrs", mode, Collections.emptyMap(), MigrationCorpusTest.CUTOVER,
				RuneLiteAPI.GSON, base, false, null, true, oldStock);
			base = null;
			System.gc();
			long t1 = System.currentTimeMillis();
			LedgerEngine engine = new LedgerEngine(new JournalLedgerStore(profile), LedgerEngine.Options.builder().inline(true).build());
			engine.open().join();
			long v2 = engine.totals(0, Long.MAX_VALUE, Collections.singleton(hash)).join().getTotal().getProfit();
			System.gc();
			Runtime rt = Runtime.getRuntime();
			long retained = rt.totalMemory() - rt.freeMemory();
			System.out.printf("PROBE %s %s%s baseline %d ms, total %d ms, open %d ms, v2 %d, retained after open %.1f MB, max heap %d MB%n",
				name, mode, oldStock == OldStock.Answer.LATER ? "" : " old stock " + oldStock, baseMs, System.currentTimeMillis() - t0, System.currentTimeMillis() - t1, v2, retained / 1048576.0,
				rt.maxMemory() / 1048576);
			engine.close();
		}
	}
}
