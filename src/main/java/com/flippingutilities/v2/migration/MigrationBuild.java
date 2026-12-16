package com.flippingutilities.v2.migration;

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
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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

	/** What the user carries into 2.0 for one item. */
	public static final class CarryIn
	{
		public final long qty;
		public final Pool pool;

		public CarryIn(long qty, Pool pool)
		{
			this.qty = qty;
			this.pool = pool == null ? Pool.FLIP : pool;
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
		/** Units [from, to) already used by a legacy leg or carried in, as a sorted list of ranges. */
		final List<long[]> used = new ArrayList<>();

		Fill(FillRecord f)
		{
			tradeId = f.getTradeId();
			itemId = f.getItemId();
			buy = f.isBuy();
			qty = f.getQty();
			spent = f.getSpent();
			atMin = f.getAtMin();
			atMax = f.getAtMax();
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
	private java.util.function.LongConsumer progress;
	private long tradesSeen;

	/** Told the number of v1 orders converted so far, every 500 (the upgrade's progress line). */
	public void setProgress(java.util.function.LongConsumer progress)
	{
		this.progress = progress;
	}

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

	/** Everything this build journaled after the facts (tests). */
	public List<LedgerRecord> emitted()
	{
		return emitted;
	}

	@Override
	public void fact(LedgerRecord record)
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
				fills.put(f.getTradeId(), new Fill(f));
			}
		}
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
		switch (mode)
		{
			case RECALC:
				recipeDecisions(builder);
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

	private void add(JournalBuilder builder, LedgerRecord r, long arrival, int[] items) throws IOException
	{
		List<String> problems = RecordValidator.problems(r);
		if (!problems.isEmpty())
		{
			summary.invalid++;
			log.warn("migration record dropped ({}): {}", problems, r);
			return;
		}
		builder.add(r, arrival, tags(r, items));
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
		if (f == null || t == null || t.isExcluded() || t.isDeleted())
		{
			return null;
		}
		return f;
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
		String id = kind + "-" + UUID.nameUUIDFromBytes((account + "|" + key).getBytes(StandardCharsets.UTF_8));
		for (int n = 2; !usedIds.add(id); n++)
		{
			id = kind + "-" + UUID.nameUUIDFromBytes((account + "|" + key + "|" + n).getBytes(StandardCharsets.UTF_8));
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
				if (outQ == want)
				{
					ins = Collections.emptyList();
				}
				else
				{
					outs = Collections.emptyList();
				}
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
		int n = 0;
		for (V1Baseline.RecipeSlice r : baseline.getRecipes())
		{
			TransactionRecord.TransactionRecordBuilder x = TransactionRecord.builder()
				.id(id("lr", r.getTime() + "|" + (n++))).account(account).type(TxKind.RECIPE).method(Method.LEGACY)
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
				long q = Math.min(want - got, p.getTo() - p.getFrom());
				for (long[] r : f.take(p.getTo() - q, p.getTo()))
				{
					got += r[1] - r[0];
					if (e.getValue().pool != Pool.FLIP)
					{
						summary.moves++;
						add(builder, DecisionRecord.builder().id(id("ci", f.tradeId + "|" + r[0])).account(account)
							.type(DecisionType.EDIT).op(DecisionOp.MOVE).ref(Refs.fill(f.tradeId, 0)).from(r[0]).to(r[1])
							.pool(e.getValue().pool).pinned(true).madeAt(cutover).origin(Origin.MIGRATION).build(), cutover, null);
					}
				}
			}
			if (got > 0)
			{
				summary.carried.put(e.getKey(), got);
			}
		}
		// the rest of every buy before the cutover: closed, profit 0
		Map<Integer, List<Leg>> byItem = new TreeMap<>();
		Map<Integer, long[]> costs = new HashMap<>();
		for (Fill f : fills.values())
		{
			TradeRecord t = trades.get(f.tradeId);
			if (!f.buy || t == null || t.isExcluded() || t.isDeleted() || f.atMin >= cutover)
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
					.id(id("lc", e.getKey() + "|" + part)).account(account).type(TxKind.WRITEOFF).method(Method.LEGACY)
					.provenance("legacy@1").writeoffMode(WriteoffMode.CLOSE).reason(WHY_OLDER).cost(cost).proceeds(0L)
					.profit(0L).openedAt(Math.min(c[2], cutover)).closedAt(cutover).createdAt(cutover);
				for (Leg l : chunk)
				{
					x.input(l);
				}
				summary.closes++;
				add(builder, x.build(), cutover, null);
			}
			summary.olderThan2.put(e.getKey(), new long[]{c[0], c[1]});
		}
	}

	// ------------------------------------------------------------------ recalculate: v1 recipe flips as decisions

	/**
	 * Each consumed output part (a sale) becomes one pinned recipe decision on those sale units; its ingredients are
	 * the flip's inputs, shared out over the flip's output parts by units (exact conserving shares), and taken by the
	 * engine from causal FIFO lots of each ingredient.
	 * <p>
	 * Each decision arrives with its sale (same arrival, journaled right after it): replayed in arrival order, it only
	 * re-matches the few sources after the sale instead of the whole book (2,000 decisions at the cutover made the
	 * first rebuild of a large history quadratic).
	 */
	private void recipeDecisions(JournalBuilder builder) throws IOException
	{
		V1Baseline.ConsumptionCursor cursor = new V1Baseline.ConsumptionCursor();
		int n = 0;
		for (V1Baseline.RecipeSlice r : baseline.getRecipes())
		{
			n++;
			Map<Integer, Long> inputs = new LinkedHashMap<>();
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getInputs().entrySet())
			{
				for (V1Baseline.Part p : e.getValue())
				{
					cursor.place(p);
					inputs.merge(e.getKey(), p.getTo() - p.getFrom(), Long::sum);
				}
			}
			List<Object[]> outs = new ArrayList<>();
			long total = 0;
			for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getOutputs().entrySet())
			{
				for (V1Baseline.Part p : e.getValue())
				{
					V1Baseline.Part placed = cursor.place(p);
					outs.add(new Object[]{e.getKey(), placed});
					total += placed.getTo() - placed.getFrom();
				}
			}
			int made = 0;
			long at = 0;
			for (Object[] o : outs)
			{
				int item = (Integer) o[0];
				V1Baseline.Part p = (V1Baseline.Part) o[1];
				long units = p.getTo() - p.getFrom();
				long from = at;
				at += units;
				Fill f = fillOf(p.getUuid());
				if (f == null || f.buy || p.getTo() > f.qty || units <= 0)
				{
					continue;
				}
				RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(item).qty(units)
					.otherCost(floorShare(r.getCoinCost(), at, total) - floorShare(r.getCoinCost(), from, total));
				boolean any = false;
				for (Map.Entry<Integer, Long> in : inputs.entrySet())
				{
					long q = floorShare(in.getValue(), at, total) - floorShare(in.getValue(), from, total);
					if (q > 0 && in.getKey() != item)
					{
						root.child(RecipeNode.builder().itemId(in.getKey()).qty(q).build());
						any = true;
					}
				}
				RecipeNode tree = root.build();
				if (!any && tree.getOtherCost() == 0)
				{
					continue;
				}
				add(builder, DecisionRecord.builder().id(id("rd", n + "|" + p.getUuid() + "|" + p.getFrom())).account(account)
					.type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref(Refs.fill(f.tradeId, 0)).from(p.getFrom()).to(p.getTo())
					.tree(tree).pinned(true).madeAt(cutover).origin(Origin.MIGRATION).build(), f.atMax, null);
				made++;
				summary.recipeDecisions++;
			}
			if (made == 0)
			{
				summary.recipeFlipsSkipped++;
			}
		}
	}
}
