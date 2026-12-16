package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.SwapPreview;
import java.awt.BorderLayout;
import javax.swing.border.EmptyBorder;

/**
 * "Change pairing…" on a sale (mockup 02-A): pair it with the earlier buy (flip) or a later one (reverse flip), with a
 * before/after preview. Nothing is saved until Apply; Apply shows an Undo toast.
 */
public class SwapScreen extends Screen
{
	private final BackHeader header = new BackHeader("Change pairing", () -> nav.back());
	private final WrapText intro = new WrapText(Theme.small(), Theme.TEXT);
	private final Stack options = new Stack(Theme.GAP);
	private final Txt flipSub = Txt.small("", Theme.DIM);
	private final MenuButton laterBuy = new MenuButton("");
	private final Txt displaced = Txt.small("", Theme.DIM);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText gone = WrapText.small("This sale can't change pairing any more.", Theme.DIM);
	private int itemId;
	private String historyKey;
	private SwapPreview swap;
	private boolean wantReverse;
	private int laterIndex;

	public SwapScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		Stack introBox = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 5, 6);
		introBox.add(intro);
		body.add(introBox);

		Stack flip = new Stack(0);
		flip.add(new Txt().segs(Seg.of("flip", Theme.kind(HistoryKind.FLIP), Theme.bold()), Seg.of("  with earlier buy", Theme.TEXT)));
		flip.add(flipSub);
		Stack reverse = new Stack(2);
		reverse.add(new Txt().segs(Seg.of("reverse", Theme.kind(HistoryKind.REVERSE), Theme.bold()), Seg.of("  with later buy", Theme.TEXT)));
		reverse.add(laterBuy);
		reverse.add(displaced);
		options.add(new RadioCard(flip, () -> !wantReverse, () -> choose(false)));
		options.add(new RadioCard(reverse, () -> wantReverse, () -> choose(true)));
		body.add(options);
		body.add(new SectionHeader("Before -> after"));
		body.add(preview);
		body.add(Ui.buttons(apply, FlatButton.normal("Cancel", () -> nav.back())));
		body.add(new WrapText(Theme.small(), Theme.DIM).segs(Seg.rich("No later buy yet? Choose reverse anyway: it waits for the rebuy and shows as awaiting rebuy.", Theme.DIM)));
		body.add(gone);
		gone.setVisible(false);
	}

	public void show(int itemId, String historyKey)
	{
		this.itemId = itemId;
		this.historyKey = historyKey;
		this.swap = null;
		scrollTop();
		refresh();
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
		ctl.load("swap", () -> ctl.sources().getActions().previewSwap(ctl.scope(), id, k), this::bind);
	}

	void bind(SwapPreview p)
	{
		boolean first = swap == null || !swap.getSaleKey().equals(p == null ? null : p.getSaleKey());
		swap = p;
		for (java.awt.Component c : body.getComponents())
		{
			c.setVisible(c == gone ? p == null : p != null);
		}
		if (p == null)
		{
			body.revalidate();
			return;
		}
		intro.segs(Seg.rich(p.getSaleText() + ". Pick what it pairs with.", Theme.TEXT));
		flipSub.text(p.getEarlierBuyText() + (p.isReverseNow() ? "" : " (now)"));
		laterBuy.clearOptions();
		if (p.getLaterBuys().isEmpty())
		{
			laterBuy.option("Wait for the rebuy", () -> { });
		}
		for (int i = 0; i < p.getLaterBuys().size(); i++)
		{
			int idx = i;
			laterBuy.option(p.getLaterBuys().get(i), () ->
			{
				laterIndex = idx;
				choose(true);
			});
		}
		if (first)
		{
			// Open on the other pairing: that's what the user came to do.
			wantReverse = !p.isReverseNow();
			laterIndex = 0;
		}
		laterBuy.setText(p.getLaterBuys().isEmpty() ? "Wait for the rebuy" : p.getLaterBuys().get(Math.min(laterIndex, p.getLaterBuys().size() - 1)));
		displaced.text(p.getDisplacedTo() == null ? "" : "Earlier buy goes to " + p.getDisplacedTo().label);
		choose(wantReverse);
	}

	private void choose(boolean reverse)
	{
		wantReverse = reverse;
		options.repaint();
		for (java.awt.Component c : options.getComponents())
		{
			c.repaint();
		}
		if (swap == null)
		{
			return;
		}
		boolean change = reverse != swap.isReverseNow();
		apply.setEnabled(change);
		apply.setText(change ? "Apply" : "No change");
		apply.setToolTipText(change ? (reverse ? "Make it a reverse flip" : "Make it a regular flip") : "This is already the pairing");
		if (change)
		{
			HoldingsScreen.showPreview(preview, swap.getPreview());
		}
		else
		{
			preview.removeAll();
			preview.add(Txt.small("This is the current pairing.", Theme.DIM));
			preview.revalidate();
		}
	}

	private void apply()
	{
		if (swap == null || wantReverse == swap.isReverseNow())
		{
			return;
		}
		int id = itemId;
		String k = historyKey;
		int later = wantReverse && !swap.getLaterBuys().isEmpty() ? laterIndex : -1;
		ctl.act(() -> ctl.sources().getActions().applySwap(ctl.scope(), id, k, later));
		nav.back();
	}

	String applyText()
	{
		return apply.getText();
	}

	boolean wantsReverse()
	{
		return wantReverse;
	}
}
