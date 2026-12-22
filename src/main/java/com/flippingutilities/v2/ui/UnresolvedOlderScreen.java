package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.Disclosure;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.OlderGroup;
import com.flippingutilities.v2.ui.model.OlderSnapshot;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import java.awt.BorderLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;
import lombok.Value;

/**
 * "Older than 2.0": the pre-2.0 backlog grouped by kind and age, each group with its totals at cost and worth now, and
 * one bulk answer for the whole group (one undo). Pre-2.0 sales stay as 1.x counted them until answered.
 * <p>
 * The kind headings and group cards are keyed and updated in place, and an unchanged snapshot binds nothing, so an
 * opened "Why?" stays open across refreshes.
 */
public class UnresolvedOlderScreen extends Screen
{
	private final BackHeader header;
	private final WrapText intro = WrapText.small("", Theme.TEXT);
	private final WrapText progress = WrapText.small("", Theme.INFO);
	private final Stack groups = new Stack(Theme.GAP);
	private final KeyedList<String, Line, JComponent> lines;
	private final WrapText empty = WrapText.small("Nothing left from before 2.0.", Theme.DIM);
	private OlderSnapshot snapshot = OlderSnapshot.EMPTY;
	private boolean bound;

	public UnresolvedOlderScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Older than 2.0", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		Stack info = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 4, 6);
		info.add(intro);
		body.add(info);
		body.add(progress);
		body.add(groups);
		body.add(empty);
		body.add(WrapText.small("A bulk answer applies to the whole group and can be undone in one go. Open a sale from the list to answer it alone.", Theme.DIM));
		lines = new KeyedList<>(groups, Line::getKey, l -> l.getGroup() == null ? new KindHeading() : new GroupCard(), this::bindLine);
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedOlder", () -> ctl.sources().getUnresolved().older(ctl.scope()), this::bind);
	}

	void bind(OlderSnapshot s)
	{
		if (bound && s.equals(snapshot))
		{
			return;
		}
		bound = true;
		snapshot = s;
		header.setRight(s.getCount() == 0 ? null : UiFormat.exact(s.getCount()));
		List<Seg> segs = new ArrayList<>(Arrays.asList(Seg.of(UiFormat.exact(s.getCount()) + " sales and holdings from before 2.0", Theme.TEXT),
			Seg.of(UiFormat.DOT + "at cost ", Theme.DIM), Seg.of(UiFormat.gp(s.getAtCost()), Theme.TEXT)));
		if (s.getWorthNow() != null)
		{
			segs.add(Seg.of(UiFormat.DOT + "worth now ", Theme.DIM));
			segs.add(Seg.of(UiFormat.gp(s.getWorthNow()), Theme.TEXT));
		}
		segs.add(Seg.of(". 1.x counted them its own way; answer them by group, or leave them.", Theme.TEXT));
		intro.segs(segs);
		String status = s.getProgress() != null ? s.getProgress() : s.getChecking() > 0 ? "Checking " + UiFormat.exact(s.getChecking())
			+ (s.getChecking() == 1 ? " guess" : " guesses") + " against your ledger; sure ones are added as they pass." : null;
		progress.setVisible(status != null);
		progress.rich(status == null ? "" : status);
		Map<UnresolvedKind, List<OlderGroup>> byKind = new EnumMap<>(UnresolvedKind.class);
		for (OlderGroup g : s.getGroups())
		{
			byKind.computeIfAbsent(g.getKind(), k -> new ArrayList<>()).add(g);
		}
		boolean canAct = ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE);
		List<Line> next = new ArrayList<>();
		for (Map.Entry<UnresolvedKind, List<OlderGroup>> e : byKind.entrySet())
		{
			int n = e.getValue().stream().mapToInt(OlderGroup::getCount).sum();
			long gp = e.getValue().stream().mapToLong(OlderGroup::getAtCost).sum();
			next.add(new Line("k:" + e.getKey().name(), e.getKey(), n, gp, null, false));
			for (OlderGroup g : e.getValue())
			{
				next.add(new Line("g:" + g.getKey(), null, 0, 0, g, canAct));
			}
		}
		lines.update(next);
		empty.setVisible(s.getGroups().isEmpty());
		body.revalidate();
		body.repaint();
	}

	/** A kind heading ("Missing buy  12 · 3.4M") or a group card; the key's prefix fixes which. */
	@Value
	static class Line
	{
		String key;
		UnresolvedKind kind;
		int count;
		long atCost;
		OlderGroup group;
		boolean canAct;
	}

	private void bindLine(JComponent c, Line l)
	{
		if (l.getGroup() == null)
		{
			((KindHeading) c).bind(l);
		}
		else
		{
			((GroupCard) c).bind(l.getGroup(), l.isCanAct());
		}
	}

	private static final class KindHeading extends JPanel
	{
		private final Txt label = Txt.regular("", Theme.LIGHT);
		private final Txt totals = Txt.small("", Theme.DIM);

		KindHeading()
		{
			super(new BorderLayout(6, 0));
			setOpaque(false);
			add(label, BorderLayout.WEST);
			add(totals, BorderLayout.CENTER);
		}

		void bind(Line l)
		{
			label.text(l.getKind().label);
			totals.text(UiFormat.exact(l.getCount()) + UiFormat.DOT + UiFormat.gp(l.getAtCost()));
		}
	}

	/** One age group: totals, worth now, examples, "Why?" and the bulk answer. */
	private final class GroupCard extends Stack
	{
		private final Txt age = Txt.small("", Theme.TEXT);
		private final Txt totals = Txt.small("", Theme.TEXT).right();
		private final Txt sub = new Txt(Theme.small(), Theme.DIM);
		private final WrapText examples = WrapText.small("", Theme.MUTED);
		private final WrapText note = WrapText.small("", Theme.LIGHT);
		/** The explanation is one click away, so the cards stay scannable. */
		private final Disclosure why = new Disclosure("Why?", note);
		private final MenuButton answer = new MenuButton("Answer all…");
		private OlderGroup shown;

		GroupCard()
		{
			super(2, Theme.CARD);
			setBorder(new EmptyBorder(4, 6, 4, 6));
			add(Ui.row(age, null, totals, 4));
			add(sub);
			add(examples);
			add(why);
			add(answer);
		}

		void bind(OlderGroup g, boolean canAct)
		{
			if (g.equals(shown) && answer.isVisible() == (canAct && !g.getAnswers().isEmpty()))
			{
				return;
			}
			shown = g;
			age.text(g.getAge());
			totals.text(UiFormat.exact(g.getCount()) + UiFormat.DOT + UiFormat.gp(g.getAtCost()));
			List<Seg> segs = new ArrayList<>();
			segs.add(Seg.of(g.getWorthNow() == null ? "no price now" : "worth now " + UiFormat.gp(g.getWorthNow()), Theme.DIM));
			if (g.getSure() > 0)
			{
				segs.add(Seg.of(UiFormat.DOT + UiFormat.exact(g.getSure()) + " sure", Theme.TEXT));
			}
			if (g.getChecking() > 0)
			{
				segs.add(Seg.of(UiFormat.DOT + "checking " + UiFormat.exact(g.getChecking()), Theme.INFO));
			}
			sub.segs(segs);
			setToolTipText(g.getExamples());
			examples.setVisible(g.getExamples() != null);
			examples.rich(g.getExamples() == null ? "" : g.getExamples());
			why.setVisible(g.getNote() != null);
			note.rich(g.getNote() == null ? "" : g.getNote());
			answer.setVisible(canAct && !g.getAnswers().isEmpty());
			answer.setText("Answer all " + UiFormat.exact(g.getCount()) + "…");
			answer.clearOptions();
			for (OlderGroup.Answer a : g.getAnswers())
			{
				answer.option(a.getLabel() + UiFormat.DOT + a.getEffect(),
					() -> ctl.act(() -> ctl.sources().getActions().answerOlder(ctl.scope(), g.getKey(), a.getId())));
			}
			revalidate();
		}
	}

	OlderSnapshot snapshot()
	{
		return snapshot;
	}
}
