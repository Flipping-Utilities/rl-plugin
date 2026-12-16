package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import net.runelite.client.util.Filepath;

/**
 * Converts one v1 file into an account journal in the chosen mode (W1 converter + {@link MigrationBuild}) and records
 * the choice in {@code account.json} ({@code migration}: mode, cutover, v1 all time, what the build did). The v1 file
 * is only read (twice, SHA-256 checked); a file that changes meanwhile fails the run and nothing is swapped in.
 * <p>
 * Runs on the ledger thread; the engine is told afterwards (reopen or rebuild of the account).
 */
@Slf4j
public final class Migrator
{
	/** Section keys W3 adds to {@code account.json} → {@code migration} (W1 owns state/convertedAt/report). */
	public static final String MODE = "mode";
	public static final String CUTOVER = "cutover";
	public static final String V1_ALL_TIME = "v1AllTime";
	public static final String V2_ALL_TIME = "v2AllTime";
	public static final String ORDERS = "orders";
	public static final String LARGE = "large";
	public static final String BUILD = "build";
	public static final String OLDER = "olderThan2";
	public static final String AUTO = "auto";

	public static final class Outcome
	{
		public final ConversionReport report;
		public final MigrationBuild.Summary build;
		public final V1Baseline.Result baseline;
		public final long millis;

		Outcome(ConversionReport report, MigrationBuild.Summary build, V1Baseline.Result baseline, long millis)
		{
			this.report = report;
			this.build = build;
			this.baseline = baseline;
			this.millis = millis;
		}
	}

	private Migrator()
	{
	}

	/** A v1 file's numbers, computed once while the file is loaded (it is then dropped: large files are big). */
	@lombok.Value
	public static class Baseline
	{
		V1Baseline.Result result;
		/** SHA-256 of the file the numbers were computed on. */
		String sha;
		long computedAt;
		/** What the header showed for the last 90 and 30 days at {@link #computedAt}. */
		long last90;
		long last30;
	}

	public static final long DAY_MS = 86_400_000L;

	/** Loads and computes the v1 baseline of a file at the profile's game root, with the file's SHA-256 at that time. */
	public static Baseline baseline(ProfileStore profile, String v1File, Gson gson) throws IOException
	{
		Filepath f = profile.gameRoot().joinSegment(v1File);
		String sha = V1Converter.sha256(f);
		AccountData data = V1Baseline.load(f, gson);
		long now = profile.options().now();
		return new Baseline(V1Baseline.compute(data), sha, now, V1Baseline.periodTotal(data, now - 90 * DAY_MS),
			V1Baseline.periodTotal(data, now - 30 * DAY_MS));
	}

	/**
	 * @param baseline the file's baseline and the SHA-256 it was computed on (null: computed here)
	 * @param auto true for the silent small-history path (banner, no wizard)
	 */
	public static Outcome migrate(ProfileStore profile, String v1File, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto) throws IOException
	{
		return migrate(profile, v1File, hash, displayName, game, mode, carryIn, cutover, gson, baseline, auto, null);
	}

	/** @param progress told the offers converted so far (from the converter's thread), or null */
	public static Outcome migrate(ProfileStore profile, String v1File, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress) throws IOException
	{
		long started = System.currentTimeMillis();
		if (baseline == null)
		{
			baseline = baseline(profile, v1File, gson);
		}
		V1Baseline.Result b = baseline.getResult();
		MigrationBuild build = new MigrationBuild(mode, b, cutover, carryIn);
		build.setProgress(progress);
		ConversionReport report = V1Converter.convert(profile, v1File, hash, displayName, game, build);
		AccountStore store = profile.account(hash);
		if (!report.sha256.equals(baseline.getSha()))
		{
			// the numbers were computed on another version of the file: don't leave a journal behind them
			profile.closeAccount(hash);
			Filepath dir = profile.accountsDir().joinSegment(hash);
			dir.moveTo(profile.accountsDir().joinSegment(hash + ".stale-" + profile.options().now()));
			throw new IOException("the v1 file changed during the upgrade; try again");
		}
		if (!store.holdsLease() && !store.tryAcquireLease())
		{
			throw new IOException("another client holds account " + hash + "; its upgrade runs there");
		}
		JsonObject m = store.state().section("migration");
		m.addProperty(MODE, mode.wire());
		m.addProperty(CUTOVER, cutover);
		m.addProperty(V1_ALL_TIME, b.getAllTime());
		m.addProperty(ORDERS, b.getOrders());
		m.addProperty(AUTO, auto);
		MigrationBuild.Summary s = build.summary();
		JsonObject bj = new JsonObject();
		bj.addProperty("legacyFlips", s.legacyFlips);
		bj.addProperty("legacyNumbersOnly", s.legacyNumbersOnly);
		bj.addProperty("legacyRecipes", s.legacyRecipes);
		bj.addProperty("legacyProfit", s.legacyProfit);
		bj.addProperty("recipeDecisions", s.recipeDecisions);
		bj.addProperty("recipeFlipsSkipped", s.recipeFlipsSkipped);
		bj.addProperty("closes", s.closes);
		bj.addProperty("moves", s.moves);
		bj.addProperty("invalid", s.invalid);
		m.add(BUILD, bj);
		JsonArray older = new JsonArray();
		for (Map.Entry<Integer, long[]> e : s.olderThan2.entrySet())
		{
			JsonArray row = new JsonArray();
			row.add(e.getKey());
			row.add(e.getValue()[0]);
			row.add(e.getValue()[1]);
			older.add(row);
		}
		if (older.size() > 0)
		{
			m.add(OLDER, older);
		}
		store.saveState();
		long ms = System.currentTimeMillis() - started;
		log.info("migrated {} ({}) as {} in {} ms", v1File, hash, mode.wire(), ms);
		return new Outcome(report, s, b, ms);
	}
}
