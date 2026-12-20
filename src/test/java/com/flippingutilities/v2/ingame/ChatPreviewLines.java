package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SaleResult;

import java.util.ArrayList;
import java.util.List;

/**
 * The chat lines of the fixture scenario as colour/text segments for the preview (opaque chatbox colours: the
 * game's default highlight is dark red, normal text black). The text itself comes from {@link FlipChatFormatter}.
 */
final class ChatPreviewLines
{
	static final String HIGHLIGHT = "#7F0000";
	static final String NORMAL = "#000000";
	static final String GREEN = hex(Palette.LIGHT.profit);
	static final String RED = hex(Palette.LIGHT.loss);
	static final String AMBER = hex(Palette.LIGHT.warn);

	static String hex(java.awt.Color c)
	{
		return String.format("#%06X", c.getRGB() & 0xFFFFFF);
	}

	private ChatPreviewLines()
	{
	}

	static List<String[]> lines(LiveSnapshot snap)
	{
		List<String[]> out = new ArrayList<>();
		long session = snap.getSession().getProfit();
		for (SaleResult s : snap.getSessionSales())
		{
			out.add(flip(nameOf(snap, s.getItemId()), s, session));
		}
		SaleResult missing = new SaleResult(W11Fixtures.ACC, W11Fixtures.TBOW, "tb-s1", 0, 0, 0, 0, 0, 1, 1_476_000_000L,
			null, W11Fixtures.NOW, true);
		out.add(flip("Twisted bow", missing, session));
		out.add(plain(FlipChatFormatter.idleText(snap.slot(3), W11Fixtures.NOW)));
		out.add(plain(FlipChatFormatter.limitResetText("Armadyl godsword", 8)));
		out.add(new String[]{NORMAL, "Ash: anyone selling a whip?"});
		return out;
	}

	static String nameOf(LiveSnapshot snap, int itemId)
	{
		return snap.position(itemId) != null ? snap.position(itemId).getItemName() : String.valueOf(itemId);
	}

	static String[] flip(String name, SaleResult s, long session)
	{
		String text = FlipChatFormatter.flipText(name, s, session).substring(FlipChatFormatter.PREFIX.length());
		if (s.getMatchedQty() == 0)
		{
			int cut = text.indexOf("missing buy");
			return new String[]{HIGHLIGHT, FlipChatFormatter.PREFIX, NORMAL, text.substring(0, cut), AMBER, "missing buy",
				NORMAL, text.substring(cut + "missing buy".length())};
		}
		String amount = com.flippingutilities.v2.live.LiveFormat.signedExact(s.getProfit());
		int at = text.indexOf(amount);
		return new String[]{HIGHLIGHT, FlipChatFormatter.PREFIX, NORMAL, text.substring(0, at),
			s.getProfit() >= 0 ? GREEN : RED, amount, NORMAL, text.substring(at + amount.length())};
	}

	static String[] plain(String text)
	{
		return new String[]{HIGHLIGHT, FlipChatFormatter.PREFIX, NORMAL, text.substring(FlipChatFormatter.PREFIX.length())};
	}
}
