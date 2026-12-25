package com.flippingutilities.v2.ledger;

import com.flippingutilities.v2.model.FillRecord;
import com.flippingutilities.v2.model.Leg;
import com.flippingutilities.v2.model.LedgerRecord;
import com.flippingutilities.v2.model.TradeRecord;
import com.flippingutilities.v2.model.TransactionRecord;
import com.flippingutilities.v2.storage.v1.V1Mapping;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * The sales from before an account's freeze cutover, where 1.x's results were kept. They stay as 1.x had them: one it had no purchase for
 * is never matched, nor asked about. Except those that lost their purchase since: their result ended ({@link #ended}), or a purchase of the
 * item from then was deleted. Those count like any later sale, or they would be missing from the profit without a word. They still do when the
 * trade is brought back: the result that ended doesn't return, except a recipe flip's (ComponentBuilder makes that again).
 *
 * <p>The second rule goes by the trades alone, as does {@link #broughtBack}: an account that is calculated again from its 1.x file, or a new
 * PC, can lack the result that ended.
 */
final class KeptSales
{
	private static final class Fill
	{
		final String account;
		final FillRecord f;

		Fill(String account, FillRecord f)
		{
			this.account = account;
			this.f = f;
		}

		String item()
		{
			return account + "|" + f.getItemId();
		}
	}

	private final Function<String, Long> frozenBefore;
	private final Map<String, TradeRecord> trades = new HashMap<>();
	private final List<Fill> sales = new ArrayList<>();
	private final List<Fill> purchases = new ArrayList<>();
	private final Set<String> ended = new HashSet<>();

	/** @param frozenBefore an account's cutover, or null when 2.0 calculated all of it */
	KeptSales(Function<String, Long> frozenBefore)
	{
		this.frozenBefore = frozenBefore;
	}

	/**
	 * A line of the item (or of several), in any order: only trades and fills matter.
	 *
	 * @param journal whose journal it is in
	 */
	void add(String journal, LedgerRecord r)
	{
		if (r instanceof TradeRecord)
		{
			trades.merge(((TradeRecord) r).getId(), (TradeRecord) r, Edits::latest);
		}
		else if (r instanceof FillRecord)
		{
			FillRecord f = (FillRecord) r;
			String account = f.getAccount() == null ? journal : f.getAccount();
			Long until = frozenBefore.apply(account);
			if (until != null && f.orderTime() < until)
			{
				(f.isBuy() ? purchases : sales).add(new Fill(account, f));
			}
		}
	}

	/** A result of 1.x that doesn't count any more. */
	void ended(TransactionRecord x)
	{
		for (Leg l : x.getOutputs())
		{
			ended.add(l.getRef());
		}
	}

	/** The refs of the sales that lost their purchase. */
	Set<String> lost()
	{
		Set<String> items = new HashSet<>();
		for (Fill p : purchases)
		{
			TradeRecord t = trades.get(p.f.getTradeId());
			// (one that 1.x had twice never counted)
			if (t != null && (t.isDeleted() || t.isExcluded() && !V1Mapping.repeats(t) || broughtBack(t, frozenBefore.apply(p.account))))
			{
				items.add(p.item());
			}
		}
		Set<String> out = new HashSet<>(ended);
		for (Fill s : sales)
		{
			TradeRecord t = trades.get(s.f.getTradeId());
			if (t != null && broughtBack(t, frozenBefore.apply(s.account)))
			{
				out.add(s.f.ref());
			}
		}
		if (!items.isEmpty())
		{
			sales.stream().filter(s -> items.contains(s.item())).forEach(s -> out.add(s.f.ref()));
		}
		return out;
	}

	/** Marked since the upgrade, and no mark is left: the trade was deleted meanwhile (or a note was removed, which can't be told apart). */
	static boolean broughtBack(TradeRecord t, long frozenBefore)
	{
		return !Edits.marked(t) && t.getModifiedAt() != null && t.getModifiedAt() >= frozenBefore;
	}

	/** The refs of the sales that stay as 1.x had them. */
	Set<String> kept()
	{
		Set<String> lost = lost();
		Set<String> out = new HashSet<>();
		sales.stream().map(s -> s.f.ref()).filter(r -> !lost.contains(r)).forEach(out::add);
		return out;
	}
}
