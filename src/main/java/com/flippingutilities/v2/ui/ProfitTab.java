package com.flippingutilities.v2.ui;

import com.flippingutilities.ui.uiutilities.DateRangePicker;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.ItemRow;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.StackedBars;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Tile;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.ProfitRow;
import com.flippingutilities.v2.ui.model.ProfitSnapshot;
import com.flippingutilities.v2.ui.model.ProfitSort;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.BorderLayout;
import java.awt.GridLayout;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;
import javax.swing.JMenuItem;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;

/**
 * Profit tab (mockups 07-B, 09-A): Holding and Unresolved tiles (hidden until data produces them), period chips
 * (calendar, rolling, custom), the profit summary, stacked daily bars, and the item list by item or by recipe.
 * "Reset session" and "Hide history before…" replace the old trash icon; nothing is ever deleted from here.
 */
public class ProfitTab extends Screen
{
	static final String MORE = "MORE";
	// Session sits in "More" (the Trade tab shows it on top), so the row fits 225 px with a worded "More" chip
	static final List<Period.Kind> CHIPS = Arrays.asList(Period.Kind.TODAY, Period.Kind.THIS_WEEK,
		Period.Kind.LAST_30D, Period.Kind.ALL);
	static final List<Period.Kind> EXTRA = Arrays.asList(Period.Kind.SESSION, Period.Kind.THIS_MONTH, Period.Kind.THIS_YEAR, Period.Kind.LAST_7D);
	/** Item rows shown at first and added per "Show more": "All time" for a heavy flipper is thousands of items. */
	static final int ROWS = 50;

	private final JPanel tiles = new JPanel(new GridLayout(1, 2, 4, 0));
	private final Tile holding = new Tile("Holding");
	private final Tile unresolved = new Tile("Unresolved");
	private final ChipBar<String> chips = new ChipBar<>();
	private final Stack summary = Ui.card(Theme.CARD, null, 5, 6);
	private final Txt summaryLabel = Txt.small("", Theme.LIGHT);
	private final Txt summaryValue = new Txt(Theme.bold(), Theme.TEXT).reserve("+999.9M").right();
	private final Txt summarySub = Txt.small("", Theme.DIM);
	private final JPanel hiddenRow;
	private final Txt hiddenText = Txt.small("", Theme.INFO);
	private final StackedBars bars = new StackedBars();
	private final MenuButton sort = new MenuButton(ProfitSort.PROFIT.label);
	private final MenuButton grouping = new MenuButton("By item");
	private final Stack list = new Stack(Theme.GAP);
	private final WrapText listEmpty = WrapText.small("", Theme.DIM);
	/** First run: a greyed preview of what fills in (tiles, a week of bars, item rows) and how to get there. */
	private final Stack fresh = new Stack(Theme.GAP);
	private final KeyedList<String, ProfitRow, ItemRow> rows;
	private final FlatButton showMore = FlatButton.link("", this::showMore);
	private ProfitSnapshot snapshot = ProfitSnapshot.EMPTY;
	/** The rows in the order and grouping last bound (sorted off the EDT). */
	private List<ProfitRow> sorted = Collections.emptyList();
	private int shown = ROWS;

	public ProfitTab(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		tiles.setOpaque(false);
		holding.onClick(nav::openHoldings);
		unresolved.onClick(nav::openUnresolved);
		body.add(tiles);

		for (Period.Kind k : CHIPS)
		{
			chips.add(k.name(), k.chip);
		}
		chips.add(MORE, "More");
		chips.fill(true);
		chips.onSelect(this::onChip);
		body.add(chips);

		summaryValue.setFont(Theme.bold());
		summary.add(Ui.row(summaryLabel, null, summaryValue, 4));
		summary.add(summarySub);
		FlatButton showAll = FlatButton.link("Show all", () -> hideBefore(null));
		showAll.setFont(Theme.small());
		hiddenRow = Ui.row(hiddenText, null, showAll, 4);
		summary.add(hiddenRow);
		body.add(summary);
		body.add(bars);

		for (ProfitSort s : ProfitSort.values())
		{
			sort.option(s.label, () ->
			{
				ctl.state().setProfitSort(s.name());
				ctl.save();
				sort.setText(s.label);
				resort();
			});
		}
		grouping.option("By item", () -> setByRecipe(false));
		grouping.option("By recipe", () -> setByRecipe(true));
		grouping.setPreferredSize(new java.awt.Dimension(86, 24));
		JPanel controls = new JPanel(new BorderLayout(4, 0));
		controls.setOpaque(false);
		controls.add(sort, BorderLayout.CENTER);
		controls.add(grouping, BorderLayout.EAST);
		body.add(controls);
		body.add(listEmpty);
		body.add(list);
		showMore.setFont(Theme.small());
		showMore.alignLeft();
		showMore.setVisible(false);
		body.add(showMore);
		body.add(fresh);
		rows = new KeyedList<>(list, ProfitRow::getKey, r -> new ItemRow(ctl.sources().getIcons()).height(28).rightWidth(56), this::bindRow);
		listEmpty.setVisible(false);
		buildFresh();
		fresh.setVisible(false);
	}

	private void buildFresh()
	{
		Stack card = Ui.card(Theme.CARD, Theme.RULE, 6, 6);
		card.add(Ui.row(Txt.small("Profit this week", Theme.LABEL), null, Txt.small(UiFormat.UNKNOWN, Theme.LABEL), 4));
		card.add(new Skeleton());
		card.add(WrapText.small("Your first sale fills this in.", Theme.TEXT));
		fresh.add(card);
		fresh.add(new com.flippingutilities.v2.ui.components.SectionHeader("How it fills in"));
		fresh.add(WrapText.small("1. Buy an item on the Grand Exchange.", Theme.LIGHT));
		fresh.add(WrapText.small("2. Sell it: the profit after tax lands here, per day, per item and per recipe.", Theme.LIGHT));
		fresh.add(WrapText.small("3. What you still hold shows under Holding, at cost.", Theme.LIGHT));
		fresh.add(FlatButton.link("See your offers on the Trade tab", () -> nav.showTab(SidebarPanel.TRADE)).alignLeft());
	}

	/** Greyed placeholder bars for the empty Profit tab: the shape of the chart, without numbers. */
	private static final class Skeleton extends javax.swing.JComponent
	{
		private static final int[] HEIGHTS = {30, 55, 20, 70, 45, 85, 60};
		private static final String[] DAYS = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};

		Skeleton()
		{
			setFont(Theme.small());
		}

		@Override
		public java.awt.Dimension getPreferredSize()
		{
			return new java.awt.Dimension(100, 60);
		}

		@Override
		protected void paintComponent(java.awt.Graphics g0)
		{
			java.awt.Graphics2D g = (java.awt.Graphics2D) g0.create();
			try
			{
				Theme.hints(g);
				int w = getWidth();
				int base = getHeight() - 14;
				double slot = (w - 8) / 7.0;
				int barW = (int) slot - 6;
				java.awt.FontMetrics fm = g.getFontMetrics();
				for (int i = 0; i < 7; i++)
				{
					int x = 4 + (int) Math.round(i * slot) + 3;
					int h = (int) Math.round((base - 4) * HEIGHTS[i] / 100.0);
					g.setColor(Theme.RULE);
					g.fillRect(x, base - h, barW, h);
					g.setColor(Theme.FAINT);
					g.drawString(DAYS[i], x + (barW - fm.stringWidth(DAYS[i])) / 2, getHeight() - 2);
				}
				g.setColor(Theme.MID);
				g.drawLine(2, base, w - 3, base);
			}
			finally
			{
				g.dispose();
			}
		}
	}

	@Override
	public void refresh()
	{
		Period period = ctl.state().period();
		long now = ctl.sources().now();
		ProfitSort order = ctl.state().profitSort();
		boolean byRecipe = ctl.state().isByRecipe();
		ctl.load("profit", () -> Shown.of(ctl.sources().getLedger().profit(ctl.scope(), period, now), order, byRecipe), this::bind);
	}

	/**
	 * Sort or grouping changed: read again, sorted on the read thread. Re-sorting the snapshot on hand instead could
	 * take the place of a newer read already queued for this key and put older numbers back on screen.
	 */
	private void resort()
	{
		shown = ROWS;
		refresh();
	}

	/** A snapshot with its item (or recipe) list sorted, built off the EDT. */
	@lombok.Value
	static class Shown
	{
		ProfitSnapshot snapshot;
		List<ProfitRow> sorted;
		ProfitSort order;
		boolean byRecipe;

		static Shown of(ProfitSnapshot s, ProfitSort order, boolean byRecipe)
		{
			List<ProfitRow> source = byRecipe ? s.getRecipes() : s.getItems();
			return new Shown(s, source.stream().sorted(order.order).collect(Collectors.toList()), order, byRecipe);
		}
	}

	/** Test hook: bind a snapshot as a load would, sorted here. */
	void bind(ProfitSnapshot s)
	{
		bind(Shown.of(s, ctl.state().profitSort(), ctl.state().isByRecipe()));
	}

	void bind(Shown shownView)
	{
		ProfitSnapshot s = shownView.getSnapshot();
		snapshot = s;
		Period p = s.getPeriod();
		boolean extra = EXTRA.contains(p.getKind()) || p.getKind() == Period.Kind.CUSTOM;
		chips.relabel(MORE, extra ? p.chip() : "More");
		chips.setSelected(extra ? MORE : p.getKind().name());

		bindTiles(s);
		boolean has = s.isHasHistory();
		fresh.setVisible(!has);
		// period chips only once there is a sale to filter: over an empty explanation they'd do nothing
		for (java.awt.Component c : new java.awt.Component[]{chips, summary, bars, list})
		{
			c.setVisible(has);
		}
		((JPanel) sort.getParent()).setVisible(has);
		if (!has)
		{
			listEmpty.setVisible(false);
			showMore.setVisible(false);
			body.revalidate();
			return;
		}
		summaryLabel.text("Profit " + p.phrase());
		summaryValue.text(UiFormat.signedGp(s.getProfit()), Theme.profit(s.getProfit()));
		List<String> parts = new ArrayList<>();
		parts.add(UiFormat.plural(s.getFlips(), "flip", "flips"));
		if (s.getRoi() != null)
		{
			parts.add("ROI " + UiFormat.percent(s.getRoi()));
		}
		if (s.getGpPerHour() != null)
		{
			parts.add(UiFormat.gp(s.getGpPerHour()) + " gp/h");
		}
		summarySub.text(String.join(UiFormat.DOT, parts));
		hiddenRow.setVisible(s.getHiddenBeforeMs() != null);
		if (s.getHiddenBeforeMs() != null)
		{
			hiddenText.text("Hiding history before " + UiFormat.day(Instant.ofEpochMilli(s.getHiddenBeforeMs()).atZone(ctl.sources().zone()).toLocalDate()));
		}
		bars.setBars(s.getBars());

		sort.setText(shownView.getOrder().label);
		boolean byRecipe = shownView.isByRecipe();
		grouping.setText(byRecipe ? "By recipe" : "By item");
		sorted = shownView.getSorted();
		listEmpty.setVisible(sorted.isEmpty());
		listEmpty.rich(byRecipe ? "No recipes " + p.phrase() + ". Items you make from parts (blowpipes, decants, sets) show up here."
			: "No sales " + p.phrase() + ".");
		bindRows();
		body.revalidate();
	}

	/** The first {@link #shown} rows, then "Show 50 more" while there are more. */
	private void bindRows()
	{
		int n = Math.min(shown, sorted.size());
		rows.update(sorted.subList(0, n));
		int left = sorted.size() - n;
		showMore.setVisible(left > 0);
		if (left > 0)
		{
			showMore.setText("Show " + UiFormat.exact(Math.min(ROWS, left)) + " more (" + UiFormat.exact(left) + " left)");
		}
	}

	private void showMore()
	{
		shown += ROWS;
		bindRows();
		body.revalidate();
		body.repaint();
	}

	private void bindTiles(ProfitSnapshot s)
	{
		List<Tile> visible = new ArrayList<>();
		if (s.isShowHolding())
		{
			visible.add(holding);
			holding.set(Collections.singletonList(Seg.of(UiFormat.gp(s.getHoldingAtCost()), Theme.TEXT)),
				Arrays.asList(Seg.of(UiFormat.signedGp(s.getHoldingIfSold()), Theme.profit(s.getHoldingIfSold())), Seg.of(" if sold", Theme.MUTED)),
				null);
			holding.setToolTipText("What you hold, at cost. Open for Flip stock, Investments and Kept");
		}
		if (s.isShowUnresolved())
		{
			visible.add(unresolved);
			boolean clear = s.getUnresolvedCount() == 0;
			// a count to review is attention (amber), never an error (red); zero is neutral
			unresolved.set(Collections.singletonList(Seg.of(UiFormat.exact(s.getUnresolvedCount()), clear ? Theme.TEXT : Theme.WARN)),
				clear ? Collections.singletonList(Seg.of("all counted", Theme.MUTED))
					: Collections.singletonList(Seg.of(UiFormat.gp(s.getUnresolvedNotCounted()) + " not counted", Theme.MUTED)),
				clear ? Theme.NEUTRAL : Theme.WARN);
			unresolved.setToolTipText(clear ? "Every sale has a known cost" : "Sales whose profit we can't know yet");
		}
		List<java.awt.Component> current = Arrays.asList(tiles.getComponents());
		if (!current.equals(visible))
		{
			tiles.removeAll();
			tiles.setLayout(new GridLayout(1, Math.max(1, visible.size()), 4, 0));
			visible.forEach(tiles::add);
			tiles.revalidate();
		}
		tiles.setVisible(!visible.isEmpty());
	}

	private void bindRow(ItemRow r, ProfitRow p)
	{
		r.setItem(p.getItemId());
		r.setName(Collections.singletonList(Seg.of(p.getName(), Theme.TEXT)));
		String count = p.isRecipe() ? "recipe · " + UiFormat.exact(p.getQty()) + " made" : UiFormat.plural(p.getFlips(), "flip", "flips");
		String sub = count + (p.getRoi() == null ? "" : UiFormat.DOT + UiFormat.percent(p.getRoi()))
			+ (p.getAccountName() == null ? "" : UiFormat.DOT + p.getAccountName());
		r.setSub(Collections.singletonList(Seg.of(sub, Theme.DIM)));
		r.setRight(Collections.singletonList(Seg.of(UiFormat.signedGp(p.getProfit()), Theme.profit(p.getProfit()))), Collections.emptyList());
		r.onClick(() -> nav.openItem(p.getItemId(), p.getName()));
	}

	private void setByRecipe(boolean byRecipe)
	{
		ctl.state().setByRecipe(byRecipe);
		ctl.save();
		grouping.setText(byRecipe ? "By recipe" : "By item");
		resort();
	}

	private void onChip(String key)
	{
		if (MORE.equals(key))
		{
			JPopupMenu menu = periodMenu();
			menu.show(chips, Math.max(0, chips.getWidth() - 100), chips.getHeight());
			chips.setSelected(snapshot.getPeriod() == null ? null : snapshot.getPeriod().getKind().name());
			return;
		}
		setPeriod(Period.of(Period.Kind.valueOf(key)));
	}

	JPopupMenu periodMenu()
	{
		JPopupMenu menu = new JPopupMenu();
		for (Period.Kind k : EXTRA)
		{
			menu.add(item(k == Period.Kind.LAST_7D ? "Last 7 days" : k.chip, () -> setPeriod(Period.of(k))));
		}
		menu.add(item("Custom range…", this::customRange));
		// the session and hide-history actions live here too, so the Profit tab has one menu, not three
		JPopupMenu history = historyMenu();
		if (history.getComponentCount() > 0)
		{
			menu.addSeparator();
			for (java.awt.Component c : history.getComponents())
			{
				menu.add(c instanceof JMenuItem ? (JMenuItem) c : new javax.swing.JPopupMenu.Separator());
			}
		}
		return menu;
	}

	/** What the period menu opens under. */
	java.awt.Component periodMenuAnchor()
	{
		return chips;
	}

	void setPeriod(Period p)
	{
		ctl.state().period(p);
		ctl.save();
		shown = ROWS;
		refresh();
	}

	private void customRange()
	{
		LocalDate today = LocalDate.now(ctl.sources().zone());
		DateRangePicker picker = new DateRangePicker(today.minusDays(6), today);
		int result = JOptionPane.showConfirmDialog(this, picker, "Custom date range", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION && picker.hasCompleteSelection())
		{
			setPeriod(Period.custom(picker.getStartDate(), picker.getEndDate()));
		}
	}

	JPopupMenu historyMenu()
	{
		JPopupMenu menu = new JPopupMenu();
		SidebarActions actions = ctl.sources().getActions();
		if (actions.supports(SidebarActions.Kind.RESET_SESSION))
		{
			menu.add(item("Reset session", () -> ctl.act(() -> actions.resetSession(ctl.scope()))));
		}
		if (actions.supports(SidebarActions.Kind.HIDE_HISTORY))
		{
			LocalDate today = LocalDate.now(ctl.sources().zone());
			menu.addSeparator();
			menu.add(item("Hide history before today", () -> hideBefore(today)));
			menu.add(item("Hide history before this week", () -> hideBefore(today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))));
			menu.add(item("Hide history before this month", () -> hideBefore(today.withDayOfMonth(1))));
			menu.add(item("Hide history before a day…", this::pickHideDay));
			if (snapshot.getHiddenBeforeMs() != null)
			{
				menu.add(item("Show all history", () -> hideBefore(null)));
			}
		}
		return menu;
	}

	private void pickHideDay()
	{
		LocalDate today = LocalDate.now(ctl.sources().zone());
		DateRangePicker picker = new DateRangePicker(today.withDayOfMonth(1), today.withDayOfMonth(1));
		int result = JOptionPane.showConfirmDialog(this, picker, "Hide history before (first day picked)", JOptionPane.OK_CANCEL_OPTION, JOptionPane.PLAIN_MESSAGE);
		if (result == JOptionPane.OK_OPTION && picker.getStartDate() != null)
		{
			hideBefore(picker.getStartDate());
		}
	}

	void hideBefore(LocalDate day)
	{
		ctl.act(() -> ctl.sources().getActions().hideHistoryBefore(ctl.scope(), day));
	}

	private static JMenuItem item(String label, Runnable r)
	{
		JMenuItem i = new JMenuItem(label);
		i.setFont(Theme.small());
		i.addActionListener(e -> r.run());
		return i;
	}

	ChipBar<String> chips()
	{
		return chips;
	}

	Tile holdingTile()
	{
		return holding;
	}

	Tile unresolvedTile()
	{
		return unresolved;
	}

	KeyedList<String, ProfitRow, ItemRow> rows()
	{
		return rows;
	}

	FlatButton showMoreButton()
	{
		return showMore;
	}

	String summaryText()
	{
		return summaryLabel.plainText() + " " + summaryValue.plainText() + " " + summarySub.plainText();
	}

	MenuButton sortButton()
	{
		return sort;
	}

	MenuButton groupingButton()
	{
		return grouping;
	}
}
