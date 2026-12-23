package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ingame.SlotTooltipText;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * An offer in words. Lines that may not fit come as a list of forms, longest first; the row takes the first that fits,
 * so what matters is shortened on purpose and never cut by an ellipsis.
 */
@Value
final class OfferText
{
	private static final String MISSING_BUY = "missing buy";
	private static final String LAST_FILL = "last fill ";

	Glyph glyph;
	/** What is going on: "Outbid by 12.0K" ("Undercut by" for a sell), "Idle 22m, not outbid", "Idle 22m, wiki 41m old". */
	String state;
	/** Side, fill and price or state: "Sell 2/5 at 1.742M, wiki 1.730M", "Buy 8.4K/18K, best price", "Sold 1". */
	String facts;
	/** "last fill 4m", or "placed 5m" while nothing filled; "2m ago" once finished. Empty when unknown or already said. */
	String ago;
	/** The same for a row without the room: "4m ago". */
	String agoShort;
	/** What it makes ("+972K", "est +18.0K", "made +1.01M"), or why that is unknown ("missing buy"). */
	List<Seg> figure;
	/** The same without "made", for when the name needs the room. An estimate always says that it is one. */
	List<Seg> bareFigure;
	String tip;
	/** The offer in one sentence. */
	String spoken;

	/** @param wikiSell what the item sells for at the wiki now, or null: an estimate rests on it */
	static OfferText of(SlotRow s, long now, Long wikiSell)
	{
		Long since = s.getLastActivityAt() == null ? null : Long.valueOf(Math.max(0, now - s.getLastActivityAt()));
		List<Seg> figure = figure(s);
		String basis = basis(s, wikiSell);
		String state = state(s, since, now);
		String facts = facts(s, now);
		String ago = ago(s, since, now);
		return new OfferText(glyph(s.getState()), state, facts, ago, ago.startsWith(LAST_FILL) ? ago.substring(LAST_FILL.length()) + " ago" : ago,
			figure, figure.isEmpty() || s.isBuy() ? figure : figure.subList(figure.size() - 1, figure.size()),
			tip(s, since, now, basis), spoken(s, since, state, facts, basis));
	}

	/** What the figure means: "Estimate +21.0M if it fills and resells at wiki 1.502B, after tax", or null without one. */
	private static String basis(SlotRow s, Long wikiSell)
	{
		if (s.getProfitIfFilled() == null)
		{
			return MISSING_BUY.equals(s.getProfitUnknownReason()) ? "Profit unknown: the plugin didn't see the buy" : null;
		}
		String amount = UiFormat.signedGp(s.getProfitIfFilled());
		boolean done = s.getState() == SlotState.DONE;
		if (!s.isBuy())
		{
			return done ? "Made " + amount + ", after tax" : amount + " if it fills, after tax";
		}
		return "Estimate " + amount + " if it " + (done ? "" : "fills and ") + "resells at "
			+ (wikiSell == null ? "the wiki price" : "wiki " + UiFormat.price(wikiSell)) + ", after tax";
	}

	private static String spoken(SlotRow s, Long since, String state, String facts, String basis)
	{
		boolean look = s.getState() == SlotState.OUTBID || s.getState() == SlotState.IDLE;
		return s.getItemName() + ", " + (look ? state + ", " : "") + facts + (basis == null ? "" : ". " + basis)
			+ (since == null || s.getState() == SlotState.IDLE ? "" : ". " + (s.getState() == SlotState.DONE ? "Finished " : s.getFilledQty() > 0 ? "Last fill " : "Placed ")
				+ UiFormat.duration(since) + (since < 60_000 ? "" : " ago"))
			+ (s.getState() == SlotState.DONE ? ", ready to collect" : "") + ". GE slot " + (s.getIndex() + 1);
	}

	private static Glyph glyph(SlotState state)
	{
		switch (state)
		{
			case OUTBID:
				return Glyph.OUTBID;
			case IDLE:
				return Glyph.PAUSE;
			case DONE:
				return Glyph.DONE;
			case COMPETITIVE:
				return Glyph.BEST;
			default:
				return Glyph.UNKNOWN;
		}
	}

	/** "wiki 41m old" when the price is too old to judge the offer by, else null. */
	private static String oldPrice(SlotRow s, long now)
	{
		Long at = s.getMarketPriceAt();
		return s.getMarketPrice() == null || at == null || now - at < WatchTable.OLD_PRICE_MS ? null
			: "wiki " + UiFormat.duration(now - at) + " old";
	}

	private static String state(SlotRow s, Long since, long now)
	{
		String old = oldPrice(s, now);
		switch (s.getState())
		{
			case OUTBID:
				// the two prices are on the next line: from an old one no exact distance
				return (s.isBuy() ? "Outbid" : "Undercut") + (old != null ? ", " + old : " by " + UiFormat.gp(s.getOutbidBy()));
			case IDLE:
				return "Idle " + UiFormat.duration(since) + (old != null ? ", " + old : s.getMarketPrice() == null ? "" : ", not " + SlotTooltipText.beaten(s.isBuy()));
			case DONE:
				return done(s);
			case COMPETITIVE:
				return "Best price";
			default:
				return "No wiki price";
		}
	}

	private static String done(SlotRow s)
	{
		if (s.getFilledQty() <= 0)
		{
			return "Cancelled, nothing " + (s.isBuy() ? "bought" : "sold");
		}
		String filled = (s.isBuy() ? "Bought " : "Sold ") + UiFormat.compactQty(s.getFilledQty());
		return s.getFilledQty() < s.getTotalQty() ? filled + " of " + UiFormat.compactQty(s.getTotalQty()) + ", cancelled" : filled;
	}

	private static String facts(SlotRow s, long now)
	{
		if (s.getState() == SlotState.DONE)
		{
			return done(s);
		}
		String fill = (s.isBuy() ? "Buy " : "Sell ") + UiFormat.compactQty(s.getFilledQty()) + "/" + UiFormat.compactQty(s.getTotalQty());
		if (s.getState() == SlotState.COMPETITIVE)
		{
			String old = oldPrice(s, now);
			return fill + ", " + (old != null ? old : "best price");
		}
		return fill + " at " + UiFormat.price(s.getListedPrice())
			+ (s.getMarketPrice() == null ? "" : ", wiki " + UiFormat.price(s.getMarketPrice()));
	}

	/** Says what it measures: a bare "47m ago" next to "Outbid by 12.0K" would read as outbid for 47 minutes. */
	private static String ago(SlotRow s, Long since, long now)
	{
		if (since == null || s.getState() == SlotState.IDLE || s.getState() == SlotState.OUTBID && oldPrice(s, now) != null)
		{
			return "";
		}
		String t = UiFormat.duration(since);
		if (s.getState() == SlotState.DONE)
		{
			return since < 60_000 ? "just now" : t + " ago";
		}
		return (s.getFilledQty() > 0 ? LAST_FILL : "placed ") + t;
	}

	private static List<Seg> figure(SlotRow s)
	{
		boolean done = s.getState() == SlotState.DONE;
		if (s.getProfitIfFilled() == null)
		{
			if (done && s.getFilledQty() <= 0)
			{
				return Collections.emptyList(); // cancelled before anything traded: no money to speak of
			}
			String why = s.getProfitUnknownReason();
			return Collections.singletonList(Seg.of(why == null ? UiFormat.UNKNOWN : why, MISSING_BUY.equals(why) ? Theme.WARN : Theme.DETAIL));
		}
		String amount = UiFormat.signedGp(s.getProfitIfFilled());
		// a buy's figure is a projection (it fills and resells at the wiki price now), not money made or lost: "est" and
		// neutral, so green and red stay for a sell's own result; "made" once that is real
		return s.isBuy() ? Arrays.asList(Seg.of("est ", Theme.DETAIL), Seg.of(amount, Theme.DETAIL))
			: Arrays.asList(Seg.of(done ? "made " : "", Theme.DETAIL), Seg.of(amount, Theme.profit(s.getProfitIfFilled())));
	}

	private static String tip(SlotRow s, Long since, long now, String basis)
	{
		StringBuilder sb = new StringBuilder("<html>").append(s.getItemName()).append(", GE slot ").append(s.getIndex() + 1)
			.append("<br>").append(s.isBuy() ? "Buying " : "Selling ").append(UiFormat.exact(s.getTotalQty())).append(" at ")
			.append(UiFormat.exact(s.getListedPrice())).append(" gp, ").append(UiFormat.exact(s.getFilledQty())).append(" filled");
		if (s.getMarketPrice() != null)
		{
			sb.append("<br>Wiki price now: ").append(UiFormat.exact(s.getMarketPrice())).append(" gp");
			if (s.getMarketPriceAt() != null)
			{
				sb.append(", from ").append(UiFormat.duration(now - s.getMarketPriceAt())).append(" ago");
			}
		}
		if (since != null && s.getState() != SlotState.DONE)
		{
			sb.append(s.getFilledQty() > 0 ? "<br>Last fill " : "<br>Placed ").append(UiFormat.duration(since)).append(" ago");
		}
		if (s.getState() == SlotState.OUTBID)
		{
			sb.append("<br>It moved past your offer by ").append(UiFormat.exact(s.getOutbidBy())).append(" gp");
		}
		else if (s.getState() == SlotState.DONE)
		{
			sb.append("<br>Finished: collect it from the Grand Exchange");
		}
		if (basis != null)
		{
			sb.append("<br>").append(basis);
		}
		return sb.append("</html>").toString();
	}
}
