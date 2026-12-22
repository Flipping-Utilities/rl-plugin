package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveSnapshot;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.input.MouseListener;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;
import net.runelite.client.ui.overlay.tooltip.Tooltip;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;

import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

/**
 * The offer setup strip: chips with every price/quantity source and the outcome line, on the GE "Set up offer" panel
 * and in the chatbox while its price/quantity prompt is open (placement: {@link StripLayout}, spike in
 * docs/v2/w11-strip-spike.md).
 * <p>
 * Clicks: in the prompt, a chip types its value into the prompt the user opened (they press Enter). On the panel, a
 * chip only queues its value; it is typed in when the user opens that prompt themselves (same as clicking the price
 * chart in 1.x). Nothing is ever confirmed for the user.
 */
class OfferSetupStripOverlay extends Overlay implements MouseListener
{
	private static final Pattern TOTAL = Pattern.compile("^[\\d,]+ coins$");

	private static final class Hit
	{
		final Rectangle bounds;
		final Chip chip;
		final boolean prompt;

		Hit(Rectangle bounds, Chip chip, boolean prompt)
		{
			this.bounds = bounds;
			this.chip = chip;
			this.prompt = prompt;
		}
	}

	private static final Hit[] NO_HITS = new Hit[0];

	private final LiveLoop loop;
	private final Client client;
	private final TooltipManager tooltips;
	/** Written by render (client thread), read by the mouse listener (AWT thread). */
	private volatile Hit[] hits = NO_HITS;
	/** Render thread only. */
	private final ChipCache chips = new ChipCache();

	OfferSetupStripOverlay(LiveLoop loop, Client client, TooltipManager tooltips)
	{
		this.loop = loop;
		this.client = client;
		this.tooltips = tooltips;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
		setPriority(PRIORITY_HIGH);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		// the setup itself (context, prompt) is tracked by the live loop on game events, so the option hotkeys work
		// whether or not the strip is drawn; this only draws it
		OfferContext ctx = loop.context();
		if (ctx == null || !loop.config().offerStripEnabled() || client.getGameState() != GameState.LOGGED_IN
			|| !GeClient.setupOpen(client))
		{
			hits = NO_HITS;
			return null;
		}
		GeClient.Prompt prompt = loop.prompt();

		// on the panel, the outcome shows what the queued values would give
		LiveLoop.Pending pp = loop.pending(false);
		LiveLoop.Pending pq = loop.pending(true);
		LiveSnapshot snap = loop.snapshot();
		ChipResolver.ChipSet set = chips.chipSet(snap, ctx, loop.options(), loop.chipSettings(), loop.preselectFor(ctx));
		ChipResolver.Outcome outcome = prompt == GeClient.Prompt.NONE && (pp != null || pq != null)
			? chips.outcome(snap, ctx, pp == null ? null : pp.getValue(), pq == null ? null : pq.getValue())
			: set.getOutcome();

		FontMetrics small = g.getFontMetrics(FontManager.getRunescapeSmallFont());
		List<Chip> chips;
		StripLayout.Placement placement;
		boolean inPrompt = prompt != GeClient.Prompt.NONE;
		if (inPrompt)
		{
			chips = OfferStripModel.promptChips(set, prompt == GeClient.Prompt.QUANTITY);
			Widget layer = client.getWidget(InterfaceID.Chatbox.MES_LAYER);
			placement = StripLayout.chatbox(layer == null || layer.isHidden() ? null : layer.getBounds(), widths(small, chips));
		}
		else
		{
			chips = markQueued(OfferStripModel.panelChips(set), pq);
			placement = panelPlacement(g, widths(small, chips));
		}
		if (placement.isEmpty())
		{
			hits = NO_HITS;
			return null;
		}

		Point mouse = mouse();
		StripRenderer.render(g, placement, chips, outcome, inPrompt ? set.getMarketLine() : null,
			inPrompt ? StripRenderer.hints(chips, placement.getChips().size()) : null, mouse);

		List<Rectangle> rects = placement.getChips();
		Hit[] next = new Hit[Math.min(rects.size(), chips.size())];
		for (int i = 0; i < next.length; i++)
		{
			next[i] = new Hit(rects.get(i), chips.get(i), inPrompt);
		}
		hits = next;
		tooltip(next, mouse);
		return null;
	}

	/** Shows the queued quantity chip as selected too (the price one is preselected by the resolver). */
	private static List<Chip> markQueued(List<Chip> chips, LiveLoop.Pending pq)
	{
		if (pq == null)
		{
			return chips;
		}
		List<Chip> out = new ArrayList<>(chips.size());
		for (Chip c : chips)
		{
			out.add(c.isQuantity() && c.getProperty().equals(pq.getProperty()) ? c.toBuilder().preselected(true).build() : c);
		}
		return out;
	}

	private void tooltip(Hit[] hits, Point mouse)
	{
		if (mouse == null)
		{
			return;
		}
		for (Hit h : hits)
		{
			if (!h.bounds.contains(mouse))
			{
				continue;
			}
			Chip c = h.chip;
			if (!c.enabled())
			{
				tooltips.add(new Tooltip(c.getLabel() + ": " + c.getReason()));
			}
			else if (!h.prompt)
			{
				String key = c.getHotkey() == null ? "" : " Or press " + c.getHotkey().label() + " to use " + c.getLabel().toLowerCase(java.util.Locale.ROOT) + ".";
				tooltips.add(new Tooltip("Click, then open the " + (c.isQuantity() ? "quantity" : "price")
					+ " box: " + StripRenderer.valueText(c) + " is typed in for you." + key));
			}
			return;
		}
	}

	private Point mouse()
	{
		net.runelite.api.Point p = client.getMouseCanvasPosition();
		return p == null ? null : new Point(p.getX(), p.getY());
	}

	private static int[] widths(FontMetrics fm, List<Chip> chips)
	{
		int[] w = new int[chips.size()];
		for (int i = 0; i < w.length; i++)
		{
			w[i] = StripLayout.chipWidth(fm, chips.get(i), StripRenderer.valueText(chips.get(i)));
		}
		return w;
	}

	/** Panel placement from the widgets actually on screen. */
	private StripLayout.Placement panelPlacement(Graphics2D g, int[] widths)
	{
		Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
		Widget confirm = client.getWidget(InterfaceID.GeOffers.SETUP_CONFIRM);
		if (setup == null || confirm == null || confirm.isHidden())
		{
			return StripLayout.Placement.none();
		}
		List<Rectangle> occupied = new ArrayList<>();
		Widget back = client.getWidget(InterfaceID.GeOffers.BACK);
		if (back != null && !back.isHidden())
		{
			occupied.add(back.getBounds());
		}
		Rectangle totalBar = null;
		String totalText = null;
		Widget[] children = setup.getDynamicChildren();
		if (children != null)
		{
			for (Widget c : children)
			{
				if (c == null || c.isHidden())
				{
					continue;
				}
				String[] actions = c.getActions();
				if (actions != null && Arrays.stream(actions).anyMatch(a -> a != null && !a.isEmpty()))
				{
					occupied.add(c.getBounds());
				}
				if (c.getType() == WidgetType.TEXT && c.getText() != null && TOTAL.matcher(c.getText()).matches()
					&& (totalBar == null || c.getBounds().y > totalBar.y))
				{
					totalBar = c.getBounds();
					totalText = c.getText();
				}
			}
		}
		int totalWidth = totalText == null ? 0 : g.getFontMetrics(FontManager.getRunescapeFont()).stringWidth(totalText);
		return StripLayout.panel(setup.getBounds(), confirm.getBounds(), occupied, totalBar, totalWidth, widths);
	}

	@Override
	public MouseEvent mousePressed(MouseEvent e)
	{
		Hit h = hitAt(e.getPoint());
		if (h != null)
		{
			e.consume();
			loop.onChipClicked(h.chip, h.prompt);
		}
		return e;
	}

	@Override
	public MouseEvent mouseReleased(MouseEvent e)
	{
		if (hitAt(e.getPoint()) != null)
		{
			e.consume();
		}
		return e;
	}

	@Override
	public MouseEvent mouseClicked(MouseEvent e)
	{
		if (hitAt(e.getPoint()) != null)
		{
			e.consume();
		}
		return e;
	}

	private Hit hitAt(Point p)
	{
		for (Hit h : hits)
		{
			if (h.bounds.contains(p))
			{
				return h;
			}
		}
		return null;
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
