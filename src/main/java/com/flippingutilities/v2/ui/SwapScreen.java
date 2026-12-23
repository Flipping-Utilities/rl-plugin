package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.SwapPreview;
import java.awt.BorderLayout;
import java.awt.Component;
import javax.swing.border.EmptyBorder;

/**
 * "Change pairing…" on a sale: counts it against a later buy instead of the earlier one (sold first, bought back after), or
 * the other way around. There is only the other way to go, so the page shows what that gives and one button. Nothing is
 * saved until it is pressed; an Undo toast follows.
 */
public class SwapScreen extends Screen
{
	private final Txt item = Txt.small("", Theme.TEXT);
	private final Txt sale = Txt.small("", Theme.DETAIL);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final WrapText effects = WrapText.small("", Theme.DETAIL);
	private final FlatButton apply = FlatButton.primary("", this::apply);
	private final WrapText gone = WrapText.small("This sale's pairing can't change any more.", Theme.DIM);
	private int itemId;
	private String itemName;
	private String historyKey;
	private SwapPreview swap;

	public SwapScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("Change pairing", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(new Stack(1).with(item, sale));
		body.add(preview);
		body.add(effects);
		body.add(apply);
		body.add(gone);
		waiting();
	}

	public void show(int itemId, String itemName, String historyKey)
	{
		this.itemId = itemId;
		this.itemName = itemName;
		this.historyKey = historyKey;
		waiting();
		scrollTop();
		refresh();
	}

	private void waiting()
	{
		swap = null;
		for (Component c : body.getComponents())
		{
			c.setVisible(false);
		}
	}

	@Override
	public void refresh()
	{
		if (historyKey == null)
		{
			return;
		}
		int id = itemId;
		String k = historyKey;
		ctl.load("swap", () -> ctl.sources().getActions().previewSwap(ctl.scope(), id, k), p ->
		{
			if (k.equals(historyKey))
			{
				bind(p);
			}
		});
	}

	void bind(SwapPreview p)
	{
		swap = p;
		for (Component c : body.getComponents())
		{
			c.setVisible(c == gone ? p == null : p != null);
		}
		if (p != null)
		{
			item.text(itemName, Theme.TEXT);
			sale.text(p.getSaleText(), Theme.DETAIL);
			preview.removeAll();
			side("Now", p.getNow());
			preview.add(Ui.spacer(6));
			side("After the change", p.getThen());
			effects.rich(String.join(" ", p.getEffects()));
			effects.setVisible(!p.getEffects().isEmpty());
			apply.setText(p.isReverseNow() ? "Pair with earlier buys" : "Pair with later buys");
		}
		body.revalidate();
		body.repaint();
	}

	private void side(String when, SwapPreview.Side x)
	{
		preview.add(Ui.kv(Txt.small(when, Theme.LABEL), new Txt(Theme.regular(), Theme.DETAIL).right().segs(x.getProfit() == null
			? Seg.of("no profit yet", Theme.DETAIL, Theme.small()) : Seg.of(UiFormat.signedGp(x.getProfit()), Theme.profit(x.getProfit())))));
		preview.add(WrapText.small(x.getPairedWith(), Theme.TEXT));
	}

	/** The page as read (tests). */
	String text()
	{
		return swap == null ? gone.plainText() : sale.plainText() + " | " + swap.getNow() + " | " + swap.getThen() + " | " + effects.plainText();
	}

	void apply()
	{
		if (swap == null)
		{
			return;
		}
		int id = itemId;
		String k = historyKey;
		ctl.act(() -> ctl.sources().getActions().applySwap(ctl.scope(), id, k));
		nav.back();
	}

	String applyText()
	{
		return apply.getText();
	}

	/** Something can be changed (tests). */
	boolean canApply()
	{
		return swap != null;
	}
}
