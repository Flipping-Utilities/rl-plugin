package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.Collections;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/** Many alike in one row: which ones, how many, what they are worth and a few names. It opens their page. */
public final class GroupLine extends PressRow
{
	private static final int HEIGHT = 47;
	private static final int PAD = 6;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		/** "Under 90 days". */
		String title;
		/** "25". */
		String count;
		/** "sold for 242M, worth 262M now". */
		String worth;
		/** "checking 12", "1 sure", or empty. */
		String state;
		/** "Prayer potion(4), Pegasian boots". */
		String names;
	}

	private Model model;

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			model = m;
			setToolTipText(m.names);
			repaint();
		}
	}

	public Model model()
	{
		return model;
	}

	@Override
	public String accessibleText()
	{
		return model == null ? "" : model.title + ", " + model.count + ", " + model.worth + (model.state.isEmpty() ? "" : ", " + model.state) + ". " + model.names;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (model == null)
		{
			return;
		}
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
		g.fillRect(0, 0, w, h);
		Glyph.CHEVRON_RIGHT.paint(g, w - 15, 4, 10, Theme.TEXT);
		FontMetrics regular = g.getFontMetrics(Theme.regular());
		Seg.of(model.count, Theme.TEXT).paint(g, Theme.regular(), w - 19 - regular.stringWidth(model.count), 14);
		Seg.of(model.title, Theme.TEXT).paint(g, Theme.regular(), PAD, 14);
		int stateW = g.getFontMetrics(Theme.small()).stringWidth(model.state);
		Seg.of(model.state, Theme.DETAIL).paint(g, Theme.small(), w - PAD - stateW, 28);
		line(g, model.worth, Theme.DETAIL, 28, w - 2 * PAD - (stateW == 0 ? 0 : stateW + 6));
		line(g, model.names, Theme.QUIET, 42, w - 2 * PAD);
	}

	private static void line(Graphics2D g, String text, Color color, int baseline, int width)
	{
		FontMetrics fm = g.getFontMetrics(Theme.small());
		Txt.paintSegs(g, Collections.singletonList(Seg.of(text, color)), Theme.small(), SwingConstants.LEFT, PAD, baseline - fm.getAscent(), width,
			fm.getAscent() + fm.getDescent());
	}
}
