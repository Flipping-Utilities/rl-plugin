package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemMatchTest;
import com.flippingutilities.v2.runtime.HoldingScenes;
import com.flippingutilities.v2.runtime.ItemScenes;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of Holdings and the search at 2x, over a real ledger ({@link HoldingScenes}). Usage: {@code ./gradlew renderHoldings
 * [-Pout=dir] [-Ponly=name,name]}. Names and sizes as in {@link TradeTabRenders}.
 */
public final class HoldingsRenders
{
	private static final int FULL = 0;
	/** A list of hundreds isn't drawn to its end. */
	private static final int MOST = 1_100;
	private static final int[] FOLD = {TradeTabRenders.WIDE, TradeTabRenders.FIXED}, TALL = {TradeTabRenders.WIDE, TradeTabRenders.TALL},
		ALL = {TradeTabRenders.WIDE, FULL}, NARROW = {TradeTabRenders.NARROW, FULL};

	/** Which ledger. */
	private enum Of
	{
		USUAL(HoldingScenes::usual),
		BUSY(() -> HoldingScenes.busy(300)),
		EMPTY(ItemScenes::bare);

		final Callable<ItemScenes> make;

		Of(Callable<ItemScenes> make)
		{
			this.make = make;
		}
	}

	private static final class Shot
	{
		final Of of;
		final int[][] sizes;
		boolean allAccounts;
		boolean loggedOut;
		boolean loading;
		boolean notReady;
		Consumer<SidebarPanel> after = p -> { };

		Shot(Of of, int[]... sizes)
		{
			this.of = of;
			this.sizes = sizes;
		}

		Shot with(Consumer<Shot> s)
		{
			s.accept(this);
			return this;
		}

		Shot after(Consumer<SidebarPanel> after)
		{
			this.after = after;
			return this;
		}
	}

	private HoldingsRenders()
	{
	}

	private static HoldingsScreen page(SidebarPanel p)
	{
		return p.screen(SidebarPanel.HOLDINGS);
	}

	private static String key(int item, String pool)
	{
		return ItemScenes.NOVITAS + ":" + item + ":" + pool;
	}

	private static Shot search(String q, int[]... sizes)
	{
		return new Shot(Of.USUAL, sizes).after(p -> p.searchField().setText(q));
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		m.put("01-all", new Shot(Of.USUAL, FOLD, TALL, ALL, NARROW));
		m.put("02-open", new Shot(Of.USUAL, FOLD, NARROW).after(p -> page(p).toggle(key(HoldingScenes.RAPIER, "flip"))));
		m.put("03-move", new Shot(Of.USUAL, FOLD, NARROW).after(p ->
		{
			page(p).toggle(key(HoldingScenes.RAPIER, "flip"));
			page(p).detail().askMove();
		}));
		m.put("04-gone", new Shot(Of.USUAL, FOLD).after(p ->
		{
			page(p).toggle(key(HoldingScenes.RAPIER, "flip"));
			page(p).detail().askGone();
			page(p).detail().quantity().setText("1");
		}));
		m.put("05-invest", new Shot(Of.USUAL, FOLD).after(p -> page(p).parts().pick("INVEST")));
		m.put("06-long", new Shot(Of.USUAL, FOLD).after(p -> page(p).parts().pick("LONG")));
		m.put("07-all-accounts", new Shot(Of.USUAL, FOLD, ALL, NARROW).with(s -> s.allAccounts = true));
		m.put("08-busy", new Shot(Of.BUSY, FOLD, ALL));
		m.put("09-empty", new Shot(Of.EMPTY, FOLD));
		m.put("10-not-upgraded", new Shot(Of.EMPTY, FOLD).with(s -> s.notReady = true));
		m.put("11-loading", new Shot(Of.USUAL, FOLD).with(s -> s.loading = true));
		m.put("12-logged-out", new Shot(Of.USUAL, FOLD).with(s -> s.loggedOut = true));
		m.put("13-hover-focus", new Shot(Of.USUAL, FOLD).after(p ->
		{
			TradeTabRenders.hover(page(p).line(key(HoldingScenes.AGS, "flip")));
			TradeTabRenders.focus(page(p).line(key(HoldingScenes.CLAWS, "flip")));
		}));
		m.put("14-kept", new Shot(Of.USUAL, FOLD).after(p -> page(p).parts().pick("KEPT")));
		m.put("15-unknown-open", new Shot(Of.USUAL, FOLD).after(p -> page(p).toggle(key(HoldingScenes.VISAGE, "flip"))));
		m.put("16-many-buys", new Shot(Of.USUAL, FOLD).after(p -> page(p).toggle(key(HoldingScenes.BREW, "flip"))));
		m.put("20-search", search("dragon", FOLD, NARROW));
		m.put("21-search-short", search("bcp", FOLD));
		m.put("22-search-none", search("zzgodsword", FOLD));
		m.put("23-search-down", search("whip", FOLD).after(p ->
		{
			p.searchField().setText("whip");
			p.<SearchScreen>screen(SidebarPanel.SEARCH).move(1);
		}));
		m.put("24-search-long", search("trailblazer", FOLD, NARROW));
		m.put("25-search-letter", search("a", FOLD));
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
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/holdings" : args[0]);
		List<String> only = args.length < 2 || args[1].isEmpty() ? null : Arrays.asList(args[1].split(","));
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		Map<Of, ItemScenes> open = new HashMap<>();
		for (Map.Entry<String, Shot> e : shots().entrySet())
		{
			if (only != null && only.stream().noneMatch(o -> e.getKey().startsWith(o)))
			{
				continue;
			}
			Shot shot = e.getValue();
			if (!open.containsKey(shot.of))
			{
				open.put(shot.of, shot.of.make.call());
			}
			for (int[] size : shot.sizes)
			{
				SidebarPanel[] panel = new SidebarPanel[1];
				SwingUtilities.invokeAndWait(() -> panel[0] = open(open.get(shot.of), shot));
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = paint(panel[0], size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == FULL ? "" : size[1] == TradeTabRenders.FIXED ? "-fold" : "-tall") + "-" + size[0] + ".png";
				ImageIO.write(TradeTabRenders.scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
		}
		System.out.println("wrote " + out.getAbsolutePath());
		open.values().forEach(ItemScenes::close);
	}

	/** The sidebar over a ledger, for tests. */
	static SidebarPanel sidebar(ItemScenes scenes)
	{
		return open(scenes, new Shot(Of.USUAL));
	}

	private static SidebarPanel open(ItemScenes scenes, Shot shot)
	{
		scenes.playing = shot.loggedOut ? null : ItemScenes.NOVITAS;
		LedgerSource ledger = proxy(LedgerSource.class, (p, m, a) -> "accounts".equals(m.getName())
			? Arrays.asList(new AccountRef(ItemScenes.NOVITAS, "Novitas", Collections.emptyList(), !shot.loggedOut),
				AccountRef.of(ItemScenes.PAK_HEM, "Pak hem"))
			: shot.notReady && "holdings".equals(m.getName()) ? HoldingsSnapshot.NOT_READY : call(m, scenes.source(), a));
		SampleSidebarData none = SampleSidebarData.fresh(ItemScenes.NOW, ItemScenes.ZONE);
		MigrationSource migration = proxy(MigrationSource.class, (p, m, a) -> "firstRun".equals(m.getName()) ? FirstRunState.NONE : call(m, none, a));
		SidebarSources sources = SidebarSources.builder().live(scenes.source()).ledger(ledger).unresolved(none).migration(migration)
			.actions(scenes.source()).catalog(ItemMatchTest.catalog()).market(new SidebarV2Preview.SyntheticMarket(ItemScenes.NOW))
			.icons(SidebarV2Preview.icons()).version(() -> 1).clock(Clock.fixed(Instant.ofEpochMilli(ItemScenes.NOW), ItemScenes.ZONE)).build();
		SidebarViewState state = new SidebarViewState();
		state.setTab(SidebarViewState.TAB_PROFIT);
		state.setAllAccounts(shot.allAccounts);
		boolean[] hold = {false};
		Executor loads = c ->
		{
			if (!hold[0])
			{
				c.run();
			}
		};
		SidebarController ctl = new SidebarController(sources, state, null, Runnable::run, loads, Runnable::run);
		SidebarPanel panel = new SidebarPanel(ctl, null);
		panel.refreshAll();
		hold[0] = shot.loading;
		panel.openHoldings();
		shot.after.accept(panel);
		return panel;
	}

	private static <T> T proxy(Class<T> type, java.lang.reflect.InvocationHandler h)
	{
		return type.cast(Proxy.newProxyInstance(HoldingsRenders.class.getClassLoader(), new Class<?>[]{type}, h));
	}

	private static Object call(Method m, Object on, Object[] args) throws Throwable
	{
		try
		{
			return m.invoke(on, args);
		}
		catch (InvocationTargetException e)
		{
			throw e.getCause();
		}
	}

	private static BufferedImage paint(SidebarPanel panel, int width, int height)
	{
		int h = height == FULL ? 2_000 : height;
		for (int pass = 0; pass < 3; pass++)
		{
			panel.setSize(width, h);
			SidebarV2Preview.layout(panel);
			if (height == FULL)
			{
				Screen s = panel.visible();
				h = Math.min(MOST, Math.max(TradeTabRenders.FIXED, h - s.scroll.getHeight() + s.body.getPreferredSize().height));
			}
		}
		panel.setSize(width, h);
		SidebarV2Preview.layout(panel);
		BufferedImage img = new BufferedImage(width, h, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		g.setColor(Theme.BG);
		g.fillRect(0, 0, width, h);
		panel.printAll(g);
		g.dispose();
		return img;
	}
}
