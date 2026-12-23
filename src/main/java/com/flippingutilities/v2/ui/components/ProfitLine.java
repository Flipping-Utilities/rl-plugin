package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import lombok.Builder;
import lombok.Value;

/** What one item or recipe made: its name over how it was sold; at the right the profit, with the return under it. */
public class ProfitLine extends PressRow
{
	private static final int HEIGHT = 27;
	private static final int TEXT_X = ItemIconBox.WIDTH + 3;
	private static final int END = 5;
	/** Baselines: the tails of the second line end with the row. */
	private static final int FIRST = 13;
	private static final int SECOND = 26;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		int itemId;
		String name;
		/** "3 flips", "recipe, 3 made". */
		String sold;
		String profit;
		Color profitColor;
		/** "1.4%", or empty when nothing with a cost was sold. */
		String roi;
		/** What there is no room for, for the tooltip and screen readers ("ROI 1.4%, after 1.62M tax"). */
		String more;
	}

	private final ItemIconBox icon;
	private Model model;

	public ProfitLine(ItemIcons icons)
	{
		icon = new ItemIconBox(icons);
		add(icon);
	}

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			model = m;
			icon.show(m.itemId);
			setToolTipText(m.name + ": " + m.more);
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
		return model == null ? "" : model.name + ", " + model.profit + ", " + model.sold + ", " + model.more;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	public void doLayout()
	{
		icon.setBounds(0, 0, ItemIconBox.WIDTH, getHeight());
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
		int x = endingAt(g, model.profit, model.profitColor, Theme.regular(), w - END, FIRST);
		ItemName.paint(g, model.name, TEXT_X, FIRST, x - TEXT_X - ItemName.GAP);
		endingAt(g, model.roi, Theme.DETAIL, Theme.small(), w - END, SECOND);
		Seg.of(model.sold, Theme.DETAIL).paint(g, Theme.small(), TEXT_X, SECOND);
	}

	/** Paints text that ends at {@code right}; returns where it starts. */
	private static int endingAt(Graphics2D g, String text, Color color, Font font, int right, int baseline)
	{
		int x = right - g.getFontMetrics(font).stringWidth(text);
		Seg.of(text, color).paint(g, font, x, baseline);
		return x;
	}
}
