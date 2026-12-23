package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import java.util.List;

/** Questions under each other, for the list and for the page that answers many: a yes takes the guess, a press opens one. */
final class UnresolvedRows extends Stack
{
	private final SidebarController ctl;
	private final Nav nav;
	private final ClickGuard guard;
	private final KeyedList<String, UnresolvedRow, ReviewRow> list;

	UnresolvedRows(SidebarController ctl, Nav nav, ClickGuard guard)
	{
		super(1);
		this.ctl = ctl;
		this.nav = nav;
		this.guard = guard;
		list = new KeyedList<>(this, UnresolvedRow::getKey, r -> new ReviewRow(ctl.sources().getIcons()), this::bind);
	}

	void update(List<UnresolvedRow> rows)
	{
		list.update(rows);
	}

	private void bind(ReviewRow row, UnresolvedRow r)
	{
		row.set(UnresolvedWords.row(r, ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE), ctl.sources().now()));
		row.onPress(() -> nav.openUnresolvedDetail(r.getKey()));
		row.button().onClick(() -> guard.run(() -> ctl.act(() -> ctl.sources().getActions().acceptGuess(ctl.scope(), r.getKey()))));
	}

	List<ReviewRow> rows()
	{
		return list.components();
	}
}
