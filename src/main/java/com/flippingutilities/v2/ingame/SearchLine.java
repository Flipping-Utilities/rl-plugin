package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SaleResult;
import lombok.Value;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/**
 * The line under a GE search result: margin after tax, GE limit left, your last flip of the item, e.g.
 * {@code margin +95.8K · 5 left · last +1.01M}; every number says what it is. Parts are dropped from the end when
 * the result is too narrow. Colours come from the surface's {@link Palette} (the search sits on the beige chatbox
 * unless it is transparent).
 */
public final class SearchLine
{
	@Value
	public static class Part
	{
		String text;
		Color color;
	}

	private SearchLine()
	{
	}

	/** The parts in priority order (empty when there is nothing to say about the item). */
	public static List<Part> parts(LiveSnapshot snap, int itemId, int geLimit, long nowMs)
	{
		return parts(snap, itemId, geLimit, nowMs, Palette.DARK);
	}

	public static List<Part> parts(LiveSnapshot snap, int itemId, int geLimit, long nowMs, Palette pal)
	{
		List<Part> out = new ArrayList<>(3);
		MarketPrices m = snap.market(itemId);
		Long margin = m == null ? null : m.marginAfterTax(nowMs);
		if (margin != null)
		{
			out.add(new Part("margin " + LiveFormat.signedGp(margin), pal.signed(margin)));
		}
		LimitInfo limit = snap.limit(itemId);
		Integer left = limit != null ? limit.remaining(nowMs) : geLimit > 0 ? Integer.valueOf(geLimit) : null;
		if (left != null)
		{
			out.add(new Part(LiveFormat.exact(left) + " left", pal.text));
		}
		Position p = snap.position(itemId);
		SaleResult last = p == null ? null : p.getLastSale();
		if (last != null && last.getMatchedQty() > 0)
		{
			out.add(new Part("last " + LiveFormat.signedGp(last.getProfit()), last.getProfit() >= 0 ? pal.profit : pal.loss));
		}
		return out;
	}

	/** Draws the parts separated by " · " in the palette's style; returns the x after the line. */
	public static int draw(java.awt.Graphics2D g, List<Part> parts, int x, int baseline, Palette pal)
	{
		for (int p = 0; p < parts.size(); p++)
		{
			if (p > 0)
			{
				x = pal.text(g, " · ", x, baseline, pal.muted);
			}
			x = pal.text(g, parts.get(p).getText(), x, baseline, parts.get(p).getColor());
		}
		return x;
	}

	public static String text(List<Part> parts)
	{
		StringBuilder sb = new StringBuilder();
		for (Part p : parts)
		{
			if (sb.length() > 0)
			{
				sb.append(" · ");
			}
			sb.append(p.getText());
		}
		return sb.toString();
	}
}
