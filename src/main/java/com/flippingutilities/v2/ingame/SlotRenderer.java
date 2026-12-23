package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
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
	/** What of the bar's height stays the game's own under the figure: how much is filled. */
	private static final int FILL = 2;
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

	/** The bar with the game's line around it, or null. */
	static Rectangle frame(Rectangle slot)
	{
		Rectangle b = bar(slot);
		return b == null ? null : new Rectangle(b.x - 1, b.y - 1, b.width + 2, b.height + 2);
	}

	/** The game's own title text ("Buy", "Sell"): 6 to 15 px below the slot's top, not quite the middle of its title. */
	private static Rectangle title(Rectangle slot)
	{
		return new Rectangle(slot.x, slot.y + 6, slot.width, 10);
	}

	/** Where Re-price is pressed. */
	static Rectangle reprice(Rectangle slot)
	{
		Rectangle b = frame(slot);
		return b == null ? null : new Rectangle(b.x + b.width - REPRICE_W, b.y, REPRICE_W, b.height);
	}

	static void head(Graphics2D g, Rectangle slot, SlotFace f, boolean armed, boolean hover)
	{
		Rectangle r = head(slot);
		Font font = FontManager.getRunescapeSmallFont();
		g.setFont(font);
		FontMetrics fm = g.getFontMetrics();
		// level with the game's own title
		int baseline = Letters.centred(font, title(slot));
		int y = Letters.beside(font, baseline, GLYPH);
		f.getGlyph().paint(g, r.x + 4, y + 1, GLYPH, Color.BLACK);
		f.getGlyph().paint(g, r.x + 3, y, GLYPH, f.getGlyphColor());
		String t = f.getCorner().getText();
		Palette.DARK.text(g, t, r.x + r.width - 3 - fm.stringWidth(t), baseline, f.getCorner().getColor());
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
		Font font = FontManager.getRunescapeSmallFont();
		g.setFont(font);
		FontMetrics fm = g.getFontMetrics();
		int w = Palette.width(fm, f.getFigure());
		if (w > 0)
		{
			int room = r.width - (f.isReprice() ? REPRICE_W : 0);
			// the figure on its own plate: the fill goes on in sight below it
			g.setColor(PLATE);
			g.fillRect(r.x, r.y, room, r.height - FILL);
			Palette.DARK.text(g, f.getFigure(), r.x + Math.max(3, (room - w) / 2), Letters.centred(font, r));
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
		g.drawString(label, r.x + (r.width - g.getFontMetrics().stringWidth(label)) / 2, Letters.centred(g.getFont(), r));
	}
}
