package com.flippingutilities.v2.migration;

import com.flippingutilities.v2.ledger.StoredRecord;
import com.flippingutilities.v2.model.AccountRecord;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordValidator;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.storage.JournalBuilder;
import com.flippingutilities.v2.storage.v1.ConversionReport;
import com.flippingutilities.v2.storage.v1.V1Converter;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import com.flippingutilities.v2.storage.v1.V1Source;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;

/**
 * What a migration adds to the converted v1 facts (W1's {@link V1Converter}), per mode:
 * <ul>
 *   <li><b>recalculate</b>: the v1 recipe flips become pinned {@code recipe} decisions (the user's own answers, kept);
 *   everything else is matched by the engine.</li>
 *   <li><b>hybrid</b> ("keep past, new from now"): {@code acct.fz} = the cutover, the header's slices as frozen
 *   {@code legacy} flips and the recipe flips as {@code legacy} recipes (records.md §20), so profit before the cutover
 *   stays exactly what v1 showed; then carry-in.</li>
 *   <li><b>fresh</b>: {@code acct.fz} = the cutover and no past results (history stays readable); then carry-in.</li>
 * </ul>
 * <b>Carry-in</b> (hybrid and fresh): the units v1 thinks were never sold are offered; ticked units stay open (in the
 * chosen pool), everything else bought before the cutover is closed by one frozen {@code writeoff close} per item
 * (profit 0, nothing deleted), listed under "Older than 2.0" for later review (W4) and reversible by a redo.
 * <p>
 * All records are journaled inside the conversion build, so the engine replays them with the facts in one rebuild.
 * Every record passes {@link RecordValidator}; one that doesn't is dropped and counted, never journaled.
 */
@Slf4j
public final class MigrationBuild implements V1Converter.Extra
{
	public static final String WHY_OLDER = "older-than-2.0";
	/** What made the old stock's records of an upgrade that starts at zero: another PC knows the choice by it. */
	public static final String STARTS_AT_ZERO = "fresh@1";

	/** What the user carries into 2.0 for one item. */
	public static final class CarryIn
	{
		/** The player doesn't have the item any more, and said before that they did. */
		public static final CarryIn NONE = new CarryIn(0, null);

		public final long qty;
		public final Pool pool;
		/** The units, by the purchase they are of. Null: the newest ones. */
		private final Map<String, List<long[]>> of;
		/** Those of them that were noted before: from, to, when the player said so, and when that note changed last (0: never). */
		private final Map<String, List<long[]>> noted;
		/** When the player says so of the others. 0: at the upgrade itself. */
		private final long at;

		public CarryIn(long qty, Pool pool)
		{
			this(qty, pool, null, Collections.emptyMap(), 0);
		}

		public CarryIn(long qty, Pool pool, Map<String, List<long[]>> of, Map<String, List<long[]>> noted, long at)
		{
			this.qty = qty;
			this.pool = pool == null ? Pool.FLIP : pool;
			this.of = of;
			this.noted = noted;
			this.at = at;
		}

		/** {@code r} in pieces that are noted or not: from, to, when, changed. */
		private List<long[]> pieces(String trade, long[] r)
		{
			List<long[]> before = new ArrayList<>(noted.getOrDefault(trade, Collections.emptyList()));
			before.sort(Comparator.comparingLong(n -> n[0]));
			List<long[]> out = new ArrayList<>();
			long from = r[0];
			for (long[] n : before)
			{
				long a = Math.max(from, n[0]), b = Math.min(r[1], n[1]);
				if (a >= b)
				{
					continue;
				}
				if (from < a)
				{
					out.add(new long[]{from, a, -1, 0});
				}
				out.add(new long[]{a, b, n[2], n[3]});
				from = b;
			}
			if (from < r[1])
			{
				out.add(new long[]{from, r[1], -1, 0});
			}
			return out;
		}

		/** Which units of [from, to) of a purchase, the last ones first. */
		private List<long[]> of(String trade, long from, long to)
		{
			List<long[]> out = new ArrayList<>();
			for (long[] r : of == null ? Collections.singletonList(new long[]{from, to}) : of.getOrDefault(trade, Collections.emptyList()))
			{
				if (Math.max(from, r[0]) < Math.min(to, r[1]))
				{
					out.add(0, new long[]{Math.max(from, r[0]), Math.min(to, r[1])});
				}
			}
			return out;
		}
	}

	/** What the build did, for account.json and the self-check. */
	public static final class Summary
	{
		public int legacyFlips;
		public int legacyNumbersOnly;
		public int legacyRecipes;
		public int recipeDecisions;
		public int recipeFlipsSkipped;
		/** Sold parts of v1 recipe flips no decision covers (no usable sale, or nothing to make it from). */
		public int recipeOutputsDropped;
		/** Ingredient units v1 consumed from offers that aren't usable buys here: taken from FIFO lots. */
		public long recipeFifoUnits;
		/** Ingredient units of the flip's own product (a cycle a 2.0 tree refuses). */
		public long recipeCycleUnits;
		/** v1 parts on a GE-history import the converter excluded as a repeat: read on the tracked order instead. */
		public int redirectedImports;
		public int closes;
		public int moves;
		public int invalid;
		public long legacyProfit;
		/** item → [units closed, their cost] (Unresolved › Older than 2.0). */
		public final Map<Integer, long[]> olderThan2 = new TreeMap<>();
		/** item → units carried in. */
		public final Map<Integer, Long> carried = new TreeMap<>();
	}

	private static final class Fill
	{
		final String tradeId;
		final int itemId;
		final boolean buy;
		final long qty;
		final long spent;
		final long atMin;
		final long atMax;
		final int seq;
		final long arrival;
		/** Of a file the account took over: its own one hasn't got it, or less of it. */
		final boolean claimed;
		/** Units [from, to) already used by a legacy leg or carried in, as a sorted list of ranges. */
		final List<long[]> used = new ArrayList<>();

		Fill(FillRecord f, long arrival, boolean claimed)
		{
			seq = f.getSeq();
			this.arrival = arrival;
			this.claimed = claimed;
			tradeId = f.getTradeId();
			itemId = f.getItemId();
			buy = f.isBuy();
			qty = f.getQty();
			spent = f.getSpent();
			atMin = f.getAtMin();
			atMax = f.getAtMax();
		}

		long orderTime()
		{
			return buy ? atMin : atMax;
		}

		/** Clips [from, to) to the fill, minus what is used; marks the result used. */
		List<long[]> take(long from, long to)
		{
			List<long[]> out = new ArrayList<>();
			long a = Math.max(0, from);
			long b = Math.min(qty, to);
			for (long[] free : complement())
			{
				long x = Math.max(a, free[0]);
				long y = Math.min(b, free[1]);
				if (x < y)
				{
					out.add(new long[]{x, y});
				}
			}
			for (long[] r : out)
			{
				used.add(r);
			}
			used.sort((p, q) -> Long.compare(p[0], q[0]));
			return out;
		}

		/** What {@link #take} gave isn't used after all. */
		void giveBack(long from, long to)
		{
			used.removeIf(r -> r[0] == from && r[1] == to);
		}

		List<long[]> complement()
		{
			List<long[]> free = new ArrayList<>();
			long at = 0;
			for (long[] u : used)
			{
				if (u[0] > at)
				{
					free.add(new long[]{at, u[0]});
				}
				at = Math.max(at, u[1]);
			}
			if (at < qty)
			{
				free.add(new long[]{at, qty});
			}
			return free;
		}

		long valueOf(long from, long to)
		{
			// Shares.share: floor(T·to/Q) − floor(T·from/Q)
			return floorShare(spent, to, qty) - floorShare(spent, from, qty);
		}
	}

	static long floorShare(long total, long units, long qty)
	{
		return java.math.BigInteger.valueOf(total).multiply(java.math.BigInteger.valueOf(units))
			.divide(java.math.BigInteger.valueOf(qty)).longValueExact();
	}

	private final MigrationMode mode;
	private final V1Baseline.Result baseline;
	private final long cutover;
	private final Map<Integer, CarryIn> carryIn;
	private final Map<String, Fill> fills = new LinkedHashMap<>();
	private final Map<String, TradeRecord> trades = new HashMap<>();
	private final List<LedgerRecord> emitted = new ArrayList<>();
	private final Summary summary = new Summary();
	private String account;
	private Map<String, Then> then = Collections.emptyMap();
	/** {@link #recipesSince}. */
	private boolean onlySince;
	/** {@link #setExact}. */
	private Map<String, Then> exact = Collections.emptyMap();
	/** Those of {@link #exact} that stood in for the file's. */
	private final java.util.Set<String> taken = new java.util.HashSet<>();
	/** Those of {@link #then} a recipe flip has more units of than it had then: all of its fills are converted, as osrs.cloud has them. */
	private final java.util.Set<String> whole = new java.util.HashSet<>();
	/** The later fills of those. */
	private final Map<String, List<Fill>> laterFills = new HashMap<>();
	private java.util.function.LongConsumer progress;
	private long tradesSeen;
	private boolean claimed;

	/** Told the number of v1 orders converted so far, every 500 (the upgrade's progress line). */
	public void setProgress(java.util.function.LongConsumer progress)
	{
		this.progress = progress;
	}

	/** An order of the file that went on after the upgrade, as the upgrade read it: 1.x keeps only its last snapshot. */
	@lombok.Value
	public static class Then
	{
		/** One that is older than the upgrade, but that 1.x only saved afterwards: what 1.x had shown doesn't change by it. */
		public static final Then NOT_YET = new Then(null, null, Collections.emptyList(), false);
		/** One the upgrade read, but dated after it, as the clock was ahead: 1.x's results have it. */
		public static final Then AHEAD = new Then(null, null, Collections.emptyList(), false);

		/** Null: {@link #NOT_YET}, {@link #AHEAD}. */
		TradeRecord trade;
		/** Null when nothing had filled. */
		FillRecord fill;
		/** What came since: its later fills by number, then its last trade. */
		List<StoredRecord> since;
		/**
		 * The file lacks it, though it isn't deleted here: 1.x drops an order that runs once the next one is in its slot, and one that was
		 * removed there can be brought back in 2.0.
		 */
		boolean dropped;

		/** The player deleted it. */
		boolean isGone()
		{
			LedgerRecord last = since.isEmpty() ? null : since.get(since.size() - 1).getRecord();
			return last instanceof TradeRecord && ((TradeRecord) last).isDeleted();
		}
	}

	/** @param then by offer id; what came after it is carried over by the rebuild, like all 2.0 recorded since */
	void setThen(Map<String, Then> then)
	{
		this.then = then;
		if (mode == MigrationMode.RECALC)
		{
			// every recipe flip of the file becomes one here, also those made since
			this.then = new HashMap<>(then);
			then.forEach((id, t) ->
			{
				long used = baseline.getConsumed().getOrDefault(id, 0L);
				long units = t.getFill() == null ? 0 : t.getFill().getQty();
				if (used <= units)
				{
					return;
				}
				whole.add(id);
				for (StoredRecord s : t.getSince())
				{
					units += s.getRecord() instanceof FillRecord ? ((FillRecord) s.getRecord()).getQty() : 0;
				}
				if (used > units)
				{
					this.then.remove(id); // (the file knows of more: the whole order as it has it)
				}
			});
		}
	}

	/**
	 * Orders as 2.0 has them, by offer id, for those the file knows less of: a released 1.x drops the fraction of an average, and none has more
	 * than one time for an order.
	 */
	void setExact(Map<String, Then> exact)
	{
		this.exact = exact;
	}

	/**
	 * The closings of old stock the account has or had. One that is made again with other units, or that ended, gets another id: osrs.cloud
	 * keeps what an id stood for, also after it ended.
	 */
	public static final class Closings
	{
		private final Map<String, TransactionRecord> all = new HashMap<>();
		/** Those that count, by their units. */
		private Map<List<Leg>, String> live;
		private final Set<String> ended = new java.util.HashSet<>();

		public void add(LedgerRecord r)
		{
			if (r instanceof com.flippingutilities.v2.model.VoidRecord)
			{
				ended.add(((com.flippingutilities.v2.model.VoidRecord) r).getTransactionId());
			}
			else if (r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == Method.LEGACY && ((TransactionRecord) r).getType() == TxKind.WRITEOFF)
			{
				all.put(((TransactionRecord) r).getId(), (TransactionRecord) r);
			}
		}

		String idFor(String id, List<Leg> units)
		{
			if (live == null)
			{
				live = new HashMap<>();
				all.values().stream().filter(x -> !ended.contains(x.getId())).forEach(x -> live.put(x.getInputs(), x.getId()));
			}
			String same = live.get(units);
			return same != null ? same : next(id, all.keySet());
		}

		/** The first of this id, its ".1", ".2" and so on that isn't taken. */
		public static String next(String id, Set<String> taken)
		{
			int dot = id.lastIndexOf('.');
			String base = dot < 0 ? id : id.substring(0, dot), next = base;
			for (int n = 1; taken.contains(next); n++)
			{
				next = base + "." + n;
			}
			return next;
		}
	}

	private Closings closings = new Closings();

	void setClosings(Closings closings)
	{
		this.closings = closings;
	}

	@Override
	public TradeRecord exact(String id, long units, long price, Long spent)
	{
		Then t = exact.get(id);
		if (t == null || t.getTrade().getFilledQty() != units || (spent == null ? t.getTrade().getSpent() / units != price : t.getTrade().getSpent() != spent))
		{
			return null;
		}
		taken.add(id);
		return t.getTrade();
	}

	@Override
	public List<StoredRecord> since(String id)
	{
		if (taken.contains(id))
		{
			return exact.get(id).getSince();
		}
		return then.containsKey(id) && whole.contains(id) ? then.get(id).getSince() : Collections.emptyList();
	}

	/** (recalculated, such an order comes with what 2.0 recorded, unless a recipe flip is made of it here) */
	@Override
	public List<String> dropped()
	{
		return then.entrySet().stream().filter(e -> e.getValue().isDropped()).map(Map.Entry::getKey)
			.filter(id -> mode != MigrationMode.RECALC || baseline.getConsumed().containsKey(id) && !whole.contains(id)).sorted()
			.collect(java.util.stream.Collectors.toList());
	}

	/** The orders of the file that are dated after now. */
	List<String> ahead()
	{
		return trades.values().stream().filter(t -> t.getUpdatedAt() >= cutover).map(TradeRecord::getId).sorted().collect(java.util.stream.Collectors.toList());
	}

	@Override
	public TradeRecord tradeThen(String id)
	{
		return then.containsKey(id) ? then.get(id).getTrade() : null;
	}

	@Override
	public FillRecord fillThen(String id)
	{
		return (taken.contains(id) ? exact : then).get(id).getFill();
	}

	/** @param baseline the file's numbers at the cutover; recalculated, all of them */
	public MigrationBuild(MigrationMode mode, V1Baseline.Result baseline, long cutover, Map<Integer, CarryIn> carryIn)
	{
		this.mode = mode;
		this.baseline = baseline;
		this.cutover = cutover;
		this.carryIn = carryIn == null ? Collections.emptyMap() : carryIn;
	}

	public Summary summary()
	{
		return summary;
	}

	/** Lines the history gets with it that aren't of the file. */
	public interface Also
	{
		void write(JournalBuilder builder) throws IOException;
	}

	private Also also;

	public void setAlso(Also also)
	{
		this.also = also;
	}

	/** Everything this build journaled after the facts (tests). */
	public List<LedgerRecord> emitted()
	{
		return emitted;
	}

	@Override
	public void fact(LedgerRecord record, long arrival)
	{
		if (record instanceof TradeRecord)
		{
			TradeRecord t = (TradeRecord) record;
			if (trades.put(t.getId(), t) == null && progress != null && ++tradesSeen % 500 == 0)
			{
				progress.accept(tradesSeen);
			}
		}
		else if (record instanceof FillRecord)
		{
			FillRecord f = (FillRecord) record;
			if (f.getSeq() == 0)
			{
				fills.put(f.getTradeId(), new Fill(f, arrival, claimed));
			}
			else
			{
				laterFills.computeIfAbsent(f.getTradeId(), k -> new ArrayList<>()).add(new Fill(f, arrival, claimed));
			}
		}
	}

	@Override
	public void of(V1Source file)
	{
		claimed = file.getOwn() != null;
	}

	/**
	 * The converted folder is swapped in unfinished ({@link Migrator#PENDING}): another client following the profile
	 * mustn't open it before the upgrade (or a rebuild) has finished with it. It used to, between the swap and
	 * {@code Migrator.finish}, and held its files open (the month repartition's folder swap then failed).
	 */
	@Override
	public void state(com.flippingutilities.v2.storage.AccountState state)
	{
		state.section("migration").addProperty(Migrator.PENDING, true);
	}

	@Override
	public void emit(JournalBuilder builder, ConversionReport report, AccountRecord acct) throws IOException
	{
		this.account = acct.getId();
		long first = report.firstAt == Long.MAX_VALUE ? cutover : Math.min(report.firstAt, cutover);
		if (mode != MigrationMode.RECALC)
		{
			// first in the journal, so the engine never matches the frozen sales; again after the converter's own record
			// (which arrives at "now", later than a cutover in the past: an acct line replaces the whole record, and one
			// without fz arriving last would thaw every pre-cutover sale)
			long last = Math.max(cutover, acct.getModifiedAt() == null ? cutover : acct.getModifiedAt());
			add(builder, acct.toBuilder().frozenBefore(cutover).modifiedAt(first - 1).build(), first - 1, null);
			add(builder, acct.toBuilder().frozenBefore(cutover).modifiedAt(last).build(), last, null);
		}
		if (also != null)
		{
			also.write(builder);
		}
		switch (mode)
		{
			case RECALC:
				recipeDecisions(builder, acct.getModifiedAt() == null ? Long.MAX_VALUE : acct.getModifiedAt());
				break;
			case HYBRID:
				legacyFlips(builder);
				legacyRecipes(builder);
				carryIn(builder);
				break;
			case FRESH:
				carryIn(builder);
				break;
		}
		log.info("migration build ({}) for {}: {} legacy flips ({} numbers only), {} legacy recipes, {} recipe decisions"
				+ " ({} recipe flips skipped), {} closes, {} moves, {} invalid", mode.wire(), account, summary.legacyFlips,
			summary.legacyNumbersOnly, summary.legacyRecipes, summary.recipeDecisions, summary.recipeFlipsSkipped,
			summary.closes, summary.moves, summary.invalid);
	}

	/**
	 * The recipe flips a 1.x client made since the upgrade, as the decisions that a recalculation makes of them (the same ids). Their units
	 * come after those the upgrade closed the books on: a sale from before it keeps 1.x's result, so a recipe flip of only such units makes none.
	 *
	 * @param baseline  of the file as it is now
	 * @param cutover   the upgrade
	 * @param arrivedAt when 2.0 has the file from: no decision is made later
	 * @param facts     the account's trades and fills, each trade once, for {@link #ordersOfRecipesSince}
	 */
	public static List<StoredRecord> recipesSince(MigrationMode mode, V1Baseline.Result baseline, String account, long cutover, long arrivedAt,
		List<StoredRecord> facts) throws IOException
	{
		MigrationBuild b = new MigrationBuild(mode, baseline, cutover, null);
		b.account = account;
		b.onlySince = true;
		facts.forEach(s -> b.fact(s.getRecord(), s.getArrivedAt()));
		b.laterFills.values().forEach(l -> l.sort(java.util.Comparator.comparingInt(f -> f.seq)));
		b.recipeDecisions(null, arrivedAt);
		List<StoredRecord> lines = new ArrayList<>();
		b.emitted.forEach(d -> lines.add(StoredRecord.of(arrivedAt, b.tags(d, null), d)));
		return lines;
	}

	/** The orders those recipe flips use. */
	public static java.util.Set<String> ordersOfRecipesSince(V1Baseline.Result baseline, long cutover)
	{
		java.util.Set<String> ids = new java.util.HashSet<>();
		for (V1Baseline.RecipeSlice r : baseline.getRecipes())
		{
			if (r.getTime() >= cutover)
			{
				r.getInputs().values().forEach(l -> l.forEach(p -> ids.add(p.getUuid())));
				r.getOutputs().values().forEach(l -> l.forEach(p -> ids.add(p.getUuid())));
			}
		}
		return ids;
	}

	/** One of the file as a decision's id names it: by its place, as at the upgrade; one made since by what it is, wherever it is by then. */
	private String nameOf(V1Baseline.RecipeSlice r)
	{
		if (r.getKept() != null)
		{
			return r.getKept().name();
		}
		if (r.getTime() < cutover)
		{
			return String.valueOf(r.getIndex() + 1);
		}
		List<String> parts = new ArrayList<>();
		r.getInputs().values().forEach(l -> l.forEach(p -> parts.add(p.getUuid() + ":" + (p.getTo() - p.getFrom()))));
		r.getOutputs().values().forEach(l -> l.forEach(p -> parts.add(p.getUuid() + ":" + (p.getTo() - p.getFrom()))));
		Collections.sort(parts);
		return r.getTime() + "|" + parts;
	}

	/** Whether a rebuild made this choice of that recipe flip. */
	public static boolean isChoiceOf(String account, KeptRecipe flip, DecisionRecord choice)
	{
		String key = flip.name() + "|" + Refs.id(choice.getRef()) + "|" + choice.getFrom();
		return choice.getId().equals(named("rd", account, key)) || choice.getId().equals(named("rd", account, key + "|" + Refs.seq(choice.getRef())));
	}

	private static String named(String kind, String account, String key)
	{
		return kind + "-" + UUID.nameUUIDFromBytes((account + "|" + key).getBytes(StandardCharsets.UTF_8));
	}

	/** Units of an order that are the upgrade's: 1.x's results have them, or they were closed. */
	private long closedUnits(String uuid)
	{
		long units = 0;
		Fill first = mode == MigrationMode.RECALC ? null : fillOf(uuid);
		if (first != null)
		{
			units += first.orderTime() < cutover ? first.qty : 0;
			for (Fill f : laterFills.getOrDefault(first.tradeId, Collections.emptyList()))
			{
				units += f.orderTime() < cutover ? f.qty : 0;
			}
		}
		return units;
	}

	private void add(JournalBuilder builder, LedgerRecord r, long arrival, int[] items) throws IOException
	{
		List<String> problems = RecordValidator.problems(r);
		if (!problems.isEmpty())
		{
			summary.invalid++;
			log.warn("migration record dropped ({}): {}", problems, r);
			return;
		}
		if (builder != null)
		{
			builder.add(r, arrival, tags(r, items));
		}
		emitted.add(r);
	}

	/**
	 * Every item a record concerns (like the engine's own item tags): without them a recipe decision would only be
	 * filed under its output, and the engine's per-item rebuild would never see the ingredient lots it consumes.
	 */
	int[] tags(LedgerRecord r, int[] extra)
	{
		java.util.TreeSet<Integer> s = new java.util.TreeSet<>();
		if (extra != null)
		{
			for (int i : extra)
			{
				s.add(i);
			}
		}
		if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			for (List<Leg> legs : java.util.Arrays.asList(x.getInputs(), x.getOutputs(), x.getMakes()))
			{
				for (Leg l : legs)
				{
					tagRef(s, l.getRef());
				}
			}
			tagTree(s, x.getTree());
		}
		else if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (d.getItemId() != null)
			{
				s.add(d.getItemId());
			}
			tagRef(s, d.getRef());
			for (String ref : d.getRefs())
			{
				tagRef(s, ref);
			}
			tagTree(s, d.getTree());
		}
		return s.isEmpty() ? null : s.stream().mapToInt(Integer::intValue).toArray();
	}

	private void tagRef(java.util.Set<Integer> s, String ref)
	{
		if (ref != null && Refs.isFill(ref))
		{
			TradeRecord t = trades.get(Refs.id(ref));
			if (t != null)
			{
				s.add(t.getItemId());
			}
		}
	}

	private static void tagTree(java.util.Set<Integer> s, RecipeNode n)
	{
		if (n == null)
		{
			return;
		}
		s.add(n.getItemId());
		// co-products are lots of their own items: without their tags, a rebuild of that item never sees the decision
		// that makes the lot its sale uses
		for (RecipeNode.CoProduct co : n.getCoProducts())
		{
			s.add(co.getItemId());
		}
		if (n.getChildren() != null)
		{
			for (RecipeNode c : n.getChildren())
			{
				tagTree(s, c);
			}
		}
	}

	/** Usable fill of a v1 offer (its trade converted, not excluded or deleted), or null. */
	private Fill fillOf(String uuid)
	{
		if (uuid == null || !Refs.isValidId(uuid))
		{
			return null;
		}
		Fill f = fills.get(uuid);
		TradeRecord t = trades.get(uuid);
		if (f == null || t == null || t.isDeleted())
		{
			return null;
		}
		if (t.isExcluded())
		{
			// a GE-history import the converter excluded as a repeat of an order the plugin tracked: v1 results that
			// used the import's units are about the tracked order (same side, units and spent), so they use its fill
			String tracked = duplicateOf(t);
			Fill d = tracked == null ? null : fills.get(tracked);
			TradeRecord dt = tracked == null ? null : trades.get(tracked);
			if (d == null || dt == null || dt.isExcluded() || dt.isDeleted() || d.itemId != f.itemId || d.buy != f.buy
				|| d.qty != f.qty)
			{
				return null;
			}
			summary.redirectedImports++;
			return d;
		}
		return f;
	}

	/** The tracked order a converted GE-history import repeats ({@link V1Mapping#DUP}), or null. */
	public static String duplicateOf(TradeRecord t)
	{
		if (t.getExtra() == null || !t.getExtra().contains(V1Mapping.DUP))
		{
			return null;
		}
		try
		{
			com.google.gson.JsonElement e = new com.google.gson.JsonParser().parse(t.getExtra());
			com.google.gson.JsonElement v = e.isJsonObject() ? e.getAsJsonObject().get(V1Mapping.DUP) : null;
			return v == null || !v.isJsonPrimitive() ? null : v.getAsString();
		}
		catch (RuntimeException ex)
		{
			return null;
		}
	}

	/** Ids handed out by this build: every record gets its own, even from a v1 file that repeats an offer. */
	private final java.util.Set<String> usedIds = new java.util.HashSet<>();

	/**
	 * A stable id for a record of this build. A v1 history can hold the same offer twice (a duplicated snapshot, which
	 * 1.x counts twice): the repeat gets "|2", "|3"… so two records never share an id (the engine keys by id, and a
	 * second line with the same id would replace the first while both stayed in the period totals).
	 */
	private String id(String kind, String key)
	{
		String id = named(kind, account, key);
		for (int n = 2; !usedIds.add(id); n++)
		{
			id = named(kind, account, key + "|" + n);
		}
		return id;
	}

	// ------------------------------------------------------------------ hybrid: frozen v1 results

	private void legacyFlips(JournalBuilder builder) throws IOException
	{
		for (V1Baseline.Slice s : baseline.getSlices())
		{
			TransactionRecord.TransactionRecordBuilder x = TransactionRecord.builder()
				.id(id("lg", s.getSale().getUuid() + "|" + s.getSale().getFrom()))
				.account(account).type(TxKind.FLIP).method(Method.LEGACY).provenance("legacy@1")
				.cost(s.cost()).proceeds(s.proceeds()).tax(s.proceeds() - s.proceedsAfterTax()).profit(s.profit())
				.closedAt(s.getSale().getTime()).createdAt(cutover);
			long opened = s.getSale().getTime();
			boolean legs = false;
			List<Leg> ins = new ArrayList<>();
			List<Leg> outs = new ArrayList<>();
			for (V1Baseline.Part b : s.getBuys())
			{
				opened = Math.min(opened, b.getTime());
				Fill f = fillOf(b.getUuid());
				if (f != null)
				{
					for (long[] r : f.take(b.getFrom(), b.getTo()))
					{
						ins.add(Leg.of(Refs.fill(f.tradeId, 0), r[0], r[1]));
					}
				}
			}
			Fill sf = fillOf(s.getSale().getUuid());
			if (sf != null)
			{
				for (long[] r : sf.take(s.getSale().getFrom(), s.getSale().getTo()))
				{
					outs.add(Leg.of(Refs.fill(sf.tradeId, 0), r[0], r[1]));
				}
			}
			long inQ = ins.stream().mapToLong(Leg::qty).sum();
			long outQ = outs.stream().mapToLong(Leg::qty).sum();
			if (!ins.isEmpty() && !outs.isEmpty() && inQ != outQ)
			{
				// a legacy flip with legs on both sides must have equal units: keep the side that is complete
				long want = s.getSale().getTo() - s.getSale().getFrom();
				List<Leg> dropped = outQ == want ? ins : outs;
				for (Leg l : dropped)
				{
					fills.get(Refs.id(l.getRef())).giveBack(l.getFrom(), l.getTo());
				}
				dropped.clear();
			}
			for (Leg l : ins)
			{
				x.input(l);
				legs = true;
			}
			for (Leg l : outs)
			{
				x.output(l);
				legs = true;
			}
			x.openedAt(opened);
			if (!legs)
			{
				summary.legacyNumbersOnly++;
			}
			summary.legacyFlips++;
			summary.legacyProfit += s.profit();
			add(builder, x.build(), cutover, legs ? null : new int[]{s.getItemId()});
		}
	}

	private void legacyRecipes(JournalBuilder builder) throws IOException
	{
		V1Baseline.ConsumptionCursor cursor = new V1Baseline.ConsumptionCursor();
		for (V1Baseline.RecipeSlice r : baseline.getRecipes())
		{
			TransactionRecord.TransactionRecordBuilder x = TransactionRecord.builder()
				.id(r.getKept() != null && usedIds.add(r.getKept().getResult()) ? r.getKept().getResult() : id("lr", r.getTime() + "|" + r.getIndex()))
				.account(account).type(TxKind.RECIPE).method(Method.LEGACY)
				.provenance("legacy@1").profit(r.getProfit()).tax(Math.max(0, r.getTax())).closedAt(r.getTime())
				.createdAt(cutover);
			long cost = r.getCoinCost();
			long proceeds = 0;
			java.util.Set<Integer> items = new java.util.TreeSet<>();
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getInputs().entrySet())
			{
				items.add(e.getKey());
				for (V1Baseline.Part p : e.getValue())
				{
					V1Baseline.Part placed = cursor.place(p);
					cost += (placed.getTo() - placed.getFrom()) * placed.getUnitPrice();
					Fill f = fillOf(p.getUuid());
					if (f != null)
					{
						for (long[] u : f.take(placed.getFrom(), placed.getTo()))
						{
							x.input(Leg.of(Refs.fill(f.tradeId, 0), u[0], u[1]));
						}
					}
				}
			}
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getOutputs().entrySet())
			{
				items.add(e.getKey());
				for (V1Baseline.Part p : e.getValue())
				{
					V1Baseline.Part placed = cursor.place(p);
					proceeds += (placed.getTo() - placed.getFrom()) * placed.getPreTaxPrice();
					Fill f = fillOf(p.getUuid());
					if (f != null)
					{
						for (long[] u : f.take(placed.getFrom(), placed.getTo()))
						{
							x.output(Leg.of(Refs.fill(f.tradeId, 0), u[0], u[1]));
						}
					}
				}
			}
			TransactionRecord t = x.cost(cost).proceeds(proceeds).build();
			summary.legacyRecipes++;
			summary.legacyProfit += r.getProfit();
			int[] tags = t.getInputs().isEmpty() && t.getOutputs().isEmpty()
				? items.stream().mapToInt(Integer::intValue).toArray() : null;
			add(builder, t, cutover, tags);
		}
	}

	// ------------------------------------------------------------------ carry-in

	/**
	 * Ticked units (the newest unsold buys first) stay open; every other unit bought before the cutover is closed by
	 * one frozen writeoff per item.
	 */
	private void carryIn(JournalBuilder builder) throws IOException
	{
		// carried units: newest unsold parts first
		for (Map.Entry<Integer, CarryIn> e : carryIn.entrySet())
		{
			long want = e.getValue().qty;
			List<V1Baseline.Part> unsold = new ArrayList<>(baseline.getUnsold().getOrDefault(e.getKey(), Collections.emptyList()));
			Collections.reverse(unsold);
			// (those of a file the account took over last: the player had its own ones)
			unsold.sort(Comparator.comparing(p -> fills.containsKey(p.getUuid()) && fills.get(p.getUuid()).claimed));
			long got = 0;
			for (V1Baseline.Part p : unsold)
			{
				if (got >= want)
				{
					break;
				}
				Fill f = fillOf(p.getUuid());
				if (f == null)
				{
					continue;
				}
				for (long[] u : e.getValue().of(f.tradeId, p.getFrom(), p.getTo()))
				{
					for (long[] r : f.take(Math.max(u[0], u[1] - (want - got)), u[1]))
					{
						got += r[1] - r[0];
						for (long[] n : e.getValue().pieces(f.tradeId, r))
						{
							held(builder, f, n, e.getValue());
						}
					}
				}
			}
			if (got > 0)
			{
				summary.carried.put(e.getKey(), got);
			}
		}
		// the rest of every buy before the cutover: closed, profit 0. Each file's by itself: the site can have the own one's already
		close(builder, false);
		close(builder, true);
	}

	/** Notes that the player still has these units, unless that is noted, and puts them where the player wants them. */
	private void held(JournalBuilder builder, Fill f, long[] units, CarryIn in) throws IOException
	{
		long bought = Math.min(f.atMax, cutover), at = units[2] >= 0 ? units[2] : in.at > 0 ? in.at : bought;
		if (units[2] < 0)
		{
			// (in the refs: a choice with a ref of its own has its place among the others)
			add(builder, DecisionRecord.builder().id(heldId(account, f.tradeId, units[0])).account(account).type(DecisionType.EDIT)
				.op(DecisionOp.NONE).itemId(f.itemId).refs(Collections.singletonList(Refs.fill(f.tradeId, 0))).from(units[0]).to(units[1])
				.pool(in.pool).pinned(true).madeAt(at).origin(Origin.MIGRATION).build(), Math.max(at, cutover), null);
		}
		if (in.pool == Pool.FLIP)
		{
			return;
		}
		summary.moves++;
		// (said later, or changed: another choice than that of the upgrade, so that what is on osrs.cloud of that one can be taken back)
		boolean later = at > cutover || units[3] > 0;
		add(builder, DecisionRecord.builder().id(id("ci", f.tradeId + "|" + units[0] + (later ? "|" + in.pool + "|" + Math.max(at, units[3]) : "")))
			.account(account).type(DecisionType.EDIT).op(DecisionOp.MOVE).ref(Refs.fill(f.tradeId, 0)).from(units[0]).to(units[1])
			.pool(in.pool).pinned(true).madeAt(at > cutover ? at + 1 : bought).origin(Origin.MIGRATION).build(), at > cutover ? at + 1 : cutover, null);
	}

	/** The id of a note that the player still has units of a purchase ({@code Edits.isStillHeld}), by the first of them. */
	public static String heldId(String account, String trade, long from)
	{
		return "sh-" + UUID.nameUUIDFromBytes((account + "|" + trade + "|" + from).getBytes(StandardCharsets.UTF_8));
	}

	private void close(JournalBuilder builder, boolean claimed) throws IOException
	{
		Map<Integer, List<Leg>> byItem = new TreeMap<>();
		Map<Integer, long[]> costs = new HashMap<>();
		for (Fill f : fills.values())
		{
			TradeRecord t = trades.get(f.tradeId);
			if (!f.buy || f.claimed != claimed || t == null || t.isExcluded() || t.isDeleted()
				|| f.atMax >= cutover // (one that was only placed before it: no unit had come yet, or its first fill has what had)
				|| then.get(f.tradeId) == Then.NOT_YET && !f.claimed) // (2.0 has had that open since it came)
			{
				continue;
			}
			for (long[] r : f.take(0, f.qty))
			{
				byItem.computeIfAbsent(f.itemId, k -> new ArrayList<>()).add(Leg.of(Refs.fill(f.tradeId, 0), r[0], r[1]));
				long[] c = costs.computeIfAbsent(f.itemId, k -> new long[3]);
				c[0] += r[1] - r[0];
				c[1] += f.valueOf(r[0], r[1]);
				c[2] = Math.max(c[2], f.atMin);
			}
		}
		for (Map.Entry<Integer, List<Leg>> e : byItem.entrySet())
		{
			long[] c = costs.get(e.getKey());
			// one record per item, chunked so a line stays a reasonable size
			List<Leg> legs = e.getValue();
			for (int i = 0, part = 0; i < legs.size(); i += 2000, part++)
			{
				List<Leg> chunk = legs.subList(i, Math.min(legs.size(), i + 2000));
				long cost = 0;
				for (Leg l : chunk)
				{
					cost += fills.get(Refs.id(l.getRef())).valueOf(l.getFrom(), l.getTo());
				}
				TransactionRecord.TransactionRecordBuilder x = TransactionRecord.builder()
					.id(closings.idFor(id("lc", e.getKey() + "|" + part + (claimed ? "|claimed" : "")), chunk)).account(account).type(TxKind.WRITEOFF).method(Method.LEGACY)
					.provenance(mode == MigrationMode.FRESH ? STARTS_AT_ZERO : "legacy@1").writeoffMode(WriteoffMode.CLOSE).reason(WHY_OLDER).cost(cost).proceeds(0L)
					.profit(0L).openedAt(Math.min(c[2], cutover)).closedAt(cutover).createdAt(cutover);
				for (Leg l : chunk)
				{
					x.input(l);
				}
				summary.closes++;
				add(builder, x.build(), cutover, null);
			}
			summary.olderThan2.merge(e.getKey(), new long[]{c[0], c[1]}, (a, b) -> new long[]{a[0] + b[0], a[1] + b[1]});
		}
	}

	// ------------------------------------------------------------------ recalculate: v1 recipe flips as decisions

	/** One ingredient lot of a v1 recipe flip: units of a converted buy, or units with no usable buy (FIFO). */
	static final class Lot
	{
		final int itemId;
		/** Trade id of the buy, null when v1's offer isn't a usable converted buy. */
		final String tradeId;
		/** Which of its fills. */
		final int seq;
		final long units;
		final long arrival;

		Lot(int itemId, String tradeId, int seq, long units, long arrival)
		{
			this.itemId = itemId;
			this.tradeId = tradeId;
			this.seq = seq;
			this.units = units;
			this.arrival = arrival;
		}
	}

	/** Units [from, to) of an order, by the fills they are in. */
	private static final class Piece
	{
		final Fill fill;
		/** Of that fill. */
		final long from;
		final long to;

		Piece(Fill fill, long from, long to)
		{
			this.fill = fill;
			this.from = from;
			this.to = to;
		}
	}

	/** An order has one fill, but for one that ran at the upgrade and went on. What is more than the order has stays with the last fill. */
	private List<Piece> pieces(Fill first, V1Baseline.Part placed)
	{
		List<Fill> all = new ArrayList<>();
		all.add(first);
		all.addAll(laterFills.getOrDefault(first.tradeId, Collections.emptyList()));
		List<Piece> out = new ArrayList<>();
		long at = 0;
		for (int i = 0; i < all.size(); i++)
		{
			Fill f = all.get(i);
			long from = Math.max(placed.getFrom(), at);
			long to = i == all.size() - 1 ? placed.getTo() : Math.min(placed.getTo(), at + f.qty);
			if (from < to)
			{
				out.add(new Piece(f, from - at, to - at));
			}
			at += f.qty;
		}
		return out;
	}

	private long unitsOf(Fill first)
	{
		return first == null ? 0 : first.qty + laterFills.getOrDefault(first.tradeId, Collections.emptyList()).stream().mapToLong(f -> f.qty).sum();
	}

	/** One sold part of a v1 recipe flip. */
	private static final class Out
	{
		final int itemId;
		final V1Baseline.Part part;
		/** The units of it that are in one fill: all of them, but for an order of several ({@link #pieces}). */
		final Piece piece;
		/** What tells its decision from the flip's others. */
		final String key;

		Out(int itemId, V1Baseline.Part part, Piece piece, boolean only)
		{
			this.itemId = itemId;
			this.part = part;
			this.piece = piece;
			key = part.getUuid() + "|" + (only ? String.valueOf(part.getFrom()) : piece.from + "|" + piece.fill.seq);
		}

		long units()
		{
			return piece.to - piece.from;
		}
	}

	/**
	 * Each v1 recipe flip becomes pinned {@code recipe} decisions that name the flip's exact buys: one decision per sold
	 * output part (a 2.0 recipe answers one sale), a leaf per bought offer with the units v1 consumed from it (the
	 * engine reserves exactly those units: explicit lots), and the flip's coin cost as other cost. A flip sold in
	 * several offers of its product shares its ingredients out over them by units (exact conserving shares, offer by
	 * offer); a flip that made several items (a set taken apart) is one decision on its main sale with the other items
	 * as co-products (records.md §6.3), weighted by what v1 sold them for. An ingredient v1 consumed from an offer that
	 * isn't a usable buy here (deleted, excluded) is taken from FIFO lots of that item, causal to the sale.
	 * <p>
	 * A decision arrives right after the last of its sale and buys (the engine refuses a recipe whose lots don't
	 * exist yet), so replayed in arrival order it only re-matches the few sources after them.
	 */
	private void recipeDecisions(JournalBuilder builder, long now) throws IOException
	{
		V1Baseline.ConsumptionCursor cursor = new V1Baseline.ConsumptionCursor();
		for (V1Baseline.RecipeSlice r : baseline.getRecipes())
		{
			String n = nameOf(r);
			if (onlySince && r.getTime() < cutover)
			{
				if (mode == MigrationMode.RECALC)
				{
					r.getInputs().values().forEach(l -> l.forEach(cursor::place));
					r.getOutputs().values().forEach(l -> l.forEach(cursor::place));
				}
				continue;
			}
			if (onlySince)
			{
				r.getOutputs().values().forEach(l -> l.forEach(p -> cursor.startAt(p.getUuid(), closedUnits(p.getUuid()))));
				// (a purchase from before the upgrade can still have units in stock: the engine takes what is left of it)
				r.getInputs().values().forEach(l -> l.forEach(p -> cursor.startAt(p.getUuid(),
					Math.max(0, Math.min(closedUnits(p.getUuid()), unitsOf(fillOf(p.getUuid())) - p.getTo() + p.getFrom())))));
			}
			// ingredients: the flip's bought parts, in v1's order (placed like the header, so units never overlap)
			Map<Integer, List<Lot>> lots = new LinkedHashMap<>();
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getInputs().entrySet())
			{
				for (V1Baseline.Part p : e.getValue())
				{
					V1Baseline.Part placed = cursor.place(p);
					long units = placed.getTo() - placed.getFrom();
					if (units <= 0)
					{
						continue;
					}
					Fill f = fillOf(p.getUuid());
					boolean usable = f != null && f.buy && f.itemId == e.getKey();
					List<Lot> of = lots.computeIfAbsent(e.getKey(), k -> new ArrayList<>());
					if (!usable)
					{
						of.add(new Lot(e.getKey(), null, 0, units, Long.MIN_VALUE));
						summary.recipeFifoUnits += units;
						continue;
					}
					for (Piece q : pieces(f, placed))
					{
						of.add(new Lot(e.getKey(), f.tradeId, q.fill.seq, q.to - q.from, q.fill.arrival));
					}
				}
			}
			// outputs: the flip's sold parts
			List<Out> outs = new ArrayList<>();
			long total = 0;
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getOutputs().entrySet())
			{
				for (V1Baseline.Part p : e.getValue())
				{
					V1Baseline.Part placed = cursor.place(p);
					long units = placed.getTo() - placed.getFrom();
					Fill f = fillOf(p.getUuid());
					if (onlySince && placed.getFrom() < unitsOf(f) && placed.getTo() > unitsOf(f))
					{
						// some of its units sold before the upgrade: the others keep their share of the ingredients
						placed = new V1Baseline.Part(p.getUuid(), placed.getFrom(), unitsOf(f), placed.getUnitPrice(), placed.getPreTaxPrice(), placed.getTime());
					}
					if (f == null || f.buy || f.itemId != e.getKey() || placed.getTo() > unitsOf(f) || units <= 0)
					{
						summary.recipeOutputsDropped++;
						continue;
					}
					List<Piece> in = pieces(f, placed);
					V1Baseline.Part of = placed;
					in.forEach(q -> outs.add(new Out(e.getKey(), of, q, in.size() == 1)));
					total += units;
				}
			}
			if (outs.isEmpty())
			{
				summary.recipeFlipsSkipped++;
				continue;
			}
			int made = 0;
			java.util.Set<Integer> outItems = new java.util.HashSet<>();
			for (Out o : outs)
			{
				outItems.add(o.itemId);
			}
			if (outItems.size() > 1)
			{
				made = coProductDecision(builder, n, r, lots, outs, now);
			}
			else
			{
				long at = 0;
				for (Out o : outs)
				{
					long from = at;
					at += o.units();
					Map<Integer, List<Lot>> mine = new LinkedHashMap<>();
					for (Map.Entry<Integer, List<Lot>> e : lots.entrySet())
					{
						List<Lot> slice = slice(e.getValue(), from, at, total);
						if (!slice.isEmpty())
						{
							mine.put(e.getKey(), slice);
						}
					}
					long oc = share(r.getCoinCost(), from, at, total);
					if (decision(builder, id("rd", n + "|" + o.key), o, mine, oc,
						Collections.emptyList(), 0, now))
					{
						made++;
					}
				}
			}
			if (made == 0)
			{
				summary.recipeFlipsSkipped++;
			}
		}
	}

	/** Units [from, to) of {@code total}, scaled to an ingredient's lots: the conserving share of each lot, in order. */
	static List<Lot> slice(List<Lot> lots, long from, long to, long total)
	{
		long all = 0;
		for (Lot l : lots)
		{
			all += l.units;
		}
		long a = floorShare(all, from, total);
		long b = floorShare(all, to, total);
		List<Lot> out = new ArrayList<>();
		long at = 0;
		for (Lot l : lots)
		{
			long x = Math.max(a, at);
			long y = Math.min(b, at + l.units);
			if (x < y)
			{
				out.add(new Lot(l.itemId, l.tradeId, l.seq, y - x, l.arrival));
			}
			at += l.units;
		}
		return out;
	}

	/**
	 * A flip that made several items: one decision on its main sale (the part v1 sold for most), every other item sold
	 * a co-product of its own weighted by its v1 proceeds; the engine matches their sales (a craft lot of that item,
	 * available from the ingredients' time). A main sale that filled in several parts has one for each, with its share.
	 */
	private int coProductDecision(JournalBuilder builder, String n, V1Baseline.RecipeSlice r, Map<Integer, List<Lot>> lots,
		List<Out> outs, long now) throws IOException
	{
		Out main = null;
		long best = -1;
		for (Out o : outs)
		{
			long v = (o.part.getTo() - o.part.getFrom()) * o.part.getPreTaxPrice();
			if (v > best)
			{
				best = v;
				main = o;
			}
		}
		List<Out> mains = new ArrayList<>();
		Map<Integer, long[]> co = new LinkedHashMap<>();
		for (Out o : outs)
		{
			if (o.part == main.part)
			{
				mains.add(o);
				continue;
			}
			if (o.itemId == main.itemId)
			{
				// another offer of the main item: a co-product is another item; that sale stays with the engine
				summary.recipeOutputsDropped++;
				continue;
			}
			long[] c = co.computeIfAbsent(o.itemId, k -> new long[2]);
			c[0] += o.units();
			c[1] += o.units() * o.part.getPreTaxPrice();
		}
		long total = main.part.getTo() - main.part.getFrom();
		long at = 0;
		int made = 0;
		for (Out o : mains)
		{
			long from = at;
			at += o.units();
			long to = at;
			String id = id("rd", n + "|" + o.key);
			List<RecipeNode.CoProduct> coProducts = new ArrayList<>();
			int k = 0;
			for (Map.Entry<Integer, long[]> e : co.entrySet())
			{
				long units = share(e.getValue()[0], from, to, total);
				if (units > 0)
				{
					coProducts.add(new RecipeNode.CoProduct(e.getKey(), units, "m:" + id + ".co" + k++,
						Math.max(1, Math.min(RecipeNode.MAX_WEIGHT, share(e.getValue()[1], from, to, total)))));
				}
			}
			Map<Integer, List<Lot>> mine = new LinkedHashMap<>();
			lots.forEach((item, l) -> mine.put(item, slice(l, from, to, total)));
			made += decision(builder, id, o, mine, share(r.getCoinCost(), from, to, total), coProducts,
				Math.max(1, Math.min(RecipeNode.MAX_WEIGHT, share(best, from, to, total))), now) ? 1 : 0;
		}
		return made;
	}

	private static long share(long all, long from, long to, long total)
	{
		return floorShare(all, to, total) - floorShare(all, from, total);
	}

	/**
	 * One pinned recipe decision on sold part {@code o}: a leaf per buy with the units v1 consumed from it (explicit
	 * lots), a FIFO leaf for units without a usable buy. False when it has nothing to make the sale from.
	 */
	private boolean decision(JournalBuilder builder, String id, Out o, Map<Integer, List<Lot>> lots, long otherCost,
		List<RecipeNode.CoProduct> coProducts, long weight, long now) throws IOException
	{
		RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(o.itemId).qty(o.units()).otherCost(otherCost);
		if (!coProducts.isEmpty())
		{
			root.weight(weight);
			for (RecipeNode.CoProduct c : coProducts)
			{
				root.coProduct(c);
			}
		}
		List<String> refs = new ArrayList<>();
		long arrival = o.piece.fill.arrival;
		boolean any = false;
		for (Map.Entry<Integer, List<Lot>> e : lots.entrySet())
		{
			if (e.getKey() == o.itemId)
			{
				// v1 let an item be its own ingredient; a 2.0 tree can't (cycle): those units stay plain flips
				summary.recipeCycleUnits += e.getValue().stream().mapToLong(l -> l.units).sum();
				continue;
			}
			long fifo = 0;
			for (Lot l : e.getValue())
			{
				String ref = l.tradeId == null ? null : Refs.fill(l.tradeId, l.seq);
				if (ref == null || refs.contains(ref))
				{
					fifo += l.units;
					continue;
				}
				root.child(RecipeNode.builder().itemId(e.getKey()).qty(l.units).leg(refs.size()).build());
				refs.add(ref);
				arrival = Math.max(arrival, l.arrival);
				any = true;
			}
			if (fifo > 0)
			{
				root.child(RecipeNode.builder().itemId(e.getKey()).qty(fifo).build());
				any = true;
			}
		}
		if (!any && otherCost == 0)
		{
			summary.recipeOutputsDropped++;
			return false;
		}
		// dated when it could be made first, not now: another PC upgrades its copy of the 1.x file later, with the same id, and what the
		// player chose in 2.0 since is newer than what 1.x said
		long made = Math.min(arrival, now);
		add(builder, DecisionRecord.builder().id(id).account(account).type(DecisionType.EDIT).op(DecisionOp.RECIPE)
			.ref(Refs.fill(o.piece.fill.tradeId, o.piece.fill.seq)).from(o.piece.from).to(o.piece.to).refs(refs).tree(root.build())
			.pinned(true).madeAt(made).origin(Origin.MIGRATION).build(), made, null);
		summary.recipeDecisions++;
		return true;
	}
}
