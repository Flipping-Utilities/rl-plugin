package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.MoveTarget;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.border.Border;
import net.runelite.client.ui.ColorScheme;
import net.runelite.client.ui.FontManager;

/**
 * Colours, fonts and spacing of the 2.0 sidebar, from the approved mockups (ux/mockups/rl.css, itself taken from
 * RuneLite's {@link ColorScheme} and the plugin's CustomColors). One place, so every screen matches.
 */
public final class Theme
{
	public static final Color BG = ColorScheme.DARK_GRAY_COLOR;            // #282828
	public static final Color CARD = ColorScheme.DARKER_GRAY_COLOR;        // #1e1e1e
	public static final Color CARD2 = new Color(0x20, 0x20, 0x20);
	public static final Color CARD_EXPANDED = new Color(0x23, 0x23, 0x23);
	public static final Color DEEP = new Color(0x1b, 0x1b, 0x1b);
	public static final Color HOVER = ColorScheme.DARKER_GRAY_HOVER_COLOR; // #3c3c3c
	public static final Color EDGE = new Color(0x19, 0x19, 0x19);
	public static final Color RULE = new Color(0x3a, 0x3a, 0x3a);
	public static final Color MID = ColorScheme.MEDIUM_GRAY_COLOR;
	public static final Color LIGHT = ColorScheme.LIGHT_GRAY_COLOR;        // #a5a5a5
	public static final Color TEXT = new Color(0xdc, 0xdc, 0xdc);
	/** Secondary text. MUTED and DIM pass WCAG AA (4.5:1) for small text on BG and CARD. */
	public static final Color MUTED = new Color(0x9a, 0x9a, 0x9a);
	public static final Color DIM = new Color(0x9a, 0x9a, 0x9a);
	/** Placeholders and disabled controls only (exempt from contrast rules), never for information. */
	public static final Color FAINT = new Color(0x55, 0x55, 0x55);
	public static final Color GREEN = ColorScheme.GRAND_EXCHANGE_PRICE;    // #6ee16e
	public static final Color YELLOW = ColorScheme.GRAND_EXCHANGE_ALCH;    // #f0cf7b
	public static final Color RED = new Color(0xff, 0x63, 0x47);           // CustomColors.TOMATO
	public static final Color ORANGE = ColorScheme.BRAND_ORANGE;           // #dc8a00
	public static final Color CYAN = new Color(0x00, 0xc8, 0xff);
	public static final Color GOLD = new Color(0xff, 0xd7, 0x00);
	public static final Color STAR = new Color(0xff, 0xc5, 0x00);
	public static final Color ALCH = new Color(0xca, 0xb9, 0x99);
	public static final Color MERCH = new Color(0xc3, 0x9b, 0xff);
	public static final Color PERSONAL = new Color(0x7f, 0xb2, 0xff);
	public static final Color GONE = new Color(0xb0, 0x60, 0x60);
	public static final Color SELL_SIDE = new Color(0xff, 0xb3, 0x6b);
	public static final Color SELL_SIDE_EDGE = new Color(0x7a, 0x55, 0x30);
	public static final Color BUY_SIDE_EDGE = new Color(0x3c, 0x6b, 0x3c);
	public static final Color OUTBID_EDGE = new Color(0x6b, 0x2c, 0x2c);

	public static final Color POS_BG = new Color(0x1f, 0x2a, 0x1f);
	public static final Color POS_EDGE = new Color(0x35, 0x5a, 0x35);
	public static final Color FIX_BG = new Color(0x2d, 0x24, 0x20);
	public static final Color FIX_EDGE = new Color(0x6b, 0x3a, 0x2c);
	public static final Color INFO_BG = new Color(0x1e, 0x27, 0x33);
	public static final Color INFO_EDGE = new Color(0x35, 0x54, 0x6a);
	public static final Color BANNER_BG = new Color(0x3b, 0x34, 0x24);
	public static final Color BANNER_EDGE = new Color(0x6b, 0x5a, 0x2c);
	public static final Color TOAST_BG = new Color(0x2f, 0x3b, 0x2a);
	public static final Color TOAST_EDGE = new Color(0x4f, 0x7a, 0x38);
	public static final Color PRIMARY_BG = new Color(0x3a, 0x5a, 0x2a);
	public static final Color WARN_BG = new Color(0x5a, 0x2a, 0x2a);
	public static final Color WARN_EDGE = new Color(0x7a, 0x38, 0x38);
	public static final Color GHOST_EDGE = new Color(0x44, 0x44, 0x44);
	public static final Color CHIP_EDGE = new Color(0x55, 0x55, 0x55);
	public static final Color CHIP_TEXT = new Color(0xb4, 0xb4, 0xb4);
	public static final Color CHIP_ON_BG = new Color(0x46, 0x46, 0x46);
	public static final Color CHART_BG = new Color(0x0e, 0x0e, 0x0e);
	public static final Color CHART_EDGE = new Color(0x33, 0x33, 0x33);
	public static final Color FOCUS = GOLD;

	// ---- colour roles: one meaning per colour --------------------------------------------------------------------
	/** Static labels ("At cost", "Bought in"): grey, so the eye goes to the values. AA on BG and CARD. */
	public static final Color LABEL = LIGHT;
	/** Values and titles. */
	public static final Color VALUE = TEXT;
	/** Selected / focused: the brand orange, as an underline, outline or edge only. */
	public static final Color SELECT = ORANGE;
	/** Needs attention (idle slot, stale price, long-held, waiting for you): amber, and only for that. */
	public static final Color WARN = YELLOW;
	/** Text links and text buttons: light text with an underline (no hue, so they never read as a warning). */
	public static final Color LINK = TEXT;
	public static final Color LINK_HOVER = Color.WHITE;

	/** Content padding inside the panel (rl.css .content). */
	public static final int PAD = 6;
	/** Vertical gap between blocks. */
	public static final int GAP = 4;
	/** Item rows: 30 px (slots, watchlist), 28 px (profit items). */
	public static final int ROW_H = 30;

	private Theme()
	{
	}

	/** The RuneScape small font (body text). */
	public static Font small()
	{
		return FontManager.getRunescapeSmallFont();
	}

	/** The RuneScape font (names, headings, big numbers). */
	public static Font regular()
	{
		return FontManager.getRunescapeFont();
	}

	public static Font bold()
	{
		return FontManager.getRunescapeBoldFont();
	}

	/** Profit colour: green gain, red loss, light grey zero / unknown (the sign carries the meaning too). */
	public static Color profit(Long value)
	{
		if (value == null || value == 0)
		{
			return LIGHT;
		}
		return value > 0 ? GREEN : RED;
	}

	public static Color kind(HistoryKind kind)
	{
		switch (kind)
		{
			case FLIP:
				return GREEN;
			case REVERSE:
				return CYAN;
			case RECIPE:
				return ORANGE;
			case MISSING_BUY:
				return RED;
			case HOLDING:
				return YELLOW;
			case INVEST:
				return MERCH;
			case KEPT:
				return PERSONAL;
			case GONE:
				return GONE;
			case ALCH:
				return ALCH;
			case USED:
			default:
				return LIGHT;
		}
	}

	public static Color type(MoveTarget type)
	{
		switch (type)
		{
			case FLIP:
				return GREEN;
			case INVEST:
				return MERCH;
			case KEPT:
				return PERSONAL;
			case USED:
			default:
				return LIGHT;
		}
	}

	/** Colour for a {Name} marker in rich text. */
	public static Color marker(String name)
	{
		for (MoveTarget t : MoveTarget.values())
		{
			if (t.label.equalsIgnoreCase(name))
			{
				return type(t);
			}
		}
		return GOLD;
	}

	public static Border box(Color edge, int padV, int padH)
	{
		return BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(edge),
			BorderFactory.createEmptyBorder(padV, padH, padV, padH));
	}

	public static Border pad(int top, int left, int bottom, int right)
	{
		return BorderFactory.createEmptyBorder(top, left, bottom, right);
	}

	/** Text hints for the bitmap-style RuneScape fonts (crisp, no antialiasing) and smooth shapes. */
	public static void hints(Graphics2D g)
	{
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
	}

	public static <T extends JComponent> T opaque(T c, Color bg)
	{
		c.setOpaque(true);
		c.setBackground(bg);
		return c;
	}
}
