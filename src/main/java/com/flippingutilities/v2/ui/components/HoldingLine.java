package com.flippingutilities.v2.ui.components;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingConstants;

/** What you hold of the item: how many and at what price, and under it the price that covers it. Pressing opens Holdings. */
public final class HoldingLine extends PressRow
{
	private static final int LINE = 14;

	private List<Seg> first = Collections.emptyList();
	private List<Seg> right = Collections.emptyList();
	private List<Seg> second = Collections.emptyList();

	/** @param second empty when there is nothing to add */
	public void set(List<Seg> first, List<Seg> right, List<Seg> second)
	{
		if (!first.equals(this.first) || !right.equals(this.right) || !second.equals(this.second))
		{
			this.first = first;
			this.right = right;
			this.second = second;
			revalidate();
			repaint();
		}
	}

	public String text()
	{
		StringBuilder sb = new StringBuilder();
		first.forEach(s -> sb.append(s.getText()));
		sb.append(right.isEmpty() ? "" : " | ");
		right.forEach(s -> sb.append(s.getText()));
		sb.append(second.isEmpty() ? "" : " | ");
		second.forEach(s -> sb.append(s.getText()));
		return sb.toString();
	}

	@Override
	public String accessibleText()
	{
		return text().replace(" | ", ", ") + ". Open Holdings";
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, second.isEmpty() ? 20 : 2 * LINE + 5);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
		g.fillRect(0, 0, w, h);
		int y = second.isEmpty() ? 3 : 2;
		int rightW = Txt.width(g, right, Theme.regular());
		Txt.paintSegs(g, right, Theme.regular(), SwingConstants.RIGHT, w - 6 - rightW, y, rightW, LINE);
		Txt.paintSegs(g, first, Theme.small(), SwingConstants.LEFT, 6, y, w - 18 - rightW, LINE);
		Txt.paintSegs(g, second, Theme.small(), SwingConstants.LEFT, 6, y + LINE, w - 12, LINE);
	}
}
