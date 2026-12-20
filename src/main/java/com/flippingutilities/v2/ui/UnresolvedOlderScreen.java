package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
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
import javax.swing.border.EmptyBorder;

/**
 * "Older than 2.0": the pre-2.0 backlog grouped by kind and age, each group with its totals at cost and worth now, and
 * one bulk answer for the whole group (one undo). Pre-2.0 sales stay as 1.x counted them until answered.
 */
public class UnresolvedOlderScreen extends Screen
{
	private final BackHeader header;
	private final WrapText intro = WrapText.small("", Theme.TEXT);
	private final WrapText progress = WrapText.small("", Theme.CYAN);
	private final Stack groups = new Stack(Theme.GAP);
	private final WrapText empty = WrapText.small("Nothing left from before 2.0.", Theme.DIM);
	private OlderSnapshot snapshot = OlderSnapshot.EMPTY;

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
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolvedOlder", () -> ctl.sources().getUnresolved().older(ctl.scope()), this::bind);
	}

	void bind(OlderSnapshot s)
	{
		snapshot = s;
		header.setRight(s.getCount() == 0 ? null : UiFormat.exact(s.getCount()));
		List<Seg> segs = new ArrayList<>(Arrays.asList(Seg.of(UiFormat.exact(s.getCount()) + " sales and holdings from before 2.0", Theme.TEXT),
			Seg.of(UiFormat.DOT + "at cost ", Theme.DIM), Seg.of(UiFormat.gp(s.getAtCost()), Theme.YELLOW)));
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
		groups.removeAll();
		Map<UnresolvedKind, List<OlderGroup>> byKind = new EnumMap<>(UnresolvedKind.class);
		for (OlderGroup g : s.getGroups())
		{
			byKind.computeIfAbsent(g.getKind(), k -> new ArrayList<>()).add(g);
		}
		boolean canAct = ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE);
		for (Map.Entry<UnresolvedKind, List<OlderGroup>> e : byKind.entrySet())
		{
			int n = e.getValue().stream().mapToInt(OlderGroup::getCount).sum();
			long gp = e.getValue().stream().mapToLong(OlderGroup::getAtCost).sum();
			groups.add(Ui.row(Txt.regular(e.getKey().label, Theme.LIGHT), Txt.small(UiFormat.exact(n) + UiFormat.DOT + UiFormat.gp(gp), Theme.DIM), null, 6));
			for (OlderGroup g : e.getValue())
			{
				groups.add(groupView(g, canAct));
			}
		}
		empty.setVisible(s.getGroups().isEmpty());
		body.revalidate();
		body.repaint();
	}

	private Stack groupView(OlderGroup g, boolean canAct)
	{
		Stack card = Ui.card(Theme.CARD, null, 4, 6);
		card.add(Ui.row(Txt.small(g.getAge(), Theme.TEXT), null, Txt.small(UiFormat.exact(g.getCount()) + UiFormat.DOT + UiFormat.gp(g.getAtCost()), Theme.TEXT).right(), 4));
		List<Seg> sub = new ArrayList<>();
		sub.add(Seg.of(g.getWorthNow() == null ? "no price now" : "worth now " + UiFormat.gp(g.getWorthNow()), Theme.DIM));
		if (g.getSure() > 0)
		{
			sub.add(Seg.of(UiFormat.DOT + UiFormat.exact(g.getSure()) + " sure", Theme.GREEN));
		}
		if (g.getChecking() > 0)
		{
			sub.add(Seg.of(UiFormat.DOT + "checking " + UiFormat.exact(g.getChecking()), Theme.CYAN));
		}
		card.add(new Txt(Theme.small(), Theme.DIM).segs(sub));
		if (g.getExamples() != null)
		{
			card.setToolTipText(g.getExamples());
			card.add(WrapText.small(g.getExamples(), Theme.MUTED));
		}
		if (g.getNote() != null)
		{
			// the explanation is one click away, so the cards stay scannable
			card.add(new com.flippingutilities.v2.ui.components.Disclosure("Why?", WrapText.small(g.getNote(), Theme.LIGHT)));
		}
		if (canAct && !g.getAnswers().isEmpty())
		{
			MenuButton answer = new MenuButton("Answer all " + UiFormat.exact(g.getCount()) + "…");
			for (OlderGroup.Answer a : g.getAnswers())
			{
				answer.option(a.getLabel() + UiFormat.DOT + a.getEffect(),
					() -> ctl.act(() -> ctl.sources().getActions().answerOlder(ctl.scope(), g.getKey(), a.getId())));
			}
			card.add(answer);
		}
		return card;
	}

	OlderSnapshot snapshot()
	{
		return snapshot;
	}
}
