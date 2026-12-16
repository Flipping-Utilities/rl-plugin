package com.flippingutilities.v2.migration;

import com.flippingutilities.model.AccountData;
import com.flippingutilities.model.FlippingItem;
import com.flippingutilities.v2.ledger.IdSource;
import com.flippingutilities.v2.ledger.Ledger;
import com.flippingutilities.v2.ledger.LedgerException;
import com.flippingutilities.v2.ledger.PriceSource;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Refs;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.VoidRecord;
import com.flippingutilities.v2.storage.AccountStore;
import com.flippingutilities.v2.storage.ProfileStore;
import com.flippingutilities.v2.storage.StoreOptions;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import net.runelite.http.api.RuneLiteAPI;
import org.junit.Assume;
import org.junit.Test;

/**
 * Opt-in diagnostic for docs/v2/recalc-gap.md: recalculates each corpus file and prints, per item, the v1 header's
 * parts against what the engine derived (aggregates and item names only). Run with
 * {@code RECALC_GAP=1 ./gradlew test --tests '*RecalcGapReport*'} ({@code RECALC_GAP_OUT} = report file).
 */
public class RecalcGapReport
{
	@Test
	public void report() throws Exception
	{
		Assume.assumeTrue("set RECALC_GAP=1", System.getenv("RECALC_GAP") != null);
		MigrationCorpus.assumePresent();
		String out = System.getenv("RECALC_GAP_OUT");
		PrintStream ps = out == null ? System.out : new PrintStream(Files.newOutputStream(Paths.get(out)), true, "UTF-8");
		String only = System.getenv("W3_ONLY");
		for (String name : MigrationCorpus.ACCOUNTS)
		{
			if (only == null || only.equals(name))
			{
				report(name, ps);
			}
		}
	}

	static final class ItemRow
	{
		String name;
		long v1Items;
		long v1Recipe;
		final Map<TxKind, Long> v2 = new EnumMap<>(TxKind.class);
		long missingQty;
		long missingProceeds;
		long openQty;
		long openCost;
		long recipeIn;

		long v1()
		{
			return v1Items + v1Recipe;
		}

		long v2()
		{
			return v2.values().stream().mapToLong(Long::longValue).sum();
		}
	}

	static void report(String name, PrintStream ps) throws Exception
	{
		Path root = MigrationCorpus.rootWith(name);
		String hash = "4242";
		AccountData data = V1Baseline.load(MigrationCorpus.fp(root.resolve(name + ".json")), RuneLiteAPI.GSON);
		Map<Integer, String> names = new HashMap<>();
		for (FlippingItem it : data.getTrades())
		{
			names.put(it.getItemId(), it.getItemName());
		}
		Map<Integer, long[]> steps = RecalcGapChain.v1Steps(data);
		data = null;
		try (ProfileStore profile = new ProfileStore(MigrationCorpus.fp(root), StoreOptions.defaults()))
		{
			Migrator.Baseline base = Migrator.baseline(profile, name + ".json", RuneLiteAPI.GSON);
			V1Baseline.Result b = base.getResult();
			Migrator.Outcome o = Migrator.migrate(profile, name + ".json", hash, name, "osrs", MigrationMode.RECALC,
				Collections.emptyMap(), MigrationCorpusTest.CUTOVER, RuneLiteAPI.GSON, base, false, null, false);

			Ledger plain = new Ledger(Ledger.DAY_MS, IdSource.random(), PriceSource.NONE);
			Map<String, TradeRecord> trades = new HashMap<>();
			Map<String, FillRecord> fills = new HashMap<>();
			long[] refused = {0};
			AccountStore acct = profile.account(hash);
			acct.loadAll(e ->
			{
				LedgerRecord r = e.getRecord();
				if (r instanceof TradeRecord)
				{
					trades.put(((TradeRecord) r).getId(), (TradeRecord) r);
				}
				else if (r instanceof FillRecord)
				{
					fills.put(Refs.fill(((FillRecord) r).getTradeId(), ((FillRecord) r).getSeq()), (FillRecord) r);
				}
				if (!(r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() != Method.LEGACY)
					&& !(r instanceof VoidRecord))
				{
					try
					{
						plain.apply(hash, r, e.getArrivedAt());
					}
					catch (LedgerException ex)
					{
						refused[0]++;
					}
				}
			});

			Map<Integer, ItemRow> rows = new TreeMap<>();
			java.util.function.IntFunction<ItemRow> row = it -> rows.computeIfAbsent(it, k ->
			{
				ItemRow x = new ItemRow();
				x.name = names.getOrDefault(k, "#" + k);
				return x;
			});
			b.getByItem().forEach((it, p) -> row.apply(it).v1Items += p);
			for (V1Baseline.RecipeSlice r : b.getRecipes())
			{
				if (!r.getOutputs().isEmpty())
				{
					row.apply(r.getOutputs().keySet().iterator().next()).v1Recipe += r.getProfit();
				}
			}
			Map<TxKind, long[]> kinds = new EnumMap<>(TxKind.class);
			java.util.Set<Integer> detail = new java.util.HashSet<>();
			String gi = System.getenv("GAP_ITEMS");
			if (gi != null)
			{
				for (String s : gi.split(","))
				{
					detail.add(Integer.parseInt(s.trim()));
				}
			}
			if (!detail.isEmpty())
			{
				Map<String, long[]> v1Shapes = new TreeMap<>();
				for (V1Baseline.RecipeSlice r : b.getRecipes())
				{
					if (r.getOutputs().isEmpty() || java.util.Collections.disjoint(detail, r.getOutputs().keySet())
						&& java.util.Collections.disjoint(detail, r.getInputs().keySet()))
					{
						continue;
					}
					StringBuilder sb = new StringBuilder();
					long inQ = 0;
					long inC = 0;
					for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getInputs().entrySet())
					{
						long q = e.getValue().stream().mapToLong(p -> p.getTo() - p.getFrom()).sum();
						sb.append(names.getOrDefault(e.getKey(), "#" + e.getKey())).append(" x").append(q).append(" + ");
						inC += e.getValue().stream().mapToLong(p -> (p.getTo() - p.getFrom()) * p.getUnitPrice()).sum();
					}
					sb.append("coins ").append(r.getCoinCost() == 0 ? "0" : "!=0").append(" -> ");
					for (Map.Entry<Integer, List<V1Baseline.Part>> e : r.getOutputs().entrySet())
					{
						long q = e.getValue().stream().mapToLong(p -> p.getTo() - p.getFrom()).sum();
						sb.append(names.getOrDefault(e.getKey(), "#" + e.getKey())).append(" x").append(q).append(", ");
					}
					long[] v = v1Shapes.computeIfAbsent(sb.toString(), k -> new long[3]);
					v[0]++;
					v[1] += r.getProfit();
					v[2] += inC + r.getCoinCost();
				}
				ps.println("  v1 recipe flips touching " + detail + " (shape: count, profit, cost)");
				v1Shapes.forEach((k, v) -> ps.printf("    %4d %,16d %,16d  %s%n", v[0], v[1], v[2], k));
				Map<String, long[]> v2Shapes = new TreeMap<>();
				for (TransactionRecord x : plain.transactions())
				{
					if (x.getType() != TxKind.RECIPE || x.getTree() == null || !detail.contains(x.getTree().getItemId()))
					{
						continue;
					}
					Map<Integer, long[]> ins = new TreeMap<>();
					for (Leg l : x.getInputs())
					{
						FillRecord f = fills.get(l.getRef());
						int it = f == null ? -1 : f.getItemId();
						long[] a = ins.computeIfAbsent(it, k -> new long[3]);
						a[0] += l.getTo() - l.getFrom();
						if (f != null)
						{
							a[1] += MigrationBuild.floorShare(f.getSpent(), l.getTo(), f.getQty()) - MigrationBuild.floorShare(f.getSpent(), l.getFrom(), f.getQty());
							a[2] = Math.max(a[2], f.getAtMax());
						}
					}
					StringBuilder sb = new StringBuilder();
					ins.forEach((it, a) -> sb.append(names.getOrDefault(it, "#" + it)).append(" x").append(a[0]).append(" + "));
					long outQ = x.getOutputs().stream().mapToLong(l -> l.getTo() - l.getFrom()).sum();
					sb.append("-> ").append(names.getOrDefault(x.getTree().getItemId(), "?")).append(" x").append(outQ);
					long[] v = v2Shapes.computeIfAbsent(sb.toString(), k -> new long[4]);
					v[0]++;
					v[1] += x.getProfit() == null ? 0 : x.getProfit();
					v[2] += x.getCost() == null ? 0 : x.getCost();
					v[3] += x.getProceeds() == null ? 0 : x.getProceeds();
				}
				ps.println("  v2 recipe transactions for " + detail + " (shape: count, profit, cost, proceeds)");
				v2Shapes.forEach((k, v) -> ps.printf("    %4d %,16d %,16d %,16d  %s%n", v[0], v[1], v[2], v[3], k));
			}
			for (TransactionRecord x : plain.transactions())
			{
				int item = x.getTree() != null ? x.getTree().getItemId() : itemOf(x.getOutputs(), fills, itemOf(x.getInputs(), fills, 0));
				long p = x.getProfit() == null ? 0 : x.getProfit();
				row.apply(item).v2.merge(x.getType(), p, Long::sum);
				long[] k = kinds.computeIfAbsent(x.getType(), t -> new long[3]);
				k[0]++;
				k[1] += p;
				if (x.getProfit() == null)
				{
					k[2]++;
				}
				if (x.getType() == TxKind.RECIPE)
				{
					for (Leg l : x.getInputs())
					{
						FillRecord f = fills.get(l.getRef());
						if (f != null)
						{
							row.apply(f.getItemId()).recipeIn += l.getTo() - l.getFrom();
						}
					}
				}
			}
			long missQ = 0;
			long missP = 0;
			for (Ledger.OpenUnits u : plain.unfunded())
			{
				ItemRow r = row.apply(u.itemId);
				long q = u.to - u.from;
				Long v = u.value();
				r.missingQty += q;
				r.missingProceeds += v == null ? 0 : v;
				missQ += q;
				missP += v == null ? 0 : v;
			}
			long openQ = 0;
			long openC = 0;
			for (Ledger.OpenUnits u : plain.openLots())
			{
				ItemRow r = row.apply(u.itemId);
				long q = u.to - u.from;
				Long v = u.value();
				r.openQty += q;
				r.openCost += v == null ? 0 : v;
				openQ += q;
				openC += v == null ? 0 : v;
			}
			ps.printf("=== %s: v1 %,d (items %,d + recipe flips %,d, %d flips)  v2 recalc %,d  refused %d  explicitShort %d  build %s%n", name,
				b.getAllTime(), b.getItemsProfit(), b.getRecipeProfit(), b.getRecipes().size(), plain.profit(), refused[0], plain.stats.explicitShort,
				MigrationCorpusTest.summary(o.build));
			kinds.forEach((k, v) -> ps.printf("  v2 %-9s n=%,d profit=%,d unknown=%,d%n", k.wire(), v[0], v[1], v[2]));
			ps.printf("  missing buys: %,d units, %,d gp proceeds; open lots %,d units, %,d gp cost%n", missQ, missP, openQ, openC);
			Map<Integer, Long> s4 = RecalcGapChain.fillSteps(fills.values(), trades, plain.transactions());
			long[] tot = new long[RecalcGapChain.WIDTH + 2];
			java.util.Set<Integer> all = new java.util.TreeSet<>(steps.keySet());
			all.addAll(s4.keySet());
			all.addAll(rows.keySet());
			List<long[]> chainRows = new ArrayList<>();
			for (int it : all)
			{
				long[] v = steps.getOrDefault(it, new long[RecalcGapChain.WIDTH]).clone();
				long[] r = java.util.Arrays.copyOf(v, RecalcGapChain.WIDTH + 2);
				r[RecalcGapChain.S4] = s4.getOrDefault(it, 0L);
				ItemRow ir = rows.get(it);
				r[RecalcGapChain.WIDTH] = ir == null ? 0 : ir.v2.getOrDefault(TxKind.FLIP, 0L);
				r[RecalcGapChain.WIDTH + 1] = it;
				for (int i = 0; i < RecalcGapChain.WIDTH + 1; i++)
				{
					tot[i] += r[i];
				}
				chainRows.add(r);
			}
			ps.printf("  items part chain: S0 list order %,d | S1 time order %,d | S2 causal %,d (missing-buy effect %,d) | S3 per-fill tax %,d"
				+ " | S4 converted fills %,d | engine flips %,d%n", tot[0], tot[1], tot[2], tot[3], tot[4], tot[5], tot[6]);
			chainRows.sort((x, y) -> Long.compare(Math.abs(y[RecalcGapChain.WIDTH] - y[0]), Math.abs(x[RecalcGapChain.WIDTH] - x[0])));
			ps.printf("  %-36s %16s %16s %16s %16s %16s %16s %16s%n", "item", "S0 list", "S1 time", "S2 causal", "missing eff",
				"S3 tax", "S4 fills", "engine flips");
			for (long[] r : chainRows.subList(0, Math.min(Integer.getInteger("gap.top", 40), chainRows.size())))
			{
				ps.printf("  %-36.36s %,16d %,16d %,16d %,16d %,16d %,16d %,16d%n", names.getOrDefault((int) r[RecalcGapChain.WIDTH + 1], "?"),
					r[0], r[1], r[2], r[3], r[4], r[5], r[6]);
			}
			List<Map.Entry<Integer, ItemRow>> list = new ArrayList<>(rows.entrySet());
			list.sort((x, y) -> Long.compare(Math.abs(y.getValue().v2() - y.getValue().v1()), Math.abs(x.getValue().v2() - x.getValue().v1())));
			int changed = 0;
			for (Map.Entry<Integer, ItemRow> e : list)
			{
				if (e.getValue().v1() != e.getValue().v2())
				{
					changed++;
				}
			}
			ps.printf("  %d items change%n", changed);
			ps.printf("  %-36s %7s %16s %16s %16s %16s %16s %10s %16s %10s %16s%n", "item", "id", "v1 items", "v1 recipe",
				"v2 flip", "v2 recipe", "v2 other", "miss qty", "miss proceeds", "open qty", "open cost");
			int top = Integer.getInteger("gap.top", 40);
			for (Map.Entry<Integer, ItemRow> e : list.subList(0, Math.min(top, list.size())))
			{
				ItemRow r = e.getValue();
				long flip = r.v2.getOrDefault(TxKind.FLIP, 0L);
				long rec = r.v2.getOrDefault(TxKind.RECIPE, 0L);
				ps.printf("  %-36.36s %7d %,16d %,16d %,16d %,16d %,16d %,10d %,16d %,10d %,16d%n", r.name, e.getKey(), r.v1Items,
					r.v1Recipe, flip, rec, r.v2() - flip - rec, r.missingQty, r.missingProceeds, r.openQty, r.openCost);
			}
		}
	}

	static int itemOf(List<Leg> legs, Map<String, FillRecord> fills, int dflt)
	{
		for (Leg l : legs)
		{
			FillRecord f = fills.get(l.getRef());
			if (f != null)
			{
				return f.getItemId();
			}
		}
		return dflt;
	}
}
