package com.flippingutilities.v2.ui.components;

import java.awt.AWTEvent;
import java.awt.Component;
import java.awt.EventQueue;
import java.awt.Graphics;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseEvent;
import javax.swing.Icon;
import javax.swing.JMenuItem;
import javax.swing.JPopupMenu;
import javax.swing.SwingUtilities;
import javax.swing.event.PopupMenuEvent;
import javax.swing.event.PopupMenuListener;

/**
 * The popup menu of one button: a check marks what is chosen now, and a press on the button while its menu is open only
 * closes it. Swing closes the menu on that press by itself, so the press has to be remembered or it opens the menu again.
 */
public final class Menus
{
	private static final int CHECK = 9;

	/** Keeps the names of the other choices in line with the chosen one. */
	private static final Icon BLANK = new Icon()
	{
		@Override
		public void paintIcon(Component c, Graphics g, int x, int y)
		{
		}

		@Override
		public int getIconWidth()
		{
			return CHECK;
		}

		@Override
		public int getIconHeight()
		{
			return CHECK;
		}
	};

	private boolean closedByButton;
	private JPopupMenu last;

	public static JMenuItem item(String label, boolean chosen, Runnable action)
	{
		JMenuItem i = new JMenuItem(label, chosen ? Glyph.CHECK.icon(CHECK, Theme.TEXT) : BLANK);
		i.setFont(Theme.small());
		if (chosen)
		{
			i.getAccessibleContext().setAccessibleName(label + ", chosen");
		}
		i.addActionListener(e -> action.run());
		return i;
	}

	/**
	 * Opens the menu under a button.
	 *
	 * @param button the part of {@code owner} that is pressed for it
	 * @param right the menu ends at the button's right edge, else it begins at its left
	 */
	public void open(JPopupMenu menu, Component owner, Rectangle button, boolean right)
	{
		if (closedByButton)
		{
			closedByButton = false;
			return;
		}
		last = menu;
		if (!owner.isShowing())
		{
			return;
		}
		menu.addPopupMenuListener(new PopupMenuListener()
		{
			@Override
			public void popupMenuWillBecomeVisible(PopupMenuEvent e)
			{
			}

			@Override
			public void popupMenuWillBecomeInvisible(PopupMenuEvent e)
			{
				AWTEvent by = EventQueue.getCurrentEvent();
				if (by instanceof MouseEvent && by.getID() == MouseEvent.MOUSE_PRESSED && owner.isShowing())
				{
					// the event is the window's: only its place says what was pressed
					Point at = ((MouseEvent) by).getLocationOnScreen();
					SwingUtilities.convertPointFromScreen(at, owner);
					closedByButton = button.contains(at);
				}
			}

			@Override
			public void popupMenuCanceled(PopupMenuEvent e)
			{
			}
		});
		menu.show(owner, right ? button.x + button.width - menu.getPreferredSize().width : button.x, button.y + button.height);
	}

	/** The menu opened last (tests). */
	public JPopupMenu last()
	{
		return last;
	}
}
