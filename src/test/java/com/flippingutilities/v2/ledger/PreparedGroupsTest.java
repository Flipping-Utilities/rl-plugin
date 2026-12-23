package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Property: groups of choices prepared off the ledger thread and committed ({@link LedgerEngine#prepare},
 * {@link LedgerEngine#commit}, W4 bulk answers) write exactly what one engine command per group writes
 * ({@link LedgerEngine#applyAll}), and what the same choices applied one at a time write; the same after the answer is
 * undone; and a full rebuild and a reopen re-derive the journal with no divergence and no repair. Random histories over
 * two accounts and eight items (some facts late, some beyond the auto-rematch window); one group per item of random
 * write-offs, moves and transfers (some on units that aren't open, which the ledger refuses), as Unresolved's bulk
 * answers write them. With facts arriving between the check and the write, a group whose component they touched is
 * checked again: written when its effect is the same, refused otherwise, and the other groups are adopted as checked.
 * {@code -Dv2.prepared.seeds=} runs more seeds.
 */
public class PreparedGroupsTest
{
	static final String A = "1000000000000000001";
	static final String B = "1000000000000000002";
	static final int[] ITEMS = {4151, 561, 2, 453, 440, 1515, 1513, 2357};
	static final long T0 = EquivalenceKit.T0;
	static final long H = 3_600_000L;

	@Test
	public void preparedEqualsOneCommandPerGroupAndOneByOne()
	{
		int seeds = Integer.getInteger("v2.prepared.seeds", 30);
		List<String> failed = new ArrayList<>();
		int oneByOne = 0, refused = 0, adopted = 0;
		for (long seed = 1; seed <= seeds && failed.size() < 3; seed++)
		{
			World w = new World(seed);
			Engine prepared = w.engine();
			Engine perGroup = w.engine();
			Engine single = w.engine();
			List<List<DecisionRecord>> groups = w.groups(prepared.e);
			prepared.at(w.now);
			perGroup.at(w.now);
			single.at(w.now);
			long keep = seed % 3 == 0 ? 0 : Long.MAX_VALUE; // some runs keep nothing: the commit checks each group again
			List<LedgerEngine.Group> gs = prepared.groups(groups);
			prepared.e.prepare(gs, keep);
			prepared.e.commit(gs, true);
			boolean anyRefused = false;
			for (int k = 0; k < groups.size(); k++)
			{
				boolean wrote = perGroup.applyAll(groups.get(k));
				LedgerEngine.Group g = gs.get(k);
				anyRefused |= !wrote;
				refused += wrote ? 0 : 1;
				// a group of dismissals only is written without a recalculation (0); any other group recalculated once
				int once = g.neutral() ? 0 : 1;
				adopted += g.isCommitted() && g.getRecalculations() == once ? 1 : 0;
				if (wrote != g.isCommitted())
				{
					failed.add(seed + ": group " + k + " written per group " + wrote + ", prepared " + g.isCommitted() + " (" + g.getError() + ")");
				}
				if (keep > 0 && g.isCommitted() && g.getRecalculations() != once && !transfers(groups.subList(0, k)))
				{
					failed.add(seed + ": group " + k + " recalculated " + g.getRecalculations() + " times (nothing changed: adopt)");
				}
			}
			String d = prepared.diff(perGroup, "answer");
			if (d == null && !anyRefused)
			{
				oneByOne++;
				for (List<DecisionRecord> g : groups)
				{
					for (DecisionRecord x : g)
					{
						single.apply(x);
					}
				}
				d = prepared.diff(single, "one by one");
			}
			if (d == null)
			{
				// undo, as Unresolved does: every written group's lines reverted, last group first, whatever their effect
				w.now += H;
				perGroup.at(w.now);
				List<LedgerEngine.Group> undo = new ArrayList<>();
				for (int k = groups.size() - 1; k >= 0; k--)
				{
					if (!gs.get(k).isCommitted())
					{
						continue;
					}
					List<DecisionRecord> rev = w.revert(groups.get(k));
					undo.add(new LedgerEngine.Group(A, rev, item(groups.get(k))));
					perGroup.applyAll(rev);
				}
				prepared.at(w.now);
				prepared.e.prepare(undo, keep);
				prepared.e.commit(undo, false);
				for (LedgerEngine.Group g : undo)
				{
					if (!g.isCommitted())
					{
						d = "undo not written: " + g.getError();
					}
				}
				d = d != null ? d : prepared.diff(perGroup, "undo");
			}
			d = d != null ? d : prepared.replayCheck();
			if (d != null)
			{
				failed.add(seed + ": " + d);
			}
		}
		assertEquals("seeds where prepared groups differ", Collections.emptyList(), failed);
		assertTrue("some seeds compare with one by one", oneByOne > 0);
		assertTrue("some groups are refused by the ledger", refused > 0);
		assertTrue("prepared groups are adopted by the commit", adopted > 0);
	}

	/**
	 * Facts arriving between the check and the write: the groups whose components they touched are checked again (and
	 * written only with the same effect), the others are adopted as checked. The end state equals the facts first, then
	 * the groups that were written, one command each.
	 */
	@Test
	public void factsBetweenCheckAndWriteAreTakenIn()
	{
		int seeds = Integer.getInteger("v2.prepared.seeds", 30);
		List<String> failed = new ArrayList<>();
		int rechecked = 0, adopted = 0, changed = 0;
		for (long seed = 1; seed <= seeds && failed.size() < 3; seed++)
		{
			World w = new World(seed + 1000);
			Engine prepared = w.engine();
			Engine after = w.engine();
			List<List<DecisionRecord>> groups = w.groups(prepared.e);
			prepared.at(w.now);
			List<LedgerEngine.Group> gs = prepared.groups(groups);
			prepared.e.prepare(gs, Long.MAX_VALUE);
			List<Preview> checked = new ArrayList<>();
			gs.forEach(g -> checked.add(g.getPreview()));
			// live trades on some items, after the check
			List<Object[]> live = w.trades(2 + w.rnd.nextInt(4), 500);
			prepared.feed(live);
			after.feed(live);
			after.at(w.now);
			prepared.at(w.now);
			prepared.e.commit(gs, true);
			for (int k = 0; k < groups.size(); k++)
			{
				LedgerEngine.Group g = gs.get(k);
				if (checked.get(k) == null)
				{
					continue; // refused by the check: never written
				}
				Preview now = after.previewAll(groups.get(k));
				boolean same = checked.get(k).sameEffect(now);
				if (g.isCommitted() != same)
				{
					failed.add(seed + ": group " + k + " written " + g.isCommitted() + " but same effect " + same + " (" + g.getError() + ")");
				}
				if (g.isCommitted())
				{
					after.applyAll(groups.get(k));
					if (g.getRecalculations() == (g.neutral() ? 0 : 1))
					{
						adopted++;
					}
					else
					{
						rechecked++;
					}
				}
				else
				{
					changed++;
				}
			}
			String d = prepared.diff(after, "facts then groups");
			d = d != null ? d : prepared.replayCheck();
			if (d != null)
			{
				failed.add(seed + ": " + d);
			}
		}
		assertEquals("seeds where a write after facts differs", Collections.emptyList(), failed);
		assertTrue("some groups are checked again", rechecked > 0);
		assertTrue("untouched groups are adopted", adopted > 0);
		assertTrue("some groups changed and were refused", changed > 0);
	}

	/** True when some of these groups transfer: once written, the account's cluster grows and later groups are rechecked. */
	static boolean transfers(List<List<DecisionRecord>> groups)
	{
		return groups.stream().anyMatch(g -> g.stream().anyMatch(d -> d.getToAccount() != null));
	}

	static int[] item(List<DecisionRecord> g)
	{
		return new int[]{g.get(0).getItemId()};
	}

	/** One random history, fed to several engines. */
	static final class World
	{
		final Random rnd;
		final List<Object[]> history = new ArrayList<>();
		long now = T0;
		int ids;

		World(long seed)
		{
			rnd = new Random(seed);
			history.addAll(trades(40 + rnd.nextInt(60), 0));
		}

		List<Object[]> trades(int n, int base)
		{
			List<Object[]> out = new ArrayList<>();
			for (int i = 0; i < n; i++)
			{
				now += H + rnd.nextInt(6) * H;
				String acct = rnd.nextInt(4) == 0 ? B : A;
				int item = ITEMS[rnd.nextInt(ITEMS.length)];
				boolean buy = rnd.nextInt(100) < 62;
				long qty = 1 + rnd.nextInt(6);
				long price = 900 + rnd.nextInt(300);
				String id = "t" + base + "." + i;
				long at = now;
				int late = rnd.nextInt(10);
				if (late == 0)
				{
					at = now - (1 + rnd.nextInt(8)) * H;
				}
				else if (late == 1)
				{
					at = now - (30 + rnd.nextInt(40)) * H;
				}
				TradeRecord t = TradeRecord.builder().id(id).account(acct).itemId(item).buy(buy).totalQty(qty).filledQty(qty)
					.spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build();
				FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(acct).itemId(item).buy(buy).qty(qty)
					.spent(qty * price).atMin(at).atMax(at).quality(Quality.LIVE).build();
				out.add(new Object[]{acct, t, now});
				out.add(new Object[]{acct, f, now});
			}
			return out;
		}

		Engine engine()
		{
			Engine e = new Engine();
			e.feed(history);
			e.at(now);
			return e;
		}

		/** One group per item: write-offs, moves and transfers of account A's lots of it (some on units not open). */
		List<List<DecisionRecord>> groups(LedgerEngine e)
		{
			now += H;
			Map<Integer, List<Ledger.OpenUnits>> byItem = new TreeMap<>();
			for (Ledger.OpenUnits u : e.hotLedger().openLots())
			{
				if (A.equals(u.account))
				{
					byItem.computeIfAbsent(u.itemId, k -> new ArrayList<>()).add(u);
				}
			}
			List<List<DecisionRecord>> out = new ArrayList<>();
			for (Map.Entry<Integer, List<Ledger.OpenUnits>> en : byItem.entrySet())
			{
				if (rnd.nextInt(5) == 0)
				{
					continue;
				}
				List<DecisionRecord> g = new ArrayList<>();
				for (Ledger.OpenUnits o : en.getValue())
				{
					if (rnd.nextInt(3) == 0)
					{
						continue;
					}
					long from = o.from + (o.to - o.from > 1 && rnd.nextBoolean() ? rnd.nextInt((int) (o.to - o.from)) : 0);
					long to = from + 1 + rnd.nextInt((int) (o.to - from));
					if (rnd.nextInt(12) == 0)
					{
						from = 0;
						to = 1; // maybe not open: the ledger refuses the group
					}
					long madeAt = rnd.nextBoolean() ? now : Math.max(o.orderTime, now - rnd.nextInt(48) * H);
					DecisionRecord.DecisionRecordBuilder b = DecisionRecord.builder().id("d" + (ids++)).account(o.account)
						.type(DecisionType.ANSWER).madeAt(madeAt).modifiedAt(now).origin(Origin.BULK).ref(o.ref).from(from).to(to)
						.itemId(o.itemId).key("k" + o.itemId);
					int op = rnd.nextInt(8);
					if (op < 4)
					{
						b.op(DecisionOp.WRITEOFF).writeoffMode(rnd.nextBoolean() ? WriteoffMode.LOSS : WriteoffMode.CLOSE).reason("consumed");
					}
					else if (op < 7)
					{
						b.op(DecisionOp.MOVE).pool(rnd.nextBoolean() ? Pool.PERSONAL : Pool.MERCH);
					}
					else
					{
						b.op(DecisionOp.TRANSFER).toAccount(B);
					}
					g.add(b.build());
				}
				if (rnd.nextInt(6) == 0)
				{
					g.add(DecisionRecord.builder().id("d" + (ids++)).account(A).type(DecisionType.DISMISS).op(DecisionOp.NONE)
						.key("stale:" + en.getKey()).itemId(en.getKey()).madeAt(now).modifiedAt(now).origin(Origin.BULK).build());
				}
				if (!g.isEmpty())
				{
					out.add(g);
				}
			}
			return out;
		}

		List<DecisionRecord> revert(List<DecisionRecord> g)
		{
			List<DecisionRecord> out = new ArrayList<>();
			for (DecisionRecord d : g)
			{
				out.add(d.toBuilder().revertedAt(now).modifiedAt(now).build());
			}
			return out;
		}
	}

	/** An engine over its own store. */
	static final class Engine
	{
		final InMemoryLedgerStore store;
		final AtomicLong clock = new AtomicLong(T0);
		final LedgerEngine e;

		Engine()
		{
			this(new InMemoryLedgerStore());
		}

		Engine(InMemoryLedgerStore store)
		{
			this.store = store;
			this.e = EngineKit.engine(store, clock, Ledger.DAY_MS);
			e.open().join();
		}

		void at(long t)
		{
			clock.set(t);
		}

		void feed(List<Object[]> lines)
		{
			for (Object[] o : lines)
			{
				clock.set((Long) o[2]);
				e.append((String) o[0], Collections.singletonList((LedgerRecord) o[1])).join();
			}
		}

		List<LedgerEngine.Group> groups(List<List<DecisionRecord>> groups)
		{
			List<LedgerEngine.Group> out = new ArrayList<>();
			for (List<DecisionRecord> g : groups)
			{
				out.add(new LedgerEngine.Group(A, g, item(g)));
			}
			return out;
		}

		boolean applyAll(List<DecisionRecord> g)
		{
			try
			{
				e.applyAll(A, g, item(g)).join();
				return true;
			}
			catch (CompletionException x)
			{
				if (!(x.getCause() instanceof LedgerException))
				{
					throw x;
				}
				return false;
			}
		}

		Preview previewAll(List<DecisionRecord> g)
		{
			try
			{
				return e.previewAll(A, g, item(g)).join();
			}
			catch (CompletionException x)
			{
				return null;
			}
		}

		void apply(DecisionRecord d)
		{
			try
			{
				e.apply(A, d, d.getItemId()).join();
			}
			catch (CompletionException x)
			{
				if (!(x.getCause() instanceof LedgerException))
				{
					throw x;
				}
			}
		}

		/** Journaled transactions, open lots, missing buys and totals compared with another engine's. */
		String diff(Engine o, String where)
		{
			try
			{
				List<String> a = EngineKit.signatures(EngineKit.journaled(store).values());
				List<String> b = EngineKit.signatures(EngineKit.journaled(o.store).values());
				if (!a.equals(b))
				{
					return where + ": journaled transactions " + BatchEquivalenceTest.multisetDiff(b, a);
				}
			}
			catch (java.io.IOException x)
			{
				throw new java.io.UncheckedIOException(x);
			}
			Map<String, Long> la = EngineKit.lots(e.hotLedger().openLots());
			Map<String, Long> lb = EngineKit.lots(o.e.hotLedger().openLots());
			if (!la.equals(lb))
			{
				return where + ": open lots " + la + " vs " + lb;
			}
			String ua = String.valueOf(unresolved(e.snapshot()));
			String ub = String.valueOf(unresolved(o.e.snapshot()));
			if (!ua.equals(ub))
			{
				return where + ": missing buys " + ua + " vs " + ub;
			}
			PeriodTotals ta = e.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join();
			PeriodTotals tb = o.e.totals(0, LedgerEngine.MAX_TOTALS_MS, null).join();
			if (!ta.getTotal().equals(tb.getTotal()))
			{
				return where + ": totals " + ta.getTotal() + " vs " + tb.getTotal();
			}
			String pa = positions(e.snapshot());
			String pb = positions(o.e.snapshot());
			if (!pa.equals(pb))
			{
				return where + ": snapshot positions " + BatchEquivalenceTest.firstDiff(pb, pa);
			}
			return null;
		}

		static Map<String, List<Long>> unresolved(LedgerSnapshot s)
		{
			Map<String, List<Long>> out = new TreeMap<>();
			s.getUnresolved().forEach((a, v) -> out.put(a, java.util.Arrays.asList(v[0], v[1])));
			return out;
		}

		static String positions(LedgerSnapshot s)
		{
			StringBuilder sb = new StringBuilder();
			s.getPositions().forEach((a, m) -> m.forEach((i, p) -> sb.append(a).append('|').append(i).append(' ')
				.append(p.getHeldQty()).append(' ').append(p.getCostTotal()).append(' ').append(p.getUnknownCostQty()).append(' ')
				.append(EngineKit.lots(p.getOpenLots())).append(';')));
			return sb.toString();
		}

		/** No repair by the writer, and a full rebuild and a reopen derive exactly the journaled transactions. */
		String replayCheck()
		{
			e.flush().join();
			if (e.stats.repairs != 0)
			{
				return "writer repairs " + e.stats.repairs;
			}
			for (boolean derived : new boolean[]{false, true})
			{
				LedgerEngine r = EngineKit.engine(derived ? store : new FollowPropertyTest.NoDerived(store), clock, Ledger.DAY_MS);
				r.setReadOnly(true);
				r.open().join();
				for (String a : store.accounts())
				{
					r.rebuild(a).join();
				}
				if (r.readOnlyDivergences() != 0)
				{
					return (derived ? "reopen" : "full rebuild") + ": " + r.readOnlyDivergences() + " divergences";
				}
				r.close();
			}
			return null;
		}
	}
}
