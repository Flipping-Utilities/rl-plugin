package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JComponent;
import javax.swing.border.EmptyBorder;
import lombok.Value;

/**
 * The answers of the last 30 days, newest first, each with an undo. Answers given together are one row: it undoes them
 * all, and unfolds to undo one of them.
 */
public class UnresolvedResolvedScreen extends Screen
{
	/** Parts shown of an unfolded answer, and how many more each time. */
	static final int PARTS = 50;

	private final BackHeader header;
	private final WrapText intro = WrapText.small("Undo asks again. Kept for 30 days.", Theme.DETAIL);
	private final Stack rows = new Stack(1);
	private final KeyedList<String, Line, JComponent> list;
	private final WrapText empty = WrapText.small("No answers in the last 30 days.", Theme.DETAIL);
	private final ClickGuard guard = new ClickGuard();
	/** The unfolded ones, and how many of their parts show. */
	private final Map<String, Integer> open = new HashMap<>();
	private List<ResolvedRow> shown = Collections.emptyList();

	/** An answer, one of the parts of one given to many, or the way to more parts. */
	@Value
	private static class Line
	{
		String key;
		/** The answer it is about; for {@link #more} the one it is a part of. */
		ResolvedRow row;
		boolean part;
		/** Parts still to show; 0 = this line is an answer. */
		int more;
	}

	public UnresolvedResolvedScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Your answers", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		list = new KeyedList<>(rows, Line::getKey, l -> l.getMore() > 0 ? moreLink() : new ReviewRow(ctl.sources().getIcons()), this::bindLine);
		body.with(intro, rows, empty);
		intro.setVisible(false);
		empty.setVisible(false);
	}

	private static FlatButton moreLink()
	{
		FlatButton b = FlatButton.link("", null);
		b.setFont(Theme.small());
		b.setPreferredSize(new Dimension(0, 24));
		return b;
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedResolved", () -> ctl.sources().getUnresolved().resolved(ctl.scope()), this::bind);
	}

	void bind(List<ResolvedRow> answers)
	{
		shown = answers;
		header.setRight(answers.isEmpty() ? null : UiFormat.exact(answers.size()));
		List<Line> lines = new ArrayList<>();
		for (ResolvedRow r : answers)
		{
			lines.add(new Line(r.getKey(), r, false, 0));
			int parts = Math.min(open.getOrDefault(r.getKey(), 0), r.getParts().size());
			r.getParts().subList(0, parts).forEach(p -> lines.add(new Line(r.getKey() + "/" + p.getKey(), p, true, 0)));
			if (parts > 0 && parts < r.getParts().size())
			{
				lines.add(new Line(r.getKey() + "/more", r, true, r.getParts().size() - parts));
			}
		}
		list.update(lines);
		intro.setVisible(!answers.isEmpty());
		empty.setVisible(answers.isEmpty());
		body.revalidate();
		body.repaint();
	}

	private void bindLine(JComponent c, Line l)
	{
		ResolvedRow r = l.getRow();
		if (l.getMore() > 0)
		{
			FlatButton more = (FlatButton) c;
			more.setText("Show " + Math.min(PARTS, l.getMore()) + " more");
			more.onClick(() -> show(r, open.getOrDefault(r.getKey(), 0) + PARTS));
			return;
		}
		boolean many = !r.getParts().isEmpty();
		boolean unfolded = open.containsKey(r.getKey());
		ReviewRow row = (ReviewRow) c;
		row.set(UnresolvedWords.answer(r, many ? unfolded : null, l.isPart(), ctl.sources().now(), ctl.sources().zone()));
		row.onPress(many ? () -> show(r, unfolded ? 0 : PARTS) : null);
		row.button().onClick(() -> guard.run(() -> ctl.act(() -> ctl.sources().getActions().undoResolved(ctl.scope(), r.getKey()))));
	}

	/** Shows this many parts of an answer given to many; 0 folds it. */
	private void show(ResolvedRow r, int parts)
	{
		if (parts == 0)
		{
			open.remove(r.getKey());
		}
		else
		{
			open.put(r.getKey(), parts);
		}
		bind(shown);
	}

	List<ResolvedRow> shown()
	{
		return shown;
	}

	/** The rows on screen, parts and links included (tests). */
	List<JComponent> lines()
	{
		return list.components();
	}
}
