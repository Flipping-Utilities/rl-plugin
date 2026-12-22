package com.flippingutilities.v2.ui.components;

import com.flippingutilities.ui.itemview.ItemIcons;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.accessibility.AccessibleContext;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.SwingConstants;

/**
 * The compact item row used by every list (slots, watchlist, profit items, holdings, search): optional state shape,
 * icon, a name line and a sub line, and a right column of two lines with a reserved width so numbers never shift.
 * Everything but the icon is painted, so updating a row on a price tick is a repaint, not a relayout.
 * <p>
 * A row with a click action is a keyboard stop: Tab reaches it, Enter or Space clicks it, and it shows the focus
 * outline. Its accessible name is the painted text, since screen readers can't see painted text.
 */
public class ItemRow extends JComponent
{
	private static final int ICON_W = 30;
	private static final int GLYPH_W = 20;

	private final JLabel icon = new JLabel();
	private final ItemIcons icons;
	private int iconItem = -1;
	private int height = Theme.ROW_H;

	private Glyph glyph;
	private Color glyphColor;
	private String sideChip;
	private boolean star;
	private List<Seg> name = Collections.emptyList();
	private List<Seg> sub = Collections.emptyList();
	/** A shorter sub line, used (in the regular font) when the full one doesn't fit; null = none. */
	private List<Seg> subShort;
	private List<Seg> right1 = Collections.emptyList();
	private List<Seg> right2 = Collections.emptyList();
	private int rightWidth = 54;
	private Double progress;
	private Color progressColor = Theme.NEUTRAL;
	private Color edge;
	private Color stripe;
	private boolean dashed;
	private String dashedText;
	private Color background = Theme.CARD;
	private boolean hover;
	private boolean focused;
	private Runnable onClick;

	public ItemRow(ItemIcons icons)
	{
		this.icons = icons;
		setLayout(null);
		add(icon);
		icon.setHorizontalAlignment(SwingConstants.LEFT);
		setFont(Theme.regular());
		MouseAdapter mouse = new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				hover = onClick != null;
				repaint();
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				hover = false;
				repaint();
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (onClick != null && contains(e.getPoint()) && e.getButton() == MouseEvent.BUTTON1)
				{
					onClick.run();
				}
			}
		};
		addMouseListener(mouse);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (onClick != null && (e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_SPACE))
				{
					onClick.run();
					e.consume();
				}
			}
		});
		addFocusListener(new FocusAdapter()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				focused = true;
				repaint();
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				focused = false;
				repaint();
			}
		});
		setFocusable(false);
	}

	public ItemRow height(int h)
	{
		this.height = h;
		return this;
	}

	public ItemRow onClick(Runnable onClick)
	{
		this.onClick = onClick;
		setCursor(onClick == null ? Cursor.getDefaultCursor() : Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		// only rows that do something are Tab stops
		setFocusable(onClick != null);
		return this;
	}

	public void click()
	{
		if (onClick != null)
		{
			onClick.run();
		}
	}

	public ItemRow rightWidth(int w)
	{
		this.rightWidth = w;
		return this;
	}

	public void setItem(int itemId)
	{
		if (itemId != iconItem)
		{
			iconItem = itemId;
			icon.setIcon(null);
			if (itemId > 0 && icons != null)
			{
				icons.apply(itemId, icon);
			}
			icon.setVisible(itemId > 0);
		}
	}

	public void setGlyph(Glyph glyph, Color color)
	{
		if (glyph != this.glyph || !Objects.equals(color, glyphColor))
		{
			boolean layout = (glyph == null) != (this.glyph == null);
			this.glyph = glyph;
			this.glyphColor = color;
			if (layout)
			{
				doLayout();
			}
			repaint();
		}
	}

	/** "B" / "S" side chip before the name, or null. */
	public void setSideChip(String chip)
	{
		this.sideChip = chip;
		repaint();
	}

	public void setStar(boolean star)
	{
		this.star = star;
		repaint();
	}

	public void setName(List<Seg> name)
	{
		this.name = name;
		repaint();
	}

	public void setSub(List<Seg> sub)
	{
		setSub(sub, null);
	}

	/** The sub line and a shorter form for narrow widths (the full one belongs in the tooltip too). */
	public void setSub(List<Seg> sub, List<Seg> shorter)
	{
		this.sub = sub;
		this.subShort = shorter;
		repaint();
	}

	public void setRight(List<Seg> line1, List<Seg> line2)
	{
		this.right1 = line1;
		this.right2 = line2;
		repaint();
	}

	/** Thin bar along the bottom (fill progress), null for none. */
	public void setProgress(Double fraction, Color color)
	{
		this.progress = fraction;
		this.progressColor = color;
		repaint();
	}

	/** Outline colour (outbid slot), null for none. */
	public void setEdge(Color edge)
	{
		this.edge = edge;
		repaint();
	}

	/** Left colour stripe (holding type, kind), null for none. */
	public void setStripe(Color stripe)
	{
		this.stripe = stripe;
		repaint();
	}

	/** An empty placeholder ("empty slot"): dashed outline, no icon. */
	public void setDashed(String text)
	{
		this.dashed = text != null;
		this.dashedText = text;
		icon.setVisible(!dashed && iconItem > 0);
		repaint();
	}

	public void setRowBackground(Color bg)
	{
		this.background = bg;
		repaint();
	}

	public String describe()
	{
		StringBuilder sb = new StringBuilder();
		for (List<Seg> l : java.util.Arrays.asList(name, sub, right1, right2))
		{
			for (Seg s : l)
			{
				sb.append(s.getText());
			}
			sb.append(" | ");
		}
		return dashed ? dashedText : sb.toString();
	}

	/** The row's text for screen readers: its painted lines, comma-separated ("Abyssal whip, 3 flips, +1.20M"). */
	public String accessibleName()
	{
		if (dashed)
		{
			return dashedText;
		}
		StringBuilder sb = new StringBuilder();
		for (List<Seg> l : java.util.Arrays.asList(name, sub, right1, right2))
		{
			StringBuilder line = new StringBuilder();
			for (Seg s : l)
			{
				line.append(s.getText());
			}
			String t = line.toString().trim();
			if (!t.isEmpty())
			{
				sb.append(sb.length() == 0 ? "" : ", ").append(t);
			}
		}
		return sb.toString();
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleRow();
		}
		return accessibleContext;
	}

	/** A push button when the row opens something, else a label; named by its painted text. */
	private final class AccessibleRow extends AccessibleJComponent
	{
		@Override
		public String getAccessibleName()
		{
			String set = accessibleName;
			return set != null ? set : accessibleName();
		}

		@Override
		public javax.accessibility.AccessibleRole getAccessibleRole()
		{
			return onClick != null ? javax.accessibility.AccessibleRole.PUSH_BUTTON : javax.accessibility.AccessibleRole.LABEL;
		}
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, dashed ? 22 : height);
	}

	@Override
	public void doLayout()
	{
		int x = (glyph != null ? GLYPH_W : 0) + (stripe != null ? 3 : 0);
		// the picture is the first 32 of the image's 36 px: aligned left, no side of it is cut
		icon.setBounds(x, 0, ItemIconBox.WIDTH, getHeight());
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			int w = getWidth();
			int h = getHeight();
			if (dashed)
			{
				g.setColor(Theme.RULE);
				g.setStroke(new BasicStroke(1f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER, 1f, new float[]{3f, 2f}, 0f));
				g.drawRect(0, 0, w - 1, h - 1);
				Txt.paintSegs(g, Collections.singletonList(Seg.of(dashedText, Theme.DIM)), Theme.small(),
					SwingConstants.LEFT, 8, 0, w - 16, h);
				return;
			}
			g.setColor(hover ? Theme.HOVER : background);
			g.fillRect(0, 0, w, h);
			int x = 0;
			if (stripe != null)
			{
				g.setColor(stripe);
				g.fillRect(0, 0, 3, h);
				x += 3;
			}
			if (glyph != null)
			{
				glyph.paint(g, x + 4, (h - 14) / 2, 14, glyphColor);
				x += GLYPH_W;
			}
			x += iconItem > 0 ? ICON_W + 3 : 5;
			// The right column takes only what its values need (up to rightWidth), so names get the rest; a name
			// that still doesn't fit drops to the small font before it is ever cut (the tooltip has it in full).
			int r1 = Txt.width(g, right1, Theme.small());
			int r2 = Txt.width(g, right2, Theme.small());
			int rightUsed = Math.min(rightWidth, Math.max(r1, r2));
			int textW = w - x - (right2.isEmpty() ? rightUsed : r1) - 10;
			int subW = w - x - (right2.isEmpty() ? rightUsed : r2) - 10;
			FontMetrics nf = g.getFontMetrics(Theme.regular());
			// the sub line is secondary, not small print: it uses the regular font when it fits (and the row is tall
			// enough), else the small one
			List<Seg> subLine = sub;
			if (subShort != null && Txt.width(g, sub, Theme.regular()) > subW)
			{
				subLine = subShort;
			}
			boolean regularSub = !subLine.isEmpty() && h >= 30 && Txt.width(g, subLine, Theme.regular()) <= subW;
			if (!regularSub)
			{
				subLine = sub;
			}
			java.awt.Font subFont = regularSub ? Theme.regular() : Theme.small();
			FontMetrics sf = g.getFontMetrics(subFont);
			int line1H = nf.getAscent() + 1;
			int line2H = regularSub ? nf.getAscent() : sf.getAscent() + sf.getDescent();
			int top = sub.isEmpty() ? (h - line1H) / 2 : (h - line1H - line2H) / 2 + 1;
			int nx = x;
			if (sideChip != null)
			{
				nx += paintSideChip(g, sideChip, nx, top + 1, line1H - 2);
			}
			if (star)
			{
				Glyph.STAR.paint(g, nx, top + 1, 10, Theme.STAR);
				nx += 12;
			}
			int nameW = Math.max(0, textW - (nx - x));
			java.awt.Font nameFont = Txt.width(g, name, Theme.regular()) > nameW && Txt.width(g, name, Theme.small()) <= nameW
				? Theme.small() : Theme.regular();
			Txt.paintSegs(g, name, nameFont, SwingConstants.LEFT, nx, top, nameW, line1H);
			if (!sub.isEmpty())
			{
				Txt.paintSegs(g, subLine, subFont, SwingConstants.LEFT, x, top + line1H, Math.max(0, subW), line2H);
			}
			int rx = w - rightWidth - 5;
			if (right2.isEmpty())
			{
				Txt.paintSegs(g, right1, Theme.small(), SwingConstants.RIGHT, rx, 0, rightWidth, h);
			}
			else
			{
				int rTop = (h - 2 * line2H) / 2;
				Txt.paintSegs(g, right1, Theme.small(), SwingConstants.RIGHT, rx, rTop, rightWidth, line2H);
				Txt.paintSegs(g, right2, Theme.small(), SwingConstants.RIGHT, rx, rTop + line2H, rightWidth, line2H);
			}
			if (progress != null)
			{
				g.setColor(new Color(0x11, 0x11, 0x11));
				g.fillRect(0, h - 2, w, 2);
				g.setColor(progressColor);
				g.fillRect(0, h - 2, (int) Math.round(w * Math.max(0, Math.min(1, progress))), 2);
			}
			if (focused || edge != null)
			{
				// the keyboard focus outline takes the place of the outbid edge while focused
				g.setColor(focused ? Theme.FOCUS : edge);
				g.drawRect(0, 0, w - 1, h - 1);
			}
		}
		finally
		{
			g.dispose();
		}
	}

	private int paintSideChip(Graphics2D g, String chip, int x, int y, int h)
	{
		FontMetrics fm = g.getFontMetrics(Theme.small());
		int w = fm.stringWidth(chip) + 5;
		g.setColor(Theme.CHIP_EDGE);
		g.drawRect(x, y, w - 1, h - 1);
		Txt.paintSegs(g, Collections.singletonList(Seg.of(chip, Theme.LABEL)), Theme.small(),
			SwingConstants.CENTER, x, y, w, h);
		return w + 3;
	}
}
