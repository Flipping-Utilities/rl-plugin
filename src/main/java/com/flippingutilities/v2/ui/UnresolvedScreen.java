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
import java.awt.FlowLayout;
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
 * our best guess and its confidence (sure / likely / maybe). The check accepts the guess, the cross leaves it out of
 * profit. "Accept N sure guesses" applies only high-precision detectors. When nothing's left it says so, no badge.
 */
public class UnresolvedScreen extends Screen
{
	private final BackHeader header;
	private final Stack info = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 4, 6);
	private final WrapText infoText = WrapText.small("", Theme.TEXT);
	private final FlatButton acceptSure = FlatButton.primary("", null);
	private final Stack caughtUp = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 5, 6);
	private final Map<UnresolvedKind, Group> groups = new EnumMap<>(UnresolvedKind.class);
	private final Stack older = new Stack(Theme.GAP);
	private final Txt olderCount = Txt.small("", Theme.DIM);
	private final Txt resolvedCount = Txt.small("", Theme.DIM).right();
	private final WrapText status = WrapText.small("", Theme.CYAN);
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
		JPanel ok = Ui.row(new JLabel(Glyph.CHECK.icon(14, Theme.GREEN)), WrapText.small("All caught up. Every sale this month has a known cost.", Theme.TEXT), null, 6);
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
		infoText.segs(java.util.Arrays.asList(Seg.of(UiFormat.gp(s.getNotCounted()), Theme.YELLOW),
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
	 * One sale, never cut off: the item icon, then name and amount sold, the guess (wrapped), and a last line with the
	 * confidence chip and what the guess does to profit, with the actions on its right: ✓ (use this guess) and ✕ (leave
	 * it out of profit), 22 px each with tooltips, or "Answer…" when there is no guess. Putting the actions on the last
	 * line instead of a side column leaves the name the full width. The left stripe is the confidence colour (green
	 * sure, amber likely, grey maybe / no guess), so the list shows at a glance which cards are safe to accept.
	 */
	final class RowView extends JPanel
	{
		static final int BTN = 22;
		final JLabel icon = new JLabel();
		final WrapText name = new WrapText(Theme.regular(), Theme.TEXT).lineGap(1);
		final Txt sold = Txt.small("", Theme.LIGHT).right();
		final WrapText guess = new WrapText(Theme.small(), Theme.LIGHT);
		final ConfidenceChip chip = new ConfidenceChip();
		final Txt effect = Txt.small("", Theme.LIGHT);
		final JPanel chipLine;
		final JLabel accept = actionButton(Glyph.CHECK.icon(13, Theme.GREEN));
		final JLabel dismiss = actionButton(Glyph.CROSS.icon(12, Theme.RED));
		final FlatButton answer = FlatButton.normal("Answer…", () -> nav.openUnresolvedDetail(this.row.getKey()));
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
			JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
			buttons.setOpaque(false);
			buttons.add(accept);
			buttons.add(dismiss);
			buttons.add(answer);
			answer.setFont(Theme.small());
			answer.setPreferredSize(new Dimension(answer.getPreferredSize().width, BTN));
			answer.setToolTipText("No guess for this sale: open it to say where the buy came from");
			JPanel chips = Ui.row(chip, null, null, 5);
			JPanel chipsTop = new JPanel(new java.awt.GridBagLayout());
			chipsTop.setOpaque(false);
			java.awt.GridBagConstraints gc = new java.awt.GridBagConstraints();
			gc.weightx = 1;
			gc.fill = java.awt.GridBagConstraints.HORIZONTAL;
			chipsTop.add(chips, gc);
			chipLine = Ui.row(chipsTop, null, buttons, 4);
			chipLine.setBorder(new EmptyBorder(2, 0, 0, 0));
			text.add(chipLine);
			add(text, BorderLayout.CENTER);
			accept.addMouseListener(new MouseAdapter()
			{
				@Override
				public void mouseReleased(MouseEvent e)
				{
					ctl.act(() -> ctl.sources().getActions().acceptGuess(ctl.scope(), row.getKey()));
				}
			});
			dismiss.setToolTipText("Not this: leave it unresolved, out of profit (it won't ask again)");
			dismiss.addMouseListener(new MouseAdapter()
			{
				@Override
				public void mouseReleased(MouseEvent e)
				{
					ctl.act(() -> ctl.sources().getActions().dismiss(ctl.scope(), row.getKey()));
				}
			});
			Ui.clickable(this, Theme.CARD, () -> nav.openUnresolvedDetail(this.row.getKey()));
			for (java.awt.Component c : new java.awt.Component[]{icon, name, sold, guess, chip})
			{
				c.addMouseListener(forward);
			}
		}

		private JLabel actionButton(javax.swing.Icon glyph)
		{
			JLabel b = new JLabel(glyph);
			b.setPreferredSize(new Dimension(BTN, BTN));
			b.setOpaque(true);
			b.setBackground(Theme.CARD2);
			b.setBorder(javax.swing.BorderFactory.createLineBorder(Theme.CHIP_EDGE));
			b.setHorizontalAlignment(JLabel.CENTER);
			b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
			b.addMouseListener(new MouseAdapter()
			{
				@Override
				public void mouseEntered(MouseEvent e)
				{
					b.setBackground(Theme.HOVER);
				}

				@Override
				public void mouseExited(MouseEvent e)
				{
					b.setBackground(Theme.CARD2);
				}
			});
			return b;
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
			setStripe(r.isChecking() || r.getConfidence() == null ? Theme.FAINT.brighter() : confidenceColor(r.getConfidence()));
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
			accept.setVisible(canAct);
			accept.setToolTipText(canAct ? "Use this guess (" + chip.word() + "): count it in profit" : null);
			dismiss.setVisible(resolve && hasGuess);
			answer.setVisible(!hasGuess);
		}

		/** Test/describe hook: what the row reads as. */
		String describe()
		{
			return name.plainText() + " | " + sold.plainText() + " | " + guess.plainText() + (chip.isVisible() ? " | " + chip.word() + " " + effect.plainText() : "");
		}
	}

	/** "sure" / "likely" / "maybe" / "not checked": a fixed-width tag, written out (colour is not the only cue). */
	static final class ConfidenceChip extends javax.swing.JComponent
	{
		private static final int W = 50;
		private Confidence confidence;

		ConfidenceChip()
		{
			setPreferredSize(new Dimension(W, 13));
			setMinimumSize(new Dimension(W, 13));
		}

		void set(Confidence c)
		{
			confidence = c;
			repaint();
		}

		String word()
		{
			return confidence == null ? "not checked" : confidence.wire();
		}

		@Override
		protected void paintComponent(java.awt.Graphics g0)
		{
			java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
			try
			{
				Theme.hints(g);
				java.awt.Color c = confidence == null ? Theme.LIGHT : confidenceColor(confidence);
				g.setColor(Theme.DEEP);
				g.fillRect(0, 0, getWidth() - 1, getHeight() - 1);
				g.setColor(c.darker());
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
				Txt.paintSegs(g, Collections.singletonList(Seg.of(word(), c)), Theme.small(), javax.swing.SwingConstants.CENTER,
					0, 0, getWidth(), getHeight());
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
			case SURE:
				return Theme.GREEN;
			case LIKELY:
				return Theme.YELLOW;
			default:
				return Theme.LIGHT;
		}
	}
}
