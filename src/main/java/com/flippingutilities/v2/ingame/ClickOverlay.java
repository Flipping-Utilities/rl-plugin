package com.flippingutilities.v2.ingame;

import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import net.runelite.api.Client;
import net.runelite.client.input.MouseListener;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

/**
 * An overlay on the game's own windows with places of its own to press. A left press on one is ours and never reaches the
 * game; every other click is the game's, and so is the whole screen while a right-click menu is open.
 */
abstract class ClickOverlay extends Overlay implements MouseListener
{
	/** One place to press; {@code press} runs on the AWT thread. */
	static final class Hit
	{
		final Rectangle bounds;
		final Runnable press;

		Hit(Rectangle bounds, Runnable press)
		{
			this.bounds = bounds;
			this.press = press;
		}
	}

	private static final Hit[] NONE = new Hit[0];

	final LiveLoop loop;
	final Client client;
	/** Written by render (client thread), read by the mouse listener (AWT thread). */
	private volatile Hit[] hits = NONE;
	/** AWT thread: the press was on ours, so its release and click are too. */
	private boolean pressed;

	ClickOverlay(LiveLoop loop, Client client)
	{
		this.loop = loop;
		this.client = client;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	/** What can be pressed from this frame on. */
	final void hits(List<Hit> next)
	{
		hits = next.isEmpty() ? NONE : next.toArray(NONE);
	}

	final void noHits()
	{
		hits = NONE;
	}

	/** Where the mouse points, or null while a menu is open: what is under a menu isn't pointed at. */
	final Point mouse()
	{
		net.runelite.api.Point p = client.isMenuOpen() ? null : client.getMouseCanvasPosition();
		return p == null ? null : new Point(p.getX(), p.getY());
	}

	static List<Hit> list()
	{
		return new ArrayList<>(8);
	}

	@Override
	public MouseEvent mousePressed(MouseEvent e)
	{
		pressed = false;
		if (e.getButton() == MouseEvent.BUTTON1)
		{
			for (Hit h : hits)
			{
				if (h.bounds.contains(e.getPoint()))
				{
					pressed = true;
					e.consume();
					h.press.run();
					break;
				}
			}
		}
		return e;
	}

	@Override
	public MouseEvent mouseReleased(MouseEvent e)
	{
		return ours(e);
	}

	@Override
	public MouseEvent mouseClicked(MouseEvent e)
	{
		return ours(e);
	}

	private MouseEvent ours(MouseEvent e)
	{
		if (pressed)
		{
			e.consume();
		}
		return e;
	}

	@Override
	public MouseEvent mouseEntered(MouseEvent e)
	{
		return e;
	}

	@Override
	public MouseEvent mouseExited(MouseEvent e)
	{
		return e;
	}

	@Override
	public MouseEvent mouseDragged(MouseEvent e)
	{
		return e;
	}

	@Override
	public MouseEvent mouseMoved(MouseEvent e)
	{
		return e;
	}
}
