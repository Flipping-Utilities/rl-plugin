package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.model.AccountScope;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.LedgerSource;
import com.flippingutilities.v2.ui.model.UnresolvedKind;
import com.flippingutilities.v2.ui.model.UnresolvedRow;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.unresolved.UnresolvedDemo;
import java.awt.image.BufferedImage;
import java.io.File;
import java.lang.reflect.Proxy;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Offscreen renders of the Unresolved screens with real detector output: a scripted demo profile (made-up trades,
 * {@link UnresolvedDemo}) through the real engine, detectors and {@code UnresolvedSidebar}; the rest of the sidebar
 * comes from the W5 sample data. Usage: {@code ./gradlew renderUnresolved [-Pout=dir]}.
 */
public final class UnresolvedRenders
{
	private UnresolvedRenders()
	{
	}

	/** One state: the demo profile, the sample data for everything else, and the panel. */
	static final class Fixture
	{
		final long now = SidebarV2Preview.NOW;
		final Clock clock = Clock.fixed(Instant.ofEpochMilli(now), SidebarV2Preview.ZONE);
		final SampleSidebarData data = SampleSidebarData.novitas(now, SidebarV2Preview.ZONE).whatsNew(false).migrationConfirmed(true);
		final UnresolvedDemo demo = UnresolvedDemo.build(now, SidebarV2Preview.ZONE, SampleSidebarData.WEEK_PROFIT);
		final SidebarViewState state = new SidebarViewState();
		SidebarController ctl;
		SidebarPanel panel;
		Consumer<SidebarPanel> after;

		SidebarSources sources()
		{
			LedgerSource ledger = demo.sidebar.ledger(withBowSale(data, demo.bowSaleAt));
			return SidebarSources.builder()
				.live(data).ledger(ledger).unresolved(demo.sidebar).migration(data).actions(demo.sidebar.actions(data))
				.catalog(SidebarV2Preview.catalog()).market(new SidebarV2Preview.SyntheticMarket(now)).icons(SidebarV2Preview.icons())
				.version(() -> data.version() * 31 + demo.sidebar.version()).clock(clock).build();
		}

		String key(UnresolvedKind kind, int itemId)
		{
			for (UnresolvedRow r : demo.sidebar.unresolved(AccountScope.ALL).getRows())
			{
				if (r.getKind() == kind && r.getItemId() == itemId)
				{
					return r.getKey();
				}
			}
			StringBuilder all = new StringBuilder();
			demo.sidebar.unresolved(AccountScope.ALL).getRows().forEach(r -> all.append(r.getKind()).append(' ').append(r.getItemName())
				.append(" / ").append(r.getGuess()).append('\n'));
			throw new IllegalStateException("no " + kind + " row for " + itemId + ":\n" + all);
		}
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

	static Map<String, Consumer<Fixture>> states()
	{
		Map<String, Consumer<Fixture>> s = new LinkedHashMap<>();
		s.put("w4-01-profit-tile", f -> f.state.setTab(SidebarViewState.TAB_PROFIT));
		s.put("w4-02-unresolved", f -> f.after = SidebarPanel::openUnresolved);
		s.put("w4-03-unresolved-all", f -> f.after = p ->
		{
			p.openUnresolved();
			UnresolvedScreen u = p.screen(SidebarPanel.UNRESOLVED);
			u.showSmallerButton().doClick();
		});
		s.put("w4-04-detail-kept", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.MISSING_BUY, 20997)));
		s.put("w4-05-detail-always", f -> f.after = p ->
		{
			p.openUnresolvedDetail(f.key(UnresolvedKind.MISSING_BUY, 20997));
			UnresolvedDetailScreen d = p.screen(SidebarPanel.UNRESOLVED_DETAIL);
			d.openRule();
		});
		s.put("w4-06-detail-recipe", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.MADE_FROM_PARTS, 26384)));
		s.put("w4-07-detail-other-account", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.OTHER_ACCOUNT, 4151)));
		s.put("w4-08-detail-long-held", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.LONG_HELD, 22325)));
		s.put("w4-09-detail-reverse", f -> f.after = p -> p.openUnresolvedDetail(f.key(UnresolvedKind.REVERSE, 21003)));
		s.put("w4-10-older-than-2", f -> f.after = p ->
		{
			p.openUnresolved();
			p.openUnresolvedOlder();
		});
		s.put("w4-11-accept-sure-toast", f -> f.after = p ->
		{
			p.openUnresolved();
			UnresolvedScreen u = p.screen(SidebarPanel.UNRESOLVED);
			u.acceptSureButton().doClick();
		});
		s.put("w4-12-resolved-this-month", f -> f.after = p ->
		{
			f.ctl.act(() -> f.ctl.sources().getActions().acceptAllSure(f.ctl.scope()));
			f.ctl.act(() -> f.ctl.sources().getActions().acceptGuess(f.ctl.scope(), f.key(UnresolvedKind.MISSING_BUY, 20997)));
			p.openUnresolved();
			p.openUnresolvedResolved();
		});
		s.put("w4-13-item-inline-fix", f -> f.after = p -> p.openItem(20997, "Twisted bow"));
		return s;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 ? "docs/v2/renders/w4" : args[0]);
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (int width : SidebarV2Preview.WIDTHS)
		{
			Map<String, BufferedImage> shots = new LinkedHashMap<>();
			for (Map.Entry<String, Consumer<Fixture>> state : states().entrySet())
			{
				Fixture f = new Fixture();
				BufferedImage[] img = new BufferedImage[1];
				SwingUtilities.invokeAndWait(() ->
				{
					state.getValue().accept(f);
					f.ctl = new SidebarController(f.sources(), f.state, null, Runnable::run, Runnable::run);
					f.panel = new SidebarPanel(f.ctl, null);
					f.panel.refreshAll();
					if (f.after != null)
					{
						f.after.accept(f.panel);
					}
				});
				for (int i = 0; i < 3; i++)
				{
					SwingUtilities.invokeAndWait(() -> { });
				}
				SwingUtilities.invokeAndWait(() -> img[0] = render(f, width));
				shots.put(state.getKey(), img[0]);
				ImageIO.write(img[0], "png", new File(out, state.getKey() + "-" + width + ".png"));
			}
			ImageIO.write(SidebarV2Preview.sheet(shots, width), "png", new File(out, "sheet-" + width + ".png"));
		}
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	private static BufferedImage render(Fixture f, int width)
	{
		SidebarV2Preview.Fixture shim = new SidebarV2Preview.Fixture();
		shim.panel = f.panel;
		shim.ctl = f.ctl;
		return SidebarV2Preview.render(shim, width);
	}
}
