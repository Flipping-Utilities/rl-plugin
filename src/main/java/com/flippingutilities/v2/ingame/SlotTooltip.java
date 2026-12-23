package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.v2.live.LimitInfo;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.stream.Stream;
import lombok.Value;
import net.runelite.client.ui.FontManager;

/**
 * What an offer's state and figure rest on, in the sidebar's words ({@link OfferText}), when the mouse is on its slot. Under
 * the slot (above it without room below), so it covers neither the slot nor its Re-price button, and always on screen.
 */
public final class SlotTooltip
{
	private static final int MAX_TEXT_W = 370;
	/** From the edge to the letters, above the first line and below the last. */
	private static final int PAD = 6;
	private static final int LINE_H = 16;
	private static final int GAP = 4;
	private static final Color BG = new Color(0x10, 0x10, 0x10, 245);
	private static final Color EDGE = new Color(0x5A, 0x4E, 0x40);

	@Value
	static class Layout
	{
		Rectangle box;
		/** Wrapped; the state's (the first ones) are bold. */
		List<Seg> lines;
		int titleLines;
	}

	private SlotTooltip()
	{
	}

	/** @param armed Re-price was pressed for this offer and waits for the user to modify it */
	static List<Seg> lines(SlotRow row, OfferText t, SlotView v, LimitInfo limit, long now, boolean armed)
	{
		List<Seg> out = new ArrayList<>(6);
		SlotState state = row.getState();
		out.add(Seg.of(t.getState(), state == SlotState.OUTBID || state == SlotState.IDLE ? Theme.WARN : Color.WHITE));
		// idle says how long nothing filled
		String activity = t.getActivity() == null || state == SlotState.IDLE ? ""
			: ", " + t.getActivity().substring(0, 1).toLowerCase(Locale.ROOT) + t.getActivity().substring(1);
		Stream.of(t.getOffer() + activity, t.getWiki(), t.getBasis()).filter(Objects::nonNull)
			.forEach(l -> out.add(Seg.of(l, Theme.TEXT)));
		if (state == SlotState.OUTBID && v.getRepricePrice() != null)
		{
			Long makes = repriced(v, now);
			String price = UiFormat.exact(v.getRepricePrice());
			out.add(Seg.of(armed ? "Now modify the offer: " + price + " goes in the price box"
				: "Re-price to " + price + (makes == null ? "" : " for " + (v.isBuy() ? "est " : "") + UiFormat.signedGp(makes)) + ", then Modify offer", Theme.WARN));
		}
		else if (row.isBuy() && state != SlotState.DONE && limit != null && limit.getResetAt() != null && limit.getResetAt() > now)
		{
			out.add(Seg.of("GE limit: " + UiFormat.exact(limit.remaining(now)) + " of " + UiFormat.exact(limit.getLimit()) + " left, resets in "
				+ UiFormat.duration(limit.getResetAt() - now), Theme.TEXT));
		}
		return out;
	}

	/** What the offer makes with its rest at the re-price, or null when unknown. */
	static Long repriced(SlotView v, long now)
	{
		if (v.getProfitIfFilled() == null || v.getRepricePrice() == null)
		{
			return null;
		}
		long perItem = v.isBuy() ? v.getListedPrice() - v.getRepricePrice()
			: LiveTax.netUnit(v.getItemId(), v.getRepricePrice(), now) - LiveTax.netUnit(v.getItemId(), v.getListedPrice(), now);
		return v.getProfitIfFilled() + perItem * (v.getTotalQty() - v.getFilledQty());
	}

	/** @param canvas what the tooltip must stay inside */
	static Layout layout(Graphics2D g, List<Seg> lines, Rectangle slot, Rectangle canvas)
	{
		Font bold = FontManager.getRunescapeBoldFont();
		Font regular = FontManager.getRunescapeFont();
		List<Seg> wrapped = new ArrayList<>();
		int w = 0;
		int titleLines = 0;
		for (int i = 0; i < lines.size(); i++)
		{
			FontMetrics fm = g.getFontMetrics(i == 0 ? bold : regular);
			for (String part : wrap(fm, lines.get(i).getText(), MAX_TEXT_W))
			{
				wrapped.add(lines.get(i).withText(part));
				w = Math.max(w, fm.stringWidth(part));
				titleLines += i == 0 ? 1 : 0;
			}
		}
		int width = w + 2 * PAD;
		int height = 2 * PAD + (wrapped.size() - 1) * LINE_H + Letters.height(regular);
		int y = slot.y + slot.height + GAP;
		if (y + height > canvas.y + canvas.height)
		{
			y = slot.y - GAP - height; // no room below: above the slot
		}
		int x = Math.max(canvas.x + 2, Math.min(slot.x, canvas.x + canvas.width - width - 2));
		y = Math.max(canvas.y + 2, Math.min(y, canvas.y + canvas.height - height - 2));
		return new Layout(new Rectangle(x, y, width, height), wrapped, titleLines);
	}

	static void paint(Graphics2D g, Layout l)
	{
		Rectangle b = l.getBox();
		g.setColor(BG);
		g.fillRect(b.x, b.y, b.width, b.height);
		g.setColor(EDGE);
		g.drawRect(b.x, b.y, b.width - 1, b.height - 1);
		int top = b.y + PAD;
		for (int i = 0; i < l.getLines().size(); i++)
		{
			Seg line = l.getLines().get(i);
			Font f = i < l.getTitleLines() ? FontManager.getRunescapeBoldFont() : FontManager.getRunescapeFont();
			g.setFont(f);
			Palette.DARK.text(g, line.getText(), b.x + PAD, Letters.under(f, top), line.getColor());
			top += LINE_H;
		}
	}

	/** Word wrap; a single word wider than the box is kept whole. */
	public static List<String> wrap(FontMetrics fm, String text, int width)
	{
		List<String> out = new ArrayList<>();
		String line = "";
		for (String word : text.split(" "))
		{
			String next = line.isEmpty() ? word : line + " " + word;
			if (!line.isEmpty() && fm.stringWidth(next) > width)
			{
				out.add(line);
				next = word;
			}
			line = next;
		}
		out.add(line);
		return out;
	}
}
