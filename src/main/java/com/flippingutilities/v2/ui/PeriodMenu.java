package com.flippingutilities.v2.ui;

import com.flippingutilities.ui.uiutilities.DateRangePicker;
import com.flippingutilities.v2.ui.components.Menus;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.Component;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import javax.swing.JMenu;
import javax.swing.JOptionPane;
import javax.swing.JPopupMenu;

/**
 * The Profit tab's one menu: the periods that don't stand in the strip, and what changes where counting starts (a new
 * session, hiding older history). Nothing here deletes anything.
 */
final class PeriodMenu
{
	private final SidebarController ctl;
	private final Component owner;
	private final Consumer<Period> onPick;

	/** @param owner what dialogs open over */
	PeriodMenu(SidebarController ctl, Component owner, Consumer<Period> onPick)
	{
		this.ctl = ctl;
		this.owner = owner;
		this.onPick = onPick;
	}

	JPopupMenu build(Period current, boolean historyHidden)
	{
		JPopupMenu menu = new JPopupMenu();
		Map<String, Period> periods = periods();
		periods.forEach((label, p) -> menu.add(Menus.item(label, p.equals(current), () -> onPick.accept(p))));
		boolean listed = periods.containsValue(current);
		menu.add(Menus.item("Hours or days…", !listed && current.getKind() == Period.Kind.LAST_HOURS, this::typeHours));
		menu.add(Menus.item("Dates…", !listed && current.getKind() == Period.Kind.CUSTOM, this::pickDates));

		SidebarActions actions = ctl.sources().getActions();
		boolean reset = actions.supports(SidebarActions.Kind.RESET_SESSION);
		boolean hide = actions.supports(SidebarActions.Kind.HIDE_HISTORY);
		if (reset || hide)
		{
			menu.addSeparator();
		}
		if (reset)
		{
			menu.add(Menus.item("Reset session", false, () -> ctl.act(() -> actions.resetSession(ctl.scope()))));
		}
		if (hide)
		{
			menu.add(hideMenu());
			if (historyHidden)
			{
				menu.add(Menus.item("Show all history", false, () -> hideBefore(null)));
			}
		}
		return menu;
	}

	private Map<String, Period> periods()
	{
		LocalDate today = today();
		LocalDate monday = monday(today);
		Map<String, Period> m = new LinkedHashMap<>();
		m.put("Session", Period.SESSION);
		m.put("Last hour", Period.lastHours(1));
		m.put("Last 4 hours", Period.lastHours(4));
		m.put("Last 12 hours", Period.lastHours(12));
		m.put("Yesterday", Period.custom(today.minusDays(1), today.minusDays(1)));
		m.put("Last 7 days", Period.of(Period.Kind.LAST_7D));
		m.put("Last week", Period.custom(monday.minusDays(7), monday.minusDays(1)));
		m.put("This month", Period.of(Period.Kind.THIS_MONTH));
		m.put("This year", Period.of(Period.Kind.THIS_YEAR));
		return m;
	}

	private LocalDate today()
	{
		return LocalDate.now(ctl.sources().getClock());
	}

	private static LocalDate monday(LocalDate day)
	{
		return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
	}

	private JMenu hideMenu()
	{
		LocalDate today = today();
		JMenu m = new JMenu("Hide history before");
		m.setIcon(Menus.item("", false, () -> { }).getIcon());
		m.setFont(Theme.small());
		m.add(Menus.item("Today", false, () -> hideBefore(today)));
		m.add(Menus.item("This week", false, () -> hideBefore(monday(today))));
		m.add(Menus.item("This month", false, () -> hideBefore(today.withDayOfMonth(1))));
		m.add(Menus.item("A day…", false, this::pickHideDay));
		return m;
	}

	void hideBefore(LocalDate day)
	{
		ctl.act(() -> ctl.sources().getActions().hideHistoryBefore(ctl.scope(), day));
	}

	/** Asks again, with what was typed, until it is understood or given up. */
	private void typeHours()
	{
		String ask = "Last how many hours, days or weeks?\nFor example 36h, 3d or 2w";
		Object typed = "";
		while (true)
		{
			typed = JOptionPane.showInputDialog(owner, ask, "Period", JOptionPane.PLAIN_MESSAGE, null, null, typed);
			if (typed == null)
			{
				return;
			}
			Period p = Period.parse(typed.toString());
			if (p != null)
			{
				onPick.accept(p);
				return;
			}
			ask = "\"" + typed + "\" isn't a number of hours, days or weeks.\nType it like 36h, 3d or 2w";
		}
	}

	private void pickDates()
	{
		LocalDate today = today();
		DateRangePicker picker = new DateRangePicker(today.minusDays(6), today);
		if (ask(picker, "Dates") && picker.hasCompleteSelection())
		{
			onPick.accept(Period.custom(picker.getStartDate(), picker.getEndDate()));
		}
	}

	private void pickHideDay()
	{
		LocalDate first = today().withDayOfMonth(1);
		DateRangePicker picker = new DateRangePicker(first, first);
		if (ask(picker, "Hide history before (first day picked)") && picker.getStartDate() != null)
		{
			hideBefore(picker.getStartDate());
		}
	}

	private boolean ask(DateRangePicker picker, String title)
	{
		return JOptionPane.showConfirmDialog(owner, picker, title, JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE) == JOptionPane.OK_OPTION;
	}
}
