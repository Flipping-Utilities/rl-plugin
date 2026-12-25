package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import lombok.Builder;
import lombok.Value;

import java.awt.Color;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Resolves every price/quantity option of the offer setup into a {@link Chip} (value or the reason there is none),
 * plus the market line and what the offer would make. Hotkeys and chip clicks both go through {@link #value}, so what a key
 * press sets is exactly what its chip shows. Pure: reads only the snapshot and the {@link OfferContext}.
 */
public final class ChipResolver
{
	@Value
	@Builder
	public static class Settings
	{
		@Builder.Default
		SnapshotBuilder.Settings snapshot = SnapshotBuilder.Settings.builder().build();
		/** Target margin of "cost + %" (percent, after tax). */
		@Builder.Default
		double targetMarginPercent = 3;
	}

	@Value
	public static class ChipSet
	{
		List<Chip> price;
		List<Chip> quantity;
		/** "Wiki buy 14.81M, sell 15.21M, margin +95.8K, 1.2K a day", and how old that is when old; empty without a price. */
		List<Seg> market;
	}

	private static final List<String> SELL_PRICE_CORE = Arrays.asList(Option.UNDERCUT, Option.WIKI_BUY, Option.BREAK_EVEN, Option.COST_PLUS, Option.LAST_SELL);
	private static final List<String> SELL_PRICE_EXTRA = Arrays.asList(Option.LAST_BUY, Option.WIKI_SELL);
	private static final List<String> BUY_PRICE_CORE = Arrays.asList(Option.UNDERCUT, Option.WIKI_SELL, Option.LAST_BUY);
	private static final List<String> BUY_PRICE_EXTRA = Arrays.asList(Option.WIKI_BUY, Option.LAST_SELL);
	private static final List<String> SELL_QTY_CORE = Collections.singletonList(Option.HELD);
	private static final List<String> SELL_QTY_EXTRA = Arrays.asList(Option.GE_LIMIT, Option.REMAINING_LIMIT);
	private static final List<String> BUY_QTY_CORE = Arrays.asList(Option.REMAINING_LIMIT, Option.MAX_AFFORDABLE);
	private static final List<String> BUY_QTY_EXTRA = Arrays.asList(Option.GE_LIMIT, Option.CASHSTACK, Option.HELD);

	/** Whether a quantity belongs on the offer screen: what you can buy, what you hold. The rest waits in the quantity box. */
	static boolean onPanel(Chip quantity, boolean buy)
	{
		return (buy ? BUY_QTY_CORE : SELL_QTY_CORE).contains(quantity.getProperty());
	}

	private ChipResolver()
	{
	}

	public static ChipSet resolve(LiveSnapshot snap, OfferContext ctx, List<Option> options, Settings settings, String preselectProperty)
	{
		List<Chip> price = chips(snap, ctx, options, settings, false,
			ctx.isBuy() ? BUY_PRICE_CORE : SELL_PRICE_CORE, ctx.isBuy() ? BUY_PRICE_EXTRA : SELL_PRICE_EXTRA, preselectProperty);
		List<Chip> qty = chips(snap, ctx, options, settings, true,
			ctx.isBuy() ? BUY_QTY_CORE : SELL_QTY_CORE, ctx.isBuy() ? BUY_QTY_EXTRA : SELL_QTY_EXTRA, null);
		return new ChipSet(price, qty, market(snap.market(ctx.getItemId()), ctx.getNowMs()));
	}

	private static List<Chip> chips(LiveSnapshot snap, OfferContext ctx, List<Option> options, Settings settings,
									boolean quantity, List<String> core, List<String> extra, String preselect)
	{
		List<Chip> out = new ArrayList<>();
		List<String> order = new ArrayList<>(core);
		order.addAll(extra);
		for (String property : order)
		{
			boolean bound = false;
			for (Option o : options)
			{
				if (o.isQuantityOption() == quantity && property.equals(o.getProperty()))
				{
					bound = true;
					// migrated 1.x profiles can bind two keys to one source (wiki + former insta): one chip, both
					// keys still work since hotkeys match the options, not the chips
					if (out.stream().anyMatch(c -> c.getProperty().equals(property) && c.getModifier().equals(o.getModifier())))
					{
						continue;
					}
					out.add(chip(snap, ctx, settings, property, o.getModifier(), o.hotkey(), quantity, property.equals(preselect)));
				}
			}
			if (!bound && core.contains(property))
			{
				out.add(chip(snap, ctx, settings, property, "+0", null, quantity, property.equals(preselect)));
			}
		}
		return out;
	}

	private static Chip chip(LiveSnapshot snap, OfferContext ctx, Settings settings, String property, String modifier,
							 Hotkey hotkey, boolean quantity, boolean preselected)
	{
		Chip.ChipBuilder b = Chip.builder().property(property).modifier(modifier).hotkey(hotkey).quantity(quantity)
			.preselected(preselected).label(label(property, modifier, settings, ctx.isBuy()))
			.age(age(snap.market(ctx.getItemId()), property, ctx));
		try
		{
			b.value(value(snap, ctx, settings, property, modifier, quantity));
		}
		catch (InvalidOptionException e)
		{
			b.reason(e.getMessage());
		}
		return b.build();
	}

	static String label(String property, String modifier, Settings settings, boolean buy)
	{
		String base;
		switch (property)
		{
			case Option.WIKI_BUY:
				base = "Wiki sell";
				break;
			case Option.WIKI_SELL:
				base = "Wiki buy";
				break;
			case Option.UNDERCUT:
				base = buy ? "Outbid" : "Undercut";
				break;
			case Option.COST_PLUS:
				base = "Cost +" + trimPercent(settings.getTargetMarginPercent()) + "%";
				break;
			default:
				base = Option.displayName(property);
		}
		if (modifier != null && !modifier.equals("+0") && !modifier.equals("-0") && !modifier.equals("*1"))
		{
			base += " " + modifier;
		}
		return base;
	}

	private static String trimPercent(double p)
	{
		return p == Math.rint(p) ? Long.toString((long) p) : Double.toString(p);
	}

	/**
	 * The value an option sets, after its modifier.
	 *
	 * @throws InvalidOptionException with a short, user-facing reason when there's no value
	 */
	public static long value(LiveSnapshot snap, OfferContext ctx, Settings settings, String property, String modifier,
							 boolean quantity) throws InvalidOptionException
	{
		long raw = rawValue(snap, ctx, settings, property);
		long v = applyModifier(modifier == null ? "+0" : modifier, raw);
		if (v < 0)
		{
			throw new InvalidOptionException("would be negative");
		}
		if (quantity && v > Integer.MAX_VALUE)
		{
			throw new InvalidOptionException("more than a stack can hold");
		}
		return v;
	}

	private static long rawValue(LiveSnapshot snap, OfferContext ctx, Settings settings, String property) throws InvalidOptionException
	{
		int itemId = ctx.getItemId();
		MarketPrices m = snap.market(itemId);
		Position pos = snap.position(itemId);
		switch (property)
		{
			case Option.UNDERCUT:
			{
				if (m == null || (!m.hasHigh() && !m.hasLow()))
				{
					throw new InvalidOptionException("no wiki price yet");
				}
				long wiki = beside(m, ctx.isBuy()) ? m.getLow() : m.getHigh();
				long by = SnapshotBuilder.undercut(wiki, settings.getSnapshot());
				return ctx.isBuy() ? wiki + by : Math.max(1, wiki - by);
			}
			case Option.WIKI_BUY:
				if (m == null || !m.hasHigh())
				{
					throw new InvalidOptionException("no wiki sell price yet");
				}
				return m.getHigh();
			case Option.WIKI_SELL:
				if (m == null || !m.hasLow())
				{
					throw new InvalidOptionException("no wiki buy price yet");
				}
				return m.getLow();
			case Option.BREAK_EVEN:
				if (pos == null || !pos.holds())
				{
					throw new InvalidOptionException("you hold none");
				}
				if (pos.getBreakEven() == null)
				{
					throw new InvalidOptionException(SnapshotBuilder.COST_UNKNOWN);
				}
				return pos.getBreakEven();
			case Option.COST_PLUS:
			{
				if (pos == null || !pos.holds())
				{
					throw new InvalidOptionException("you hold none");
				}
				if (pos.getCostTotal() == null)
				{
					throw new InvalidOptionException(SnapshotBuilder.COST_UNKNOWN);
				}
				long target = BigDecimal.valueOf(pos.getCostTotal())
					.multiply(BigDecimal.valueOf(1 + settings.getTargetMarginPercent() / 100d))
					.setScale(0, RoundingMode.CEILING).longValueExact();
				return LiveTax.breakEvenSell(itemId, target, pos.getHeldQty(), ctx.getNowMs());
			}
			case Option.LAST_BUY:
				if (pos == null || pos.getLastBuyPrice() == null)
				{
					throw new InvalidOptionException("no buy recorded");
				}
				return pos.getLastBuyPrice();
			case Option.LAST_SELL:
				if (pos == null || pos.getLastSellPrice() == null)
				{
					throw new InvalidOptionException("no sell recorded");
				}
				return pos.getLastSellPrice();
			case Option.HELD:
				if (pos == null || !pos.holds())
				{
					throw new InvalidOptionException("you hold none");
				}
				return pos.getHeldQty();
			case Option.GE_LIMIT:
			{
				int limit = limitOf(snap.limit(itemId), ctx);
				if (limit <= 0)
				{
					throw new InvalidOptionException("buy limit unknown");
				}
				return limit;
			}
			case Option.REMAINING_LIMIT:
			{
				Integer remaining = remainingLimit(snap, ctx);
				if (remaining == null)
				{
					throw new InvalidOptionException("buy limit unknown");
				}
				return remaining;
			}
			case Option.CASHSTACK:
				return coinsOverPrice(ctx);
			case Option.MAX_AFFORDABLE:
			{
				long affordable = coinsOverPrice(ctx);
				Integer remaining = remainingLimit(snap, ctx);
				return remaining == null ? affordable : Math.min(affordable, remaining);
			}
			default:
				throw new InvalidOptionException("removed in 2.0");
		}
	}

	/** Whether an undercut goes past the wiki's buy price (the lower one for a buy, the higher one for a sell) rather than its sell price. */
	private static boolean beside(MarketPrices m, boolean buy)
	{
		return !m.hasHigh() || m.hasLow() && (buy ? m.getLow() <= m.getHigh() : m.getLow() > m.getHigh());
	}

	/** See {@link Chip#getAge}. */
	private static String age(MarketPrices m, String property, OfferContext ctx)
	{
		if (m == null || !m.hasHigh() && !m.hasLow())
		{
			return null;
		}
		boolean low;
		switch (property)
		{
			case Option.UNDERCUT:
				low = beside(m, ctx.isBuy());
				break;
			case Option.WIKI_BUY:
				low = false;
				break;
			case Option.WIKI_SELL:
				low = true;
				break;
			default:
				return null;
		}
		return old(low ? m.getLowTime() : m.getHighTime(), ctx.getNowMs());
	}

	/** "41m" for a wiki price too old to trust, else null. */
	static String old(long epochSeconds, long nowMs)
	{
		long age = nowMs - epochSeconds * 1000;
		return epochSeconds <= 0 || age < MarketPrices.OLD_MS ? null : UiFormat.duration(age);
	}

	private static long coinsOverPrice(OfferContext ctx) throws InvalidOptionException
	{
		if (ctx.getCoins() <= 0)
		{
			throw new InvalidOptionException("no coins in inventory");
		}
		if (ctx.getPrice() <= 0)
		{
			throw new InvalidOptionException("set a price first");
		}
		return ctx.getCoins() / ctx.getPrice();
	}

	private static int limitOf(LimitInfo limit, OfferContext ctx)
	{
		return limit != null && limit.getLimit() > 0 ? limit.getLimit() : ctx.getGeLimit();
	}

	static Integer remainingLimit(LiveSnapshot snap, OfferContext ctx)
	{
		LimitInfo limit = snap.limit(ctx.getItemId());
		if (limit != null && limit.getLimit() > 0)
		{
			return limit.remaining(ctx.getNowMs());
		}
		return ctx.getGeLimit() > 0 ? ctx.getGeLimit() : null;
	}

	/** "+5", "-1", "*0.9" applied to a value, rounding half up like 1.x. */
	public static long applyModifier(String modifier, long value) throws InvalidOptionException
	{
		String invalid = "modifier must be +, - or * followed by a positive number (e.g. +2, -5, *0.9)";
		if (modifier == null || modifier.length() < 2)
		{
			throw new InvalidOptionException(invalid);
		}
		try
		{
			BigDecimal amount = new BigDecimal(modifier.substring(1));
			if (amount.signum() < 0)
			{
				throw new InvalidOptionException(invalid);
			}
			BigDecimal result = BigDecimal.valueOf(value);
			switch (modifier.charAt(0))
			{
				case '-':
					result = result.subtract(amount);
					break;
				case '+':
					result = result.add(amount);
					break;
				case '*':
					result = result.multiply(amount);
					break;
				default:
					throw new InvalidOptionException(invalid);
			}
			return result.add(new BigDecimal("0.5")).setScale(0, RoundingMode.FLOOR).longValueExact();
		}
		catch (NumberFormatException e)
		{
			throw new InvalidOptionException(invalid);
		}
		catch (ArithmeticException e)
		{
			throw new InvalidOptionException("value is too large");
		}
	}

	static List<Seg> market(MarketPrices m, long nowMs)
	{
		if (m == null || (!m.hasHigh() && !m.hasLow()))
		{
			return Collections.emptyList();
		}
		List<Seg> out = new ArrayList<>(4);
		out.add(Seg.of("Wiki" + (m.hasLow() ? " buy " + UiFormat.price(m.getLow()) : "") + (m.hasLow() && m.hasHigh() ? "," : "")
			+ (m.hasHigh() ? " sell " + UiFormat.price(m.getHigh()) : ""), Theme.TEXT));
		Long margin = m.marginAfterTax(nowMs);
		if (margin != null)
		{
			out.add(Seg.of(", margin ", Theme.TEXT));
			out.add(Seg.of(UiFormat.signedGp(margin), Theme.profit(margin)));
		}
		Long vol = m.volume24h();
		if (vol != null)
		{
			out.add(Seg.of(", " + UiFormat.compactQty(vol) + " a day", Theme.TEXT));
		}
		String old = old(m.hasLow() && m.hasHigh() ? Math.min(m.getLowTime(), m.getHighTime()) : m.getLowTime() + m.getHighTime(), nowMs);
		if (old != null)
		{
			out.add(Seg.of(", " + old + " old", Theme.WARN));
		}
		return out;
	}

	/**
	 * What the offer makes at this price and quantity, in the sidebar's words and by its rules ({@code SnapshotBuilder}): forms,
	 * longest first ("Profit +511,600 (1.7%) if sold, after tax", "est +478,995 (1.1%), 1 over limit", "missing buy"). Empty without a price or
	 * quantity.
	 */
	static List<List<Seg>> outcome(LiveSnapshot snap, OfferContext ctx)
	{
		long q = ctx.getQuantity();
		long p = ctx.getPrice();
		if (q <= 0 || p <= 0)
		{
			return Collections.emptyList();
		}
		int itemId = ctx.getItemId();
		long cost;
		long profit;
		List<Seg> over = Collections.emptyList();
		if (ctx.isBuy())
		{
			MarketPrices m = snap.market(itemId);
			MarketPrices.Valuation v = m == null ? null : m.sellValuation(1);
			Integer left = remainingLimit(snap, ctx);
			if (left != null && q > left)
			{
				over = Collections.singletonList(Seg.of(UiFormat.exact(q - left) + " over limit", Theme.WARN));
			}
			if (v == null)
			{
				return Collections.singletonList(over.isEmpty() ? Collections.singletonList(Seg.of(SnapshotBuilder.NO_PRICE, Theme.DETAIL)) : over);
			}
			cost = p * q;
			profit = LiveTax.netUnit(itemId, v.getPrice(), ctx.getNowMs()) * q - cost;
		}
		else
		{
			Position pos = snap.position(itemId);
			long held = pos == null ? 0 : pos.getHeldQty();
			if (held < q && snap.getBuysOnTheWay().ofNextSale(itemId, q - held))
			{
				return Collections.singletonList(Collections.singletonList(Seg.of(SnapshotBuilder.ON_ITS_WAY, Theme.DETAIL)));
			}
			if (held < q)
			{
				return Collections.singletonList(Collections.singletonList(
					Seg.of((held <= 0 ? "" : UiFormat.exact(q - held) + " ") + SnapshotBuilder.MISSING_BUY, Theme.WARN)));
			}
			Long paid = pos.costOfFirst(q);
			if (paid == null)
			{
				return Collections.singletonList(Collections.singletonList(Seg.of(SnapshotBuilder.COST_UNKNOWN, Theme.DETAIL)));
			}
			cost = paid;
			profit = LiveTax.netUnit(itemId, p, ctx.getNowMs()) * q - cost;
		}
		// nothing is made before it sells: a sell says so as the sidebar does ("if filled"), a buy is an estimate
		String word = ctx.isBuy() ? "est " : "";
		String when = ctx.isBuy() ? "" : " if sold";
		Color c = ctx.isBuy() ? Theme.DETAIL : Theme.profit(profit);
		String percent = " (" + UiFormat.percent(cost > 0 ? (double) profit / cost : null) + ")" + when;
		List<List<Seg>> forms = new ArrayList<>(4);
		forms.add(form(ctx.isBuy() ? word : "Profit ", Seg.of(UiFormat.signedExact(profit), c), percent + ", after tax", over));
		forms.add(form(word, Seg.of(UiFormat.signedExact(profit), c), percent, over));
		forms.add(form(word, Seg.of(UiFormat.signedGp(profit), c), percent, over));
		forms.add(form(word, Seg.of(UiFormat.signedGp(profit), c), when, over));
		return forms;
	}

	private static List<Seg> form(String word, Seg amount, String rest, List<Seg> over)
	{
		List<Seg> out = new ArrayList<>(5);
		if (!word.isEmpty())
		{
			out.add(Seg.of(word, Theme.DETAIL));
		}
		out.add(amount);
		if (!rest.isEmpty())
		{
			out.add(Seg.of(rest, Theme.DETAIL));
		}
		if (!over.isEmpty())
		{
			out.add(Seg.of(", ", Theme.DETAIL));
			out.addAll(over);
		}
		return out;
	}
}
