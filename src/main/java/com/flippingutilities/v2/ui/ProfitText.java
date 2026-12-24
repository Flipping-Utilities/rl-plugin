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
import java.time.ZonedDateTime;
import java.time.format.TextStyle;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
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
	static String chip(Period p, ZoneId zone)
	{
		switch (p.getKind())
		{
			case THIS_WEEK:
				return "Week";
			case THIS_MONTH:
				return "Month";
			case THIS_YEAR:
				return "Year";
			case CUSTOM:
				return p.getFrom().equals(p.getTo()) ? p.chip() : "Dates";
			case SPAN:
				Hours h = new Hours(p, zone);
				return h.isPartOfDay() ? h.time(h.from) : h.isToMidnight() ? Period.custom(h.first, h.first).chip() : "Dates";
			default:
				return p.chip();
		}
	}

	/** A period that isn't whole days. */
	private static final class Hours
	{
		private final ZonedDateTime from;
		private final ZonedDateTime to;
		private final LocalDate first;
		private final LocalDate last;

		Hours(Period p, ZoneId zone)
		{
			from = Instant.ofEpochMilli(p.getSpan().getFromMs()).atZone(zone);
			to = Instant.ofEpochMilli(p.getSpan().getToMs()).atZone(zone);
			first = from.toLocalDate();
			last = to.minusNanos(1).toLocalDate();
		}

		/** A step of a chart by the clock. */
		boolean isPartOfDay()
		{
			return first.equals(last) && !to.isAfter(from.plusHours(1));
		}

		/** The end of a day. */
		boolean isToMidnight()
		{
			return first.equals(last);
		}

		/** "14:00 - 15:00", "from 18:00", "25 Aug 18:00 - 31 Aug". */
		String words()
		{
			return isPartOfDay() ? time(from) + " - " + time(to) : isToMidnight() ? "from " + time(from)
				: Period.custom(first, first).phrase() + " " + time(from) + " - " + Period.custom(last, last).phrase();
		}

		/** The day, where the words don't have it. */
		String day(LocalDate today)
		{
			return !isToMidnight() ? "" : first.equals(today) ? " today" : ", " + UiFormat.day(first) + year(first, today);
		}

		private static String time(ZonedDateTime t)
		{
			return com.flippingutilities.utilities.ClockTime.of(t);
		}
	}

	private static String year(LocalDate day, LocalDate today)
	{
		return day.getYear() == today.getYear() ? "" : " " + day.getYear();
	}

	/** Completes "made" and "Nothing sold": "this week", "in the last 36 hours", "on Fri 18 Dec", "14:00 - 15:00 today", "in 2025". */
	static String when(Period p, LocalDate today, ZoneId zone)
	{
		switch (p.getKind())
		{
			case LAST_7D:
			case LAST_30D:
			case LAST_HOURS:
				return "in the " + p.phrase();
			case SPAN:
				Hours h = new Hours(p, zone);
				return h.words() + h.day(today);
			case CUSTOM:
				LocalDate from = p.getFrom();
				LocalDate to = p.getTo();
				if (from.equals(to))
				{
					return "on " + UiFormat.day(from) + year(from, today);
				}
				if (from.getDayOfYear() == 1 && to.equals(from.plusYears(1).minusDays(1)))
				{
					return "in " + from.getYear();
				}
				if (from.getDayOfMonth() == 1 && to.equals(from.plusMonths(1).minusDays(1)))
				{
					return "in " + from.getMonth().getDisplayName(TextStyle.FULL, Locale.ENGLISH) + year(from, today);
				}
				return p.phrase(today.getYear());
			default:
				return p.phrase();
		}
	}

	/** Without "in the" and the like, for a narrow card and the way back. */
	static String shortWhen(Period p, LocalDate today, ZoneId zone)
	{
		return p.getKind() == Period.Kind.SPAN ? new Hours(p, zone).words() : when(p, today, zone).replaceFirst("^(in the|in|on) ", "");
	}

	// ---- the answer -------------------------------------------------------------------------------------------------

	/** Hidden history: whether it reaches into the period, and what is left of it, in words. */
	private static final class Cut
	{
		private final boolean cut;
		/** Nothing of the period is left. */
		private final boolean all;
		private final String when;
		private final String shortWhen;

		Cut(ProfitSnapshot s, LocalDate today, long now, ZoneId zone)
		{
			Period p = s.getPeriod();
			String whole = when(p, today, zone);
			String shortWhole = shortWhen(p, today, zone);
			if (!reaches(s, now, zone))
			{
				cut = false;
				all = false;
				when = whole;
				shortWhen = shortWhole;
				return;
			}
			cut = true;
			LocalDate since = Instant.ofEpochMilli(s.getHiddenBeforeMs()).atZone(zone).toLocalDate();
			boolean dates = p.getKind() == Period.Kind.CUSTOM || p.getKind() == Period.Kind.SPAN;
			long end = p.resolve(now, zone, 0, null).getToMs();
			all = dates && end <= s.getHiddenBeforeMs() && !s.isHiddenDiffers();
			if (s.isHiddenDiffers())
			{
				// the accounts hide different days: there is no one day to name
				when = whole + ", some hidden";
				shortWhen = "some hidden";
			}
			else if (all)
			{
				when = shortWhole;
				shortWhen = shortWhole;
			}
			else
			{
				LocalDate last = dates ? Instant.ofEpochMilli(end - 1).atZone(zone).toLocalDate() : null;
				when = dates ? when(Period.custom(since, last), today, zone) : "since " + Period.custom(since, since).phrase(today.getYear());
				shortWhen = when.replaceFirst("^on ", "");
			}
		}

		private static boolean reaches(ProfitSnapshot s, long now, ZoneId zone)
		{
			if (s.getHiddenBeforeMs() == null)
			{
				return false;
			}
			if (s.getPeriod().getKind() == Period.Kind.SESSION)
			{
				// when it began isn't known here, but its chart then begins at the cut-off
				return !s.getBars().isEmpty()
					&& s.getBars().get(0).getFrom().equals(Instant.ofEpochMilli(s.getHiddenBeforeMs()).atZone(zone).toLocalDateTime());
			}
			return s.getPeriod().resolve(now, zone, 0, null).getFromMs() < s.getHiddenBeforeMs();
		}
	}

	/** @param back the period to go back to, or null */
	static ProfitAnswer.Model answer(ProfitSnapshot s, Period back, long now, ZoneId zone)
	{
		LocalDate today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
		Cut c = new Cut(s, today, now, zone);
		ProfitAnswer.Model.ModelBuilder m = ProfitAnswer.Model.builder().color(Theme.profit(s.getProfit()));
		boolean sold = !s.getBars().isEmpty();
		if (sold || s.getFlips() > 0 || s.getProfit() != 0)
		{
			String verb = s.getProfit() < 0 ? "lost" : "made";
			m.profit(UiFormat.signedGp(s.getProfit())).phrase(verb + " " + c.when);
			if (s.isHiddenDiffers() && c.cut)
			{
				m.phrase(verb + ", " + c.shortWhen);
			}
			else if (s.getPeriod().getKind() == Period.Kind.SPAN)
			{
				m.phrase(verb + " " + c.shortWhen);
			}
			m.phrase(c.shortWhen).counts(UiFormat.plural(s.getFlips(), "flip", "flips") + (s.getRoi() == null ? "" : UiFormat.DOT + "ROI " + UiFormat.percent(s.getRoi())));
		}
		else if (c.all)
		{
			m.phrase(Character.toUpperCase(c.when.charAt(0)) + c.when.substring(1) + " is hidden").counts("");
		}
		else
		{
			// a sale of something never bought is a sale, so "nothing sold" would be wrong
			String none = s.getNotCounted() == 0 ? "Nothing sold " : "No known profit ";
			boolean idle = s.isShowHolding() && s.getNotCounted() == 0 && LONG.contains(s.getPeriod().getKind());
			m.phrase(none + c.when).phrase(none + c.shortWhen)
				.counts(idle ? "Your " + UiFormat.gp(s.getHoldingAtCost()) + " of stock counts here once sold." : "");
		}
		// the session's rate is of all of it
		return m.rate(s.getGpPerHour() == null || s.getProfit() == 0 || c.cut ? "" : UiFormat.signedGp(s.getGpPerHour()) + "/h")
			.tax(s.getTax() == 0 ? "" : "after " + UiFormat.gp(s.getTax()) + " tax")
			.missing(missing(s)).canReview(canReview(s))
			.hidden(c.cut).back(back == null ? "" : shortWhen(back, today, zone)).bars(s.getBars()).build();
	}

	/** Whether the queue can hold all the sales left out: "219 sales not counted" must not lead to a list of 2. */
	private static boolean canReview(ProfitSnapshot s)
	{
		return s.getNotCounted() > 0 && s.getNotCounted() <= s.getUnresolvedCount();
	}

	/** "2 sales not counted"; when they don't wait for an answer, also why. */
	private static List<String> missing(ProfitSnapshot s)
	{
		int n = s.getNotCounted();
		if (n == 0)
		{
			return Collections.emptyList();
		}
		String left = (n < 0 ? "Some sales" : UiFormat.plural(n, "sale", "sales")) + " not counted";
		return canReview(s) ? Collections.singletonList(left) : Arrays.asList(left + ": sold without a buy", left + ": no buy", left);
	}

	// ---- what is still out ------------------------------------------------------------------------------------------

	static StillOutBar.Model stillOut(ProfitSnapshot s)
	{
		int waiting = s.getUnresolvedCount();
		return StillOutBar.Model.builder()
			.holding(s.isShowHolding() ? UiFormat.gp(s.getHoldingAtCost()) : null)
			.holdingNote(s.getHoldingIfSold() == null ? "at cost" : UiFormat.signedGp(s.getHoldingIfSold()) + " if sold")
			.review(s.isShowUnresolved() ? UiFormat.exact(waiting) + " to review" : null)
			.reviewNote(s.getUnresolvedNotCounted() == 0 ? ""
				// some of it is of sales that aren't asked about yet: their order is still selling
				: s.getUnresolvedWaiting() > 0 ? UiFormat.gp(s.getUnresolvedNotCounted()) + " not counted yet"
				: waiting == 0 ? "" : "sold for " + UiFormat.gp(s.getUnresolvedNotCounted()) + " in all")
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
