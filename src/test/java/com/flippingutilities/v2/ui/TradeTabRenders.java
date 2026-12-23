package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.CloudSource;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.MigrationSource;
import com.flippingutilities.v2.ui.model.WatchRow;
import com.flippingutilities.v2.ui.sample.SampleCloud;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.sample.TradeScenes;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.MouseEvent;
import java.awt.event.MouseListener;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import javax.imageio.ImageIO;
import javax.swing.JComponent;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of the Trade tab and the sidebar shell in every state that matters ({@link TradeScenes}), at 2x so the
 * RuneScape fonts can be read. Usage: {@code ./gradlew renderTrade [-Pout=dir] [-Ponly=name,name]}.
 * <p>
 * Names: {@code <state>[-fold]-<width>.png}. Full renders are as tall as their content. A {@code -fold} render has the
 * height the sidebar really gets, scrollbar included: {@link #FIXED} in fixed mode, {@link #TALL} in a 1080p window.
 */
public final class TradeTabRenders
{
	static final int FIXED = 503;
	static final int TALL = 820;
	/** RuneLite gives an unwrapped panel 242 px; 225 is what is left when the client wraps it with a scrollbar. */
	static final int WIDE = 242;
	static final int NARROW = 225;
	private static final int FULL = 0;
	private static final int SCALE = 2;
	static final int AGS = 11802;

	/** One state: its scene, what else is set up before the panel exists, and what is done to the panel. */
	private static final class Shot
	{
		Function<Long, TradeScenes> scene = TradeScenes::working;
		int[][] sizes = {{WIDE, FULL}, {NARROW, FULL}};
		Consumer<SidebarV2Preview.Fixture> before = f -> { };
		Consumer<Run> after = r -> { };
		FirstRunState firstRun = FirstRunState.NONE;
		List<AccountRef> accounts;
		/** Nothing read yet: the first paint after the sidebar opens. */
		boolean loading;
		boolean signedIn;

		static Shot of(Function<Long, TradeScenes> scene)
		{
			Shot s = new Shot();
			s.scene = scene;
			return s;
		}

		Shot sizes(int[]... sizes)
		{
			this.sizes = sizes;
			return this;
		}

		Shot before(Consumer<SidebarV2Preview.Fixture> before)
		{
			this.before = before;
			return this;
		}

		Shot after(Consumer<Run> after)
		{
			this.after = after;
			return this;
		}
	}

	/** A set-up panel with its scene. */
	static final class Run
	{
		SidebarV2Preview.Fixture f;
		TradeScenes scene;
	}

	private TradeTabRenders()
	{
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		int[] fixed = {WIDE, FIXED};
		int[] tall = {WIDE, TALL};
		int[] full = {WIDE, FULL};
		int[] narrow = {NARROW, FULL};
		m.put("01-working", Shot.of(TradeScenes::working).sizes(full, narrow, fixed, tall));
		m.put("02-watch-open", Shot.of(TradeScenes::working).sizes(full, narrow)
			.before(f -> f.state.getExpandedWatch().add(AGS)));
		m.put("03-busy", Shot.of(TradeScenes::busy).sizes(full, narrow, fixed, tall));
		m.put("04-all-done", Shot.of(TradeScenes::allDone).sizes(full));
		Shot fresh = Shot.of(TradeScenes::fresh).sizes(full, narrow);
		m.put("05-new-user", fresh);
		Shot out = Shot.of(TradeScenes::loggedOut).sizes(full);
		out.accounts = Arrays.asList(AccountRef.of(SampleSidebarData.NOVITAS, "Novitas"), AccountRef.of(SampleSidebarData.PAK_HEM, "Pak hem"));
		m.put("06-logged-out", out);
		m.put("07-all-accounts", Shot.of(TradeScenes::working).sizes(full).before(f -> f.state.setAllAccounts(true)));
		Shot whatsNew = Shot.of(TradeScenes::working).sizes(full, fixed);
		whatsNew.firstRun = new FirstRunState(true, true, Collections.singletonList(SampleSidebarData.upgraded(false)), Collections.emptyList(), null,
			Collections.emptyList());
		m.put("08-whats-new", whatsNew);
		Shot notice = Shot.of(TradeScenes::working).sizes(full);
		notice.firstRun = FirstRunState.NONE.withNotices(Collections.singletonList(new FirstRunState.Notice(
			FirstRunState.Notice.Kind.OTHER_CLIENT, SampleSidebarData.NOVITAS, "Novitas", 3, null)));
		m.put("09-notice", notice);
		m.put("10-toast", Shot.of(TradeScenes::working).sizes(fixed)
			.after(r -> r.f.ctl.act(() -> r.scene.star(AGS, true))));
		m.put("11-toast-error", Shot.of(TradeScenes::working).sizes(fixed)
			.after(r -> r.f.ctl.act(() -> ActionResult.failed("That didn't work. Nothing was changed"))));
		m.put("12-search", Shot.of(TradeScenes::working).sizes(full).after(r -> r.f.panel.searchField().setText("ab")));
		m.put("13-search-empty", Shot.of(TradeScenes::working).sizes(full).after(r -> r.f.panel.searchField().setText("zzz")));
		m.put("14-ge-chip", Shot.of(TradeScenes::working).sizes(full).after(r -> r.f.panel.focusGeItem(4151, "Abyssal whip")));
		m.put("15-hover-focus", Shot.of(TradeScenes::working).sizes(full).after(r ->
		{
			hover(named(r.f.panel, "Twisted bow"));
			focus(named(r.f.panel, "Abyssal whip"));
		}));
		Shot loading = Shot.of(TradeScenes::working).sizes(full);
		loading.loading = true;
		m.put("16-loading", loading);
		m.put("17-profit-tab", Shot.of(TradeScenes::working).sizes(full).before(f -> f.state.setTab(SidebarViewState.TAB_PROFIT)));
		Shot signedIn = Shot.of(TradeScenes::working).sizes(fixed);
		signedIn.signedIn = true;
		m.put("18-signed-in", signedIn);
		m.put("20-states", Shot.of(TradeScenes::states).sizes(full, narrow));
		m.put("19-sorted", Shot.of(TradeScenes::busy).sizes(full).before(f -> f.state.setWatchSort(WatchOrder.Sort.MARGIN.name())));
		return m;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/trade" : args[0]);
		List<String> only = args.length < 2 || args[1].isEmpty() ? null : Arrays.asList(args[1].split(","));
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (Map.Entry<String, Shot> e : shots().entrySet())
		{
			if (only != null && only.stream().noneMatch(o -> e.getKey().startsWith(o)))
			{
				continue;
			}
			for (int[] size : e.getValue().sizes)
			{
				Run[] run = new Run[1];
				SwingUtilities.invokeAndWait(() -> run[0] = open(e.getValue()));
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = render(run[0].f, size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == FULL ? "" : size[1] == FIXED ? "-fold" : "-tall") + "-" + size[0] + ".png";
				ImageIO.write(scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
		}
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	private static Run open(Shot shot)
	{
		Run r = new Run();
		SidebarV2Preview.Fixture f = new SidebarV2Preview.Fixture();
		r.f = f;
		r.scene = shot.scene.apply(f.now);
		f.data = r.scene.trade(null, f.now).getWatchlist().isEmpty()
			? SampleSidebarData.fresh(f.now, SidebarV2Preview.ZONE) : SampleSidebarData.novitas(f.now, SidebarV2Preview.ZONE);
		f.data.whatsNew(false).migrationConfirmed(true);
		shot.before.accept(f);
		SidebarSources sources = SidebarSources.builder()
			.live(r.scene).ledger(ledger(f, r.scene, shot.accounts)).unresolved(f.data).migration(migration(f.data, shot.firstRun))
			.actions(r.scene.actions(f.data)).catalog(SidebarV2Preview.catalog()).market(market(f, r.scene))
			.icons(SidebarV2Preview.icons()).version(f.data::version)
			.cloud(shot.signedIn ? new SampleCloud(f.now).signedIn(CloudSnapshot.Sync.SYNCED) : CloudSource.NONE)
			.clock(Clock.fixed(Instant.ofEpochMilli(f.now), SidebarV2Preview.ZONE)).build();
		Executor worker = shot.loading ? c -> { } : Runnable::run;
		f.ctl = new SidebarController(sources, f.state, null, worker, Runnable::run);
		f.panel = new SidebarPanel(f.ctl, null);
		f.panel.refreshAll();
		shot.after.accept(r);
		return r;
	}

	/** The sample's ledger, with this shot's accounts and item pages that agree with the scene's watchlist. */
	private static LedgerSource ledger(SidebarV2Preview.Fixture f, TradeScenes scene, List<AccountRef> accounts)
	{
		return (LedgerSource) Proxy.newProxyInstance(TradeTabRenders.class.getClassLoader(), new Class<?>[]{LedgerSource.class},
			(p, m, a) ->
			{
				if (accounts != null && "accounts".equals(m.getName()))
				{
					return accounts;
				}
				Object out = m.invoke(f.data, a);
				WatchRow w = out instanceof ItemPageSnapshot ? watched(scene, f.now, ((ItemPageSnapshot) out).getItemId()) : null;
				return w == null ? out : ((ItemPageSnapshot) out).toBuilder().limit(w.getLimit()).limitUsed(w.getLimitUsed())
					.limitResetAt(w.getLimitResetAt()).held(w.getHeld()).avgCost(w.getAvgCost()).breakEven(w.getBreakEven())
					.ifSoldNow(w.getIfSoldNow()).build();
			});
	}

	/** Quotes from the scene; the chart (and items the scene doesn't have) from the synthetic market. */
	private static MarketDataSource market(SidebarV2Preview.Fixture f, TradeScenes scene)
	{
		MarketDataSource base = new SidebarV2Preview.SyntheticMarket(f.now);
		return (MarketDataSource) Proxy.newProxyInstance(TradeTabRenders.class.getClassLoader(), new Class<?>[]{MarketDataSource.class},
			(p, m, a) ->
			{
				WatchRow w = "quote".equals(m.getName()) ? watched(scene, f.now, (Integer) a[0]) : null;
				return w == null || w.getPricesAt() == null ? m.invoke(base, a) : CompletableFuture.completedFuture(new MarketQuote(
					w.getWikiSell(), w.getWikiBuy(), w.getPricesAt() / 1000, w.getPricesAt() / 1000, w.getVolume24h()));
			});
	}

	private static WatchRow watched(TradeScenes scene, long now, int itemId)
	{
		return scene.trade(null, now).getWatchlist().stream().filter(w -> w.getItemId() == itemId).findFirst().orElse(null);
	}

	private static MigrationSource migration(SampleSidebarData data, FirstRunState firstRun)
	{
		return (MigrationSource) Proxy.newProxyInstance(TradeTabRenders.class.getClassLoader(),
			new Class<?>[]{MigrationSource.class}, (p, m, a) -> "firstRun".equals(m.getName()) ? firstRun : m.invoke(data, a));
	}

	/** At {@code height}, or as tall as the content when 0: the scrolled area gets exactly what its body prefers. */
	private static BufferedImage render(SidebarV2Preview.Fixture f, int width, int height)
	{
		int h = height == FULL ? 2_000 : height;
		for (int pass = 0; pass < 3; pass++)
		{
			f.panel.setSize(width, h);
			SidebarV2Preview.layout(f.panel);
			if (height == FULL)
			{
				Screen s = f.panel.visible();
				h = Math.max(FIXED, h - s.scroll.getHeight() + s.body.getPreferredSize().height);
			}
		}
		f.panel.setSize(width, h);
		SidebarV2Preview.layout(f.panel);
		BufferedImage img = new BufferedImage(width, h, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		g.setColor(Theme.BG);
		g.fillRect(0, 0, width, h);
		f.panel.printAll(g);
		g.dispose();
		return img;
	}

	static BufferedImage scaled(BufferedImage img)
	{
		BufferedImage out = new BufferedImage(img.getWidth() * SCALE, img.getHeight() * SCALE, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = out.createGraphics();
		g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
		g.drawImage(img, 0, 0, out.getWidth(), out.getHeight(), null);
		g.dispose();
		return out;
	}

	// ---- pointer and focus, faked (there is no window) -----------------------------------------------------------

	/** The first keyboard stop (or clickable part) whose accessible name has {@code text}. */
	static JComponent named(Container in, String text)
	{
		for (Component c : in.getComponents())
		{
			if (c instanceof JComponent && c.isFocusable() && c.getMouseListeners().length > 0
				&& c.getAccessibleContext() != null && c.getAccessibleContext().getAccessibleName() != null
				&& c.getAccessibleContext().getAccessibleName().contains(text))
			{
				return (JComponent) c;
			}
			if (c instanceof Container)
			{
				JComponent found = named((Container) c, text);
				if (found != null)
				{
					return found;
				}
			}
		}
		return null;
	}

	static void hover(JComponent c)
	{
		MouseEvent e = new MouseEvent(c, MouseEvent.MOUSE_ENTERED, 0, 0, 5, 5, 0, false);
		for (MouseListener l : c.getMouseListeners())
		{
			l.mouseEntered(e);
		}
	}

	static void focus(JComponent c)
	{
		FocusEvent e = new FocusEvent(c, FocusEvent.FOCUS_GAINED);
		for (FocusListener l : c.getFocusListeners())
		{
			l.focusGained(e);
		}
	}
}
