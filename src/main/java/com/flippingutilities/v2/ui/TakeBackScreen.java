package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.awt.BorderLayout;
import java.util.Collections;
import java.util.List;
import javax.swing.border.EmptyBorder;

/**
 * "Delete this trade…" on a row of an item's history: which of its trades (or, for a recipe, that it was one at all), what that
 * changes, then Delete with an Undo toast. A deleted trade stays in the history, where it can be brought back.
 */
public class TakeBackScreen extends Screen
{
	private final BackHeader header = new BackHeader("Delete a trade", () -> nav.back());
	private final Stack options = new Stack(Theme.GAP);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final FlatButton apply = FlatButton.primary("Delete", this::apply);
	private final WrapText note = WrapText.small("For a trade that is wrong or counted twice. It stays in this item's history as \"deleted\","
		+ " and its menu there brings it back.", Theme.DIM);
	private final WrapText gone = WrapText.small("Nothing in this entry can be deleted any more.", Theme.DIM);
	private int itemId;
	private String historyKey;
	private List<TradeChoice> choices = Collections.emptyList();
	private String chosen;

	public TakeBackScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(options);
		body.add(new SectionHeader("Before -> after"));
		body.add(preview);
		body.add(Ui.buttons(apply, FlatButton.normal("Cancel", () -> nav.back())));
		body.add(note);
		body.add(gone);
		gone.setVisible(false);
	}

	public void show(int itemId, String historyKey)
	{
		this.itemId = itemId;
		this.historyKey = historyKey;
		this.choices = Collections.emptyList();
		this.chosen = null;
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
		ctl.load("takeBack", () -> ctl.sources().getActions().tradesOf(ctl.scope(), id, k), this::bind);
	}

	void bind(List<TradeChoice> c)
	{
		if (c.equals(choices) && !c.isEmpty())
		{
			loadPreview();
			return;
		}
		choices = c;
		options.removeAll();
		for (TradeChoice x : c)
		{
			Stack text = new Stack(0);
			text.add(new Txt().segs(Seg.of(x.getText(), Theme.TEXT, Theme.bold())));
			text.add(new WrapText(Theme.small(), Theme.DIM).segs(Seg.rich(x.getSub(), Theme.DIM)));
			options.add(new RadioCard(text, () -> x.getKey().equals(chosen), () -> choose(x.getKey())));
		}
		for (java.awt.Component x : body.getComponents())
		{
			x.setVisible(x == gone ? c.isEmpty() : !c.isEmpty());
		}
		// the user picks when there is more than one: deleting the wrong half of a flip is worse than one click more
		choose(c.size() == 1 ? c.get(0).getKey() : null);
		body.revalidate();
	}

	void choose(String key)
	{
		chosen = key;
		apply.setText(choices.stream().filter(c -> c.getKey().equals(key)).findFirst().map(TradeChoice::getAction).orElse("Delete"));
		options.repaint();
		showPreview(null);
		loadPreview();
	}

	private void loadPreview()
	{
		String k = chosen;
		int id = itemId;
		if (k != null)
		{
			ctl.load("takeBackPreview", () -> ctl.sources().getActions().previewTakeBack(id, k), p ->
			{
				if (k.equals(chosen))
				{
					showPreview(p);
				}
			});
		}
	}

	private void showPreview(ChangePreview p)
	{
		apply.setEnabled(p != null);
		if (p != null)
		{
			HoldingsScreen.showPreview(preview, p);
			return;
		}
		preview.removeAll();
		preview.add(Txt.small(chosen == null ? "Pick one above to see what changes." : "Working it out…", Theme.DIM));
		preview.revalidate();
		preview.repaint();
	}

	void apply()
	{
		String k = chosen;
		int id = itemId;
		if (k != null)
		{
			ctl.act(() -> ctl.sources().getActions().takeBack(id, k));
			nav.back();
		}
	}

	boolean canApply()
	{
		return apply.isEnabled();
	}
}
