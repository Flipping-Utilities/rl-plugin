package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ListHeading;
import com.flippingutilities.v2.ui.components.Menus;
import com.flippingutilities.v2.ui.components.PeriodBar;
import com.flippingutilities.v2.ui.components.ProfitAnswer;
import com.flippingutilities.v2.ui.components.ProfitLine;
import com.flippingutilities.v2.ui.components.ProfitSkeleton;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.StillOutBar;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitBar;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.ProfitSort;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.stream.Collectors;
import javax.swing.JComponent;
import javax.swing.JPopupMenu;
import javax.swing.border.EmptyBorder;

/**
 * Profit tab: a period, what it made and when (one card), and the items and recipes that add up to it. What isn't profit
 * yet (stock in hand, sales to review) is pinned under the list. Nothing is ever deleted from here.
 */
public class ProfitTab extends Screen
{
	/** The periods in the strip; the others are in its menu ({@link PeriodMenu}). */
	private static final List<Period> STRIP = Arrays.asList(Period.TODAY, Period.THIS_WEEK, Period.LAST_30D, Period.ALL);
	/** Item rows shown at first and added per "Show more": "All time" for a heavy flipper is thousands of items. */
	static final int ROWS = 50;
	private static final String ALL = "Items and recipes", RECIPES = "Recipes only";

	private final Menus menus = new Menus();
	private final PeriodMenu periodMenu;
	private final PeriodBar periods;
	private final ProfitAnswer answer;
	private final ListHeading heading = new ListHeading();
	private final WrapText noRecipes = WrapText.small("", Theme.DETAIL);
	private final Stack list = new Stack(1);
	private final KeyedList<String, ProfitRow, ProfitLine> rows;
	private final FlatButton showMore = FlatButton.link("", this::showMore);
	private final StillOutBar stillOut;
	private final ProfitSkeleton skeleton = new ProfitSkeleton("Reading your trades…", 8);
	/** Before the first trade, and for an account without figures: what is missing and what brings it. */
	private final Stack fresh = new Stack(Theme.GAP + 2);
	private final Stack notReady = Ui.card(Theme.CARD, null, 6, 6);
	private final Txt notReadyTitle = Txt.regular("", Theme.TEXT);
	private final WrapText notReadyNote = WrapText.small("", Theme.DETAIL);

	private ProfitSnapshot snapshot = ProfitSnapshot.EMPTY;
	/** The rows in the order last bound (sorted off the EDT). */
	private List<ProfitRow> sorted = Collections.emptyList();
	private int shown = ROWS;
	/** The periods left by clicking bars, the last one on top. */
	private final Deque<Period> left = new ArrayDeque<>();

	public ProfitTab(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		periodMenu = new PeriodMenu(ctl, this, this::setPeriod);
		periods = new PeriodBar("More", k -> setPeriod(Period.of(Period.Kind.valueOf(k))), this::openPeriodMenu);
		STRIP.forEach(p -> periods.add(p.getKind().name(), ProfitText.chip(p)));
		showPeriod(ctl.state().period());
		answer = new ProfitAnswer(nav::openUnresolved, this::back, () -> periodMenu.hideBefore(null), this::openBar);
		stillOut = new StillOutBar(nav::openHoldings, nav::openUnresolved);

		for (ProfitSort s : ProfitSort.values())
		{
			heading.order().option(s.label, () -> setSort(s));
		}
		heading.what().option(ALL, () -> setByRecipe(false)).option(RECIPES, () -> setByRecipe(true));
		rows = new KeyedList<>(list, ProfitRow::getKey, r -> new ProfitLine(ctl.sources().getIcons()), this::bindRow);
		showMore.setFont(Theme.small());
		showMore.setPreferredSize(new Dimension(0, 24));

		fresh.add(new ProfitSkeleton("No profit yet", 0));
		fresh.add(WrapText.small("Buy an item on the Grand Exchange and sell it. What you made, after tax, shows here by day and by item.", Theme.DETAIL));
		fresh.add(FlatButton.link("See your offers", () -> nav.showTab(SidebarPanel.TRADE)).alignLeft());
		notReady.add(notReadyTitle);
		notReady.add(notReadyNote);

		body.setBorder(new EmptyBorder(4, Theme.PAD, 6, Theme.PAD));
		for (JComponent c : new JComponent[]{periods, skeleton, notReady, fresh, answer})
		{
			body.add(c);
		}
		body.add(new Stack(0).with(heading, noRecipes, list, showMore));
		add(stillOut, BorderLayout.SOUTH);
		// until the first read lands nothing here is known to be empty
		show(skeleton, periods);
	}

	/** Of the blocks that take each other's place, shows these. */
	private void show(Component... shown)
	{
		List<Component> on = Arrays.asList(shown);
		for (Component c : new Component[]{periods, skeleton, notReady, fresh, answer, heading.getParent()})
		{
			c.setVisible(on.contains(c));
		}
	}

	@Override
	public void refresh()
	{
		Period period = ctl.state().period();
		long now = ctl.sources().now();
		ProfitSort order = ctl.state().profitSort();
		boolean byRecipe = ctl.state().isByRecipe();
		ctl.load("profit", () -> Shown.of(ctl.sources().getLedger().profit(ctl.scope(), period, now), order, byRecipe), this::bind);
	}

	/** A snapshot with its rows sorted, built off the EDT. */
	@lombok.Value
	static class Shown
	{
		ProfitSnapshot snapshot;
		List<ProfitRow> sorted;
		ProfitSort order;
		boolean byRecipe;

		static Shown of(ProfitSnapshot s, ProfitSort order, boolean byRecipe)
		{
			// items and recipes together: only then the rows add up to the profit above them
			List<ProfitRow> all = new ArrayList<>(byRecipe ? Collections.emptyList() : s.getItems());
			all.addAll(s.getRecipes());
			return new Shown(s, all.stream().sorted(order.order).collect(Collectors.toList()), order, byRecipe);
		}
	}

	/** Test hook: bind a snapshot as a load would, sorted here. */
	void bind(ProfitSnapshot s)
	{
		bind(Shown.of(s, ctl.state().profitSort(), ctl.state().isByRecipe()));
	}

	void bind(Shown shownView)
	{
		ProfitSnapshot s = shownView.getSnapshot();
		snapshot = s;
		showPeriod(ctl.state().period());
		stillOut.set(ProfitText.stillOut(s));
		if (!s.isReady())
		{
			AccountRef a = ctl.scopedAccount();
			notReadyTitle.text(a == null ? "No figures yet" : "No figures for " + a.getDisplayName() + " yet");
			notReadyNote.rich(a == null || a.getNote() == null ? "Your history is being set up." : a.getNote() + ".");
			show(notReady);
		}
		else if (!s.isHasHistory())
		{
			show(fresh);
		}
		else
		{
			answer.set(ProfitText.answer(s, left.peek(), ctl.sources().now(), ctl.sources().zone()));
			bindList(shownView);
			boolean rows = !s.getItems().isEmpty() || !s.getRecipes().isEmpty();
			show(periods, answer, rows ? heading.getParent() : answer);
		}
		body.revalidate();
	}

	private void bindList(Shown s)
	{
		sorted = s.getSorted();
		boolean recipes = !s.getSnapshot().getRecipes().isEmpty();
		heading.what().show(s.isByRecipe() ? RECIPES : ALL, s.isByRecipe() ? "Recipes" : "Items", UiFormat.exact(sorted.size()), recipes || s.isByRecipe());
		heading.order().show(s.getOrder().label, s.getOrder().label, "", true);
		noRecipes.setVisible(sorted.isEmpty());
		noRecipes.rich("Things you make from parts and sell (sets, blowpipes, decanted potions) are listed here.");
		bindRows();
	}

	/** The first {@link #shown} rows, then "Show 50 more" while there are more. */
	private void bindRows()
	{
		int n = Math.min(shown, sorted.size());
		rows.update(sorted.subList(0, n));
		int left = sorted.size() - n;
		showMore.setVisible(left > 0);
		if (left > 0)
		{
			showMore.setText("Show " + UiFormat.exact(Math.min(ROWS, left)) + " more (" + UiFormat.exact(left) + " left)");
		}
	}

	private void bindRow(ProfitLine line, ProfitRow r)
	{
		line.set(ProfitText.line(r));
		line.onPress(() -> nav.openItem(r.getItemId(), r.getName()));
	}

	private void showMore()
	{
		shown += ROWS;
		bindRows();
		body.revalidate();
		body.repaint();
	}

	private void setSort(ProfitSort s)
	{
		ctl.state().setProfitSort(s.name());
		resort();
	}

	private void setByRecipe(boolean byRecipe)
	{
		ctl.state().setByRecipe(byRecipe);
		resort();
	}

	/**
	 * Order or contents changed: read again, sorted on the read thread. Re-sorting the snapshot on hand instead could
	 * take the place of a newer read already queued for this key and put older numbers back on screen.
	 */
	private void resort()
	{
		ctl.save();
		shown = ROWS;
		refresh();
	}

	// ---- period -----------------------------------------------------------------------------------------------------

	private void showPeriod(Period p)
	{
		periods.show(p.getKind().name(), STRIP.contains(p) ? null : ProfitText.chip(p));
	}

	/** A period the player chose: there is nothing to go back to. */
	void setPeriod(Period p)
	{
		left.clear();
		show(p);
	}

	private void show(Period p)
	{
		showPeriod(p);
		ctl.state().period(p);
		resort();
	}

	/** A bar: its day, month or year becomes the period, with a way back. */
	private void openBar(ProfitBar b)
	{
		LocalDate today = Instant.ofEpochMilli(ctl.sources().now()).atZone(ctl.sources().zone()).toLocalDate();
		LocalDate from = b.getStart().toLocalDate();
		LocalDate to = b.end().toLocalDate().minusDays(1);
		left.push(snapshot.getPeriod());
		show(from.equals(today) && to.equals(today) ? Period.TODAY : Period.custom(from, to));
	}

	private void back()
	{
		if (!left.isEmpty())
		{
			show(left.pop());
		}
	}

	private void openPeriodMenu()
	{
		menus.open(periodMenu(), periods, periods.moreBounds(), true);
	}

	JPopupMenu periodMenu()
	{
		return periodMenu.build(ctl.state().period(), snapshot.getHiddenBeforeMs() != null);
	}

	/** What the period menu opens under. */
	Component periodMenuAnchor()
	{
		return periods;
	}

	// ---- test hooks ---------------------------------------------------------------------------------------------------

	PeriodBar periods()
	{
		return periods;
	}

	ProfitAnswer answer()
	{
		return answer;
	}

	ListHeading heading()
	{
		return heading;
	}

	StillOutBar stillOut()
	{
		return stillOut;
	}

	KeyedList<String, ProfitRow, ProfitLine> rows()
	{
		return rows;
	}

	FlatButton showMoreButton()
	{
		return showMore;
	}
}
