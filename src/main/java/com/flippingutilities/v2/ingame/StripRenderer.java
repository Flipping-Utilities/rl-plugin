package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.uiutilities.CustomColors;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.List;
import net.runelite.client.ui.FontManager;

/** Draws the offer screen's chips and lines in the game's look. Pure drawing. */
public final class StripRenderer
{
	private static final Color PLATE = new Color(0x3E, 0x35, 0x29, 240);
	static final Color CHIP_BG = new Color(0x2B, 0x25, 0x1E);
	static final Color CHIP_BG_HOVER = new Color(0x4A, 0x40, 0x34);
	private static final Color CHIP_BORDER = new Color(0x5A, 0x4E, 0x40);
	/** The chosen chip's frame and the offer's own value, in the colour the game has for its own values. */
	private static final Color CHOSEN = new Color(0xFF, 0xB8, 0x3F);
	private static final Color LABEL = new Color(0xFF, 0x98, 0x1F);
	private static final Color KEY_BG = new Color(0xD8, 0xD0, 0xC0);

	private StripRenderer()
	{
	}

	static String valueText(Chip chip)
	{
		return UiFormat.exact(chip.getValue());
	}

	/** " 41m old" beside the name of a chip whose wiki price is old, or empty. */
	static String age(Chip chip, boolean room)
	{
		return chip.getAge() == null ? "" : " " + chip.getAge() + (room ? " old" : "");
	}

	/** A dark plate, so light text reads on the beige chatbox and on the transparent one. */
	static void plate(Graphics2D g, Rectangle r)
	{
		g.setColor(PLATE);
		g.fillRect(r.x, r.y, r.width, r.height);
	}

	/** @param current it is what the offer has now */
	static void chip(Graphics2D g, Rectangle r, Chip chip, boolean hover, boolean current)
	{
		boolean row = r.height < StripLayout.CHIP_H;
		g.setColor(hover ? CHIP_BG_HOVER : CHIP_BG);
		g.fillRect(r.x, r.y, r.width, r.height);
		g.setColor(chip.isPreselected() ? CHOSEN : CHIP_BORDER);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		String value = valueText(chip);
		int baseline = r.y + r.height - (row ? 2 : 4);
		int end = r.x + r.width - 4;
		Color valueColor = current ? CHOSEN : Color.WHITE;
		if (chip.getHotkey() != null)
		{
			String key = chip.getHotkey().label();
			int w = fm.stringWidth(key) + 5;
			g.setColor(KEY_BG);
			g.fillRect(end - w + 1, baseline - fm.getAscent() + 1, w, fm.getAscent());
			g.setColor(Color.BLACK);
			g.drawString(key, end - w + 4, baseline);
			end -= w + 4;
		}
		int nameEnd = row ? end - fm.stringWidth(value) - 6 : r.x + r.width - 4;
		int room = nameEnd - r.x - 4;
		boolean longAge = fm.stringWidth(chip.getLabel() + age(chip, true)) <= room;
		String name = fit(fm, chip.getLabel(), room - fm.stringWidth(age(chip, longAge)));
		int x = Palette.DARK.text(g, name, r.x + 4, row ? baseline : r.y + fm.getAscent() + 1, LABEL);
		Palette.DARK.text(g, age(chip, longAge), x, row ? baseline : r.y + fm.getAscent() + 1, Theme.WARN);
		if (row)
		{
			Palette.DARK.text(g, value, end - fm.stringWidth(value), baseline, valueColor);
		}
		else
		{
			Palette.DARK.text(g, fm.stringWidth(value) <= end - r.x - 4 ? value : UiFormat.price(chip.getValue()), r.x + 4, baseline, valueColor);
		}
	}

	/** The longest form that fits, in the middle of its room. */
	static void centred(Graphics2D g, List<List<Seg>> forms, Rectangle r)
	{
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		for (List<Seg> form : forms)
		{
			int w = Palette.width(fm, form);
			if (w <= r.width || form == forms.get(forms.size() - 1))
			{
				Palette.DARK.text(g, form, r.x + (r.width - w) / 2, r.y + (r.height + 9) / 2 + 1);
				return;
			}
		}
	}

	static void line(Graphics2D g, List<Seg> line, Rectangle r)
	{
		g.setFont(FontManager.getRunescapeSmallFont());
		Palette.DARK.text(g, line, r.x, r.y + 10);
	}

	/** The game's "Enter price" or "Enter quantity" button, where a chosen value waits to be filled in. */
	public static void highlight(Graphics2D g, Rectangle button)
	{
		g.setColor(CustomColors.BUTTON_HIGHLIGHT);
		g.fillRect(button.x, button.y, button.width, button.height);
		g.setColor(CustomColors.BUTTON_BORDER_HIGHLIGHT);
		g.drawRect(button.x, button.y, button.width, button.height);
	}

	static String fit(FontMetrics fm, String text, int width)
	{
		String t = text;
		while (t.length() > 1 && fm.stringWidth(t.equals(text) ? t : t + "…") > width)
		{
			t = t.substring(0, t.length() - 1);
		}
		return t.equals(text) ? t : t + "…";
	}
}
