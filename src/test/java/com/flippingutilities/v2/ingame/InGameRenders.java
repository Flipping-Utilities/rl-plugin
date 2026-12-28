package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.model.Option;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.widgets.SlotStateDrawer;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SaleResult;
import com.flippingutilities.v2.live.SlotView;
import java.awt.Dimension;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import javax.imageio.ImageIO;
import net.runelite.client.ui.overlay.Overlay;

/**
 * What the plugin draws in the game, over a reconstructed screen ({@link GameScreen}), at 2x:
 * {@code ./gradlew renderInGame [-Pout=dir] [-Part=dir] [-Ponly=01-slots,05-sell]}. {@code -Part} is a folder with the
 * game's sprites as {@code <id>_0.png} (never committed); without it the game's side is flat shapes.
 * <p>
 * {@code -Pbench} measures a frame of each overlay instead.
 */
public final class InGameRenders
{
	private static final int SCALE = 2;
	static final int AGS = InGameScenes.AGS;

	private InGameRenders()
	{
	}

	public static void main(String[] args) throws IOException
	{
		File art = args.length > 1 && !args[1].isEmpty() ? new File(args[1]) : null;
		if (args.length > 3 && !args[3].isEmpty())
		{
			bench(new GameArt(null));
			return;
		}
		File out = new File(args.length > 0 && !args[0].isEmpty() ? args[0] : "build/ingame");
		out.mkdirs();
		List<String> only = args.length > 2 && !args[2].isEmpty() ? Arrays.asList(args[2].split(",")) : null;
		for (Map.Entry<String, Supplier<GameScreen>> e : shots(new GameArt(art)).entrySet())
		{
			if (only == null || only.contains(e.getKey()))
			{
				ImageIO.write(scaled(e.getValue().get().image), "png", new File(out, e.getKey() + ".png"));
				System.out.println(e.getKey());
			}
		}
	}

	static BufferedImage scaled(BufferedImage im)
	{
		BufferedImage out = new BufferedImage(im.getWidth() * SCALE, im.getHeight() * SCALE, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g.drawImage(im, 0, 0, out.getWidth(), out.getHeight(), null);
		g.dispose();
		return out;
	}

	private static final FlippingConfig DEFAULTS = new FlippingConfig()
	{
	};

	/** The slot borders as {@code SlotStateDrawer} sets them. */
	static String border(SlotView.State s)
	{
		GeSpriteLoader.Border b = SlotStateDrawer.border(SlotState.of(s));
		return b == null ? null : b.name();
	}

	// ------------------------------------------------------------------ the shots

	static Map<String, Supplier<GameScreen>> shots(GameArt art)
	{
		Map<String, Supplier<GameScreen>> m = new LinkedHashMap<>();
		Dimension wide = new Dimension(960, 600);
		m.put("01-slots", () -> slots(art, null, working(), -1));
		m.put("02-slots-busy", () -> slots(art, null, InGameScenes.busy(now()), -1));
		m.put("03-slots-odd", () -> slots(art, null, InGameScenes.odd(now()), -1));
		m.put("04-slots-resizable", () -> slots(art, wide, working(), -1));
		m.put("05-tip-undercut", () -> slots(art, null, working(), 3));
		m.put("06-tip-idle-old", () -> slots(art, null, working(), 1));
		m.put("07-tip-buy-bottom", () -> slots(art, null, working(), 4));
		m.put("08-tip-done", () -> slots(art, null, working(), 2));
		m.put("09-reprice-armed", () -> reprice(art));
		m.put("10-sell", () -> setup(art, null, sell()));
		m.put("11-sell-queued", () -> queued(art, 14_900_000, 215));
		m.put("12-buy", () -> setup(art, null, InGameScenes.setup(working(), now(), AGS, "Armadyl godsword", true, 3, 14_810_001, 61_000_000, 8)));
		m.put("13-sell-unknown", () -> setup(art, null, InGameScenes.setup(working(), now(), InGameScenes.TBOW, "Twisted bow", false, 1, 1_501_999_999L, 0, 8)));
		m.put("14-buy-huge", () -> setup(art, null, InGameScenes.busy(now()), InGameScenes.setup(null, now(), InGameScenes.SCYTHE, "Scythe of vitur (uncharged)", true, 1, 1_598_000_001L, 2_147_000_000L, 8)));
		m.put("15-sell-huge", () -> setup(art, null, InGameScenes.busy(now()), InGameScenes.setup(null, now(), 26378, "Torva platebody (damaged)", false, 2, 498_899_999L, 0, 8)));
		m.put("16-no-prices", () -> setup(art, null, InGameScenes.busy(now()), InGameScenes.setup(null, now(), InGameScenes.BONES, "Bones", true, 1_000, 95, 50_000, 3_000)));
		m.put("17-prompt-price-sell", () -> prompt(art, false, false, sell(), "15,209,999"));
		m.put("18-prompt-price-buy", () -> prompt(art, false, false, buy(), ""));
		m.put("19-prompt-quantity", () -> prompt(art, true, false, buy(), "3"));
		m.put("20-prompt-transparent", () -> prompt(art, false, true, sell(), "15,209,999"));
		m.put("21-search", () -> search(art, false));
		m.put("22-search-transparent", () -> search(art, true));
		m.put("23-hud", () -> world(art, new Dimension(765, 503), working()));
		m.put("24-hud-loss", () -> world(art, new Dimension(765, 503), InGameScenes.busy(now())));
		m.put("25-hud-fresh", () -> world(art, new Dimension(765, 503), InGameScenes.fresh(now())));
		m.put("26-menu-open", () -> menu(art));
		m.put("27-slots-states", () -> slots(art, null, InGameScenes.states(now()), -1));
		m.put("28-reprice-hover", () -> hover(art));
		m.put("29-offer-hover", () -> queued(art, 15_210_000, 230));
		m.put("30-tip-overcut", () -> slots(art, null, InGameScenes.states(now()), 2));
		m.put("31-hud-states", () -> world(art, new Dimension(765, 503), InGameScenes.states(now())));
		return m;
	}

	static long now()
	{
		return System.currentTimeMillis();
	}

	private static LiveSnapshot working()
	{
		return InGameScenes.working(now());
	}

	private static OfferContext sell()
	{
		return InGameScenes.setup(null, now(), AGS, "Armadyl godsword", false, 2, 15_209_999, 61_000_000, 8);
	}

	private static OfferContext buy()
	{
		return InGameScenes.setup(null, now(), AGS, "Armadyl godsword", true, 3, 14_810_001, 61_000_000, 8);
	}

	private static GameScreen slots(GameArt art, Dimension size, LiveSnapshot snap, int hovered)
	{
		GameScreen s = new GameScreen(art, size, false, snap, DEFAULTS);
		s.chat(chat(snap, Palette.LIGHT));
		s.slots(InGameRenders::border, InGameScenes.IDLE);
		s.draw(new SessionHudOverlay(s.loop, s.client));
		if (hovered >= 0)
		{
			Rectangle r = s.slotBounds(hovered);
			s.mouse = new Point(r.x + 60, r.y + 60);
			s.gameTooltip(hovered);
		}
		return s.draw(new SlotStatusOverlay(s.loop, s.client)).tooltips();
	}

	private static GameScreen reprice(GameArt art)
	{
		LiveSnapshot snap = working();
		GameScreen s = new GameScreen(art, null, false, snap, DEFAULTS);
		s.loop.toggleReprice(3, InGameScenes.WHIP);
		s.chat(chat(snap, Palette.LIGHT));
		s.slots(InGameRenders::border, InGameScenes.IDLE);
		Rectangle r = s.slotBounds(3);
		s.mouse = new Point(r.x + 90, r.y + 100);
		return s.draw(new SlotStatusOverlay(s.loop, s.client)).tooltips();
	}

	/** The mouse on Re-price; what it opens (the tooltip) is left out. */
	private static GameScreen hover(GameArt art)
	{
		GameScreen s = new GameScreen(art, null, false, InGameScenes.states(now()), DEFAULTS);
		s.slots(InGameRenders::border, InGameScenes.IDLE);
		Rectangle b = SlotRenderer.reprice(s.slotBounds(0));
		s.mouse = new Point(b.x + 20, b.y + 7);
		return s.draw(new SlotStatusOverlay(s.loop, s.client));
	}

	private static GameScreen menu(GameArt art)
	{
		LiveSnapshot snap = working();
		GameScreen s = new GameScreen(art, null, false, snap, DEFAULTS);
		s.slots(InGameRenders::border, InGameScenes.IDLE);
		Rectangle r = s.slotBounds(3);
		s.mouse = new Point(r.x + 70, r.y + 50);
		s.menuOpen = true;
		s.draw(new SlotStatusOverlay(s.loop, s.client)).tooltips();
		return s.menu(r.x + 5, r.y + 40, "View offer", "Abort offer", "Modify offer", "Cancel");
	}

	private static GameScreen setup(GameArt art, Dimension size, OfferContext c)
	{
		return setup(art, size, working(), c);
	}

	private static GameScreen setup(GameArt art, Dimension size, LiveSnapshot snap, OfferContext c)
	{
		GameScreen s = new GameScreen(art, size, false, snap, DEFAULTS);
		s.chat(chat(snap, Palette.LIGHT));
		s.setup(c);
		return s.draw(new OfferSetupStripOverlay(s.loop, s.client, s.tooltips)).tooltips();
	}

	/** A price chip was clicked and waits for the user to open the price box; the mouse is on it, or on the row at {@code y}. */
	private static GameScreen queued(GameArt art, long price, int y)
	{
		LiveSnapshot snap = working();
		GameScreen s = new GameScreen(art, null, false, snap, DEFAULTS);
		s.chat(chat(snap, Palette.LIGHT));
		OfferContext c = InGameScenes.setup(snap, now(), AGS, "Armadyl godsword", false, 2, price, 61_000_000, 8);
		s.setup(c);
		OfferSetupStripOverlay o = new OfferSetupStripOverlay(s.loop, s.client, s.tooltips);
		for (Chip chip : ChipResolver.resolve(snap, c, s.loop.options(), s.loop.chipSettings(), null).getPrice())
		{
			if (chip.getProperty().equals(Option.WIKI_BUY))
			{
				s.loop.onChipClicked(chip, false);
			}
		}
		Rectangle setup = new Rectangle(s.ge.x + 6, s.ge.y + 40, 472, 258);
		s.mouse = new Point(setup.x + 420, setup.y + y);
		return s.draw(o).tooltips();
	}

	private static GameScreen prompt(GameArt art, boolean quantity, boolean transparent, OfferContext c, String typed)
	{
		LiveSnapshot snap = working();
		GameScreen s = new GameScreen(art, transparent ? new Dimension(765, 503) : null, transparent, snap, DEFAULTS);
		s.setup(c).prompt(quantity, c.isBuy(), typed);
		return s.draw(new OfferSetupStripOverlay(s.loop, s.client, s.tooltips)).tooltips();
	}

	private static GameScreen search(GameArt art, boolean transparent)
	{
		LiveSnapshot snap = InGameScenes.working(now());
		GameScreen s = new GameScreen(art, transparent ? new Dimension(765, 503) : null, transparent, snap, DEFAULTS);
		s.search("a", InGameScenes.results());
		return s.draw(new GeSearchOverlay(s.loop, s.client, id -> id == InGameScenes.NATURE ? 18_000 : id == InGameScenes.BONES ? 3_000 : 8));
	}

	private static GameScreen world(GameArt art, Dimension size, LiveSnapshot snap)
	{
		GameScreen s = new GameScreen(art, size, false, snap, DEFAULTS);
		s.chat(chat(snap, Palette.LIGHT));
		s.draw(new SessionHudOverlay(s.loop, s.client));
		FloatingProfitOverlay f = new FloatingProfitOverlay(s.client);
		for (long profit : new long[]{42_000, 1_010_000, 24_600_000, -184_000})
		{
			f.add(profit);
		}
		return s.draw(f);
	}

	/** The chat lines of a session, as the client draws them. */
	static List<String> chat(LiveSnapshot snap, Palette pal)
	{
		List<String> out = new ArrayList<>();
		for (SaleResult r : snap.getSessionSales())
		{
			String name = snap.position(r.getItemId()).getItemName();
			out.add(FlipChatFormatter.flipMessage(name, r, null, pal));
		}
		SaleResult missing = new SaleResult("acc", InGameScenes.TBOW, "x", 0, 0, 0, 0, 0, 1, 1_480_000_000L, false, null, now(), true);
		out.add(FlipChatFormatter.flipMessage("Twisted bow", missing, null, pal));
		out.add(FlipChatFormatter.plainMessage(FlipChatFormatter.limitResetText("Armadyl godsword", 8)));
		List<String> plain = new ArrayList<>();
		for (String l : out)
		{
			plain.add(l.replace("<colHIGHLIGHT>", "<col=ef1020>").replace("<colNORMAL>", "</col>"));
		}
		return plain.subList(Math.max(0, plain.size() - 7), plain.size());
	}

	// ------------------------------------------------------------------ the cost of a frame

	private static void bench(GameArt art)
	{
		LiveSnapshot snap = InGameScenes.busy(now());
		Map<String, Object[]> cases = new LinkedHashMap<>();
		GameScreen slots = new GameScreen(art, null, false, snap, DEFAULTS).slots(InGameRenders::border, InGameScenes.IDLE);
		cases.put("slots", new Object[]{slots, new SlotStatusOverlay(slots.loop, slots.client)});
		GameScreen hover = new GameScreen(art, null, false, snap, DEFAULTS).slots(InGameRenders::border, InGameScenes.IDLE);
		hover.mouse = new Point(hover.slotBounds(2).x + 50, hover.slotBounds(2).y + 50);
		cases.put("slots, one hovered", new Object[]{hover, new SlotStatusOverlay(hover.loop, hover.client)});
		GameScreen panel = new GameScreen(art, null, false, working(), DEFAULTS).setup(sell());
		cases.put("offer screen", new Object[]{panel, new OfferSetupStripOverlay(panel.loop, panel.client, panel.tooltips)});
		GameScreen prompt = new GameScreen(art, null, false, working(), DEFAULTS).setup(sell()).prompt(false, false, "");
		cases.put("price prompt", new Object[]{prompt, new OfferSetupStripOverlay(prompt.loop, prompt.client, prompt.tooltips)});
		GameScreen hud = new GameScreen(art, null, false, snap, DEFAULTS);
		cases.put("session HUD", new Object[]{hud, new SessionHudOverlay(hud.loop, hud.client)});
		GameScreen search = new GameScreen(art, null, false, working(), DEFAULTS).search("a", InGameScenes.results());
		cases.put("search", new Object[]{search, new GeSearchOverlay(search.loop, search.client, id -> 8)});
		com.sun.management.ThreadMXBean mx = (com.sun.management.ThreadMXBean) java.lang.management.ManagementFactory.getThreadMXBean();
		long me = Thread.currentThread().getId();
		cases.forEach((name, c) ->
		{
			GameScreen s = (GameScreen) c[0];
			Overlay o = (Overlay) c[1];
			int frames = 4_000;
			long best = Long.MAX_VALUE;
			long bytes = 0;
			for (int round = 0; round < 12; round++)
			{
				long a = mx.getThreadAllocatedBytes(me);
				long t = System.nanoTime();
				for (int i = 0; i < frames; i++)
				{
					o.render(s.g);
				}
				t = System.nanoTime() - t;
				bytes = (mx.getThreadAllocatedBytes(me) - a) / frames;
				best = Math.min(best, t / frames);
			}
			System.out.printf("%-20s %6.1f us  %7d bytes%n", name, best / 1000d, bytes);
		});
	}
}
