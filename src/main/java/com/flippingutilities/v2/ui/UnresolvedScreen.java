package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.model.Confidence;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/**
 * Unresolved view (mockup 09-D/F): sales whose profit we can't know yet, grouped by kind and sorted by gp, each with
 * our best guess and its confidence (sure / likely / maybe). "Use guess" accepts it (with undo), "Other…" opens the
 * sale to pick another answer. "Accept N sure guesses" applies only high-precision detectors. When nothing's left it says so, no badge.
 */
public class UnresolvedScreen extends Screen
{
	private final BackHeader header;
	private final Stack info = Ui.card(Theme.BANNER_BG, Theme.BANNER_EDGE, 4, 6);
	private final WrapText infoText = WrapText.small("", Theme.TEXT);
	private final FlatButton acceptSure = FlatButton.primary("", null);
	private final Stack caughtUp = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 5, 6);
	private final Map<UnresolvedKind, Group> groups = new EnumMap<>(UnresolvedKind.class);
	private final Stack older = new Stack(Theme.GAP);
	private final Txt olderCount = Txt.small("", Theme.DIM);
	private final Txt resolvedCount = Txt.small("", Theme.DIM).right();
	private final WrapText status = WrapText.small("", Theme.INFO);
	private final FlatButton showSmaller = FlatButton.link("", null);
	private UnresolvedSnapshot snapshot = UnresolvedSnapshot.EMPTY;
	private boolean showAll;
	private boolean markSeen;
	/** The inbox shows sales of at least this much, or the top {@link #INBOX_TOP}; the rest is one click away. */
	static final long INBOX_MIN_GP = 1_000_000L;
	static final int INBOX_TOP = 10;

	public UnresolvedScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Unresolved", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);

		info.add(infoText);
		body.add(info);
		body.add(status);
		acceptSure.onClick(() -> ctl.act(() -> ctl.sources().getActions().acceptAllSure(ctl.scope())));
		body.add(acceptSure);
		JPanel ok = Ui.row(new JLabel(Glyph.CHECK.icon(14, Theme.TEXT)), WrapText.small("All caught up. Every sale this month has a known cost.", Theme.TEXT), null, 6);
		caughtUp.add(ok);
		body.add(caughtUp);
		for (UnresolvedKind k : UnresolvedKind.values())
		{
			if (k == UnresolvedKind.OLDER)
			{
				continue;
			}
			Group g = new Group(k);
			groups.put(k, g);
			body.add(g);
		}
		showSmaller.onClick(() ->
		{
			showAll = true;
			bind(snapshot);
		});
		body.add(showSmaller);
		older.add(Ui.row(Txt.regular("Older than 2.0", Theme.LIGHT), olderCount, null, 6));
		older.add(WrapText.small("Optional: old history that 1.x counted its own way. Your profit since 2.0 doesn't need it.", Theme.DIM));
		JPanel bulk = linkRow("Sort out in bulk, by kind and age", null, nav::openUnresolvedOlder);
		older.add(bulk);
		body.add(older);
		Stack done = new Stack(Theme.GAP);
		done.add(Txt.regular("Done", Theme.LIGHT));
		JPanel resolved = Ui.row(Txt.small("Resolved this month", Theme.TEXT), null, resolvedCount, 4);
		resolved.setOpaque(true);
		resolved.setBackground(Theme.CARD);
		resolved.setBorder(new EmptyBorder(5, 6, 5, 6));
		resolved.setToolTipText("Answers you gave this month; undo any of them");
		Ui.clickable(resolved, Theme.CARD, nav::openUnresolvedResolved);
		done.add(resolved);
		body.add(done);
	}

	private JPanel linkRow(String text, Txt right, Runnable action)
	{
		JPanel p = Ui.row(Txt.small(text, Theme.TEXT), null, new JLabel(Glyph.CHEVRON_RIGHT.icon(10, Theme.LIGHT)), 4);
		p.setOpaque(true);
		p.setBackground(Theme.CARD);
		p.setBorder(new EmptyBorder(5, 6, 5, 6));
		Ui.clickable(p, Theme.CARD, action);
		return p;
	}

	@Override
	public void refresh()
	{
		ctl.load("unresolved", () -> ctl.sources().getUnresolved().unresolved(ctl.scope()), this::bind);
	}

	/** Opened from the tile or the badge: shows what's new this time, then counts "new" from now. */
	void opened()
	{
		showAll = false;
		markSeen = true;
		scrollTop();
		refresh();
	}

	void bind(UnresolvedSnapshot s)
	{
		snapshot = s;
		header.setRight(s.getNewCount() > 0 ? s.getNewCount() + " new" : null);
		boolean clear = s.allCaughtUp();
		info.setVisible(!clear);
		infoText.segs(java.util.Arrays.asList(Seg.of(UiFormat.gp(s.getNotCounted()), Theme.TEXT, Theme.bold()),
			Seg.of(" of sales not counted in profit: answer these to count them.", Theme.TEXT)));
		if (markSeen)
		{
			markSeen = false;
			ctl.load("unresolvedSeen", () ->
			{
				ctl.sources().getUnresolved().markSeen(ctl.scope());
				return Boolean.TRUE;
			}, b -> { });
		}
		String state = s.getBulkProgress() != null ? s.getBulkProgress() : s.isScanning() ? "Still checking your history; more may show up."
			: s.getSureChecking() > 0 ? "Checking " + s.getSureChecking() + " sure " + (s.getSureChecking() == 1 ? "guess" : "guesses")
			+ " together before they can be accepted in one go." : null;
		status.setVisible(state != null);
		status.rich(state == null ? "" : state);
		long sure = s.sureCount();
		acceptSure.setVisible(sure > 0 && ctl.sources().getActions().supports(com.flippingutilities.v2.ui.model.SidebarActions.Kind.RESOLVE));
		acceptSure.setText("Accept " + sure + " sure " + (sure == 1 ? "guess" : "guesses") + (s.getSureWhat() == null ? "" : " (" + s.getSureWhat() + ")"));
		acceptSure.setToolTipText(s.getSureNeedsLook() == 0 ? null : s.getSureNeedsLook() + " other sure " + (s.getSureNeedsLook() == 1 ? "guess changes" : "guesses change")
			+ " what another one does: answer " + (s.getSureNeedsLook() == 1 ? "it" : "them") + " one by one");
		caughtUp.setVisible(clear);
		java.util.Set<String> inbox = inbox(s.getRows());
		int smaller = 0;
		long smallerGp = 0;
		for (UnresolvedRow r : s.getRows())
		{
			if (!showAll && !inbox.contains(r.getKey()))
			{
				smaller++;
				smallerGp += r.getGp();
			}
		}
		showSmaller.setVisible(smaller > 0);
		showSmaller.setText("Show " + smaller + " smaller (" + UiFormat.gp(smallerGp) + ")");
		for (Map.Entry<UnresolvedKind, Group> e : groups.entrySet())
		{
			List<UnresolvedRow> rows = s.getRows().stream().filter(r -> r.getKind() == e.getKey())
				.filter(r -> showAll || inbox.contains(r.getKey()))
				.sorted(Comparator.comparingLong(UnresolvedRow::getGp).reversed().thenComparing(UnresolvedRow::getKey))
				.collect(Collectors.toList());
			e.getValue().bind(rows);
		}
		older.setVisible(s.getOlderCount() > 0);
		olderCount.text(UiFormat.exact(s.getOlderCount()));
		resolvedCount.text(UiFormat.exact(s.getResolvedThisMonth()));
		body.revalidate();
	}

	/** High impact first: rows of at least {@link #INBOX_MIN_GP}, or the {@link #INBOX_TOP} biggest. */
	static java.util.Set<String> inbox(List<UnresolvedRow> rows)
	{
		List<UnresolvedRow> byGp = new ArrayList<>(rows);
		byGp.sort(Comparator.comparingLong(UnresolvedRow::getGp).reversed().thenComparing(UnresolvedRow::getKey));
		java.util.Set<String> out = new java.util.HashSet<>();
		for (int i = 0; i < byGp.size(); i++)
		{
			if (i < INBOX_TOP || byGp.get(i).getGp() >= INBOX_MIN_GP)
			{
				out.add(byGp.get(i).getKey());
			}
		}
		return out;
	}

	FlatButton showSmallerButton()
	{
		return showSmaller;
	}

	Group group(UnresolvedKind k)
	{
		return groups.get(k);
	}

	FlatButton acceptSureButton()
	{
		return acceptSure;
	}

	boolean isCaughtUp()
	{
		return caughtUp.isVisible();
	}

	/** One kind's group: "Missing buy  2 · 1.50B" and its rows. */
	final class Group extends Stack
	{
		final UnresolvedKind kind;
		final Txt total = Txt.small("", Theme.DIM);
		final Stack rows = new Stack(Theme.GAP);
		final KeyedList<String, UnresolvedRow, RowView> list;

		Group(UnresolvedKind kind)
		{
			super(Theme.GAP);
			this.kind = kind;
			JPanel head = Ui.row(Txt.regular(kind.label, Theme.LIGHT), total, null, 6);
			head.setBorder(new EmptyBorder(3, 0, 0, 0));
			add(head);
			add(rows);
			list = new KeyedList<>(rows, UnresolvedRow::getKey, r -> new RowView(), RowView::bind);
		}

		void bind(List<UnresolvedRow> items)
		{
			setVisible(!items.isEmpty());
			total.text(items.size() + UiFormat.DOT + UiFormat.gp(items.stream().mapToLong(UnresolvedRow::getGp).sum()));
			list.update(items);
		}
	}

	/**
	 * One sale, never cut off: the item icon, then name and amount sold, the guess (wrapped, with what it does to
	 * profit), a neutral confidence chip with a 3-dot meter, and one action row along the bottom of every card, in the
	 * same place: "Use guess" + "Other…" (24 px, labelled), or "Answer…" when there is no guess to use.
	 */
	final class RowView extends JPanel
	{
		static final int BTN = 24;
		JPanel actions;
		final JLabel icon = new JLabel();
		final WrapText name = new WrapText(Theme.regular(), Theme.TEXT).lineGap(1);
		final Txt sold = Txt.small("", Theme.LIGHT).right();
		final WrapText guess = new WrapText(Theme.small(), Theme.LIGHT);
		final ConfidenceChip chip = new ConfidenceChip();
		final Txt effect = Txt.small("", Theme.LIGHT);
		final JPanel chipLine;
		/** The action row, the same on every card and in the same place: "Use guess" + "Other…", or "Answer…". */
		final FlatButton accept = FlatButton.primary("Use guess", () -> ctl.act(() -> ctl.sources().getActions().acceptGuess(ctl.scope(), this.row.getKey())));
		final FlatButton dismiss = FlatButton.ghost("Other…", () -> nav.openUnresolvedDetail(this.row.getKey()));
		final FlatButton answer = FlatButton.primary("Answer…", () -> nav.openUnresolvedDetail(this.row.getKey()));
		final Stack text = new Stack(2);
		UnresolvedRow row;

		RowView()
		{
			super(new BorderLayout(5, 0));
			setOpaque(true);
			setBackground(Theme.CARD);
			setStripe(Theme.LIGHT);
			icon.setPreferredSize(new Dimension(36, 32));
			icon.setVerticalAlignment(JLabel.TOP);
			JPanel iconSlot = new JPanel(new BorderLayout());
			iconSlot.setOpaque(false);
			iconSlot.add(icon, BorderLayout.NORTH);
			add(iconSlot, BorderLayout.WEST);
			JPanel soldSlot = new JPanel(new BorderLayout());
			soldSlot.setOpaque(false);
			soldSlot.add(sold, BorderLayout.NORTH);
			soldSlot.setBorder(new EmptyBorder(3, 0, 0, 0));
			text.add(Ui.row(null, name, soldSlot, 6));
			text.add(guess);
			JPanel buttons = new JPanel(new java.awt.GridLayout(1, 2, 6, 0));
			buttons.setOpaque(false);
			buttons.add(accept);
			buttons.add(dismiss);
			buttons.add(answer);
			for (FlatButton b : new FlatButton[]{accept, dismiss, answer})
			{
				b.setFont(Theme.small());
				b.setPreferredSize(new Dimension(60, BTN));
			}
			answer.setToolTipText("No guess for this sale: open it to say where the buy came from");
			dismiss.setToolTipText("Pick another answer (or leave it out of profit)");
			chipLine = Ui.row(chip, null, null, 5);
			chipLine.setBorder(new EmptyBorder(1, 0, 0, 0));
			text.add(chipLine);
			add(text, BorderLayout.CENTER);
			actions = buttons;
			actions.setBorder(new EmptyBorder(6, 0, 0, 0));
			add(actions, BorderLayout.SOUTH);
			Ui.clickable(this, Theme.CARD, () -> nav.openUnresolvedDetail(this.row.getKey()));
			for (java.awt.Component c : new java.awt.Component[]{icon, name, sold, guess, chip})
			{
				c.addMouseListener(forward);
			}
		}

		private void setStripe(java.awt.Color c)
		{
			setBorder(javax.swing.BorderFactory.createCompoundBorder(
				javax.swing.BorderFactory.createMatteBorder(0, 3, 0, 0, c), new EmptyBorder(4, 3, 5, 5)));
		}

		/** Children pass hover and clicks to the row, so the whole card is one target. */
		private final MouseAdapter forward = new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				dispatch(e);
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				dispatch(e);
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				dispatch(e);
			}

			private void dispatch(MouseEvent e)
			{
				RowView.this.dispatchEvent(javax.swing.SwingUtilities.convertMouseEvent(e.getComponent(), e, RowView.this));
			}
		};

		void bind(UnresolvedRow r)
		{
			boolean newItem = row == null || row.getItemId() != r.getItemId();
			this.row = r;
			if (newItem && ctl.sources().getIcons() != null)
			{
				icon.setIcon(null);
				ctl.sources().getIcons().apply(r.getItemId(), icon);
			}
			setStripe(Theme.RULE);
			String n = r.getItemName() + (r.getQty() > 1 && r.getKind() != UnresolvedKind.MISSING_BUY ? " x" + UiFormat.qty(r.getQty()) : "");
			name.segs(Collections.singletonList(Seg.of(n, Theme.TEXT)));
			sold.text(r.getHeadline() != null && !r.getHeadline().startsWith("x") ? r.getHeadline() : "");
			boolean hasGuess = r.getConfidence() != null || r.isChecking();
			List<Seg> g = new ArrayList<>();
			if (hasGuess)
			{
				if (r.getKind() != UnresolvedKind.MADE_FROM_PARTS && r.getKind() != UnresolvedKind.OTHER_ACCOUNT)
				{
					g.add(Seg.of("Guess: ", Theme.LIGHT));
				}
				for (Seg s : Seg.rich(r.getGuess(), Theme.TEXT))
				{
					g.add(s.getFont() == null ? s : Seg.of(s.getText(), s.getColor(), Theme.small()));
				}
			}
			else
			{
				g.add(Seg.of("No guess yet: tell us where the buy came from.", Theme.LIGHT));
			}
			if (hasGuess && r.getGuessEffect() != null)
			{
				// what the guess does sits with the guess (the last line is the chip and the actions)
				g.add(Seg.of(UiFormat.DOT + "profit" + WrapText.NBSP, Theme.LIGHT));
				g.add(Seg.of(UiFormat.signedGp(r.getGuessEffect()), Theme.profit(r.getGuessEffect())));
			}
			else if (hasGuess && r.getGuessResult() != null)
			{
				g.add(Seg.of(UiFormat.DOT + r.getGuessResult(), Theme.LIGHT));
			}
			guess.segs(g);
			chip.setVisible(hasGuess);
			chip.set(r.isChecking() ? null : r.getConfidence());
			if (r.getGuessEffect() != null)
			{
				effect.segs(Seg.of("profit ", Theme.LIGHT), Seg.of(UiFormat.signedGp(r.getGuessEffect()), Theme.profit(r.getGuessEffect())));
			}
			else
			{
				effect.text(r.getGuessResult() == null ? "" : r.getGuessResult(), Theme.LIGHT);
			}
			String full = n + (r.getHeadline() == null ? "" : ", " + r.getHeadline()) + ". "
				+ (hasGuess ? "Guess: " + Seg.plain(r.getGuess()) + (r.getGuessEffect() != null ? " (profit " + UiFormat.signedGp(r.getGuessEffect()) + ")"
				: r.getGuessResult() != null ? " (" + r.getGuessResult() + ")" : "") + ", " + chip.word() : "No guess yet: click Answer… to say where the buy came from");
			setToolTipText(full);
			guess.setToolTipText(full);
			name.setToolTipText(full);
			boolean resolve = ctl.sources().getActions().supports(com.flippingutilities.v2.ui.model.SidebarActions.Kind.RESOLVE);
			boolean canAct = r.getConfidence() != null && resolve;
			accept.setToolTipText(canAct ? "Use this guess (" + chip.word() + "): count it in profit. You can undo it" : null);
			// one action row in one place: "Use guess" + "Other…" when there is a guess to use, else "Answer…" in the
			// first slot (same width), so the buttons never jump between cards
			actions.removeAll();
			accept.setVisible(canAct);
			dismiss.setVisible(canAct);
			answer.setVisible(!canAct);
			if (canAct)
			{
				actions.add(accept);
				actions.add(dismiss);
			}
			else
			{
				actions.add(answer);
				actions.add(javax.swing.Box.createHorizontalStrut(1));
			}
		}

		/** Test/describe hook: what the row reads as. */
		String describe()
		{
			return name.plainText() + " | " + sold.plainText() + " | " + guess.plainText() + (chip.isVisible() ? " | " + chip.word() + " " + effect.plainText() : "");
		}
	}

	/**
	 * "sure" / "likely" / "maybe" / "not checked": a neutral outlined tag with a 3-dot strength meter (3 sure, 2 likely,
	 * 1 maybe). No hue: confidence is not money, a warning or a selection.
	 */
	static final class ConfidenceChip extends javax.swing.JComponent
	{
		private static final int W = 64;
		private Confidence confidence;

		ConfidenceChip()
		{
			setPreferredSize(new Dimension(W, 13));
			setMinimumSize(new Dimension(W, 13));
		}

		void set(Confidence c)
		{
			confidence = c;
			setToolTipText(c == null ? "Still checking" : "How sure the guess is: " + word());
			repaint();
		}

		String word()
		{
			return confidence == null ? "not checked" : confidence.wire();
		}

		int dots()
		{
			if (confidence == null)
			{
				return 0;
			}
			switch (confidence)
			{
				case SURE:
					return 3;
				case LIKELY:
					return 2;
				default:
					return 1;
			}
		}

		@Override
		protected void paintComponent(java.awt.Graphics g0)
		{
			java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
			try
			{
				Theme.hints(g);
				g.setColor(Theme.DEEP);
				g.fillRect(0, 0, getWidth() - 1, getHeight() - 1);
				g.setColor(Theme.CHIP_EDGE);
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
				int n = dots();
				for (int i = 0; i < 3; i++)
				{
					g.setColor(i < n ? Theme.TEXT : Theme.FAINT);
					g.fillOval(4 + i * 6, (getHeight() - 4) / 2, 4, 4);
				}
				Txt.paintSegs(g, Collections.singletonList(Seg.of(word(), Theme.LABEL)), Theme.small(), javax.swing.SwingConstants.LEFT,
					24, 0, getWidth() - 26, getHeight());
			}
			finally
			{
				g.dispose();
			}
		}
	}

	static java.awt.Color confidenceColor(Confidence c)
	{
		switch (c)
		{
			default:
				return Theme.NEUTRAL;
		}
	}
}
