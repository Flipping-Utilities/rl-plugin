package com.flippingutilities.ui.uiutilities;

import java.awt.Font;
import java.awt.Rectangle;
import java.awt.font.FontRenderContext;
import java.awt.geom.Rectangle2D;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Puts text in the middle of its box by the letters themselves. The RuneScape fonts draw their capitals and digits 2 px
 * above the baseline and leave room over them, so a baseline worked out from the box or from {@code FontMetrics} is
 * always a pixel or two off. Every text the plugin draws in the game gets its baseline here.
 * <p>
 * "Middle" is for capitals and digits: what hangs below ("y", "p") and the shadow don't count. An odd pixel goes below,
 * where the shadow is.
 */
public final class Letters
{
	private static final FontRenderContext PLAIN = new FontRenderContext(null, false, false);
	/** How far above the baseline a capital starts, and how high it is. */
	private static final Map<Font, int[]> SIZES = new ConcurrentHashMap<>();

	private Letters()
	{
	}

	private static int[] size(Font f)
	{
		return SIZES.computeIfAbsent(f, k ->
		{
			Rectangle2D r = k.createGlyphVector(PLAIN, "0").getVisualBounds();
			return new int[]{(int) Math.round(-r.getY()), (int) Math.round(r.getHeight())};
		});
	}

	/** The height of a capital or digit. */
	public static int height(Font f)
	{
		return size(f)[1];
	}

	/** The baseline that puts the top of the capitals at {@code top}. */
	public static int under(Font f, int top)
	{
		return top + size(f)[0];
	}

	/** Where the top of the capitals is with this baseline. */
	public static int top(Font f, int baseline)
	{
		return baseline - size(f)[0];
	}

	/** The baseline of a line in the middle of {@code height} pixels from {@code y}. */
	public static int centred(Font f, int y, int height)
	{
		return under(f, y + Math.floorDiv(height - height(f), 2));
	}

	public static int centred(Font f, Rectangle box)
	{
		return centred(f, box.y, box.height);
	}

	/** Where a shape of this size starts to stand in the middle of the capitals on a baseline. */
	public static int beside(Font f, int baseline, int size)
	{
		return top(f, baseline) + Math.floorDiv(height(f) - size, 2);
	}
}
