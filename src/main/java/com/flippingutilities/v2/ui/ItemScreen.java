package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.ItemMetrics;
import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemChartComponent;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.ui.components.ChipBar;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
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

	private final JLabel icon = new JLabel();
	private final Txt name = Txt.regular("", Theme.TEXT);
	private final Txt limitLine = Txt.small("", Theme.DIM);
	private final Stack position = Ui.card(Theme.POS_BG, Theme.POS_EDGE, 4, 6);
	private final Txt posLine = Txt.small("", Theme.TEXT);
	private final Txt posGain = Txt.small("", Theme.TEXT).right();
	private final Txt posSub = Txt.small("", Theme.DIM);
	private final Txt buy = Txt.small("", Theme.TEXT).right().reserve("1.402B");
	private final Txt sell = Txt.small("", Theme.TEXT).right().reserve("1.402B");
	private final Txt margin = Txt.small("", Theme.TEXT).right().reserve("+999.9K");
	private final Txt volume = Txt.small("", Theme.TEXT).right().reserve("999K/d");
	private final ChipBar<Timestep> timesteps = new ChipBar<>();
	private final ItemChartComponent chart = new ItemChartComponent(150);
	private final Txt attribution = Txt.small("", Theme.FAINT);
	private final MenuButton profitPeriod = new MenuButton("30d").compact();
	private final Txt profit = new Txt(Theme.bold(), Theme.TEXT).right().reserve("+999.9M");
	private final MenuButton filter = new MenuButton("All");
	private final Stack history = new Stack(Theme.GAP);
	private final JPanel pager;
	private final Txt pageText = Txt.small("", Theme.LIGHT);
	private final FlatButton prev = FlatButton.normal("<", () -> page(-1));
	private final FlatButton next = FlatButton.normal(">", () -> page(1));
	private final WrapText noHistory = WrapText.small("You haven't traded this item yet. Buy it on the GE and your flips, holdings and profit show up here.", Theme.DIM);
	private final Stack byType = new Stack(2);
	private final Txt byTypeSummary = Txt.small("", Theme.DIM);
	private final JPanel byTypeHeader;
	private boolean byTypeOpen;
	private final Map<Integer, Integer> pageByItem = new HashMap<>();

	private int itemId;
	private String itemName;
	private long itemGeneration;
	private long chartGeneration;
	private Timestep timestep = Timestep.ONE_HOUR;
	private MarketQuote quote;
	private ItemPageSnapshot snapshot;

	public ItemScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		JLabel back = new JLabel(Glyph.BACK.icon(14, Theme.LIGHT));
		back.setToolTipText("Back");
		back.setPreferredSize(new Dimension(16, 30));
		back.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		back.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mouseReleased(MouseEvent e)
			{
				nav.back();
			}
		});
		icon.setPreferredSize(new Dimension(32, 30));
		JLabel more = new JLabel(Glyph.MORE.icon(14, Theme.LIGHT));
		more.setPreferredSize(new Dimension(18, 30));
		more.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
		more.setToolTipText("More");
		more.addMouseListener(new MouseAdapter()
		{
			@Override
			public void mousePressed(MouseEvent e)
			{
				moreMenu().show(more, 0, more.getHeight());
			}
		});
		JPanel title = Ui.row(icon, new Stack(0).with(name, limitLine), null, 3);
		JPanel head = Ui.row(back, title, more, 2);
		head.setBorder(new EmptyBorder(4, Theme.PAD - 2, 2, Theme.PAD));
		add(head, BorderLayout.NORTH);

		position.add(Ui.row(posLine, null, posGain, 4));
		position.add(posSub);
		body.add(position);

		Stack market = Ui.card(Theme.CARD, null, 4, 6);
		JPanel grid = new JPanel(new GridLayout(2, 2, 8, 1));
		grid.setOpaque(false);
		grid.add(Ui.row(Txt.small("Buy", Theme.LIGHT), null, buy, 2));
		grid.add(Ui.row(Txt.small("Sell", Theme.LIGHT), null, sell, 2));
		grid.add(Ui.row(Txt.small("Margin", Theme.LIGHT), null, margin, 2));
		grid.add(Ui.row(Txt.small("Vol", Theme.LIGHT), null, volume, 2));
		market.add(grid);
		market.setToolTipText("Wiki prices: buy = instant-sell price, sell = instant-buy price. Margin is after tax");
		body.add(market);

		for (Timestep t : Timestep.values())
		{
			timesteps.add(t, t == Timestep.FIVE_MINUTES ? "1d" : t == Timestep.ONE_HOUR ? "1w" : t == Timestep.SIX_HOURS ? "1m" : "1y");
		}
		timesteps.setSelected(timestep);
		timesteps.onSelect(t ->
		{
			timestep = t;
			loadChart();
		});
		JPanel chips = new JPanel(new BorderLayout());
		chips.setOpaque(false);
		timesteps.setPreferredSize(new Dimension(92, 17));
		chips.add(attribution, BorderLayout.CENTER);
		chips.add(timesteps, BorderLayout.EAST);
		body.add(chips);
		chart.setOnRetry(this::loadChart);
		body.add(chart);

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
		left.add(Txt.small("Your profit", Theme.LIGHT), BorderLayout.WEST);
		left.add(profitPeriod, BorderLayout.EAST);
		body.add(Ui.row(left, null, profit, 4));
		body.add(filter);
		body.add(history);
		pager = Ui.row(prev, pageText, next, 6);
		pageText.align(javax.swing.SwingConstants.CENTER);
		prev.setPreferredSize(new Dimension(28, 20));
		next.setPreferredSize(new Dimension(28, 20));
		body.add(pager);
		body.add(noHistory);

		byTypeHeader = Ui.row(Txt.small("Holdings by type", Theme.LIGHT), null, byTypeSummary, 4);
		byTypeHeader.setOpaque(true);
		byTypeHeader.setBackground(Theme.CARD);
		byTypeHeader.setBorder(new EmptyBorder(4, 6, 4, 6));
		Ui.clickable(byTypeHeader, Theme.CARD, () ->
		{
			byTypeOpen = !byTypeOpen;
			byType.setVisible(byTypeOpen);
			body.revalidate();
		});
		body.add(byTypeHeader);
		byType.setBorder(new EmptyBorder(0, 6, 0, 6));
		body.add(byType);
		byType.setVisible(false);
	}

	/** Open an item (from search, rows, slots, chat links…). Must run on the EDT. */
	public void show(int itemId, String itemName)
	{
		boolean same = itemId == this.itemId;
		this.itemId = itemId;
		this.itemName = itemName;
		if (!same)
		{
			itemGeneration++;
			quote = null;
			snapshot = null;
			name.text(itemName == null ? "Item " + itemId : itemName);
			limitLine.text("");
			if (ctl.sources().getIcons() != null)
			{
				icon.setIcon(null);
				ctl.sources().getIcons().apply(itemId, icon);
			}
			bindQuote();
			history.removeAll();
			byTypeOpen = false;
			byType.setVisible(false);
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
		long gen = itemGeneration;
		int id = itemId;
		ctl.sources().getMarket().quote(id).whenComplete((q, e) -> javax.swing.SwingUtilities.invokeLater(() ->
		{
			if (gen == itemGeneration && e == null && q != null)
			{
				quote = q;
				bindQuote();
			}
		}));
	}

	private void loadChart()
	{
		if (ctl.sources().getMarket() == null || itemId <= 0)
		{
			return;
		}
		long gen = ++chartGeneration;
		Timestep t = timestep;
		int id = itemId;
		chart.showLoading();
		ctl.sources().getMarket().series(id, t).whenComplete((r, e) -> javax.swing.SwingUtilities.invokeLater(() ->
		{
			if (gen != chartGeneration)
			{
				return;
			}
			attribution.text(ctl.sources().getMarket().attribution());
			if (e != null || r == null)
			{
				chart.showError();
			}
			else
			{
				chart.showData(r, t);
			}
		}));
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

	private void bindQuote()
	{
		MarketQuote q = quote;
		long nowSec = ctl.sources().now() / 1000;
		if (q == null)
		{
			for (Txt t : new Txt[]{buy, sell, margin, volume})
			{
				t.text(UiFormat.UNKNOWN, Theme.DIM);
			}
			return;
		}
		buy.text(UiFormat.price(q.getInstaSell()), stale(q.getInstaSellTime(), nowSec) ? Theme.YELLOW : Theme.TEXT);
		sell.text(UiFormat.price(q.getInstaBuy()), stale(q.getInstaBuyTime(), nowSec) ? Theme.YELLOW : Theme.TEXT);
		ItemMetrics m = ItemMetrics.of(itemId, q, null);
		margin.text(UiFormat.signedGp(m.getMarginAfterTax()), Theme.profit(m.getMarginAfterTax()));
		volume.text(q.getDailyVolume() == null ? UiFormat.UNKNOWN : UiFormat.qty(q.getDailyVolume()) + "/d");
		buy.setToolTipText(stale(q.getInstaSellTime(), nowSec) ? "Last traded over an hour ago" : null);
		sell.setToolTipText(stale(q.getInstaBuyTime(), nowSec) ? "Last traded over an hour ago" : null);
	}

	private static boolean stale(Long time, long nowSec)
	{
		return time != null && nowSec - time > STALE_SECONDS;
	}

	void bind(ItemPageSnapshot s, long now)
	{
		snapshot = s;
		if (s.getItemName() != null && (itemName == null || itemName.startsWith("Item ")))
		{
			itemName = s.getItemName();
			name.text(itemName);
		}
		String limit = s.getLimit() == null || s.getLimit() <= 0 ? "limit unknown" : "limit " + UiFormat.limit(s.getLimitUsed(), s.getLimit());
		if (s.getLimitResetAt() != null && s.getLimitResetAt() > now)
		{
			limit += UiFormat.DOT + "resets " + UiFormat.duration(s.getLimitResetAt() - now);
		}
		limitLine.text(limit);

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

		Period p = s.getProfitPeriod() == null ? ctl.state().itemPeriod() : s.getProfitPeriod();
		profitPeriod.setText(p.chip());
		profit.text(UiFormat.signedGp(s.getPeriodProfit()), Theme.profit(s.getPeriodProfit()));

		bindFilter(s);
		bindHistory(s, now);
		boolean has = s.hasHistory();
		noHistory.setVisible(!has);
		filter.setVisible(has);
		pager.setVisible(s.getPages() > 1);
		pageText.text(s.getPage() + " / " + s.getPages());
		prev.setEnabled(s.getPage() > 1);
		next.setEnabled(s.getPage() < s.getPages());

		Map<MoveTarget, Long> held = s.getHeldByType();
		byTypeHeader.setVisible(!held.isEmpty());
		List<String> parts = new ArrayList<>();
		byType.removeAll();
		for (Map.Entry<MoveTarget, Long> e : held.entrySet())
		{
			parts.add(UiFormat.qty(e.getValue()) + " " + e.getKey().tag);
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

	private void bindHistory(ItemPageSnapshot s, long now)
	{
		history.removeAll();
		LocalDate day = null;
		Txt dayTotal = null;
		long total = 0;
		boolean unknown = false;
		boolean counted = false;
		for (HistoryEntry e : s.getHistory())
		{
			LocalDate d = Instant.ofEpochMilli(e.getAtMs()).atZone(ctl.sources().zone()).toLocalDate();
			if (!d.equals(day))
			{
				finishDay(dayTotal, total, unknown, counted);
				day = d;
				total = 0;
				unknown = false;
				counted = false;
				dayTotal = Txt.small("", Theme.DIM).right();
				JPanel dh = Ui.row(Txt.small(UiFormat.day(d), new java.awt.Color(0x7d, 0x7d, 0x7d)), null, dayTotal, 4);
				dh.setBorder(new EmptyBorder(2, 2, 0, 2));
				history.add(dh);
			}
			if (e.getProfit() != null)
			{
				total += e.getProfit();
				counted = true;
			}
			unknown |= e.getKind() == HistoryKind.MISSING_BUY;
			history.add(row(e));
			if (e.getFix() != null)
			{
				history.add(fixBox(e.getFix()));
			}
		}
		finishDay(dayTotal, total, unknown, counted);
	}

	/** Day header total: the day's profit, "?" when a sale is missing its buy, blank for buys/moves only. */
	private static void finishDay(Txt dayTotal, long total, boolean unknown, boolean counted)
	{
		if (dayTotal == null)
		{
			return;
		}
		if (!counted && !unknown)
		{
			dayTotal.text("");
		}
		else if (unknown)
		{
			dayTotal.text("?", Theme.LIGHT);
			dayTotal.setToolTipText("A sale this day is missing its buy, so the day's total isn't known yet"
				+ (counted ? " (the rest: " + UiFormat.signedGp(total) + ")" : ""));
		}
		else
		{
			dayTotal.text(UiFormat.signedGp(total), Theme.profit(total));
		}
	}

	private TagRow row(HistoryEntry e)
	{
		TagRow r = new TagRow();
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
		String qty = e.getQtyText() + (e.getAccountName() != null && ctl.scope().isAll() ? UiFormat.DOT + e.getAccountName() : "");
		r.set(e.getKind().tag, Theme.kind(e.getKind()), Collections.singletonList(Seg.of(qty, Theme.TEXT)), amount,
			Collections.singletonList(Seg.of(e.getDetail() == null ? "" : e.getDetail(), Theme.LIGHT)));
		if (e.isSwappable() && ctl.sources().getActions().supports(SidebarActions.Kind.SWAP))
		{
			r.setToolTipText("Click for more: change pairing (regular / reverse flip)");
			r.onClick(() ->
			{
				JPopupMenu menu = new JPopupMenu();
				JMenuItem swap = new JMenuItem("Change pairing…");
				swap.setFont(Theme.small());
				swap.addActionListener(a -> nav.openSwap(itemId, itemName, e.getKey()));
				menu.add(swap);
				menu.show(r, 20, r.getHeight());
			});
		}
		return r;
	}

	private Stack fixBox(InlineFix fix)
	{
		Stack box = Ui.card(Theme.FIX_BG, Theme.FIX_EDGE, 4, 6);
		List<Seg> segs = new ArrayList<>(Seg.rich(fix.getPrompt(), Theme.TEXT));
		if (fix.getEffect() != null)
		{
			segs.add(Seg.of(" " + UiFormat.signedGp(fix.getEffect()), Theme.profit(fix.getEffect())));
		}
		box.add(new WrapText(Theme.small(), Theme.TEXT).segs(segs));
		box.add(Ui.buttons(
			FlatButton.primary(fix.getAcceptLabel(), () -> ctl.act(() -> ctl.sources().getActions().acceptGuess(ctl.scope(), fix.getSuggestionKey()))),
			FlatButton.ghost(fix.getOtherLabel(), () -> nav.openUnresolvedDetail(fix.getSuggestionKey()))));
		return box;
	}

	private JPopupMenu moreMenu()
	{
		JPopupMenu menu = new JPopupMenu();
		if (ctl.sources().getActions().supports(SidebarActions.Kind.STAR))
		{
			menu.add(item("Star / unstar", () -> ctl.act(() -> ctl.sources().getActions().setStarred(ctl.scope(), itemId, itemName,
				!ctl.state().getStarred().contains(itemId)))));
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
		return name.plainText() + " | " + limitLine.plainText();
	}

	String positionText()
	{
		return position.isVisible() ? posLine.plainText() + " | " + posGain.plainText() + " | " + posSub.plainText() : "";
	}
}
