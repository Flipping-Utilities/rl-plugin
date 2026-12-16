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
 * {@code +95.8K · 5 left · last +1.01M}. Parts are dropped from the end when the result is too narrow.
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
		List<Part> out = new ArrayList<>(3);
		MarketPrices m = snap.market(itemId);
		Long margin = m == null ? null : m.marginAfterTax(nowMs);
		if (margin != null)
		{
			out.add(new Part(LiveFormat.signedGp(margin), margin > 0 ? StripRenderer.PROFIT : margin < 0 ? StripRenderer.LOSS : Color.WHITE));
		}
		LimitInfo limit = snap.limit(itemId);
		Integer left = limit != null ? limit.remaining(nowMs) : geLimit > 0 ? Integer.valueOf(geLimit) : null;
		if (left != null)
		{
			out.add(new Part(LiveFormat.exact(left) + " left", Color.WHITE));
		}
		Position p = snap.position(itemId);
		SaleResult last = p == null ? null : p.getLastSale();
		if (last != null && last.getMatchedQty() > 0)
		{
			out.add(new Part("last " + LiveFormat.signedGp(last.getProfit()), last.getProfit() >= 0 ? StripRenderer.PROFIT : StripRenderer.LOSS));
		}
		return out;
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
