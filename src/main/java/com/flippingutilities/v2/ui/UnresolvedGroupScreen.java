package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.ResultLine;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import java.awt.BorderLayout;
import java.awt.Component;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import javax.swing.border.EmptyBorder;

/**
 * Many alike answered at once: the answers they all have, what the chosen one changes, the button that gives it, and the
 * biggest ones, each of which opens alone.
 */
public class UnresolvedGroupScreen extends Screen
{
	private final BackHeader header;
	private final Stack answers = new Stack(Theme.GAP);
	private final Stack preview = Ui.card(Theme.CARD, null, 4, 6);
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText note = WrapText.small("", Theme.DIM);
	private final WrapText gone = WrapText.small("All answered.", Theme.DIM);
	private final GroupHeader each = new GroupHeader(null, "One by one", Theme.LIGHT);
	private final Stack rows = new Stack(1);
	private final KeyedList<String, UnresolvedRow, ResultLine> list = new KeyedList<>(rows, UnresolvedRow::getKey,
		r -> new ResultLine(false), this::bindRow);
	private String key;
	private UnresolvedGroup group;
	private String selected;
	private boolean ready;
	/** An answer is being given: the page closes once nothing is left. */
	private boolean answered;

	public UnresolvedGroupScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		body.add(answers);
		body.add(preview);
		body.add(apply);
		body.add(note);
		body.add(each.air(4));
		body.add(rows);
		body.add(gone);
		bind(null);
	}

	/** @param key {@link UnresolvedGroup#getKey} */
	public void show(String key)
	{
		if (!key.equals(this.key))
		{
			this.key = key;
			selected = null;
			answered = false;
			bind(null);
			gone.setVisible(false);
			scrollTop();
		}
		refresh();
	}

	@Override
	public void refresh()
	{
		String k = key;
		if (k != null)
		{
			ctl.load("unresolvedGroup", () -> ctl.sources().getUnresolved().group(ctl.scope(), k), g ->
			{
				if (!k.equals(key))
				{
					return;
				}
				if (g == null && answered)
				{
					key = null;
					nav.back();
				}
				else if (g != null && g.equals(group))
				{
					loadPreview();
				}
				else
				{
					bind(g);
				}
			});
		}
	}

	void bind(UnresolvedGroup g)
	{
		group = g;
		for (Component c : body.getComponents())
		{
			c.setVisible((c == gone) == (g == null));
		}
		header.setTitle(g == null ? "To review" : g.getKind().label);
		header.setRight(g == null ? null : UiFormat.exact(g.getCount()));
		if (g != null)
		{
			List<UnresolvedGroup.Answer> can = ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE) ? g.getAnswers() : Collections.emptyList();
			answers.removeAll();
			can.forEach(a -> answers.add(answerView(a)));
			answers.setVisible(!can.isEmpty());
			preview.setVisible(!can.isEmpty());
			apply.setVisible(!can.isEmpty());
			note.setVisible(g.getNote() != null);
			note.rich(g.getNote() == null ? "" : g.getNote());
			list.update(g.getRows());
			each.count(g.getCount()).note(g.getCount() > g.getRows().size() ? "the " + g.getRows().size() + " biggest" : null);
			select(can.stream().anyMatch(a -> a.getId().equals(selected)) ? selected : null);
		}
		body.revalidate();
		body.repaint();
	}

	private RadioCard answerView(UnresolvedGroup.Answer a)
	{
		Stack text = new Stack(0).with(WrapText.small(a.getLabel(), Theme.TEXT));
		if (a.getProfit() != 0)
		{
			text.add(new WrapText(Theme.small(), Theme.DIM).segs(java.util.Arrays.asList(Seg.of("profit " + (a.isEstimate() ? "about " : ""), Theme.DIM),
				Seg.of(UiFormat.signedGp(a.getProfit()), Theme.profit(a.getProfit())))));
		}
		RadioCard card = new RadioCard(text, () -> a.getId().equals(selected), () -> select(a.getId()));
		card.getAccessibleContext().setAccessibleName(a.getLabel());
		return card;
	}

	private void bindRow(ResultLine line, UnresolvedRow r)
	{
		List<Seg> left = new ArrayList<>(Collections.singletonList(Seg.of(r.getItemName(), Theme.TEXT)));
		left.add(Seg.of(r.getAccountName() == null ? "" : UiFormat.DOT + r.getAccountName(), Theme.DIM));
		line.set(null, left, Collections.singletonList(Seg.of(UiFormat.gp(r.getGp()), Theme.TEXT)), null);
		line.onPress(() -> nav.openUnresolvedDetail(r.getKey()));
	}

	private void select(String answer)
	{
		selected = answer;
		answers.repaint();
		loadPreview();
	}

	private void loadPreview()
	{
		String a = selected;
		String k = key;
		ready = false;
		if (a == null)
		{
			say("Pick one to see what changes.");
			return;
		}
		if (preview.getComponentCount() == 0 || preview.getComponent(0) instanceof WrapText)
		{
			say("Working it out…");
		}
		ctl.load("unresolvedGroupPreview", () -> ctl.sources().getUnresolved().previewGroup(ctl.scope(), k, a), p ->
		{
			if (!k.equals(key) || !a.equals(selected))
			{
				return;
			}
			ready = p != null;
			if (ready)
			{
				HoldingsScreen.showPreview(preview, p);
			}
			else
			{
				say("This can't be done any more.");
			}
		});
	}

	private void say(String text)
	{
		preview.removeAll();
		preview.add(WrapText.small(text, Theme.DIM));
		preview.revalidate();
		preview.repaint();
	}

	private void apply()
	{
		String a = selected;
		String k = key;
		if (a == null || !ready)
		{
			return;
		}
		ready = false;
		answered = true;
		ctl.act(() -> ctl.sources().getActions().answerGroup(ctl.scope(), k, a));
	}

	// ---- tests and renders -----------------------------------------------------------------------------------

	/** Picks an answer as a click on it does. */
	void choose(String answerId)
	{
		select(answerId);
	}

	FlatButton applyButton()
	{
		return apply;
	}

	UnresolvedGroup group()
	{
		return group;
	}
}
