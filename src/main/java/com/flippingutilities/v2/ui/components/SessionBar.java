package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.accessibility.AccessibleContext;
import javax.swing.JComponent;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/**
 * How it is going, pinned under the lists like a status bar: the session with its rate, and today, each over the words
 * that say where it comes from ("+1.62M" over "3 flips in 2h59, +544K/h"; today over "all sessions"). Sales left out of
 * the figures are a link to them.
 */
public class SessionBar extends JComponent
{
	private static final int PAD = 8;
	public static final int HEIGHT = 29;
	private static final int SECOND = 17;

	/** What is shown, already formatted. */
	@Value
	@Builder
	public static class Model
	{
		/** Whose session, when all accounts show together; else null. */
		String player;
		String session;
		Color sessionColor;
		/** "+544K/h", or empty before a minute of play. */
		String rate;
		/** "3 flips in 2h59". */
		String from;
		/** Sales left out ("2 not counted"), or null. */
		String missing;
		String today;
		Color todayColor;
		/** What today covers: "all sessions", "all accounts". */
		String all;
		String tip;
	}

	/** "2 not counted": amber, and a link when there is a place to sort them out. */
	private final class Missing extends PressRow
	{
		private boolean link;

		@Override
		public void onPress(Runnable action)
		{
			super.onPress(action);
			link = action != null;
		}

		@Override
		public String accessibleText()
		{
			return model.missing == null ? "" : model.missing + ": sales without their buy";
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			if (model.missing == null)
			{
				return;
			}
			int textW = g.getFontMetrics(Theme.small()).stringWidth(model.missing);
			text(g, Seg.of(model.missing, Theme.WARN), 2, SECOND - getY());
			if (link)
			{
				g.setColor(Theme.WARN);
				g.fillRect(2, SECOND - getY() + 10, textW - 1, 1);
			}
		}
	}

	private Model model = Model.builder().session("—").sessionColor(Theme.DIM).rate("").from("reading…").all("all sessions")
		.today("—").todayColor(Theme.DIM).build();
	private final Missing missing = new Missing();

	public SessionBar()
	{
		setToolTipText(""); // registers for tooltips; the text comes from getToolTipText
		add(missing);
		missing.setVisible(false);
	}

	public void set(Model m, Runnable openMissing)
	{
		if (!m.equals(model))
		{
			model = m;
			missing.setVisible(m.missing != null);
			missing.onPress(m.missing == null ? null : openMissing);
			missing.setToolTipText(m.missing == null ? null : "Sales whose buy is missing. Click to sort them out");
			revalidate();
			repaint();
		}
	}

	public String text()
	{
		return "Session " + (model.player == null ? "" : "on " + model.player + " ") + model.session + ", " + model.from + (model.rate.isEmpty() ? "" : ", " + model.rate)
			+ (model.missing == null ? "" : ", " + model.missing) + "; today " + model.today + (model.player == null ? "" : ", " + model.all);
	}

	/** The link to the sales left out (tests). */
	public PressRow missing()
	{
		return missing;
	}

	@Override
	public String getToolTipText(MouseEvent e)
	{
		return model.tip;
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					return text();
				}
			};
		}
		return accessibleContext;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	public void doLayout()
	{
		FontMetrics fm = getFontMetrics(Theme.small());
		int w = model.missing == null ? 0 : fm.stringWidth(model.missing) + 4;
		missing.setBounds(PAD + fm.stringWidth(model.from) + fm.stringWidth(rate()) + 6, HEIGHT - 15, w, 15);
	}

	private String rate()
	{
		return model.rate.isEmpty() ? "" : "  " + model.rate;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int w = getWidth();
			g.setColor(Theme.CARD);
			g.fillRect(0, 0, w, getHeight());
			g.setColor(Theme.RULE);
			g.fillRect(0, 0, w, 1);
			List<Seg> today = Arrays.asList(Seg.of("Today ", Theme.DETAIL, Theme.small()), Seg.of(model.today, model.todayColor));
			int todayW = Txt.width(g, today, Theme.regular());
			paint(g, today, w - PAD - todayW);
			List<Seg> session = null;
			// "Session on Novitas", or only the name where that doesn't fit
			for (String label : model.player == null ? new String[]{"Session "} : new String[]{"Session on " + model.player + " ", model.player + " "})
			{
				session = Arrays.asList(Seg.of(label, Theme.DETAIL, Theme.small()), Seg.of(model.session, model.sessionColor));
				if (Txt.width(g, session, Theme.regular()) <= w - 2 * PAD - todayW - 6)
				{
					break;
				}
			}
			paint(g, session, PAD);

			int x = PAD + text(g, Seg.of(model.from, Theme.DETAIL), PAD, SECOND);
			x += text(g, Seg.of(rate(), model.sessionColor), x, SECOND);
			x = missing.isVisible() ? missing.getX() + missing.getWidth() : x;
			int allW = g.getFontMetrics(Theme.small()).stringWidth(model.all);
			if (x + 6 <= w - PAD - allW)
			{
				text(g, Seg.of(model.all, Theme.DETAIL), w - PAD - allW, SECOND);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private static void paint(Graphics2D g, List<Seg> line, int x)
	{
		for (Seg s : line)
		{
			x = s.paint(g, Theme.regular(), x, 15);
		}
	}

	private static int text(Graphics2D g, Seg s, int x, int y)
	{
		int w = g.getFontMetrics(Theme.small()).stringWidth(s.getText());
		Txt.paintSegs(g, Collections.singletonList(s), Theme.small(), SwingConstants.LEFT, x, y, w + 1, 12);
		return w;
	}
}
