package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SessionTotals;
import com.flippingutilities.v2.live.SlotView;
import net.runelite.client.ui.FontManager;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.util.EnumMap;
import java.util.Map;

/**
 * The session HUD: time, session profit, gp/h, and slot state counts with their shapes. Same colours as RuneLite's
 * overlay panels. Pure drawing; returns the size it used.
 */
public final class HudRenderer
{
	static final Color BG = new Color(70, 61, 50, 156);
	static final Color BORDER = new Color(56, 48, 35);
	static final int WIDTH = 150;
	static final int PAD = 5;
	static final int LINE = 15;

	private HudRenderer()
	{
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

	public static Dimension render(Graphics2D g, LiveSnapshot snap, long nowMs, long idleMs)
	{
		SessionTotals s = snap.getSession();
		g.setFont(FontManager.getRunescapeFont());
		FontMetrics fm = g.getFontMetrics();
		int h = PAD * 2 + LINE * 4;
		g.setColor(BG);
		g.fillRect(0, 0, WIDTH, h);
		g.setColor(BORDER);
		g.drawRect(0, 0, WIDTH - 1, h - 1);

		int y = PAD + fm.getAscent();
		row(g, fm, "Flipping", LiveFormat.duration(s.getLoggedInMs()), new Color(0xFF, 0x98, 0x1F), Color.WHITE, y);
		y += LINE;
		row(g, fm, "Session", LiveFormat.signedGp(s.getProfit()), Color.WHITE,
			s.getProfit() > 0 ? StripRenderer.PROFIT : s.getProfit() < 0 ? StripRenderer.LOSS : Color.WHITE, y);
		y += LINE;
		Long gph = s.gpPerHour();
		row(g, fm, "gp/h", gph == null ? LiveFormat.UNKNOWN : LiveFormat.gp(gph), Color.WHITE, Color.WHITE, y);
		y += LINE;
		StripRenderer.shadowText(g, "Slots", PAD, y, Color.WHITE);

		// right-aligned: glyph + count per state, in a fixed order
		Map<SlotView.State, Integer> counts = counts(snap, nowMs, idleMs);
		SlotView.State[] order = {SlotView.State.COMPETITIVE, SlotView.State.OUTBID, SlotView.State.IDLE, SlotView.State.DONE};
		int x = WIDTH - PAD;
		for (int i = order.length - 1; i >= 0; i--)
		{
			Integer n = counts.get(order[i]);
			if (n == null)
			{
				continue;
			}
			String t = String.valueOf(n);
			x -= fm.stringWidth(t);
			StripRenderer.shadowText(g, t, x, y, SlotRenderer.colorOf(order[i]));
			x -= SlotRenderer.GLYPH + 1;
			SlotRenderer.glyph(g, x, y - SlotRenderer.GLYPH + 1, order[i]);
			x -= 5;
		}
		if (counts.isEmpty())
		{
			String t = "none active";
			StripRenderer.shadowText(g, t, WIDTH - PAD - fm.stringWidth(t), y, StripRenderer.MUTED);
		}
		return new Dimension(WIDTH, h);
	}

	private static void row(Graphics2D g, FontMetrics fm, String left, String right, Color lc, Color rc, int y)
	{
		StripRenderer.shadowText(g, left, PAD, y, lc);
		StripRenderer.shadowText(g, right, WIDTH - PAD - fm.stringWidth(right), y, rc);
	}
}
