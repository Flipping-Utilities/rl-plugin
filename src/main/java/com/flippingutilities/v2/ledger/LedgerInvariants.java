package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.Method;
import com.flippingutilities.v2.model.Pool;
import com.flippingutilities.v2.model.RecordCodec;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.TxKind;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * {@link Ledger#checkInvariants}: cross-record checks the tests run after every line (docs/v2/records.md §14). Kept out
 * of the matching engine; reads its state through package-private fields.
 */
final class LedgerInvariants
{
	private LedgerInvariants()
	{
	}

	static List<String> check(Ledger ledger)
	{
		List<String> p = new ArrayList<>();
		if (ledger.decisionIndex.built != null)
		{
			DecisionIndex.Entries kept = ledger.decisionIndex.built;
			ledger.decisionIndex.built = null;
			DecisionIndex.Entries rebuilt = ledger.decisionIndex.entries();
			// compared as data first: describing a long history's index takes more memory than the check needs
			if (!sameIndex(kept, rebuilt))
			{
				String fresh = describe(rebuilt);
				String was = describe(kept);
				if (!fresh.equals(was))
				{
					p.add("decision index kept up to date differs from a rebuild: " + abbreviate(was) + " vs " + abbreviate(fresh));
				}
			}
			ledger.decisionIndex.built = kept;
		}
		Map<Tx, Long> owned = new IdentityHashMap<>();
		for (Src s : ledger.state.srcs.values())
		{
			long u = 0;
			for (Seg g : s.segs)
			{
				if (g.from != u || g.to <= g.from)
				{
					p.add(s.ref + ": segments don't tile at " + u + " (" + s.segs + ")");
					break;
				}
				u = g.to;
				if (g.owner != null)
				{
					if (!g.owner.active)
					{
						p.add(s.ref + ": units owned by void transaction " + g.owner.id);
					}
					owned.merge(g.owner, g.qty(), Long::sum);
				}
				if (g.reservedBy != null && !(g.owner == null && g.reservedBy.startsWith(LegacyFreeze.CLAIM)))
				{
					p.add(s.ref + ": reservation left after a command");
				}
				boolean shouldIndex = g.free() && s.inflow && s.usable && g.pool != null;
				if (shouldIndex != g.indexed || (g.indexed && !s.book.open.get(g.pool).contains(g)))
				{
					p.add(s.ref + ": lot index out of sync at " + g);
				}
			}
			if (u != s.qty)
			{
				p.add(s.ref + ": segments cover " + u + " of " + s.qty);
			}
			if (!s.usable)
			{
				for (Seg g : s.segs)
				{
					if (g.owner != null && !g.owner.isLegacy())
					{
						p.add(s.ref + ": unusable source used by " + g.owner.id);
					}
				}
			}
		}
		int compactRows = 0;
		for (Book b : ledger.state.books.values())
		{
			String txIndex = b.txIndexProblem();
			if (txIndex != null)
			{
				p.add(b + ": " + txIndex);
			}
			if (b.stubs != null)
			{
				compactRows += b.stubs.rows();
				if (!b.srcs.isEmpty() || !b.txs.isEmpty() || b.hydrated)
				{
					p.add(b + ": compact stubs next to sources or transactions");
				}
				for (int i = 0; i < b.stubs.rows(); i++)
				{
					String ref = b.stubs.ref(i);
					if (ledger.state.srcs.containsKey(ref) || ledger.sources.stubBook(ref) != b)
					{
						p.add(b + ": compact stub " + ref + " not found by its ref");
					}
				}
			}
			for (Map.Entry<Pool, TreeSet<Seg>> e : b.open.entrySet())
			{
				for (Seg g : e.getValue())
				{
					if (!g.indexed || g.pool != e.getKey() || !g.free() || ledger.state.srcs.get(g.src.ref) != g.src)
					{
						p.add(b + ": stale lot index entry " + g);
					}
				}
			}
		}
		if (compactRows != ledger.sources.stubRows)
		{
			p.add("compact stub count " + ledger.sources.stubRows + " != " + compactRows);
		}
		for (Tx t : ledger.state.active.values())
		{
			long legsQty = t.inQty() + t.outQty();
			if (!Objects.equals(owned.get(t), legsQty == 0 ? null : legsQty))
			{
				p.add(t.id + ": owns " + owned.get(t) + " units, legs say " + legsQty);
			}
			TransactionRecord r = t.toRecord();
			List<String> single = com.flippingutilities.v2.model.RecordValidator.problems(r);
			if (!single.isEmpty())
			{
				p.add(t.id + ": " + single + " " + RecordCodec.encode(r));
			}
			long tax = 0;
			Long proceeds = 0L;
			for (Tx.L l : t.out)
			{
				tax += l.src.taxShare(l.from, l.to);
				Long v = l.src.value(l.from, l.to);
				proceeds = proceeds == null || v == null ? null : proceeds + v;
			}
			if (t.isLegacy())
			{
				continue; // frozen v1 numbers: totals need not match the legs' shares
			}
			if (t.kind != TxKind.WRITEOFF && t.kind != TxKind.TRANSFER && tax != t.tax)
			{
				p.add(t.id + ": tax " + t.tax + " != legs " + tax);
			}
			if (t.kind != TxKind.WRITEOFF && t.kind != TxKind.TRANSFER && !Objects.equals(proceeds, t.proceeds))
			{
				p.add(t.id + ": proceeds " + t.proceeds + " != legs " + proceeds);
			}
			if (t.method == Method.V2 && (t.kind == TxKind.FLIP || t.kind == TxKind.RECIPE))
			{
				for (Tx.L o : t.out)
				{
					for (Tx.L i : t.in)
					{
						if (i.src.orderTime > o.src.orderTime)
						{
							p.add(t.id + ": input " + i.src.ref + " after output " + o.src.ref);
						}
					}
				}
			}
			if (t.kind == TxKind.REVERSE && !t.isOpen() && t.method == Method.V2)
			{
				for (Tx.L i : t.in)
				{
					if (i.src.key.compareTo(t.out.get(0).src.key) <= 0)
					{
						p.add(t.id + ": reverse re-buy before the sale");
					}
				}
			}
			for (Tx.L l : Transactions.legs(t))
			{
				if (ledger.state.srcs.get(l.src.ref) != l.src)
				{
					p.add(t.id + ": leg on a missing source " + l.src.ref);
				}
			}
		}
		return p;
	}

	private static boolean sameIndex(DecisionIndex.Entries a, DecisionIndex.Entries b)
	{
		return nonEmpty(a.byTarget).equals(nonEmpty(b.byTarget)) && nonEmpty(a.byRef).equals(nonEmpty(b.byRef))
			&& a.rules.equals(b.rules) && a.poolTags.equals(b.poolTags) && a.tradeToggles.equals(b.tradeToggles)
			&& a.events.equals(b.events) && new ArrayList<>(a.eventKeys.values()).equals(new ArrayList<>(b.eventKeys.values()));
	}

	private static Map<String, List<DecisionRecord>> nonEmpty(Map<String, List<DecisionRecord>> m)
	{
		Map<String, List<DecisionRecord>> out = new HashMap<>();
		m.forEach((k, v) -> {
			if (!v.isEmpty())
			{
				out.put(k, v);
			}
		});
		return out;
	}

	private static String abbreviate(String s)
	{
		return s.length() <= 20_000 ? s : s.substring(0, 20_000) + "… (" + s.length() + " chars)";
	}

	private static String describe(DecisionIndex.Entries x)
	{
		java.util.function.Function<Collection<DecisionRecord>, String> ids = c -> {
			StringBuilder b = new StringBuilder("[");
			c.forEach(d -> b.append(RecordCodec.encode(d)).append(','));
			return b.append(']').toString();
		};
		StringBuilder b = new StringBuilder();
		new TreeMap<>(x.byTarget).forEach((k, v) -> { if (!v.isEmpty()) b.append("t ").append(k).append(ids.apply(v)); });
		new TreeMap<>(x.byRef).forEach((k, v) -> { if (!v.isEmpty()) b.append("r ").append(k).append(ids.apply(v)); });
		b.append("rules").append(ids.apply(x.rules));
		new TreeMap<>(x.poolTags).forEach((k, v) -> b.append("p ").append(k).append(RecordCodec.encode(v)));
		new TreeMap<>(x.tradeToggles).forEach((k, v) -> b.append("g ").append(k).append(RecordCodec.encode(v)));
		b.append("events").append(ids.apply(x.events)).append(ids.apply(x.eventKeys.values()));
		return b.toString();
	}
}
