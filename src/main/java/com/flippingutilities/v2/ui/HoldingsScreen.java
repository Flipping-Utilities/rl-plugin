package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.GroupHeader;
import com.flippingutilities.v2.ui.components.HoldingTotal;
import com.flippingutilities.v2.ui.components.ItemLine;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.ListHeading;
import com.flippingutilities.v2.ui.components.PeriodBar;
import com.flippingutilities.v2.ui.components.ProfitSkeleton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.AccountRef;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingSort;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.MoveTarget;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.KeyboardFocusManager;
import java.awt.Rectangle;
import java.awt.event.ActionEvent;
import java.awt.event.KeyEvent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import javax.swing.AbstractAction;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.border.EmptyBorder;

/**
 * What is held: what it cost, what selling it now would make, and each item with both. A row opens in place to the price that
 * covers it and to what can be done with it ({@link HoldingDetail}).
 */
public class HoldingsScreen extends Screen
{
	/** What is listed; the totals are of the same rows. */
	enum Part
	{
		ALL("All", "Nothing in stock.", true, r -> true),
		FLIP("Flip", "Nothing to flip.", false, r -> r.getType() == MoveTarget.FLIP),
		INVEST("Invest", "No investments. Open a holding and press Move… to put it here.", false, r -> r.getType() == MoveTarget.INVEST),
		KEPT("Kept", "Nothing kept to use. Open a holding and press Move… to put it here.", false, r -> r.getType() == MoveTarget.KEPT),
		LONG("Over 30d", "Nothing is held over 30 days.", true, HoldingRow::isLongHeld);

		final String label;
		final String none;
		final Predicate<HoldingRow> has;
		/** Lists more than one type, each under its heading. */
		final boolean several;

		Part(String label, String none, boolean several, Predicate<HoldingRow> has)
		{
			this.label = label;
			this.none = none;
			this.has = has;
			this.several = several;
		}
	}

	/** Rows shown at first and added per "Show more": some hold hundreds of items. */
	static final int ROWS = 50;
	private final HoldingTotal total = new HoldingTotal();
	private final PeriodBar parts = new PeriodBar("Show", this::showPart);
	private final ListHeading heading = new ListHeading();
	private final List<Group> groups = new ArrayList<>();
	private final WrapText nothing = WrapText.small("", Theme.DETAIL);
	private final ProfitSkeleton skeleton = ProfitSkeleton.plain("Reading your trades…", 12);
	private final Stack missing = Ui.card(Theme.CARD, null, 6, 6);
	private final Txt missingTitle = Txt.regular("", Theme.TEXT);
	private final WrapText missingNote = WrapText.small("", Theme.DETAIL);
	private final Stack found = new Stack(Theme.GAP);
	private final HoldingDetail detail;

	private HoldingsSnapshot snapshot = HoldingsSnapshot.NOT_READY;
	private Part part = Part.ALL;
	private HoldingSort sort = HoldingSort.BIGGEST;
	/** The key of the opened row, or null. */
	private String opened;
	/** Where the keyboard goes with the next figures: what was moved, in its new place. */
	private HoldingRow follow;
	/** Open the row of this item with the next figures (it was pressed on the item's page), or 0. */
	private int find;

	public HoldingsScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		BackHeader header = new BackHeader("Holdings", nav::back);
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);
		detail = new HoldingDetail(ctl, new HoldingDetail.Edits()
		{
			@Override
			public void open(HoldingRow r)
			{
				nav.openItem(r.getItemId(), r.getItemName());
			}

			@Override
			public void move(HoldingRow r, MoveTarget to, long qty, boolean future)
			{
				leave(r.toBuilder().type(to).build());
				ctl.act(() -> ctl.sources().getActions().move(ctl.scope(), r.getKey(), to, qty, future));
			}

			@Override
			public void gone(HoldingRow r, long qty, WriteoffMode mode)
			{
				leave(r);
				ctl.act(() -> ctl.sources().getActions().markGone(ctl.scope(), r.getKey(), qty, mode));
			}
		});
		for (Part p : Part.values())
		{
			parts.add(p.name(), p.label);
		}
		for (HoldingSort s : HoldingSort.values())
		{
			heading.order(s.label, () ->
			{
				sort = s;
				rebind();
			});
		}
		for (MoveTarget t : Arrays.asList(MoveTarget.FLIP, MoveTarget.INVEST, MoveTarget.KEPT))
		{
			groups.add(new Group(t));
		}
		missing.add(missingTitle);
		missing.add(missingNote);
		found.with(parts, total);
		Stack list = new Stack(0).with(heading);
		groups.forEach(list::add);
		found.add(list.with(nothing));
		body.with(skeleton, missing, found);
		show(skeleton);
		bindEscape();
	}

	/** Escape closes what was opened last; with nothing open it is the panel's. */
	private void bindEscape()
	{
		getInputMap(WHEN_ANCESTOR_OF_FOCUSED_COMPONENT).put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "holding-close");
		getActionMap().put("holding-close", new AbstractAction()
		{
			@Override
			public boolean isEnabled()
			{
				return opened != null;
			}

			@Override
			public void actionPerformed(ActionEvent e)
			{
				if (!detail.cancel())
				{
					toggle(opened);
				}
			}
		});
	}

	private void show(Component shown)
	{
		for (Component c : body.getComponents())
		{
			c.setVisible(c == shown);
		}
	}

	/** Coming here from another page: everything is listed, with the row of an item open when it was asked for. */
	void opened(int itemId)
	{
		part = Part.ALL;
		opened = null;
		find = itemId;
		groups.forEach(g -> g.shown = ROWS);
		scrollTop();
	}

	@Override
	public void refresh()
	{
		long now = ctl.sources().now();
		ctl.load("holdings", () -> ctl.sources().getLedger().holdings(ctl.scope(), now), this::bind);
	}

	private void rebind()
	{
		groups.forEach(g -> g.shown = ROWS);
		bind(snapshot);
	}

	void bind(HoldingsSnapshot s)
	{
		snapshot = s;
		if (!s.isReady())
		{
			AccountRef a = ctl.scopedAccount();
			missingTitle.text(a == null ? "No figures yet" : "No figures for " + a.getDisplayName() + " yet");
			missingNote.rich(a == null || a.getNote() == null ? "Your history is being set up." : a.getNote() + ".");
			show(missing);
			return;
		}
		if (s.getRows().isEmpty())
		{
			missingTitle.text("Nothing in stock");
			missingNote.rich("What you buy shows here until you sell it.");
			show(missing);
			return;
		}
		if (find != 0)
		{
			opened = s.getRows().stream().filter(r -> r.getItemId() == find)
				.min(Comparator.comparing(HoldingRow::getType)).map(HoldingRow::getKey).orElse(null);
		}
		if (s.getRows().stream().noneMatch(r -> r.getKey().equals(opened)))
		{
			opened = null;
		}
		long now = ctl.sources().now();
		HoldingsSnapshot shown = HoldingsSnapshot.of(s.getRows().stream().filter(part.has).collect(Collectors.toList()));
		total.set(HoldingText.total(shown, part == Part.KEPT ? MoveTarget.KEPT : null, now));
		parts.show(part.name(), null);
		boolean first = true;
		for (Group g : groups)
		{
			// the first group's heading is the line with the order
			boolean any = g.bind(shown, now, part.several && !first);
			if (any && first)
			{
				heading.show(sort.label, part.several ? g.of.label : null, part.several ? shown.count(g.of) : shown.getRows().size());
			}
			first &= !any;
		}
		heading.setVisible(!first);
		nothing.setVisible(first);
		nothing.rich(part.none);
		show(found);
		body.revalidate();
		reveal();
	}

	/** Goes to the row that was asked for or moved. */
	private void reveal()
	{
		String key = find != 0 ? opened : follow == null ? null : snapshot.getRows().stream()
			.filter(r -> r.getItemId() == follow.getItemId() && r.getType() == follow.getType() && r.getAccountId().equals(follow.getAccountId()))
			.map(HoldingRow::getKey).findFirst().orElse(null);
		boolean focus = follow != null;
		find = 0;
		follow = null;
		Held h = key == null ? null : view(key);
		if (h != null)
		{
			// the rows have no place yet
			SwingUtilities.invokeLater(() -> h.scrollRectToVisible(new Rectangle(0, 0, h.getWidth(), h.getHeight())));
			if (focus)
			{
				h.line.requestFocusInWindow();
			}
		}
		else if (focus)
		{
			heading.order().requestFocusInWindow();
		}
	}

	/** An edit was sent: its row closes, and the keyboard follows what was changed if it was here. */
	private void leave(HoldingRow to)
	{
		Component c = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
		follow = c != null && SwingUtilities.isDescendingFrom(c, this) ? to : null;
		opened = null;
		bind(snapshot, follow);
	}

	/** Shows the figures at hand again; the ones after the edit are on their way. */
	private void bind(HoldingsSnapshot s, HoldingRow keep)
	{
		follow = null;
		bind(s);
		follow = keep;
	}

	private void showPart(String key)
	{
		part = Part.valueOf(key);
		rebind();
		scrollTop();
	}

	void toggle(String key)
	{
		Held h = view(key);
		Component focus = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
		if (h != null && focus != null && SwingUtilities.isDescendingFrom(focus, detail))
		{
			// the detail goes away with it
			h.line.requestFocusInWindow();
		}
		opened = key.equals(opened) ? null : key;
		bind(snapshot);
		if (h != null && opened != null)
		{
			SwingUtilities.invokeLater(() -> h.scrollRectToVisible(new Rectangle(0, 0, h.getWidth(), h.getHeight())));
		}
	}

	/** A row, with the detail under it while it is the opened one. */
	private final class Held extends Stack
	{
		private final ItemLine line = new ItemLine(ctl.sources().getIcons());
		private String key;

		Held()
		{
			super(0);
			add(line);
			line.onPress(() -> toggle(key));
		}

		void bind(HoldingRow r, long now)
		{
			key = r.getKey();
			boolean open = key.equals(opened);
			line.set(HoldingText.line(r, now, ctl.scope().isAll(), open));
			if (open)
			{
				detail.bind(r);
				if (detail.getParent() != this)
				{
					add(detail);
				}
			}
			else if (detail.getParent() == this)
			{
				remove(detail);
			}
		}
	}

	/** The rows of one type. */
	private final class Group extends Stack
	{
		private final MoveTarget of;
		private final GroupHeader head;
		private final Stack named = new Stack(0);
		private final Stack list = new Stack(1);
		private final KeyedList<String, HoldingRow, Held> rows;
		private final FlatButton more = FlatButton.link("", this::showMore);
		private int shown = ROWS;
		private long now;

		Group(MoveTarget of)
		{
			super(3);
			this.of = of;
			rows = new KeyedList<>(list, HoldingRow::getKey, r -> new Held(), (h, r) -> h.bind(r, now));
			head = new GroupHeader(null, of.label, Theme.TEXT).air(8);
			// in line with the first heading
			named.setBorder(new EmptyBorder(0, 2, 0, 0));
			named.add(head);
			more.setFont(Theme.small());
			more.setPreferredSize(new Dimension(0, 24));
			with(named, list, more);
		}

		private void showMore()
		{
			shown += ROWS;
			HoldingsScreen.this.bind(snapshot);
		}

		/** @return whether there is anything of it */
		boolean bind(HoldingsSnapshot s, long now, boolean named)
		{
			this.now = now;
			List<HoldingRow> all = s.getRows().stream().filter(r -> r.getType() == of).sorted(sort.order).collect(Collectors.toList());
			int at = 0;
			while (at < all.size() && !all.get(at).getKey().equals(opened))
			{
				at++;
			}
			while (find != 0 && at < all.size() && at >= shown)
			{
				shown += ROWS;
			}
			int n = Math.min(shown, all.size());
			rows.update(all.subList(0, n));
			more.setVisible(all.size() > n);
			more.setText("Show " + UiFormat.exact(Math.min(ROWS, all.size() - n)) + " more (" + UiFormat.exact(all.size() - n) + " left)");
			head.count(all.size()).caption(of == MoveTarget.KEPT ? "not counted" : null, 0);
			this.named.setVisible(named);
			setVisible(!all.isEmpty());
			return !all.isEmpty();
		}
	}

	private Held view(String key)
	{
		return groups.stream().map(g -> g.rows.get(key)).filter(Objects::nonNull).findFirst().orElse(null);
	}

	// ---- test hooks ---------------------------------------------------------------------------------------------------

	HoldingTotal total()
	{
		return total;
	}

	PeriodBar parts()
	{
		return parts;
	}

	ListHeading heading()
	{
		return heading;
	}

	HoldingDetail detail()
	{
		return detail;
	}

	String openedKey()
	{
		return opened;
	}

	/** The rows on screen, top to bottom. */
	List<ItemLine> lines()
	{
		List<ItemLine> out = new ArrayList<>();
		groups.forEach(g -> g.rows.components().forEach(h -> out.add(h.line)));
		return out;
	}

	ItemLine line(String key)
	{
		Held h = view(key);
		return h == null ? null : h.line;
	}

	/** Before -> after lines of a preview, shared with the Unresolved detail and the swap page. */
	static void showPreview(Stack target, ChangePreview p)
	{
		target.removeAll();
		for (ChangePreview.Line l : p.getLines())
		{
			List<Seg> value = new ArrayList<>();
			// before -> after are levels, not gains: plain text, the changed value bold (no money colour on a level)
			boolean changed = l.getBefore() != null && !l.getBefore().equals(l.getAfter());
			if (l.getBefore() != null)
			{
				value.add(Seg.of(l.getBefore(), Theme.DIM));
				value.add(Seg.of(" -> ", Theme.DIM));
			}
			value.add(changed ? Seg.of(l.getAfter(), Theme.VALUE, Theme.bold()) : Seg.of(l.getAfter(), l.getBefore() == null ? Theme.LIGHT : Theme.VALUE));
			target.add(Ui.kv(Txt.small(l.getLabel(), Theme.LABEL), new Txt().right().segs(value)));
		}
		target.revalidate();
		target.repaint();
	}
}
