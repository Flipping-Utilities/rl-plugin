package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.SessionText;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.EnumMap;
import java.util.Map;
import lombok.Value;
import net.runelite.client.ui.FontManager;

/**
 * The session box: the sidebar's session line ({@link SessionText}) and how many offers need a look, wait to be collected or
 * are fine. Same colours as RuneLite's own boxes. Pure drawing.
 */
public final class HudRenderer
{
	private static final Color BG = new Color(70, 61, 50, 156);
	private static final Color BORDER = new Color(56, 48, 35);
	private static final int WIDTH = 150;
	/** From the edge to the letters, on every side. */
	private static final int PAD = 6;
	/** Between the letters of two lines. */
	private static final int GAP = 5;
	/** The fonts keep a pixel free beside each letter. */
	private static final int TEXT_X = PAD - 1;
	private static final int GLYPH = 12;
	private static final SlotView.State[] ORDER = {SlotView.State.OUTBID, SlotView.State.IDLE, SlotView.State.DONE, SlotView.State.COMPETITIVE};

	/** What the box says; the same value draws the same box. */
	@Value
	static class Model
	{
		SessionText session;
		Map<SlotView.State, Integer> counts;
	}

	private HudRenderer()
	{
	}

	static Model model(LiveSnapshot snap, long nowMs, long idleMs)
	{
		return new Model(SessionText.of(snap.getSession()), counts(snap, nowMs, idleMs));
	}

	public static Map<SlotView.State, Integer> counts(LiveSnapshot snap, long nowMs, long idleMs)
	{
		Map<SlotView.State, Integer> c = new EnumMap<>(SlotView.State.class);
		for (SlotView s : snap.getSlots())
		{
			SlotView.State st = s.state(nowMs, idleMs);
			if (st != SlotView.State.EMPTY)
			{
				c.merge(st, 1, Integer::sum);
			}
		}
		return c;
	}

	static Dimension size(Model m)
	{
		int regular = Letters.height(FontManager.getRunescapeFont());
		int small = Letters.height(FontManager.getRunescapeSmallFont());
		return new Dimension(WIDTH, PAD * 2 + regular + GAP + small + (m.counts.isEmpty() ? 0 : GAP + regular));
	}

	static void paint(Graphics2D g, Model m)
	{
		Dimension d = size(m);
		g.setColor(BG);
		g.fillRect(0, 0, d.width, d.height);
		g.setColor(BORDER);
		g.drawRect(0, 0, d.width - 1, d.height - 1);

		Font regular = FontManager.getRunescapeFont();
		g.setFont(regular);
		int top = PAD;
		SessionText s = m.session;
		row(g, "Session", s.getProfit(), Color.WHITE, s.isStarted() ? s.getColor() : Theme.DETAIL, Letters.under(regular, top));
		top += Letters.height(regular) + GAP;
		Font small = FontManager.getRunescapeSmallFont();
		g.setFont(small);
		row(g, s.getFrom(), s.getRate(), Theme.DETAIL, Theme.DETAIL, Letters.under(small, top));
		top += Letters.height(small) + GAP;
		g.setFont(regular);
		if (m.counts.isEmpty())
		{
			return;
		}
		int y = Letters.under(regular, top);
		int glyphY = Letters.beside(regular, y, GLYPH);
		Palette.DARK.text(g, "Offers", TEXT_X, y, Color.WHITE);
		FontMetrics fm = g.getFontMetrics();
		int x = WIDTH - TEXT_X;
		for (int i = ORDER.length - 1; i >= 0; i--)
		{
			Integer n = m.counts.get(ORDER[i]);
			if (n == null)
			{
				continue;
			}
			Color c = i < 2 ? Theme.WARN : i == 2 ? Color.WHITE : Theme.DETAIL;
			String t = String.valueOf(n);
			x -= fm.stringWidth(t);
			Palette.DARK.text(g, t, x, y, c);
			x -= GLYPH + 1;
			glyph(ORDER[i]).paint(g, x, glyphY, GLYPH, c);
			x -= 4;
		}
	}

	private static Glyph glyph(SlotView.State s)
	{
		return s == SlotView.State.OUTBID ? Glyph.OUTBID : s == SlotView.State.IDLE ? Glyph.PAUSE : s == SlotView.State.DONE ? Glyph.DONE : Glyph.BEST;
	}

	private static void row(Graphics2D g, String left, String right, Color lc, Color rc, int y)
	{
		Palette.DARK.text(g, left, TEXT_X, y, lc);
		Palette.DARK.text(g, right, WIDTH - TEXT_X - g.getFontMetrics().stringWidth(right), y, rc);
	}
}
