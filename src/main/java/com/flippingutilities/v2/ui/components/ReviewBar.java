package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import javax.swing.JComponent;

/**
 * What stands beside the questions, pinned under them where the tabs have their bar: the sales from before 2.0, and the
 * answers already given. Each half opens its page; one that has nothing in it isn't there.
 */
public final class ReviewBar extends JComponent
{
	private static final int HEIGHT = 24;
	private static final int PAD = 8;

	/** One half: a title with an arrow; {@code note} stands after it when there is room. */
	private static final class Half extends PressRow
	{
		private final String note;
		private String title = "";

		Half(String note, Runnable open)
		{
			this.note = note;
			onPress(open);
		}

		void title(String title)
		{
			this.title = title;
			repaint();
		}

		@Override
		public String accessibleText()
		{
			return title + ", " + note;
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			if (isHover())
			{
				g.setColor(Theme.HOVER);
				g.fillRect(0, 0, w, h);
			}
			int x = Seg.of(title, Theme.TEXT).paint(g, Theme.small(), PAD, 16);
			String more = ", " + note;
			if (x + g.getFontMetrics(Theme.small()).stringWidth(more) + 16 <= w)
			{
				x = Seg.of(more, Theme.DETAIL).paint(g, Theme.small(), x, 16);
			}
			Glyph.CHEVRON_RIGHT.paint(g, x + 4, 7, 9, Theme.TEXT);
		}
	}

	private final Half older;
	private final Half answers;
	private boolean covered;

	public ReviewBar(Runnable openOlder, Runnable openAnswers)
	{
		older = new Half("optional", openOlder);
		answers = new Half("undo any", openAnswers);
		older.setVisible(false);
		answers.setVisible(false);
		add(older);
		add(answers);
		setVisible(false);
	}

	/** @param fromBefore "256 from before 2.0", or null for none; the same for {@code answered} ("Your 4 answers") */
	public void set(String fromBefore, String answered)
	{
		older.title(fromBefore == null ? "" : fromBefore);
		answers.title(answered == null ? "" : answered);
		older.setVisible(fromBefore != null);
		answers.setVisible(answered != null);
		setCovered(covered);
		revalidate();
		repaint();
	}

	/** Something else stands in its place for now. */
	public void setCovered(boolean covered)
	{
		this.covered = covered;
		setVisible(!covered && (older.isVisible() || answers.isVisible()));
	}

	public PressRow older()
	{
		return older;
	}

	public PressRow answers()
	{
		return answers;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	public void doLayout()
	{
		int w = getWidth();
		int split = !older.isVisible() ? 0 : !answers.isVisible() ? w : w / 2;
		older.setBounds(0, 1, split, HEIGHT - 1);
		answers.setBounds(split, 1, w - split, HEIGHT - 1);
	}

	@Override
	protected void paintComponent(Graphics g)
	{
		g.setColor(Theme.CARD);
		g.fillRect(0, 0, getWidth(), getHeight());
		g.setColor(Theme.RULE);
		g.fillRect(0, 0, getWidth(), 1);
		if (older.isVisible() && answers.isVisible())
		{
			g.fillRect(answers.getX(), 5, 1, HEIGHT - 9);
		}
	}
}
