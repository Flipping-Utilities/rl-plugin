package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.ApplyTo;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.PolicyType;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.ProducedMode;
import com.flippingutilities.v2.model.Quality;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.Rule;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TradeState;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.WriteoffMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Property: a batch of decisions applied together ({@link Ledger#applyAll}, one shared recalculation per run) equals the
 * same decisions applied one by one ({@link Ledger#apply} each): the same lines refused, the same transactions, open
 * lots, missing buys and engine movements, and the same again after the batch is undone (batched and one by one).
 * Random histories over two accounts and two items (some facts late, some beyond the auto-rematch window), random
 * batches of write-offs, moves and transfers (open units or not, dated now or in the past), swaps, produced, trade
 * pool / delete / include, dismissals, undos and re-applies, with or without a rule that sells from Kept (so a move can
 * change what a sale takes). The engine part checks that a batch journaled by the engine is re-derived identically by a
 * full rebuild from the journals (a replay applies the run together again) and by a reopen.
 * {@code -Dv2.batch.seeds=} runs more seeds, {@code -Dv2.batch.seed=} replays one (and prints its batches),
 * {@code -Dv2.batch.nolocked=true} keeps late facts within the window.
 */
public class BatchEquivalenceTest
{
	static final String A = "1000000000000000001";
	static final String B = "1000000000000000002";
	static final int[] ITEMS = {4151, 561};
	static final long T0 = EquivalenceKit.T0;
	static final long H = 3_600_000L;

	@Test
	public void batchedEqualsOneByOne()
	{
		Long one = Long.getLong("v2.batch.seed");
		int seeds = Integer.getInteger("v2.batch.seeds", 300);
		List<String> failed = new ArrayList<>();
		long[] totals = new long[6];
		for (long seed = 1; seed <= (one != null ? 1 : seeds); seed++)
		{
			long s = one != null ? one : seed;
			String diff = new Run(s, totals).go();
			if (diff != null)
			{
				failed.add(s + ": " + diff);
				if (failed.size() >= 3)
				{
					break;
				}
			}
		}
		System.out.printf("batches %d, decisions %d, shared recalculations %d, event runs put back and applied one by one %d;"
			+ " seeds stopped where one by one itself broke an invariant: %d%n", totals[0], totals[1], totals[2], totals[3],
			totals[4]);
		assertEquals("seeds where batched differs from one by one", Collections.emptyList(), failed);
		// the property must exercise both paths
		assertTrue("shared recalculations", totals[2] > 0);
		assertTrue("event runs put back and applied one by one", one != null || totals[3] > 0);
	}

	@Test
	public void aReplayDerivesWhatTheEngineJournaled() throws Exception
	{
		Long one = Long.getLong("v2.batch.seed");
		int seeds = Integer.getInteger("v2.batch.engineSeeds", 40);
		List<String> failed = new ArrayList<>();
		for (long seed = 1; seed <= (one != null ? 1 : seeds); seed++)
		{
			long s = one != null ? one : seed;
			Run r = new Run(s, new long[6]);
			r.engine();
			String diff = r.go();
			if (diff == null)
			{
				diff = r.replayCheck();
			}
			if (diff != null)
			{
				failed.add(s + ": " + diff);
				if (failed.size() >= 3)
				{
					break;
				}
			}
		}
		assertEquals("seeds where a replay differs from what the engine journaled", Collections.emptyList(), failed);
	}

	/**
	 * Two ledgers fed the same history: one applies each batch line by line, the other as a batch. In engine mode an
	 * engine is fed instead (each batch is one command, all or nothing).
	 */
	static final class Run
	{
		final Random rnd;
		final long[] totals;
		InMemoryLedgerStore store;
		AtomicLong clock;
		LedgerEngine w;
		final Ledger seq = new Ledger(Ledger.DAY_MS, IdSource.sequential("s"), PriceSource.NONE);
		final Ledger bat = new Ledger(Ledger.DAY_MS, IdSource.sequential("b"), PriceSource.NONE);
		final List<String> sells = new ArrayList<>();
		final List<String> buys = new ArrayList<>();
		final List<String> tradeIds = new ArrayList<>();
		final Map<String, DecisionRecord> made = new LinkedHashMap<>();
		long now;
		int ids;

		Run(long seed, long[] totals)
		{
			this.rnd = new Random(seed);
			this.totals = totals;
		}

		String go()
		{
			now = T0;
			if (rnd.nextInt(3) == 0)
			{
				// sales also sell from Kept: a move to Kept can change what a later sale takes
				DecisionRecord rule = DecisionRecord.builder().id("rule").type(DecisionType.RULE).op(DecisionOp.POLICY)
					.rule(Rule.builder().policy(PolicyType.SELL).addPool(Pool.FLIP).addPool(Pool.PERSONAL).build())
					.applyTo(ApplyTo.FUTURE_AND_PAST).since(T0).madeAt(T0).modifiedAt(T0).pinned(true).origin(Origin.USER).build();
				both(rule, A, T0);
			}
			int trades = 20 + rnd.nextInt(40);
			for (int i = 0; i < trades; i++)
			{
				now += H + rnd.nextInt(12) * H;
				trade(i);
			}
			String d = same("history");
			if (d != null)
			{
				return d;
			}
			int rounds = 3 + rnd.nextInt(5);
			for (int r = 0; r < rounds; r++)
			{
				now += H;
				List<DecisionRecord> batch = batch();
				String acct = rnd.nextInt(4) == 0 ? B : A;
				String diff = applyBoth(acct, batch, "batch " + r);
				if (diff != null || diverged)
				{
					return diff;
				}
				if (rnd.nextBoolean())
				{
					// undo the batch, as Unresolved does: every line reverted together
					now += H;
					List<DecisionRecord> undo = new ArrayList<>();
					for (DecisionRecord x : batch)
					{
						DecisionRecord cur = made.get(x.getId());
						if (cur != null && cur.isActive())
						{
							undo.add(cur.toBuilder().revertedAt(now).modifiedAt(now).build());
						}
					}
					diff = applyBoth(acct, undo, "undo " + r);
					if (diff != null || diverged)
					{
						return diff;
					}
				}
				if (rnd.nextInt(3) == 0)
				{
					// more facts after the decisions (in order and late)
					for (int i = 0; i < 3; i++)
					{
						now += H;
						trade(trades + r * 10 + i);
					}
					d = same("facts after batch " + r);
					if (d != null)
					{
						return d;
					}
				}
			}
			return null;
		}

		void trade(int i)
		{
			String acct = rnd.nextInt(4) == 0 ? B : A;
			int item = ITEMS[rnd.nextInt(ITEMS.length)];
			boolean buy = rnd.nextInt(100) < 58;
			long qty = 1 + rnd.nextInt(6);
			long price = 900 + rnd.nextInt(300);
			String id = "t" + i;
			long at = now;
			long arrived = now;
			int late = rnd.nextInt(10);
			if (late == 0)
			{
				at = now - (1 + rnd.nextInt(8)) * H; // late within the window
			}
			else if (late == 1 && !Boolean.getBoolean("v2.batch.nolocked"))
			{
				at = now - (30 + rnd.nextInt(40)) * H; // beyond the auto-rematch window
			}
			TradeRecord t = TradeRecord.builder().id(id).account(acct).itemId(item).buy(buy).totalQty(qty).filledQty(qty)
				.spent(qty * price).state(TradeState.COMPLETE).createdAt(at - 1000).updatedAt(at).build();
			FillRecord f = FillRecord.builder().tradeId(id).seq(0).account(acct).itemId(item).buy(buy).qty(qty).spent(qty * price)
				.atMin(at).atMax(at).quality(Quality.LIVE).build();
			both(t, acct, arrived);
			both(f, acct, arrived);
			(buy ? buys : sells).add(f.ref());
			tradeIds.add(id);
		}

		void engine()
		{
			store = new InMemoryLedgerStore();
			clock = new AtomicLong(T0);
			w = EngineKit.engine(store, clock, Ledger.DAY_MS);
			w.open().join();
		}

		void both(LedgerRecord r, String acct, long at)
		{
			if (w != null)
			{
				clock.set(at);
				w.append(acct, Collections.singletonList(r)).join();
				return;
			}
			RuntimeException a = null;
			RuntimeException b = null;
			try
			{
				seq.apply(acct, r, at);
			}
			catch (LedgerException e)
			{
				a = e;
			}
			try
			{
				bat.apply(acct, r, at);
			}
			catch (LedgerException e)
			{
				b = e;
			}
			if ((a == null) != (b == null))
			{
				throw new AssertionError("a fact refused by one ledger only: " + r);
			}
		}

		List<DecisionRecord> batch()
		{
			List<DecisionRecord> out = new ArrayList<>();
			int n = 1 + rnd.nextInt(14);
			List<Ledger.OpenUnits> open = w != null ? w.hotLedger().openLots() : seq.openLots();
			for (int i = 0; i < n; i++)
			{
				int roll = rnd.nextInt(100);
				long madeAt = rnd.nextInt(3) == 0 ? T0 + rnd.nextInt((int) ((now - T0) / H)) * H : now;
				DecisionRecord.DecisionRecordBuilder b = DecisionRecord.builder().id("d" + (ids++)).account(A)
					.type(DecisionType.ANSWER).madeAt(madeAt).modifiedAt(now).origin(Origin.BULK);
				if (roll < 55 && !open.isEmpty())
				{
					// an event decision on open units (sometimes units that aren't open)
					Ledger.OpenUnits o = open.get(rnd.nextInt(open.size()));
					long from = o.from + (o.to - o.from > 1 && rnd.nextBoolean() ? rnd.nextInt((int) (o.to - o.from)) : 0);
					long to = from + 1 + rnd.nextInt((int) (o.to - from));
					if (rnd.nextInt(8) == 0)
					{
						from = 0;
						to = 1;
					}
					b.ref(o.ref).from(from).to(to).itemId(o.itemId).account(o.account);
					if (madeAt < o.orderTime)
					{
						// dated in the past, but not before the lot (as Unresolved dates a guess)
						madeAt = o.orderTime + rnd.nextInt((int) Math.max(1, (now - o.orderTime) / H)) * H;
						b.madeAt(madeAt);
					}
					int op = rnd.nextInt(3);
					if (op == 0)
					{
						b.op(DecisionOp.WRITEOFF).writeoffMode(rnd.nextBoolean() ? WriteoffMode.LOSS : WriteoffMode.CLOSE);
					}
					else if (op == 1)
					{
						b.op(DecisionOp.MOVE).pool(rnd.nextBoolean() ? Pool.PERSONAL : Pool.MERCH);
					}
					else
					{
						b.op(DecisionOp.TRANSFER).toAccount(o.account.equals(A) ? B : A);
					}
				}
				else if (roll < 62 && !sells.isEmpty())
				{
					b.ref(sells.get(rnd.nextInt(sells.size()))).from(0L).to(1L).op(DecisionOp.PRODUCED)
						.producedMode(ProducedMode.ZERO);
				}
				else if (roll < 67 && !sells.isEmpty() && !buys.isEmpty())
				{
					b.ref(sells.get(rnd.nextInt(sells.size()))).from(0L).to(1L).op(DecisionOp.SWAP_REVERSE)
						.addRef(buys.get(rnd.nextInt(buys.size()))).cascade(rnd.nextBoolean());
				}
				else if (roll < 72 && !sells.isEmpty())
				{
					b.ref(sells.get(rnd.nextInt(sells.size()))).from(0L).to(1L).op(DecisionOp.SWAP_REGULAR);
				}
				else if (roll < 77)
				{
					b.tradeId(tradeIds.get(rnd.nextInt(tradeIds.size()))).op(DecisionOp.POOL_TRADE)
						.pool(rnd.nextBoolean() ? Pool.PERSONAL : Pool.FLIP);
				}
				else if (roll < 81)
				{
					b.tradeId(tradeIds.get(rnd.nextInt(tradeIds.size())))
						.op(rnd.nextBoolean() ? DecisionOp.DELETE_TRADE : DecisionOp.INCLUDE_TRADE);
				}
				else if (roll < 86)
				{
					b.type(DecisionType.DISMISS).op(DecisionOp.NONE).key("k" + rnd.nextInt(5));
				}
				else if (!made.isEmpty())
				{
					// undo or re-apply an earlier decision
					List<DecisionRecord> all = new ArrayList<>(made.values());
					DecisionRecord x = all.get(rnd.nextInt(all.size()));
					out.add(x.isActive() ? x.toBuilder().revertedAt(now).modifiedAt(now).build()
						: x.toBuilder().revertedAt(null).modifiedAt(now).build());
					continue;
				}
				else
				{
					continue;
				}
				out.add(b.build());
			}
			return out;
		}

		String applyBoth(String acct, List<DecisionRecord> batch, String where)
		{
			if (w != null)
			{
				clock.set(now);
				try
				{
					w.applyAll(acct, batch, ITEMS).join();
					for (DecisionRecord d : batch)
					{
						made.put(d.getId(), d);
					}
				}
				catch (java.util.concurrent.CompletionException e)
				{
					if (!(e.getCause() instanceof LedgerException))
					{
						throw e;
					}
				}
				return null;
			}
			totals[0]++;
			totals[1] += batch.size();
			// one by one, skipping a refused line (as a replay does)
			boolean trace = Long.getLong("v2.batch.seed") != null;
			if (trace)
			{
				System.out.println("== " + where + " as " + acct);
				batch.forEach(x -> System.out.println("  " + RecordCodec.encode(x)));
			}
			List<Integer> refusedSeq = new ArrayList<>();
			for (int k = 0; k < batch.size(); k++)
			{
				try
				{
					seq.apply(acct, batch.get(k), now);
				}
				catch (LedgerException e)
				{
					refusedSeq.add(k);
					if (trace)
					{
						System.out.println("  one by one refused " + batch.get(k).getId() + ": " + e.getMessage());
					}
				}
			}
			long shared = bat.stats.sharedRecalculations;
			long fallbacks = bat.stats.runFallbacks;
			List<String> refusedBat = new ArrayList<>();
			bat.applyAll(acct, batch, now, (r, e) -> refusedBat.add(e.getMessage()));
			if (trace)
			{
				System.out.println("  batched refused " + refusedBat + "; shared " + (bat.stats.sharedRecalculations - shared)
					+ ", one by one " + (bat.stats.runFallbacks - fallbacks));
			}
			totals[2] += bat.stats.sharedRecalculations - shared;
			totals[3] += bat.stats.runFallbacks - fallbacks;
			for (DecisionRecord cur : seq.decisions())
			{
				if (cur.getOp() != DecisionOp.NONE && cur.getType() != DecisionType.RULE)
				{
					made.put(cur.getId(), cur);
				}
			}
			String diff = refusedSeq.size() != refusedBat.size() ? where + ": refused one by one " + refusedSeq + ", batched "
				+ refusedBat : same(where);
			if (!seq.checkInvariants().isEmpty())
			{
				// one by one broke an invariant itself (an engine bug outside batches): not an oracle from here on
				totals[4]++;
				diverged = true;
				return null;
			}
			return diff;
		}

		/** Engine mode: no repair, and a full rebuild and a reopen derive the journaled transactions exactly. */
		String replayCheck() throws Exception
		{
			w.flush().join();
			if (w.stats.repairs != 0)
			{
				return "writer repairs " + w.stats.repairs;
			}
			List<String> accts = new ArrayList<>(store.accounts());
			for (boolean derived : new boolean[]{false, true})
			{
				LedgerEngine e = EngineKit.engine(derived ? store : new FollowPropertyTest.NoDerived(store), clock,
					Ledger.DAY_MS);
				e.setReadOnly(true);
				e.open().join();
				for (String a : accts)
				{
					e.rebuild(a).join();
				}
				if (e.readOnlyDivergences() != 0)
				{
					return (derived ? "reopen" : "full rebuild") + ": " + e.readOnlyDivergences() + " divergences";
				}
				e.close();
			}
			return null;
		}

		boolean diverged;

		String same(String where)
		{
			if (w != null)
			{
				return null;
			}
			String a = view(seq);
			String b = view(bat);
			if (!a.equals(b))
			{
				return where + ": " + firstDiff(a, b);
			}
			if (!bat.checkInvariants().isEmpty() && seq.checkInvariants().isEmpty())
			{
				return where + ": invariants " + bat.checkInvariants();
			}
			return null;
		}
	}

	static String view(Ledger l)
	{
		StringBuilder sb = new StringBuilder();
		List<String> txs = new ArrayList<>();
		for (TransactionRecord t : l.transactions())
		{
			txs.add(RecordCodec.encode(Ledger.signature(t)));
		}
		txs.sort(null);
		txs.forEach(x -> sb.append("tx ").append(x).append('\n'));
		EngineKit.lots(l.openLots()).forEach((k, v) -> sb.append("lot ").append(k).append(' ').append(v).append('\n'));
		List<String> miss = new ArrayList<>();
		for (Ledger.OpenUnits u : l.unfunded())
		{
			miss.add(u.ref + " " + u.from + "-" + u.to);
		}
		miss.sort(null);
		miss.forEach(x -> sb.append("missing ").append(x).append('\n'));
		List<String> mv = new ArrayList<>();
		l.engineMovements().forEach(m -> mv.add(RecordCodec.encode(m)));
		mv.sort(null);
		mv.forEach(x -> sb.append("mv ").append(x).append('\n'));
		sb.append("profit ").append(l.profit()).append('\n');
		return sb.toString();
	}

	static String multisetDiff(List<String> want, List<String> got)
	{
		Map<String, Integer> n = new java.util.TreeMap<>();
		want.forEach(x -> n.merge(x, 1, Integer::sum));
		got.forEach(x -> n.merge(x, -1, Integer::sum));
		List<String> out = new ArrayList<>();
		n.forEach((k, v) -> {
			if (v != 0)
			{
				out.add((v > 0 ? "journaled only x" + v + " " : "replay only x" + (-v) + " ") + k);
			}
		});
		return out.size() > 6 ? out.subList(0, 6) + " ... (" + out.size() + ")" : out.toString();
	}

	static String firstDiff(String a, String b)
	{
		String[] x = a.split("\n");
		String[] y = b.split("\n");
		for (int i = 0; i < Math.max(x.length, y.length); i++)
		{
			String p = i < x.length ? x[i] : "<none>";
			String q = i < y.length ? y[i] : "<none>";
			if (!p.equals(q))
			{
				return "one by one: " + p + " | batched: " + q;
			}
		}
		return "?";
	}
}
