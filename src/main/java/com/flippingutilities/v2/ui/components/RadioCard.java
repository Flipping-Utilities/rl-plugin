package com.flippingutilities.v2.ui.components;

import java.awt.BorderLayout;
import java.awt.Color;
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
import java.util.function.BooleanSupplier;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.accessibility.AccessibleState;
import javax.accessibility.AccessibleStateSet;
import javax.swing.JComponent;
import javax.swing.border.EmptyBorder;

/**
 * A radio choice drawn as a card: painted dot on the left, any content on the right, an orange border when selected
 * (the filled dot carries the state too, so colour is not the only cue). Space/Enter selects when focused.
 */
public class RadioCard extends JComponent
{
	private static final Color DOT_BG = new Color(0x15, 0x15, 0x15);
	private static final Color DOT_EDGE = new Color(0x77, 0x77, 0x77);

	private final BooleanSupplier selected;

	public RadioCard(JComponent content, BooleanSupplier selected, Runnable onSelect)
	{
		this.selected = selected;
		setLayout(new BorderLayout());
		setBorder(new EmptyBorder(4, 20, 4, 6));
		add(content, BorderLayout.CENTER);
		setFocusable(true);
		setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				if (isEnabled())
				{
					onSelect.run();
				}
			}
		});
		FocusAdapter focus = new FocusAdapter()
		{
			@Override
			public void focusGained(FocusEvent e)
			{
				scrollRectToVisible(new Rectangle(0, 0, getWidth(), getHeight()));
				repaint();
			}

			@Override
			public void focusLost(FocusEvent e)
			{
				repaint();
			}
		};
		addFocusListener(focus);
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				if (isEnabled() && (e.getKeyCode() == KeyEvent.VK_SPACE || e.getKeyCode() == KeyEvent.VK_ENTER))
				{
					onSelect.run();
					e.consume();
				}
			}
		});
	}

	/** A disabled choice keeps its place in the list (faint ring, no hand cursor) and its content says why. */
	@Override
	public void setEnabled(boolean enabled)
	{
		super.setEnabled(enabled);
		setFocusable(enabled);
		setCursor(Cursor.getPredefinedCursor(enabled ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
		repaint();
	}

	public boolean isSelected()
	{
		return selected.getAsBoolean();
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
				public AccessibleRole getAccessibleRole()
				{
					return AccessibleRole.RADIO_BUTTON;
				}

				@Override
				public AccessibleStateSet getAccessibleStateSet()
				{
					AccessibleStateSet s = super.getAccessibleStateSet();
					if (isSelected())
					{
						s.add(AccessibleState.CHECKED);
					}
					return s;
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
			boolean on = isEnabled() && isSelected();
			g.setColor(Theme.CARD);
			g.fillRect(0, 0, getWidth(), getHeight());
			if (on || isFocusOwner())
			{
				g.setColor(on ? Theme.SELECT : Theme.FOCUS);
				g.drawRect(0, 0, getWidth() - 1, getHeight() - 1);
				if (on && isFocusOwner())
				{
					g.drawRect(1, 1, getWidth() - 3, getHeight() - 3);
				}
			}
			g.setColor(DOT_BG);
			g.fillOval(6, 6, 11, 11);
			g.setColor(isEnabled() ? DOT_EDGE : Theme.FAINT);
			g.drawOval(6, 6, 11, 11);
			if (on)
			{
				g.setColor(Theme.SELECT);
				g.fillOval(9, 9, 6, 6);
			}
		}
		finally
		{
			g.dispose();
		}
	}
}
