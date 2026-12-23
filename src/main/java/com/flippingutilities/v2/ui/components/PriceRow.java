package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/**
 * A line of the item page's price table: what these prices are, with when or how many under it, then what one unit is
 * bought for, sold for and makes, in columns at the same place on every line. The headings are {@link Head}.
 */
public final class PriceRow extends PressRow
{
	/** From one column's right edge to the next: the widest price ("1.470B") and air. */
	private static final int PITCH = 53;
	private static final int PAD = 6;
	private static final int HEIGHT = 31;
	/** Baselines. */
	private static final int FIRST = 14;
	private static final int SECOND = 27;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		String name;
		Seg buy;
		Seg sell;
		Seg profit;
		/** Under the name and the first columns: "2m ago, 1.2K a day". */
		List<Seg> sub;
		/** Under the profit: what part of the price it is. */
		Seg roi;
		String tip;
	}

	private final boolean first;
	private Model model;

	/** @param first the prices of now: in bold and on a card, what you did yourself is on plain lines under it */
	public PriceRow(boolean first)
	{
		this.first = first;
	}

	public void set(Model m)
	{
		if (!Objects.equals(m, model))
		{
			model = m;
			setToolTipText(m.getTip());
			repaint();
		}
	}

	private static int right(int w, int column)
	{
		return w - PAD - (2 - column) * PITCH;
	}

	@Override
	public String accessibleText()
	{
		if (model == null)
		{
			return "";
		}
		StringBuilder sb = new StringBuilder(model.getName()).append(": buy ").append(model.getBuy().getText()).append(", sell ")
			.append(model.getSell().getText()).append(", profit each ").append(model.getProfit().getText()).append(", ");
		model.getSub().forEach(x -> sb.append(x.getText()));
		return sb.append(model.getRoi().getText().isEmpty() ? "" : ", " + model.getRoi().getText()).toString();
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, HEIGHT);
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() ? Theme.HOVER : first ? Theme.CARD : Theme.BG);
		g.fillRect(0, 0, w, h);
		if (model == null)
		{
			return;
		}
		Seg.of(model.getName(), Theme.TEXT).paint(g, Theme.small(), PAD, FIRST);
		int roi = right(w, 2) - Txt.width(g, Collections.singletonList(model.getRoi()), Theme.small());
		model.getRoi().paint(g, Theme.small(), roi, SECOND);
		Txt.paintSegs(g, model.getSub(), Theme.small(), SwingConstants.LEFT, PAD, SECOND - 11, roi - PAD - 5, 14);
		Font font = first ? Theme.bold() : Theme.regular();
		column(g, font, model.getBuy(), right(w, 0));
		column(g, font, model.getSell(), right(w, 1));
		column(g, font, model.getProfit(), right(w, 2));
	}

	private static void column(Graphics2D g, Font font, Seg s, int right)
	{
		s.paint(g, font, right - Txt.width(g, Collections.singletonList(s), font), FIRST);
	}

	/** The headings of the columns. */
	public static final class Head extends PressRow
	{
		private static final String[] NAMES = {"Buy", "Sell", "Profit"};

		public Head()
		{
			setToolTipText("For one: what it costs, sells for, and makes after tax");
		}

		@Override
		public String accessibleText()
		{
			return "Buy, sell, profit each after tax";
		}

		@Override
		public Dimension getPreferredSize()
		{
			return new Dimension(0, 13);
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			Color c = Theme.DETAIL;
			Seg.of("Per item", c).paint(g, Theme.small(), PAD, h - 3);
			for (int i = 0; i < NAMES.length; i++)
			{
				Txt.paintSegs(g, Collections.singletonList(Seg.of(NAMES[i], c)), Theme.small(), SwingConstants.RIGHT, right(w, i) - PITCH, 0, PITCH, h);
			}
		}
	}
}
