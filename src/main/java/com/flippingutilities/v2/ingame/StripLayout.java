package com.flippingutilities.v2.ingame;

import lombok.Value;

import java.awt.FontMetrics;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Where the offer setup strip goes (result of the W11 placement spike, see docs/v2/w11-strip-spike.md). Pure
 * geometry, so it is unit tested with the real widget sizes from the game cache.
 * <ul>
 *     <li><b>Panel</b> (offer setup open, no prompt): the GE "Set up offer" panel has free space only in the bottom
 *     band beside the Confirm button (left of it after the Back arrow, and right of it). Chips go there, one column
 *     on the left and two on the right; the outcome line goes in the free right part of the total-price bar.</li>
 *     <li><b>Chatbox</b> (price/quantity prompt open): a full row of chips above the prompt, where 1.x drew its red
 *     "set to..." lines, and the outcome line plus key hints below it.</li>
 * </ul>
 * Every rectangle is checked against the widgets actually on screen, so if Jagex moves things the strip shrinks or
 * falls back to the chatbox instead of covering game buttons.
 */
public final class StripLayout
{
	public static final int CHIP_HEIGHT = 27;
	public static final int CHIP_GAP = 4;
	static final int MIN_CHIP_WIDTH = 64;

	@Value
	public static class Placement
	{
		/** The chip rectangles, in the order of the chips they show (may be fewer than the chips). */
		List<Rectangle> chips;
		/** Where the outcome line goes (baseline area), or null when it doesn't fit. */
		Rectangle outcome;
		/** Where the market line / hints go, or null. */
		Rectangle market;
		/** Background panels to fill behind chips (one per region). */
		List<Rectangle> backgrounds;

		public static Placement none()
		{
			return new Placement(Collections.emptyList(), null, null, Collections.emptyList());
		}

		public boolean isEmpty()
		{
			return chips.isEmpty();
		}
	}

	private StripLayout()
	{
	}

	/**
	 * Panel placement.
	 *
	 * @param setup    bounds of the setup panel (GeOffers.SETUP)
	 * @param confirm  bounds of the Confirm button (GeOffers.SETUP_CONFIRM)
	 * @param occupied bounds of every other visible widget in the setup panel's bottom band (Back arrow, etc.)
	 * @param totalBar bounds of the total-price text bar, or null
	 * @param totalTextWidth width of the game's centred total text ("673 coins"), 0 if unknown
	 * @param chipWidths preferred width of each chip
	 */
	public static Placement panel(Rectangle setup, Rectangle confirm, List<Rectangle> occupied, Rectangle totalBar,
								  int totalTextWidth, int[] chipWidths)
	{
		if (setup == null || confirm == null || setup.isEmpty() || confirm.isEmpty())
		{
			return Placement.none();
		}
		int bandTop = Math.max(setup.y + setup.height - 72, totalBar == null ? 0 : totalBar.y + totalBar.height + 4);
		int bandBottom = setup.y + setup.height - 3;
		int leftEdge = setup.x + 4;
		for (Rectangle r : occupied)
		{
			if (r.y < bandBottom && r.y + r.height > bandTop && r.x + r.width < confirm.x)
			{
				leftEdge = Math.max(leftEdge, r.x + r.width + 4);
			}
		}
		Rectangle left = new Rectangle(leftEdge, bandTop, confirm.x - 6 - leftEdge, bandBottom - bandTop);
		int rightStart = confirm.x + confirm.width + 6;
		int rightEdge = setup.x + setup.width - 4;
		for (Rectangle r : occupied)
		{
			if (r.y < bandBottom && r.y + r.height > bandTop && r.x > confirm.x + confirm.width)
			{
				rightEdge = Math.min(rightEdge, r.x - 4);
			}
		}
		Rectangle right = new Rectangle(rightStart, bandTop, rightEdge - rightStart, bandBottom - bandTop);

		List<Rectangle> chips = new ArrayList<>();
		List<Rectangle> backgrounds = new ArrayList<>();
		int rows = Math.max(0, (bandBottom - bandTop + CHIP_GAP) / (CHIP_HEIGHT + CHIP_GAP));
		int next = 0;
		// the right region first: it is wider and closer to the price buttons
		for (Rectangle region : new Rectangle[]{right, left})
		{
			int cols = Math.max(0, (region.width + CHIP_GAP) / (MIN_CHIP_WIDTH + CHIP_GAP));
			cols = Math.min(cols, 2);
			if (cols == 0 || rows == 0)
			{
				continue;
			}
			int w = (region.width - (cols - 1) * CHIP_GAP) / cols;
			int used = 0;
			for (int row = 0; row < rows && next < chipWidths.length; row++)
			{
				for (int col = 0; col < cols && next < chipWidths.length; col++)
				{
					chips.add(new Rectangle(region.x + col * (w + CHIP_GAP), region.y + row * (CHIP_HEIGHT + CHIP_GAP), w, CHIP_HEIGHT));
					next++;
					used++;
				}
			}
			if (used > 0)
			{
				backgrounds.add(region);
			}
		}

		Rectangle outcome = null;
		if (totalBar != null && !totalBar.isEmpty())
		{
			int textRight = totalBar.x + (totalBar.width + totalTextWidth) / 2 + 14;
			int w = totalBar.x + totalBar.width - 6 - textRight;
			if (w >= 120)
			{
				outcome = new Rectangle(textRight, totalBar.y, w, totalBar.height);
			}
		}
		return new Placement(chips, outcome, null, backgrounds);
	}

	/**
	 * Chatbox placement while the price/quantity prompt is open: chips in one row along the top, outcome and hints
	 * on the bottom line.
	 *
	 * @param messageLayer bounds of the chatbox message layer (Chatbox.MES_LAYER)
	 */
	public static Placement chatbox(Rectangle messageLayer, int[] chipWidths)
	{
		if (messageLayer == null || messageLayer.isEmpty())
		{
			return Placement.none();
		}
		int x = messageLayer.x + 6;
		int y = messageLayer.y + 4;
		int maxX = messageLayer.x + messageLayer.width - 6;
		List<Rectangle> chips = new ArrayList<>();
		for (int w : chipWidths)
		{
			int width = Math.max(MIN_CHIP_WIDTH, w);
			if (x + width > maxX)
			{
				break;
			}
			chips.add(new Rectangle(x, y, width, CHIP_HEIGHT));
			x += width + CHIP_GAP;
		}
		Rectangle market = new Rectangle(messageLayer.x + 6, y + CHIP_HEIGHT + 2, messageLayer.width - 12, 14);
		Rectangle outcome = new Rectangle(messageLayer.x + 6, messageLayer.y + messageLayer.height - 17,
			messageLayer.width - 12, 15);
		// dark plates behind the chip row and the outcome line, so the white text reads on the opaque (beige)
		// chatbox as well as on the transparent one
		List<Rectangle> bg = new ArrayList<>(2);
		if (!chips.isEmpty())
		{
			bg.add(new Rectangle(messageLayer.x + 3, y - 2, messageLayer.width - 6, CHIP_HEIGHT + 18));
		}
		bg.add(new Rectangle(messageLayer.x + 3, outcome.y - 1, messageLayer.width - 6, outcome.height + 2));
		return new Placement(chips, outcome, market, bg);
	}

	/** Preferred chip width: the wider of label and "value + key badge", plus padding. */
	public static int chipWidth(FontMetrics fm, Chip chip, String valueText)
	{
		int label = fm.stringWidth(chip.getLabel());
		int value = fm.stringWidth(valueText) + (chip.getHotkey() == null ? 0 : fm.stringWidth(chip.getHotkey().label()) + 8);
		return Math.max(label, value) + 10;
	}
}
