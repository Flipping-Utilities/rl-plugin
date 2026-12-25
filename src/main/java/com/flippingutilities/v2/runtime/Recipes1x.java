package com.flippingutilities.v2.runtime;

import com.flippingutilities.v2.ledger.Edits;
import com.flippingutilities.v2.model.DecisionOp;
import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.DecisionType;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.Origin;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.Shares;
import com.flippingutilities.v2.model.TransactionRecord;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

/** A recipe flip as 1.x had it, said as a choice made in 2.0: what was sold, and which purchases it was made from. */
final class Recipes1x
{
	private Recipes1x()
	{
	}

	/** Of the choice that stands for units of a 1.x result: the same on every PC. */
	static String id(String result, Leg units)
	{
		return Edits.AGAIN + UUID.nameUUIDFromBytes((result + "|" + units.getRef() + "|" + units.getFrom()).getBytes(StandardCharsets.UTF_8));
	}

	/** Whether it closes stock as the upgrade did, after the trade it was closed with was brought back. */
	static boolean isClosing(LedgerRecord r)
	{
		return r instanceof DecisionRecord && ((DecisionRecord) r).getOp() == DecisionOp.WRITEOFF && ((DecisionRecord) r).getId().startsWith(Edits.AGAIN);
	}

	/**
	 * One choice per sale of what it made, each with its share of the ingredients. When it made several items (a set taken apart), one for
	 * the sale that brought the most, and the others are products of the same recipe: the engine matches their sales.
	 *
	 * @param result the id of the 1.x result, without the suffix of a copy
	 * @param fills by ref
	 * @param free which units of a sale have no recipe choice of the player's yet
	 * @return empty: that can't be said
	 */
	static List<DecisionRecord> choices(TransactionRecord x, String result, Function<String, FillRecord> fills, Function<Leg, List<Leg>> free, long now)
	{
		long parts = 0, units = 0;
		// (several legs of one purchase are one lot: a choice names a purchase once)
		Map<String, long[]> lots = new LinkedHashMap<>();
		for (Leg l : x.getInputs())
		{
			FillRecord f = fills.apply(l.getRef());
			if (f == null)
			{
				return Collections.emptyList();
			}
			lots.computeIfAbsent(l.getRef(), k -> new long[]{f.getItemId(), 0})[1] += l.qty();
			parts += value(f, l);
			units += l.qty();
		}
		Map<Integer, List<Leg>> sold = new LinkedHashMap<>();
		Map<Integer, long[]> brought = new LinkedHashMap<>();
		for (Leg l : x.getOutputs())
		{
			FillRecord f = fills.apply(l.getRef());
			if (f == null || f.isBuy() || lots.values().stream().anyMatch(n -> n[0] == f.getItemId()))
			{
				return Collections.emptyList();
			}
			sold.computeIfAbsent(f.getItemId(), k -> new ArrayList<>()).add(l);
			long[] n = brought.computeIfAbsent(f.getItemId(), k -> new long[2]);
			n[0] += l.qty();
			n[1] += value(f, l);
		}
		// what it cost besides: coins, or an ingredient that isn't known here. (1.x rounded the price of one: less than 1 gp each isn't any)
		long other = x.getCost() == null || x.getCost() - parts < units ? 0 : x.getCost() - parts;
		if (sold.isEmpty() || lots.isEmpty() && other == 0)
		{
			return Collections.emptyList();
		}
		int item = Collections.max(brought.entrySet(), java.util.Comparator.comparingLong((Map.Entry<Integer, long[]> e) -> e.getValue()[1])
			.thenComparing(e -> -e.getKey())).getKey();
		long all = brought.get(item)[0];
		// the units of its sales, and which of the whole they are
		Map<Leg, Long> which = new LinkedHashMap<>();
		long at = 0;
		for (Leg l : sold.get(item))
		{
			for (Leg part : free.apply(l))
			{
				which.put(part, at + part.getFrom() - l.getFrom());
			}
			at += l.qty();
		}
		List<DecisionRecord> out = new ArrayList<>();
		for (Leg l : which.keySet())
		{
			long from = which.get(l), to = from + l.qty();
			String id = id(result, l);
			RecipeNode.RecipeNodeBuilder root = RecipeNode.builder().itemId(item).qty(l.qty()).otherCost(Shares.share(other, from, to, all));
			int made = 0;
			for (Map.Entry<Integer, long[]> e : brought.entrySet())
			{
				long n = e.getKey() == item ? 0 : Shares.share(e.getValue()[0], from, to, all);
				if (n > 0)
				{
					root.coProduct(new RecipeNode.CoProduct(e.getKey(), n, "m:" + id + ".co" + made++, weight(Shares.share(e.getValue()[1], from, to, all))));
				}
			}
			if (made > 0)
			{
				root.weight(weight(Shares.share(brought.get(item)[1], from, to, all)));
			}
			List<String> refs = new ArrayList<>();
			for (Map.Entry<String, long[]> e : lots.entrySet())
			{
				long n = Shares.share(e.getValue()[1], from, to, all);
				if (n > 0)
				{
					root.child(RecipeNode.builder().itemId((int) e.getValue()[0]).qty(n).leg(refs.size()).build());
					refs.add(e.getKey());
				}
			}
			out.add(DecisionRecord.builder().id(id).account(x.getAccount()).type(DecisionType.EDIT).op(DecisionOp.RECIPE).ref(l.getRef()).from(l.getFrom())
				.to(l.getTo()).refs(refs).tree(root.build()).pinned(true).madeAt(now).modifiedAt(now).origin(Origin.USER).build());
		}
		return out;
	}

	private static long value(FillRecord f, Leg l)
	{
		return Shares.share(f.getSpent(), l.getFrom(), l.getTo(), f.getQty());
	}

	private static long weight(long gp)
	{
		return Math.max(1, Math.min(RecipeNode.MAX_WEIGHT, gp));
	}
}
