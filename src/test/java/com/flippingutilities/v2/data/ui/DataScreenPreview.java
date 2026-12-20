package com.flippingutilities.v2.data.ui;

import com.flippingutilities.v2.data.DataModel;
import java.awt.Color;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import net.runelite.client.ui.laf.RuneLiteLAF;

/**
 * Offscreen renders of the Data screen at the sidebar's width, for review without logging in. Run {@link #main} or
 * {@code DataScreenRenderTest} to regenerate docs/v2/renders/w9/.
 */
public class DataScreenPreview
{
	static final int PANEL_W = 242;

	public static void main(String[] args) throws Exception
	{
		renderAll(new File(args.length > 0 ? args[0] : "docs/v2/renders/w9"));
	}

	public static List<File> renderAll(File dir) throws Exception
	{
		dir.mkdirs();
		List<File> out = new ArrayList<>();
		Exception[] failure = new Exception[1];
		SwingUtilities.invokeAndWait(() -> {
			try
			{
				RuneLiteLAF.setup();
				out.add(write(screen(new SampleDataModel(false), null), dir, "01-data-today.png",
					"Data screen in this build (1.x file only)"));
				out.add(write(screen(new SampleDataModel(true), null), dir, "02-data-v2.png",
					"Data screen once W1-W3 are in"));
				DataScreen preview = screen(new SampleDataModel(true), null);
				preview.showGroupPreviewForPreview("g2", new DataModel.GroupPreview(true,
					"Moving Novitas into Ironmen-free alts recalculates 41 sales: all time 20.5B → 20.4B (−112M)."));
				preview.showToastForPreview("Saved 1,204 trades to Novitas-trades-this-month.csv.", false);
				out.add(write(preview, dir, "03-data-group-preview-and-toast.png",
					"Group change previewed before it applies; results as a toast"));
				DataScreen all = screen(new SampleDataModel(true), null);
				all.openAllForPreview();
				out.add(write(all, dir, "04-data-all-sections-open.png", "Every section opened"));
			}
			catch (IOException e)
			{
				failure[0] = e;
			}
		});
		if (failure[0] != null)
		{
			throw failure[0];
		}
		return out;
	}

	static DataScreen screen(DataModel model, Runnable back)
	{
		return new DataScreen(model, Runnable::run, back);
	}

	/** Lays the screen out unscrolled (its whole height) at the sidebar width and paints it with a caption. */
	static File write(DataScreen screen, File dir, String name, String caption) throws IOException
	{
		JScrollPane scroll = (JScrollPane) screen.getComponent(0);
		Component view = scroll.getViewport().getView();
		view.setSize(PANEL_W - 17, 10);
		int h = view.getPreferredSize().height;
		view.setSize(PANEL_W - 17, h);
		layout(view);

		int captionH = 22;
		BufferedImage img = new BufferedImage(PANEL_W, h + captionH, BufferedImage.TYPE_INT_RGB);
		Graphics2D g = img.createGraphics();
		g.setColor(new Color(0x11, 0x11, 0x11));
		g.fillRect(0, 0, img.getWidth(), img.getHeight());
		g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
		g.setColor(new Color(0x88, 0x88, 0x88));
		g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 10));
		g.drawString(caption, 4, 14);
		g.translate(0, captionH);
		JPanel bg = new JPanel();
		g.setColor(new Color(0x28, 0x28, 0x28));
		g.fillRect(0, 0, PANEL_W, h);
		view.printAll(g);
		g.setColor(new Color(0x19, 0x19, 0x19));
		g.fillRect(PANEL_W - 17, 0, 17, h);
		// the toast is pinned under the scroll pane: paint it at the bottom, as it shows in the sidebar
		Component toast = screen.getComponent(1);
		if (toast instanceof java.awt.Container && ((java.awt.Container) toast).getComponent(0).isVisible())
		{
			toast.setSize(PANEL_W - 17, 10);
			toast.setSize(PANEL_W - 17, toast.getPreferredSize().height);
			layout(toast);
			int th = toast.getHeight();
			java.awt.image.BufferedImage tall = new java.awt.image.BufferedImage(PANEL_W, h + captionH + th, BufferedImage.TYPE_INT_RGB);
			Graphics2D tg = tall.createGraphics();
			tg.drawImage(img, 0, 0, null);
			tg.setColor(new Color(0x28, 0x28, 0x28));
			tg.fillRect(0, h + captionH, PANEL_W, th);
			tg.translate(0, h + captionH);
			toast.printAll(tg);
			tg.dispose();
			img = tall;
		}
		g.dispose();
		File f = new File(dir, name);
		ImageIO.write(img, "png", f);
		return f;
	}

	private static void layout(Component c)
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
}
