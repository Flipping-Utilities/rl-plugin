package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.runtime.UpgradeScenes;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.FirstRunState;
import com.flippingutilities.v2.ui.model.LiveSource;
import com.flippingutilities.v2.ui.sample.SampleSidebarData;
import com.flippingutilities.v2.ui.sample.TradeScenes;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.time.Clock;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * The first start of 2.0 in every state, at 2x, over the real runtime upgrading 1.x files made for it ({@link UpgradeScenes}).
 * Usage: {@code ./gradlew renderUpgrade [-Pout=dir] [-Ponly=name,name]}. Names and sizes as in {@link TradeTabRenders}.
 */
public final class UpgradeRenders
{
	private static final int[] FOLD = {TradeTabRenders.WIDE, TradeTabRenders.FIXED}, NARROW = {TradeTabRenders.NARROW, TradeTabRenders.FIXED},
		FULL = {TradeTabRenders.WIDE, 0};
	private static final String HASH = "7701";
	private static final String ME = "Novitas";

	private interface Setup
	{
		void run(UpgradeScenes s) throws Exception;
	}

	private static final class Shot
	{
		final Setup setup;
		int[][] sizes = {FOLD};
		/** The offers of somebody playing, in place of none. */
		boolean offers;
		/** Logged in, no offers yet. */
		boolean playing;
		String tab = SidebarViewState.TAB_TRADE;
		boolean all;
		String account;
		/** What a button started and isn't done yet. */
		String busy;
		Consumer<SidebarPanel> after = p -> { };

		Shot(Setup setup)
		{
			this.setup = setup;
		}

		Shot sizes(int[]... sizes)
		{
			this.sizes = sizes;
			return this;
		}

		Shot with(Consumer<Shot> c)
		{
			c.accept(this);
			return this;
		}
	}

	private UpgradeRenders()
	{
	}

	private static void found(UpgradeScenes s) throws Exception
	{
		s.file(ME, 3_200, 4, 1).start();
		s.until(ME, MigrationStatus.State.WAITING);
	}

	private static void upgrade(UpgradeScenes s) throws Exception
	{
		s.login(HASH, ME);
		s.until(ME, MigrationStatus.State.MIGRATED);
	}

	private static void loaded(UpgradeScenes s) throws Exception
	{
		found(s);
		upgrade(s);
	}

	private static void ten(UpgradeScenes s) throws Exception
	{
		String[] names = {ME, "Pak hem", "A big flip", "Takina", "Herb runner", "Zulrah alt", "Bank alt", "Iron no more", "Mule one", "Cape collector"};
		for (int i = 0; i < names.length; i++)
		{
			s.file(names[i], 240 + 460 * i, 1 + i % 5, i % 3);
		}
		s.start();
		for (String n : names)
		{
			s.until(n, MigrationStatus.State.WAITING);
		}
	}

	private static Map<String, Shot> shots()
	{
		Map<String, Shot> m = new LinkedHashMap<>();
		m.put("01-found", new Shot(UpgradeRenders::found).sizes(FOLD, NARROW));
		m.put("02-found-ten", new Shot(UpgradeRenders::ten).sizes(FOLD, NARROW));
		m.put("03-loading", new Shot(s ->
		{
			s.file(ME, 180_000, 5, 1).start();
			s.until(ME, MigrationStatus.State.WAITING);
			s.login(HASH, ME);
			await(() -> s.runtime().statusOf(HASH).getDone() > 60_000);
		}).sizes(FOLD, NARROW).with(x -> x.offers = true));
		m.put("04-loaded", new Shot(UpgradeRenders::loaded).sizes(FOLD, NARROW, FULL).with(x -> x.offers = true));
		m.put("05-loaded-later", new Shot(s ->
		{
			s.seen = true;
			loaded(s);
		}).sizes(FOLD, NARROW).with(x -> x.offers = true));
		m.put("06-second-account", new Shot(s ->
		{
			ten(s);
			upgrade(s);
			s.seen = true;
			s.runtime().confirm(HASH).join();
		}).with(x -> x.account = "Pak hem"));
		m.put("07-all-accounts", new Shot(s ->
		{
			ten(s);
			upgrade(s);
		}).with(x -> x.all = x.offers = true));
		m.put("08-damaged", new Shot(s ->
		{
			s.raw(ME, "{\"lastOffers\":{},\"trades\":[{\"id\":4151,\"name\":\"Abyssal whip\",\"h\":{\"sO\":[{\"uuid\":\"5a0c").start();
			s.until(ME, MigrationStatus.State.FAILED);
			s.login(HASH, ME);
			await(() -> s.runtime().statusOf(HASH) != null && s.runtime().statusOf(HASH).isOpen());
		}).sizes(FOLD, NARROW).with(x -> x.offers = true));
		m.put("09-new", new Shot(UpgradeScenes::start).sizes(FOLD, NARROW));
		m.put("10-new-playing", new Shot(s ->
		{
			s.start();
			s.login(HASH, ME);
			await(() -> s.runtime().upgraded(HASH));
		}).with(x -> x.playing = true));
		m.put("11-renamed", new Shot(s ->
		{
			s.file("Old name", 3_200, 4, 1).start();
			s.until("Old name", MigrationStatus.State.WAITING);
			s.login(HASH, ME);
			await(() -> s.runtime().upgraded(HASH));
		}).sizes(FOLD, NARROW).with(x -> x.playing = true));
		m.put("19-old-name", new Shot(s ->
		{
			s.file("Old name", 3_200, 4, 1).file("Pak hem", 240, 2, 0).start();
			s.until("Old name", MigrationStatus.State.WAITING);
			s.until("Pak hem", MigrationStatus.State.WAITING);
			s.seen = true;
			s.login(HASH, ME);
			await(() -> s.runtime().upgraded(HASH));
			s.claim("Old name", HASH, ME);
		}).sizes(FOLD, NARROW).with(x -> x.offers = true));
		m.put("20-loaded-one-waits", new Shot(s ->
		{
			s.file("Old name", 240, 2, 0);
			s.seen = true;
			loaded(s);
			s.until("Old name", MigrationStatus.State.WAITING);
		}).sizes(FOLD, NARROW).with(x -> x.offers = true));
		m.put("21-old-name-all", new Shot(s ->
		{
			ten(s);
			upgrade(s);
			s.claim("Pak hem", "7702", "A new name");
			s.claim("Takina", "7703", "Twelve chars");
		}).sizes(FOLD, NARROW).with(x -> x.all = x.offers = true));
		m.put("22-adding-old-name", new Shot(s ->
		{
			s.file("Old name", 3_200, 4, 1).start();
			s.until("Old name", MigrationStatus.State.WAITING);
			s.login(HASH, ME);
			await(() -> s.runtime().upgraded(HASH));
		}).sizes(FOLD, NARROW).with(x ->
		{
			x.playing = true;
			x.busy = DataScreen.ADDING;
		}));
		m.put("12-second-client", new Shot(s ->
		{
			found(s);
			s.second();
		}));
		m.put("13-profit-found", new Shot(UpgradeRenders::found).with(x -> x.tab = SidebarViewState.TAB_PROFIT));
		m.put("15-ten-loaded", new Shot(s ->
		{
			ten(s);
			upgrade(s);
		}).with(x -> x.offers = true));
		m.put("16-where", new Shot(UpgradeRenders::loaded).sizes(FOLD, FULL).with(x ->
		{
			x.offers = true;
			x.after = p -> open(p, "Where is it now?", "New in 2.0");
		}));
		m.put("17-syncing", new Shot(s ->
		{
			s.sends = new FirstRunState.Sends(true, true);
			loaded(s);
		}).with(x -> x.offers = true));
		m.put("14-kept", new Shot(s ->
		{
			s.file(ME, 12_000, 5, 10).start();
			s.until(ME, MigrationStatus.State.WAITING);
			upgrade(s);
		}).with(x -> x.offers = true));
		return m;
	}

	/** Presses what has these words. */
	private static void open(Container c, String... words)
	{
		for (Component k : c.getComponents())
		{
			if (k instanceof GroupHeader && Arrays.asList(words).contains(((GroupHeader) k).text()))
			{
				((GroupHeader) k).press();
			}
			if (k instanceof Container)
			{
				open((Container) k, words);
			}
		}
	}

	private static void await(BooleanSupplier p) throws InterruptedException
	{
		while (!p.getAsBoolean())
		{
			Thread.sleep(10);
		}
	}

	public static void main(String[] args)
	{
		try
		{
			render(args);
		}
		catch (Exception | AssertionError e)
		{
			e.printStackTrace();
			// the runtimes' threads would keep the JVM alive
			System.exit(1);
		}
		System.exit(0);
	}

	private static void render(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 || args[0].isEmpty() ? "build/renders/upgrade" : args[0]);
		List<String> only = args.length < 2 || args[1].isEmpty() ? null : Arrays.asList(args[1].split(","));
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		if (only == null || only.stream().anyMatch("18-compare"::startsWith))
		{
			compare(out);
		}
		for (Map.Entry<String, Shot> e : shots().entrySet())
		{
			if (only != null && only.stream().noneMatch(o -> e.getKey().startsWith(o)))
			{
				continue;
			}
			Shot shot = e.getValue();
			UpgradeScenes scenes = new UpgradeScenes(SidebarV2Preview.NOW, SidebarV2Preview.ZONE);
			shot.setup.run(scenes);
			SidebarPanel[] panel = new SidebarPanel[1];
			SwingUtilities.invokeAndWait(() -> panel[0] = open(scenes, shot));
			for (int[] size : shot.sizes)
			{
				BufferedImage[] img = new BufferedImage[1];
				for (int i = 0; i < 4; i++)
				{
					// wrapping text measures again after its first layout, through invokeLater
					SwingUtilities.invokeAndWait(() -> img[0] = paint(panel[0], size[0], size[1]));
				}
				String name = e.getKey() + (size[1] == 0 ? "" : "-fold") + "-" + size[0] + ".png";
				ImageIO.write(TradeTabRenders.scaled(img[0]), "png", new File(out, name));
				System.out.println(name + " " + img[0].getHeight() + "px");
			}
			scenes.close();
		}
		System.out.println("wrote " + out.getAbsolutePath());
	}

	/** The window behind "Compare with 1.x", over an upgrade that kept the past, as it opens and with it counted again. */
	private static void compare(File out) throws Exception
	{
		UpgradeScenes scenes = new UpgradeScenes(SidebarV2Preview.NOW, SidebarV2Preview.ZONE);
		scenes.file(ME, 12_000, 5, 10).start();
		scenes.until(ME, MigrationStatus.State.WAITING);
		upgrade(scenes);
		MigrationWizard[] w = new MigrationWizard[1];
		SwingUtilities.invokeAndWait(() -> w[0] = MigrationWizardProbe.over(scenes.runtime(), scenes::name));
		scenes.runtime().review(HASH).join();
		scenes.until(ME, MigrationStatus.State.REVIEW);
		SwingUtilities.invokeAndWait(() -> w[0].open(ME + ".json"));
		MigrationWizardRenders.write(w[0], new File(out, "18-compare"));
		SwingUtilities.invokeAndWait(() -> w[0].choose(com.flippingutilities.v2.migration.MigrationMode.RECALC));
		MigrationWizardRenders.write(w[0], new File(out, "18-compare-again"));
		scenes.close();
	}

	private static SidebarPanel open(UpgradeScenes scenes, Shot shot)
	{
		SampleSidebarData none = SampleSidebarData.fresh(scenes.at, SidebarV2Preview.ZONE);
		LiveSource live = shot.offers ? TradeScenes.working(scenes.at) : shot.playing ? TradeScenes.fresh(scenes.at) : scenes.source();
		SidebarSources sources = SidebarSources.builder().live(live).ledger(scenes.source()).unresolved(none).migration(scenes.source())
			.actions(scenes.source()).catalog(SidebarV2Preview.catalog()).market(new SidebarV2Preview.SyntheticMarket(scenes.at))
			.icons(SidebarV2Preview.icons()).version(() -> 1).clock(Clock.fixed(Instant.ofEpochMilli(scenes.at), SidebarV2Preview.ZONE)).build();
		SidebarViewState state = new SidebarViewState();
		state.setTab(shot.tab);
		state.setAllAccounts(shot.all);
		state.setAccountId(shot.account);
		if (scenes.seen)
		{
			state.setWhatsNewSeen(SidebarViewState.WHATS_NEW_VERSION);
		}
		SidebarController ctl = new SidebarController(sources, state, null, shot.busy != null ? r -> { } : Runnable::run, Runnable::run, Runnable::run);
		SidebarPanel panel = new SidebarPanel(ctl, null);
		if (shot.busy != null)
		{
			ctl.act(shot.busy, () -> null);
		}
		panel.refreshAll();
		shot.after.accept(panel);
		return panel;
	}

	private static BufferedImage paint(SidebarPanel panel, int width, int height)
	{
		int h = height == 0 ? 2_000 : height;
		for (int pass = 0; pass < 3; pass++)
		{
			panel.setSize(width, h);
			SidebarV2Preview.layout(panel);
			if (height == 0)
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
