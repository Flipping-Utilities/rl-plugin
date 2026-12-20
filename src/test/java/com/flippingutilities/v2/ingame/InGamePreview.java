package com.flippingutilities.v2.ingame;

import com.flippingutilities.v2.live.LiveSnapshot;
import com.flippingutilities.v2.live.SlotView;
import net.runelite.client.ui.FontManager;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Offscreen renders of the W11 in-game surfaces, for review without logging in. The game interface underneath is a
 * stand-in drawn at the real widget geometry from the game cache (GE window 484x304, slots 115x110, setup panel
 * 472x258 with Confirm at 160,209), so placement and sizes are true to the game; only the game's own art is
 * approximated. Run {@link #main} or the {@code InGameRenderTest} to regenerate docs/v2/renders/w11/.
 */
public class InGamePreview
{
	static final Color GE_BG = new Color(0x48, 0x3E, 0x33);
	static final Color GE_DARK = new Color(0x2E, 0x27, 0x20);
	static final Color GE_LINE = new Color(0x1E, 0x19, 0x14);
	static final Color GE_ORANGE = new Color(0xFF, 0x98, 0x1F);
	static final Color GE_TEXT = new Color(0xFF, 0xB8, 0x3F);
	static final Color CHAT_BG = new Color(0xD8, 0xC8, 0xA0);
	static final long IDLE = 15 * 60_000L;

	public static void main(String[] args) throws IOException
	{
		File dir = new File(args.length > 0 ? args[0] : "docs/v2/renders/w11");
		renderAll(dir);
	}

	public static List<File> renderAll(File dir) throws IOException
	{
		dir.mkdirs();
		List<File> out = new ArrayList<>();
		LiveSnapshot snap = W11Fixtures.snapshot();
		out.add(write(slots(snap, -1, false), dir, "01-slot-overlay.png"));
		out.add(write(slots(snap, 1, false), dir, "02-slot-tooltip-outbid.png"));
		out.add(write(setupPanel(snap, false), dir, "03-offer-panel-sell.png"));
		out.add(write(chatboxPrompt(snap, false), dir, "04-offer-prompt-sell.png"));
		out.add(write(chatboxPrompt(snap, true), dir, "05-offer-prompt-buy.png"));
		out.add(write(setupPanel(snap, true), dir, "06-offer-panel-buy.png"));
		out.add(write(hudAndChat(snap), dir, "07-hud-and-chat.png"));
		out.add(write(searchResults(snap), dir, "08-ge-search-line.png"));
		out.add(write(chartLines(snap), dir, "09-chart-lines.png"));
		out.add(write(floatingProfit(), dir, "10-floating-profit.png"));
		out.add(write(disabledChipReason(snap), dir, "11-chip-without-data.png"));
		out.add(write(slots(snap, 3, true), dir, "12-reprice-armed.png"));
		return out;
	}

	static BufferedImage searchResults(LiveSnapshot snap)
	{
		BufferedImage img = new BufferedImage(535, 150, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		Rectangle chat = new Rectangle(8, 8, 519, 130);
		g.setColor(CHAT_BG);
		g.fillRect(chat.x, chat.y, chat.width, chat.height);
		g.setFont(FontManager.getRunescapeBoldFont());
		// what the game lists for "godsw": only matches (the plugin adds a line under each, it adds no items)
		StripRenderer.shadowText(g, "What would you like to buy? godsw*", chat.x + 8, chat.y + 18, Color.BLACK);
		int[] ids = {W11Fixtures.AGS, 11804, 11806, 11808, 26233, 11818};
		String[] names = {"Armadyl godsword", "Bandos godsword", "Saradomin godsword", "Zamorak godsword", "Ancient godsword", "Godsword shard 1"};
		int[] limits = {8, 8, 8, 8, 8, 8};
		// stand-in result cells (3 per row, icon + name), with the line drawn as GeSearchOverlay does
		for (int i = 0; i < ids.length; i++)
		{
			Rectangle cell = new Rectangle(chat.x + 8 + (i % 3) * 168, chat.y + 30 + (i / 3) * 40, 164, 36);
			g.setColor(new Color(0xC8, 0xB8, 0x90));
			g.fillRect(cell.x, cell.y, cell.width, cell.height);
			g.drawImage(icon(ids[i], names[i]), cell.x, cell.y + 2, null);
			g.setFont(FontManager.getRunescapeFont());
			Rectangle nb = new Rectangle(cell.x + 38, cell.y + 2, 120, 16);
			StripRenderer.shadowText(g, names[i], nb.x, nb.y + 13, Color.BLACK);
			g.setFont(FontManager.getRunescapeSmallFont());
			FontMetrics fm = g.getFontMetrics();
			Palette pal = Palette.forBackground(new Color(0xC8, 0xB8, 0x90));
			List<SearchLine.Part> parts = SearchLine.parts(snap, ids[i], limits[i], W11Fixtures.NOW, pal);
			int x = nb.x;
			int maxX = cell.x + cell.width - 3;
			while (!parts.isEmpty() && x + fm.stringWidth(SearchLine.text(parts)) > maxX)
			{
				parts = parts.subList(0, parts.size() - 1);
			}
			SearchLine.draw(g, parts, x, cell.y + 30, pal);
		}
		g.dispose();
		return img;
	}

	static BufferedImage chartLines(LiveSnapshot snap)
	{
		BufferedImage img = new BufferedImage(535, 220, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		g.setColor(com.flippingutilities.ui.uiutilities.CustomColors.CHART_PANEL_BG);
		g.fillRect(8, 8, 519, 204);
		long realNow = System.currentTimeMillis() / 1000;
		java.util.List<com.flippingutilities.model.TimeseriesPoint> pts = new ArrayList<>();
		java.util.Random r = new java.util.Random(7);
		long high = 15_150_000;
		long low = 14_760_000;
		for (int i = 0; i < 288; i++)
		{
			high += r.nextInt(30_001) - 14_700;
			low += r.nextInt(30_001) - 14_700;
			pts.add(new com.flippingutilities.model.TimeseriesPoint(realNow - (288 - i) * 300L, high, Math.min(low, high - 60_000)));
		}
		com.flippingutilities.ui.widgets.TimeSeriesChart chart = new com.flippingutilities.ui.widgets.TimeSeriesChart(
			com.flippingutilities.ui.widgets.ChartConfig.builder().labelFont(FontManager.getRunescapeSmallFont()).build());
		chart.setDataSeries(new com.flippingutilities.model.TimeseriesResponse(pts), com.flippingutilities.model.Timestep.FIVE_MINUTES,
			15_200_000L);
		ChartLines lines = ChartLines.of(snap, W11Fixtures.AGS);
		// the fixture's fills are days old; shift them into the last 24h so they show on this 1-day chart
		long shift = realNow - W11Fixtures.NOW / 1000 - 3600;
		List<com.flippingutilities.ui.widgets.TimeSeriesChart.FillDot> dots = new ArrayList<>();
		lines.getDots().forEach(d -> dots.add(new com.flippingutilities.ui.widgets.TimeSeriesChart.FillDot(
			Math.max(d.getTimeSeconds() + shift, realNow - 80_000), d.getPrice(), d.isBuy())));
		dots.add(new com.flippingutilities.ui.widgets.TimeSeriesChart.FillDot(realNow - 4 * 60, 15_200_000L, false));
		chart.setReferenceLines(lines.getLines());
		chart.setFillDots(dots);
		chart.setPreferredLocation(new Point(14, 30));
		chart.setPreferredSize(new java.awt.Dimension(505, 176));
		chart.render(g);
		g.setFont(FontManager.getRunescapeSmallFont());
		StripRenderer.shadowText(g, "Armadyl godsword · 1 day · click a line", 16, 22, StripRenderer.MUTED);
		// the overlay's readouts start with a swatch of their line, so they double as the legend
		FontMetrics lfm = g.getFontMetrics();
		String buyText = "Buy price: 14.8M";
		String sellText = "Sell price: 15.2M";
		int bx = 519 - lfm.stringWidth(buyText);
		int sx = bx - 20 - lfm.stringWidth(sellText);
		com.flippingutilities.ui.widgets.OfferGraphChartOverlay.legendEntry(g, sellText, com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTABUY,
			com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTABUY_TEXT, sx, 22);
		com.flippingutilities.ui.widgets.OfferGraphChartOverlay.legendEntry(g, buyText, com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTASELL,
			com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTASELL_TEXT, bx, 22);
		g.dispose();
		return img;
	}

	static BufferedImage floatingProfit()
	{
		BufferedImage img = new BufferedImage(360, 170, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		g.setFont(FontManager.getRunescapeBoldFont());
		long[] ages = {300, 1400, 2500};
		for (int i = 0; i < ages.length; i++)
		{
			int cx = 60 + i * 120;
			g.setColor(new Color(0x6A, 0x5A, 0x48));
			g.fillRect(cx - 10, 110, 20, 45);
			g.fillOval(cx - 9, 92, 18, 18);
			float t = (float) ages[i] / FloatingProfitOverlay.DURATION_MS;
			java.awt.Composite c = g.getComposite();
			g.setComposite(java.awt.AlphaComposite.getInstance(java.awt.AlphaComposite.SRC_OVER, Math.max(0f, Math.min(1f, 1.5f - 1.5f * t))));
			String text = "+1.01M";
			int w = g.getFontMetrics().stringWidth(text);
			StripRenderer.shadowText(g, text, cx - w / 2, 80 - (int) (t * FloatingProfitOverlay.RISE_PX), StripRenderer.PROFIT);
			g.setComposite(c);
			g.setFont(FontManager.getRunescapeSmallFont());
			StripRenderer.shadowText(g, ages[i] + " ms", cx - 18, 166, StripRenderer.MUTED);
			g.setFont(FontManager.getRunescapeBoldFont());
		}
		g.dispose();
		return img;
	}

	/** The sell prompt for an item never sold here: "Last sell" has no value, so it takes no chip (its key stays bound). */
	static BufferedImage disabledChipReason(LiveSnapshot snap)
	{
		return chatboxPrompt(snap, false);
	}

	static File write(BufferedImage img, File dir, String name) throws IOException
	{
		File f = new File(dir, name);
		ImageIO.write(img, "png", f);
		return f;
	}

	static Graphics2D graphics(BufferedImage img)
	{
		Graphics2D g = img.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_OFF);
		g.setColor(new Color(0x25, 0x30, 0x20));
		g.fillRect(0, 0, img.getWidth(), img.getHeight());
		return g;
	}

	// ------------------------------------------------------------------ GE window stand-in

	static Rectangle geWindow(Graphics2D g, int x, int y, String title)
	{
		Rectangle w = new Rectangle(x, y, 484, 304);
		g.setColor(GE_BG);
		g.fillRect(w.x, w.y, w.width, w.height);
		g.setColor(GE_LINE);
		g.drawRect(w.x, w.y, w.width - 1, w.height - 1);
		g.drawRect(w.x + 3, w.y + 3, w.width - 7, w.height - 7);
		g.setFont(FontManager.getRunescapeBoldFont());
		center(g, title, w.x, w.y + 24, w.width, GE_ORANGE);
		return w;
	}

	static Rectangle[] slotRects(Rectangle ge)
	{
		// INDEX (6,40); slots at x 3/120 from the left and 120/3 from the right, rows at y 26 and 144
		int[] xs = {3, 120, 472 - 120 - 115, 472 - 3 - 115};
		Rectangle[] r = new Rectangle[8];
		for (int i = 0; i < 8; i++)
		{
			r[i] = new Rectangle(ge.x + 6 + xs[i % 4], ge.y + 40 + (i < 4 ? 26 : 144), 115, 110);
		}
		return r;
	}

	static void gameSlot(Graphics2D g, Rectangle r, SlotView v, SlotView.State state)
	{
		g.setColor(GE_DARK);
		g.fillRect(r.x, r.y, r.width, r.height);
		Color border = state == null ? GE_LINE : SlotRenderer.colorOf(state).darker();
		g.setColor(border);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
		g.drawRect(r.x + 1, r.y + 1, r.width - 3, r.height - 3);
		g.drawLine(r.x, r.y + 20, r.x + r.width, r.y + 20);
		g.setFont(FontManager.getRunescapeFont());
		if (v.getPhase() == SlotView.Phase.EMPTY)
		{
			center(g, "Empty", r.x, r.y + 60, r.width, new Color(0x80, 0x70, 0x60));
			return;
		}
		StripRenderer.shadowText(g, v.isBuy() ? "Buy" : "Sell", r.x + 6, r.y + 15, GE_ORANGE);
		g.drawImage(icon(v.getItemId(), v.getItemName()), r.x + 6, r.y + 25, null);
		g.setFont(FontManager.getRunescapeSmallFont());
		String[] words = v.getItemName().split(" ", 2);
		StripRenderer.shadowText(g, words[0], r.x + 47, r.y + 36, GE_TEXT);
		if (words.length > 1)
		{
			StripRenderer.shadowText(g, words[1], r.x + 47, r.y + 49, GE_TEXT);
		}
		// progress bar
		g.setColor(Color.BLACK);
		g.fillRect(r.x + 7, r.y + 63, r.width - 14, 10);
		double frac = v.getTotalQty() == 0 ? 0 : (double) v.getFilledQty() / v.getTotalQty();
		g.setColor(v.getPhase() == SlotView.Phase.DONE ? new Color(0x00, 0x80, 0x00) : new Color(0xD8, 0x80, 0x00));
		g.fillRect(r.x + 8, r.y + 64, (int) ((r.width - 16) * frac), 8);
		// stand-in for the game's own price text: like the game, it never runs past the slot (small font, then compact)
		g.setFont(FontManager.getRunescapeFont());
		String price = String.format("%,d coins", v.getListedPrice());
		if (g.getFontMetrics().stringWidth(price) > r.width - 8)
		{
			g.setFont(FontManager.getRunescapeSmallFont());
		}
		if (g.getFontMetrics().stringWidth(price) > r.width - 8)
		{
			price = com.flippingutilities.v2.live.LiveFormat.gp(v.getListedPrice()) + " coins";
		}
		center(g, price, r.x, r.y + 89, r.width, GE_ORANGE);
	}

	static BufferedImage slots(LiveSnapshot snap, int hover, boolean armed)
	{
		BufferedImage img = new BufferedImage(hover >= 0 ? 820 : 500, 320, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		Rectangle ge = geWindow(g, 8, 8, "Grand Exchange");
		Rectangle[] rects = slotRects(ge);
		long now = W11Fixtures.NOW;
		for (int i = 0; i < 8; i++)
		{
			SlotView v = snap.slot(i);
			SlotView.State st = v.state(now, IDLE);
			gameSlot(g, rects[i], v, st == SlotView.State.EMPTY ? null : st);
			SlotRenderer.draw(g, rects[i], v, now, IDLE, true, true, armed && i == hover, false);
		}
		if (hover >= 0)
		{
			SlotView v = snap.slot(hover);
			List<SlotTooltipText.Line> lines = SlotTooltipText.lines(v, snap.limit(v.getItemId()), now, IDLE, armed);
			Rectangle r = rects[hover];
			SlotTooltip.paint(g, SlotTooltip.layout(g, lines, r, new Rectangle(0, 0, img.getWidth(), img.getHeight())));
		}
		g.dispose();
		return img;
	}

	static void tooltip(Graphics2D g, List<SlotTooltipText.Line> lines, int x, int y)
	{
		Font bold = FontManager.getRunescapeBoldFont();
		Font regular = FontManager.getRunescapeFont();
		int w = 0;
		for (int i = 0; i < lines.size(); i++)
		{
			g.setFont(i == 0 ? bold : regular);
			w = Math.max(w, g.getFontMetrics().stringWidth(lines.get(i).getText()));
		}
		int h = 8 + lines.size() * 16;
		g.setColor(new Color(0, 0, 0, 190));
		g.fillRect(x, y, w + 12, h);
		g.setColor(new Color(0x5A, 0x4E, 0x40));
		g.drawRect(x, y, w + 11, h - 1);
		int by = y + 16;
		for (int i = 0; i < lines.size(); i++)
		{
			g.setFont(i == 0 ? bold : regular);
			StripRenderer.shadowText(g, lines.get(i).getText(), x + 6, by, lines.get(i).getColor());
			by += 16;
		}
	}

	// ------------------------------------------------------------------ offer setup

	static OfferContext context(boolean buy)
	{
		return buy
			? OfferContext.builder().itemId(W11Fixtures.AGS).itemName("Armadyl godsword").buy(true).price(14_810_001)
			.quantity(5).coins(80_000_000).geLimit(8).nowMs(W11Fixtures.NOW).slot(-1).build()
			: OfferContext.builder().itemId(W11Fixtures.AGS).itemName("Armadyl godsword").buy(false).price(15_209_999)
			.quantity(2).coins(1_000_000).geLimit(8).nowMs(W11Fixtures.NOW).slot(0).build();
	}

	static BufferedImage setupPanel(LiveSnapshot snap, boolean buy)
	{
		BufferedImage img = new BufferedImage(500, 320, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		Rectangle ge = geWindow(g, 8, 8, "Grand Exchange: Set up offer");
		Rectangle setup = new Rectangle(ge.x + 6, ge.y + 40, 472, 258);
		OfferContext ctx = context(buy);

		// stand-in for the game's setup panel at the cache geometry
		g.setColor(GE_DARK);
		g.fillRect(setup.x + 3, setup.y + 3, 152, 86);
		g.fillRect(setup.x + 160, setup.y + 3, 309, 86);
		g.fillRect(setup.x + 3, setup.y + 94, 230, 76);
		g.fillRect(setup.x + 238, setup.y + 94, 231, 76);
		g.setFont(FontManager.getRunescapeBoldFont());
		center(g, buy ? "Buy offer" : "Sell offer", setup.x + 3, setup.y + 20, 152, GE_ORANGE);
		StripRenderer.shadowText(g, "Armadyl godsword", setup.x + 165, setup.y + 20, GE_ORANGE);
		g.setFont(FontManager.getRunescapeSmallFont());
		StripRenderer.shadowText(g, "A beautiful, heavy sword.", setup.x + 165, setup.y + 38, GE_TEXT);
		StripRenderer.shadowText(g, "Buy limit: 8 / Actively traded price: 15,012,880", setup.x + 165, setup.y + 52, GE_TEXT);
		g.setFont(FontManager.getRunescapeBoldFont());
		center(g, "Quantity:", setup.x + 3, setup.y + 110, 230, GE_ORANGE);
		center(g, "Price per item:", setup.x + 238, setup.y + 110, 231, GE_ORANGE);
		g.setColor(Color.BLACK);
		g.fillRect(setup.x + 30, setup.y + 118, 176, 18);
		g.fillRect(setup.x + 265, setup.y + 118, 176, 18);
		g.setFont(FontManager.getRunescapeFont());
		center(g, String.valueOf(ctx.getQuantity()), setup.x + 30, setup.y + 132, 176, GE_TEXT);
		center(g, String.format("%,d coins", ctx.getPrice()), setup.x + 265, setup.y + 132, 176, GE_TEXT);
		String[] qb = {"+1", "+10", "+100", "+1K", "..."};
		for (int i = 0; i < qb.length; i++)
		{
			button(g, new Rectangle(setup.x + 10 + i * 43, setup.y + 142, 38, 22), qb[i]);
		}
		String[] pb = {"-5%", "-", "=", "...", "+", "+5%"};
		for (int i = 0; i < pb.length; i++)
		{
			button(g, new Rectangle(setup.x + 245 + i * 37, setup.y + 142, 33, 22), pb[i]);
		}
		Rectangle totalBar = new Rectangle(setup.x + 30, setup.y + 171, 412, 19);
		g.setColor(GE_DARK);
		g.fillRect(totalBar.x, totalBar.y, totalBar.width, totalBar.height);
		String total = String.format("%,d coins", ctx.getPrice() * ctx.getQuantity());
		g.setFont(FontManager.getRunescapeFont());
		int totalW = g.getFontMetrics().stringWidth(total);
		center(g, total, totalBar.x, totalBar.y + 15, totalBar.width, Color.WHITE);
		Rectangle confirm = new Rectangle(setup.x + 160, setup.y + 209, 152, 40);
		button(g, confirm, "Confirm");
		Rectangle back = new Rectangle(ge.x + 17, ge.y + 257, 30, 23);
		g.setColor(new Color(0xC0, 0xB0, 0x90));
		g.fillPolygon(new int[]{back.x, back.x + 14, back.x + 14, back.x + 30, back.x + 30, back.x + 14, back.x + 14},
			new int[]{back.y + 11, back.y, back.y + 7, back.y + 7, back.y + 16, back.y + 16, back.y + 23}, 7);

		// the strip
		String preselect = buy ? null : Option_UNDERCUT();
		ChipResolver.ChipSet set = ChipResolver.resolve(snap, ctx, W11Fixtures.options(), ChipResolver.Settings.builder().build(), preselect);
		FontMetrics fm = g.getFontMetrics(FontManager.getRunescapeSmallFont());
		List<Chip> chips = OfferStripModel.panelChips(set);
		int[] widths = chips.stream().mapToInt(c -> StripLayout.chipWidth(fm, c, StripRenderer.valueText(c))).toArray();
		List<Rectangle> occupied = new ArrayList<>();
		occupied.add(back);
		StripLayout.Placement p = StripLayout.panel(setup, confirm, occupied, totalBar, totalW, widths);
		StripRenderer.render(g, p, chips, set.getOutcome(), null, null, new Point(-1, -1));
		g.dispose();
		return img;
	}

	static String Option_UNDERCUT()
	{
		return com.flippingutilities.model.Option.UNDERCUT;
	}

	static BufferedImage chatboxPrompt(LiveSnapshot snap, boolean buy)
	{
		BufferedImage img = new BufferedImage(535, 150, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		Rectangle chat = new Rectangle(8, 8, 519, 130);
		g.setColor(CHAT_BG);
		g.fillRect(chat.x, chat.y, chat.width, chat.height);
		g.setColor(new Color(0x80, 0x70, 0x50));
		g.drawRect(chat.x, chat.y, chat.width - 1, chat.height - 1);
		OfferContext ctx = context(buy);
		g.setFont(FontManager.getRunescapeBoldFont());
		center(g, buy ? "How many do you wish to buy?" : "Set a price for each item:", chat.x, chat.y + 74, chat.width, Color.BLACK);
		center(g, buy ? "5*" : "15,209,999*", chat.x, chat.y + 94, chat.width, new Color(0x00, 0x00, 0x80));

		ChipResolver.ChipSet set = ChipResolver.resolve(snap, ctx, W11Fixtures.options(), ChipResolver.Settings.builder().build(),
			buy ? null : Option_UNDERCUT());
		List<Chip> chips = OfferStripModel.promptChips(set, buy);
		FontMetrics fm = g.getFontMetrics(FontManager.getRunescapeSmallFont());
		int[] widths = chips.stream().mapToInt(c -> StripLayout.chipWidth(fm, c, StripRenderer.valueText(c))).toArray();
		StripLayout.Placement p = StripLayout.chatbox(chat, widths);
		StripRenderer.render(g, p, chips, set.getOutcome(), set.getMarketLine(), StripRenderer.hints(chips, p.getChips().size()),
			p.getChips().size() > 1 ? new Point(p.getChips().get(1).x + 5, p.getChips().get(1).y + 5) : null);
		g.dispose();
		return img;
	}

	static BufferedImage hudAndChat(LiveSnapshot snap)
	{
		BufferedImage img = new BufferedImage(560, 230, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = graphics(img);
		Graphics2D hud = (Graphics2D) g.create(10, 10, 200, 100);
		HudRenderer.render(hud, snap, W11Fixtures.NOW, IDLE);
		hud.dispose();

		Rectangle chat = new Rectangle(10, 90, 540, 130);
		g.setColor(CHAT_BG);
		g.fillRect(chat.x, chat.y, chat.width, chat.height);
		g.setFont(FontManager.getRunescapeFont());
		int y = chat.y + 16;
		List<String[]> lines = ChatPreviewLines.lines(snap);
		for (String[] line : lines)
		{
			int x = chat.x + 5;
			for (int i = 0; i + 1 < line.length; i += 2)
			{
				g.setColor(Color.decode(line[i]));
				g.drawString(line[i + 1], x, y);
				x += g.getFontMetrics().stringWidth(line[i + 1]);
			}
			y += 15;
		}
		g.dispose();
		return img;
	}

	static void button(Graphics2D g, Rectangle r, String text)
	{
		g.setColor(new Color(0x5A, 0x4C, 0x3C));
		g.fillRect(r.x, r.y, r.width, r.height);
		g.setColor(GE_LINE);
		g.drawRect(r.x, r.y, r.width - 1, r.height - 1);
		g.setFont(FontManager.getRunescapeSmallFont());
		center(g, text, r.x, r.y + r.height / 2 + 4, r.width, GE_ORANGE);
	}

	static void center(Graphics2D g, String text, int x, int baseline, int width, Color c)
	{
		int w = g.getFontMetrics().stringWidth(text);
		StripRenderer.shadowText(g, text, x + (width - w) / 2, baseline, c);
	}

	/** The item's sprite from the test icons (as the client's ItemManager would give it), else the placeholder. */
	static java.awt.Image icon(int id, String name)
	{
		try (java.io.InputStream in = InGamePreview.class.getResourceAsStream("/v2/icons/" + id + ".png"))
		{
			if (in != null)
			{
				return javax.imageio.ImageIO.read(in);
			}
		}
		catch (java.io.IOException ignored)
		{
			// placeholder below
		}
		return com.flippingutilities.v2.ui.components.ItemPlaceholder.icon(name).getImage();
	}
}
