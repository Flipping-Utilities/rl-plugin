package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.ChartLayer;
import com.flippingutilities.v2.live.LiveSnapshot;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.Player;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayPosition;

/**
 * The session box, only at the Grand Exchange, and not while the GE window lies over it (fixed mode, small windows): half a
 * box behind the window says nothing.
 */
class SessionHudOverlay extends Overlay
{
	private final LiveLoop loop;
	private final Client client;
	private final ChartLayer layer = new ChartLayer();
	private LiveSnapshot snap;
	private long second;
	private HudRenderer.Model model;
	private Dimension size = new Dimension();
	/** The GE window that lies over the box: while it stays, so does the answer (a box that isn't drawn has no size). */
	private Rectangle behind;

	SessionHudOverlay(LiveLoop loop, Client client)
	{
		this.loop = loop;
		this.client = client;
		setPosition(OverlayPosition.TOP_LEFT);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (!loop.config().sessionHudEnabled() || client.getGameState() != GameState.LOGGED_IN || loop.host() == null || loop.host().tracker() == null)
		{
			return null;
		}
		Player player = client.getLocalPlayer();
		WorldPoint wp = player == null ? null : player.getWorldLocation();
		if (wp == null || !GeArea.contains(wp.getX(), wp.getY(), wp.getPlane()))
		{
			return null;
		}
		long now = System.currentTimeMillis();
		LiveSnapshot s = loop.snapshot();
		if (s != snap || now / 1000 != second)
		{
			snap = s;
			second = now / 1000;
			model = HudRenderer.model(s, now, loop.idleMs());
			size = HudRenderer.size(model);
		}
		if (covered())
		{
			return null;
		}
		HudRenderer.Model m = model;
		layer.draw(g, new Rectangle(size), m, 0, 1, g2 -> HudRenderer.paint(g2, m));
		return size;
	}

	private boolean covered()
	{
		Widget w = client.getWidget(InterfaceID.GeOffers.UNIVERSE);
		Rectangle ge = w == null || w.isHidden() ? null : w.getBounds();
		if (ge == null || !ge.equals(behind) && !ge.intersects(new Rectangle(getBounds().getLocation(), size)))
		{
			behind = null;
			return false;
		}
		behind = ge;
		return true;
	}
}
