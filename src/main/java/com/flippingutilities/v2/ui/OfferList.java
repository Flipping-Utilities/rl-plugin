package com.flippingutilities.v2.ui;

import com.flippingutilities.ui.itemview.ItemIcons;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.OfferRow;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.model.SlotRow;
import com.flippingutilities.v2.ui.model.SlotState;
import com.flippingutilities.v2.ui.model.TradeSnapshot;
import java.awt.Component;
import java.awt.Container;
import java.awt.Dimension;
import java.awt.LayoutManager;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;
import java.util.stream.Collectors;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;

/**
 * The GE offers, grouped by what they need from the player: a look, a trip to collect, or nothing. The free slots are
 * counted next to the running offers.
 * Inside a group they keep the order of the slots, except that outbid offers come before idle ones.
 * <p>
 * Each slot has one row component for good and only the layout moves it, so hover and focus stay with the offer. While
 * the pointer moves over the list the arrangement waits: numbers and words still change, but no row slides away from a
 * click.
 */
final class OfferList extends JPanel
{
	enum Group
	{
		LOOK(OfferRow.Form.LOOK), COLLECT(OfferRow.Form.COLLECT), RUNNING(OfferRow.Form.RUNNING);

		private final OfferRow.Form form;

		Group(OfferRow.Form form)
		{
			this.form = form;
		}

		static Group of(SlotState state)
		{
			switch (state)
			{
				case OUTBID:
				case IDLE:
					return LOOK;
				case DONE:
					return COLLECT;
				default:
					return RUNNING;
			}
		}
	}

	/** A pointer that rests this long isn't aiming any more. */
	private static final int AIM_MS = 3_000;
	private static final int ROW_GAP = 1;
	/** Above a heading, on top of the gap. */
	private static final int GROUP_AIR = 2;
	/** The rows' right padding: captions end over the figures. */
	private static final int CAPTION_RIGHT = OfferRow.RIGHT_PAD;

	private final List<OfferRow> rows = new ArrayList<>(8);
	private final Map<Group, GroupHeader> headers = new EnumMap<>(Group.class);
	/** On its own only while nothing runs. */
	private final GroupHeader free = new GroupHeader(Glyph.SLOT, "Free slots", Theme.TEXT);
	private final Nav nav;
	private final Timer aim = new Timer(AIM_MS, e -> release());
	private List<SlotRow> slots = TradeSnapshot.emptySlots();
	private boolean aiming;
	/** Whose offers these are, or null when that is plain. */
	private String player;
	/** What is laid out, top to bottom. */
	private List<Component> order = Collections.emptyList();

	OfferList(ItemIcons icons, Nav nav)
	{
		this.nav = nav;
		aim.setRepeats(false);
		setOpaque(false);
		setLayout(new OrderLayout());
		headers.put(Group.LOOK, new GroupHeader(Glyph.ALERT, "Needs a look", Theme.WARN).caption("if filled", CAPTION_RIGHT));
		headers.put(Group.COLLECT, new GroupHeader(Glyph.DONE, "Collect", Theme.TEXT));
		headers.put(Group.RUNNING, new GroupHeader(Glyph.BEST, "Running", Theme.TEXT).caption("if filled", CAPTION_RIGHT));
		for (int i = 0; i < 8; i++)
		{
			rows.add(new OfferRow(icons));
			add(rows.get(i));
		}
		headers.values().forEach(this::add);
		add(free);
		MouseAdapter pointer = pointer();
		addMouseListener(pointer);
		addMouseMotionListener(pointer);
		for (Component c : getComponents())
		{
			c.setVisible(false);
			c.addMouseListener(pointer);
			c.addMouseMotionListener(pointer);
		}
	}

	private MouseAdapter pointer()
	{
		return new MouseAdapter()
		{
			@Override
			public void mouseEntered(MouseEvent e)
			{
				aimed();
			}

			@Override
			public void mouseMoved(MouseEvent e)
			{
				aimed();
			}

			@Override
			public void mouseExited(MouseEvent e)
			{
				// from a row to the gap next to it is still inside
				if (!contains(SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), OfferList.this)))
				{
					release();
				}
			}
		};
	}

	private void aimed()
	{
		aiming = true;
		aim.restart();
	}

	private void release()
	{
		aim.stop();
		if (aiming)
		{
			aiming = false;
			arrange();
		}
	}

	@Override
	public void removeNotify()
	{
		// closing the sidebar may leave no exit event behind
		release();
		super.removeNotify();
	}

	/**
	 * @param player named on the first heading, or null
	 * @param wikiSell what an item sells for at the wiki now, or null when unknown
	 */
	void bind(List<SlotRow> next, long now, String player, IntFunction<Long> wikiSell)
	{
		this.player = player;
		boolean sameOffers = occupied(next).equals(occupied(slots));
		slots = next;
		for (SlotRow s : slots)
		{
			OfferRow r = rows.get(s.getIndex());
			if (s.isEmpty())
			{
				r.onPress(null);
				continue;
			}
			OfferText t = OfferText.of(s, now, wikiSell.apply(s.getItemId()));
			Group group = Group.of(s.getState());
			boolean bar = s.getState() != SlotState.DONE && s.getTotalQty() > 0;
			r.set(OfferRow.Model.builder().slot(s.getIndex() + 1).itemId(s.getItemId()).name(s.getItemName()).glyph(t.getGlyph())
				.edge(group == Group.LOOK ? OfferRow.Edge.LOOK : group == Group.COLLECT ? OfferRow.Edge.COLLECT : OfferRow.Edge.NONE)
				.alert(group == Group.LOOK ? t.getState() : null).facts(t.getFacts()).ago(t.getAgo()).agoShort(t.getAgoShort()).figure(t.getFigure()).bareFigure(t.getBareFigure())
				.spoken(t.getSpoken())
				.progress(bar ? (double) s.getFilledQty() / s.getTotalQty() : null).tip(t.getTip()).build());
			r.onPress(() -> nav.openItem(s.getItemId(), s.getItemName()));
		}
		// an offer that is new or gone can't wait: there would be a row without an offer, or an offer without a row
		if (!aiming || !sameOffers)
		{
			arrange();
		}
	}

	private static List<Integer> occupied(List<SlotRow> slots)
	{
		return slots.stream().filter(s -> !s.isEmpty()).map(SlotRow::getIndex).collect(Collectors.toList());
	}

	private void arrange()
	{
		List<Component> next = new ArrayList<>();
		for (Group group : Group.values())
		{
			List<Component> members = new ArrayList<>();
			int outbid = 0;
			for (SlotRow s : slots)
			{
				if (!s.isEmpty() && Group.of(s.getState()) == group)
				{
					OfferRow r = rows.get(s.getIndex());
					r.setForm(group.form);
					members.add(s.getState() == SlotState.OUTBID ? outbid++ : members.size(), r);
				}
			}
			if (!members.isEmpty())
			{
				next.add(headers.get(group).count(members.size()));
				next.addAll(members);
			}
		}
		headers.get(Group.COLLECT).caption("frees " + UiFormat.plural(sizeOf(Group.COLLECT), "slot", "slots"), CAPTION_RIGHT);
		int empty = 8 - occupied(slots).size();
		boolean running = next.contains(headers.get(Group.RUNNING));
		if (empty > 0 && !running)
		{
			next.add(free.count(empty));
		}
		// a free slot is a cue to act, so it reads like a heading, not like small print
		headers.get(Group.RUNNING).extra(empty > 0 ? Glyph.SLOT : null, UiFormat.plural(empty, "free slot", "free slots"));
		for (Component c : next)
		{
			if (c instanceof GroupHeader)
			{
				((GroupHeader) c).air(c == next.get(0) ? 0 : GROUP_AIR).note(c == next.get(0) && player != null ? "on " + player : null);
			}
		}
		if (!next.equals(order))
		{
			order = next;
			for (Component c : getComponents())
			{
				c.setVisible(order.contains(c));
			}
			revalidate();
			repaint();
		}
	}

	private long sizeOf(Group group)
	{
		return slots.stream().filter(s -> !s.isEmpty() && Group.of(s.getState()) == group).count();
	}

	/** The rows and headers as shown, top to bottom (tests). */
	List<Component> shown()
	{
		return order;
	}

	OfferRow row(int index)
	{
		return rows.get(index);
	}

	/** Lays out {@link #order} rather than the child order: moving a row doesn't take it out of the tree. */
	private final class OrderLayout implements LayoutManager
	{
		@Override
		public void addLayoutComponent(String name, Component comp)
		{
		}

		@Override
		public void removeLayoutComponent(Component comp)
		{
		}

		@Override
		public Dimension preferredLayoutSize(Container parent)
		{
			int h = 0;
			for (Component c : order)
			{
				h += c.getPreferredSize().height + (h == 0 ? 0 : ROW_GAP);
			}
			return new Dimension(0, h);
		}

		@Override
		public Dimension minimumLayoutSize(Container parent)
		{
			return preferredLayoutSize(parent);
		}

		@Override
		public void layoutContainer(Container parent)
		{
			int y = 0;
			for (Component c : order)
			{
				int h = c.getPreferredSize().height;
				c.setBounds(0, y, getWidth(), h);
				y += h + ROW_GAP;
			}
		}
	}
}
