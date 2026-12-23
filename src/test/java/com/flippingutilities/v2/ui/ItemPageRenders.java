package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.v2.runtime.ItemScenes;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of the item page and what opens from it, at 2x so the RuneScape fonts can be read, over a real ledger
 * ({@link ItemScenes}): every figure is what the plugin would show. Usage: {@code ./gradlew renderItem [-Pout=dir]
 * [-Ponly=name,name]}. Names and sizes as in {@link TradeTabRenders}.
 */
public final class ItemPageRenders
{
	private static final int FULL = 0;
	private static final int SCALE = 2;
	private static final int[] FOLD = {TradeTabRenders.WIDE, TradeTabRenders.FIXED}, TALL = {TradeTabRenders.WIDE, TradeTabRenders.TALL},
		ALL = {TradeTabRenders.WIDE, FULL}, NARROW = {TradeTabRenders.NARROW, FULL}, NARROW_FOLD = {TradeTabRenders.NARROW, TradeTabRenders.FIXED};

	private static final class Shot
	{
		final int item;
		final int[][] sizes;
		boolean allAccounts;
		boolean loggedOut;
		boolean loading;
		boolean noChart;
		Consumer<Run> after = r -> { };

		Shot(int item, int[]... sizes)
		{
			this.item = item;
			this.sizes = sizes.length > 0 ? sizes : new int[][]{FOLD, ALL};
		}

		Shot with(Consumer<Shot> s)
		{
			s.accept(this);
			return this;
		}

		Shot after(Consumer<Run> after)
		{
			this.after = after;
			return this;
		}
	}

	/** A set-up sidebar with the item open. */
	static final class Run
	{
		final SidebarViewState state = new SidebarViewState();
		SidebarController ctl;
		SidebarPanel panel;

		/** The key of the newest result like that. */
		String first(java.util.function.Predicate<com.flippingutilities.v2.ui.model.HistoryEntry> like)
		{
			return ctl.sources().getLedger().item(ctl.scope(), item().itemId(), com.flippingutilities.v2.ui.model.ItemQuery.all(
				com.flippingutilities.v2.ui.model.Period.ALL), ItemScenes.NOW).entries().stream().filter(like).findFirst()
				.orElseThrow(() -> new AssertionError("no such row")).getKey();
		}

		ItemScreen item()
		{
			return panel.screen(SidebarPanel.ITEM);
		}
	}

	private ItemPageRenders()
	{
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		m.put("01-holding", new Shot(ItemScenes.AGS, FOLD, TALL, ALL, NARROW_FOLD, NARROW));
		m.put("02-loss", new Shot(ItemScenes.WHIP));
		m.put("03-all-accounts", new Shot(ItemScenes.WHIP).with(s -> s.allAccounts = true));
		m.put("04-long-history", new Shot(ItemScenes.NATURE));
		m.put("05-old-prices", new Shot(ItemScenes.BOW));
		m.put("06-part", new Shot(ItemScenes.HILT));
		m.put("07-never-traded", new Shot(ItemScenes.TENTACLE, FOLD));
		m.put("08-long-name", new Shot(ItemScenes.RELIC, FOLD, NARROW_FOLD));
		m.put("09-no-prices", new Shot(ItemScenes.PAGE, FOLD));
		m.put("10-logged-out", new Shot(ItemScenes.AGS, FOLD).with(s -> s.loggedOut = true));
		m.put("11-loading", new Shot(ItemScenes.AGS, FOLD).with(s -> s.loading = true));
		m.put("20-results", new Shot(ItemScenes.AGS, FOLD, ALL, NARROW).after(r -> r.item().choose("results")));
		m.put("21-row-open", new Shot(ItemScenes.AGS, ALL, NARROW).after(r ->
		{
			r.item().choose("results");
			r.item().results().toggle(r.first(e -> e.isSwappable()));
		}));
		m.put("22-offers", new Shot(ItemScenes.AGS, FOLD, ALL).after(r -> r.item().choose("offers")));
		m.put("23-long-results", new Shot(ItemScenes.NATURE, FOLD, ALL, NARROW).after(r -> r.item().choose("results")));
		m.put("24-missing-buy", new Shot(ItemScenes.AGS, FOLD, ALL).after(r ->
		{
			r.item().choose("results");
			r.item().results().toggle(r.first(e -> e.getKind() == HistoryKind.MISSING_BUY));
		}));
		m.put("25-all-results", new Shot(ItemScenes.WHIP, FOLD, ALL).with(s -> s.allAccounts = true).after(r -> r.item().choose("results")));
		m.put("26-part-results", new Shot(ItemScenes.HILT, FOLD).after(r -> r.item().choose("results")));
		m.put("30-pairing", new Shot(ItemScenes.AGS, FOLD, NARROW_FOLD).after(r -> r.panel.openSwap(ItemScenes.AGS, "Armadyl godsword", r.first(e -> e.isSwappable()))));
		m.put("31-delete", new Shot(ItemScenes.AGS, FOLD).after(r -> r.panel.openTakeBack(ItemScenes.AGS, "Armadyl godsword", r.first(e -> e.isEditable()))));
		m.put("32-made-from", new Shot(ItemScenes.AGS, FOLD).after(r -> r.panel.openMakeFrom(ItemScenes.AGS, "Armadyl godsword", r.first(e -> e.isMakeable() && e.getKind() == HistoryKind.MISSING_BUY))));
		m.put("12-chart-error", new Shot(ItemScenes.AGS, FOLD).with(s -> s.noChart = true));
		return m;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/item" : args[0]);
		List<String> only = args.length < 2 || args[1].isEmpty() ? null : Arrays.asList(args[1].split(","));
		out.mkdirs();
		ItemScenes scenes = ItemScenes.open();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (Map.Entry<String, Shot> e : shots().entrySet())
		{
			if (only != null && only.stream().noneMatch(o -> e.getKey().startsWith(o)))
			{
				continue;
			}
			for (int[] size : e.getValue().sizes)
			{
				Run r = new Run();
				SwingUtilities.invokeAndWait(() -> open(scenes, e.getValue(), r));
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = render(r.panel, size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == FULL ? "" : size[1] == TradeTabRenders.FIXED ? "-fold" : "-tall") + "-" + size[0] + ".png";
				ImageIO.write(scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
		}
		scenes.close();
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	private static void open(ItemScenes scenes, Shot shot, Run r)
	{
		scenes.playing = shot.loggedOut ? null : ItemScenes.NOVITAS;
		LedgerSource ledger = (LedgerSource) Proxy.newProxyInstance(ItemPageRenders.class.getClassLoader(), new Class<?>[]{LedgerSource.class},
			(p, m, a) -> "accounts".equals(m.getName()) ? Arrays.asList(new AccountRef(ItemScenes.NOVITAS, "Novitas",
				Collections.emptyList(), !shot.loggedOut),
				AccountRef.of(ItemScenes.PAK_HEM, "Pak hem")) : call(m, scenes.source(), a));
		SampleSidebarData none = SampleSidebarData.fresh(ItemScenes.NOW, ItemScenes.ZONE);
		MigrationSource migration = (MigrationSource) Proxy.newProxyInstance(ItemPageRenders.class.getClassLoader(),
			new Class<?>[]{MigrationSource.class}, (p, m, a) -> "firstRun".equals(m.getName()) ? FirstRunState.NONE : call(m, none, a));
		SidebarSources sources = SidebarSources.builder().live(scenes.source()).ledger(ledger).unresolved(none).migration(migration)
			.actions(scenes.source()).catalog(SidebarV2Preview.catalog()).market(new Market(scenes, shot)).icons(SidebarV2Preview.icons())
			.version(() -> 1).clock(Clock.fixed(Instant.ofEpochMilli(ItemScenes.NOW), ItemScenes.ZONE)).build();
		r.state.setAllAccounts(shot.allAccounts);
		boolean[] hold = {false};
		Executor loads = c ->
		{
			if (!hold[0])
			{
				c.run();
			}
		};
		r.ctl = new SidebarController(sources, r.state, null, Runnable::run, loads, Runnable::run);
		r.panel = new SidebarPanel(r.ctl, null);
		r.panel.refreshAll();
		hold[0] = shot.loading;
		r.panel.openItem(shot.item, scenes.name(shot.item));
		shot.after.accept(r);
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

	/** The scenes' quotes, and a price line that ends at them. */
	private static final class Market implements MarketDataSource
	{
		private final ItemScenes scenes;
		private final Shot shot;

		Market(ItemScenes scenes, Shot shot)
		{
			this.scenes = scenes;
			this.shot = shot;
		}

		@Override
		public CompletableFuture<MarketQuote> quote(int itemId)
		{
			return shot.loading ? new CompletableFuture<>() : CompletableFuture.completedFuture(scenes.quote(itemId, volume(itemId)));
		}

		private static long volume(int itemId)
		{
			return itemId == ItemScenes.NATURE ? 4_100_000L : itemId == ItemScenes.WHIP ? 24_000L : itemId == ItemScenes.BOW ? 40L : 1_200L;
		}

		@Override
		public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep)
		{
			if (shot.loading)
			{
				return new CompletableFuture<>();
			}
			if (shot.noChart)
			{
				CompletableFuture<TimeseriesResponse> f = new CompletableFuture<>();
				f.completeExceptionally(new java.io.IOException("HTTP 503"));
				return f;
			}
			long step = timestep == Timestep.FIVE_MINUTES ? 300 : timestep == Timestep.ONE_HOUR ? 3600
				: timestep == Timestep.SIX_HOURS ? 6 * 3600 : 86400;
			MarketQuote q = scenes.quote(itemId, 0);
			if (q.getInstaBuy() == null)
			{
				return CompletableFuture.completedFuture(new TimeseriesResponse(new ArrayList<>(), (long) itemId, 0L, 0L, step));
			}
			int n = timestep == Timestep.FIVE_MINUTES ? 288 : timestep == Timestep.ONE_HOUR ? 168 : timestep == Timestep.SIX_HOURS ? 120 : 365;
			Random rnd = new Random(itemId * 31L + step);
			double mid = (q.getInstaBuy() + q.getInstaSell()) / 2.0;
			double half = (q.getInstaBuy() - q.getInstaSell()) / 2.0;
			List<TimeseriesPoint> back = new ArrayList<>();
			long end = ItemScenes.NOW / 1000 / step * step;
			double price = mid;
			// half of the day's trades on either side
			double each = volume(itemId) * step / 86400.0 / 2;
			for (int i = 0; i < n; i++)
			{
				back.add(0, new TimeseriesPoint(end - i * step, Math.round(price + half), Math.round(price - half),
					(long) (each * 2 * rnd.nextDouble() + rnd.nextDouble()), (long) (each * 2 * rnd.nextDouble() + rnd.nextDouble())));
				price += rnd.nextGaussian() * 0.0025 * mid + (mid * 0.985 - price) * 0.02;
			}
			return CompletableFuture.completedFuture(new TimeseriesResponse(back, (long) itemId, end - n * step, end, step));
		}

		@Override
		public String attribution()
		{
			return "prices: OSRS Wiki";
		}
	}

	private static BufferedImage render(SidebarPanel panel, int width, int height)
	{
		int h = height == FULL ? 2_000 : height;
		for (int pass = 0; pass < 3; pass++)
		{
			panel.setSize(width, h);
			SidebarV2Preview.layout(panel);
			if (height == FULL)
			{
				Screen s = panel.visible();
				h = Math.max(TradeTabRenders.FIXED, h - s.scroll.getHeight() + s.body.getPreferredSize().height);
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

	private static BufferedImage scaled(BufferedImage img)
	{
		BufferedImage out = new BufferedImage(img.getWidth() * SCALE, img.getHeight() * SCALE, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g.drawImage(img, 0, 0, out.getWidth(), out.getHeight(), null);
		g.dispose();
		return out;
	}
}
