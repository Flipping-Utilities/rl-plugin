package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/** What the stock cost and what selling it now would make, side by side; under them what that leaves out. */
public final class HoldingTotal extends PressRow
{
	private static final int PAD = 6;
	private static final int LINE = 15;
	private static final int HEIGHT = 42;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		String cost;
		String gain;
		String roi;
		String tip;
		/** Lines under the figures. */
		@Builder.Default
		List<List<Seg>> notes = Collections.emptyList();
	}

	private Model model;

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			model = m;
			setToolTipText(m.tip);
			revalidate();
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
		if (model == null)
		{
			return "";
		}
		StringBuilder sb = new StringBuilder("Cost ").append(model.cost).append(", if sold now ").append(model.gain);
		sb.append(model.roi.isEmpty() ? "" : ", " + model.roi);
		for (List<Seg> line : model.notes)
		{
			sb.append(", ");
			line.forEach(s -> sb.append(s.getText()));
		}
		return sb.toString();
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT + (model == null || model.notes.isEmpty() ? 0 : LINE * model.notes.size() + 1));
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(Theme.CARD);
		g.fillRect(0, 0, w, h);
		if (model == null)
		{
			return;
		}
		int second = w * 45 / 100;
		Seg.of("Cost", Theme.DETAIL).paint(g, Theme.small(), PAD, 15);
		Seg.of("If sold now", Theme.DETAIL).paint(g, Theme.small(), second, 15);
		Seg.of(model.cost, Theme.TEXT).paint(g, Theme.bold(), PAD, 34);
		int x = Seg.of(model.gain, Theme.TEXT).paint(g, Theme.bold(), second, 34);
		Seg.of(model.roi, Theme.DETAIL).paint(g, Theme.small(), x + 6, 34);
		for (int i = 0; i < model.notes.size(); i++)
		{
			Txt.paintSegs(g, model.notes.get(i), Theme.small(), SwingConstants.LEFT, PAD, HEIGHT - 3 + i * LINE, w - 2 * PAD, LINE);
		}
	}
}
