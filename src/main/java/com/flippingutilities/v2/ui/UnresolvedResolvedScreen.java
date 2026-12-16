package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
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

/** "Resolved this month": the answers given this month, newest first, each with an undo. */
public class UnresolvedResolvedScreen extends Screen
{
	private final BackHeader header;
	private final Stack rows = new Stack(Theme.GAP);
	private final WrapText empty = WrapText.small("Nothing resolved yet this month.", Theme.DIM);
	private List<ResolvedRow> shown = Collections.emptyList();

	public UnresolvedResolvedScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Resolved this month", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(rows);
		body.add(empty);
		body.add(WrapText.small("Undo puts the sale back in Unresolved and takes its profit out again.", Theme.DIM));
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedResolved", () -> ctl.sources().getUnresolved().resolved(ctl.scope()), this::bind);
	}

	void bind(List<ResolvedRow> list)
	{
		shown = list;
		header.setRight(list.isEmpty() ? null : UiFormat.exact(list.size()));
		rows.removeAll();
		for (ResolvedRow r : list)
		{
			Stack text = new Stack(0);
			text.add(Txt.small(r.getItemName(), Theme.TEXT));
			String when = UiFormat.shortDay(r.getAtMs(), ctl.sources().zone());
			text.add(Txt.small(r.getWhat() + UiFormat.DOT + when + (r.getAccountName() == null ? "" : UiFormat.DOT + r.getAccountName()), Theme.DIM));
			FlatButton undo = FlatButton.ghost("Undo", () -> ctl.act(() -> ctl.sources().getActions().undoResolved(ctl.scope(), r.getKey())));
			Stack card = Ui.card(Theme.CARD, null, 4, 6);
			card.add(Ui.row(null, text, undo, 6));
			rows.add(card);
		}
		empty.setVisible(list.isEmpty());
		body.revalidate();
		body.repaint();
	}

	List<ResolvedRow> shown()
	{
		return shown;
	}
}
