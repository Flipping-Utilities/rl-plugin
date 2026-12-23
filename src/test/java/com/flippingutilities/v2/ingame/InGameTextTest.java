package com.flippingutilities.v2.ingame;

import com.flippingutilities.FlippingConfig;
import com.flippingutilities.model.Option;
import com.flippingutilities.ui.uiutilities.GeSpriteLoader;
import com.flippingutilities.ui.uiutilities.Letters;
import com.flippingutilities.v2.live.SlotView;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.SlotLook;
import com.flippingutilities.v2.ui.components.Theme;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.IntPredicate;
import net.runelite.client.ui.FontManager;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Every text the plugin draws in the game stands in the middle of its box, counted in the pixels that were drawn. */
public class InGameTextTest
{
	private static final Font SMALL = FontManager.getRunescapeSmallFont();
	private static final Font REGULAR = FontManager.getRunescapeFont();

	private final BufferedImage image = new BufferedImage(420, 200, BufferedImage.TYPE_INT_ARGB);
	private final Graphics2D g = image.createGraphics();

	/** The rows something was drawn in, as {first, last}. */
	private static int[] rows(BufferedImage im, Rectangle in, IntPredicate drawn)
	{
		int first = Integer.MAX_VALUE;
		int last = -1;
		for (int y = in.y; y < in.y + in.height; y++)
		{
			for (int x = in.x; x < in.x + in.width; x++)
			{
				if (drawn.test(im.getRGB(x, y)))
				{
					first = Math.min(first, y);
					last = y;
				}
			}
		}
		assertTrue("nothing drawn in " + in, last >= 0);
		return new int[]{first, last};
	}

	private int[] rows(Rectangle in, Color c)
	{
		return rows(image, in, p -> p == c.getRGB());
	}

	/** The same room above and below; an odd pixel goes below, to the shadow. */
	private static void centred(String what, Rectangle box, int[] rows)
	{
		int above = rows[0] - box.y;
		int below = box.y + box.height - 1 - rows[1];
		assertTrue(what + ": " + above + " px above, " + below + " below", below - above == 0 || below - above == 1);
	}

	@Test
	public void theHelperCentresWhatIsDrawn()
	{
		for (Font f : Arrays.asList(SMALL, REGULAR, FontManager.getRunescapeBoldFont()))
		{
			for (String s : new String[]{"0", "5", "H", "B"})
			{
				for (int h = 10; h < 30; h++)
				{
					BufferedImage im = new BufferedImage(20, 40, BufferedImage.TYPE_INT_ARGB);
					Graphics2D g = im.createGraphics();
					Rectangle box = new Rectangle(0, 5, 20, h);
					g.setFont(f);
					g.drawString(s, 2, Letters.centred(f, box));
					int[] rows = rows(im, new Rectangle(20, 40), p -> p != 0);
					centred(f.getSize() + " " + s + " in " + h, box, rows);
					assertEquals(Letters.height(f), rows[1] - rows[0] + 1);
				}
			}
		}
	}

	private static Chip chip(long value)
	{
		return Chip.builder().label("H").property(Option.WIKI_BUY).modifier("+0").value(value).build();
	}

	@Test
	public void rowsAndPriceBoxes()
	{
		Rectangle row = new Rectangle(10, 10, 150, StripLayout.ROW_H);
		StripRenderer.chip(g, row, chip(1100), false, false);
		int[] value = rows(row, Color.WHITE);
		centred("a row's value", row, value);

		Rectangle box = new Rectangle(10, 50, 100, StripLayout.CHIP_H);
		StripRenderer.chip(g, box, chip(1100), false, false);
		int[] below = rows(box, Color.WHITE);
		// the name is orange
		int[] label = rows(box, new Color(0xFF, 0x98, 0x1F));
		int between = below[0] - label[1] - 1;
		assertEquals("above the name as between the two", between, label[0] - box.y - 1);
		assertEquals("and below the value", between, box.y + box.height - 2 - below[1], 1);
	}

	@Test
	public void linesOverTheirPlates()
	{
		List<Seg> text = Collections.singletonList(Seg.of("+511,600", Color.WHITE));
		StripLayout.Placement panel = StripLayout.panel(InGameTest.SETUP, InGameTest.CONFIRM, Collections.singletonList(InGameTest.BACK), InGameTest.TOTAL);
		StripLayout.Placement chat = StripLayout.chatbox(new Rectangle(0, 60, 400, 128), new int[]{80});
		BufferedImage im = new BufferedImage(500, 320, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = im.createGraphics();
		for (Rectangle r : Arrays.asList(panel.getOutcome(), chat.getOutcome()))
		{
			StripRenderer.centred(g, Collections.singletonList(Collections.singletonList(Seg.of("511", Color.WHITE))), r);
			centred("what the offer makes in " + r, r, rows(im, r, p -> p == Color.WHITE.getRGB()));
		}
		assertTrue("clear of the line under the total", panel.getOutcome().y >= InGameTest.TOTAL.y + InGameTest.TOTAL.height + 4);
		StripRenderer.line(g, Collections.singletonList(Seg.of("511", Color.WHITE)), chat.getMarket());
		centred("the wiki's prices", chat.getMarket(), rows(im, chat.getMarket(), p -> p == Color.WHITE.getRGB()));
	}

	@Test
	public void slots()
	{
		Rectangle slot = new Rectangle(20, 20, 115, 110);
		for (boolean reprice : new boolean[]{false, true})
		{
			SlotFace f = new SlotFace(SlotLook.OVERCUT, Seg.of("47", Color.WHITE), Collections.singletonList(Seg.of("525", Color.WHITE)), reprice);
			SlotRenderer.head(g, slot, f, false, false);
			SlotRenderer.bar(g, slot, f, false, false);
			Rectangle bar = SlotRenderer.bar(slot);
			int[] figure = rows(bar, Color.WHITE);
			centred("the figure", bar, figure);
			if (reprice)
			{
				Rectangle b = SlotRenderer.reprice(slot);
				b.grow(-2, -1);
				int[] label = rows(new Rectangle(b.x, b.y, 8, b.height), Stone.LABEL);
				assertEquals("Re-price is level with the figure", figure[0], label[0]);
				assertEquals(figure[1], label[1]);
				centred("Re-price", b, label);
			}
			// the game's "Buy" and "Sell" stand 6 to 15 px below the slot's top
			Rectangle title = new Rectangle(slot.x, slot.y + 6, slot.width, 10);
			centred("the time", title, rows(new Rectangle(slot.x + 60, slot.y, 55, 25), Color.WHITE));
			int[] glyph = rows(image, new Rectangle(slot.x, slot.y, 30, 25), p -> p != 0);
			assertEquals("the shape", title.y + title.y + 9, glyph[0] + glyph[1], 2);
		}
	}

	@Test
	public void sessionBox()
	{
		HudRenderer.Model m = HudRenderer.model(InGameScenes.working(System.currentTimeMillis()), System.currentTimeMillis(), InGameScenes.IDLE);
		int h = HudRenderer.size(m).height;
		HudRenderer.paint(g, m);
		// "Offers" and "Session" are white and nothing of them hangs lower than an f
		int[] left = rows(new Rectangle(0, 0, 14, h), Color.WHITE);
		assertEquals("as much room above Session as below Offers", left[0], h - 1 - left[1]);
		int[] digit = rows(new Rectangle(167, h / 2 + 5, 9, h / 2 - 6), SlotLook.COMPETITIVE.getText());
		int[] shape = rows(image, new Rectangle(153, h / 2 + 5, 13, h / 2 - 6), p -> (p & 0xFF) > (p >> 16 & 0xFF) + 20);
		assertEquals("a shape is level with its number", digit[0] + digit[1], shape[0] + shape[1], 1);
	}

	@Test
	public void tooltip()
	{
		SlotTooltip.Layout l = SlotTooltip.layout(g, Arrays.asList(Seg.of("0", Color.WHITE), Seg.of("0", Color.WHITE), Seg.of("0", Color.WHITE)),
			new Rectangle(20, 20, 100, 60), new Rectangle(0, 0, 420, 200));
		SlotTooltip.paint(g, l);
		centred("three lines", l.getBox(), rows(l.getBox(), Color.WHITE));
	}

	@Test
	public void searchLines()
	{
		GameArt art = new GameArt(null);
		GameScreen s = new GameScreen(art, null, false, InGameScenes.working(System.currentTimeMillis()), new FlippingConfig()
		{
		});
		s.search("a", InGameScenes.results());
		BufferedImage before = new BufferedImage(s.image.getWidth(), s.image.getHeight(), BufferedImage.TYPE_INT_ARGB);
		before.createGraphics().drawImage(s.image, 0, 0, null);
		s.draw(new GeSearchOverlay(s.loop, s.client, id -> 8));
		Rectangle cell = new Rectangle(s.chatbox.x + 7, s.chatbox.y + 31, 160, 32);
		int first = -1;
		for (int y = cell.y; y < cell.y + cell.height && first < 0; y++)
		{
			for (int x = cell.x; x < cell.x + cell.width; x++)
			{
				if (before.getRGB(x, y) != s.image.getRGB(x, y))
				{
					first = y;
				}
			}
		}
		Rectangle line = new Rectangle(cell.x, cell.y + cell.height - 13, cell.width, 13);
		centred("under a result's name", line, new int[]{first, first + Letters.height(SMALL) - 1});
	}

	/** The game puts the left border's image 1 px further left than its corners: that pixel is made up for in the image. */
	@Test
	public void theBordersAreEven()
	{
		Rectangle slot = new Rectangle(0, 0, 115, 110);
		for (SlotView.State state : SlotView.State.values())
		{
			String border = InGameRenders.border(state);
			if (border == null)
			{
				continue;
			}
			BufferedImage im = new BufferedImage(slot.width, slot.height, BufferedImage.TYPE_INT_ARGB);
			new GameArt(null).panel(im.createGraphics(), slot, 25, border);
			for (int y = 3; y < slot.height - 3; y++)
			{
				// the line under the title
				if (y < 22 || y > 24)
				{
					assertEquals(border + " left, row " + y, 3, run(im, 0, y, 1, 0));
					assertEquals(border + " right, row " + y, 3, run(im, slot.width - 1, y, -1, 0));
				}
			}
			for (int x = 3; x < slot.width - 3; x++)
			{
				assertEquals(border + " top, column " + x, 3, run(im, x, 0, 0, 1));
				assertEquals(border + " bottom, column " + x, 3, run(im, x, slot.height - 1, 0, -1));
			}
		}
		assertEquals(5, GeSpriteLoader.Border.values().length);
	}

	private static int run(BufferedImage im, int x, int y, int dx, int dy)
	{
		int n = 0;
		while (im.getRGB(x + n * dx, y + n * dy) >>> 24 != 0)
		{
			n++;
		}
		return n;
	}
}
