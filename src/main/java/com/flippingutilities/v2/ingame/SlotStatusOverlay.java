package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.ChartLayer;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.OfferText;
import com.flippingutilities.v2.ui.model.SlotRow;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.Arrays;
import java.util.List;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;

/**
 * How each offer is doing, on the GE's overview: a {@link SlotFace} per slot, and a {@link SlotTooltip} under the slot the
 * mouse is on. The borders are the game's sprites, swapped by {@code SlotStateDrawer} from the same states.
 * <p>
 * Re-price only marks the slot: the user opens the slot and Modify offer themselves, and the new price is then filled into
 * the price box they open (see {@link OfferSetupStripOverlay}).
 */
class SlotStatusOverlay extends ClickOverlay
{
	/** One slot's words and pictures, kept between frames: they change with the offer, and once a second with the time. */
	private final class Slot
	{
		private final int index;
		private final ChartLayer head = new ChartLayer();
		private final ChartLayer bar = new ChartLayer();
		private SlotView view;
		private long second;
		private boolean figure;
		private boolean reprice;
		private SlotRow row;
		private OfferText text;
		private SlotFace face;

		private Slot(int index)
		{
			this.index = index;
		}

		private void update(SlotView v, long now, boolean figure, boolean reprice)
		{
			if (v == view && now / 1000 == second && figure == this.figure && reprice == this.reprice)
			{
				return;
			}
			view = v;
			second = now / 1000;
			this.figure = figure;
			this.reprice = reprice;
			row = SlotRow.of(v, now, loop.idleMs());
			text = OfferText.of(row, now);
			face = SlotFace.of(row, text, v.getRepricePrice() != null, now, figure, reprice);
		}

		/** @return where Re-price is pressed, or null */
		private Rectangle draw(Graphics2D g, Rectangle r, Point mouse, boolean armed)
		{
			Rectangle press = face.isReprice() ? SlotRenderer.reprice(r) : null;
			boolean hover = press != null && mouse != null && press.contains(mouse);
			List<Object> content = Arrays.asList(face, armed, hover);
			head.draw(g, SlotRenderer.head(r), content, 0, 1, g2 -> SlotRenderer.head(g2, r, face, armed, hover));
			Rectangle b = face.getFigure().isEmpty() && !face.isReprice() ? null : SlotRenderer.frame(r);
			if (b != null)
			{
				bar.draw(g, b, content, 0, 1, g2 -> SlotRenderer.bar(g2, r, face, armed, hover));
			}
			return press;
		}
	}

	private final Slot[] slots = new Slot[8];
	private final ChartLayer tipLayer = new ChartLayer();
	private SlotFace tipFace;
	private List<Object> tipKey;
	private SlotTooltip.Layout tip;

	SlotStatusOverlay(LiveLoop loop, Client client)
	{
		super(loop, client);
		Arrays.setAll(slots, Slot::new);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		Widget index = loop.config().slotStatusEnabled() && client.getGameState() == GameState.LOGGED_IN
			? client.getWidget(InterfaceID.GeOffers.INDEX) : null;
		GrandExchangeOffer[] offers = index == null || index.isHidden() ? null : client.getGrandExchangeOffers();
		if (offers == null)
		{
			noHits();
			return null;
		}
		LiveSnapshot snap = loop.snapshot();
		long now = System.currentTimeMillis();
		boolean figure = loop.config().slotFooterEnabled();
		boolean reprice = loop.config().repriceEnabled();
		Point mouse = mouse();
		LiveLoop.Host host = loop.host();
		List<Hit> hits = list();
		Slot hovered = null;
		Rectangle at = null;
		for (Slot s : slots)
		{
			SlotView v = snap.slot(s.index);
			Widget w = v.getPhase() == SlotView.Phase.EMPTY ? null : client.getWidget(InterfaceID.GeOffers.INDEX_0 + s.index);
			// an offer placed a moment ago: the snapshot still has the slot's last one
			if (w == null || w.isHidden() || s.index >= offers.length || offers[s.index].getItemId() != v.getItemId())
			{
				continue;
			}
			Rectangle r = w.getBounds();
			s.update(v, now, figure, reprice);
			Rectangle press = s.draw(g, r, mouse, loop.isArmed(s.index, v.getItemId()));
			if (press != null && mouse != null)
			{
				hits.add(new Hit(press, () -> loop.toggleReprice(v.getIndex(), v.getItemId())));
			}
			if (mouse != null && r.contains(mouse) && (host == null || !host.quickLookHovered()))
			{
				hovered = s;
				at = r;
			}
		}
		hits(hits);
		if (hovered != null)
		{
			tooltip(g, hovered, at, snap, now);
		}
		return null;
	}

	private void tooltip(Graphics2D g, Slot s, Rectangle at, LiveSnapshot snap, long now)
	{
		boolean armed = loop.isArmed(s.index, s.view.getItemId());
		List<Object> key = Arrays.asList(at, armed, s.second, client.getCanvasWidth(), client.getCanvasHeight());
		if (tipFace != s.face || !key.equals(tipKey))
		{
			tip = SlotTooltip.layout(g, SlotTooltip.lines(s.row, s.text, s.view, snap.limit(s.view.getItemId()), now, armed), at,
				new Rectangle(0, 0, client.getCanvasWidth(), client.getCanvasHeight()));
			tipFace = s.face;
			tipKey = key;
		}
		SlotTooltip.Layout l = tip;
		tipLayer.draw(g, l.getBox(), l, 0, 1, g2 -> SlotTooltip.paint(g2, l));
	}
}
