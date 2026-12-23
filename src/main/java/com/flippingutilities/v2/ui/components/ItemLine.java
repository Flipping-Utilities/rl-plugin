package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import java.util.Collections;
import java.util.List;
import javax.swing.SwingConstants;
import lombok.Builder;
import lombok.Value;

/**
 * An item in a list: its name over what there is to say about it, and at the right two figures. Without anything to say it is
 * a lower row with just the name.
 */
public class ItemLine extends PressRow
{
	private static final int HEIGHT = 28;
	private static final int LOW = 24;
	/** The edge of a chosen row; the picture stands clear of it. */
	private static final int EDGE = 2;
	private static final int TEXT_X = EDGE + ItemIconBox.WIDTH + 2;
	private static final int END = 5;
	/** What a name has at 225 px with a scroll bar. */
	private static final int NAME_W = 207 - TEXT_X - END;
	/** Baselines. */
	private static final int FIRST = 12;
	private static final int SECOND = 25;

	/** What is shown, already in words. */
	@Value
	@Builder(toBuilder = true)
	public static class Model
	{
		private static final Seg NOTHING = Seg.of("", Theme.DETAIL);

		int itemId;
		String name;
		/** Under the name. */
		@Builder.Default
		List<Seg> words = Collections.emptyList();
		/** Right of the name. */
		@Builder.Default
		Seg top = NOTHING;
		/** Right of the words. */
		@Builder.Default
		Seg bottom = NOTHING;
		/** The tooltip, or null. */
		String tip;
		/** What a screen reader says after the name. */
		@Builder.Default
		String spoken = "";
		/** Chosen: opened, or what Enter opens. */
		boolean on;
	}

	private final ItemIconBox icon;
	private Model model;

	public ItemLine(ItemIcons icons)
	{
		icon = new ItemIconBox(icons);
		add(icon);
	}

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			boolean taller = model == null || low(m) != low(model);
			model = m;
			icon.show(m.itemId);
			setToolTipText(m.tip);
			if (taller)
			{
				revalidate();
			}
			repaint();
		}
	}

	public Model model()
	{
		return model;
	}

	private static boolean low(Model m)
	{
		return m.words.isEmpty() && m.bottom.getText().isEmpty();
	}

	@Override
	public String accessibleText()
	{
		return model == null ? "" : model.name + (model.spoken.isEmpty() ? "" : ", " + model.spoken);
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, model != null && low(model) ? LOW : HEIGHT);
	}

	@Override
	public void doLayout()
	{
		icon.setBounds(EDGE, 0, ItemIconBox.WIDTH, getHeight());
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		if (model == null)
		{
			return;
		}
		g.setColor(isHover() ? Theme.HOVER : model.on ? Theme.CHIP_ON_BG : Theme.CARD);
		g.fillRect(0, 0, w, h);
		if (model.on)
		{
			g.setColor(Theme.SELECT);
			g.fillRect(0, 0, EDGE, h);
		}
		int first = low(model) ? 17 : FIRST;
		int x = endingAt(g, model.top, Theme.regular(), w - END, first);
		ItemName.paint(g, model.name, TEXT_X, first, x - TEXT_X - (model.top.getText().isEmpty() ? 0 : ItemName.GAP));
		int right = endingAt(g, model.bottom, Theme.small(), w - END, SECOND);
		Txt.paintSegs(g, model.words, Theme.small(), SwingConstants.LEFT, TEXT_X, SECOND - 12, right - TEXT_X - 4, 14);
	}

	/** Paints text that ends at {@code right}; returns where it starts. */
	private static int endingAt(Graphics2D g, Seg s, Font font, int right, int baseline)
	{
		int x = right - g.getFontMetrics(s.fontOr(font)).stringWidth(s.getText());
		s.paint(g, font, x, baseline);
		return x;
	}

	/** Where a name goes on under itself when it doesn't fit the narrowest sidebar, or its length. */
	public int breakOf(String name)
	{
		if (getFontMetrics(Theme.small()).stringWidth(name) <= NAME_W)
		{
			return name.length();
		}
		int at = name.length();
		while (at > 0 && getFontMetrics(Theme.regular()).stringWidth(name.substring(0, at)) > NAME_W)
		{
			at = name.lastIndexOf(' ', at - 1);
		}
		return at <= 0 ? name.length() : at;
	}
}
