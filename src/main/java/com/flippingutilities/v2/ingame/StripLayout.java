package com.flippingutilities.v2.ingame;

import java.awt.FontMetrics;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import lombok.Value;

/**
 * Where the offer screen's chips go (docs/v2/w11-strip-spike.md). Pure geometry, tested with the game's own sizes.
 * <ul>
 *     <li><b>Offer screen</b>: beside the Confirm button, quantities on its left and prices on its right, under the game's own
 *     quantity and price boxes; what the offer makes stands on top of Confirm.</li>
 *     <li><b>Price or quantity box</b> (chatbox): a row of chips above the game's question, and what the offer makes under the
 *     number that is typed.</li>
 * </ul>
 * It is worked out from the widgets on screen: when the game moves them, chips give way instead of covering a button.
 */
final class StripLayout
{
	static final int CHIP_H = 27;
	static final int ROW_H = 14;
	private static final int ROW_GAP = 1;
	/** Under the total comes the edge of its bar and the line across the panel. */
	private static final int UNDER_TOTAL = 4;
	private static final int GAP = 4;
	private static final int MIN_CHIP_W = 64;
	private static final int MIN_ROW_W = 90;

	@Value
	static class Placement
	{
		static final Placement NONE = new Placement(Collections.emptyList(), Collections.emptyList(), null, null);

		/** Room for this many price and quantity chips; in the chatbox all of them are {@code prices}. */
		List<Rectangle> prices;
		List<Rectangle> quantities;
		/** Where the line goes that says what the offer makes, or null when it doesn't fit. */
		Rectangle outcome;
		/** The line with the wiki's prices, or null. */
		Rectangle market;
	}

	private StripLayout()
	{
	}

	/**
	 * @param setup    the "Set up offer" panel
	 * @param confirm  its Confirm button
	 * @param occupied the other things to press on it (the Back arrow)
	 * @param total    the line with the offer's total, or null
	 */
	static Placement panel(Rectangle setup, Rectangle confirm, List<Rectangle> occupied, Rectangle total)
	{
		if (setup.isEmpty() || confirm.isEmpty())
		{
			return Placement.NONE;
		}
		int bottom = setup.y + setup.height - 2;
		int top = Math.max(bottom - (4 * (ROW_H + ROW_GAP) - ROW_GAP), total == null ? 0 : total.y + total.height + UNDER_TOTAL);
		int left = setup.x + 5;
		int right = setup.x + setup.width - 5;
		for (Rectangle r : occupied)
		{
			if (r.y < bottom && r.y + r.height > top)
			{
				if (r.x + r.width <= confirm.x)
				{
					left = Math.max(left, r.x + r.width + GAP);
				}
				else if (r.x >= confirm.x + confirm.width)
				{
					right = Math.min(right, r.x - GAP);
				}
			}
		}
		int outcomeTop = total == null ? top : total.y + total.height + UNDER_TOTAL;
		Rectangle outcome = confirm.y - outcomeTop < 11 ? null : new Rectangle(confirm.x - 2, outcomeTop, confirm.width + 4, confirm.y - outcomeTop);
		int from = confirm.x + confirm.width + 6;
		return new Placement(cells(new Rectangle(from, top, right - from, bottom - top)),
			cells(new Rectangle(left, top, confirm.x - 6 - left, bottom - top)), outcome, null);
	}

	/** As many one-line chips as an area has room for. */
	private static List<Rectangle> cells(Rectangle area)
	{
		int rows = area.width < MIN_ROW_W ? 0 : Math.max(0, (area.height + ROW_GAP) / (ROW_H + ROW_GAP));
		List<Rectangle> out = new ArrayList<>(rows);
		for (int i = 0; i < rows; i++)
		{
			out.add(new Rectangle(area.x, area.y + i * (ROW_H + ROW_GAP), area.width, ROW_H));
		}
		return out;
	}

	/**
	 * @param layer  the chatbox while it asks for a price or quantity
	 * @param widths what each chip needs
	 */
	static Placement chatbox(Rectangle layer, int[] widths)
	{
		int x = layer.x + 6;
		int y = layer.y + 3;
		int end = layer.x + layer.width - 6;
		List<Rectangle> chips = new ArrayList<>();
		for (int w : widths)
		{
			int width = Math.max(MIN_CHIP_W, w);
			if (x + width > end)
			{
				break;
			}
			chips.add(new Rectangle(x, y, width, CHIP_H));
			x += width + GAP;
		}
		return new Placement(chips, Collections.emptyList(), new Rectangle(layer.x + 6, layer.y + layer.height - 17, layer.width - 12, 15),
			new Rectangle(layer.x + 6, y + CHIP_H + 1, layer.width - 12, 12));
	}

	/** The wider of a chip's name (with its age) and its value (with its key), plus room around them. */
	static int chipWidth(FontMetrics fm, Chip chip)
	{
		String age = StripRenderer.age(chip, true);
		int value = fm.stringWidth(StripRenderer.valueText(chip)) + (chip.getHotkey() == null ? 0 : fm.stringWidth(chip.getHotkey().label()) + 9);
		return Math.max(fm.stringWidth(chip.getLabel()) + fm.stringWidth(age), value) + 10;
	}
}
