package com.flippingutilities.v2.ui.components;

import java.awt.GridLayout;
import javax.swing.JComponent;
import javax.swing.JPanel;

/** The item market block: a 2 x 2 grid of "label ...... value" cells (Buy / Sell, Margin / Vol). */
public class MetricGrid extends JPanel
{
	public MetricGrid()
	{
		super(new GridLayout(0, 2, 10, 2));
		setOpaque(false);
	}

	/** Adds one cell; values are right-aligned against the cell's edge. */
	public MetricGrid cell(String label, JComponent value)
	{
		add(Ui.row(Txt.small(label, Theme.LIGHT), null, value, 4));
		return this;
	}
}
