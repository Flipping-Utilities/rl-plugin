package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.swing.JLabel;
import javax.swing.JPanel;
import javax.swing.border.EmptyBorder;

/** "‹ Holdings            38 items": the header of every drill-in view. The chevron (or the title) goes back. */
public class BackHeader extends JPanel
{
	private final Txt title = Txt.regular("", Theme.TEXT);
	private final Txt right = Txt.small("", Theme.DIM).right();

	public BackHeader(String text, Runnable onBack)
	{
		super(new BorderLayout(4, 0));
		setOpaque(false);
		setBorder(new EmptyBorder(2, 0, 2, 0));
		JLabel back = new JLabel(Glyph.BACK.icon(14, Theme.LIGHT));
		back.setPreferredSize(new Dimension(18, 22));
		back.setToolTipText("Back");
		back.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		MouseAdapter goBack = new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				onBack.run();
			}
		};
		back.addMouseListener(goBack);
		title.text(text);
		add(back, BorderLayout.WEST);
		add(title, BorderLayout.CENTER);
		east.setOpaque(false);
		east.add(right);
		add(east, BorderLayout.EAST);
	}

	private final JPanel east = new JPanel(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 2, 0));
	private JLabel prev;
	private JLabel next;

	/**
	 * "‹ 3 of 11 ›": arrows either side of the right text that step through a queue. Call once to add the arrows,
	 * then {@link #setPager} as the position changes.
	 */
	public BackHeader pager(Runnable onPrev, Runnable onNext)
	{
		prev = arrow(Glyph.BACK, "Previous", onPrev);
		next = arrow(Glyph.CHEVRON_RIGHT, "Next", onNext);
		east.removeAll();
		east.add(prev);
		east.add(right);
		east.add(next);
		return this;
	}

	private JLabel arrow(Glyph g, String tip, Runnable action)
	{
		JLabel l = new JLabel(g.icon(10, Theme.TEXT));
		l.setDisabledIcon(g.icon(10, Theme.FAINT));
		l.setPreferredSize(new Dimension(16, 22));
		l.setHorizontalAlignment(JLabel.CENTER);
		l.setToolTipText(tip);
		l.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		l.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (l.isEnabled())
				{
					action.run();
				}
			}
		});
		return l;
	}

	/** Shows or hides the arrows; each is enabled only when there is somewhere to go. */
	public void setPager(boolean visible, boolean hasPrev, boolean hasNext)
	{
		if (prev == null)
		{
			return;
		}
		prev.setVisible(visible);
		next.setVisible(visible);
		prev.setEnabled(hasPrev);
		next.setEnabled(hasNext);
		prev.setCursor(Cursor.getPredefinedCursor(hasPrev ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
		next.setCursor(Cursor.getPredefinedCursor(hasNext ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
	}

	public void setTitle(String text)
	{
		title.text(text);
	}

	public void setRight(String text)
	{
		right.text(text == null ? "" : text);
	}

	public String text()
	{
		return title.plainText() + " " + right.plainText();
	}
}
