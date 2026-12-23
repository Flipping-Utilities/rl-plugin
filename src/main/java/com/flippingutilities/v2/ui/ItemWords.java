package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemMetrics;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.v2.ui.components.PriceRow;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Sales;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import java.awt.Color;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/** The words and figures at the top of the item page: the wiki's prices now, your last flip, your average, what you hold. */
final class ItemWords
{
	private static final Seg NOTHING = Seg.of("", Theme.DETAIL);

	private ItemWords()
	{
	}

	/** @param failed the prices couldn't be read (rather than being on their way) */
	static PriceRow.Model now(int itemId, MarketQuote q, boolean failed, long now)
	{
		PriceRow.Model.ModelBuilder out = PriceRow.Model.builder().name("Wiki now").roi(NOTHING);
		if (q == null || q.getInstaBuy() == null && q.getInstaSell() == null)
		{
			String why = q != null ? "no recent trades" : failed ? "prices didn't load" : "loading prices…";
			return out.buy(price(null)).sell(price(null)).profit(price(null)).sub(Collections.singletonList(Seg.of(why, Theme.DETAIL))).build();
		}
		ItemMetrics m = ItemMetrics.of(itemId, q, null);
		Long buyAge = age(q.getInstaSellTime(), now);
		Long sellAge = age(q.getInstaBuyTime(), now);
		boolean buyOld = old(buyAge);
		boolean sellOld = old(sellAge);
		List<Seg> sub = new ArrayList<>();
		if (buyOld || sellOld)
		{
			out.name("Wiki price");
			sub.add(Seg.of(buyOld && sellOld ? "both " + UiFormat.duration(Math.max(buyAge, sellAge)) + " old"
				: buyOld ? "buy " + UiFormat.duration(buyAge) + " old" : "sell " + UiFormat.duration(sellAge) + " old", Theme.WARN));
		}
		else if (q.getInstaSell() == null || q.getInstaBuy() == null)
		{
			sub.add(Seg.of(q.getInstaSell() == null ? "no buy price" : "no sell price", Theme.WARN));
		}
		else
		{
			sub.add(Seg.of(buyAge == null || sellAge == null ? "" : ago(Math.max(buyAge, sellAge)), Theme.DETAIL));
		}
		if (q.getDailyVolume() != null)
		{
			sub.add(Seg.of(", " + UiFormat.compactQty(q.getDailyVolume()) + " a day", Theme.DETAIL));
		}
		return out.buy(Seg.of(UiFormat.price(q.getInstaSell()), buyOld ? Theme.WARN : Theme.TEXT))
			.sell(Seg.of(UiFormat.price(q.getInstaBuy()), sellOld ? Theme.WARN : Theme.TEXT))
			.profit(Seg.of(UiFormat.signedGp(m.getMarginAfterTax()), margin(m.getMarginAfterTax(), buyOld || sellOld)))
			.sub(sub).roi(roi(m.getRoi())).tip(tip(q, m, buyAge, sellAge)).build();
	}

	/** Green like the watchlist's margins, but a price that is old or doesn't pay is no reason to buy; red is for money lost. */
	private static Color margin(Long margin, boolean old)
	{
		return margin != null && margin > 0 && !old ? Theme.GAIN : Theme.DETAIL;
	}

	private static String tip(MarketQuote q, ItemMetrics m, Long buyAge, Long sellAge)
	{
		StringBuilder sb = new StringBuilder("<html>");
		line(sb, "Buy at", q.getInstaSell(), buyAge);
		line(sb, "Sell at", q.getInstaBuy(), sellAge);
		if (m.getTaxEach() != null)
		{
			sb.append("Tax ").append(UiFormat.exact(m.getTaxEach())).append(" each<br>");
		}
		if (q.getDailyVolume() != null)
		{
			sb.append(UiFormat.exact(q.getDailyVolume())).append(" traded in 24 hours");
		}
		return sb.append("</html>").toString();
	}

	private static void line(StringBuilder sb, String what, Long price, Long age)
	{
		if (price != null)
		{
			sb.append(what).append(' ').append(UiFormat.exact(price));
			sb.append(age == null ? "" : ", last traded " + ago(age)).append("<br>");
		}
	}

	private static Long age(Long atSeconds, long now)
	{
		return atSeconds == null ? null : Long.valueOf(Math.max(0, now - atSeconds * 1000));
	}

	private static boolean old(Long age)
	{
		return age != null && age >= WatchTable.OLD_PRICE_MS;
	}

	/** Your latest flip, or null when there is none. */
	static PriceRow.Model last(ItemPageSnapshot s, long now)
	{
		Sales f = s.getLastFlip();
		return f == null ? null : sales("Last flip", f, UiFormat.compactQty(f.getQty()) + " sold " + ago(now - s.getLastFlipAt()), f.getProfit());
	}

	/** Your sales of the period together, or null when that is the last flip again. */
	static PriceRow.Model average(ItemPageSnapshot s)
	{
		Sales a = s.getSales();
		if (s.getLastFlip() == null || a.equals(s.getLastFlip()))
		{
			return null;
		}
		String when = s.getPeriod().getKind() == Period.Kind.LAST_30D ? "30 days" : s.getPeriod().phrase();
		if (a.getQty() == 0)
		{
			return PriceRow.Model.builder().name("Average").buy(NOTHING).sell(NOTHING).profit(NOTHING).roi(NOTHING)
				.sub(Collections.singletonList(Seg.of(when + ": nothing sold", Theme.DETAIL))).build();
		}
		return sales("Average", a, when + ": " + UiFormat.compactQty(a.getQty()) + " sold", s.getMade());
	}

	private static PriceRow.Model sales(String name, Sales x, String sub, Long made)
	{
		List<Seg> words = new ArrayList<>();
		words.add(Seg.of(sub, Theme.DETAIL));
		if (made != null && x.getQty() > 1)
		{
			words.add(Seg.of(made < 0 ? ", lost " : ", made ", Theme.DETAIL));
			words.add(Seg.of(UiFormat.gp(Math.abs(made)), Theme.profit(made)));
		}
		return PriceRow.Model.builder().name(name).buy(price(x.buyEach())).sell(price(x.sellEach()))
			.profit(Seg.of(UiFormat.signedGp(x.profitEach()), Theme.profit(x.getProfit()))).sub(words).roi(roi(x.roi()))
			.tip("<html>" + UiFormat.exact(x.getQty()) + " sold<br>Bought at " + UiFormat.exact(x.buyEach()) + "<br>Sold at "
				+ UiFormat.exact(x.sellEach()) + "<br>" + (x.getProfit() < 0 ? "Lost " : "Made ") + UiFormat.exact(Math.abs(x.getProfit()))
				+ " after tax</html>").build();
	}

	private static Seg price(Long p)
	{
		return Seg.of(UiFormat.price(p), p == null ? Theme.DETAIL : Theme.TEXT);
	}

	private static Seg roi(Double roi)
	{
		return roi == null ? NOTHING : Seg.of("ROI " + UiFormat.percent(roi), Theme.DETAIL);
	}

	static String ago(long ms)
	{
		return ms < 60_000 ? "just now" : UiFormat.duration(ms) + " ago";
	}

	/**
	 * What buying as many as the limit still lets you would make at these prices: how many, then the estimate. Null when that
	 * isn't known, or nothing, or when the prices are too old to count on.
	 */
	static List<Seg> plan(ItemPageSnapshot s, MarketQuote q, long now)
	{
		Long margin = q == null ? null : ItemMetrics.of(s.getItemId(), q, null).getMarginAfterTax();
		if (margin == null || margin <= 0 || old(age(q.getInstaSellTime(), now)) || old(age(q.getInstaBuyTime(), now))
			|| s.getLimit() == null || s.getLimit() <= 0)
		{
			return null;
		}
		int left = s.getLimit() - (s.getLimitUsed() == null ? 0 : s.getLimitUsed());
		if (left <= 0)
		{
			return null;
		}
		List<Seg> out = new ArrayList<>();
		out.add(Seg.of("Flip " + (left == s.getLimit() ? "a full limit of " + UiFormat.compactQty(left)
			: "the " + UiFormat.compactQty(left) + " left"), Theme.DETAIL));
		out.add(Seg.of("est " + UiFormat.signedGp(margin * left), Theme.DETAIL));
		return out;
	}

	/** "5 of 8 left, resets in 2h14", "limit 8". */
	static String limit(ItemPageSnapshot s, long now)
	{
		if (s.getLimit() == null || s.getLimit() <= 0)
		{
			return "limit unknown";
		}
		boolean runs = s.getLimitResetAt() != null && s.getLimitResetAt() > now && s.getLimitUsed() != null && s.getLimitUsed() > 0;
		if (!runs)
		{
			return "limit " + UiFormat.compactQty(s.getLimit());
		}
		int left = Math.max(0, s.getLimit() - s.getLimitUsed());
		// "9.6K left": a limit in the thousands leaves no room for all of it, the tooltip has it
		return (left == 0 ? "limit hit" : UiFormat.compactQty(left) + (s.getLimit() < 10_000 ? " of " + UiFormat.compactQty(s.getLimit()) : "") + " left")
			+ ", resets " + UiFormat.duration(s.getLimitResetAt() - now);
	}

	/** Null when nothing is held. */
	static List<Seg> holding(ItemPageSnapshot s)
	{
		List<Seg> out = new ArrayList<>();
		if (s.getHeld() > 0)
		{
			out.add(Seg.of("Holding " + UiFormat.qty(s.getHeld()), Theme.TEXT));
			out.add(Seg.of(s.getAvgCost() == null ? "" : " at " + UiFormat.price(s.getAvgCost()), Theme.DETAIL));
			return out;
		}
		String others = others(s);
		if (others.isEmpty())
		{
			return null;
		}
		out.add(Seg.of("Holding " + others, Theme.TEXT));
		return out;
	}

	/** What selling what you hold at the wiki price makes; an old price isn't what it sells for now. */
	static List<Seg> gain(ItemPageSnapshot s, MarketQuote q, long now)
	{
		return s.getHeld() <= 0 || s.getIfSoldNow() == null ? Collections.emptyList()
			: Arrays.asList(Seg.of(q != null && old(age(q.getInstaBuyTime(), now)) ? "at the old price " : "if sold now ", Theme.DETAIL, Theme.small()), Seg.of(UiFormat.signedGp(s.getIfSoldNow()), Theme.DETAIL));
	}

	/** The price from which selling what is held pays, and what else is there. */
	static List<Seg> breakEven(ItemPageSnapshot s)
	{
		if (s.getHeld() <= 0)
		{
			return Collections.emptyList();
		}
		List<Seg> out = new ArrayList<>();
		if (s.getBreakEven() != null)
		{
			out.add(Seg.of("Breaks even at " + UiFormat.price(shownUp(s.getBreakEven())), Theme.DETAIL));
		}
		String others = others(s);
		if (!others.isEmpty())
		{
			out.add(Seg.of((out.isEmpty() ? "Also " : ", also ") + others, Theme.DETAIL));
		}
		return out;
	}

	/** A price that, cut to the digits {@link UiFormat#price} shows, isn't below the real one: selling at it must not lose. */
	private static long shownUp(long price)
	{
		long step = 1;
		if (price >= 100_000)
		{
			for (long p = price; p >= 10_000; p /= 10)
			{
				step *= 10;
			}
		}
		return price + step - 1;
	}

	/** What isn't there to flip: "1 kept, 3 invested". */
	private static String others(ItemPageSnapshot s)
	{
		List<String> out = new ArrayList<>();
		for (Map.Entry<MoveTarget, Long> e : s.getHeldByType().entrySet())
		{
			if (e.getKey() != MoveTarget.FLIP && e.getValue() > 0)
			{
				out.add(UiFormat.qty(e.getValue()) + (e.getKey() == MoveTarget.INVEST ? " invested" : " kept"));
			}
		}
		return String.join(", ", out);
	}
}
