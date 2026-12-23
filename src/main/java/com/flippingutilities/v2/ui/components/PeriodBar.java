package com.flippingutilities.v2.ui.components;

import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.event.FocusEvent;
import java.awt.event.FocusListener;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * The period choice: one strip with the everyday periods, and a last part that opens a menu with the rest. A period picked
 * there gives that part its name ("18 Dec"), so what is selected can always be seen. The parts stay where they are. Without
 * a menu it is a strip of choices like any other.
 */
public class PeriodBar extends JComponent
{
	private static final int H = 24;
	private static final int MARK = 12;
	/** The widest name the last part takes without the others giving way. */
	private static final String ROOM = "Session";

	private final List<String> keys = new ArrayList<>();
	private final List<String> labels = new ArrayList<>();
	private final String what;
	/** Null: there is no menu. */
	private final String more;
	private final Consumer<String> onPick;
	private final Runnable onMore;
	/** Null: the period came from the menu. */
	private String selected;
	private String moreLabel;
	private int hover = -1;
	/** Where the arrow keys are. They don't open the menu, Enter does. */
	private int cursor;
	private boolean focused;
	private boolean known;

	/** @param what what is chosen here, for screen readers */
	public PeriodBar(String what, Consumer<String> onPick)
	{
		this(what, null, onPick, () -> { });
	}

	/** @param more what the last part says while none of its periods is selected */
	public PeriodBar(String more, Consumer<String> onPick, Runnable onMore)
	{
		this("Period", more, onPick, onMore);
	}

	private PeriodBar(String what, String more, Consumer<String> onPick, Runnable onMore)
	{
		this.what = what;
		this.more = more;
		this.moreLabel = more;
		this.onPick = onPick;
		this.onMore = onMore;
		setFont(Theme.small());
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		MouseAdapter mouse = new MouseAdapter()
		{
			@Override
			public void mouseMoved(MouseEvent e)
			{
				hover(partAt(e.getX()));
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				hover(-1);
			}

			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (e.getButton() == MouseEvent.BUTTON1 && contains(e.getPoint()))
				{
					cursor = partAt(e.getX());
					press();
				}
			}
		};
		addMouseListener(mouse);
		addMouseMotionListener(mouse);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				onKey(e);
			}
		});
		addFocusListener(new FocusListener()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				focused = true;
				cursor = selected();
				repaint();
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				focused = false;
				repaint();
			}
		});
	}

	public PeriodBar add(String key, String label)
	{
		keys.add(key);
		labels.add(label);
		return this;
	}

	public void relabel(String key, String label)
	{
		if (!label.equals(labels.set(keys.indexOf(key), label)))
		{
			repaint();
		}
	}

	/** Shows what is selected, without firing: one of the parts, or with a {@code menuLabel} a period of the menu. */
	public void show(String key, String menuLabel)
	{
		String label = menuLabel == null ? more : menuLabel;
		String part = menuLabel == null ? key : null;
		if (!known || !Objects.equals(part, selected) || !Objects.equals(label, moreLabel))
		{
			known = true;
			selected = part;
			moreLabel = label;
			repaint();
		}
	}

	/** Where the part that opens the menu is. */
	public Rectangle moreBounds()
	{
		int x = edges()[labels.size()];
		return new Rectangle(x, 0, getWidth() - x, H);
	}

	/** What the selected part says. */
	public String selectedLabel()
	{
		return selected == null ? moreLabel : labels.get(selected());
	}

	/** Picks one of the parts, as a click does. */
	public void pick(String key)
	{
		show(key, null);
		onPick.accept(key);
	}

	private int selected()
	{
		int i = keys.indexOf(selected);
		return i >= 0 ? i : more == null ? 0 : keys.size();
	}

	private void press()
	{
		if (cursor < keys.size())
		{
			pick(keys.get(cursor));
		}
		else
		{
			onMore.run();
		}
	}

	private void onKey(KeyEvent e)
	{
		switch (e.getKeyCode())
		{
			case KeyEvent.VK_LEFT:
			case KeyEvent.VK_RIGHT:
				// Alt+Left is the sidebar's Back
				if (e.getModifiersEx() != 0)
				{
					return;
				}
				int to = cursor + (e.getKeyCode() == KeyEvent.VK_LEFT ? -1 : 1);
				if (to >= 0 && to <= keys.size() - (more == null ? 1 : 0))
				{
					cursor = to;
					if (to < keys.size())
					{
						press();
					}
					repaint();
				}
				break;
			case KeyEvent.VK_DOWN:
				if (more == null)
				{
					return;
				}
				onMore.run();
				break;
			case KeyEvent.VK_ENTER:
			case KeyEvent.VK_SPACE:
				press();
				break;
			default:
				return;
		}
		e.consume();
	}

	private void hover(int part)
	{
		if (part != hover)
		{
			hover = part;
			repaint();
		}
	}

	/** Where each part begins, and the end of the last. */
	private int[] edges()
	{
		FontMetrics fm = getFontMetrics(getFont());
		int text = 0;
		for (String l : labels)
		{
			text += fm.stringWidth(l);
		}
		int n = labels.size() + (more == null ? 0 : 1);
		int last = more == null ? 0 : Math.max(fm.stringWidth(ROOM), fm.stringWidth(moreLabel)) + MARK;
		int each = Math.max(0, getWidth() - text - last) / n;
		int[] x = new int[n + 1];
		for (int i = 0; i < n - 1; i++)
		{
			x[i + 1] = x[i] + fm.stringWidth(labels.get(i)) + each;
		}
		x[n] = getWidth();
		return x;
	}

	private int partAt(int at)
	{
		int[] x = edges();
		int i = 0;
		while (i < x.length - 2 && at >= x[i + 1])
		{
			i++;
		}
		return i;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, H);
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
		// a bare JComponent has no accessible context of its own
		if (accessibleContext == null)
		{
			accessibleContext = new AccessibleJComponent()
			{
				@Override
				public String getAccessibleName()
				{
					return what + ": " + selectedLabel();
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.PAGE_TAB_LIST;
				}
			};
		}
		return accessibleContext;
	}

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			g.setColor(Theme.CARD);
			g.fillRect(0, 0, getWidth(), H);
			int[] x = edges();
			int on = known ? selected() : -1;
			for (int i = 0; i < x.length - 1; i++)
			{
				int w = x[i + 1] - x[i];
				boolean menu = i == labels.size();
				boolean lit = i == on || i == hover;
				if (lit)
				{
					g.setColor(i == on ? Theme.CHIP_ON_BG : Theme.HOVER);
					g.fillRect(x[i], 0, w, H);
				}
				List<Seg> text = Collections.singletonList(Seg.of(menu ? moreLabel : labels.get(i), lit ? Theme.TEXT : Theme.DETAIL));
				Txt.paintSegs(g, text, getFont(), SwingConstants.CENTER, x[i], 0, menu ? w - MARK : w, H);
				if (menu)
				{
					Glyph.CHEVRON_DOWN.paint(g, x[i] + (w - MARK + Txt.width(g, text, getFont())) / 2 + 3, 8, 8, lit ? Theme.TEXT : Theme.DETAIL);
				}
				if (i == on)
				{
					g.setColor(Theme.SELECT);
					g.fillRect(x[i], H - 2, w, 2);
				}
				if (focused && i == cursor)
				{
					Theme.outline(g, x[i], 0, w, H);
				}
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
