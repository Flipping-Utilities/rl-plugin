package com.flippingutilities.v2.ui;

import com.flippingutilities.v2.model.WriteoffMode;
import com.flippingutilities.v2.ui.components.BackHeader;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.ItemRow;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.RadioCard;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.TagRow;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.ChangePreview;
import com.flippingutilities.v2.ui.model.HoldingBuy;
import com.flippingutilities.v2.ui.model.HoldingRow;
import com.flippingutilities.v2.ui.model.HoldingsSnapshot;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import javax.swing.JCheckBox;
import javax.swing.JPanel;
import javax.swing.border.CompoundBorder;
import javax.swing.border.EmptyBorder;
import javax.swing.border.MatteBorder;

/**
 * Holdings view (mockup 09-B/C): totals at cost / worth now after tax / if sold now, type chips, groups by type with
 * a long-held flag. An opened holding shows its buys, break-even, wiki sell and the usual holding time, with Sell… /
 * Open item / Move to… / Mark as gone. Every action shows its effect first and ends with an Undo toast.
 */
public class HoldingsScreen extends Screen
{
	static final String ALL = "ALL";
	static final String LONG = "LONG";

	private final BackHeader header;
	private final Txt atCost = Txt.small("", Theme.TEXT).right();
	private final Txt worth = Txt.small("", Theme.TEXT).right();
	private final Txt ifSold = Txt.small("", Theme.TEXT).right();
	private final ChipBar<String> types = new ChipBar<>();
	private final MenuButton sort = new MenuButton("Sort: value");
	/** The Move to… sub-view (replaces the list while open, with a back arrow), and the holding it moves. */
	private final Stack moveHost = new Stack(Theme.GAP);
	private HoldingView moving;
	private final Map<MoveTarget, Group> groups = new EnumMap<>(MoveTarget.class);
	private final WrapText keptNote = WrapText.small("Kept = items you use. They're not flip stock and only change profit if you sell them.", Theme.DIM);
	private final WrapText empty = WrapText.small("Nothing held right now. What you buy and haven't sold yet shows up here, "
		+ "as Flip stock, Investments (held long term) or Kept (items you use).", Theme.DIM);
	private final Set<String> expanded = new HashSet<>();
	private String sortBy = "value";
	private HoldingsSnapshot snapshot = HoldingsSnapshot.EMPTY;

	public HoldingsScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		header = new BackHeader("Holdings", () ->
		{
			if (moving != null)
			{
				closeMove();
			}
			else
			{
				nav.back();
			}
		});
		header.setBorder(new EmptyBorder(4, Theme.PAD, 0, Theme.PAD));
		add(header, BorderLayout.NORTH);

		Stack totals = Ui.card(Theme.CARD, null, 5, 6);
		totals.add(Ui.kv(Txt.small("At cost", Theme.LABEL), atCost));
		totals.add(Ui.kv(Txt.small("Worth now (after tax)", Theme.LABEL), worth));
		totals.add(Ui.kv(Txt.small("If sold now", Theme.LABEL), ifSold));
		totals.setToolTipText("Flip stock and Investments, valued at the wiki price after tax. Kept isn't counted");
		body.add(totals);

		// every filter in one chip row (Long-held is a filter too); the dropdown below only sorts
		types.add(ALL, "All").add(MoveTarget.FLIP.name(), "Flip").add(MoveTarget.INVEST.name(), "Invest").add(MoveTarget.KEPT.name(), "Kept")
			.add(LONG, "Long");
		types.fill(true);
		types.setToolTipText("Long: held much longer than you usually hold that item");
		types.onSelect(k ->
		{
			boolean longOnly = LONG.equals(k);
			ctl.state().setHoldingsType(ALL.equals(k) || longOnly ? null : k);
			ctl.state().setLongHeldOnly(longOnly);
			ctl.save();
			bind(snapshot);
		});
		body.add(types);

		for (String s : Arrays.asList("value", "gain", "age", "name"))
		{
			sort.option("Sort: " + s, () ->
			{
				sortBy = s;
				sort.setText("Sort: " + s);
				bind(snapshot);
			});
		}
		body.add(sort);

		for (MoveTarget t : Arrays.asList(MoveTarget.FLIP, MoveTarget.INVEST, MoveTarget.KEPT))
		{
			Group g = new Group(t);
			groups.put(t, g);
			body.add(g);
		}
		body.add(keptNote);
		body.add(empty);
		empty.setVisible(false);
		body.add(moveHost);
		moveHost.setVisible(false);
	}

	/** Shows the Move to… sub-view for one holding: the list hides, the header's back arrow returns to it. */
	private void openMoveView(HoldingView v, javax.swing.JComponent panel)
	{
		moving = v;
		moveHost.removeAll();
		moveHost.add(panel);
		for (java.awt.Component c : body.getComponents())
		{
			c.setVisible(c == moveHost);
		}
		moveHost.setVisible(true);
		header.setTitle("Move " + v.row.getItemName());
		header.setRight(null);
		scrollTop();
		body.revalidate();
		body.repaint();
	}

	void closeMove()
	{
		moving = null;
		moveHost.removeAll();
		moveHost.setVisible(false);
		header.setTitle("Holdings");
		for (java.awt.Component c : body.getComponents())
		{
			c.setVisible(c != moveHost);
		}
		bind(snapshot);
	}

	boolean isMoving()
	{
		return moving != null;
	}

	@Override
	public void refresh()
	{
		long now = ctl.sources().now();
		ctl.load("holdings", () -> ctl.sources().getLedger().holdings(ctl.scope(), now), this::bind);
	}

	void bind(HoldingsSnapshot s)
	{
		snapshot = s;
		if (moving != null)
		{
			if (s.getRows().stream().noneMatch(r -> r.getKey().equals(moving.row.getKey())))
			{
				closeMove();
			}
			return;
		}
		header.setRight(UiFormat.plural(s.count(null), "item", "items"));
		atCost.text(UiFormat.price(s.atCost()));
		worth.text(UiFormat.price(s.worthNow()));
		ifSold.text(UiFormat.signedGp(s.ifSoldNow()), Theme.profit(s.ifSoldNow()));
		types.relabel(ALL, "All " + s.count(null));
		types.relabel(MoveTarget.FLIP.name(), "Flip " + s.count(MoveTarget.FLIP));
		types.relabel(MoveTarget.INVEST.name(), "Invest " + s.count(MoveTarget.INVEST));
		types.relabel(MoveTarget.KEPT.name(), "Kept " + s.count(MoveTarget.KEPT));
		types.relabel(LONG, "Long " + s.longHeldCount());
		boolean longOnly = ctl.state().isLongHeldOnly();
		MoveTarget only = longOnly ? null : ctl.state().holdingsType();
		types.setSelected(longOnly ? LONG : only == null ? ALL : only.name());
		Comparator<HoldingRow> order = order();
		boolean any = false;
		for (Map.Entry<MoveTarget, Group> e : groups.entrySet())
		{
			List<HoldingRow> rows = s.getRows().stream()
				.filter(r -> r.getType() == e.getKey())
				.filter(r -> !longOnly || r.isLongHeld())
				.sorted(order)
				.collect(Collectors.toList());
			boolean show = (only == null || only == e.getKey()) && !rows.isEmpty();
			e.getValue().bind(rows, s, show);
			any |= show;
		}
		keptNote.setVisible(groups.get(MoveTarget.KEPT).isVisible());
		empty.setVisible(!any);
		empty.rich(s.getRows().isEmpty() ? empty.plainText() : "Nothing matches these filters.");
		if (s.getRows().isEmpty())
		{
			empty.rich("Nothing held right now. What you buy and haven't sold yet shows up here, "
				+ "as Flip stock, Investments (held long term) or Kept (items you use).");
		}
		body.revalidate();
	}

	private Comparator<HoldingRow> order()
	{
		Comparator<HoldingRow> c;
		switch (sortBy)
		{
			case "gain":
				c = Comparator.comparingLong((HoldingRow r) -> r.gain() == null ? Long.MIN_VALUE : r.gain()).reversed();
				break;
			case "age":
				c = Comparator.comparingLong(HoldingRow::getHeldSinceMs);
				break;
			case "name":
				c = Comparator.comparing(HoldingRow::getItemName);
				break;
			default:
				c = Comparator.comparingLong((HoldingRow r) -> r.getWorthNow() == null ? r.getCostTotal() : r.getWorthNow()).reversed();
		}
		return c.thenComparing(HoldingRow::getKey);
	}

	Group group(MoveTarget t)
	{
		return groups.get(t);
	}

	ChipBar<String> typeChips()
	{
		return types;
	}

	String totalsText()
	{
		return atCost.plainText() + " | " + worth.plainText() + " | " + ifSold.plainText();
	}

	/** Open a holding in place, as a click on its row does (tests, renders). */
	void expand(String key)
	{
		expanded.add(key);
		HoldingView v = view(key);
		if (v != null)
		{
			v.detail.setVisible(true);
			v.revalidate();
		}
	}

	boolean isExpanded(String key)
	{
		return expanded.contains(key);
	}

	/** Open the Move to… panel of an expanded holding (renders). */
	void showMove(String key)
	{
		expand(key);
		HoldingView v = view(key);
		if (v != null)
		{
			v.openMove();
		}
	}

	HoldingView view(String key)
	{
		for (Group g : groups.values())
		{
			HoldingView v = g.list.get(key);
			if (v != null)
			{
				return v;
			}
		}
		return null;
	}

	/** One type's group: a header line and its rows. */
	final class Group extends Stack
	{
		final MoveTarget type;
		final Txt title = Txt.regular("", Theme.LIGHT);
		final Txt total = Txt.small("", Theme.DIM);
		final Stack rows = new Stack(Theme.GAP);
		final KeyedList<String, HoldingRow, HoldingView> list;

		Group(MoveTarget type)
		{
			super(Theme.GAP);
			this.type = type;
			title.text(type.label);
			JPanel head = Ui.row(title, total, null, 6);
			head.setBorder(new EmptyBorder(4, 0, 0, 0));
			add(head);
			add(rows);
			list = new KeyedList<>(rows, HoldingRow::getKey, r -> new HoldingView(), HoldingView::bind);
		}

		void bind(List<HoldingRow> items, HoldingsSnapshot s, boolean show)
		{
			setVisible(show);
			if (type == MoveTarget.KEPT)
			{
				total.text("not counted in totals");
			}
			else
			{
				Long gain = s.ifSoldNow(type);
				total.segs(Seg.of(UiFormat.gp(s.atCost(type)), Theme.DIM), Seg.of(UiFormat.DOT, Theme.DIM),
					Seg.of(UiFormat.signedGp(gain), Theme.profit(gain)));
			}
			list.update(items);
		}
	}

	/** A holding row that opens in place to its buys and actions. */
	final class HoldingView extends Stack
	{
		final ItemRow head = new ItemRow(ctl.sources().getIcons()).rightWidth(52);
		final Stack detail = new Stack(2, Theme.CARD_EXPANDED);
		private final Stack buys = new Stack(2);
		private final Txt breakEven = Txt.small("", Theme.TEXT).right();
		private final Txt wikiSell = Txt.small("", Theme.TEXT).right();
		private final Txt usualLabel = Txt.small("", Theme.LABEL);
		private final Txt usual = Txt.small("", Theme.TEXT).right();
		private final Stack sellPanel = Ui.card(Theme.CARD, Theme.RULE, 4, 6);
		private final WrapText sellText = WrapText.small("", Theme.LIGHT);
		private final Stack movePanel = new Stack(Theme.GAP);
		private final WrapText moveFrom = WrapText.small("", Theme.LIGHT);
		private final Stack moveOptions = new Stack(2);
		private final Txt qtyText = Txt.small("", Theme.LIGHT);
		private final JCheckBox future = new JCheckBox();
		private final Stack movePreview = new Stack(1);
		private final Stack gonePanel = Ui.card(Theme.INFO_BG, Theme.INFO_EDGE, 4, 6);
		private final WrapText goneText = WrapText.small("", Theme.TEXT);
		private final FlatButton goneLoss = new FlatButton("Count as a loss", FlatButton.Style.WARN);
		private final JPanel actionButtons;
		/** Disabled (outlined, faint) until a destination is picked: a primary is never live before a valid choice. */
		private final FlatButton moveApply = FlatButton.primary("Apply", this::applyMove);
		private HoldingRow row;
		private MoveTarget moveTo;
		private long moveQty;

		HoldingView()
		{
			super(0);
			add(head);
			add(detail);
			detail.setBorder(new CompoundBorder(new MatteBorder(0, 2, 0, 0, Theme.SELECT), new EmptyBorder(4, 6, 6, 6)));
			detail.add(Txt.small("Bought in", Theme.LABEL));
			detail.add(buys);
			detail.add(Ui.kv(Txt.small("Break-even sell", Theme.LABEL), breakEven));
			detail.add(Ui.kv(Txt.small("Wiki sell now", Theme.LABEL), wikiSell));
			detail.add(Ui.kv(usualLabel, usual));
			detail.add(Ui.spacer(2));
			JPanel grid = new JPanel(new GridLayout(2, 2, 4, 4));
			grid.setOpaque(false);
			grid.add(FlatButton.normal("Sell…", () -> toggle(sellPanel)));
			grid.add(FlatButton.normal("Open item", () -> nav.openItem(row.getItemId(), row.getItemName())));
			grid.add(FlatButton.normal("Move to…", this::openMove));
			grid.add(FlatButton.normal("Mark as gone", () -> toggle(gonePanel)));
			actionButtons = grid;
			detail.add(grid);

			sellPanel.add(sellText);
			detail.add(sellPanel);

			movePanel.add(moveFrom);
			movePanel.add(new com.flippingutilities.v2.ui.components.SectionHeader("Move to"));
			movePanel.add(moveOptions);
			JPanel qty = Ui.row(Txt.small("Quantity:", Theme.LIGHT), qtyText, null, 4);
			FlatButton minus = FlatButton.normal("-", () -> setQty(moveQty - 1));
			FlatButton plus = FlatButton.normal("+", () -> setQty(moveQty + 1));
			minus.setPreferredSize(new Dimension(22, 20));
			plus.setPreferredSize(new Dimension(22, 20));
			JPanel steppers = new JPanel(new GridLayout(1, 2, 2, 0));
			steppers.setOpaque(false);
			steppers.add(minus);
			steppers.add(plus);
			qty.add(steppers, BorderLayout.EAST);
			movePanel.add(qty);
			Ui.check(future);
			future.setForeground(Theme.LIGHT);
			movePanel.add(future);
			movePanel.add(new com.flippingutilities.v2.ui.components.SectionHeader("What changes"));
			movePanel.add(movePreview);
			moveApply.setToolTipText("Pick where it belongs first");
			movePanel.add(Ui.buttons(moveApply, FlatButton.ghost("Cancel", HoldingsScreen.this::closeMove)));

			gonePanel.add(goneText);
			goneLoss.onClick(() -> gone(WriteoffMode.LOSS));
			gonePanel.add(Ui.buttons(goneLoss, FlatButton.normal("Just close it", () -> gone(WriteoffMode.CLOSE))));
			detail.add(gonePanel);

			head.onClick(() ->
			{
				if (!expanded.remove(row.getKey()))
				{
					expanded.add(row.getKey());
				}
				detail.setVisible(expanded.contains(row.getKey()));
				revalidate();
			});
			detail.setVisible(false);
			toggle(null);
		}

		void bind(HoldingRow r)
		{
			this.row = r;
			long now = ctl.sources().now();
			head.setItem(r.getItemId());
			head.setStripe(Theme.type(r.getType()));
			head.setName(Collections.singletonList(Seg.of(r.getItemName(), Theme.TEXT)));
			List<Seg> sub = new ArrayList<>();
			sub.add(Seg.of(UiFormat.qty(r.getQty()) + " @ " + UiFormat.price(r.avgCost()) + UiFormat.DOT + UiFormat.duration(now - r.getHeldSinceMs()), Theme.DIM));
			if (r.isLongHeld())
			{
				sub.add(Seg.of(UiFormat.DOT + "long-held", Theme.WARN));
			}
			if (ctl.scope().isAll() && r.getAccountName() != null)
			{
				sub.add(Seg.of(UiFormat.DOT + r.getAccountName(), Theme.DIM));
			}
			head.setSub(sub);
			Long gain = r.gain();
			head.setRight(Collections.singletonList(Seg.of(UiFormat.gp(r.getWorthNow() == null ? r.getCostTotal() : r.getWorthNow()), Theme.TEXT)),
				Collections.singletonList(Seg.of(UiFormat.signedGp(gain), Theme.profit(gain))));
			head.setEdge(expanded.contains(r.getKey()) ? Theme.SELECT : null);
			head.setToolTipText(r.isLongHeld() ? "Held much longer than you usually hold this item" : null);

			List<HoldingBuy> list = r.getBuys();
			while (buys.getComponentCount() > list.size())
			{
				buys.remove(buys.getComponentCount() - 1);
			}
			for (int i = 0; i < list.size(); i++)
			{
				if (i >= buys.getComponentCount())
				{
					buys.add(new TagRow());
				}
				HoldingBuy b = list.get(i);
				TagRow t = (TagRow) buys.getComponent(i);
				t.setRowBackground(Theme.CARD_EXPANDED);
				t.set(b.getKind().tag, Theme.kind(b.getKind()),
					Collections.singletonList(Seg.of(UiFormat.qty(b.getQty()) + UiFormat.DOT + UiFormat.shortDay(b.getAtMs(), ctl.sources().zone()), Theme.TEXT)),
					Collections.singletonList(Seg.of(UiFormat.price(b.getUnitCost()) + " ea", Theme.TEXT)), Collections.emptyList());
			}
			breakEven.text(UiFormat.price(r.getBreakEven()));
			wikiSell.text(UiFormat.price(r.getWikiSell()));
			usualLabel.text("Your usual hold time");
			usual.text(UiFormat.approxDuration(r.getUsualHoldMs()));
			sellText.rich("Sell at break-even " + UiFormat.price(r.getBreakEven()) + " or the wiki price " + UiFormat.price(r.getWikiSell())
				+ ". On the GE offer screen, the Break-even and Wiki buttons set these prices.");
			goneText.segs(goneSegs(r));
			goneLoss.setText("Count as a loss (" + UiFormat.signedGp(-r.getCostTotal()) + ")");
			future.setText("Same for future ones");
			future.setToolTipText("Future " + pluralName(r) + " you buy go here too");
			SidebarActions a = ctl.sources().getActions();
			actionButtons.getComponent(2).setVisible(a.supports(SidebarActions.Kind.MOVE));
			actionButtons.getComponent(3).setVisible(a.supports(SidebarActions.Kind.MARK_GONE));
			boolean open = expanded.contains(r.getKey());
			if (detail.isVisible() != open)
			{
				detail.setVisible(open);
				revalidate();
			}
		}

		private List<Seg> goneSegs(HoldingRow r)
		{
			return Arrays.asList(Seg.of("Mark as gone", java.awt.Color.WHITE, Theme.regular()), Seg.of(" asks: ", Theme.TEXT),
				Seg.of("count as a loss", java.awt.Color.WHITE), Seg.of(" (" + UiFormat.signedGp(-r.getCostTotal()) + ") or ", Theme.TEXT),
				Seg.of("just close it", java.awt.Color.WHITE), Seg.of(" (no profit change). Dropped, died, lost to a scam…", Theme.TEXT));
		}

		private void toggle(Stack panel)
		{
			for (Stack p : Arrays.asList(sellPanel, gonePanel))
			{
				p.setVisible(p == panel && !p.isVisible());
			}
			revalidate();
		}

		private void openMove()
		{
			moveOptions.removeAll();
			moveTo = null;
			moveApply.setEnabled(false);
			moveApply.setToolTipText("Pick where it belongs first");
			for (MoveTarget t : MoveTarget.values())
			{
				if (t == row.getType())
				{
					continue;
				}
				// a radio row per target (dot + outline when chosen), like the Unresolved choices and the wizard
				Stack text = new Stack(1);
				text.add(Txt.regular(t.label, Theme.TEXT));
				text.add(WrapText.small(t.hint, Theme.LIGHT));
				RadioCard option = new RadioCard(text, () -> moveTo == t, () ->
				{
					moveTo = t;
					moveApply.setEnabled(true);
					moveApply.setToolTipText(null);
					moveOptions.repaint();
					loadPreview();
				});
				option.setToolTipText("Move to " + t.label);
				moveOptions.add(option);
			}
			moveFrom.rich("Now in " + row.getType().label + ": " + UiFormat.qty(row.getQty()) + " @ " + UiFormat.price(row.avgCost())
				+ ". Undo takes a move back.");
			setQty(row.getQty());
			movePreview.removeAll();
			movePreview.add(WrapText.small("Pick a place above to see what changes.", Theme.DIM));
			toggle(null);
			movePanel.setVisible(true);
			openMoveView(this, movePanel);
		}

		private void setQty(long q)
		{
			moveQty = Math.max(1, Math.min(row.getQty(), q));
			qtyText.text(UiFormat.qty(moveQty) + " of " + UiFormat.qty(row.getQty()));
			loadPreview();
		}

		private void loadPreview()
		{
			if (moveTo == null)
			{
				return;
			}
			HoldingRow r = row;
			MoveTarget t = moveTo;
			long q = moveQty;
			ctl.load("movePreview", () -> ctl.sources().getActions().previewMove(ctl.scope(), r.getKey(), t, q), p -> showPreview(movePreview, p));
		}

		private void applyMove()
		{
			if (moveTo == null)
			{
				nav.say("Pick where to move it first");
				return;
			}
			HoldingRow r = row;
			MoveTarget t = moveTo;
			long q = moveQty;
			boolean f = future.isSelected();
			expanded.remove(r.getKey());
			closeMove();
			ctl.act(() -> ctl.sources().getActions().move(ctl.scope(), r.getKey(), t, q, f));
		}

		private void gone(WriteoffMode mode)
		{
			HoldingRow r = row;
			expanded.remove(r.getKey());
			ctl.act(() -> ctl.sources().getActions().markGone(ctl.scope(), r.getKey(), r.getQty(), mode));
		}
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

	/** "Armadyl godswords": the item's own casing (names are proper nouns in the UI). */
	static String pluralName(HoldingRow r)
	{
		String n = r.getItemName();
		return n.endsWith("s") || n.endsWith(")") ? n : n + "s";
	}

	static String plural(HoldingRow r)
	{
		String n = r.getItemName().toLowerCase(java.util.Locale.ROOT);
		return n.endsWith("s") || n.endsWith(")") ? n : n + "s";
	}
}
