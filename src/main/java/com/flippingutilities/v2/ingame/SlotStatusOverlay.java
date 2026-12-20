package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SlotView;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.input.MouseListener;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.tooltip.Tooltip;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;
import net.runelite.client.util.ColorUtil;

import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.List;

/**
 * GE slot status on the offers overview: the state shape (✓ competitive, ▼ outbid, ❚❚ idle, ● done), the footer
 * (profit if filled, time since the last fill), the Re-price tag and a 3-line plain-language tooltip. The border
 * colour itself is the game's sprite, swapped by {@code SlotStateDrawer} from the same states.
 * <p>
 * Re-price only marks the slot: the user opens the slot and Modify offer themselves, and the undercut price is then
 * one click or key away (see {@link OfferSetupStripOverlay}).
 */
class SlotStatusOverlay extends Overlay implements MouseListener
{
	private final LiveLoop loop;
	private final Client client;
	private final TooltipManager tooltips;
	/** Re-price tags of the last frame: index = slot; written on the client thread, read on the AWT thread. */
	private volatile Rectangle[] tags = new Rectangle[8];
	private volatile int[] tagItems = new int[8];

	SlotStatusOverlay(LiveLoop loop, Client client, TooltipManager tooltips)
	{
		this.loop = loop;
		this.client = client;
		this.tooltips = tooltips;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		Rectangle[] nextTags = new Rectangle[8];
		int[] nextItems = new int[8];
		try
		{
			if (!loop.config().slotStatusEnabled() || client.getGameState() != GameState.LOGGED_IN)
			{
				return null;
			}
			Widget index = client.getWidget(InterfaceID.GeOffers.INDEX);
			if (index == null || index.isHidden())
			{
				return null;
			}
			LiveSnapshot snap = loop.snapshot();
			GrandExchangeOffer[] offers = client.getGrandExchangeOffers();
			long now = System.currentTimeMillis();
			long idle = loop.idleMs();
			boolean footer = loop.config().slotFooterEnabled();
			boolean reprice = footer && loop.config().repriceEnabled();
			net.runelite.api.Point mp = client.getMouseCanvasPosition();
			Point mouse = mp == null ? null : new Point(mp.getX(), mp.getY());
			LiveLoop.Host host = loop.host();
			SlotTooltip.Layout tip = null;

			for (int i = 0; i < 8; i++)
			{
				Widget w = client.getWidget(InterfaceID.GeOffers.INDEX_0 + i);
				SlotView v = snap.slot(i);
				if (w == null || w.isHidden() || v.getPhase() == SlotView.Phase.EMPTY || offers == null || i >= offers.length
					|| offers[i].getItemId() != v.getItemId())
				{
					continue;
				}
				Rectangle r = w.getBounds();
				Rectangle tag = reprice ? SlotRenderer.repriceBounds(r, v, now, idle) : null;
				boolean armed = loop.isArmed(i, v.getItemId());
				SlotRenderer.draw(g, r, v, now, idle, footer, reprice, armed, tag != null && mouse != null && tag.contains(mouse));
				nextTags[i] = tag;
				nextItems[i] = v.getItemId();
				if (mouse != null && r.contains(mouse) && (host == null || !host.quickLookHovered()))
				{
					// anchored under the slot, not at the cursor, so it never covers the slot's own Re-price tag
					tip = SlotTooltip.layout(g, SlotTooltipText.lines(v, snap.limit(v.getItemId()), now, idle, armed), r,
						new Rectangle(0, 0, client.getCanvasWidth(), client.getCanvasHeight()));
				}
			}
			if (tip != null)
			{
				SlotTooltip.paint(g, tip);
			}
			return null;
		}
		finally
		{
			tags = nextTags;
			tagItems = nextItems;
		}
	}

	static String tooltipText(List<SlotTooltipText.Line> lines)
	{
		StringBuilder sb = new StringBuilder();
		for (SlotTooltipText.Line l : lines)
		{
			if (sb.length() > 0)
			{
				sb.append("</br>");
			}
			sb.append(ColorUtil.wrapWithColorTag(l.getText(), l.getColor()));
		}
		return sb.toString();
	}

	@Override
	public MouseEvent mousePressed(MouseEvent e)
	{
		Rectangle[] t = tags;
		int[] items = tagItems;
		for (int i = 0; i < t.length; i++)
		{
			if (t[i] != null && t[i].contains(e.getPoint()))
			{
				e.consume();
				loop.toggleReprice(i, items[i]);
				return e;
			}
		}
		return e;
	}

	@Override
	public MouseEvent mouseReleased(MouseEvent e)
	{
		return consumeOnTag(e);
	}

	@Override
	public MouseEvent mouseClicked(MouseEvent e)
	{
		return consumeOnTag(e);
	}

	private MouseEvent consumeOnTag(MouseEvent e)
	{
		for (Rectangle r : tags)
		{
			if (r != null && r.contains(e.getPoint()))
			{
				e.consume();
				break;
			}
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
