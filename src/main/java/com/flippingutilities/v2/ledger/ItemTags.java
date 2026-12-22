package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.DecisionRecord;
import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.MovementRecord;
import com.flippingutilities.v2.model.PolicyRecord;
import com.flippingutilities.v2.model.RecipeNode;
import com.flippingutilities.v2.model.SuggestionRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.model.VoidRecord;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Which items a journal line or a transaction concerns (the item tags the store indexes lines by), including the items
 * a voided transaction or a recipe tree ties in, and whether a line is a frozen v1 result.
 */
final class ItemTags
{
	private ItemTags()
	{
	}

	static int[] itemsOf(LedgerRecord r, Ledger ctx, Map<String, int[]> voided, int... extra)
	{
		Set<Integer> s = new TreeSet<>();
		if (extra != null)
		{
			for (int i : extra)
			{
				s.add(i);
			}
		}
		if (r instanceof FillRecord)
		{
			s.add(((FillRecord) r).getItemId());
		}
		else if (r instanceof TradeRecord)
		{
			s.add(((TradeRecord) r).getItemId());
		}
		else if (r instanceof MovementRecord)
		{
			s.add(((MovementRecord) r).getItemId());
		}
		else if (r instanceof SuggestionRecord)
		{
			s.add(((SuggestionRecord) r).getItemId());
		}
		else if (r instanceof PolicyRecord)
		{
			if (((PolicyRecord) r).getItemId() != null)
			{
				s.add(((PolicyRecord) r).getItemId());
			}
		}
		else if (r instanceof TransactionRecord)
		{
			TransactionRecord x = (TransactionRecord) r;
			for (List<Leg> legs : Arrays.asList(x.getInputs(), x.getOutputs(), x.getMakes()))
			{
				for (Leg l : legs)
				{
					Src src = ctx.source(l.getRef());
					if (src != null)
					{
						s.add(src.item);
					}
				}
			}
			addTree(s, x.getTree());
		}
		else if (r instanceof VoidRecord)
		{
			int[] v = voided == null ? null : voided.get(((VoidRecord) r).getTransactionId());
			if (v != null)
			{
				for (int i : v)
				{
					s.add(i);
				}
			}
		}
		else if (r instanceof DecisionRecord)
		{
			DecisionRecord d = (DecisionRecord) r;
			if (d.getItemId() != null)
			{
				s.add(d.getItemId());
			}
			List<String> refs = new ArrayList<>(d.getRefs());
			if (d.getRef() != null)
			{
				refs.add(d.getRef());
			}
			for (String ref : refs)
			{
				Src src = ctx.source(ref);
				if (src != null)
				{
					s.add(src.item);
				}
			}
			if (d.getTradeId() != null)
			{
				TradeRecord t = ctx.trades().get(d.getTradeId());
				if (t != null)
				{
					s.add(t.getItemId());
				}
			}
			addTree(s, d.getTree());
			if (d.getRule() != null && d.getRule().getWhen() != null && d.getRule().getWhen().getItems() != null)
			{
				s.addAll(d.getRule().getWhen().getItems());
			}
		}
		return s.stream().mapToInt(Integer::intValue).toArray();
	}

	private static void addTree(Set<Integer> s, RecipeNode n)
	{
		if (n == null)
		{
			return;
		}
		s.add(n.getItemId());
		if (n.getCoProducts() != null)
		{
			for (RecipeNode.CoProduct co : n.getCoProducts())
			{
				s.add(co.getItemId());
			}
		}
		if (n.getChildren() != null)
		{
			for (RecipeNode c : n.getChildren())
			{
				addTree(s, c);
			}
		}
	}

	/** Items of the transactions the last command voided (their records are gone from the ledger by then). */
	static Map<String, int[]> voidedItems(Ledger l)
	{
		Map<String, int[]> out = new HashMap<>();
		for (Tx t : l.lastRemoved())
		{
			out.put(t.id, itemsOfTx(t));
		}
		return out;
	}

	/** Item a transaction is reported under: its recipe's product, else its first output's (or input's) item. */
	static int mainItem(Tx t)
	{
		if (t.tree != null)
		{
			return t.tree.getItemId();
		}
		List<Tx.L> legs = !t.out.isEmpty() ? t.out : t.in;
		return legs.isEmpty() ? 0 : legs.get(0).src.item;
	}

	static int[] itemsOfTx(Tx t)
	{
		Set<Integer> s = new TreeSet<>();
		for (List<Tx.L> legs : Arrays.asList(t.in, t.out, t.mk))
		{
			for (Tx.L x : legs)
			{
				s.add(x.src.item);
			}
		}
		addTree(s, t.tree);
		return s.stream().mapToInt(Integer::intValue).toArray();
	}

	static boolean isLegacy(LedgerRecord r)
	{
		return r instanceof TransactionRecord && ((TransactionRecord) r).getMethod() == com.flippingutilities.v2.model.Method.LEGACY;
	}

	static boolean legless(TransactionRecord x)
	{
		return x.getInputs().isEmpty() && x.getOutputs().isEmpty() && x.getMakes().isEmpty();
	}
}
