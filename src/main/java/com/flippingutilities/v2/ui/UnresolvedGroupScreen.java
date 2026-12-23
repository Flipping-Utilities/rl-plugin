package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.AnswerRow;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.ChangeCard;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedGroup;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.border.EmptyBorder;

/**
 * Many alike answered at once: the answers they all have, what the picked one changes, the button that gives it; under
 * it all of them, to answer one by one.
 */
public class UnresolvedGroupScreen extends Screen
{
	/** Rows shown at first, and how many more each time. */
	static final int ROWS = 50;
	/** Answers that take our guesses. */
	private static final String GUESS = "guess", SURE = "sure";

	private final BackHeader header;
	private final Txt all = Txt.regular("", Theme.TEXT);
	private final Stack answers = new Stack(1);
	private final KeyedList<String, UnresolvedGroup.Answer, AnswerRow> list;
	private final ChangeCard change = new ChangeCard();
	private final FlatButton apply = FlatButton.primary("Apply", this::apply);
	private final WrapText gone = WrapText.small("All answered.", Theme.DETAIL);
	private final GroupHeader each = new GroupHeader(null, "One by one", Theme.LIGHT);
	private final UnresolvedRows rows;
	private final FlatButton more = FlatButton.link("", null);
	/** What the answers were found to do, by their id: an exact figure takes the place of its estimate. */
	private final Map<String, ChangePreview.Line> exact = new HashMap<>();
	private String key;
	private UnresolvedGroup group;
	private String selected;
	private int shown = ROWS;
	private boolean ready;
	/** An answer is being given: the page closes once nothing is left. */
	private boolean answered;

	public UnresolvedGroupScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		list = new KeyedList<>(answers, UnresolvedGroup.Answer::getId, a -> new AnswerRow(), this::bindAnswer);
		rows = new UnresolvedRows(ctl, nav, new ClickGuard());
		more.setFont(Theme.small());
		more.setPreferredSize(new Dimension(0, 24));
		more.onClick(() ->
		{
			shown += ROWS;
			showRows();
		});
		body.with(all, answers, change, apply, each.air(4), rows, more, gone);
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
			shown = ROWS;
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
		exact.clear();
		for (Component c : body.getComponents())
		{
			c.setVisible((c == gone) == (g == null));
		}
		header.setTitle(g == null ? "To review" : g.getKind().label);
		header.setRight(g == null ? null : UnresolvedWords.of(g));
		if (g != null)
		{
			List<UnresolvedGroup.Answer> can = can();
			all.text("Answer all " + UiFormat.exact(g.getCount()));
			for (Component c : new Component[]{all, answers, change, apply})
			{
				c.setVisible(!can.isEmpty());
			}
			showRows();
			// our guesses are picked beforehand, as on the page of one: what they do is worked out at once
			select(can.stream().anyMatch(a -> a.getId().equals(selected)) ? selected
				: can.stream().map(UnresolvedGroup.Answer::getId).filter(a -> a.equals(GUESS) || a.equals(SURE)).findFirst().orElse(null));
		}
		body.revalidate();
		body.repaint();
	}

	private List<UnresolvedGroup.Answer> can()
	{
		return ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE) ? group.getAnswers() : Collections.emptyList();
	}

	private void showRows()
	{
		int n = Math.min(shown, group.getRows().size());
		int left = group.getRows().size() - n;
		rows.update(group.getRows().subList(0, n));
		more.setVisible(left > 0);
		more.setText("Show " + Math.min(ROWS, left) + " more" + (left > ROWS ? " (" + UiFormat.exact(left) + " left)" : ""));
	}

	private void bindAnswer(AnswerRow row, UnresolvedGroup.Answer a)
	{
		ChangePreview.Line known = exact.get(a.getId());
		long sign = known != null ? known.getDirection() : a.getProfit();
		row.set(a.getLabel(), null, known != null && known.getDirection() != 0 ? known.getAfter()
			: UnresolvedWords.effect(group.getKind(), a, known == null),
			sign == 0 ? Theme.DETAIL : Theme.profit(sign));
		row.setSelected(a.getId().equals(selected));
		row.onPress(() -> select(a.getId()));
	}

	private void select(String answer)
	{
		selected = answer;
		list.update(can());
		loadPreview();
	}

	private void loadPreview()
	{
		String a = selected;
		String k = key;
		ready = false;
		if (a == null)
		{
			say("Pick one to see what it changes");
			return;
		}
		String of = k + "|" + a;
		if (!change.awaits(of))
		{
			apply.disabled("Working it out…");
		}
		ctl.load("unresolvedGroupPreview", () -> ctl.sources().getUnresolved().previewGroup(ctl.scope(), k, a), p ->
		{
			if (!k.equals(key) || !a.equals(selected) || group == null)
			{
				return;
			}
			if (p == null)
			{
				say("This can't be done any more");
				return;
			}
			if (p.getLines().isEmpty())
			{
				say("These have to be answered one by one");
				return;
			}
			ready = true;
			change.show(p, of);
			apply.disabled(null);
			p.getLines().stream().filter(l -> l.getLabel().equals("Profit")).findFirst().ifPresent(l -> exact.put(a, l));
			list.update(can());
		});
	}

	/** Why nothing can be applied, where the change would be. */
	private void say(String text)
	{
		change.say(text);
		apply.disabled(text);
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
		list.get(answerId).press();
	}

	AnswerRow answer(String answerId)
	{
		return list.get(answerId);
	}

	ChangeCard change()
	{
		return change;
	}

	List<ReviewRow> rows()
	{
		return rows.rows();
	}

	FlatButton moreButton()
	{
		return more;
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
