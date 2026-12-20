package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.SlotView;
import lombok.Value;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;

/**
 * The quick-look tooltip of a slot in plain words: a title and three lines, e.g.
 * <pre>
 * Twisted bow · outbid
 * Wiki buy is 1.477B, 1.2M above you (2 min ago)
 * 0/1 filled · +9.1M if filled at your price
 * Re-price to 1,477,200,001: click Re-price, then Modify offer
 * </pre>
 * Replaces 1.x's "Wiki Insta Buy Age 00:01:00 / buy offer is ultra competitive: 100 >= 100".
 */
public final class SlotTooltipText
{
	@Value
	public static class Line
	{
		String text;
		Color color;
	}

	private SlotTooltipText()
	{
	}

	public static List<Line> lines(SlotView v, LimitInfo limit, long nowMs, long idleMs, boolean armed)
	{
		List<Line> out = new ArrayList<>(4);
		SlotView.State state = v.state(nowMs, idleMs);
		out.add(new Line(v.getItemName() + " · " + stateWord(state), SlotRenderer.colorOf(state)));

		String side = v.isBuy() ? "Wiki buy" : "Wiki sell";
		String age = v.getMarketPriceTime() > 0 ? " (" + ago(nowMs - v.getMarketPriceTime() * 1000) + ")" : "";
		switch (state)
		{
			case OUTBID:
				out.add(new Line(side + " is " + LiveFormat.gp(v.getMarketPrice()) + ", " + LiveFormat.gp(v.getOutbidBy())
					+ (v.isBuy() ? " above" : " below") + " you" + age, Color.WHITE));
				break;
			case UNKNOWN:
				out.add(new Line("No wiki price yet to compare your offer with", StripRenderer.MUTED));
				break;
			case DONE:
				out.add(new Line((v.isBuy() ? "Bought " : "Sold ") + LiveFormat.exact(v.getFilledQty()) + "/"
					+ LiveFormat.exact(v.getTotalQty()) + ": collect it", Color.WHITE));
				break;
			default:
				String[] p = distinct(v.getMarketPrice(), v.getListedPrice());
				out.add(new Line(side + " " + p[0] + (v.isBuy() ? ", you bid " : ", you list ") + p[1] + age, Color.WHITE));
		}

		StringBuilder fill = new StringBuilder();
		if (state != SlotView.State.DONE)
		{
			fill.append(LiveFormat.exact(v.getFilledQty())).append('/').append(LiveFormat.exact(v.getTotalQty())).append(" filled · ");
		}
		if (v.getProfitIfFilled() != null)
		{
			fill.append(LiveFormat.signedGp(v.getProfitIfFilled()))
				.append(state == SlotView.State.DONE ? " after tax" : " if filled at your price");
		}
		else
		{
			fill.append("profit unknown (").append(v.getProfitUnknownReason() == null ? "no data" : v.getProfitUnknownReason()).append(')');
		}
		out.add(new Line(fill.toString(), Color.WHITE));

		switch (state)
		{
			case OUTBID:
				if (v.getRepricePrice() != null)
				{
					out.add(new Line(armed
						? "Ready: Modify this offer and open the price box, " + LiveFormat.exact(v.getRepricePrice()) + " is typed in"
						: "Re-price to " + LiveFormat.exact(v.getRepricePrice()) + ": click Re-price, then Modify offer",
						StripRenderer.CHIP_SELECTED));
				}
				break;
			case IDLE:
				Long since = v.sinceLastActivity(nowMs);
				out.add(new Line("No fill for " + (since == null ? "a while" : LiveFormat.duration(since))
					+ " (idle after " + LiveFormat.duration(idleMs) + ")", SlotRenderer.IDLE));
				break;
			default:
				if (v.isBuy() && limit != null && limit.getResetAt() != null && limit.getResetAt() > nowMs)
				{
					out.add(new Line("Limit " + limit.remaining(nowMs) + "/" + limit.getLimit() + " left · resets in "
						+ LiveFormat.duration(limit.getResetAt() - nowMs), StripRenderer.MUTED));
				}
				else if (v.getLastActivityAt() != null && state != SlotView.State.DONE)
				{
					out.add(new Line("Last fill " + ago(nowMs - v.getLastActivityAt()), StripRenderer.MUTED));
				}
		}
		return out;
	}

	/** Compact gp for both, unless they look the same compact (1.47B vs 1.47B), then exact. */
	static String[] distinct(long a, long b)
	{
		String ga = LiveFormat.gp(a);
		String gb = LiveFormat.gp(b);
		return ga.equals(gb) && a != b ? new String[]{LiveFormat.exact(a), LiveFormat.exact(b)} : new String[]{ga, gb};
	}

	static String stateWord(SlotView.State state)
	{
		switch (state)
		{
			case COMPETITIVE:
				return "competitive";
			case OUTBID:
				return "outbid";
			case IDLE:
				return "idle";
			case DONE:
				return "done";
			default:
				return "no wiki price";
		}
	}

	static String ago(long millis)
	{
		String d = LiveFormat.duration(millis);
		return d.equals("now") ? "just now" : d + " ago";
	}
}
