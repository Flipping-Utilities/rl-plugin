package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * What a GE search result says under its name, most useful first: the margin after tax, what is left of the GE limit, your
 * last flip of it ("+95.8K margin, 5 left, last +1.01M"). Colours come from the surface's {@link Palette} (the search sits
 * on the beige chatbox unless that is transparent).
 */
final class SearchLine
{
	private SearchLine()
	{
	}

	/** One entry per fact; empty when there is nothing to say about the item. */
	static List<List<Seg>> parts(LiveSnapshot snap, int itemId, int geLimit, long nowMs, Palette pal)
	{
		List<List<Seg>> out = new ArrayList<>(3);
		LimitInfo limit = snap.limit(itemId);
		Integer left = limit != null ? limit.remaining(nowMs) : geLimit > 0 ? Integer.valueOf(geLimit) : null;
		boolean hit = left != null && left <= 0;
		if (hit)
		{
			out.add(Collections.singletonList(Seg.of("limit hit", pal.warn)));
		}
		MarketPrices m = snap.market(itemId);
		Long margin = m == null ? null : m.marginAfterTax(nowMs);
		if (margin == null)
		{
			out.add(Collections.singletonList(Seg.of(SnapshotBuilder.NO_PRICE, pal.muted)));
		}
		else
		{
			List<Seg> p = new ArrayList<>(3);
			String old = ChipResolver.old(Math.min(m.getLowTime(), m.getHighTime()), nowMs);
			// no green or red from an old price or when none can be bought, as in the sidebar's lists
			p.add(Seg.of(UiFormat.signedGp(margin), old == null && !hit ? pal.signed(margin) : pal.muted));
			p.add(Seg.of(" margin", pal.text));
			if (old != null)
			{
				p.add(Seg.of(" " + old + " old", pal.warn));
			}
			out.add(p);
		}
		if (left != null && !hit)
		{
			out.add(Collections.singletonList(Seg.of(UiFormat.compactQty(left) + " left", pal.text)));
		}
		Position p = snap.position(itemId);
		SaleResult last = p == null ? null : p.getLastFlip();
		if (last != null)
		{
			List<Seg> l = new ArrayList<>(2);
			l.add(Seg.of("last ", pal.text));
			l.add(Seg.of(UiFormat.signedGp(last.getProfit()), pal.signed(last.getProfit())));
			out.add(l);
		}
		return out;
	}

	/** The first {@code n} facts as one line. */
	static List<Seg> line(List<List<Seg>> parts, int n, Palette pal)
	{
		List<Seg> out = new ArrayList<>();
		for (List<Seg> p : parts.subList(0, n))
		{
			if (!out.isEmpty())
			{
				out.add(Seg.of(", ", pal.text));
			}
			out.addAll(p);
		}
		return out;
	}
}
