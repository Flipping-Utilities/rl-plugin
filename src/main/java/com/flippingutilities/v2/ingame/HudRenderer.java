package com.flippingutilities.v2.ingame;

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
	private static final int PAD = 5;
	private static final int LINE = 15;
	private static final int GLYPH = 11;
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
		int lines = 1 + (m.counts.isEmpty() ? 0 : 1);
		return new Dimension(WIDTH, PAD * 2 + LINE * lines + 11);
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
		int y = PAD + g.getFontMetrics().getAscent() - 1;
		SessionText s = m.session;
		row(g, "Session", s.getProfit(), Color.WHITE, s.isStarted() ? s.getColor() : Theme.DETAIL, y);
		y += 13;
		g.setFont(FontManager.getRunescapeSmallFont());
		row(g, s.getFrom(), s.getRate(), Theme.DETAIL, Theme.DETAIL, y);
		g.setFont(regular);
		y += LINE;
		if (m.counts.isEmpty())
		{
			return;
		}
		Palette.DARK.text(g, "Offers", PAD, y, Color.WHITE);
		FontMetrics fm = g.getFontMetrics();
		int x = WIDTH - PAD;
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
			x -= GLYPH + 2;
			glyph(ORDER[i]).paint(g, x, y - GLYPH + 1, GLYPH, c);
			x -= 6;
		}
	}

	private static Glyph glyph(SlotView.State s)
	{
		return s == SlotView.State.OUTBID ? Glyph.OUTBID : s == SlotView.State.IDLE ? Glyph.PAUSE : s == SlotView.State.DONE ? Glyph.DONE : Glyph.BEST;
	}

	private static void row(Graphics2D g, String left, String right, Color lc, Color rc, int y)
	{
		Palette.DARK.text(g, left, PAD, y, lc);
		Palette.DARK.text(g, right, WIDTH - PAD - g.getFontMetrics().stringWidth(right), y, rc);
	}
}
