package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.live.SnapshotBuilder;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.model.SlotRow;
import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import net.runelite.client.chat.ChatColorType;
import net.runelite.client.chat.ChatMessageBuilder;

/**
 * The {@code [Flip]} chat lines, in the sidebar's words. The text around the figures follows the user's own chat colours.
 * <pre>
 * [Flip] Sold 1 Ghrazi rapier, made +1,011,000 (ROI 4.0%)
 * [Flip] Sold 1 Twisted bow for 1.48B, missing buy: fix it in the sidebar
 * [Flip] Abyssal whip: idle 47m, not undercut
 * [Flip] Armadyl godsword: GE limit reset, 8 left to buy
 * </pre>
 */
public final class FlipChatFormatter
{
	private static final String PREFIX = "[Flip] ";

	/** Part of a line; without a colour it is the chat's own. */
	private static final class Part
	{
		private final String text;
		private final Color color;

		private Part(String text, Color color)
		{
			this.text = text;
			this.color = color;
		}
	}

	private FlipChatFormatter()
	{
	}

	/** @param hint what the plugin guesses about a missing buy ("guess: from Kept +73M"), or null */
	private static List<Part> flip(String itemName, SaleResult sale, String hint, Palette pal)
	{
		List<Part> out = new ArrayList<>(6);
		String why = sale.unknownReason();
		boolean missing = SnapshotBuilder.MISSING_BUY.equals(why);
		out.add(new Part("Sold " + UiFormat.exact(sale.totalQty()) + " " + itemName, null));
		if (sale.getMatchedQty() == 0)
		{
			out.add(new Part(" for " + UiFormat.gp(sale.getUnmatchedRevenue()) + ", ", null));
			out.add(new Part(String.valueOf(why), missing ? pal.warn : null));
			if (missing)
			{
				out.add(new Part((hint == null ? "" : " (" + hint + ")") + ": fix it in the sidebar", null));
			}
			return out;
		}
		out.add(new Part(", made ", null));
		out.add(new Part(UiFormat.signedExact(sale.getProfit()), pal.signed(sale.getProfit())));
		out.add(new Part(" (ROI " + UiFormat.percent(sale.roi()) + ")", null));
		if (why != null)
		{
			out.add(new Part(", ", null));
			out.add(new Part(UiFormat.exact(sale.getUnmatchedQty()) + " " + why, missing ? pal.warn : null));
		}
		return out;
	}

	/** The line of a finished sale as plain text. */
	public static String flipText(String itemName, SaleResult sale, String hint)
	{
		StringBuilder sb = new StringBuilder(PREFIX);
		flip(itemName, sale, hint, Palette.LIGHT).forEach(p -> sb.append(p.text));
		return sb.toString();
	}

	/** The same as a chat message; {@code pal} is the chatbox's ({@link Palette#chatbox}). */
	static String flipMessage(String itemName, SaleResult sale, String hint, Palette pal)
	{
		ChatMessageBuilder b = new ChatMessageBuilder().append(ChatColorType.HIGHLIGHT).append(PREFIX);
		for (Part p : flip(itemName, sale, hint, pal))
		{
			if (p.color == null)
			{
				b.append(ChatColorType.NORMAL).append(p.text);
			}
			else
			{
				b.append(p.color, p.text);
			}
		}
		return b.build();
	}

	/** "Abyssal whip: undercut by 12.0K", "Abyssal whip: idle 47m, not undercut". */
	static String stateText(SlotView slot, long nowMs, long idleMs)
	{
		String s = OfferText.of(SlotRow.of(slot, nowMs, idleMs), nowMs).getState();
		return slot.getItemName() + ": " + s.substring(0, 1).toLowerCase(Locale.ROOT) + s.substring(1);
	}

	static String limitResetText(String itemName, int available)
	{
		return itemName + ": GE limit reset, " + UiFormat.exact(available) + " left to buy";
	}

	static String plainMessage(String text)
	{
		return new ChatMessageBuilder().append(ChatColorType.HIGHLIGHT).append(PREFIX).append(ChatColorType.NORMAL)
			.append(text.startsWith(PREFIX) ? text.substring(PREFIX.length()) : text).build();
	}
}
