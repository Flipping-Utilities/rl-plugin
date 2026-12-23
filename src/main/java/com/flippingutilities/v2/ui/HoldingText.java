package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.HoldingTotal;
import com.flippingutilities.v2.ui.components.ItemLine;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.MoveTarget;
import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/** What the Holdings page says, and in which colour. What selling would make is grey: nothing is made yet. */
final class HoldingText
{
	/** Letters that fit on a line of the card in the narrowest sidebar. */
	private static final int ONE_LINE = 34;

	private HoldingText()
	{
	}

	/** @param type the type of all of them, or null when what is kept isn't counted */
	static HoldingTotal.Model total(HoldingsSnapshot s, MoveTarget type, long now)
	{
		Long gain = s.ifSoldNow(type);
		Double roi = s.roi(type);
		long cost = s.atCost(type);
		boolean any = s.count(type) - (type == null ? s.count(MoveTarget.KEPT) : 0) > 0;
		return HoldingTotal.Model.builder().cost(any ? UiFormat.price(cost) : UiFormat.UNKNOWN).gain(UiFormat.signedGp(gain))
			.roi(roi == null ? "" : UiFormat.percent(roi)).tip("<html>Cost " + UiFormat.exact(cost)
				+ (gain == null ? "" : "<br>Worth " + UiFormat.exact(cost + gain) + " at the wiki prices, after tax") + "</html>")
			.notes(notes(s, type, now)).build();
	}

	/** What the totals leave out, and which of their prices can't be trusted. */
	private static List<List<Seg>> notes(HoldingsSnapshot s, MoveTarget type, long now)
	{
		List<List<Seg>> lines = new ArrayList<>();
		List<Seg> out = new ArrayList<>();
		long kept = type == null ? s.count(MoveTarget.KEPT) : 0;
		long unknown = s.unknownCost(type);
		long noPrice = s.withoutPrice(type);
		long old = s.getRows().stream().filter(r -> type == null ? r.getType() != MoveTarget.KEPT : r.getType() == type)
			.filter(r -> r.gain() != null && old(r, now)).count();
		if (kept > 0)
		{
			out.add(Seg.of("without " + UiFormat.exact(kept) + " kept", Theme.DETAIL));
		}
		if (unknown > 0)
		{
			out.add(Seg.of((out.isEmpty() ? "without " : ", ") + UiFormat.exact(unknown) + " of unknown cost", Theme.WARN));
		}
		String prices = (old > 0 ? UiFormat.plural(old, "old price", "old prices") : "") + (old > 0 && noPrice > 0 ? ", " : "")
			+ (noPrice > 0 ? UiFormat.exact(noPrice) + " without a price" : "");
		if (!out.isEmpty())
		{
			lines.add(out);
		}
		int length = out.stream().mapToInt(s2 -> s2.getText().length()).sum();
		if (!prices.isEmpty() && !out.isEmpty() && length + prices.length() < ONE_LINE)
		{
			out.add(Seg.of(", " + prices, Theme.WARN));
		}
		else if (!prices.isEmpty())
		{
			lines.add(java.util.Collections.singletonList(Seg.of(prices, Theme.WARN)));
		}
		return lines;
	}

	static boolean old(HoldingRow r, long now)
	{
		return r.getPriceAt() != null && now - r.getPriceAt() >= WatchTable.OLD_PRICE_MS;
	}

	/** "Ghrazi rapier +4.73M", "4 for 104M, 2d 4.5%": what they cost, and what selling them now would make. */
	static ItemLine.Model line(HoldingRow r, long now, boolean allAccounts, boolean open)
	{
		List<Seg> words = new ArrayList<>();
		words.add(Seg.of(UiFormat.qty(r.getQty()) + (r.getCostTotal() == null ? ", cost unknown, " : " for " + UiFormat.gp(r.getCostTotal()) + ", "),
			Theme.DETAIL));
		words.add(Seg.of(UiFormat.duration(now - r.getHeldSinceMs()), r.isStuck() ? Theme.WARN : Theme.DETAIL));
		if (allAccounts && r.getAccountName() != null)
		{
			words.add(Seg.of(", " + r.getAccountName(), Theme.DETAIL));
		}
		Seg gain = r.getWorthNow() == null ? Seg.of("no price", Theme.WARN, Theme.small())
			: r.gain() == null ? Seg.of("worth " + UiFormat.gp(r.getWorthNow()), Theme.DETAIL, Theme.small())
			: Seg.of(UiFormat.signedGp(r.gain()), Theme.DETAIL);
		Seg under = r.getWorthNow() != null && old(r, now) ? Seg.of(UiFormat.duration(now - r.getPriceAt()) + " old", Theme.WARN)
			: Seg.of(r.roi() == null ? "" : UiFormat.percent(r.roi()), Theme.DETAIL);
		return ItemLine.Model.builder().itemId(r.getItemId()).name(r.getItemName()).words(words).top(gain).bottom(under).on(open)
			.tip(r.getItemName()).spoken(spoken(r, now, allAccounts) + (open ? ", opened" : "")).build();
	}

	private static String spoken(HoldingRow r, long now, boolean allAccounts)
	{
		StringBuilder sb = new StringBuilder(UiFormat.exact(r.getQty()));
		sb.append(r.getType() == MoveTarget.FLIP ? "" : r.getType() == MoveTarget.KEPT ? " kept" : " invested");
		sb.append(r.avgCost() == null ? ", cost unknown" : " at " + UiFormat.exact(r.avgCost()) + ", cost " + UiFormat.exact(r.getCostTotal()));
		sb.append(r.gain() == null ? r.getWorthNow() == null ? ", no price" : "" : ", if sold now " + UiFormat.signedGp(r.gain()));
		sb.append(r.gain() != null && old(r, now) ? " at an old price" : "");
		sb.append(", held for ").append(UiFormat.duration(now - r.getHeldSinceMs()));
		return sb.append(allAccounts && r.getAccountName() != null ? ", " + r.getAccountName() : "").toString();
	}

	/** The wiki's price and its age, amber when that says little about now. */
	static List<Seg> price(HoldingRow r, long now)
	{
		List<Seg> out = new ArrayList<>();
		Color c = old(r, now) ? Theme.WARN : Theme.TEXT;
		out.add(Seg.of(UiFormat.price(r.getWikiSell()), r.getWikiSell() == null ? Theme.DETAIL : c));
		if (r.getWikiSell() != null && r.getPriceAt() != null)
		{
			out.add(Seg.of(", " + ItemWords.ago(now - r.getPriceAt()), old(r, now) ? Theme.WARN : Theme.DETAIL));
		}
		return out;
	}

	static String breakEven(HoldingRow r)
	{
		return r.getBreakEven() == null ? "cost unknown" : UiFormat.price(ItemWords.shownUp(r.getBreakEven()));
	}
}
