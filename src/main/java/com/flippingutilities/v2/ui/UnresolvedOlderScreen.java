package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.GroupLine;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.PressRow;
import com.flippingutilities.v2.ui.components.ReviewHeading;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.awt.BorderLayout;
import java.util.ArrayList;
import java.util.List;
import javax.swing.border.EmptyBorder;
import lombok.Value;

/**
 * Sales and stock from before 2.0, by kind and age: each group opens the page that answers all of it at once. 1.x counted
 * them its own way, so nothing here has to be answered.
 * <p>
 * Headings and groups are keyed and updated in place, and an unchanged snapshot binds nothing.
 */
public class UnresolvedOlderScreen extends Screen
{
	private final BackHeader header;
	private final WrapText intro = WrapText.small("Optional: your old version already counted these its own way.", Theme.DETAIL);
	private final WrapText progress = WrapText.small("", Theme.INFO);
	private final Stack groups = new Stack(1);
	private final KeyedList<String, Line, PressRow> lines;
	private final WrapText empty = WrapText.small("Nothing left from before 2.0.", Theme.DETAIL);
	private OlderSnapshot snapshot = OlderSnapshot.EMPTY;
	private boolean bound;

	public UnresolvedOlderScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader(UnresolvedKind.OLDER.label, nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.with(intro, progress, groups, empty);
		progress.setVisible(false);
		// nothing is known before the first read
		empty.setVisible(false);
		lines = new KeyedList<>(groups, Line::getKey, l -> l.getGroup() == null ? new ReviewHeading(l.getKind().label) : new GroupLine(), this::bindLine);
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedOlder", () -> ctl.sources().getUnresolved().older(ctl.scope()), this::bind);
	}

	void bind(OlderSnapshot s)
	{
		if (bound && s.equals(snapshot))
		{
			return;
		}
		bound = true;
		snapshot = s;
		header.setRight(s.getCount() == 0 ? null : UiFormat.exact(s.getCount()));
		String status = s.getProgress() != null ? s.getProgress() : s.getChecking() > 0
			? "Checking " + UiFormat.plural(s.getChecking(), "guess", "guesses") + " against your trades" : null;
		progress.setVisible(status != null);
		progress.rich(status == null ? "" : status);
		List<Line> next = new ArrayList<>();
		UnresolvedKind kind = null;
		for (UnresolvedGroup g : s.getGroups())
		{
			if (g.getKind() != kind)
			{
				kind = g.getKind();
				next.add(new Line("k:" + kind.name(), kind, null));
			}
			next.add(new Line("g:" + g.getKey(), kind, g));
		}
		lines.update(next);
		intro.setVisible(!s.getGroups().isEmpty());
		empty.setVisible(s.getGroups().isEmpty());
		body.revalidate();
		body.repaint();
	}

	/** A kind's heading, or one of its groups; the key's prefix fixes which. */
	@Value
	static class Line
	{
		String key;
		UnresolvedKind kind;
		/** Null for the heading. */
		UnresolvedGroup group;
	}

	private void bindLine(PressRow row, Line l)
	{
		UnresolvedGroup g = l.getGroup();
		if (g == null)
		{
			return;
		}
		((GroupLine) row).set(GroupLine.Model.builder()
			.title(g.getAge() == null ? "All" : g.getAge())
			.count(UiFormat.exact(g.getCount()))
			.worth(UnresolvedWords.worth(g.getKind(), g.getAtCost()) + (g.getWorthNow() == null ? "" : ", worth " + UiFormat.gp(g.getWorthNow()) + " now"))
			.state(g.getChecking() > 0 ? "checking " + UiFormat.exact(g.getChecking()) : g.getSure() > 0 ? UiFormat.exact(g.getSure()) + " sure" : "")
			.names(g.getExamples() == null ? "" : g.getExamples())
			.build());
		row.onPress(() -> nav.openUnresolvedGroup(g.getKey()));
	}

	OlderSnapshot snapshot()
	{
		return snapshot;
	}
}
