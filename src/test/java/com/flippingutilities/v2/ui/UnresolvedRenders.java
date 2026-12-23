package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.model.UnresolvedSnapshot;
import com.flippingutilities.v2.ui.model.UnresolvedSource;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.unresolved.UnresolvedSidebar;
import com.flippingutilities.v2.unresolved.UnresolvedDemo;
import com.flippingutilities.v2.unresolved.UnresolvedDemo.Scene;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of everything about sales to review, at 2x and in the heights the sidebar really gets, over a real ledger with
 * the real detectors ({@link UnresolvedDemo}): every figure is what the plugin would show. Usage:
 * {@code ./gradlew renderUnresolved [-Pout=dir] [-Ponly=name,name]}. Names and sizes as in {@link TradeTabRenders}.
 */
public final class UnresolvedRenders
{
	private static final int FULL = 0;
	/** Longer pages are cut here. */
	private static final int MOST = 1_900;
	private static final int[] FOLD = {TradeTabRenders.WIDE, TradeTabRenders.FIXED}, TALL = {TradeTabRenders.WIDE, TradeTabRenders.TALL},
		ALL = {TradeTabRenders.WIDE, FULL}, NARROW = {TradeTabRenders.NARROW, FULL}, NARROW_FOLD = {TradeTabRenders.NARROW, TradeTabRenders.FIXED};
	private static final int BOW = 20997, TORVA = 26384, WHIP = 4151, BLOWPIPE = 12926, SCYTHE = 22325, MAUL = 21003, CLAWS = 13652;

	private static final class Shot
	{
		final Scene scene;
		final int[][] sizes;
		Consumer<Run> after = r -> { };
		boolean allAccounts;
		boolean loggedOut;
		boolean scanning;
		boolean loading;

		Shot(Scene scene, int[]... sizes)
		{
			this.scene = scene;
			this.sizes = sizes.length > 0 ? sizes : new int[][]{FOLD};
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

	/** A set-up sidebar over its own ledger. */
	static final class Run
	{
		UnresolvedDemo demo;
		SidebarController ctl;
		SidebarPanel panel;

		String key(UnresolvedKind kind, int itemId)
		{
			List<UnresolvedRow> rows = demo.sidebar.unresolved(AccountScope.ALL).getRows();
			return rows.stream().filter(r -> r.getKind() == kind && r.getItemId() == itemId).findFirst()
				.orElseThrow(() -> new IllegalStateException("no " + kind + " row for " + itemId + ": " + rows)).getKey();
		}

		void open(UnresolvedKind kind, int itemId)
		{
			panel.openUnresolved();
			panel.openUnresolvedDetail(key(kind, itemId));
		}

		UnresolvedDetailScreen detail()
		{
			return panel.screen(SidebarPanel.UNRESOLVED_DETAIL);
		}

		UnresolvedGroupScreen group()
		{
			return panel.screen(SidebarPanel.UNRESOLVED_GROUP);
		}

		/** Gives an answer without a page or a toast. */
		void answer(UnresolvedKind kind, int itemId, String choice)
		{
			demo.sidebar.actions(null).applyChoice(AccountScope.ALL, key(kind, itemId), choice, null, false);
			demo.clock.addAndGet(60_000);
		}
	}

	private UnresolvedRenders()
	{
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		m.put("01-list", new Shot(Scene.MIXED, FOLD, TALL, ALL, NARROW_FOLD, NARROW).after(r -> r.panel.openUnresolved()));
		m.put("02-queue", new Shot(Scene.QUEUE, FOLD, ALL).after(r -> r.panel.openUnresolved()));
		m.put("03-empty", new Shot(Scene.CLEAN).after(r -> r.panel.openUnresolved()));
		m.put("04-scanning", new Shot(Scene.CLEAN).with(s -> s.scanning = true).after(r -> r.panel.openUnresolved()));
		m.put("05-loading", new Shot(Scene.MIXED).with(s -> s.loading = true).after(r -> r.panel.openUnresolved()));
		m.put("06-all-accounts", new Shot(Scene.MIXED, FOLD, ALL, NARROW).with(s -> s.allAccounts = true).after(r -> r.panel.openUnresolved()));
		m.put("07-logged-out", new Shot(Scene.NO_PRICES).with(s -> s.loggedOut = true).after(r -> r.panel.openUnresolved()));
		m.put("10-kept", new Shot(Scene.MIXED, FOLD, ALL, NARROW_FOLD, NARROW).after(r -> r.open(UnresolvedKind.MISSING_BUY, BOW)));
		m.put("11-parts", new Shot(Scene.MIXED).after(r -> r.open(UnresolvedKind.MADE_FROM_PARTS, TORVA)));
		m.put("12-part-of-it", new Shot(Scene.MIXED, FOLD, ALL).after(r -> r.open(UnresolvedKind.OTHER_ACCOUNT, WHIP)));
		m.put("13-no-guess", new Shot(Scene.MIXED).after(r -> r.open(UnresolvedKind.MISSING_BUY, BLOWPIPE)));
		m.put("14-cost", new Shot(Scene.MIXED, FOLD, ALL).after(r ->
		{
			r.open(UnresolvedKind.OTHER_ACCOUNT, WHIP);
			r.detail().choose("cost");
			r.detail().input().setText("1.71m");
		}));
		m.put("15-held", new Shot(Scene.MIXED, FOLD, ALL).after(r -> r.open(UnresolvedKind.LONG_HELD, SCYTHE)));
		m.put("16-sold-first", new Shot(Scene.MIXED).after(r -> r.open(UnresolvedKind.REVERSE, MAUL)));
		m.put("17-twice", new Shot(Scene.MIXED).after(r -> r.open(UnresolvedKind.MISTAKE, CLAWS)));
		m.put("18-always", new Shot(Scene.MIXED, FOLD, ALL).after(r ->
		{
			r.open(UnresolvedKind.LONG_HELD, SCYTHE);
			r.detail().tickAlways();
		}));
		m.put("19-long-name", new Shot(Scene.MIXED, FOLD, NARROW_FOLD).with(s -> s.allAccounts = true).after(r -> r.open(UnresolvedKind.MISSING_BUY, 26376)));
		m.put("20-together", new Shot(Scene.QUEUE, FOLD, ALL).after(r ->
		{
			r.panel.openUnresolved();
			r.panel.openUnresolvedGroup("MISSING_BUY|now");
		}));
		m.put("21-together-chosen", new Shot(Scene.QUEUE, FOLD, NARROW_FOLD).after(r ->
		{
			r.panel.openUnresolved();
			r.panel.openUnresolvedGroup("MISSING_BUY|now");
			r.group().choose(UnresolvedSidebar.GUESS);
		}));
		m.put("22-older", new Shot(Scene.QUEUE, FOLD, ALL).after(r ->
		{
			r.panel.openUnresolved();
			r.panel.openUnresolvedOlder();
		}));
		m.put("23-older-group", new Shot(Scene.QUEUE).after(r ->
		{
			r.panel.openUnresolved();
			r.panel.openUnresolvedOlder();
			r.panel.openUnresolvedGroup("LONG_HELD|1");
			r.group().choose("leave");
		}));
		m.put("30-answers", new Shot(Scene.QUEUE, FOLD, ALL).after(r ->
		{
			r.answer(UnresolvedKind.MISSING_BUY, BOW, "kept");
			r.demo.sidebar.actions(null).answerGroup(AccountScope.ALL, "MISSING_BUY|1", "leave");
			r.demo.clock.addAndGet(60_000);
			r.answer(UnresolvedKind.MISSING_BUY, BLOWPIPE, "leave");
			r.answer(UnresolvedKind.MADE_FROM_PARTS, TORVA, "recipe");
			r.panel.openUnresolved();
			r.panel.openUnresolvedResolved();
		}));
		m.put("31-yes-toast", new Shot(Scene.MIXED).after(r ->
		{
			r.panel.openUnresolved();
			String k = r.key(UnresolvedKind.MISSING_BUY, BOW);
			r.ctl.act(() -> r.ctl.sources().getActions().acceptGuess(r.ctl.scope(), k));
		}));
		m.put("32-next", new Shot(Scene.MIXED).after(r ->
		{
			r.open(UnresolvedKind.MISSING_BUY, BOW);
			r.detail().applyButton().doClick();
		}));
		m.put("33-together-toast", new Shot(Scene.QUEUE).after(r ->
		{
			r.panel.openUnresolved();
			r.panel.openUnresolvedGroup("MISSING_BUY|now");
			r.group().choose(UnresolvedSidebar.GUESS);
			r.group().applyButton().doClick();
		}));
		m.put("40-item", new Shot(Scene.MIXED).after(r -> r.panel.openItem(BOW, "Twisted bow")));
		return m;
	}

	/**
	 * Puts the demo's Twisted bow sale on the sample item page as its missing-buy row, so the inline fix (matched by item
	 * and time) shows. Render fixture only.
	 */
	static LedgerSource withBowSale(LedgerSource d, long saleAt)
	{
		return (LedgerSource) Proxy.newProxyInstance(LedgerSource.class.getClassLoader(), new Class<?>[]{LedgerSource.class}, (p, m, a) ->
		{
			Object r = m.invoke(d, a);
			if (m.getName().equals("item") && r instanceof ItemPageSnapshot && ((ItemPageSnapshot) r).getItemId() == 20997)
			{
				ItemPageSnapshot s = (ItemPageSnapshot) r;
				List<HistoryEntry> rows = new ArrayList<>();
				boolean done = false;
				for (HistoryEntry e : s.entries())
				{
					if (!done && e.getKind() == HistoryKind.MISSING_BUY)
					{
						rows.add(e.toBuilder().atMs(saleAt).fix(null).build());
						done = true;
					}
					else
					{
						rows.add(e);
					}
				}
				if (!done)
				{
					// the sample has no Twisted bow history: show the demo sale as its missing-buy row
					rows.add(0, HistoryEntry.builder().key("demo-bow").kind(HistoryKind.MISSING_BUY).atMs(saleAt).qtyText("1 sold")
						.detail("? -> 1.48B ea").accountName("Novitas").build());
				}
				Map<HistoryKind, Integer> counts = new java.util.EnumMap<>(HistoryKind.class);
				counts.putAll(s.getKindCounts());
				counts.merge(HistoryKind.MISSING_BUY, done ? 0 : 1, Integer::sum);
				java.time.LocalDate day = java.time.Instant.ofEpochMilli(saleAt).atZone(java.time.ZoneId.systemDefault()).toLocalDate();
				return s.toBuilder().groups(java.util.Collections.singletonList(com.flippingutilities.v2.ui.model.HistoryGroup.builder().key("D:" + day)
					.span(com.flippingutilities.v2.ui.model.HistoryGroup.Span.WEEK).from(day).to(day).count(rows.size()).notCounted(1).open(true)
					.entries(rows).build())).kindCounts(counts).lastTradedAt(saleAt).build();
			}
			return r;
		});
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
			System.exit(1);
		}
		System.exit(0);
	}

	private static void render(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/unresolved" : args[0]);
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
				Run r = new Run();
				SwingUtilities.invokeAndWait(() -> open(e.getValue(), r));
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = render(r.panel, size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == FULL ? "" : size[1] == TradeTabRenders.FIXED ? "-fold" : "-tall") + "-" + size[0] + ".png";
				ImageIO.write(TradeTabRenders.scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
		}
		System.out.println("wrote " + out.getAbsolutePath());
	}

	private static void open(Shot shot, Run r)
	{
		long now = SidebarV2Preview.NOW;
		r.demo = UnresolvedDemo.build(now, SidebarV2Preview.ZONE, shot.scene, null);
		SampleSidebarData data = SampleSidebarData.novitas(now, SidebarV2Preview.ZONE).whatsNew(false).migrationConfirmed(true);
		LedgerSource real = r.demo.sidebar.ledger(withBowSale(data, r.demo.bowSaleAt));
		LedgerSource ledger = !shot.loggedOut ? real : proxy(LedgerSource.class, real, "accounts", x -> Arrays.asList(
			AccountRef.of(UnresolvedDemo.MAIN, "Novitas"), AccountRef.of(UnresolvedDemo.ALT, "Pak hem")));
		UnresolvedSource source = !shot.scanning ? r.demo.sidebar : proxy(UnresolvedSource.class, r.demo.sidebar, "unresolved",
			x -> ((UnresolvedSnapshot) x).toBuilder().scanning(true).build());
		SidebarSources sources = SidebarSources.builder().live(data).ledger(ledger).unresolved(source).migration(data)
			.actions(r.demo.sidebar.actions(data)).catalog(SidebarV2Preview.catalog()).market(new SidebarV2Preview.SyntheticMarket(now))
			.icons(SidebarV2Preview.icons()).version(() -> r.demo.sidebar.version())
			.clock(Clock.fixed(Instant.ofEpochMilli(now), SidebarV2Preview.ZONE)).build();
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
		r.ctl = new SidebarController(sources, state, null, Runnable::run, loads, Runnable::run);
		r.panel = new SidebarPanel(r.ctl, null);
		r.panel.refreshAll();
		hold[0] = shot.loading;
		shot.after.accept(r);
	}

	@SuppressWarnings("unchecked")
	private static <T> T proxy(Class<T> type, T on, String method, java.util.function.Function<Object, Object> change)
	{
		return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) ->
		{
			try
			{
				Object v = m.invoke(on, a);
				return m.getName().equals(method) ? change.apply(v) : v;
			}
			catch (InvocationTargetException e)
			{
				throw e.getCause();
			}
		});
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
