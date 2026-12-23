package com.flippingutilities.v2.ingame;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Rectangle;

/** The plugin's buttons and price rows in the game: slabs of the interface's own stone, with a lit and a shaded edge. */
enum Stone
{
	BUTTON(0x483E32, 0x8E7F69, 0x2C251D),
	ROW(0x3E352A, 0x685C4B, 0x2A231B),
	HOVER(0x5E5142, 0xA5947A, 0x2C251D),
	/** Pressed in: the light comes from the other side. */
	PRESSED(0x2A231B, 0x17120D, 0x5E5142);

	/** What a button or a row is called: the orange of the game's own labels. */
	static final Color LABEL = new Color(0xFF, 0x98, 0x1F);
	/** The same on a slab the mouse is on. */
	static final Color LABEL_HOVER = new Color(0xFF, 0xC0, 0x70);
	/** The chosen row, the button that was pressed and the offer's own value: the colour the game has for its own values. */
	static final Color CHOSEN = new Color(0xFF, 0xB8, 0x3F);
	/** Around a chosen row. */
	static final Color FRAME = new Color(0xD9, 0xA8, 0x4A);
	private static final Color OUTLINE = new Color(0x17, 0x12, 0x0D);

	final Color fill;
	private final Color lit;
	private final Color shaded;

	Stone(int fill, int lit, int shaded)
	{
		this.fill = new Color(fill);
		this.lit = new Color(lit);
		this.shaded = new Color(shaded);
	}

	void paint(Graphics2D g, Rectangle r)
	{
		int right = r.x + r.width - 1;
		int bottom = r.y + r.height - 1;
		// a dark line around it, open at the corners
		g.setColor(OUTLINE);
		g.fillRect(r.x + 1, r.y, r.width - 2, r.height);
		g.fillRect(r.x, r.y + 1, r.width, r.height - 2);
		g.setColor(lit);
		g.fillRect(r.x + 1, r.y + 1, r.width - 2, r.height - 2);
		g.setColor(shaded);
		g.fillRect(r.x + 2, bottom - 1, r.width - 3, 1);
		g.fillRect(right - 1, r.y + 2, 1, r.height - 3);
		g.setColor(fill);
		g.fillRect(r.x + 2, r.y + 2, r.width - 4, r.height - 4);
	}

	static void frame(Graphics2D g, Rectangle r)
	{
		g.setColor(FRAME);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
	}
}
