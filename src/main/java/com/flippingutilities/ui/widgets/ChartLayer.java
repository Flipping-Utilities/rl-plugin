package com.flippingutilities.ui.widgets;

import java.awt.AlphaComposite;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.util.function.Consumer;
import lombok.Value;

/**
 * Keeps a drawing (a {@link TimeSeriesChart} and its panel, what the plugin adds to a GE slot) as a see-through image, so
 * a frame costs one image copy. The image has the
 * target's own pixels (its scale, and where the box starts within a pixel), so lines and text come out as if they
 * were drawn straight on the target; only the rounding of half-transparent pixels can differ by a shade or two.
 */
public final class ChartLayer
{
	private static final AffineTransform NO_TRANSFORM = new AffineTransform();
	/** The hints RuneLite or the user's system may set that change how lines and text are drawn. */
	private static final RenderingHints.Key[] HINTS = {RenderingHints.KEY_ANTIALIASING, RenderingHints.KEY_TEXT_ANTIALIASING,
		RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.KEY_STROKE_CONTROL, RenderingHints.KEY_RENDERING};

	/** The target's pixels under the box. */
	@Value
	private static class Target
	{
		int width;
		int height;
		double scaleX;
		double scaleY;
		double offsetX;
		double offsetY;
	}

	private BufferedImage image;
	private Object content;
	private Target target;
	private final Object[] hints = new Object[HINTS.length];
	private long drawnAt;

	/**
	 * Draws {@code box} on {@code g}, calling {@code painter} only when the picture is out of date.
	 *
	 * @param content what the picture shows, compared by value
	 * @param now     seconds; a picture is drawn again after {@code maxAge} seconds, or when the clock went back
	 * @return the time of the picture shown
	 */
	public long draw(Graphics2D g, Rectangle box, Object content, long now, long maxAge, Consumer<Graphics2D> painter)
	{
		AffineTransform t = g.getTransform();
		if (t.getShearX() != 0 || t.getShearY() != 0 || t.getScaleX() <= 0 || t.getScaleY() <= 0
			|| !AlphaComposite.SrcOver.equals(g.getComposite()))
		{
			// a rotated or faded target: an image would not look the same
			clear();
			Shape clip = g.getClip();
			g.clip(box);
			painter.accept(g);
			g.setClip(clip);
			return now;
		}
		double left = box.x * t.getScaleX() + t.getTranslateX();
		double top = box.y * t.getScaleY() + t.getTranslateY();
		int x = (int) Math.floor(left);
		int y = (int) Math.floor(top);
		Target target = new Target((int) Math.ceil(left + box.width * t.getScaleX()) - x,
			(int) Math.ceil(top + box.height * t.getScaleY()) - y, t.getScaleX(), t.getScaleY(), left - x, top - y);
		if (target.width <= 0 || target.height <= 0)
		{
			return now;
		}
		boolean sameHints = readHints(g);
		if (image == null || !sameHints || now < drawnAt || now - drawnAt >= maxAge || !target.equals(this.target)
			|| !content.equals(this.content))
		{
			this.content = null; // a failed drawing must not pass for a finished one
			paint(g, box, target, new AffineTransform(t.getScaleX(), 0, 0, t.getScaleY(), t.getTranslateX() - x, t.getTranslateY() - y),
				painter);
			this.target = target;
			this.content = content;
			drawnAt = now;
		}
		g.setTransform(NO_TRANSFORM);
		g.drawImage(image, x, y, null);
		g.setTransform(t);
		return drawnAt;
	}

	/** Forgets the picture and its memory. */
	public void clear()
	{
		image = null;
		content = null;
		target = null;
	}

	private void paint(Graphics2D g, Rectangle box, Target target, AffineTransform transform, Consumer<Graphics2D> painter)
	{
		boolean reuse = image != null && image.getWidth() == target.width && image.getHeight() == target.height;
		if (!reuse)
		{
			image = new BufferedImage(target.width, target.height, BufferedImage.TYPE_INT_ARGB_PRE);
		}
		Graphics2D ig = image.createGraphics();
		try
		{
			if (reuse)
			{
				ig.setComposite(AlphaComposite.Clear);
				ig.fillRect(0, 0, target.width, target.height);
				ig.setComposite(AlphaComposite.SrcOver);
			}
			ig.setRenderingHints(g.getRenderingHints());
			ig.setTransform(transform);
			ig.clip(box);
			painter.accept(ig);
		}
		finally
		{
			ig.dispose();
		}
	}

	/** Remembers the target's hints; false when one changed. */
	private boolean readHints(Graphics2D g)
	{
		boolean same = true;
		for (int i = 0; i < HINTS.length; i++)
		{
			Object value = g.getRenderingHint(HINTS[i]);
			same &= value == hints[i];
			hints[i] = value;
		}
		return same;
	}
}
