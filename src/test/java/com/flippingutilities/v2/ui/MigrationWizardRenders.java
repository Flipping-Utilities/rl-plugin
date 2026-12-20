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

/**
 * The upgrade window's preview step with the old-stock answer (W4: answers at upgrade time), on a synthetic large
 * history: {@code ./gradlew renderMigration}.
 */
public final class MigrationWizardRenders
{
	static final int WIDTH = 420;

	static MigrationStatus status()
	{
		return status(false);
	}

	/** @param outOfScale the old stock cost more than the recalculated all time (2.6B): "Used up" isn't offered */
	static MigrationStatus status(boolean outOfScale)
	{
		MigrationPreview p0 = MigrationWizardTest.wizard(1_900_000_000L, 2_600_000_000L).getPreview();
		long[] at = {p0.getComputedAt() - 900 * 86_400_000L, p0.getComputedAt() - 400 * 86_400_000L};
		OldStock.Summary old = outOfScale
			? new OldStock.Summary(1_062, 2_400_000, 9_400_000_000L, at, new long[]{6_100_000_000L, 3_300_000_000L}, 14, 3_900,
				310_000_000L, java.util.Collections.emptyMap())
			: new OldStock.Summary(1_062, 2_400_000, 2_200_000_000L, at, new long[]{1_500_000_000L, 700_000_000L}, 14, 3_900,
				310_000_000L, java.util.Collections.emptyMap());
		MigrationPreview p = new MigrationPreview(p0.getComputedAt(), 179_000, p0.getV1AllTime(), p0.getV2AllTime(),
			java.util.Arrays.asList(new MigrationPreview.Row("All time", 1_900_000_000L, 2_600_000_000L),
				new MigrationPreview.Row("Last 90 days", 210_000_000L, 240_000_000L),
				new MigrationPreview.Row("Last 30 days", 64_000_000L, 71_000_000L), new MigrationPreview.Row("Flips", 88_000, 91_500)),
			p0.getBiggest(), 412, 1_250, 37, p0.getUnsold(), "sha", old);
		return MigrationStatus.queued("987", "Big", MigrationWizardTest.FILE).wizard(p);
	}

	static Map<String, Consumer<MigrationWizard>> states()
	{
		Map<String, Consumer<MigrationWizard>> s = new LinkedHashMap<>();
		s.put("w4-14-upgrade-old-stock-later", w -> w.goTo(MigrationWizard.TEST_STEP_PREVIEW));
		s.put("w4-15-upgrade-old-stock-used-up", w ->
		{
			w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
			w.answerOldStock(OldStock.Answer.USED);
		});
		s.put("w4-16-upgrade-old-stock-keep", w ->
		{
			w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
			w.answerOldStock(OldStock.Answer.KEEP);
		});
		s.put("w4-17-upgrade-keep-past-no-row", w ->
		{
			w.choose(MigrationMode.HYBRID);
			w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
		});
		s.put("w4-18-upgrade-old-stock-sold-elsewhere", w ->
		{
			w.goTo(MigrationWizard.TEST_STEP_PREVIEW);
			w.answerOldStock(OldStock.Answer.CLOSE);
		});
		s.put("w4-19-upgrade-old-stock-out-of-scale", w -> w.goTo(MigrationWizard.TEST_STEP_PREVIEW));
		s.put("w4-20-upgrade-step1-choose", w -> { });
		s.put("w4-21-upgrade-step1-keep-past", w -> w.choose(MigrationMode.HYBRID));
		s.put("w4-22-upgrade-still-own", w ->
		{
			w.choose(MigrationMode.HYBRID);
			w.goTo(MigrationWizard.TEST_STEP_CARRY);
			w.tick(4151, com.flippingutilities.v2.model.Pool.FLIP);
		});
		return s;
	}

	public static void main(String[] args) throws Exception
	{
		System.setProperty("java.awt.headless", "true");
		File out = new File(args.length == 0 ? "docs/v2/renders/w4" : args[0]);
		out.mkdirs();
		SwingUtilities.invokeAndWait(RuneLiteLAF::setup);
		for (Map.Entry<String, Consumer<MigrationWizard>> state : states().entrySet())
		{
			BufferedImage[] img = new BufferedImage[1];
			SwingUtilities.invokeAndWait(() ->
			{
				MigrationWizardTest.Model m = new MigrationWizardTest.Model();
				m.statuses.put(MigrationWizardTest.FILE, status(state.getKey().contains("out-of-scale")));
				// names as ItemManager gives them in the client; an id it doesn't know stays unknown
				MigrationWizard w = new MigrationWizard(m, id -> id == 4151 ? "Abyssal whip" : id == 11802 ? "Armadyl godsword" : null);
				w.open(MigrationWizardTest.FILE);
				state.getValue().accept(w);
				img[0] = render(w);
			});
			ImageIO.write(img[0], "png", new File(out, state.getKey() + ".png"));
		}
		System.out.println("wrote " + out.getAbsolutePath());
		System.exit(0);
	}

	private static BufferedImage render(MigrationWizard w)
	{
		int height = 400;
		for (int pass = 0; pass < 3; pass++)
		{
			JScrollPane scroll = (JScrollPane) w.getComponent(0);
			java.awt.Component bottom = w.getComponentCount() > 1 ? w.getComponent(1) : null;
			int footer = bottom != null && bottom.isVisible() ? bottom.getPreferredSize().height : 0;
			height = Math.max(400, scroll.getViewport().getView().getPreferredSize().height + footer + 4);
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
