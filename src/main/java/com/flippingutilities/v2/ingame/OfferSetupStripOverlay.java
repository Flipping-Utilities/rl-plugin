package com.flippingutilities.v2.ingame;

import com.flippingutilities.ui.widgets.ChartLayer;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.ui.UiFormat;
import com.flippingutilities.v2.ui.components.Seg;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.widgets.Widget;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.tooltip.Tooltip;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;

/**
 * Prices and quantities to choose from while an offer is set up, and what the offer makes: on the "Set up offer" panel, and
 * in the chatbox while it asks for a price or quantity (places: {@link StripLayout}).
 * <p>
 * In the price or quantity box, a chip types its value into the box the user opened (they press Enter). On the panel a chip
 * only marks its value: it is typed in when the user opens that box themselves, and the game's button for it is highlighted.
 * Nothing is ever confirmed for the user.
 */
class OfferSetupStripOverlay extends ClickOverlay
{
	/** What is drawn, until an input changes. */
	private static final class View
	{
		final boolean prompt;
		final StripLayout.Placement place;
		final List<Rectangle> boxes = new ArrayList<>(8);
		final List<Chip> chips = new ArrayList<>(8);
		final List<Seg> market;
		final List<List<Seg>> outcome;
		/** What the offer has now. */
		final long price;
		final long quantity;

		View(boolean prompt, StripLayout.Placement place, List<Chip> prices, List<Chip> quantities, List<Seg> market, List<List<Seg>> outcome, OfferContext ctx)
		{
			this.prompt = prompt;
			this.place = place;
			this.market = market;
			this.outcome = outcome;
			this.price = ctx.getPrice();
			this.quantity = ctx.getQuantity();
			add(prices, place.getPrices());
			add(quantities, place.getQuantities());
		}

		private void add(List<Chip> c, List<Rectangle> r)
		{
			int n = Math.min(c.size(), r.size());
			chips.addAll(c.subList(0, n));
			boxes.addAll(r.subList(0, n));
		}
	}

	private final TooltipManager tooltips;
	private final ChipCache cache = new ChipCache();
	private final ChartLayer chipLayer = new ChartLayer();
	private final ChartLayer quantityLayer = new ChartLayer();
	private final ChartLayer outcomeLayer = new ChartLayer();
	private List<Object> key;
	private View view;
	/** The panel's widgets, looked through again when they change and once a second. */
	private List<Object> panelKey;
	private StripLayout.Placement panel = StripLayout.Placement.NONE;

	OfferSetupStripOverlay(LiveLoop loop, Client client, TooltipManager tooltips)
	{
		super(loop, client);
		this.tooltips = tooltips;
		setPriority(PRIORITY_HIGH);
	}

	@Override
	public Dimension render(Graphics2D g)
	{
		// the setup itself (context, prompt) is tracked by the live loop on game events, so the option hotkeys work whether or
		// not the strip is drawn; this only draws it
		OfferContext ctx = loop.context();
		if (ctx == null || !loop.config().offerStripEnabled() || client.getGameState() != GameState.LOGGED_IN || !GeClient.setupOpen(client))
		{
			noHits();
			return null;
		}
		View v = view(g, ctx);
		Point mouse = mouse();
		int hover = -1;
		List<Hit> hits = list();
		for (int i = 0; i < v.boxes.size(); i++)
		{
			Chip c = v.chips.get(i);
			hover = mouse != null && v.boxes.get(i).contains(mouse) ? i : hover;
			if (mouse != null)
			{
				hits.add(new Hit(v.boxes.get(i), () -> loop.onChipClicked(c, v.prompt)));
			}
		}
		hits(hits);
		draw(g, v, hover);
		if (!v.prompt)
		{
			highlight(g, loop.pending(false), "Enter price");
			highlight(g, loop.pending(true), "Enter quantity");
		}
		if (hover >= 0)
		{
			tooltip(v.chips.get(hover), v.prompt);
		}
		return null;
	}

	private View view(Graphics2D g, OfferContext ctx)
	{
		GeClient.Prompt prompt = loop.prompt();
		boolean inPrompt = prompt != GeClient.Prompt.NONE;
		boolean quantity = prompt == GeClient.Prompt.QUANTITY;
		LiveLoop.Pending pp = loop.pending(false);
		LiveLoop.Pending pq = loop.pending(true);
		LiveSnapshot snap = loop.snapshot();
		ChipResolver.ChipSet set = cache.chipSet(snap, ctx, loop.options(), loop.chipSettings(), loop.preselectFor(ctx));
		// what the offer makes, with the number in the open box or the chosen one in place of the offer's
		Long typed = inPrompt ? UiFormat.parseGp(client.getVarcStrValue(VarClientID.MESLAYERINPUT)) : null;
		Long price = inPrompt ? quantity ? null : typed : pp == null ? null : Long.valueOf(pp.getValue());
		Long amount = inPrompt ? quantity ? typed : null : pq == null ? null : Long.valueOf(pq.getValue());
		List<List<Seg>> outcome = cache.outcome(snap, ctx, price, amount);
		Widget layer = inPrompt ? client.getWidget(InterfaceID.Chatbox.MES_LAYER) : null;
		Object place = inPrompt ? layer == null || layer.isHidden() ? null : layer.getBounds() : panel(ctx.getNowMs());
		List<Object> next = Arrays.asList(prompt, place, pp, pq);
		View v = view;
		if (v == null || !next.equals(key) || lastSet != set || v.outcome != outcome || v.price != ctx.getPrice() || v.quantity != ctx.getQuantity())
		{
			if (inPrompt)
			{
				List<Chip> chips = OfferStripModel.withValue(quantity ? set.getQuantity() : set.getPrice(), Integer.MAX_VALUE);
				StripLayout.Placement p = place == null ? StripLayout.Placement.NONE : StripLayout.chatbox((Rectangle) place, widths(g, chips));
				v = new View(true, p, chips, Collections.emptyList(), set.getMarket(), outcome, ctx);
			}
			else
			{
				List<Chip> quantities = set.getQuantity().stream().filter(c -> ChipResolver.onPanel(c, ctx.isBuy())).collect(Collectors.toList());
				v = new View(false, panel, OfferStripModel.onPanel(set.getPrice(), panel.getPrices().size(), pp),
					OfferStripModel.onPanel(quantities, panel.getQuantities().size(), pq), Collections.emptyList(), outcome, ctx);
			}
			view = v;
			key = next;
			lastSet = set;
		}
		return v;
	}

	private ChipResolver.ChipSet lastSet;

	private static int[] widths(Graphics2D g, List<Chip> chips)
	{
		FontMetrics fm = g.getFontMetrics(FontManager.getRunescapeSmallFont());
		return chips.stream().mapToInt(c -> StripLayout.chipWidth(fm, c)).toArray();
	}

	private void draw(Graphics2D g, View v, int hover)
	{
		StripLayout.Placement p = v.place;
		List<Object> content = Arrays.asList(v, hover);
		if (v.prompt)
		{
			if (p.getMarket() == null)
			{
				return;
			}
			Rectangle top = p.getMarket().union(new Rectangle(p.getMarket().x, p.getMarket().y - StripLayout.CHIP_H - 1, 1, 1));
			top.grow(3, 2);
			chipLayer.draw(g, top, content, 0, 1, g2 ->
			{
				StripRenderer.plate(g2, top);
				chips(g2, v, hover);
				StripRenderer.line(g2, v.market, p.getMarket());
			});
		}
		else
		{
			area(g, chipLayer, p.getPrices(), v, hover, content);
			area(g, quantityLayer, p.getQuantities(), v, hover, content);
		}
		if (p.getOutcome() != null && !v.outcome.isEmpty())
		{
			outcomeLayer.draw(g, p.getOutcome(), v, 0, 1, g2 ->
			{
				if (v.prompt)
				{
					StripRenderer.plate(g2, p.getOutcome());
				}
				StripRenderer.centred(g2, v.outcome, p.getOutcome());
			});
		}
	}

	private static void area(Graphics2D g, ChartLayer layer, List<Rectangle> cells, View v, int hover, List<Object> content)
	{
		if (!cells.isEmpty() && !v.boxes.isEmpty())
		{
			layer.draw(g, cells.get(0).union(cells.get(cells.size() - 1)), content, 0, 1, g2 -> chips(g2, v, hover));
		}
	}

	private static void chips(Graphics2D g, View v, int hover)
	{
		for (int i = 0; i < v.boxes.size(); i++)
		{
			Chip c = v.chips.get(i);
			StripRenderer.chip(g, v.boxes.get(i), c, i == hover, c.getValue() == (c.isQuantity() ? v.quantity : v.price));
		}
	}

	private void highlight(Graphics2D g, LiveLoop.Pending chosen, String action)
	{
		Rectangle b = chosen == null ? null : GeClient.setupButton(client, action);
		if (b != null)
		{
			StripRenderer.highlight(g, b);
		}
	}

	/** What a click does, and how old an old price is; in the box a click just fills it in, so nothing is said. */
	private void tooltip(Chip c, boolean prompt)
	{
		String age = c.getAge() == null ? "" : "Wiki price from " + c.getAge() + " ago";
		String box = c.isQuantity() ? "quantity" : "price";
		String use = prompt ? "" : loop.isChosen(c) ? "Now open the " + box + " box" : "Fills the " + box + " box when you open it";
		if (!age.isEmpty() || !use.isEmpty())
		{
			tooltips.add(new Tooltip(use + (use.isEmpty() || age.isEmpty() ? "" : "</br>") + age));
		}
	}

	private StripLayout.Placement panel(long now)
	{
		Widget setup = client.getWidget(InterfaceID.GeOffers.SETUP);
		Widget confirm = client.getWidget(InterfaceID.GeOffers.SETUP_CONFIRM);
		if (setup == null || confirm == null || confirm.isHidden())
		{
			panelKey = null;
			return panel = StripLayout.Placement.NONE;
		}
		Widget[] children = setup.getDynamicChildren();
		Widget back = client.getWidget(InterfaceID.GeOffers.BACK);
		List<Object> k = Arrays.asList(setup.getBounds(), confirm.getBounds(), children == null ? 0 : children.length, back == null || back.isHidden(), now / 1000);
		if (!k.equals(panelKey))
		{
			panelKey = k;
			List<Rectangle> occupied = new ArrayList<>();
			if (back != null && !back.isHidden())
			{
				occupied.add(back.getBounds());
			}
			Rectangle total = null;
			for (Widget c : children == null ? new Widget[0] : children)
			{
				if (c == null || c.isHidden())
				{
					continue;
				}
				if (GeClient.pressable(c))
				{
					occupied.add(c.getBounds());
				}
				// the lowest line about coins is the offer's total: "673 coins", with a sell's tax behind it
				if (c.getType() == WidgetType.TEXT && c.getText() != null && c.getText().contains(" coin") && (total == null || c.getBounds().y > total.y))
				{
					total = c.getBounds();
				}
			}
			panel = StripLayout.panel(setup.getBounds(), confirm.getBounds(), occupied, total);
		}
		return panel;
	}
}
