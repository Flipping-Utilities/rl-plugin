package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemMetrics;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.TimeseriesResponse;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemChartComponent;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.ui.components.ChartLegend;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.Disclosure;
import com.flippingutilities.v2.ui.components.ItemHeader;
import com.flippingutilities.v2.ui.components.MetricGrid;
import com.flippingutilities.v2.ui.components.SectionHeader;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.KeyedList;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.TagRow;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.HistoryEntry;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.InlineFix;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.MoveTarget;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.BorderLayout;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.border.EmptyBorder;
import net.runelite.client.util.LinkBrowser;

/**
 * The item page (mockup 07-C), a drill-in from anywhere, most-used first: header with the GE limit, your position,
 * the market with a chart (break-even line, your fills), your profit for a period, the all-kinds History list with
 * fixes inline on missing-buy rows, and the holdings by type, collapsed. Prices come from the wiki by default and
 * from papi only with login + consent ({@code MarketSourceSelector}).
 */
public class ItemScreen extends Screen
{
	private static final long STALE_SECONDS = 3600;

	private final ItemHeader header;
	private final Stack position = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 4, 6);
	private final Txt posLine = Txt.small("", Theme.TEXT);
	private final Txt posGain = Txt.small("", Theme.TEXT).right();
	private final Txt posSub = Txt.small("", Theme.DIM);
	private final Txt buy = Txt.small("", Theme.TEXT).right().reserve("1.402B");
	private final Txt sell = Txt.small("", Theme.TEXT).right().reserve("1.402B");
	private final Txt margin = Txt.small("", Theme.TEXT).right().reserve("+999.9K");
	private final Txt volume = Txt.small("", Theme.TEXT).right().reserve("999K/d");
	private final WrapText staleNote = WrapText.small("", Theme.WARN);
	private final Txt tax = Txt.small("", Theme.TEXT).right();
	private final Txt roi = Txt.small("", Theme.TEXT).right();
	private final Txt buyAge = Txt.small("", Theme.TEXT).right();
	private final Txt sellAge = Txt.small("", Theme.TEXT).right();
	private final ChipBar<Timestep> timesteps = new ChipBar<>();
	private final ItemChartComponent chart = new ItemChartComponent(150);
	private final Txt attribution = Txt.small("", Theme.DIM);
	private final MenuButton profitPeriod = new MenuButton("30d").compact();
	private final Txt profit = new Txt(Theme.bold(), Theme.TEXT).right().reserve("+999.9M");
	private final MenuButton filter = new MenuButton("All");
	private final Stack history = new Stack(Theme.GAP);
	private final JPanel pager;
	private final Txt pageText = Txt.small("", Theme.LIGHT);
	private final FlatButton prev = FlatButton.normal("<", () -> page(-1));
	private final FlatButton next = FlatButton.normal(">", () -> page(1));
	private final WrapText noHistory = WrapText.small("You haven't traded this item yet. Buy it on the GE and your flips, holdings and profit show up here.", Theme.DIM);
	/** Shown from opening the item until its history is read, so the page never claims "no trades" before it knows. */
	private final Txt historyLoading = Txt.small("Loading your history…", Theme.DIM);
	/**
	 * All-time counts by kind as a fixed 2-column key/value grid ("Flips 24 | Recipes 1"); a kind that needs an answer
	 * ("1 missing buy") is a full-width amber link under it, so it never pushes a count onto a line of its own.
	 */
	private final Stack historySummary = new Stack(2);
	private final JPanel historyGrid = new JPanel(new java.awt.GridLayout(0, 2, 8, 1));
	private final ChartLegend legend = new ChartLegend();
	/** Weeks (their Monday) opened by the user; weeks with something to answer start open. */
	private final java.util.Set<LocalDate> openWeeks = new java.util.HashSet<>();
	private final Stack byType = new Stack(2);
	private final Txt byTypeSummary = Txt.small("", Theme.DIM);
	private final JPanel byTypeHeader;
	private final JLabel byTypeChevron = new JLabel();
	private boolean byTypeOpen;
	private final Map<Integer, Integer> pageByItem = new HashMap<>();
	/** The history lines (day / week headers, entries, fixes), updated in place so hover and focus survive a refresh. */
	private final KeyedList<String, HistoryLine, JComponent> historyRows;

	private int itemId;
	private String itemName;
	private Timestep timestep = Timestep.ONE_HOUR;
	private MarketQuote quote;
	private ItemPageSnapshot snapshot;
	/** What the page was last bound with: an equal snapshot in the same minute and view changes nothing on screen. */
	private Bound bound;

	public ItemScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		FlatButton more = FlatButton.ghost("More", null);
		more.onClick(() -> moreMenu().show(more, 0, more.getHeight()));
		more.setFont(Theme.small());
		more.setPreferredSize(new Dimension(more.getPreferredSize().width, 20));
		more.setToolTipText("Star, wiki prices, prices.osrs.cloud");
		header = new ItemHeader(nav::back).trailing(more);
		add(header, BorderLayout.NORTH);

		position.add(Ui.row(posLine, null, posGain, 4));
		position.add(posSub);
		body.add(position);

		body.add(new SectionHeader("Market"));
		Stack market = Ui.card(Theme.CARD, null, 4, 6);
		market.add(new MetricGrid().cell("Buy", buy).cell("Sell", sell).cell("Margin", margin).cell("Vol", volume));
		market.add(staleNote);
		staleNote.setVisible(false);
		Stack details = new Stack(1);
		details.add(Ui.kv(Txt.small("Tax each", Theme.LIGHT), tax));
		details.add(Ui.kv(Txt.small("ROI after tax", Theme.LIGHT), roi));
		details.add(Ui.kv(Txt.small("Buy price last traded", Theme.LIGHT), buyAge));
		details.add(Ui.kv(Txt.small("Sell price last traded", Theme.LIGHT), sellAge));
		market.add(new Disclosure("Market details", details));
		market.setToolTipText("Buy = what you pay (instant-sell price), Sell = what you get (instant-buy price). Margin is after tax");
		body.add(market);

		for (Timestep t : Timestep.values())
		{
			timesteps.add(t, t == Timestep.FIVE_MINUTES ? "1d" : t == Timestep.ONE_HOUR ? "1w" : t == Timestep.SIX_HOURS ? "1m" : "1y");
		}
		timesteps.fill(true);
		timesteps.setSelected(timestep);
		timesteps.onSelect(t ->
		{
			timestep = t;
			loadChart();
		});
		timesteps.setToolTipText("Chart range");
		body.add(timesteps);
		chart.setOnRetry(this::loadChart);
		body.add(chart);
		attribution.align(javax.swing.SwingConstants.RIGHT);
		body.add(legend);
		body.add(attribution);
		legend.setVisible(false);

		body.add(new SectionHeader("Your history"));

		for (Period.Kind k : Arrays.asList(Period.Kind.TODAY, Period.Kind.THIS_WEEK, Period.Kind.LAST_30D, Period.Kind.THIS_YEAR, Period.Kind.ALL))
		{
			profitPeriod.option(k.chip, () ->
			{
				ctl.state().setItemPeriod(k.name());
				ctl.save();
				refresh();
			});
		}
		profitPeriod.setPreferredSize(new Dimension(70, 20));
		JPanel left = new JPanel(new BorderLayout(4, 0));
		left.setOpaque(false);
		// the period is the profit's only: "Profit over 30d"; the counts and the list below are all time
		left.add(Txt.small("Profit over", Theme.LIGHT), BorderLayout.WEST);
		left.add(profitPeriod, BorderLayout.EAST);
		body.add(Ui.row(left, null, profit, 4));
		body.add(historySummary);
		historySummary.setVisible(false);

		byTypeChevron.setIcon(Glyph.CHEVRON_RIGHT.icon(8, Theme.LIGHT));
		JPanel byTypeRight = Ui.row(null, byTypeSummary, byTypeChevron, 5);
		byTypeRight.setOpaque(false);
		byTypeHeader = Ui.row(Txt.small("Holding", Theme.LABEL), null, byTypeRight, 4);
		byTypeHeader.setToolTipText("Show how many you hold of each kind");
		byTypeHeader.setOpaque(true);
		byTypeHeader.setBackground(Theme.CARD);
		byTypeHeader.setBorder(new EmptyBorder(4, 6, 4, 6));
		Ui.clickable(byTypeHeader, Theme.CARD, () ->
		{
			byTypeOpen = !byTypeOpen;
			byType.setVisible(byTypeOpen);
			byTypeChevron.setIcon((byTypeOpen ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).icon(8, Theme.LIGHT));
			body.revalidate();
		});
		body.add(byTypeHeader);
		byType.setBorder(new EmptyBorder(0, 6, 0, 6));
		body.add(byType);
		byType.setVisible(false);

		body.add(filter);
		body.add(historyLoading);
		body.add(history);
		historyRows = new KeyedList<>(history, HistoryLine::getKey, this::createLine, this::bindLine);
		pager = Ui.row(prev, pageText, next, 6);
		pageText.align(javax.swing.SwingConstants.CENTER);
		prev.setPreferredSize(new Dimension(28, 20));
		next.setPreferredSize(new Dimension(28, 20));
		body.add(pager);
		body.add(noHistory);
		showHistoryLoading();
	}

	/** Between opening an item and reading its history: only "Loading…" in the history part. */
	private void showHistoryLoading()
	{
		historyLoading.setVisible(true);
		for (java.awt.Component c : new java.awt.Component[]{noHistory, filter, pager, historySummary, byTypeHeader, byType, position})
		{
			c.setVisible(false);
		}
		profit.text(UiFormat.UNKNOWN, Theme.DIM);
	}

	/** Open an item (from search, rows, slots, chat links…). Must run on the EDT. */
	public void show(int itemId, String itemName)
	{
		boolean same = itemId == this.itemId;
		this.itemId = itemId;
		this.itemName = itemName;
		if (!same)
		{
			quote = null;
			snapshot = null;
			bound = null;
			header.setName(itemName == null ? "Item " + itemId : itemName);
			header.setSubtitle(members() == null ? "" : members());
			if (ctl.sources().getIcons() != null)
			{
				header.icon().setIcon(null);
				ctl.sources().getIcons().apply(itemId, header.icon());
			}
			bindQuote();
			historyRows.update(Collections.emptyList());
			openWeeks.clear();
			byTypeOpen = false;
			showHistoryLoading();
			chart.setBreakEven(null);
			chart.setFills(Collections.emptyList());
			scrollTop();
		}
		loadChart();
		refresh();
	}

	@Override
	public void refresh()
	{
		if (itemId <= 0)
		{
			return;
		}
		int id = itemId;
		long now = ctl.sources().now();
		ItemQuery q = new ItemQuery(ctl.state().itemPeriod(), ctl.state().historyFilter(), pageByItem.getOrDefault(id, 1));
		ctl.load("item", () -> ctl.sources().getLedger().item(ctl.scope(), id, q, now), s ->
		{
			if (s.getItemId() == itemId)
			{
				bind(s, now);
			}
		});
		loadQuote();
	}

	private void loadQuote()
	{
		if (ctl.sources().getMarket() == null)
		{
			return;
		}
		int id = itemId;
		ctl.loadAsync("itemQuote", id, () -> ctl.sources().getMarket().quote(id), q ->
		{
			if (id == itemId && q != null)
			{
				quote = q;
				bindQuote();
			}
		}, null);
	}

	private void loadChart()
	{
		if (ctl.sources().getMarket() == null || itemId <= 0)
		{
			return;
		}
		Timestep t = timestep;
		int id = itemId;
		chart.showLoading();
		ctl.loadAsync("itemChart", id + "/" + t, () -> ctl.sources().getMarket().series(id, t),
			r -> showSeries(r, t), e -> showSeries(null, t));
	}

	private void showSeries(TimeseriesResponse r, Timestep t)
	{
		attribution.text(ctl.sources().getMarket().attribution());
		if (r == null)
		{
			chart.showError();
		}
		else
		{
			chart.showData(r, t);
		}
		bindLegend();
	}

	/** The chart key: the market lines, then only the marks drawn now (your buys / sells, break-even). */
	private void bindLegend()
	{
		boolean ready = chart.getState() == com.flippingutilities.ui.uiutilities.GraphLoadState.READY;
		legend.setVisible(ready);
		if (!ready)
		{
			return;
		}
		boolean[] fills = chart.fillKinds();
		legend.clear().row()
			.add(ChartLegend.Mark.LINE, com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTABUY, "sell price")
			.add(ChartLegend.Mark.DASHED_LINE, com.flippingutilities.ui.uiutilities.CustomColors.CHART_INSTASELL, "buy price");
		// a fixed 2-column grid: the two price lines, then break-even, then your buys / sells (only what is drawn)
		legend.row();
		if (chart.hasBreakEven())
		{
			legend.add(ChartLegend.Mark.DASH, ItemChartComponent.BREAK_EVEN, "break-even");
		}
		legend.row();
		if (fills[0])
		{
			legend.add(ChartLegend.Mark.TRI_UP, ItemChartComponent.BUY_DOT, "you bought");
		}
		if (fills[1])
		{
			legend.add(ChartLegend.Mark.TRI_DOWN, ItemChartComponent.SELL_DOT, "you sold");
		}
		legend.commit();
	}

	/** "Members" / "Free-to-play" from the catalog, or null when it isn't known. */
	private String members()
	{
		if (ctl.sources().getCatalog() == null)
		{
			return null;
		}
		com.flippingutilities.itemview.ItemRef ref = ctl.sources().getCatalog().get(itemId);
		return ref == null || ref.getMembers() == null ? null : ref.getMembers() ? "Members" : "Free-to-play";
	}

	/** Test/render hook: show market data without a network. */
	void bindQuote(MarketQuote q)
	{
		quote = q;
		bindQuote();
	}

	ItemChartComponent chart()
	{
		return chart;
	}

	/** Test/render hook: pick a chart range as a click on its chip would. */
	void selectRange(Timestep t)
	{
		timesteps.setSelected(t);
		timestep = t;
		loadChart();
	}

	private void bindQuote()
	{
		MarketQuote q = quote;
		long nowSec = ctl.sources().now() / 1000;
		if (q == null)
		{
			for (Txt t : new Txt[]{buy, sell, margin, volume, tax, roi, buyAge, sellAge})
			{
				t.text(UiFormat.UNKNOWN, Theme.DIM);
			}
			staleNote.setVisible(false);
			return;
		}
		boolean buyStale = stale(q.getInstaSellTime(), nowSec);
		boolean sellStale = stale(q.getInstaBuyTime(), nowSec);
		buy.text(UiFormat.price(q.getInstaSell()), buyStale ? Theme.WARN : Theme.TEXT);
		sell.text(UiFormat.price(q.getInstaBuy()), sellStale ? Theme.WARN : Theme.TEXT);
		ItemMetrics m = ItemMetrics.of(itemId, q, null);
		// a quote, not a loss: below zero it is grey, as in the watchlist (red is for realised losses)
		margin.text(UiFormat.signedGp(m.getMarginAfterTax()), m.getMarginAfterTax() != null && m.getMarginAfterTax() > 0 ? Theme.GAIN : Theme.DETAIL);
		volume.text(q.getDailyVolume() == null ? UiFormat.UNKNOWN : UiFormat.qty(q.getDailyVolume()) + "/d");
		tax.text(m.getTaxEach() == null ? UiFormat.UNKNOWN : UiFormat.price(m.getTaxEach()));
		roi.text(m.getRoi() == null ? UiFormat.UNKNOWN : String.format(java.util.Locale.ROOT, "%.2f%%", m.getRoi() * 100),
			m.getRoi() == null ? Theme.DIM : m.getRoi() >= 0 ? Theme.GAIN : Theme.LOSS);
		buyAge.text(age(q.getInstaSellTime(), nowSec), buyStale ? Theme.WARN : Theme.TEXT);
		sellAge.text(age(q.getInstaBuyTime(), nowSec), sellStale ? Theme.WARN : Theme.TEXT);
		String note = staleNote(buyStale ? age(q.getInstaSellTime(), nowSec) : null, sellStale ? age(q.getInstaBuyTime(), nowSec) : null);
		staleNote.setVisible(note != null);
		staleNote.rich(note == null ? "" : note);
		buy.setToolTipText(buyStale ? "Last traded " + age(q.getInstaSellTime(), nowSec) + ": the margin may be off" : null);
		sell.setToolTipText(sellStale ? "Last traded " + age(q.getInstaBuyTime(), nowSec) + ": the margin may be off" : null);
	}

	/** "Sell price is 3d old: the margin may be off." Yellow prices always come with this line, so colour isn't the only cue. */
	static String staleNote(String buyAge, String sellAge)
	{
		if (buyAge == null && sellAge == null)
		{
			return null;
		}
		String what = buyAge != null && sellAge != null ? "Buy and sell prices are " + buyAge + " and " + sellAge
			: buyAge != null ? "Buy price is " + buyAge : "Sell price is " + sellAge;
		return what + " old: the margin may be off.";
	}

	private static String age(Long time, long nowSec)
	{
		if (time == null)
		{
			return UiFormat.UNKNOWN;
		}
		long s = Math.max(0, nowSec - time);
		return s < 60 ? s + "s" : s < 3600 ? s / 60 + "m" : s < 86400 ? s / 3600 + "h" : s / 86400 + "d";
	}

	private static boolean stale(Long time, long nowSec)
	{
		return time != null && nowSec - time > STALE_SECONDS;
	}

	void bind(ItemPageSnapshot s, long now)
	{
		// live price ticks refresh the page every second: an unchanged snapshot rebuilds nothing (relative times such
		// as "resets 2h14" and the 7-day grouping move once a minute, the poll's own cadence)
		Bound b = new Bound(s, now / 60_000, ctl.scope().isAll(), ctl.state().historyFilter(), ctl.state().itemPeriod());
		if (b.equals(bound))
		{
			return;
		}
		bound = b;
		snapshot = s;
		if (s.getItemName() != null && (itemName == null || itemName.startsWith("Item ")))
		{
			itemName = s.getItemName();
			header.setName(itemName);
		}
		String limit = s.getLimit() == null || s.getLimit() <= 0 ? "limit unknown" : "limit " + UiFormat.limit(s.getLimitUsed(), s.getLimit());
		if (s.getLimitResetAt() != null && s.getLimitResetAt() > now)
		{
			limit += UiFormat.DOT + "resets " + UiFormat.duration(s.getLimitResetAt() - now);
		}
		// "Members · limit 8"; while a limit window runs, the window says more: "limit 3/8 · resets 2h14"
		boolean resets = s.getLimitResetAt() != null && s.getLimitResetAt() > now;
		header.setSubtitle(members() == null || resets ? limit : members() + UiFormat.DOT + limit);

		historyLoading.setVisible(false);
		position.setVisible(s.getHeld() > 0);
		posLine.segs(Seg.of("Holding " + UiFormat.qty(s.getHeld()), Theme.TEXT, Theme.regular()),
			Seg.of("  @ " + UiFormat.price(s.getAvgCost()), Theme.DIM));
		posGain.text(UiFormat.signedGp(s.getIfSoldNow()), Theme.profit(s.getIfSoldNow()));
		posSub.text("break-even " + UiFormat.price(s.getBreakEven()) + UiFormat.DOT + "if sold at wiki now");
		chart.setBreakEven(s.getBreakEven());
		List<long[]> fills = new ArrayList<>();
		for (ItemPageSnapshot.ChartFill f : s.getFills())
		{
			fills.add(new long[]{f.getAtMs(), f.getUnitPrice(), f.isBuy() ? 1 : 0});
		}
		chart.setFills(fills);
		bindLegend();

		Period p = s.getProfitPeriod() == null ? ctl.state().itemPeriod() : s.getProfitPeriod();
		profitPeriod.setText(p.chip());
		profit.text(UiFormat.signedGp(s.getPeriodProfit()), Theme.profit(s.getPeriodProfit()));

		bindFilter(s);
		bindHistory(s, now);
		boolean has = s.hasHistory();
		noHistory.setVisible(!has);
		filter.setVisible(has && s.getKindCounts().size() > 1);
		historySummary.removeAll();
		historySummary.setOpaque(false);
		historyGrid.removeAll();
		historyGrid.setOpaque(false);
		historySummary.add(Txt.small("All time", Theme.LABEL));
		historySummary.add(historyGrid);
		for (Map.Entry<HistoryKind, Integer> e : s.getKindCounts().entrySet())
		{
			HistoryKind k = e.getKey();
			if (k == HistoryKind.MISSING_BUY)
			{
				continue;
			}
			historyGrid.add(Ui.kv(Txt.small(k.plural, Theme.LABEL), Txt.small(UiFormat.exact(e.getValue()), Theme.TEXT).right()));
		}
		Integer missing = s.getKindCounts().get(HistoryKind.MISSING_BUY);
		if (missing != null && missing > 0)
		{
			FlatButton fix = FlatButton.link(missing + " missing " + (missing == 1 ? "buy" : "buys") + ": show " + (missing == 1 ? "it" : "them"),
				() -> setFilter(HistoryKind.MISSING_BUY));
			fix.setFont(Theme.small());
			fix.linkColor(Theme.WARN);
			fix.alignLeft();
			fix.setToolTipText("Sales whose buy we can't find: show them");
			historySummary.add(fix);
		}
		historySummary.setVisible(has && !s.getKindCounts().isEmpty());
		pager.setVisible(s.getPages() > 1);
		pageText.text(s.getPage() + " / " + s.getPages());
		prev.setEnabled(s.getPage() > 1);
		next.setEnabled(s.getPage() < s.getPages());

		Map<MoveTarget, Long> held = s.getHeldByType();
		byTypeHeader.setVisible(!held.isEmpty());
		byType.setVisible(byTypeOpen && !held.isEmpty());
		List<String> parts = new ArrayList<>();
		byType.removeAll();
		for (Map.Entry<MoveTarget, Long> e : held.entrySet())
		{
			parts.add(UiFormat.qty(e.getValue()) + " " + e.getKey().label);
			byType.add(Ui.kv(Txt.small(e.getKey().label, Theme.type(e.getKey())), Txt.small(UiFormat.qty(e.getValue()), Theme.TEXT).right()));
		}
		FlatButton openHoldings = FlatButton.link("Open Holdings", nav::openHoldings);
		openHoldings.setFont(Theme.small());
		byType.add(Ui.row(openHoldings, null, null, 0));
		byTypeSummary.text(String.join(UiFormat.DOT, parts));
		body.revalidate();
		body.repaint();
	}

	private void bindFilter(ItemPageSnapshot s)
	{
		HistoryKind current = ctl.state().historyFilter();
		filter.clearOptions();
		filter.option("All (" + s.totalRows() + ")", () -> setFilter(null));
		for (Map.Entry<HistoryKind, Integer> e : s.getKindCounts().entrySet())
		{
			filter.option(e.getKey().plural + " (" + e.getValue() + ")", () -> setFilter(e.getKey()));
		}
		filter.setText(current == null ? "All (" + s.totalRows() + ")" : current.plural + " (" + s.getKindCounts().getOrDefault(current, 0) + ")");
	}

	private void setFilter(HistoryKind kind)
	{
		ctl.state().setHistoryFilter(kind == null ? null : kind.name());
		ctl.save();
		pageByItem.put(itemId, 1);
		refresh();
	}

	private void page(int delta)
	{
		if (snapshot == null)
		{
			return;
		}
		pageByItem.put(itemId, Math.max(1, Math.min(snapshot.getPages(), snapshot.getPage() + delta)));
		refresh();
	}

	/**
	 * The history list, newest first. The last 7 days are grouped by day; older entries by week, folded to one line
	 * ("Week of 30 Nov · 7 flips   +4.61M") unless something in them needs an answer. Plain flips are one compact
	 * line; only entries that need a look (missing buy, recipe, holding…) keep the two-line card. Lines are keyed, so a
	 * refresh updates them in place (hover and focus stay).
	 */
	private void bindHistory(ItemPageSnapshot s, long now)
	{
		java.time.ZoneId zone = ctl.sources().zone();
		LocalDate recent = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays(6);
		List<List<HistoryEntry>> groups = new ArrayList<>();
		List<LocalDate> keys = new ArrayList<>();
		for (HistoryEntry e : s.getHistory())
		{
			LocalDate d = Instant.ofEpochMilli(e.getAtMs()).atZone(zone).toLocalDate();
			LocalDate key = d.isBefore(recent) ? d.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY)) : d;
			if (keys.isEmpty() || !keys.get(keys.size() - 1).equals(key))
			{
				keys.add(key);
				groups.add(new ArrayList<>());
			}
			groups.get(groups.size() - 1).add(e);
		}
		boolean allAccounts = ctl.scope().isAll();
		List<HistoryLine> lines = new ArrayList<>();
		for (int i = 0; i < groups.size(); i++)
		{
			List<HistoryEntry> g = groups.get(i);
			boolean week = Instant.ofEpochMilli(g.get(0).getAtMs()).atZone(zone).toLocalDate().isBefore(recent);
			LocalDate key = keys.get(i);
			boolean needsAnswer = g.stream().anyMatch(e -> e.getFix() != null || e.getKind() == HistoryKind.MISSING_BUY);
			boolean open = !week || needsAnswer || openWeeks.contains(key);
			String title = week ? "Week of " + key.getDayOfMonth() + " " + key.getMonth().getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.ENGLISH)
				: UiFormat.day(key);
			lines.add(HistoryLine.header((week ? "w:" : "d:") + key, title, g, week, open, key));
			if (!open)
			{
				continue;
			}
			for (HistoryEntry e : g)
			{
				lines.add(HistoryLine.entry("e:" + e.getKey(), e, allAccounts));
				if (e.getFix() != null)
				{
					lines.add(HistoryLine.fix("f:" + e.getKey(), e));
				}
			}
		}
		historyRows.update(lines);
	}

	/** The last bind's inputs: {@link #bind} skips when they are all equal. */
	@lombok.Value
	private static class Bound
	{
		ItemPageSnapshot snapshot;
		long minute;
		boolean allAccounts;
		HistoryKind filter;
		Period period;
	}

	/**
	 * One line of the history list: a day or week header, an entry, or the fix box under an entry. The key's prefix
	 * fixes the component kind ("w:" week header, "d:" day header, "e:" entry, "f:" fix), so a key always maps to the
	 * same kind of component.
	 */
	@lombok.Value
	static class HistoryLine
	{
		enum Kind
		{
			DAY,
			WEEK,
			ENTRY,
			FIX
		}

		String key;
		Kind kind;
		String title;
		List<HistoryEntry> group;
		boolean open;
		LocalDate day;
		HistoryEntry entry;
		boolean allAccounts;

		static HistoryLine header(String key, String title, List<HistoryEntry> group, boolean week, boolean open, LocalDate day)
		{
			return new HistoryLine(key, week ? Kind.WEEK : Kind.DAY, title, group, open, day, null, false);
		}

		static HistoryLine entry(String key, HistoryEntry e, boolean allAccounts)
		{
			return new HistoryLine(key, Kind.ENTRY, null, null, false, null, e, allAccounts);
		}

		static HistoryLine fix(String key, HistoryEntry e)
		{
			return new HistoryLine(key, Kind.FIX, null, null, false, null, e, false);
		}
	}

	private JComponent createLine(HistoryLine l)
	{
		switch (l.getKind())
		{
			case DAY:
			case WEEK:
				return new GroupHeader(l.getKind() == HistoryLine.Kind.WEEK, l.getDay());
			case FIX:
				return new FixBox();
			default:
				return new TagRow();
		}
	}

	private void bindLine(JComponent c, HistoryLine l)
	{
		switch (l.getKind())
		{
			case DAY:
			case WEEK:
				((GroupHeader) c).bind(l.getTitle(), l.getGroup(), l.isOpen());
				break;
			case FIX:
				((FixBox) c).bind(l.getEntry().getFix());
				break;
			default:
				bindRow((TagRow) c, l.getEntry(), l.isAllAccounts());
		}
	}

	/** Opens or folds a week (its Monday) and rebinds the list in place. */
	private void toggleWeek(LocalDate key)
	{
		if (!openWeeks.remove(key))
		{
			openWeeks.add(key);
		}
		if (snapshot != null)
		{
			bindHistory(snapshot, ctl.sources().now());
			body.revalidate();
			body.repaint();
		}
	}

	/**
	 * A day or week header. Its total shows only when it adds something: never over a single entry (the row says it
	 * already). Sales missing their buy aren't in the total and the header says how many ("1 not counted").
	 */
	private final class GroupHeader extends JPanel
	{
		private final boolean week;
		private final Txt left = new Txt(Theme.small(), Theme.DIM);
		private final Txt right = Txt.small("", Theme.DIM).right();
		private final JLabel chevron = new JLabel();

		GroupHeader(boolean week, LocalDate key)
		{
			super(new BorderLayout(4, 0));
			this.week = week;
			setOpaque(false);
			if (week)
			{
				JPanel west = Ui.row(chevron, left, null, 4);
				west.setOpaque(false);
				add(west, BorderLayout.WEST);
				setOpaque(true);
				setBackground(Theme.CARD);
				setBorder(new EmptyBorder(3, 4, 3, 4));
				Ui.clickable(this, Theme.CARD, () -> toggleWeek(key));
			}
			else
			{
				add(left, BorderLayout.WEST);
				setBorder(new EmptyBorder(2, 2, 0, 2));
			}
			add(right, BorderLayout.EAST);
		}

		void bind(String title, List<HistoryEntry> g, boolean open)
		{
			long total = 0;
			boolean counted = false;
			int unknown = 0;
			int flips = 0;
			for (HistoryEntry e : g)
			{
				if (e.getProfit() != null)
				{
					total += e.getProfit();
					counted = true;
				}
				if (e.getKind() == HistoryKind.MISSING_BUY)
				{
					unknown++;
				}
				if (e.getKind() == HistoryKind.FLIP || e.getKind() == HistoryKind.REVERSE)
				{
					flips++;
				}
			}
			List<Seg> segs = new ArrayList<>();
			String tip = null;
			if (g.size() > 1 || week)
			{
				if (counted)
				{
					segs.add(Seg.of(UiFormat.signedGp(total), Theme.profit(total)));
				}
				if (unknown > 0)
				{
					segs.add(Seg.of((counted ? UiFormat.DOT : "") + unknown + " not counted", Theme.LABEL));
					tip = unknown == 1 ? "1 sale is missing its buy, so it isn't in this total yet. Answer it below to count it"
						: unknown + " sales are missing their buy, so they aren't in this total yet. Answer them below to count them";
				}
			}
			right.segs(segs);
			right.setToolTipText(tip);
			List<Seg> l = new ArrayList<>();
			l.add(Seg.of(title, week ? Theme.LIGHT : Theme.DIM));
			if (week)
			{
				l.add(Seg.of(UiFormat.DOT + (flips == g.size() ? flips + (flips == 1 ? " flip" : " flips") : g.size() + (g.size() == 1 ? " entry" : " entries")), Theme.DIM));
				chevron.setIcon((open ? Glyph.CHEVRON_DOWN : Glyph.CHEVRON_RIGHT).icon(8, Theme.LIGHT));
				setToolTipText(open ? "Hide this week" : "Show this week's " + g.size() + (g.size() == 1 ? " entry" : " entries"));
			}
			left.segs(l);
		}
	}

	private void bindRow(TagRow r, HistoryEntry e, boolean allAccounts)
	{
		List<Seg> amount;
		if (e.getProfit() != null)
		{
			amount = Collections.singletonList(Seg.of(UiFormat.signedGp(e.getProfit()), Theme.profit(e.getProfit())));
		}
		else if (e.getSideText() != null)
		{
			amount = Collections.singletonList(Seg.of(e.getSideText(), Theme.DIM));
		}
		else
		{
			amount = Collections.singletonList(Seg.of(UiFormat.UNKNOWN, Theme.LIGHT));
		}
		String account = e.getAccountName() != null && allAccounts ? UiFormat.DOT + e.getAccountName() : "";
		boolean compact = (e.getKind() == HistoryKind.FLIP || e.getKind() == HistoryKind.REVERSE) && e.getFix() == null && e.getDetail() != null;
		if (compact)
		{
			// a plain flip is one line: "2 @ 14.42M -> 15.20M · 2d   +952K"; the stripe colour and tooltip say the kind
			List<Seg> line = new ArrayList<>();
			if (e.getKind() == HistoryKind.REVERSE)
			{
				line.add(Seg.of("reverse ", Theme.LABEL));
			}
			line.add(Seg.of(e.getQtyText() + " @ ", Theme.TEXT));
			line.add(Seg.of(compactDetail(e.getDetail()) + account, Theme.LIGHT));
			r.set(null, Theme.kind(e.getKind()), line, amount, Collections.emptyList());
			r.setRowBackground(Theme.BG);
			r.setToolTipText((e.getKind() == HistoryKind.REVERSE ? "Reverse flip: " : "Flip: ") + e.getQtyText() + ", " + e.getDetail() + ". Click for more");
		}
		else
		{
			r.set(e.getKind().tag, Theme.kind(e.getKind()), Collections.singletonList(Seg.of(e.getQtyText() + account, Theme.TEXT)), amount,
				Collections.singletonList(Seg.of(e.getDetail() == null ? "" : e.getDetail(), Theme.LIGHT)));
			r.setRowBackground(Theme.CARD);
			r.setToolTipText(null);
		}
		List<JMenuItem> menu = rowMenu(e);
		r.onClick(menu.isEmpty() ? null : () ->
		{
			JPopupMenu m = new JPopupMenu();
			rowMenu(e).forEach(m::add);
			m.show(r, 20, r.getHeight());
		});
		if (!menu.isEmpty() && r.getToolTipText() == null)
		{
			r.setToolTipText("Click for more");
		}
	}

	/** What can be done with a history row. */
	List<JMenuItem> rowMenu(HistoryEntry e)
	{
		SidebarActions actions = ctl.sources().getActions();
		List<JMenuItem> out = new ArrayList<>();
		if (e.isSwappable() && actions.supports(SidebarActions.Kind.SWAP))
		{
			out.add(item("Change pairing…", () -> nav.openSwap(itemId, itemName, e.getKey())));
		}
		if (!actions.supports(SidebarActions.Kind.EDIT_TRADES))
		{
			return out;
		}
		if (e.getKind() == HistoryKind.DELETED)
		{
			out.add(item("Bring it back", () -> ctl.act(() -> actions.bringBack(itemId, e.getKey()))));
		}
		else if (e.isEditable())
		{
			out.add(item(e.getKind() == HistoryKind.RECIPE ? "Undo the recipe or delete a trade…" : "Delete this trade…",
				() -> nav.openTakeBack(itemId, itemName, e.getKey())));
		}
		else if (e.getLocked() != null)
		{
			JMenuItem locked = item(e.getLocked(), () -> { });
			locked.setEnabled(false);
			out.add(locked);
		}
		return out;
	}

	/** "14.42M -> 15.20M ea · 2d held" -> "14.42M -> 15.20M · 2d" (the compact row's words). */
	static String compactDetail(String detail)
	{
		return detail.replace(" ea", "").replace(" held", "");
	}

	/** The answer box under a missing-buy entry: the guess and its effect, accept it or pick another answer. */
	private final class FixBox extends Stack
	{
		private final WrapText prompt = new WrapText(Theme.small(), Theme.TEXT);
		private final FlatButton accept = FlatButton.primary("", () -> act(true));
		private final FlatButton other = FlatButton.ghost("", () -> act(false));
		private InlineFix fix;

		FixBox()
		{
			super(2, Theme.FIX_BG);
			setBorder(Theme.box(Theme.FIX_EDGE, 4, 6));
			add(prompt);
			add(Ui.buttons(accept, other));
		}

		void bind(InlineFix f)
		{
			fix = f;
			List<Seg> segs = new ArrayList<>(Seg.rich(f.getPrompt(), Theme.TEXT));
			if (f.getEffect() != null)
			{
				segs.add(Seg.of(" " + UiFormat.signedGp(f.getEffect()), Theme.profit(f.getEffect())));
			}
			prompt.segs(segs);
			accept.setText(f.getAcceptLabel());
			other.setText(f.getOtherLabel());
		}

		private void act(boolean acceptGuess)
		{
			InlineFix f = fix;
			if (f == null)
			{
				return;
			}
			if (acceptGuess)
			{
				ctl.act(() -> ctl.sources().getActions().acceptGuess(ctl.scope(), f.getSuggestionKey()));
			}
			else
			{
				nav.openUnresolvedDetail(f.getSuggestionKey());
			}
		}
	}

	private JPopupMenu moreMenu()
	{
		JPopupMenu menu = new JPopupMenu();
		if (ctl.sources().getActions().supports(SidebarActions.Kind.STAR))
		{
			menu.add(item("Star / unstar", () -> ctl.act(() -> ctl.sources().getActions().setStarred(ctl.scope(), itemId, itemName,
				!ctl.sources().getActions().starred(ctl.scope(), itemId)))));
		}
		if (ctl.sources().getActions().supports(SidebarActions.Kind.STAR) && ctl.sources().getActions().searchCode(ctl.scope(), itemId) != null)
		{
			menu.add(item("GE search code…", () -> SearchCode.ask(this, ctl, itemId, itemName)));
		}
		menu.add(item("Open OSRS Wiki prices", () -> LinkBrowser.browse(UIUtilities.buildWikiLink(itemId))));
		menu.add(item("Open on prices.osrs.cloud", () -> LinkBrowser.browse(UIUtilities.buildOurWebsiteLink(itemId))));
		return menu;
	}

	private static JMenuItem item(String label, Runnable r)
	{
		JMenuItem i = new JMenuItem(label);
		i.setFont(Theme.small());
		i.addActionListener(e -> r.run());
		return i;
	}

	int itemId()
	{
		return itemId;
	}

	Stack historyList()
	{
		return history;
	}

	String headerText()
	{
		return header.nameText() + " | " + header.subtitleText();
	}

	String positionText()
	{
		return position.isVisible() ? posLine.plainText() + " | " + posGain.plainText() + " | " + posSub.plainText() : "";
	}
}
