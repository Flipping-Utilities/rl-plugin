package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.Component;
import java.awt.Dimension;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.BorderFactory;
import javax.swing.JCheckBox;
import javax.swing.JPanel;
import javax.swing.JTextField;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/**
 * Under an opened holding: from which price selling pays, the buys behind it, and what can be done with it. Move and Gone ask
 * how many and where in place, and act at once: the toast takes it back. One of these serves the whole list.
 */
final class HoldingDetail extends Stack
{
	/** Buys listed; the rest is a number. */
	private static final int BUYS = 3;

	/** What the page does with an answer. */
	interface Edits
	{
		void open(HoldingRow r);

		void move(HoldingRow r, MoveTarget to, long qty, boolean future);

		void gone(HoldingRow r, long qty, WriteoffMode mode);
	}

	private enum Asks
	{
		NOTHING,
		MOVE,
		GONE
	}

	private final SidebarController ctl;
	private final Edits edits;
	private final Txt cost = Txt.small("", Theme.TEXT).right();
	private final Txt sells = Txt.small("", Theme.DETAIL);
	private final Txt breakEven = Txt.small("", Theme.TEXT).right();
	private final Txt price = Txt.small("", Theme.TEXT).right();
	private final Stack buys = new Stack(0);
	private final FlatButton open = FlatButton.normal("Open item", () -> edits().open(row()));
	private final FlatButton move = FlatButton.normal("Move…", () -> ask(Asks.MOVE));
	private final FlatButton gone = FlatButton.normal("Gone…", () -> ask(Asks.GONE));
	private final JPanel buttons = Ui.buttons(open, move, gone);
	private final Txt what = Txt.small("", Theme.TEXT);
	private final JTextField qty = new JTextField();
	private final Txt of = Txt.small("", Theme.TEXT);
	private final JPanel howMany = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.LEFT, 0, 0));
	private final FlatButton[] places = new FlatButton[3];
	private final JCheckBox future = new JCheckBox("New buys too");
	private final FlatButton loss = FlatButton.normal("", () -> finish(WriteoffMode.LOSS));
	private final FlatButton close = FlatButton.normal("No profit change", () -> finish(WriteoffMode.CLOSE));
	private final JPanel answers = Ui.buttons();
	private final FlatButton cancel = FlatButton.link("Cancel", this::cancel);
	private final JPanel last = Ui.row(future, null, cancel, 4);
	private Asks asks = Asks.NOTHING;
	private HoldingRow row;

	HoldingDetail(SidebarController ctl, Edits edits)
	{
		super(4, Theme.CARD_EXPANDED);
		this.ctl = ctl;
		this.edits = edits;
		setBorder(new CompoundBorder(new MatteBorder(0, 2, 0, 0, Theme.SELECT), new EmptyBorder(3, 6, 6, 6)));
		add(new Stack(0).with(Ui.kv(Txt.small("Cost", Theme.DETAIL), cost), Ui.kv(sells, breakEven),
			Ui.kv(Txt.small("Wiki price", Theme.DETAIL), price), buys));
		add(buttons);
		gone.setToolTipText("Used up, lost, or sold where the plugin didn't see it");

		qty.setFont(Theme.small());
		qty.setForeground(Theme.TEXT);
		qty.setCaretColor(Theme.TEXT);
		qty.setBackground(Theme.DEEP);
		qty.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Theme.CHIP_EDGE), new EmptyBorder(0, 4, 0, 4)));
		qty.setPreferredSize(new Dimension(58, 22));
		qty.getAccessibleContext().setAccessibleName("How many");
		qty.getDocument().addDocumentListener(new DocumentListener()
		{
			@Override
			public void insertUpdate(DocumentEvent e)
			{
				check();
			}

			@Override
			public void removeUpdate(DocumentEvent e)
			{
				check();
			}

			@Override
			public void changedUpdate(DocumentEvent e)
			{
				check();
			}
		});
		howMany.setOpaque(false);
		what.setPreferredSize(null);
		howMany.add(what);
		howMany.add(qty);
		howMany.add(of);
		add(howMany);
		List<MoveTarget> to = Arrays.asList(MoveTarget.FLIP, MoveTarget.INVEST, MoveTarget.KEPT);
		for (int i = 0; i < places.length; i++)
		{
			MoveTarget t = to.get(i);
			places[i] = FlatButton.normal(t.label, () -> edits().move(row(), t, count(), future.isSelected()));
			places[i].setToolTipText(t.hint);
		}
		add(answers);
		Ui.check(future);
		future.setForeground(Theme.TEXT);
		cancel.setFont(Theme.small());
		cancel.setPreferredSize(new Dimension(cancel.getPreferredSize().width, 20));
		add(last);
		show(Asks.NOTHING);
	}

	private Edits edits()
	{
		return edits;
	}

	private HoldingRow row()
	{
		return row;
	}

	/** Shows a holding; the same one again keeps what is being typed. */
	void bind(HoldingRow r)
	{
		boolean other = row == null || !row.getKey().equals(r.getKey());
		row = r;
		cost.text(r.getCostTotal() == null ? "unknown" : UiFormat.price(r.getCostTotal()) + (r.getQty() == 1 ? "" : ", " + UiFormat.price(r.avgCost()) + " each"));
		// what doesn't depend on the cost, when that is unknown
		sells.text(r.getCostTotal() == null ? "Sells for, after tax" : "Breaks even at");
		breakEven.text(r.getCostTotal() == null ? UiFormat.price(r.getWorthNow()) : HoldingText.breakEven(r));
		price.segs(HoldingText.price(r, ctl.sources().now()));
		bindBuys(r.getBuys());
		SidebarActions a = ctl.sources().getActions();
		move.setVisible(a.supports(SidebarActions.Kind.MOVE));
		gone.setVisible(a.supports(SidebarActions.Kind.MARK_GONE));
		of.text(" of " + UiFormat.exact(r.getQty()) + (asks == Asks.MOVE ? " to" : " gone"));
		if (other)
		{
			show(Asks.NOTHING);
		}
		check();
	}

	/** One buy says no more than the row does. */
	private void bindBuys(List<HoldingBuy> list)
	{
		buys.removeAll();
		int n = list.size() <= 1 ? 0 : Math.min(BUYS, list.size());
		for (HoldingBuy b : list.subList(0, n))
		{
			buys.add(line("Bought " + UiFormat.shortDay(b.getAtMs(), ctl.sources().zone()),
				UiFormat.qty(b.getQty()) + (b.getUnitCost() == null ? ", cost unknown" : " at " + UiFormat.price(b.getUnitCost()))));
		}
		if (list.size() > BUYS && n > 0)
		{
			buys.add(line(UiFormat.plural(list.size() - n, "older buy", "older buys"),
				UiFormat.qty(list.subList(n, list.size()).stream().mapToLong(HoldingBuy::getQty).sum())));
		}
	}

	private static JPanel line(String label, String value)
	{
		return Ui.kv(Txt.small(label, Theme.DETAIL), Txt.small(value, Theme.DETAIL).right());
	}

	// ---- how many, and where ------------------------------------------------------------------------------------------

	private void ask(Asks a)
	{
		qty.setText(String.valueOf(row.getQty()));
		future.setSelected(false);
		show(a);
		check();
		if (row.getQty() > 1)
		{
			qty.requestFocusInWindow();
			qty.selectAll();
		}
		else
		{
			firstAnswer().requestFocusInWindow();
		}
	}

	private Component firstAnswer()
	{
		return answers.getComponent(0);
	}

	private void show(Asks a)
	{
		asks = a;
		buttons.setVisible(a == Asks.NOTHING);
		howMany.setVisible(a != Asks.NOTHING);
		answers.setVisible(a != Asks.NOTHING);
		last.setVisible(a != Asks.NOTHING);
		future.setVisible(a == Asks.MOVE);
		answers.removeAll();
		if (a == Asks.MOVE)
		{
			List<MoveTarget> to = Arrays.asList(MoveTarget.FLIP, MoveTarget.INVEST, MoveTarget.KEPT);
			for (int i = 0; i < places.length; i++)
			{
				if (to.get(i) != row.getType())
				{
					answers.add(places[i]);
				}
			}
		}
		else if (a == Asks.GONE)
		{
			if (row.getCostTotal() != null)
			{
				answers.add(loss);
			}
			answers.add(close);
		}
		boolean several = row != null && row.getQty() > 1;
		what.text(a == Asks.NOTHING || several ? "" : a == Asks.MOVE ? "Move to" : "It is gone");
		qty.setVisible(several);
		of.setVisible(several);
		of.text(row == null ? "" : " of " + UiFormat.exact(row.getQty()) + (a == Asks.MOVE ? " to" : " gone"));
		revalidate();
		repaint();
	}

	/** How many are typed, or 0 when that can't be. */
	private long count()
	{
		if (row.getQty() == 1)
		{
			return 1;
		}
		Long n = UiFormat.parseGp(qty.getText());
		return n == null || n < 1 || n > row.getQty() ? 0 : n;
	}

	private void check()
	{
		if (row == null || asks == Asks.NOTHING)
		{
			return;
		}
		long n = count();
		String wrong = n > 0 ? null : "1 to " + UiFormat.exact(row.getQty());
		for (Component c : answers.getComponents())
		{
			((FlatButton) c).disabled(wrong);
		}
		Long lost = n > 0 ? row.costOfOldest(n) : null;
		loss.setText(lost == null ? "Count as a loss" : "Loss of " + UiFormat.gp(lost));
		repaint();
	}

	private void finish(WriteoffMode mode)
	{
		edits.gone(row, count(), mode);
	}

	/** @return whether a question was open */
	boolean cancel()
	{
		if (asks == Asks.NOTHING)
		{
			return false;
		}
		FlatButton from = asks == Asks.MOVE ? move : gone;
		show(Asks.NOTHING);
		from.requestFocusInWindow();
		return true;
	}

	// ---- test hooks ---------------------------------------------------------------------------------------------------

	void askMove()
	{
		ask(Asks.MOVE);
	}

	void askGone()
	{
		ask(Asks.GONE);
	}

	JTextField quantity()
	{
		return qty;
	}

	JCheckBox future()
	{
		return future;
	}

	List<Component> answers()
	{
		return asks == Asks.NOTHING ? Collections.emptyList() : Arrays.asList(answers.getComponents());
	}
}
