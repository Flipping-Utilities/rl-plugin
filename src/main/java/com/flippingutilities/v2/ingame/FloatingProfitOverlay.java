package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.ui.UiFormat;
import net.runelite.api.Client;
import net.runelite.api.Player;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

import java.awt.AlphaComposite;
import java.awt.Color;
import java.awt.Composite;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The profit of a completed flip rising above the player for a few seconds (off by default). A profit has the colour the
 * game gives a stack of that many coins: yellow, white from 100K, green from 10M. A loss is red.
 */
class FloatingProfitOverlay extends Overlay
{
	static final long DURATION_MS = 3000;
	static final int RISE_PX = 30;

	static final long WHITE_FROM = 100_000;
	static final long GREEN_FROM = 10_000_000;
	/** The game's own colours for the count on a stack of coins. */
	static final Color STACK_YELLOW = new Color(0xFF, 0xFF, 0x00);
	static final Color STACK_WHITE = Color.WHITE;
	static final Color STACK_GREEN = new Color(0x00, 0xFF, 0x80);

	private static final class Floater
	{
		final String text;
		final Color color;
		final long startMs;

		Floater(String text, Color color, long startMs)
		{
			this.text = text;
			this.color = color;
			this.startMs = startMs;
		}
	}

	private final Client client;
	private final ConcurrentLinkedQueue<Floater> floaters = new ConcurrentLinkedQueue<>();

	FloatingProfitOverlay(Client client)
	{
		this.client = client;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_SCENE);
	}

	/** Any thread. */
	void add(long profit)
	{
		floaters.add(new Floater(UiFormat.signedGp(profit), color(profit), System.currentTimeMillis()));
	}

	static Color color(long profit)
	{
		if (profit < 0)
		{
			return Palette.DARK.loss;
		}
		return profit >= GREEN_FROM ? STACK_GREEN : profit >= WHITE_FROM ? STACK_WHITE : STACK_YELLOW;
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (floaters.isEmpty())
		{
			return null;
		}
		Player player = client.getLocalPlayer();
		long now = System.currentTimeMillis();
		g.setFont(FontManager.getRunescapeBoldFont());
		Composite before = g.getComposite();
		int stack = 0;
		for (Iterator<Floater> it = floaters.iterator(); it.hasNext(); )
		{
			Floater f = it.next();
			long age = now - f.startMs;
			if (age > DURATION_MS || player == null)
			{
				it.remove();
				continue;
			}
			net.runelite.api.Point p = player.getCanvasTextLocation(g, f.text, player.getLogicalHeight() + 40);
			if (p == null)
			{
				continue;
			}
			float t = (float) age / DURATION_MS;
			int y = p.getY() - (int) (t * RISE_PX) - stack * 14;
			g.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, Math.min(1f, 1.5f - 1.5f * t))));
			Palette.DARK.text(g, f.text, p.getX(), y, f.color);
			stack++;
		}
		g.setComposite(before);
		return null;
	}
}
