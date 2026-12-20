package com.flippingutilities.v2.ingame;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import lombok.Value;
import net.runelite.client.ui.FontManager;

/**
 * The slot tooltip, anchored to the slot instead of the cursor: under the slot (above it when there is no room
 * below), clamped inside the canvas, lines wrapped at {@link #MAX_TEXT_W}. Anchoring under the slot keeps the slot's
 * own Re-price tag and progress visible while the tooltip explains them, and clamping keeps long lines on screen.
 */
public final class SlotTooltip
{
	static final int MAX_TEXT_W = 320;
	static final int PAD = 6;
	static final int LINE_H = 16;
	static final int GAP = 4;
	static final Color BG = new Color(0x10, 0x10, 0x10, 245);
	static final Color EDGE = new Color(0x5A, 0x4E, 0x40);

	@Value
	public static class Layout
	{
		Rectangle box;
		/** Wrapped lines with their colour; the first one is the title (bold). */
		List<SlotTooltipText.Line> lines;
		/** How many of the wrapped lines belong to the title. */
		int titleLines;
	}

	private SlotTooltip()
	{
	}

	/**
	 * @param slot   the slot's bounds
	 * @param canvas the canvas bounds the tooltip must stay inside
	 */
	public static Layout layout(Graphics2D g, List<SlotTooltipText.Line> lines, Rectangle slot, Rectangle canvas)
	{
		Font bold = FontManager.getRunescapeBoldFont();
		Font regular = FontManager.getRunescapeFont();
		List<SlotTooltipText.Line> wrapped = new ArrayList<>();
		int w = 0;
		int titleLines = 0;
		for (int i = 0; i < lines.size(); i++)
		{
			FontMetrics fm = g.getFontMetrics(i == 0 ? bold : regular);
			for (String part : wrap(fm, lines.get(i).getText(), MAX_TEXT_W))
			{
				wrapped.add(new SlotTooltipText.Line(part, lines.get(i).getColor()));
				w = Math.max(w, fm.stringWidth(part));
				if (i == 0)
				{
					titleLines++;
				}
			}
		}
		int width = w + 2 * PAD;
		int height = PAD + wrapped.size() * LINE_H + 2;
		int x = slot.x;
		int y = slot.y + slot.height + GAP;
		if (y + height > canvas.y + canvas.height)
		{
			y = slot.y - GAP - height; // no room below: above the slot
		}
		x = Math.max(canvas.x + 2, Math.min(x, canvas.x + canvas.width - width - 2));
		y = Math.max(canvas.y + 2, Math.min(y, canvas.y + canvas.height - height - 2));
		return new Layout(new Rectangle(x, y, width, height), wrapped, titleLines);
	}

	/** The first line in bold, the rest regular; every line keeps its colour (dark surface, shadowed). */
	public static void paint(Graphics2D g, Layout l)
	{
		Rectangle b = l.getBox();
		g.setColor(BG);
		g.fillRect(b.x, b.y, b.width, b.height);
		g.setColor(EDGE);
		g.drawRect(b.x, b.y, b.width - 1, b.height - 1);
		int baseline = b.y + LINE_H;
		Font bold = FontManager.getRunescapeBoldFont();
		Font regular = FontManager.getRunescapeFont();
		for (int i = 0; i < l.getLines().size(); i++)
		{
			SlotTooltipText.Line line = l.getLines().get(i);
			g.setFont(i < l.getTitleLines() ? bold : regular);
			StripRenderer.shadowText(g, line.getText(), b.x + PAD, baseline, line.getColor());
			baseline += LINE_H;
		}
	}

	/** Word wrap; a single word wider than the box is kept whole (item names are short). */
	static List<String> wrap(FontMetrics fm, String text, int width)
	{
		List<String> out = new ArrayList<>();
		StringBuilder line = new StringBuilder();
		for (String word : text.split(" "))
		{
			String next = line.length() == 0 ? word : line + " " + word;
			if (line.length() > 0 && fm.stringWidth(next) > width)
			{
				out.add(line.toString());
				line = new StringBuilder(word);
			}
			else
			{
				line = new StringBuilder(next);
			}
		}
		out.add(line.toString());
		return out;
	}
}
