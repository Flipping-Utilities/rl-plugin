package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/** What the pages of sales to review say. Every guess is put as a question a plain "yes" answers. */
final class UnresolvedWords
{
	/** The answer every kind has: leave it as it is. */
	private static final String LEAVE = "leave";
	private static final String BOUGHT_BACK = "Sold first, bought back ";
	private static final String DECANTED = "Decanted from ";
	private static final long DAY = 24 * 3_600_000L;

	private UnresolvedWords()
	{
	}

	/** Answered sales that go on selling, or null without any. */
	static String waiting(int n)
	{
		return n == 0 ? null : n == 1 ? "A sale you answered has sold more. You're asked about the rest when its order ends."
			: UiFormat.exact(n) + " sales you answered have sold more. You're asked about the rest when their orders end.";
	}

	// ---- a row of the list -------------------------------------------------------------------------------------

	/** @param canAnswer whether a guess can be taken here */
	static ReviewRow.Model row(UnresolvedRow r, boolean canAnswer, long now)
	{
		String sold = r.getHeadline() == null || r.getHeadline().startsWith("x") ? "" : r.getHeadline();
		String who = r.getAccountName() == null ? "" : r.getAccountName() + (sold.isEmpty() ? "" : UiFormat.DOT);
		boolean guess = guessed(r);
		// a yes that changes profit by who knows what is given on the row's own page, where the exact change stands
		boolean known = guess && !r.isChecking() && r.getGuessEffect() != null;
		boolean yes = known && canAnswer;
		List<String> asks = asks(r);
		String effect = r.isChecking() && guess ? "checking…" : !known ? ago(r.getAtMs(), now) : r.getGuessEffect() == 0 ? moves(r) ? "" : "same profit"
			: UiFormat.signedGp(r.getGuessEffect());
		String sure = r.isChecking() || !guess ? "" : r.getConfidence() == Confidence.SURE ? " (sure)" : r.getConfidence() == Confidence.MAYBE ? " (not sure)" : "";
		String full = r.getItemName() + (r.getQty() > 1 ? " x" + UiFormat.exact(r.getQty()) : "") + (sold.isEmpty() ? "" : ", " + sold) + (who.isEmpty() ? "" : " on " + r.getAccountName()) + ". "
			+ (guess ? asks.get(0) : question(r)) + (!known ? "" : r.getGuessEffect() == 0 ? " Profit stays the same" : " Profit " + effect) + sure;
		return ReviewRow.Model.builder()
			.itemId(r.getItemId())
			.name(r.getItemName())
			.qty(r.getQty() > 1 ? "x" + UiFormat.qty(r.getQty()) : "")
			// whose it is takes the place of "sold": there is no room for both beside a long name
			.value(who.isEmpty() ? sold : who + sold.substring(sold.indexOf(' ') + 1))
			.shortValue(who.isEmpty() ? sold.substring(sold.indexOf(' ') + 1) : r.getAccountName())
			.asks(asks)
			.effect(effect)
			.effectColor(known && r.getGuessEffect() != 0 ? Theme.profit(r.getGuessEffect()) : guess && r.isChecking() ? Theme.INFO : Theme.DETAIL)
			.button(yes ? "Yes" : null)
			.full(full)
			.build();
	}

	private static boolean guessed(UnresolvedRow r)
	{
		return r.getGuess() != null && (r.getConfidence() != null || r.isChecking());
	}

	/** Its answer changes what is held: that profit stays as it is needs no words. */
	private static boolean moves(UnresolvedRow r)
	{
		return r.getKind() == UnresolvedKind.LONG_HELD || r.getKind() == UnresolvedKind.MISTAKE;
	}

	private static String ago(long at, long now)
	{
		return now - at < 60_000 ? "just now" : UiFormat.duration(now - at) + " ago";
	}

	/** The question about a row, the longest wording first. */
	static List<String> asks(UnresolvedRow r)
	{
		List<String> out = new ArrayList<>();
		if (!guessed(r))
		{
			boolean sale = r.getKind() != UnresolvedKind.LONG_HELD && r.getKind() != UnresolvedKind.MISTAKE;
			// short: in the list it stands under itself again and again
			out.add(sale ? "Where from?" : "What about this one?");
			return out;
		}
		String guess = Seg.plain(r.getGuess());
		if (guess.startsWith(DECANTED))
		{
			out.add(guess + "?");
			// "Saradomin brew(4)" was decanted from the same brew: its doses are enough
			int dose = guess.lastIndexOf('(');
			out.add(dose < 0 ? "Decanted?" : DECANTED + guess.substring(dose) + "?");
			out.add("Decanted?");
		}
		else if (guess.startsWith("Made from "))
		{
			out.add(guess + "?");
			out.add("Made from parts?");
			out.add("From parts?");
		}
		else if (guess.startsWith(BOUGHT_BACK))
		{
			String later = guess.substring(BOUGHT_BACK.length());
			boolean maybe = r.getConfidence() == Confidence.MAYBE;
			out.add((maybe ? "Maybe sold first, bought back " : BOUGHT_BACK) + later + "?");
			out.add((maybe ? "Maybe bought back " : "Bought back ") + later + "?");
			out.add("Bought back " + later + "?");
			out.add("Bought back?");
		}
		else if (r.getGuessNote() != null && r.getGuessNote().startsWith("covers "))
		{
			// a yes answers a part of the sale only
			String part = r.getGuessNote().substring("covers ".length());
			out.add(part + " " + Character.toLowerCase(guess.charAt(0)) + guess.substring(1) + "?");
			out.add(part + " " + guess.substring(guess.indexOf(' ') + 1) + "?");
			out.add(guess.substring(guess.indexOf(' ') + 1, guess.indexOf(' ') + 2).toUpperCase(java.util.Locale.ROOT) + guess.substring(guess.indexOf(' ') + 2) + "?");
		}
		else if (guess.startsWith("Bought on "))
		{
			out.add(guess + "?");
			out.add(guess.substring("Bought ".length()) + "?");
		}
		else if (late(r))
		{
			out.add("Late trades: recalculate?");
			out.add("Recalculate?");
		}
		else
		{
			// these change what is held, not how a sale is counted: say what a yes does
			if (r.getKind() == UnresolvedKind.MISTAKE)
			{
				out.add("Remove the extra order?");
				out.add("Remove the extra?");
			}
			else if (r.getKind() == UnresolvedKind.LONG_HELD)
			{
				out.add(guess.startsWith("An ") ? "Move to Investments?" : "Move to Kept?");
			}
			else
			{
				out.add(guess + "?");
			}
		}
		return out;
	}

	/** Trades that arrived after later ones were counted: a recalculation is asked, not whether an order is real. */
	private static boolean late(UnresolvedRow r)
	{
		return r.getGuess() != null && r.getGuess().startsWith("Recalculate");
	}

	private static String where(long qty)
	{
		return qty == 1 ? "Where did it come from?" : "Where did they come from?";
	}

	// ---- the list ----------------------------------------------------------------------------------------------

	/** What a yes to every sure guess does, on its button. */
	static String sure(long n, String what, Long profit)
	{
		return "Yes to " + UiFormat.exact(n) + " sure " + (what == null ? "guesses" : what) + (profit == null || profit == 0 ? "" : ", " + UiFormat.signedGp(profit));
	}

	/** "12 new", "3 new of 12", "12". */
	static String count(int all, int fresh)
	{
		return all == 0 ? "" : fresh <= 0 ? UiFormat.exact(all) : fresh >= all ? UiFormat.exact(all) + " new" : UiFormat.exact(fresh) + " new of " + UiFormat.exact(all);
	}

	// ---- one of them -------------------------------------------------------------------------------------------

	static String question(UnresolvedRow r)
	{
		switch (r.getKind())
		{
			case REVERSE:
				return "Which buy goes with this sale?";
			case LONG_HELD:
				return r.getQty() == 1 ? "Still flipping it?" : "Still flipping them?";
			case MISTAKE:
				return late(r) ? "Count the late trades in order?" : "One order, or two?";
			default:
				return where(r.getQty());
		}
	}

	/** How much our guess is worth, or empty without one. */
	static String sureness(UnresolvedRow r)
	{
		return !guessed(r) || r.isChecking() ? "" : r.getConfidence() == Confidence.SURE ? "sure guess"
			: r.getConfidence() == Confidence.LIKELY ? "likely guess" : "just a guess";
	}

	// ---- many at once ------------------------------------------------------------------------------------------

	/** What stands right of the kind: how old they are, else what they are worth. */
	static String of(UnresolvedGroup g)
	{
		if (g.getAge() != null)
		{
			return g.getAge();
		}
		// a pairing's or a mistake's amount is not what was sold
		return g.getKind() == UnresolvedKind.REVERSE || g.getKind() == UnresolvedKind.MISTAKE ? "" : worth(g.getKind(), g.getAtCost());
	}

	static String worth(UnresolvedKind kind, long gp)
	{
		return (kind == UnresolvedKind.LONG_HELD ? "cost " : "sold for ") + UiFormat.gp(gp);
	}

	/** What an answer to all does to profit; without a change what becomes of them. {@code estimate}: its sum can be shown. */
	static String effect(UnresolvedKind kind, UnresolvedGroup.Answer a, boolean estimate)
	{
		if (a.getProfit() != 0 && estimate)
		{
			return (a.isEstimate() ? "about " : "") + UiFormat.signedGp(a.getProfit());
		}
		boolean sale = kind == UnresolvedKind.MISSING_BUY || kind == UnresolvedKind.MADE_FROM_PARTS || kind == UnresolvedKind.OTHER_ACCOUNT;
		return sale && LEAVE.equals(a.getId()) ? "not counted" : "same profit";
	}

	// ---- given answers -----------------------------------------------------------------------------------------

	/** @param open whether the parts of an answer given to many are shown; null for one answer */
	static ReviewRow.Model answer(ResolvedRow r, Boolean open, boolean part, long now, ZoneId zone)
	{
		boolean many = open != null;
		String when = now - r.getAtMs() < DAY ? ago(r.getAtMs(), now) : UiFormat.shortDay(r.getAtMs(), zone);
		String what = many ? r.getParts().stream().map(ResolvedRow::getItemName).distinct().limit(4).collect(Collectors.joining(", "))
			: r.getWhat() == null ? "" : r.getWhat();
		String who = r.getAccountName() == null ? "" : r.getAccountName() + ", ";
		List<String> asks = new ArrayList<>();
		asks.add(what);
		if (!r.isInEffect())
		{
			asks.add("Not counted now: its trades are used elsewhere or missing");
		}
		return ReviewRow.Model.builder()
			.itemId(many ? 0 : r.getItemId())
			.name(r.getItemName())
			// the parts were all given at the same time: their heading says when
			.value(part ? "" : who + when)
			.asks(asks)
			.button("Undo")
			.open(open)
			.part(part)
			.full(r.getItemName() + (what.isEmpty() ? "" : ", " + what) + ", " + who + when)
			.build();
	}
}
