package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.migration.MigrationMode;
import com.flippingutilities.v2.migration.MigrationPreview;
import com.flippingutilities.v2.migration.MigrationStatus;
import com.flippingutilities.v2.migration.OldStock;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;
import javax.imageio.ImageIO;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/** The window that shows a past next to 1.x, on a synthetic large history: {@code ./gradlew renderMigration}. */
public final class MigrationWizardRenders
{
	static final int WIDTH = 420;
	static final int HEIGHT = 640;
	static final long V1_ALL_TIME = 20_500_000_000L;
	static final long V2_ALL_TIME = 24_300_000_000L;
	static final java.util.Map<Integer, String> NAMES = new java.util.HashMap<>();

	static
	{
		NAMES.put(4151, "Abyssal whip");
		NAMES.put(11802, "Armadyl godsword");
		NAMES.put(20997, "Twisted bow");
		NAMES.put(22325, "Scythe of vitur");
		NAMES.put(561, "Nature rune");
	}

	static MigrationStatus status()
	{
		return status(false);
	}

	/**
	 * The same account and numbers as the sidebar and Data screen renders: Novitas, all time 20.5B on 1.x and 24.3B
	 * recalculated (the first-start card and the Data screen's Upgrade card say the same).
	 *
	 * @param outOfScale the old stock cost more than the recalculated all time (24.3B): "Used up" isn't offered
	 */
	static MigrationStatus status(boolean outOfScale)
	{
		MigrationPreview p0 = MigrationWizardTest.wizard(V1_ALL_TIME, V2_ALL_TIME).getPreview();
		long[] at = {p0.getComputedAt() - 900 * 86_400_000L, p0.getComputedAt() - 400 * 86_400_000L};
		OldStock.Summary old = outOfScale
			? new OldStock.Summary(1_062, 2_400_000, 26_100_000_000L, at, new long[]{17_000_000_000L, 9_100_000_000L}, 14, 3_900,
				310_000_000L, java.util.Collections.emptyMap())
			: new OldStock.Summary(1_062, 2_400_000, 2_200_000_000L, at, new long[]{1_500_000_000L, 700_000_000L}, 14, 3_900,
				310_000_000L, java.util.Collections.emptyMap());
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), 179_000, p0.getV1AllTime(), p0.getV2AllTime(),
			java.util.Arrays.asList(new MigrationPreview.Row("All time", V1_ALL_TIME, V2_ALL_TIME),
				new MigrationPreview.Row("Last 90 days", 2_100_000_000L, 2_360_000_000L),
				new MigrationPreview.Row("Last 30 days", 640_000_000L, 712_000_000L), new MigrationPreview.Row("Flips", 88_000, 91_500)),
			// the engine's top 5 by size of change (gains and a loss), then "412 more items"
			java.util.Arrays.asList(new MigrationPreview.ItemChange(20997, 4_100_000_000L, 5_200_000_000L),
				new MigrationPreview.ItemChange(22325, 2_400_000_000L, 3_100_000_000L),
				new MigrationPreview.ItemChange(11802, 1_320_000_000L, 1_710_000_000L),
				new MigrationPreview.ItemChange(561, 610_000_000L, 420_000_000L),
				new MigrationPreview.ItemChange(4151, 880_000_000L, 1_040_000_000L)),
			412, 1_250, 37, p0.getUnsold(), "sha", old);
		return MigrationStatus.migrated("987", "Novitas", MigrationWizardTest.FILE, false, MigrationMode.HYBRID, V1_ALL_TIME, V2_ALL_TIME, true, true, 0)
			.review(p);
	}

	/** With 75 items never sold, two of them ticked before. */
	private static MigrationStatus many(MigrationStatus s)
	{
		java.util.List<MigrationPreview.Unsold> unsold = new java.util.ArrayList<>();
		Map<Integer, com.flippingutilities.v2.model.Pool> held = new LinkedHashMap<>();
		for (int i = 0; i < 75; i++)
		{
			NAMES.put(1_000 + i, i % 7 == 3 ? "Ancestral robe bottom (ornament kit) " + i : "Rune item " + i);
			unsold.add(new MigrationPreview.Unsold(1_000 + i, 1 + i * 37L, 4_000_000L * (75 - i), System.currentTimeMillis() - (30L + 11 * i) * 86_400_000L));
		}
		held.put(1_001, com.flippingutilities.v2.model.Pool.FLIP);
		held.put(1_004, com.flippingutilities.v2.model.Pool.PERSONAL);
		MigrationPreview p = s.getPreview();
		return s.review(new MigrationPreview(p.getComputedAt(), p.getOrders(), p.getV1AllTime(), p.getV2AllTime(), p.getPeriods(), p.getBiggest(), p.getMoreItems(),
			p.getMissingBuyQty(), p.getMissingBuyItems(), unsold, "sha", null).withHeld(held)).withOnSite(s.isOnSite());
	}

	static Map<String, Consumer<MigrationWizard>> states()
	{
		Map<String, Consumer<MigrationWizard>> s = new LinkedHashMap<>();
		s.put("1-as-it-counts-now", w -> { });
		s.put("2-counted-again", w -> w.choose(MigrationMode.RECALC));
		s.put("3-old-stock-used-up", w ->
		{
			w.choose(MigrationMode.RECALC);
			w.answerOldStock(OldStock.Answer.USED);
		});
		s.put("4-old-stock-out-of-scale", w -> w.choose(MigrationMode.RECALC));
		s.put("5-still-have", w -> w.tick(4151, com.flippingutilities.v2.model.Pool.FLIP));
		s.put("6-not-at-all", w -> w.choose(MigrationMode.FRESH));
		s.put("7-synced", w -> { });
		s.put("8-synced-many", w ->
		{
			w.tick(1_002, com.flippingutilities.v2.model.Pool.MERCH);
			w.tick(1_004, null);
		});
		return s;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 ? "build/renders/migration" : args[0]);
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (Map.Entry<String, Consumer<MigrationWizard>> state : states().entrySet())
		{
			MigrationWizard[] shown = new MigrationWizard[1];
			SwingUtilities.invokeAndWait(() ->
			{
				MigrationWizardTest.Model m = new MigrationWizardTest.Model();
				MigrationStatus s = status(state.getKey().contains("out-of-scale")).withOnSite(state.getKey().contains("synced"));
				m.statuses.put(MigrationWizardTest.FILE, state.getKey().contains("many") ? many(s) : s);
				// names as ItemManager gives them in the client; an id it doesn't know stays unknown
				MigrationWizard w = new MigrationWizard(m, NAMES::get);
				w.open(MigrationWizardTest.FILE);
				state.getValue().accept(w);
				shown[0] = w;
			});
			write(shown[0], new File(out, state.getKey()));
		}
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	/** As tall as its content, and at the height it opens with (-fold), at 2x. */
	static void write(MigrationWizard w, File name) throws Exception
	{
		BufferedImage[] img = new BufferedImage[2];
		SwingUtilities.invokeAndWait(() ->
		{
			img[0] = render(w, 0);
			img[1] = render(w, HEIGHT);
		});
		ImageIO.write(TradeTabRenders.scaled(img[0]), "png", new File(name + ".png"));
		ImageIO.write(TradeTabRenders.scaled(img[1]), "png", new File(name + "-fold.png"));
	}

	/** At {@code fixed} pixels high, or as tall as the content when 0. */
	private static BufferedImage render(MigrationWizard w, int fixed)
	{
		int height = 400;
		for (int pass = 0; pass < 3; pass++)
		{
			JScrollPane scroll = (JScrollPane) w.getComponent(0);
			java.awt.Component bottom = w.getComponentCount() > 1 ? w.getComponent(1) : null;
			int footer = bottom != null && bottom.isVisible() ? bottom.getPreferredSize().height : 0;
			height = fixed > 0 ? fixed : Math.max(400, scroll.getViewport().getView().getPreferredSize().height + footer + 4);
			w.setSize(WIDTH, height);
			layout(w);
		}
		BufferedImage img = new BufferedImage(WIDTH, height, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = img.createGraphics();
		w.printAll(g);
		g.dispose();
		return img;
	}

	private static void layout(Component c)
	{
		c.doLayout();
		if (c instanceof Container)
		{
			for (Component k : ((Container) c).getComponents())
			{
				layout(k);
			}
		}
	}
}
