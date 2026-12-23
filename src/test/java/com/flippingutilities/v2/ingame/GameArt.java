package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Shape;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;
import javax.imageio.ImageIO;
import net.runelite.client.ui.FontManager;

/**
 * The game's side of a render: sprites and text as the client draws them. The sprites come from a folder of
 * {@code <sprite id>_0.png} files outside the repository (they are the game's art); without one, flat shapes of the same
 * size stand in.
 */
final class GameArt
{
	static final Color ORANGE = new Color(0xFF, 0x98, 0x1F);
	static final Color YELLOW = new Color(0xFF, 0xB8, 0x3F);
	private static final Color EDGE = new Color(0x2A, 0x23, 0x1B);

	private final File dir;
	private final Map<String, BufferedImage> cache = new HashMap<>();

	/** @param dir the sprites' folder, or null */
	GameArt(File dir)
	{
		this.dir = dir;
	}

	boolean real()
	{
		return dir != null;
	}

	private BufferedImage sprite(String name)
	{
		if (!cache.containsKey(name))
		{
			File f = dir == null ? null : new File(dir, name + ".png");
			try
			{
				cache.put(name, f == null || !f.isFile() ? null : ImageIO.read(f));
			}
			catch (IOException e)
			{
				cache.put(name, null);
			}
		}
		return cache.get(name);
	}

	private BufferedImage resource(String path)
	{
		if (!cache.containsKey(path))
		{
			try (InputStream in = GameArt.class.getResourceAsStream(path))
			{
				cache.put(path, in == null ? null : ImageIO.read(in));
			}
			catch (IOException e)
			{
				cache.put(path, null);
			}
		}
		return cache.get(path);
	}

	/** A sprite repeated over a box, as the interfaces do. */
	void tile(Graphics2D g, int id, int x, int y, int w, int h, Color standIn)
	{
		tile(g, sprite(id + "_0"), x, y, w, h, standIn);
	}

	private static void tile(Graphics2D g, BufferedImage im, int x, int y, int w, int h, Color standIn)
	{
		if (im == null)
		{
			if (standIn != null)
			{
				g.setColor(standIn);
				g.fillRect(x, y, w, h);
			}
			return;
		}
		Shape clip = g.getClip();
		g.clipRect(x, y, w, h);
		for (int ty = y; ty < y + h; ty += im.getHeight())
		{
			for (int tx = x; tx < x + w; tx += im.getWidth())
			{
				g.drawImage(im, tx, ty, null);
			}
		}
		g.setClip(clip);
	}

	void stone(Graphics2D g, int x, int y, int w, int h)
	{
		tile(g, 297, x, y, w, h, new Color(0x49, 0x40, 0x34));
	}

	/** The window frame ("steelborder"). */
	void window(Graphics2D g, Rectangle r, String title)
	{
		int w = r.width;
		int h = r.height;
		Shape clip = g.getClip();
		g.clipRect(r.x, r.y, w, h);
		stone(g, r.x + 1, r.y + 1, w - 2, h - 2);
		tile(g, 172, r.x - 15, r.y + 30, 36, h - 60, null);
		tile(g, 315, r.x + w - 21, r.y + 30, 36, h - 60, null);
		tile(g, 314, r.x + 25, r.y - 15, w - 50, 36, null);
		tile(g, 173, r.x + 25, r.y + h - 21, w - 50, 36, null);
		tile(g, 310, r.x, r.y, 25, 30, null);
		tile(g, 311, r.x + w - 25, r.y, 25, 30, null);
		tile(g, 312, r.x, r.y + h - 30, 25, 30, null);
		tile(g, 313, r.x + w - 25, r.y + h - 30, 25, 30, null);
		tile(g, 2546, r.x + 5, r.y + 14, w - 10, 26, null);
		tile(g, 535, r.x + w - 29, r.y + 6, 26, 23, new Color(0x7A, 0x30, 0x20));
		g.setClip(clip);
		if (dir == null)
		{
			g.setColor(EDGE);
			g.drawRect(r.x, r.y, w - 1, h - 1);
			g.drawLine(r.x, r.y + 33, r.x + w - 1, r.y + 33);
		}
		centred(g, title, FontManager.getRunescapeBoldFont(), ORANGE, new Rectangle(r.x + 6, r.y + 6, w - 12, 24), true);
	}

	/**
	 * A box with the thin stone border.
	 *
	 * @param split where the line under its title is, 0 for none
	 * @param set   a colour of the plugin's own border sprites, or null for the game's
	 */
	void panel(Graphics2D g, Rectangle r, int split, String set)
	{
		int w = r.width;
		int h = r.height;
		Shape clip = g.getClip();
		g.clipRect(r.x, r.y, w, h);
		border(g, set, "top", 987, r.x + 16, r.y - 13, w - 32, 32);
		border(g, set, "bottom", 989, r.x + 16, r.y + h - 20, w - 32, 32);
		border(g, set, "left", 988, r.x - 14, r.y + 16, 32, h - 32);
		border(g, set, "right", 990, r.x + w - 20, r.y + 16, 32, h - 32);
		border(g, set, "corner_top_left", 991, r.x, r.y, 32, 32);
		border(g, set, "corner_top_right", 992, r.x + w - 32, r.y, 32, 32);
		border(g, set, "corner_bottom_left", 993, r.x, r.y + h - 32, 32, 32);
		border(g, set, "corner_bottom_right", 994, r.x + w - 32, r.y + h - 32, 32, 32);
		if (split > 0)
		{
			border(g, set, "horizontal", 995, r.x, r.y + split - 20, w, 32);
			border(g, set, "intersection_left", 996, r.x, r.y + split - 18, 32, 32);
			border(g, set, "intersection_right", 997, r.x + w - 32, r.y + split - 18, 32, 32);
		}
		g.setClip(clip);
		if (dir == null && set == null)
		{
			g.setColor(EDGE);
			g.drawRect(r.x, r.y, w - 1, h - 1);
			if (split > 0)
			{
				g.drawLine(r.x, r.y + split, r.x + w - 1, r.y + split);
			}
		}
	}

	private void border(Graphics2D g, String set, String name, int id, int x, int y, int w, int h)
	{
		tile(g, set == null ? sprite(id + "_0") : own(set, "border_offer_" + name + ".png"), x, y, w, h, null);
	}

	private static BufferedImage own(String border, String file)
	{
		return GeSpriteLoader.Border.valueOf(border).image(file);
	}

	/** The box behind an offer's item: the game's, or the plugin's in the slot's colour. */
	void itemBox(Graphics2D g, String set, int x, int y)
	{
		BufferedImage own = set == null ? null : own(set, "selected_item_box.png");
		tile(g, own == null ? sprite("1120_0") : own, x, y, 40, 36, new Color(0x2E, 0x28, 0x20));
	}

	void textBox(Graphics2D g, int x, int y, int w)
	{
		Color c = new Color(0x2E, 0x28, 0x20);
		tile(g, 1124, x + 4, y, w - 8, 20, c);
		tile(g, 1123, x, y, 4, 20, c);
		tile(g, 1125, x + w - 4, y, 4, 20, c);
	}

	/** The raised stone button (Confirm). */
	void button(Graphics2D g, Rectangle r)
	{
		int w = r.width;
		int h = r.height;
		stone(g, r.x + 1, r.y + 1, w - 2, h - 2);
		Color c = new Color(0x6A, 0x5F, 0x50);
		tile(g, 929, r.x, r.y, 9, 9, c);
		tile(g, 930, r.x + w - 9, r.y, 9, 9, c);
		tile(g, 931, r.x, r.y + h - 9, 9, 9, c);
		tile(g, 932, r.x + w - 9, r.y + h - 9, 9, 9, c);
		tile(g, 933, r.x, r.y + 9, 9, h - 18, c);
		tile(g, 934, r.x + 9, r.y, w - 18, 9, c);
		tile(g, 935, r.x + w - 9, r.y + 9, 9, h - 18, c);
		tile(g, 936, r.x + 9, r.y + h - 9, w - 18, 9, c);
	}

	void icon(Graphics2D g, int item, int x, int y)
	{
		BufferedImage im = resource("/v2/icons/" + item + ".png");
		if (im != null)
		{
			g.drawImage(im, x + (36 - im.getWidth()) / 2, y + (32 - im.getHeight()) / 2, null);
		}
	}

	/** Text centred in a box, the way a widget does it. */
	static void centred(Graphics2D g, String s, Font f, Color c, Rectangle r, boolean shadow)
	{
		FontMetrics fm = g.getFontMetrics(f);
		text(g, s, f, c, r.x + (r.width - width(fm, s)) / 2, baseline(f, r), shadow);
	}

	/** The baseline of one line of text vertically centred in a box. */
	static int baseline(Font f, Rectangle r)
	{
		int ink = f == FontManager.getRunescapeSmallFont() ? 10 : 11;
		return r.y + (r.height + ink) / 2;
	}

	/** Text with the game's colour tags; returns the x after it. */
	static int text(Graphics2D g, String s, Font f, Color base, int x, int y, boolean shadow)
	{
		g.setFont(f);
		FontMetrics fm = g.getFontMetrics();
		Color c = base;
		int i = 0;
		while (i < s.length())
		{
			int open = s.indexOf('<', i);
			int close = open < 0 ? -1 : s.indexOf('>', open);
			String run = close < 0 ? s.substring(i) : s.substring(i, open);
			if (!run.isEmpty())
			{
				if (shadow)
				{
					g.setColor(Color.BLACK);
					g.drawString(run, x + 1, y + 1);
				}
				g.setColor(c);
				g.drawString(run, x, y);
				x += fm.stringWidth(run);
			}
			if (close < 0)
			{
				break;
			}
			String tag = s.substring(open + 1, close);
			c = tag.startsWith("col=") ? new Color(Integer.parseInt(tag.substring(4), 16)) : tag.equals("/col") ? base : c;
			i = close + 1;
		}
		return x;
	}

	static int width(FontMetrics fm, String s)
	{
		return fm.stringWidth(s.replaceAll("<[^>]*>", ""));
	}
}
