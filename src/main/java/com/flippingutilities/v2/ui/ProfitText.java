package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.ProfitAnswer;
import com.flippingutilities.v2.ui.components.ProfitLine;
import com.flippingutilities.v2.ui.components.StillOutBar;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.TextStyle;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Set;

/** The words of the Profit tab, from its figures. */
final class ProfitText
{
	/** Periods in which someone who trades has sold something: an empty one means they are new. */
	private static final Set<Period.Kind> LONG = EnumSet.of(Period.Kind.THIS_WEEK, Period.Kind.LAST_7D, Period.Kind.LAST_30D,
		Period.Kind.THIS_MONTH, Period.Kind.THIS_YEAR, Period.Kind.ALL);

	private ProfitText()
	{
	}

	// ---- periods ----------------------------------------------------------------------------------------------------

	/** What a period from the menu is called in the period strip; one word, the card has it in full. */
	static String chip(Period p)
	{
		switch (p.getKind())
		{
			case THIS_WEEK:
				return "Week";
			case THIS_MONTH:
				return "Month";
			case THIS_YEAR:
				return "Year";
			case LAST_7D:
				return "7 days";
			case LAST_30D:
				return "30 days";
			case CUSTOM:
				return p.getFrom().equals(p.getTo()) ? p.chip() : "Dates";
			default:
				return p.chip();
		}
	}

	/** Completes "made" and "Nothing sold": "this week", "in the last 36 hours", "on Fri 18 Dec", "in November", "in 2025". */
	static String when(Period p, LocalDate today)
	{
		switch (p.getKind())
		{
			case LAST_7D:
			case LAST_30D:
			case LAST_HOURS:
				return "in the " + p.phrase();
			case CUSTOM:
				LocalDate from = p.getFrom();
				LocalDate to = p.getTo();
				String year = from.getYear() == today.getYear() ? "" : " " + from.getYear();
				if (from.equals(to))
				{
					return "on " + UiFormat.day(from) + year;
				}
				if (from.getDayOfYear() == 1 && to.equals(from.plusYears(1).minusDays(1)))
				{
					return "in " + from.getYear();
				}
				if (from.getDayOfMonth() == 1 && to.equals(from.plusMonths(1).minusDays(1)))
				{
					return "in " + from.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + year;
				}
				return p.phrase(today.getYear());
			default:
				return p.phrase();
		}
	}

	/** Without "in the" and the like, for a narrow card and the way back. */
	static String shortWhen(Period p, LocalDate today)
	{
		return when(p, today).replaceFirst("^(in the|in|on) ", "");
	}

	/** Where counting really begins when hidden history cuts into the period, or null. */
	private static LocalDate cutOff(ProfitSnapshot s, long now, ZoneId zone)
	{
		// the session's start isn't known here: it may be older than the cut-off, so it counts as cut
		return s.getHiddenBeforeMs() == null || s.getPeriod().resolve(now, zone, 0, null).getFromMs() >= s.getHiddenBeforeMs() ? null
			: Instant.ofEpochMilli(s.getHiddenBeforeMs()).atZone(zone).toLocalDate();
	}

	// ---- the answer -------------------------------------------------------------------------------------------------

	/** @param back the period to go back to, or null */
	static ProfitAnswer.Model answer(ProfitSnapshot s, Period back, long now, ZoneId zone)
	{
		LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
		Period p = s.getPeriod();
		LocalDate cut = cutOff(s, now, zone);
		// "all time" isn't true with older history hidden; a range of days and the session keep their name
		boolean since = cut != null && !s.isHiddenDiffers() && p.getKind() != Period.Kind.CUSTOM && p.getKind() != Period.Kind.SESSION;
		String when = since ? "since " + Period.custom(cut, cut).phrase(today.getYear()) : when(p, today);
		ProfitAnswer.Model.ModelBuilder m = ProfitAnswer.Model.builder().color(Theme.profit(s.getProfit()));
		boolean sold = !s.getBars().isEmpty();
		if (sold || s.getFlips() > 0 || s.getProfit() != 0)
		{
			String verb = s.getProfit() < 0 ? "lost " : "made ";
			m.profit(UiFormat.signedGp(s.getProfit())).phrase(verb + when).phrase(since ? when : shortWhen(p, today))
				.counts(UiFormat.plural(s.getFlips(), "flip", "flips") + (s.getRoi() == null ? "" : UiFormat.DOT + "ROI " + UiFormat.percent(s.getRoi())));
		}
		else
		{
			// a sale of something never bought is a sale, so "nothing sold" would be wrong
			String none = s.getNotCounted() == 0 ? "Nothing sold " : "No known profit ";
			m.phrase(none + when).phrase(none + (since ? when : shortWhen(p, today)))
				.counts(s.isShowHolding() && s.getNotCounted() == 0 && LONG.contains(p.getKind()) ? "Your profit shows here once you sell." : "");
		}
		return m.rate(s.getGpPerHour() == null || s.getProfit() == 0 ? "" : UiFormat.signedGp(s.getGpPerHour()) + "/h")
			.tax(s.getTax() == 0 ? "" : "after " + UiFormat.gp(s.getTax()) + " tax")
			.missing(missing(s, ", no buy known")).missingShort(missing(s, " (no buy)")).canReview(canReview(s))
			.hidden(cut == null ? "" : s.isHiddenDiffers() ? "Some history is hidden" : "Older history is hidden")
			.back(back == null ? "" : shortWhen(back, today)).bars(s.getBars()).build();
	}

	/** Whether the queue can hold all the sales left out: "219 sales not counted" must not lead to a list of 2. */
	private static boolean canReview(ProfitSnapshot s)
	{
		return s.getNotCounted() > 0 && s.getNotCounted() <= s.getUnresolvedCount();
	}

	/** "2 sales not counted"; when they don't wait for an answer, why ({@code reason}): drops and bonds were never bought. */
	private static String missing(ProfitSnapshot s, String reason)
	{
		int n = s.getNotCounted();
		return n == 0 ? "" : (n < 0 ? "Some sales" : UiFormat.plural(n, "sale", "sales")) + " not counted" + (canReview(s) ? "" : reason);
	}

	// ---- what is still out ------------------------------------------------------------------------------------------

	static StillOutBar.Model stillOut(ProfitSnapshot s)
	{
		int waiting = s.getUnresolvedCount();
		return StillOutBar.Model.builder()
			.holding(s.isShowHolding() ? UiFormat.gp(s.getHoldingAtCost()) : null)
			.holdingNote(s.getHoldingIfSold() == null ? "at cost" : "at cost, est " + UiFormat.signedGp(s.getHoldingIfSold()))
			.review(s.isShowUnresolved() ? UiFormat.exact(waiting) + " to review" : null)
			.reviewNote(waiting == 0 || s.getUnresolvedNotCounted() == 0 ? "" : UiFormat.gp(s.getUnresolvedNotCounted()) + " not counted")
			.waiting(waiting > 0).build();
	}

	// ---- rows -------------------------------------------------------------------------------------------------------

	static ProfitLine.Model line(ProfitRow r)
	{
		String sold = r.isRecipe() ? "recipe, " + UiFormat.qty(r.getQty()) + " made"
			: r.getFlips() == 0 && r.getUnknown() == 0 ? "used up or lost" : UiFormat.plural(r.getFlips(), "flip", "flips");
		String roi = r.getRoi() == null ? "" : UiFormat.percent(r.getRoi());
		return ProfitLine.Model.builder().itemId(r.getItemId()).name(r.getName())
			.sold(sold + (r.getUnknown() == 0 ? "" : ", " + r.getUnknown() + " not counted") + (r.getAccountName() == null ? "" : UiFormat.DOT + r.getAccountName()))
			// an item with sales of unknown profit only made nothing that is known
			.profit(r.getFlips() == 0 && r.getProfit() == 0 ? UiFormat.UNKNOWN : UiFormat.signedGp(r.getProfit())).profitColor(Theme.profit(r.getProfit()))
			.roi(roi).more((roi.isEmpty() ? "no known cost" : "ROI " + roi) + (r.getTax() == 0 ? "" : ", after " + UiFormat.gp(r.getTax()) + " tax")).build();
	}
}
