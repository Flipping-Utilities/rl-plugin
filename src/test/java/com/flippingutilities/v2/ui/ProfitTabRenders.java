package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.runtime.ProfitLedger;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.sample.TradeScenes;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.imageio.ImageIO;
import javax.swing.JComponent;
import javax.swing.JPopupMenu;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of the Profit tab in every state that matters, at 2x, over real ledgers ({@link ProfitLedger}: the figures are the
 * plugin's own). Usage: {@code ./gradlew renderProfit [-Pout=dir] [-Ponly=01-week,07-new-user]}. Names and sizes as in
 * {@link TradeTabRenders}. It is Sunday 20 December 2026, 18:00 in Toronto.
 */
public final class ProfitTabRenders
{
	private static final int FULL = 0;
	private static final int[] FIXED = {TradeTabRenders.WIDE, TradeTabRenders.FIXED};
	private static final int[] TALL = {TradeTabRenders.WIDE, TradeTabRenders.TALL};
	private static final int[] WIDE = {TradeTabRenders.WIDE, FULL};
	private static final int[] NARROW = {TradeTabRenders.NARROW, FULL};
	/** A list of thousands isn't drawn to its end. */
	private static final int MOST = 1_500;

	private static final class Shot
	{
		final Function<Long, ProfitLedger> history;
		final int[][] sizes;
		Consumer<SidebarV2Preview.Fixture> before = f -> { };
		Consumer<SidebarV2Preview.Fixture> after = f -> { };
		boolean loading;
		boolean menu;

		Shot(Function<Long, ProfitLedger> history, int[]... sizes)
		{
			this.history = history;
			this.sizes = sizes;
		}

		Shot period(Period p)
		{
			return before(f -> f.state.period(p));
		}

		Shot before(Consumer<SidebarV2Preview.Fixture> b)
		{
			before = before.andThen(b);
			return this;
		}

		Shot after(Consumer<SidebarV2Preview.Fixture> a)
		{
			after = after.andThen(a);
			return this;
		}
	}

	private static final Function<Long, ProfitLedger> WORKING = ProfitLedger::working, BUSY = ProfitLedger::busy, LOSING = ProfitLedger::losing,
		FIRST_BUY = ProfitLedger::firstBuy, FRESH = ProfitLedger::fresh;

	private ProfitTabRenders()
	{
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		LocalDate friday = LocalDate.of(2026, 12, 18);
		m.put("01-week", new Shot(WORKING, WIDE, NARROW, FIXED, TALL));
		m.put("02-today", new Shot(WORKING, WIDE, FIXED).period(Period.TODAY));
		m.put("03-all-time", new Shot(WORKING, WIDE).period(Period.ALL));
		m.put("04-busy", new Shot(BUSY, WIDE, NARROW, FIXED));
		m.put("05-busy-30d", new Shot(BUSY, WIDE).period(Period.LAST_30D));
		m.put("06-loss", new Shot(LOSING, WIDE).period(Period.TODAY));
		m.put("07-new-user", new Shot(FRESH, WIDE, NARROW));
		m.put("08-first-buy", new Shot(FIRST_BUY, WIDE));
		m.put("09-not-upgraded", new Shot(WORKING, WIDE).before(f -> f.state.setAccountId(ProfitLedger.WAITING)));
		Shot loading = new Shot(WORKING, WIDE);
		loading.loading = true;
		m.put("10-loading", loading);
		m.put("11-all-accounts", new Shot(WORKING, WIDE).before(f -> f.state.setAllAccounts(true)));
		// reached as a player would: the bar of that day, in the week
		m.put("12-one-day", new Shot(WORKING, WIDE).after(f -> f.panel.<ProfitTab>screen(SidebarPanel.PROFIT).answer().chart().open(friday.getDayOfWeek().getValue() - 1)));
		m.put("13-last-hours", new Shot(WORKING, WIDE).period(Period.lastHours(36)));
		m.put("14-hidden", new Shot(WORKING, WIDE).period(Period.ALL)
			.after(f -> f.ctl.act(() -> f.ctl.sources().getActions().hideHistoryBefore(AccountScope.of(ProfitLedger.NOVITAS), LocalDate.of(2026, 12, 1)))));
		m.put("15-hover-focus", new Shot(WORKING, WIDE).after(f ->
		{
			JComponent hovered = TradeTabRenders.named(f.panel, "Bandos chestplate");
			JComponent focused = TradeTabRenders.named(f.panel, "Dexterous prayer scroll");
			if (hovered != null)
			{
				TradeTabRenders.hover(hovered);
			}
			if (focused != null)
			{
				TradeTabRenders.focus(focused);
			}
		}));
		Shot menu = new Shot(WORKING, WIDE);
		menu.menu = true;
		m.put("16-period-menu", menu);
		m.put("17-year", new Shot(WORKING, WIDE).period(Period.of(Period.Kind.THIS_YEAR)));
		m.put("18-by-recipe", new Shot(WORKING, WIDE).before(f -> f.state.setByRecipe(true)));
		m.put("19-old-range", new Shot(WORKING, WIDE).period(Period.custom(LocalDate.of(2025, 12, 15), LocalDate.of(2026, 1, 14))));
		m.put("20-bar", new Shot(WORKING, WIDE).after(f -> TradeTabRenders.focus(f.panel.<ProfitTab>screen(SidebarPanel.PROFIT).answer().chart())));
		// deeper: an hour of today, and the day the 30 days begin in
		m.put("21-hour", new Shot(WORKING, WIDE, NARROW).period(Period.TODAY).after(f -> f.panel.<ProfitTab>screen(SidebarPanel.PROFIT).answer().chart().open(12)));
		m.put("22-cut-day", new Shot(WORKING, WIDE, NARROW).period(Period.LAST_30D).after(f -> f.panel.<ProfitTab>screen(SidebarPanel.PROFIT).answer().chart().open(0)));
		m.put("23-hidden-later", new Shot(WORKING, WIDE, NARROW).period(Period.ALL).after(f ->
		{
			f.ctl.act(() -> f.ctl.sources().getActions().hideHistoryBefore(AccountScope.of(ProfitLedger.NOVITAS), LocalDate.of(2026, 12, 1)));
			f.panel.toastView().hideToast();
		}));
		return m;
	}

	public static void main(String[] args)
	{
		try
		{
			render(args);
		}
		catch (Exception e)
		{
			e.printStackTrace();
			// the ledgers' threads would keep the JVM alive
			System.exit(1);
		}
		System.exit(0);
	}

	private static void render(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/profit" : args[0]);
		List<String> only = args.length < 2 || args[1].isEmpty() ? null : Arrays.asList(args[1].split(","));
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		Map<Function<Long, ProfitLedger>, ProfitLedger> open = new HashMap<>();
		for (Map.Entry<String, Shot> e : shots().entrySet())
		{
			if (only != null && only.stream().noneMatch(o -> e.getKey().startsWith(o)))
			{
				continue;
			}
			Shot shot = e.getValue();
			ProfitLedger ledger = open.computeIfAbsent(shot.history, h -> h.apply(SidebarV2Preview.NOW));
			for (int[] size : shot.sizes)
			{
				SidebarV2Preview.Fixture[] f = new SidebarV2Preview.Fixture[1];
				SwingUtilities.invokeAndWait(() -> f[0] = open(shot, ledger));
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = render(f[0], shot, size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == FULL ? "" : size == FIXED ? "-fold" : "-tall") + "-" + size[0] + ".png";
				ImageIO.write(TradeTabRenders.scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
			for (String a : new String[]{ProfitLedger.NOVITAS, ProfitLedger.PAK_HEM})
			{
				ledger.actions.hideHistoryBefore(AccountScope.of(a), null);
			}
		}
		System.out.println("wrote " + out.getAbsolutePath());
		open.values().forEach(ProfitLedger::close);
	}

	private static SidebarV2Preview.Fixture open(Shot shot, ProfitLedger ledger)
	{
		SidebarV2Preview.Fixture f = new SidebarV2Preview.Fixture();
		f.data.whatsNew(false).migrationConfirmed(true);
		f.state.setTab(SidebarViewState.TAB_PROFIT);
		shot.before.accept(f);
		SidebarSources sources = SidebarSources.builder()
			.live(TradeScenes.working(f.now)).ledger(ledger.ledger).unresolved(ledger.unresolved).migration(f.data).actions(ledger.actions)
			.catalog(SidebarV2Preview.catalog()).market(new SidebarV2Preview.SyntheticMarket(f.now)).icons(SidebarV2Preview.icons())
			.version(() -> 0L).clock(Clock.fixed(Instant.ofEpochMilli(f.now), SidebarV2Preview.ZONE)).build();
		Executor worker = shot.loading ? c -> { } : Runnable::run;
		f.ctl = new SidebarController(sources, f.state, null, worker, Runnable::run);
		f.panel = new SidebarPanel(f.ctl, null);
		f.panel.refreshAll();
		shot.after.accept(f);
		return f;
	}

	private static BufferedImage render(SidebarV2Preview.Fixture f, Shot shot, int width, int height)
	{
		int h = height == FULL ? 2_000 : height;
		for (int pass = 0; pass < 3; pass++)
		{
			f.panel.setSize(width, h);
			SidebarV2Preview.layout(f.panel);
			if (height == FULL)
			{
				Screen s = f.panel.visible();
				h = Math.min(MOST, Math.max(TradeTabRenders.FIXED, h - s.scroll.getHeight() + s.body.getPreferredSize().height));
			}
		}
		f.panel.setSize(width, h);
		SidebarV2Preview.layout(f.panel);
		BufferedImage img = new BufferedImage(width, h, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		g.setColor(Theme.BG);
		g.fillRect(0, 0, width, h);
		f.panel.printAll(g);
		if (shot.menu)
		{
			ProfitTab tab = f.panel.screen(SidebarPanel.PROFIT);
			JPopupMenu menu = tab.periodMenu();
			menu.setSize(menu.getPreferredSize());
			SidebarV2Preview.layout(menu);
			Component anchor = tab.periodMenuAnchor();
			Point at = in(anchor, f.panel);
			g.translate(Math.max(0, Math.min(width - menu.getWidth(), at.x + anchor.getWidth() - menu.getWidth())), at.y + anchor.getHeight());
			menu.printAll(g);
		}
		g.dispose();
		return img;
	}

	private static Point in(Component c, Container top)
	{
		Point p = new Point();
		for (Component x = c; x != top; x = x.getParent())
		{
			p.translate(x.getX(), x.getY());
		}
		return p;
	}
}
