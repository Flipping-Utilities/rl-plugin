package com.flippingutilities.v2.ui.components;

import com.flippingutilities.v2.ui.UiFormat;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FontMetrics;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.JPopupMenu;

/**
 * "15 items ———— Biggest first": the heading of the Profit list. Left, how many rows, with what they made and lost in the
 * tooltip; right, their order, a menu that can also narrow the list to a part. While it does, the left names the part, with
 * a cross to see everything again: "Recipes +3.06M x".
 */
public class ListHeading extends JComponent
{
	private static final int H = 24;
	private static final int BASELINE = 17;
	private static final int MARK = 13;

	/** The number of rows, or the part shown, which a press leaves. */
	private static final class Sum extends PressRow
	{
		private List<Seg> text = Collections.emptyList();
		private String spoken = "";
		private boolean part;

		void show(List<Seg> text, String spoken, String tip, Runnable leave)
		{
			onPress(leave);
			part = leave != null;
			setToolTipText(part ? "Show everything again" : tip);
			this.spoken = spoken;
			if (!text.equals(this.text))
			{
				this.text = text;
				revalidate();
				repaint();
			}
		}

		@Override
		public String accessibleText()
		{
			return spoken;
		}

		@Override
		public Dimension getPreferredSize()
		{
			FontMetrics fm = getFontMetrics(Theme.regular());
			return new Dimension(4 + text.stream().mapToInt(s -> fm.stringWidth(s.getText())).sum() + (part ? MARK : 0), H);
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			int x = 2;
			for (Seg s : text)
			{
				x = s.paint(g, Theme.regular(), x, BASELINE);
			}
			if (part)
			{
				Glyph.CROSS.paint(g, x + 4, 8, 8, isHover() ? Color.WHITE : Theme.TEXT);
			}
		}
	}

	/** The order in force; opens the menu. */
	private final class Order extends PressRow
	{
		Order()
		{
			onPress(this::open);
		}

		private void open()
		{
			menus.open(menu(), this, new Rectangle(getSize()), true);
		}

		@Override
		public String accessibleText()
		{
			return "Order: " + order;
		}

		@Override
		public Dimension getPreferredSize()
		{
			return new Dimension(2 + getFontMetrics(Theme.regular()).stringWidth(order) + MARK, H);
		}

		@Override
		protected void paintRow(Graphics2D g, int w, int h)
		{
			Color c = isHover() ? Color.WHITE : Theme.TEXT;
			Glyph.CHEVRON_DOWN.paint(g, Seg.of(order, c).paint(g, Theme.regular(), 2, BASELINE) + 3, 8, 8, c);
		}
	}

	private final Menus menus = new Menus();
	private final List<String> labels = new ArrayList<>();
	private final List<Runnable> actions = new ArrayList<>();
	private final String part;
	private final Runnable onPart;
	private final Runnable onAll;
	private String order = "";
	private boolean inPart;
	private boolean hasPart;
	private final Sum sum = new Sum();
	private final Order orderMenu = new Order();

	public ListHeading()
	{
		this("", null, null);
	}

	/** @param part a part of the list that can be shown alone ("Recipes") */
	public ListHeading(String part, Runnable onPart, Runnable onAll)
	{
		this.part = part;
		this.onPart = onPart;
		this.onAll = onAll;
		add(sum);
		add(orderMenu);
	}

	/** An order of the menu. */
	public void order(String label, Runnable action)
	{
		labels.add(label);
		actions.add(action);
	}

	/**
	 * @param count how many rows there are
	 * @param gains what the rows made, and {@code losses} (below 0) what they lost
	 * @param inPart only the part is listed
	 * @param hasPart there is something in it
	 */
	public void show(String order, int count, long gains, long losses, boolean inPart, boolean hasPart)
	{
		this.inPart = inPart;
		this.hasPart = hasPart;
		if (inPart)
		{
			long total = gains + losses;
			List<Seg> text = new ArrayList<>(Collections.singletonList(Seg.of(part, Theme.TEXT)));
			if (hasPart)
			{
				text.add(Seg.of(" " + UiFormat.signedGp(total), Theme.profit(total)));
			}
			sum.show(text, part + " only" + (hasPart ? ", " + UiFormat.signedGp(total) : "") + ", show everything again", null, this::showAll);
		}
		else
		{
			String items = UiFormat.plural(count, "item", "items");
			// all gains or all losses: that is the profit above the list
			String split = gains > 0 && losses < 0 ? "gains " + UiFormat.signedGp(gains) + ", losses " + UiFormat.signedGp(losses) : null;
			sum.show(Collections.singletonList(Seg.of(items, Theme.DETAIL)), items + (split == null ? "" : ", " + split),
				split == null ? null : "G" + split.substring(1), null);
		}
		if (!order.equals(this.order))
		{
			this.order = order;
			orderMenu.repaint();
		}
		revalidate();
	}

	/** A list without such a part; {@code of} says what it lists when there are more under it ("Flip stock 10"), or null. */
	public void show(String order, String of, long count)
	{
		show(order, (int) count, 0, 0, false, false);
		if (of != null)
		{
			sum.show(Arrays.asList(Seg.of(of, Theme.TEXT), Seg.of(" " + count, Theme.TEXT)), of + ", " + count, null, null);
		}
	}

	private void showAll()
	{
		if (sum.isFocusOwner())
		{
			// its press goes away with the part
			orderMenu.requestFocusInWindow();
		}
		onAll.run();
	}

	private JPopupMenu menu()
	{
		JPopupMenu menu = new JPopupMenu();
		for (int i = 0; i < labels.size(); i++)
		{
			menu.add(Menus.item(labels.get(i), labels.get(i).equals(order), actions.get(i)));
		}
		if (hasPart || inPart)
		{
			menu.addSeparator();
			menu.add(Menus.item(part + " only", inPart, inPart ? onAll : onPart));
		}
		return menu;
	}

	/** The menu the order opened last (tests). */
	public JPopupMenu lastMenu()
	{
		return menus.last();
	}

	/** What the rows add up to (tests). */
	public PressRow sum()
	{
		return sum;
	}

	/** Opens the menu (tests). */
	public PressRow order()
	{
		return orderMenu;
	}

	@Override
	public Dimension getPreferredSize()
	{
		return new Dimension(0, H);
	}

	@Override
	public void doLayout()
	{
		sum.setBounds(0, 0, sum.getPreferredSize().width, H);
		int w = orderMenu.getPreferredSize().width;
		orderMenu.setBounds(getWidth() - w, 0, w, H);
	}

	@Override
	protected void paintComponent(Graphics g)
	{
		int from = sum.getX() + sum.getWidth() + 6;
		int to = orderMenu.getX() - 6;
		if (to > from)
		{
			g.setColor(Theme.RULE);
			g.fillRect(from, 12, to - from, 1);
		}
	}
}
