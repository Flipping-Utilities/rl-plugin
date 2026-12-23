package com.flippingutilities.v2.ui;

import com.flippingutilities.itemview.MarketQuote;
import com.flippingutilities.model.Timestep;
import com.flippingutilities.ui.itemview.ItemChartComponent;
import com.flippingutilities.ui.uiutilities.UIUtilities;
import com.flippingutilities.v2.ui.components.FlatButton;
import com.flippingutilities.v2.ui.components.Glyph;
import com.flippingutilities.v2.ui.components.HoldingLine;
import com.flippingutilities.v2.ui.components.IconButton;
import com.flippingutilities.v2.ui.components.ItemHeader;
import com.flippingutilities.v2.ui.components.MenuButton;
import com.flippingutilities.v2.ui.components.PriceRow;
import com.flippingutilities.v2.ui.components.Seg;
import com.flippingutilities.v2.ui.components.Stack;
import com.flippingutilities.v2.ui.components.TabStrip;
import com.flippingutilities.v2.ui.components.Theme;
import com.flippingutilities.v2.ui.components.Txt;
import com.flippingutilities.v2.ui.components.Ui;
import com.flippingutilities.v2.ui.components.WrapText;
import com.flippingutilities.v2.ui.model.HistoryKind;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot;
import com.flippingutilities.v2.ui.model.ItemPageSnapshot.Offers;
import com.flippingutilities.v2.ui.model.ItemQuery;
import com.flippingutilities.v2.ui.model.Period;
import com.flippingutilities.v2.ui.model.SidebarActions;
import java.awt.BorderLayout;
import java.awt.GridLayout;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import javax.swing.JMenuItem;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.border.EmptyBorder;
import net.runelite.client.util.LinkBrowser;

/**
 * The item page, opened from anywhere: whether it pays to flip now, at which prices, and how it went before. Prices come
 * from the wiki by default and from papi only with login + consent ({@code MarketSourceSelector}).
 */
public class ItemScreen extends Screen
{
	private static final String CHART = "chart";
	private static final String RESULTS = "results";
	private static final String OFFERS = "offers";

	private final ItemHeader header;
	private final IconButton star = new IconButton(22, 24, 13);
	private final IconButton more = new IconButton(20, 24, 12).set(Glyph.MORE, Theme.LIGHT, "More: GE search code, prices on the web");
	private final PriceRow now = new PriceRow(true);
	private final PriceRow last = new PriceRow(false);
	private final PriceRow average = new PriceRow(false);
	private final Txt planWhat = Txt.small("", Theme.DETAIL);
	private final Txt planGain = Txt.small("", Theme.DETAIL).right();
	private final JPanel plan = Ui.row(planWhat, null, planGain, 4);
	private final HoldingLine holding = new HoldingLine();
	private final TabStrip tabs = new TabStrip();
	private final WrapText never = WrapText.small("You haven't traded this yet.", Theme.DIM);
	private final ItemChart chart;
	private final MenuButton period = new MenuButton("");
	private final MenuButton filter = new MenuButton("");
	private final JPanel controls = new JPanel(new GridLayout(1, 0, 4, 0));
	private final Txt bought = Txt.small("", Theme.TEXT);
	private final Txt boughtEach = Txt.small("", Theme.TEXT).right();
	private final Txt sold = Txt.small("", Theme.TEXT);
	private final Txt soldEach = Txt.small("", Theme.TEXT).right();
	private final Stack totals = new Stack(1);
	private final ItemList list;
	private final WrapText empty = WrapText.small("", Theme.DIM);
	private final FlatButton allTime = FlatButton.outline("Show all time", () -> setPeriod(Period.Kind.ALL));

	private int itemId;
	private String itemName;
	private MarketQuote quote;
	private boolean noQuote;
	private ItemPageSnapshot snapshot;
	private HistoryKind kind;
	/** What the page was last bound with: an equal snapshot in the same minute changes nothing on screen. */
	private Bound bound;

	/** The last bind's inputs: {@link #bind} skips when they are all equal. */
	@lombok.Value
	private static class Bound
	{
		ItemPageSnapshot snapshot;
		long minute;
		boolean allAccounts;
	}

	public ItemScreen(SidebarController ctl, Nav nav)
	{
		super(ctl, nav);
		star.onPress(() -> ctl.act(() -> ctl.sources().getActions().setStarred(ctl.scope(), itemId, itemName, !starred())));
		star.setVisible(ctl.sources().getActions().supports(SidebarActions.Kind.STAR));
		more.onPress(() -> menu().show(more, 0, more.getHeight()));
		header = new ItemHeader(nav::back).trailing(star, more);
		add(header, BorderLayout.NORTH);
		chart = new ItemChart(ctl);
		list = new ItemList(ctl, nav, this::refresh);
		holding.onPress(() -> nav.openHolding(itemId));
		holding.setToolTipText("Open Holdings. The estimate is what selling them at the wiki price makes, after tax");
		plan.setBorder(new EmptyBorder(0, 6, 4, 6));
		plan.setToolTipText("At the wiki prices now, after tax");
		last.onPress(() -> open(RESULTS));
		average.onPress(() -> open(RESULTS));

		period.setToolTipText("What the results and the average cover");
		for (Period.Kind k : Arrays.asList(Period.Kind.ALL, Period.Kind.THIS_YEAR, Period.Kind.LAST_30D, Period.Kind.THIS_WEEK, Period.Kind.TODAY))
		{
			period.option(name(k), () -> setPeriod(k));
		}
		period.setText(name(ctl.state().itemPeriod().getKind()));
		controls.setOpaque(false);
		totals.add(Ui.row(bought, null, boughtEach, 4));
		totals.add(Ui.row(sold, null, soldEach, 4));
		totals.setOpaque(false);
		totals.setBorder(new EmptyBorder(0, 6, 0, 6));
		tabs.setFont(Theme.small());
		plan.setOpaque(true);
		plan.setBackground(Theme.CARD);
		body.add(new Stack(0).with(new PriceRow.Head(), now, plan, last, average));
		body.add(holding);
		body.add(never);
		never.setVisible(false);
		tabs.add(CHART, "Chart", false).add(RESULTS, "Results", true).add(OFFERS, "GE offers", false);
		body.add(tabs);
		body.add(chart);
		Stack below = new Stack(Theme.GAP).with(controls, totals, list, empty, allTime);
		below.setOpaque(false);
		body.add(below);
		tabs.onSelect(t -> open(t));
		show(tabs.getSelected());
		empty.setVisible(false);
		allTime.setVisible(false);
	}

	private static String name(Period.Kind k)
	{
		return k.phrase.substring(0, 1).toUpperCase(java.util.Locale.ROOT) + k.phrase.substring(1);
	}

	private boolean starred()
	{
		return snapshot != null && snapshot.isStarred();
	}

	/** Shows a part of the page below the prices. */
	private void open(String tab)
	{
		if (!tab.equals(tabs.getSelected()))
		{
			tabs.setSelected(tab);
		}
		list.reset();
		kind = null;
		show(tab);
		refresh();
	}

	private void show(String tab)
	{
		boolean isChart = CHART.equals(tab);
		chart.setVisible(isChart);
		controls.removeAll();
		controls.add(period);
		controls.setVisible(!isChart);
		totals.setVisible(OFFERS.equals(tab) && snapshot != null);
		list.setVisible(!isChart);
		// until the answer for this part comes
		list.bind(itemId, itemName, Collections.emptyList(), false, today(ctl.sources().now()));
		empty.setVisible(false);
		allTime.setVisible(false);
		bound = null;
		body.revalidate();
		body.repaint();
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
			noQuote = false;
			snapshot = null;
			kind = null;
			list.reset();
			header.setName(itemName == null ? "Item " + itemId : itemName);
			header.setSubtitle("", null);
			if (ctl.sources().getIcons() != null)
			{
				header.icon().setIcon(null);
				ctl.sources().getIcons().apply(itemId, header.icon());
			}
			star.set(Glyph.STAR_OUTLINE, Theme.STAR_OFF, "Star");
			last.setVisible(false);
			average.setVisible(false);
			holding.setVisible(false);
			never.setVisible(false);
			tabs.setVisible(true);
			tabs.setBadge(RESULTS, 0, null);
			bindQuote();
			show(tabs.getSelected());
			scrollTop();
		}
		chart.show(itemId);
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
		long at = ctl.sources().now();
		String tab = tabs.getSelected();
		ItemQuery q = list.ask(ItemQuery.builder().period(ctl.state().itemPeriod()).filter(kind).offers(OFFERS.equals(tab))).build();
		ctl.load("item", () -> ctl.sources().getLedger().item(ctl.scope(), id, q, at), s ->
		{
			if (s.getItemId() == itemId && tab.equals(tabs.getSelected()))
			{
				bind(s, at);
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
		ctl.loadAsync("itemQuote", id, () -> ctl.sources().getMarket().quote(id), q -> quoted(id, q), e -> quoted(id, null));
	}

	private void quoted(int id, MarketQuote q)
	{
		if (id == itemId)
		{
			// a failed refresh keeps the last prices: they show their age
			quote = q == null ? quote : q;
			noQuote = q == null;
			bindQuote();
		}
	}

	private void bindQuote()
	{
		now.set(ItemWords.now(itemId, quote, noQuote, ctl.sources().now()));
		List<Seg> held = snapshot == null ? null : ItemWords.holding(snapshot);
		holding.setVisible(held != null);
		if (held != null)
		{
			holding.set(held, ItemWords.gain(snapshot, quote, ctl.sources().now()), ItemWords.breakEven(snapshot));
		}
		List<Seg> p = snapshot == null ? null : ItemWords.plan(snapshot, quote, ctl.sources().now());
		plan.setVisible(p != null);
		if (p != null)
		{
			planWhat.segs(p.get(0));
			planGain.segs(p.get(1));
		}
	}

	private LocalDate today(long at)
	{
		return Instant.ofEpochMilli(at).atZone(ctl.sources().zone()).toLocalDate();
	}

	void bind(ItemPageSnapshot s, long at)
	{
		// live price ticks refresh the page every second: an unchanged snapshot rebuilds nothing (relative times such
		// as "resets 2h14" move once a minute, the poll's own cadence)
		Bound b = new Bound(s, at / 60_000, ctl.scope().isAll());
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
		header.setSubtitle(ItemWords.limit(s, at), s.getLimit() == null || s.getLimit() <= 0 ? null
			: "GE limit " + UiFormat.exact(s.getLimit()) + (s.getLimitPlayer() == null ? "" : ", for " + s.getLimitPlayer() + " playing now"));
		star.set(s.isStarred() ? Glyph.STAR : Glyph.STAR_OUTLINE, s.isStarred() ? Theme.STAR : Theme.STAR_OFF, s.isStarred() ? "Unstar" : "Star");
		bindQuote();
		PriceRow.Model l = ItemWords.last(s, at);
		PriceRow.Model a = ItemWords.average(s);
		last.setVisible(l != null);
		average.setVisible(a != null);
		if (l != null)
		{
			last.set(l);
		}
		if (a != null)
		{
			average.set(a);
		}
		chart.set(s.getBreakEven(), s.getFills());
		bindBelow(s, at);
		body.revalidate();
		body.repaint();
	}

	private void bindBelow(ItemPageSnapshot s, long at)
	{
		String tab = tabs.getSelected();
		int missing = s.getKindCounts().getOrDefault(HistoryKind.MISSING_BUY, 0);
		tabs.setBadge(RESULTS, missing, missing + (missing == 1 ? " sale has" : " sales have") + " no known buy");
		period.setText(name(s.getPeriod().getKind()));
		boolean untraded = s.getLastTradedAt() == null;
		never.setVisible(untraded);
		tabs.setVisible(!untraded);
		if (untraded && !CHART.equals(tab))
		{
			// nothing of yours to list
			tabs.setSelected(CHART);
			show(CHART);
			tab = CHART;
		}
		if (CHART.equals(tab))
		{
			return;
		}
		boolean offers = OFFERS.equals(tab);
		kind = offers ? null : s.getFilter();
		bindFilter(s);
		list.bind(itemId, itemName, s.getGroups(), ctl.scope().isAll(), today(at));
		boolean nothing = s.getGroups().isEmpty();
		// one kind of result leaves nothing to choose
		if (s.getKindCounts().size() > 1 && !offers)
		{
			controls.add(filter, 0);
		}
		else
		{
			controls.remove(filter);
		}
		controls.setVisible(true);
		totals.setVisible(offers && !nothing);
		total(bought, boughtEach, "Bought ", s.getBought());
		total(sold, soldEach, "Sold ", s.getSold());
		boolean allOfIt = s.getPeriod().getKind() == Period.Kind.ALL;
		empty.setVisible(nothing);
		empty.rich(allOfIt ? "Nothing to list." : "Nothing " + (s.getPeriod().getKind() == Period.Kind.LAST_30D
			? "in the last 30 days" : s.getPeriod().phrase()) + ". Last traded " + UiFormat.shortDay(s.getLastTradedAt(), ctl.sources().zone()) + ".");
		allTime.setVisible(nothing && !allOfIt);
	}

	private static void total(Txt what, Txt each, String word, Offers o)
	{
		what.text(word + UiFormat.qty(o.getQty()), Theme.TEXT);
		each.text(o.getQty() == 0 ? "" : UiFormat.price(o.each()) + " each", Theme.TEXT);
	}

	private void bindFilter(ItemPageSnapshot s)
	{
		filter.clearOptions();
		filter.option("All results (" + UiFormat.exact(s.totalRows()) + ")", () -> setKind(null));
		for (Map.Entry<HistoryKind, Integer> e : s.getKindCounts().entrySet())
		{
			filter.option(e.getKey().plural + " (" + UiFormat.exact(e.getValue()) + ")", () -> setKind(e.getKey()));
		}
		filter.setText(kind == null ? "All results" : kind.plural);
		filter.setToolTipText("Which results to list");
	}

	private void setKind(HistoryKind k)
	{
		kind = k;
		list.reset();
		refresh();
	}

	private void setPeriod(Period.Kind k)
	{
		ctl.state().setItemPeriod(k.name());
		ctl.save();
		kind = null;
		list.reset();
		refresh();
	}

	private JPopupMenu menu()
	{
		JPopupMenu menu = new JPopupMenu();
		if (star.isVisible() && ctl.sources().getActions().searchCode(ctl.scope(), itemId) != null)
		{
			menu.add(item("GE search code…", () -> SearchCode.ask(this, ctl, itemId, itemName)));
		}
		menu.add(item("OSRS Wiki prices", () -> LinkBrowser.browse(UIUtilities.buildWikiLink(itemId))));
		menu.add(item("prices.osrs.cloud", () -> LinkBrowser.browse(UIUtilities.buildOurWebsiteLink(itemId))));
		return menu;
	}

	private static JMenuItem item(String label, Runnable r)
	{
		JMenuItem i = new JMenuItem(label);
		i.setFont(Theme.small());
		i.addActionListener(e -> r.run());
		return i;
	}

	// ---- test / render hooks ---------------------------------------------------------------------------------

	int itemId()
	{
		return itemId;
	}

	void choose(String tab)
	{
		tabs.choose(tab);
	}

	ItemList results()
	{
		return list;
	}

	ItemChartComponent chart()
	{
		return chart.chart();
	}

	void selectRange(Timestep t)
	{
		chart.select(t);
	}

	IconButton star()
	{
		return star;
	}

	MenuButton period()
	{
		return period;
	}

	MenuButton filter()
	{
		return filter;
	}

	/** The page's top as read out: header, prices, holding. */
	String text()
	{
		StringBuilder sb = new StringBuilder(header.nameText()).append(" | ").append(header.subtitleText());
		for (PriceRow r : Arrays.asList(now, last, average))
		{
			sb.append(r.isVisible() ? " | " + r.accessibleText() : "");
		}
		sb.append(plan.isVisible() ? " | " + planWhat.plainText() + " " + planGain.plainText() : "");
		return sb.append(holding.isVisible() ? " | " + holding.text() : "").toString();
	}

	String emptyText()
	{
		return never.isVisible() ? never.plainText() : empty.isVisible() ? empty.plainText() : "";
	}
}
