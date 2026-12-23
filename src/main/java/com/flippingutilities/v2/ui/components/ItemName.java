package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;

/**
 * An item's name in the room it has: the small font first, then an ellipsis. What stands in brackets at the end is kept
 * whole: it makes another item at another price ("Scythe of vi… (uncharged)", "Saradomin br…(4)"). The tooltip of the row
 * has the name in full.
 */
final class ItemName
{
	private static final Color COLOR = Theme.TEXT;

	private ItemName()
	{
	}

	/** Free pixels before what stands right of a name, and how many of them a name may take rather than be cut. */
	static final int GAP = 6;
	private static final int GIVE = 3;

	/** Returns the x after the name. */
	static int paint(Graphics2D g, String name, int x, int baseline, int width)
	{
		if (width(g, name, Theme.regular()) <= width)
		{
			return Seg.of(name, COLOR).paint(g, Theme.regular(), x, baseline);
		}
		if (!fits(g, name, width) && fits(g, name, width + GIVE))
		{
			width += GIVE;
		}
		int brackets = name.endsWith(")") ? name.lastIndexOf('(') : -1;
		int tailAt = brackets <= 0 ? name.length() : name.charAt(brackets - 1) == ' ' ? brackets - 1 : brackets;
		String tail = name.substring(tailAt);
		String shown = name;
		for (int end = tailAt - 1; end > 0 && width(g, shown, Theme.small()) > width; end--)
		{
			shown = name.substring(0, end).trim() + "…" + tail;
		}
		return Seg.of(shown, COLOR).paint(g, Theme.small(), x, baseline);
	}

	/** Whether the whole name fits, in the small font at worst. */
	static boolean fits(Graphics2D g, String name, int width)
	{
		return width(g, name, Theme.small()) <= width;
	}

	private static int width(Graphics2D g, String s, Font f)
	{
		return g.getFontMetrics(f).stringWidth(s);
	}
}
