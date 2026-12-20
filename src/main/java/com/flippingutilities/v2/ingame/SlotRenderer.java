package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.SlotView;
import net.runelite.client.ui.FontManager;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Polygon;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Stroke;

/**
 * Draws the per-slot status on top of a GE slot: a state glyph whose <em>shape</em> carries the meaning (so it reads
 * without colour: diamond = best price, down triangle = outbid, pause bars = idle, check in a disc = done) and a footer with the
 * profit if filled and the time since the last fill. Outbid slots get a "Re-price" tag. Pure drawing.
 */
public final class SlotRenderer
{
	/*
	 * The sidebar's colour roles on the game: green / red only for money (the footer's profit), amber for "needs a
	 * look" (outbid, idle), white for done (collect: a finished state, shown by the filled-dot glyph), a calmer grey
	 * for the fine state (best price). Blue is left to information and links.
	 */
	public static final Color COMPETITIVE = new Color(0xB4, 0xB4, 0xB4);
	public static final Color OUTBID = new Color(0xFF, 0x98, 0x1F);
	public static final Color IDLE = new Color(0xF0, 0xC8, 0x40);
	public static final Color DONE = new Color(0xFF, 0xFF, 0xFF);
	static final Color UNKNOWN = new Color(0x90, 0x90, 0x90);
	static final Color FOOTER_BG = new Color(0, 0, 0, 150);
	static final int GLYPH = 13;
	static final int FOOTER_H = 13;

	/** The clickable Re-price tag of a slot (in canvas coordinates), or null. */
	public static Rectangle repriceBounds(Rectangle slot, SlotView view, long nowMs, long idleMs)
	{
		if (view.state(nowMs, idleMs) != SlotView.State.OUTBID || view.getRepricePrice() == null)
		{
			return null;
		}
		int w = 44;
		return new Rectangle(slot.x + slot.width - w - 4, footerY(slot), w, FOOTER_H - 1);
	}

	static int footerY(Rectangle slot)
	{
		return slot.y + slot.height - FOOTER_H - 3;
	}

	private SlotRenderer()
	{
	}

	public static Color colorOf(SlotView.State state)
	{
		switch (state)
		{
			case COMPETITIVE:
				return COMPETITIVE;
			case OUTBID:
				return OUTBID;
			case IDLE:
				return IDLE;
			case DONE:
				return DONE;
			default:
				return UNKNOWN;
		}
	}

	/**
	 * @param showFooter draw the footer (profit if filled + time since last fill)
	 * @param showReprice draw the Re-price tag on outbid slots (inside the footer)
	 * @param armed      the slot's Re-price was clicked and waits for Modify offer
	 * @param hoverReprice the mouse is over the Re-price tag
	 */
	public static void draw(Graphics2D g, Rectangle slot, SlotView view, long nowMs, long idleMs, boolean showFooter,
							boolean showReprice, boolean armed, boolean hoverReprice)
	{
		SlotView.State state = view.state(nowMs, idleMs);
		if (state == SlotView.State.EMPTY)
		{
			return;
		}
		Object aa = g.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
		glyph(g, slot.x + slot.width - GLYPH - 5, slot.y + 4, state);
		g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, aa);

		if (!showFooter)
		{
			return;
		}
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		int fy = footerY(slot);
		g.setColor(FOOTER_BG);
		g.fillRect(slot.x + 3, fy, slot.width - 6, FOOTER_H);
		int baseline = fy + FOOTER_H - 2;

		String left;
		Color leftColor;
		switch (state)
		{
			case OUTBID:
				left = "▼ " + LiveFormat.gp(view.getOutbidBy());
				leftColor = OUTBID;
				break;
			case DONE:
				left = "collect";
				leftColor = DONE;
				break;
			default:
				if (view.getProfitIfFilled() != null)
				{
					// a buy's figure is an estimate (if resold at the wiki price now), so it says so
					// (grey: green / red are for money made, not projections)
					left = (view.isBuy() ? "est " : "") + LiveFormat.signedGp(view.getProfitIfFilled());
					leftColor = view.isBuy() ? StripRenderer.MUTED : view.getProfitIfFilled() >= 0 ? StripRenderer.PROFIT : StripRenderer.LOSS;
				}
				else
				{
					left = view.getProfitUnknownReason() == null ? LiveFormat.UNKNOWN : view.getProfitUnknownReason();
					leftColor = StripRenderer.MUTED;
				}
		}
		StripRenderer.shadowText(g, left, slot.x + 6, baseline, leftColor);

		Rectangle tag = showReprice ? repriceBounds(slot, view, nowMs, idleMs) : null;
		if (tag != null)
		{
			g.setColor(armed ? StripRenderer.CHIP_SELECTED : hoverReprice ? StripRenderer.CHIP_BG_HOVER : StripRenderer.CHIP_BG);
			g.fillRect(tag.x, tag.y, tag.width, tag.height);
			g.setColor(armed ? Color.BLACK : StripRenderer.CHIP_SELECTED);
			g.drawRect(tag.x, tag.y, tag.width - 1, tag.height - 1);
			String label = armed ? "armed" : "Re-price";
			g.drawString(label, tag.x + (tag.width - fm.stringWidth(label)) / 2, baseline);
			if (armed)
			{
				// armed is a state of the whole slot (the next Modify offer re-prices it): a dashed gold frame inside
				// the slot's own border, so it reads at a glance and doesn't hide the status colour
				java.awt.Stroke stroke = g.getStroke();
				g.setColor(StripRenderer.CHIP_SELECTED);
				g.setStroke(new java.awt.BasicStroke(2f, java.awt.BasicStroke.CAP_BUTT, java.awt.BasicStroke.JOIN_MITER, 10f, new float[]{5f, 3f}, 0f));
				g.drawRect(slot.x + 4, slot.y + 4, slot.width - 9, slot.height - 9);
				g.setStroke(stroke);
			}
			return;
		}

		Long since = view.sinceLastActivity(nowMs);
		String right = state == SlotView.State.DONE ? "" : since == null ? "?" : LiveFormat.duration(since);
		Color rightColor = state == SlotView.State.IDLE ? IDLE : StripRenderer.MUTED;
		StripRenderer.shadowText(g, right, slot.x + slot.width - 6 - fm.stringWidth(right), baseline, rightColor);
	}

	/** The state glyph: a filled disc in the state colour with a shape inside (or the shape itself for outbid). */
	public static void glyph(Graphics2D g, int x, int y, SlotView.State state)
	{
		Color c = colorOf(state);
		Stroke old = g.getStroke();
		switch (state)
		{
			case OUTBID:
			{
				Polygon tri = new Polygon(new int[]{x, x + GLYPH, x + GLYPH / 2}, new int[]{y + 2, y + 2, y + GLYPH}, 3);
				g.setColor(Color.BLACK);
				tri.translate(1, 1);
				g.fillPolygon(tri);
				tri.translate(-1, -1);
				g.setColor(c);
				g.fillPolygon(tri);
				break;
			}
			case IDLE:
				g.setColor(Color.BLACK);
				g.fillRect(x + 3, y + 2, 3, GLYPH - 2);
				g.fillRect(x + 8, y + 2, 3, GLYPH - 2);
				g.setColor(c);
				g.fillRect(x + 2, y + 1, 3, GLYPH - 2);
				g.fillRect(x + 7, y + 1, 3, GLYPH - 2);
				break;
			case DONE:
				// the one check: a white disc with a dark tick (as in the sidebar)
				g.setColor(Color.BLACK);
				g.fillOval(x + 1, y + 1, GLYPH, GLYPH);
				g.setColor(c);
				g.fillOval(x, y, GLYPH, GLYPH);
				g.setColor(new Color(0x11, 0x11, 0x11));
				g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
				g.drawPolyline(new int[]{x + 3, x + 5, x + 10}, new int[]{y + 7, y + 10, y + 3}, 3);
				break;
			case COMPETITIVE:
			{
				// best price: a diamond, never a check (the check means done)
				int m = GLYPH / 2;
				Polygon d = new Polygon(new int[]{x + m, x + GLYPH - 1, x + m, x + 1}, new int[]{y + 1, y + m, y + GLYPH - 1, y + m}, 4);
				g.setColor(Color.BLACK);
				d.translate(1, 1);
				g.fillPolygon(d);
				d.translate(-1, -1);
				g.setColor(c);
				g.fillPolygon(d);
				break;
			}
			default:
				g.setColor(c);
				g.drawOval(x + 1, y + 1, GLYPH - 2, GLYPH - 2);
				g.drawString("?", x + 4, y + GLYPH - 2);
		}
		g.setStroke(old);
	}
}
