package com.flippingutilities.v2.ui.components;

import java.awt.Cursor;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.swing.JComponent;

/**
 * Base of the painted things you can press (offers, watched items, stars, icon buttons, folding headers): hover, the
 * keyboard (Tab reaches it, Enter or Space presses it, the focus outline shows it) and an accessible name, since screen
 * readers can't see painted text. Without an action it is a plain painted label and no Tab stop.
 */
public abstract class PressRow extends JComponent
{
	private Runnable action;
	private boolean hover;
	private boolean focused;

	protected PressRow()
	{
		setLayout(null);
		setFocusable(false);
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				hover = action != null;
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
				if (contains(e.getPoint()) && e.getButton() == MouseEvent.BUTTON1)
				{
					press();
				}
			}
		});
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (action != null && (e.getKeyCode() == KeyEvent.VK_ENTER || e.getKeyCode() == KeyEvent.VK_SPACE))
				{
					press();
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
				// tabbing through a list scrolls it along
				scrollRectToVisible(new Rectangle(0, 0, getWidth(), getHeight()));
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

	/** What a press does; null makes this a plain label. */
	public void onPress(Runnable action)
	{
		boolean was = this.action != null;
		this.action = action;
		if (was != (action != null))
		{
			setFocusable(action != null);
			setCursor(action == null ? Cursor.getDefaultCursor() : Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		}
	}

	public void press()
	{
		if (action != null)
		{
			action.run();
		}
	}

	protected boolean isHover()
	{
		return hover;
	}

	/** What a screen reader says: what is painted, in words. */
	public abstract String accessibleText();

	protected abstract void paintRow(Graphics2D g, int w, int h);

	@Override
	protected void paintComponent(Graphics g0)
	{
		Graphics2D g = (Graphics2D) g0.create();
		try
		{
			Theme.hints(g);
			paintRow(g, getWidth(), getHeight());
		}
		finally
		{
			g.dispose();
		}
	}

	@Override
	protected void paintChildren(Graphics g)
	{
		super.paintChildren(g);
		if (focused)
		{
			// over the icon and the star, so no child breaks the outline
			g.setColor(Theme.FOCUS);
			g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
		}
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
					return accessibleText();
				}

				@Override
				public AccessibleRole getAccessibleRole()
				{
					return action != null ? AccessibleRole.PUSH_BUTTON : AccessibleRole.LABEL;
				}
			};
		}
		return accessibleContext;
	}
}
