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
 * Wiki buy is 1.477B, 1.2M above you (2m ago)
 * 0/1 filled · est +9.1M if it fills and resells now
 * Re-price to 1,477,200,001: click Re-price, then Modify offer
 * </pre>
 * A sell offer reads "undercut" ({@link #beaten}).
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
		out.add(new Line(v.getItemName() + " · " + stateWord(state, v.isBuy()), SlotRenderer.colorOf(state)));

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
				out.add(new Line(side + " " + p[0] + age + (v.isBuy() ? ", you bid " : ", you list ") + p[1], Color.WHITE));
		}

		StringBuilder fill = new StringBuilder();
		if (state != SlotView.State.DONE)
		{
			fill.append(LiveFormat.exact(v.getFilledQty())).append('/').append(LiveFormat.exact(v.getTotalQty())).append(" filled · ");
		}
		if (v.getProfitIfFilled() != null)
		{
			// a buy's figure is a projection (resold at the wiki price now): it says so
			boolean est = v.isBuy() && state != SlotView.State.DONE;
			fill.append(est ? "est " : "").append(LiveFormat.signedGp(v.getProfitIfFilled()))
				.append(state == SlotView.State.DONE ? " after tax" : est ? " if it fills and resells now" : " if filled at your price");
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

	/**
	 * Compact gp for both. When they look the same compact (1.47B vs 1.47B), one more digit (1.470B vs 1.476B), and
	 * only then exact: a 10-digit number wraps the tooltip line.
	 */
	static String[] distinct(long a, long b)
	{
		String ga = LiveFormat.gp(a);
		String gb = LiveFormat.gp(b);
		if (!ga.equals(gb) || a == b)
		{
			return new String[]{ga, gb};
		}
		String pa = finer(a);
		String pb = finer(b);
		return pa != null && pb != null && !pa.equals(pb) ? new String[]{pa, pb} : new String[]{LiveFormat.exact(a), LiveFormat.exact(b)};
	}

	/** One digit finer than {@link LiveFormat#gp}, truncated: 1.476B, 14.81M; null under 10K (already exact). */
	static String finer(long value)
	{
		long abs = Math.abs(value);
		String sign = value < 0 ? "-" : "";
		long unit;
		String suffix;
		if (abs >= 1_000_000_000L)
		{
			unit = 1_000_000_000L;
			suffix = "B";
		}
		else if (abs >= 1_000_000L)
		{
			unit = 1_000_000L;
			suffix = "M";
		}
		else if (abs >= 10_000L)
		{
			unit = 1_000L;
			suffix = "K";
		}
		else
		{
			return null;
		}
		long whole = abs / unit;
		int digits = whole >= 100 ? 1 : whole >= 10 ? 2 : 3;
		long scale = (long) Math.pow(10, digits);
		long frac = (abs % unit) * scale / unit;
		return sign + whole + "." + String.format(java.util.Locale.ROOT, "%0" + digits + "d", frac) + suffix;
	}

	/** The word for an offer whose price the market passed: someone bids more than a buy, or asks less than a sell. */
	public static String beaten(boolean buy)
	{
		return buy ? "outbid" : "undercut";
	}

	static String stateWord(SlotView.State state, boolean buy)
	{
		switch (state)
		{
			case COMPETITIVE:
				return "competitive";
			case OUTBID:
				return beaten(buy);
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
