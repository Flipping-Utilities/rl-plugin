package com.flippingutilities.v2.ingame;

import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.InvalidOptionException;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.MarketPrices;
import com.flippingutilities.v2.live.Position;
import com.flippingutilities.v2.live.SnapshotBuilder;
import lombok.Builder;
import lombok.Value;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Resolves every price/quantity option of the offer setup into a {@link Chip} (value or the reason there is none),
 * plus the market line and the outcome line. Hotkeys and chip clicks both go through {@link #value}, so what a key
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
		/** "Wiki 14.81M ▸ 15.21M  margin +96K  vol 1.2K/24h", or null without wiki data. */
		String marketLine;
		Outcome outcome;
	}

	/** "Sell 2 @ 15,209,999 = +1,048,000 after tax (ROI 3.6%, held 2d)" split for colouring. */
	@Value
	public static class Outcome
	{
		/** "Sell 2 @ 15,209,999" */
		String lead;
		/** "+1,048,000" (or the pre-tax total when the profit can't be known), may be null. */
		String amount;
		/** Sign of the amount for colouring: 1 profit, -1 loss, 0 neutral. */
		int sign;
		/** " after tax (ROI 3.6%, held 2d)" */
		String tail;
		Long profit;

		public String text()
		{
			return lead + (amount == null ? "" : " = " + amount) + (tail == null ? "" : tail);
		}
	}

	private static final List<String> SELL_PRICE_CORE = Arrays.asList(Option.UNDERCUT, Option.WIKI_BUY, Option.BREAK_EVEN, Option.COST_PLUS, Option.LAST_SELL);
	private static final List<String> SELL_PRICE_EXTRA = Arrays.asList(Option.LAST_BUY, Option.WIKI_SELL);
	private static final List<String> BUY_PRICE_CORE = Arrays.asList(Option.UNDERCUT, Option.WIKI_SELL, Option.LAST_BUY);
	private static final List<String> BUY_PRICE_EXTRA = Arrays.asList(Option.WIKI_BUY, Option.LAST_SELL);
	private static final List<String> SELL_QTY_CORE = Collections.singletonList(Option.HELD);
	private static final List<String> SELL_QTY_EXTRA = Arrays.asList(Option.GE_LIMIT, Option.REMAINING_LIMIT);
	private static final List<String> BUY_QTY_CORE = Arrays.asList(Option.REMAINING_LIMIT, Option.MAX_AFFORDABLE);
	private static final List<String> BUY_QTY_EXTRA = Arrays.asList(Option.GE_LIMIT, Option.CASHSTACK, Option.HELD);

	private ChipResolver()
	{
	}

	public static ChipSet resolve(LiveSnapshot snap, OfferContext ctx, List<Option> options, Settings settings, String preselectProperty)
	{
		List<Chip> price = chips(snap, ctx, options, settings, false,
			ctx.isBuy() ? BUY_PRICE_CORE : SELL_PRICE_CORE, ctx.isBuy() ? BUY_PRICE_EXTRA : SELL_PRICE_EXTRA, preselectProperty);
		List<Chip> qty = chips(snap, ctx, options, settings, true,
			ctx.isBuy() ? BUY_QTY_CORE : SELL_QTY_CORE, ctx.isBuy() ? BUY_QTY_EXTRA : SELL_QTY_EXTRA, null);
		return new ChipSet(price, qty, marketLine(snap.market(ctx.getItemId()), ctx.getNowMs()), outcome(snap, ctx));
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
			.preselected(preselected).label(label(property, modifier, ctx.isBuy(), settings));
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

	static String label(String property, String modifier, boolean buy, Settings settings)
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
				if (ctx.isBuy())
				{
					long low = m.hasLow() && m.hasHigh() ? Math.min(m.getLow(), m.getHigh()) : (m.hasLow() ? m.getLow() : m.getHigh());
					return low + SnapshotBuilder.undercut(low, settings.getSnapshot());
				}
				long high = m.hasLow() && m.hasHigh() ? Math.max(m.getLow(), m.getHigh()) : (m.hasHigh() ? m.getHigh() : m.getLow());
				return Math.max(1, high - SnapshotBuilder.undercut(high, settings.getSnapshot()));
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
				return pos.getBreakEven();
			case Option.COST_PLUS:
			{
				if (pos == null || !pos.holds())
				{
					throw new InvalidOptionException("you hold none");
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

	static String marketLine(MarketPrices m, long nowMs)
	{
		if (m == null || (!m.hasHigh() && !m.hasLow()))
		{
			return null;
		}
		StringBuilder sb = new StringBuilder("Wiki ")
			.append(m.hasLow() ? LiveFormat.gp(m.getLow()) : LiveFormat.UNKNOWN)
			.append(" ▸ ")
			.append(m.hasHigh() ? LiveFormat.gp(m.getHigh()) : LiveFormat.UNKNOWN);
		Long margin = m.marginAfterTax(nowMs);
		if (margin != null)
		{
			sb.append("   margin ").append(LiveFormat.signedGp(margin));
		}
		Long vol = m.volume24h();
		if (vol != null)
		{
			sb.append("   vol ").append(LiveFormat.gp(vol)).append("/24h");
		}
		return sb.toString();
	}

	static Outcome outcome(LiveSnapshot snap, OfferContext ctx)
	{
		long q = ctx.getQuantity();
		long p = ctx.getPrice();
		if (q <= 0 || p <= 0)
		{
			return null;
		}
		int itemId = ctx.getItemId();
		String lead = (ctx.isBuy() ? "Buy " : "Sell ") + LiveFormat.exact(q) + " @ " + LiveFormat.exact(p);
		if (!ctx.isBuy())
		{
			Position pos = snap.position(itemId);
			long held = pos == null ? 0 : pos.getHeldQty();
			long net = LiveTax.netUnit(itemId, p, ctx.getNowMs());
			if (held <= 0)
			{
				return new Outcome(lead, LiveFormat.exact(net * q), 0, " after tax · no buy recorded", null);
			}
			long covered = Math.min(q, held);
			long cost = pos.costOfFirst(covered);
			long profit = net * covered - cost;
			StringBuilder tail = new StringBuilder(" after tax (ROI ")
				.append(LiveFormat.percent(cost > 0 ? (double) profit / cost : null));
			if (pos.getHeldSince() != null)
			{
				tail.append(", held ").append(LiveFormat.duration(ctx.getNowMs() - pos.getHeldSince()));
			}
			tail.append(")");
			if (covered < q)
			{
				tail.append(" · ").append(LiveFormat.exact(q - covered)).append(" missing buy");
			}
			return new Outcome(lead, LiveFormat.signedExact(profit), Long.signum(profit), tail.toString(), profit);
		}
		MarketPrices m = snap.market(itemId);
		MarketPrices.Valuation v = m == null ? null : m.sellValuation(1);
		if (v == null)
		{
			return new Outcome(lead + " = " + LiveFormat.exact(p * q), null, 0, " · no wiki price yet", null);
		}
		long profit = (LiveTax.netUnit(itemId, v.getPrice(), ctx.getNowMs()) - p) * q;
		StringBuilder tail = new StringBuilder(" after tax at wiki ").append(LiveFormat.gp(v.getPrice()))
			.append(" (ROI ").append(LiveFormat.percent((double) profit / (p * q))).append(")");
		Integer remaining = remainingLimit(snap, ctx);
		if (remaining != null && q > remaining)
		{
			tail.append(" · over limit by ").append(LiveFormat.exact(q - remaining));
		}
		return new Outcome(lead, LiveFormat.signedExact(profit), Long.signum(profit), tail.toString(), profit);
	}
}
