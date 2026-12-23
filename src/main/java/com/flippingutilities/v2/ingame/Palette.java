package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.List;
import net.runelite.api.Client;
import net.runelite.api.gameval.VarbitID;

/**
 * Text colours by surface. The overlays draw on two kinds of background: dark (the HUD, the strip's plates, the GE
 * window, the transparent chatbox) and the beige of the opaque chatbox and GE search. Bright green and light red read
 * on the first and fail on the second (about 1.2-2:1), so beige surfaces use OSRS's own chat colours instead. Every
 * colour here passes WCAG AA (4.5:1) on its surface. Pick one with {@link #forBackground} or {@link #chatbox} so a new
 * overlay can't use the wrong set.
 */
public enum Palette
{
	/** Dark surfaces: HUD, strip plates, transparent chatbox. The sidebar's colours; text gets a black drop shadow. */
	DARK(Theme.GAIN, Theme.LOSS, Color.WHITE, Theme.DETAIL, Theme.WARN, true),
	/** Beige surfaces: opaque chatbox, GE search results. OSRS chat colours, no shadow. */
	LIGHT(new Color(0x00, 0x4E, 0x00), new Color(0x80, 0x00, 0x00), Color.BLACK, new Color(0x5A, 0x50, 0x40), new Color(0x6E, 0x40, 0x00), false);

	public final Color profit;
	public final Color loss;
	public final Color text;
	public final Color muted;
	/** Needs a look (missing buy): amber on dark, dark amber on beige. Never money. */
	public final Color warn;
	/** Dark surfaces get the game's 1 px black shadow; on beige it only smudges dark text. */
	public final boolean shadow;

	Palette(Color profit, Color loss, Color text, Color muted, Color warn, boolean shadow)
	{
		this.warn = warn;
		this.profit = profit;
		this.loss = loss;
		this.text = text;
		this.muted = muted;
		this.shadow = shadow;
	}

	/** Green for a gain, red for a loss, the text colour for zero. */
	public Color signed(long value)
	{
		return value > 0 ? profit : value < 0 ? loss : text;
	}

	/** LIGHT on light backgrounds (relative luminance above 0.4), else DARK. */
	public static Palette forBackground(Color bg)
	{
		return luminance(bg) > 0.4 ? LIGHT : DARK;
	}

	/**
	 * The chatbox's palette: it is beige unless the client is resizable with "Transparent chatbox" on (the same test
	 * RuneLite uses to pick opaque/transparent chat colours). Client thread only.
	 */
	public static Palette chatbox(Client client)
	{
		try
		{
			return client != null && client.isResized() && client.getVarbitValue(VarbitID.CHATBOX_TRANSPARENCY) == 1 ? DARK : LIGHT;
		}
		catch (RuntimeException e)
		{
			return LIGHT;
		}
	}

	/** Draws text in this palette's style (shadowed on dark surfaces); returns the x after it. */
	public int text(Graphics2D g, String s, int x, int baseline, Color color)
	{
		if (shadow)
		{
			g.setColor(Color.BLACK);
			g.drawString(s, x + 1, baseline + 1);
		}
		g.setColor(color);
		g.drawString(s, x, baseline);
		return x + g.getFontMetrics().stringWidth(s);
	}

	/** Runs of text with their colours, one after the other; returns the x after them. */
	public int text(Graphics2D g, List<Seg> segs, int x, int baseline)
	{
		for (Seg s : segs)
		{
			x = text(g, s.getText(), x, baseline, s.getColor());
		}
		return x;
	}

	static int width(FontMetrics fm, List<Seg> segs)
	{
		int w = 0;
		for (Seg s : segs)
		{
			w += fm.stringWidth(s.getText());
		}
		return w;
	}

	static double luminance(Color c)
	{
		return 0.2126 * channel(c.getRed()) + 0.7152 * channel(c.getGreen()) + 0.0722 * channel(c.getBlue());
	}

	private static double channel(int v)
	{
		double c = v / 255.0;
		return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
	}

	/** WCAG contrast ratio between two colours (tests). */
	static double contrast(Color a, Color b)
	{
		double la = luminance(a);
		double lb = luminance(b);
		return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
	}
}
