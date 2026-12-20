package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveFormat;
import net.runelite.client.ui.FontManager;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.List;

/**
 * Draws the offer setup strip (chips, outcome line, market line) in the game's look. Pure drawing on a
 * {@link Graphics2D}: the overlay and the offscreen renders share it.
 */
public final class StripRenderer
{
	static final Color PANEL_BG = new Color(0x3E, 0x35, 0x29, 235);
	static final Color PANEL_BORDER = new Color(0x2A, 0x23, 0x1B);
	static final Color CHIP_BG = new Color(0x2B, 0x25, 0x1E);
	static final Color CHIP_BG_HOVER = new Color(0x4A, 0x40, 0x34);
	static final Color CHIP_BORDER = new Color(0x5A, 0x4E, 0x40);
	static final Color CHIP_SELECTED = new Color(0xFF, 0xB8, 0x3F);
	static final Color LABEL = new Color(0xFF, 0x98, 0x1F);
	static final Color VALUE = Color.WHITE;
	/** Disabled chips: still 4.5:1 on CHIP_BG, so "no data" is readable. */
	static final Color DISABLED = new Color(0xA0, 0x98, 0x88);
	static final Color BADGE_BG = new Color(0xD8, 0xD0, 0xC0);
	static final Color BADGE_TEXT = Color.BLACK;
	public static final Color PROFIT = new Color(0x2E, 0xD0, 0x3C);
	public static final Color LOSS = new Color(0xFF, 0x44, 0x44);
	static final Color MUTED = new Color(0xB0, 0xA8, 0x98);

	private StripRenderer()
	{
	}

	/** Text shown as a chip's value: exact gp/quantity, or "no data". */
	public static String valueText(Chip chip)
	{
		return chip.getValue() == null ? "no data" : LiveFormat.exact(chip.getValue());
	}

	public static void render(Graphics2D g, StripLayout.Placement placement, List<Chip> chips, ChipResolver.Outcome outcome,
							  String marketLine, String hints, Point mouse)
	{
		Font labelFont = FontManager.getRunescapeSmallFont();
		Font valueFont = FontManager.getRunescapeSmallFont();

		for (Rectangle bg : placement.getBackgrounds())
		{
			g.setColor(PANEL_BG);
			g.fillRect(bg.x, bg.y, bg.width, bg.height);
		}

		List<Rectangle> rects = placement.getChips();
		for (int i = 0; i < rects.size() && i < chips.size(); i++)
		{
			drawChip(g, rects.get(i), chips.get(i), mouse != null && rects.get(i).contains(mouse), labelFont, valueFont);
		}

		if (placement.getMarket() != null && (marketLine != null || hints != null))
		{
			Rectangle r = placement.getMarket();
			g.setFont(labelFont);
			FontMetrics fm = g.getFontMetrics();
			int baseline = r.y + fm.getAscent();
			int end = r.x;
			if (marketLine != null)
			{
				end = shadowText(g, marketLine, r.x, baseline, MUTED);
			}
			if (hints != null)
			{
				int hx = r.x + r.width - fm.stringWidth(hints);
				if (hx > end + 12)
				{
					shadowText(g, hints, hx, baseline, MUTED);
				}
				hints = null;
			}
		}

		if (placement.getOutcome() != null && (outcome != null || hints != null))
		{
			Rectangle r = placement.getOutcome();
			g.setFont(labelFont);
			FontMetrics fm = g.getFontMetrics();
			int baseline = r.y + (r.height + fm.getAscent()) / 2 - 1;
			int x = r.x;
			if (outcome != null && placement.getMarket() == null)
			{
				// panel: the outcome shares the game's total-price bar; give it its own plate, right-aligned, so it
				// reads as a separate box well clear of the game's total
				outcome = fitOutcome(fm, outcome, r.width);
				int w = Math.min(r.width, outcomeWidth(fm, outcome));
				x = r.x + r.width - w;
				g.setColor(PANEL_BG);
				g.fillRect(x - 4, r.y, w + 6, r.height);
				g.setColor(CHIP_BORDER);
				g.drawRect(x - 4, r.y, w + 5, r.height - 1);
			}
			if (outcome != null)
			{
				x = drawOutcome(g, outcome, x, baseline, r.x + r.width);
			}
			if (hints != null)
			{
				int w = fm.stringWidth(hints);
				int hx = r.x + r.width - w;
				if (hx > x + 12)
				{
					shadowText(g, hints, hx, baseline, MUTED);
				}
			}
		}
	}

	/**
	 * The longest form of the outcome that fits {@code maxW} on the panel's plate, so it never runs past its box:
	 * the full line, then without the tail, then "Profit +511,600" (the offer's own fields already show qty and
	 * price), then the amount abbreviated ("Profit +511.6K").
	 */
	static ChipResolver.Outcome fitOutcome(FontMetrics fm, ChipResolver.Outcome o, int maxW)
	{
		if (outcomeWidth(fm, o) <= maxW)
		{
			return o;
		}
		ChipResolver.Outcome noTail = new ChipResolver.Outcome(o.getLead(), o.getAmount(), o.getSign(), null, o.getProfit());
		if (outcomeWidth(fm, noTail) <= maxW || o.getAmount() == null)
		{
			return noTail;
		}
		String word = o.getProfit() != null ? "Profit" : "Total";
		ChipResolver.Outcome shortLead = new ChipResolver.Outcome(word, o.getAmount(), o.getSign(), null, o.getProfit());
		if (outcomeWidth(fm, shortLead) <= maxW || o.getProfit() == null)
		{
			return shortLead;
		}
		String compact = (o.getProfit() > 0 ? "+" : "") + LiveFormat.gp(o.getProfit());
		return new ChipResolver.Outcome(word, compact, o.getSign(), null, o.getProfit());
	}

	static int outcomeWidth(FontMetrics fm, ChipResolver.Outcome o)
	{
		int w = fm.stringWidth(o.getLead());
		if (o.getAmount() != null)
		{
			w += fm.stringWidth(" = ") + fm.stringWidth(o.getAmount());
		}
		if (o.getTail() != null)
		{
			w += fm.stringWidth(o.getTail());
		}
		return w;
	}

	static int drawOutcome(Graphics2D g, ChipResolver.Outcome o, int x, int baseline, int maxX)
	{
		FontMetrics fm = g.getFontMetrics();
		x = shadowText(g, o.getLead(), x, baseline, VALUE);
		if (o.getAmount() != null)
		{
			x = shadowText(g, " = ", x, baseline, VALUE);
			x = shadowText(g, o.getAmount(), x, baseline, o.getSign() > 0 ? PROFIT : o.getSign() < 0 ? LOSS : VALUE);
		}
		if (o.getTail() != null)
		{
			String tail = o.getTail();
			while (!tail.isEmpty() && x + fm.stringWidth(tail) > maxX)
			{
				int cut = tail.lastIndexOf(" ");
				tail = cut <= 0 ? "" : tail.substring(0, cut);
			}
			x = shadowText(g, tail, x, baseline, MUTED);
		}
		return x;
	}

	static void drawChip(Graphics2D g, Rectangle r, Chip chip, boolean hover, Font labelFont, Font valueFont)
	{
		boolean enabled = chip.enabled();
		g.setColor(hover && enabled ? CHIP_BG_HOVER : CHIP_BG);
		g.fillRect(r.x, r.y, r.width, r.height);
		g.setColor(chip.isPreselected() && enabled ? CHIP_SELECTED : CHIP_BORDER);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
		if (chip.isPreselected() && enabled)
		{
			g.drawRect(r.x + 1, r.y + 1, r.width - 3, r.height - 3);
		}

		g.setFont(labelFont);
		FontMetrics lfm = g.getFontMetrics();
		String label = fit(lfm, chip.getLabel(), r.width - 8);
		int lx = r.x + 4;
		int lb = r.y + lfm.getAscent() + 1;
		shadowText(g, label, lx, lb, enabled ? LABEL : DISABLED);

		g.setFont(valueFont);
		FontMetrics vfm = g.getFontMetrics();
		int baseline = r.y + r.height - 4;
		int badgeW = 0;
		// every key is the same badge (no underlined letters: they read as stray underlines); the market row says
		// what the badges do
		if (chip.getHotkey() != null)
		{
			String key = chip.getHotkey().label();
			badgeW = vfm.stringWidth(key) + 5;
			int bx = r.x + r.width - badgeW - 3;
			int by = baseline - vfm.getAscent() + 1;
			g.setColor(enabled ? BADGE_BG : DISABLED);
			g.fillRect(bx, by, badgeW, vfm.getAscent());
			g.setColor(BADGE_TEXT);
			g.drawString(key, bx + 3, baseline);
		}
		shadowText(g, fit(vfm, valueText(chip), r.width - 8 - badgeW), r.x + 4, baseline, enabled ? VALUE : DISABLED);
	}

	static String fit(FontMetrics fm, String text, int width)
	{
		if (fm.stringWidth(text) <= width)
		{
			return text;
		}
		String t = text;
		while (t.length() > 1 && fm.stringWidth(t + "…") > width)
		{
			t = t.substring(0, t.length() - 1);
		}
		return t + "…";
	}

	static int shadowText(Graphics2D g, String text, int x, int baseline, Color color)
	{
		g.setColor(Color.BLACK);
		g.drawString(text, x + 1, baseline + 1);
		g.setColor(color);
		g.drawString(text, x, baseline);
		return x + g.getFontMetrics().stringWidth(text);
	}

	/**
	 * "Press U, P or T to fill": what the key badges on the chips do, said once for the row (the first {@code max}
	 * enabled chips with a key), or null when no chip has one.
	 */
	public static String hints(List<Chip> chips, int max)
	{
		List<String> keys = new java.util.ArrayList<>();
		for (Chip c : chips)
		{
			if (c.getHotkey() != null && c.enabled() && keys.size() < max)
			{
				keys.add(c.getHotkey().label());
			}
		}
		if (keys.isEmpty())
		{
			return null;
		}
		String last = keys.remove(keys.size() - 1);
		return "Press " + (keys.isEmpty() ? last : String.join(", ", keys) + " or " + last) + " to fill";
	}
}
