package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Graphics2D;
import lombok.Builder;
import lombok.Value;

/**
 * A watched item as a line of a table. Under the name, in columns at the same place on every row: how many you can still
 * buy (in words, so it needs no heading) and when that starts over, both from the left; how much trades and the margin,
 * both ending under their headings. At least {@link #GAP} pixels keep the columns apart. What you hold
 * and how old the price is stand at the end of the name line; the star is its own button.
 */
public class WatchLine extends PressRow
{
	private static final int STAR_W = 22;
	private static final int TEXT_X = ItemIconBox.WIDTH + 3;
	/** Where "3h40" with its arrow starts: after the longest limit ("9.6K left"). */
	private static final int RESET_X = TEXT_X + 47;
	private static final int GAP = 8;
	/** Below this width the margin takes the small font, so the columns keep their distance. */
	private static final int NARROW = 220;
	/** From the right edge of the row to the end of the margin: the star's room. */
	private static final int MARGIN_RIGHT = 22;
	private static final int HEIGHT = 27;
	/** Baselines. */
	private static final int FIRST = 13;
	private static final int SECOND = 28;

	/** What is shown, already in words. */
	@Value
	@Builder
	public static class Model
	{
		int itemId;
		String name;
		/** "held 4", or empty. */
		String held;
		/** "9h old" when the price is, or empty. */
		String age;
		String volume;
		Seg margin;
		/** "6 left", "limit hit", "limit 8" when untouched or unknown. */
		Seg left;
		/** Until the limit starts over, or null when no window runs. */
		String reset;
		/** Can't be bought now: volume and margin stand back; when the limit starts over doesn't. */
		boolean out;
		boolean starred;
		String tip;
	}

	/** How far from the right edge of a row this wide the margin column ends. */
	public static int marginRight(int width)
	{
		return MARGIN_RIGHT;
	}

	/** The same for the volume: left of the widest margin. */
	public static int volumeRight(int width)
	{
		return MARGIN_RIGHT + (width < NARROW ? 38 : 42) + GAP;
	}

	private final ItemIconBox icon;
	private final IconButton star = new IconButton(STAR_W, HEIGHT, 13);
	private Model model;

	public WatchLine(ItemIcons icons)
	{
		icon = new ItemIconBox(icons);
		add(icon);
		add(star);
	}

	/** Null hides the star (nothing to save it to). */
	public void onStar(Runnable toggle)
	{
		star.onPress(toggle);
		star.setVisible(toggle != null);
	}

	public IconButton star()
	{
		return star;
	}

	public void set(Model m)
	{
		if (!m.equals(model))
		{
			model = m;
			icon.show(m.itemId);
			star.set(m.starred ? Glyph.STAR : Glyph.STAR_OUTLINE, m.starred ? Theme.STAR : Theme.STAR_OFF,
				(m.starred ? "Unstar " : "Star ") + m.name);
			setToolTipText(m.tip);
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
		return model.name + (model.held.isEmpty() ? "" : ", " + model.held) + ", margin " + model.margin.getText()
			+ (model.age.isEmpty() ? "" : " from a price " + model.age) + ", " + model.volume + " traded in 24 hours, "
			+ model.left.getText() + (model.reset == null ? "" : ", starts over in " + model.reset);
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
		star.setBounds(getWidth() - STAR_W, 0, STAR_W, getHeight());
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
		int marginEnd = w - MARGIN_RIGHT;
		int x = marginEnd;
		x = endingAt(g, model.age, Theme.WARN, Theme.small(), x, FIRST);
		x = endingAt(g, model.held, Theme.DETAIL, Theme.small(), x - (x == marginEnd ? 0 : 6), FIRST);
		ItemName.paint(g, model.name, TEXT_X, FIRST, x - TEXT_X - (x == marginEnd ? 0 : ItemName.GAP));

		Color numbers = model.out ? Theme.QUIET : Theme.DETAIL;
		model.left.paint(g, Theme.small(), TEXT_X, SECOND);
		if (model.reset != null)
		{
			Glyph.RESET.paint(g, RESET_X, SECOND - 11, 9, Theme.DETAIL);
			Seg.of(model.reset, Theme.DETAIL).paint(g, Theme.small(), RESET_X + 11, SECOND);
		}
		endingAt(g, model.volume, numbers, Theme.small(), w - volumeRight(w), SECOND);
		endingAt(g, model.margin.getText(), model.margin.getColor(), w < NARROW ? Theme.small() : Theme.regular(), marginEnd, SECOND);
	}

	/** Paints text that ends at {@code right}; returns where it starts. */
	private static int endingAt(Graphics2D g, String text, Color color, Font font, int right, int baseline)
	{
		if (text.isEmpty())
		{
			return right;
		}
		int w = g.getFontMetrics(font).stringWidth(text);
		Seg.of(text, color).paint(g, font, right - w, baseline);
		return right - w;
	}
}
