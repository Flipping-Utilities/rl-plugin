package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.model.Option;
import com.flippingutilities.utilities.Constants;
import com.flippingutilities.v2.live.LedgerLiveProvider;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.LiveTax;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.UiFormat;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.GrandExchangeOffer;
import net.runelite.api.Player;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.gameval.VarClientID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.api.widgets.WidgetType;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.Overlay;
import net.runelite.client.ui.overlay.components.TooltipComponent;
import net.runelite.client.ui.overlay.tooltip.Tooltip;
import net.runelite.client.ui.overlay.tooltip.TooltipManager;

/**
 * A reconstructed game screen: the Grand Exchange window, the chatbox and their widgets at the places the game's own
 * interface scripts put them, drawn as the client draws them, and a {@link Client} that answers from them. The real
 * overlays run on top of it, so a render shows what they do to the real layout. Nothing here logs in to anything.
 */
final class GameScreen
{
	static final int GE_W = 484;
	static final int GE_H = 304;
	private static final Font SMALL = FontManager.getRunescapeSmallFont();
	private static final Font REGULAR = FontManager.getRunescapeFont();
	private static final Font BOLD = FontManager.getRunescapeBoldFont();

	final GameArt art;
	final BufferedImage image;
	final Graphics2D g;
	final boolean resizable;
	/** Where the 3D view is. */
	final Rectangle viewport;
	final Rectangle ge;
	final Rectangle chatbox;
	final LiveSnapshot snap;
	final LiveLoop loop = new LiveLoop();
	final TooltipManager tooltips = new TooltipManager();
	final FlippingConfig config;
	Point mouse;
	GameState state = GameState.LOGGED_IN;
	boolean menuOpen;
	private String typed = "";
	private final boolean transparentChat;
	private final Map<Integer, FakeWidget> widgets = new HashMap<>();
	private final Map<Integer, Integer> varcs = new HashMap<>();
	private final GrandExchangeOffer[] offers = new GrandExchangeOffer[8];
	private final Player player = (Player) Proxy.newProxyInstance(GameScreen.class.getClassLoader(), new Class<?>[]{Player.class}, this::player);
	final Client client = (Client) Proxy.newProxyInstance(GameScreen.class.getClassLoader(), new Class<?>[]{Client.class}, this::client);

	/** @param size null for fixed mode, else the resizable canvas */
	GameScreen(GameArt art, Dimension size, boolean transparentChat, LiveSnapshot snap, FlippingConfig config)
	{
		this.art = art;
		this.snap = snap;
		this.config = config;
		this.transparentChat = transparentChat;
		resizable = size != null;
		int w = resizable ? size.width : 765;
		int h = resizable ? size.height : 503;
		image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
		g = image.createGraphics();
		viewport = resizable ? new Rectangle(0, 0, w, h) : new Rectangle(4, 4, 512, 334);
		int room = resizable ? h - 165 : 334;
		ge = new Rectangle(viewport.x + (viewport.width - GE_W) / 2, viewport.y + Math.max(0, (room - GE_H) / 2), GE_W, GE_H);
		chatbox = new Rectangle(0, h - 165, 519, 142);
		for (int i = 0; i < 8; i++)
		{
			offers[i] = offer(snap.slot(i));
		}
		set("client", client);
		set("config", config);
		set("host", host());
		LedgerLiveProvider p = new LedgerLiveProvider(Runnable::run, System::currentTimeMillis);
		reference(p).set(snap);
		set("provider", p);
		set("chipSettings", ChipResolver.Settings.builder().build());
		world();
	}

	// ------------------------------------------------------------------ the live loop's state

	void set(String field, Object value)
	{
		try
		{
			Field f = LiveLoop.class.getDeclaredField(field);
			f.setAccessible(true);
			f.set(loop, value);
		}
		catch (ReflectiveOperationException e)
		{
			throw new AssertionError(e);
		}
	}

	@SuppressWarnings("unchecked")
	private static AtomicReference<LiveSnapshot> reference(LedgerLiveProvider p)
	{
		try
		{
			Field f = LedgerLiveProvider.class.getDeclaredField("current");
			f.setAccessible(true);
			return (AtomicReference<LiveSnapshot>) f.get(p);
		}
		catch (ReflectiveOperationException e)
		{
			throw new AssertionError(e);
		}
	}

	private static LiveLoop.Host host()
	{
		LiveOptions options = new LiveOptions()
		{
			private final List<Option> all = new java.util.concurrent.CopyOnWriteArrayList<>(OptionMigration.defaults());

			@Override
			public List<Option> options()
			{
				return all;
			}

			@Override
			public String takeInstaMigrationNotice()
			{
				return null;
			}
		};
		com.flippingutilities.v2.live.GeOfferTracker tracker = new com.flippingutilities.v2.live.GeOfferTracker("acc",
			com.flippingutilities.v2.live.SessionState.EMPTY, System::currentTimeMillis, () -> "t");
		return (LiveLoop.Host) Proxy.newProxyInstance(GameScreen.class.getClassLoader(), new Class<?>[]{LiveLoop.Host.class}, (p, m, a) ->
		{
			switch (m.getName())
			{
				case "options":
					return options;
				case "tracker":
					return tracker;
				case "quickLookHovered":
					return false;
				default:
					return null;
			}
		});
	}

	// ------------------------------------------------------------------ the client

	private static GrandExchangeOffer offer(SlotView v)
	{
		return (GrandExchangeOffer) Proxy.newProxyInstance(GameScreen.class.getClassLoader(), new Class<?>[]{GrandExchangeOffer.class}, (p, m, a) ->
			m.getName().equals("getItemId") ? Math.max(0, v.getItemId()) : null);
	}

	private Object client(Object self, Method m, Object[] a)
	{
		switch (m.getName())
		{
			case "getWidget":
				FakeWidget w = widgets.get((Integer) a[0]);
				return w == null ? null : w.proxy;
			case "getGameState":
				return state;
			case "getGrandExchangeOffers":
				return offers;
			case "getMouseCanvasPosition":
				return mouse == null ? new net.runelite.api.Point(-1, -1) : new net.runelite.api.Point(mouse.x, mouse.y);
			case "getCanvasWidth":
				return image.getWidth();
			case "getCanvasHeight":
				return image.getHeight();
			case "isResized":
				return resizable;
			case "isMenuOpen":
				return menuOpen;
			case "getVarcStrValue":
				return typed;
			case "getVarcIntValue":
				return varcs.getOrDefault((Integer) a[0], 0);
			case "getVarbitValue":
				return (Integer) a[0] == VarbitID.CHATBOX_TRANSPARENCY && transparentChat ? 1 : 0;
			case "getLocalPlayer":
				return player;
			case "hashCode":
				return 1;
			case "equals":
				return self == a[0];
			default:
				throw new UnsupportedOperationException(m.toString());
		}
	}

	private Object player(Object self, Method m, Object[] a)
	{
		switch (m.getName())
		{
			case "getWorldLocation":
				return new WorldPoint(3165, 3487, 0);
			case "getLogicalHeight":
				return 200;
			case "getCanvasTextLocation":
				int w = g.getFontMetrics().stringWidth((String) a[1]);
				return new net.runelite.api.Point(viewport.x + (viewport.width - w) / 2, viewport.y + viewport.height / 2 - 60);
			default:
				throw new UnsupportedOperationException(m.toString());
		}
	}

	private FakeWidget widget(int id, Rectangle r, int type)
	{
		FakeWidget w = new FakeWidget(r, type);
		widgets.put(id, w);
		return w;
	}

	// ------------------------------------------------------------------ the screen

	private void world()
	{
		int w = image.getWidth();
		int h = image.getHeight();
		g.setPaint(new java.awt.GradientPaint(0, 0, new Color(0x6F, 0x66, 0x58), 0, viewport.y + viewport.height, new Color(0x58, 0x5E, 0x3E)));
		g.fillRect(0, 0, w, h);
		if (resizable)
		{
			int px = w - 241;
			art.stone(g, px, h - 335, 241, 298);
			g.setColor(new Color(0x2A, 0x23, 0x1B));
			g.drawRect(px, h - 335, 240, 297);
			art.stone(g, px, h - 37, 241, 37);
			g.drawRect(px, h - 37, 240, 36);
		}
		else
		{
			art.stone(g, 516, 0, 249, 503);
			art.stone(g, 0, 0, 516, 4);
			art.stone(g, 0, 0, 4, 338);
			g.setColor(new Color(0x2A, 0x23, 0x1B));
			g.drawRect(516, 0, 248, 502);
			g.drawRect(547, 205, 190, 261);
		}
		if (transparentChat)
		{
			g.setColor(new Color(0, 0, 0, 60));
			g.fillRect(chatbox.x, chatbox.y, chatbox.width, chatbox.height);
		}
		else
		{
			art.tile(g, 1017, chatbox.x, chatbox.y, 519, 142, new Color(0xC8, 0xB8, 0x90));
		}
		art.tile(g, 1018, 0, h - 23, 519, 23, new Color(0x49, 0x40, 0x34));
		widget(InterfaceID.Chatbox.UNIVERSE, new Rectangle(0, chatbox.y, 519, 165), WidgetType.LAYER);
		widget(InterfaceID.GeOffers.UNIVERSE, ge, WidgetType.LAYER).hidden = true;
		widget(InterfaceID.GeOffers.INDEX, new Rectangle(ge.x + 6, ge.y + 40, 472, 258), WidgetType.LAYER).hidden = true;
		widget(InterfaceID.GeOffers.SETUP, new Rectangle(ge.x + 6, ge.y + 40, 472, 258), WidgetType.LAYER).hidden = true;
	}

	/** The chat, oldest line first, in the client's colour tags. */
	GameScreen chat(List<String> lines)
	{
		int y = chatbox.y + 114 - (lines.size() - 1) * 14;
		for (String l : lines)
		{
			GameArt.text(g, l, REGULAR, transparentChat ? Color.WHITE : Color.BLACK, chatbox.x + 7, y, transparentChat);
			y += 14;
		}
		GameArt.text(g, "Novitas: <col=" + (transparentChat ? "9090ff" : "0000ff") + ">*</col>", REGULAR, transparentChat ? Color.WHITE : Color.BLACK,
			chatbox.x + 7, chatbox.y + 133, transparentChat);
		return this;
	}

	/** Which of the plugin's border colours a slot has (the slot borders are the game's widgets with other sprites). */
	interface Borders
	{
		String of(SlotView.State state);
	}

	/** The GE window with its eight slots. */
	GameScreen slots(Borders borders, long idle)
	{
		art.window(g, ge, "Grand Exchange");
		widgets.get(InterfaceID.GeOffers.UNIVERSE).hidden = false;
		FakeWidget index = widgets.get(InterfaceID.GeOffers.INDEX);
		index.hidden = false;
		widgets.get(InterfaceID.GeOffers.SETUP).hidden = true;
		Rectangle in = index.bounds;
		topButton(in.x + 3, in.y - 1, "Repeat Offer");
		topButton(in.x + in.width - 88, in.y - 1, "Collect");
		GameArt.centred(g, "Select an offer slot to set up or view an offer.", SMALL, GameArt.ORANGE, new Rectangle(in.x, in.y, in.width, 20), true);
		int[] xs = {3, 120, 237, 354};
		long now = System.currentTimeMillis();
		for (int i = 0; i < 8; i++)
		{
			Rectangle r = new Rectangle(in.x + xs[i % 4], in.y + (i < 4 ? 26 : 144), 115, 110);
			widget(InterfaceID.GeOffers.INDEX_0 + i, r, WidgetType.LAYER);
			SlotView v = snap.slot(i);
			SlotView.State s = v.state(now, idle);
			drawSlot(r, v, s == SlotView.State.EMPTY ? null : borders.of(s));
		}
		return this;
	}

	private void topButton(int x, int y, String text)
	{
		art.stone(g, x, y, 85, 22);
		g.setColor(new Color(0x2A, 0x23, 0x1B));
		g.drawRect(x, y, 84, 21);
		GameArt.centred(g, text, SMALL, Color.WHITE, new Rectangle(x, y, 85, 22), true);
	}

	private void drawSlot(Rectangle r, SlotView v, String set)
	{
		art.panel(g, r, 25, set);
		boolean empty = v.getPhase() == SlotView.Phase.EMPTY;
		GameArt.centred(g, empty ? "Empty" : v.isBuy() ? "Buy" : "Sell", BOLD, GameArt.ORANGE, new Rectangle(r.x, r.y, r.width, 25), true);
		if (empty)
		{
			for (int k = 0; k < 2; k++)
			{
				art.tile(g, 1110, r.x + 14 + k * 52, r.y + 44, 35, 35, new Color(0x64, 0x57, 0x48));
				GameArt.centred(g, k == 0 ? "Buy" : "Sell", SMALL, GameArt.ORANGE, new Rectangle(r.x + 14 + k * 52, r.y + 44, 35, 35), true);
			}
			return;
		}
		art.itemBox(g, set, r.x + 4, r.y + 32);
		art.icon(g, v.getItemId(), r.x + 6, r.y + 34);
		FontMetrics fm = g.getFontMetrics(SMALL);
		int y = r.y + 34 + 10;
		for (String line : wrap(fm, v.getItemName(), 65))
		{
			GameArt.text(g, line, SMALL, GameArt.YELLOW, r.x + 46, y, true);
			y += 12;
		}
		art.tile(g, 1043, r.x + 90, r.y + 52, 22, 22, new Color(0x64, 0x57, 0x48)); // the plugin's magnifier, a widget
		boolean done = v.getPhase() == SlotView.Phase.DONE;
		int w = v.getTotalQty() == 0 ? 0 : (int) (105 * v.getFilledQty() / v.getTotalQty());
		g.setColor(Color.BLACK);
		g.drawRect(r.x + 4, r.y + 74, 106, 14);
		g.setColor(new Color(0, 0, 0, 90));
		g.fillRect(r.x + 5, r.y + 75, 105, 13);
		boolean cancelled = done && v.getFilledQty() < v.getTotalQty();
		g.setColor(cancelled ? new Color(0x8F, 0, 0) : done ? new Color(0, 0x5F, 0) : new Color(0xD8, 0x80, 0x20));
		g.fillRect(r.x + 5, r.y + 75, cancelled ? 105 : w, 13);
		g.setColor(new Color(0, 0, 0, 50));
		g.fillRect(r.x + 5, r.y + 75, 105, 3);
		g.fillRect(r.x + 5, r.y + 78, 3, 10);
		long p = v.getListedPrice();
		String price = (p < 100_000 ? UiFormat.exact(p) : UiFormat.gp(p)) + " coins";
		GameArt.centred(g, price, SMALL, GameArt.ORANGE, new Rectangle(r.x + 3, r.y + 89, r.width - 6, 18), true);
	}

	/** The game's own yellow tooltip on a slot, half a second after the mouse got there: under the slot, above it when the window has no room. */
	GameScreen gameTooltip(int slot)
	{
		SlotView v = snap.slot(slot);
		Rectangle r = widgets.get(InterfaceID.GeOffers.INDEX_0 + slot).bounds;
		String a = (v.isBuy() ? "Buying: " : "Selling: ") + v.getItemName();
		String b = UiFormat.exact(v.getFilledQty()) + " / " + UiFormat.exact(v.getTotalQty());
		FontMetrics fm = g.getFontMetrics(REGULAR);
		int w = Math.max(fm.stringWidth(a), fm.stringWidth(b)) + 6;
		int y = slot < 4 ? r.y + r.height + 5 : r.y - 5 - 32;
		int x = Math.min(r.x + 5, ge.x + ge.width - w - 8);
		g.setColor(new Color(0xFF, 0xFF, 0xA0));
		g.fillRect(x, y, w, 32);
		g.setColor(Color.BLACK);
		g.drawRect(x, y, w - 1, 31);
		GameArt.text(g, a, REGULAR, Color.BLACK, x + 3, y + 14, false);
		GameArt.text(g, b, REGULAR, Color.BLACK, x + 3, y + 27, false);
		return this;
	}

	/** The "Set up offer" panel. */
	GameScreen setup(OfferContext c)
	{
		set("context", c);
		art.window(g, ge, "Grand Exchange");
		widgets.get(InterfaceID.GeOffers.INDEX).hidden = true;
		widgets.get(InterfaceID.GeOffers.UNIVERSE).hidden = false;
		FakeWidget setup = widgets.get(InterfaceID.GeOffers.SETUP);
		setup.hidden = false;
		int x = setup.bounds.x;
		int y = setup.bounds.y;
		int width = 472;
		int inner = width - 6;
		art.panel(g, new Rectangle(x + 3, y, 150, 91), 25, null);
		GameArt.centred(g, c.isBuy() ? "Buy offer" : "Sell offer", BOLD, GameArt.ORANGE, new Rectangle(x + 3, y + 2, 150, 23), true);
		art.itemBox(g, null, x + 58, y + 31);
		art.icon(g, c.getItemId(), x + 60, y + 33);
		art.panel(g, new Rectangle(x + 152, y, inner - 149, 91), 0, null);
		GameArt.text(g, c.getItemName(), BOLD, GameArt.ORANGE, x + 162, y + 19, true);
		GameArt.text(g, "The item's examine text stands here.", SMALL, GameArt.YELLOW, x + 162, y + 40, true);
		art.panel(g, new Rectangle(x + 3, y + 93, 213, 76), 0, null);
		art.panel(g, new Rectangle(x + 215, y + 93, inner - 212, 76), 0, null);
		GameArt.centred(g, "Quantity:", BOLD, GameArt.ORANGE, new Rectangle(x + 3, y + 95, 213, 23), true);
		GameArt.centred(g, "Price per item:", BOLD, GameArt.ORANGE, new Rectangle(x + 215, y + 95, inner - 212, 23), true);
		art.textBox(g, x + 33, y + 118, 153);
		art.textBox(g, x + 245, y + 118, inner - 212 - 60);
		text(setup, UiFormat.exact(c.getQuantity()), 3, 118, 213, 20, GameArt.YELLOW);
		text(setup, c.getPrice() == 1 ? "1 coin" : UiFormat.exact(c.getPrice()) + " coins", 215, 118, inner - 212, 20, GameArt.YELLOW);
		String[] quantity = {"+1", "+10", "+100", c.isBuy() ? "+1K" : "All", "..."};
		String[] price = {"-10%", "-5%", "", "...", "+5%", "+10%"};
		String[] priceActions = {"-10%", "-5%", "Guide price", "Enter price", "+5%", "+10%"};
		for (int i = 0; i < quantity.length; i++)
		{
			button(setup, 10 + 41 * i, quantity[i], i == 4 ? "Enter quantity" : quantity[i]);
		}
		for (int i = 0; i < price.length; i++)
		{
			button(setup, 222 + 41 * i, price[i], priceActions[i]);
			if (price[i].isEmpty())
			{
				art.tile(g, 1112, x + 222 + 41 * i + 8, y + 136 + 8, 20, 18, null);
			}
		}
		art.textBox(g, x + 30, y + 172, width - 60);
		text(setup, total(c), 0, 172, width, 20, Color.WHITE);
		art.tile(g, 995, x, y + 178, width, 32, null);
		Rectangle confirm = new Rectangle(x + 160, y + 209, 152, 40);
		widget(InterfaceID.GeOffers.SETUP_CONFIRM, confirm, WidgetType.LAYER);
		art.button(g, confirm);
		GameArt.centred(g, "Confirm", BOLD, Color.WHITE, confirm, true);
		Rectangle back = new Rectangle(ge.x + 17, ge.y + 257, 30, 23);
		widget(InterfaceID.GeOffers.BACK, back, WidgetType.GRAPHIC);
		art.tile(g, 1122, back.x, back.y, 30, 23, new Color(0x7A, 0x6A, 0x50));
		return this;
	}

	/** The total as the game writes it: a sell's after its tax, with the sum in brackets. */
	static String total(OfferContext c)
	{
		long gross = c.getPrice() * c.getQuantity();
		if (c.isBuy())
		{
			return UiFormat.exact(gross) + " coins";
		}
		long tax = c.getPrice() - LiveTax.netUnit(c.getItemId(), c.getPrice(), c.getNowMs());
		if (tax == 0)
		{
			return UiFormat.exact(gross) + " coins <col=9f9f9f>(no fee expected)</col>";
		}
		return UiFormat.exact(gross - tax * c.getQuantity()) + " coins <col=9f9f9f>(" + UiFormat.exact(gross) + " - "
			+ (tax < 5_000_000 ? "2%" : "5,000,000 per item") + ")</col>";
	}

	private void text(FakeWidget parent, String text, int x, int y, int w, int h, Color c)
	{
		FakeWidget t = parent.child(x, y, w, h, WidgetType.TEXT);
		t.text = text;
		boolean wide = GameArt.width(g.getFontMetrics(BOLD), text) > w - 8;
		GameArt.centred(g, text, wide ? REGULAR : BOLD, c, t.bounds, true);
	}

	private void button(FakeWidget setup, int x, String label, String action)
	{
		FakeWidget b = setup.child(x, 136, 35, 35, WidgetType.GRAPHIC);
		b.actions = new String[]{action};
		art.tile(g, 1110, b.bounds.x, b.bounds.y, 35, 35, new Color(0x64, 0x57, 0x48));
		if (!label.isEmpty())
		{
			GameArt.centred(g, label, SMALL, GameArt.ORANGE, b.bounds, true);
		}
	}

	/** The price or quantity prompt in the chatbox, with what was typed so far. */
	GameScreen prompt(boolean quantity, boolean buy, String typed)
	{
		this.typed = typed.replace(",", "");
		set("prompt", quantity ? GeClient.Prompt.QUANTITY : GeClient.Prompt.PRICE);
		varcs.put(VarClientID.MESLAYERMODE, quantity ? Constants.MESLAYER_MODE_INT_INPUT : Constants.MESLAYER_MODE_LONG_INPUT);
		Rectangle layer = messageLayer();
		String q = quantity ? "How many do you wish to " + (buy ? "buy?" : "sell?") : "Set a price for each item:";
		GameArt.centred(g, q, BOLD, transparentChat ? Color.WHITE : Color.BLACK, new Rectangle(layer.x, layer.y + 46, layer.width, 20), transparentChat);
		GameArt.centred(g, typed + "*", BOLD, transparentChat ? new Color(0x80, 0x80, 0xFF) : new Color(0, 0, 0x80),
			new Rectangle(layer.x, layer.y + 76, layer.width, 20), transparentChat);
		return this;
	}

	private Rectangle messageLayer()
	{
		Rectangle r = new Rectangle(chatbox.x + 7, chatbox.y + 7, 505, 128);
		widget(InterfaceID.Chatbox.MES_LAYER, r, WidgetType.LAYER);
		return r;
	}

	/** The item search under a "Set up offer" without an item. */
	GameScreen search(String typed, Map<Integer, String> results)
	{
		varcs.put(VarClientID.MESLAYERMODE, GeSearchOverlay.GE_SEARCH_INPUT);
		Rectangle layer = messageLayer();
		Color text = transparentChat ? Color.WHITE : Color.BLACK;
		GameArt.text(g, "What would you like to buy? " + typed + "*", BOLD, text, layer.x + 5, layer.y + 15, transparentChat);
		g.setColor(new Color(0x5A, 0x50, 0x40));
		g.drawLine(layer.x, layer.y + 21, layer.x + layer.width, layer.y + 21);
		widget(InterfaceID.Chatbox.MES_LAYER_SCROLLAREA, new Rectangle(layer.x, layer.y + 24, layer.width - 16, 102), WidgetType.LAYER);
		FakeWidget contents = widget(InterfaceID.Chatbox.MES_LAYER_SCROLLCONTENTS, new Rectangle(layer.x, layer.y + 24, layer.width - 20, 102), WidgetType.LAYER);
		int w = contents.bounds.width / 3;
		int i = 0;
		for (Map.Entry<Integer, String> e : results.entrySet())
		{
			int x = contents.bounds.width - w * (3 - i % 3);
			int y = 32 * (i / 3);
			contents.child(x, y, w, 32, WidgetType.RECTANGLE);
			FakeWidget name = contents.child(x + 40, y, w - 40, 32, WidgetType.TEXT);
			name.text = e.getValue();
			FakeWidget icon = contents.child(x, y, 36, 32, WidgetType.GRAPHIC);
			icon.itemId = e.getKey();
			if (y < 102)
			{
				art.icon(g, e.getKey(), icon.bounds.x, icon.bounds.y);
				List<String> lines = wrap(g.getFontMetrics(REGULAR), e.getValue(), w - 40);
				int base = GameArt.baseline(REGULAR, name.bounds) - (lines.size() - 1) * 6;
				for (String l : lines)
				{
					GameArt.text(g, l, REGULAR, text, name.bounds.x, base, false);
					base += 12;
				}
			}
			i++;
		}
		return this;
	}

	/** The right-click menu of a slot over whatever is there. */
	GameScreen menu(int x, int y, String... entries)
	{
		menuOpen = true;
		g.setColor(new Color(0x5D, 0x54, 0x47));
		g.fillRect(x, y, 130, 22 + entries.length * 15);
		g.setColor(Color.BLACK);
		g.fillRect(x + 1, y + 1, 128, 16);
		g.drawRect(x + 1, y + 18, 127, 2 + entries.length * 15);
		GameArt.text(g, "Choose Option", BOLD, new Color(0x5D, 0x54, 0x47), x + 3, y + 14, false);
		for (int i = 0; i < entries.length; i++)
		{
			GameArt.text(g, entries[i], BOLD, Color.WHITE, x + 3, y + 32 + i * 15, true);
		}
		return this;
	}

	// ------------------------------------------------------------------ the overlays

	/** Draws a frame of an overlay, in the place RuneLite gives it. */
	GameScreen draw(Overlay o)
	{
		Graphics2D g2 = (Graphics2D) g.create();
		if (o.getPosition() == net.runelite.client.ui.overlay.OverlayPosition.TOP_LEFT)
		{
			g2.translate(viewport.x + 5, viewport.y + 20);
			o.setBounds(new Rectangle(viewport.x + 5, viewport.y + 20, 0, 0));
		}
		g2.setFont(REGULAR);
		o.render(g2);
		g2.dispose();
		return this;
	}

	/** RuneLite's tooltips, beside the mouse as its tooltip overlay puts them. */
	GameScreen tooltips()
	{
		for (Tooltip t : tooltips.getTooltips())
		{
			if (t.getText() == null)
			{
				continue;
			}
			TooltipComponent c = new TooltipComponent();
			c.setText(t.getText());
			c.setModIcons(null);
			Graphics2D off = new BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB).createGraphics();
			off.setFont(REGULAR);
			c.setPosition(new Point(0, 0));
			Dimension d = c.render(off);
			int x = Math.max(0, Math.min(mouse.x, image.getWidth() - d.width));
			int y = mouse.y + 24 + d.height > image.getHeight() ? mouse.y - d.height : mouse.y + 24;
			g.setFont(REGULAR);
			c.setPosition(new Point(x, y));
			c.render(g);
		}
		tooltips.clear();
		return this;
	}

	Rectangle slotBounds(int i)
	{
		return widgets.get(InterfaceID.GeOffers.INDEX_0 + i).bounds;
	}

	private static List<String> wrap(FontMetrics fm, String text, int width)
	{
		List<String> out = new ArrayList<>();
		String line = "";
		for (String word : text.split(" "))
		{
			String next = line.isEmpty() ? word : line + " " + word;
			if (!line.isEmpty() && fm.stringWidth(next) > width)
			{
				out.add(line);
				line = word;
			}
			else
			{
				line = next;
			}
		}
		out.add(line);
		return out;
	}
}
