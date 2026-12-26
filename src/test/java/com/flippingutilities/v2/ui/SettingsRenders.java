package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.sync.SyncV2Status;
import com.flippingutilities.v2.ui.model.CloudSnapshot;
import com.flippingutilities.v2.ui.model.ActionResult;
import com.flippingutilities.v2.ui.model.DataSnapshot;
import com.flippingutilities.v2.ui.model.OldNameBack;
import com.flippingutilities.v2.ui.model.RestoreCheck;
import com.flippingutilities.v2.ui.sample.SampleCloud;
import com.flippingutilities.v2.ui.sample.SampleData;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Renders of the settings, osrs.cloud, and backup and data pages in every state, at 2x and in the heights the sidebar
 * really gets. Usage: {@code ./gradlew renderSettings [-Pout=dir] [-Ponly=name,name]}. Names and sizes as in
 * {@link TradeTabRenders}.
 */
public final class SettingsRenders
{
	private static final int FULL = 0;
	private static final int[] FOLD = {TradeTabRenders.WIDE, TradeTabRenders.FIXED}, TALL = {TradeTabRenders.WIDE, TradeTabRenders.TALL},
		ALL = {TradeTabRenders.WIDE, FULL}, NARROW = {TradeTabRenders.NARROW, FULL}, NARROW_FOLD = {TradeTabRenders.NARROW, TradeTabRenders.FIXED};

	/** A set-up sidebar and its sources. */
	static final class Run
	{
		final long now = SidebarV2Preview.NOW;
		final SampleCloud cloud = new SampleCloud(now);
		final SampleData data = new SampleData(now);
		final SidebarViewState state = new SidebarViewState();
		SidebarController ctl;
		SidebarPanel panel;
		/** Work asked for stays "busy" while set. */
		boolean hold;

		/** Novitas is logged in; Pak hem isn't. */
		Run pakHem()
		{
			state.setAccountId(SampleSidebarData.PAK_HEM);
			return this;
		}

		void open()
		{
			SampleSidebarData sample = SampleSidebarData.novitas(now, SidebarV2Preview.ZONE).whatsNew(false).migrationConfirmed(true);
			SidebarSources sources = SidebarV2Preview.withSurfaces(SidebarSources.builder().live(sample).ledger(sample).unresolved(sample)
				.migration(sample).actions(sample).catalog(SidebarV2Preview.catalog()).market(new SidebarV2Preview.SyntheticMarket(now))
				.icons(SidebarV2Preview.icons()).version(() -> cloud.version()).cloud(cloud).data(data)
				.clock(Clock.fixed(Instant.ofEpochMilli(now), SidebarV2Preview.ZONE)).build());
			ctl = new SidebarController(sources, state, null, r ->
			{
				if (!hold)
				{
					r.run();
				}
			}, Runnable::run, Runnable::run);
			panel = new SidebarPanel(ctl, () -> "2.0.0-beta.3");
			panel.refreshAll();
		}

		DataScreen data()
		{
			panel.openData();
			DataScreen s = panel.screen(SidebarPanel.DATA);
			s.files(new DataScreen.Files()
			{
				@Override
				public net.runelite.client.util.Filepath save(String name, String kind, String extension)
				{
					return SampleData.file(name);
				}

				@Override
				public net.runelite.client.util.Filepath open(String kind, String... extensions)
				{
					return SampleData.file("Novitas-backup-2026-11-02.jsonl");
				}
			});
			return s;
		}

		CloudScreen cloud()
		{
			panel.openCloud();
			return panel.screen(SidebarPanel.CLOUD);
		}
	}

	private static final class Shot
	{
		final int[][] sizes;
		final Consumer<Run> before;
		final Consumer<Run> after;

		Shot(Consumer<Run> before, Consumer<Run> after, int[]... sizes)
		{
			this.before = before;
			this.after = after;
			this.sizes = sizes.length > 0 ? sizes : new int[][]{FOLD};
		}
	}

	private SettingsRenders()
	{
	}

	private static Map<String, Shot> shots()
	{
		Consumer<Run> none = r -> { };
		Consumer<Run> settings = r -> r.panel.openSettings();
		Consumer<Run> cloud = Run::cloud;
		Consumer<Run> data = Run::data;
		Map<String, Shot> m = new LinkedHashMap<>();
		m.put("01-settings", new Shot(none, settings, FOLD, TALL, NARROW_FOLD));
		m.put("02-settings-synced", new Shot(r -> r.cloud.signedIn(CloudSnapshot.Sync.SYNCED), settings));
		m.put("03-settings-offline", new Shot(r -> r.cloud.signedIn(CloudSnapshot.Sync.OFFLINE), settings));
		m.put("04-settings-coming-from-1x", new Shot(none, r ->
		{
			r.panel.openSettings();
			r.panel.<SettingsScreen>screen(SidebarPanel.SETTINGS).unfold();
		}, FOLD, TALL, NARROW_FOLD));
		m.put("10-signed-out", new Shot(none, cloud, FOLD, TALL, NARROW_FOLD));
		m.put("11-starting", new Shot(r -> r.cloud.signIn(), cloud));
		m.put("12-code", new Shot(r -> r.cloud.withCode(), cloud, FOLD, NARROW_FOLD));
		for (CloudSnapshot.Problem p : CloudSnapshot.Problem.values())
		{
			m.put("13-" + p.name().toLowerCase().replace('_', '-'), new Shot(r -> r.cloud.set(b -> b.problem(p)), cloud));
		}
		for (CloudSnapshot.Sync s : CloudSnapshot.Sync.values())
		{
			m.put("14-" + s.name().toLowerCase().replace('_', '-'), new Shot(r -> r.cloud.signedIn(s), cloud, s == CloudSnapshot.Sync.SYNCED
				? new int[][]{FOLD, TALL, NARROW} : new int[][]{FOLD}));
		}
		m.put("16-accounts-signed-out", new Shot(r -> r.cloud.accounts(), cloud, FOLD, TALL, NARROW_FOLD));
		m.put("17-accounts-synced", new Shot(r -> r.cloud.accounts().signedIn(CloudSnapshot.Sync.SYNCED), cloud, FOLD, TALL, NARROW_FOLD));
		m.put("18-one-stays-here", new Shot(r ->
		{
			r.cloud.accounts().signedIn(CloudSnapshot.Sync.SYNCED).sync("22", false);
			r.cloud.set(b -> b.linkedWaiting(3).unknownFiles(Arrays.asList("Zezima", "Woox")));
		}, cloud, FOLD, TALL, NARROW_FOLD));
		m.put("15-other-user", new Shot(r -> r.cloud.signedIn(CloudSnapshot.Sync.SYNCED).set(b -> b.othersAccounts(Arrays.asList("Pak hem"))), cloud));
		SyncV2Status.Shared.Why[] whys = SyncV2Status.Shared.Why.values();
		for (int i = 0; i < whys.length; i += 2)
		{
			SyncV2Status.Shared.Why first = whys[i], second = whys[Math.min(i + 1, whys.length - 1)];
			m.put("19-same-trades" + (i == 0 ? "" : "-" + i), new Shot(r -> r.cloud.sameTrades(first, second), cloud, FOLD, TALL, NARROW_FOLD));
		}
		m.put("19-removed", new Shot(r -> r.cloud.gone(CloudSnapshot.Gone.REMOVED), cloud, FOLD, TALL, NARROW_FOLD));
		m.put("19-vanished", new Shot(r -> r.cloud.gone(CloudSnapshot.Gone.VANISHED), cloud, FOLD, TALL, NARROW_FOLD));
		m.put("20-data", new Shot(none, data, FOLD, TALL, NARROW_FOLD));
		m.put("21-data-all", new Shot(r -> r.state.setAllAccounts(true), data));
		m.put("22-data-logged-out", new Shot(Run::pakHem, data));
		m.put("23-restore", new Shot(none, r -> r.data().restoreRow().press(), FOLD, NARROW));
		m.put("24-restore-ask", new Shot(r -> { r.data.backups = false; r.cloud.signedIn(CloudSnapshot.Sync.SYNCED); }, r -> r.data().restoreRow().press(), FOLD, NARROW));
		m.put("25-restore-refused", new Shot(r ->
		{
			r.data.backups = false;
			r.data.check = RestoreCheck.refused("This backup is of Pak hem, not Novitas");
		}, r -> r.data().restoreRow().press()));
		m.put("26-delete-ask", new Shot(r -> r.pakHem().cloud.signedIn(CloudSnapshot.Sync.SYNCED), r -> r.data().deleteRow().press(), FOLD, ALL));
		m.put("26-delete-unsent", new Shot(r ->
		{
			r.pakHem().cloud.signedIn(CloudSnapshot.Sync.SYNCED);
			r.data.unsent = 3;
		}, r -> r.data().deleteRow().press(), FOLD, NARROW));
		m.put("27-deleted", new Shot(Run::pakHem, r ->
		{
			DataScreen s = r.data();
			r.ctl.act(() -> r.data.delete(SampleSidebarData.PAK_HEM, false));
			s.refresh();
		}, FOLD));
		m.put("28-busy", new Shot(none, r ->
		{
			DataScreen s = r.data();
			r.hold = true;
			s.backupRow().press();
		}));
		m.put("29-done", new Shot(none, r ->
		{
			DataScreen s = r.data();
			s.csvRow().press();
			s.csvButton().doClick();
		}));
		m.put("30-v1", new Shot(none, r -> r.data().v1Row().press(), ALL));
		m.put("31-v1-away", new Shot(r -> r.data.v1 = DataSnapshot.V1.PACKED, r -> r.data().v1Row().press(), ALL));
		Consumer<Run> waiting = r -> r.data.oldNames = Arrays.asList(SampleData.oldName("Zulrah alt", 3_200, 2021, 2026, 1_204_600_000L),
			SampleData.oldName("Iron no more", 214, 2024, 2024, -1_310_000L),
			SampleData.oldName("Mammoth Womb", 124_000, 2021, 2026, 86_000_000L).toBuilder().backup("Mammoth Womb.backup.json").build(),
			SampleData.oldName("Pak hem", 96, 2023, 2024, 420_000).toBuilder().taken(true).build(),
			SampleData.oldName("Mule one", 96, 2023, 2024, 0).toBuilder().takenOut(true).build());
		Consumer<Run> oldName = r ->
		{
			r.data();
			r.panel.openOldName(SampleSidebarData.NOVITAS);
		};
		m.put("40-old-name-row", new Shot(waiting, data, FOLD, NARROW));
		m.put("41-old-name", new Shot(waiting, oldName, ALL, NARROW));
		m.put("42-old-name-ask", new Shot(waiting, oldName.andThen(r ->
			SettingsPagesTest.button(r.panel.<DataScreen>screen(SidebarPanel.DATA).oldNameCard(), "Zulrah alt").doClick()), ALL, NARROW));
		m.put("43-old-name-damaged", new Shot(waiting, oldName.andThen(r ->
			SettingsPagesTest.button(r.panel.<DataScreen>screen(SidebarPanel.DATA).oldNameCard(), "Mammoth Womb").doClick()), ALL, NARROW));
		Consumer<Run> back = r -> r.data.oldName = "Zulrah alt";
		m.put("46-old-name-back", new Shot(back, oldName, ALL, NARROW));
		m.put("47-old-name-back-ask", new Shot(back.andThen(r -> r.data.back = new OldNameBack(null, 12_345, 678, 9, 0)), oldName.andThen(r ->
			SettingsPagesTest.button(r.panel.<DataScreen>screen(SidebarPanel.DATA).oldNameCard(), "Take it out…").doClick()), ALL, NARROW));
		m.put("48-old-name-back-refused", new Shot(back.andThen(r -> r.data.back = OldNameBack.refused(
			"The data needed to take this history out again is gone from this computer. Nothing changed.")), oldName.andThen(r ->
			SettingsPagesTest.button(r.panel.<DataScreen>screen(SidebarPanel.DATA).oldNameCard(), "Take it out…").doClick()), ALL, NARROW));
		m.put("44-old-name-taken", new Shot(waiting, oldName.andThen(r ->
			SettingsPagesTest.button(r.panel.<DataScreen>screen(SidebarPanel.DATA).oldNameCard(), "Pak hem").doClick()), ALL, NARROW));
		String[] refused = {
			"Mammoth Womb.json is gone, and what you bought before 2.0 is in it. Put it back into .runelite/flipping first",
			"Mammoth Womb.json lacks 12345 trades 2.0 has from it, and there is no readable copy with them; nothing changed. \"Add my 2.0 trades to it\""
				+ " (Settings, Backup and data, Go back to 1.x) puts them back",
			"Mammoth Womb.json lacks 12345 trades 2.0 has from it, and there is no readable copy with them; nothing changed. First say whether to keep"
				+ " the trades that were removed outside 2.0 (the notice in the sidebar)",
			"Mammoth Womb.json couldn't be copied, so nothing changed. Is the disk full, or does another program have the file open?"};
		for (int i = 0; i < refused.length; i++)
		{
			String why = refused[i];
			m.put("45-old-name-refused-" + (char) ('a' + i), new Shot(waiting, oldName.andThen(r -> r.ctl.act(() -> ActionResult.failed(why))), NARROW, FOLD));
		}
		m.put("32-no-account", new Shot(r -> r.data.withoutAccounts(), data));
		m.put("33-not-set-up", new Shot(r -> r.data.recorded = false, data));
		m.put("34-loading", new Shot(r -> r.data.running = false, data));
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
			System.exit(1);
		}
		System.exit(0);
	}

	private static void render(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/settings" : args[0]);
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
				SwingUtilities.invokeAndWait(() ->
				{
					e.getValue().before.accept(r);
					r.open();
					r.panel.setSize(size[0], TradeTabRenders.FIXED);
					e.getValue().after.accept(r);
				});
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
}
