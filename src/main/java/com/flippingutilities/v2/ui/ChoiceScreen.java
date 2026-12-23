package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.TradeChoice;
import java.awt.BorderLayout;
import java.awt.Component;
import java.util.Collections;
import java.util.List;
import javax.swing.border.EmptyBorder;

/**
 * A change to one row of an item's list: which of a few things, what that changes, then the button that does it, with an
 * Undo toast. Nothing is saved before.
 */
abstract class ChoiceScreen extends Screen
{
	private final Stack options = new Stack(Theme.GAP);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final FlatButton apply = FlatButton.primary("", this::apply);
	private final WrapText gone;
	private final String key;
	private int itemId;
	private String historyKey;
	private List<TradeChoice> choices = Collections.emptyList();
	private String chosen;

	/** @param key names the reads of this page */
	ChoiceScreen(SidebarController ctl, Nav nav, String key, String title, String note, String gone)
	{
		super(ctl, nav);
		this.key = key;
		this.gone = WrapText.small(gone, Theme.DIM);
		BackHeader header = new BackHeader(title, nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(options);
		body.add(preview);
		body.add(apply);
		body.add(WrapText.small(note, Theme.DIM));
		body.add(this.gone);
		this.gone.setVisible(false);
	}

	/** What can be chosen for a row; empty when nothing can (any more). */
	abstract List<TradeChoice> choices(int itemId, String historyKey);

	/** What a choice changes, or null when it can't be done. */
	abstract ChangePreview preview(int itemId, String choice);

	abstract ActionResult apply(int itemId, String choice);

	/** Said instead of the figures when a choice can't be done. */
	abstract String impossible();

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
		ctl.load(key, () -> choices(id, k), this::bind);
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
			if (!x.getSub().isEmpty())
			{
				text.add(new WrapText(Theme.small(), Theme.DIM).segs(Seg.rich(x.getSub(), Theme.DIM)));
			}
			options.add(new RadioCard(text, () -> x.getKey().equals(chosen), () -> choose(x.getKey())));
		}
		for (Component x : body.getComponents())
		{
			x.setVisible(x == gone ? c.isEmpty() : !c.isEmpty());
		}
		// the user picks when there is more than one: deleting the wrong half of a flip is worse than one click more
		choose(c.size() == 1 ? c.get(0).getKey() : null);
		body.revalidate();
	}

	void choose(String choice)
	{
		chosen = choice;
		String fallback = choices.isEmpty() ? "" : choices.get(0).getAction();
		apply.setText(choices.stream().filter(c -> c.getKey().equals(choice)).findFirst().map(TradeChoice::getAction).orElse(fallback));
		options.repaint();
		say(choice == null ? "Pick one to see what changes." : "Working it out…");
		loadPreview();
	}

	private void loadPreview()
	{
		String k = chosen;
		int id = itemId;
		if (k != null)
		{
			ctl.load(key + "Preview", () -> preview(id, k), p ->
			{
				if (!k.equals(chosen))
				{
					return;
				}
				if (p == null)
				{
					say(impossible());
					return;
				}
				apply.setEnabled(true);
				HoldingsScreen.showPreview(preview, p);
			});
		}
	}

	private void say(String why)
	{
		apply.setEnabled(false);
		preview.removeAll();
		preview.add(WrapText.small(why, Theme.DIM));
		preview.revalidate();
		preview.repaint();
	}

	void apply()
	{
		String k = chosen;
		int id = itemId;
		if (k != null && apply.isEnabled())
		{
			ctl.act(() -> apply(id, k));
			nav.back();
		}
	}

	boolean canApply()
	{
		return apply.isEnabled();
	}

	List<TradeChoice> shown()
	{
		return choices;
	}
}
