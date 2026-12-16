package com.flippingutilities.v2.ingame;

import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.coords.WorldPoint;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayPosition;

import java.awt.Dimension;
import java.awt.Graphics2D;

/** The session HUD (time, profit, gp/h, slot states), only while the player is at the Grand Exchange. */
class SessionHudOverlay extends Overlay
{
	private final LiveLoop loop;
	private final Client client;

	SessionHudOverlay(LiveLoop loop, Client client)
	{
		this.loop = loop;
		this.client = client;
		setPosition(OverlayPosition.TOP_LEFT);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (!loop.config().sessionHudEnabled() || client.getGameState() != GameState.LOGGED_IN
			|| loop.host() == null || loop.host().loggedInAccount() == null)
		{
			return null;
		}
		Player player = client.getLocalPlayer();
		if (player == null)
		{
			return null;
		}
		WorldPoint wp = player.getWorldLocation();
		if (wp == null || !GeArea.contains(wp.getX(), wp.getY(), wp.getPlane()))
		{
			return null;
		}
		return HudRenderer.render(g, loop.snapshot(), System.currentTimeMillis(), loop.idleMs());
	}
}
