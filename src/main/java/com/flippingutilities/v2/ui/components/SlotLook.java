package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.model.SlotState;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import javax.swing.Icon;
import lombok.Getter;

/**
 * How the state of an offer looks, everywhere it is shown: the slot's border and the box behind its item, the shapes in
 * the slots, the session box and the sidebar, and the state's own words. To change a colour, change it here.
 * <p>
 * Each state has its own shape, so colour is never the only cue, and the colours stay apart for red-green colour blindness
 * (SlotLookTest). They are the hues of 1.x, toned down to sit with the game's browns. Money keeps its own green and red
 * ({@link Theme#GAIN}, {@link Theme#LOSS}): an amount never takes the colour of a state.
 */
@Getter
public enum SlotLook
{
	/** The wiki price moved past the offer. */
	OUTBID(0xA8483A, 0xE9AA9A,
		"...XXXXX...",
		"...XXXXX...",
		"...XXXXX...",
		"...XXXXX...",
		"XXXXXXXXXXX",
		".XXXXXXXXX.",
		"..XXXXXXX..",
		"...XXXXX...",
		"....XXX....",
		".....X....."),
	/** Between the two wiki prices. */
	COMPETITIVE(0x4F74AC, 0xA3BEE0,
		"XXXXXXXXXXX",
		"XXXXXXXXXXX",
		"XXXXXXXXXXX",
		"...........",
		"...........",
		"XXXXXXXXXXX",
		"XXXXXXXXXXX",
		"XXXXXXXXXXX"),
	/** Past both wiki prices, to the player's cost. */
	OVERCUT(0x6E9E4A, 0xB4D294,
		".....X.....",
		"....XXX....",
		"...XXXXX...",
		"..XXXXXXX..",
		".XXXXXXXXX.",
		"XXXXXXXXXXX",
		"...XXXXX...",
		"...XXXXX...",
		"...XXXXX...",
		"...XXXXX..."),
	/** Nothing filled for a while. */
	IDLE(0xA79ABE, 0xCFC4DE,
		"...XXXX....",
		".XXXXX.....",
		".XXXX......",
		"XXXX.......",
		"XXXX.......",
		"XXXX......X",
		"XXXXX....XX",
		".XXXXXXXXX.",
		".XXXXXXXXX.",
		"...XXXXX..."),
	/** Finished, waiting to be collected. */
	DONE(0xD9B75E, 0xE8CF8C,
		".........XX",
		"........XXX",
		".......XXXX",
		"XX....XXXX.",
		"XXX..XXXX..",
		"XXXXXXXX...",
		".XXXXXX....",
		"..XXXX.....",
		"...XX......"),
	/** No wiki price to judge it by; the slot keeps the game's border. */
	UNKNOWN(0x9C948A, 0xC8C8C8,
		"..XXXXX..",
		".XXXXXXX.",
		".XX...XXX",
		".......XX",
		".....XXXX",
		"....XXXX.",
		"....XX...",
		".........",
		"....XX...",
		"....XX...");

	/** Every shape fits a square of this size. */
	public static final int SIZE = 13;
	private static final int OUTLINE = 0xFF17120D;

	/** Borders, stripes and shapes. */
	private final Color color;
	/** The state's words: the same hue, light enough to read on the plugin's dark plates. */
	private final Color text;
	private final BufferedImage image;

	SlotLook(int color, int text, String... rows)
	{
		this.color = new Color(color);
		this.text = new Color(text);
		image = draw(this.color, rows);
	}

	/** @param state of an offer: an empty slot has no look */
	public static SlotLook of(SlotState state)
	{
		switch (state)
		{
			case OUTBID:
				return OUTBID;
			case COMPETITIVE:
				return COMPETITIVE;
			case OVERCUT:
				return OVERCUT;
			case IDLE:
				return IDLE;
			case DONE:
				return DONE;
			default:
				return UNKNOWN;
		}
	}

	/** The shape in the middle of a {@link #SIZE} square at (x, y); an odd pixel goes above, as {@code Letters.beside} counts on. */
	public void paint(Graphics2D g, int x, int y)
	{
		g.drawImage(image, x + (SIZE - image.getWidth()) / 2, y + (SIZE - image.getHeight() + 1) / 2, null);
	}

	public Icon icon()
	{
		return new Icon()
		{
			@Override
			public void paintIcon(Component c, Graphics g, int x, int y)
			{
				paint((Graphics2D) g, x, y);
			}

			@Override
			public int getIconWidth()
			{
				return SIZE;
			}

			@Override
			public int getIconHeight()
			{
				return SIZE;
			}
		};
	}

	public static Color mix(Color a, Color b, double part)
	{
		return new Color(mix(a.getRed(), b.getRed(), part), mix(a.getGreen(), b.getGreen(), part), mix(a.getBlue(), b.getBlue(), part));
	}

	private static int mix(int a, int b, double part)
	{
		return (int) Math.round(a + (b - a) * part);
	}

	/** Pixel art from its shape: lit from the top left, shaded at the bottom right, a dark line around it. */
	private static BufferedImage draw(Color c, String... rows)
	{
		int[] shades = {mix(c, Color.WHITE, 0.6).getRGB(), mix(c, Color.WHITE, 0.3).getRGB(), mix(c, Color.WHITE, 0.08).getRGB(),
			mix(c, Color.BLACK, 0.32).getRGB(), mix(c, Color.BLACK, 0.55).getRGB()};
		BufferedImage im = new BufferedImage(rows[0].length() + 2, rows.length + 2, BufferedImage.TYPE_INT_ARGB);
		for (int y = 0; y < im.getHeight(); y++)
		{
			for (int x = 0; x < im.getWidth(); x++)
			{
				boolean left = in(rows, x - 2, y - 1);
				boolean above = in(rows, x - 1, y - 2);
				boolean right = in(rows, x, y - 1);
				boolean below = in(rows, x - 1, y);
				if (!in(rows, x - 1, y - 1))
				{
					im.setRGB(x, y, left || above || right || below ? OUTLINE : 0);
					continue;
				}
				boolean lit = !left || !above;
				boolean dark = !right || !below;
				int shade = !left && !above && !dark ? 0 : !right && !below && !lit ? 4 : lit && !dark ? 1 : dark && !lit ? 3 : 2;
				im.setRGB(x, y, shades[shade]);
			}
		}
		return im;
	}

	private static boolean in(String[] rows, int x, int y)
	{
		return y >= 0 && y < rows.length && x >= 0 && x < rows[y].length() && rows[y].charAt(x) == 'X';
	}
}
