package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.GroupRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TxKind;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * A recalculation skips what it doesn't need to look at: decisions it doesn't reach ({@link Reservations}) and sources
 * already as they should be ({@code Rematcher.rebuildLots}). Random histories of trades, recipes, swaps, write-offs,
 * moves, transfers, rematches and undos (also refused lines written again under the same id) check that it gives what
 * looking at everything gives. {@code -Dv2.recalculation.seeds=} runs more of them.
 */
public class RecalculationTest
{
	private static final String A = "1000000000000000001";
	private static final String B = "1000000000000000002";
	private static final int[] ITEMS = {100, 101, 102, 103, 104};
	private static final long T0 = 1_700_000_000_000L;
	private static final long H = 3_600_000L;
	private static final int SEEDS = Integer.getInteger("v2.recalculation.seeds", 60);

	@Test
	public void sameAsRestoringEverySource()
	{
		long recalculations = 0;
		int recipes = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			Program quick = new Program(seed, false);
			quick.run();
			Program full = new Program(seed, true);
			full.run();
			assertEquals("seed " + seed, full.log.toString(), quick.log.toString());
			// the lot index and the units' owners too (the random decisions may break other rules, in both alike)
			assertEquals("seed " + seed, full.ledger.checkInvariants(), quick.ledger.checkInvariants());
			recalculations += quick.ledger.stats.rematches;
			recipes += quick.ledger.transactions().stream().filter(t -> t.getType() == TxKind.RECIPE).count();
		}
		assertTrue(recalculations + " recalculations, " + recipes + " recipes", recalculations > SEEDS * 20L && recipes > SEEDS);
	}

	@Test
	public void everyDecisionReservesWhatItDidAmongAllOfThem()
	{
		long compared = 0;
		for (int seed = 1; seed <= SEEDS; seed++)
		{
			Program p = new Program(seed, false);
			p.checks = true;
			p.run();
			compared += p.compared;
		}
		assertTrue("reservations compared: " + compared, compared > SEEDS * 10L);
	}

	// ------------------------------------------------------------------ the reference: every decision, one after the other

	/** What each decision in force reserves, worked out for all of them in the order of their last edit. */
	private static Map<String, List<Seg>> reference(Ledger l)
	{
		LedgerState state = l.state;
		Map<String, List<Seg>> out = new LinkedHashMap<>();
		Map<Src, List<long[]>> taken = new IdentityHashMap<>();
		for (DecisionRecord d : state.inOrder())
		{
			Src target = l.decisionIndex.effective(d) ? l.sources.src(d.getRef()) : null;
			List<Seg> res = new ArrayList<>();
			if (target != null && !DecisionIndex.isEventOp(d.getOp()))
			{
				// a choice reserves nothing when its sale is hidden or later choices have all of its units
				boolean any = false;
				for (long u = d.getFrom(); target.usable && u < d.getTo(); u++)
				{
					any |= l.decisionIndex.decisionAt(target, u) == d;
				}
				target = any ? target : null;
			}
			if (target != null && (d.getOp() == DecisionOp.WRITEOFF || d.getOp() == DecisionOp.TRANSFER))
			{
				res.add(new Seg(target, d.getFrom(), d.getTo(), null, 0));
				taken.computeIfAbsent(target, k -> new ArrayList<>()).add(new long[]{d.getFrom(), d.getTo()});
			}
			else if (target != null && (d.getOp() == DecisionOp.SWAP_REVERSE || d.getOp() == DecisionOp.RECIPE))
			{
				boolean recipe = d.getOp() == DecisionOp.RECIPE;
				List<long[]> units = new ArrayList<>();
				for (long u = d.getFrom(); u < d.getTo(); u++)
				{
					if (l.decisionIndex.decisionAt(target, u) != d)
					{
						continue;
					}
					if (units.isEmpty() || units.get(units.size() - 1)[1] != u)
					{
						units.add(new long[]{u, u});
					}
					units.get(units.size() - 1)[1]++;
				}
				long need = recipe ? Long.MAX_VALUE : units.stream().mapToLong(r -> r[1] - r[0]).sum();
				Map<Integer, long[]> caps = recipe ? l.rematcher.recipes.explicitLotCaps(d, units) : Collections.emptyMap();
				for (int i = 0; i < d.getRefs().size(); i++)
				{
					Src s = l.sources.src(d.getRefs().get(i));
					long[] cap = caps.get(i);
					if (recipe)
					{
						need = cap != null ? cap[0] : Long.MAX_VALUE;
					}
					for (long u = 0; s != null && s.inflow && s.usable && u < s.qty && need > 0; u++)
					{
						long unit = u;
						if (taken.getOrDefault(s, Collections.emptyList()).stream().anyMatch(t -> t[0] <= unit && unit < t[1])
							|| s.segs.stream().anyMatch(g -> g.from <= unit && unit < g.to && g.owner != null && g.owner.isLegacy()))
						{
							continue;
						}
						taken.computeIfAbsent(s, k -> new ArrayList<>()).add(new long[]{u, u + 1});
						Seg last = res.isEmpty() ? null : res.get(res.size() - 1);
						if (last != null && last.src == s && last.to == u)
						{
							last.to++;
						}
						else
						{
							res.add(new Seg(s, u, u + 1, null, 0));
						}
						need -= need == Long.MAX_VALUE ? 0 : 1;
						if (cap != null)
						{
							cap[0]--;
						}
					}
				}
			}
			if (!res.isEmpty())
			{
				out.put(d.getId(), res);
			}
		}
		return out;
	}

	private static String text(Map<String, List<Seg>> reserved)
	{
		// ranges of one source that touch are one: the reference goes unit by unit
		StringBuilder sb = new StringBuilder();
		reserved.forEach((id, segs) -> {
			sb.append(id);
			Seg last = null;
			for (Seg g : segs)
			{
				if (last != null && last.src == g.src && last.to == g.from)
				{
					last = new Seg(g.src, last.from, g.to, null, 0);
					sb.setLength(sb.lastIndexOf(" "));
				}
				else
				{
					last = g;
				}
				sb.append(' ').append(last.src.ref).append('[').append(last.from).append(',').append(last.to).append(')');
			}
			sb.append('\n');
		});
		return sb.toString();
	}

	private static Reservations reservations(Ledger l)
	{
		return new Reservations(l.state, l.sources, l.decisionIndex, l.rematcher.recipes);
	}

	// ------------------------------------------------------------------ random histories

	private static final class Program
	{
		final Random r;
		final Ledger ledger = new Ledger(Ledger.DAY_MS, IdSource.sequential("x"), PriceSource.NONE);
		final StringBuilder log = new StringBuilder();
		final List<FillRecord> buys = new ArrayList<>();
		final List<FillRecord> sells = new ArrayList<>();
		final Map<String, DecisionRecord> made = new LinkedHashMap<>();
		final List<DecisionRecord> refused = new ArrayList<>();
		boolean checks;
		long compared;
		long now = T0;
		int ids;

		Program(long seed, boolean restoreAll)
		{
			r = new Random(seed);
			ledger.rematcher.restoreAll = restoreAll;
		}

		void run()
		{
			if (r.nextInt(3) == 0)
			{
				apply(A, DecisionRecord.builder().id("rule").type(DecisionType.RULE).op(DecisionOp.POLICY)
					.rule(Rule.builder().policy(PolicyType.SELL).addPool(Pool.FLIP).addPool(Pool.PERSONAL).build())
					.applyTo(ApplyTo.FUTURE_AND_PAST).since(T0).madeAt(T0).modifiedAt(T0).pinned(true).origin(Origin.USER).build());
			}
			if (r.nextInt(3) == 0)
			{
				apply(A, PolicyRecord.builder().id("policy").account(A).type(PolicyType.POOL).itemId(ITEMS[0]).pool(Pool.MERCH)
					.since(T0 + 100 * H).applyTo(ApplyTo.FUTURE).build());
			}
			if (r.nextInt(4) == 0)
			{
				apply(A, GroupRecord.builder().id("g").name("g").members(Arrays.asList(A, B)).build());
			}
			int steps = 60 + r.nextInt(100);
			for (int i = 0; i < steps; i++)
			{
				int roll = i < 12 ? 0 : r.nextInt(100);
				if (roll < 62)
				{
					trade();
				}
				else if (roll < 92)
				{
					DecisionRecord d = decision();
					apply(d.getAccount(), d);
				}
				else
				{
					List<DecisionRecord> batch = new ArrayList<>();
					for (int k = 2 + r.nextInt(6); k > 0; k--)
					{
						batch.add(decision());
					}
					log(ledger.applyAll(A, batch, now, (r, e) -> log.append("refused ").append(e.getMessage()).append('\n')));
					Set<String> known = ledger.decisions().stream().map(DecisionRecord::getId).collect(Collectors.toSet());
					batch.stream().filter(d -> known.contains(d.getId())).forEach(d -> made.put(d.getId(), d));
				}
				if (checks && i % 5 == 4)
				{
					compare();
				}
				if (i % 20 == 19 || i == steps - 1)
				{
					state();
				}
			}
		}

		/** All of them at once, and only what a recalculation of some books from some time reaches. */
		void compare()
		{
			Map<String, List<Seg>> all = reference(ledger);
			assertEquals(text(all), text(reservations(ledger).all()));
			for (int k = 0; k < 4; k++)
			{
				List<Book> books = new ArrayList<>(ledger.books().values());
				books.sort(Comparator.comparing(Book::key));
				Collections.shuffle(books, r);
				Set<Book> some = new HashSet<>(books.subList(0, r.nextInt(books.size() + 1)));
				OKey from = r.nextInt(4) == 0 ? OKey.MIN : new OKey(now - r.nextInt(200) * H, r.nextInt(3), 0, "", 0);
				Map<String, List<Seg>> expected = new LinkedHashMap<>();
				all.forEach((id, segs) -> {
					DecisionRecord d = ledger.state.decisions.get(id);
					Src s = ledger.sources.src(d.getRef());
					OKey at = DecisionIndex.isEventOp(d.getOp()) ? DecisionIndex.decisionKey(d) : s.key;
					if (some.contains(s.book) && at.compareTo(from) >= 0)
					{
						expected.put(id, segs);
					}
				});
				Reservations reached = reservations(ledger);
				Map<String, List<Seg>> actual = new LinkedHashMap<>();
				NavigableMap<Integer, DecisionRecord> ds = reached.replayed(some, from);
				// asked for in any order
				List<DecisionRecord> order = new ArrayList<>(ds.values());
				Collections.shuffle(order, r);
				order.forEach(reached::of);
				ds.values().stream().filter(d -> !reached.of(d).isEmpty()).forEach(d -> actual.put(d.getId(), reached.of(d)));
				assertEquals(text(expected), text(actual));
				compared += expected.size();
			}
		}

		void apply(String account, LedgerRecord x)
		{
			try
			{
				log(ledger.apply(account, x, now));
				if (x instanceof DecisionRecord)
				{
					made.put(((DecisionRecord) x).getId(), (DecisionRecord) x);
				}
			}
			catch (LedgerException e)
			{
				log.append("refused ").append(e.getMessage()).append('\n');
				if (x instanceof DecisionRecord)
				{
					refused.add((DecisionRecord) x);
				}
			}
		}

		void log(List<LedgerRecord> records)
		{
			records.forEach(x -> log.append(RecordCodec.encode(x)).append('\n'));
		}

		void state()
		{
			ledger.transactions().forEach(t -> log.append(RecordCodec.encode(t)).append('\n'));
			List<String> units = new ArrayList<>();
			ledger.openLots().forEach(u -> units.add(u + "@" + u.availableAt));
			ledger.unfunded().forEach(u -> units.add("missing " + u));
			Collections.sort(units);
			log.append(units).append('\n').append(ledger.profit()).append('\n');
		}

		void trade()
		{
			now += r.nextInt(5) == 0 ? 0 : H * (1 + r.nextInt(6));
			String account = r.nextInt(4) == 0 ? B : A;
			int item = ITEMS[r.nextInt(ITEMS.length)];
			boolean buy = r.nextInt(100) < 60;
			long qty = 1 + r.nextInt(12);
			long price = 90 + r.nextInt(40);
			int late = r.nextInt(12);
			// some within the window that recalculates by itself, some beyond it
			long at = late <= 1 ? now - (1 + r.nextInt(20)) * H : late == 2 ? now - (30 + r.nextInt(60)) * H : now;
			String id = "t" + ids++;
			TradeRecord.TradeRecordBuilder t = TradeRecord.builder().id(id).account(account).itemId(item).buy(buy).totalQty(qty)
				.filledQty(qty).spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at);
			if (r.nextInt(15) == 0)
			{
				t.pool(Pool.PERSONAL);
			}
			FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(account).itemId(item).buy(buy).qty(qty).spent(qty * price)
				.atMin(at).atMax(at).quality(Quality.LIVE).build();
			apply(account, t.build());
			apply(account, f);
			(buy ? buys : sells).add(f);
		}

		/** One of the fills, more often a recent one. */
		FillRecord any(List<FillRecord> fills)
		{
			int n = fills.size();
			return fills.get(r.nextInt(3) == 0 ? r.nextInt(n) : n - 1 - r.nextInt(Math.min(n, 8)));
		}

		DecisionRecord.DecisionRecordBuilder decision(DecisionOp op)
		{
			return DecisionRecord.builder().id("d" + ids++).account(A).type(DecisionType.EDIT).op(op).madeAt(now).modifiedAt(now)
				.pinned(r.nextBoolean()).origin(Origin.USER);
		}

		DecisionRecord decision()
		{
			int roll = r.nextInt(100);
			List<Ledger.OpenUnits> open = ledger.openLots();
			open.sort(Comparator.comparing(Ledger.OpenUnits::toString));
			if (sells.isEmpty() || buys.isEmpty())
			{
				return decision(DecisionOp.REMATCH).build();
			}
			if (roll < 42)
			{
				return recipe();
			}
			if (roll < 62 && !open.isEmpty())
			{
				Ledger.OpenUnits o = open.get(r.nextInt(open.size()));
				long from = o.from + r.nextInt((int) (o.to - o.from));
				DecisionOp op = new DecisionOp[]{DecisionOp.WRITEOFF, DecisionOp.MOVE, DecisionOp.TRANSFER}[r.nextInt(3)];
				DecisionRecord.DecisionRecordBuilder b = decision(op).account(o.account).itemId(o.itemId).ref(o.ref).from(from)
					.to(from + 1 + r.nextInt((int) (o.to - from)))
					.madeAt(r.nextInt(3) == 0 ? Math.min(now, o.orderTime + r.nextInt(40) * H) : now);
				return op == DecisionOp.WRITEOFF ? b.writeoffMode(r.nextBoolean() ? WriteoffMode.LOSS : WriteoffMode.CLOSE).build()
					: op == DecisionOp.MOVE ? b.pool(r.nextBoolean() ? Pool.PERSONAL : Pool.MERCH).build()
					: b.toAccount(o.account.equals(A) ? B : A).build();
			}
			FillRecord sale = any(sells);
			if (roll < 74)
			{
				DecisionRecord.DecisionRecordBuilder b = decision(DecisionOp.SWAP_REVERSE).account(sale.getAccount()).ref(sale.ref())
					.from(0L).to(1L + r.nextInt((int) (long) sale.getQty())).cascade(r.nextBoolean());
				for (int i = r.nextInt(3); i > 0; i--)
				{
					FillRecord x = any(buys);
					if (x.getItemId() == sale.getItemId())
					{
						b.addRef(x.ref());
					}
				}
				return b.build();
			}
			if (roll < 78)
			{
				return decision(r.nextBoolean() ? DecisionOp.SWAP_REGULAR : DecisionOp.PRODUCED).producedMode(ProducedMode.ZERO)
					.account(sale.getAccount()).ref(sale.ref()).from(0L).to(1L).build();
			}
			if (roll < 85)
			{
				DecisionOp op = new DecisionOp[]{DecisionOp.POOL_TRADE, DecisionOp.DELETE_TRADE, DecisionOp.INCLUDE_TRADE}[r.nextInt(3)];
				return decision(op).tradeId(any(r.nextBoolean() ? buys : sells).getTradeId())
					.pool(op != DecisionOp.POOL_TRADE ? null : r.nextBoolean() ? Pool.PERSONAL : Pool.FLIP).build();
			}
			if (roll < 88)
			{
				return decision(DecisionOp.REMATCH).itemId(r.nextBoolean() ? null : ITEMS[r.nextInt(ITEMS.length)])
					.since(r.nextBoolean() ? null : T0 + r.nextInt(200) * H).build();
			}
			if ((roll < 91 && !refused.isEmpty()) || made.isEmpty())
			{
				return refused.isEmpty() ? recipe() : refused.get(r.nextInt(refused.size())).toBuilder().modifiedAt(now).build();
			}
			List<DecisionRecord> all = new ArrayList<>(made.values());
			DecisionRecord x = all.get(r.nextInt(all.size()));
			return x.toBuilder().revertedAt(x.isActive() ? now : null).modifiedAt(now).build();
		}

		/** A sale made from buys named (shared with other recipes at times), units from any buy, crafted parts and co-products. */
		DecisionRecord recipe()
		{
			FillRecord sale = any(sells);
			long from = r.nextBoolean() ? 0 : r.nextInt((int) (long) sale.getQty());
			long to = r.nextBoolean() ? sale.getQty() : from + 1 + r.nextInt((int) (sale.getQty() - from));
			String id = "d" + ids++;
			RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(sale.getItemId()).qty(to - from)
				.otherCost(r.nextInt(3) == 0 ? 50 : 0);
			List<String> refs = new ArrayList<>();
			for (int i = r.nextInt(3); i >= 0; i--)
			{
				int item = ITEMS[r.nextInt(ITEMS.length)];
				if (item == sale.getItemId())
				{
					continue;
				}
				long qty = 1 + r.nextInt(8);
				RecipeNode.RecipeNodeBuilder part = RecipeNode.builder().itemId(item).qty(qty);
				int kind = r.nextInt(9);
				for (int k = kind < 6 ? 1 + r.nextInt(2) : 0; k > 0; k--)
				{
					buys.stream().filter(b -> b.getItemId() == item && b.getAccount().equals(sale.getAccount()) && !refs.contains(b.ref()))
						.skip(r.nextInt(4)).findFirst().ifPresent(b -> {
							part.leg(refs.size());
							refs.add(b.ref());
						});
				}
				if (kind == 6)
				{
					part.produced(qty + 1 + r.nextInt(3)).leftover("m:" + id + ".l" + i).otherCost(5);
				}
				root.child(part.build());
			}
			int other = ITEMS[r.nextInt(ITEMS.length)];
			if (r.nextInt(4) == 0 && other != sale.getItemId())
			{
				root.weight(3).coProduct(new RecipeNode.CoProduct(other, 1 + r.nextInt(5), "m:" + id + ".co", 2));
			}
			return decision(DecisionOp.RECIPE).id(id).account(sale.getAccount()).ref(sale.ref()).from(from).to(to).refs(refs)
				.tree(root.build()).build();
		}
	}
}
