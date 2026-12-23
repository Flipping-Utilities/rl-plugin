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
	/** Grey for headings and quiet values: a step above RuneLite's #a5a5a5 so the small font stays crisp. */
	public static final Color LIGHT = new Color(0xb0, 0xb0, 0xb0);
	public static final Color TEXT = new Color(0xdc, 0xdc, 0xdc);
	/** Secondary text (sub-lines, labels, captions): about 7:1 on BG and CARD, so the small font stays legible. */
	public static final Color MUTED = new Color(0xb8, 0xb8, 0xb8);
	public static final Color DIM = MUTED;
	/** Small print the player reads at a glance next to the game (offers, watchlist, session): a step above MUTED. */
	public static final Color DETAIL = new Color(0xc8, 0xc8, 0xc8);
	/** A number that doesn't count right now (the margin of an item you can't buy): stands back, still 6:1 on a card. */
	public static final Color QUIET = new Color(0x9c, 0x9c, 0x9c);
	/** Placeholders and disabled controls only (exempt from contrast rules), never for information. */
	public static final Color FAINT = new Color(0x55, 0x55, 0x55);
	public static final Color GREEN = ColorScheme.GRAND_EXCHANGE_PRICE;    // #6ee16e
	public static final Color YELLOW = ColorScheme.GRAND_EXCHANGE_ALCH;    // #f0cf7b
	public static final Color RED = new Color(0xff, 0x63, 0x47);           // CustomColors.TOMATO
	public static final Color ORANGE = ColorScheme.BRAND_ORANGE;           // #dc8a00
	/** Information and links (the one blue). */
	public static final Color BLUE = new Color(0x7f, 0xb2, 0xff);
	/** Retired hues, kept as aliases of their role so nothing outside the roles can bring them back. */
	public static final Color CYAN = BLUE;
	public static final Color GOLD = ORANGE;
	/** The watchlist star: neutral (a star is a shape, not a state). */
	public static final Color STAR = TEXT;
	/** The outline of a star you can press. */
	public static final Color STAR_OFF = new Color(0xa0, 0xa0, 0xa0);
	public static final Color ALCH = new Color(0xca, 0xb9, 0x99);
	public static final Color MERCH = new Color(0xc3, 0x9b, 0xff);
	public static final Color PERSONAL = BLUE;
	public static final Color GONE = new Color(0xb0, 0x60, 0x60);
	public static final Color SELL_SIDE = new Color(0xff, 0xb3, 0x6b);
	public static final Color SELL_SIDE_EDGE = new Color(0x7a, 0x55, 0x30);
	public static final Color BUY_SIDE_EDGE = new Color(0x3c, 0x6b, 0x3c);
	public static final Color OUTBID_EDGE = new Color(0x6b, 0x2c, 0x2c);

	/** Neutral summary card (was green-tinted: a card is never tinted by its money, only the number is coloured). */
	public static final Color POS_BG = new Color(0x23, 0x23, 0x23);
	public static final Color POS_EDGE = new Color(0x40, 0x40, 0x40);
	/** "Needs your answer" card (missing buy fix): the attention amber, dark. */
	public static final Color FIX_BG = new Color(0x3b, 0x34, 0x24);
	public static final Color FIX_EDGE = new Color(0x6b, 0x5a, 0x2c);
	public static final Color INFO_BG = new Color(0x1e, 0x27, 0x33);
	public static final Color INFO_EDGE = new Color(0x35, 0x54, 0x6a);
	public static final Color BANNER_BG = new Color(0x3b, 0x34, 0x24);
	public static final Color BANNER_EDGE = new Color(0x6b, 0x5a, 0x2c);
	/** Toasts are neutral: "done" is a state, not money. */
	public static final Color TOAST_BG = new Color(0x30, 0x30, 0x30);
	public static final Color TOAST_EDGE = new Color(0x55, 0x55, 0x55);
	/** Primary buttons: the action blue (links and primary actions are both "do something"). */
	public static final Color PRIMARY_BG = new Color(0x2b, 0x4a, 0x6e);
	public static final Color PRIMARY_EDGE = new Color(0x45, 0x6f, 0xa0);
	/** Failure toasts / destructive buttons. */
	public static final Color ERROR_BG = new Color(0x4a, 0x26, 0x26);
	public static final Color WARN_BG = new Color(0x5a, 0x2a, 0x2a);
	public static final Color WARN_EDGE = new Color(0x7a, 0x38, 0x38);
	public static final Color GHOST_EDGE = new Color(0x44, 0x44, 0x44);
	public static final Color CHIP_EDGE = new Color(0x55, 0x55, 0x55);
	public static final Color CHIP_TEXT = new Color(0xb4, 0xb4, 0xb4);
	public static final Color CHIP_ON_BG = new Color(0x46, 0x46, 0x46);
	public static final Color CHART_BG = new Color(0x0e, 0x0e, 0x0e);
	public static final Color CHART_EDGE = new Color(0x33, 0x33, 0x33);
	// ---- colour roles: each hue has exactly one meaning (docs/v2/sidebar.md, "Colour roles") ------------------
	/** Money gained: a signed amount above zero, and nothing else. The states of an offer have muted hues of their own: {@link SlotLook}. */
	public static final Color GAIN = GREEN;
	/** Money lost: a signed amount below zero; also a failure message. Never a count or a state. */
	public static final Color LOSS = RED;
	/** Selected / focused: the brand orange, as an underline, outline, dot or edge only (never text). */
	public static final Color SELECT = ORANGE;
	/** Needs attention (stale price, long-held, items to review): amber, and only for that. */
	public static final Color WARN = YELLOW;
	/** Information and links (done: collect, "checking…", info cards, text links, primary buttons): the one blue. */
	public static final Color INFO = BLUE;
	/** Neutral states (kept, recipe, confidence…) and static labels: grey. */
	public static final Color NEUTRAL = MUTED;
	/** Static labels ("At cost", "Bought in"): grey, so the eye goes to the values. */
	public static final Color LABEL = MUTED;
	/** Values and titles. */
	public static final Color VALUE = TEXT;
	public static final Color FOCUS = SELECT;
	/** Text links and text buttons: the info blue, underlined. */
	public static final Color LINK = INFO;
	public static final Color LINK_HOVER = new Color(0xb0, 0xd0, 0xff);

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

	/** Profit colour: green gain, red loss, grey zero / unknown (the sign carries the meaning too). */
	public static Color profit(Long value)
	{
		if (value == null || value == 0)
		{
			return NEUTRAL;
		}
		return value > 0 ? GAIN : LOSS;
	}

	/** History tag colour: amber when it needs an answer (missing buy), else neutral. Kinds are told apart by word. */
	public static Color kind(HistoryKind kind)
	{
		return kind == HistoryKind.MISSING_BUY ? WARN : NEUTRAL;
	}

	/** Holding buckets are named, not coloured: every bucket is neutral. */
	public static Color type(MoveTarget type)
	{
		return NEUTRAL;
	}

	/** Colour for a {Name} marker in rich text: the bright text colour, in the line's own font (colour is the emphasis). */
	public static Color marker(String name)
	{
		return VALUE;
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

	/** The keyboard's focus around a part of a component, one crisp pixel wide: {@link #hints} would smooth a drawn one. */
	static void outline(Graphics2D g, int x, int y, int w, int h)
	{
		g.setColor(FOCUS);
		g.fillRect(x, y, w, 1);
		g.fillRect(x, y + h - 1, w, 1);
		g.fillRect(x, y, 1, h);
		g.fillRect(x + w - 1, y, 1, h);
	}

	public static <T extends JComponent> T opaque(T c, Color bg)
	{
		c.setOpaque(true);
		c.setBackground(bg);
		return c;
	}
}
