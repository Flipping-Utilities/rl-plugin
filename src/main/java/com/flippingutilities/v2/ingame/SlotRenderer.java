package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.ui.components.Theme;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Stroke;
import net.runelite.client.ui.FontManager;

/**
 * Draws a {@link SlotFace} on a GE slot: in the slot's title, beside the game's "Buy" or "Sell", and on its progress bar. The
 * item and the game's own price stay clear. Pure drawing.
 */
final class SlotRenderer
{
	private static final int GLYPH = 12;
	private static final Color PLATE = new Color(0x20, 0x1B, 0x15);
	static final int REPRICE_W = 46;
	static final String REPRICE = "Re-price";
	static final String ARMED = "Ready";

	private SlotRenderer()
	{
	}

	/** The slot's title. */
	static Rectangle head(Rectangle slot)
	{
		return new Rectangle(slot.x + 3, slot.y + 3, slot.width - 6, 20);
	}

	/** The slot's progress bar, or null in a slot that isn't the game's usual size. */
	static Rectangle bar(Rectangle slot)
	{
		return slot.height < 100 ? null : new Rectangle(slot.x + 5, slot.y + 75, slot.width - 10, 13);
	}

	/** Where Re-price is pressed. */
	static Rectangle reprice(Rectangle slot)
	{
		Rectangle b = bar(slot);
		return b == null ? null : new Rectangle(b.x + b.width - REPRICE_W, b.y, REPRICE_W, b.height);
	}

	static void head(Graphics2D g, Rectangle slot, SlotFace f, boolean armed, boolean hover)
	{
		Rectangle r = head(slot);
		Color black = Color.BLACK;
		f.getGlyph().paint(g, r.x + 4, r.y + 5, GLYPH, black);
		f.getGlyph().paint(g, r.x + 3, r.y + 4, GLYPH, f.getGlyphColor());
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		String t = f.getCorner().getText();
		Palette.DARK.text(g, t, r.x + r.width - 3 - fm.stringWidth(t), r.y + 15, f.getCorner().getColor());
		if (armed)
		{
			// the next Modify offer fills the price in: a dashed frame inside the slot's own border
			Stroke s = g.getStroke();
			g.setColor(Theme.WARN);
			g.setStroke(new BasicStroke(2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 10f, new float[]{5f, 3f}, 0f));
			g.drawRect(r.x + 1, r.y + 1, r.width - 3, r.height - 2);
			g.setStroke(s);
		}
	}

	static void bar(Graphics2D g, Rectangle slot, SlotFace f, boolean armed, boolean hover)
	{
		Rectangle r = bar(slot);
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		int w = Palette.width(fm, f.getFigure());
		if (w > 0)
		{
			int room = r.width - (f.isReprice() ? REPRICE_W : 0);
			// the figure on its own plate: the fill goes on in sight below it
			g.setColor(PLATE);
			g.fillRect(r.x + 1, r.y + 1, room - 2, r.height - 4);
			Palette.DARK.text(g, f.getFigure(), r.x + Math.max(3, (room - w) / 2), r.y + 10);
		}
		if (f.isReprice())
		{
			button(g, reprice(slot), armed ? ARMED : REPRICE, armed, hover);
		}
	}

	private static void button(Graphics2D g, Rectangle r, String label, boolean armed, boolean hover)
	{
		g.setColor(armed ? Theme.WARN : hover ? StripRenderer.CHIP_BG_HOVER : StripRenderer.CHIP_BG);
		g.fillRect(r.x, r.y, r.width, r.height);
		g.setColor(Theme.WARN);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
		g.setColor(armed ? Color.BLACK : Theme.WARN);
		g.drawString(label, r.x + (r.width - g.getFontMetrics().stringWidth(label)) / 2, r.y + r.height - 2);
	}
}
