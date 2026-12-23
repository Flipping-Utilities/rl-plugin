package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.event.KeyAdapter;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import javax.accessibility.AccessibleContext;
import javax.accessibility.AccessibleRole;
import javax.accessibility.AccessibleState;
import javax.accessibility.AccessibleStateSet;
import javax.swing.JComponent;
import javax.swing.SwingConstants;

/**
 * One answer to pick: a radio button, the answer, and at the right what it does to profit, so that the answers compare at
 * a glance. The arrow keys go to the one above or below. It can hold a field for what the player has to type.
 */
public final class AnswerRow extends PressRow
{
	private static final int LINE = 24;
	/** With small print under the answer. */
	private static final int TWO_LINES = 37;
	private static final int TEXT_X = 22;
	private static final int END = 6;
	private static final Color DOT_BG = new Color(0x15, 0x15, 0x15);
	private static final Color DOT_EDGE = new Color(0x8a, 0x8a, 0x8a);

	private String label = "";
	private String note;
	private String effect = "";
	private Color effectColor = Theme.DETAIL;
	private boolean selected;
	private JComponent field;
	private int fieldWidth;
	private String unit = "";

	public AnswerRow()
	{
		// a picked answer has the keyboard too, as a radio button does: the arrows go on from it
		addMouseListener(new MouseAdapter()
		{
			@Override
			public void mousePressed(MouseEvent e)
			{
				requestFocusInWindow();
			}
		});
		addKeyListener(new KeyAdapter()
		{
			@Override
			public void keyPressed(KeyEvent e)
			{
				int step = e.getKeyCode() == KeyEvent.VK_DOWN ? 1 : e.getKeyCode() == KeyEvent.VK_UP ? -1 : 0;
				AnswerRow to = step == 0 ? null : beside(step);
				if (to != null)
				{
					to.requestFocusInWindow();
					to.press();
					e.consume();
				}
			}
		});
	}

	/** The answer above (-1) or below (1) this one, or null. */
	public AnswerRow beside(int step)
	{
		if (getParent() == null)
		{
			return null;
		}
		List<Component> all = Arrays.asList(getParent().getComponents());
		int i = all.indexOf(this) + step;
		return i >= 0 && i < all.size() && all.get(i) instanceof AnswerRow ? (AnswerRow) all.get(i) : null;
	}

	/**
	 * @param note what else there is to know ("covers 3 of 5"), or null
	 * @param effect what it does to profit, or empty
	 */
	public void set(String label, String note, String effect, Color effectColor)
	{
		if (!label.equals(this.label) || !Objects.equals(note, this.note) || !effect.equals(this.effect) || !effectColor.equals(this.effectColor))
		{
			this.label = label;
			this.note = note;
			this.effect = effect;
			this.effectColor = effectColor;
			// an account's name can be longer than the room there is
			setToolTipText(accessibleText());
			revalidate();
			repaint();
		}
	}

	public void setSelected(boolean selected)
	{
		if (selected != this.selected)
		{
			this.selected = selected;
			showField();
			repaint();
		}
	}

	public boolean isSelected()
	{
		return selected;
	}

	/** Where the player types what this answer needs, shown while it is picked; {@code unit} stands after it ("each"). */
	public void field(JComponent field, int width, String unit)
	{
		this.unit = unit;
		if (field != this.field)
		{
			if (this.field != null)
			{
				remove(this.field);
			}
			this.field = field;
			fieldWidth = width;
			if (field != null)
			{
				add(field);
			}
		}
		showField();
	}

	private void showField()
	{
		if (field != null)
		{
			field.setVisible(selected);
			revalidate();
			repaint();
		}
	}

	public String effect()
	{
		return effect;
	}

	@Override
	public String accessibleText()
	{
		return label + (note == null ? "" : ", " + note) + (effect.isEmpty() ? "" : ", profit " + effect);
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, note == null ? LINE : TWO_LINES);
	}

	@Override
	public void doLayout()
	{
		if (field != null)
		{
			int after = getFontMetrics(Theme.small()).stringWidth(unit) + 4;
			field.setBounds(getWidth() - END - after - fieldWidth, 2, fieldWidth, LINE - 4);
		}
	}

	@Override
	protected void paintRow(Graphics2D g, int w, int h)
	{
		g.setColor(isHover() ? Theme.HOVER : Theme.CARD);
		g.fillRect(0, 0, w, h);
		if (selected)
		{
			g.setColor(Theme.SELECT);
			g.fillRect(0, 0, 2, h);
		}
		g.setColor(DOT_BG);
		g.fillOval(6, 6, 11, 11);
		g.setColor(selected ? Theme.SELECT : DOT_EDGE);
		g.drawOval(6, 6, 11, 11);
		if (selected)
		{
			g.fillOval(9, 9, 6, 6);
		}
		boolean typing = field != null && field.isVisible();
		String right = typing ? unit : effect;
		int rightW = g.getFontMetrics(Theme.small()).stringWidth(right);
		Seg.of(right, typing ? Theme.DETAIL : effectColor).paint(g, Theme.small(), w - END - rightW, 16);
		int taken = (rightW == 0 ? 0 : rightW + 6) + (typing ? fieldWidth + 4 : 0);
		line(g, label, Theme.TEXT, 16, w - END - TEXT_X - taken);
		if (note != null)
		{
			line(g, note, Theme.DETAIL, 30, w - END - TEXT_X);
		}
	}

	private static void line(Graphics2D g, String text, Color color, int baseline, int width)
	{
		FontMetrics fm = g.getFontMetrics(Theme.small());
		Txt.paintSegs(g, Collections.singletonList(Seg.of(text, color)), Theme.small(), SwingConstants.LEFT, TEXT_X, baseline - fm.getAscent(), width,
			fm.getAscent() + fm.getDescent());
	}

	@Override
	public AccessibleContext getAccessibleContext()
	{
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
					return AccessibleRole.RADIO_BUTTON;
				}

				@Override
				public AccessibleStateSet getAccessibleStateSet()
				{
					AccessibleStateSet s = super.getAccessibleStateSet();
					if (selected)
					{
						s.add(AccessibleState.CHECKED);
					}
					return s;
				}
			};
		}
		return accessibleContext;
	}
}
