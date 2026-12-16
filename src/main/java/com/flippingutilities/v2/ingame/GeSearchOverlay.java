package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveSnapshot;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStats;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Shape;
import java.util.List;

/**
 * The line beside each GE search result: margin after tax, GE limit left, your last flip ({@link SearchLine}).
 * Drawn as an overlay to the right of the item name inside the result, so the game's widgets are untouched; parts
 * that don't fit the result are dropped from the end. Each result is three widgets (background, name, icon), the
 * same layout RuneLite's GE plugin relies on.
 */
class GeSearchOverlay extends Overlay
{
	static final int GE_SEARCH_INPUT = 14;

	private final LiveLoop loop;
	private final Client client;
	private final ItemManager items;

	GeSearchOverlay(LiveLoop loop, Client client, ItemManager items)
	{
		this.loop = loop;
		this.client = client;
		this.items = items;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (!loop.config().geSearchLineEnabled() || client.getGameState() != GameState.LOGGED_IN
			|| client.getVarcIntValue(VarClientID.MESLAYERMODE) != GE_SEARCH_INPUT)
		{
			return null;
		}
		Widget results = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS);
		Widget area = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLAREA);
		if (results == null || results.isHidden() || area == null)
		{
			return null;
		}
		Widget[] children = results.getDynamicChildren();
		if (children == null || children.length < 3)
		{
			return null;
		}
		Rectangle clip = area.getBounds();
		LiveSnapshot snap = loop.snapshot();
		long now = System.currentTimeMillis();
		Shape oldClip = g.getClip();
		g.setClip(clip);
		FontMetrics nameFm = g.getFontMetrics(FontManager.getRunescapeFont());
		g.setFont(FontManager.getRunescapeSmallFont());
		FontMetrics fm = g.getFontMetrics();
		for (int i = 0; i + 2 < children.length; i += 3)
		{
			Widget bg = children[i];
			Widget name = null;
			int itemId = -1;
			for (int j = i; j < i + 3; j++)
			{
				Widget c = children[j];
				if (c == null)
				{
					continue;
				}
				if (c.getType() == WidgetType.TEXT)
				{
					name = c;
				}
				else if (c.getItemId() > 0)
				{
					itemId = c.getItemId();
				}
			}
			if (bg == null || name == null || itemId <= 0 || bg.isHidden())
			{
				continue;
			}
			Rectangle cell = bg.getBounds();
			if (!cell.intersects(clip))
			{
				continue;
			}
			ItemStats stats = items.getItemStats(itemId);
			List<SearchLine.Part> parts = SearchLine.parts(snap, itemId, stats == null ? 0 : stats.getGeLimit(), now);
			Rectangle nb = name.getBounds();
			// under the name when the result has room for a line, else after the name on the same line
			int textBottom = nb.y + (nb.height + nameFm.getAscent()) / 2 + 1;
			boolean below = cell.y + cell.height - textBottom >= fm.getAscent() + 1;
			int x = below ? nb.x : nb.x + Math.min(nb.width, nameFm.stringWidth(name.getText())) + 8;
			int baseline = below ? textBottom + fm.getAscent() : nb.y + (nb.height + fm.getAscent()) / 2 - 1;
			int maxX = cell.x + cell.width - 3;
			while (!parts.isEmpty() && x + fm.stringWidth(SearchLine.text(parts)) > maxX)
			{
				parts = parts.subList(0, parts.size() - 1);
			}
			for (int p = 0; p < parts.size(); p++)
			{
				if (p > 0)
				{
					x = StripRenderer.shadowText(g, " · ", x, baseline, StripRenderer.MUTED);
				}
				x = StripRenderer.shadowText(g, parts.get(p).getText(), x, baseline, parts.get(p).getColor());
			}
		}
		g.setClip(oldClip);
		return null;
	}
}
