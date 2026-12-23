package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.ChartLayer;
import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.ui.components.Seg;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.Shape;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntUnaryOperator;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.OverlayLayer;
import net.runelite.client.ui.overlay.OverlayPosition;

/**
 * A small line under the name of each GE search result ({@link SearchLine}), in the room the game leaves there: facts that
 * don't fit are dropped from the end, and a name that fills the result keeps it. Each result is three widgets (background,
 * name, icon), as RuneLite's GE plugin reads them.
 */
class GeSearchOverlay extends Overlay
{
	static final int GE_SEARCH_INPUT = 14;

	/** One result's line, kept until its item, place, facts or the second change. */
	private static final class Result
	{
		private final ChartLayer layer = new ChartLayer();
		private List<Object> key;
		private Rectangle box;
		private List<Seg> line;
	}

	private final LiveLoop loop;
	private final Client client;
	/** An item's GE buy limit, 0 when unknown. */
	private final IntUnaryOperator geLimit;
	private final List<Result> results = new ArrayList<>();
	private LiveSnapshot snap;

	GeSearchOverlay(LiveLoop loop, Client client, IntUnaryOperator geLimit)
	{
		this.loop = loop;
		this.client = client;
		this.geLimit = geLimit;
		setPosition(OverlayPosition.DYNAMIC);
		setLayer(OverlayLayer.ABOVE_WIDGETS);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		if (!loop.config().geSearchLineEnabled() || client.getGameState() != GameState.LOGGED_IN
			|| client.getVarcIntValue(VarClientID.MESLAYERMODE) != GE_SEARCH_INPUT)
		{
			results.clear();
			return null;
		}
		Widget contents = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS);
		Widget area = client.getWidget(InterfaceID.Chatbox.MES_LAYER_SCROLLAREA);
		Widget[] children = contents == null || contents.isHidden() || area == null ? null : contents.getDynamicChildren();
		if (children == null)
		{
			return null;
		}
		Rectangle clip = area.getBounds();
		long now = System.currentTimeMillis();
		Palette pal = Palette.chatbox(client);
		LiveSnapshot s = loop.snapshot();
		if (s != snap)
		{
			snap = s;
			results.forEach(r -> r.key = null);
		}
		Shape before = g.getClip();
		g.clip(clip);
		int n = 0;
		for (int i = 0; i + 2 < children.length; i += 3)
		{
			Widget bg = children[i];
			Rectangle cell = bg == null || bg.isHidden() ? null : bg.getBounds();
			if (cell == null || !cell.intersects(clip))
			{
				continue;
			}
			if (n == results.size())
			{
				results.add(new Result());
			}
			result(g, results.get(n++), children, i, cell, now, pal);
		}
		g.setClip(before);
		return null;
	}

	private void result(Graphics2D g, Result r, Widget[] children, int from, Rectangle cell, long now, Palette pal)
	{
		Widget name = null;
		int item = -1;
		for (int j = from; j < from + 3; j++)
		{
			Widget c = children[j];
			if (c != null && c.getType() == WidgetType.TEXT)
			{
				name = c;
			}
			else if (c != null && c.getItemId() > 0)
			{
				item = c.getItemId();
			}
		}
		if (name == null || item <= 0)
		{
			return;
		}
		List<Object> key = Arrays.asList(item, cell, pal, now / 1000);
		if (!key.equals(r.key))
		{
			r.key = key;
			loop.want(item);
			layout(g, r, SearchLine.parts(snap, item, geLimit.applyAsInt(item), now, pal), name, cell, pal);
		}
		List<Seg> line = r.line;
		if (!line.isEmpty())
		{
			Rectangle box = r.box;
			r.layer.draw(g, box, line, 0, 1, g2 ->
			{
				Font f = FontManager.getRunescapeSmallFont();
				g2.setFont(f);
				pal.text(g2, line, box.x, Letters.centred(f, box));
			});
		}
	}

	private static void layout(Graphics2D g, Result r, List<List<Seg>> parts, Widget name, Rectangle cell, Palette pal)
	{
		FontMetrics fm = g.getFontMetrics(FontManager.getRunescapeSmallFont());
		Rectangle nb = name.getBounds();
		List<String> lines = SlotTooltip.wrap(g.getFontMetrics(FontManager.getRunescapeFont()), name.getText(), nb.width);
		r.line = Collections.emptyList();
		int height = 13;
		r.box = new Rectangle(nb.x, cell.y + cell.height - height, cell.x + cell.width - nb.x, height);
		if (lines.size() > 1)
		{
			// the name takes the room: beside a short last line there is some left for the margin alone
			List<Seg> margin = parts.isEmpty() ? r.line : parts.get(0).subList(0, 1);
			int w = Palette.width(fm, margin) + 2;
			int used = g.getFontMetrics(FontManager.getRunescapeFont()).stringWidth(lines.get(lines.size() - 1));
			if (lines.size() == 2 && used + 6 + w <= r.box.width)
			{
				r.box.x += used + 6;
				r.box.y -= 4;
				r.box.width = w;
				r.line = margin;
			}
			return;
		}
		for (int n = parts.size(); n > 0; n--)
		{
			List<Seg> line = SearchLine.line(parts, n, pal);
			if (Palette.width(fm, line) <= r.box.width)
			{
				r.line = line;
				return;
			}
		}
	}
}
