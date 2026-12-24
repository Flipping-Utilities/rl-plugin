package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.ReviewBar;
import com.flippingutilities.v2.ui.components.ReviewHeading;
import com.flippingutilities.v2.ui.components.ReviewRow;
import com.flippingutilities.v2.ui.components.ReviewSkeleton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.SidebarActions;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.SwingConstants;
import javax.swing.border.EmptyBorder;

/**
 * "To review": sales whose profit we can't know yet, and a few other things only the player knows. The list asks and is
 * answered in it: every row puts our guess as a question, with what a yes does to profit. A row opens for another
 * answer; a heading opens the page that answers all of its kind, where the rest of a long list is too.
 */
public class UnresolvedScreen extends Screen
{
	/** Rows of each kind, the biggest first. */
	static final int TOP = 5;

	private final BackHeader header;
	private final ReviewSkeleton skeleton = new ReviewSkeleton();
	private final WrapText noteText = WrapText.small("", Theme.DETAIL);
	private final JPanel note = Ui.row(alert(), noteText, null, 2);
	private final WrapText status = WrapText.small("", Theme.INFO);
	private final FlatButton sure = FlatButton.primary("", null);
	private final Txt emptyTitle = Txt.regular("", Theme.TEXT).align(SwingConstants.CENTER);
	private final Txt emptyNote = Txt.small("", Theme.DETAIL).align(SwingConstants.CENTER);
	private final JLabel done = new JLabel(Glyph.CHECK.icon(18, Theme.DETAIL), SwingConstants.CENTER);
	private final Stack empty = new Stack(4).with(done, emptyTitle, emptyNote);
	private final Map<UnresolvedKind, Group> groups = new EnumMap<>(UnresolvedKind.class);
	private final ReviewBar bar;
	private final ClickGuard guard = new ClickGuard();
	private boolean markSeen;

	/** At the first line, also when the words need two. */
	private static JLabel alert()
	{
		JLabel l = new JLabel(Glyph.ALERT.icon(11, Theme.WARN));
		l.setVerticalAlignment(SwingConstants.TOP);
		return l;
	}

	public UnresolvedScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("To review", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		empty.setBorder(new EmptyBorder(48, 0, 0, 0));
		sure.onClick(() -> guard.run(() -> ctl.act(() -> ctl.sources().getActions().acceptAllSure(ctl.scope()))));
		body.with(skeleton, note, status, sure, empty);
		for (UnresolvedKind k : UnresolvedKind.values())
		{
			if (k != UnresolvedKind.OLDER)
			{
				groups.put(k, new Group(k));
				body.add(groups.get(k));
			}
		}
		bar = new ReviewBar(nav::openUnresolvedOlder, nav::openUnresolvedResolved);
		add(bar, BorderLayout.SOUTH);
		// until the first read lands nothing is known, not even that there is nothing
		for (Component c : body.getComponents())
		{
			c.setVisible(c == skeleton);
		}
	}

	@Override
	public void refresh()
	{
		load("unresolved", () -> ctl.sources().getUnresolved().unresolved(ctl.scope()), this::bind);
	}

	/** Opened from the tile or the badge: shows what's new this time, then counts "new" from now. */
	void opened()
	{
		markSeen = true;
		scrollTop();
		refresh();
	}

	void bind(UnresolvedSnapshot s)
	{
		if (markSeen)
		{
			markSeen = false;
			load("unresolvedSeen", () ->
			{
				ctl.sources().getUnresolved().markSeen(ctl.scope());
				return Boolean.TRUE;
			}, b -> { });
		}
		boolean none = s.getRows().isEmpty();
		skeleton.setVisible(false);
		header.setRight(UnresolvedWords.count(s.getRows().size(), s.getNewCount()));
		note.setVisible(s.getNotCounted() > 0);
		noteText.segs(Arrays.asList(Seg.of(UiFormat.gp(s.getNotCounted()), Theme.TEXT), Seg.of(none ? " sold, not in profit yet" : " sold, not in profit until answered", Theme.DETAIL)));
		String state = s.getBulkProgress() != null ? s.getBulkProgress() : none ? UnresolvedWords.waiting(s.getWaiting()) : s.isScanning() ? "Still reading your history: more may come"
			: s.getSureChecking() > 1 ? "Checking " + s.getSureChecking() + " sure guesses together" : UnresolvedWords.waiting(s.getWaiting());
		status.setVisible(state != null);
		status.rich(state == null ? "" : state);
		// one sure guess is one yes: its own row has it
		sure.setVisible(s.sureCount() > 1 && ctl.sources().getActions().supports(SidebarActions.Kind.RESOLVE));
		sure.setText(UnresolvedWords.sure(s.sureCount(), s.getSureWhat(), s.getSureProfit()));
		empty.setVisible(none);
		done.setVisible(!s.isScanning() && s.getWaiting() == 0);
		emptyTitle.text(s.isScanning() ? "Reading your history" : s.getWaiting() > 0 ? "Nothing to answer yet" : "Nothing to review");
		emptyNote.text(s.isScanning() ? "Sales without a buy show up here" : "A sale without a buy will show up here");
		groups.forEach((kind, g) -> g.bind(s.getRows().stream().filter(r -> r.getKind() == kind)
			.sorted(Comparator.comparingLong(UnresolvedRow::getGp).reversed().thenComparing(UnresolvedRow::getKey)).collect(Collectors.toList())));
		bar.set(s.getOlderCount() == 0 ? null : UiFormat.exact(s.getOlderCount()) + " from before 2.0",
			s.getAnswered() == 0 ? null : s.getAnswered() == 1 ? "Your answer" : "Your " + UiFormat.exact(s.getAnswered()) + " answers");
		body.revalidate();
		body.repaint();
	}

	@Override
	void toastShown(boolean shown)
	{
		bar.setCovered(shown);
	}

	/** One kind's questions: the biggest, and where the rest is. */
	final class Group extends Stack
	{
		final UnresolvedKind kind;
		final ReviewHeading heading;
		final UnresolvedRows rows;
		final FlatButton rest;

		Group(UnresolvedKind kind)
		{
			super(1);
			this.kind = kind;
			heading = new ReviewHeading(kind.label);
			rows = new UnresolvedRows(ctl, nav, guard);
			rest = FlatButton.link("", this::openAll);
			rest.setFont(Theme.small());
			rest.setPreferredSize(new Dimension(0, 24));
			with(heading, rows, rest);
		}

		private void openAll()
		{
			nav.openUnresolvedGroup(kind.name() + "|now");
		}

		void bind(List<UnresolvedRow> items)
		{
			int n = items.size();
			setVisible(n > 0);
			heading.set(n > 1 ? "Answer all " + UiFormat.exact(n) : null, this::openAll);
			// a link for one row would take the room of that row
			int shown = n <= TOP + 1 ? n : TOP;
			rows.update(items.subList(0, shown));
			rest.setVisible(n > shown);
			long gp = items.stream().skip(shown).mapToLong(UnresolvedRow::getGp).sum();
			rest.setText("See " + UiFormat.exact(n - shown) + (gp == 0 ? " more" : " smaller, " + UiFormat.gp(gp)));
		}
	}

	// ---- tests -------------------------------------------------------------------------------------------------

	Group group(UnresolvedKind k)
	{
		return groups.get(k);
	}

	List<ReviewRow> rows(UnresolvedKind k)
	{
		return groups.get(k).rows.rows();
	}

	FlatButton sureButton()
	{
		return sure;
	}

	ReviewBar bar()
	{
		return bar;
	}

	/** What stands there instead of questions, or null. */
	String emptyText()
	{
		return empty.isVisible() ? emptyTitle.plainText() : null;
	}

	/** What isn't in the profit, or null. */
	String noteText()
	{
		return note.isVisible() ? noteText.plainText() : null;
	}

	String statusText()
	{
		return status.isVisible() ? status.plainText() : null;
	}

	boolean isLoading()
	{
		return skeleton.isVisible();
	}

	String headerText()
	{
		return header.text();
	}
}
