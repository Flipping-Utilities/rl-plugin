package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/**
 * What isn't in the profit yet, pinned under the list where the Trade tab has its session: the stock in hand at cost, and
 * the sales that wait for an answer. Each half opens its page.
 */
public class StillOutBar extends JComponent
{
	private static final int PAD = 8;
	/** As tall as the session bar: the tabs end at the same line. */
	private static final int HEIGHT = SessionBar.HEIGHT;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		/** "52.1M", or null when nothing is held. */
		String holding;
		/** "+836K if sold". */
		String holdingNote;
		/** "2 to review", or null when there never was a sale to review. */
		String review;
		/** "sold for 12.1M in all" (of any day, not of the period), or empty. */
		String reviewNote;
		boolean waiting;
	}

	/** One half: a title with an arrow, over small words. */
	private static final class Half extends PressRow
	{
		private Glyph glyph;
		private List<Seg> title = Collections.emptyList();
		private String note = "";

		Half(Runnable open)
		{
			onPress(open);
		}

		void show(Glyph glyph, List<Seg> title, String note)
		{
			this.glyph = glyph;
			this.title = title;
			this.note = note;
			repaint();
		}

		@Override
		public String accessibleText()
		{
			StringBuilder sb = new StringBuilder();
			title.forEach(s -> sb.append(s.getText()));
			return sb + (note.isEmpty() ? "" : ", " + note);
		}

		int width()
		{
			int w = 0;
			for (Seg s : title)
			{
				w += getFontMetrics(s.fontOr(Theme.regular())).stringWidth(s.getText());
			}
			FontMetrics small = getFontMetrics(Theme.small());
			return 2 * PAD + Math.max(w + 14 + (glyph == null ? 0 : 12), small.stringWidth(note));
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			if (isHover())
			{
				g.setColor(Theme.HOVER);
				g.fillRect(0, 1, w, h - 1);
			}
			int x = PAD;
			if (glyph != null)
			{
				glyph.paint(g, x - 2, 4, 11, Theme.WARN);
				x += 10;
			}
			// alone in its half the title stands in the middle
			int baseline = note.isEmpty() ? 20 : 15;
			for (Seg s : title)
			{
				x = s.paint(g, Theme.regular(), x, baseline);
			}
			Glyph.CHEVRON_RIGHT.paint(g, x + 4, baseline - 9, 9, Theme.TEXT);
			Txt.paintSegs(g, Collections.singletonList(Seg.of(note, Theme.DETAIL)), Theme.small(), SwingConstants.LEFT, PAD, 17, w - PAD, 12);
		}
	}

	private final Half holding;
	private final Half review;
	private Model model;
	private boolean covered;

	public StillOutBar(Runnable openHoldings, Runnable openReview)
	{
		holding = new Half(openHoldings);
		review = new Half(openReview);
		holding.setToolTipText("What you hold, at what you paid, and what selling it now would make (an estimate)");
		add(holding);
		add(review);
		setVisible(false);
	}

	public void set(Model m)
	{
		if (m.equals(model))
		{
			return;
		}
		model = m;
		if (m.holding != null)
		{
			holding.show(null, Arrays.asList(Seg.of("Holding ", Theme.DETAIL, Theme.small()), Seg.of(m.holding, Theme.TEXT)), m.holdingNote);
		}
		if (m.review != null)
		{
			review.show(m.waiting ? Glyph.ALERT : null, Collections.singletonList(Seg.of(m.review, m.waiting ? Theme.WARN : Theme.DETAIL)), m.reviewNote);
			review.setToolTipText(m.waiting ? "Sales of any day whose profit we can't know yet" : "Your answers");
		}
		holding.setVisible(m.holding != null);
		review.setVisible(m.review != null);
		setVisible(!covered && any());
		revalidate();
		repaint();
	}

	/** Something else stands in its place for now. */
	public void setCovered(boolean covered)
	{
		this.covered = covered;
		setVisible(!covered && any());
	}

	private boolean any()
	{
		return model != null && (model.holding != null || model.review != null);
	}

	public Model model()
	{
		return model;
	}

	/** Opens Holdings (tests). */
	public PressRow holding()
	{
		return holding;
	}

	/** Opens the sales to review (tests). */
	public PressRow review()
	{
		return review;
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
		int right = !review.isVisible() ? 0 : !holding.isVisible() ? w : Math.min(Math.max(review.width(), w * 2 / 5), w - holding.width());
		holding.setBounds(0, 1, w - right, HEIGHT - 1);
		review.setBounds(w - right, 1, right, HEIGHT - 1);
	}

	@Override
	protected void paintComponent(Graphics g)
	{
		g.setColor(Theme.CARD);
		g.fillRect(0, 0, getWidth(), getHeight());
		g.setColor(Theme.RULE);
		g.fillRect(0, 0, getWidth(), 1);
		if (review.isVisible() && holding.isVisible())
		{
			g.fillRect(review.getX(), 5, 1, HEIGHT - 9);
		}
	}
}
