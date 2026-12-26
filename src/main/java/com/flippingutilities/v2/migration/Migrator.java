package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.v2.ledger.DerivedState;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.LedgerEngine;
import com.flippingutilities.v2.ledger.LedgerStore;
import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.storage.AccountLock;
import com.flippingutilities.v2.storage.AccountState;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.Dirs;
import com.flippingutilities.v2.storage.JournalEntry;
import com.flippingutilities.v2.storage.JournalLedgerStore;
import com.flippingutilities.v2.storage.JournalLines;
import com.flippingutilities.v2.storage.NotInPlaceException;
import com.flippingutilities.v2.storage.Repartition;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Source;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.time.YearMonth;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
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
	/** The wizard's answer for items bought over a year ago never sold ({@link OldStock}), and how many items it wrote. */
	public static final String OLD_STOCK = "oldStock";
	public static final String OLD_STOCK_ITEMS = "oldStockItems";
	public static final String OLD_STOCK_MS = "oldStockMs";
	/**
	 * Set by {@link #migrate} on the converted account and removed by the runtime once the engine took the account in:
	 * an account folder still carrying it is what a failed upgrade left (review recheck N3), never an upgraded account.
	 */
	public static final String PENDING = "pending";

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
		/** The v1 file's session, for the live tracker ({@link LiveSeed}). */
		com.flippingutilities.v2.live.SessionState liveSeed;
		/** When the file's first offer was, epoch ms; 0 when it has none. */
		long since;
		/** When its last one was, 0 when it has none. */
		long until;
		/** The same numbers as they were at {@link #upTo}: without what 1.x, or 2.0 into its file, saved since. */
		V1Baseline.Result before;
		/** The upgrade, or right after the file's last trade when that was earlier, epoch ms. */
		long upTo;
		/** The orders that went on since, as the upgrade read them, by offer id. */
		Map<String, MigrationBuild.Then> then;
		/** Orders 2.0 has the exact price of, and the file only an estimate, by offer id. */
		Map<String, MigrationBuild.Then> exact;
		/** The all-time profit of the file the account took over alone, when it has one of its own too; else null. */
		Long claimedAllTime;
		/** {@link #result}, but its recipe flips have their orders that the file lacks now, as the upgrade read them. */
		V1Baseline.Result recalculated;
		/** The recipe flips of the journal that the file doesn't have any more. */
		List<KeptRecipe> kept;
		/** What was closed of the account's old stock before. */
		@lombok.With
		MigrationBuild.Closings closings;
	}

	/** {@code migration} key: {@link Baseline#kept}, for the next rebuild. */
	public static final String RECIPES = "recipes";

	/** {@code migration} key: ids of orders from before the upgrade that 1.x only saved after it ({@link MigrationBuild.Then#NOT_YET}). */
	public static final String CAME_LATER = "cameLater";
	/** {@code migration} key: ids of orders the upgrade read that the clock had dated after it ({@link MigrationBuild.Then#AHEAD}). */
	public static final String AHEAD = "ahead";
	/**
	 * {@code migration} key: where the lines read from the 1.x file end in each month of the journal. What comes after them is from elsewhere,
	 * whatever its time: another PC's orders by sync, an import, or what a rebuild carried over.
	 */
	public static final String OF_FILE = "ofFile";
	/** {@code migration} key: ids of orders an upgrade read that weren't in the file any more at a rebuild ({@link MigrationBuild.Then}). */
	public static final String DROPPED = "dropped";
	/** {@code migration} key: true = to be calculated once more in {@link #MODE}, the site's, which this PC's upgrade wasn't in. */
	public static final String SITE_WAY = "siteWay";
	/** {@code migration} key: {@link MigrationStatus.Both}, {@code [1.x, 2.0]}. */
	public static final String BOTH = "both";

	public static final long DAY_MS = 86_400_000L;

	/** {@code migration} key: when 1.x's backup was saved that this history was read from, because the 1.x file was damaged. */
	public static final String FROM_BACKUP = "fromBackup";

	/** Loads and computes the v1 baseline of a file at the profile's game root, with the file's SHA-256 at that time. */
	public static Baseline baseline(ProfileStore profile, String v1File, Gson gson) throws IOException
	{
		return baseline(profile, V1Source.file(profile, v1File), gson);
	}

	/** What 1.x makes of the file as it is now. */
	public static V1Baseline.Result shownNow(V1Source source, Gson gson) throws IOException
	{
		return V1Baseline.compute(V1Baseline.load(source, gson, Collections.emptyMap()));
	}

	/** {@link #baseline(ProfileStore, String, Gson)} of a v1 file, or of the compressed copy that stands in for it. */
	public static Baseline baseline(ProfileStore profile, V1Source source, Gson gson) throws IOException
	{
		return baselineAt(profile, source, gson, V1Baseline.ALL, Collections.emptyMap(), Collections.emptyMap(), KeptRecipe.All.NONE);
	}

	/**
	 * With what the file showed at an earlier upgrade too, for calculating the account again: 1.x can have gone on since, and 2.0
	 * writes its own trades into the file when asked. 2.0 counts all of that itself.
	 *
	 * @param then  the orders of the file that went on since, as they were
	 * @param exact {@link Baseline#exact}
	 * @param kept  the recipe flips of 1.x that the journal has
	 */
	public static Baseline baselineAt(ProfileStore profile, V1Source source, Gson gson, long cutover, Map<String, MigrationBuild.Then> then,
		Map<String, MigrationBuild.Then> exact, KeptRecipe.All kept) throws IOException
	{
		String sha = source.sha256();
		AccountData data = V1Baseline.load(source, gson, then);
		long now = profile.options().now();
		V1Baseline.Result all = V1Baseline.compute(data);
		long last90 = V1Baseline.periodTotal(data, now - 90 * DAY_MS), last30 = V1Baseline.periodTotal(data, now - 30 * DAY_MS);
		List<KeptRecipe> gone = V1Baseline.notIn(data, kept);
		Map<String, MigrationBuild.Then> dropped = new java.util.HashMap<>(then);
		dropped.values().removeIf(t -> !t.isDropped());
		// (recalculated, one that has its choice still goes on with that one)
		List<com.flippingutilities.model.RecipeFlipGroup> groups = V1Baseline.add(data, gone.stream().filter(k -> k.getChoice() == null)
			.collect(java.util.stream.Collectors.toList()), dropped);
		V1Baseline.Result recalculated = dropped.isEmpty() && gone.isEmpty() ? all : V1Baseline.compute(data, V1Baseline.ALL, dropped);
		data.setRecipeFlipGroups(groups);
		V1Baseline.add(data, gone.stream().filter(k -> !k.isSince(cutover)).collect(java.util.stream.Collectors.toList()), dropped);
		long upTo = cutover == V1Baseline.ALL ? cutover : Math.min(cutover, V1Baseline.last(data) + 1);
		return new Baseline(all, sha, now, last90, last30, LiveSeed.of(data), V1Baseline.since(data), V1Baseline.until(data),
			upTo != V1Baseline.ALL && (upTo == cutover || !then.isEmpty() || !gone.isEmpty()) ? V1Baseline.compute(data, upTo, then) : all, upTo, then, exact,
			V1Baseline.claimedAllTime(data), recalculated, gone, new MigrationBuild.Closings());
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
		return migrate(profile, v1File, hash, displayName, game, mode, carryIn, cutover, gson, baseline, auto, progress, true);
	}

	/**
	 * @param byMonth derive the account's transactions now and file them under the months of their facts
	 * ({@link #fileByMonth}); false for a throwaway dry run, which only reads the totals
	 */
	public static Outcome migrate(ProfileStore profile, String v1File, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress, boolean byMonth) throws IOException
	{
		return migrate(profile, v1File, hash, displayName, game, mode, carryIn, cutover, gson, baseline, auto, progress, byMonth,
			OldStock.Answer.LATER);
	}

	/** @param oldStock the wizard's answer for items bought over a year ago never sold ({@link OldStock}; recalculate only) */
	public static Outcome migrate(ProfileStore profile, String v1File, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress, boolean byMonth, OldStock.Answer oldStock) throws IOException
	{
		return migrate(profile, v1File, hash, displayName, game, mode, carryIn, cutover, gson, baseline, auto, progress, byMonth,
			OldStock.Plan.of(oldStock));
	}

	/** @param oldStock the wizard's answer with the units it keeps for recipes ({@link OldStock.Plan}; recalculate only) */
	public static Outcome migrate(ProfileStore profile, String v1File, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress, boolean byMonth, OldStock.Plan oldStock) throws IOException
	{
		return migrate(profile, V1Source.file(profile, v1File), hash, displayName, game, mode, carryIn, cutover, gson, baseline,
			auto, progress, byMonth, oldStock);
	}

	/** @param source the v1 file, or the compressed copy that stands in for it */
	public static Outcome migrate(ProfileStore profile, V1Source source, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress, boolean byMonth, OldStock.Plan oldStock) throws IOException
	{
		return migrate(profile, source, hash, displayName, game, mode, carryIn, cutover, gson, baseline, auto, progress, byMonth, oldStock,
			null);
	}

	/** @param also lines the history gets with it, or null */
	public static Outcome migrate(ProfileStore profile, V1Source source, String hash, String displayName, String game,
		MigrationMode mode, Map<Integer, MigrationBuild.CarryIn> carryIn, long cutover, Gson gson, Baseline baseline,
		boolean auto, java.util.function.LongConsumer progress, boolean byMonth, OldStock.Plan oldStock, MigrationBuild.Also also)
		throws IOException
	{
		long started = System.currentTimeMillis();
		if (baseline == null)
		{
			baseline = baseline(profile, source, gson);
		}
		// an upgrade, not a rebuild: 1.x has shown all that is in the file, also an order the clock dated after now
		boolean first = baseline.getUpTo() == V1Baseline.ALL;
		// what an earlier attempt left behind: an interrupted folder swap, or the journal of an upgrade that failed
		// after its conversion (Retry must work: review recheck N3)
		Dirs.recoverLeftovers(profile.accountsDir(), hash);
		if (unfinished(profile, hash))
		{
			setAside(profile, hash, "failed");
		}
		MigrationBuild build = new MigrationBuild(mode, mode == MigrationMode.RECALC ? baseline.getRecalculated() : baseline.getBefore(),
			cutover, carryIn);
		build.setThen(baseline.getThen());
		build.setExact(baseline.getExact());
		build.setClosings(baseline.getClosings());
		build.setProgress(progress);
		build.setAlso(also);
		ConversionReport report = V1Converter.convert(profile, source, hash, displayName, game, build);
		try
		{
			return finish(profile, source.getName(), hash, mode, cutover, baseline, auto, byMonth, build, first ? build.ahead() : Collections.emptyList(), report, started,
				mode == MigrationMode.RECALC && oldStock != null ? oldStock : OldStock.Plan.of(OldStock.Answer.LATER));
		}
		catch (IOException | RuntimeException e)
		{
			// the converted journal is swapped in, but the upgrade didn't finish: never leave it for the next start
			try
			{
				if (profile.accountsDir().joinSegment(hash).exists())
				{
					setAside(profile, hash, "failed");
				}
			}
			catch (IOException again)
			{
				e.addSuppressed(again); // still marked pending: the next start or Retry sets it aside
			}
			throw e;
		}
	}

	private static Outcome finish(ProfileStore profile, String v1File, String hash, MigrationMode mode, long cutover,
		Baseline baseline, boolean auto, boolean byMonth, MigrationBuild build, List<String> ahead, ConversionReport report, long started,
		OldStock.Plan plan) throws IOException
	{
		OldStock.Answer oldStock = plan.getAnswer();
		V1Baseline.Result b = baseline.getResult();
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
		m.addProperty(V1_ALL_TIME, baseline.getClaimedAllTime() != null ? baseline.getClaimedAllTime() : b.getAllTime());
		m.addProperty(ORDERS, b.getOrders());
		m.addProperty(AUTO, auto);
		m.addProperty(PENDING, true);
		if (!ahead.isEmpty())
		{
			JsonArray ids = new JsonArray();
			ahead.forEach(id -> ids.add(id));
			m.add(AHEAD, ids);
		}
		if (baseline.getLiveSeed() != null)
		{
			store.state().json().add(LiveSeed.SECTION, baseline.getLiveSeed().toJson());
		}
		MigrationBuild.Summary s = build.summary();
		JsonObject bj = new JsonObject();
		bj.addProperty("legacyFlips", s.legacyFlips);
		bj.addProperty("legacyNumbersOnly", s.legacyNumbersOnly);
		bj.addProperty("legacyRecipes", s.legacyRecipes);
		bj.addProperty("legacyProfit", s.legacyProfit);
		bj.addProperty("recipeDecisions", s.recipeDecisions);
		bj.addProperty("recipeFlipsSkipped", s.recipeFlipsSkipped);
		bj.addProperty("recipeOutputsDropped", s.recipeOutputsDropped);
		bj.addProperty("recipeFifoUnits", s.recipeFifoUnits);
		bj.addProperty("recipeCycleUnits", s.recipeCycleUnits);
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
		if (oldStock != OldStock.Answer.LATER)
		{
			m.addProperty(OLD_STOCK, oldStock.name().toLowerCase(java.util.Locale.ROOT));
		}
		store.saveState();
		if (byMonth)
		{
			long[] answered = fileByMonth(profile, hash, plan);
			if (oldStock != OldStock.Answer.LATER)
			{
				AccountStore st = profile.account(hash);
				st.state().section("migration").addProperty(OLD_STOCK_ITEMS, answered[0]);
				st.state().section("migration").addProperty(OLD_STOCK_MS, answered[1]);
				st.saveState();
			}
		}
		noteEnds(profile.account(hash));
		long ms = System.currentTimeMillis() - started;
		log.info("migrated {} ({}) as {} in {} ms", v1File, hash, mode.wire(), ms);
		return new Outcome(report, s, b, ms);
	}

	private static void noteEnds(AccountStore store) throws IOException
	{
		JsonObject ends = new JsonObject();
		for (YearMonth m : store.months())
		{
			ends.addProperty(m.toString(), store.monthEnd(m));
		}
		store.state().section("migration").add(OF_FILE, ends);
		store.saveState();
	}

	/** Whether a line of the account's journal was read from its 1.x file ({@link #OF_FILE}). */
	public static boolean isOfFile(AccountStore store, JournalEntry e)
	{
		if (e.isRemote())
		{
			return false;
		}
		JsonElement ends = store.state().section("migration").get(OF_FILE);
		if (ends == null || !ends.isJsonObject())
		{
			return true; // an upgrade of an earlier build, or a file merged into an account that came from the site
		}
		JsonElement end = ends.getAsJsonObject().get(JournalLines.monthOf(e.getPosition()).toString());
		return end != null && JournalLines.offsetOf(e.getPosition()) < end.getAsLong();
	}

	/**
	 * The engine's first derivation of a just-converted account, on a throwaway engine over this account alone, then
	 * {@link Repartition}: the derived transactions (and keep-past's frozen v1 results) go to the months of the facts
	 * they settle instead of all sitting in the upgrade month. The engine that takes the account in afterwards
	 * rebuilds it from the journal and adopts these transactions (no repair). Skipped, leaving the journal as the
	 * conversion wrote it, when the account belongs to a group (its first derivation would touch other journals).
	 */
	static void fileByMonth(ProfileStore profile, String hash) throws IOException
	{
		fileByMonth(profile, hash, OldStock.Plan.of(OldStock.Answer.LATER));
	}

	/**
	 * @param oldStock written during the first derivation, on each component's ledger right after its replay
	 *                 ({@link OldStock#answerDuringOpen}), and journaled before the repartition files the transactions
	 *                 it derived under their months; the derived state kept for the engine that takes the account in
	 *                 holds it
	 * @return items the old-stock answer was written for, and the time it took (ms)
	 */
	static long[] fileByMonth(ProfileStore profile, String hash, OldStock.Plan plan) throws IOException
	{
		OldStock.Answer oldStock = plan.getAnswer();
		JournalLedgerStore all = new JournalLedgerStore(profile);
		boolean[] grouped = {false};
		all.loadProfile(r ->
		{
			if (r.getRecord() instanceof GroupRecord && ((GroupRecord) r.getRecord()).getMembers().contains(hash))
			{
				grouped[0] = true;
			}
		});
		if (grouped[0])
		{
			log.info("account {} is in a group: its transactions stay in the upgrade month{}", hash,
				oldStock == OldStock.Answer.LATER ? "" : "; old stock is left to Unresolved");
			return new long[2];
		}
		long t0 = System.currentTimeMillis();
		OneAccount one = new OneAccount(all, hash);
		LedgerEngine engine = new LedgerEngine(one, LedgerEngine.Options.builder().inline(true)
			.clock(profile.options()::now).build());
		int answered = 0;
		long answerMs = 0;
		try
		{
			if (oldStock != OldStock.Answer.LATER)
			{
				// written on each component's ledger as the derivation replays it: no second read or replay of the account
				answered = OldStock.answerDuringOpen(engine, hash, plan, profile.options().now(), IdSource.random()::next);
				answerMs = engine.rebuildAnswerMillis();
			}
			else
			{
				engine.open().join();
			}
		}
		finally
		{
			engine.close();
		}
		long derived = System.currentTimeMillis() - t0;
		Repartition.Result r = null;
		try
		{
			r = Repartition.run(profile, hash);
		}
		catch (IOException | RuntimeException e)
		{
			// best effort (review recheck N3): the journal as converted is complete and valid, only slower to read (the
			// past stays in the upgrade month); Repartition put the folder back, or the next start does
			log.warn("account {}: couldn't file its transactions under their months; the journal stays as converted", hash, e);
			Dirs.recoverLeftovers(profile.accountsDir(), hash);
		}
		AccountStore store = profile.account(hash);
		if (!store.holdsLease() && !store.tryAcquireLease())
		{
			throw new IOException("another client took account " + hash + " during its upgrade");
		}
		if (!store.hasJournal())
		{
			// the converted history couldn't be put back in its place: never finish with an empty one (the next start puts it back)
			throw new NotInPlaceException("The converted history of account " + hash + " couldn't be put in place", null);
		}
		if (r != null && one.saved != null)
		{
			adoptDerived(profile, hash, one.saved);
		}
		log.info("account {}: first derivation in {} ms (old stock: {} items answered, {} ms of it), then {}", hash, derived, answered,
			answerMs, r == null ? "kept as converted" : r);
		return new long[]{answered, answerMs};
	}

	/**
	 * Saves the throwaway engine's derived state for the repartitioned journal, so the engine that takes the account in
	 * seeds from it instead of deriving everything a second time (~37 s on the largest corpus history). Repartition
	 * keeps every line and only moves transaction lines between months: the open lots, book watermarks and per-month
	 * totals (by closedAt) are the same; only the position they are valid as of changes, to the new journal's end. Best
	 * effort: without it the engine rebuilds from the journal, as before.
	 */
	private static void adoptDerived(ProfileStore profile, String hash, DerivedState d)
	{
		try
		{
			AccountStore store = profile.account(hash);
			long end = Long.MIN_VALUE;
			List<YearMonth> months = store.months();
			for (int i = months.size() - 1; i >= 0 && end == Long.MIN_VALUE; i--)
			{
				long[] max = {Long.MIN_VALUE};
				store.scanMonth(months.get(i), e -> max[0] = Math.max(max[0], e.getPosition()));
				end = max[0];
			}
			if (end == Long.MIN_VALUE)
			{
				return;
			}
			new JournalLedgerStore(profile).saveDerived(hash, d.toBuilder().position(end).build());
		}
		catch (IOException | RuntimeException e)
		{
			log.warn("account {}: couldn't keep the first derivation's state; the engine derives it again", hash, e);
		}
	}

	/** True when {@code accounts/<hash>} is what an upgrade that didn't finish left ({@link #PENDING}). */
	public static boolean unfinished(ProfileStore profile, String hash)
	{
		Filepath f = profile.accountsDir().joinSegment(hash).joinSegment(AccountStore.STATE_FILE);
		if (!f.exists())
		{
			return false;
		}
		try (java.io.InputStream in = f.openInputStream())
		{
			java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
			byte[] buf = new byte[8192];
			for (int n; (n = in.read(buf)) > 0; )
			{
				bytes.write(buf, 0, n);
			}
			JsonObject m = AccountState.parse(bytes.toByteArray()).section("migration");
			return m.has(PENDING) && m.get(PENDING).getAsBoolean();
		}
		catch (IOException | RuntimeException e)
		{
			return false; // unreadable: not ours to judge (the store's own recovery handles it)
		}
	}

	/**
	 * What another client asks before it opens an account the writer may be building: true when that isn't finished, or when there is
	 * nothing in its place, as between the two renames of a swap. Opening it then would create an empty folder in the way.
	 */
	public static boolean unfinishedOrAway(ProfileStore profile, String hash)
	{
		Filepath dir = profile.accountsDir().joinSegment(hash);
		try
		{
			if (!dir.joinSegment(AccountStore.STATE_FILE).exists() && !Dirs.hasMonth(dir))
			{
				return true;
			}
		}
		catch (IOException | RuntimeException e)
		{
			return true; // moved while it was looked at
		}
		return unfinished(profile, hash);
	}

	/**
	 * Moves an unfinished upgrade's account folder to {@code <hash>.<why>-<time>} (kept, never deleted: the v1 file
	 * stays the source and is upgraded again). Refused while another client holds the account.
	 */
	public static Filepath setAside(ProfileStore profile, String hash, String why) throws IOException
	{
		profile.closeAccount(hash);
		Filepath dir = profile.accountsDir().joinSegment(hash);
		// a client converting or repartitioning this account holds its build lock (and lets go of the lease while it
		// swaps folders): held through the move, outside the folder
		AccountLock build = AccountLock.acquire(profile.accountsDir(), hash + ".build.lock");
		Object owner = new Object();
		try
		{
			if (!build.tryLease(owner))
			{
				throw new IOException("another client is upgrading account " + hash);
			}
			try
			{
				AccountLock lock = AccountLock.acquire(dir);
				try
				{
					if (!lock.tryLease(owner))
					{
						throw new IOException("another client holds account " + hash);
					}
					lock.releaseLease(owner);
				}
				finally
				{
					lock.close(); // before the move: an open file in the folder refuses it on Windows
				}
				Filepath aside = profile.accountsDir().joinSegment(hash + "." + why + "-" + profile.options().now());
				Dirs.move(dir, aside);
				log.warn("account {}: the journal of an upgrade that didn't finish was moved to {}", hash, aside.getFileName());
				return aside;
			}
			finally
			{
				build.releaseLease(owner);
			}
		}
		finally
		{
			build.close();
		}
	}

	/** A journal store showing one account only (the throwaway engine of {@link #fileByMonth} writes nowhere else). */
	private static final class OneAccount implements LedgerStore
	{
		private final LedgerStore store;
		private final String account;

		OneAccount(LedgerStore store, String account)
		{
			this.store = store;
			this.account = account;
		}

		private void check(String a)
		{
			if (!account.equals(a))
			{
				throw new IllegalStateException("the upgrade of " + account + " reached account " + a);
			}
		}

		@Override
		public List<String> accounts()
		{
			return Collections.singletonList(account);
		}

		@Override
		public List<StoredRecord> append(String a, List<StoredRecord> batch) throws IOException
		{
			check(a);
			return store.append(a, batch);
		}

		@Override
		public void loadHot(String a, YearMonth fromMonth, RecordSink sink) throws IOException
		{
			check(a);
			store.loadHot(a, fromMonth, sink);
		}

		@Override
		public void loadItem(String a, int itemId, RecordSink sink) throws IOException
		{
			check(a);
			store.loadItem(a, itemId, sink);
		}

		@Override
		public void loadItems(String a, java.util.Set<Integer> itemIds, RecordSink sink) throws IOException
		{
			check(a);
			store.loadItems(a, itemIds, sink);
		}

		@Override
		public void loadMonths(String a, YearMonth from, YearMonth to, RecordSink sink) throws IOException
		{
			check(a);
			store.loadMonths(a, from, to, sink);
		}

		@Override
		public void loadAll(String a, RecordSink sink) throws IOException
		{
			check(a);
			store.loadAll(a, sink);
		}

		@Override
		public Optional<DerivedState> loadDerived(String a) throws IOException
		{
			check(a);
			return Optional.empty(); // always derive (a fresh conversion has none anyway)
		}

		/** The last state the derivation saved: kept for the repartitioned journal ({@link #adoptDerived}). */
		DerivedState saved;

		@Override
		public void saveDerived(String a, DerivedState state)
		{
			check(a);
			saved = state; // the folder is rewritten next: written under the new positions once it is in place
		}

		@Override
		public List<StoredRecord> appendProfile(List<StoredRecord> batch)
		{
			throw new IllegalStateException("the upgrade of " + account + " doesn't write profile records");
		}

		@Override
		public void loadProfile(RecordSink sink) throws IOException
		{
			store.loadProfile(sink);
		}
	}
}
