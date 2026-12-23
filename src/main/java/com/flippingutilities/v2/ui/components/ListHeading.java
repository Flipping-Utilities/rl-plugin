package com.flippingutilities.v2.ui.components;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JPopupMenu;

/**
 * "Items 15 ———— Biggest first": the heading of a list. Both ends are menus: what is in the list, and its order. Without
 * anything else to choose an end is plain words.
 */
public class ListHeading extends JComponent
{
	private static final int H = 24;
	private static final int BASELINE = 17;
	private static final int MARK = 13;

	/** One end: words that open a menu. */
	public static final class Choice extends PressRow
	{
		private final List<String> labels = new ArrayList<>();
		private final List<Runnable> actions = new ArrayList<>();
		private final Menus menus = new Menus();
		private final String about;
		private final boolean right;
		private String chosen = "";
		private String label = "";
		private String count = "";
		private boolean choice;

		/** @param about what is chosen here, for screen readers ("Order") */
		private Choice(String about, boolean right)
		{
			this.about = about;
			this.right = right;
		}

		public Choice option(String label, Runnable action)
		{
			labels.add(label);
			actions.add(action);
			return this;
		}

		public List<String> options()
		{
			return new ArrayList<>(labels);
		}

		/** Runs an option by its label, as the menu does. */
		public void pick(String label)
		{
			actions.get(labels.indexOf(label)).run();
		}

		public String chosen()
		{
			return chosen;
		}

		/**
		 * @param chosen the option that is on
		 * @param label what stands in the heading for it
		 * @param choice whether there is anything else to choose
		 */
		public void show(String chosen, String label, String count, boolean choice)
		{
			onPress(choice ? this::open : null);
			if (!chosen.equals(this.chosen) || !label.equals(this.label) || !count.equals(this.count) || choice != this.choice)
			{
				this.chosen = chosen;
				this.label = label;
				this.count = count;
				this.choice = choice;
				revalidate();
				repaint();
			}
		}

		private void open()
		{
			JPopupMenu menu = new JPopupMenu();
			for (int i = 0; i < labels.size(); i++)
			{
				menu.add(Menus.item(labels.get(i), labels.get(i).equals(chosen), actions.get(i)));
			}
			menus.open(menu, this, new Rectangle(getSize()), right);
		}

		private String text()
		{
			return count.isEmpty() ? label : label + " ";
		}

		@Override
		public String accessibleText()
		{
			return about + ": " + text() + count;
		}

		@Override
		public Dimension getPreferredSize()
		{
			FontMetrics fm = getFontMetrics(Theme.regular());
			return new Dimension(2 + fm.stringWidth(text()) + fm.stringWidth(count) + (choice ? MARK : 0), H);
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			Color c = isHover() ? Color.WHITE : Theme.TEXT;
			int x = Seg.of(text(), c).paint(g, Theme.regular(), 2, BASELINE);
			x = Seg.of(count, c).paint(g, Theme.regular(), x, BASELINE);
			if (choice)
			{
				Glyph.CHEVRON_DOWN.paint(g, x + 3, 8, 8, c);
			}
		}
	}

	private final Choice what = new Choice("Shown", false);
	private final Choice order = new Choice("Order", true);

	public ListHeading()
	{
		add(what);
		add(order);
	}

	public Choice what()
	{
		return what;
	}

	public Choice order()
	{
		return order;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, H);
	}

	@Override
	public void doLayout()
	{
		what.setBounds(0, 0, what.getPreferredSize().width, H);
		int w = order.getPreferredSize().width;
		order.setBounds(getWidth() - w, 0, w, H);
	}

	@Override
	protected void paintComponent(Graphics g)
	{
		int from = what.getX() + what.getWidth() + 6;
		int to = order.getX() - 6;
		if (to > from)
		{
			g.setColor(Theme.RULE);
			g.fillRect(from, 12, to - from, 1);
		}
	}
}
