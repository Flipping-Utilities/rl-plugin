package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemCatalog;
import com.flippingutilities.itemview.ItemRef;
import com.flippingutilities.itemview.MarketDataSource;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesPoint;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemChartComponent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Offscreen renders of the one item page (the 2.0 {@link ItemScreen}, reached from search, rows, slots and the GE
 * chip) in its edge states: loading, loaded, hover, another range, no history, a price error, a long name, a chart
 * whose data stops early, and search results / no results. Usage: {@code ./gradlew renderItemView [-Pout=dir]}.
 * Uses the sidebar preview's sample data and fakes (no client, no network).
 */
public final class ItemViewRenders
{
	static final int RELIC = 28777;
	static final String RELIC_NAME = "Trailblazer reloaded relic hunter (t1) armour set";

	private ItemViewRenders()
	{
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 ? "build/ui-preview/item-view" : args[0]);
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (int width : SidebarV2Preview.WIDTHS)
		{
			Map<String, BufferedImage> shots = new LinkedHashMap<>();
			for (Map.Entry<String, Consumer<State>> e : states().entrySet())
			{
				State st = new State();
				e.getValue().accept(st);
				BufferedImage[] img = new BufferedImage[1];
				SwingUtilities.invokeAndWait(() -> setUp(st));
				for (int i = 0; i < 3; i++)
				{
					SwingUtilities.invokeAndWait(() -> { });
				}
				SwingUtilities.invokeAndWait(() ->
				{
					if (st.hover)
					{
						SidebarV2Preview.render(st.f, width); // the chart learns its geometry while painting
						ItemScreen item = st.f.panel.screen(SidebarPanel.ITEM);
						ItemChartComponent chart = item.chart();
						chart.hover((int) (chart.getWidth() * 0.62), chart.getHeight() / 2);
					}
					img[0] = SidebarV2Preview.render(st.f, width);
				});
				shots.put(e.getKey(), img[0]);
				ImageIO.write(img[0], "png", new File(out, e.getKey() + "-" + width + ".png"));
			}
			ImageIO.write(SidebarV2Preview.sheet(shots, width), "png", new File(out, "sheet-" + width + ".png"));
		}
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	/** One state: the sidebar fixture plus how this state's market, loads and actions behave. */
	static final class State
	{
		final SidebarV2Preview.Fixture f = new SidebarV2Preview.Fixture();
		MarketDataSource market = new SidebarV2Preview.SyntheticMarket(f.now);
		/** false: reads never finish (the loading state). */
		boolean loads = true;
		boolean hover;
		Consumer<SidebarPanel> after = p -> { };
	}

	static Map<String, Consumer<State>> states()
	{
		Map<String, Consumer<State>> s = new LinkedHashMap<>();
		s.put("search-results", st -> st.after = p -> p.searchField().setText("abyssal"));
		s.put("search-empty", st -> st.after = p -> p.searchField().setText("zzzz"));
		s.put("loading", st ->
		{
			st.loads = false;
			st.market = new Pending();
			st.after = p -> p.openItem(SampleIds.WHIP, "Abyssal whip");
		});
		s.put("loaded", st -> st.after = p -> p.openItem(SampleIds.WHIP, "Abyssal whip"));
		s.put("loaded-hover", st ->
		{
			st.hover = true;
			st.after = p -> p.openItem(SampleIds.WHIP, "Abyssal whip");
		});
		s.put("loaded-1w", st -> st.after = p ->
		{
			p.openItem(SampleIds.AGS, "Armadyl godsword");
			((ItemScreen) p.screen(SidebarPanel.ITEM)).selectRange(Timestep.ONE_HOUR);
		});
		s.put("no-history", st -> st.after = p -> p.openItem(12004, "Kraken tentacle"));
		s.put("error", st ->
		{
			st.market = new Failing();
			st.after = p -> p.openItem(SampleIds.WHIP, "Abyssal whip");
		});
		s.put("long-name", st -> st.after = p -> p.openItem(RELIC, RELIC_NAME));
		s.put("no-data-after", st ->
		{
			st.market = new StopsEarly(st.f.now, 2 * 86400L);
			st.after = p ->
			{
				p.openItem(SampleIds.AGS, "Armadyl godsword");
				((ItemScreen) p.screen(SidebarPanel.ITEM)).selectRange(Timestep.ONE_HOUR);
			};
		});
		return s;
	}

	static void setUp(State st)
	{
		SidebarV2Preview.Fixture f = st.f;
		f.data.whatsNew(false).migrationConfirmed(true);
		SidebarSources sources = SidebarSources.builder()
			.live(f.data).ledger(f.data).unresolved(f.data).migration(f.data).actions(f.data)
			.catalog(catalog()).market(st.market).icons(SidebarV2Preview.icons())
			.version(f.data::version).clock(f.clock).build();
		// the loading state reads everything else (account, tabs) but never answers the item's own reads
		boolean[] hold = {false};
		java.util.concurrent.Executor loads = r ->
		{
			if (!hold[0])
			{
				r.run();
			}
		};
		f.ctl = new SidebarController(sources, f.state, null, Runnable::run, loads, Runnable::run);
		f.panel = new SidebarPanel(f.ctl, null);
		f.panel.refreshAll();
		hold[0] = !st.loads;
		st.after.accept(f.panel);
	}

	/** The preview catalog plus a long-named item. */
	static ItemCatalog catalog()
	{
		ItemCatalog base = SidebarV2Preview.catalog();
		ItemRef relic = new ItemRef(RELIC, RELIC_NAME, true, 5);
		return new ItemCatalog()
		{
			@Override
			public List<ItemRef> search(String query, int max)
			{
				return base.search(query, max);
			}

			@Override
			public ItemRef get(int itemId)
			{
				return itemId == RELIC ? relic : base.get(itemId);
			}
		};
	}

	/** Sample ids (package-private in the sample data). */
	static final class SampleIds
	{
		static final int WHIP = 4151;
		static final int AGS = 11802;
	}

	/** Requests that never answer: the page as it looks right after opening. */
	static final class Pending implements MarketDataSource
	{
		@Override
		public CompletableFuture<MarketQuote> quote(int itemId)
		{
			return new CompletableFuture<>();
		}

		@Override
		public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep)
		{
			return new CompletableFuture<>();
		}

		@Override
		public String attribution()
		{
			return "prices: OSRS Wiki";
		}
	}

	/** The price source is down (HTTP 503). */
	static final class Failing implements MarketDataSource
	{
		private static <T> CompletableFuture<T> failed()
		{
			CompletableFuture<T> f = new CompletableFuture<>();
			f.completeExceptionally(new java.io.IOException("HTTP 503"));
			return f;
		}

		@Override
		public CompletableFuture<MarketQuote> quote(int itemId)
		{
			return failed();
		}

		@Override
		public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep)
		{
			return failed();
		}

		@Override
		public String attribution()
		{
			return "prices: OSRS Wiki";
		}
	}

	/** The synthetic market, with the series cut {@code gapSeconds} before now (no trades since). */
	static final class StopsEarly implements MarketDataSource
	{
		private final SidebarV2Preview.SyntheticMarket inner;
		private final long cutSec;

		StopsEarly(long nowMs, long gapSeconds)
		{
			this.inner = new SidebarV2Preview.SyntheticMarket(nowMs);
			this.cutSec = nowMs / 1000 - gapSeconds;
		}

		@Override
		public CompletableFuture<MarketQuote> quote(int itemId)
		{
			return inner.quote(itemId);
		}

		@Override
		public CompletableFuture<TimeseriesResponse> series(int itemId, Timestep timestep)
		{
			return inner.series(itemId, timestep).thenApply(r ->
			{
				List<TimeseriesPoint> kept = new ArrayList<>();
				for (TimeseriesPoint p : r.getData())
				{
					if (p.getTimestamp() <= cutSec)
					{
						kept.add(p);
					}
				}
				return new TimeseriesResponse(kept, r.getItemId(), r.getStartTimestamp(), cutSec, r.getTimestep());
			});
		}

		@Override
		public String attribution()
		{
			return "prices: OSRS Wiki";
		}
	}
}
