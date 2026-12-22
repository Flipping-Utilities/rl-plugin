package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.ArrayList;
import java.util.List;
import lombok.Value;

/**
 * A run of text with its own colour/font, painted by {@link Txt} and {@link WrapText}. "->" inside text is drawn as an
 * arrow (the RuneScape fonts have none). {@link #rich} turns "{Kept}" markers into coloured runs.
 */
@Value
public class Seg
{
	static final String ARROW = "->";
	static final int ARROW_W = 11;

	String text;
	Color color;
	/** Null = the component's font. */
	Font font;
	boolean strike;

	public static Seg of(String text, Color color)
	{
		return new Seg(text, color, null, false);
	}

	public static Seg of(String text, Color color, Font font)
	{
		return new Seg(text, color, font, false);
	}

	public static Seg struck(String text, Color color)
	{
		return new Seg(text, color, null, true);
	}

	public Seg withText(String text)
	{
		return new Seg(text, color, font, strike);
	}

	/** Parses "{Name}" markers: the name is drawn in its type colour (Kept blue, Investments purple…). */
	public static List<Seg> rich(String text, Color base)
	{
		List<Seg> out = new ArrayList<>();
		if (text == null)
		{
			return out;
		}
		int i = 0;
		while (i < text.length())
		{
			int open = text.indexOf('{', i);
			int close = open < 0 ? -1 : text.indexOf('}', open);
			if (open < 0 || close < 0)
			{
				out.add(of(text.substring(i), base));
				break;
			}
			if (open > i)
			{
				out.add(of(text.substring(i, open), base));
			}
			String name = text.substring(open + 1, close);
			out.add(of(name, Theme.marker(name)));
			i = close + 1;
		}
		return out;
	}

	/** Strips "{...}" markers (tooltips, tests). */
	public static String plain(String text)
	{
		return text == null ? "" : text.replace("{", "").replace("}", "");
	}

	Font fontOr(Font fallback)
	{
		return font == null ? fallback : font;
	}

	/** Width of a run, arrows included. */
	static int width(Graphics2D g, String text, Font font)
	{
		FontMetrics fm = g.getFontMetrics(font);
		int w = 0;
		int i = 0;
		while (true)
		{
			int a = text.indexOf(ARROW, i);
			if (a < 0)
			{
				return w + fm.stringWidth(text.substring(i));
			}
			w += fm.stringWidth(text.substring(i, a)) + ARROW_W;
			i = a + ARROW.length();
		}
	}

	/** Paints this run at a baseline, returns the x after it. For painted rows, where two sizes share a line. */
	int paint(Graphics2D g, Font font, int x, int baseline)
	{
		return paint(g, text, fontOr(font), color, strike, x, baseline);
	}

	/** Paints a run at baseline y, returns the x after it. */
	static int paint(Graphics2D g, String text, Font font, Color color, boolean strike, int x, int baseline)
	{
		g.setFont(font);
		g.setColor(color);
		FontMetrics fm = g.getFontMetrics(font);
		int start = x;
		int i = 0;
		while (true)
		{
			int a = text.indexOf(ARROW, i);
			String part = a < 0 ? text.substring(i) : text.substring(i, a);
			g.drawString(part, x, baseline);
			x += fm.stringWidth(part);
			if (a < 0)
			{
				break;
			}
			int mid = baseline - fm.getAscent() / 2 + 1;
			Glyph.ARROW.paint(g, x, mid - 5, 10, color);
			x += ARROW_W;
			i = a + ARROW.length();
		}
		if (strike)
		{
			int y = baseline - fm.getAscent() / 2 + 1;
			g.drawLine(start, y, x - 1, y);
		}
		return x;
	}
}
