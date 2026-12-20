package com.flippingutilities.v2.ui.components;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Component;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.geom.Ellipse2D;
import java.awt.geom.GeneralPath;
import java.awt.geom.Path2D;
import javax.swing.Icon;

/**
 * Small vector shapes drawn in code: the RuneScape fonts have no check mark, triangle, dot, star or arrow glyphs.
 * Slot states use distinct shapes (check, down triangle, pause bars, filled dot, hollow dot) so colour is never the
 * only cue.
 */
public enum Glyph
{
	CHECK,
	/** Best price (at or better than the wiki price): a diamond, so it never reads as the done check. */
	BEST,
	OUTBID,
	PAUSE,
	DONE,
	UNKNOWN,
	STAR,
	STAR_OUTLINE,
	CHEVRON_RIGHT,
	CHEVRON_DOWN,
	CHEVRON_UP,
	BACK,
	MORE,
	CROSS,
	ARROW,
	SEARCH,
	ALERT;

	/** Paint the glyph centred in a size x size box at (x, y). */
	public void paint(Graphics2D g0, int x, int y, int size, Color color)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			g.translate(x, y);
			double s = size / 16.0;
			g.scale(s, s);
			g.setColor(color);
			g.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
			switch (this)
			{
				case CHECK:
					g.setStroke(new BasicStroke(2.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					g.draw(path(2.5, 8.5, 6, 12, 13.5, 4));
					break;
				case BEST:
				{
					Path2D p = path(8, 2.5, 13.5, 8, 8, 13.5, 2.5, 8);
					p.closePath();
					g.fill(p);
					break;
				}
				case OUTBID:
				{
					Path2D p = path(2, 4, 14, 4, 8, 13);
					p.closePath();
					g.fill(p);
					break;
				}
				case PAUSE:
					g.fillRect(3, 3, 4, 10);
					g.fillRect(9, 3, 4, 10);
					break;
				case DONE:
					g.fill(new Ellipse2D.Double(2, 2, 12, 12));
					g.setColor(new Color(0x11, 0x11, 0x11));
					g.draw(path(5, 8.2, 7, 10.2, 11, 5.8));
					break;
				case UNKNOWN:
					g.setStroke(new BasicStroke(1.6f));
					g.draw(new Ellipse2D.Double(3, 3, 10, 10));
					break;
				case STAR:
				case STAR_OUTLINE:
				{
					Path2D p = star();
					if (this == STAR)
					{
						g.fill(p);
					}
					else
					{
						g.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
						g.draw(p);
					}
					break;
				}
				case CHEVRON_RIGHT:
					g.draw(path(6, 3, 11, 8, 6, 13));
					break;
				case CHEVRON_DOWN:
					g.draw(path(3, 6, 8, 11, 13, 6));
					break;
				case CHEVRON_UP:
					g.draw(path(3, 10, 8, 5, 13, 10));
					break;
				case BACK:
					g.draw(path(10, 3, 5, 8, 10, 13));
					break;
				case MORE:
					g.fill(new Ellipse2D.Double(1.4, 6.4, 3.2, 3.2));
					g.fill(new Ellipse2D.Double(6.4, 6.4, 3.2, 3.2));
					g.fill(new Ellipse2D.Double(11.4, 6.4, 3.2, 3.2));
					break;
				case CROSS:
					g.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					g.draw(path(4, 4, 12, 12));
					g.draw(path(12, 4, 4, 12));
					break;
				case ARROW:
					g.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
					g.draw(path(1, 8, 14, 8));
					g.draw(path(10, 4.5, 14, 8, 10, 11.5));
					break;
				case SEARCH:
					g.draw(new Ellipse2D.Double(2, 2, 9, 9));
					g.draw(path(10, 10, 14, 14));
					break;
				case ALERT:
					g.fillRect(7, 2, 3, 8);
					g.fillRect(7, 12, 3, 3);
					break;
			}
		}
		finally
		{
			g.dispose();
		}
	}

	public Icon icon(int size, Color color)
	{
		Glyph glyph = this;
		return new Icon()
		{
			@Override
			public void paintIcon(Component c, Graphics g, int x, int y)
			{
				glyph.paint((Graphics2D) g, x, y, size, color);
			}

			@Override
			public int getIconWidth()
			{
				return size;
			}

			@Override
			public int getIconHeight()
			{
				return size;
			}
		};
	}

	private static Path2D path(double... xy)
	{
		GeneralPath p = new GeneralPath();
		p.moveTo(xy[0], xy[1]);
		for (int i = 2; i < xy.length; i += 2)
		{
			p.lineTo(xy[i], xy[i + 1]);
		}
		return p;
	}

	private static Path2D star()
	{
		return closed(path(8, 1.5, 10, 5.8, 14.6, 6.3, 11.2, 9.4, 12.2, 14, 8, 11.6, 3.8, 14, 4.8, 9.4, 1.4, 6.3, 6, 5.8));
	}

	private static Path2D closed(Path2D p)
	{
		p.closePath();
		return p;
	}
}
