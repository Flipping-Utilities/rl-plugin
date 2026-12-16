package com.flippingutilities.v2.ingame;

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

/** The profit of a completed flip rising above the player for a few seconds (off by default). */
class FloatingProfitOverlay extends Overlay
{
	static final long DURATION_MS = 3000;
	static final int RISE_PX = 30;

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
	void add(String text, Color color)
	{
		floaters.add(new Floater(text, color, System.currentTimeMillis()));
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
			StripRenderer.shadowText(g, f.text, p.getX(), y, f.color);
			stack++;
		}
		g.setComposite(before);
		return null;
	}
}
