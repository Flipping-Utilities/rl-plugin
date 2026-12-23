package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.sample.SampleSurfaces;
import com.flippingutilities.v2.unresolved.UnresolvedDemo;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.InputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import javax.imageio.ImageIO;
import javax.swing.ImageIcon;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Offscreen renders of every 2.0 sidebar screen with the sample data (no client, no network), at the real sidebar
 * widths. Usage: {@code ./gradlew renderSidebar [-Pout=dir]}. Writes {@code <state>-<width>.png} and a contact sheet
 * per width. Screens are rendered at their full height (as if scrolled through) so nothing is cut.
 */
public final class SidebarV2Preview
{
	/** 225 = the content width of the RuneLite side panel; 242 = the unwrapped panel (content + scrollbar). */
	static final int[] WIDTHS = {225, 242};
	static final ZoneId ZONE = ZoneId.of("America/Toronto");
	/**
	 * One fixed "now" for every render (Sunday 20 Dec 2026, 18:00 Toronto: the week's bars run Monday to today),
	 * shared with renderUnresolved, so dates, "this week" and the queue agree between the two sets and don't change
	 * from day to day.
	 */
	static final long NOW = Instant.parse("2026-12-20T23:00:00Z").toEpochMilli();

	private SidebarV2Preview()
	{
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 ? "docs/v2/renders/w5" : args[0]);
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		List<String> report = new ArrayList<>();
		for (int width : WIDTHS)
		{
			Map<String, BufferedImage> shots = new LinkedHashMap<>();
			for (Map.Entry<String, Consumer<Fixture>> state : states().entrySet())
			{
				BufferedImage[] img = new BufferedImage[1];
				long[] edt = new long[1];
				Fixture f = new Fixture();
				SwingUtilities.invokeAndWait(() -> setUp(f, state.getValue()));
				for (int i = 0; i < 3; i++)
				{
					// let invokeLater'd relayouts land (WrapText re-measures after its first layout); the quote and
					// chart answers need no pumping: they go through the controller's EDT executor, here synchronous
					SwingUtilities.invokeAndWait(() -> { });
				}
				SwingUtilities.invokeAndWait(() ->
				{
					img[0] = render(f, width);
					edt[0] = f.ctl.slowestEdtNanos();
				});
				shots.put(state.getKey(), img[0]);
				ImageIO.write(img[0], "png", new File(out, state.getKey() + "-" + width + ".png"));
				if (width == WIDTHS[0])
				{
					report.add(String.format(Locale.ROOT, "%-24s slowest EDT bind %.2f ms", state.getKey(), edt[0] / 1e6));
				}
			}
			ImageIO.write(sheet(shots, width), "png", new File(out, "sheet-" + width + ".png"));
		}
		report.forEach(System.out::println);
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	/**
	 * One rendered state: sample data, a synchronous controller and the panel. The Unresolved queue (Profit badge and
	 * tile, list, detail) is the scripted demo through the real detectors, the same one renderUnresolved shows, so a
	 * count or a total never differs between the two sets of renders; states with no queue use the sample's own.
	 */
	static final class Fixture
	{
		final long now = NOW;
		final Clock clock = Clock.fixed(Instant.ofEpochMilli(now), ZONE);
		SampleSidebarData data = SampleSidebarData.novitas(now, ZONE);
		final SidebarViewState state = new SidebarViewState();
		SidebarController ctl;
		SidebarPanel panel;
		Consumer<SidebarPanel> after;
		/** Extra sources on top of the sample's (the ported screens). */
		java.util.function.UnaryOperator<SidebarSources> extend = s -> s;
		/** False: the sample's own (empty or caught-up) queue. */
		boolean demoQueue = true;
		private UnresolvedDemo demo;

		UnresolvedDemo demo()
		{
			if (demo == null)
			{
				demo = UnresolvedDemo.build(now, ZONE, SampleSidebarData.WEEK_PROFIT);
			}
			return demo;
		}

		SidebarSources sources()
		{
			if (!demoQueue)
			{
				return SidebarSources.builder()
					.live(data).ledger(data).unresolved(data).migration(data).actions(data)
					.catalog(catalog()).market(new SyntheticMarket(now)).icons(icons())
					.version(data::version).clock(clock).build();
			}
			UnresolvedDemo d = demo();
			return SidebarSources.builder()
				.live(data).ledger(d.sidebar.ledger(UnresolvedRenders.withBowSale(data, d.bowSaleAt))).unresolved(d.sidebar).migration(data)
				.actions(d.sidebar.actions(data))
				.catalog(catalog()).market(new SyntheticMarket(now)).icons(icons())
				.version(() -> data.version() * 31 + d.sidebar.version()).clock(clock).build();
		}

		/** The demo queue's row for a kind and item. */
		String key(UnresolvedKind kind, int itemId)
		{
			for (UnresolvedRow r : demo().sidebar.unresolved(AccountScope.ALL).getRows())
			{
				if (r.getKind() == kind && r.getItemId() == itemId)
				{
					return r.getKey();
				}
			}
			throw new IllegalStateException("no " + kind + " row for " + itemId);
		}
	}

	static Map<String, Consumer<Fixture>> states()
	{
		Map<String, Consumer<Fixture>> s = new LinkedHashMap<>();
		s.put("01-trade", f -> { });
		s.put("02-trade-watch-open", f -> f.state.getExpandedWatch().add(11802));
		s.put("03-first-launch", f ->
		{
			f.data.whatsNew(true);
			f.data.migrationConfirmed(false);
		});
		s.put("04-profit", f -> f.state.setTab(SidebarViewState.TAB_PROFIT));
		s.put("05-profit-by-recipe", f ->
		{
			f.state.setTab(SidebarViewState.TAB_PROFIT);
			f.state.setByRecipe(true);
			f.state.setPeriod("LAST_30D");
		});
		s.put("06-profit-all-accounts", f ->
		{
			f.state.setTab(SidebarViewState.TAB_PROFIT);
			f.state.setAllAccounts(true);
		});
		s.put("07-item", f -> f.after = p -> p.openItem(11802, "Armadyl godsword"));
		s.put("08-holdings", f -> f.after = SidebarPanel::openHoldings);
		s.put("09-holding-open", f -> f.after = p ->
		{
			p.openHoldings();
			HoldingsScreen h = p.screen(SidebarPanel.HOLDINGS);
			h.toggle("h-whip");
		});
		s.put("10-holding-move", f -> f.after = p ->
		{
			p.openHoldings();
			HoldingsScreen h = p.screen(SidebarPanel.HOLDINGS);
			h.toggle("h-ags");
			h.detail().askMove();
		});
		s.put("11-unresolved", f -> f.after = SidebarPanel::openUnresolved);
		s.put("12-unresolved-detail", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.MISSING_BUY, 20997)));
		s.put("13-all-caught-up", f ->
		{
			f.demoQueue = false;
			f.data.allCaughtUp();
			f.after = SidebarPanel::openUnresolved;
		});
		s.put("14-swap", f -> f.after = p ->
		{
			p.openItem(11802, "Armadyl godsword");
			p.openSwap(11802, "Armadyl godsword", "ags-1");
		});
		s.put("14b-delete-trade", f -> f.after = p ->
		{
			p.openItem(11802, "Armadyl godsword");
			p.openTakeBack(11802, "Armadyl godsword", "ags-1");
			((TakeBackScreen) p.screen(SidebarPanel.TAKE_BACK)).choose("sale");
		});
		s.put("15-search", f -> f.after = p -> p.searchField().setText("ab"));
		s.put("16-ge-chip", f -> f.after = p -> p.focusGeItem(4151, "Abyssal whip"));
		s.put("17-undo-toast", f -> f.after = p ->
		{
			p.openHoldings();
			f.ctl.act(() -> f.data.move(AccountScope.of(SampleSidebarData.NOVITAS), "h-ags", MoveTarget.KEPT, 1, false));
		});
		s.put("18-gone-toast", f -> f.after = p ->
		{
			p.openHoldings();
			f.ctl.act(() -> f.data.markGone(AccountScope.of(SampleSidebarData.NOVITAS), "h-whip", 3, WriteoffMode.CLOSE));
		});
		s.put("19-new-user-trade", f ->
		{
			f.demoQueue = false;
			f.data = SampleSidebarData.fresh(f.now, ZONE).whatsNew(false);
		});
		s.put("20-new-user-profit", f ->
		{
			f.demoQueue = false;
			f.data = SampleSidebarData.fresh(f.now, ZONE).whatsNew(false);
			f.state.setTab(SidebarViewState.TAB_PROFIT);
		});
		s.put("21-about", f -> f.after = SidebarPanel::openAbout);
		s.put("22-first-launch-confirm", f ->
		{
			// What's new dismissed: the profit confirmation takes its place, one card at a time
			f.data.whatsNew(true);
			f.data.migrationConfirmed(false);
			f.state.setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		});
		s.put("23-trade-legend-dismissed", f -> f.state.setSlotLegendSeen(true));
		s.put("24-about-with-setup", f ->
		{
			f.extend = SidebarV2Preview::withSurfaces;
			f.after = SidebarPanel::openAbout;
		});
		s.put("25-offer-setup", f ->
		{
			f.extend = SidebarV2Preview::withSurfaces;
			f.after = SidebarPanel::openOfferSetup;
		});
		s.put("26-custom-recipes", f ->
		{
			f.extend = SidebarV2Preview::withSurfaces;
			f.after = SidebarPanel::openCustomRecipes;
		});
		s.put("27-ge-import", f ->
		{
			f.extend = SidebarV2Preview::withSurfaces;
			f.after = SidebarPanel::openGeImport;
		});
		return s;
	}

	/** The sample plus the ported screens' in-memory sources. */
	static SidebarSources withSurfaces(SidebarSources s)
	{
		return s.toBuilder().offerSetup(SampleSurfaces.offerSetup()).recipes(SampleSurfaces.recipes())
			.geImport(SampleSurfaces.geImport("Novitas")).build();
	}

	static void setUp(Fixture f, Consumer<Fixture> state)
	{
		f.data.whatsNew(false).migrationConfirmed(true);
		state.accept(f);
		f.ctl = new SidebarController(f.extend.apply(f.sources()), f.state, null, Runnable::run, Runnable::run);
		f.panel = new SidebarPanel(f.ctl, null);
		f.panel.refreshAll();
		if (f.after != null)
		{
			f.after.accept(f.panel);
		}
	}

	static BufferedImage render(Fixture f, int width)
	{
		// Size to the full content of the visible screen, then lay out twice (wrapping text settles its height).
		int height = 0;
		for (int pass = 0; pass < 3; pass++)
		{
			Screen visible = f.panel.visible();
			int body = visible.body.getPreferredSize().height;
			// header (account, search, tabs) + the toast row; not the deck, whose CardLayout size is its tallest card
			Container center = (Container) f.panel.getComponent(1);
			int chrome = f.panel.getComponent(0).getPreferredSize().height + center.getComponent(1).getPreferredSize().height;
			int header = 0;
			for (Component c : visible.getComponents())
			{
				if (!(c instanceof JScrollPane))
				{
					header += c.getPreferredSize().height;
				}
			}
			height = Math.max(400, Math.max(0, chrome) + header + body + 8);
			f.panel.setSize(width, height);
			layout(f.panel);
		}
		BufferedImage img = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		f.panel.printAll(g);
		g.dispose();
		return img;
	}

	static void layout(Component c)
	{
		c.doLayout();
		if (c instanceof Container)
		{
			for (Component child : ((Container) c).getComponents())
			{
				layout(child);
			}
		}
	}

	static BufferedImage sheet(Map<String, BufferedImage> shots, int width)
	{
		int gap = 16;
		int label = 18;
		int cols = 6;
		List<BufferedImage> imgs = new ArrayList<>(shots.values());
		List<String> names = new ArrayList<>(shots.keySet());
		int rows = (imgs.size() + cols - 1) / cols;
		int[] rowH = new int[rows];
		for (int i = 0; i < imgs.size(); i++)
		{
			rowH[i / cols] = Math.max(rowH[i / cols], imgs.get(i).getHeight());
		}
		int h = gap;
		for (int r : rowH)
		{
			h += r + label + gap;
		}
		BufferedImage sheet = new BufferedImage(gap + cols * (width + gap), h, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = sheet.createGraphics();
		g.setColor(new Color(0x11, 0x11, 0x11));
		g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
		g.setFont(FontManager.getRunescapeSmallFont().deriveFont(Font.PLAIN, 16f));
		int y = gap;
		for (int r = 0; r < rows; r++)
		{
			for (int c = 0; c < cols && r * cols + c < imgs.size(); c++)
			{
				int x = gap + c * (width + gap);
				g.setColor(Theme.LIGHT);
				g.drawString(names.get(r * cols + c), x, y + 13);
				g.drawImage(imgs.get(r * cols + c), x, y + label, null);
			}
			y += rowH[r] + label + gap;
		}
		g.dispose();
		return sheet;
	}

	// ---- fakes ---------------------------------------------------------------------------------------------------

	static ItemIcons icons()
	{
		Map<Integer, ImageIcon> cache = new HashMap<>();
		return (id, label) -> label.setIcon(cache.computeIfAbsent(id, SidebarV2Preview::loadIcon));
	}

	private static String placeholderName(int id)
	{
		ItemRef r = catalog().get(id);
		return r == null ? null : r.getName();
	}

	private static ImageIcon loadIcon(int id)
	{
		try (InputStream in = SidebarV2Preview.class.getResourceAsStream("/v2/icons/" + id + ".png"))
		{
			if (in != null)
			{
				return new ImageIcon(ImageIO.read(in));
			}
		}
		catch (Exception ignored)
		{
			// placeholder below
		}
		return com.flippingutilities.v2.ui.components.ItemPlaceholder.icon(placeholderName(id));
	}

	static ItemCatalog catalog()
	{
		List<ItemRef> items = Arrays.asList(
			new ItemRef(4151, "Abyssal whip", true, 70),
			new ItemRef(13265, "Abyssal dagger", true, 8),
			new ItemRef(13263, "Abyssal bludgeon", true, 8),
			new ItemRef(12004, "Kraken tentacle", true, 70),
			new ItemRef(11802, "Armadyl godsword", true, 8),
			new ItemRef(11832, "Bandos chestplate", true, 8),
			new ItemRef(13190, "Old school bond", false, 100),
			new ItemRef(21034, "Dexterous prayer scroll", true, 8),
			new ItemRef(561, "Nature rune", false, 18000));
		return new ItemCatalog()
		{
			@Override
			public List<ItemRef> search(String query, int max)
			{
				String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
				if (q.length() < 2)
				{
					return new ArrayList<>();
				}
				return items.stream().filter(i -> i.getName().toLowerCase(Locale.ROOT).contains(q))
					.limit(max).collect(Collectors.toList());
			}

			@Override
			public ItemRef get(int itemId)
			{
				return items.stream().filter(i -> i.getId() == itemId).findFirst().orElse(null);
			}
		};
	}

	/** A deterministic random walk around the mockup prices, anchored to now (the chart uses the wall clock). */
	static final class SyntheticMarket implements MarketDataSource
	{
		private final long nowSec;

		SyntheticMarket(long nowMs)
		{
			this.nowSec = nowMs / 1000;
		}

		private static long mid(int itemId)
		{
			switch (itemId)
			{
				case 11802:
					return 15_010_000L;
				case 4151:
					return 1_790_000L;
				default:
					return 100_000L;
			}
		}

		@Override
		public CompletableFuture<MarketQuote> quote(int itemId)
		{
			long m = mid(itemId);
			return CompletableFuture.completedFuture(new MarketQuote(m + m / 75, m - m / 75, nowSec - 90, nowSec - 140, 1_200L));
		}

		@Override
		public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep)
		{
			long step = timestep == Timestep.FIVE_MINUTES ? 300 : timestep == Timestep.ONE_HOUR ? 3600
				: timestep == Timestep.SIX_HOURS ? 6 * 3600 : 86400;
			int n = 170;
			Random rnd = new Random(itemId * 31L + step);
			long m = mid(itemId);
			double price = m * 0.985;
			List<TimeseriesPoint> pts = new ArrayList<>();
			long end = nowSec / step * step;
			for (int i = n - 1; i >= 0; i--)
			{
				price += (rnd.nextGaussian() * 0.004 + 0.0002) * m;
				long hi = Math.round(price + m * 0.006);
				long lo = Math.round(price - m * 0.006);
				pts.add(new TimeseriesPoint(end - i * step, hi, lo, (long) (2 + rnd.nextInt(30)), (long) (2 + rnd.nextInt(30))));
			}
			return CompletableFuture.completedFuture(new TimeseriesResponse(pts, (long) itemId, end - n * step, end, step));
		}

		@Override
		public String attribution()
		{
			return "prices: OSRS Wiki";
		}
	}
}
