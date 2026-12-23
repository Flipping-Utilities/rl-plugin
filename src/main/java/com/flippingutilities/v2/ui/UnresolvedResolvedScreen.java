package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ResolvedRow;
import java.awt.BorderLayout;
import java.util.Collections;
import java.util.List;
import javax.swing.border.EmptyBorder;

/**
 * "Your answers": the answers given this month, newest first, each with an undo. Rows are keyed and updated in
 * place; an unchanged list binds nothing.
 */
public class UnresolvedResolvedScreen extends Screen
{
	private final BackHeader header;
	private final Stack rows = new Stack(Theme.GAP);
	private final KeyedList<String, ResolvedRow, RowView> list;
	private final WrapText empty = WrapText.small("No answers in the last 30 days.", Theme.DIM);
	private List<ResolvedRow> shown = Collections.emptyList();
	private boolean bound;

	public UnresolvedResolvedScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Your answers", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(rows);
		body.add(empty);
		body.add(WrapText.small("Kept here for 30 days. Undo puts the sale back to review and takes its profit out again.", Theme.DIM));
		list = new KeyedList<>(rows, ResolvedRow::getKey, r -> new RowView(), RowView::bind);
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedResolved", () -> ctl.sources().getUnresolved().resolved(ctl.scope()), this::bind);
	}

	void bind(List<ResolvedRow> rowsNow)
	{
		if (bound && rowsNow.equals(shown))
		{
			return;
		}
		bound = true;
		shown = rowsNow;
		header.setRight(rowsNow.isEmpty() ? null : UiFormat.exact(rowsNow.size()));
		list.update(rowsNow);
		empty.setVisible(rowsNow.isEmpty());
		body.revalidate();
		body.repaint();
	}

	/** One answer: item, what was chosen and when, and its Undo. */
	private final class RowView extends Stack
	{
		private final Txt item = Txt.small("", Theme.TEXT);
		private final Txt what = Txt.small("", Theme.DIM);
		private final FlatButton undo = FlatButton.ghost("Undo", this::undo);
		private ResolvedRow row;

		RowView()
		{
			super(2, Theme.CARD);
			setBorder(new EmptyBorder(4, 6, 4, 6));
			Stack text = new Stack(0);
			text.add(item);
			text.add(what);
			add(Ui.row(null, text, undo, 6));
		}

		void bind(ResolvedRow r)
		{
			row = r;
			item.text(r.getItemName());
			String when = UiFormat.shortDay(r.getAtMs(), ctl.sources().zone());
			what.text((r.getWhat() == null ? "" : r.getWhat() + UiFormat.DOT) + when + (r.getAccountName() == null ? "" : UiFormat.DOT + r.getAccountName()));
		}

		private void undo()
		{
			ResolvedRow r = row;
			if (r != null)
			{
				ctl.act(() -> ctl.sources().getActions().undoResolved(ctl.scope(), r.getKey()));
			}
		}
	}

	List<ResolvedRow> shown()
	{
		return shown;
	}
}
