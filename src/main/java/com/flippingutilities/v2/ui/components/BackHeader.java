package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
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
		IconButton back = new IconButton(20, 22, 14).set(Glyph.BACK, Theme.LIGHT, "Back");
		back.onPress(onBack);
		title.text(text);
		add(back, BorderLayout.WEST);
		add(title, BorderLayout.CENTER);
		east.setOpaque(false);
		east.add(right);
		add(east, BorderLayout.EAST);
	}

	private final JPanel east = new JPanel(new BorderLayout());
	private IconButton prev;
	private IconButton next;
	private Runnable onPrev;
	private Runnable onNext;

	/**
	 * "‹ 3 of 11 ›": arrows either side of the right text that step through a queue. Call once to add the arrows,
	 * then {@link #setPager} as the position changes.
	 */
	public BackHeader pager(Runnable onPrev, Runnable onNext)
	{
		this.onPrev = onPrev;
		this.onNext = onNext;
		prev = new IconButton(20, 24, 10);
		next = new IconButton(20, 24, 10);
		east.removeAll();
		east.setLayout(new java.awt.FlowLayout(java.awt.FlowLayout.RIGHT, 2, 0));
		east.add(prev);
		east.add(right);
		east.add(next);
		return this;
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
		prev.set(Glyph.BACK, hasPrev ? Theme.TEXT : Theme.FAINT, "Previous").onPress(hasPrev ? onPrev : null);
		next.set(Glyph.CHEVRON_RIGHT, hasNext ? Theme.TEXT : Theme.FAINT, "Next").onPress(hasNext ? onNext : null);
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
