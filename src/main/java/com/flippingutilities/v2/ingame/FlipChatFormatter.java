package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveFormat;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import net.runelite.client.chat.ChatColorType;
import net.runelite.client.chat.ChatMessageBuilder;

/**
 * Builds the game-styled {@code [Flip]} chat lines. Plain-text forms ({@link #flipText} etc.) are what tests check;
 * {@link #flipMessage} wraps the same text with the game's chat colours (highlight = the user's chat colour scheme,
 * so it follows their settings and stays readable on transparent chat).
 * <pre>
 * [Flip] Ghrazi rapier ×1 +1,180,000 (9h, ROI 4.6%) · session +4.10M
 * [Flip] Twisted bow ×1 sold 1.48B · missing buy, fix it in the sidebar
 * [Flip] Abyssal whip idle 30m · wiki sell 1.73M, you list 1.74M
 * [Flip] GE limit reset: Armadyl godsword (8 available)
 * </pre>
 */
public final class FlipChatFormatter
{
	public static final String PREFIX = "[Flip] ";

	private FlipChatFormatter()
	{
	}

	public static String flipText(String itemName, SaleResult sale, long sessionProfit)
	{
		return flipText(itemName, sale, sessionProfit, null);
	}

	/** @param hint W4's guess for a missing buy ("guess: from Kept +73M"), or null */
	public static String flipText(String itemName, SaleResult sale, long sessionProfit, String hint)
	{
		StringBuilder sb = new StringBuilder(PREFIX).append(itemName).append(" ×").append(LiveFormat.exact(sale.totalQty())).append(' ');
		if (sale.getMatchedQty() == 0)
		{
			sb.append("sold ").append(LiveFormat.gp(sale.getUnmatchedRevenue())).append(" · missing buy, ")
				.append(hint == null ? "" : hint + ", ").append("fix it in the sidebar");
			return sb.toString();
		}
		sb.append(LiveFormat.signedExact(sale.getProfit())).append(" (");
		if (sale.heldMillis() != null)
		{
			sb.append(LiveFormat.duration(sale.heldMillis())).append(", ");
		}
		sb.append("ROI ").append(LiveFormat.percent(sale.roi())).append(')');
		if (sale.getUnmatchedQty() > 0)
		{
			sb.append(" · ").append(LiveFormat.exact(sale.getUnmatchedQty())).append(" missing buy");
		}
		sb.append(" · session ").append(LiveFormat.signedGp(sessionProfit));
		return sb.toString();
	}

	/** The notification for an offer the wiki price moved past. */
	static String beatenText(SlotView slot)
	{
		return slot.getItemName() + " was " + SlotTooltipText.beaten(slot.isBuy()) + ": wiki " + (slot.isBuy() ? "buy " : "sell ")
			+ LiveFormat.gp(slot.getMarketPrice()) + (slot.isBuy() ? ", you bid " : ", you list ") + LiveFormat.gp(slot.getListedPrice());
	}

	public static String idleText(SlotView slot, long nowMs)
	{
		Long since = slot.sinceLastActivity(nowMs);
		StringBuilder sb = new StringBuilder(PREFIX).append(slot.getItemName()).append(" idle ")
			.append(since == null ? "" : LiveFormat.duration(since));
		if (slot.getMarketPrice() > 0)
		{
			sb.append(" · ").append(slot.isBuy() ? "wiki buy " : "wiki sell ").append(LiveFormat.gp(slot.getMarketPrice()))
				.append(slot.isBuy() ? ", you bid " : ", you list ").append(LiveFormat.gp(slot.getListedPrice()));
		}
		return sb.toString();
	}

	public static String limitResetText(String itemName, int available)
	{
		return PREFIX + "GE limit reset: " + itemName + " (" + LiveFormat.exact(available) + " available)";
	}

	/** The chat message with the game's colours: item name highlighted, profit green/red. */
	public static String flipMessage(String itemName, SaleResult sale, long sessionProfit)
	{
		return flipMessage(itemName, sale, sessionProfit, null);
	}

	/** @param hint W4's guess for a missing buy, or null */
	public static String flipMessage(String itemName, SaleResult sale, long sessionProfit, String hint)
	{
		return flipMessage(itemName, sale, sessionProfit, hint, Palette.LIGHT);
	}

	/** @param pal the chatbox's palette ({@link Palette#chatbox}): dark green / dark red on beige, bright on transparent */
	public static String flipMessage(String itemName, SaleResult sale, long sessionProfit, String hint, Palette pal)
	{
		ChatMessageBuilder b = new ChatMessageBuilder()
			.append(ChatColorType.HIGHLIGHT).append(PREFIX)
			.append(ChatColorType.NORMAL).append(itemName + " ×" + LiveFormat.exact(sale.totalQty()) + " ");
		if (sale.getMatchedQty() == 0)
		{
			b.append("sold " + LiveFormat.gp(sale.getUnmatchedRevenue()) + " · ")
				.append(pal.warn, "missing buy")
				.append(ChatColorType.NORMAL).append(", " + (hint == null ? "" : hint + ", ") + "fix it in the sidebar");
			return b.build();
		}
		b.append(sale.getProfit() >= 0 ? pal.profit : pal.loss, LiveFormat.signedExact(sale.getProfit()))
			.append(ChatColorType.NORMAL);
		String rest = flipText(itemName, sale, sessionProfit);
		int cut = rest.indexOf(LiveFormat.signedExact(sale.getProfit())) + LiveFormat.signedExact(sale.getProfit()).length();
		b.append(rest.substring(cut));
		return b.build();
	}

	public static String plainMessage(String text)
	{
		return new ChatMessageBuilder()
			.append(ChatColorType.HIGHLIGHT).append(PREFIX)
			.append(ChatColorType.NORMAL).append(text.startsWith(PREFIX) ? text.substring(PREFIX.length()) : text)
			.build();
	}
}
